package com.bencodez.advancedcore.tests;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.api.user.userstorage.mysql.MySQL;
import com.bencodez.advancedcore.tests.lifecycle.StorageProducerFixture;
import com.bencodez.simpleapi.sql.mysql.ConnectionManager;
import com.bencodez.simpleapi.sql.mysql.DbType;
import java.lang.reflect.Field;
import java.net.ConnectException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SqlStartupRecoveryTest {
    private final AdvancedCorePlugin plugin = StorageProducerFixture.deepPlugin();
    private final YamlConfiguration config = new YamlConfiguration();
    private final ArrayDeque<Runnable> workers = new ArrayDeque<>(), owners = new ArrayDeque<>();
    private final List<Long> delays = new ArrayList<>();
    private final ScheduledFuture<?> future = mock(ScheduledFuture.class);
    private final SQLException full = new SQLNonTransientConnectionException("Too many connections", "08004", 1040);

    @BeforeEach void setup() throws Exception {
        Field load = AdvancedCorePlugin.class.getDeclaredField("loadUserData");
        load.setAccessible(true);
        load.setBoolean(plugin, true);
        Field lock = AdvancedCorePlugin.class.getDeclaredField("pendingNativeUserStorageCloseLock");
        lock.setAccessible(true);
        lock.set(plugin, new Object());
        Field pending = AdvancedCorePlugin.class.getDeclaredField("pendingNativeUserStorageCloses");
        pending.setAccessible(true);
        pending.set(plugin, new ArrayList<>());
        doCallRealMethod().when(plugin).closePendingNativeUserStorageOwners();
        config.set("DataStorage", "MYSQL");
        config.set("Database.Host", "localhost");
        config.set("Database.Port", 3306);
        config.set("Database.Username", "fixture");
        config.set("Database.Password", "secret");
        config.set("Database.Database", "test");
        config.set("Database.MaxConnections", 1);
        config.set("Database.AutoReconnect.Enabled", true);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getName()).thenReturn("Fixture");
        when(plugin.getOptions().getYmlConfig().getData()).thenReturn(config);
        when(plugin.getOptions().getStorageType()).thenReturn(UserStorage.MYSQL);
        when(plugin.getUserManager().getDataManager().getKeys()).thenReturn(new ArrayList<>());
        when(plugin.getTimer().schedule(any(Runnable.class), anyLong(), eq(TimeUnit.SECONDS))).thenAnswer(call -> {
            workers.add(call.getArgument(0));
            delays.add(call.getArgument(1));
            return future;
        });
        doAnswer(call -> { owners.add(call.getArgument(1)); return null; })
                .when(plugin.getBukkitScheduler()).runTask(eq(plugin), any(Runnable.class));
    }

    private boolean start() throws Exception {
        var method = AdvancedCorePlugin.class.getDeclaredMethod("deferSqlStartup");
        method.setAccessible(true);
        return (boolean) method.invoke(plugin);
    }

    private void cancel() throws Exception {
        var method = AdvancedCorePlugin.class.getDeclaredMethod("cancelSqlStartup");
        method.setAccessible(true);
        method.invoke(plugin);
    }

    private void reject(Exception failure) throws Exception {
        try (var managers = mockConstruction(ConnectionManager.class, (manager, context) ->
                when(manager.getLastOpenFailure()).thenReturn(failure))) {
            workers.remove().run();
            verify(managers.constructed().get(0)).close();
            owners.remove().run();
        }
        verify(plugin, never()).setMysql(any());
        verify(plugin, never()).onPostLoad();
    }

    @Test void missingDisabledAndSqliteKeepSynchronousPath() throws Exception {
        config.set("Database.AutoReconnect", null);
        assertFalse(start());
        config.set("Database.AutoReconnect.Enabled", false);
        assertFalse(start());
        config.set("Database.AutoReconnect.Enabled", true);
        config.set("DataStorage", "SQLITE");
        assertFalse(start());
        assertTrue(workers.isEmpty());
    }

    @Test void exhaustedPoolThenRefusalThenRecoveryPublishesOnceOnOwner() throws Exception {
        assertTrue(start());
        reject(full);
        reject(new ConnectException("Connection refused"));
        assertEquals(List.of(0L, 5L, 10L), delays);
        try (var managers = mockConstruction(ConnectionManager.class, (manager, context) -> {
            when(manager.open()).thenReturn(true);
            when(manager.getDbType()).thenReturn(DbType.MYSQL);
            var connection = mock(java.sql.Connection.class, RETURNS_DEEP_STUBS);
            when(manager.getConnectionChecked()).thenReturn(connection);
            when(connection.prepareStatement(anyString()).executeQuery()).thenAnswer(call -> mock(java.sql.ResultSet.class));
        })) {
            workers.remove().run();
            verify(plugin, never()).loadHook();
            verify(plugin, never()).setMysql(any());
            Runnable publish = owners.remove();
            publish.run();
            publish.run();
            var table = org.mockito.ArgumentCaptor.forClass(MySQL.class);
            verify(plugin).setMysql(table.capture());
            try {
                verify(plugin).loadHook();
                verify(plugin).onPostLoad();
                verify(plugin, never()).onPreLoad();
                verify(plugin.getLogger()).info(contains("recovered"));
                assertTrue(workers.isEmpty());
            } finally { table.getValue().close(); }
            verify(managers.constructed().get(0)).close();
        }
    }

    @Test void recoveredProviderIsEligibleBeforeRuntimeBindingButLegacySetterIsNot() throws Exception {
        doCallRealMethod().when(plugin).setMysql(any());
        doCallRealMethod().when(plugin).getMysql();
        var admission = plugin.getSharedUserStorageAdmission();
        Field eligible = admission.getClass().getDeclaredField("eligibleProvider");
        eligible.setAccessible(true);
        assertTrue(start());
        try (var tables = mockConstruction(MySQL.class)) {
            workers.remove().run();
            MySQL ready = tables.constructed().get(0);
            doAnswer(call -> {
                assertSame(ready, plugin.getMysql());
                assertSame(ready, eligible.get(admission));
                return null;
            }).when(plugin).loadHook();
            owners.remove().run();
            verify(plugin).loadHook();
            plugin.setMysql(mock(MySQL.class));
            assertNull(eligible.get(admission));
        }
    }

    @Test void finalDelayRepeatsUntilLimitThenDisables() throws Exception {
        config.set("Database.AutoReconnect.RetryDelays", List.of(1, 3));
        config.set("Database.AutoReconnect.MaxRetries", 3);
        assertTrue(start());
        for (int i = 0; i < 4; i++) reject(full);
        assertEquals(List.of(0L, 1L, 3L, 3L), delays);
        verify(plugin.getServer().getPluginManager()).disablePlugin(plugin);
        assertTrue(workers.isEmpty());
    }

    @Test void badCredentialsAreTerminalAndNeverLogged() throws Exception {
        assertTrue(start());
        reject(new SQLException("secret", "28000", 1045));
        verify(plugin.getServer().getPluginManager()).disablePlugin(plugin);
        verify(plugin.getLogger(), never()).severe(contains("secret"));
        assertTrue(workers.isEmpty());
    }

    @Test void shutdownCancelsDelayedAttemptAndFencesStaleTask() throws Exception {
        assertTrue(start());
        reject(full);
        cancel();
        verify(future).cancel(false);
        workers.remove().run();
        assertTrue(owners.isEmpty());
    }

    @Test void rejectedHandoffRetriesSamePoolAndHonorsSilentRecovery() throws Exception {
        config.set("Database.AutoReconnect.LogRecovery", false);
        assertTrue(start());
        reject(new java.sql.SQLTimeoutException());
        doThrow(new java.util.concurrent.RejectedExecutionException())
                .doAnswer(call -> { owners.add(call.getArgument(1)); return null; })
                .when(plugin.getBukkitScheduler()).runTask(eq(plugin), any(Runnable.class));
        try (var tables = mockConstruction(MySQL.class)) {
            workers.remove().run();
            assertTrue(owners.isEmpty());
            workers.remove().run();
            owners.remove().run();
            assertEquals(1, tables.constructed().size());
            verify(plugin).setMysql(tables.constructed().get(0));
            verify(plugin).onPostLoad();
            verify(plugin.getLogger(), never()).info(contains("recovered"));
        }
    }

    @Test void shutdownDuringOpenClosesLatePoolWithoutDispatch() throws Exception {
        assertTrue(start());
        try (var tables = mockConstruction(MySQL.class, (table, context) -> cancel())) {
            workers.remove().run();
            verify(tables.constructed().get(0)).close();
            assertTrue(owners.isEmpty());
        }
    }

    @Test void zeroRetryBudgetAndInvalidDelaysDoNotSpin() throws Exception {
        config.set("Database.AutoReconnect.RetryDelays", List.of(0));
        var failure = assertThrows(java.lang.reflect.InvocationTargetException.class, this::start);
        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        config.set("Database.AutoReconnect.RetryDelays", List.of(1));
        config.set("Database.AutoReconnect.MaxRetries", 0);
        assertTrue(start());
        reject(full);
        assertTrue(workers.isEmpty());
        verify(plugin.getServer().getPluginManager()).disablePlugin(plugin);
    }

    @Test void shutdownTransfersPendingPoolToAsyncRetirementWithoutPublishing() throws Exception {
        assertTrue(start());
        try (var tables = mockConstruction(MySQL.class)) {
            workers.remove().run();
            MySQL pending = tables.constructed().get(0);
            cancel();
            owners.remove().run();
            verify(plugin, never()).setMysql(any());
            verify(pending, never()).close();
            Thread owner = Thread.currentThread();
            doAnswer(call -> {
                assertNotSame(owner, Thread.currentThread());
                return null;
            }).when(pending).close();
            when(plugin.isLoadUserData()).thenReturn(true);
            doReturn(null).when(plugin).getLoadedUserManager();
            doCallRealMethod().when(plugin).captureSharedUserStorageShutdown();
            doReturn(null).when(plugin).getNativeUserStorageOwner();
            doReturn(null).when(plugin).getMysql();
            var platform = new com.bencodez.advancedcore.bukkit.runtime.BukkitRuntimePlatform(plugin);
            var retirement = platform.getClass().getDeclaredMethod("closeUserStorageAfterSharedRetirement");
            retirement.setAccessible(true);
            ((java.util.concurrent.CompletionStage<?>) retirement.invoke(platform))
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            verify(pending).close();
        }
    }
}
