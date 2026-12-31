package com.bencodez.advancedcore.tests.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.item.FullInventoryHandler;
import com.bencodez.advancedcore.api.rewards.RewardHandler;
import com.bencodez.advancedcore.api.time.TimeChecker;
import com.bencodez.advancedcore.api.user.AdvancedCoreUser;
import com.bencodez.advancedcore.api.user.UserManager;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.api.user.usercache.UserDataManager;
import com.bencodez.advancedcore.api.user.userstorage.sql.UserTable;
import com.bencodez.advancedcore.bukkit.runtime.BukkitRuntimePlatform;
import com.bencodez.advancedcore.core.platform.RuntimePlatform;
import com.bencodez.advancedcore.core.user.runtime.SharedUserDataRuntime;
import com.bencodez.advancedcore.data.ServerData;
import com.bencodez.simpleapi.file.DurableFiles;
import com.bencodez.simpleapi.scheduler.BukkitScheduler;
import com.bencodez.simpleapi.sql.sqlite.db.SQLite;

class ShutdownClassLoadingTest {
    @Test
    void inventoryPublicationCanFinishAfterPluginJarCloses() throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        ServerData data = mock(ServerData.class);
        when(plugin.getServerDataFile()).thenReturn(data);
        when(data.getData()).thenReturn(new YamlConfiguration());
        when(data.mutateFinalData(any())).thenReturn(CompletableFuture.completedFuture(null));

