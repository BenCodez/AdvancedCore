package com.bencodez.advancedcore.tests.user;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import java.util.logging.Logger;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.AdvancedCoreConfigOptions;
import com.bencodez.advancedcore.api.user.UserManager;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.api.user.usercache.UserDataManager;
import com.bencodez.advancedcore.api.user.userstorage.mysql.MySQL;
import com.bencodez.advancedcore.bukkit.runtime.BukkitRuntimePlatform;
import com.bencodez.advancedcore.bukkit.user.runtime.BukkitUserRuntimeBootstrap;
import com.bencodez.advancedcore.core.runtime.AdvancedCoreRuntime;

class BukkitUserRuntimeShutdownTest {
    @Test void terminalFallbackCannotCloseNativeOwnerAfterSharedFlushFailure() throws Exception {
        AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
        MySQL mysql = mock(MySQL.class); UserManager users = mock(UserManager.class);
        when(plugin.isLoadUserData()).thenReturn(true);
        when(plugin.getStorageType()).thenReturn(UserStorage.MYSQL);
        when(plugin.getMysql()).thenReturn(mysql);
        when(plugin.getNativeUserStorageOwner()).thenReturn(
                new AdvancedCorePlugin.UserStorageOwner(UserStorage.MYSQL, mysql, null));
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        UserDataManager manager = new UserDataManager(plugin);
        when(users.getDataManager()).thenReturn(manager);
        when(plugin.getLoadedUserManager()).thenReturn(users);
        var backend = mock(com.bencodez.advancedcore.core.user.storage.sql.SqlUserBackend.class);
        when(backend.storageType()).thenReturn(UserStorage.MYSQL); when(backend.isOpen()).thenReturn(true);
        var storage = mock(com.bencodez.advancedcore.core.user.storage.SqlUserStorage.class);
        java.util.UUID uuid = java.util.UUID.randomUUID(); when(backend.user(uuid)).thenReturn(storage);
        var cache = mock(com.bencodez.advancedcore.core.user.runtime.UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(java.util.Set.of(uuid));
        org.mockito.Mockito.doThrow(new IllegalStateException("synthetic queued flush failure"))
                .when(cache).flush(org.mockito.ArgumentMatchers.eq(uuid), org.mockito.ArgumentMatchers.eq(UserStorage.MYSQL),
                        org.mockito.ArgumentMatchers.same(storage));
        var runtime = new com.bencodez.advancedcore.core.user.runtime.SharedUserDataRuntime(backend, cache);
        manager.bindSharedRuntime(runtime);
        var platform = new BukkitRuntimePlatform(plugin);
        try {
            platform.beforeExecutorShutdown().stream().filter(action -> action.name().equals("user storage"))
                    .forEach(action -> action.action().run());
            var field = platform.getClass().getDeclaredField("userStorageRetirement"); field.setAccessible(true);
            var retirement = (java.util.concurrent.CompletionStage<?>) field.get(platform);
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> retirement.toCompletableFuture().get(3, java.util.concurrent.TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertTrue(manager.hasSharedRuntime());
            platform.afterStorageExecutorShutdown().forEach(action -> action.action().run());
            var closing = platform.getClass().getDeclaredField("asynchronousOwnerClose"); closing.setAccessible(true);
            var reference = (java.util.concurrent.atomic.AtomicReference<?>) closing.get(platform);
            if (reference.get() instanceof java.util.concurrent.CompletableFuture<?> future)
                future.handle((ok, failure) -> null).get(3, java.util.concurrent.TimeUnit.SECONDS);
            verify(mysql, org.mockito.Mockito.never()).close();
            verify(cache, org.mockito.Mockito.never()).clearAfterFlush();
            verify(backend, org.mockito.Mockito.never()).close();
            org.junit.jupiter.api.Assertions.assertTrue(manager.hasSharedRuntime());
        } finally { manager.getTimer().shutdownNow(); }
    }

    @Test void runtimeShutdownWaitsForSharedRetirementBeforeClosingLegacyMysql() {
        AdvancedCorePlugin plugin = com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture.plugin();
        AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
        MySQL mysql = mock(MySQL.class);
        UserManager users = mock(UserManager.class);
        when(plugin.isLoadUserData()).thenReturn(true);
        when(plugin.getOptions()).thenReturn(options);
        when(options.getStorageType()).thenReturn(UserStorage.MYSQL);
        when(plugin.getStorageType()).thenReturn(UserStorage.MYSQL);
        when(plugin.getMysql()).thenReturn(mysql);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        UserDataManager manager = new UserDataManager(plugin);
        when(users.getDataManager()).thenReturn(manager);
        when(plugin.getLoadedUserManager()).thenReturn(users);
        try {
            BukkitUserRuntimeBootstrap.bindAfterStorageInitialization(plugin, manager);
            new AdvancedCoreRuntime(new BukkitRuntimePlatform(plugin)).shutdown();
            verify(mysql).close();
        } finally {
            manager.getTimer().shutdownNow();
        }
    }
}
