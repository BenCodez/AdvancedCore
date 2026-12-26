package com.bencodez.advancedcore.core.user.runtime;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.bencodez.advancedcore.api.user.UserDataFetchMode;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.core.user.storage.SqlUserDataAccess;
import com.bencodez.advancedcore.core.user.storage.SqlUserStorage;
import com.bencodez.advancedcore.core.user.storage.sql.SqlUserBackend;
import com.bencodez.simpleapi.sql.Column;
import com.bencodez.simpleapi.sql.data.DataValue;

/** Coordinates one existing cache/queue and its SQL provider; storage work runs on a worker. */
public final class SharedUserDataRuntime implements AutoCloseable {
    /** Opaque, writer-bound lifetime for the optional paired route preparation. */
    public final class BindingAdmission {
        private int phase; // 0 preparing, 1 publishing, 2 closed
        private final SqlUserBackend replacement;
        private BindingAdmission(SqlUserBackend replacement) { this.replacement = replacement; }
        public void validatePreparation(SqlUserBackend expected) {
            if (expected != replacement) throw new IllegalArgumentException("Prepared route does not match replacement");
            if (!lifecycle.isWriteLockedByCurrentThread() || phase != 0)
                throw new IllegalStateException("Route preparation is outside its writer");
        }
        public Runnable preparedCommit(Runnable metadata) {
            validatePreparation(replacement);
            Objects.requireNonNull(metadata, "metadata");
            return new Runnable() {
                private boolean used;
                @Override public void run() {
                    if (!lifecycle.isWriteLockedByCurrentThread() || phase != 1 || used)
                        throw new IllegalStateException("Prepared route is expired or already committed");
                    used = true;
                    metadata.run();
                }
            };
        }
    }

