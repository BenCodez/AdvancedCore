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
import java.util.function.Function;
import java.util.function.BooleanSupplier;

import java.util.function.Supplier;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.AdvancedCorePlugin.UserStorageOwner;
import com.bencodez.advancedcore.api.user.UserManager;
import com.bencodez.advancedcore.api.user.usercache.UserDataManager;
import com.bencodez.advancedcore.core.platform.RuntimePlatform.ProducerShutdown;

import com.bencodez.advancedcore.api.user.UserDataFetchMode;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.core.user.storage.SqlUserDataAccess;
import com.bencodez.advancedcore.core.user.storage.SqlUserStorage;
import com.bencodez.advancedcore.core.user.storage.sql.SqlUserBackend;
import com.bencodez.simpleapi.sql.Column;
import com.bencodez.simpleapi.sql.data.DataValue;

/** Coordinates one existing cache/queue and its SQL provider; storage work runs on a worker. */
public final class SharedUserDataRuntime implements AutoCloseable {
    /** Storage-only admission shared by all runtime generations of one embedding plugin. */
    public static final class StorageAdmission {
        private final Object authority;
        private Object eligibleProvider;
        private Binding knownBinding;
        private ProducerShutdown shutdown;
        private int leases;
        /** Removed transitions still own their synchronous restoration settlement. */
        private int retirementSettlements;
        private boolean rootsClosed, nativeUnconfirmed, terminalClosed;
        private Transition transition;
        private final CompletableFuture<Void> drain = new CompletableFuture<>();

        public StorageAdmission(Object authority) { this.authority = Objects.requireNonNull(authority); }
        /** Unforgeable metadata for one concrete SDK manager/runtime/backend generation. */
        private record Binding(StorageAdmission cohort, AdvancedCorePlugin plugin, UserManager parent,
                UserDataManager manager, SharedUserDataRuntime runtime, SqlUserBackend backend, UserStorageOwner owner) {
            private boolean current(SharedUserDataRuntime expected) {
                return runtime == expected && plugin.isSharedStorageManager(parent, manager, cohort)
                        && manager.matchesSharedOperationBinding(runtime, backend, owner);
            }
        }

        public synchronized boolean bind(Object proof, AdvancedCorePlugin plugin, UserManager parent,
                UserDataManager manager, SharedUserDataRuntime runtime, UserStorageOwner owner) {
            if (proof != authority) throw new IllegalArgumentException("Invalid storage authority");
            if (rootsClosed || nativeUnconfirmed || runtime == null || runtime.admission != this || owner == null
                    || owner.storageType() != UserStorage.MYSQL || owner.mysql() != eligibleProvider
                    || !plugin.isSharedStorageManager(parent, manager, this)
                    || !manager.matchesSharedOperationBinding(runtime, runtime.backend, owner)) return false;
            if (transition != null && !transition.ownedBy(runtime) && !transition.ownedBy(null)) return false;
            if (knownBinding == null || knownBinding.runtime != runtime || knownBinding.manager != manager
                    || knownBinding.backend != runtime.backend || knownBinding.owner != owner)
                knownBinding = new Binding(this, plugin, parent, manager, runtime, runtime.backend, owner);
            return true;
        }
        public synchronized void clearBinding(Object proof) {
            if (proof != authority) throw new IllegalArgumentException("Invalid storage authority");
            knownBinding = null;
        }


        /** Only the embedding plugin's private proof may restore managed-provider eligibility. */
        public synchronized void managedProvider(Object proof, Object provider) {
            if (proof != authority) throw new IllegalArgumentException("Invalid storage authority");
            eligibleProvider = provider;
            knownBinding = null;
        }

        private synchronized OperationLease claim(SharedUserDataRuntime runtime, UserStorageOwner expectedOwner, UserDataManager requester) {
            Binding binding = knownBinding;
            if (rootsClosed || nativeUnconfirmed || transition != null || leases == 64 || binding == null
                    || (requester != null && binding.manager != requester)
                    || binding.owner != expectedOwner || eligibleProvider != binding.owner.mysql() || !binding.current(runtime)) return null;
            leases++;
            return runtime.new OperationLease(binding.owner);
        }

