package com.bencodez.advancedcore.tests.api.rewards;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.bencodez.advancedcore.AdvancedCoreConfigOptions;
import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.rewards.QueuedGeneratedReward;
import com.bencodez.advancedcore.api.rewards.Reward;
import com.bencodez.advancedcore.api.rewards.RewardHandler;
import com.bencodez.advancedcore.api.rewards.RewardLoader;
import com.bencodez.advancedcore.api.rewards.RewardOptions;
import com.bencodez.advancedcore.api.rewards.RewardRegistry;

class RewardLoaderSecurityTest {

	@TempDir
	File tempDir;

	@AfterEach
	void tearDown() {
		AdvancedCorePlugin.setInstance(null);
	}

	@Test
	void loadRewardsSuppressesGeneratedSnapshotsWithoutDeletingThem() throws IOException {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		RewardHandler handler = mock(RewardHandler.class);
		RewardRegistry registry = mock(RewardRegistry.class);
		Logger logger = mock(Logger.class);
		ArrayList<Reward> rewards = new ArrayList<>();

		File directlyDefined = new File(tempDir, "Rewards/DirectlyDefined");
		assertTrue(directlyDefined.mkdirs());
		File generated = new File(directlyDefined, "Daily_Rewards.yml");
		YamlConfiguration data = new YamlConfiguration();
		data.set("DirectlyDefinedReward", true);
		data.set("Messages", List.of("generated reward"));
		data.save(generated);

		when(plugin.getDataFolder()).thenReturn(tempDir);
		when(plugin.getOptions()).thenReturn(options);
		when(plugin.getLogger()).thenReturn(logger);
		when(options.isLoadDefaultRewards()).thenReturn(false);
		when(handler.getRewardRegistry()).thenReturn(registry);
		when(handler.getRewards()).thenReturn(rewards);

		AdvancedCorePlugin.setInstance(plugin);
		RewardLoader loader = new RewardLoader(handler, plugin);
		loader.addRewardFolder(directlyDefined, false, false);
		loader.loadRewards();

		assertTrue(generated.exists());
		assertFalse(new File(directlyDefined, "Daily_Rewards.yml.disabled").exists());
		assertTrue(rewards.isEmpty());
	}

	@Test
	void standaloneDirectLookupOfGeneratedSnapshotIsBlocked() throws IOException {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		RewardHandler handler = mock(RewardHandler.class);
		Logger logger = mock(Logger.class);

		File directlyDefined = new File(tempDir, "Rewards/DirectlyDefined");
		assertTrue(directlyDefined.mkdirs());
		YamlConfiguration data = new YamlConfiguration();
		data.set("DirectlyDefinedReward", true);
		data.set("Messages", List.of("generated reward"));
		data.save(new File(directlyDefined, "QueuedReward.yml"));

		when(plugin.getDataFolder()).thenReturn(tempDir);
		when(plugin.getOptions()).thenReturn(options);
		when(plugin.getLogger()).thenReturn(logger);
		when(handler.getRewards()).thenReturn(new ArrayList<>());

		AdvancedCorePlugin.setInstance(plugin);
		RewardLoader loader = new RewardLoader(handler, plugin);
		Reward reward = loader.getRewardDirectlyDefined("QueuedReward");

		assertTrue(reward instanceof QueuedGeneratedReward);
		assertTrue(((QueuedGeneratedReward) reward).getAllowedUserUuids().isEmpty());
		verify(logger).warning("Blocked standalone lookup of generated queued reward QueuedReward");
	}