    private final UserCacheOwner cacheOwner;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);
    private final ConcurrentHashMap<UUID, UserLockCell> userLocks = new ConcurrentHashMap<>();

    private static final class UserLockCell {
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
        private int references;
    }
    private final AtomicBoolean retiring = new AtomicBoolean();
    private volatile boolean publicationUnconfirmed;
    private volatile boolean incompleteShutdown;
    private final Object closeLock = new Object();
    private volatile SqlUserBackend backend;
    /** A replacement whose close failed remains here for a later safe retry. */
    private volatile SqlUserBackend pendingBackendClose;
    private volatile boolean closed;
    private CompletableFuture<Void> closeAttempt;

    public SharedUserDataRuntime(SqlUserBackend backend, UserCacheOwner cacheOwner) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.cacheOwner = Objects.requireNonNull(cacheOwner, "cacheOwner");
        Consumer<Runnable> lifecycleGate = batch -> storageAccess(() -> { batch.run(); return null; });
        BiConsumer<UUID, Runnable> perUserGate = (uuid, batch) -> userAccess(uuid, () -> { batch.run(); return null; });
        BiConsumer<UUID, Runnable> exclusiveUserGate = (uuid, batch) -> userExclusiveAccess(uuid, () -> { batch.run(); return null; });
        cacheOwner.bindLifecycle(backend, lifecycleGate, perUserGate, exclusiveUserGate);
    }

    public DataValue read(UUID uuid, String key, UserDataFetchMode mode, HashMap<String, DataValue> temporaryCache, DataValue defaultValue) {
        Objects.requireNonNull(uuid, "uuid");
        return userAccess(uuid, () -> {
            Objects.requireNonNull(mode, "mode");
            if (key == null || key.isEmpty()) return defaultValue;
            if (mode.allowTempCache() && temporaryCache != null) {
                DataValue temporary = temporaryCache.get(key);
                if (temporary != null) return temporary;
                if (!mode.allowUserCache() && !mode.allowStorageLookup()) return defaultValue;
            }
            if (mode.allowUserCache()) {
                DataValue cached = cacheOwner.getIfPresent(uuid, key);
                if (cached != null) return cached;
                if (mode.allowStorageLookup() && mode.waitForCache() && !cacheOwner.isCached(uuid)) {
                    cacheOwner.requireBlockingAllowed();
                    populateInternal(uuid);
                    cached = cacheOwner.getIfPresent(uuid, key);
                    if (cached != null) return cached;
                }
                if (!mode.allowStorageLookup()) return defaultValue;
            } else if (!mode.allowStorageLookup()) return defaultValue;
            cacheOwner.requireBlockingAllowed();
            return find(readStorageRow(uuid), key, defaultValue);
        });
    }

    public HashMap<String, DataValue> populate(UUID uuid) {
        Objects.requireNonNull(uuid, "uuid");
        return storageUserAccess(uuid, () -> populateInternal(uuid));
    }

    private HashMap<String, DataValue> populateInternal(UUID uuid) {
        UserCacheOwner.PopulationToken token = cacheOwner.beginPopulation(uuid);
        if (cacheOwner.isCached(uuid)) flushInternal(uuid);
        HashMap<String, DataValue> values = SqlUserDataAccess.convert(readStorageRow(uuid));
        return cacheOwner.completePopulation(uuid, values, token);
    }

    public int startupForEach(BiConsumer<UUID, HashMap<String, DataValue>> consumer, boolean populateCache) {
        return storageAccess(() -> {
            Objects.requireNonNull(consumer, "consumer");
            int[] count = { 0 };
            backend.forEachUser(uuid -> {
                HashMap<String, DataValue> values = userAccess(uuid, () -> populateCache ? populateInternal(uuid) : SqlUserDataAccess.convert(readStorageRow(uuid)));
                // External callbacks run after releasing the per-user read lock so they
                // may safely remove or otherwise exclusively mutate this user.
                consumer.accept(uuid, values);
                count[0]++;
            });
            return count[0];
        });
    }

    public void queueChange(UUID uuid, String key, DataValue value) {
        Objects.requireNonNull(uuid, "uuid");
        userAccess(uuid, () -> {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
            if (!cacheOwner.isCached(uuid)) {
                cacheOwner.requireBlockingAllowed();
                populateInternal(uuid);
            }
            cacheOwner.queueChange(uuid, key, value);
            return null;
        });
    }

    public void flush(UUID uuid) {
        Objects.requireNonNull(uuid, "uuid");
		try { storageUserAccess(uuid, () -> { flushInternal(uuid); return null; }); }
		finally { cacheOwner.dispatchNotifications(uuid); }
    }

    private void flushInternal(UUID uuid) { cacheOwner.flush(uuid, backend.storageType(), backend.user(uuid)); }

    /**
     * Extend the active SQL backend's user transaction with caller-owned SQL.
     * Pending cache changes are flushed first. Only after commit is the old
     * cache generation retired, so a later load observes committed values and
     * a rolled-back callback cannot publish speculative values.
     */
    public <T> T transaction(UUID uuid, SqlUserStorage.TransactionWork<T> work) {
        return transactionInternal(uuid, null, Map.of(), work);
    }

    /**
     * Require the selected physical store. Initial values are prerequisites
     * for creating a row with required columns, not part of the caller's atomic
     * mutation. When a cache already exists, they can commit before its queued
     * changes are flushed; callers must write operation-specific values only
     * inside the transaction callback.
     */
    public <T> T transaction(UUID uuid, UserStorage expectedStorage, Map<String, DataValue> initialValues,
            SqlUserStorage.TransactionWork<T> work) {
        Objects.requireNonNull(expectedStorage, "expectedStorage");
        return transactionInternal(uuid, expectedStorage, initialValues, work);
    }

    private <T> T transactionInternal(UUID uuid, UserStorage expectedStorage, Map<String, DataValue> initialValues,
            SqlUserStorage.TransactionWork<T> work) {
        Objects.requireNonNull(uuid, "uuid");
        Objects.requireNonNull(initialValues, "initialValues");
        Objects.requireNonNull(work, "work");
        cacheOwner.requireBlockingAllowed();
        try {
            return userExclusiveAccess(uuid, () -> {
                if (expectedStorage != null && backend.storageType() != expectedStorage) {
                    throw new IllegalStateException("Cannot access " + expectedStorage
                            + " user storage while the shared runtime owns " + backend.storageType());
                }
                cacheOwner.beginRemoval(uuid);
                try {
                    if (cacheOwner.hasPendingChanges(uuid) && !initialValues.isEmpty()) {
                        // Existing queued changes may need a required column on
                        // first write. Establish only row prerequisites before
                        // their ordinary, independently durable cache flush.
                        backend.user(uuid).transaction(backend.storageType(), initialValues, scope -> null);
                    }
                    flushInternal(uuid);
                } catch (RuntimeException | Error failure) {
                    cacheOwner.cancelRemoval(uuid);
                    throw failure;
                }
                // SQL has committed. Cache retirement can fail, but reporting a
                // transaction failure here would invite a duplicate caller retry.
                T result;
                try {
                    result = backend.user(uuid).transaction(backend.storageType(), initialValues, work);
                } catch (RuntimeException | Error failure) {
                    cacheOwner.cancelRemoval(uuid);
                    throw failure;
                }
                try {
                    cacheOwner.remove(uuid);
                } catch (RuntimeException | Error failure) {
                    try {
                        cacheOwner.populate(uuid, SqlUserDataAccess.convert(readStorageRow(uuid)));
                    } catch (RuntimeException | Error recoveryFailure) {
                        failure.addSuppressed(recoveryFailure);
                    } finally {
                        try { cacheOwner.cancelRemoval(uuid); }
                        catch (RuntimeException | Error recoveryFailure) { failure.addSuppressed(recoveryFailure); }
                    }
                    try { cacheOwner.reportCommittedFailure(uuid, failure); }
                    catch (RuntimeException | Error reportingFailure) { failure.addSuppressed(reportingFailure); }
                }
                return result;
            });
        } finally { cacheOwner.dispatchNotifications(uuid); }
    }

    public void flushAll() {
		try { storageAccess(() -> {
            for (UUID uuid : Set.copyOf(cacheOwner.cachedUsers())) userAccess(uuid, () -> { flushInternal(uuid); return null; });
            return null;
		}); } finally { cacheOwner.dispatchAllNotifications(); }
    }

    /**
     * Run an explicitly requested native-storage maintenance operation while no
     * shared cache read, write, replacement, or shutdown operation can overlap
     * it. The caller supplies the storage-specific work; this runtime first
     * durably flushes and retires its cache generation so a provider change
     * cannot split queued updates across the old and replacement owners.
     */
    public void runStorageMaintenance(Runnable operation) {
        Objects.requireNonNull(operation, "operation");
        rejectReentrantTransition();
        cacheOwner.requireBlockingAllowed();
        lifecycle.writeLock().lock();
        try {
            requireOpen();
			cacheOwner.beginRetirement();
			try {
				flushAllInternal();
				cacheOwner.clearAfterFlush();
				operation.run();
			} catch (RuntimeException | Error failure) {
				cacheOwner.cancelRetirement();
				throw failure;
			}
		} finally {
			lifecycle.writeLock().unlock();
			cacheOwner.dispatchAllNotifications();
		}
    }

    private void flushAllInternal() { for (UUID uuid : Set.copyOf(cacheOwner.cachedUsers())) flushInternal(uuid); }

    public void replaceBackend(SqlUserBackend replacement) {
		replaceBackend(replacement, () -> {});
	}

	/** Legacy callback semantics: a throwing callback cancels retirement and retains the predecessor route. */
	public void replaceBackend(SqlUserBackend replacement, Runnable afterReplacement) {
		Objects.requireNonNull(afterReplacement, "afterReplacement");
		replaceBackendInternal(replacement, commit -> { afterReplacement.run(); commit.run(); },
				() -> {}, () -> false, false);
	}

	/** SDK paired cutover: prepare first, then commit both routes inside the publisher's admission transition. */
	public void replaceBackend(SqlUserBackend replacement, java.util.function.Consumer<Runnable> publishNative,
			Runnable afterCommit, java.util.function.BooleanSupplier nativePublished) {
		replaceBackendInternal(replacement, publishNative, afterCommit, nativePublished, true);
	}

	private void replaceBackendInternal(SqlUserBackend replacement, java.util.function.Consumer<Runnable> publishNative,
			Runnable afterCommit, java.util.function.BooleanSupplier nativePublished, boolean prepareBinding) {
		rejectReentrantTransition();
		cacheOwner.requireBlockingAllowed();
		Objects.requireNonNull(replacement, "replacement");
		Objects.requireNonNull(publishNative, "publishNative");
		Objects.requireNonNull(afterCommit, "afterCommit");
		Objects.requireNonNull(nativePublished, "nativePublished");
		boolean[] generationReplaced = { false };
		boolean publicationAttempted = false;
		BindingAdmission admission = new BindingAdmission(replacement);
		lifecycle.writeLock().lock();
		try {
			requireOpen();
			retryPendingBackendClose();
			if (replacement == backend) return;
			if (!replacement.isOpen()) throw new IllegalArgumentException("replacement backend is closed");
			cacheOwner.beginRetirement();
			SqlUserBackend previous = backend;
			Throwable publicationFailure = null;
			try {
				flushAllInternal();
				cacheOwner.clearAfterFlush();
				Runnable prepared = prepareBinding ? cacheOwner.prepareBackendBinding(replacement, admission) : null;
				boolean[] publicationOpen = { true }, commitRequested = { false };
				Throwable[] commitFailure = { null };
				Runnable bindRoute = () -> {
					if (prepared == null) cacheOwner.bindBackend(replacement);
					else prepared.run();
					backend = replacement;
					generationReplaced[0] = true;
				};
				Runnable commit = () -> {
					if (!lifecycle.isWriteLockedByCurrentThread() || !publicationOpen[0])
						throw new IllegalStateException("Prepared route commit is outside its publication writer");
					if (commitRequested[0]) throw new IllegalStateException("Shared route commit already requested");
					commitRequested[0] = true;
					if (prepared != null) {
						try { bindRoute.run(); }
						catch (RuntimeException | Error failure) {
							commitFailure[0] = failure;
							throw failure;
						}
					}
				};
				publicationAttempted = true;
				admission.phase = 1;
				try { publishNative.accept(commit); }
				finally { publicationOpen[0] = false; admission.phase = 2; }
				if (!commitRequested[0]) throw new IllegalStateException("Native publisher did not commit the shared route");
				// A publisher that swallowed the failure must not retire the predecessor below.
				if (commitFailure[0] != null)
					throw new IllegalStateException("Shared route commit failed", commitFailure[0]);
				// Existing extension hooks may block or fail. They retain writer
				// custody but never run inside the native publisher's short monitor.
				if (prepared == null) bindRoute.run();
				afterCommit.run();
			} catch (RuntimeException | Error failure) {
				publicationFailure = failure;
				if (!generationReplaced[0] && publicationAttempted && nativePublished.getAsBoolean()) {
					publicationUnconfirmed = true;
					retiring.set(true);
				} else if (!generationReplaced[0]) cacheOwner.cancelRetirement();
				throw failure;
			} finally {
				if (generationReplaced[0]) {
					try { previous.close(); }
					catch (RuntimeException | Error closeFailure) {
						pendingBackendClose = previous;
						if (publicationFailure != null && publicationFailure != closeFailure)
							publicationFailure.addSuppressed(closeFailure);
					}
				}
			}
		} finally {
			admission.phase = 2;
			if (generationReplaced[0] || publicationUnconfirmed) {
				try { cacheOwner.discardAllNotifications(); }
				finally { lifecycle.writeLock().unlock(); }
			} else {
				lifecycle.writeLock().unlock();
				cacheOwner.dispatchAllNotifications();
			}
		}
	}

    private void retryPendingBackendClose() {
        SqlUserBackend pending = pendingBackendClose;
        if (pending == null) return;
        pending.close();
        pendingBackendClose = null;
    }

    public void remove(UUID uuid) {
        Objects.requireNonNull(uuid, "uuid");
        cacheOwner.requireBlockingAllowed();
		try {
			userExclusiveAccess(uuid, () -> {
				cacheOwner.beginRemoval(uuid);
				try {
					flushInternal(uuid);
					backend.user(uuid).delete(backend.storageType());
					cacheOwner.remove(uuid);
				} catch (RuntimeException | Error failure) {
					cacheOwner.cancelRemoval(uuid);
					throw failure;
				}
				return null;
			});
		} finally { cacheOwner.dispatchNotifications(uuid); }
    }

    public SqlUserBackend backend() { return backend; }
    public boolean isClosed() { return closed; }
    public boolean isRetiring() { return retiring.get(); }

    /** Fence fresh admissions without closing owners or revoking admitted reentrant work. */
    public void retainForIncompleteShutdown() {
        incompleteShutdown = true;
        retiring.set(true);
    }

    /**
     * Save changes accepted before {@link #retainForIncompleteShutdown()}. The writer waits
     * for admitted work, including a running replacement, and leaves every owner open.
     */
    public CompletionStage<Void> flushRetainedAsync(Executor executor) {
        Objects.requireNonNull(executor, "executor");
        if (!incompleteShutdown) throw new IllegalStateException("Shared user runtime is not retained");
        CompletableFuture<Void> result = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    // An inline executor may still hold read admission, which cannot be upgraded.
                    rejectReentrantTransition();
                    cacheOwner.requireBlockingAllowed();
                    lifecycle.writeLock().lock();
                    try {
                        // An unconfirmed publication cannot prove which store should receive the changes.
                        if (publicationUnconfirmed) throw new IllegalStateException(
                                "Storage publication is unconfirmed; accepted changes were not saved");
                        if (!closed) flushAllInternal();
                    } finally { lifecycle.writeLock().unlock(); }
                    result.complete(null);
                } catch (Throwable failure) { result.completeExceptionally(failure); }
            });
        } catch (RuntimeException | Error failure) { result.completeExceptionally(failure); }
        return result.minimalCompletionStage();
    }

	/** Admit a native bulk operation for the life of its provider access. */
	public <T> T withStorageReadAdmission(Supplier<T> operation) {
		Objects.requireNonNull(operation, "operation");
		return storageAccess(operation);
	}

    public CompletionStage<Void> closeAsync(Executor executor) {
        Objects.requireNonNull(executor, "executor");
        rejectReentrantTransition();
        if (publicationUnconfirmed || incompleteShutdown) return CompletableFuture.failedFuture(
                new IllegalStateException("Storage publication is unconfirmed; retaining owners until restart"));
        CompletableFuture<Void> result;
        synchronized (closeLock) {
            if (closeAttempt != null && !closeAttempt.isCompletedExceptionally()) return closeAttempt.minimalCompletionStage();
            retiring.set(true);
            result = new CompletableFuture<>();
            closeAttempt = result;
        }
        try {
            executor.execute(() -> {
                try {
                    cacheOwner.requireBlockingAllowed();
                    lifecycle.writeLock().lock();
                    try {
                        if (publicationUnconfirmed || incompleteShutdown) throw new IllegalStateException(
                                "Storage publication is unconfirmed; retaining owners until restart");
                        if (!closed) {
							cacheOwner.beginRetirement();
                            flushAllInternal();
							cacheOwner.clearAfterFlush();
							cacheOwner.shutdown();
							retryPendingBackendClose();
							backend.close();
                            closed = true;
                        }
					} finally {
						// Disable is terminal even when its flush fails. These callbacks can
						// schedule UserDataChanged work after Bukkit has unloaded, so neither
						// a successful nor a failed final retirement may dispatch them.
						try { cacheOwner.discardAllNotifications(); }
						finally { lifecycle.writeLock().unlock(); }
					}
                    result.complete(null);
                } catch (Throwable failure) { result.completeExceptionally(failure); }
            });
        } catch (RuntimeException | Error failure) { result.completeExceptionally(failure); }
        return result.minimalCompletionStage();
    }

    @Override
    public void close() {
        if (closed) return;
        cacheOwner.requireBlockingAllowed();
        try { closeAsync(Runnable::run).toCompletableFuture().join(); }
        catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw failure;
        }
    }

    private <T> T access(Supplier<T> operation) {
        boolean admitted = lifecycle.getReadHoldCount() > 0 || lifecycle.isWriteLockedByCurrentThread();
        if (!admitted) requireOpen();
        lifecycle.readLock().lock();
        try {
            if (!admitted) requireOpen();
            return operation.get();
        } finally { lifecycle.readLock().unlock(); }
    }

    private <T> T storageAccess(Supplier<T> operation) { cacheOwner.requireBlockingAllowed(); return access(operation); }

    private <T> T userAccess(UUID uuid, Supplier<T> operation) {
        return access(() -> withUserLock(uuid, false, operation));
    }

    private <T> T storageUserAccess(UUID uuid, Supplier<T> operation) { cacheOwner.requireBlockingAllowed(); return userAccess(uuid, operation); }

    private <T> T userExclusiveAccess(UUID uuid, Supplier<T> operation) {
        return access(() -> withUserLock(uuid, true, operation));
    }

    private <T> T withUserLock(UUID uuid, boolean exclusive, Supplier<T> operation) {
        UserLockCell cell = userLocks.compute(uuid, (ignored, current) -> {
            UserLockCell selected = current == null ? new UserLockCell() : current;
            selected.references++;
            return selected;
        });
        Lock lock = exclusive ? cell.lock.writeLock() : cell.lock.readLock();
        lock.lock();
        try {
            return operation.get();
        } finally {
            lock.unlock();
            userLocks.compute(uuid, (ignored, current) -> {
                if (current != cell) throw new IllegalStateException("User lock cell changed while admitted");
                if (--cell.references < 0) throw new IllegalStateException("User lock reference count underflow");
                return cell.references == 0 ? null : cell;
            });
        }
    }

    private void rejectReentrantTransition() {
        if (lifecycle.getReadHoldCount() > 0 || lifecycle.isWriteLockedByCurrentThread()) throw new IllegalStateException("Cannot replace or close the user runtime from an active user callback");
    }

    private List<Column> readStorageRow(UUID uuid) { return backend.user(uuid).readRow(backend.storageType()); }

    private DataValue find(List<Column> row, String key, DataValue defaultValue) {
        if (row != null) for (Column column : row) if (column.getName().equals(key)) return column.getValue() == null ? defaultValue : column.getValue();
        return defaultValue;
    }

    private void requireOpen() {
        if (retiring.get()) throw new IllegalStateException("Shared user data runtime is retiring or closed");
        if (!backend.isOpen()) throw new IllegalStateException("SQL user backend is closed");
    }
}
