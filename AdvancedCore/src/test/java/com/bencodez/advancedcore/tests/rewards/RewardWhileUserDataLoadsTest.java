package com.bencodez.advancedcore.tests.rewards;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.rewards.Reward;
import com.bencodez.advancedcore.api.rewards.RewardHandler;
import com.bencodez.advancedcore.api.rewards.RewardOptions;
import com.bencodez.advancedcore.api.rewards.RewardPlaceholderHandle;
import com.bencodez.advancedcore.api.rewards.injected.RewardInjectString;
import com.bencodez.advancedcore.api.user.AdvancedCoreUser;
import com.bencodez.advancedcore.api.user.UserDataLoadingException;
import com.bencodez.advancedcore.api.user.UserManager;
import com.bencodez.advancedcore.api.user.usercache.UserDataManager;
import com.bencodez.advancedcore.thread.FileThread;

/** A reward must wait for the player's data instead of being dropped. */
class RewardWhileUserDataLoadsTest {

	private final AtomicInteger unavailableReads = new AtomicInteger();
	private final AtomicInteger loads = new AtomicInteger();
	private final List<Runnable> storageWork = new ArrayList<>();
	private final List<String> given = new ArrayList<>();
	private ScheduledExecutorService storage;
	private long timeoutMillis = 30_000;

	@TempDir
	File tempDir;

	private AdvancedCorePlugin plugin;
	private RewardHandler handler;
	private Reward reward;
	private ConfigurationSection data;
	private AdvancedCoreUser user;
	private AtomicBoolean enabled;
	private com.bencodez.simpleapi.scheduler.BukkitScheduler scheduler;

	@BeforeEach
	void setUp() {
		plugin = mock(AdvancedCorePlugin.class);
		enabled = new AtomicBoolean(true);
		when(plugin.isEnabled()).thenAnswer(ignored -> enabled.get());
		when(plugin.getDataFolder()).thenReturn(tempDir);
		when(plugin.getLogger()).thenReturn(mock(Logger.class));
		scheduler = mock(com.bencodez.simpleapi.scheduler.BukkitScheduler.class);
		doAnswer(invocation -> {
			invocation.getArgument(1, Runnable.class).run();
			return null;
		}).when(scheduler).executeOrScheduleSync(eq(plugin), any(Runnable.class));
		doAnswer(invocation -> {
			invocation.getArgument(1, Runnable.class).run();
			return null;
		}).when(scheduler).executeOrScheduleSync(eq(plugin), any(Runnable.class), any(Player.class));
		doAnswer(invocation -> {
			invocation.getArgument(1, Runnable.class).run();
			return null;
		}).when(scheduler).runTaskAsynchronously(eq(plugin), any(Runnable.class));
		when(plugin.getBukkitScheduler()).thenReturn(scheduler);
		AdvancedCorePlugin.setInstance(plugin);
		try {
			java.lang.reflect.Field pluginField = FileThread.class.getDeclaredField("plugin");
			pluginField.setAccessible(true);
			pluginField.set(FileThread.getInstance(), plugin);
		} catch (ReflectiveOperationException failure) {
			throw new AssertionError(failure);
		}
		handler = new RewardHandler(plugin);
		when(plugin.getRewardHandler()).thenReturn(handler);

		YamlConfiguration configuration = new YamlConfiguration();
		data = configuration.createSection("Reward");
		reward = new Reward("AsyncReward", data) {
			@Override
			protected long getServerThreadDispatchTimeoutMillis() {
				return timeoutMillis;
			}
		};
		try {
			java.lang.reflect.Field pluginField = Reward.class.getDeclaredField("plugin");
			pluginField.setAccessible(true);
			pluginField.set(reward, plugin);
		} catch (ReflectiveOperationException failure) {
			throw new AssertionError(failure);
		}
		user = mock(AdvancedCoreUser.class);
		when(user.getPlayer()).thenReturn(mock(Player.class));
		when(user.getPlayerName()).thenReturn("Player");
		when(user.getUUID()).thenReturn("11111111-2222-4333-8444-555555555555");
		UserManager users = mock(UserManager.class);
		UserDataManager dataManager = mock(UserDataManager.class);
		storage = mock(ScheduledExecutorService.class);
		when(plugin.getUserManager()).thenReturn(users);
		when(users.getDataManager()).thenReturn(dataManager);
		when(dataManager.getTimer()).thenReturn(storage);
		doAnswer(call -> {
			storageWork.add(call.getArgument(0));
			return null;
		}).when(storage).execute(any(Runnable.class));
		doAnswer(call -> {
			loads.incrementAndGet();
			unavailableReads.decrementAndGet();
			return null;
		}).when(user).cache();
		handler.getPlaceholders().clear();
		handler.getPlaceholders().add(new RewardPlaceholderHandle("Total") {
			@Override
			public String getValue(Reward target, AdvancedCoreUser voter) {
				if (unavailableReads.get() > 0) throw new UserDataLoadingException();
				return "7";
			}
		});
		handler.getInjectedRewards().clear();
		handler.getInjectedRewards().add(new RewardInjectString("Message") {
			@Override
			public String onRewardRequest(Reward target, AdvancedCoreUser voter, String value,
					HashMap<String, String> placeholders) {
				given.add(value + placeholders.get("Total"));
				return null;
			}
		});
		data.set("Message", "total ");
	}

	@AfterEach
	void tearDown() {
		handler.getDelayedTimer().shutdownNow();
		AdvancedCorePlugin.setInstance(null);
	}

	@Test
	void theRewardIsGivenOnceAfterTheDataLoads() {
		unavailableReads.set(1);
		CompletableFuture<Void> result = give();
		assertFalse(result.isDone());
		assertEquals(List.of(), given);

		storageWork.remove(0).run();

		result.join();
		assertEquals(List.of("total 7"), given);
	}

	@Test
	void theRewardWaitsAgainWhenTheDataIsUnloadedAgain() {
		unavailableReads.set(2);
		CompletableFuture<Void> result = give();
		storageWork.remove(0).run();
		assertEquals(List.of(), given);
		storageWork.remove(0).run();
		result.join();
		assertEquals(List.of("total 7"), given);
	}

	@Test
	void theSynchronousPathWaitsToo() {
		unavailableReads.set(1);
		reward.giveRewardUser(user, new HashMap<>(), new RewardOptions().setCheckTimed(false));
		assertEquals(List.of(), given);
		storageWork.remove(0).run();
		assertEquals(List.of("total 7"), given);
	}

	@Test
	void dataThatNeverLoadsFailsAfterALimitedNumberOfTries() {
		unavailableReads.set(Integer.MAX_VALUE);
		CompletableFuture<Void> result = give();
		while (!storageWork.isEmpty()) storageWork.remove(0).run();
		assertThrows(CompletionException.class, result::join);
		assertEquals(5, loads.get());
		assertEquals(List.of(), given);
	}

	@Test
	void aLoadDiscardedAtShutdownEndsTheWait() {
		unavailableReads.set(1);
		timeoutMillis = 50;
		CompletableFuture<Void> result = give();
		assertThrows(ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS));

		storageWork.remove(0).run();
		assertEquals(List.of(), given);
	}

	@Test
	void loadedDataIsNotLoadedAgain() {
		give().join();
		assertEquals(0, loads.get());
		assertEquals(List.of("total 7"), given);
	}

	private CompletableFuture<Void> give() {
		return reward.giveRewardUserAsync(user, new HashMap<>(), new RewardOptions().setCheckTimed(false))
				.toCompletableFuture();
	}
}