	@Test
	void rewritingItsOwnSnapshotIsNotReportedAsABlockedLookup() throws Exception {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		RewardHandler handler = mock(RewardHandler.class, org.mockito.Mockito.CALLS_REAL_METHODS);
		Logger logger = mock(Logger.class);

		when(plugin.getDataFolder()).thenReturn(tempDir);
		when(plugin.getOptions()).thenReturn(options);
		when(plugin.getLogger()).thenReturn(logger);
		when(plugin.getRewardHandler()).thenReturn(handler);
		org.mockito.Mockito.doReturn(new ArrayList<>()).when(handler).getRewards();

		AdvancedCorePlugin.setInstance(plugin);
		RewardLoader loader = new RewardLoader(handler, plugin);
		java.lang.reflect.Field loaderField = RewardHandler.class.getDeclaredField("rewardLoader");
		loaderField.setAccessible(true);
		loaderField.set(handler, loader);

		com.bencodez.advancedcore.api.misc.files.FilesManager filesManager =
				mock(com.bencodez.advancedcore.api.misc.files.FilesManager.class);
		org.mockito.Mockito.doAnswer(invocation -> {
			org.bukkit.configuration.file.FileConfiguration config = invocation.getArgument(1);
			config.save((File) invocation.getArgument(0));
			return null;
		}).when(filesManager).editFile(
				org.mockito.ArgumentMatchers.any(File.class),
				org.mockito.ArgumentMatchers.any(org.bukkit.configuration.file.FileConfiguration.class));

		try (org.mockito.MockedStatic<com.bencodez.advancedcore.api.misc.files.FilesManager> files =
				org.mockito.Mockito.mockStatic(com.bencodez.advancedcore.api.misc.files.FilesManager.class)) {
			files.when(com.bencodez.advancedcore.api.misc.files.FilesManager::getInstance).thenReturn(filesManager);
			for (String message : List.of("first", "second")) {
				YamlConfiguration data = new YamlConfiguration();
				data.set("Messages", List.of(message));
				Reward reward = new Reward("Effect", data);
				// Other suites replace the static plugin lookup, so set this reward's plugin directly.
				java.lang.reflect.Field pluginField = Reward.class.getDeclaredField("plugin");
				pluginField.setAccessible(true);
				pluginField.set(reward, plugin);
				reward.checkRewardFile();
			}
		}

		YamlConfiguration saved = YamlConfiguration
				.loadConfiguration(new File(loader.getDefaultFolder(), "DirectlyDefined/Effect.yml"));
		assertEquals(List.of("second"), saved.getStringList("Messages"));
		assertTrue(saved.getBoolean("DirectlyDefinedReward"));
		verify(logger, never()).warning(org.mockito.ArgumentMatchers.anyString());
	}

