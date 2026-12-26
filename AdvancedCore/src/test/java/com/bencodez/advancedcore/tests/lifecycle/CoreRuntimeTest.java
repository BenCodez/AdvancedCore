package com.bencodez.advancedcore.tests.lifecycle;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.bencodez.advancedcore.AdvancedCoreConfigOptions;
import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.item.FullInventoryHandler;
import com.bencodez.advancedcore.api.time.TimeChecker;
import com.bencodez.advancedcore.api.user.UserManager;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.api.user.usercache.UserDataManager;
import com.bencodez.advancedcore.api.user.userstorage.mysql.MySQL;
import com.bencodez.advancedcore.api.user.userstorage.sql.UserTable;
import com.bencodez.advancedcore.bukkit.runtime.BukkitRuntimePlatform;
import com.bencodez.advancedcore.core.platform.RuntimePlatform;
import com.bencodez.advancedcore.core.platform.RuntimePlatform.Cleanup;
import com.bencodez.advancedcore.core.runtime.AdvancedCoreRuntime;
import com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle;
import com.bencodez.simpleapi.sql.sqlite.db.SQLite;

class CoreRuntimeTest {
    @Test void pendingProducerDrainCannotAuthorizeEarlyCleanupEvenWhenPermissionIsTrue() {
        assertUnsettledProducerRetainsCleanup(new CompletableFuture<>());
    }

    @Test void failedProducerDrainCannotAuthorizeEarlyCleanupEvenWhenPermissionIsTrue() {
        assertUnsettledProducerRetainsCleanup(CompletableFuture.failedStage(new IllegalStateException("not drained")));
    }

    private void assertUnsettledProducerRetainsCleanup(CompletionStage<Void> drain) {
        RuntimePlatform platform = platform();
        var timer = Executors.newSingleThreadScheduledExecutor();
        var cleanupCalls = new java.util.concurrent.atomic.AtomicInteger();
        when(platform.producerShutdown()).thenReturn(new RuntimePlatform.ProducerShutdown(drain, true));
        when(platform.getTimer()).thenReturn(timer);
        when(platform.beforeExecutorShutdown()).thenReturn(List.of(new Cleanup("early", cleanupCalls::incrementAndGet)));
        when(platform.afterExecutorShutdown()).thenReturn(List.of(new Cleanup("late", cleanupCalls::incrementAndGet)));
        try {
            new AdvancedCoreRuntime(platform).shutdown();
            assertEquals(0, cleanupCalls.get(), "producer drain is independent from cleanup permission");
            assertFalse(timer.isShutdown(), "an unsettled producer retains its existing worker");
        } finally { timer.shutdownNow(); }
    }

