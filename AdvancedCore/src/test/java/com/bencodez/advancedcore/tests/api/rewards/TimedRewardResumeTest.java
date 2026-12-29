package com.bencodez.advancedcore.tests.api.rewards;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.bencodez.advancedcore.AdvancedCoreConfigOptions;
import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.user.PersistedQueueReference;
import com.bencodez.advancedcore.api.rewards.RewardHandler;
import com.bencodez.advancedcore.api.rewards.RewardOptions;
import com.bencodez.advancedcore.api.user.AdvancedCoreUser;
import com.bencodez.advancedcore.api.user.UserData;
import com.bencodez.advancedcore.api.user.UserDataFetchMode;
import com.bencodez.advancedcore.api.user.UserManager;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.api.user.usercache.UserDataManager;

/** Delayed rewards that lost their timer at a restart are taken over when the player joins. */
class TimedRewardResumeTest {
    private static final long MINUTE = TimeUnit.MINUTES.toMillis(1);

    @TempDir File directory;
    private final AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
    private final Player player = mock(Player.class);
    private final List<Runnable> checks = new ArrayList<>();
    private final List<Long> delays = new ArrayList<>();
    private final List<String> given = new ArrayList<>();
    private ArrayList<String> stored = new ArrayList<>();
    private RewardHandler handler;
    private AdvancedCoreUser user;

    @BeforeEach void setup() {
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getDataFolder()).thenReturn(directory);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
        when(options.isOnlineMode()).thenReturn(true);
        when(options.isProcessRewards()).thenReturn(true);
        when(plugin.getOptions()).thenReturn(options);
        UserManager users = mock(UserManager.class);
        when(users.getDataManager()).thenReturn(mock(UserDataManager.class));
        when(plugin.getUserManager()).thenReturn(users);
        when(player.isOnline()).thenReturn(true);
        ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return null; }).when(timer).execute(any());
        when(plugin.getTimer()).thenReturn(timer);
        ScheduledExecutorService delayed = mock(ScheduledExecutorService.class);
        when(delayed.schedule(any(Runnable.class), anyLong(), any())).thenAnswer(call -> {
            checks.add(call.getArgument(0)); delays.add(call.getArgument(1)); return null;
        });
        AdvancedCorePlugin.setInstance(plugin);
        handler = new RewardHandler(plugin) {
            @Override public ScheduledExecutorService getDelayedTimer() { return delayed; }
            @Override public CompletionStage<Void> givePersistedQueueRewardAsync(AdvancedCoreUser target,
                    PersistedQueueReference reference, RewardOptions rewardOptions) {
                given.add(target.getPlayerName());
                return CompletableFuture.completedFuture(null);
            }
        };
        when(plugin.getRewardHandler()).thenReturn(handler);
        UserData data = mock(UserData.class);
        when(data.getStringList(anyString(), any(UserDataFetchMode.class))).thenAnswer(call -> new ArrayList<>(stored));
        doAnswer(call -> save(call.getArgument(1))).when(data).setStringList(anyString(), any());
        doAnswer(call -> save(call.getArgument(1))).when(data).setStringList(anyString(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        user = new AdvancedCoreUser(plugin, UUID.randomUUID(), "Voter") {
            @Override public Player getPlayer() { return player; }
            @Override public boolean isOnline() { return true; }
        };
        user.setData(data);
    }

    @AfterEach void close() {
        handler.getRewardEligibility().close();
        AdvancedCorePlugin.setInstance(null);
    }

    private Object save(ArrayList<String> value) {
        stored = new ArrayList<>(value); return null;
    }

    private void pending(UserStorage storage, long time) {
        when(plugin.getStorageType()).thenReturn(storage);
        stored = new ArrayList<>(List.of("Delayed%ExecutionTime/%" + time));
    }

    private void runChecks() {
        List<Runnable> due = new ArrayList<>(checks); checks.clear(); due.forEach(Runnable::run);
    }

    @Test void overdueRewardIsGivenOnceAfterLogin() {
        pending(UserStorage.SQLITE, System.currentTimeMillis() - 1000);

        user.resumeTimedRewards();
        user.resumeTimedRewards();
        runChecks();
        user.resumeTimedRewards();
        runChecks();

        assertEquals(List.of("Voter"), given);
        assertEquals(List.of(), stored);
    }

    @Test void rewardThatIsNotDueKeepsItsTime() {
        pending(UserStorage.SQLITE, System.currentTimeMillis() + 5 * MINUTE);

        user.resumeTimedRewards();

        assertEquals(1, delays.size());
        assertTrue(delays.get(0) > 4 * MINUTE && delays.get(0) < 6 * MINUTE, "" + delays);
        assertEquals(List.of(), given);
    }

    @Test void repeatedLoginsShareOneTimer() {
        pending(UserStorage.SQLITE, System.currentTimeMillis() + 5 * MINUTE);

        user.resumeTimedRewards();
        user.resumeTimedRewards();
        assertEquals(1, checks.size());

        runChecks();
        user.resumeTimedRewards();
        assertEquals(1, checks.size(), "a finished timer must not block the next login");
    }

    /** A bulk command adds rewards through a user that only sees its own snapshot. */
    @Test void loginIsNotBlockedByATimerThatReadsAnOldSnapshot() {
        long time = System.currentTimeMillis() - 1000;
        pending(UserStorage.SQLITE, time);
        AdvancedCoreUser bulk = new AdvancedCoreUser(plugin, UUID.fromString(user.getUUID()), "Voter");
        UserData snapshot = mock(UserData.class);
        when(snapshot.getStringList(anyString(), any(UserDataFetchMode.class))).thenReturn(new ArrayList<>());
        bulk.setData(snapshot);
        bulk.loadTimedDelayedTimer(time);

        user.resumeTimedRewards();
        runChecks();

        assertEquals(List.of("Voter"), given);
        assertEquals(List.of(), stored);
    }

    @Test void sharedDatabaseRewardWithoutAnOwnerIsNotRestarted() {
        pending(UserStorage.MYSQL, System.currentTimeMillis() - MINUTE);

        user.resumeTimedRewards();

        assertEquals(List.of(), checks);
        assertEquals(1, stored.size());
    }

    @Test void disabledRewardProcessingKeepsTheReward() {
        pending(UserStorage.SQLITE, System.currentTimeMillis() - 1000);
        when(plugin.getOptions().isProcessRewards()).thenReturn(false);

        user.resumeTimedRewards();

        assertEquals(List.of(), checks);
        assertEquals(1, stored.size());
    }
}