	@Test
	void queuedRewardIsRetainedWhenItsSnapshotCouldNotBeWritten() throws Exception {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		com.bencodez.advancedcore.api.user.AdvancedCoreUser user =
				mock(com.bencodez.advancedcore.api.user.AdvancedCoreUser.class);
		String uuid = UUID.randomUUID().toString();

		when(plugin.getDataFolder()).thenReturn(tempDir);
		when(plugin.getOptions()).thenReturn(options);
		when(plugin.getLogger()).thenReturn(mock(Logger.class));
		when(plugin.isEnabled()).thenReturn(true);
		when(user.getUUID()).thenReturn(uuid);
		AdvancedCorePlugin.setInstance(plugin);
		RewardHandler handler = new RewardHandler(plugin);
		when(plugin.getRewardHandler()).thenReturn(handler);

		// A directory in the snapshot's place makes every write to it fail.
		File snapshot = new File(handler.getDefaultFolder(), "DirectlyDefined/Effect.yml");
		assertTrue(snapshot.mkdirs());
		YamlConfiguration data = new YamlConfiguration();
		data.set("Messages", List.of("queued"));
		Reward reward = new Reward("Effect", data);
		java.lang.reflect.Field pluginField = Reward.class.getDeclaredField("plugin");
		pluginField.setAccessible(true);
		pluginField.set(reward, plugin);

		com.bencodez.advancedcore.api.misc.files.FilesManager filesManager =
				mock(com.bencodez.advancedcore.api.misc.files.FilesManager.class);
		org.mockito.Mockito.doAnswer(invocation -> {
			try {
				((YamlConfiguration) invocation.getArgument(1)).save((File) invocation.getArgument(0));
			} catch (IOException logged) {
				// FilesManager logs a failed save and returns normally.
			}
			return null;
		}).when(filesManager).editFile(
				org.mockito.ArgumentMatchers.any(File.class),
				org.mockito.ArgumentMatchers.any(org.bukkit.configuration.file.FileConfiguration.class));

		String reference = "\\AdvancedCoreQueue/1/snapshot/" + java.util.Base64.getUrlEncoder().withoutPadding()
				.encodeToString("Effect".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		try (org.mockito.MockedStatic<com.bencodez.advancedcore.api.misc.files.FilesManager> files =
				org.mockito.Mockito.mockStatic(com.bencodez.advancedcore.api.misc.files.FilesManager.class)) {
			files.when(com.bencodez.advancedcore.api.misc.files.FilesManager::getInstance).thenReturn(filesManager);

			reward.checkRewardFile();
			// A normal reference would resolve to a new empty reward and complete as if it had been given.
			assertTrue(reward.isGeneratedSnapshotCreated());
			// The snapshot reference fails instead, so the queue keeps the entry for a later replay.
			assertTrue(handler.getRewardExecutor().givePersistedQueueRewardAsync(user, reference, new RewardOptions())
					.toCompletableFuture().isCompletedExceptionally());

			assertTrue(snapshot.delete());
			reward.checkRewardFile();
			assertEquals(List.of("queued"), handler.getQueuedGeneratedReward("Effect", uuid).getConfig()
					.getConfigData().getStringList("Messages"));
		}
	}

	@Test
	void queueOnlyResolverBindsGeneratedSnapshotToRequestedUser() throws IOException {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		RewardHandler handler = mock(RewardHandler.class);
		Logger logger = mock(Logger.class);
		UUID queuedUuid = UUID.randomUUID();

		File directlyDefined = new File(tempDir, "Rewards/DirectlyDefined");
		assertTrue(directlyDefined.mkdirs());
		YamlConfiguration data = new YamlConfiguration();
		data.set("DirectlyDefinedReward", true);
		data.set("Messages", List.of("queued reward"));
		data.save(new File(directlyDefined, "QueuedReward.yml"));

		when(plugin.getDataFolder()).thenReturn(tempDir);
		when(plugin.getOptions()).thenReturn(options);
		when(plugin.getLogger()).thenReturn(logger);
		when(handler.getRewards()).thenReturn(new ArrayList<>());

		AdvancedCorePlugin.setInstance(plugin);
		RewardLoader loader = new RewardLoader(handler, plugin);
		Reward reward = loader.getQueuedGeneratedReward("QueuedReward", queuedUuid.toString());

		assertTrue(reward instanceof QueuedGeneratedReward);
		assertTrue(reward.isGeneratedSnapshotCreated());
		assertEquals(java.util.Set.of(queuedUuid.toString()),
				((QueuedGeneratedReward) reward).getAllowedUserUuids());
	}

	@Test
	@SuppressWarnings("unchecked")
	void generatedDotNameDoesNotSuppressManualUnderscoreName() throws Exception {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		RewardHandler handler = mock(RewardHandler.class);

		File directlyDefined = new File(tempDir, "Rewards/DirectlyDefined");
		assertTrue(directlyDefined.mkdirs());
		YamlConfiguration generatedData = new YamlConfiguration();
		generatedData.set("DirectlyDefinedReward", true);
		generatedData.set("Messages", List.of("generated"));
		generatedData.save(new File(directlyDefined, "Foo.Bar.yml"));
		YamlConfiguration manualData = new YamlConfiguration();
		manualData.set("Messages", List.of("manual"));
		manualData.save(new File(directlyDefined, "Foo_Bar.yml"));

		when(plugin.getDataFolder()).thenReturn(tempDir);

		RewardLoader loader = new RewardLoader(handler, plugin);
		loader.addRewardFolder(directlyDefined, false, false);

		java.lang.reflect.Method suppress = RewardLoader.class
				.getDeclaredMethod("suppressGeneratedDirectlyDefinedFiles");
		suppress.setAccessible(true);
		suppress.invoke(loader);

		java.lang.reflect.Field suppressedField = RewardLoader.class
				.getDeclaredField("suppressedDirectlyDefinedRewards");
		suppressedField.setAccessible(true);
		Set<String> suppressed = (Set<String>) suppressedField.get(loader);

		assertTrue(suppressed.contains("foo.bar.yml"));
		assertFalse(suppressed.contains("foo_bar.yml"));
	}

	@Test
	void reusedGeneratedSnapshotDropsRemovedRewardKeys() throws IOException {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		AdvancedCorePlugin.setInstance(plugin);

		File directlyDefined = new File(tempDir, "Rewards/DirectlyDefined");
		assertTrue(directlyDefined.mkdirs());
		File snapshot = new File(directlyDefined, "Daily_AdvancedRewards_foo.yml");
		YamlConfiguration oldData = new YamlConfiguration();
		oldData.set("Commands", List.of("old command"));
		oldData.set("Messages", List.of("old message"));
		oldData.save(snapshot);

		Reward reward = new Reward(directlyDefined, "Daily_AdvancedRewards_foo");
		YamlConfiguration replacement = new YamlConfiguration();
		replacement.set("Messages", List.of("new message"));

		com.bencodez.advancedcore.api.misc.files.FilesManager filesManager =
				mock(com.bencodez.advancedcore.api.misc.files.FilesManager.class);
		org.mockito.Mockito.doAnswer(invocation -> {
			File file = invocation.getArgument(0);
			org.bukkit.configuration.file.FileConfiguration config = invocation.getArgument(1);
			config.save(file);
			return null;
		}).when(filesManager).editFile(
				org.mockito.ArgumentMatchers.any(File.class),
				org.mockito.ArgumentMatchers.any(org.bukkit.configuration.file.FileConfiguration.class));

		try (org.mockito.MockedStatic<com.bencodez.advancedcore.api.misc.files.FilesManager> files =
				org.mockito.Mockito.mockStatic(com.bencodez.advancedcore.api.misc.files.FilesManager.class)) {
			files.when(com.bencodez.advancedcore.api.misc.files.FilesManager::getInstance).thenReturn(filesManager);
			reward.getConfig().setData(replacement);
		}

		YamlConfiguration saved = YamlConfiguration.loadConfiguration(snapshot);
		assertFalse(saved.contains("Commands"));
		assertFalse(saved.isConfigurationSection("Commands"));
		assertEquals(List.of("new message"), saved.getStringList("Messages"));
	}

	@Test
	void loadRewardsDoesNotSuppressNormalDirectFolderFileWithoutGeneratedMarker() throws IOException {
		AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
		AdvancedCoreConfigOptions options = mock(AdvancedCoreConfigOptions.class);
		RewardHandler handler = mock(RewardHandler.class);
		RewardRegistry registry = mock(RewardRegistry.class);
		Logger logger = mock(Logger.class);
		ArrayList<Reward> rewards = new ArrayList<>();

		File directlyDefined = new File(tempDir, "Rewards/DirectlyDefined");
		assertTrue(directlyDefined.mkdirs());
		File manual = new File(directlyDefined, "ExampleBasic.yml");
		YamlConfiguration manualData = new YamlConfiguration();
		manualData.set("Messages", List.of("manual reward"));
		manualData.save(manual);

		when(plugin.getDataFolder()).thenReturn(tempDir);
		when(plugin.getOptions()).thenReturn(options);
		when(plugin.getLogger()).thenReturn(logger);
		when(options.isLoadDefaultRewards()).thenReturn(false);
		when(handler.getRewardRegistry()).thenReturn(registry);
		when(handler.getRewards()).thenReturn(rewards);
		when(handler.rewardExist("ExampleBasic")).thenReturn(false);

		AdvancedCorePlugin.setInstance(plugin);
		RewardLoader loader = new RewardLoader(handler, plugin);
		loader.addRewardFolder(directlyDefined, false, false);
		loader.loadRewards();

		assertTrue(manual.exists());
		assertEquals(1, rewards.size());
	}
}
