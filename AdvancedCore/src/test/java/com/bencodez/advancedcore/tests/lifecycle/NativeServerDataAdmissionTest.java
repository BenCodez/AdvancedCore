package com.bencodez.advancedcore.tests.lifecycle;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.bukkit.Server;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.permissions.PermissionHandler;
import com.bencodez.advancedcore.api.item.FullInventoryHandler;
import com.bencodez.advancedcore.api.rewards.RewardHandler;
import com.bencodez.advancedcore.api.rewards.RewardEligibility;
import com.bencodez.advancedcore.api.time.TimeChecker;
import com.bencodez.advancedcore.api.user.UserManager;
import com.bencodez.advancedcore.api.user.usercache.UserDataManager;
import com.bencodez.advancedcore.bukkit.runtime.BukkitRuntimePlatform;
import com.bencodez.advancedcore.command.CommandLoader;
import com.bencodez.advancedcore.core.runtime.AdvancedCoreRuntime;
import com.bencodez.advancedcore.data.ServerData;
import com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle;
import com.bencodez.simpleapi.dialog.UniDialogService;
import com.bencodez.simpleapi.messages.actionbar.ActionBar;
import com.bencodez.simpleapi.messages.actionbar.ActionBarManager;
import com.bencodez.simpleapi.scheduler.BukkitScheduler;
import com.bencodez.simpleapi.valuerequest.ValueRequest;

