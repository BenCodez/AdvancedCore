package com.bencodez.advancedcore.tests.user;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.bukkit.Bukkit;
import org.bukkit.Server;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.AdvancedCoreConfigOptions;
import com.bencodez.advancedcore.api.user.UserManager;
import com.bencodez.advancedcore.api.user.AdvancedCoreUser;
import com.bencodez.advancedcore.api.user.UserData;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.api.user.usercache.UserDataManager;
import com.bencodez.advancedcore.api.user.userstorage.mysql.MySQL;
import com.bencodez.advancedcore.core.user.runtime.SharedUserDataRuntime;
import com.bencodez.advancedcore.core.user.runtime.UserCacheOwner;
import com.bencodez.advancedcore.core.user.storage.SqlUserStorage;
import com.bencodez.advancedcore.core.user.storage.sql.SqlUserBackend;
import com.bencodez.advancedcore.bukkit.user.storage.BukkitSqlUserBackend;
import com.bencodez.simpleapi.sql.data.DataValue;
import com.bencodez.simpleapi.sql.sqlite.Database;
import com.bencodez.simpleapi.sql.sqlite.db.SQLite;

class SharedUserStorageReloadSafetyTest {
    private static AdvancedCorePlugin pluginMockWithLifecycle() {
        var plugin = mock(AdvancedCorePlugin.class, CALLS_REAL_METHODS);
        try { setPrivateField(plugin, "lifecycleLock", new Object()); }
        catch (Exception failure) { throw new AssertionError("Unable to initialize plugin fixture", failure); }
        return plugin;
    }

    private static SharedUserDataRuntime runtimeMockWithRealAdmission() {
        var runtime = mock(SharedUserDataRuntime.class);
        when(runtime.storageAdmission()).thenReturn(new SharedUserDataRuntime.StorageAdmission(new Object()));
        // Mockito bypasses constructors; retain the runtime's metadata invariant.
        try { setPrivateField(runtime, "retiring", new java.util.concurrent.atomic.AtomicBoolean()); }
        catch (Exception failure) { throw new AssertionError("Unable to initialize runtime fixture", failure); }
        return runtime;
    }

    private static void assertRequestFailed(CompletionStage<Void> stage) {
        assertThrows(java.util.concurrent.ExecutionException.class, () -> stage.toCompletableFuture().get(5, TimeUnit.SECONDS));
    }

    private Object previousPublicationPlugin;
    private AdvancedCorePlugin publicationPlugin;

    @org.junit.jupiter.api.AfterEach
    void restorePublicationPlugin() throws Exception {
        if (publicationPlugin != null) setPrivateField(publicationPlugin, "javaPlugin", previousPublicationPlugin);
    }

    private record ReloadFixture(AdvancedCorePlugin plugin, List<Runnable> main, List<Runnable> async) {}

    private ReloadFixture reloadFixture() throws Exception {
        AdvancedCorePlugin plugin = pluginMockWithLifecycle();
        setPrivateField(plugin, "lifecycleLock", new Object());
        UserManager users = mock(UserManager.class);
        setPrivateField(plugin, "userManager", users);
        UserDataManager manager = mock(UserDataManager.class);
        when(manager.hasSharedRuntime()).thenReturn(true);
        when(manager.flushRetainedSharedRuntimeAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(users.getDataManager()).thenReturn(manager);
        when(plugin.getLoadedUserManager()).thenReturn(users);
        var scheduler = mock(com.bencodez.simpleapi.scheduler.BukkitScheduler.class);
        when(plugin.getBukkitScheduler()).thenReturn(scheduler);
        var main = new ArrayList<Runnable>();
        var async = new ArrayList<Runnable>();
        doAnswer(call -> { main.add(call.getArgument(1)); return null; })
                .when(scheduler).runTask(eq(plugin), any(Runnable.class));
        doAnswer(call -> { async.add(call.getArgument(1)); return null; })
                .when(scheduler).runTaskAsynchronously(eq(plugin), any(Runnable.class));
        Field serverData = AdvancedCorePlugin.class.getDeclaredField("serverDataFile");
        setPrivateField(plugin, "serverDataFile", mock(serverData.getType()));
        setPrivateField(plugin, "rewardHandler", mock(com.bencodez.advancedcore.api.rewards.RewardHandler.class));
        when(plugin.getOptions()).thenReturn(mock(AdvancedCoreConfigOptions.class));
        when(plugin.getLogger()).thenReturn(mock(java.util.logging.Logger.class));
        return new ReloadFixture(plugin, main, async);
    }

    private ReloadFixture publicationFixture() throws Exception {
        ReloadFixture fixture = reloadFixture();
        var plugin = fixture.plugin;
        previousPublicationPlugin = getPrivateField(plugin, "javaPlugin");
        publicationPlugin = plugin;
        setPrivateField(plugin, "javaPlugin", plugin);
        doReturn("reload-fixture").when(plugin).getName();
        UserManager loadedUsers = plugin.getLoadedUserManager();
        doReturn(loadedUsers).when(plugin).getUserManager();
        setPrivateField(plugin, "pendingNativeUserStorageCloseLock", new Object());
        setPrivateField(plugin, "pendingNativeUserStorageCloses", new ArrayList<>());
        when(plugin.getOptions().getStorageType()).thenReturn(UserStorage.MYSQL);
        var yml = mock(com.bencodez.simpleapi.file.YMLConfig.class);
        var config = mock(org.bukkit.configuration.file.YamlConfiguration.class);
        when(plugin.getOptions().getYmlConfig()).thenReturn(yml);
        when(yml.getData()).thenReturn(config);
        when(config.getConfigurationSection(any(String.class)))
                .thenReturn(mock(org.bukkit.configuration.ConfigurationSection.class));
        var manager = plugin.getLoadedUserManager().getDataManager();
        doAnswer(call -> {
            call.getArgument(1, Consumer.class).accept((Runnable) () -> {});
            call.getArgument(2, Runnable.class).run();
            return CompletableFuture.completedFuture(null);
        }).when(manager).replaceSharedSqlBackendAsync(any(), any(Consumer.class), any(Runnable.class), any(), any());
        return fixture;
    }


    @Test void clearingEmptyMysqlAfterRootClosureRemainsANoOp() throws Exception {
        var f = reloadFixture();
        setPrivateField(f.plugin, "mysql", null);
        f.plugin.captureSharedUserStorageShutdown();
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> f.plugin.setMysql(null));
        assertThrows(IllegalStateException.class, () -> f.plugin.setMysql(mock(MySQL.class)));
    }