        public synchronized Transition reserve(SharedUserDataRuntime runtime) {
            return reserve(runtime, false);
        }
        public synchronized Transition reserveClose(SharedUserDataRuntime runtime) {
            return reserve(runtime, true);
        }
        /** Internal manager custody; the private completion identity authorizes metadata restoration only. */
        public synchronized Transition reserveClose(SharedUserDataRuntime runtime, UserDataManager manager,
                CompletionStage<Void> completion) {
            Objects.requireNonNull(manager, "manager");
            Objects.requireNonNull(completion, "completion");
            Transition reserved = reserve(runtime, true);
            reserved.retirementManager = manager;
            reserved.managerCompletion = completion;
            return reserved;
        }
        private Transition reserve(SharedUserDataRuntime runtime, boolean closing) {
            if (runtime != null && runtime.storageAdmission() != this)
                throw new IllegalArgumentException("Runtime belongs to another storage coordinator");
            if ((rootsClosed && !(closing && lifecycleCloseAllowed())) || transition != null)
                throw new IllegalStateException("Storage transition unavailable");
            transition = new Transition(runtime, leases == 0);
            transition.closing = closing;
            return transition;
        }
        public synchronized void shutdownDecision(Object proof, ProducerShutdown decision) {
            if (proof != authority) throw new IllegalArgumentException("Invalid storage authority");
            if (shutdown != null && shutdown != decision) throw new IllegalStateException("Shutdown decision already installed");
            shutdown = Objects.requireNonNull(decision, "decision");
        }
        private boolean lifecycleCloseAllowed() {
            return rootsClosed && !terminalClosed && shutdown != null && shutdown.cleanupPermitted();
        }

        /** Close the old generation only after actual native/platform/executor completion. */
        public synchronized void finishShutdown(Object proof) {
            if (proof != authority) throw new IllegalArgumentException("Invalid storage authority");
            if (terminalClosed) return;
            if (!lifecycleCloseAllowed() || nativeUnconfirmed || leases != 0 || transition != null || retirementSettlements != 0)
                throw new IllegalStateException("Storage generation has not retired normally");
            terminalClosed = true;
        }

        public synchronized boolean nativeStateConfirmed() { return !nativeUnconfirmed; }
        public synchronized boolean isStopping() { return rootsClosed; }

        /** SDK setter participates without holding this monitor over provider I/O. */
        public void nativeMutation(Object proof, Supplier<?> closingProvider, Runnable mutation) {
            nativeChange(proof, closingProvider, true, mutation);
        }
        public void nativeSetup(Object proof, Runnable setup) {
            nativeChange(proof, () -> null, false, setup);
        }
        private void nativeChange(Object proof, Supplier<?> closingProvider, boolean closing, Runnable mutation) {
            Transition scope;
            boolean borrowed;
            synchronized (this) {
                if (proof != authority) throw new IllegalArgumentException("Invalid storage authority");
                scope = transition;
                borrowed = scope != null && !scope.retired && !scope.actorExited && !scope.cancelled
                        && scope.thread == Thread.currentThread() && (scope.runtime == null || scope.runtime.lifecycle.isWriteLockedByCurrentThread());
            }
            if (!borrowed) {
                scope = reserve(null);
                try { scope.enter(null); }
                catch (RuntimeException | Error failure) { scope.abort(); throw failure; }
            }
            Object retiredProvider = null;
            try {
                retiredProvider = closingProvider.get();
                if (closing) synchronized (this) {
                    eligibleProvider = null;
                    knownBinding = null;
                    if (retiredProvider != null && retiredProvider == scope.preservedProvider)
                        scope.preservedProviderClosed = true;
                }
                mutation.run();
            } catch (RuntimeException | Error failure) {
                if (closing && retiredProvider != null) synchronized (this) { nativeUnconfirmed = true; }
                throw failure;
            } finally { if (!borrowed) scope.close(); }
        }
        /** A maintenance writer can restore only its original, never-closed provider. */
        public synchronized void restoreProvider(Object proof, Object provider) {
            if (proof != authority) throw new IllegalArgumentException("Invalid storage authority");
            Transition scope = transition;
            eligibleProvider = scope != null && scope.thread == Thread.currentThread()
                    && !scope.retired && !scope.actorExited && scope.runtime != null
                    && scope.runtime.lifecycle.isWriteLockedByCurrentThread() && !nativeUnconfirmed
                    && provider == scope.preservedProvider && !scope.preservedProviderClosed ? provider : null;
            knownBinding = eligibleProvider == null ? null : scope.preservedBinding;
        }

        /** Metadata only; cancellation and observer notification run later, outside lifecycle locks. */
        public synchronized void closeRoots(Object proof) {
            if (proof != authority) throw new IllegalArgumentException("Invalid storage authority");
            rootsClosed = true;
        }

