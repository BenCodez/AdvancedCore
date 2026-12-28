package com.bencodez.advancedcore.tests.api.rewards;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.bencodez.advancedcore.AdvancedCoreConfigOptions;
import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.rewards.Reward;
import com.bencodez.advancedcore.api.rewards.RewardHandler;
import com.bencodez.advancedcore.api.rewards.RewardOptions;
import com.bencodez.advancedcore.api.user.AdvancedCoreUser;
import com.bencodez.advancedcore.api.user.PersistedQueueReference;
import com.bencodez.advancedcore.api.user.UserData;
import com.bencodez.advancedcore.api.user.UserDataFetchMode;
import com.bencodez.advancedcore.api.user.UserManager;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.api.user.usercache.UserDataManager;

/** Servers that share one MySQL database must each give only the delayed rewards they created. */
class SharedTimedRewardsTest {
    private static final long HOUR = 3_600_000;

    @TempDir Path folders;
    private final UUID id = UUID.randomUUID();
    private final List<Server> servers = new ArrayList<>();
    private final List<String> given = new ArrayList<>();
    private ArrayList<String> database = new ArrayList<>();
    private boolean failing;

    /** One server process. Starting another with the same name is a restart. */
    private final class Server {
        private final String name;
        private final List<Runnable> timers = new ArrayList<>();
        private final List<Runnable> writes = new ArrayList<>();
        private final RewardHandler handler;
        private final AdvancedCoreUser user;
        /** What this server loaded earlier, or null to read the database. */
        private ArrayList<String> cache;

