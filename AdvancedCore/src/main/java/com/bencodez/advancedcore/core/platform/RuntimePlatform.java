package com.bencodez.advancedcore.core.platform;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.LongSupplier;

/** Supplies existing executor owners and platform cleanup without exposing game APIs. */
public interface RuntimePlatform {
    /** Actual producer drain is distinct from permission to perform platform cleanup. */
    record ProducerShutdown(CompletionStage<Void> quiescence, boolean cleanupPermitted) {
        public ProducerShutdown { Objects.requireNonNull(quiescence, "quiescence"); }
    }

    /** Optional storage-operation capability; old platform implementations keep their lifecycle. */
    default ProducerShutdown producerShutdown() {
        return new ProducerShutdown(CompletableFuture.completedStage(null), true);
    }

    /** One shared monotonic remaining-time budget, measured from entry into disable. */
    default void beginShutdown(LongSupplier remainingNanos) { }

    /** Independent overflow preparation must run even when producer cleanup is forbidden. */
    default void prepareOverflowShutdown() { }

    record Cleanup(String name, Runnable action) {
        public Cleanup {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(action, "action");
        }
    }

    ScheduledExecutorService getTimer();
	/** Separate manager worker that executes shared user-storage retirement, if present. */
	default ScheduledExecutorService getUserStorageTimer() { return null; }
    ScheduledExecutorService getLoginTimer();
    ScheduledExecutorService getInventoryTimer();
    ScheduledExecutorService getTimeTimer();
    List<Cleanup> beforeExecutorShutdown();

    /**
     * Completion of asynchronous pre-shutdown work started by
     * {@link #beforeExecutorShutdown()}. Implementations must keep blocking work
     * off server threads and expose its completion here so executor retirement
     * cannot overtake it.
     */
	default CompletionStage<Void> beforeExecutorShutdownCompletion() {
		return CompletableFuture.completedFuture(null);
	}

	/**
	 * Whether the current lifecycle caller may wait a bounded time for pre-shutdown
	 * work. Bukkit's disable thread must leave database retirement to its worker.
	 */
	default boolean canBlockForPreExecutorShutdown() { return true; }

	/**
	 * Consumer preparation and final-task admission that must settle before the storage worker can stop.
	 * A watchdog may report a timeout while this stage is pending, but must retain
	 * storage admission and the native provider for its eventual final checkpoint.
	 * The default has no separate preparation phase.
	 */
	default CompletionStage<Void> storageRetirementPreparationCompletion() {
		return CompletableFuture.completedFuture(null);
	}

	/**
	 * Actual accepted native-storage retirement, or {@code null} when no such task
	 * has been admitted. An incomplete stage retains its daemon storage worker and
	 * provider until it settles, even after the caller's deadline. A pending time
	 * transition or consumer hook alone is not native-task admission.
	 */
	default CompletionStage<Void> admittedStorageRetirementCompletion() { return null; }

	/** Watchdog grace capped by the disable deadline; pending preparation retains its durable owner. */
	default long deferredShutdownTimeoutMillis() { return 5_000; }

	/**
	 * Keeps the time executor alive while an admitted time transition is draining.
	 * This applies only to a non-blocking lifecycle path; the completion stage
	 * above remains the ordering boundary for storage retirement.
	 */
	default boolean holdTimeTimerUntilPreExecutorShutdownCompletion() { return false; }

	/** Called immediately before a watchdog forcibly interrupts the time worker. */
	default void beforeForcedTimeTimerShutdown() { }

	/** Called on the lifecycle thread before platform teardown while time work drains. */
	default void beforeDeferredPlatformCleanup() { }

    List<Cleanup> afterExecutorGrace();

	/** Terminal cleanup that must run only after the storage executor has retired. */
	default List<Cleanup> afterStorageExecutorShutdown() { return List.of(); }

    List<Cleanup> afterExecutorShutdown();
    void info(String message);
    void cleanupFailed(String component, Throwable failure);
}