        /** Close fresh roots; actual custody is retained until all actors leave. */
        public CompletionStage<Void> stop(Object proof) {
            Transition queued;
            boolean settled;
            synchronized (this) {
                if (proof != authority) throw new IllegalArgumentException("Invalid storage authority");
                rootsClosed = true;
                queued = transition != null && transition.thread == null
                        && !(transition.closing && lifecycleCloseAllowed()) ? transition : null;
                settled = leases == 0 && transition == null && retirementSettlements == 0;
            }
            if (queued != null) queued.abortForShutdown();
            if (settled) drain.complete(null);
            if (drain.isDone()) return drain.minimalCompletionStage();
            return drain.thenApplyAsync(ignored -> (Void) null).minimalCompletionStage();
        }

        /** Actual producer settlement, independent of public observation delivery. */
        public boolean hasQuiesced() { return drain.isDone() && !drain.isCompletedExceptionally(); }

        private void releaseLease() {
            Transition waiting;
            boolean settled;
            synchronized (this) {
                if (--leases < 0) throw new IllegalStateException("Storage custody underflow");
                waiting = leases == 0 ? transition : null;
                settled = rootsClosed && leases == 0 && transition == null && retirementSettlements == 0;
            }
            if (waiting != null) waiting.ready.complete(null);
            if (settled) drain.complete(null);
        }