        private Server(String name) {
            this.name = name;
            AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
            File folder = folders.resolve(name).toFile();
            when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getDataFolder()).thenReturn(folder);
            when(plugin.getLogger()).thenReturn(mock(Logger.class));
            when(plugin.getStorageType()).thenReturn(UserStorage.MYSQL);
            AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
            when(options.isOnlineMode()).thenReturn(true);
            when(options.isProcessRewards()).thenReturn(true);
            when(options.getServer()).thenReturn(name);
            when(plugin.getOptions()).thenReturn(options);
            UserManager users = mock(UserManager.class);
            when(users.getDataManager()).thenReturn(mock(UserDataManager.class));
            when(plugin.getUserManager()).thenReturn(users);
            ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
            doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return null; }).when(timer).execute(any());
            when(plugin.getTimer()).thenReturn(timer);
            ScheduledExecutorService delayed = mock(ScheduledExecutorService.class);
            when(delayed.schedule(any(Runnable.class), anyLong(), any())).thenAnswer(call -> {
                timers.add(call.getArgument(0)); return null;
            });
            doAnswer(call -> { writes.add(call.getArgument(0)); return null; }).when(delayed).execute(any());
            AdvancedCorePlugin.setInstance(plugin);
            handler = new RewardHandler(plugin) {
                @Override public ScheduledExecutorService getDelayedTimer() { return delayed; }
                @Override public CompletionStage<Void> givePersistedQueueRewardAsync(AdvancedCoreUser target,
                        PersistedQueueReference reference, RewardOptions rewardOptions) {
                    if (failing) return CompletableFuture.failedFuture(new IllegalStateException("temporary"));
                    given.add(name + " " + rewardOptions.getPlaceholders().get("reward"));
                    return CompletableFuture.completedFuture(null);
                }
            };
            when(plugin.getRewardHandler()).thenReturn(handler);
            UserData data = mock(UserData.class);
            when(data.getStringList(anyString(), any(UserDataFetchMode.class)))
                    .thenAnswer(call -> new ArrayList<>(cache == null ? database : cache));
            doAnswer(call -> save(call.getArgument(1))).when(data).setStringList(anyString(), any());
            doAnswer(call -> save(call.getArgument(1))).when(data).setStringList(anyString(), any(), anyBoolean());
            Player player = mock(Player.class);
            when(player.isOnline()).thenReturn(true);
            user = new AdvancedCoreUser(plugin, id, "Voter") {
                @Override public Player getPlayer() { return player; }
                @Override public boolean isOnline() { return true; }
            };
            user.setData(data);
            servers.add(this);
        }

        private Object save(ArrayList<String> value) {
            database = new ArrayList<>(value);
            if (cache != null) cache = new ArrayList<>(value);
            return null;
        }

        private void delay(String reward, long time) {
            Reward added = mock(Reward.class);
            when(added.getRewardName()).thenReturn("Delayed");
            user.addTimedReward(added, new HashMap<>(Map.of("reward", reward)), time);
        }

        private void join() { user.resumeTimedRewards(); }

        private void runTimers() {
            List<Runnable> due = new ArrayList<>(timers); timers.clear(); due.forEach(Runnable::run);
        }

        private void runWrites() {
            List<Runnable> due = new ArrayList<>(writes); writes.clear(); due.forEach(Runnable::run);
        }
    }

    @AfterEach void close() {
        for (Server server : servers) server.handler.getRewardEligibility().close();
        AdvancedCorePlugin.setInstance(null);
    }

    private static long past() { return System.currentTimeMillis() - 1000; }

    @Test void restartedServerGivesItsOwnRewardOnce() {
        new Server("survival").delay("a", past());

        Server restarted = new Server("survival");
        restarted.join();
        restarted.runTimers();
        restarted.join();
        restarted.runTimers();

        assertEquals(List.of("survival a"), given);
        assertEquals(List.of(), database);
    }

    @Test void otherServerNeverGivesIt() {
        Server lobby = new Server("lobby");
        new Server("survival").delay("a", past());

        lobby.join();
        assertEquals(List.of(), lobby.timers);
        lobby.delay("b", past());
        lobby.runTimers();

        assertEquals(List.of("lobby b"), given, "a timer for another reward must not take it either");
        Server restarted = new Server("survival");
        restarted.join();
        restarted.runTimers();
        assertEquals(List.of("lobby b", "survival a"), given);
        assertEquals(List.of(), database);
    }

    @Test void rewardWrittenBackByAnotherServerIsNotGivenAgain() {
        Server survival = new Server("survival");
        survival.delay("a", past());
        Server lobby = new Server("lobby");
        lobby.cache = new ArrayList<>(database);
        survival.runTimers();

        lobby.delay("b", System.currentTimeMillis() + HOUR);
        assertEquals(2, database.size(), "the lobby wrote its old copy back");
        survival.join();
        survival.delay("c", past());
        survival.runTimers();

        assertEquals(List.of("survival a", "survival c"), given);
        assertEquals(1, database.size(), "the old copy is removed, the lobby's reward stays");
    }

    @Test void rewardWrittenBackBeforeARestartIsNotGivenAgain() {
        Server survival = new Server("survival");
        survival.delay("a", past());
        ArrayList<String> old = new ArrayList<>(database);
        survival.runTimers();
        survival.runWrites();
        database = old;

        Server restarted = new Server("survival");
        restarted.join();
        restarted.runTimers();

        assertEquals(List.of("survival a"), given);
        assertEquals(List.of(), database);
    }

    @Test void manyLaterRewardsDoNotMakeItForgetOne() {
        Server survival = new Server("survival");
        survival.delay("a", past());
        ArrayList<String> old = new ArrayList<>(database);
        survival.runTimers();
        for (int i = 0; i < 10_001; i++) survival.handler.rememberGivenTimedReward(UUID.randomUUID().toString());
        database = old;

        survival.join();
        survival.runTimers();

        assertEquals(List.of("survival a"), given);
    }

    @Test void givenListDropsOldAndUnfinishedLines() throws Exception {
        String recent = UUID.randomUUID().toString();
        String old = UUID.randomUUID().toString();
        Path file = folders.resolve("survival").resolve("GivenTimedRewards.txt");
        Files.createDirectories(file.getParent());
        long now = System.currentTimeMillis();
        Files.writeString(file, (now - 31 * 24 * HOUR) + " " + old + "\n" + now + " " + recent + "\n" + now + " 12");
        Server survival = new Server("survival");

        assertTrue(survival.handler.wasTimedRewardGiven(recent));
        assertEquals(false, survival.handler.wasTimedRewardGiven(old));
        assertEquals(List.of(now + " " + recent), Files.readAllLines(file));
        survival.handler.rememberGivenTimedReward(old);
        survival.runWrites();
        assertTrue(new Server("survival").handler.wasTimedRewardGiven(old));
    }

    @Test void rewardIsStillGivenWhenTheListCannotBeWritten() throws Exception {
        Files.writeString(folders.resolve("survival"), "not a folder");
        Server survival = new Server("survival");
        survival.delay("a", past());

        survival.runTimers();
        survival.runWrites();

        assertEquals(List.of("survival a"), given);
        assertEquals(List.of(), database);
    }

    @Test void failedWriteIsRepeatedLater() throws Exception {
        Path folder = folders.resolve("survival");
        Files.writeString(folder, "not a folder");
        Server survival = new Server("survival");
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        survival.handler.rememberGivenTimedReward(first);
        survival.runWrites();
        Files.delete(folder);

        survival.handler.rememberGivenTimedReward(second);
        survival.runWrites();

        Server restarted = new Server("survival");
        assertTrue(restarted.handler.wasTimedRewardGiven(first));
        assertTrue(restarted.handler.wasTimedRewardGiven(second));
    }

    /** Rewards can finish on the server thread, which must not wait for the disk. */
    @Test void givenListIsWrittenInTheBackgroundOrAtShutdown() throws Exception {
        Server survival = new Server("survival");
        Path file = folders.resolve("survival").resolve("GivenTimedRewards.txt");
        survival.delay("a", past());
        survival.runTimers();
        assertEquals(false, Files.exists(file));
        assertEquals(1, survival.writes.size());

        survival.handler.shutdown(1, TimeUnit.SECONDS);
        assertEquals(1, Files.readAllLines(file).size());
        survival.runWrites();
        assertEquals(1, Files.readAllLines(file).size(), "written only once");
    }

    @Test void givenListIsWrittenBeforeADeferredShutdownCompletes() throws Exception {
        Server survival = new Server("survival");
        survival.delay("a", past());
        survival.runTimers();

        survival.handler.beginShutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertEquals(1, Files.readAllLines(folders.resolve("survival").resolve("GivenTimedRewards.txt")).size());
    }

    @Test void failedRewardIsStillOwnedAfterARestart() {
        Server survival = new Server("survival");
        survival.delay("a", past());
        failing = true;
        survival.runTimers();
        assertEquals(1, database.size());
        failing = false;

        database.replaceAll(entry -> entry.replaceAll("%ExecutionTime/%\\d+", "%ExecutionTime/%" + past()));
        Server restarted = new Server("survival");
        restarted.join();
        restarted.runTimers();

        assertEquals(List.of("survival a"), given);
    }

    @Test void rewardWithoutAServerNameKeepsWorkingAsBefore() {
        database.add("Delayed%asyncoccurrence%" + UUID.randomUUID() + "%extime%1%placeholders%reward%pair%old%ExecutionTime/%"
                + past());
        Server survival = new Server("survival");

        survival.join();
        assertEquals(List.of(), survival.timers, "nobody knows which server has to start it again");
        survival.delay("a", past());
        survival.runTimers();

        assertEquals(List.of("survival a", "survival old"), given.stream().sorted().toList());
        assertEquals(List.of(), database);
    }

    @Test void serverWithoutItsOwnNameDoesNotClaimRewards() {
        for (String unset : List.of("PleaseSet", "")) {
            Server server = new Server(unset);
            server.delay("a", past());
            assertTrue(database.get(0).matches(".*%extime%\\d+%placeholders%.*"), database.get(0));

            Server restarted = new Server(unset);
            restarted.join();
            assertEquals(List.of(), restarted.timers);
            database.clear();
        }
    }

    @Test void nameWithSpecialCharactersIsKept() {
        new Server("Süd %pair% 1").delay("a", past());

        Server restarted = new Server("süd %pair% 1");
        restarted.join();
        restarted.runTimers();

        assertEquals(List.of("süd %pair% 1 a"), given);
    }
}