    @Test void rejectedRouteBindingDoesNotCaptureAnotherManagersSchema() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var a = new UserDataManager(f.reload.plugin); var b = new UserDataManager(f.reload.plugin);
            var table = mock(com.bencodez.advancedcore.api.user.userstorage.sql.UserTable.class);
            var backend = new BukkitSqlUserBackend(f.reload.plugin, UserStorage.SQLITE, null, table);
            try {
                when(f.reload.plugin.getNativeUserStorageOwner()).thenReturn(f.owner);
                assertThrows(IllegalStateException.class, () -> new SharedUserDataRuntime(backend,
                        new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(a)));
                when(f.reload.plugin.getNativeUserStorageOwner()).thenReturn(
                        new AdvancedCorePlugin.UserStorageOwner(UserStorage.SQLITE, null, table));
                org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> new SharedUserDataRuntime(backend,
                        new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(b)));
                assertThrows(IllegalStateException.class, () -> backend.bindRegisteredSchemaOwner(a));
            } finally { a.getTimer().shutdownNow(); b.getTimer().shutdownNow(); f.manager.getTimer().shutdownNow(); }
        }
    }

    @Test void revokedManagerCloseRestoresOnlyFreshNotificationAdmission() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var tasks = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
            var timer = mock(java.util.concurrent.ScheduledExecutorService.class);
            doAnswer(call -> { tasks.add(call.getArgument(0)); return null; }).when(timer).execute(any());
            var original = f.manager.getTimer(); setPrivateField(f.manager, "timer", timer); original.shutdownNow();
            var oldCalls = new java.util.concurrent.atomic.AtomicInteger(); var newCalls = new java.util.concurrent.atomic.AtomicInteger();
            Runnable old = f.manager.captureSharedUserDataNotification(oldCalls::incrementAndGet);
            try {
                f.manager.closeSharedRuntimeAsyncCompletion(() -> {});
                var writer = tasks.remove();
                assertTrue(f.reload.plugin.captureSharedUserStorageShutdown().cleanupPermitted());
                old.run();
                f.manager.dispatchSharedUserDataNotification(newCalls::incrementAndGet);
                Runnable notification = tasks.poll(1, TimeUnit.SECONDS);
                org.junit.jupiter.api.Assertions.assertNotNull(notification,
                        "restored pre-storage writes need fresh notification admission");
                notification.run(); writer.run();
                assertEquals(0, oldCalls.get()); assertEquals(1, newCalls.get());
            } finally { f.manager.getTimer().shutdownNow(); }
        }
    }

    @Test void rawTransitionCloseObserverCannotBlockShutdownOrDrain() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var queued = new AtomicReference<Runnable>();
            var reservation = f.runtime.storageAdmission().reserveClose(f.runtime);
            var result = reservation.closeRuntime(queued::set, () -> {});
            CountDownLatch observer = new CountDownLatch(1), release = new CountDownLatch(1);
            var observed = result.handle((ignored, failure) -> {
                assertTrue(failure != null); observer.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
                return null;
            });
            var shutdownWorker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var shutdown = shutdownWorker.submit(() -> f.reload.plugin.captureSharedUserStorageShutdown());
                assertTrue(observer.await(3, TimeUnit.SECONDS));
                var decision = shutdown.get(1, TimeUnit.SECONDS);
                decision.quiescence().toCompletableFuture().get(1, TimeUnit.SECONDS);
                assertFalse(f.runtime.isClosed()); queued.get().run();
            } finally { release.countDown(); observed.toCompletableFuture().get(3, TimeUnit.SECONDS);
                shutdownWorker.shutdownNow(); f.manager.getTimer().shutdownNow(); }
        }
    }


    @Test void stopBeforeCloseDispatchCannotLeaveManagerDetached() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var admission = org.mockito.Mockito.spy(f.runtime.storageAdmission());
            setPrivateField(f.runtime, "admission", admission); setPrivateField(f.reload.plugin, "storageAdmission", admission);
            Object proof = getPrivateField(f.reload.plugin, "storageAdmissionAuthority");
            var checked = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(call -> {
                var actual = (SharedUserDataRuntime.StorageAdmission.Transition) call.callRealMethod();
                var delegated = mock(SharedUserDataRuntime.StorageAdmission.Transition.class,
                        org.mockito.AdditionalAnswers.delegatesTo(actual));
                doAnswer(dispatch -> {
                    assertTrue(checked.compareAndSet(false, true));
                    admission.stop(proof).toCompletableFuture().get(3, TimeUnit.SECONDS);
                    assertTrue(f.manager.hasSharedRuntime());
                    return actual.closeRuntime(dispatch.getArgument(0), dispatch.getArgument(1));
                }).when(delegated).closeRuntime(any(java.util.concurrent.Executor.class), any(Runnable.class));
                return delegated;
            }).when(admission).reserveClose(eq(f.runtime), eq(f.manager), any());
            try {
                var close = f.manager.closeSharedRuntimeAsyncCompletion(() -> {});
                assertTrue(checked.get()); assertTrue(f.manager.hasSharedRuntime());
                assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> close.toCompletableFuture().get(3, TimeUnit.SECONDS));
                assertEquals("pre-storage", f.runtime.withStorageReadAdmission(() -> "pre-storage"));
            } finally { f.manager.getTimer().shutdownNow(); }
        }
    }

    @Test void ownerChangeBetweenPrecheckAndBindingCannotPoisonSchemaOwnership() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var a = new UserDataManager(f.reload.plugin); var b = new UserDataManager(f.reload.plugin);
            var table = mock(com.bencodez.advancedcore.api.user.userstorage.sql.UserTable.class);
            var backend = new BukkitSqlUserBackend(f.reload.plugin, UserStorage.SQLITE, null, table);
            var sqliteOwner = new AdvancedCorePlugin.UserStorageOwner(UserStorage.SQLITE, null, table);
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            when(f.reload.plugin.getNativeUserStorageOwner()).thenAnswer(call ->
                    reads.incrementAndGet() == 1 ? sqliteOwner : f.owner);
            try {
                SharedUserDataRuntime bound = null;
                try { bound = new SharedUserDataRuntime(backend,
                        new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(a)); }
                catch (IllegalStateException rejected) {
                    assertFalse(a.hasSharedSqlBackend());
                }
                when(f.reload.plugin.getNativeUserStorageOwner()).thenReturn(sqliteOwner);
                if (bound == null) {
                    org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> new SharedUserDataRuntime(backend,
                            new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(b)),
                            "failed binding cannot permanently attach the schema owner");
                } else {
                    assertSame(sqliteOwner, a.sharedNativeUserStorageOwner());
                    assertThrows(IllegalStateException.class, () -> backend.bindRegisteredSchemaOwner(b));
                }
            } finally { a.getTimer().shutdownNow(); b.getTimer().shutdownNow(); f.manager.getTimer().shutdownNow(); }
        }
    }


    @Test void concurrentStopCannotPublishDrainBeforeManagerRestoration() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var runtime = org.mockito.Mockito.spy(f.runtime);
            setPrivateField(f.manager, "sharedRuntime", runtime);
            Object proof = getPrivateField(f.reload.plugin, "storageAdmissionAuthority");
            CountDownLatch restoring = new CountDownLatch(1), release = new CountDownLatch(1);
            var paused = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(call -> {
                if (runtime.storageAdmission().isStopping() && paused.compareAndSet(false, true)) {
                    restoring.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS));
                }
                return call.callRealMethod();
            }).when(runtime).isRetiring();
            var timer = mock(java.util.concurrent.ScheduledExecutorService.class); var queued = new AtomicReference<Runnable>();
            doAnswer(call -> { queued.set(call.getArgument(0)); return null; }).when(timer).execute(any());
            var originalTimer = f.manager.getTimer(); setPrivateField(f.manager, "timer", timer); originalTimer.shutdownNow();
            var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                f.manager.closeSharedRuntimeAsyncCompletion(() -> {}); assertFalse(f.manager.hasSharedRuntime());
                var stopping = worker.submit(() -> runtime.storageAdmission().stop(proof));
                assertTrue(restoring.await(3, TimeUnit.SECONDS));
                var secondStop = runtime.storageAdmission().stop(proof).toCompletableFuture();
                try { assertFalse(secondStop.isDone(), "transition removal is not completed manager restoration"); }
                finally { release.countDown(); }
                stopping.get(3, TimeUnit.SECONDS).toCompletableFuture().get(3, TimeUnit.SECONDS);
                secondStop.get(3, TimeUnit.SECONDS); assertTrue(f.manager.hasSharedRuntime());
                assertEquals("pre-storage", runtime.withStorageReadAdmission(() -> "pre-storage"));
                queued.get().run(); verify(f.owner.mysql(), never()).close();
            } finally { release.countDown(); worker.shutdownNow(); assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
                f.manager.getTimer().shutdownNow(); }
        }
    }

    @Test void failedLegacyBindingPreservesBothAdapterAndManagerRoute() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture();
            var cache = (com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner)
                    getPrivateField(f.runtime, "cacheOwner");
            var predecessor = f.runtime.backend();
            var replacement = new BukkitSqlUserBackend(f.reload.plugin, UserStorage.SQLITE, null,
                    mock(com.bencodez.advancedcore.api.user.userstorage.sql.UserTable.class));
            try {
                assertThrows(IllegalStateException.class, () -> cache.bindBackend(replacement));
                assertSame(predecessor, getPrivateField(cache, "backend"));
                assertSame(f.owner, f.manager.sharedNativeUserStorageOwner());
                var ticket = f.manager.tryBeginSharedUserStorageOperation(f.owner);
                org.junit.jupiter.api.Assertions.assertNotNull(ticket);
                assertSame(f.owner, ticket.withOwner(owner -> owner)); ticket.complete();
            } finally { f.manager.getTimer().shutdownNow(); }
        }
    }


    @Test void normalCloseObserverAlreadyRunningDoesNotBecomeShutdownCustody() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var queued = new AtomicReference<Runnable>();
            var reservation = f.runtime.storageAdmission().reserveClose(f.runtime);
            var close = reservation.closeRuntime(queued::set, () -> {});
            CountDownLatch observer = new CountDownLatch(1), release = new CountDownLatch(1);
            var observed = close.thenRun(() -> {
                observer.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
            });
            var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var closing = worker.submit(queued.get()); assertTrue(observer.await(3, TimeUnit.SECONDS));
                Object proof = getPrivateField(f.reload.plugin, "storageAdmissionAuthority");
                f.runtime.storageAdmission().stop(proof).toCompletableFuture().get(1, TimeUnit.SECONDS);
                assertTrue(f.runtime.isClosed());
                release.countDown(); closing.get(3, TimeUnit.SECONDS); observed.toCompletableFuture().get(3, TimeUnit.SECONDS);
            } finally { release.countDown(); worker.shutdownNow(); assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
                f.manager.getTimer().shutdownNow(); }
        }
    }


    @Test void directRetirementObserverCannotDelayStopOrQuiescence() throws Exception {
        verifyDirectReservationObserverIsNotCustody(false);
    }

    @Test void directReadinessObserverCannotDelayStopOrQuiescence() throws Exception {
        verifyDirectReservationObserverIsNotCustody(true);
    }

    private void verifyDirectReservationObserverIsNotCustody(boolean observeReadiness) throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture();
            var ticket = observeReadiness ? f.manager.tryBeginSharedUserStorageOperation(f.owner) : null;
            var scope = f.runtime.storageAdmission().reserveClose(f.runtime);
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            CompletionStage<?> signal = observeReadiness ? scope.readiness() : scope.retirement();
            var observer = signal.handle((ignored, failure) -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
                return null;
            });
            var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                Object proof = getPrivateField(f.reload.plugin, "storageAdmissionAuthority");
                var stopping = worker.submit(() -> f.runtime.storageAdmission().stop(proof));
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                var quiescence = stopping.get(1, TimeUnit.SECONDS);
                if (ticket != null) ticket.complete();
                quiescence.toCompletableFuture().get(1, TimeUnit.SECONDS);
                assertFalse(f.runtime.isClosed());
                release.countDown(); observer.toCompletableFuture().get(3, TimeUnit.SECONDS);
            } finally { release.countDown(); if (ticket != null) ticket.complete(); worker.shutdownNow();
                assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS)); f.manager.getTimer().shutdownNow(); }
        }
    }


    @Test void observedOrForgedRetirementFutureCannotAuthorizeManagerRestoration() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var runtime = org.mockito.Mockito.spy(f.runtime);
            setPrivateField(f.manager, "sharedRuntime", runtime);
            var timer = mock(java.util.concurrent.ScheduledExecutorService.class);
            var original = f.manager.getTimer(); setPrivateField(f.manager, "timer", timer); original.shutdownNow();
            var observed = new AtomicReference<CompletionStage<Void>>(); var probed = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(call -> {
                boolean retiring = (boolean) call.callRealMethod();
                if (runtime.storageAdmission().isStopping() && probed.compareAndSet(false, true)) {
                    assertFalse(retiring); assertFalse(runtime.isClosed()); assertFalse(f.manager.hasSharedRuntime());
                    assertFalse((boolean) getPrivateField(f.manager, "sharedRuntimeIncompleteShutdown"));
                    assertSame(runtime, getPrivateField(f.manager, "sharedRuntimeRetirementOwner"));
                    f.manager.restoreSharedRuntimeAfterRevocation(runtime, observed.get());
                    f.manager.restoreSharedRuntimeAfterRevocation(runtime, new CompletableFuture<>());
                    assertFalse(f.manager.hasSharedRuntime(), "only the exact private completion may restore this manager");
                }
                return retiring;
            }).when(runtime).isRetiring();
            try {
                observed.set(f.manager.closeSharedRuntimeAsyncCompletion(() -> {}));
                assertFalse(f.manager.hasSharedRuntime());
                f.reload.plugin.captureSharedUserStorageShutdown().quiescence().toCompletableFuture().get(3, TimeUnit.SECONDS);
                assertTrue(probed.get()); assertTrue(f.manager.hasSharedRuntime());
                assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> observed.get().toCompletableFuture().get(3, TimeUnit.SECONDS));
            } finally { f.manager.getTimer().shutdownNow(); }
        }
    }


    @Test void ordinaryCloseResultObserverCanAwaitItsReservationRetirement() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var scope = f.runtime.storageAdmission().reserveClose(f.runtime);
            var retirement = scope.retirement().toCompletableFuture(); var queued = new AtomicReference<Runnable>();
            var close = scope.closeRuntime(queued::set, () -> {});
            var observed = close.thenRun(() -> {
                try { assertFalse(retirement.get(1, TimeUnit.SECONDS)); }
                catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
            });
            var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                worker.submit(queued.get()).get(3, TimeUnit.SECONDS);
                observed.toCompletableFuture().get(3, TimeUnit.SECONDS);
                assertTrue(f.runtime.isClosed()); assertTrue(retirement.isDone());
            } finally { worker.shutdownNow(); assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
                f.manager.getTimer().shutdownNow(); }
        }
    }


    @Test void retirementObserverCanAwaitTheCloseResultWithoutBlockingItsPublisher() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var scope = f.runtime.storageAdmission().reserveClose(f.runtime);
            var queued = new AtomicReference<Runnable>(); var close = scope.closeRuntime(queued::set, () -> {});
            var observed = scope.retirement().thenRun(() -> {
                try { close.toCompletableFuture().get(1, TimeUnit.SECONDS); }
                catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
            });
            var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try { worker.submit(queued.get()).get(3, TimeUnit.SECONDS); observed.toCompletableFuture().get(3, TimeUnit.SECONDS); }
            finally { worker.shutdownNow(); assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS)); f.manager.getTimer().shutdownNow(); }
        }
    }

    @Test void quiescenceObserverCannotBlockLastLeaseRelease() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var ticket = f.manager.tryBeginSharedUserStorageOperation(f.owner);
            var decision = f.reload.plugin.captureSharedUserStorageShutdown();
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            var observed = decision.quiescence().thenRun(() -> {
                entered.countDown(); try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
            });
            var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            try { var exiting = worker.submit(ticket::complete); assertTrue(entered.await(3, TimeUnit.SECONDS));
                exiting.get(1, TimeUnit.SECONDS); release.countDown(); observed.toCompletableFuture().get(3, TimeUnit.SECONDS); }
            finally { release.countDown(); ticket.complete(); worker.shutdownNow(); assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
                f.manager.getTimer().shutdownNow(); }
        }
    }


    @Test void aSecondStopCannotRunAnExistingQuiescenceObserverInline() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var f = operationFixture(); var admission = f.runtime.storageAdmission();
            CountDownLatch firstPublisher = new CountDownLatch(1), releaseFirst = new CountDownLatch(1);
            var first = new java.util.concurrent.atomic.AtomicBoolean(true);
            var drain = new CompletableFuture<Void>() {
                @Override public boolean complete(Void value) {
                    if (first.compareAndSet(true, false)) {
                        firstPublisher.countDown();
                        try { assertTrue(releaseFirst.await(5, TimeUnit.SECONDS)); }
                        catch (InterruptedException e) { throw new RuntimeException(e); }
                    }
                    return super.complete(value);
                }
            };
            setPrivateField(admission, "drain", drain);
            var ticket = f.manager.tryBeginSharedUserStorageOperation(f.owner);
            var decision = f.reload.plugin.captureSharedUserStorageShutdown();
            CountDownLatch observer = new CountDownLatch(1), releaseObserver = new CountDownLatch(1);
            var observed = decision.quiescence().thenRun(() -> {
                observer.countDown(); try { assertTrue(releaseObserver.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
            });
            var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var exiting = workers.submit(ticket::complete); assertTrue(firstPublisher.await(3, TimeUnit.SECONDS));
                Object proof = getPrivateField(f.reload.plugin, "storageAdmissionAuthority");
                var second = workers.submit(() -> admission.stop(proof));
                assertTrue(observer.await(3, TimeUnit.SECONDS)); second.get(1, TimeUnit.SECONDS);
                releaseObserver.countDown(); releaseFirst.countDown(); exiting.get(3, TimeUnit.SECONDS);
                observed.toCompletableFuture().get(3, TimeUnit.SECONDS);
            } finally { releaseObserver.countDown(); releaseFirst.countDown(); ticket.complete(); workers.shutdownNow();
                assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS)); f.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void operationTicketAndActualFrameRetirementPrecedeReplacementDispatch() throws Exception {
        ReloadFixture fixture = publicationFixture();
        UserDataManager manager = org.mockito.Mockito.spy(new UserDataManager(fixture.plugin));
        Thread platform = Thread.currentThread();
        doAnswer(call -> Thread.currentThread() == platform).when(manager).isPlatformOwnedThread();
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        CountDownLatch frameEntered = new CountDownLatch(1), frameExit = new CountDownLatch(1);
        CountDownLatch writerQueued = new CountDownLatch(1);
        AtomicReference<Throwable> frameFailure = new AtomicReference<>();
        AtomicReference<Runnable> writer = new AtomicReference<>();
        Thread frame = null;
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            fixture.plugin.loadUserAPI(UserStorage.MYSQL);
            var owner = fixture.plugin.getNativeUserStorageOwner();
            var backendA = new BukkitSqlUserBackend(fixture.plugin, UserStorage.MYSQL, fixture.plugin.getMysql(), null);
            var cache = new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(manager);
            SharedUserDataRuntime runtime = new SharedUserDataRuntime(backendA, cache);
            manager.bindSharedRuntime(runtime);
            Method begin = org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                    () -> UserDataManager.class.getMethod("tryBeginSharedUserStorageOperation",
                            AdvancedCorePlugin.UserStorageOwner.class),
                    "optional operation lifetime capability is unavailable");
            Object ticket = begin.invoke(manager, owner);
            assertTrue(ticket != null, "coherent managed MYSQL owner should admit metadata-only ticket");
            Method completion = ticket.getClass().getMethod("completion");
            Method complete = ticket.getClass().getMethod("complete");
            Method withOwner = ticket.getClass().getMethod("withOwner", java.util.function.Function.class);
            ((CompletionStage<?>) completion.invoke(ticket)).toCompletableFuture().cancel(false);
            frame = new Thread(() -> {
                try {
                    withOwner.invoke(ticket, (java.util.function.Function<AdvancedCorePlugin.UserStorageOwner, Object>) captured -> {
                        assertSame(owner, captured);
                        assertSame(owner, manager.withSharedNativeUserStorage(actual -> actual));
                        frameEntered.countDown();
                        try { assertTrue(frameExit.await(5, TimeUnit.SECONDS)); }
                        catch (InterruptedException failure) { throw new AssertionError(failure); }
                        return null;
                    });
                } catch (Throwable failure) { frameFailure.set(failure); }
            }, "captured-operation-frame");
            frame.start();
            assertTrue(frameEntered.await(5, TimeUnit.SECONDS));
            var backendB = new BukkitSqlUserBackend(fixture.plugin, UserStorage.MYSQL, mock(MySQL.class), null);
            var result = manager.replaceSharedSqlBackendAsync(backendB, () -> {}, task -> {
                writer.set(task); writerQueued.countDown();
            });
            assertNull(writer.get(), "live ticket must prevent writer submission");
            complete.invoke(ticket);
            assertFalse(((CompletionStage<?>) completion.invoke(ticket)).toCompletableFuture().isDone(),
                    "completion request cannot release a frame that still holds read admission");
            assertNull(writer.get());
            frameExit.countDown();
            frame.join(5000);
            assertFalse(frame.isAlive()); assertNull(frameFailure.get());
            assertTrue(writerQueued.await(5, TimeUnit.SECONDS));
            manager.getTimer().execute(writer.get());
            result.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertSame(backendB, runtime.backend());
            assertFalse(backendA.isOpen());
        } finally {
            frameExit.countDown();
            if (frame != null) frame.join(5000);
            manager.getTimer().shutdownNow();
        }
    }

    private record OperationFixture(ReloadFixture reload, UserDataManager manager,
            SharedUserDataRuntime runtime, AdvancedCorePlugin.UserStorageOwner owner) {}

    private OperationFixture operationFixture() throws Exception {
        ReloadFixture fixture = publicationFixture();
        UserDataManager manager = org.mockito.Mockito.spy(new UserDataManager(fixture.plugin));
        doReturn(false).when(manager).isPlatformOwnedThread();
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        fixture.plugin.loadUserAPI(UserStorage.MYSQL);
        var backend = new BukkitSqlUserBackend(fixture.plugin, UserStorage.MYSQL, fixture.plugin.getMysql(), null);
        var cache = new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(manager);
        var runtime = new SharedUserDataRuntime(backend, cache);
        manager.bindSharedRuntime(runtime);
        return new OperationFixture(fixture, manager, runtime, fixture.plugin.getNativeUserStorageOwner());
    }

    @Test void legacyRouteViewsCanStillShareABackendWithoutClaimingRuntimeOwnership() {
        var plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
        MySQL mysql = mock(MySQL.class);
        when(plugin.getNativeUserStorageOwner()).thenReturn(new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, mysql, null));
        var first = new UserDataManager(plugin); var second = new UserDataManager(plugin);
        var backend = new BukkitSqlUserBackend(plugin, UserStorage.MYSQL, mysql, null);
        try {
            first.bindSharedSqlBackend(backend, (uuid, action) -> action.run());
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                    () -> second.bindSharedSqlBackend(backend, (uuid, action) -> action.run()));
            assertTrue(first.hasSharedSqlBackend()); assertTrue(second.hasSharedSqlBackend());
        } finally { first.getTimer().shutdownNow(); second.getTimer().shutdownNow(); }
    }

    @Test void retainedTicketTransactionKeepsItsRegisteredSchemaAfterQuietManagerClear() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class);
             var reconciler = org.mockito.Mockito.mockStatic(
                     com.bencodez.advancedcore.core.user.storage.sql.MysqlUserBackend.class);
             var facade = org.mockito.Mockito.mockConstruction(
                     com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            var fixture = operationFixture();
            fixture.manager.getKeys().add(new com.bencodez.advancedcore.api.user.usercache.keys.UserDataKeyString("custom"));
            org.mockito.Mockito.doCallRealMethod().when(fixture.reload.plugin).getLoadedUserManager();
            org.mockito.Mockito.doCallRealMethod().when(fixture.reload.plugin).getUserManager();
            var pooled = mock(com.bencodez.simpleapi.sql.mysql.MySQL.class);
            var connections = mock(com.bencodez.simpleapi.sql.mysql.ConnectionManager.class);
            when(fixture.owner.mysql().getMysql()).thenReturn(pooled);
            when(fixture.owner.mysql().getTableName()).thenReturn("captured_users");
            when(pooled.getConnectionManager()).thenReturn(connections);
            when(connections.getDbType()).thenReturn(com.bencodez.simpleapi.sql.mysql.DbType.MARIADB);
            var file = java.nio.file.Files.createTempFile("captured-user-transaction", ".db");
            String url = "jdbc:sqlite:" + file;
            UUID uuid = UUID.randomUUID();
            try (var connection = java.sql.DriverManager.getConnection(url); var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE captured_users (uuid TEXT PRIMARY KEY, custom TEXT)");
                statement.execute("INSERT INTO captured_users VALUES ('" + uuid + "', 'before')");
            }
            when(connections.getConnection()).thenAnswer(call -> {
                var delegate = java.sql.DriverManager.getConnection(url);
                // Execute real JDBC commit/rollback and row writes. SQLite does not
                // implement MySQL's row-lock suffix; this fixture removes only it.
                return java.lang.reflect.Proxy.newProxyInstance(java.sql.Connection.class.getClassLoader(),
                        new Class<?>[] { java.sql.Connection.class }, (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement") && args != null && args[0] instanceof String sql) {
                        args = args.clone(); args[0] = sql.replace(" FOR UPDATE", "");
                    }
                    try { return method.invoke(delegate, args); }
                    catch (java.lang.reflect.InvocationTargetException failure) { throw failure.getCause(); }
                });
            });
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            try {
                fixture.reload.plugin.onDisable();
                fixture.reload.plugin.setUserManager(null);
                assertEquals("updated", ticket.withOwner(owner -> fixture.manager.withAtomicUserTransaction(
                        uuid, UserStorage.MYSQL, java.util.Map.of(), transaction -> {
                    transaction.writeValues(java.util.Map.of("custom", new com.bencodez.simpleapi.sql.data.DataValueString("after")));
                    return "updated";
                })));
                try (var connection = java.sql.DriverManager.getConnection(url);
                     var statement = connection.createStatement();
                     var rows = statement.executeQuery("SELECT custom FROM captured_users")) {
                    assertTrue(rows.next()); assertEquals("after", rows.getString(1));
                }
            } finally {
                ticket.complete(); fixture.manager.getTimer().shutdownNow();
                var current = fixture.reload.plugin.getLoadedUserManager();
                if (current != null && current.getDataManager() != fixture.manager) current.getDataManager().getTimer().shutdownNow();
                java.nio.file.Files.deleteIfExists(file);
            }
        }
    }

    @Test void openShutdownManagerReadsCannotLatchAnEarlierNullManager() throws Exception {
        var fixture = reloadFixture();
        org.mockito.Mockito.doCallRealMethod().when(fixture.plugin).getLoadedUserManager();
        setPrivateField(fixture.plugin, "userManager", null);
        assertNull(fixture.plugin.getUserStorageShutdownManager());
        UserManager later = mock(UserManager.class);
        setPrivateField(fixture.plugin, "userManager", later);
        org.junit.jupiter.api.Assertions.assertSame(later, fixture.plugin.getUserStorageShutdownManager());
        try (var facade = org.mockito.Mockito.mockConstruction(
                com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            fixture.plugin.onDisable();
            fixture.plugin.setUserManager(null);
            org.junit.jupiter.api.Assertions.assertSame(later, fixture.plugin.getUserStorageShutdownManager());
        }
    }

    @Test void sameManagerSetterRemainsANoOpWhileItsTicketIsLive() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            try {
                org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                        () -> fixture.reload.plugin.setUserManager(fixture.reload.plugin.getLoadedUserManager()));
                assertEquals(fixture.owner, ticket.withOwner(owner -> owner));
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test void anotherManagerBoundToTheSameRuntimeCannotBorrowRegisteredManagerAdmission() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var foreign = new UserDataManager(fixture.reload.plugin);
            com.bencodez.advancedcore.api.user.usercache.SharedUserStorageOperation borrowed = null;
            try {
                foreign.bindSharedRuntime(fixture.runtime);
                borrowed = foreign.tryBeginSharedUserStorageOperation(fixture.owner);
                assertNull(borrowed);
                var valid = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                org.junit.jupiter.api.Assertions.assertNotNull(valid); valid.complete();
            } finally {
                if (borrowed != null) borrowed.complete();
                foreign.getTimer().shutdownNow(); fixture.manager.getTimer().shutdownNow();
            }
        }
    }

    @Test void cancelledQueuedCloseLeavesPreStorageReadsAvailable() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture(); var queued = new AtomicReference<Runnable>();
            try {
                fixture.runtime.closeAsync(queued::set);
                assertTrue(fixture.runtime.isRetiring(), "queued close preserves its established late-write fence");
                assertTrue(fixture.reload.plugin.captureSharedUserStorageShutdown().cleanupPermitted());
                assertFalse(fixture.runtime.isRetiring(), "shutdown revoked this unentered close before preparation");
                assertEquals("preparation", fixture.runtime.withStorageReadAdmission(() -> "preparation"));
                queued.get().run();
                assertFalse(fixture.runtime.isClosed());
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test void rejectedCloseRetiresBeforeAnExistingBlockingResultObserverRuns() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            var scope = fixture.runtime.storageAdmission().reserveClose(fixture.runtime);
            var rejection = new java.util.concurrent.RejectedExecutionException("synthetic close rejection");
            var close = scope.closeRuntime(task -> { throw rejection; }, () -> {});
            var observerEntered = new CountDownLatch(1); var releaseObserver = new CountDownLatch(1);
            var observedFailure = new AtomicReference<Throwable>();
            var observed = close.handle((ignored, failure) -> {
                while (failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null)
                    failure = failure.getCause();
                observedFailure.set(failure);
                observerEntered.countDown();
                try { assertTrue(releaseObserver.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new RuntimeException(interrupted); }
                return null;
            });
            var releasing = java.util.concurrent.Executors.newSingleThreadExecutor();
            java.util.concurrent.Future<?> completion = null;
            try {
                completion = releasing.submit(ticket::complete);
                assertTrue(observerEntered.await(5, TimeUnit.SECONDS));
                var next = org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                        () -> fixture.runtime.storageAdmission().reserve(fixture.runtime),
                        "a result observer cannot keep the rejected close reservation installed");
                next.abort();
                assertFalse(fixture.runtime.isClosed());
                verify(fixture.owner.mysql(), never()).close();
                releaseObserver.countDown();
                completion.get(5, TimeUnit.SECONDS); observed.toCompletableFuture().get(5, TimeUnit.SECONDS);
                org.junit.jupiter.api.Assertions.assertSame(rejection, observedFailure.get());
            } finally {
                releaseObserver.countDown(); ticket.complete();
                if (completion != null) completion.get(5, TimeUnit.SECONDS);
                releasing.shutdownNow(); fixture.manager.getTimer().shutdownNow();
            }
        }
    }

    @Test void inlineCloseDispatcherFailureCannotBecomeSuccessfulRetirement() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            var scope = fixture.runtime.storageAdmission().reserveClose(fixture.runtime);
            RuntimeException failure = new IllegalStateException("synthetic close dispatcher failure");
            try {
                var close = scope.closeRuntime(task -> { task.run(); throw failure; }, () -> {});
                assertFalse(close.toCompletableFuture().isDone());
                ticket.complete();
                var thrown = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> close.toCompletableFuture().get(5, TimeUnit.SECONDS));
                org.junit.jupiter.api.Assertions.assertSame(failure, thrown.getCause());
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test void closeObserverCanReserveNextRuntimeAfterInlineDispatcherExits() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            var scope = fixture.runtime.storageAdmission().reserveClose(fixture.runtime);
            var close = scope.closeRuntime(Runnable::run, () -> {});
            var next = new AtomicReference<SharedUserDataRuntime>();
            var observed = close.thenRun(() -> {
                SqlUserBackend backend = mock(SqlUserBackend.class);
                when(backend.isOpen()).thenReturn(true);
                UserCacheOwner cache = mock(UserCacheOwner.class);
                when(cache.storageAdmission()).thenReturn(fixture.runtime.storageAdmission());
                next.set(new SharedUserDataRuntime(backend, cache));
            });
            try {
                ticket.complete();
                observed.toCompletableFuture().get(5, TimeUnit.SECONDS);
                org.junit.jupiter.api.Assertions.assertNotNull(next.get());
            } finally {
                ticket.complete();
                if (next.get() != null) next.get().closeAsync(Runnable::run).toCompletableFuture().get(5, TimeUnit.SECONDS);
                fixture.manager.getTimer().shutdownNow();
            }
        }
    }

    @Test void failedPredecessorCloseRetryMarksNativeRetirementUnconfirmed() throws Exception {
        SqlUserBackend predecessor = mock(SqlUserBackend.class), replacement = mock(SqlUserBackend.class);
        when(predecessor.isOpen()).thenReturn(true); when(replacement.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class); when(cache.cachedUsers()).thenReturn(java.util.Set.of());
        var runtime = new SharedUserDataRuntime(predecessor, cache);
        org.mockito.Mockito.doThrow(new IllegalStateException("synthetic predecessor close failure")).when(predecessor).close();
        runtime.replaceBackend(replacement, () -> {});
        org.junit.jupiter.api.Assertions.assertSame(predecessor, getPrivateField(runtime, "pendingBackendClose"));
        assertRequestFailed(runtime.closeAsync(Runnable::run));
        assertFalse(runtime.storageAdmission().nativeStateConfirmed());
    }

    @Test
    void directCloseRejectsHeldOperationBeforeRetiringProvider() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            try {
                var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                try {
                    assertThrows(IllegalStateException.class, fixture.runtime::close);
                    assertFalse(fixture.runtime.isRetiring());
                    assertTrue(fixture.runtime.backend().isOpen());
                } finally { ticket.complete(); }
                fixture.runtime.close();
                assertTrue(fixture.runtime.isClosed());
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void maintenanceRejectsHeldOperationBeforeRunningCaller() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            try {
                var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
                try {
                    assertThrows(IllegalStateException.class,
                            () -> fixture.runtime.runStorageMaintenance(calls::incrementAndGet));
                    assertEquals(0, calls.get());
                } finally { ticket.complete(); }
                fixture.runtime.runStorageMaintenance(calls::incrementAndGet);
                assertEquals(1, calls.get());
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void rawSetterRejectsHeldOperationAndCannotRestoreClosedProviderEligibility() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            try {
                var plugin = fixture.reload.plugin;
                var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                try {
                    assertThrows(IllegalStateException.class, () -> plugin.setMysql(null));
                    assertSame(fixture.owner.mysql(), plugin.getMysql());
                    verify(fixture.owner.mysql(), never()).close();
                } finally { ticket.complete(); }
                plugin.setMysql(null);
                verify(fixture.owner.mysql()).close();
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner));
                plugin.setMysql(fixture.owner.mysql());
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner),
                        "equal identities cannot certify a provider previously closed by the SDK");
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void managerCloseWaitsForTicketBeforeDetachmentAndNativeCallback() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            java.util.concurrent.atomic.AtomicInteger nativeCalls = new java.util.concurrent.atomic.AtomicInteger();
            try {
                var closed = fixture.manager.closeSharedRuntimeAsyncCompletion(nativeCalls::incrementAndGet);
                assertTrue(fixture.manager.hasSharedRuntime(), "live ticket must keep the captured runtime attached");
                assertFalse(closed.toCompletableFuture().isDone());
                assertEquals(0, nativeCalls.get());
                ticket.complete();
                closed.toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(1, nativeCalls.get());
                assertFalse(fixture.manager.hasSharedRuntime());
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void heldTicketDisableNeverEntersPlatformCleanupOrReopensAfterSettlement() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class);
                var lifecycle = org.mockito.Mockito.mockConstruction(
                        com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            try {
                fixture.reload.plugin.onDisable();
                assertEquals(1, lifecycle.constructed().size(), "incomplete disable routes independent overflow preparation");
                verify(lifecycle.constructed().getFirst()).shutdown(org.mockito.ArgumentMatchers.anyLong());
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner));
                ticket.complete();
                fixture.reload.plugin.onDisable();
                assertEquals(1, lifecycle.constructed().size(), "later quiescence cannot start another lifecycle pass");
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner));
                assertTrue(fixture.runtime.backend().isOpen());
                assertFalse(fixture.manager.getTimer().isShutdown());
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void rawAsyncCloseDoesNotSubmitOrMarkRetiringWhileOperationIsHeld() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            var submitted = new AtomicReference<Runnable>();
            try {
                var close = fixture.runtime.closeAsync(submitted::set);
                assertNull(submitted.get(), "no final writer may be submitted ahead of producer drain");
                assertFalse(fixture.runtime.isRetiring());
                ticket.complete();
                assertTrue(submitted.get() != null);
                submitted.get().run();
                close.toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(fixture.runtime.isClosed());
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void competingBootstrapCannotPublishRouteAroundExistingTicket() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            var other = new UserDataManager(fixture.reload.plugin);
            try {
                var backend = new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, fixture.owner.mysql(), null);
                assertThrows(IllegalStateException.class, () -> new SharedUserDataRuntime(backend,
                        new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(other)));
                assertNull(other.sharedNativeUserStorageOwner(), "rejected bootstrap must not publish even an initial route");
                assertSame(fixture.owner, fixture.manager.sharedNativeUserStorageOwner());
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); other.getTimer().shutdownNow(); }
        }
    }

    @Test
    void capacityAndObserverTamperingCannotReleaseProducerCustody() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var tickets = new ArrayList<com.bencodez.advancedcore.api.user.usercache.SharedUserStorageOperation>();
            try {
                for (int i = 0; i < 64; i++) {
                    var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                    assertTrue(ticket != null); tickets.add(ticket);
                }
                tickets.getFirst().completion().toCompletableFuture().complete(null);
                tickets.get(1).completion().toCompletableFuture().cancel(true);
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner));
                tickets.getFirst().complete();
                var next = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                assertTrue(next != null); tickets.add(next);
                assertThrows(IllegalStateException.class, () -> tickets.getFirst().withOwner(owner -> null));
            } finally { tickets.forEach(ticket -> ticket.complete()); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void notificationFailureCannotStrandTheReplacementReservation() {
        var cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        var previous = mock(SqlUserBackend.class);
        var replacement = mock(SqlUserBackend.class);
        when(previous.isOpen()).thenReturn(true); when(replacement.isOpen()).thenReturn(true);
        var runtime = new SharedUserDataRuntime(previous, cache);
        doThrow(new IllegalStateException("notification failed")).when(cache).dispatchAllNotifications();
        assertThrows(IllegalStateException.class,
                () -> runtime.replaceBackend(replacement, () -> { throw new IllegalStateException("not committed"); }));
        doNothing().when(cache).dispatchAllNotifications();
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> CompletableFuture.runAsync(
                () -> runtime.replaceBackend(replacement)).get(5, TimeUnit.SECONDS),
                "failed notification must release admission for a different worker");
        assertSame(replacement, runtime.backend());
    }

    @Test
    void enteredReplacementDispatcherRemainsInShutdownCustodyUntilItsExit() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            var submitted = new AtomicReference<Runnable>();
            var result = new AtomicReference<CompletionStage<Void>>();
            Thread dispatcher = new Thread(() -> result.set(fixture.manager.replaceSharedSqlBackendAsync(
                    new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, mock(MySQL.class), null),
                    () -> {}, task -> {
                        submitted.set(task); entered.countDown();
                        try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                        catch (InterruptedException failure) { throw new AssertionError(failure); }
                    })), "entered-storage-dispatcher");
            try {
                dispatcher.start(); assertTrue(entered.await(5, TimeUnit.SECONDS));
                var shutdown = fixture.reload.plugin.captureSharedUserStorageShutdown();
                assertFalse(shutdown.cleanupPermitted(), "entered dispatch is actual producer custody");
                assertFalse(shutdown.quiescence().toCompletableFuture().isDone());
                release.countDown(); dispatcher.join(5000); assertFalse(dispatcher.isAlive());
                shutdown.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertRequestFailed(result.get());
                submitted.get().run(); // A stale callback may never arrive; settlement must already be truthful.
                assertSame(fixture.owner.mysql(), fixture.reload.plugin.getMysql());
                assertTrue(fixture.runtime.backend().isOpen());
            } finally { release.countDown(); dispatcher.join(5000); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void ambiguousNativeCloseRetainsShutdownOwnersEvenWhenIdentitiesStillMatch() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            try {
                doThrow(new IllegalStateException("close outcome unknown")).when(fixture.owner.mysql()).close();
                assertThrows(IllegalStateException.class, () -> fixture.reload.plugin.setMysql(null));
                assertSame(fixture.owner.mysql(), fixture.reload.plugin.getMysql());
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner));
                var shutdown = fixture.reload.plugin.captureSharedUserStorageShutdown();
                assertFalse(shutdown.cleanupPermitted(), "actor exit cannot certify an ambiguous native close");
                assertTrue(fixture.runtime.backend().isOpen());
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void successfulManagedReplacementAdmitsOnlyItsNewCoherentNativeOwner() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            try {
                var operation = fixture.reload.plugin.beginSharedUserStorageReload(true);
                fixture.reload.main.getFirst().run(); fixture.reload.async.getFirst().run();
                fixture.manager.getTimer().submit(() -> {}).get(5, TimeUnit.SECONDS);
                assertFalse(operation.result().toCompletableFuture().isCompletedExceptionally());
                var replacement = fixture.reload.plugin.getNativeUserStorageOwner();
                assertTrue(replacement.mysql() != fixture.owner.mysql());
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner));
                var ticket = fixture.manager.tryBeginSharedUserStorageOperation(replacement);
                assertTrue(ticket != null, "managed paired publication must restore only proved replacement eligibility");
                try { assertSame(replacement, ticket.withOwner(owner -> owner)); }
                finally { ticket.complete(); }
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void managedSetupReservesBeforeConstructingEvenAfterManagerReassignment() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            var other = new UserDataManager(fixture.reload.plugin);
            try {
                when(fixture.reload.plugin.getLoadedUserManager().getDataManager()).thenReturn(other);
                int constructed = mysql.constructed().size();
                assertThrows(IllegalStateException.class, () -> fixture.reload.plugin.loadUserAPI(UserStorage.MYSQL));
                assertEquals(constructed, mysql.constructed().size(), "denied setup must not construct an unpublished native provider");
                verify(fixture.owner.mysql(), never()).close();
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); other.getTimer().shutdownNow(); }
        }
    }

    @Test
    void quietConversionRestoresEligibilityOnlyForAnUnclosedPredecessor() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class);
                var tables = org.mockito.Mockito.mockConstruction(com.bencodez.advancedcore.api.user.userstorage.sql.UserTable.class);
                var databases = org.mockito.Mockito.mockConstruction(Database.class, (database, context) -> {
                    var sqlite = mock(SQLite.class); when(database.getDB()).thenReturn(sqlite);
                })) {
            var fixture = operationFixture();
            doNothing().when(fixture.reload.plugin).debug(any(String.class));
            try {
                when(fixture.reload.plugin.getUserManager().getAllKeys(UserStorage.MYSQL)).thenReturn(new HashMap<>());
                fixture.reload.plugin.convertDataStorage(UserStorage.MYSQL, UserStorage.SQLITE);
                assertSame(fixture.owner, fixture.reload.plugin.getNativeUserStorageOwner());
                assertSame(fixture.owner.mysql(), fixture.reload.plugin.getMysql());
                verify(fixture.owner.mysql(), never()).close();
                var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                assertTrue(ticket != null, "conversion must not lose the proved live predecessor");
                ticket.complete();
                fixture.reload.plugin.setMysql(fixture.owner.mysql()); // Legacy setter closes even an equal provider.
                fixture.reload.plugin.convertDataStorage(UserStorage.MYSQL, UserStorage.SQLITE);
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner),
                        "conversion cannot recertify an old provider after its known close");
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void queuedReplacementObserverCannotHoldShutdownAdmissionOpen() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var queued = new AtomicReference<Runnable>();
            var observerEntered = new CountDownLatch(1); var releaseObserver = new CountDownLatch(1);
            var returned = new CountDownLatch(1); var failure = new AtomicReference<Throwable>();
            var result = fixture.manager.replaceSharedSqlBackendAsync(
                    new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, mock(MySQL.class), null),
                    () -> {}, queued::set);
            result.whenComplete((ignored, error) -> {
                observerEntered.countDown();
                try { assertTrue(releaseObserver.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException thrown) { throw new AssertionError(thrown); }
            });
            Thread disable = new Thread(() -> {
                try { fixture.reload.plugin.captureSharedUserStorageShutdown(); }
                catch (Throwable thrown) { failure.set(thrown); }
                finally { returned.countDown(); }
            }, "result-observer-disable");
            try {
                disable.start(); assertTrue(observerEntered.await(5, TimeUnit.SECONDS));
                assertTrue(returned.await(1, TimeUnit.SECONDS), "an arbitrary observer cannot delay lifecycle admission closure");
            } finally {
                releaseObserver.countDown(); disable.join(5000); fixture.manager.getTimer().shutdownNow();
            }
            assertFalse(disable.isAlive()); assertNull(failure.get());
        }
    }

    @Test
    void pendingNativePredecessorClosePreventsSuccessfulShutdownDecision() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            try {
                doNothing().when(fixture.reload.plugin).debug(any(Throwable.class));
                doThrow(new IllegalStateException("predecessor close unknown")).when(fixture.owner.mysql()).close();
                var operation = fixture.reload.plugin.beginSharedUserStorageReload(true);
                fixture.reload.main.getFirst().run(); fixture.reload.async.getFirst().run();
                fixture.manager.getTimer().submit(() -> {}).get(5, TimeUnit.SECONDS);
                assertFalse(operation.result().toCompletableFuture().isCompletedExceptionally());
                var replacement = fixture.reload.plugin.getNativeUserStorageOwner();
                doNothing().when(fixture.owner.mysql()).close();
                CompletableFuture.runAsync(fixture.reload.plugin::closePendingNativeUserStorageOwners).get(5, TimeUnit.SECONDS);
                verify(fixture.owner.mysql(), org.mockito.Mockito.times(2)).close();
                var shutdown = fixture.reload.plugin.captureSharedUserStorageShutdown();
                assertFalse(shutdown.cleanupPermitted(), "unknown predecessor ownership must survive actor quiescence");
                assertSame(replacement, fixture.reload.plugin.getNativeUserStorageOwner());
                verify(replacement.mysql(), never()).close();
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void liveTicketContinuationReconcilesCapturedOwnerAfterIncompleteShutdown() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            try {
                var shutdown = fixture.reload.plugin.captureSharedUserStorageShutdown();
                assertFalse(shutdown.cleanupPermitted());
                assertThrows(IllegalStateException.class, () -> fixture.manager.withSharedNativeUserStorage(owner -> owner));
                var reconciled = CompletableFuture.supplyAsync(() -> ticket.withOwner(owner ->
                        fixture.manager.withSharedNativeUserStorage(actual -> {
                            assertSame(fixture.owner, owner); return actual;
                        }))).get(5, TimeUnit.SECONDS);
                assertSame(fixture.owner, reconciled);
                ticket.complete();
                shutdown.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertFalse(fixture.reload.plugin.captureSharedUserStorageShutdown().cleanupPermitted());
                assertTrue(fixture.runtime.backend().isOpen());
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void disableWithALiveTicketSavesItsManagerWithoutAnyReload() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            try {
                fixture.reload.plugin.onDisable();
                assertFalse(fixture.reload.plugin.captureSharedUserStorageShutdown().cleanupPermitted());
                verify(fixture.manager).flushRetainedSharedRuntimeAsync();
                fixture.manager.flushRetainedSharedRuntimeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertSame(fixture.owner, ticket.withOwner(owner -> owner));
                assertTrue(fixture.runtime.backend().isOpen());
                verify(fixture.owner.mysql(), never()).close();
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void retainedManagerFlushesAgainAfterLastAdmittedContinuation() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            var first = new CompletableFuture<Void>();
            var last = new CompletableFuture<Void>();
            var continued = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(call -> {
                boolean late = continued.get();
                var save = (java.util.concurrent.CompletionStage<?>) call.callRealMethod();
                save.whenComplete((ignored, failure) -> {
                    var observed = late ? last : first;
                    if (failure == null) observed.complete(null);
                    else observed.completeExceptionally(failure);
                });
                return save;
            }).when(fixture.manager).flushRetainedSharedRuntimeAsync();
            try {
                fixture.reload.plugin.onDisable();
                first.get(5, TimeUnit.SECONDS);
                ticket.withOwner(owner -> { continued.set(true); return owner; });
                assertFalse(last.isDone());
                ticket.complete();
                last.get(5, TimeUnit.SECONDS);
                assertFalse(fixture.reload.plugin.captureSharedUserStorageShutdown().cleanupPermitted());
                verify(fixture.owner.mysql(), never()).close();
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void failedNativeRetirementCallbackCannotAuthorizeLaterPlatformCleanup() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            try {
                var retirement = fixture.manager.closeSharedRuntimeAsyncCompletion(() -> {
                    throw new IllegalStateException("native retirement unknown");
                });
                assertRequestFailed(retirement);
                assertFalse(fixture.reload.plugin.captureSharedUserStorageShutdown().cleanupPermitted(),
                        "failed native retirement cannot become successful shutdown after actor exit");
                verify(fixture.owner.mysql(), never()).close();
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void shutdownManagerSetterRemainsQuietWithoutLosingCapturedRetirementOwner() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            org.mockito.Mockito.doCallRealMethod().when(fixture.reload.plugin).getLoadedUserManager();
            var original = fixture.reload.plugin.getLoadedUserManager();
            try {
                assertTrue(fixture.reload.plugin.captureSharedUserStorageShutdown().cleanupPermitted());
                org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> fixture.reload.plugin.setUserManager(null));
                assertNull(fixture.reload.plugin.getLoadedUserManager());
                var platform = new com.bencodez.advancedcore.bukkit.runtime.BukkitRuntimePlatform(fixture.reload.plugin);
                Object captured = getPrivateField(platform, "userStorageAdmission");
                var manager = captured.getClass().getDeclaredMethod("manager"); manager.setAccessible(true);
                var users = captured.getClass().getDeclaredMethod("users"); users.setAccessible(true);
                assertSame(original, users.invoke(captured));
                assertSame(fixture.manager, manager.invoke(captured));
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void incompleteShutdownManagerSetterKeepsCapturedTicketCustody() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            try {
                var shutdown = fixture.reload.plugin.captureSharedUserStorageShutdown();
                assertFalse(shutdown.cleanupPermitted());
                org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> fixture.reload.plugin.setUserManager(null));
                assertSame(fixture.owner, ticket.withOwner(owner -> owner));
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner));
                ticket.complete();
                shutdown.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertFalse(shutdown.cleanupPermitted());
                verify(fixture.owner.mysql(), never()).close();
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void optionalTicketRejectsBackendWithDifferentPhysicalMysql() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture(); var manager = new UserDataManager(fixture.reload.plugin);
            try {
                when(fixture.reload.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
                var backend = new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, mock(MySQL.class), null);
                var runtime = new SharedUserDataRuntime(backend,
                        new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(manager));
                manager.bindSharedRuntime(runtime);
                assertNull(manager.tryBeginSharedUserStorageOperation(fixture.owner),
                        "native owner and checked backend cannot refer to different physical providers");
            } finally { fixture.manager.getTimer().shutdownNow(); manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void opaqueNativeRetirementCallbackDeclinesOptionalProofButKeepsOrdinaryBridgeUsable() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture(); var replacement = new UserDataManager(fixture.reload.plugin);
            try {
                when(fixture.reload.plugin.getLoadedUserManager().getDataManager()).thenReturn(replacement);
                var runtime = new SharedUserDataRuntime(
                        new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, fixture.owner.mysql(), null),
                        new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(replacement));
                replacement.bindSharedRuntime(runtime);
                fixture.manager.closeSharedRuntimeAsyncCompletion(() -> {}).toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertNull(replacement.tryBeginSharedUserStorageOperation(fixture.owner),
                        "an opaque native-retirement callback cannot prove the provider stayed open");
                assertEquals("ordinary", runtime.withStorageReadAdmission(() -> "ordinary"));
                org.junit.jupiter.api.Assertions.assertSame(fixture.owner.mysql(),
                        replacement.withSharedNativeUserStorage(owner -> owner.mysql()));
                verify(fixture.owner.mysql(), never()).close();
            } finally { fixture.manager.getTimer().shutdownNow(); replacement.getTimer().shutdownNow(); }
        }
    }

    @Test
    void oldNonOwningRuntimeClosePreservesNewGenerationEligibility() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture(); var replacement = new UserDataManager(fixture.reload.plugin);
            try {
                when(fixture.reload.plugin.getLoadedUserManager().getDataManager()).thenReturn(replacement);
                var runtime = new SharedUserDataRuntime(
                        new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, fixture.owner.mysql(), null),
                        new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(replacement));
                replacement.bindSharedRuntime(runtime);
                fixture.runtime.close();
                var ticket = replacement.tryBeginSharedUserStorageOperation(fixture.owner);
                assertTrue(ticket != null, "closing only an old bridge must not invalidate the live physical provider");
                ticket.complete();
                verify(fixture.owner.mysql(), never()).close();
            } finally { fixture.manager.getTimer().shutdownNow(); replacement.getTimer().shutdownNow(); }
        }
    }

    @Test
    void rawCloseObserverCannotBlockShutdownOrProducerDrain() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture(); var queued = new AtomicReference<Runnable>();
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var returned = new CountDownLatch(1);
            var failure = new AtomicReference<Throwable>();
            var result = fixture.runtime.closeAsync(queued::set);
            result.whenComplete((ignored, error) -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            });
            Thread disable = new Thread(() -> {
                try { fixture.reload.plugin.captureSharedUserStorageShutdown(); }
                catch (Throwable thrown) { failure.set(thrown); }
                finally { returned.countDown(); }
            }, "raw-close-observer-shutdown");
            try {
                disable.start(); assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(returned.await(1, TimeUnit.SECONDS), "public observers cannot hold private shutdown settlement");
                assertTrue(fixture.reload.plugin.captureSharedUserStorageShutdown().quiescence().toCompletableFuture().isDone());
            } finally { release.countDown(); disable.join(5000); fixture.manager.getTimer().shutdownNow(); }
            assertFalse(disable.isAlive()); assertNull(failure.get());
        }
    }

    @Test
    void cancelThenThrowKeepsDispatcherFailureAndRetiresBeforeChainedClose() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var failure = new IllegalStateException("synthetic cancellation dispatcher failure");
            var publications = new java.util.concurrent.atomic.AtomicInteger();
            var nativeCloses = new java.util.concurrent.atomic.AtomicInteger();
            var chained = new AtomicReference<CompletionStage<Void>>();
            var predecessor = fixture.runtime.backend();
            try {
                var result = fixture.manager.replaceSharedSqlBackendAsync(
                        new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, mock(MySQL.class), null),
                        publications::incrementAndGet, task -> {
                            assertTrue(((java.util.concurrent.Future<?>) task).cancel(false));
                            chained.set(fixture.manager.closeSharedRuntimeAsyncCompletion(nativeCloses::incrementAndGet));
                            assertFalse(chained.get().toCompletableFuture().isDone());
                            throw failure;
                        });
                Throwable actual = result.handle((ignored, error) -> error).toCompletableFuture().get(5, TimeUnit.SECONDS);
                Throwable retirement = chained.get().handle((ignored, error) -> error).toCompletableFuture().get(5, TimeUnit.SECONDS);
                while (actual instanceof java.util.concurrent.CompletionException) actual = actual.getCause();
                assertSame(failure, actual, "the actual dispatcher failure must remain primary after cancellation");
                while (retirement instanceof java.util.concurrent.CompletionException) retirement = retirement.getCause();
                assertSame(failure, retirement);
                assertTrue(java.util.Arrays.stream(actual.getSuppressed())
                        .anyMatch(error -> error instanceof java.util.concurrent.CancellationException));
                assertEquals(0, publications.get());
                assertEquals(1, nativeCloses.get());
                assertSame(predecessor, fixture.runtime.backend());
                assertTrue(fixture.runtime.isClosed());
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void chainedManagerCloseWaitsForInlineReplacementDispatcherExit() throws Exception {
        assertChainedManagerCloseAfterDispatcherExit(false);
    }

    @Test
    void chainedManagerClosePreservesThrowAfterInlineWriter() throws Exception {
        assertChainedManagerCloseAfterDispatcherExit(true);
    }

    private void assertChainedManagerCloseAfterDispatcherExit(boolean failDispatch) throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            var replacementResult = new AtomicReference<CompletionStage<Void>>();
            Thread dispatch = new Thread(() -> replacementResult.set(fixture.manager.replaceSharedSqlBackendAsync(
                    new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, fixture.owner.mysql(), null),
                    () -> {}, task -> {
                        task.run(); entered.countDown();
                        try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                        catch (InterruptedException e) { throw new AssertionError(e); }
                        if (failDispatch) throw new IllegalStateException("synthetic dispatcher failure after writer");
                    })), "inline-replacement-dispatch");
            try {
                dispatch.start(); assertTrue(entered.await(5, TimeUnit.SECONDS));
                var nativeCalls = new java.util.concurrent.atomic.AtomicInteger();
                var close = fixture.manager.closeSharedRuntimeAsyncCompletion(nativeCalls::incrementAndGet);
                assertFalse(close.toCompletableFuture().isDone(), "accepted close must retain its chain until dispatcher exits");
                release.countDown(); dispatch.join(5000); assertFalse(dispatch.isAlive());
                if (failDispatch) {
                    assertRequestFailed(replacementResult.get()); assertRequestFailed(close);
                } else {
                    replacementResult.get().toCompletableFuture().get(5, TimeUnit.SECONDS);
                    close.toCompletableFuture().get(5, TimeUnit.SECONDS);
                }
                assertEquals(1, nativeCalls.get());
            } finally { release.countDown(); dispatch.join(5000); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void preCleanupFlushFailureDoesNotPoisonNativeConfirmation() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var cache = org.mockito.Mockito.spy((UserCacheOwner) getPrivateField(fixture.runtime, "cacheOwner"));
            setPrivateField(fixture.runtime, "cacheOwner", cache);
            doThrow(new IllegalStateException("synthetic flush failure")).doReturn(Set.of()).when(cache).cachedUsers();
            try {
                assertRequestFailed(fixture.runtime.closeAsync(Runnable::run));
                assertTrue(fixture.runtime.storageAdmission().nativeStateConfirmed(),
                        "failure before backend/native close is not an ambiguous native retirement");
                assertTrue(fixture.runtime.backend().isOpen());
                fixture.runtime.closeAsync(Runnable::run).toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(fixture.reload.plugin.captureSharedUserStorageShutdown().cleanupPermitted());
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void pendingDrainIsRejectedBeforeReadingMutableNativeConfirmation() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var admission = org.mockito.Mockito.spy(fixture.reload.plugin.getSharedUserStorageAdmission());
            setPrivateField(fixture.reload.plugin, "storageAdmission", admission);
            var entered = new CountDownLatch(1); var failClose = new CountDownLatch(1);
            var closeResult = new AtomicReference<CompletableFuture<Void>>();
            doAnswer(call -> {
                entered.countDown(); assertTrue(failClose.await(5, TimeUnit.SECONDS));
                throw new IllegalStateException("synthetic uncertain native close");
            }).when(fixture.owner.mysql()).close();
            try {
                closeResult.set(CompletableFuture.runAsync(() -> {
                    try { fixture.reload.plugin.setMysql(null); }
                    catch (IllegalStateException expected) { /* simulated native failure */ }
                }));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var shutdown = fixture.reload.plugin.captureSharedUserStorageShutdown();
                assertFalse(shutdown.cleanupPermitted(), "pending drain cannot be certified with an earlier native sample");
                verify(admission, never()).nativeStateConfirmed();
            } finally { failClose.countDown(); closeResult.get().get(5, TimeUnit.SECONDS); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void secondCaptureDoesNotAbortAnAuthorizedQueuedLifecycleClose() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var admission = org.mockito.Mockito.spy(fixture.reload.plugin.getSharedUserStorageAdmission());
            setPrivateField(fixture.reload.plugin, "storageAdmission", admission);
            setPrivateField(fixture.runtime, "admission", admission);
            var paused = new CountDownLatch(1); var release = new CountDownLatch(1);
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            doAnswer(call -> {
                if (calls.incrementAndGet() == 1) { paused.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); }
                return call.callRealMethod();
            }).when(admission).stop(any());
            var second = CompletableFuture.supplyAsync(fixture.reload.plugin::captureSharedUserStorageShutdown);
            var queued = new AtomicReference<Runnable>();
            try {
                assertTrue(paused.await(5, TimeUnit.SECONDS));
                assertTrue(fixture.reload.plugin.captureSharedUserStorageShutdown().cleanupPermitted());
                var close = fixture.runtime.closeAsync(queued::set);
                assertTrue(queued.get() != null);
                release.countDown(); second.get(5, TimeUnit.SECONDS);
                assertFalse(close.toCompletableFuture().isDone(), "a second capture must leave the authorized close admitted");
                queued.get().run(); close.toCompletableFuture().get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown(); second.handle((value, error) -> null).get(5, TimeUnit.SECONDS);
                if (queued.get() != null && !fixture.runtime.isClosed()) queued.get().run();
                fixture.manager.getTimer().shutdownNow();
            }
        }
    }

    @Test
    void readCallbackRejectsCloseBeforeJoiningAlreadyQueuedWriter() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var queued = new AtomicReference<Runnable>();
            var accepted = new AtomicReference<CompletionStage<Void>>();
            try {
                fixture.runtime.withStorageReadAdmission(() -> {
                    accepted.set(CompletableFuture.supplyAsync(() -> fixture.runtime.closeAsync(queued::set)).join());
                    assertTrue(queued.get() != null, "writer accepted while this ordinary reader remains admitted");
                    assertThrows(IllegalStateException.class, () -> fixture.runtime.closeAsync(Runnable::run),
                            "a reentrant async observer must reject before coalescing");
                    assertThrows(IllegalStateException.class, fixture.runtime::close,
                            "direct close must not wait for the writer while retaining its read lock");
                    assertFalse(accepted.get().toCompletableFuture().isDone());
                    return null;
                });
                queued.get().run();
                accepted.get().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(fixture.runtime.isClosed());
            } finally {
                if (queued.get() != null && !fixture.runtime.isClosed()) queued.get().run();
                fixture.manager.getTimer().shutdownNow();
            }
        }
    }

    @Test
    void directCloseJoinsAcceptedQueuedCloseWithoutASecondReservation() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var queued = new AtomicReference<Runnable>();
            CompletableFuture<Void> direct = null;
            try {
                var async = fixture.runtime.closeAsync(queued::set);
                assertTrue(queued.get() != null);
                var observed = new CountDownLatch(1);
                var request = (CompletionStage<?>) getPrivateField(fixture.runtime, "closeRequest");
                @SuppressWarnings("unchecked")
                CompletionStage<Void> checkpoint = mock(CompletionStage.class);
                when(checkpoint.toCompletableFuture()).thenAnswer(call -> {
                    return new CompletableFuture<Void>() {
                        @Override public Void join() {
                            observed.countDown();
                            request.toCompletableFuture().join(); return null;
                        }
                    };
                });
                setPrivateField(fixture.runtime, "closeRequest", checkpoint);
                direct = CompletableFuture.runAsync(fixture.runtime::close);
                assertTrue(observed.await(5, TimeUnit.SECONDS), "direct caller must actually join accepted retirement before writer release");
                assertFalse(direct.isDone());
                queued.get().run();
                async.toCompletableFuture().get(5, TimeUnit.SECONDS);
                direct.get(5, TimeUnit.SECONDS);
                assertTrue(fixture.runtime.isClosed());
            } finally {
                if (queued.get() != null && !fixture.runtime.isClosed()) queued.get().run();
                if (direct != null) direct.handle((ok, failure) -> null).get(5, TimeUnit.SECONDS);
                fixture.manager.getTimer().shutdownNow();
            }
        }
    }

    @Test
    void directCloseRejectsBeforeWaitingOnAsyncCloseHeldByTicket() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            var queued = new AtomicReference<Runnable>();
            try {
                var async = fixture.runtime.closeAsync(queued::set);
                assertThrows(IllegalStateException.class, fixture.runtime::close);
                assertFalse(async.toCompletableFuture().isDone());
                assertNull(queued.get());
                assertFalse(fixture.runtime.isRetiring());
                ticket.complete();
                assertTrue(queued.get() != null);
                queued.get().run();
                async.toCompletableFuture().get(5, TimeUnit.SECONDS);
                fixture.runtime.close();
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    private static void rejectForeignStopProof(SharedUserDataRuntime.StorageAdmission admission, String name) throws Exception {
        Method method = java.util.Arrays.stream(admission.getClass().getMethods())
                .filter(candidate -> candidate.getName().equals(name)).findFirst().orElseThrow();
        var rejected = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> method.invoke(admission, method.getParameterCount() == 0 ? new Object[0] : new Object[] { new Object() }));
        assertTrue(rejected.getCause() instanceof IllegalArgumentException);
    }

    @Test
    void publicCoordinatorCannotCloseProductionRootsWithoutPrivateProof() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            try {
                rejectForeignStopProof(fixture.reload.plugin.getSharedUserStorageAdmission(), "closeRoots");
                var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                assertTrue(ticket != null, "rejected control must leave roots usable");
                ticket.complete();
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void publicCoordinatorCannotAbortProductionReservationWithoutPrivateProof() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var admission = fixture.reload.plugin.getSharedUserStorageAdmission();
            var reserved = admission.reserve(fixture.runtime);
            try {
                rejectForeignStopProof(admission, "stop");
                var dispatched = new java.util.concurrent.atomic.AtomicBoolean();
                reserved.dispatchReplacement(Runnable::run, () -> dispatched.set(true));
                assertTrue(dispatched.get());
                assertFalse(admission.isStopping());
            } finally { reserved.abort(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void zeroTicketPreStorageHookCanUseOrdinaryWorkerStorageBeforeRetirement() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var workerRead = new AtomicReference<CompletableFuture<AdvancedCorePlugin.UserStorageOwner>>();
            try {
                doReturn(true).when(fixture.reload.plugin).isLoadUserData();
                doAnswer(call -> {
                    var read = CompletableFuture.supplyAsync(() -> fixture.manager.withSharedNativeUserStorage(owner -> owner));
                    workerRead.set(read); return read.thenApply(owner -> null);
                }).when(fixture.reload.plugin).onBeforeStorageShutdown();
                var platform = new com.bencodez.advancedcore.bukkit.runtime.BukkitRuntimePlatform(fixture.reload.plugin);
                assertTrue(platform.producerShutdown().cleanupPermitted());
                platform.beforeExecutorShutdown().stream().filter(cleanup -> cleanup.name().equals("user storage"))
                        .findFirst().orElseThrow().action().run();
                org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> {
                    assertSame(fixture.owner, workerRead.get().get(5, TimeUnit.SECONDS));
                    platform.beforeExecutorShutdownCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
                }, "normal pre-storage worker work must remain admitted before final close");
                assertTrue(fixture.runtime.isClosed());
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void rawAcquisitionCannotAdmitForeignUnboundRuntimeUsingTheSameMysql() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            SharedUserDataRuntime.OperationLease raw = null;
            try {
                var cache = mock(UserCacheOwner.class);
                var admission = fixture.reload.plugin.getSharedUserStorageAdmission();
                when(cache.storageAdmission()).thenReturn(admission);
                var foreign = new SharedUserDataRuntime(new BukkitSqlUserBackend(fixture.reload.plugin,
                        UserStorage.MYSQL, fixture.owner.mysql(), null), cache);
                raw = foreign.tryBeginOperation(fixture.owner);
                assertNull(raw, "a matching MySQL object cannot certify an unbound runtime");
                var legitimate = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                assertTrue(legitimate != null); legitimate.complete();
            } finally { if (raw != null) raw.settle(null); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void ticketFirstManagerReassignmentRejectsBeforeChangingThePluginField() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var original = fixture.reload.plugin.getLoadedUserManager();
            setPrivateField(fixture.reload.plugin, "userManager", original);
            var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
            try {
                assertThrows(IllegalStateException.class, () -> fixture.reload.plugin.setUserManager(mock(UserManager.class)));
                assertSame(original, getPrivateField(fixture.reload.plugin, "userManager"));
            } finally { ticket.complete(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void managerFirstReassignmentInvalidatesOldProofWithoutCallingCustomMetadata() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var custom = org.mockito.Mockito.mock(UserManager.class,
                    org.mockito.Mockito.withSettings().extraInterfaces(Runnable.class));
            doThrow(new AssertionError("custom metadata callback must not run during acquisition"))
                    .when(custom).getDataManager();
            try {
                fixture.reload.plugin.setUserManager(custom);
                doReturn(custom).when(fixture.reload.plugin).getLoadedUserManager();
                org.junit.jupiter.api.Assertions.assertDoesNotThrow(() ->
                        assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner)));
                verify(custom, never()).getDataManager();
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void observedShutdownDecisionAlreadyPermitsItsLifecycleOwnedClose() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var paused = new CountDownLatch(1); var release = new CountDownLatch(1);
            var firstFailure = new AtomicReference<Throwable>(); var secondFailure = new AtomicReference<Throwable>();
            var secondDone = new CountDownLatch(1); var secondStarted = new CountDownLatch(1);
            Thread first = new Thread(() -> {
                try (var snapshots = org.mockito.Mockito.mockConstruction(
                        com.bencodez.advancedcore.core.platform.RuntimePlatform.ProducerShutdown.class,
                        (snapshot, context) -> {
                            var drain = (CompletionStage<Void>) context.arguments().get(0);
                            boolean permitted = (boolean) context.arguments().get(1);
                            when(snapshot.quiescence()).thenReturn(drain);
                            when(snapshot.cleanupPermitted()).thenAnswer(call -> {
                                if (Thread.currentThread().getName().equals("first-shutdown-entry")) {
                                    paused.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS));
                                }
                                return permitted;
                            });
                        })) { fixture.reload.plugin.captureSharedUserStorageShutdown(); }
                catch (Throwable failure) { firstFailure.set(failure); }
            }, "first-shutdown-entry");
            Thread second = new Thread(() -> {
                secondStarted.countDown();
                try {
                    var decision = fixture.reload.plugin.captureSharedUserStorageShutdown();
                    assertTrue(decision.cleanupPermitted());
                    var close = fixture.runtime.storageAdmission().reserveClose(fixture.runtime);
                    close.abort();
                } catch (Throwable failure) { secondFailure.set(failure); }
                finally { secondDone.countDown(); }
            }, "second-shutdown-entry");
            try {
                first.start(); assertTrue(paused.await(5, TimeUnit.SECONDS));
                second.start(); assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
                if (secondDone.await(1, TimeUnit.SECONDS)) assertNull(secondFailure.get(),
                        "published permission must already be installed in the close coordinator");
            } finally {
                release.countDown(); first.join(5000); second.join(5000); fixture.manager.getTimer().shutdownNow();
            }
            assertFalse(first.isAlive()); assertFalse(second.isAlive());
            assertNull(firstFailure.get()); assertNull(secondFailure.get());
        }
    }

    @Test
    void callerOwnedCoordinatorCannotMintProofForThePluginsNativeOwner() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var other = new UserDataManager(fixture.reload.plugin);
            try {
                var authority = new Object();
                var foreign = new SharedUserDataRuntime.StorageAdmission(authority);
                foreign.managedProvider(authority, fixture.owner.mysql());
                var cache = mock(UserCacheOwner.class);
                when(cache.storageAdmission()).thenReturn(foreign);
                var backend = new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, fixture.owner.mysql(), null);
                doAnswer(call -> {
                    other.bindSharedSqlBackend(backend, call.getArgument(1), call.getArgument(2), call.getArgument(3));
                    return null;
                }).when(cache).bindLifecycle(any(), any(), any(), any());
                var runtime = new SharedUserDataRuntime(backend, cache);
                when(fixture.reload.plugin.getLoadedUserManager().getDataManager()).thenReturn(other);
                other.bindSharedRuntime(runtime);
                boolean installed = foreign.bind(authority, fixture.reload.plugin,
                        fixture.reload.plugin.getLoadedUserManager(), other, runtime, fixture.owner);
                assertFalse(installed, "a caller-owned authority must not certify the plugin's actual native provider");
                assertNull(runtime.tryBeginOperation(fixture.owner));
            } finally { fixture.manager.getTimer().shutdownNow(); other.getTimer().shutdownNow(); }
        }
    }

    @Test
    void sameMysqlNewManagerGenerationCannotReuseTheOldRuntimeBinding() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var replacement = new UserDataManager(fixture.reload.plugin);
            try {
                when(fixture.reload.plugin.getLoadedUserManager().getDataManager()).thenReturn(replacement);
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner));
                assertNull(fixture.runtime.tryBeginOperation(fixture.owner));
                var backend = new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, fixture.owner.mysql(), null);
                var runtime = new SharedUserDataRuntime(backend,
                        new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(replacement));
                replacement.bindSharedRuntime(runtime);
                var ticket = replacement.tryBeginSharedUserStorageOperation(fixture.owner);
                assertTrue(ticket != null, "new coherent generation must remain usable with the same provider");
                ticket.complete();
                assertNull(fixture.runtime.tryBeginOperation(fixture.owner));
            } finally { fixture.manager.getTimer().shutdownNow(); replacement.getTimer().shutdownNow(); }
        }
    }

    @Test
    void quietManagerSetterPreservesFieldBehaviorAndCanRestoreACoherentBinding() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var original = fixture.reload.plugin.getLoadedUserManager();
            try {
                fixture.reload.plugin.setUserManager(null);
                assertNull(getPrivateField(fixture.reload.plugin, "userManager"));
                assertNull(fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner));
                fixture.reload.plugin.setUserManager(original);
                assertSame(original, getPrivateField(fixture.reload.plugin, "userManager"));
                var ticket = fixture.manager.tryBeginSharedUserStorageOperation(fixture.owner);
                assertTrue(ticket != null); ticket.complete();
                verify(fixture.owner.mysql(), never()).close();
            } finally { fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void queuedBeginCannotClaimBetweenShutdownAdmissionAndStop() throws Exception {
        ReloadFixture fixture = reloadFixture();
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        Object attempt = getPrivateField(fixture.plugin, "userStorageReloadAttempt");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread disable = new Thread(() -> {
            try (var lifecycle = org.mockito.Mockito.mockConstruction(
                    com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
                fixture.plugin.onDisable();
            } catch (Throwable thrown) { failure.set(thrown); }
        }, "shutdown-before-callback-claim");
        try {
            synchronized (attempt) {
                disable.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!(boolean) getPrivateField(fixture.plugin, "advancedCoreShutdownStarted")
                        && System.nanoTime() < deadline) Thread.yield();
                assertTrue((boolean) getPrivateField(fixture.plugin, "advancedCoreShutdownStarted"));
                fixture.main.getFirst().run();
                verify(fixture.plugin.getServerDataFile(), never()).reloadData();
            }
        } finally { disable.join(5000); }
        assertFalse(disable.isAlive());
        assertNull(failure.get());
        assertRequestFailed(operation.result());
    }

    @Test
    void enteredDispatcherRetainsCustodyUntilItReturnsAfterDisable() throws Exception {
        ReloadFixture fixture = reloadFixture();
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        Object attempt = getPrivateField(fixture.plugin, "userStorageReloadAttempt");
        Method submit = attempt.getClass().getDeclaredMethod("submit", Consumer.class, Runnable.class, Runnable.class);
        submit.setAccessible(true);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var effects = new java.util.concurrent.atomic.AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Consumer<Runnable> dispatch = callback -> {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException interrupted) { throw new RuntimeException(interrupted); }
            fixture.plugin.getBukkitScheduler().runTask(fixture.plugin, callback);
        };
        Thread worker = new Thread(() -> {
            try { submit.invoke(attempt, dispatch, (Runnable) effects::incrementAndGet, (Runnable) () -> {}); }
            catch (Throwable thrown) { failure.set(thrown); }
        }, "held-scheduler-dispatch");
        try (var lifecycle = org.mockito.Mockito.mockConstruction(
                com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            fixture.plugin.onDisable();
            assertTrue((boolean) getPrivateField(fixture.plugin, "userStorageShutdownIncomplete"),
                    "an entered dispatcher is producer work even when its queued callback is invalidated");
            assertFalse(operation.quiescence().toCompletableFuture().isDone());
            release.countDown();
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertNull(failure.get());
            fixture.main.getLast().run();
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(0, effects.get());
            assertEquals(1, lifecycle.constructed().size(), "only the initial independent overflow preparation is routed");
        } finally { release.countDown(); worker.join(5000); }
    }

    @Test
    void reservedDispatchCannotEnterSchedulerAfterDisable() throws Exception {
        ReloadFixture fixture = reloadFixture();
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        Object attempt = getPrivateField(fixture.plugin, "userStorageReloadAttempt");
        Method reserve = attempt.getClass().getDeclaredMethod("reserve", Runnable.class, Runnable.class);
        reserve.setAccessible(true);
        Object callback = reserve.invoke(attempt, (Runnable) () -> { throw new AssertionError("retired callback ran"); }, (Runnable) () -> {});
        Method dispatch = callback.getClass().getDeclaredMethod("dispatch", Consumer.class);
        dispatch.setAccessible(true);
        try (var lifecycle = org.mockito.Mockito.mockConstruction(
                com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            fixture.plugin.onDisable();
            var entries = new java.util.concurrent.atomic.AtomicInteger();
            dispatch.invoke(callback, (Consumer<Runnable>) ignored -> entries.incrementAndGet());
            assertEquals(0, entries.get());
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void rawManagerPreparationCannotRestoreClosedPredecessor() throws Exception {
        assertRawPreparedHandleExpires(false);
    }

    @Test
    void rawBukkitPreparationCannotRestoreClosedPredecessor() throws Exception {
        assertRawPreparedHandleExpires(true);
    }

    private void assertRawPreparedHandleExpires(boolean adapter) throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        var backendA = new BukkitSqlUserBackend(plugin, UserStorage.MYSQL, mock(MySQL.class), null);
        var backendB = new BukkitSqlUserBackend(plugin, UserStorage.MYSQL, mock(MySQL.class), null);
        var visible = new AtomicReference<>(backendA.nativeStorageOwner());
        when(plugin.getNativeUserStorageOwner()).thenAnswer(call -> visible.get());
        UserDataManager manager = org.mockito.Mockito.spy(new UserDataManager(plugin));
        doReturn(false).when(manager).isPlatformOwnedThread();
        var cache = org.mockito.Mockito.spy(new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(manager));
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backendA, cache);
        var saved = new AtomicReference<Runnable>();
        var actual = new AtomicReference<Runnable>();
        var token = new AtomicReference<SharedUserDataRuntime.BindingAdmission>();
        doAnswer(call -> {
            var admission = call.getArgument(1, SharedUserDataRuntime.BindingAdmission.class);
            token.set(admission);
            assertThrows(IllegalArgumentException.class, () -> cache.prepareBackendBinding(backendA, admission));
            saved.set(adapter ? (Runnable) call.callRealMethod()
                    : manager.prepareSharedSqlBackendBinding(admission, backendB, backendB.nativeStorageOwner(),
                            Runnable::run, (uuid, work) -> work.run(), (uuid, work) -> work.run()));
            Runnable prepared = (Runnable) call.callRealMethod();
            actual.set(prepared);
            return prepared;
        }).when(cache).prepareBackendBinding(org.mockito.ArgumentMatchers.same(backendB), any());
        try {
            runtime.replaceBackend(backendB, commit -> {
                visible.set(backendB.nativeStorageOwner());
                AtomicReference<Throwable> foreign = new AtomicReference<>();
                Thread other = new Thread(() -> {
                    try { actual.get().run(); } catch (Throwable failure) { foreign.set(failure); }
                }, "foreign-raw-route-commit");
                other.start();
                try { other.join(5000); } catch (InterruptedException failure) { throw new AssertionError(failure); }
                assertFalse(other.isAlive());
                assertTrue(foreign.get() instanceof IllegalStateException);
                commit.run();
                assertThrows(IllegalStateException.class, actual.get()::run);
            }, () -> assertThrows(IllegalStateException.class, saved.get()::run),
                    () -> visible.get() == backendB.nativeStorageOwner());
            assertFalse(backendA.isOpen());
            assertThrows(IllegalStateException.class, saved.get()::run);
            assertThrows(IllegalStateException.class, () -> cache.prepareBackendBinding(backendB, token.get()));
            assertThrows(IllegalStateException.class, () -> manager.prepareSharedSqlBackendBinding(token.get(),
                    backendB, backendB.nativeStorageOwner(), Runnable::run,
                    (uuid, work) -> work.run(), (uuid, work) -> work.run()));
            var backendC = new BukkitSqlUserBackend(plugin, UserStorage.MYSQL, mock(MySQL.class), null);
            runtime.replaceBackend(backendC, commit -> { visible.set(backendC.nativeStorageOwner()); commit.run(); },
                    () -> {}, () -> visible.get() == backendC.nativeStorageOwner());
            assertThrows(IllegalStateException.class, saved.get()::run);
            assertSame(backendC.nativeStorageOwner(), manager.sharedNativeUserStorageOwner());
            assertSame(backendC, runtime.backend());
            Field boundBackend = com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner.class
                    .getDeclaredField("backend");
            boundBackend.setAccessible(true);
            assertSame(backendC, boundBackend.get(cache));
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test
    void legacyCacheBindingHookCannotHoldTheNativeShutdownMonitor() throws Exception {
        ReloadFixture fixture = publicationFixture();
        UserDataManager manager = new UserDataManager(fixture.plugin);
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        SqlUserBackend predecessor = mock(SqlUserBackend.class);
        when(predecessor.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null; })
                .when(cache).bindBackend(any());
        manager.bindSharedRuntime(new SharedUserDataRuntime(predecessor, cache));
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(2000); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            finally { release.countDown(); }
        }, "cache-binding-watchdog");
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class);
                var lifecycle = org.mockito.Mockito.mockConstruction(
                        com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            var operation = fixture.plugin.beginSharedUserStorageReload(true);
            fixture.main.getFirst().run();
            fixture.async.getFirst().run();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            watchdog.start();
            fixture.plugin.onDisable();
            assertEquals(1, release.getCount(), "fallback cache hooks must not hold shutdown admission");
            assertTrue((boolean) getPrivateField(fixture.plugin, "userStorageShutdownIncomplete"));
            release.countDown();
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, lifecycle.constructed().size(), "only the initial independent overflow preparation is routed");
        } finally { release.countDown(); watchdog.interrupt(); watchdog.join(5000); manager.getTimer().shutdownNow(); }
    }

    @Test
    void preparedBukkitCommitDoesNotReenterFallibleBindingAfterNativeVisibility() throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        var visible = new AtomicReference<>(new AdvancedCorePlugin.UserStorageOwner(
                UserStorage.MYSQL, mock(MySQL.class), null));
        when(plugin.getNativeUserStorageOwner()).thenAnswer(call -> visible.get());
        UserDataManager manager = org.mockito.Mockito.spy(new UserDataManager(plugin));
        doReturn(false).when(manager).isPlatformOwnedThread();
        var cache = new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(manager);
        SqlUserBackend backendA = mock(SqlUserBackend.class);
        when(backendA.storageType()).thenReturn(UserStorage.MYSQL);
        when(backendA.isOpen()).thenReturn(true);
        var backendB = new BukkitSqlUserBackend(plugin, UserStorage.MYSQL, mock(MySQL.class), null);
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backendA, cache);
        org.mockito.Mockito.clearInvocations(manager);
        try {
            runtime.replaceBackend(backendB, commit -> {
                // Preparation must have finished before the native owner can be visible.
                doThrow(new AssertionError("late cache initializer binding")).when(manager).bindSharedCacheInitializer(any());
                doThrow(new AssertionError("late route allocation/validation")).when(manager)
                        .bindSharedSqlBackend(any(), any(Consumer.class), any(), any());
                visible.set(backendB.nativeStorageOwner());
                commit.run();
            }, () -> {
                assertSame(backendB, runtime.backend());
                assertSame(backendB.nativeStorageOwner(), manager.sharedNativeUserStorageOwner());
            }, () -> visible.get() == backendB.nativeStorageOwner());
            assertSame(backendB.nativeStorageOwner(), manager.withSharedNativeUserStorage(owner -> owner));
            verify(backendA).close();
            verify(manager, never()).bindSharedSqlBackend(any(), any(Consumer.class), any(), any());
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test
    void realBukkitBindingValidationFailsBeforeAnyNativeVisibility() throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        MySQL mysqlA = mock(MySQL.class), mysqlB = mock(MySQL.class);
        var ownerA = new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, mysqlA, null);
        var ownerB = new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, mysqlB, null);
        var visible = new AtomicReference<>(ownerA);
        when(plugin.getNativeUserStorageOwner()).thenAnswer(call -> visible.get());
        UserDataManager manager = org.mockito.Mockito.spy(new UserDataManager(plugin));
        doReturn(false).when(manager).isPlatformOwnedThread();
        var cache = new com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserCacheOwner(manager);
        SqlUserBackend backendA = mock(SqlUserBackend.class);
        when(backendA.storageType()).thenReturn(UserStorage.MYSQL);
        when(backendA.isOpen()).thenReturn(true);
        var backendB = new BukkitSqlUserBackend(plugin, UserStorage.MYSQL, mysqlB, null);
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backendA, cache);
        doThrow(new IllegalStateException("cache initializer validation failed"))
                .when(manager).bindSharedCacheInitializer(any());
        try {
            assertThrows(IllegalStateException.class, () -> runtime.replaceBackend(backendB,
                    commit -> { visible.set(ownerB); commit.run(); }, () -> {}, () -> visible.get() == ownerB));
            assertSame(ownerA, visible.get(), "prevalidatable binding failure must not expose native B");
            assertFalse(runtime.isRetiring());
            assertSame(ownerA, manager.withSharedNativeUserStorage(owner -> owner));
            verify(mysqlA, never()).close();
            verify(mysqlB, never()).close();
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test
    void configSelectedAfterStorageRetirementRemainsVisibleToDisable() throws Exception {
        assertHeldConfigAcrossStorageRetirement(true);
    }

    @Test
    void configRegisteredBeforeStorageRetirementPreventsFalseQuiescence() throws Exception {
        assertHeldConfigAcrossStorageRetirement(false);
    }

    private void assertHeldConfigAcrossStorageRetirement(boolean retireBeforeRegistration) throws Exception {
        ReloadFixture fixture = publicationFixture();
        Field checker = AdvancedCorePlugin.class.getDeclaredField("timeChecker");
        setPrivateField(fixture.plugin, "timeChecker", mock(checker.getType()));
        var tabs = mock(com.bencodez.simpleapi.command.TabCompleteHandler.class);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<com.bencodez.advancedcore.lifecycle.UserStorageReloadOperation> config = new AtomicReference<>();
        AtomicReference<Throwable> callerFailure = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try { config.set(fixture.plugin.beginSharedUserStorageReload(false)); }
            catch (Throwable failure) { callerFailure.set(failure); }
        }, "config-across-storage-retirement");
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class);
                var tabStatic = mockStatic(com.bencodez.simpleapi.command.TabCompleteHandler.class);
                var lifecycle = org.mockito.Mockito.mockConstruction(
                        com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            tabStatic.when(com.bencodez.simpleapi.command.TabCompleteHandler::getInstance).thenReturn(tabs);
            var storage = fixture.plugin.beginSharedUserStorageReload(true);
            fixture.main.getFirst().run();
            fixture.async.getFirst().run();
            Object original = getPrivateField(fixture.plugin, "userStorageReloadAttempt");
            var serverData = fixture.plugin.getServerDataFile();
            doAnswer(call -> {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                throw new IllegalStateException("held config exits without off-owner finalization");
            }).when(serverData).reloadData();
            if (retireBeforeRegistration) {
                // Hold the production lock order: admission first, then attempt.
                // The previous test acquired only attempt and induced a test-only inversion.
                synchronized (getPrivateField(fixture.plugin, "lifecycleLock")) {
                    caller.start();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (caller.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield();
                    assertEquals(Thread.State.BLOCKED, caller.getState());
                    fixture.main.getLast().run();
                }
            } else {
                caller.start();
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                fixture.main.getLast().run();
                assertFalse(storage.quiescence().toCompletableFuture().isDone());
                var incompatible = fixture.plugin.beginSharedUserStorageReload(true);
                org.junit.jupiter.api.Assertions.assertNotSame(storage, incompatible,
                        "completed storage work cannot masquerade as a new request while config still owns custody");
                assertRequestFailed(incompatible.result());
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            fixture.plugin.onDisable();
            assertTrue((boolean) getPrivateField(fixture.plugin, "userStorageShutdownIncomplete"),
                    "running config must retain custody in either registration order");
            assertEquals(1, lifecycle.constructed().size(), "only the initial independent overflow preparation is routed");
            release.countDown();
            caller.join(5000);
            assertFalse(caller.isAlive());
            assertNull(callerFailure.get());
            assertRequestFailed(config.get().result());
        } finally { release.countDown(); caller.join(5000); }
    }

    @Test
    void writerSubmissionRejectionPreservesItsActualFailureCause() throws Exception {
        ReloadFixture fixture = publicationFixture();
        UserDataManager manager = new UserDataManager(fixture.plugin);
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        manager.bindSharedRuntime(runtimeMockWithRealAdmission());
        manager.getTimer().shutdownNow();
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var operation = fixture.plugin.beginSharedUserStorageReload(true);
            fixture.main.getFirst().run();
            fixture.async.getFirst().run();
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> operation.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof java.util.concurrent.RejectedExecutionException,
                    () -> "actual writer rejection was replaced by: " + failure.getCause());
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            verify(mysql.constructed().getFirst()).close();
        }
    }

    @Test
    void nativePredecessorRetiresOnlyAfterRealSharedRouteAndBackendCommit() throws Exception {
        ReloadFixture fixture = publicationFixture();
        MySQL predecessor = mock(MySQL.class);
        setPrivateField(fixture.plugin, "mysql", predecessor);
        setPrivateField(fixture.plugin, "nativeUserStorageOwner",
                new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, predecessor, null));
        UserDataManager manager = new UserDataManager(fixture.plugin);
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        when(backend.storageType()).thenReturn(UserStorage.MYSQL);
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, new RoutingCacheOwner(manager));
        manager.bindSharedRuntime(runtime);
        CountDownLatch closed = new CountDownLatch(1);
        doAnswer(call -> {
            assertTrue(runtime.backend() != backend, "shared backend must commit before native A closes");
            assertSame(fixture.plugin.getNativeUserStorageOwner(), manager.sharedNativeUserStorageOwner(),
                    "native and immutable shared owner must commit before A closes");
            assertTrue(fixture.plugin.getMysql() != predecessor);
            closed.countDown();
            return null;
        }).when(predecessor).close();
        Field checker = AdvancedCorePlugin.class.getDeclaredField("timeChecker");
        setPrivateField(fixture.plugin, "timeChecker", mock(checker.getType()));
        var tabs = mock(com.bencodez.simpleapi.command.TabCompleteHandler.class);
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class);
                var tabStatic = mockStatic(com.bencodez.simpleapi.command.TabCompleteHandler.class)) {
            tabStatic.when(com.bencodez.simpleapi.command.TabCompleteHandler::getInstance).thenReturn(tabs);
            var operation = fixture.plugin.beginSharedUserStorageReload(true);
            fixture.main.getFirst().run();
            fixture.async.getFirst().run();
            assertTrue(closed.await(5, TimeUnit.SECONDS));
            manager.getTimer().submit(() -> {}).get(5, TimeUnit.SECONDS);
            fixture.main.getLast().run();
            operation.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            verify(predecessor).close();
            verify(backend).close();
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test
    void predecessorChangedDuringPreparationIsNotRetiredOrOverwritten() throws Exception {
        ReloadFixture fixture = publicationFixture();
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        MySQL intervening = mock(MySQL.class);
        setPrivateField(fixture.plugin, "mysql", intervening);
        var interveningOwner = new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, intervening, null);
        setPrivateField(fixture.plugin, "nativeUserStorageOwner", interveningOwner);
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            fixture.async.getFirst().run();
            assertRequestFailed(operation.result());
            assertSame(interveningOwner, fixture.plugin.getNativeUserStorageOwner());
            assertSame(intervening, fixture.plugin.getMysql());
            verify(intervening, never()).close();
        }
    }

    @Test
    void failedRealRouteBindingDoesNotCloseTheCapturedNativePredecessor() throws Exception {
        ReloadFixture fixture = publicationFixture();
        MySQL predecessor = mock(MySQL.class);
        setPrivateField(fixture.plugin, "mysql", predecessor);
        setPrivateField(fixture.plugin, "nativeUserStorageOwner",
                new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, predecessor, null));
        UserDataManager manager = new UserDataManager(fixture.plugin);
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        doThrow(new IllegalStateException("route binding failed")).when(cache).bindBackend(any());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        manager.bindSharedRuntime(runtime);
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var operation = fixture.plugin.beginSharedUserStorageReload(true);
            fixture.main.getFirst().run();
            fixture.async.getFirst().run();
            assertRequestFailed(operation.result());
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            verify(predecessor, never()).close();
            assertTrue(runtime.isRetiring());
            verify(mysql.constructed().getFirst(), never()).close();
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test
    void shutdownAdmissionWinsAtAnEnteredWritersPublicationCheckpoint() throws Exception {
        ReloadFixture fixture = publicationFixture();
        MySQL predecessor = mock(MySQL.class);
        setPrivateField(fixture.plugin, "mysql", predecessor);
        var owner = new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, predecessor, null);
        setPrivateField(fixture.plugin, "nativeUserStorageOwner", owner);
        var manager = fixture.plugin.getLoadedUserManager().getDataManager();
        CountDownLatch beforePublication = new CountDownLatch(1), publish = new CountDownLatch(1);
        AtomicReference<Throwable> rejected = new AtomicReference<>(), workerFailure = new AtomicReference<>();
        doAnswer(call -> {
            beforePublication.countDown();
            assertTrue(publish.await(5, TimeUnit.SECONDS));
            try {
                call.getArgument(1, Consumer.class).accept((Runnable) () -> {});
                return CompletableFuture.completedFuture(null);
            } catch (Throwable failure) {
                rejected.set(failure);
                return CompletableFuture.failedFuture(failure);
            }
        }).when(manager).replaceSharedSqlBackendAsync(any(), any(Consumer.class), any(), any(), any());
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        Thread worker = new Thread(() -> {
            try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
                fixture.async.getFirst().run();
            } catch (Throwable failure) { workerFailure.set(failure); }
        }, "writer-at-publication-checkpoint");
        try {
            worker.start();
            assertTrue(beforePublication.await(5, TimeUnit.SECONDS));
            fixture.plugin.onDisable();
            assertFalse(operation.quiescence().toCompletableFuture().isDone());
            publish.countDown();
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertNull(workerFailure.get());
            assertTrue(rejected.get() instanceof IllegalStateException);
            assertEquals("Reload retired before publication", rejected.get().getMessage());
            assertSame(owner, fixture.plugin.getNativeUserStorageOwner());
            assertSame(predecessor, fixture.plugin.getMysql());
            verify(predecessor, never()).close();
            assertRequestFailed(operation.result());
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally { publish.countDown(); worker.join(5000); }
    }

    @Test
    void deniedReloadCannotDiscardRetainedPreparedOwner() throws Exception {
        ReloadFixture fixture = reloadFixture();
        fixture.plugin.beginSharedUserStorageReload(true);
        Object attempt = getPrivateField(fixture.plugin, "userStorageReloadAttempt");
        Object replacement = newUserStorageReplacement(UserStorage.MYSQL, null, mock(MySQL.class),
                mock(BukkitSqlUserBackend.class));
        Field prepared = attempt.getClass().getDeclaredField("preparedOwner");
        prepared.setAccessible(true); prepared.setBoolean(attempt, true);
        Field retained = attempt.getClass().getDeclaredField("retainedReplacement");
        retained.setAccessible(true); retained.set(attempt, replacement);
        fixture.plugin.onDisable();
        assertTrue((boolean) getPrivateField(fixture.plugin, "userStorageShutdownIncomplete"));
        fixture.plugin.beginSharedUserStorageReload(true);
        fixture.plugin.reloadAdvancedCoreAsync(false);
        assertSame(attempt, getPrivateField(fixture.plugin, "userStorageReloadAttempt"));
        assertSame(replacement, retained.get(attempt));
    }

    @Test
    void falseFlagStillExecutesConfigOnlyReloadAlongsideQueuedStorageReload() throws Exception {
        ReloadFixture fixture = reloadFixture();
        Field checker = AdvancedCorePlugin.class.getDeclaredField("timeChecker");
        setPrivateField(fixture.plugin, "timeChecker", mock(checker.getType()));
        var tabs = mock(com.bencodez.simpleapi.command.TabCompleteHandler.class);
        try (var tabStatic = mockStatic(com.bencodez.simpleapi.command.TabCompleteHandler.class)) {
            tabStatic.when(com.bencodez.simpleapi.command.TabCompleteHandler::getInstance).thenReturn(tabs);
            var storage = fixture.plugin.beginSharedUserStorageReload(true);
            var config = fixture.plugin.beginSharedUserStorageReload(false);
            assertTrue(config.result().toCompletableFuture().isDone());
            config.result().toCompletableFuture().join();
            assertFalse(storage.result().toCompletableFuture().isDone());
            verify(fixture.plugin.getServerDataFile()).reloadData();
            verify(tabs).reload();
            assertEquals(1, fixture.main.size());
        }
    }

    @Test
    void blockingObserversCannotHoldDisableBeforeCallbackRetirement() throws Exception {
        ReloadFixture fixture = reloadFixture();
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        CountDownLatch release = new CountDownLatch(1), entered = new CountDownLatch(2);
        java.util.function.BiConsumer<Void, Throwable> observer = (value, failure) -> {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException interrupted) { throw new RuntimeException(interrupted); }
        };
        operation.result().whenComplete(observer);
        operation.quiescence().whenComplete(observer);
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(2000); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            finally { release.countDown(); }
        }, "blocking-observer-watchdog");
        try (var lifecycle = org.mockito.Mockito.mockConstruction(
                com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            watchdog.start();
            fixture.plugin.onDisable();
            assertEquals(1, release.getCount(), "observer code cannot block owner-thread disable");
            Object attempt = getPrivateField(fixture.plugin, "userStorageReloadAttempt");
            Field drained = attempt.getClass().getDeclaredField("drained");
            drained.setAccessible(true);
            assertTrue(((CompletableFuture<?>) drained.get(attempt)).isDone());
            assertTrue(entered.await(2, TimeUnit.SECONDS));
        } finally { release.countDown(); watchdog.interrupt(); watchdog.join(5000); }
    }

    @Test
    void retentionAfterCloseWriterEntryRejectsUnenteredNativeCallback() throws Exception {
        ReloadFixture fixture = reloadFixture();
        UserDataManager manager = new UserDataManager(fixture.plugin);
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        when(backend.storageType()).thenReturn(UserStorage.MYSQL);
        UUID uuid = UUID.fromString("00000000-0000-0000-0000-000000000123");
        var storage = mock(com.bencodez.advancedcore.core.user.storage.SqlUserStorage.class);
        when(backend.user(uuid)).thenReturn(storage);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of(uuid));
        CountDownLatch flushing = new CountDownLatch(1), finishFlush = new CountDownLatch(1);
        doAnswer(call -> {
            flushing.countDown(); assertTrue(finishFlush.await(5, TimeUnit.SECONDS)); return null;
        }).when(cache).flush(uuid, UserStorage.MYSQL, storage);
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        manager.bindSharedRuntime(runtime);
        CountDownLatch preparing = new CountDownLatch(1), finishPreparation = new CountDownLatch(1);
        when(fixture.plugin.getOptions().getStorageType()).thenAnswer(call -> {
            preparing.countDown(); assertTrue(finishPreparation.await(5, TimeUnit.SECONDS)); return null;
        });
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        Thread preparation = new Thread(fixture.async.getFirst(), "preparation-during-entered-retirement");
        var nativeCloses = new java.util.concurrent.atomic.AtomicInteger();
        try {
            preparation.start(); assertTrue(preparing.await(5, TimeUnit.SECONDS));
            var close = manager.closeSharedRuntimeAsyncCompletion(nativeCloses::incrementAndGet);
            assertTrue(flushing.await(5, TimeUnit.SECONDS));
            fixture.plugin.onDisable();
            finishFlush.countDown();
            manager.getTimer().submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals(0, nativeCloses.get(), "unentered native callback must lose to retention");
            assertTrue(close.toCompletableFuture().isCompletedExceptionally());
            verify(backend).close(); // already-entered runtime retirement can finish
            assertTrue(manager.hasSharedRuntimeLifecycle(), "native ownership is still retained");
        } finally {
            finishFlush.countDown(); finishPreparation.countDown();
            preparation.join(5000); manager.getTimer().shutdownNow();
        }
        assertFalse(preparation.isAlive());
        operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void nativeCallbackAdmittedBeforeRetentionKeepsItsActualSettlement() throws Exception {
        UserDataManager manager = new UserDataManager(mock(AdvancedCorePlugin.class));
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        manager.bindSharedRuntime(new SharedUserDataRuntime(backend, cache));
        CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1);
        var nativeCloses = new java.util.concurrent.atomic.AtomicInteger();
        try {
            var close = manager.closeSharedRuntimeAsyncCompletion(() -> {
                entered.countDown();
                try { assertTrue(finish.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { throw new AssertionError(failure); }
                nativeCloses.incrementAndGet();
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            manager.retainSharedRuntimeForIncompleteShutdown();
            assertEquals(1, finish.getCount(), "retention must not wait for admitted native I/O");
            assertFalse(close.toCompletableFuture().isDone());
            finish.countDown();
            close.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, nativeCloses.get());
            assertTrue(manager.closeSharedRuntimeAsyncCompletion(() -> {
                throw new AssertionError("retained manager cannot admit another native callback");
            }).toCompletableFuture().isCompletedExceptionally());
        } finally { finish.countDown(); manager.getTimer().shutdownNow(); }
    }

    @Test
    void incompleteDisableRetainsRuntimeAlreadyDetachedForQueuedManagerClose() throws Exception {
        ReloadFixture fixture = reloadFixture();
        UserDataManager manager = new UserDataManager(fixture.plugin);
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        doNothing().when(fixture.plugin).debug(any(Throwable.class));
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        manager.bindSharedRuntime(runtime);
        var originalTimer = manager.getTimer();
        var timer = mock(java.util.concurrent.ScheduledExecutorService.class);
        AtomicReference<Runnable> closeWriter = new AtomicReference<>();
        // The final save queued by disable follows the close captured here.
        doAnswer(call -> { closeWriter.compareAndSet(null, call.getArgument(0)); return null; }).when(timer).execute(any());
        Field timerField = UserDataManager.class.getDeclaredField("timer");
        timerField.setAccessible(true); timerField.set(manager, timer);
        originalTimer.shutdownNow();
        CountDownLatch preparing = new CountDownLatch(1), release = new CountDownLatch(1);
        when(fixture.plugin.getOptions().getStorageType()).thenAnswer(call -> {
            preparing.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null;
        });
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        Thread preparation = new Thread(fixture.async.getFirst(), "preparation-before-queued-close");
        var nativeCloses = new java.util.concurrent.atomic.AtomicInteger();
        try {
            preparation.start(); assertTrue(preparing.await(5, TimeUnit.SECONDS));
            var close = manager.closeSharedRuntimeAsyncCompletion(nativeCloses::incrementAndGet);
            assertFalse(manager.hasSharedRuntime());
            assertTrue(closeWriter.get() != null);
            fixture.plugin.onDisable();
            closeWriter.get().run();
            assertEquals(0, nativeCloses.get(), "queued retirement cannot release native ownership after retention");
            verify(backend, never()).close();
            assertTrue(close.toCompletableFuture().isCompletedExceptionally());
            assertTrue(manager.hasSharedRuntime());
            assertThrows(IllegalStateException.class, () -> runtime.withStorageReadAdmission(() -> "fresh"));
        } finally { release.countDown(); preparation.join(5000); }
        assertFalse(preparation.isAlive());
        operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void managerCloseAfterRetentionRejectsBeforeNotificationRetirementOrDetachment() throws Exception {
        UserDataManager manager = new UserDataManager(mock(AdvancedCorePlugin.class));
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        manager.bindSharedRuntime(runtime);
        Field notifications = UserDataManager.class.getDeclaredField("sharedNotificationsClosed");
        notifications.setAccessible(true);
        Field active = UserDataManager.class.getDeclaredField("sharedRuntime");
        active.setAccessible(true);
        var after = new java.util.concurrent.atomic.AtomicInteger();
        try {
            assertFalse(notifications.getBoolean(manager));
            manager.retainSharedRuntimeForIncompleteShutdown();
            var close = manager.closeSharedRuntimeAsyncCompletion(after::incrementAndGet);
            assertTrue(close.toCompletableFuture().isCompletedExceptionally());
            assertFalse(notifications.getBoolean(manager), "a rejected close must not retire notification admission");
            assertSame(runtime, active.get(manager));
            assertEquals(0, after.get());
            verify(cache, never()).beginRetirement();
            verify(backend, never()).close();
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test
    void incompleteDisableFencesFreshCallsButPreservesAdmittedReentry() throws Exception {
        ReloadFixture fixture = reloadFixture();
        UserDataManager manager = new UserDataManager(fixture.plugin);
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        manager.bindSharedRuntime(runtime);
        CountDownLatch preparing = new CountDownLatch(1), releasePreparation = new CountDownLatch(1);
        CountDownLatch admitted = new CountDownLatch(1), reenter = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        when(fixture.plugin.getOptions().getStorageType()).thenAnswer(call -> {
            preparing.countDown();
            assertTrue(releasePreparation.await(5, TimeUnit.SECONDS));
            return null;
        });
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        Thread preparation = new Thread(fixture.async.getFirst(), "held-preparation-for-fence");
        Thread existing = new Thread(() -> {
            try {
                runtime.withStorageReadAdmission(() -> {
                    admitted.countDown();
                    try { assertTrue(reenter.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                    assertEquals("A", runtime.withStorageReadAdmission(() -> "A"));
                    return null;
                });
            } catch (Throwable thrown) { failure.set(thrown); }
        }, "already-admitted-storage");
        try {
            preparation.start(); existing.start();
            assertTrue(preparing.await(5, TimeUnit.SECONDS));
            assertTrue(admitted.await(5, TimeUnit.SECONDS));
            fixture.plugin.onDisable();
            assertThrows(IllegalStateException.class, () -> runtime.withStorageReadAdmission(() -> "fresh"));
            assertSame(backend, runtime.backend());
            verify(backend, never()).close();
        } finally {
            reenter.countDown(); releasePreparation.countDown();
            existing.join(5000); preparation.join(5000); manager.getTimer().shutdownNow();
        }
        assertFalse(existing.isAlive()); assertFalse(preparation.isAlive());
        assertNull(failure.get());
        operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void incompleteDisableSavesAcceptedChangesWithoutClosingRetainedOwners() throws Exception {
        ReloadFixture fixture = reloadFixture();
        UserDataManager manager = new UserDataManager(fixture.plugin);
        when(fixture.plugin.getLoadedUserManager().getDataManager()).thenReturn(manager);
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        when(backend.storageType()).thenReturn(UserStorage.SQLITE);
        UUID user = UUID.randomUUID();
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of(user));
        CountDownLatch saved = new CountDownLatch(1);
        AtomicReference<Thread> saver = new AtomicReference<>();
        doAnswer(call -> { saver.set(Thread.currentThread()); saved.countDown(); return null; })
                .when(cache).flush(eq(user), any(), any());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        manager.bindSharedRuntime(runtime);
        CountDownLatch preparing = new CountDownLatch(1), release = new CountDownLatch(1);
        when(fixture.plugin.getOptions().getStorageType()).thenAnswer(call -> {
            preparing.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null;
        });
        fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        Thread preparation = new Thread(fixture.async.getFirst(), "preparation-during-disable");
        try {
            preparation.start(); assertTrue(preparing.await(5, TimeUnit.SECONDS));
            fixture.plugin.onDisable();
            assertTrue(saved.await(5, TimeUnit.SECONDS), "accepted changes must be saved while the reload is still running");
            org.junit.jupiter.api.Assertions.assertNotSame(Thread.currentThread(), saver.get());
            verify(backend, never()).close();
            assertThrows(IllegalStateException.class, () -> runtime.withStorageReadAdmission(() -> "fresh"));
        } finally { release.countDown(); preparation.join(5000); manager.getTimer().shutdownNow(); }
    }

    @Test
    void retainedManagerRejectsFreshMaintenanceButNotNestedMaintenance() throws Exception {
        UserDataManager manager = new UserDataManager(mock(AdvancedCorePlugin.class));
        var runs = new java.util.concurrent.atomic.AtomicInteger();
        try {
            manager.runStorageMaintenance(() -> {
                manager.retainSharedRuntimeForIncompleteShutdown();
                manager.runStorageMaintenance(runs::incrementAndGet);
            });
            assertEquals(1, runs.get());
            assertThrows(IllegalStateException.class, () -> manager.runStorageMaintenance(runs::incrementAndGet));
            assertEquals(1, runs.get());
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test
    void lostStorageReservationJoinsTheRunningConfigRootInsteadOfReplacingIt() throws Exception {
        ReloadFixture fixture = reloadFixture();
        var serverData = fixture.plugin.getServerDataFile();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            if (calls.incrementAndGet() == 1) { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); }
            throw new IllegalStateException("config exits without finalization");
        }).when(serverData).reloadData();
        Thread caller = new Thread(() -> fixture.plugin.beginSharedUserStorageReload(false), "running-config-root");
        try {
            caller.start(); assertTrue(entered.await(5, TimeUnit.SECONDS));
            Object root = getPrivateField(fixture.plugin, "configReloadAttempt");
            fixture.plugin.beginSharedUserStorageReload(true);
            Object storage = getPrivateField(fixture.plugin, "userStorageReloadAttempt");
            // Stand in for the attempt closing admission between selection and reservation.
            Field stopping = storage.getClass().getDeclaredField("stopping");
            stopping.setAccessible(true); stopping.setBoolean(storage, true);
            var joined = fixture.plugin.beginSharedUserStorageReload(false);
            assertRequestFailed(joined.result());
            joined.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertSame(root, getPrivateField(fixture.plugin, "configReloadAttempt"),
                    "a running config root must stay visible to disable");
        } finally { release.countDown(); caller.join(5000); }
        assertFalse(caller.isAlive());
    }

    @Test
    void rejectedConfigObserversNeverRunOnTheRejectingThread() throws Exception {
        Method deliver = AdvancedCorePlugin.class.getDeclaredMethod("deliverConfigReload",
                CompletableFuture.class, Throwable.class, boolean.class);
        deliver.setAccessible(true);
        var result = new CompletableFuture<Void>();
        CountDownLatch observed = new CountDownLatch(1);
        AtomicReference<Thread> resultThread = new AtomicReference<>();
        result.whenComplete((value, failure) -> { resultThread.set(Thread.currentThread()); observed.countDown(); });
        deliver.invoke(null, result, new IllegalStateException("closed"), true);
        assertTrue(observed.await(5, TimeUnit.SECONDS));
        org.junit.jupiter.api.Assertions.assertNotSame(Thread.currentThread(), resultThread.get());
        assertTrue(result.isCompletedExceptionally());
    }

    @Test
    void joinedConfigRetirementFollowsItsCallbackLeavingCustody() throws Exception {
        ReloadFixture fixture = reloadFixture();
        fixture.plugin.beginSharedUserStorageReload(true);
        Object attempt = getPrivateField(fixture.plugin, "userStorageReloadAttempt");
        Method reserve = attempt.getClass().getDeclaredMethod("reserve", Runnable.class, Runnable.class, Runnable.class);
        reserve.setAccessible(true);
        Field field = attempt.getClass().getDeclaredField("callbacks");
        field.setAccessible(true);
        var callbacks = (java.util.Collection<?>) field.get(attempt);
        AtomicReference<Object> callback = new AtomicReference<>();
        var order = new ArrayList<String>();
        callback.set(reserve.invoke(attempt, (Runnable) () -> order.add("work " + callbacks.contains(callback.get())),
                (Runnable) () -> {}, (Runnable) () -> order.add("retired " + callbacks.contains(callback.get()))));
        ((Runnable) callback.get()).run();
        assertEquals(List.of("work true", "retired false"), order);
        callback.set(reserve.invoke(attempt, (Runnable) () -> {},
                (Runnable) () -> order.add("abandoned " + callbacks.contains(callback.get())),
                (Runnable) () -> order.add("rejected " + callbacks.contains(callback.get()))));
        fixture.plugin.onDisable();
        assertEquals(List.of("work true", "retired false", "abandoned true", "rejected false"), order);
    }

    @Test
    void incompleteDisableSavesItemsAndPermissionsAfterTheReloadFinishes() throws Exception {
        ReloadFixture fixture = reloadFixture();
        var inventory = mock(com.bencodez.advancedcore.api.item.FullInventoryHandler.class);
        Field permissionField = AdvancedCorePlugin.class.getDeclaredField("permissionHandler");
        var permissions = (com.bencodez.advancedcore.api.permissions.PermissionHandler) mock(permissionField.getType());
        doReturn(inventory).when(fixture.plugin).getFullInventoryHandler();
        doReturn(permissions).when(fixture.plugin).getPermissionHandler();
        doNothing().when(fixture.plugin).debug(any(Throwable.class));
        CountDownLatch fenced = new CountDownLatch(2), saved = new CountDownLatch(2);
        var saver = new AtomicReference<Thread>();
        org.mockito.stubbing.Answer<CompletionStage<Void>> save = call -> {
            fenced.countDown();
            call.getArgument(0, java.util.concurrent.Executor.class).execute(() -> {
                saver.set(Thread.currentThread()); saved.countDown();
            });
            // One failed save must not prevent the other.
            return CompletableFuture.failedFuture(new IllegalStateException("save outcome"));
        };
        // Keep the shared worker open until both submissions have run.
        org.mockito.stubbing.Answer<CompletionStage<Void>> settled = call -> {
            fenced.countDown();
            var done = new CompletableFuture<Void>();
            call.getArgument(0, java.util.concurrent.Executor.class).execute(() -> {
                saver.set(Thread.currentThread()); saved.countDown(); done.complete(null);
            });
            return done;
        };
        when(inventory.prepareShutdownAsync(any())).thenAnswer(save);
        when(permissions.shutDownAsync(any())).thenAnswer(settled);
        CountDownLatch preparing = new CountDownLatch(1), release = new CountDownLatch(1);
        when(fixture.plugin.getOptions().getStorageType()).thenAnswer(call -> {
            preparing.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null;
        });
        fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        Thread preparation = new Thread(fixture.async.getFirst(), "preparation-before-final-files");
        try {
            preparation.start(); assertTrue(preparing.await(5, TimeUnit.SECONDS));
            fixture.plugin.onDisable();
            assertEquals(0, fenced.getCount(), "delivery and expiry must stop at disable");
            assertFalse(saved.await(200, TimeUnit.MILLISECONDS), "server data must not be saved during a reload");
            release.countDown();
            assertTrue(saved.await(5, TimeUnit.SECONDS), "both files must be saved after the reload finishes");
            org.junit.jupiter.api.Assertions.assertNotSame(Thread.currentThread(), saver.get());
            org.junit.jupiter.api.Assertions.assertNotSame(preparation, saver.get());
        } finally { release.countDown(); preparation.join(5000); }
    }

    @Test
    void incompleteDisableStopsBackgroundWorkWithoutBlockingTheServerThread() throws Exception {
        ReloadFixture fixture = reloadFixture();
        doNothing().when(fixture.plugin).debug(any(Throwable.class));
        var checker = mock(com.bencodez.advancedcore.api.time.TimeChecker.class);
        var checkerTimer = mock(java.util.concurrent.ScheduledExecutorService.class);
        when(checker.getTimer()).thenReturn(checkerTimer);
        // One failing owner must not leave the others running.
        doThrow(new IllegalStateException("queued update")).when(checker).cancelQueuedUpdate();
        doReturn(checker).when(fixture.plugin).getTimeChecker();
        var login = mock(java.util.concurrent.ScheduledExecutorService.class);
        doReturn(login).when(fixture.plugin).getLoginTimer();
        var rewards = fixture.plugin.getRewardHandler();
        CountDownLatch retiring = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Thread> retirer = new AtomicReference<>();
        doAnswer(call -> {
            retirer.set(Thread.currentThread()); retiring.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS)); return null;
        }).when(rewards).shutdown();
        CountDownLatch preparing = new CountDownLatch(1);
        when(fixture.plugin.getOptions().getStorageType()).thenAnswer(call -> {
            preparing.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null;
        });
        fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        Thread preparation = new Thread(fixture.async.getFirst(), "preparation-before-producer-retirement");
        try {
            preparation.start(); assertTrue(preparing.await(5, TimeUnit.SECONDS));
            fixture.plugin.onDisable();
            verify(checker).beginShutdown();
            verify(checker).cancelActiveTransitionsAndClosePersistence();
            verify(rewards).beginShutdown();
            verify(login).shutdown();
            assertTrue(retiring.await(5, TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertNotSame(Thread.currentThread(), retirer.get());
            assertTrue(retirer.get().isDaemon());
        } finally { release.countDown(); preparation.join(5000); }
    }

    @Test
    void dispatchFailureAfterAnInlineWriterIsReported() {
        assertInlineDispatchFailure(null);
    }

    @Test
    void writerFailureStaysPrimaryWhenItsDispatcherAlsoThrows() {
        assertInlineDispatchFailure(new IllegalStateException("writer failed"));
    }

    private void assertInlineDispatchFailure(RuntimeException writerFailure) {
        UserDataManager manager = new UserDataManager(mock(AdvancedCorePlugin.class));
        SqlUserBackend current = mock(SqlUserBackend.class), replacement = mock(SqlUserBackend.class);
        when(current.isOpen()).thenReturn(true);
        when(replacement.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        if (writerFailure != null) org.mockito.Mockito.doThrow(writerFailure).when(cache).clearAfterFlush();
        manager.bindSharedRuntime(new SharedUserDataRuntime(current, cache));
        var rejected = new java.util.concurrent.RejectedExecutionException("dispatcher failed after the writer");
        try {
            var result = manager.replaceSharedSqlBackendAsync(replacement, () -> {},
                    task -> { task.run(); throw rejected; });
            Throwable reported = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> result.toCompletableFuture().orTimeout(5, TimeUnit.SECONDS).join()).getCause();
            assertSame(writerFailure == null ? rejected : writerFailure, reported);
            if (writerFailure != null) assertSame(rejected, reported.getSuppressed()[0]);
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test
    void configOnlyRootDoesNotRejectAnIndependentStorageRequest() throws Exception {
        ReloadFixture fixture = reloadFixture();
        var serverData = fixture.plugin.getServerDataFile();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS));
            throw new IllegalStateException("config exits without finalization");
        }).when(serverData).reloadData();
        AtomicReference<com.bencodez.advancedcore.lifecycle.UserStorageReloadOperation> config = new AtomicReference<>();
        Thread caller = new Thread(() -> config.set(fixture.plugin.beginSharedUserStorageReload(false)), "config-first");
        try {
            caller.start(); assertTrue(entered.await(5, TimeUnit.SECONDS));
            var storage = fixture.plugin.beginSharedUserStorageReload(true);
            assertFalse(storage.result().toCompletableFuture().isDone(), "config-only root must not reject storage");
            assertEquals(1, fixture.main.size());
            fixture.plugin.onDisable();
            assertRequestFailed(storage.result());
            assertTrue((boolean) getPrivateField(fixture.plugin, "userStorageShutdownIncomplete"));
        } finally { release.countDown(); caller.join(5000); }
        assertFalse(caller.isAlive()); assertRequestFailed(config.get().result());
        config.get().quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void storageResultUsesFinalizerThreadWithoutWaitingForConfigCustody() throws Exception {
        ReloadFixture fixture = publicationFixture();
        var serverData = fixture.plugin.getServerDataFile();
        Field checker = AdvancedCorePlugin.class.getDeclaredField("timeChecker");
        setPrivateField(fixture.plugin, "timeChecker", mock(checker.getType()));
        var tabs = mock(com.bencodez.simpleapi.command.TabCompleteHandler.class);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<com.bencodez.advancedcore.lifecycle.UserStorageReloadOperation> config = new AtomicReference<>();
        Thread caller = new Thread(() -> config.set(fixture.plugin.beginSharedUserStorageReload(false)), "held-config");
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class);
                var statics = mockStatic(com.bencodez.simpleapi.command.TabCompleteHandler.class)) {
            statics.when(com.bencodez.simpleapi.command.TabCompleteHandler::getInstance).thenReturn(tabs);
            var storage = fixture.plugin.beginSharedUserStorageReload(true);
            fixture.main.getFirst().run(); fixture.async.getFirst().run();
            doAnswer(call -> {
                entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS));
                throw new IllegalStateException("independent config failure");
            }).when(serverData).reloadData();
            caller.start(); assertTrue(entered.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> completionThread = new AtomicReference<>();
            storage.result().whenComplete((value, failure) -> completionThread.set(Thread.currentThread()));
            fixture.main.getLast().run();
            assertTrue(storage.result().toCompletableFuture().isDone(), "storage finalization is independent of config drain");
            assertSame(Thread.currentThread(), completionThread.get());
            assertFalse(storage.quiescence().toCompletableFuture().isDone());
            release.countDown(); caller.join(5000);
            storage.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            storage.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertRequestFailed(config.get().result());
        } finally { release.countDown(); if (caller.isAlive()) caller.join(5000); }
    }

    @Test
    void dispatcherThrowAfterWriterEntryCannotReleaseReplacementCustody() throws Exception {
        UserDataManager manager = new UserDataManager(mock(AdvancedCorePlugin.class));
        SharedUserDataRuntime runtime = runtimeMockWithRealAdmission();
        manager.bindSharedRuntime(runtime);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null; })
                .when(runtime).replaceBackend(any(), any());
        AtomicReference<Thread> worker = new AtomicReference<>();
        var rejected = new java.util.concurrent.RejectedExecutionException("dispatcher failed after entry");
        try {
            var result = manager.replaceSharedSqlBackendAsync(mock(SqlUserBackend.class), () -> {}, task -> {
                worker.set(new Thread(task, "dispatch-entered-then-throw"));
                worker.get().start();
                try { assertTrue(entered.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { throw new AssertionError(failure); }
                throw rejected;
            });
            assertFalse(result.toCompletableFuture().isDone(), "dispatch failure is not running writer retirement");
            release.countDown();
            worker.get().join(5000);
            assertFalse(worker.get().isAlive());
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> result.toCompletableFuture().get(5, TimeUnit.SECONDS));
            assertSame(rejected, failure.getCause());
        } finally {
            release.countDown();
            if (worker.get() != null) worker.get().join(5000);
            manager.getTimer().shutdownNow();
        }
    }

    @Test
    void runningManagerWriterCannotBeCancelledBeforeActualRetirement() throws Exception {
        UserDataManager manager = new UserDataManager(mock(AdvancedCorePlugin.class));
        SharedUserDataRuntime runtime = runtimeMockWithRealAdmission();
        manager.bindSharedRuntime(runtime);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null; })
                .when(runtime).replaceBackend(any(), any());
        AtomicReference<Runnable> queued = new AtomicReference<>();
        var result = manager.replaceSharedSqlBackendAsync(mock(SqlUserBackend.class), () -> {}, queued::set);
        Thread worker = new Thread(queued.get(), "running-cancel-writer");
        try {
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertFalse(((java.util.concurrent.Future<?>) queued.get()).cancel(false),
                    "only a never-started manager writer may be cancelled");
            assertFalse(result.toCompletableFuture().isDone());
            AtomicReference<Runnable> second = new AtomicReference<>();
            assertTrue(manager.replaceSharedSqlBackendAsync(mock(SqlUserBackend.class), () -> {}, second::set)
                    .toCompletableFuture().isCompletedExceptionally());
            assertNull(second.get());
        } finally { release.countDown(); worker.join(5000); manager.getTimer().shutdownNow(); }
        result.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void shutdownDoesNotWaitOnOldProviderCloseHoldingTheCommitMonitor() throws Exception {
        ReloadFixture fixture = publicationFixture();
        MySQL oldOwner = mock(MySQL.class);
        setPrivateField(fixture.plugin, "mysql", oldOwner);
        CountDownLatch enteredClose = new CountDownLatch(1), releaseClose = new CountDownLatch(1);
        doAnswer(call -> {
            enteredClose.countDown();
            assertTrue(releaseClose.await(5, TimeUnit.SECONDS));
            return null;
        }).when(oldOwner).close();
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
                fixture.async.getFirst().run();
            } catch (Throwable failure) { workerFailure.set(failure); }
        }, "held-native-close");
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(2000); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            finally { releaseClose.countDown(); }
        }, "native-close-watchdog");
        try {
            worker.start();
            assertTrue(enteredClose.await(5, TimeUnit.SECONDS));
            watchdog.start();
            fixture.plugin.onDisable();
            assertEquals(1, releaseClose.getCount(), "disable cannot wait for database close");
            assertFalse(operation.quiescence().toCompletableFuture().isDone());
        } finally {
            releaseClose.countDown();
            watchdog.interrupt();
            watchdog.join(5000);
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertNull(workerFailure.get());
        }
        operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void disableInvalidatesQueuedFinalCallbackWithoutClosingPublishedOwner() throws Exception {
        ReloadFixture fixture = publicationFixture();
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class);
                var lifecycle = org.mockito.Mockito.mockConstruction(
                        com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            var operation = fixture.plugin.beginSharedUserStorageReload(true);
            fixture.main.getFirst().run();
            fixture.async.getFirst().run();
            if (operation.result().toCompletableFuture().isCompletedExceptionally()) operation.result().toCompletableFuture().join();
            assertEquals(2, fixture.main.size());
            assertFalse(operation.result().toCompletableFuture().isDone());
            assertFalse(operation.quiescence().toCompletableFuture().isDone());
            MySQL published = mysql.constructed().getFirst();
            assertSame(published, fixture.plugin.getMysql());
            fixture.plugin.onDisable();
            assertRequestFailed(operation.result());
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            fixture.main.getLast().run();
            assertSame(published, fixture.plugin.getMysql());
            verify(published, never()).close();
            verify(fixture.plugin.getRewardHandler(), never()).checkSubRewards();
        }
    }

    @Test
    void successAndQuiescenceRequireActualFinalizationAndCannotBeForgedByObserver() throws Exception {
        ReloadFixture fixture = publicationFixture();
        Field checkerField = AdvancedCorePlugin.class.getDeclaredField("timeChecker");
        Object checker = mock(checkerField.getType());
        setPrivateField(fixture.plugin, "timeChecker", checker);
        var tabComplete = mock(com.bencodez.simpleapi.command.TabCompleteHandler.class);
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class);
                var tabs = mockStatic(com.bencodez.simpleapi.command.TabCompleteHandler.class)) {
            tabs.when(com.bencodez.simpleapi.command.TabCompleteHandler::getInstance).thenReturn(tabComplete);
            var operation = fixture.plugin.beginSharedUserStorageReload(true);
            operation.quiescence().toCompletableFuture().complete(null);
            operation.result().toCompletableFuture().complete(null);
            fixture.main.getFirst().run();
            fixture.async.getFirst().run();
            assertFalse(operation.result().toCompletableFuture().isDone());
            assertFalse(operation.quiescence().toCompletableFuture().isDone());
            fixture.main.getLast().run();
            operation.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            verify(tabComplete).reload();
            verify(fixture.plugin.getRewardHandler()).checkSubRewards();
        }
    }

    @Test
    void queuedAsyncPreparationIsInvalidatedWithoutRunningOnDisable() throws Exception {
        ReloadFixture fixture = reloadFixture();
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        assertEquals(1, fixture.async.size());
        try (var lifecycle = org.mockito.Mockito.mockConstruction(
                com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            fixture.plugin.onDisable();
            assertRequestFailed(operation.result());
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            fixture.async.getFirst().run();
            verify(fixture.plugin.getOptions(), never()).getStorageType();
        }
    }

    @Test
    void runningPreparationAfterDisableRetiresWithoutLateHooksOrFalseShutdownSuccess() throws Exception {
        ReloadFixture fixture = reloadFixture();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(fixture.plugin.getOptions().getStorageType()).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null; // preparation fails without creating any database
        });
        var operation = fixture.plugin.beginSharedUserStorageReload(true);
        fixture.main.getFirst().run();
        Thread worker = new Thread(fixture.async.getFirst(), "held-reload-preparation");
        try (var lifecycle = org.mockito.Mockito.mockConstruction(
                com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            fixture.plugin.onDisable();
            assertRequestFailed(operation.result());
            assertFalse(operation.quiescence().toCompletableFuture().isDone());
            assertTrue((boolean) getPrivateField(fixture.plugin, "userStorageShutdownIncomplete"));
            assertEquals(1, lifecycle.constructed().size(), "only independent overflow preparation while producer runs");
            release.countDown();
            worker.join(5000);
            assertFalse(worker.isAlive());
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            fixture.plugin.onDisable();
            verify(fixture.plugin, never()).onUnLoad();
            verify(fixture.plugin, never()).onShutdownComplete(any());
            assertEquals(1, fixture.main.size(), "no disabled-owner scheduler handoff");
            assertTrue((boolean) getPrivateField(fixture.plugin, "userStorageShutdownIncomplete"));
            assertEquals(1, lifecycle.constructed().size(), "only the initial independent overflow preparation is routed");
            assertThrows(java.lang.reflect.InvocationTargetException.class, () ->
                    invokePrivate(fixture.plugin, "acquireServerDataOwnership", new Class<?>[0]));
        } finally { release.countDown(); worker.join(5000); }
    }

    @Test
    void cancelledManagerWriterNeverReplacesAndClearsItsPrivateAdmission() throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        UserDataManager manager = new UserDataManager(plugin);
        SharedUserDataRuntime runtime = runtimeMockWithRealAdmission();
        manager.bindSharedRuntime(runtime);
        SqlUserBackend replacement = mock(SqlUserBackend.class);
        AtomicReference<Runnable> queued = new AtomicReference<>();
        try {
            var result = manager.replaceSharedSqlBackendAsync(replacement, () -> {}, queued::set);
            assertFalse(result.toCompletableFuture().isDone());
            ((java.util.concurrent.Future<?>) queued.get()).cancel(false);
            assertTrue(result.toCompletableFuture().isCompletedExceptionally());
            queued.get().run();
            verify(runtime, never()).replaceBackend(any(), any());
            AtomicReference<Runnable> second = new AtomicReference<>();
            var retry = manager.replaceSharedSqlBackendAsync(replacement, () -> {}, second::set);
            assertFalse(retry.toCompletableFuture().isDone());
            assertTrue(second.get() != null, "cancelled writer released replacement bookkeeping");
            ((java.util.concurrent.Future<?>) second.get()).cancel(false);
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test
    void disableSettlesAcceptedNeverRunBeginAndMakesLateCallbackInert() throws Exception {
        AdvancedCorePlugin plugin = pluginMockWithLifecycle();
        setPrivateField(plugin, "lifecycleLock", new Object());
        UserManager users = mock(UserManager.class);
        UserDataManager manager = mock(UserDataManager.class);
        when(manager.hasSharedRuntime()).thenReturn(true);
        when(users.getDataManager()).thenReturn(manager);
        when(plugin.getLoadedUserManager()).thenReturn(users);
        var scheduler = mock(com.bencodez.simpleapi.scheduler.BukkitScheduler.class);
        when(plugin.getBukkitScheduler()).thenReturn(scheduler);
        AtomicReference<Runnable> begin = new AtomicReference<>();
        doAnswer(call -> { begin.set(call.getArgument(1)); return null; })
                .when(scheduler).runTask(eq(plugin), any(Runnable.class));
        CompletionStage<Void> result = plugin.reloadAdvancedCoreAsync(true);
        try (var lifecycle = org.mockito.Mockito.mockConstruction(
                com.bencodez.advancedcore.lifecycle.AdvancedCoreLifecycle.class)) {
            plugin.onDisable();
            assertRequestFailed(result);
            begin.get().run();
            verify(plugin, never()).getServerDataFile();
        }
    }

    @Test
    void cancellingReloadObserverCannotAdmitASecondProducer() throws Exception {
        assertReloadObserverCannotRetireProducer(true);
    }

    @Test
    void completingReloadObserverCannotReportProducerSuccessOrAdmitAnother() throws Exception {
        assertReloadObserverCannotRetireProducer(false);
    }

    private void assertReloadObserverCannotRetireProducer(boolean cancel) throws Exception {
        AdvancedCorePlugin plugin = pluginMockWithLifecycle();
        setPrivateField(plugin, "lifecycleLock", new Object());
        UserManager users = mock(UserManager.class);
        UserDataManager manager = mock(UserDataManager.class);
        when(manager.hasSharedRuntime()).thenReturn(true);
        when(users.getDataManager()).thenReturn(manager);
        when(plugin.getLoadedUserManager()).thenReturn(users);
        var scheduler = mock(com.bencodez.simpleapi.scheduler.BukkitScheduler.class);
        when(plugin.getBukkitScheduler()).thenReturn(scheduler);
        CompletionStage<Void> first = plugin.reloadAdvancedCoreAsync(true);
        if (cancel) first.toCompletableFuture().cancel(false);
        else first.toCompletableFuture().complete(null);
        CompletionStage<Void> second = plugin.reloadAdvancedCoreAsync(true);
        verify(scheduler, org.mockito.Mockito.times(1)).runTask(eq(plugin), any(Runnable.class));
        assertFalse(second.toCompletableFuture().isDone(), "producer callback has never run");
    }

	@Test
	void primaryThreadCompatibilityConversionDelegatesToTheAsyncEntryPoint() {
		AdvancedCorePlugin plugin = pluginMockWithLifecycle();
		var scheduler = mock(com.bencodez.simpleapi.scheduler.BukkitScheduler.class);
		when(plugin.getBukkitScheduler()).thenReturn(scheduler);
		try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
			bukkit.when(Bukkit::getServer).thenReturn(mock(Server.class));
			bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);

			plugin.convertDataStorage(UserStorage.SQLITE, UserStorage.MYSQL);

			verify(scheduler).runTaskAsynchronously(eq(plugin), any(Runnable.class));
			verify(plugin, never()).getUserManager();
		}
	}

	@Test
	void properNameUsesPersistedCasingWhenCalledOnTheSharedStorageWorker() {
		UserManager users = mock(UserManager.class, CALLS_REAL_METHODS);
		UserDataManager manager = mock(UserDataManager.class);
		when(users.getDataManager()).thenReturn(manager);
		when(manager.hasSharedSqlBackend()).thenReturn(true);
		when(manager.mustDeferSharedStorageAccess()).thenReturn(false);
		doReturn(new ArrayList<>(List.of("Alice"))).when(users).getAllPlayerNames();
		var lookup = mock(com.bencodez.advancedcore.api.player.UuidLookup.class);
		try (MockedStatic<com.bencodez.advancedcore.api.player.UuidLookup> mocked =
				mockStatic(com.bencodez.advancedcore.api.player.UuidLookup.class);
				MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
			mocked.when(com.bencodez.advancedcore.api.player.UuidLookup::getInstance).thenReturn(lookup);
			when(lookup.getCachedName("alice")).thenReturn(null);
			when(lookup.getCachedUUID("alice")).thenReturn(null);
			bukkit.when(Bukkit::getServer).thenReturn(mock(Server.class));
			bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);

			assertEquals("Alice", users.getProperName("alice"));
			verify(users).getAllPlayerNames();
		}
	}

	@Test
	void sharedStorageReloadExposesAnIncompleteCompletionStageUntilReplacementFinishes() throws Exception {
		AdvancedCorePlugin plugin = pluginMockWithLifecycle();
        setPrivateField(plugin, "lifecycleLock", new Object());
		UserManager users = mock(UserManager.class);
		UserDataManager manager = mock(UserDataManager.class);
		when(manager.hasSharedRuntime()).thenReturn(true);
		when(users.getDataManager()).thenReturn(manager);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		var scheduler = mock(com.bencodez.simpleapi.scheduler.BukkitScheduler.class);
		when(plugin.getBukkitScheduler()).thenReturn(scheduler);

		CompletableFuture<Void> completion = plugin.reloadAdvancedCoreAsync(true).toCompletableFuture();

		verify(scheduler).runTask(eq(plugin), any(Runnable.class));
		verify(plugin, never()).getServerDataFile();
		assertFalse(completion.isDone());
	}

	@Test
	void publicStorageTypeRemainsPinnedToTheActiveSharedBackendAfterConfigReload() {
		AdvancedCorePlugin plugin = pluginMockWithLifecycle();
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		when(options.getStorageType()).thenReturn(UserStorage.SQLITE);
		when(plugin.getOptions()).thenReturn(options);
		UserManager users = mock(UserManager.class);
		UserDataManager manager = new UserDataManager(plugin);
		when(plugin.getLoadedUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(manager);
		SqlUserBackend backend = mock(SqlUserBackend.class);
		when(backend.storageType()).thenReturn(UserStorage.MYSQL);
		manager.bindSharedSqlBackend(backend, (uuid, operation) -> operation.run());
		try {
			assertEquals(UserStorage.MYSQL, plugin.getStorageType());
		} finally {
			manager.getTimer().shutdownNow();
		}
	}

	@Test
	void bulkApisUseTheNativeOwnerCapturedWithTheSharedRoute() {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		MySQL replacementOwner = mock(MySQL.class);
		SqlUserBackend replacement = mock(SqlUserBackend.class);
		when(replacement.storageType()).thenReturn(UserStorage.MYSQL);
		when(plugin.getNativeUserStorageOwner()).thenReturn(
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, replacementOwner, null));
		// Simulate the interval in a cross-type replacement where a caller could
		// otherwise observe a new route type and an unrelated legacy field.
		when(plugin.getStorageType()).thenReturn(UserStorage.SQLITE);
		when(replacementOwner.getColumns()).thenReturn(List.of("uuid", "PlayerName"));
		UserManager users = new UserManager(plugin);
		try {
			users.getDataManager().bindSharedSqlBackend(replacement, (uuid, operation) -> operation.run());

			assertEquals(List.of("uuid", "PlayerName"), users.getAllColumns());
			verify(plugin, never()).getSQLiteUserTable();
		} finally {
			users.getDataManager().getTimer().shutdownNow();
		}
	}

	@Test
	void bulkOperationHoldsLifecycleAdmissionUntilTheOldProviderIsNoLongerInUse() throws Exception {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		MySQL oldMysql = mock(MySQL.class);
		MySQL replacementMysql = mock(MySQL.class);
		SqlUserBackend oldBackend = mock(SqlUserBackend.class);
		SqlUserBackend replacementBackend = mock(SqlUserBackend.class);
		when(oldBackend.storageType()).thenReturn(UserStorage.MYSQL);
		when(oldBackend.isOpen()).thenReturn(true);
		when(replacementBackend.storageType()).thenReturn(UserStorage.MYSQL);
		when(replacementBackend.isOpen()).thenReturn(true);
		AtomicReference<AdvancedCorePlugin.UserStorageOwner> owner = new AtomicReference<>(
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, oldMysql, null));
		when(plugin.getNativeUserStorageOwner()).thenAnswer(ignored -> owner.get());
		CountDownLatch bulkEntered = new CountDownLatch(1);
		CountDownLatch releaseBulk = new CountDownLatch(1);
		CountDownLatch oldClosed = new CountDownLatch(1);
		when(oldMysql.getColumns()).thenAnswer(ignored -> {
			bulkEntered.countDown();
			assertTrue(releaseBulk.await(5, TimeUnit.SECONDS));
			return List.of("uuid");
		});
		doAnswer(ignored -> { oldClosed.countDown(); return null; }).when(oldBackend).close();

		UserManager users = new UserManager(plugin);
		RoutingCacheOwner cacheOwner = new RoutingCacheOwner(users.getDataManager());
		SharedUserDataRuntime runtime = new SharedUserDataRuntime(oldBackend, cacheOwner);
		users.getDataManager().bindSharedRuntime(runtime);
		AtomicReference<List<String>> result = new AtomicReference<>();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread bulk = new Thread(() -> {
			try { result.set(users.getAllColumns()); }
			catch (Throwable thrown) { failure.set(thrown); }
		}, "bulk-owner-admission");
		Thread replacement = new Thread(() -> runtime.replaceBackend(replacementBackend,
				() -> owner.set(new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, replacementMysql, null))),
				"replace-owner-admission");
		try {
			bulk.start();
			assertTrue(bulkEntered.await(5, TimeUnit.SECONDS));
			replacement.start();
			assertFalse(oldClosed.await(200, TimeUnit.MILLISECONDS));
			releaseBulk.countDown();
			bulk.join(5000);
			replacement.join(5000);
			assertFalse(bulk.isAlive());
			assertFalse(replacement.isAlive());
			assertEquals(List.of("uuid"), result.get());
			assertEquals(null, failure.get());
			assertTrue(oldClosed.await(1, TimeUnit.SECONDS));
		} finally {
			releaseBulk.countDown();
			users.getDataManager().getTimer().shutdownNow();
		}
	}

    @Test
    void queuedNotificationIsFencedWhenRetirementIsAdmittedBeforeItsWorkerRuns() throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        UserDataManager manager = new UserDataManager(plugin);
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        when(backend.storageType()).thenReturn(UserStorage.SQLITE);
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, new RoutingCacheOwner(manager));
        manager.bindSharedRuntime(runtime);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var delivered = new java.util.concurrent.atomic.AtomicInteger();
        manager.getTimer().execute(() -> {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new RuntimeException(failure); }
        });
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            manager.dispatchSharedUserDataNotification(delivered::incrementAndGet);
            CompletionStage<Void> retirement = manager.closeSharedRuntimeAsyncCompletion(() -> {});
            assertFalse(retirement.toCompletableFuture().isDone());
            release.countDown();
            retirement.toCompletableFuture().get(5, TimeUnit.SECONDS);
            manager.getTimer().submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals(0, delivered.get());
            assertNull(manager.getLastDeferredStorageFailure());
            verify(backend).close();
        } finally { release.countDown(); manager.getTimer().shutdownNow(); }
    }

    @Test
    void alreadyAdmittedNotificationFinishesItsNestedStorageAccessBeforeRetirement() throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        UserDataManager manager = new UserDataManager(plugin);
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        when(backend.storageType()).thenReturn(UserStorage.SQLITE);
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, new RoutingCacheOwner(manager));
        manager.bindSharedRuntime(runtime);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        var delivered = new java.util.concurrent.atomic.AtomicInteger();
        try {
            manager.dispatchSharedUserDataNotification(() -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new RuntimeException(failure); }
                runtime.withStorageReadAdmission(() -> { delivered.incrementAndGet(); return null; });
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            CompletionStage<Void> retirement = manager.closeSharedRuntimeAsyncCompletion(() -> {});
            assertFalse(retirement.toCompletableFuture().isDone());
            release.countDown();
            retirement.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, delivered.get());
            assertNull(manager.getLastDeferredStorageFailure());
            verify(backend).close();
        } finally { release.countDown(); manager.getTimer().shutdownNow(); }
    }

	@Test
	void sharedBackendReplacementCompletesOnTheManagerWorkerWithoutBlockingTheCaller() throws Exception {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		UserDataManager manager = new UserDataManager(plugin);
		SharedUserDataRuntime runtime = runtimeMockWithRealAdmission();
		SqlUserBackend replacement = mock(SqlUserBackend.class);
		when(runtime.isClosed()).thenReturn(false);
		manager.bindSharedRuntime(runtime);
		try {
			manager.replaceSharedSqlBackendAsync(replacement).toCompletableFuture().get(5, TimeUnit.SECONDS);
			verify(runtime).replaceBackend(eq(replacement), any(Runnable.class));
		} finally {
			manager.getTimer().shutdownNow();
		}
	}

    @Test
    void retirementContinuesAfterAnInFlightReplacementFails() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var started = new CountDownLatch(1); var release = new CountDownLatch(1);
            var retired = new CountDownLatch(1);
            try {
                var replacement = fixture.manager.replaceSharedSqlBackendAsync(
                        new BukkitSqlUserBackend(fixture.reload.plugin, UserStorage.MYSQL, mock(MySQL.class), null),
                        () -> {
                            started.countDown();
                            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                            catch (InterruptedException e) { throw new AssertionError(e); }
                            throw new IllegalStateException("synthetic replacement failure");
                        });
                assertTrue(started.await(5, TimeUnit.SECONDS));
                var retirement = fixture.manager.closeSharedRuntimeAsyncCompletion(retired::countDown);
                assertFalse(retirement.toCompletableFuture().isDone());
                release.countDown();
                assertRequestFailed(replacement); assertRequestFailed(retirement);
                assertTrue(retired.await(5, TimeUnit.SECONDS));
                assertTrue(fixture.runtime.isClosed(), "actual predecessor retirement must follow the failed replacement");
            } finally { release.countDown(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void directNativeStorageMutationRejectsWhileSharedRuntimeOwnsStorage() {
        AdvancedCorePlugin plugin = pluginMockWithLifecycle();
        UserManager users = mock(UserManager.class);
        UserDataManager manager = new UserDataManager(plugin);
        SharedUserDataRuntime runtime = runtimeMockWithRealAdmission();
        when(runtime.isClosed()).thenReturn(false);
        manager.bindSharedRuntime(runtime);
        when(plugin.getLoadedUserManager()).thenReturn(users);
        when(users.getDataManager()).thenReturn(manager);
        try {
            assertThrows(IllegalStateException.class, () -> plugin.loadUserAPI(UserStorage.MYSQL));
            verify(plugin, never()).getOptions();
        } finally {
            manager.getTimer().shutdownNow();
        }
    }

    @Test
    void retirementRemainsAnUnsafeReloadWindowUntilBlockingCloseCompletes() throws Exception {
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            var fixture = operationFixture();
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            var cache = org.mockito.Mockito.spy((UserCacheOwner) getPrivateField(fixture.runtime, "cacheOwner"));
            setPrivateField(fixture.runtime, "cacheOwner", cache);
            doAnswer(call -> {
                entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return Set.of();
            }).when(cache).cachedUsers();
            var after = new CountDownLatch(1);
            try {
                var retirement = fixture.manager.closeSharedRuntimeAsyncCompletion(after::countDown);
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertRequestFailed(fixture.manager.replaceSharedSqlBackendAsync(mock(SqlUserBackend.class)));
                assertEquals(1, after.getCount());
                release.countDown(); retirement.toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(after.await(5, TimeUnit.SECONDS));
                assertTrue(fixture.runtime.isClosed());
            } finally { release.countDown(); fixture.manager.getTimer().shutdownNow(); }
        }
    }

    @Test
    void conversionRunsBehindTheRuntimeMaintenanceBarrierInsteadOfTheReloadGuard() {
        AdvancedCorePlugin plugin = pluginMockWithLifecycle();
        UserManager users = mock(UserManager.class);
        UserDataManager manager = new UserDataManager(plugin);
        SharedUserDataRuntime runtime = runtimeMockWithRealAdmission();
        when(plugin.getUserManager()).thenReturn(users);
		doReturn(null).when(plugin).getNativeUserStorageOwner();
        when(users.getDataManager()).thenReturn(manager);
        when(users.getAllKeys(UserStorage.SQLITE)).thenReturn(new HashMap<>());
        doNothing().when(plugin).loadUserAPI(any(UserStorage.class));
        doNothing().when(plugin).debug(any(String.class));
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(runtime).runStorageMaintenance(any(Runnable.class));
        manager.bindSharedRuntime(runtime);
        try {
            plugin.convertDataStorage(UserStorage.SQLITE, UserStorage.MYSQL);

            verify(runtime).runStorageMaintenance(any(Runnable.class));
            verify(plugin).loadUserAPI(UserStorage.SQLITE);
            verify(plugin).loadUserAPI(UserStorage.MYSQL);
        } finally {
            manager.getTimer().shutdownNow();
        }
    }

	@Test
	void conversionEnumeratesTheActiveMysqlSourceBeforeOpeningSqlite() throws Exception {
		AdvancedCorePlugin plugin = pluginMockWithLifecycle();
		UserManager users = mock(UserManager.class);
		UserDataManager manager = new UserDataManager(plugin);
		SharedUserDataRuntime runtime = runtimeMockWithRealAdmission();
		MySQL activeMysql = mock(MySQL.class);
		Database temporaryDatabase = mock(Database.class);
		SQLite temporarySqlite = mock(SQLite.class);
		when(temporaryDatabase.getDB()).thenReturn(temporarySqlite);
		AdvancedCorePlugin.UserStorageOwner activeOwner =
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, activeMysql, null);
		UUID uuid = UUID.randomUUID();
		HashMap<UUID, ArrayList<com.bencodez.simpleapi.sql.Column>> source = new HashMap<>();
		source.put(uuid, new ArrayList<>());
		AdvancedCoreUser user = mock(AdvancedCoreUser.class);
		UserData data = mock(UserData.class);
		when(plugin.getUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(manager);
		setPrivateField(plugin, "nativeUserStorageOwner", activeOwner);
		setPrivateField(plugin, "mysql", activeMysql);
		when(users.getAllKeys(UserStorage.MYSQL)).thenReturn(source);
		when(users.getUser(uuid, false)).thenReturn(user);
		when(user.getData()).thenReturn(data);
		when(data.convert(any())).thenReturn(new HashMap<>());
		doReturn(mock(java.util.logging.Logger.class)).when(plugin).getLogger();
		doAnswer(ignored -> {
			setPrivateField(plugin, "database", temporaryDatabase);
			setPrivateField(plugin, "nativeUserStorageOwner",
					new AdvancedCorePlugin.UserStorageOwner(UserStorage.SQLITE, null,
							mock(com.bencodez.advancedcore.api.user.userstorage.sql.UserTable.class)));
			return null;
		}).when(plugin).loadUserAPI(UserStorage.SQLITE);
		doNothing().when(plugin).debug(any(String.class));
		doAnswer(call -> {
			call.getArgument(0, Runnable.class).run();
			return null;
		}).when(runtime).runStorageMaintenance(any(Runnable.class));
		manager.bindSharedRuntime(runtime);
		try {
			plugin.convertDataStorage(UserStorage.MYSQL, UserStorage.SQLITE);

			verify(plugin, never()).loadUserAPI(UserStorage.MYSQL);
			verify(users).getAllKeys(UserStorage.MYSQL);
			verify(plugin).loadUserAPI(UserStorage.SQLITE);
			verify(data).setValues(eq(UserStorage.SQLITE), any(HashMap.class));
			assertSame(activeOwner, plugin.getNativeUserStorageOwner());
			assertSame(activeMysql, getPrivateField(plugin, "mysql"));
			assertNull(getPrivateField(plugin, "database"));
			verify(activeMysql, never()).close();
			verify(temporarySqlite).closeConnection();
		} finally {
			manager.getTimer().shutdownNow();
		}
	}

	@Test
	void conversionRestoresAnActiveMysqlTargetAfterLoadingSqliteSource() throws Exception {
		AdvancedCorePlugin plugin = pluginMockWithLifecycle();
		UserManager users = mock(UserManager.class);
		UserDataManager manager = new UserDataManager(plugin);
		SharedUserDataRuntime runtime = runtimeMockWithRealAdmission();
		MySQL activeMysql = mock(MySQL.class);
		Database temporaryDatabase = mock(Database.class);
		SQLite temporarySqlite = mock(SQLite.class);
		when(temporaryDatabase.getDB()).thenReturn(temporarySqlite);
		AdvancedCorePlugin.UserStorageOwner activeOwner =
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, activeMysql, null);
		UUID uuid = UUID.randomUUID();
		HashMap<UUID, ArrayList<com.bencodez.simpleapi.sql.Column>> source = new HashMap<>();
		source.put(uuid, new ArrayList<>());
		AdvancedCoreUser user = mock(AdvancedCoreUser.class);
		UserData data = mock(UserData.class);
		when(plugin.getUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(manager);
		when(users.getAllKeys(UserStorage.SQLITE)).thenReturn(source);
		when(users.getUser(uuid, false)).thenReturn(user);
		when(user.getData()).thenReturn(data);
		when(data.convert(any())).thenReturn(new HashMap<>());
		doReturn(mock(java.util.logging.Logger.class)).when(plugin).getLogger();
		setPrivateField(plugin, "nativeUserStorageOwner", activeOwner);
		setPrivateField(plugin, "mysql", activeMysql);
		doAnswer(ignored -> {
			setPrivateField(plugin, "database", temporaryDatabase);
			setPrivateField(plugin, "nativeUserStorageOwner",
					new AdvancedCorePlugin.UserStorageOwner(UserStorage.SQLITE, null,
							mock(com.bencodez.advancedcore.api.user.userstorage.sql.UserTable.class)));
			return null;
		}).when(plugin).loadUserAPI(UserStorage.SQLITE);
		doNothing().when(plugin).debug(any(String.class));
		doAnswer(call -> {
			call.getArgument(0, Runnable.class).run();
			return null;
		}).when(runtime).runStorageMaintenance(any(Runnable.class));
		manager.bindSharedRuntime(runtime);
		try {
			plugin.convertDataStorage(UserStorage.SQLITE, UserStorage.MYSQL);

			verify(plugin, never()).loadUserAPI(UserStorage.MYSQL);
			assertSame(activeOwner, plugin.getNativeUserStorageOwner());
			assertNull(getPrivateField(plugin, "database"));
			verify(data).setValues(eq(UserStorage.MYSQL), any(HashMap.class));
			verify(activeMysql, never()).close();
			verify(temporarySqlite).closeConnection();
		} finally {
			manager.getTimer().shutdownNow();
		}
	}

	@Test
	void failedConversionRestoresTargetAndClosesTemporarySource() throws Exception {
		AdvancedCorePlugin plugin = pluginMockWithLifecycle();
		UserManager users = mock(UserManager.class);
		UserDataManager manager = new UserDataManager(plugin);
		SharedUserDataRuntime runtime = runtimeMockWithRealAdmission();
		MySQL activeMysql = mock(MySQL.class);
		Database temporaryDatabase = mock(Database.class);
		SQLite temporarySqlite = mock(SQLite.class);
		when(temporaryDatabase.getDB()).thenReturn(temporarySqlite);
		AdvancedCorePlugin.UserStorageOwner activeOwner =
				new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, activeMysql, null);
		IllegalStateException conversionFailure = new IllegalStateException("source read failed");
		when(plugin.getUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(manager);
		when(users.getAllKeys(UserStorage.SQLITE)).thenThrow(conversionFailure);
		doNothing().when(plugin).debug(any(String.class));
		setPrivateField(plugin, "nativeUserStorageOwner", activeOwner);
		setPrivateField(plugin, "mysql", activeMysql);
		doAnswer(ignored -> {
			setPrivateField(plugin, "database", temporaryDatabase);
			setPrivateField(plugin, "nativeUserStorageOwner",
					new AdvancedCorePlugin.UserStorageOwner(UserStorage.SQLITE, null,
							mock(com.bencodez.advancedcore.api.user.userstorage.sql.UserTable.class)));
			return null;
		}).when(plugin).loadUserAPI(UserStorage.SQLITE);
		doAnswer(call -> {
			call.getArgument(0, Runnable.class).run();
			return null;
		}).when(runtime).runStorageMaintenance(any(Runnable.class));
		manager.bindSharedRuntime(runtime);
		try {
			assertSame(conversionFailure,
					assertThrows(IllegalStateException.class,
							() -> plugin.convertDataStorage(UserStorage.SQLITE, UserStorage.MYSQL)));
			assertSame(activeOwner, plugin.getNativeUserStorageOwner());
			assertSame(activeMysql, getPrivateField(plugin, "mysql"));
			assertNull(getPrivateField(plugin, "database"));
			verify(activeMysql, never()).close();
			verify(temporarySqlite).closeConnection();
		} finally {
			manager.getTimer().shutdownNow();
		}
	}

	@Test
	void failedAdmittedReplacementRetainsCustodyWhenUnpublishedCloseFails() throws Exception {
        ReloadFixture fixture = publicationFixture();
        var manager = fixture.plugin.getLoadedUserManager().getDataManager();
        IllegalStateException replacementFailure = new IllegalStateException("replacement");
        IllegalStateException backendCloseFailure = new IllegalStateException("backend close");
        IllegalStateException mysqlCloseFailure = new IllegalStateException("mysql close");
        doReturn(CompletableFuture.failedFuture(replacementFailure)).when(manager)
                .replaceSharedSqlBackendAsync(any(), any(Consumer.class), any(), any(), any());
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class,
                    (mock, context) -> doThrow(mysqlCloseFailure).when(mock).close());
                var backend = org.mockito.Mockito.mockConstruction(BukkitSqlUserBackend.class,
                    (mock, context) -> doThrow(backendCloseFailure).when(mock).close())) {
            var operation = fixture.plugin.beginSharedUserStorageReload(true);
            fixture.main.getFirst().run();
            fixture.async.getFirst().run();
            var observed = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> operation.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
            assertSame(replacementFailure, observed.getCause());
            assertSame(backendCloseFailure, replacementFailure.getSuppressed()[0]);
            assertSame(mysqlCloseFailure, backendCloseFailure.getSuppressed()[0]);
            operation.quiescence().toCompletableFuture().get(5, TimeUnit.SECONDS);
            Object attempt = getPrivateField(fixture.plugin, "userStorageReloadAttempt");
            Field callbacks = attempt.getClass().getDeclaredField("callbacks");
            callbacks.setAccessible(true);
            assertTrue(((List<?>) callbacks.get(attempt)).isEmpty());
            Field prepared = attempt.getClass().getDeclaredField("preparedOwner");
            prepared.setAccessible(true);
            assertTrue(prepared.getBoolean(attempt));
            Field retained = attempt.getClass().getDeclaredField("retainedReplacement");
            retained.setAccessible(true);
            assertTrue(retained.get(attempt) != null);
            assertTrue((boolean) getPrivateField(fixture.plugin, "userStorageShutdownIncomplete"));
            verify(mysql.constructed().getFirst()).close();
            verify(backend.constructed().getFirst()).close();
        }
	}

	@Test
	void failedNativeMysqlCloseIsRetriedDuringShutdown() throws Exception {
        ReloadFixture fixture = publicationFixture();
        MySQL previousMysql = mock(MySQL.class);
        doThrow(new IllegalStateException("first close")).doNothing().when(previousMysql).close();
        doNothing().when(fixture.plugin).debug(any(Throwable.class));
        setPrivateField(fixture.plugin, "mysql", previousMysql);
        try (var mysql = org.mockito.Mockito.mockConstruction(MySQL.class)) {
            fixture.plugin.beginSharedUserStorageReload(true);
            fixture.main.getFirst().run();
            fixture.async.getFirst().run();
            fixture.plugin.closePendingNativeUserStorageOwners();
            verify(previousMysql, org.mockito.Mockito.times(2)).close();
        }
	}

	private static Object newUserStorageReplacement(UserStorage storageType, Object database, MySQL mysql,
			BukkitSqlUserBackend backend) throws Exception {
		Class<?> replacement = Class.forName(AdvancedCorePlugin.class.getName() + "$UserStorageReplacement");
		Constructor<?> constructor = replacement.getDeclaredConstructor(UserStorage.class,
				Class.forName("com.bencodez.simpleapi.sql.sqlite.Database"), MySQL.class, BukkitSqlUserBackend.class);
		constructor.setAccessible(true);
		return constructor.newInstance(storageType, database, mysql, backend);
	}

	private static void invokePrivate(Object target, String name, Class<?>[] parameterTypes, Object... arguments)
			throws Exception {
		Method method = target.getClass().getSuperclass().getDeclaredMethod(name, parameterTypes);
		method.setAccessible(true);
		method.invoke(target, arguments);
	}

	private static Field privateField(Object target, String name) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try { var field = type.getDeclaredField(name); field.setAccessible(true); return field; }
            catch (NoSuchFieldException absent) { /* Continue through test proxy superclasses. */ }
        }
        throw new NoSuchFieldException(name);
    }
    private static void setPrivateField(Object target, String name, Object value) throws Exception {
        privateField(target, name).set(target, value);
    }
    private static Object getPrivateField(Object target, String name) throws Exception {
        return privateField(target, name).get(target);
    }

	private static final class RoutingCacheOwner implements UserCacheOwner {
		private final UserDataManager manager;
		private Consumer<Runnable> lifecycleGate;
		private BiConsumer<UUID, Runnable> userGate;
		private BiConsumer<UUID, Runnable> exclusiveUserGate;

		private RoutingCacheOwner(UserDataManager manager) { this.manager = manager; }

		@Override public void bindLifecycle(SqlUserBackend backend, Consumer<Runnable> gate,
				BiConsumer<UUID, Runnable> perUserGate, BiConsumer<UUID, Runnable> perUserExclusiveGate) {
			lifecycleGate = gate;
			userGate = perUserGate;
			exclusiveUserGate = perUserExclusiveGate;
			manager.bindSharedSqlBackend(backend, gate, perUserGate, perUserExclusiveGate);
		}

		@Override public void bindBackend(SqlUserBackend backend) {
			manager.bindSharedSqlBackend(backend, lifecycleGate, userGate, exclusiveUserGate);
		}

		@Override public boolean isCached(UUID uuid) { return false; }
		@Override public DataValue getIfPresent(UUID uuid, String key) { return null; }
		@Override public void populate(UUID uuid, HashMap<String, DataValue> values) {}
		@Override public void queueChange(UUID uuid, String key, DataValue value) {}
		@Override public void flush(UUID uuid, SqlUserStorage storage) {}
		@Override public Set<UUID> cachedUsers() { return Set.of(); }
		@Override public void remove(UUID uuid) {}
		@Override public void clearAfterFlush() {}
		@Override public void shutdown() {}
	}
}