        /** One-shot reservation. Readiness is not permission to run a stale or retired task. */
        public final class Transition implements AutoCloseable {
            private final SharedUserDataRuntime runtime;
            private final boolean preservedRetiring;
            private final Object preservedProvider;
            private final Binding preservedBinding;
            private boolean preservedProviderClosed;
            private final CompletableFuture<Void> ready = new CompletableFuture<>();
            private Thread thread;
            private boolean retired, closing, cancelled, actorExited, submitted;
            private int dispatching;
            private UserDataManager retirementManager;
            private CompletionStage<Void> managerCompletion;
            private final CompletableFuture<Boolean> retirement = new CompletableFuture<>();
            private final CompletableFuture<Void> closeResult = new CompletableFuture<>();
            private volatile Throwable closeActorFailure;
            private final java.util.concurrent.atomic.AtomicReference<Throwable> closeDispatchFailure =
                    new java.util.concurrent.atomic.AtomicReference<>();
            private Transition(SharedUserDataRuntime runtime, boolean immediate) {
                this.runtime = runtime;
                preservedRetiring = runtime != null && runtime.retiring.get();
                preservedProvider = eligibleProvider;
                preservedBinding = knownBinding;
                if (immediate) ready.complete(null);
            }
            public CompletionStage<Void> readiness() { return ready.minimalCompletionStage(); }
            /** Pending observations cannot run dependents on the retiring actor. */
            public CompletionStage<Boolean> retirement() {
                if (retirement.isDone()) return retirement.minimalCompletionStage();
                return retirement.thenApplyAsync(aborted -> aborted).minimalCompletionStage();
            }
            private void enter(SharedUserDataRuntime expected) {
                synchronized (StorageAdmission.this) {
                    if (runtime != expected || retired || cancelled || transition != this || thread != null
                            || (rootsClosed && !(closing && lifecycleCloseAllowed())) || leases != 0)
                        throw new IllegalStateException("Storage reservation is not enterable");
                    thread = Thread.currentThread();
                }
            }
            private boolean ownedBy(SharedUserDataRuntime expected) {
                synchronized (StorageAdmission.this) {
                    return !retired && !actorExited && !cancelled && runtime == expected && thread == Thread.currentThread();
                }
            }
            private void abortForShutdown() {
                synchronized (StorageAdmission.this) {
                    if (retired || actorExited || thread != null) return;
                    cancelled = true;
                    if (closing && runtime != null && !runtime.closed && !runtime.incompleteShutdown
                            && !runtime.publicationUnconfirmed) runtime.retiring.set(preservedRetiring);
                }
                settleRetirement();
            }
            public void abort() { retire(false); }
            @Override public void close() { retire(true); }
            private void retire(boolean entered) {
                synchronized (StorageAdmission.this) {
                    if (retired || actorExited) return;
                    if (entered ? thread != Thread.currentThread() : thread != null)
                        throw new IllegalStateException("Only the actual storage actor may retire its reservation");
                    if (entered) actorExited = true;
                    else cancelled = true;
                }
                settleRetirement();
            }
            private void settleRetirement() {
                boolean settled, aborted;
                synchronized (StorageAdmission.this) {
                    if (retired || dispatching != 0 || !(actorExited || (cancelled && thread == null))) return;
                    retired = true;
                    aborted = cancelled && thread == null;
                    if (transition == this) transition = null;
                    retirementSettlements++;
                }
                try {
                    if (aborted && retirementManager != null)
                        retirementManager.restoreSharedRuntimeAfterRevocation(runtime, managerCompletion);
                } finally {
                    synchronized (StorageAdmission.this) {
                        retirementSettlements--;
                        settled = rootsClosed && leases == 0 && transition == null && retirementSettlements == 0;
                    }
                    if (settled) drain.complete(null);
                }
                // Public outcomes are outside actual restoration/drain custody.
                Runnable notifyReady = () -> {
                    if (!ready.isDone()) ready.completeExceptionally(new IllegalStateException("Storage reservation retired"));
                };
                if (isStopping()) {
                    CompletableFuture.runAsync(notifyReady);
                    CompletableFuture.runAsync(() -> retirement.complete(aborted));
                } else {
                    notifyReady.run();
                    retirement.complete(aborted);
                }
                if (closing) publishCloseResult(aborted);
            }
            private void publishCloseResult(boolean aborted) {
                Throwable failure = closeDispatchFailure.get();
                Throwable actorFailure = closeActorFailure;
                if (failure == null) failure = actorFailure;
                else if (actorFailure != null && actorFailure != failure) failure.addSuppressed(actorFailure);
                if (failure == null && aborted) failure = new IllegalStateException("Storage reservation retired");
                if (failure == null) closeResult.complete(null);
                else closeResult.completeExceptionally(failure);
            }
            private void dispatchStorage(Consumer<Runnable> dispatcher, Runnable actor) {
                synchronized (StorageAdmission.this) {
                    if (retired || cancelled || (rootsClosed && !(closing && lifecycleCloseAllowed())))
                        throw new IllegalStateException("Storage dispatch admission is closed");
                    // Preserve queued-close write fencing, ordered with shutdown revocation.
                    if (closing && runtime != null) runtime.retiring.set(true);
                    dispatching++;
                }
                try { dispatcher.accept(actor); }
                catch (RuntimeException | Error failure) {
                    if (closing) closeDispatchFailure.compareAndSet(null, failure);
                    throw failure;
                } finally {
                    synchronized (StorageAdmission.this) { dispatching--; }
                    settleRetirement();
                }
            }
            private void claimDispatch(boolean forClose) {
                synchronized (StorageAdmission.this) {
                    if (closing != forClose || submitted || retired || cancelled)
                        throw new IllegalStateException("Storage reservation dispatch is expired or already claimed");
                    submitted = true;
                }
            }
            public void dispatchReplacement(Consumer<Runnable> dispatcher, Runnable actor) {
                claimDispatch(false);
                dispatchStorage(dispatcher, actor);
            }
            /** Captures native cleanup in the same actor as runtime retirement. */
            public CompletionStage<Void> closeRuntime(Executor executor, Runnable nativeCleanup) {
                var observed = new CompletableFuture<Void>();
                closeRuntimeInternal(executor, Objects.requireNonNull(nativeCleanup, "nativeCleanup")).whenComplete((ignored, failure) -> {
                    Runnable publish = () -> {
                        if (failure == null) observed.complete(null);
                        else observed.completeExceptionally(failure);
                    };
                    if (isStopping()) CompletableFuture.runAsync(publish);
                    else publish.run();
                });
                return observed.minimalCompletionStage();
            }
            private CompletionStage<Void> closeRuntime(Executor executor) {
                return closeRuntimeInternal(executor, null);
            }
            private CompletionStage<Void> closeRuntimeInternal(Executor executor, Runnable nativeCleanup) {
                Objects.requireNonNull(executor, "executor");
                if (runtime == null) return CompletableFuture.failedStage(
                        new IllegalStateException("Runtime retirement requires a captured runtime"));
                try { claimDispatch(true); }
                catch (RuntimeException failure) { return CompletableFuture.failedStage(failure); }

                ready.whenComplete((ignored, notReady) -> {
                    if (notReady != null) { closeActorFailure = notReady; return; }
                    try {
                        dispatchStorage(executor::execute, () -> {
                            Throwable failure = null;
                            boolean entered = false, nativeStarted = false;
                            try {
                                enter(runtime);
                                entered = true;
                                synchronized (StorageAdmission.this) {
                                    if (knownBinding != null && knownBinding.runtime == runtime) knownBinding = null;
                                }
                                runtime.requestClose(Runnable::run, false).toCompletableFuture().join();
                                if (nativeCleanup != null) {
                                    synchronized (StorageAdmission.this) { eligibleProvider = null; knownBinding = null; }
                                    nativeStarted = true;
                                    nativeCleanup.run();
                                }
                            } catch (Throwable thrown) {
                                failure = thrown;
                                if (nativeStarted || runtime.backendCloseStarted && !runtime.closed)
                                    synchronized (StorageAdmission.this) { nativeUnconfirmed = true; }
                            } finally {
                                closeActorFailure = failure;
                                if (entered) close();
                            }
                        });
                    } catch (RuntimeException | Error failure) {
                        closeDispatchFailure.compareAndSet(null, failure);
                        boolean queued;
                        synchronized (StorageAdmission.this) { queued = thread == null; }
                        if (queued) abort();
                    }
                });
                return closeResult.minimalCompletionStage();
            }