        // Only the handler and its own nested types belong to this throwaway loader.
        // Closing it must prevent a fallback to already-loaded copies in Surefire.
        ArrayDeque<Runnable> work = new ArrayDeque<>();
        CompletionStage<?> publication;
        try (HandlerLoader loader = new HandlerLoader(FullInventoryHandler.class)) {
            Class<?> type = loader.loadClass(FullInventoryHandler.class.getName());
            Object handler = type.getConstructor(AdvancedCorePlugin.class).newInstance(plugin);
            publication = (CompletionStage<?>) type.getMethod("shutdownAsync", Executor.class)
                    .invoke(handler, (Executor) work::add);
            assertFalse(publication.toCompletableFuture().isDone());
        }
        while (!work.isEmpty()) work.remove().run();
        publication.toCompletableFuture().get(5, TimeUnit.SECONDS);
        verify(data).mutateFinalData(any());
    }

    @Test
    void firstDirectoryForceCanRunAfterPluginJarCloses(@TempDir Path directory) throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        Object owner;
        java.lang.reflect.Method force;
        try (MockedConstruction<BukkitScheduler> scheduler = mockConstruction(BukkitScheduler.class);
                HandlerLoader loader = new HandlerLoader(ServerData.class, DurableFiles.class)) {
            Class<?> type = loader.loadClass(ServerData.class.getName());
            owner = type.getConstructor(AdvancedCorePlugin.class).newInstance(plugin);
            force = type.getDeclaredMethod("forceDirectory", Path.class);
            force.setAccessible(true);
        }
        force.invoke(owner, directory);
    }

    @Test
    void emptyServerStorageRetiresAfterPluginJarCloses() throws Exception {
        try (RetirementFixture fixture = new RetirementFixture()) {
            fixture.beginStorageShutdown();
            fixture.closeJar();
            fixture.runWorker();
            fixture.retirement().get(5, TimeUnit.SECONDS);
            verify(fixture.sqlite).closeConnection();
        }
    }

    @Test
    void storageWithoutAUserManagerRetiresAfterPluginJarCloses() throws Exception {
        try (RetirementFixture fixture = new RetirementFixture(false)) {
            TimeChecker time = mock(TimeChecker.class);
            CompletableFuture<Void> timeRetired = new CompletableFuture<>();
            when(time.beginShutdown()).thenReturn(timeRetired);
            when(fixture.plugin.getTimeChecker()).thenReturn(time);
            fixture.beginStorageShutdown();
            fixture.closeJar();
            timeRetired.complete(null);
            fixture.retirement().get(5, TimeUnit.SECONDS);
            verify(fixture.sqlite).closeConnection();
        }
    }

    @Test
    void replayAcceptedBeforeTheWorkerRunsIsStillAwaited() throws Exception {
        try (RetirementFixture fixture = new RetirementFixture()) {
            fixture.beginStorageShutdown();
            // Added after the callback was prepared, so an early snapshot would miss it.
            CompletableFuture<Void> replay = fixture.addPendingReplay();
            fixture.closeJar();
            fixture.runWorker();
            assertFalse(fixture.retirement().isDone());
            verify(fixture.sqlite, never()).closeConnection();

            replay.complete(null);
            fixture.runWorker();
            fixture.retirement().get(5, TimeUnit.SECONDS);
            verify(fixture.sqlite).closeConnection();
        }
    }

    @Test
    void failedReplayAcknowledgementKeepsStorageOpen() throws Exception {
        try (RetirementFixture fixture = new RetirementFixture()) {
            fixture.beginStorageShutdown();
            CompletableFuture<Void> replay = fixture.addPendingReplay();
            fixture.closeJar();
            fixture.runWorker();
            replay.completeExceptionally(new IllegalStateException("acknowledgement failed"));
            fixture.runWorker();
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> fixture.retirement().get(5, TimeUnit.SECONDS));
            assertEquals("acknowledgement failed", failure.getCause().getMessage());
            verify(fixture.sqlite, never()).closeConnection();
        }
    }

    /** Real retirement code in a closable loader, with SQLite storage and a manual manager worker. */
    private static final class RetirementFixture implements AutoCloseable {
        private final AdvancedCorePlugin plugin = StorageProducerFixture.plugin();
        private final SQLite sqlite = mock(SQLite.class);
        private final ArrayDeque<Runnable> work = new ArrayDeque<>();
        private final HandlerLoader loader = new HandlerLoader(BukkitRuntimePlatform.class, AdvancedCoreUser.class);
        private final RuntimePlatform platform;

        RetirementFixture() throws Exception { this(true); }

        RetirementFixture(boolean withUserManager) throws Exception {
            RewardHandler rewards = mock(RewardHandler.class);
            when(plugin.getRewardHandler()).thenReturn(rewards);
            when(plugin.getLogger()).thenReturn(mock(java.util.logging.Logger.class));
            when(plugin.isLoadUserData()).thenReturn(true);
            UserManager users = mock(UserManager.class);
            UserDataManager manager = mock(UserDataManager.class);
            ScheduledExecutorService worker = mock(ScheduledExecutorService.class);
            when(plugin.getLoadedUserManager()).thenReturn(withUserManager ? users : null);
            when(users.getDataManager()).thenReturn(manager);
            when(manager.getTimer()).thenReturn(worker);
            // SQLite has no shared runtime, so retirement continues on the owner-close thread.
            when(manager.closeSharedRuntimeAsyncCompletion(any())).thenReturn(null);
            doAnswer(call -> work.add(call.getArgument(0))).when(worker).execute(any(Runnable.class));
            UserTable table = mock(UserTable.class);
            when(table.getSqLite()).thenReturn(sqlite);
            when(plugin.getNativeUserStorageOwner())
                    .thenReturn(new AdvancedCorePlugin.UserStorageOwner(UserStorage.SQLITE, null, table));
            // A server that opened its SQLite storage has loaded these. No player class is listed.
            for (Class<?> type : List.of(AdvancedCorePlugin.class, AdvancedCorePlugin.UserStorageOwner.class,
                    UserStorage.class, UserTable.class, SQLite.class, UserManager.class, UserDataManager.class,
                    SharedUserDataRuntime.StorageAdmission.class))
                loader.loadClass(type.getName());
            Class<?> platformType = loader.loadClass(BukkitRuntimePlatform.class.getName());
            assertNull(loader.loaded(AdvancedCoreUser.class.getName()), "AdvancedCoreUser must start unloaded");
            platform = (RuntimePlatform) platformType.getConstructor(AdvancedCorePlugin.class).newInstance(plugin);
        }

        void beginStorageShutdown() throws Exception {
            for (RuntimePlatform.Cleanup cleanup : platform.beforeExecutorShutdown()) {
                if (List.of("delayed reward admission", "time change admission", "user storage")
                        .contains(cleanup.name())) cleanup.action().run();
            }
        }

        CompletableFuture<Void> retirement() {
            return platform.beforeExecutorShutdownCompletion().toCompletableFuture();
        }

        void runWorker() {
            while (!work.isEmpty()) work.remove().run();
        }

        void closeJar() throws Exception { loader.close(); }

        @SuppressWarnings("unchecked")
        CompletableFuture<Void> addPendingReplay() throws Exception {
            // Loading it here would hide the bug. Production code must have loaded it already.
            Class<?> user = loader.loaded(AdvancedCoreUser.class.getName());
            assertNotNull(user, "the platform must load AdvancedCoreUser while the JAR is open");
            Class<?> claimsType = loader.loadClass(user.getName() + "$ReplayClaims");
            var constructor = claimsType.getDeclaredConstructor();
            constructor.setAccessible(true);
            Object claims = constructor.newInstance();
            CompletableFuture<Void> pending = new CompletableFuture<>();
            var tail = claimsType.getDeclaredField("serialReplayTail");
            tail.setAccessible(true);
            tail.set(claims, pending);
            var all = user.getDeclaredField("REPLAY_CLAIMS");
            all.setAccessible(true);
            ((Map<Object, Object>) all.get(null)).put(plugin, new HashMap<>(Map.of("player", claims)));
            return pending;
        }

        @Override public void close() throws Exception { loader.close(); }
    }

    private static final class HandlerLoader extends URLClassLoader {
        private final String[] owners;
        private final Set<String> resolved = new HashSet<>();
        private boolean closed;

        HandlerLoader(Class<?>... types) {
            super(new URL[0], types[0].getClassLoader());
            owners = new String[types.length];
            for (int i = 0; i < types.length; i++) {
                addURL(types[i].getProtectionDomain().getCodeSource().getLocation());
                owners[i] = types[i].getName();
            }
        }

        synchronized Class<?> loaded(String name) { return findLoadedClass(name); }

        @Override public synchronized void close() throws java.io.IOException {
            closed = true;
            super.close();
        }

        @Override protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            // The parent still has every plugin class. Falling back to it would hide a class
            // that a closed plugin JAR can no longer provide.
            if (name.startsWith("com.bencodez.") && !resolved.contains(name)) {
                if (closed) throw new ClassNotFoundException(name + " (zip file closed)");
                resolved.add(name);
            }
            for (String owner : owners) {
                if (name.equals(owner) || name.startsWith(owner + "$")) {
                    Class<?> type = findLoadedClass(name);
                    if (type == null) type = findClass(name);
                    if (resolve) resolveClass(type);
                    return type;
                }
            }
            return super.loadClass(name, resolve);
        }
    }
}
