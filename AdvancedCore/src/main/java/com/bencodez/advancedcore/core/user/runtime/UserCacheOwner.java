package com.bencodez.advancedcore.core.user.runtime;

import java.util.HashMap;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.core.user.storage.SqlUserStorage;
import com.bencodez.advancedcore.core.user.storage.sql.SqlUserBackend;
import com.bencodez.simpleapi.sql.data.DataValue;

/** Port for the existing cache/queue owner. No parallel cache is allocated. */
public interface UserCacheOwner {
    default SharedUserDataRuntime.StorageAdmission storageAdmission() { return null; }
    boolean isCached(UUID uuid);
    /** True when a cached user has queued values that need a pre-transaction flush. */
    default boolean hasPendingChanges(UUID uuid) { return false; }
    DataValue getIfPresent(UUID uuid, String key);
    void populate(UUID uuid, HashMap<String, DataValue> values);

    interface PopulationToken {}

    default PopulationToken beginPopulation(UUID uuid) { return null; }

    default HashMap<String, DataValue> completePopulation(UUID uuid, HashMap<String, DataValue> values,
            PopulationToken token) {
        populate(uuid, values);
        return values;
    }

    void queueChange(UUID uuid, String key, DataValue value);
    void flush(UUID uuid, SqlUserStorage storage);

    default void flush(UUID uuid, UserStorage type, SqlUserStorage storage) { flush(uuid, storage); }

    default void bindFlushGate(Consumer<Runnable> gate) {}
    default void bindUserGate(BiConsumer<UUID, Runnable> gate) {}
    default void bindBackend(SqlUserBackend backend) {}

    /**
     * Optional paired-publication preparation. A prepared commit must not call
     * consumer code or allocate routes; use admission.preparedCommit to fence its
     * writer, single invocation and publication lifetime. Null preserves legacy binding, executed
     * after the native publisher returns while the storage writer is still held.
     */
    default Runnable prepareBackendBinding(SqlUserBackend backend, SharedUserDataRuntime.BindingAdmission admission) { return null; }


    default void bindLifecycle(SqlUserBackend backend, Consumer<Runnable> gate) {
        bindFlushGate(gate);
        bindBackend(backend);
    }

    /** Publish the global and per-user lifecycle routes as one logical binding. */
    default void bindLifecycle(SqlUserBackend backend, Consumer<Runnable> gate,
            BiConsumer<UUID, Runnable> userGate) {
        bindUserGate(userGate);
        bindLifecycle(backend, gate);
    }

    /** Also supplies exclusive per-user admission for legacy cache removal. */
    default void bindLifecycle(SqlUserBackend backend, Consumer<Runnable> gate,
            BiConsumer<UUID, Runnable> userGate, BiConsumer<UUID, Runnable> exclusiveUserGate) {
        bindLifecycle(backend, gate, userGate);
    }

    default void requireBlockingAllowed() {}

	/** Deliver callbacks accumulated by a flush after its user admission is released. */
    default void dispatchNotifications(UUID uuid) {}

    /** Record a cache failure after SQL has committed without making it retryable. */
    default void reportCommittedFailure(UUID uuid, Throwable failure) {}

	/** Deliver callbacks accumulated by a lifecycle-wide flush after all admission is released. */
	default void dispatchAllNotifications() {}

	/** Discard callbacks after terminal shutdown; unloaded consumers must not be invoked. */
	default void discardAllNotifications() {}

    Set<UUID> cachedUsers();
	/** Fence direct cache publishers before an exclusive delete begins. */
	default void beginRemoval(UUID uuid) {}
	/** Reopen a cache when its exclusive delete did not complete. */
	default void cancelRemoval(UUID uuid) {}
	/** Fence direct publishers across a runtime-wide flush and retirement. */
	default void beginRetirement() {}
	/** Reopen caches when a runtime-wide transition aborts before retirement. */
	default void cancelRetirement() {}
    void remove(UUID uuid);
    void clearAfterFlush();
    void shutdown();
}