            public void replace(SqlUserBackend replacement, Runnable publish) {
                if (closing || runtime == null) throw new IllegalStateException("Not a captured replacement reservation");
                enter(runtime);
                try { runtime.replaceBackend(replacement, publish); }
                finally { close(); }
            }
            public void replace(SqlUserBackend replacement, Consumer<Runnable> publish, Runnable after,
                    BooleanSupplier committed) {
                if (closing || runtime == null) throw new IllegalStateException("Not a captured replacement reservation");
                enter(runtime);
                try { runtime.replaceBackend(replacement, publish, after, committed); }
                finally { close(); }
            }
        }
    }

    /** Captured producer custody; observers never own settlement. */
    public final class OperationLease {
        private final UserStorageOwner owner;
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private int frames;
        private boolean settling, retired;
        private Throwable failure;
        private OperationLease(UserStorageOwner owner) { this.owner = owner; }
        public UserStorageOwner owner() { return owner; }
        public CompletionStage<Void> completion() { return completion.minimalCompletionStage(); }
        public void settle(Throwable failure) {
            synchronized (admission) {
                if (settling) return;
                settling = true;
                this.failure = failure;
            }
            retireIfReady();
        }
        private void retireIfReady() {
            synchronized (admission) {
                if (!settling || frames != 0 || retired) return;
                retired = true;
            }
            admission.releaseLease();
            if (failure == null) completion.complete(null);
            else completion.completeExceptionally(failure);
        }
        public <T> T withOwner(Function<UserStorageOwner, T> work) {
            Objects.requireNonNull(work, "work");
            cacheOwner.requireBlockingAllowed();
            synchronized (admission) {
                if (settling || frames == 64) throw new IllegalStateException("Storage operation is settled or busy");
                frames++;
            }
            lifecycle.readLock().lock();
            try { return work.apply(owner); }
            finally {
                lifecycle.readLock().unlock();
                synchronized (admission) { frames--; }
                retireIfReady();
            }
        }
    }

    /** Runtime-scoped acquisition; manager entry points additionally prove their requester. */
    public OperationLease tryBeginOperation(UserStorageOwner expectedOwner) {
        return tryBeginOperation(expectedOwner, null);
    }

    /** Manager-scoped admission also proves the requesting manager's registration. */
    public OperationLease tryBeginOperation(UserStorageOwner expectedOwner, UserDataManager requester) {
        if (!lifecycle.readLock().tryLock()) return null;
        try {
            if (closed || retiring.get()) return null;
            return admission.claim(this, expectedOwner, requester);
        } finally { lifecycle.readLock().unlock(); }
    }

    public StorageAdmission storageAdmission() { return admission; }
    private StorageAdmission.Transition immediateTransition() {
        StorageAdmission.Transition current;
        synchronized (admission) { current = admission.transition; }
        if (current != null && current.ownedBy(this)) return null;
        var scope = admission.reserve(this);
        try { scope.enter(this); return scope; }
        catch (RuntimeException | Error failure) { scope.abort(); throw failure; }
    }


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
    private volatile boolean backendCloseStarted;
    private final StorageAdmission admission;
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
    private CompletionStage<Void> closeRequest;