	@Test void bukkitRuntimeSelectsManagerStorageWorkerRatherThanPluginTimer() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		UserManager users = mock(UserManager.class);
		UserDataManager manager = mock(UserDataManager.class);
		ScheduledExecutorService pluginTimer = mock(ScheduledExecutorService.class);
		ScheduledExecutorService storageTimer = mock(ScheduledExecutorService.class);
		when(plugin.getTimer()).thenReturn(pluginTimer);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(manager);
		when(manager.getTimer()).thenReturn(storageTimer);
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);
		assertSame(pluginTimer, platform.getTimer());
		assertSame(storageTimer, platform.getUserStorageTimer());
	}

	@Test void deferredShutdownWaitsForActualStorageWorkerBeforeClosingOwner() throws Exception {
		RuntimePlatform platform = platform();
		var pluginTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
		var storageTimer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch terminal = new CountDownLatch(1);
		CompletableFuture<Void> retirement = new CompletableFuture<>();
		storageTimer.execute(() -> {
			started.countDown();
			while (release.getCount() > 0) {
				try { release.await(1, TimeUnit.SECONDS); }
				catch (InterruptedException ignored) { /* Simulate JDBC ignoring interruption. */ }
			}
		});
		assertTrue(started.await(2, TimeUnit.SECONDS));
		storageTimer.execute(() -> retirement.complete(null));
		when(platform.getTimer()).thenReturn(pluginTimer);
		when(platform.getUserStorageTimer()).thenReturn(storageTimer);
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retirement);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.deferredShutdownTimeoutMillis()).thenReturn(20L);
		when(platform.afterStorageExecutorShutdown()).thenReturn(List.of(
				new Cleanup("native owner", terminal::countDown)));
		try {
			new AdvancedCoreRuntime(platform).shutdown();
			assertTrue(pluginTimer.isTerminated());
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
			while (!storageTimer.isShutdown() && System.nanoTime() < deadline) Thread.yield();
			assertTrue(storageTimer.isShutdown(), "watchdog must stop the manager worker");
			assertEquals(1, terminal.getCount(), "native owner must remain open during a running JDBC call");
		} finally {
			release.countDown();
			pluginTimer.shutdownNow();
			storageTimer.shutdownNow();
		}
		assertTrue(terminal.await(3, TimeUnit.SECONDS));
	}

    private RuntimePlatform platform() {
        RuntimePlatform platform = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.platform();
        // This optional native-admission signal defaults to null on real platforms.
        when(platform.admittedStorageRetirementCompletion()).thenReturn(null);
        when(platform.beforeExecutorShutdown()).thenReturn(List.of());
        when(platform.afterExecutorGrace()).thenReturn(List.of());
		when(platform.afterStorageExecutorShutdown()).thenReturn(List.of());
        when(platform.afterExecutorShutdown()).thenReturn(List.of());
        when(platform.canBlockForPreExecutorShutdown()).thenReturn(true);
		when(platform.deferredShutdownTimeoutMillis()).thenReturn(5_000L);
        return platform;
    }

    @Test void constructionDoesNotStartOrReplaceExistingServices() {
        RuntimePlatform platform = platform();
        clearInvocations(platform);
        new AdvancedCoreRuntime(platform);
        verifyNoInteractions(platform);
    }

	@Test void sharedStorageExecutorIsDaemonWhenAnInterruptIgnoringTaskOutlivesShutdown() throws Exception {
		AdvancedCoreRuntime.ExecutorGroup group = AdvancedCoreRuntime.createExecutors();
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicReference<Thread> worker = new AtomicReference<>();
		try {
			group.timer().execute(() -> {
				worker.set(Thread.currentThread());
				started.countDown();
				while (true) {
					try {
						if (release.await(5, TimeUnit.SECONDS)) return;
					} catch (InterruptedException ignored) {
						// JDBC drivers may ignore an interrupt while a query is in progress.
					}
				}
			});
			assertTrue(started.await(2, TimeUnit.SECONDS));
			group.timer().shutdownNow();
			assertTrue(worker.get().isAlive());
			assertTrue(worker.get().isDaemon(), "an uninterruptible storage operation must not hold the JVM open");
		} finally {
			release.countDown();
			group.timer().shutdownNow();
			group.loginTimer().shutdownNow();
			group.inventoryTimer().shutdownNow();
			assertTrue(group.timer().awaitTermination(2, TimeUnit.SECONDS));
		}
	}

    @Test void preservesExecutorShutdownGraceAndRewardOrdering() throws Exception {
        RuntimePlatform platform = platform();
        var events = new ArrayList<String>();
        ScheduledExecutorService login = executor("login", events);
        ScheduledExecutorService timer = executor("timer", events);
        ScheduledExecutorService time = executor("time", events);
        ScheduledExecutorService inventory = executor("inventory", events);
        when(platform.getLoginTimer()).thenReturn(login);
        when(platform.getTimer()).thenReturn(timer);
        when(platform.getTimeTimer()).thenReturn(time);
        when(platform.getInventoryTimer()).thenReturn(inventory);
        when(platform.beforeExecutorShutdown()).thenReturn(List.of(new Cleanup("pre", () -> events.add("pre"))));
        when(platform.afterExecutorGrace()).thenReturn(List.of(new Cleanup("rewards", () -> events.add("rewards"))));
        when(platform.afterExecutorShutdown()).thenReturn(List.of(new Cleanup("post", () -> events.add("post"))));
        doAnswer(call -> { events.add("wait-log"); return null; }).when(platform).info(anyString());
        new AdvancedCoreRuntime(platform).shutdown();
        assertEquals(List.of("pre", "login-stop", "timer-stop", "time-stop", "inventory-stop", "wait-log",
                "login-wait", "timer-wait", "time-wait", "inventory-wait", "rewards",
				"login-force", "timer-force", "time-force", "inventory-force",
				"login-wait", "timer-wait", "time-wait", "inventory-wait", "post"), events);
        verify(login).awaitTermination(2, TimeUnit.SECONDS);
        verify(timer).awaitTermination(2, TimeUnit.SECONDS);
        verify(time).awaitTermination(2, TimeUnit.SECONDS);
        verify(inventory, times(2)).awaitTermination(1, TimeUnit.SECONDS);
        verify(platform, times(1)).getTimeTimer();
    }

    private ScheduledExecutorService terminatingExecutor(boolean gracefulTermination) {
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        var terminated = new java.util.concurrent.atomic.AtomicBoolean();
        when(executor.isTerminated()).thenAnswer(call -> terminated.get());
        doAnswer(call -> { terminated.set(gracefulTermination); return null; }).when(executor).shutdown();
        when(executor.shutdownNow()).thenAnswer(call -> { terminated.set(true); return List.of(); });
        return executor;
    }

    private ScheduledExecutorService executor(String name, List<String> events) throws Exception {
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        var terminated = new java.util.concurrent.atomic.AtomicBoolean();
        when(executor.isTerminated()).thenAnswer(call -> terminated.get());
        doAnswer(call -> { events.add(name + "-stop"); return null; }).when(executor).shutdown();
        when(executor.awaitTermination(anyLong(), any())).thenAnswer(call -> { events.add(name + "-wait"); return false; });
        when(executor.shutdownNow()).thenAnswer(call -> { events.add(name + "-force"); terminated.set(true); return List.of(); });
        return executor;
    }

	@Test void cleanupFailureIsReportedWithoutSkippingLaterComponents() {
        RuntimePlatform platform = platform();
        var events = new ArrayList<String>();
        var failure = new IllegalStateException("fixture");
        when(platform.beforeExecutorShutdown()).thenReturn(List.of(
                new Cleanup("failed", () -> { throw failure; }),
                new Cleanup("next", () -> events.add("next"))));
        when(platform.afterExecutorShutdown()).thenReturn(List.of(new Cleanup("last", () -> events.add("last"))));
        new AdvancedCoreRuntime(platform).shutdown();
        assertEquals(List.of("next", "last"), events);
        verify(platform).cleanupFailed("failed", failure);
	}

	@Test void forcedTimeShutdownFailureDoesNotSkipRemainingCleanup() {
		RuntimePlatform platform = platform();
		var events = new ArrayList<String>();
		var failure = new IllegalStateException("storage close failed");
		doThrow(failure).when(platform).beforeForcedTimeTimerShutdown();
		when(platform.afterExecutorShutdown()).thenReturn(List.of(
				new Cleanup("unload", () -> events.add("unload"))));

		assertDoesNotThrow(() -> new AdvancedCoreRuntime(platform).shutdown());

		verify(platform).cleanupFailed("forced time transition shutdown", failure);
		assertEquals(List.of("unload"), events);
	}

	@Test void waitsForAsyncPreShutdownWorkBeforeRetiringExecutors() throws Exception {
		RuntimePlatform platform = platform();
		List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
		ScheduledExecutorService timer = executor("timer", events);
		CompletableFuture<Void> retiring = new CompletableFuture<>();
		when(platform.beforeExecutorShutdown()).thenReturn(List.of(new Cleanup("pre", () -> events.add("pre"))));
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retiring);
		when(platform.getTimer()).thenReturn(timer);
		var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
		try {
			var shutdown = worker.submit(() -> new AdvancedCoreRuntime(platform).shutdown());
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (!events.contains("pre") && System.nanoTime() < deadline) Thread.yield();
			assertEquals(List.of("pre"), events, "executor shutdown must wait for storage retirement");
			retiring.complete(null);
			shutdown.get(5, TimeUnit.SECONDS);
			assertTrue(events.indexOf("timer-stop") > events.indexOf("pre"));
		} finally {
			retiring.complete(null);
			worker.shutdownNow();
			assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
		}
	}

	@Test void nonBlockingPlatformLeavesStorageWorkerAliveUntilRetirementCompletes() throws Exception {
		RuntimePlatform platform = platform();
		ScheduledExecutorService timer = terminatingExecutor(true);
		CompletableFuture<Void> retiring = new CompletableFuture<>();
		List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retiring);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.getTimer()).thenReturn(timer);
		java.util.concurrent.atomic.AtomicReference<Thread> cleanupThread = new java.util.concurrent.atomic.AtomicReference<>();
		when(platform.afterExecutorGrace()).thenReturn(List.of(
				new Cleanup("reward", () -> events.add("reward"))));
		when(platform.afterExecutorShutdown()).thenReturn(List.of(
				new Cleanup("unload", () -> { cleanupThread.set(Thread.currentThread()); events.add("unload"); })));

		Thread lifecycleThread = Thread.currentThread();
		assertDoesNotThrow(() -> new AdvancedCoreRuntime(platform).shutdown());
		verify(timer, never()).shutdown();
		verify(timer, never()).shutdownNow();
		verify(timer, never()).awaitTermination(anyLong(), any());
		assertEquals(List.of("reward", "unload"), events);
		assertSame(lifecycleThread, cleanupThread.get(),
				"Bukkit-facing cleanup must finish on the lifecycle thread before disable returns");
		retiring.complete(null);
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		while (mockingDetails(timer).getInvocations().stream()
				.noneMatch(invocation -> invocation.getMethod().getName().equals("shutdown"))
				&& System.nanoTime() < deadline) Thread.yield();
		verify(timer).shutdown();
		assertEquals(List.of("reward", "unload"), events, "deferred completion must not repeat cleanup");
	}

	@Test void admittedTimeTransitionIsCancelledBeforeLifecycleThreadTeardown() throws Exception {
		RuntimePlatform platform = platform();
		CompletableFuture<Void> retiring = new CompletableFuture<>();
		List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retiring);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.holdTimeTimerUntilPreExecutorShutdownCompletion()).thenReturn(true);
		doAnswer(call -> { events.add("cancel"); return null; }).when(platform).beforeDeferredPlatformCleanup();
		when(platform.afterExecutorGrace()).thenReturn(List.of(
				new Cleanup("reward", () -> events.add("reward"))));
		AtomicReference<Thread> unloadThread = new AtomicReference<>();
		when(platform.afterExecutorShutdown()).thenReturn(List.of(
				new Cleanup("unload", () -> { unloadThread.set(Thread.currentThread()); events.add("unload"); })));

		Thread lifecycleThread = Thread.currentThread();
		new AdvancedCoreRuntime(platform).shutdown();

		assertEquals(List.of("cancel", "reward", "unload"), events);
		assertSame(lifecycleThread, unloadThread.get());
		retiring.complete(null);
		assertEquals(List.of("cancel", "reward", "unload"), events,
				"deferred completion must not repeat lifecycle cleanup");
	}

	@Test void queuedTimeWorkDrainsBeforeLifecycleThreadTeardown() throws Exception {
		RuntimePlatform platform = platform();
		CompletableFuture<Void> retiring = new CompletableFuture<>();
		List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
		ScheduledExecutorService timeTimer = Executors.newSingleThreadScheduledExecutor();
		CountDownLatch occupied = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		timeTimer.execute(() -> {
			occupied.countDown();
			try { release.await(); }
			catch (InterruptedException interruption) { Thread.currentThread().interrupt(); }
		});
		assertTrue(occupied.await(2, TimeUnit.SECONDS));
		timeTimer.execute(() -> events.add("manual"));
		when(platform.getTimeTimer()).thenReturn(timeTimer);
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retiring);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.holdTimeTimerUntilPreExecutorShutdownCompletion()).thenReturn(true);
		doAnswer(call -> { events.add("cancel"); return null; }).when(platform).beforeDeferredPlatformCleanup();
		when(platform.afterExecutorGrace()).thenReturn(List.of(
				new Cleanup("reward", () -> events.add("reward"))));
		when(platform.afterExecutorShutdown()).thenReturn(List.of(
				new Cleanup("unload", () -> events.add("unload"))));

		CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS).execute(release::countDown);
		try {
			new AdvancedCoreRuntime(platform).shutdown();
			assertEquals(List.of("manual", "cancel", "reward", "unload"), events);
		} finally {
			release.countDown();
			retiring.complete(null);
			timeTimer.shutdownNow();
			assertTrue(timeTimer.awaitTermination(2, TimeUnit.SECONDS));
		}
	}

	@Test void deferredRetirementTimeoutForcesStorageWorkerWithoutRepeatingPlatformCleanup() {
		RuntimePlatform platform = platform();
		ScheduledExecutorService timer = terminatingExecutor(false);
		CompletableFuture<Void> retiring = new CompletableFuture<>();
		List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retiring);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.deferredShutdownTimeoutMillis()).thenReturn(20L);
		when(platform.getTimer()).thenReturn(timer);
		when(platform.afterExecutorShutdown()).thenReturn(List.of(
				new Cleanup("unload", () -> events.add("unload"))));

		new AdvancedCoreRuntime(platform).shutdown();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		while (mockingDetails(timer).getInvocations().stream()
				.noneMatch(invocation -> invocation.getMethod().getName().equals("shutdownNow"))
				&& System.nanoTime() < deadline) Thread.yield();

		verify(timer).shutdownNow();
		verify(platform).cleanupFailed(eq("pre-executor shutdown"), any(java.util.concurrent.TimeoutException.class));
		assertEquals(List.of("unload"), events);
		retiring.complete(null);
		assertEquals(List.of("unload"), events);
	}

	@Test void pendingPreparationRetainsIdleWorkerThenAdmittedRetirementStillTimesOut() throws Exception {
		RuntimePlatform platform = platform();
		var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
			Thread worker = new Thread(task, "pending-preparation-test");
			worker.setDaemon(true);
			return worker;
		});
		var preparation = new CompletableFuture<Void>();
		var retirement = new CompletableFuture<Void>();
		CountDownLatch reported = new CountDownLatch(1);
		CountDownLatch terminal = new CountDownLatch(1);
		when(platform.storageRetirementPreparationCompletion()).thenReturn(preparation);
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retirement);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.deferredShutdownTimeoutMillis()).thenReturn(20L);
		when(platform.getUserStorageTimer()).thenReturn(timer);
		when(platform.afterStorageExecutorShutdown()).thenReturn(List.of(
				new Cleanup("native storage", terminal::countDown)));
		doAnswer(call -> { reported.countDown(); return null; }).when(platform)
				.cleanupFailed(eq("pre-executor shutdown"), any(java.util.concurrent.TimeoutException.class));
		try {
			new AdvancedCoreRuntime(platform).shutdown();
			assertTrue(reported.await(2, TimeUnit.SECONDS));
			assertFalse(timer.isShutdown(), "idle storage must stay open for a separate consumer checkpoint");
			assertEquals(1, terminal.getCount());
			preparation.complete(null);
			assertTrue(terminal.await(2, TimeUnit.SECONDS), "admitted retirement still has a bounded watchdog");
			assertTrue(timer.isTerminated());
			assertFalse(retirement.isDone(), "timeout does not fabricate a successful flush");
			verify(platform, times(2)).cleanupFailed(eq("pre-executor shutdown"),
					any(java.util.concurrent.TimeoutException.class));
		} finally {
			preparation.complete(null);
			retirement.complete(null);
			timer.shutdownNow();
		}
	}

	@Test void pendingPreparationDoesNotRetainFencedNonDaemonTimeWorker() throws Exception {
		RuntimePlatform platform = platform();
		AtomicReference<Thread> timeWorker = new AtomicReference<>();
		AtomicReference<Thread> storageWorker = new AtomicReference<>();
		var timeTimer = Executors.newSingleThreadScheduledExecutor(task -> {
			Thread worker = new Thread(task, "held-calendar-test");
			worker.setDaemon(false);
			timeWorker.set(worker);
			return worker;
		});
		var storageTimer = Executors.newSingleThreadScheduledExecutor(task -> {
			Thread worker = new Thread(task, "retained-storage-test");
			worker.setDaemon(true);
			storageWorker.set(worker);
			return worker;
		});
		var preparation = new CompletableFuture<Void>();
		var retirement = new CompletableFuture<Void>();
		var fenced = new java.util.concurrent.atomic.AtomicBoolean();
		var interruptedAfterFence = new java.util.concurrent.atomic.AtomicBoolean();
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch reported = new CountDownLatch(1);
		CountDownLatch checkpoint = new CountDownLatch(1);
		CountDownLatch terminal = new CountDownLatch(1);
		when(platform.getTimeTimer()).thenReturn(timeTimer);
		when(platform.getTimer()).thenReturn(storageTimer);
		when(platform.getUserStorageTimer()).thenReturn(storageTimer);
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retirement);
		when(platform.storageRetirementPreparationCompletion()).thenReturn(preparation);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.holdTimeTimerUntilPreExecutorShutdownCompletion()).thenReturn(true);
		when(platform.deferredShutdownTimeoutMillis()).thenReturn(20L);
		doAnswer(call -> { fenced.set(true); return null; }).when(platform).beforeForcedTimeTimerShutdown();
		doAnswer(call -> { reported.countDown(); return null; }).when(platform)
				.cleanupFailed(eq("pre-executor shutdown"), any(java.util.concurrent.TimeoutException.class));
		when(platform.afterStorageExecutorShutdown()).thenReturn(List.of(
				new Cleanup("native storage", terminal::countDown)));
		try {
			timeTimer.execute(() -> {
				started.countDown();
				try { release.await(); }
				catch (InterruptedException interrupted) {
					interruptedAfterFence.set(fenced.get());
					Thread.currentThread().interrupt();
				}
			});
			assertTrue(started.await(2, TimeUnit.SECONDS));
			assertFalse(timeWorker.get().isDaemon(), "fixture must exercise the calendar's non-daemon owner");
			new AdvancedCoreRuntime(platform).shutdown();
			assertTrue(reported.await(2, TimeUnit.SECONDS));
			assertTrue(timeTimer.awaitTermination(2, TimeUnit.SECONDS),
					"first watchdog must interrupt the held calendar without awaiting consumer preparation");
			timeWorker.get().join(1_000L);
			assertFalse(timeWorker.get().isAlive(), "no non-daemon calendar worker may remain");
			assertTrue(interruptedAfterFence.get(), "recovery authority must be fenced before interruption");
			assertFalse(preparation.isDone(), "fixture preparation remains permanently incomplete");
			assertFalse(retirement.isDone(), "interruption does not fabricate storage completion");
			assertFalse(storageTimer.isShutdown(), "consumer checkpoint admission must remain open");
			storageTimer.execute(checkpoint::countDown);
			assertTrue(checkpoint.await(2, TimeUnit.SECONDS));
			assertTrue(storageWorker.get().isDaemon(), "only the daemon storage owner remains retained");
			assertEquals(1, terminal.getCount(), "native storage cannot close before consumer preparation");
			verify(platform, never()).afterStorageExecutorShutdown();
		} finally {
			release.countDown();
			timeTimer.shutdownNow();
			storageTimer.shutdownNow();
			assertTrue(timeTimer.awaitTermination(2, TimeUnit.SECONDS));
			assertTrue(storageTimer.awaitTermination(2, TimeUnit.SECONDS));
		}
	}

	@Test void watchdogLetsQueuedRetirementFlushBeforeForcingStorageWorker() throws Exception {
		RuntimePlatform platform = platform();
		var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
		CountDownLatch occupied = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<Void> retirement = new CompletableFuture<>();
		timer.execute(() -> {
			occupied.countDown();
			try { release.await(); }
			catch (InterruptedException interruption) { Thread.currentThread().interrupt(); }
		});
		assertTrue(occupied.await(2, TimeUnit.SECONDS));
		timer.execute(() -> retirement.complete(null));
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retirement);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.deferredShutdownTimeoutMillis()).thenReturn(20L);
		when(platform.getTimer()).thenReturn(timer);
		try {
			new AdvancedCoreRuntime(platform).shutdown();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
			while (!timer.isShutdown() && System.nanoTime() < deadline) Thread.yield();
			assertTrue(timer.isShutdown());
			release.countDown();

			retirement.get(2, TimeUnit.SECONDS);
			assertTrue(timer.awaitTermination(2, TimeUnit.SECONDS));
			verify(platform).cleanupFailed(eq("pre-executor shutdown"),
					any(java.util.concurrent.TimeoutException.class));
		} finally {
			release.countDown();
			timer.shutdownNow();
		}
	}

	@Test void watchdogRunsTerminalCleanupWhenQueuedRetirementIsCancelled() throws Exception {
		RuntimePlatform platform = platform();
		var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
		CountDownLatch occupied = new CountDownLatch(1);
		CountDownLatch terminal = new CountDownLatch(1);
		CompletableFuture<Void> retirement = new CompletableFuture<>();
		timer.execute(() -> {
			occupied.countDown();
			try { new CountDownLatch(1).await(); }
			catch (InterruptedException expected) { Thread.currentThread().interrupt(); }
		});
		assertTrue(occupied.await(2, TimeUnit.SECONDS));
		timer.execute(() -> retirement.complete(null));
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retirement);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.deferredShutdownTimeoutMillis()).thenReturn(20L);
		when(platform.getTimer()).thenReturn(timer);
		when(platform.afterStorageExecutorShutdown()).thenReturn(List.of(
				new Cleanup("terminal storage", terminal::countDown)));
		try {
			new AdvancedCoreRuntime(platform).shutdown();
			assertTrue(terminal.await(3, TimeUnit.SECONDS),
					"cancelled retirement cannot complete its stage, but native cleanup must finish");
			assertFalse(retirement.isDone());
			verify(platform).cleanupFailed(eq("pre-executor shutdown"), any(java.util.concurrent.TimeoutException.class));
			assertTrue(timer.isTerminated());
		} finally { timer.shutdownNow(); }
	}

	@Test void deferredRetirementFailureTerminatesItsWorkerAfterReportingTheFailure() {
		RuntimePlatform platform = platform();
		ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
		java.util.concurrent.atomic.AtomicBoolean terminated = new java.util.concurrent.atomic.AtomicBoolean();
		when(timer.isTerminated()).thenAnswer(ignored -> terminated.get());
		when(timer.shutdownNow()).thenAnswer(ignored -> {
			terminated.set(true);
			return List.of();
		});
		CompletableFuture<Void> retiring = new CompletableFuture<>();
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retiring);
		when(platform.canBlockForPreExecutorShutdown()).thenReturn(false);
		when(platform.getTimer()).thenReturn(timer);
		java.util.concurrent.atomic.AtomicBoolean terminalCleanup = new java.util.concurrent.atomic.AtomicBoolean();
		when(platform.afterStorageExecutorShutdown()).thenReturn(List.of(
				new Cleanup("terminal storage", () -> terminalCleanup.set(true))));

		new AdvancedCoreRuntime(platform).shutdown();
		verify(timer, never()).shutdown();
		verify(timer, never()).shutdownNow();
		IllegalStateException failure = new IllegalStateException("write failed");
		retiring.completeExceptionally(failure);
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		while (mockingDetails(timer).getInvocations().stream()
				.noneMatch(invocation -> invocation.getMethod().getName().equals("shutdownNow"))
				&& System.nanoTime() < deadline) Thread.yield();
		while (!terminalCleanup.get() && System.nanoTime() < deadline) Thread.yield();
		verify(platform).cleanupFailed("pre-executor shutdown", failure);
		verify(timer).shutdownNow();
		assertTrue(terminalCleanup.get(), "native storage cleanup must follow forced worker retirement");
	}

	@Test void failedRetirementTerminatesStorageWorkerAfterReportingTheFailure() {
		RuntimePlatform platform = platform();
		ScheduledExecutorService timer = terminatingExecutor(false);
		CompletableFuture<Void> retiring = new CompletableFuture<>();
		retiring.completeExceptionally(new IllegalStateException("write failed"));
		when(platform.beforeExecutorShutdownCompletion()).thenReturn(retiring);
		when(platform.getTimer()).thenReturn(timer);
		when(platform.afterStorageExecutorShutdown()).thenReturn(List.of(
				new Cleanup("terminal storage", () -> { })));

		new AdvancedCoreRuntime(platform).shutdown();
		verify(timer, never()).shutdown();
		verify(timer).shutdownNow();
		verify(platform).cleanupFailed(eq("pre-executor shutdown"), any(IllegalStateException.class));
		verify(platform).afterStorageExecutorShutdown();
	}

    @Test void preservesInterruptAndSkipsAlreadyFinishedExecutors() throws Exception {
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        when(executor.awaitTermination(2, TimeUnit.SECONDS)).thenThrow(new InterruptedException("fixture"));
        try {
            AdvancedCoreRuntime.await(executor, 2, TimeUnit.SECONDS);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        when(executor.isShutdown()).thenReturn(true);
        when(executor.isTerminated()).thenReturn(true);
        AdvancedCoreRuntime.shutdown(executor);
        AdvancedCoreRuntime.shutdownNow(executor);
        verify(executor, never()).shutdown();
        verify(executor, never()).shutdownNow();
        assertDoesNotThrow(() -> AdvancedCoreRuntime.shutdown(null));
        assertDoesNotThrow(() -> AdvancedCoreRuntime.shutdownNow(null));
        assertDoesNotThrow(() -> AdvancedCoreRuntime.await(null, 1, TimeUnit.SECONDS));
    }

    @Test void bukkitAdapterRetainsExecutorIdentityAndLegacyNullShutdown() {
        AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        when(plugin.getTimer()).thenReturn(timer);
        var platform = new BukkitRuntimePlatform(plugin);
        assertSame(timer, platform.getTimer());
        assertNull(platform.getTimeTimer());
        assertDoesNotThrow(() -> new AdvancedCoreLifecycle(null).shutdown());
    }

	@Test void bukkitAdapterRetainsStorageUntilFinalInventorySnapshotCompletes() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		FullInventoryHandler handler = mock(FullInventoryHandler.class);
		MySQL mysql = mock(MySQL.class);
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		when(plugin.getFullInventoryHandler()).thenReturn(handler);
		CompletableFuture<Void> inventoryPersistence = new CompletableFuture<>();
		when(handler.prepareShutdownAsync(any())).thenReturn(inventoryPersistence);
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getOptions()).thenReturn(options);
		when(options.getStorageType()).thenReturn(UserStorage.MYSQL);
		when(plugin.getMysql()).thenReturn(mysql);
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);

		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("full inventory handler"))
				.findFirst().orElseThrow().action().run();

		verify(handler).shutdownAsync(any());
		assertTrue(platform.beforeExecutorShutdown().stream()
				.noneMatch(cleanup -> cleanup.name().equals("MySQL")));
		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();
		verify(mysql, never()).close();
		assertFalse(platform.beforeExecutorShutdownCompletion().toCompletableFuture().isDone());
		inventoryPersistence.complete(null);
		verify(mysql, timeout(2_000)).close();
		assertTrue(platform.afterExecutorShutdown().stream()
				.noneMatch(cleanup -> cleanup.name().equals("full inventory handler")
						|| cleanup.name().equals("MySQL")));
	}

	@Test void failedConsumerHookCannotOvertakePendingInventoryPersistence() {
		for (String mode : List.of("throwing", "failed", "cancelled")) {
			AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
			FullInventoryHandler inventory = mock(FullInventoryHandler.class);
			UserManager users = mock(UserManager.class);
			UserDataManager manager = mock(UserDataManager.class);
			CompletableFuture<Void> inventoryPersistence = new CompletableFuture<>();
			CompletableFuture<Void> hook = new CompletableFuture<>();
			IllegalStateException failure = new IllegalStateException("consumer preparation failed");
			if (mode.equals("throwing")) when(plugin.onBeforeStorageShutdown()).thenThrow(failure);
			else {
				if (mode.equals("failed")) hook.completeExceptionally(failure);
				else hook.cancel(false);
				when(plugin.onBeforeStorageShutdown()).thenReturn(hook);
			}
			when(plugin.getFullInventoryHandler()).thenReturn(inventory);
			when(inventory.prepareShutdownAsync(any())).thenReturn(inventoryPersistence);
			when(plugin.isLoadUserData()).thenReturn(true);
			when(plugin.getLoadedUserManager()).thenReturn(users);
			when(users.getDataManager()).thenReturn(manager);
			var tasks = queuedStorageWorker(manager);
			when(manager.closeSharedRuntimeAsyncCompletion(any(Runnable.class)))
					.thenReturn(CompletableFuture.completedFuture(null));
			BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);
			platform.beforeExecutorShutdown().stream().filter(cleanup -> cleanup.name().equals("full inventory handler"))
					.findFirst().orElseThrow().action().run();
			platform.beforeExecutorShutdown().stream().filter(cleanup -> cleanup.name().equals("user storage"))
					.findFirst().orElseThrow().action().run();
			assertFalse(platform.beforeExecutorShutdownCompletion().toCompletableFuture().isDone());
			verify(manager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
			inventoryPersistence.complete(null);
			tasks.remove().run();
			CompletionException reported = assertThrows(CompletionException.class,
					() -> platform.beforeExecutorShutdownCompletion().toCompletableFuture().join());
			if (mode.equals("cancelled")) assertInstanceOf(java.util.concurrent.CancellationException.class, reported.getCause());
			else assertSame(failure, reported.getCause());
			verify(manager).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
		}
	}

	@Test void bukkitAdapterDefersMysqlCloseUntilSharedStorageRetires() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		MySQL mysql = mock(MySQL.class);
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getOptions()).thenReturn(options);
		when(options.getStorageType()).thenReturn(UserStorage.MYSQL);
		when(plugin.getMysql()).thenReturn(mysql);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(dataManager);
		Runnable[] afterRetirement = new Runnable[1];
		CompletableFuture<Void> retired = new CompletableFuture<>();
		when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenAnswer(call -> {
			afterRetirement[0] = call.getArgument(0, Runnable.class);
			return retired;
		});
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);

		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();
		verify(mysql, never()).close();
		assertSame(retired, platform.beforeExecutorShutdownCompletion());
		assertNotNull(afterRetirement[0]);
		afterRetirement[0].run();
		retired.complete(null);
		verify(mysql).close();
	}

	@Test void bukkitAdapterWaitsForPluginAdmissionHookBeforeRetiringStorage() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		var workerTasks = queuedStorageWorker(dataManager);
		CompletableFuture<Void> hook = new CompletableFuture<>();
		CompletableFuture<Void> retirement = new CompletableFuture<>();
		when(plugin.onBeforeStorageShutdown()).thenReturn(hook);
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(dataManager);
		when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenReturn(retirement);
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);

		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();

		verify(dataManager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
		assertFalse(platform.beforeExecutorShutdownCompletion().toCompletableFuture().isDone());
		hook.complete(null);
		verify(dataManager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
		workerTasks.remove().run();
		verify(dataManager).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
		hook.complete(null);
		retirement.complete(null);
		assertDoesNotThrow(() -> platform.beforeExecutorShutdownCompletion().toCompletableFuture().join());
	}

	@Test void bukkitAdapterRetainsAdmittedStorageAcrossDeferredUnload() throws Exception {
		for (boolean heldCalendar : List.of(false, true)) {
			for (String outcome : List.of("success", "failure", "cancelled")) {
				assertAdmittedStorageSurvivesUnload(heldCalendar, outcome);
			}
		}
	}

	private void assertAdmittedStorageSurvivesUnload(boolean heldCalendar, String outcome) throws Exception {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		UserManager users = mock(UserManager.class);
		UserDataManager manager = mock(UserDataManager.class);
		UserManager successorUsers = mock(UserManager.class);
		UserDataManager successorManager = mock(UserDataManager.class);
		when(successorUsers.getDataManager()).thenReturn(successorManager);
		AtomicReference<UserManager> currentUsers = new AtomicReference<>(users);
		var loadUserData = new java.util.concurrent.atomic.AtomicBoolean(true);
		var worker = Executors.newSingleThreadScheduledExecutor(task -> {
			Thread thread = new Thread(task, "admitted-storage-test");
			thread.setDaemon(true);
			return thread;
		});
		var hook = new CompletableFuture<Void>();
		var calendar = new CompletableFuture<Void>();
		var preparationFailure = new IllegalStateException("consumer preparation failed");
		List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
		MySQL mysql = mock(MySQL.class);
		when(plugin.getLogger()).thenReturn(mock(java.util.logging.Logger.class));
		when(plugin.isLoadUserData()).thenAnswer(ignored -> loadUserData.get());
		when(plugin.getLoadedUserManager()).thenAnswer(ignored -> currentUsers.get());
		when(users.getDataManager()).thenReturn(manager);
		when(manager.getTimer()).thenReturn(worker);
		when(plugin.getNativeUserStorageOwner()).thenReturn(
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, mysql, null));
		when(plugin.onBeforeStorageShutdown()).thenReturn(hook);
		if (heldCalendar) {
			TimeChecker checker = mock(TimeChecker.class);
			when(plugin.getTimeChecker()).thenReturn(checker);
			when(checker.beginShutdown()).thenReturn(calendar);
		}
		doAnswer(ignored -> {
			events.add("unload");
			loadUserData.set(false);
			if (heldCalendar) currentUsers.set(successorUsers);
			return null;
		}).when(plugin).onUnLoad();
		doAnswer(ignored -> { events.add("provider close"); return null; }).when(mysql).close();
		doAnswer(ignored -> { events.add("pending owner cleanup"); return null; })
				.when(plugin).closePendingNativeUserStorageOwners();
		when(manager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenAnswer(call -> {
			assertSame(worker, manager.getTimer());
			events.add("shared flush");
			call.getArgument(0, Runnable.class).run();
			return CompletableFuture.completedFuture(null);
		});
		BukkitRuntimePlatform platform = spy(new BukkitRuntimePlatform(plugin));
		doReturn(false).when(platform).canBlockForPreExecutorShutdown();
		try {
			new AdvancedCoreRuntime(platform).shutdown();
			assertFalse(loadUserData.get(), "actual deferred unload must change the admission flag");
			assertSame(heldCalendar ? successorUsers : users, plugin.getLoadedUserManager());
			assertFalse(platform.beforeExecutorShutdownCompletion().toCompletableFuture().isDone());
			assertFalse(worker.isShutdown(), "admitted storage remains open during preparation");
			verify(manager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
			verify(mysql, never()).close();
			if (heldCalendar) calendar.complete(null);
			assertSame(worker, platform.getUserStorageTimer(), "unload cannot replace the admitted worker");
			if (outcome.equals("success")) hook.complete(null);
			else if (outcome.equals("failure")) hook.completeExceptionally(preparationFailure);
			else hook.cancel(false);
			var completed = platform.beforeExecutorShutdownCompletion().toCompletableFuture();
			try { completed.get(2, TimeUnit.SECONDS); }
			catch (java.util.concurrent.ExecutionException failure) {
				if (outcome.equals("success")) throw failure;
			}
			if (outcome.equals("success")) assertDoesNotThrow(completed::join);
			else {
				CompletionException failure = assertThrows(CompletionException.class, completed::join);
				if (outcome.equals("failure")) assertSame(preparationFailure, failure.getCause());
				else assertInstanceOf(java.util.concurrent.CancellationException.class, failure.getCause());
			}
			assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS), "the admitted worker retires after cleanup");
			assertEquals(List.of("unload", "shared flush", "provider close", "pending owner cleanup"), events);
			verify(manager).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
			verify(successorManager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
			verify(mysql, times(1)).close();
			verify(plugin, times(1)).closePendingNativeUserStorageOwners();
			verify(plugin, times(1)).onBeforeStorageShutdown();
		} finally {
			worker.shutdownNow();
			assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
		}
	}

	@Test void disabledUserLoadingStillRetiresItsExistingManagerWorker() throws Exception {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		UserManager users = mock(UserManager.class);
		UserDataManager manager = mock(UserDataManager.class);
		var worker = Executors.newSingleThreadScheduledExecutor();
		when(plugin.getLogger()).thenReturn(mock(java.util.logging.Logger.class));
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(manager);
		when(manager.getTimer()).thenReturn(worker);
		try {
			BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);
			new AdvancedCoreRuntime(platform).shutdown();
			assertTrue(worker.isTerminated());
			assertSame(worker, platform.getUserStorageTimer());
			verify(manager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
		} finally {
			worker.shutdownNow();
			assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
		}
	}

	@Test void bukkitAdapterRetiresStorageAfterEachPreparationFailureAndWaitsForItsCompletion() {
        for (String mode : List.of("failed", "cancelled", "throwing", "late-failed", "late-cancelled")) {
            AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
            UserManager users = mock(UserManager.class);
            UserDataManager dataManager = mock(UserDataManager.class);
            var workerTasks = queuedStorageWorker(dataManager);
            var hook = new CompletableFuture<Void>(); var retirement = new CompletableFuture<Void>();
            var failure = new IllegalStateException("admission hook failed");
            if (mode.equals("failed")) hook.completeExceptionally(failure);
            if (mode.equals("cancelled")) hook.cancel(false);
            if (mode.equals("throwing")) when(plugin.onBeforeStorageShutdown()).thenThrow(failure);
            else when(plugin.onBeforeStorageShutdown()).thenReturn(hook);
            when(plugin.isLoadUserData()).thenReturn(true);
            when(plugin.getLoadedUserManager()).thenReturn(users);
            when(users.getDataManager()).thenReturn(dataManager);
            when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenReturn(retirement);
            BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);
            Runnable shutdown = platform.beforeExecutorShutdown().stream().filter(cleanup -> cleanup.name().equals("user storage"))
                    .findFirst().orElseThrow().action();
            assertDoesNotThrow(shutdown::run, mode);
            if (mode.startsWith("late")) {
                verify(dataManager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
                if (mode.equals("late-failed")) hook.completeExceptionally(failure); else hook.cancel(false);
                verify(dataManager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
                workerTasks.remove().run();
            }
            verify(dataManager).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
            assertFalse(platform.beforeExecutorShutdownCompletion().toCompletableFuture().isDone(), mode);
            retirement.complete(null);
            CompletionException reported = assertThrows(CompletionException.class,
                    () -> platform.beforeExecutorShutdownCompletion().toCompletableFuture().join());
            if (mode.contains("cancelled")) assertInstanceOf(java.util.concurrent.CancellationException.class, reported.getCause());
            else assertSame(failure, reported.getCause());
            shutdown.run(); verify(dataManager, times(1)).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
            verify(plugin, times(1)).onBeforeStorageShutdown();
        }
    }

    @Test void bukkitAdapterRetainsBothPreparationAndStorageFailures() {
        AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
        UserManager users = mock(UserManager.class); UserDataManager dataManager = mock(UserDataManager.class);
        var preparation = new IllegalStateException("preparation failed"); var storage = new IllegalStateException("flush failed");
        when(plugin.onBeforeStorageShutdown()).thenReturn(CompletableFuture.failedFuture(preparation));
        when(plugin.isLoadUserData()).thenReturn(true); when(plugin.getLoadedUserManager()).thenReturn(users);
        when(users.getDataManager()).thenReturn(dataManager);
        when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenReturn(CompletableFuture.failedFuture(storage));
        BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);
        platform.beforeExecutorShutdown().stream().filter(cleanup -> cleanup.name().equals("user storage"))
                .findFirst().orElseThrow().action().run();
        CompletionException reported = assertThrows(CompletionException.class,
                () -> platform.beforeExecutorShutdownCompletion().toCompletableFuture().join());
        assertSame(preparation, reported.getCause()); assertArrayEquals(new Throwable[] {storage}, reported.getSuppressed());
        verify(dataManager).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
    }

    private static java.util.Queue<Runnable> queuedStorageWorker(UserDataManager manager) {
        var tasks = new java.util.ArrayDeque<Runnable>();
        ScheduledExecutorService worker = mock(ScheduledExecutorService.class);
        when(manager.getTimer()).thenReturn(worker);
        doAnswer(call -> { tasks.add(call.getArgument(0, Runnable.class)); return null; })
                .when(worker).execute(any(Runnable.class));
        return tasks;
    }

	@Test void defaultAdmissionHookCompletesForExistingSubclasses() {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class, CALLS_REAL_METHODS);
		assertDoesNotThrow(() -> plugin.onBeforeStorageShutdown().toCompletableFuture().join());
	}

	@Test void bukkitAdapterRunsShutdownCompletionHookAfterNativeCleanup() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		List<String> order = new ArrayList<>();
		Thread lifecycleThread = Thread.currentThread();
		doCallRealMethod().when(plugin).onShutdownComplete(any(CompletionStage.class));
		doAnswer(invocation -> { order.add("unload"); return null; }).when(plugin).onUnLoad();
		doAnswer(invocation -> { assertSame(lifecycleThread, Thread.currentThread()); order.add("complete"); return null; }).when(plugin).onShutdownComplete();
		when(plugin.getSkullCacheHandler()).thenReturn(null);
		when(plugin.getHologramHandler()).thenReturn(null);
		when(plugin.getPermissionHandler()).thenReturn(null);
		when(plugin.getDialogService()).thenReturn(null);
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);

		List<RuntimePlatform.Cleanup> cleanups = platform.afterExecutorShutdown();
		assertEquals("plugin shutdown completion hook", cleanups.get(cleanups.size() - 1).name());
		cleanups.forEach(cleanup -> cleanup.action().run());
		assertEquals(List.of("unload", "complete"), order);
		verify(plugin).onShutdownComplete();
	}

	@Test void shutdownHookReceivesActualFinalStagesAndRetainsExceptionalSettlement() throws Exception {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		when(plugin.isLoadServerData()).thenReturn(true);
		var inventory = mock(FullInventoryHandler.class);
		var permissions = mock(com.bencodez.advancedcore.api.permissions.PermissionHandler.class);
		var data = mock(com.bencodez.advancedcore.data.ServerData.class);
		var inventorySave = new CompletableFuture<Void>(); var timestampSave = new CompletableFuture<Void>();
		var permissionSave = new CompletableFuture<Void>();
		when(plugin.getFullInventoryHandler()).thenReturn(inventory);
		when(plugin.getPermissionHandler()).thenReturn(permissions);
		when(plugin.getServerDataFile()).thenReturn(data);
		when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("test"));
		when(inventory.prepareShutdownAsync(any())).thenReturn(inventorySave);
		when(permissions.shutDownAsync(any())).thenReturn(permissionSave);
		CountDownLatch admitted = new CountDownLatch(1);
		when(data.mutateFinalData(any())).thenAnswer(call -> { admitted.countDown(); return timestampSave; });
		AtomicReference<CompletionStage<Void>> files = new AtomicReference<>();
		Thread lifecycleThread = Thread.currentThread();
		doAnswer(call -> {
			assertSame(lifecycleThread, Thread.currentThread()); files.set(call.getArgument(0)); return null;
		}).when(plugin).onShutdownComplete(any(CompletionStage.class));
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);
		platform.beforeExecutorShutdown().stream().filter(cleanup -> cleanup.name().equals("full inventory handler")
				|| cleanup.name().equals("server data timestamp")).forEach(cleanup -> cleanup.action().run());
		inventorySave.complete(null);
		assertTrue(admitted.await(2, TimeUnit.SECONDS));
		platform.afterExecutorShutdown().forEach(cleanup -> cleanup.action().run());
		assertNotNull(files.get()); assertFalse(files.get().toCompletableFuture().isDone());
		var failedPermission = new IllegalStateException("permission publication failed");
		permissionSave.completeExceptionally(failedPermission);
		assertFalse(files.get().toCompletableFuture().isDone(), "aggregate waits for every owner settlement");
		timestampSave.complete(null);
		assertSame(failedPermission, assertThrows(CompletionException.class,
				() -> files.get().toCompletableFuture().join()).getCause());
	}

	@Test void bukkitAdapterDoesNotRetireStorageBeforeAnAdmittedTimeTransitionDrains() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		TimeChecker checker = mock(TimeChecker.class);
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		CompletableFuture<Void> transitionDrain = new CompletableFuture<>();
		CompletableFuture<Void> storageRetirement = new CompletableFuture<>();
		when(plugin.getTimeChecker()).thenReturn(checker);
		when(checker.beginShutdown()).thenReturn(transitionDrain);
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(dataManager);
		when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenReturn(storageRetirement);
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);

		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("time change admission"))
				.findFirst().orElseThrow().action().run();
		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();

		verify(dataManager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
		assertTrue(platform.holdTimeTimerUntilPreExecutorShutdownCompletion());
		platform.beforeDeferredPlatformCleanup();
		verify(checker).cancelActiveTransitionsAndClosePersistence();
		verify(checker).cancelQueuedUpdate();
		transitionDrain.complete(null);
		verify(dataManager).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
		assertFalse(platform.beforeExecutorShutdownCompletion().toCompletableFuture().isDone());
		storageRetirement.complete(null);
		assertTrue(platform.beforeExecutorShutdownCompletion().toCompletableFuture().isDone());
	}

	@Test void bukkitAdapterStartsStorageRetirementWhenTimeTransitionWatchdogFires() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		TimeChecker checker = mock(TimeChecker.class);
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		CompletableFuture<Void> transitionDrain = new CompletableFuture<>();
		CompletableFuture<Void> storageRetirement = new CompletableFuture<>();
		when(plugin.getTimeChecker()).thenReturn(checker);
		when(checker.beginShutdown()).thenReturn(transitionDrain);
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(dataManager);
		when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenReturn(storageRetirement);
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);

		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("time change admission"))
				.findFirst().orElseThrow().action().run();
		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();
		verify(dataManager, never()).closeSharedRuntimeAsyncCompletion(any(Runnable.class));

		platform.beforeForcedTimeTimerShutdown();

		verify(checker).abortActiveTransitions();
		verify(dataManager).closeSharedRuntimeAsyncCompletion(any(Runnable.class));
		assertFalse(platform.beforeExecutorShutdownCompletion().toCompletableFuture().isDone());
	}

	@Test void bukkitAdapterClosesTheCapturedMysqlOwnerAfterConfigurationChanges() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		MySQL mysql = mock(MySQL.class);
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getOptions()).thenReturn(options);
		when(options.getStorageType()).thenReturn(UserStorage.SQLITE);
		when(plugin.getMysql()).thenReturn(mysql);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(dataManager);
		when(dataManager.hasSharedSqlBackend()).thenReturn(true);
		when(dataManager.usesSharedSqlStorage(UserStorage.MYSQL)).thenReturn(true);
		when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenAnswer(call -> {
			call.getArgument(0, Runnable.class).run();
			return CompletableFuture.completedFuture(null);
		});

		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);
		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();

		verify(mysql).close();
	}

	@Test void bukkitAdapterClosesMysqlAndPendingOwnersAfterTerminalFlushFailure() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		MySQL mysql = mock(MySQL.class);
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(plugin.getNativeUserStorageOwner()).thenReturn(
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, mysql, null));
		when(users.getDataManager()).thenReturn(dataManager);
		CompletableFuture<Void> retirement = new CompletableFuture<>();
		when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenReturn(retirement);
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);

		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();
		IllegalStateException flushFailure = new IllegalStateException("final flush failed");
		retirement.completeExceptionally(flushFailure);
		CompletionException reported = assertThrows(CompletionException.class,
				() -> platform.beforeExecutorShutdownCompletion().toCompletableFuture().join());
		assertSame(flushFailure, reported.getCause());
		verify(mysql, never()).close();

		platform.afterStorageExecutorShutdown().get(0).action().run();
		verify(mysql, timeout(2_000)).close();
		verify(plugin, timeout(2_000)).closePendingNativeUserStorageOwners();
	}

	@Test void bukkitAdapterClosesOwnerAfterWatchdogCancelsQueuedRetirement() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		MySQL mysql = mock(MySQL.class);
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(plugin.getNativeUserStorageOwner()).thenReturn(
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, mysql, null));
		when(users.getDataManager()).thenReturn(dataManager);
		CompletableFuture<Void> retirement = new CompletableFuture<>();
		AtomicReference<Runnable> lateCompletion = new AtomicReference<>();
		when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenAnswer(call -> {
			lateCompletion.set(call.getArgument(0, Runnable.class));
			return retirement;
		});
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);
		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();

		platform.afterStorageExecutorShutdown().get(0).action().run();
		verify(mysql, timeout(2_000)).close();
		verify(plugin, timeout(2_000)).closePendingNativeUserStorageOwners();
		assertFalse(retirement.isDone());
		lateCompletion.get().run();
		verify(mysql, times(1)).close();
	}

	@Test void bukkitAdapterClosesSqliteOwnerAfterTerminalFlushFailure() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		UserTable table = mock(UserTable.class);
		SQLite sqlite = mock(SQLite.class);
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(plugin.getNativeUserStorageOwner()).thenReturn(
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.SQLITE, null, table));
		when(users.getDataManager()).thenReturn(dataManager);
		when(table.getSqLite()).thenReturn(sqlite);
		CompletableFuture<Void> retirement = new CompletableFuture<>();
		when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenReturn(retirement);
		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);

		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();
		retirement.completeExceptionally(new IllegalStateException("final flush failed"));
		platform.afterStorageExecutorShutdown().get(0).action().run();

		verify(sqlite, timeout(2_000)).closeConnection();
		verify(plugin, timeout(2_000)).closePendingNativeUserStorageOwners();
	}

	@Test void bukkitAdapterClosesMysqlOwnerInstalledWhileSharedReplacementCompletes() {
		AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
		MySQL oldMysql = mock(MySQL.class);
		MySQL replacementMysql = mock(MySQL.class);
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		AtomicReference<AdvancedCorePlugin.UserStorageOwner> owner = new AtomicReference<>(
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, oldMysql, null));
		when(plugin.isLoadUserData()).thenReturn(true);
		when(plugin.getNativeUserStorageOwner()).thenAnswer(ignored -> owner.get());
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(dataManager);
		CompletableFuture<Void> retirement = new CompletableFuture<>();
		Runnable[] afterRetirement = new Runnable[1];
		when(dataManager.closeSharedRuntimeAsyncCompletion(any(Runnable.class))).thenAnswer(call -> {
			afterRetirement[0] = call.getArgument(0, Runnable.class);
			return retirement;
		});

		BukkitRuntimePlatform platform = new BukkitRuntimePlatform(plugin);
		platform.beforeExecutorShutdown().stream()
				.filter(cleanup -> cleanup.name().equals("user storage"))
				.findFirst().orElseThrow().action().run();
		owner.set(new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, replacementMysql, null));
		afterRetirement[0].run();
		retirement.complete(null);

		verify(replacementMysql).close();
		verify(oldMysql, never()).close();
	}
}