/** Exercises real enable/disable admission and native publication; game integrations are external fixtures. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class NativeServerDataAdmissionTest {
    @TempDir Path directory;
    private Properties original;
    private final List<ScheduledExecutorService> workers = new ArrayList<>();
    private MockedStatic<AdvancedCoreLifecycle> lifecycle;
    private MockedStatic<ActionBar> actionBar;
    private MockedStatic<ValueRequest> values;
    private MockedStatic<CommandLoader> commands;
    private MockedStatic<Bukkit> bukkit;
    private MockedConstruction<ActionBarManager> actionBars;
    private MockedConstruction<UniDialogService> dialogs;

    @BeforeEach void isolatePlatformIntegrations() {
        original = System.getProperties();
        var isolated = new Properties();
        isolated.putAll(original);
        System.setProperties(isolated);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getServer).thenReturn(mock(Server.class));
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        lifecycle = mockStatic(AdvancedCoreLifecycle.class);
        lifecycle.when(() -> AdvancedCoreLifecycle.createRuntimeExecutors(any(AdvancedCorePlugin.class)))
                .thenAnswer(call -> {
                    var group = AdvancedCoreRuntime.createExecutors();
                    workers.addAll(List.of(group.timer(), group.loginTimer(), group.inventoryTimer()));
                    return new AdvancedCoreLifecycle.RuntimeExecutors(mock(BukkitScheduler.class), group.timer(),
                            group.loginTimer(), group.inventoryTimer());
                });
        actionBar = mockStatic(ActionBar.class);
        values = mockStatic(ValueRequest.class);
        commands = mockStatic(CommandLoader.class);
        actionBars = mockConstruction(ActionBarManager.class);
        dialogs = mockConstruction(UniDialogService.class);
    }

    @AfterEach void restorePlatform() throws Exception {
        try {
            for (ScheduledExecutorService worker : workers) worker.shutdownNow();
            for (ScheduledExecutorService worker : workers) assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
        } finally {
            dialogs.close(); actionBars.close(); commands.close(); values.close(); actionBar.close(); lifecycle.close();
            bukkit.close();
            var singleton = AdvancedCorePlugin.class.getDeclaredField("javaPlugin");
            singleton.setAccessible(true);
            singleton.set(null, null);
            System.setProperties(original);
        }
    }

    @Test void pendingNativeSaveRejectsSuccessorBeforeItsEarlyReadAndAllowsRetryAfterPublication() throws Exception {
        Files.writeString(directory.resolve("ServerData.yml"), "LastUpdated: 1\nPrevDay: 20\n");
        Fixture predecessor = fixture();
        BlockingServerData owner = new BlockingServerData(predecessor.plugin);
        owner.setup();
        when(predecessor.plugin.getServerDataFile()).thenReturn(owner);
        predecessor.plugin.onEnable();
        owner.block = true;
        predecessor.plugin.onDisable();
        assertTrue(owner.saving.await(2, TimeUnit.SECONDS));
        assertFalse(predecessor.finalFiles.get().toCompletableFuture().isDone());
        Fixture successor = fixture();
        ServerData successorData = new ServerData(successor.plugin);
        when(successor.plugin.getServerDataFile()).thenReturn(successorData);
        AtomicInteger reads = new AtomicInteger();
        doAnswer(call -> { successorData.setup(); reads.incrementAndGet(); return null; }).when(successor.plugin).onPreLoad();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(1), () ->
                    assertThrows(IllegalStateException.class, successor.plugin::onEnable));
            assertEquals(0, reads.get());
            verify(successor.plugin, never()).onPreLoad();
            verify(successor.plugin, never()).loadHook();
            successor.plugin.onDisable();
            verify(successor.plugin, never()).onBeforeStorageShutdown();
            predecessor.plugin.onDisable();
            assertEquals(1, owner.saves.get(), "duplicate disable cannot admit another stale write");
        } finally { owner.release.countDown(); }
        predecessor.awaitRelease();
        assertFalse(predecessor.plugin.hasServerDataOwnership());
        assertTrue(YamlConfiguration.loadConfiguration(directory.resolve("ServerData.yml").toFile())
                .getLong("LastUpdated") > 1);
        successor.plugin.onEnable();
        assertEquals(1, reads.get());
        assertTrue(successorData.getLastUpdated() > 1, "native startup reads the confirmed predecessor snapshot");
        assertEquals(20, successorData.getPrevDay());
        predecessor.plugin.onDisable();
        assertEquals(1, owner.saves.get(), "released predecessors cannot write over the active successor");
        assertTrue(successor.plugin.hasServerDataOwnership());
        successor.plugin.onDisable();
        successor.awaitRelease();
        verify(predecessor.plugin, times(1)).onUnLoad();
    }

    @Test void failedStartupWithoutAnAdmittedNativeWriterReleasesAndRetiresItsCreatedExecutors() throws Exception {
        Fixture failed = fixture();
        var failure = new IllegalStateException("early consumer startup failed");
        doThrow(failure).when(failed.plugin).onPreLoad();
        assertSame(failure, assertThrows(IllegalStateException.class, failed.plugin::onEnable));
        failed.awaitRelease();
        assertFalse(failed.plugin.hasServerDataOwnership());
        assertFalse(Files.exists(directory.resolve("ServerData.yml")));
        verify(failed.plugin, never()).loadHook();
        assertTrue(workers.stream().allMatch(ScheduledExecutorService::isTerminated));
        Fixture successor = fixture();
        successor.plugin.onEnable();
        successor.plugin.onDisable();
        successor.awaitRelease();
    }

    @Test void actualIncompleteDisableStillPreparesOverflowWithoutConsumerTeardown() throws Exception {
        Fixture fixture = fixture();
        ServerData owner = new ServerData(fixture.plugin); owner.setup();
        when(fixture.plugin.getServerDataFile()).thenReturn(owner);
        FullInventoryHandler inventory = new FullInventoryHandler(fixture.plugin);
        workers.add(inventory.getTimer());
        when(fixture.plugin.getFullInventoryHandler()).thenReturn(inventory);
        fixture.plugin.onEnable();
        var prepared = new CountDownLatch(1);
        // Observe the real handler/worker publication, not a mocked lifecycle hook.
        ServerData observed = spy(owner);
        doAnswer(call -> { call.callRealMethod(); prepared.countDown(); return null; })
                .when(observed).saveDataChecked();
        when(fixture.plugin.getServerDataFile()).thenReturn(observed);
        doReturn(new com.bencodez.advancedcore.core.platform.RuntimePlatform.ProducerShutdown(
                new CompletableFuture<>(), false)).when(fixture.plugin).captureSharedUserStorageShutdown();
        fixture.plugin.onDisable();
        assertTrue(prepared.await(3, TimeUnit.SECONDS));
        assertTrue(fixture.plugin.hasServerDataOwnership());
        assertFalse(inventory.getTimer().isShutdown());
        verify(fixture.plugin, never()).onBeforeStorageShutdown();
        verify(fixture.plugin, never()).onUnLoad();
        fixture.plugin.onDisable();
        verify(observed, times(1)).saveDataChecked();
    }

    @Test void disabledUninitializedServerDataSkipsAllFinalWritesAndAllowsSameJvmReenable() throws Exception {
        Fixture fixture = fixture();
        when(fixture.plugin.isLoadServerData()).thenReturn(false);
        ServerData owner = spy(new ServerData(fixture.plugin));
        when(fixture.plugin.getServerDataFile()).thenReturn(owner);
        for (int generation = 0; generation < 2; generation++) {
            FullInventoryHandler inventory = new FullInventoryHandler(fixture.plugin);
            PermissionHandler permissions = new PermissionHandler(fixture.plugin);
            workers.add(inventory.getTimer());
            workers.add(permissions.getTimer());
            when(fixture.plugin.getFullInventoryHandler()).thenReturn(inventory);
            when(fixture.plugin.getPermissionHandler()).thenReturn(permissions);
            fixture.plugin.onEnable();
            fixture.plugin.onDisable();
            fixture.finalFiles.get().toCompletableFuture().get(2, TimeUnit.SECONDS);
            fixture.awaitRelease();
            assertTrue(inventory.getTimer().isTerminated());
            assertTrue(permissions.getTimer().isTerminated());
            assertFalse(fixture.plugin.hasServerDataOwnership());
        }
        verify(owner, never()).mutateFinalData(any());
        assertNull(owner.getData());
        assertFalse(Files.exists(directory.resolve("ServerData.yml")));
        verify(fixture.plugin, times(2)).onUnLoad();
    }

    @Test void enabledUninitializedServerDataStillFailsAndRetainsNativeAdmission() throws Exception {
        Fixture fixture = fixture();
        ServerData owner = new ServerData(fixture.plugin);
        when(fixture.plugin.getServerDataFile()).thenReturn(owner);
        fixture.plugin.onEnable();
        fixture.plugin.onDisable();
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> fixture.finalFiles.get().toCompletableFuture().get(2, TimeUnit.SECONDS));
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> fixture.releaseFence.get().get(2, TimeUnit.SECONDS));
        assertTrue(fixture.plugin.hasServerDataOwnership(), "enabled but failed persistence cannot release ownership");
    }

    @Test void initializedServerDataStillPublishesWhenLoadFlagChangesBeforeShutdown() throws Exception {
        Fixture fixture = fixture();
        ServerData owner = new ServerData(fixture.plugin);
        owner.setup();
        when(fixture.plugin.getServerDataFile()).thenReturn(owner);
        fixture.plugin.onEnable();
        when(fixture.plugin.isLoadServerData()).thenReturn(false);
        fixture.plugin.onDisable();
        fixture.awaitRelease();
        assertTrue(YamlConfiguration.loadConfiguration(directory.resolve("ServerData.yml").toFile())
                .getLong("LastUpdated") > 0);
    }

    @Test void initialEnableCannotDiscardAnUnconfirmedNativeOwner() throws Exception {
        Fixture fixture = fixture();
        doCallRealMethod().when(fixture.plugin).captureSharedUserStorageShutdown();
        doCallRealMethod().when(fixture.plugin).getSharedUserStorageAdmission();
        var admission = fixture.plugin.getSharedUserStorageAdmission();
        var proof = AdvancedCorePlugin.class.getDeclaredField("storageAdmissionAuthority");
        proof.setAccessible(true);
        var unknownProvider = new Object();
        assertThrows(IllegalStateException.class, () -> admission.nativeMutation(proof.get(fixture.plugin),
                () -> unknownProvider, () -> { throw new IllegalStateException("unknown close"); }));
        try {
            assertThrows(IllegalStateException.class, fixture.plugin::onEnable);
            verify(fixture.plugin, never()).onPreLoad();
            assertFalse(fixture.plugin.hasServerDataOwnership());
        } finally {
            if (fixture.plugin.hasServerDataOwnership()) { fixture.plugin.onDisable(); fixture.awaitRelease(); }
        }
    }

    @Test void initialEnableCannotDiscardAnExistingStorageReservation() throws Exception {
        Fixture fixture = fixture();
        doCallRealMethod().when(fixture.plugin).captureSharedUserStorageShutdown();
        doCallRealMethod().when(fixture.plugin).getSharedUserStorageAdmission();
        var admission = fixture.plugin.getSharedUserStorageAdmission();
        var pending = admission.reserve(null);
        try {
            fixture.plugin.onEnable();
            assertThrows(IllegalStateException.class, () -> fixture.plugin.getSharedUserStorageAdmission().reserve(null),
                    "first file admission cannot lose existing storage custody");
        } finally {
            pending.abort(); fixture.plugin.onDisable(); fixture.awaitRelease();
        }
    }

    @Test void successfulShutdownAllowsSameInstanceReenableAndDuplicateDisableStaysInert() throws Exception {
        Fixture plugin = fixture();
        doCallRealMethod().when(plugin.plugin).captureSharedUserStorageShutdown();
        doCallRealMethod().when(plugin.plugin).getSharedUserStorageAdmission();
        ServerData owner = new ServerData(plugin.plugin);
        owner.setup();
        when(plugin.plugin.getServerDataFile()).thenReturn(owner);
        for (int generation = 0; generation < 2; generation++) {
            plugin.plugin.onEnable();
            assertTrue(plugin.plugin.hasServerDataOwnership());
            var admission = plugin.plugin.getSharedUserStorageAdmission();
            var bootstrap = assertDoesNotThrow(() -> admission.reserve(null), "new enable must admit fresh storage bootstrap");
            bootstrap.abort();
            plugin.plugin.onDisable();
            plugin.awaitRelease();
            assertFalse(plugin.plugin.hasServerDataOwnership());
            assertThrows(IllegalStateException.class, () -> admission.reserve(null));
            assertThrows(IllegalStateException.class, () -> admission.reserveClose(null),
                    "released generation cannot admit another native retirement");
            plugin.plugin.onDisable();
        }
        verify(plugin.plugin, times(2)).onPreLoad();
        verify(plugin.plugin, times(2)).onBeforeStorageShutdown();
        verify(plugin.plugin, times(2)).onUnLoad();
        verify(plugin.plugin, times(2)).onShutdownComplete(any(CompletionStage.class));
        assertEquals(6, workers.size(), "reenable keeps the established fresh shared executor creation");
    }

	@Test void shutdownAdmissionDoesNotWaitForConsumerReplayMonitor() throws Exception {
		Fixture fixture = fixture();
        doCallRealMethod().when(fixture.plugin).captureSharedUserStorageShutdown();
        doCallRealMethod().when(fixture.plugin).getSharedUserStorageAdmission();
		CountDownLatch monitorHeld = new CountDownLatch(1);
		CountDownLatch releaseMonitor = new CountDownLatch(1);
		Thread holder = new Thread(() -> {
			synchronized (fixture.plugin) {
				monitorHeld.countDown();
				try {
					assertTrue(releaseMonitor.await(4, TimeUnit.SECONDS));
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
				}
			}
		}, "replay-monitor-holder");
		holder.start();
		assertTrue(monitorHeld.await(1, TimeUnit.SECONDS));
		Thread watchdog = new Thread(() -> {
			try {
				Thread.sleep(2_000);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			} finally {
				releaseMonitor.countDown();
			}
		}, "shutdown-admission-watchdog");
		watchdog.start();
		try {
			fixture.plugin.onDisable();
			assertEquals(1, releaseMonitor.getCount(),
					"shutdown admission must not wait for a replay/checkpoint monitor");
		} finally {
			releaseMonitor.countDown();
			watchdog.interrupt();
			watchdog.join(2_000);
			holder.join(2_000);
		}
		assertFalse(holder.isAlive(), "monitor holder must be released after the test");
	}

    @Test void admittedPreparationRetainsAdmissionUntilItsActualSuccess() throws Exception {
        Fixture predecessor = fixture();
        var preparation = new CompletableFuture<Void>();
        when(predecessor.plugin.onBeforeStorageShutdown()).thenReturn(preparation);
        predecessor.plugin.onEnable();
        predecessor.plugin.onDisable();
        assertFalse(predecessor.releaseFence.get().isDone());
        Fixture successor = fixture();
        assertThrows(IllegalStateException.class, successor.plugin::onEnable);
        preparation.complete(null);
        predecessor.awaitRelease();
        successor.plugin.onEnable();
        successor.plugin.onDisable();
        successor.awaitRelease();
    }

    @Test void failedOrCancelledPreparationRetainsLeaseEvenWhenAnOlderNativeSaveLaterFinishes() throws Exception {
        for (boolean cancelled : new boolean[] {false, true}) {
            Path dataDirectory = directory.resolve(cancelled ? "cancelled" : "failed");
            Files.createDirectories(dataDirectory);
            Fixture predecessor = fixture(dataDirectory);
            var preparation = new CompletableFuture<Void>();
            when(predecessor.plugin.onBeforeStorageShutdown()).thenReturn(preparation);
            BlockingServerData owner = new BlockingServerData(predecessor.plugin);
            owner.setup(); owner.block = true;
            when(predecessor.plugin.getServerDataFile()).thenReturn(owner);
            predecessor.plugin.onEnable();
            predecessor.plugin.onDisable();
            assertTrue(owner.saving.await(2, TimeUnit.SECONDS));
            if (cancelled) preparation.cancel(false);
            else preparation.completeExceptionally(new IllegalStateException("preparation failed"));
            Fixture successor = fixture(dataDirectory);
            try {
                assertThrows(IllegalStateException.class, successor.plugin::onEnable);
                assertFalse(predecessor.finalFiles.get().toCompletableFuture().isDone());
            } finally { owner.release.countDown(); }
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> predecessor.releaseFence.get().get(2, TimeUnit.SECONDS));
            predecessor.finalFiles.get().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertTrue(predecessor.plugin.hasServerDataOwnership(), "failure settlement is not proven owner drain");
            assertThrows(IllegalStateException.class, successor.plugin::onEnable,
                    "a later successful save cannot turn failed preparation into safe admission");
        }
    }

    @Test void cancelledPublicationDoesNotReleaseWhileItsNativeWriterIsStillExecuting() throws Exception {
        assertNativeWriterRetirement(false);
    }

    @Test void successfulPublicationStillWaitsForActualNativeExecutorTermination() throws Exception {
        assertNativeWriterRetirement(true);
    }

    private void assertNativeWriterRetirement(boolean success) throws Exception {
        Fixture predecessor = fixture();
        var publication = new CompletableFuture<Void>();
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        ScheduledExecutorService nativeWriter = Executors.newSingleThreadScheduledExecutor(
                AdvancedCoreRuntime.daemonThreads("native-owner-fixture"));
        workers.add(nativeWriter);
        TimeChecker checker = mock(TimeChecker.class);
        when(checker.getTimer()).thenReturn(nativeWriter);
        when(checker.beginShutdown()).thenReturn(CompletableFuture.completedFuture(null));
        when(predecessor.plugin.getTimeChecker()).thenReturn(checker);
        ServerData owner = mock(ServerData.class);
        when(owner.mutateFinalData(any())).thenReturn(publication);
        when(predecessor.plugin.getServerDataFile()).thenReturn(owner);
        nativeWriter.execute(() -> {
            writing.countDown();
            while (releaseWriter.getCount() != 0) {
                try { releaseWriter.await(); }
                catch (InterruptedException ignored) { /* Interrupt is deliberately not completion. */ }
            }
        });
        assertTrue(writing.await(2, TimeUnit.SECONDS));
        predecessor.plugin.onEnable();
        try {
            // The injected clock expires only AdvancedCore's owned caller waits.
            new AdvancedCoreRuntime(new BukkitRuntimePlatform(predecessor.plugin),
                    () -> TimeUnit.SECONDS.toNanos(15)).shutdown(0L);
            if (success) publication.complete(null);
            else publication.cancel(false);
            assertFalse(nativeWriter.isTerminated());
            assertTrue(predecessor.plugin.hasServerDataOwnership());
            assertThrows(IllegalStateException.class, fixture().plugin::onEnable);
            if (success) assertFalse(predecessor.releaseFence.get().isDone());
            else assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> predecessor.releaseFence.get().get(2, TimeUnit.SECONDS));
        } finally { releaseWriter.countDown(); }
        assertTrue(nativeWriter.awaitTermination(2, TimeUnit.SECONDS));
        if (success) {
            predecessor.awaitRelease();
            Fixture successor = fixture();
            successor.plugin.onEnable();
            successor.plugin.onDisable();
            successor.awaitRelease();
        } else {
            assertTrue(predecessor.plugin.hasServerDataOwnership(), "a cancelled stage never proves native drain");
            assertThrows(IllegalStateException.class, fixture().plugin::onEnable);
        }
    }

    @Test void directLoadHookRejectsBeforeConstructingANativeFileOwner() throws Exception {
        Fixture predecessor = fixture();
        predecessor.plugin.onEnable();
        Fixture successor = fixture();
        doCallRealMethod().when(successor.plugin).loadHook();
        try (var nativeFiles = mockConstruction(ServerData.class)) {
            assertThrows(IllegalStateException.class, successor.plugin::loadHook);
            assertTrue(nativeFiles.constructed().isEmpty());
        } finally {
            predecessor.plugin.onDisable();
            predecessor.awaitRelease();
        }
    }

    @Test void synchronousFinalSaveAdmissionFailureCannotAppearAsSuccessfulPublication() throws Exception {
        Fixture predecessor = fixture();
        PermissionHandler permissions = mock(PermissionHandler.class);
        when(permissions.shutDownAsync(any())).thenThrow(new IllegalStateException("snapshot admission failed"));
        when(predecessor.plugin.getPermissionHandler()).thenReturn(permissions);
        predecessor.plugin.onEnable();
        predecessor.plugin.onDisable();
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> predecessor.releaseFence.get().get(2, TimeUnit.SECONDS));
        assertTrue(predecessor.finalFiles.get().toCompletableFuture().isCompletedExceptionally());
        assertTrue(predecessor.plugin.hasServerDataOwnership());
        assertThrows(IllegalStateException.class, fixture().plugin::onEnable);
    }

    @Test void cancellingTheConsumersFinalFilesObservationDoesNotCancelNativePublicationOrAdmissionRelease()
            throws Exception {
        Fixture predecessor = fixture();
        var publication = new CompletableFuture<Void>();
        ServerData owner = mock(ServerData.class);
        when(owner.mutateFinalData(any())).thenReturn(publication);
        when(predecessor.plugin.getServerDataFile()).thenReturn(owner);
        predecessor.plugin.onEnable();
        predecessor.plugin.onDisable();
        assertTrue(predecessor.finalFiles.get().toCompletableFuture().cancel(false));
        assertFalse(publication.isDone());
        publication.complete(null);
        predecessor.awaitRelease();
        Fixture successor = fixture();
        successor.plugin.onEnable();
        successor.plugin.onDisable();
        successor.awaitRelease();
    }

    @Test void failedUnloadOrCompletionHookCannotReleaseUncertainAdmission() throws Exception {
        for (boolean completionHook : new boolean[] {false, true}) {
            Fixture predecessor = fixture(directory.resolve(completionHook ? "completion" : "unload"));
            var failure = new IllegalStateException("consumer cleanup failed");
            if (completionHook) doThrow(failure).when(predecessor.plugin).onShutdownComplete(any(CompletionStage.class));
            else doThrow(failure).when(predecessor.plugin).onUnLoad();
            predecessor.plugin.onEnable();
            predecessor.plugin.onDisable();
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> predecessor.releaseFence.get().get(2, TimeUnit.SECONDS));
            assertTrue(predecessor.plugin.hasServerDataOwnership());
            assertThrows(IllegalStateException.class, fixture(predecessor.plugin.getDataFolder().toPath()).plugin::onEnable);
        }
    }

    @Test void storageRetirementAdmissionIsVisibleBeforeWorkerAcceptReturns() throws Exception {
        Fixture fixture = fixture();
        UserManager users = mock(UserManager.class);
        UserDataManager manager = mock(UserDataManager.class);
        ScheduledExecutorService worker = mock(ScheduledExecutorService.class);
        when(fixture.plugin.isLoadUserData()).thenReturn(true);
        when(fixture.plugin.getLoadedUserManager()).thenReturn(users);
        when(users.getDataManager()).thenReturn(manager);
        when(manager.getTimer()).thenReturn(worker);
        BukkitRuntimePlatform platform = new BukkitRuntimePlatform(fixture.plugin);
        AtomicReference<CompletionStage<Void>> observed = new AtomicReference<>();
        doAnswer(invocation -> {
            observed.set(platform.admittedStorageRetirementCompletion());
            return null;
        }).when(worker).execute(any(Runnable.class));

        CompletionStage<Void> returned = invokeDeferredRetirement(platform);

        assertSame(returned, observed.get(),
                "the watchdog-visible admission must be reserved before execute returns");
        assertSame(returned, platform.admittedStorageRetirementCompletion());
    }

    @Test void rejectedStorageRetirementAdmissionRemainsFailedAndObservable() throws Exception {
        Fixture fixture = fixture();
        UserManager users = mock(UserManager.class);
        UserDataManager manager = mock(UserDataManager.class);
        ScheduledExecutorService worker = mock(ScheduledExecutorService.class);
        when(fixture.plugin.isLoadUserData()).thenReturn(true);
        when(fixture.plugin.getLoadedUserManager()).thenReturn(users);
        when(users.getDataManager()).thenReturn(manager);
        when(manager.getTimer()).thenReturn(worker);
        doThrow(new RejectedExecutionException("retirement worker stopped")).when(worker).execute(any(Runnable.class));
        BukkitRuntimePlatform platform = new BukkitRuntimePlatform(fixture.plugin);

        CompletionStage<Void> returned = invokeDeferredRetirement(platform);

        assertSame(returned, platform.admittedStorageRetirementCompletion());
        assertTrue(returned.toCompletableFuture().isCompletedExceptionally(),
                "worker rejection must not leave an apparently pending successful admission");
    }

    private static CompletionStage<Void> invokeDeferredRetirement(BukkitRuntimePlatform platform)
            throws Exception {
        var method = BukkitRuntimePlatform.class.getDeclaredMethod("deferUserStorageRetirement", Throwable.class);
        method.setAccessible(true);
        return (CompletionStage<Void>) method.invoke(platform, new Object[] { null });
    }

    private Fixture fixture() { return fixture(directory); }

    private Fixture fixture(Path dataDirectory) {
        AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
        initializeLifecycleLock(plugin);
        when(plugin.isLoadServerData()).thenReturn(true);
        Server server = mock(Server.class);
        when(plugin.getDataFolder()).thenReturn(dataDirectory.toFile());
        when(plugin.getName()).thenReturn("native-admission-fixture");
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(mock(org.bukkit.scheduler.BukkitScheduler.class));
        when(plugin.getLogger()).thenReturn(mock(java.util.logging.Logger.class));
        RewardHandler rewards = mock(RewardHandler.class);
        when(rewards.getRewardEligibility()).thenReturn(mock(RewardEligibility.class));
        when(plugin.getRewardHandler()).thenReturn(rewards);
        doCallRealMethod().when(plugin).onEnable();
        doCallRealMethod().when(plugin).onDisable();
        doCallRealMethod().when(plugin).hasServerDataOwnership();
        doCallRealMethod().when(plugin).onBeforeStorageShutdown();
        doCallRealMethod().when(plugin).getTimer();
        doCallRealMethod().when(plugin).getLoginTimer();
        doCallRealMethod().when(plugin).getInventoryTimer();
        var finalFiles = new AtomicReference<CompletionStage<Void>>();
        doAnswer(call -> { finalFiles.set(call.getArgument(0)); return null; })
                .when(plugin).onShutdownComplete(any(CompletionStage.class));
        var releaseFence = new AtomicReference<CompletableFuture<Void>>();
        doAnswer(call -> {
            CompletionStage<Void> completion = call.getArgument(0);
            var observed = new CompletableFuture<Void>();
            releaseFence.set(observed);
            call.callRealMethod();
            completion.whenComplete((ignored, failure) -> {
                if (failure == null) observed.complete(null);
                else observed.completeExceptionally(failure);
            });
            return null;
        }).when(plugin).releaseServerDataOwnershipAfter(any(CompletionStage.class));
        return new Fixture(plugin, finalFiles, releaseFence);
    }

    private static void initializeLifecycleLock(AdvancedCorePlugin plugin) {
        try {
            var lock = AdvancedCorePlugin.class.getDeclaredField("lifecycleLock");
            lock.setAccessible(true);
            lock.set(plugin, new Object());
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Unable to initialize lifecycle test fixture", failure);
        }
    }

    private record Fixture(AdvancedCorePlugin plugin, AtomicReference<CompletionStage<Void>> finalFiles,
            AtomicReference<CompletableFuture<Void>> releaseFence) {
        void awaitRelease() throws Exception {
            releaseFence.get().get(2, TimeUnit.SECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (plugin.hasServerDataOwnership()) {
                if (System.nanoTime() >= deadline) fail("successful native drain did not release admission");
                Thread.sleep(1);
            }
        }
    }

    private static final class BlockingServerData extends ServerData {
        private final CountDownLatch saving = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger saves = new AtomicInteger();
        private volatile boolean block;
        BlockingServerData(AdvancedCorePlugin plugin) { super(plugin); }
        @Override public synchronized void saveDataChecked() {
            saves.incrementAndGet();
            if (block) {
                saving.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
            }
            super.saveDataChecked();
        }
    }
}