    public SharedUserDataRuntime(SqlUserBackend backend, UserCacheOwner cacheOwner) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.cacheOwner = Objects.requireNonNull(cacheOwner, "cacheOwner");
        StorageAdmission shared = cacheOwner.storageAdmission();
        admission = shared == null ? new StorageAdmission(new Object()) : shared;
        Consumer<Runnable> lifecycleGate = batch -> storageAccess(() -> { batch.run(); return null; });
        BiConsumer<UUID, Runnable> perUserGate = (uuid, batch) -> userAccess(uuid, () -> { batch.run(); return null; });
        BiConsumer<UUID, Runnable> exclusiveUserGate = (uuid, batch) -> userExclusiveAccess(uuid, () -> { batch.run(); return null; });
        StorageAdmission.Transition bootstrap = immediateTransition();
        try { cacheOwner.bindLifecycle(backend, lifecycleGate, perUserGate, exclusiveUserGate); }
        finally { if (bootstrap != null) bootstrap.close(); }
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
        StorageAdmission.Transition scope = immediateTransition();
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
            try { cacheOwner.dispatchAllNotifications(); }
            finally { if (scope != null) scope.close(); }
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
        StorageAdmission.Transition scope = immediateTransition();
        try { replaceBackendReserved(replacement, publishNative, afterCommit, nativePublished, prepareBinding); }
        finally { if (scope != null) scope.close(); }
    }

    private void replaceBackendReserved(SqlUserBackend replacement, Consumer<Runnable> publishNative,
            Runnable afterCommit, BooleanSupplier nativePublished, boolean prepareBinding) {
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
        try { pending.close(); }
        catch (RuntimeException | Error failure) {
            synchronized (admission) { admission.nativeUnconfirmed = true; }
            throw failure;
        }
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
        synchronized (admission) {
            incompleteShutdown = true;
            retiring.set(true);
        }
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
        var observed = new CompletableFuture<Void>();
        requestClose(executor, false).whenComplete((ignored, failure) -> {
            Runnable publish = () -> {
                if (failure == null) observed.complete(null);
                else observed.completeExceptionally(failure);
            };
            if (admission.isStopping()) CompletableFuture.runAsync(publish);
            else publish.run();
        });
        return observed.minimalCompletionStage();
    }

    private CompletionStage<Void> requestClose(Executor executor, boolean synchronous) {
        Objects.requireNonNull(executor, "executor");
        rejectReentrantTransition();
        if (publicationUnconfirmed || incompleteShutdown) return CompletableFuture.failedStage(
                new IllegalStateException("Storage publication is unconfirmed; retaining owners until restart"));
        StorageAdmission.Transition current;
        synchronized (admission) { current = admission.transition; }
        if (current != null && current.ownedBy(this)) return closeAsyncUnderReservation(executor);
        StorageAdmission.Transition scope;
        CompletableFuture<Void> result;
        synchronized (closeLock) {
            synchronized (admission) {
                if (closed) return CompletableFuture.completedStage(null);
                if (synchronous && admission.leases != 0) return CompletableFuture.failedStage(
                        new IllegalStateException("Storage operation is still admitted"));
                if (closeRequest != null && !closeRequest.toCompletableFuture().isCompletedExceptionally()) return closeRequest;
                try { scope = admission.reserveClose(this); }
                catch (RuntimeException failure) { return CompletableFuture.failedStage(failure); }
                result = new CompletableFuture<>();
                closeRequest = result.minimalCompletionStage();
            }
        }
        scope.readiness().whenComplete((ready, rejected) -> {
            if (rejected != null) { result.completeExceptionally(rejected); return; }
            scope.closeRuntime(executor).whenComplete((ignored, failure) -> {
                if (failure == null) result.complete(null);
                else result.completeExceptionally(failure);
            });
        });
        return result.minimalCompletionStage();
    }

    private CompletionStage<Void> closeAsyncUnderReservation(Executor executor) {
        Objects.requireNonNull(executor, "executor");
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
                            backendCloseStarted = true;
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
        try { requestClose(Runnable::run, true).toCompletableFuture().join(); }
        catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw failure;
        }
    }

    private <T> T access(Supplier<T> operation) {
        boolean admitted = lifecycle.getReadHoldCount() > 0 || lifecycle.isWriteLockedByCurrentThread();
        if (!admitted) requireFreshAdmission();
        lifecycle.readLock().lock();
        try {
            if (!admitted) requireFreshAdmission();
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

    private void requireFreshAdmission() {
        synchronized (admission) {
            if (admission.terminalClosed || (admission.shutdown != null && !admission.shutdown.cleanupPermitted()))
                throw new IllegalStateException("Storage producer admission is closed");
        }
        requireOpen();
    }

    private void requireOpen() {
        if (retiring.get()) throw new IllegalStateException("Shared user data runtime is retiring or closed");
        if (!backend.isOpen()) throw new IllegalStateException("SQL user backend is closed");
    }
}
