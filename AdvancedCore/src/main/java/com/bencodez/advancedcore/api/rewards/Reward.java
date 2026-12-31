package com.bencodez.advancedcore.api.rewards;

import java.io.File;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Map.Entry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.Consumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.logging.Level;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.item.ItemBuilder;
import com.bencodez.advancedcore.api.rewards.injected.RewardInject;
import com.bencodez.advancedcore.api.rewards.injectedrequirement.RequirementInject;
import com.bencodez.advancedcore.api.user.AdvancedCoreUser;
import com.bencodez.advancedcore.api.user.UserDataLoadingException;
import com.bencodez.advancedcore.listeners.PlayerRewardEvent;
import com.bencodez.simpleapi.file.annotation.AnnotationHandler;

import lombok.Getter;
import lombok.Setter;

/**
 * The Class Reward.
 */
public class Reward {
	/** A points change can unload the data again while a reward waits, so allow more than one load. */
	private static final int USER_DATA_LOAD_ATTEMPTS = 5;

	private static final ThreadLocal<ReplayState> ACTIVE_REPLAY_STATE = new ThreadLocal<>();
	private static final ThreadLocal<String> ACTIVE_REPLAY_KEY = new ThreadLocal<>();
	private static final ThreadLocal<String> ACTIVE_REPLAY_OCCURRENCE_ID = new ThreadLocal<>();
	private static final String REPLAY_SELECTION_PREFIX = "__advancedcore_replay_selection_";
	private static final String REPLAY_COMMAND_PREFIX = "__advancedcore_replay_commands_";
	private static final String REPLAY_NESTED_LIST_PREFIX = "__advancedcore_replay_nested_list_";
	private static final String REPLAY_SINGLE_CHILD_PREFIX = "__advancedcore_replay_single_child_";
	private static final String REPLAY_LEGACY_ACTION_PREFIX = "__advancedcore_replay_legacy_actions_";
	private static final String REPLAY_CHANCE_PREFIX = "__advancedcore_replay_chance_";

	@Getter
	@Setter
	private RewardFileData config;

	@Getter
	@Setter
	private boolean delayEnabled;

	@Getter
	@Setter
	private int delayHours;

	@Getter
	@Setter
	private int delayMinutes;

	@Getter
	@Setter
	private int delaySeconds;

	@Getter
	@Setter
	private int delayMilliSeconds;

	@Getter
	@Setter
	private File file;

	@Getter
	@Setter
	private boolean forceOffline;

	@Getter
	@Setter
	private String name;

	@Getter
	private boolean needsRewardFile = true;

	@Getter
	private boolean generatedSnapshotCreated = false;

	/** The plugin. */
	AdvancedCorePlugin plugin = AdvancedCorePlugin.getInstance();

	@Getter
	@Setter
	private boolean timedEnabled;

	@Getter
	@Setter
	private int timedHour;

	@Getter
	@Setter
	private int timedMinute;

	/**
	 * Instantiates a new reward.
	 *
	 * @param file   the file
	 * @param reward the reward
	 */
	public Reward(File file, String reward) {
		load(file, reward);
	}

	/**
	 * Instantiates a new reward.
	 *
	 * @param reward the reward
	 */
	public Reward(String reward) {
		load(plugin.getRewardHandler().getDefaultFolder(), reward);
	}

	public Reward(String name, ConfigurationSection section) {
		load(name, section);
	}

	/** Caller must hold the player owner when evaluating live requirements. */
	public boolean canGiveReward(AdvancedCoreUser user, RewardOptions options) {
		for (RequirementInject inject : plugin.getRewardHandler().getInjectedRequirements()) {
			try {
				plugin.extraDebug(getRewardName() + ": Checking " + inject.getPath() + ":" + inject.getPriority());
				if (!inject.onRequirementRequest(this, user, getConfig().getConfigData(), options)) {
					return false;
				}
			} catch (Exception e) {
				plugin.debug("Failed to check requirement");
				e.printStackTrace();
				return false;
			}
		}
		return true;
	}

	/** Evaluates ordered requirements without blocking the caller or moving scripts onto the player owner. */
	public CompletionStage<Boolean> canGiveRewardAsync(AdvancedCoreUser user, RewardOptions options) {
		RewardOptions stableOptions = options == null ? new RewardOptions() : options.copyForDispatch();
		CompletionStage<Boolean> result = CompletableFuture.completedFuture(true);
		for (RequirementInject inject : plugin.getRewardHandler().getInjectedRequirements()) {
			result = result.thenCompose(allowed -> allowed
					? requestRequirementAsync(inject, user, stableOptions).exceptionally(failure -> {
						plugin.debug("Failed to check requirement " + inject.getPath());
						plugin.debug(failure);
						return false;
					}) : CompletableFuture.completedFuture(false));
		}
		return result;
	}

	private CompletionStage<Boolean> requestRequirementAsync(RequirementInject inject, AdvancedCoreUser user,
			RewardOptions options) {
		return continueOffServerThread(() -> {
			if (!plugin.isEnabled()) return CompletableFuture.failedFuture(
					new IllegalStateException("Plugin disabled before reward requirement evaluation"));
			inject.prepareAsyncRequest(this, getConfig().getConfigData(), options);
			Supplier<CompletionStage<Boolean>> check = () ->
					inject.onRequirementRequestAsync(this, user, getConfig().getConfigData(), options);
			return inject.requiresPlayerThread() ? requestOnServerThread(user, check) : check.get();
		});
	}

	public boolean checkDelayed(AdvancedCoreUser user, HashMap<String, String> placeholders) {
		if (!isDelayEnabled()) {
			return false;
		}

		LocalDateTime time = LocalDateTime.now();
		time = time.plus(getDelayHours(), ChronoUnit.HOURS);
		time = time.plus(getDelayMinutes(), ChronoUnit.MINUTES);
		time = time.plus(getDelaySeconds(), ChronoUnit.SECONDS);
		time = time.plus(getDelayMilliSeconds(), ChronoUnit.MILLIS);
		checkRewardFile();
		user.addTimedReward(this, placeholders, time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());

		plugin.debug("Giving reward " + name + " in " + getDelayHours() + " hours, " + getDelayMinutes() + " minutes, "
				+ getDelaySeconds() + " seconds (" + time.toString() + ")");
		return true;
	}

	public void checkRewardFile() {
		if (!getConfig().hasRewardFile() && needsRewardFile) {
			setRewardFile();
		}
	}

	public boolean checkTimed(AdvancedCoreUser user, HashMap<String, String> placeholders) {
		if (!isTimedEnabled()) {
			return false;
		}

		LocalDateTime time = LocalDateTime.now();
		time = time.withHour(getTimedHour());
		time = time.withMinute(getTimedMinute());

		if (LocalDateTime.now().isAfter(time)) {
			time = time.plusDays(1);
		}
		checkRewardFile();
		user.addTimedReward(this, placeholders, time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());

		plugin.debug("Giving reward " + name + " at " + time.toString());
		return true;
	}

	public ItemStack getItem() {
		return new ItemStack(Material.STONE);
	}

	public ItemStack getItemStack(AdvancedCoreUser user, String item) {
		return new ItemBuilder(getConfig().getItemSection(item)).setSkullOwner(user.getOfflinePlayer())
				.toItemStack(user.getPlayer());
	}

	/**
	 * Gets the reward name.
	 *
	 * @return the reward name
	 */
	public String getRewardName() {
		return name;
	}

	public void giveInjectedRewards(AdvancedCoreUser user, HashMap<String, String> placeholders) {
		if (RewardEligibility.isConfigured(plugin, getConfig().getConfigData())) {
			giveRewardUserAsync(user, placeholders, new RewardOptions().setCheckTimed(false)).exceptionally(failure -> {
				logRewardUserFailure(failure, null);
				return null;
			});
			return;
		}

		ArrayList<RewardInject> postReward = new ArrayList<>();

		for (final RewardInject inject : plugin.getRewardHandler().getInjectedRewards()) {
			boolean Addplaceholder = inject.isAddAsPlaceholder();
			try {
				Object obj = null;
				plugin.extraDebug(
						getRewardName() + ": Attempting to give " + inject.getPath() + ":" + inject.getPriority());
				if (!inject.isPostReward()) {
					if (inject.isSynchronize()) {
						synchronized (inject.getObject()) {
							obj = inject.onRewardRequest(this, user, getConfig().getConfigData(), placeholders);
						}
					} else {
						obj = inject.onRewardRequest(this, user, getConfig().getConfigData(), placeholders);
					}
					if (Addplaceholder && obj != null) {
						String placeholderName = inject.getPlaceholderName();
						String value = "";
						if (obj instanceof Boolean) {
							Boolean b = (Boolean) obj;
							value = b.toString();
						} else if (obj instanceof String) {
							String b = (String) obj;
							value = b;
						} else if (obj instanceof Double) {
							Double b = (Double) obj;
							value = b.toString();
						} else if (obj instanceof Integer) {
							Integer b = (Integer) obj;
							value = b.toString();
						}
						plugin.extraDebug("Adding placeholder " + placeholderName + ":" + value);
						placeholders.put(placeholderName, value);
					}
				} else {
					postReward.add(inject);

				}

			} catch (Exception e) {
				e.printStackTrace();
			}

		}

		for (RewardInject inject : postReward) {
			try {
				inject.onRewardRequest(this, user, getConfig().getConfigData(), placeholders);
			} catch (Exception e) {
				e.printStackTrace();
			}
		}
	}

	/**
	 * Gives injected rewards in registration order, waiting for each asynchronous
	 * injection before evaluating the next one. Synchronous injections retain
	 * their existing behavior, and post-reward injections run after all normal
	 * injections have completed.
	 *
	 * @param user         receiving user
	 * @param placeholders current placeholders
	 * @return completion stage that completes after all injections have run
	 */
	public CompletionStage<Void> giveInjectedRewardsAsync(AdvancedCoreUser user,
			HashMap<String, String> placeholders) {
		if (RewardEligibility.isConfigured(plugin, getConfig().getConfigData())) {
			return giveRewardUserAsync(user, placeholders, new RewardOptions().setCheckTimed(false));
		}
		ReplayState replayState = new ReplayState(null);
		return replayState.reportCommandFailure(giveInjectedRewardsAsync(user, placeholders, 0, replayState, getRewardName(),
				UUID.randomUUID().toString()), placeholders);
	}

	// Compatibility bridge for internal callers/tests that only carry replay path
	// metadata. Persisted queue dispatch supplies the explicit occurrence id below.
	private CompletionStage<Void> giveInjectedRewardsAsync(AdvancedCoreUser user,
			HashMap<String, String> placeholders, int completedStages, ReplayState replayState, String replayKey) {
		return giveInjectedRewardsAsync(user, placeholders, completedStages, replayState, replayKey,
				UUID.randomUUID().toString());
	}

	/**
	 * Resumes a persisted asynchronous reward after the supplied number of
	 * injection stages have completed. Queue recovery uses this checkpoint to
	 * avoid replaying already-applied non-idempotent injections.
	 */
	private CompletionStage<Void> giveInjectedRewardsAsync(AdvancedCoreUser user,
			HashMap<String, String> placeholders, int completedStages, ReplayState replayState, String replayKey,
			String occurrenceId) {
		return giveInjectedRewardsAsync(user, placeholders, completedStages, replayState, replayKey, occurrenceId, null);
	}

	private CompletionStage<Void> giveInjectedRewardsAsync(AdvancedCoreUser user,
			HashMap<String, String> placeholders, int completedStages, ReplayState replayState, String replayKey,
			String occurrenceId, RewardOptions eligibilityOptions) {
		List<RewardInject> orderedRewards = orderedInjectedRewards();
		int resumeAfter = replayState.getCompleted(replayKey, completedStages);
		if (resumeAfter < 0 || resumeAfter > orderedRewards.size()) {
			return CompletableFuture.failedFuture(
					new IllegalStateException("Reward replay progress exceeds the injection registry"));
		}
		String registryFingerprint = injectionRegistryFingerprint(orderedRewards);
		if (!replayState.matchesRegistryFingerprint(registryFingerprint)) {
			return CompletableFuture.failedFuture(new IncompatibleReplayCheckpointException(replayKey));
		}
		AtomicInteger completed = new AtomicInteger(resumeAfter);
		CompletionStage<Void> sequence = CompletableFuture.completedFuture(null);
		for (int index = 0; index < orderedRewards.size(); index++) {
			final RewardInject inject = orderedRewards.get(index);
			final String injectionKey = replayKey + "/" + index;
			if (index < resumeAfter) {
				sequence = sequence.thenCompose(ignored -> notifyReplayCheckpointPersisted(inject, user, occurrenceId,
						injectionKey));
				continue;
			}
			sequence = sequence.thenCompose(ignored -> {
				// A nested injector can checkpoint a child before this parent injector
				// completes. Bind the parent's registry first so that child checkpoint
				// cannot later be resumed against a shifted parent ordinal.
				replayState.setRegistryFingerprint(replayKey, registryFingerprint);
				replayState.commandOrigins.put(injectionKey, new CommandOrigin(getRewardName(), inject.getPath(), null));
				return continueAfterThrownCommand(replayState,
						invokeInjectionAsync(inject, user, placeholders, replayState, injectionKey, occurrenceId, eligibilityOptions))
						.whenComplete((value, failure) -> replayState.commandOrigins.remove(injectionKey));
			})
					.thenCompose(result -> {
						if (inject.isAddAsPlaceholder() && result != null) addPlaceholder(inject, result, placeholders);
						int checkpoint = completed.incrementAndGet();
						replayState.setCompleted(replayKey, checkpoint);
						replayState.setRegistryFingerprint(replayKey, registryFingerprint);
						return replayState.persistCheckpointAsync(plugin, placeholders)
								.thenCompose(ignored -> notifyReplayCheckpointPersisted(inject, user, occurrenceId,
										injectionKey))
								.thenApply(ignored -> result);
					}).thenCompose(ignored -> resumeOnServerThread(user));
		}
		return sequence.handle((ignored, failure) -> {
			if (failure == null) return null;
			RewardReplayFailure nestedFailure = findReplayFailure(failure);
			if (nestedFailure != null) throw nestedFailure;
			replayState.setCompleted(replayKey, completed.get());
			throw new RewardReplayFailure(replayState, placeholders, failure);
		});
	}

	private CompletionStage<Void> notifyReplayCheckpointPersisted(RewardInject inject, AdvancedCoreUser user,
			String occurrenceId,
			String injectionKey) {
		try {
			CompletionStage<Void> notification = inject.onReplayCheckpointPersisted(this, user, occurrenceId,
					injectionKey);
			return notification == null ? CompletableFuture.failedFuture(new IllegalStateException(
					"Reward injection returned a null replay-checkpoint result: " + inject.getPath())) : notification;
		} catch (Throwable failure) {
			return CompletableFuture.failedFuture(failure);
		}
	}

	private List<RewardInject> orderedInjectedRewards() {
		List<RewardInject> postRewards = new ArrayList<>();
		List<RewardInject> orderedRewards = new ArrayList<>();
		for (RewardInject inject : plugin.getRewardHandler().getInjectedRewards()) {
			if (inject.isPostReward()) postRewards.add(inject);
			else orderedRewards.add(inject);
		}
		orderedRewards.addAll(postRewards);
		return orderedRewards;
	}

	/**
	 * A persisted checkpoint is valid only for this exact ordered injector
	 * registry. Paths, implementation classes, priorities, and post-reward
	 * placement are all included because each affects which side effect an
	 * ordinal identifies.
	 */
	private static String injectionRegistryFingerprint(List<RewardInject> orderedRewards) {
		StringBuilder registry = new StringBuilder();
		for (RewardInject inject : orderedRewards) {
			String path = inject.getPath() == null ? "" : inject.getPath();
			registry.append(inject.getClass().getName()).append('\t').append(Base64.getUrlEncoder().withoutPadding()
					.encodeToString(path.getBytes(StandardCharsets.UTF_8))).append('\t')
					.append(inject.getPriority()).append('\t').append(inject.isPostReward()).append('\n');
		}
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(registry.toString().getBytes(StandardCharsets.UTF_8));
			StringBuilder hex = new StringBuilder(digest.length * 2);
			for (byte value : digest) hex.append(String.format("%02x", value & 0xff));
			return hex.toString();
		} catch (NoSuchAlgorithmException failure) {
			throw new IllegalStateException("SHA-256 is unavailable for reward replay checkpoints", failure);
		}
	}

	// Kept as a narrow compatibility bridge for internal callers/tests that only
	// have a single reward checkpoint.
	private CompletionStage<Void> giveInjectedRewardsAsync(AdvancedCoreUser user,
			HashMap<String, String> placeholders, int completedStages) {
		ReplayState replayState = new ReplayState(null);
		return replayState.reportCommandFailure(giveInjectedRewardsAsync(user, placeholders, completedStages, replayState, getRewardName(),
				UUID.randomUUID().toString()), placeholders);
	}

	/** Details the last durably safe replay checkpoint when an async chain fails. */
	public static final class RewardReplayFailure extends RuntimeException {
		private static final long serialVersionUID = 1L;
		private final ReplayState replayState;
		@Getter private final int completedInjectionCount;
		@Getter private final HashMap<String, String> replayPlaceholders;

		private RewardReplayFailure(ReplayState replayState, HashMap<String, String> replayPlaceholders, Throwable cause) {
			super("Asynchronous reward replay failed", cause);
			this.replayState = replayState;
			this.completedInjectionCount = replayState.highestCompletedCount();
			HashMap<String, String> placeholders = new HashMap<>(replayPlaceholders);
			replayState.mergeReplayMetadataInto(placeholders);
			this.replayPlaceholders = placeholders;
		}

		public Map<String, Integer> getReplayProgress() { return replayState.copyProgress(); }
		public Map<String, String> getReplayRegistryFingerprints() { return replayState.copyRegistryFingerprints(); }
	}

	/** Prevents an ordinal checkpoint from targeting a changed injector registry. */
	private static final class IncompatibleReplayCheckpointException extends IllegalStateException {
		private static final long serialVersionUID = 1L;
		private IncompatibleReplayCheckpointException(String replayKey) {
			super("Cannot safely resume asynchronous reward replay '" + replayKey
					+ "' because its injector registry changed or its legacy checkpoint has no registry fingerprint");
		}
	}

	/** Internal completion signal for a persisted offline occurrence that was re-queued. */
	private static final class OfflineReplayDeferredException extends IllegalStateException {
		private static final long serialVersionUID = 1L;
		private OfflineReplayDeferredException() {
			super("Persisted offline reward remains deferred");
		}
	}

	/** Whether a completion failure means the offline occurrence was durably re-queued. */
	public static boolean isOfflineReplayDeferred(Throwable failure) {
		for (Throwable current = failure; current != null; current = current.getCause()) {
			if (current instanceof OfflineReplayDeferredException) return true;
		}
		return false;
	}

	private static RewardReplayFailure findReplayFailure(Throwable failure) {
		for (Throwable current = failure; current != null; current = current.getCause()) {
			if (current instanceof RewardReplayFailure) return (RewardReplayFailure) current;
		}
		return null;
	}

	/** Captures the active nested replay state for deferred child dispatch. */
	public static ReplayState currentReplayState() { return ACTIVE_REPLAY_STATE.get(); }

	/** Captures the active parent execution path before deferred work runs. */
	public static String currentReplayKey() { return ACTIVE_REPLAY_KEY.get(); }

	/** Returns the unique logical reward occurrence currently invoking an injector. */
	public static String currentReplayOccurrenceId() { return ACTIVE_REPLAY_OCCURRENCE_ID.get(); }

	/**
	 * Returns a stable side-effect identity scoped to the current replay path.
	 * Repeated nested occurrences share a top-level occurrence id but have
	 * distinct replay keys, so both parts are required for deduplication.
	 */
	public static String currentReplaySideEffectOccurrenceId() {
		return replaySideEffectOccurrenceId(currentReplayOccurrenceId(), currentReplayKey());
	}

	/** Builds the stable side-effect identity for an explicitly captured replay path. */
	public static String replaySideEffectOccurrenceId(String occurrenceId, String replayKey) {
		if (occurrenceId == null || occurrenceId.isEmpty() || replayKey == null || replayKey.isEmpty()) {
			return occurrenceId;
		}
		return occurrenceId + ":" + digest(replayKey);
	}

	/** Whether this dispatch is the outermost one, so replayStateFor will create its state. */
	static boolean startsReplay(RewardOptions options) {
		return options.getAsyncReplayState() == null && ACTIVE_REPLAY_STATE.get() == null;
	}

	/** Obtains one shared replay state for a group of nested dispatches. */
	public static ReplayState replayStateFor(RewardOptions options) {
		ReplayState replayState = options.getAsyncReplayState();
		if (replayState == null) {
			replayState = ACTIVE_REPLAY_STATE.get();
			if (replayState == null) {
				// A caller may reuse its RewardOptions for independent recipients. Keep
				// fresh top-level execution state local to this dispatch so completed
				// stages cannot leak into the next send.
				replayState = new ReplayState(options.getAsyncReplayProgress(),
						options.getAsyncReplayRegistryFingerprints(), options.isLegacyAsyncReplayCheckpoint());
			} else {
				// Deferred/nested options must retain their explicitly inherited parent
				// state after the current thread-local scope ends.
				options.setAsyncReplayState(replayState);
			}
		}
		if (options.getAsyncReplayCheckpointConsumer() != null) {
			replayState.setCheckpointConsumer(options.getAsyncReplayCheckpointConsumer());
		}
		replayState.captureLivePlayerState(options);
		return replayState;
	}

	/** Returns whether these options participate in durable queued replay. */
	public static boolean isDurableReplay(RewardOptions options) {
		if (options == null) return false;
		if (options.getAsyncReplayCheckpointConsumer() != null) return true;
		ReplayState replayState = options.getAsyncReplayState();
		return replayState != null && replayState.hasCheckpointConsumer();
	}

	/**
	 * Copies the durable portion of an in-flight replay into options before the
	 * reward is deferred.  Pause/vanish handling happens before the async
	 * injector creates its next checkpoint, so the queue must carry the state
	 * already accumulated by a nested replay rather than starting a new
	 * occurrence with placeholders only.
	 */
	public static void preserveReplayState(RewardOptions options) {
		if (options == null || options.getAsyncReplayState() == null) return;
		options.getAsyncReplayState().copyTo(options);
	}

	/**
	 * Records a nondeterministic nested-reward decision in the placeholder
	 * snapshot carried by {@link RewardReplayFailure}. A retry consequently
	 * executes the same selected branch instead of rolling a new outcome after a
	 * child has already performed a side effect.
	 */
	public static String replaySelection(HashMap<String, String> placeholders, Supplier<String> selector) {
		return replaySelection(placeholders, null, selector);
	}

	/** Records an independent nondeterministic decision within the active injection. */
	public static String replaySelection(HashMap<String, String> placeholders, String lane, Supplier<String> selector) {
		String activeKey = ACTIVE_REPLAY_KEY.get();
		String scopedKey = activeKey == null ? "root" : activeKey;
		if (lane != null && !lane.isEmpty()) scopedKey += "\u0000" + lane;
		String storageKey = REPLAY_SELECTION_PREFIX + Base64.getUrlEncoder().withoutPadding()
				.encodeToString(scopedKey.getBytes(StandardCharsets.UTF_8));
		ReplayState replayState = ACTIVE_REPLAY_STATE.get();
		String stored = replayMetadata(placeholders, replayState, storageKey);
		if (stored != null) {
			if (replayState != null) replayState.recordReplayMetadata(storageKey, stored);
			return stored.isEmpty() ? null : new String(Base64.getUrlDecoder().decode(stored), StandardCharsets.UTF_8);
		}
		String selected = selector.get();
		String encoded = selected == null ? "" : Base64.getUrlEncoder().withoutPadding()
				.encodeToString(selected.getBytes(StandardCharsets.UTF_8));
		recordReplayMetadata(placeholders, replayState, storageKey, encoded);
		return selected;
	}

	/** A random choice dispatches a singleton. Its configured position is not the replay cursor. */
	public static String replayRandomCommand(HashMap<String, String> placeholders, List<String> commands,
			java.util.function.IntSupplier selector) {
		if (hasReplayCommandSnapshot(placeholders, "console") && !hasReplaySelection(placeholders)) {
			// Old snapshots may have only the frozen command. Do not roll a new position for them.
			return null;
		}
		ReplayState state = currentReplayState();
		String key = currentReplayKey();
		String selected = replaySelection(placeholders, () -> {
			int index = selector.getAsInt();
			String command = commands.get(index);
			if (state != null && key != null) {
				recordReplayMetadata(placeholders, state, replaySequenceKey(REPLAY_COMMAND_PREFIX, key, "console")
						+ "_choice", Integer.toString(index + 1));
			}
			return command;
		});
		if (state != null && key != null) {
			String position = replayMetadata(placeholders, state,
					replaySequenceKey(REPLAY_COMMAND_PREFIX, key, "console") + "_choice");
			if (position != null && position.matches("[1-9][0-9]{0,9}")) {
				state.commandOrigins.computeIfPresent(key, (ignored, origin) ->
						new CommandOrigin(origin.reward(), origin.path(), position));
			}
		}
		return selected;
	}

	/** Returns whether the active injection already persisted a selected branch. */
	public static boolean hasReplaySelection(HashMap<String, String> placeholders) {
		String activeKey = ACTIVE_REPLAY_KEY.get();
		if (activeKey == null) return false;
		String storageKey = REPLAY_SELECTION_PREFIX + Base64.getUrlEncoder().withoutPadding()
				.encodeToString(activeKey.getBytes(StandardCharsets.UTF_8));
		return replayMetadata(placeholders, ACTIVE_REPLAY_STATE.get(), storageKey) != null;
	}

	/** Durably records replay metadata before dispatching its selected side effect. */
	public static CompletionStage<Void> persistReplayMetadataAsync(AdvancedCorePlugin plugin,
			HashMap<String, String> placeholders) {
		ReplayState replayState = ACTIVE_REPLAY_STATE.get();
		return replayState == null ? CompletableFuture.completedFuture(null)
				: replayState.persistCheckpointAsync(plugin, placeholders);
	}

	/** Executes a command list sequentially and durably records each successful item. */
	public static CompletionStage<Void> replayCommandSequence(AdvancedCorePlugin plugin,
			HashMap<String, String> placeholders, String lane, List<String> commands,
			Function<String, CompletionStage<Void>> dispatch) {
		return replayCommandSequence(plugin, placeholders, lane, commands,
				(command, ignoredIndex) -> dispatch.apply(command));
	}

	/** Executes an indexed command list sequentially and durably records each successful item. */
	public static CompletionStage<Void> replayCommandSequence(AdvancedCorePlugin plugin,
			HashMap<String, String> placeholders, String lane, List<String> commands,
			BiFunction<String, Integer, CompletionStage<Void>> dispatch) {
		return replayCommandSequence(plugin, placeholders, lane, commands, commands, currentReplayState(), currentReplayKey(), dispatch);
	}

	/** Executes expanded commands while identifying the sequence by stable templates. */
	public static CompletionStage<Void> replayCommandSequence(AdvancedCorePlugin plugin,
			HashMap<String, String> placeholders, String lane, List<String> commandTemplates,
			List<String> expandedCommands, BiFunction<String, Integer, CompletionStage<Void>> dispatch) {
		return replayCommandSequence(plugin, placeholders, lane, commandTemplates, expandedCommands,
				currentReplayState(), currentReplayKey(), dispatch);
	}

	/** Explicit replay context for command continuations after an asynchronous handoff. */
	public static CompletionStage<Void> replayCommandSequence(AdvancedCorePlugin plugin,
			HashMap<String, String> placeholders, String lane, List<String> commandTemplates,
			List<String> expandedCommands,
			ReplayState replayState, String activeKey,
			BiFunction<String, Integer, CompletionStage<Void>> dispatch) {
		AtomicReference<Throwable> thrown = new AtomicReference<>();
		if (replayState == null || activeKey == null) {
			if (commandTemplates == null || commandTemplates.isEmpty()) return CompletableFuture.completedFuture(null);
			if (expandedCommands == null || expandedCommands.size() != commandTemplates.size()) {
				return CompletableFuture.failedFuture(
						new IllegalArgumentException("Command templates and expansions differ in size"));
			}
			CompletionStage<Void> sequence = CompletableFuture.completedFuture(null);
			for (int index = 0; index < expandedCommands.size(); index++) {
				String command = expandedCommands.get(index);
				int commandIndex = index;
				sequence = sequence.thenCompose(ignored -> collectThrownCommand(plugin, replayState, thrown,
						activeKey, lane, commandIndex, dispatch.apply(command, commandIndex)));
			}
			return failWithThrownCommand(sequence, thrown);
		}
		String storageKey = replaySequenceKey(REPLAY_COMMAND_PREFIX, activeKey,
				lane == null ? "commands" : lane);
		String snapshotKey = storageKey + "_snapshot";
		List<String> commands;
		String storedSnapshot = replayMetadata(placeholders, replayState, snapshotKey);
		boolean createdSnapshot = storedSnapshot == null;
		if (storedSnapshot == null) {
			List<String> templates = commandTemplates == null ? List.of() : commandTemplates;
			List<String> expansions = expandedCommands == null ? List.of() : expandedCommands;
			if (expansions.size() != templates.size()) {
				return CompletableFuture.failedFuture(
						new IllegalArgumentException("Command templates and expansions differ in size"));
			}
			commands = new ArrayList<>(expansions);
			String encodedSnapshot = encodeCommandSnapshot(commands);
			recordReplayMetadata(placeholders, replayState, snapshotKey, encodedSnapshot);
		} else {
			replayState.recordReplayMetadata(snapshotKey, storedSnapshot);
			try {
				commands = decodeCommandSnapshot(storedSnapshot);
			} catch (IllegalArgumentException failure) {
				return CompletableFuture.failedFuture(new IllegalStateException("Malformed command replay snapshot", failure));
			}
		}
		String storedProgress = replayMetadata(placeholders, replayState, storageKey);
		int completed;
		try {
			completed = storedProgress == null ? 0 : Integer.parseInt(storedProgress);
		} catch (NumberFormatException failure) {
			return CompletableFuture.failedFuture(
					new IllegalStateException("Malformed command replay progress", failure));
		}
		if (storedProgress != null) replayState.recordReplayMetadata(storageKey, storedProgress);
		if (completed < 0 || completed > commands.size()) {
			return CompletableFuture.failedFuture(new IllegalStateException("Command replay progress exceeds snapshot"));
		}
		// Persist the concrete expansion before issuing its first side effect. A
		// restart during an indeterminate dispatch must reuse this exact payload,
		// even though no command-progress marker exists yet.
		CompletionStage<Void> sequence = createdSnapshot
				? replayState.persistCheckpointAsync(plugin, placeholders)
				: CompletableFuture.completedFuture(null);
		for (int index = completed; index < commands.size(); index++) {
			String command = commands.get(index);
			int completedCount = index + 1;
			int commandIndex = index;
			sequence = sequence.thenCompose(ignored -> collectThrownCommand(plugin, replayState, thrown,
					activeKey, lane, commandIndex, dispatch.apply(command, commandIndex))).thenCompose(ignored -> {
				recordReplayMetadata(placeholders, replayState, storageKey, String.valueOf(completedCount));
				return replayState == null ? CompletableFuture.completedFuture(null)
						: replayState.persistCheckpointAsync(plugin, placeholders);
			});
		}
		return failWithThrownCommand(sequence, thrown);
	}

	/**
	 * A live reward has no queue entry to retry from, so the rest of it is still
	 * given after a command throws, and the caller gets the failure at the end.
	 * Queued rewards stop there and retry. Commands that were never dispatched
	 * stop both.
	 */
	private static CompletionStage<Void> collectThrownCommand(AdvancedCorePlugin plugin, ReplayState replayState,
			AtomicReference<Throwable> thrown, String key, String lane, int index, CompletionStage<Void> dispatched) {
		if (replayState == null) return dispatched;
		return dispatched.exceptionallyCompose(failure -> {
			boolean queued = replayState.hasCheckpointConsumer();
			Throwable cause = thrownCommand(failure);
			boolean resume = !queued && cause != null;
			try {
				// Keep the diagnostic independent of command text, exception messages and replay keys.
				CommandOrigin origin = key == null ? null : replayState.commandOrigins.get(key);
				String location = origin == null ? "unbound" : origin.reward() + "." + origin.path();
				String position = origin == null ? "#" + (index + 1) : origin.position(index);
				Throwable detail = failure;
				while (detail instanceof java.util.concurrent.CompletionException && detail.getCause() != null) {
					detail = detail.getCause();
				}
				plugin.getLogger().warning("Reward command failed at " + location + " ("
						+ ("player".equals(lane) ? "player" : "console") + " command " + position
						+ ", " + (queued ? "queued" : "live") + ", " + detail.getClass().getSimpleName() + "). "
						+ (resume ? "Continuing with the rest of the reward." : "Stopping this command sequence."));
			} catch (RuntimeException loggingFailure) {
				// A broken log handler must not change delivery or mask the dispatch failure.
			}
			if (!resume) return CompletableFuture.failedFuture(failure);
			if (!thrown.compareAndSet(null, cause) && thrown.get() != cause) thrown.get().addSuppressed(cause);
			return CompletableFuture.completedFuture(null);
		});
	}

	private record CommandOrigin(String reward, String path, String choice) {
		String position(int index) {
			if (!"RandomCommand".equals(path)) return "#" + (index + 1);
			return choice == null ? "(position unknown)" : "#" + choice;
		}
	}

	private static CompletionStage<Void> failWithThrownCommand(CompletionStage<Void> sequence,
			AtomicReference<Throwable> thrown) {
		return sequence.handle((ignored, failure) -> failure).thenCompose(failure -> {
			Throwable command = thrown.get();
			if (failure == null) {
				return command == null ? CompletableFuture.completedFuture(null) : CompletableFuture.failedFuture(command);
			}
			if (command != null) failure.addSuppressed(command);
			return CompletableFuture.failedFuture(failure);
		});
	}

	/** Bukkit reports every exception thrown by a command as a CommandException. */
	private static Throwable thrownCommand(Throwable failure) {
		Throwable cause = failure;
		while ((cause instanceof java.util.concurrent.CompletionException || cause instanceof RewardReplayFailure)
				&& cause.getCause() != null) {
			cause = cause.getCause();
		}
		return cause instanceof org.bukkit.command.CommandException ? cause : null;
	}

	/** Lets a live reward go on after a step whose command threw; the outermost dispatch reports it. */
	public static <T> CompletionStage<T> continueAfterThrownCommand(ReplayState replayState, CompletionStage<T> step) {
		if (replayState == null || replayState.hasCheckpointConsumer()) return step;
		return step.exceptionallyCompose(failure -> {
			Throwable cause = thrownCommand(failure);
			if (cause == null) return CompletableFuture.failedFuture(failure);
			replayState.recordCommandFailure(cause);
			return CompletableFuture.completedFuture(null);
		});
	}

	/** Freezes one nested reward list before any child side effect is dispatched. */
	public static CompletionStage<List<String>> replayNestedRewardSnapshot(AdvancedCorePlugin plugin,
			HashMap<String, String> placeholders, String lane, List<String> configuredRewards,
			ReplayState replayState, String activeKey) {
		if (replayState == null || activeKey == null) {
			return CompletableFuture.completedFuture(configuredRewards == null ? List.of()
					: new ArrayList<>(configuredRewards));
		}
		String snapshotKey = replaySequenceKey(REPLAY_NESTED_LIST_PREFIX, activeKey,
				lane == null ? "nested" : lane) + "_snapshot";
		String storedSnapshot = replayMetadata(placeholders, replayState, snapshotKey);
		if (storedSnapshot != null) {
			replayState.recordReplayMetadata(snapshotKey, storedSnapshot);
			try {
				return CompletableFuture.completedFuture(decodeCommandSnapshot(storedSnapshot));
			} catch (IllegalArgumentException failure) {
				return CompletableFuture.failedFuture(
						new IllegalStateException("Malformed nested reward replay snapshot", failure));
			}
		}
		List<String> snapshot = configuredRewards == null ? List.of() : new ArrayList<>(configuredRewards);
		String encodedSnapshot = encodeCommandSnapshot(snapshot);
		recordReplayMetadata(placeholders, replayState, snapshotKey, encodedSnapshot);
		return replayState.persistCheckpointAsync(plugin, placeholders).thenApply(ignored -> snapshot);
	}

	/**
	 * Executes a frozen nested reward list sequentially and checkpoints each
	 * completed child. The parent cursor is consulted before dispatch so a child
	 * that disappeared from the reward registry after completing is never
	 * resolved again during replay.
	 */
	public static CompletionStage<Void> replayNestedRewardSequence(AdvancedCorePlugin plugin,
			HashMap<String, String> placeholders, String lane, List<String> configuredRewards,
			ReplayState replayState, String activeKey,
			BiFunction<String, Integer, CompletionStage<Void>> dispatch) {
		if (replayState == null || activeKey == null) {
			CompletionStage<Void> sequence = CompletableFuture.completedFuture(null);
			List<String> rewards = configuredRewards == null ? List.of() : configuredRewards;
			for (int index = 0; index < rewards.size(); index++) {
				String rewardName = rewards.get(index);
				int rewardIndex = index;
				sequence = sequence.thenCompose(ignored -> dispatch.apply(rewardName, rewardIndex));
			}
			return sequence;
		}
		String stableLane = lane == null ? "nested" : lane;
		String storageKey = replaySequenceKey(REPLAY_NESTED_LIST_PREFIX, activeKey, stableLane);
		return replayNestedRewardSnapshot(plugin, placeholders, stableLane, configuredRewards, replayState, activeKey)
				.thenCompose(rewards -> {
					String storedProgress = replayMetadata(placeholders, replayState, storageKey);
					int completed;
					try {
						completed = storedProgress == null ? 0 : Integer.parseInt(storedProgress);
					} catch (NumberFormatException failure) {
						return CompletableFuture.failedFuture(
								new IllegalStateException("Malformed nested reward replay progress", failure));
					}
					if (storedProgress != null) replayState.recordReplayMetadata(storageKey, storedProgress);
					if (completed < 0 || completed > rewards.size()) {
						return CompletableFuture.failedFuture(
								new IllegalStateException("Nested reward replay progress exceeds snapshot"));
					}
					CompletionStage<Void> sequence = CompletableFuture.completedFuture(null);
					for (int index = completed; index < rewards.size(); index++) {
						String rewardName = rewards.get(index);
						int rewardIndex = index;
						int completedCount = index + 1;
						sequence = sequence.thenCompose(ignored -> dispatch.apply(rewardName, rewardIndex))
								.thenCompose(ignored -> {
									String progress = String.valueOf(completedCount);
									recordReplayMetadata(placeholders, replayState, storageKey, progress);
									return replayState.persistCheckpointAsync(plugin, placeholders);
								});
					}
					return sequence;
				});
	}

	/**
	 * Dispatches one nested child and persists its completion before the parent
	 * injector can complete. A retry consults this marker before resolving the
	 * child, so a completed child may safely disappear from configuration.
	 */
	public static CompletionStage<Void> replaySingleNestedReward(AdvancedCorePlugin plugin,
			HashMap<String, String> placeholders, String lane, ReplayState replayState, String activeKey,
			Supplier<CompletionStage<Void>> dispatch) {
		if (replayState == null || activeKey == null) {
			try {
				CompletionStage<Void> result = dispatch.get();
				return result == null ? CompletableFuture.failedFuture(
						new IllegalStateException("Nested reward dispatch returned no completion stage")) : result;
			} catch (Throwable failure) {
				return CompletableFuture.failedFuture(failure);
			}
		}
		String storageKey = replaySequenceKey(REPLAY_SINGLE_CHILD_PREFIX, activeKey,
				lane == null ? "selected" : lane);
		String stored = replayMetadata(placeholders, replayState, storageKey);
		if (stored != null) {
			if (!"1".equals(stored)) return CompletableFuture.failedFuture(
					new IllegalStateException("Malformed nested reward completion marker"));
			replayState.recordReplayMetadata(storageKey, stored);
			return CompletableFuture.completedFuture(null);
		}
		CompletionStage<Void> result;
		try {
			result = dispatch.get();
			if (result == null) return CompletableFuture.failedFuture(
					new IllegalStateException("Nested reward dispatch returned no completion stage"));
		} catch (Throwable failure) {
			return CompletableFuture.failedFuture(failure);
		}
		return result.thenCompose(ignored -> {
			recordReplayMetadata(placeholders, replayState, storageKey, "1");
			return replayState.persistCheckpointAsync(plugin, placeholders);
		});
	}

	/** Returns whether the active single nested child is already durably complete. */
	public static boolean hasCompletedSingleNestedReward(HashMap<String, String> placeholders, String lane) {
		ReplayState replayState = currentReplayState();
		String activeKey = currentReplayKey();
		if (replayState == null || activeKey == null) return false;
		String storageKey = replaySequenceKey(REPLAY_SINGLE_CHILD_PREFIX, activeKey,
				lane == null ? "selected" : lane);
		String stored = replayMetadata(placeholders, replayState, storageKey);
		if (!"1".equals(stored)) return false;
		replayState.recordReplayMetadata(storageKey, stored);
		return true;
	}

	private static String replaySequenceKey(String prefix, String activeKey, String lane) {
		return prefix + digest(activeKey.length() + ":" + activeKey + lane.length() + ":" + lane);
	}

	/** Returns whether the active replay already froze this logical command lane. */
	public static boolean hasReplayCommandSnapshot(HashMap<String, String> placeholders, String lane) {
		return hasReplayCommandSnapshot(placeholders, lane, currentReplayState(), currentReplayKey());
	}

	/** Checks a captured replay context after an asynchronous continuation. */
	public static boolean hasReplayCommandSnapshot(HashMap<String, String> placeholders, String lane,
			ReplayState replayState, String activeKey) {
		if (replayState == null || activeKey == null) return false;
		String storageKey = replaySequenceKey(REPLAY_COMMAND_PREFIX, activeKey,
				lane == null ? "commands" : lane);
		return replayMetadata(placeholders, replayState, storageKey + "_snapshot") != null;
	}

	/** Returns whether a frozen command lane still has an undispatched command. */
	public static boolean hasPendingReplayCommandWork(HashMap<String, String> placeholders, String lane) {
		ReplayState replayState = currentReplayState();
		String activeKey = currentReplayKey();
		if (replayState == null || activeKey == null) return false;
		String storageKey = replaySequenceKey(REPLAY_COMMAND_PREFIX, activeKey,
				lane == null ? "commands" : lane);
		String storedSnapshot = replayMetadata(placeholders, replayState, storageKey + "_snapshot");
		if (storedSnapshot == null) return false;
		List<String> commands;
		try {
			commands = decodeCommandSnapshot(storedSnapshot);
		} catch (IllegalArgumentException failure) {
			throw new IllegalStateException("Malformed command replay snapshot", failure);
		}
		String storedProgress = replayMetadata(placeholders, replayState, storageKey);
		int completed;
		try {
			completed = storedProgress == null ? 0 : Integer.parseInt(storedProgress);
		} catch (NumberFormatException failure) {
			throw new IllegalStateException("Malformed command replay progress", failure);
		}
		if (completed < 0 || completed > commands.size()) {
			throw new IllegalStateException("Command replay progress exceeds snapshot");
		}
		return completed < commands.size();
	}

	/** Returns whether the active replay already froze this nested reward lane. */
	public static boolean hasReplayNestedRewardSnapshot(HashMap<String, String> placeholders, String lane) {
		return hasReplayNestedRewardSnapshot(placeholders, lane, currentReplayState(), currentReplayKey());
	}

	/** Returns whether the supplied replay already froze this nested reward lane. */
	public static boolean hasReplayNestedRewardSnapshot(HashMap<String, String> placeholders, String lane,
			ReplayState replayState, String activeKey) {
		if (replayState == null || activeKey == null) return false;
		String storageKey = replaySequenceKey(REPLAY_NESTED_LIST_PREFIX, activeKey,
				lane == null ? "nested" : lane);
		return replayMetadata(placeholders, replayState, storageKey + "_snapshot") != null;
	}

	/** Returns whether every child in a frozen nested-reward lane is complete. */
	public static boolean hasCompletedNestedRewardSequence(HashMap<String, String> placeholders, String lane) {
		ReplayState replayState = currentReplayState();
		String activeKey = currentReplayKey();
		if (replayState == null || activeKey == null) return false;
		String storageKey = replaySequenceKey(REPLAY_NESTED_LIST_PREFIX, activeKey,
				lane == null ? "nested" : lane);
		String storedSnapshot = replayMetadata(placeholders, replayState, storageKey + "_snapshot");
		if (storedSnapshot == null) return false;
		List<String> rewards;
		try {
			rewards = decodeCommandSnapshot(storedSnapshot);
		} catch (IllegalArgumentException failure) {
			throw new IllegalStateException("Malformed nested reward replay snapshot", failure);
		}
		String storedProgress = replayMetadata(placeholders, replayState, storageKey);
		int completed;
		try {
			completed = storedProgress == null ? 0 : Integer.parseInt(storedProgress);
		} catch (NumberFormatException failure) {
			throw new IllegalStateException("Malformed nested reward replay progress", failure);
		}
		if (completed < 0 || completed > rewards.size()) {
			throw new IllegalStateException("Nested reward replay progress exceeds snapshot");
		}
		return completed == rewards.size();
	}

	/** Reads reserved replay metadata without accepting stale caller values for a fresh execution. */
	public static String replayMetadata(HashMap<String, String> placeholders, ReplayState replayState, String key) {
		String value = placeholders == null || (replayState != null && !replayState.acceptsPersistedMetadata())
				? null : placeholders.get(key);
		return value == null && replayState != null ? replayState.replayMetadata(key) : value;
	}

	/** Records reserved replay metadata in the execution-local state and only durable caller placeholders. */
	public static void recordReplayMetadata(HashMap<String, String> placeholders, ReplayState replayState,
			String key, String value) {
		if (replayState != null) replayState.recordReplayMetadata(key, value);
		if (placeholders != null && (replayState == null || replayState.hasCheckpointConsumer())) {
			placeholders.put(key, value);
		}
	}

	static CompletionStage<Void> replayCommandSequence(AdvancedCorePlugin plugin,
			HashMap<String, String> placeholders, String lane, List<String> commands,
			ReplayState replayState, String activeKey,
			BiFunction<String, Integer, CompletionStage<Void>> dispatch) {
		return replayCommandSequence(plugin, placeholders, lane, commands, commands, replayState, activeKey, dispatch);
	}

	private static String encodeCommandSnapshot(List<String> commands) {
		StringBuilder encoded = new StringBuilder("v1:");
		for (String command : commands) {
			if (encoded.length() > 3) encoded.append('.');
			if (command == null) encoded.append('~');
			else if (command.isEmpty()) encoded.append('=');
			else encoded.append(Base64.getUrlEncoder().withoutPadding()
					.encodeToString(command.getBytes(StandardCharsets.UTF_8)));
		}
		return encoded.toString();
	}

	private static List<String> decodeCommandSnapshot(String encoded, int expectedSize) {
		List<String> commands = decodeCommandSnapshot(encoded);
		if (commands.size() != expectedSize) throw new IllegalArgumentException("Command snapshot size changed");
		return commands;
	}

	private static List<String> decodeCommandSnapshot(String encoded) {
		if (!encoded.startsWith("v1:")) throw new IllegalArgumentException("Unknown command snapshot version");
		String body = encoded.substring(3);
		ArrayList<String> commands = new ArrayList<>();
		if (!body.isEmpty()) {
			for (String item : body.split("\\.", -1)) {
				if (item.equals("~")) {
					commands.add(null);
					continue;
				}
				if (item.equals("=")) {
					commands.add("");
					continue;
				}
				try {
					commands.add(new String(Base64.getUrlDecoder().decode(item), StandardCharsets.UTF_8));
				} catch (IllegalArgumentException failure) {
					throw new IllegalArgumentException("Invalid command snapshot encoding", failure);
				}
			}
		}
		return commands;
	}

	private static String digest(String value) {
		try {
			byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
			StringBuilder hex = new StringBuilder(bytes.length * 2);
			for (byte item : bytes) hex.append(String.format("%02x", item & 0xff));
			return hex.toString();
		} catch (NoSuchAlgorithmException failure) {
			throw new IllegalStateException("SHA-256 is unavailable for reward replay checkpoints", failure);
		}
	}

	/** Copies only durable replay markers; ordinary reward placeholders stay isolated. */
	public static void mergeReplayMetadata(HashMap<String, String> target, Map<String, String> source) {
		if (target == null || source == null) return;
		for (Entry<String, String> entry : source.entrySet()) {
			if (isReplayMetadataKey(entry.getKey())) target.put(entry.getKey(), entry.getValue());
		}
	}

	/** Copies ordinary reward placeholders without any durable replay markers. */
	public static HashMap<String, String> withoutReplayMetadata(Map<String, String> source) {
		HashMap<String, String> result = source == null ? new HashMap<>() : new HashMap<>(source);
		result.keySet().removeIf(Reward::isReplayMetadataKey);
		return result;
	}

	/** Placeholders to queue with this reward, without markers copied from another reward. */
	public HashMap<String, String> ownReplayPlaceholders(RewardOptions options) {
		if (options.getAsyncReplayKey() != null || options.getAsyncReplayState() != null
				|| options.getAsyncReplayCheckpointConsumer() != null) {
			return new HashMap<>(options.getPlaceholders());
		}
		// Before delivery starts, only this reward's chance can have been decided.
		HashMap<String, String> own = withoutReplayMetadata(options.getPlaceholders());
		String chanceKey = chanceReplayKey(options);
		String chance = options.getPlaceholders().get(chanceKey);
		if (chance != null) {
			own.put(chanceKey, chance);
			// The result is saved under this reward's name, so a copied parent key must not replace it.
			own.remove("__AdvancedCoreAsyncReplayKey");
		}
		return own;
	}

	private static boolean isReplayMetadataKey(String key) {
		return key != null && (key.startsWith(REPLAY_SELECTION_PREFIX) || key.startsWith(REPLAY_COMMAND_PREFIX)
				|| key.startsWith(REPLAY_NESTED_LIST_PREFIX) || key.startsWith(REPLAY_SINGLE_CHILD_PREFIX)
				|| key.startsWith(REPLAY_LEGACY_ACTION_PREFIX) || key.startsWith(REPLAY_CHANCE_PREFIX));
	}

	/** Stable metadata key for the individual legacy actions produced by one injector. */
	public static String legacyActionReplayKey(String injectionKey) {
		String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(
				(injectionKey == null ? "" : injectionKey).getBytes(StandardCharsets.UTF_8));
		return REPLAY_LEGACY_ACTION_PREFIX + encoded;
	}

	/** Stable fingerprint for an already-resolved legacy reward action payload. */
	public static String legacyActionFingerprint(String descriptor) {
		return digest(descriptor == null ? "" : descriptor);
	}

	/** Reads the number of legacy actions that have a durable per-injection checkpoint. */
	public static int completedLegacyActions(ReplayState replayState, HashMap<String, String> placeholders,
			String checkpointKey) {
		String value = placeholders == null ? null : placeholders.get(checkpointKey);
		if (value == null && replayState != null) value = replayState.replayMetadata(checkpointKey);
		try {
			return Math.max(0, value == null ? 0 : Integer.parseInt(value));
		} catch (NumberFormatException ignored) {
			return 0;
		}
	}

	/** Attaches a captured replay state to an option object for a deferred child. */
	public static RewardOptions withReplayState(RewardOptions options, ReplayState replayState) {
		if (replayState != null) {
			options.setAsyncReplayState(replayState);
			replayState.applyLivePlayerState(options);
		}
		String occurrenceId = ACTIVE_REPLAY_OCCURRENCE_ID.get();
		if (occurrenceId != null) options.setAsyncReplayOccurrenceId(occurrenceId);
		return options;
	}

	/**
	 * Associates a deferred nested reward with a deterministic child occurrence.
	 * A list may intentionally contain the same reward more than once, so its
	 * replay checkpoint must never be shared merely because its name is equal.
	 */
	public static RewardOptions withReplayState(RewardOptions options, ReplayState replayState,
			String childOccurrence) {
		return withReplayState(options, replayState, ACTIVE_REPLAY_KEY.get(), childOccurrence);
	}

	/**
	 * Associates deferred nested work with the parent path captured while the
	 * injector was invoked. Later completion callbacks do not retain ThreadLocal
	 * context, so they must use this explicit form.
	 */
	public static RewardOptions withReplayState(RewardOptions options, ReplayState replayState,
			String parentKey, String childOccurrence) {
		return withReplayState(options, replayState, parentKey, childOccurrence, ACTIVE_REPLAY_OCCURRENCE_ID.get());
	}

	/**
	 * Explicit deferred-child form. Completion callbacks must carry both the
	 * replay path and its logical occurrence because ThreadLocal context is not
	 * retained after an asynchronous parent injector returns.
	 */
	public static RewardOptions withReplayState(RewardOptions options, ReplayState replayState,
			String parentKey, String childOccurrence, String occurrenceId) {
		if (replayState != null) {
			options.setAsyncReplayState(replayState);
			replayState.applyLivePlayerState(options);
		}
		if (occurrenceId != null) {
			String effectiveOccurrence = occurrenceId;
			// Fresh nested children can each be deferred as independent offline queue
			// entries. Give those siblings stable distinct identities so adding the next
			// child cannot replace the previous one. A durable parent keeps its shared
			// occurrence because its checkpoint owns and resumes the complete sequence.
			if (childOccurrence != null && (replayState == null || !replayState.hasCheckpointConsumer())) {
				String childKey = parentKey == null ? childOccurrence : parentKey + "/" + childOccurrence;
				effectiveOccurrence = replaySideEffectOccurrenceId(occurrenceId, childKey);
			}
			options.setAsyncReplayOccurrenceId(effectiveOccurrence);
		}
		if (parentKey != null && childOccurrence != null) {
			options.setAsyncReplayKey(parentKey + "/" + childOccurrence);
		}
		return options;
	}

	/** Internal shared state passed through nested async reward dispatch. */
	public static final class ReplayState {
		// Execution-local only. Nested async injections can overlap, so use their existing keys.
		private final java.util.concurrent.ConcurrentMap<String, CommandOrigin> commandOrigins =
				new java.util.concurrent.ConcurrentHashMap<>();
		private final HashMap<String, Integer> completed = new HashMap<>();
		private final HashMap<String, String> registryFingerprints = new HashMap<>();
		private final HashMap<String, String> replayMetadata = new HashMap<>();
		private final boolean legacyCheckpoint;
		private final boolean restoredCheckpoint;
		private boolean livePlayerStateSet;
		private boolean livePlayerOnline;
		private boolean livePlayerVanished;
		private Consumer<ReplayCheckpoint> checkpointConsumer;
		private String queueReplayKey;
		private Throwable commandFailure;
		private ReplayState(Map<String, Integer> initial) { this(initial, null, false); }
		private ReplayState(Map<String, Integer> initial, Map<String, String> initialFingerprints,
				boolean legacyCheckpoint) {
			if (initial != null) completed.putAll(initial);
			if (initialFingerprints != null) registryFingerprints.putAll(initialFingerprints);
			this.legacyCheckpoint = legacyCheckpoint;
			this.restoredCheckpoint = legacyCheckpoint || (initial != null && !initial.isEmpty())
					|| (initialFingerprints != null && !initialFingerprints.isEmpty());
		}
		private synchronized int getCompleted(String rewardName, int fallback) {
			return completed.getOrDefault(rewardName, fallback);
		}
		private synchronized void setCompleted(String rewardName, int count) { completed.put(rewardName, count); }
		private synchronized Map<String, Integer> copyProgress() { return new HashMap<>(completed); }
		private synchronized void setRegistryFingerprint(String rewardName, String fingerprint) {
			registryFingerprints.put(rewardName, fingerprint);
		}
		private synchronized Map<String, String> copyRegistryFingerprints() {
			return new HashMap<>(registryFingerprints);
		}
		/** Records a reserved marker produced by a nested replay-aware injector. */
		public synchronized void recordReplayMetadata(String key, String value) {
			if (isReplayMetadataKey(key)) replayMetadata.put(key, value);
		}
		public synchronized void mergeReplayMetadataInto(HashMap<String, String> target) {
			Reward.mergeReplayMetadata(target, replayMetadata);
		}
		public synchronized String replayMetadata(String key) { return replayMetadata.get(key); }
		private synchronized boolean hasPersistedCheckpoint() {
			return legacyCheckpoint || !completed.isEmpty() || !registryFingerprints.isEmpty();
		}
		private synchronized void copyTo(RewardOptions options) {
			options.setCompletedAsyncInjections(Math.max(options.getCompletedAsyncInjections(), highestCompletedCount()));
			options.setAsyncReplayProgress(copyProgress());
			options.setAsyncReplayRegistryFingerprints(copyRegistryFingerprints());
			options.setLegacyAsyncReplayCheckpoint(legacyCheckpoint);
			mergeReplayMetadataInto(options.getPlaceholders());
		}
		private synchronized boolean matchesRegistryFingerprint(String currentFingerprint) {
			if (legacyCheckpoint) return false;
			for (Entry<String, Integer> entry : completed.entrySet()) {
				if (entry.getValue() != null && entry.getValue() > 0
						&& !currentFingerprint.equals(registryFingerprints.get(entry.getKey()))) return false;
			}
			for (String fingerprint : registryFingerprints.values()) {
				if (!currentFingerprint.equals(fingerprint)) return false;
			}
			return true;
		}
		private synchronized int highestCompletedCount() {
			int highest = 0;
			for (int count : completed.values()) highest = Math.max(highest, count);
			return highest;
		}
		private synchronized void setCheckpointConsumer(Consumer<ReplayCheckpoint> consumer) {
			checkpointConsumer = consumer;
		}
		private synchronized void captureLivePlayerState(RewardOptions options) {
			if (!options.isLivePlayerStateSet()) return;
			livePlayerStateSet = true;
			livePlayerOnline = options.isOnline();
			livePlayerVanished = options.isLivePlayerVanished();
		}
		private synchronized void applyLivePlayerState(RewardOptions options) {
			if (livePlayerStateSet) options.captureLivePlayerState(livePlayerOnline, livePlayerVanished);
		}
		private synchronized void recordCommandFailure(Throwable failure) {
			if (commandFailure == null) commandFailure = failure;
			else if (commandFailure != failure) commandFailure.addSuppressed(failure);
		}
		/** Called by the dispatch that created this state, after all nested rewards finished. */
		CompletionStage<Void> reportCommandFailure(CompletionStage<Void> given, HashMap<String, String> placeholders) {
			return given.handle((ignored, failure) -> failure).thenCompose(failure -> {
				Throwable command;
				synchronized (this) { command = commandFailure; }
				if (failure != null) {
					if (command != null) failure.addSuppressed(command);
					return CompletableFuture.failedFuture(failure);
				}
				return command == null ? CompletableFuture.completedFuture(null)
						: CompletableFuture.failedFuture(new RewardReplayFailure(this, placeholders, command));
			});
		}
		private synchronized boolean hasCheckpointConsumer() {
			return checkpointConsumer != null;
		}
		private synchronized String replayPlaceholderKey(String executionKey, boolean ownsCheckpoint) {
			// The first queued dispatch owns this shared state's durable entry. Nested
			// children keep their own ordinal paths, even if their options inherit the
			// consumer, but their checkpoints must still identify the queued parent.
			if (ownsCheckpoint && queueReplayKey == null) queueReplayKey = executionKey;
			return checkpointConsumer != null && queueReplayKey != null ? queueReplayKey : executionKey;
		}
		private synchronized boolean acceptsPersistedMetadata() {
			return restoredCheckpoint || checkpointConsumer != null;
		}
		public CompletionStage<Void> persistCheckpointAsync(AdvancedCorePlugin plugin,
				HashMap<String, String> placeholders) {
			return persistCheckpointAsync(plugin, placeholders, 30, TimeUnit.SECONDS);
		}

		private CompletionStage<Void> persistCheckpointAsync(AdvancedCorePlugin plugin,
				HashMap<String, String> placeholders, long timeout, TimeUnit timeoutUnit) {
			Consumer<ReplayCheckpoint> consumer;
			synchronized (this) { consumer = checkpointConsumer; }
			if (consumer == null) return CompletableFuture.completedFuture(null);
			ReplayCheckpoint checkpoint = new ReplayCheckpoint(copyProgress(), copyRegistryFingerprints(), placeholders);
			CompletableFuture<Void> persisted = new CompletableFuture<>();
			AtomicBoolean claimed = new AtomicBoolean();
			try {
				plugin.getTimer().execute(() -> {
					if (!claimed.compareAndSet(false, true)) return;
					try {
						consumer.accept(checkpoint);
						persisted.complete(null);
					} catch (Throwable failure) {
						persisted.completeExceptionally(failure);
					}
				});
			} catch (Throwable failure) {
				if (claimed.compareAndSet(false, true)) persisted.completeExceptionally(failure);
			}
			// shutdownNow() may remove a task that was accepted just before runtime
			// teardown. Bound that indeterminate state so the replay fails closed
			// instead of waiting forever without advancing its checkpoint. The same
			// claim prevents a backlogged task from persisting after timeout recovery.
			CompletableFuture.delayedExecutor(timeout, timeoutUnit).execute(() -> {
				if (claimed.compareAndSet(false, true)) {
					persisted.completeExceptionally(new TimeoutException("Timed out waiting to persist reward checkpoint"));
				}
			});
			return persisted;
		}

	}

	/** Immutable durable replay data emitted after every completed injection. */
	public static final class ReplayCheckpoint {
		@Getter private final Map<String, Integer> replayProgress;
		@Getter private final Map<String, String> replayRegistryFingerprints;
		@Getter private final HashMap<String, String> placeholders;
		private ReplayCheckpoint(Map<String, Integer> replayProgress, HashMap<String, String> placeholders) {
			this(replayProgress, new HashMap<>(), placeholders);
		}
		private ReplayCheckpoint(Map<String, Integer> replayProgress, Map<String, String> replayRegistryFingerprints,
				HashMap<String, String> placeholders) {
			this.replayProgress = new HashMap<>(replayProgress);
			this.replayRegistryFingerprints = new HashMap<>(replayRegistryFingerprints);
			this.placeholders = new HashMap<>(placeholders);
		}
	}

	private CompletionStage<Object> invokeInjectionAsync(RewardInject inject, AdvancedCoreUser user,
			HashMap<String, String> placeholders, ReplayState replayState, String injectionKey, String occurrenceId,
			RewardOptions eligibilityOptions) {
		try {
			if (!plugin.isEnabled()) return CompletableFuture.failedFuture(
					new IllegalStateException("Plugin disabled before reward injection completed"));
			Supplier<CompletionStage<Object>> request = () -> requestOnServerThread(plugin, user, ownerPlayer -> {
				if (eligibilityOptions != null && !bypassesPlayerEligibility(eligibilityOptions)
						&& !checkPlayerEligibility(user, eligibilityOptions)) {
					return CompletableFuture.failedFuture(new PlayerEligibilityDeferredException());
				}
				Supplier<CompletionStage<Object>> injection = () -> {
					if (!plugin.isEnabled()) return CompletableFuture.failedFuture(
							new IllegalStateException("Plugin disabled before reward injection completed"));
					return requestInjectionAsync(inject, user, placeholders, replayState, injectionKey, occurrenceId,
							eligibilityOptions, ownerPlayer);
				};
				// Opted-in live eligibility owns only the native observation. Callback
				// bodies may do blocking provider/script work; collected game actions
				// retain their own final owner-thread eligibility checks.
				return RewardEligibility.isConfigured(plugin, getConfig().getConfigData())
						? continueOffServerThread(injection) : injection.get();
			}, getServerThreadDispatchTimeoutMillis(), null);
			CompletionStage<Object> result = inject.isSynchronize() && inject.supportsAsyncSynchronization()
					? inject.runSynchronizedAsync(request)
					: request.get();
			if (result == null) {
				return CompletableFuture.failedFuture(new IllegalStateException(
						"Reward injection returned a null asynchronous result: " + inject.getPath()));
			}
			return result;
		} catch (Throwable throwable) {
			return CompletableFuture.failedFuture(throwable);
		}
	}

	private <T> CompletionStage<T> requestOnServerThread(AdvancedCoreUser user,
			Supplier<CompletionStage<T>> request) {
		return requestOnServerThread(plugin, user, request, getServerThreadDispatchTimeoutMillis());
	}

	/** Continues nested reward setup on the owning Bukkit scheduler after async persistence. */
	public static <T> CompletionStage<T> continueOnServerThread(AdvancedCorePlugin plugin, AdvancedCoreUser user,
			Supplier<CompletionStage<T>> request) {
		return requestOnServerThread(plugin, user, request, TimeUnit.SECONDS.toMillis(30));
	}

	/** Runs a continuation on the exact native session supplied by a login event. */
	static <T> CompletionStage<T> continueOnPlayerThread(AdvancedCorePlugin plugin, Player player,
			Supplier<CompletionStage<T>> request) {
		return requestOnServerThread(plugin, null, ignored -> request.get(), TimeUnit.SECONDS.toMillis(30),
				java.util.Objects.requireNonNull(player, "player"));
	}

	private static <T> CompletionStage<T> requestOnServerThread(AdvancedCorePlugin plugin, AdvancedCoreUser user,
			Supplier<CompletionStage<T>> request, long timeoutMillis) {
		return requestOnServerThread(plugin, user, ignored -> request.get(), timeoutMillis, null);
	}

	/** Resolves off the entity owner, then supplies that exact session on its owner. */
	static <T> CompletionStage<T> continueOnResolvedPlayerThread(AdvancedCorePlugin plugin, AdvancedCoreUser user,
			Function<Player, CompletionStage<T>> request) {
		return requestOnServerThread(plugin, user, request, TimeUnit.SECONDS.toMillis(30), null);
	}

	private static <T> CompletionStage<T> requestOnServerThread(AdvancedCorePlugin plugin, AdvancedCoreUser user,
			Function<Player, CompletionStage<T>> request, long timeoutMillis, Player nativeSession) {
		CompletableFuture<CompletionStage<T>> handoff = new CompletableFuture<>();
		Consumer<Player> invocation = ownerPlayer -> {
			if (!plugin.isEnabled()) {
				handoff.complete(CompletableFuture.failedFuture(
						new IllegalStateException("Plugin disabled before reward injection completed")));
				return;
			}
			CompletableFuture<T> result = new CompletableFuture<>();
			// Claim the handoff before invoking user code. If the timeout won, this
			// queued task must not produce late reward side effects.
			if (!handoff.complete(result)) return;
			try {
				CompletionStage<T> stage = request.apply(ownerPlayer);
				if (stage == null) {
					result.completeExceptionally(
							new IllegalStateException("Reward injection returned a null asynchronous result"));
					return;
				}
				stage.whenComplete((value, failure) -> {
					if (failure == null) result.complete(value);
					else result.completeExceptionally(failure);
				});
			} catch (Throwable failure) {
				result.completeExceptionally(failure);
			}
		};
		Runnable resolvePlayer = () -> {
			if (!plugin.isEnabled()) {
				handoff.complete(CompletableFuture.failedFuture(
						new IllegalStateException("Plugin disabled before reward injection completed")));
				return;
			}
			try {
				Player player = nativeSession != null ? nativeSession : user.getPlayer();
				if (player != null) plugin.getBukkitScheduler().executeOrScheduleSync(plugin,
						() -> invocation.accept(player), player);
				else invocation.accept(null);
			} catch (Throwable failure) {
				handoff.completeExceptionally(failure);
			}
		};
		try {
			plugin.getBukkitScheduler().executeOrScheduleSync(plugin, resolvePlayer);
		} catch (Throwable failure) {
			handoff.completeExceptionally(failure);
		}
		return handoff.orTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
				.thenCompose(stage -> stage);
	}

	private CompletionStage<Void> resumeOnServerThread(AdvancedCoreUser user) {
		return requestOnServerThread(user, () -> CompletableFuture.completedFuture(null));
	}

	/** Maximum time to wait when a scheduler drops a task during plugin shutdown. */
	protected long getServerThreadDispatchTimeoutMillis() {
		return TimeUnit.SECONDS.toMillis(30);
	}

	private CompletionStage<Object> requestInjectionAsync(RewardInject inject, AdvancedCoreUser user,
			HashMap<String, String> placeholders, ReplayState replayState, String injectionKey, String occurrenceId,
			RewardOptions eligibilityOptions, Player ownerPlayer) {
		ReplayState previous = ACTIVE_REPLAY_STATE.get();
		String previousKey = ACTIVE_REPLAY_KEY.get();
		String previousOccurrenceId = ACTIVE_REPLAY_OCCURRENCE_ID.get();
		ACTIVE_REPLAY_STATE.set(replayState);
		ACTIVE_REPLAY_KEY.set(injectionKey);
		if (occurrenceId == null) ACTIVE_REPLAY_OCCURRENCE_ID.remove();
		else ACTIVE_REPLAY_OCCURRENCE_ID.set(occurrenceId);
		Supplier<Boolean> playerEligibility = null;
		if (eligibilityOptions != null && !bypassesPlayerEligibility(eligibilityOptions)
				&& RewardEligibility.isConfigured(plugin, getConfig().getConfigData())) {
			playerEligibility = () -> checkPlayerEligibility(user, eligibilityOptions);
		}
		AdvancedCoreUser.AsyncActionCollection actionCollection = playerEligibility == null
				? user.beginAsyncActionCollection(replayState, placeholders, injectionKey)
				: user.beginAsyncActionCollection(replayState, placeholders, injectionKey, playerEligibility, ownerPlayer);
		CompletionStage<Object> result = CompletableFuture.failedFuture(
				new IllegalStateException("Reward injection did not produce a result"));
		try {
			if (replayState.hasCheckpointConsumer()
					&& inject.isPlayerRequiredFor(getConfig().getConfigData(), placeholders)
					&& (playerEligibility == null ? user.getPlayer() : ownerPlayer) == null) {
				result = CompletableFuture.failedFuture(
						new IllegalStateException("Player became unavailable before " + inject.getPath() + " delivery"));
			} else if (inject.supportsAsyncRequest()) {
				result = inject.onRewardRequestAsync(this, user, getConfig().getConfigData(), placeholders);
			} else {
				try {
					result = CompletableFuture.completedFuture(
							inject.onRewardRequest(this, user, getConfig().getConfigData(), placeholders));
				} catch (Exception failure) {
					// Preserve the legacy per-injection isolation contract while allowing
					// persisted replays to retain their queue entry when a player-bound
					// legacy injection fails after an earlier asynchronous stage.
					failure.printStackTrace();
					result = replayState.hasCheckpointConsumer()
							? CompletableFuture.failedFuture(failure)
							: CompletableFuture.completedFuture(null);
				}
			}
			if (result == null) result = CompletableFuture.failedFuture(
					new IllegalStateException("Reward injection returned a null asynchronous result"));
		} finally {
			user.restoreAsyncActionCollectionScope(actionCollection);
			if (previous == null) ACTIVE_REPLAY_STATE.remove(); else ACTIVE_REPLAY_STATE.set(previous);
			if (previousKey == null) ACTIVE_REPLAY_KEY.remove(); else ACTIVE_REPLAY_KEY.set(previousKey);
			if (previousOccurrenceId == null) ACTIVE_REPLAY_OCCURRENCE_ID.remove();
			else ACTIVE_REPLAY_OCCURRENCE_ID.set(previousOccurrenceId);
		}
		CompletableFuture<Object> combined = new CompletableFuture<>();
		result.whenComplete((value, failure) -> {
			user.endAsyncActionCollection(actionCollection).whenComplete((ignored, actionFailure) -> {
			// A thrown command can be continued past, so it must not hide a failed player action.
			if (failure != null && actionFailure != null && failure != actionFailure
					&& thrownCommand(failure) != null) {
				actionFailure.addSuppressed(failure);
				combined.completeExceptionally(actionFailure);
			} else if (failure != null) combined.completeExceptionally(failure);
			else if (actionFailure != null) combined.completeExceptionally(actionFailure);
			else combined.complete(value);
			});
		});
		return combined;
	}

	private void addPlaceholder(RewardInject inject, Object obj, HashMap<String, String> placeholders) {
		String placeholderName = inject.getPlaceholderName();
		String value = "";
		if (obj instanceof Boolean) {
			value = obj.toString();
		} else if (obj instanceof String) {
			value = (String) obj;
		} else if (obj instanceof Double) {
			value = obj.toString();
		} else if (obj instanceof Integer) {
			value = obj.toString();
		}
		plugin.extraDebug("Adding placeholder " + placeholderName + ":" + value);
		placeholders.put(placeholderName, value);
	}

	private boolean hasAsyncRewardInjection() {
		for (RewardInject inject : plugin.getRewardHandler().getInjectedRewards()) {
			if (inject.supportsAsyncRequest()
					&& (!inject.requiresConfiguredDataForAsync() || isRewardInjectionApplicable(inject))) {
				return true;
			}
		}
		return false;
	}

	private boolean isRewardInjectionApplicable(RewardInject inject) {
		ConfigurationSection data = getConfig().getConfigData();
		return inject.isAlwaysForceNoData() || data.contains(inject.getPath(), true);
	}

	public void giveReward(AdvancedCoreUser user, RewardOptions rewardOptions) {
		// Preserve the asynchronous event contract while new live predicates use the
		// player owner. Unconfigured legacy definitions retain their established path.
		if (RewardEligibility.isConfigured(plugin, getConfig().getConfigData())
				&& (rewardOptions == null || !rewardOptions.isIgnoreRequirements())) {
			RewardOptions tracked = (rewardOptions == null ? new RewardOptions() : rewardOptions)
					.captureLegacyFailureObserver();
			giveRewardAsync(user, tracked).exceptionally(failure -> {
				logRewardUserFailure(failure, tracked.legacyFailureObserverCapture().get());
				return null;
			});
			return;
		}
		if (!plugin.getOptions().isProcessRewards()) {
			plugin.debug("Processing rewards is disabled");
			return;
		}

		if (rewardOptions == null) {
			rewardOptions = new RewardOptions();
		}

		if (!rewardOptions.getPlaceholders().containsKey("ExecDate")) {
			rewardOptions.addPlaceholder("ExecDate", "" + System.currentTimeMillis());
		}

		if (!rewardOptions.getPlaceholders().containsKey("date")) {
			try {
				LocalDateTime ldt = LocalDateTime.now();
				Date date = Date.from(ldt.atZone(ZoneId.systemDefault()).toInstant());
				rewardOptions.addPlaceholder("Date",
						"" + new SimpleDateFormat(plugin.getOptions().getFormatRewardTimeFormat()).format(date));
			} catch (Exception e) {
				e.printStackTrace();
			}
		}

		PlayerRewardEvent event = new PlayerRewardEvent(this, user, rewardOptions);
		Bukkit.getPluginManager().callEvent(event);

		if (event.isCancelled()) {
			plugin.debug("Reward " + name + " was cancelled for " + user.getPlayerName());
			return;
		}

		if (rewardOptions.isCheckTimed()) {
			if (checkDelayed(user, rewardOptions.getPlaceholders())
					|| checkTimed(user, rewardOptions.getPlaceholders())) {
				return;
			}
		}

		if (!rewardOptions.isOnlineSet()) {
			rewardOptions.setOnline(user.isOnline());
		}

		for (RewardPlaceholderHandle handle : plugin.getRewardHandler().getPlaceholders()) {
			if (handle.isPreProcess()) {
				rewardOptions.addPlaceholder(handle.getKey(), handle.getValue(this, user));
			}
		}

		// Check requirements
		boolean allowOffline = false;
		boolean canGive = true;
		if (!rewardOptions.isIgnoreRequirements()) {
			for (RequirementInject inject : plugin.getRewardHandler().getInjectedRequirements()) {
				try {
					plugin.extraDebug(getRewardName() + ": Checking requirement " + inject.getPath() + ":"
							+ inject.getPriority());
					if (!inject.onRequirementRequest(this, user, getConfig().getConfigData(), rewardOptions)) {
						plugin.debug(getRewardName() + ": Requirement failed " + inject.getPath() + ":"
								+ inject.isAllowReattempt());
						canGive = false;
						if (!inject.isAllowReattempt()) {
							return;
						}
						allowOffline = true;
					}
				} catch (Exception e) {
					plugin.debug("Failed to check requirement " + inject.getPath());
					e.printStackTrace();
					canGive = false;
				}
			}
		}

		if (plugin.getOptions().isPauseRewards()) {
			checkRewardFile();
			preserveReplayState(rewardOptions);
			user.addOfflineRewards(this, rewardOptions.getPlaceholders(), rewardOptions);
			plugin.getLogger()
					.info("Rewards are paused, saving offline reward " + getRewardName() + ": " + user.getPlayerName());
			return;
		}

		if ((plugin.getOptions().isTreatVanishAsOffline() && user.isVanished())) {
			checkRewardFile();
			preserveReplayState(rewardOptions);
			user.addOfflineRewards(this, rewardOptions.getPlaceholders(), rewardOptions);
			plugin.getLogger()
					.info(getRewardName() + ": " + user.getPlayerName() + " is vanished, saving reward offline");
			return;
		}

		// save reward for offline
		if (((((!rewardOptions.isOnline() || rewardOptions.getServer() != null) && !user.isOnline()) || allowOffline)
				&& (!isForceOffline() && !rewardOptions.isForceOffline()))) {
			if (rewardOptions.isGiveOffline()) {
				checkRewardFile();
				preserveReplayState(rewardOptions);
				user.addOfflineRewards(this, rewardOptions.getPlaceholders(), rewardOptions);
				plugin.debug("Saving offline reward " + getRewardName() + " for " + user.getPlayerName());
			}
			return;
		}

		// give reward
		if (canGive || isForceOffline() || rewardOptions.isForceOffline()) {
			plugin.debug(name + ": Passed requirements, attempting to give to " + user.getPlayerName() + "/"
					+ user.getUUID());
			giveRewardUser(user, rewardOptions.getPlaceholders(), rewardOptions);
		}
	}

	/**
	 * Gives this reward and completes when an asynchronous injection chain has
	 * finished. This is used by nested reward injectors so a child reward cannot
	 * overtake later parent post-reward injections.
	 *
	 * <p>The established void API deliberately remains fire-and-forget. Callers
	 * that need ordering or durable replay semantics must use this method.</p>
	 *
	 * @param user receiving user
	 * @param rewardOptions reward options
	 * @return completion stage for the complete reward injection chain
	 */
	public CompletionStage<Void> giveRewardAsync(AdvancedCoreUser user, RewardOptions rewardOptions) {
		// A retained event options object can be used for a separate explicit dispatch.
		// Only the original legacy invocation may update its terminal observer capture.
		if (rewardOptions != null && !rewardOptions.claimLegacyFailureObserverCapture()) {
			rewardOptions = rewardOptions.withoutLegacyFailureObserverCapture();
		}
		boolean primaryThread = false;
		try {
			primaryThread = Bukkit.isPrimaryThread();
		} catch (IllegalStateException | NullPointerException ignored) {
			// Early bootstrap and unit tests may not have an installed Bukkit server.
		}
		if (!primaryThread) return giveRewardAsyncOffPrimary(user, rewardOptions);

		CompletableFuture<CompletionStage<Void>> handoff = new CompletableFuture<>();
		try {
			RewardOptions requestedOptions = rewardOptions;
			plugin.getBukkitScheduler().runTaskAsynchronously(plugin, () -> {
				CompletableFuture<Void> result = new CompletableFuture<>();
				// Claim before invoking reward code. A timed-out task that Bukkit later
				// runs must not produce side effects for a caller that already retries.
				if (!handoff.complete(result)) return;
				try {
					CompletionStage<Void> stage = giveRewardAsyncOffPrimary(user, requestedOptions);
					if (stage == null) {
						result.completeExceptionally(new IllegalStateException(
								"Reward dispatch returned no completion stage"));
						return;
					}
					stage.whenComplete((ignored, failure) -> {
						if (failure == null) result.complete(null);
						else result.completeExceptionally(failure);
					});
				} catch (Throwable failure) {
					result.completeExceptionally(failure);
				}
			});
		} catch (Throwable failure) {
			handoff.completeExceptionally(failure);
		}
		return handoff.orTimeout(getServerThreadDispatchTimeoutMillis(), TimeUnit.MILLISECONDS)
				.thenCompose(stage -> stage);
	}

	private CompletionStage<Void> giveRewardAsyncOffPrimary(AdvancedCoreUser user, RewardOptions rewardOptions) {
		if (!plugin.getOptions().isProcessRewards()) {
			plugin.debug("Processing rewards is disabled");
			if (isDurableReplay(rewardOptions)) {
				return CompletableFuture.failedFuture(
						new IllegalStateException("Reward processing was disabled before queued delivery"));
			}
			return CompletableFuture.completedFuture(null);
		}

		rewardOptions = rewardOptions == null ? new RewardOptions() : rewardOptions.copyForDispatch();
		if (!rewardOptions.getPlaceholders().containsKey("ExecDate")) {
			rewardOptions.addPlaceholder("ExecDate", "" + System.currentTimeMillis());
		}
		if (!rewardOptions.getPlaceholders().containsKey("date")) {
			try {
				LocalDateTime ldt = LocalDateTime.now();
				Date date = Date.from(ldt.atZone(ZoneId.systemDefault()).toInstant());
				rewardOptions.addPlaceholder("Date", "" + new SimpleDateFormat(
						plugin.getOptions().getFormatRewardTimeFormat()).format(date));
			} catch (Exception e) {
				return CompletableFuture.failedFuture(e);
			}
		}

		PlayerRewardEvent event = new PlayerRewardEvent(this, user, rewardOptions);
		Bukkit.getPluginManager().callEvent(event);
		rewardOptions.updateLegacyFailureObserverCapture();
		if (event.isCancelled()) {
			plugin.debug("Reward " + name + " was cancelled for " + user.getPlayerName());
			return CompletableFuture.completedFuture(null);
		}
		if (rewardOptions.isCheckTimed() && (checkDelayed(user, rewardOptions.getPlaceholders())
				|| checkTimed(user, rewardOptions.getPlaceholders()))) {
			return CompletableFuture.completedFuture(null);
		}
		RewardOptions stableOptions = rewardOptions;
		return requestOnServerThread(user, () -> CompletableFuture.completedFuture(
				captureLiveRewardDecision(user, stableOptions)))
				.thenCompose(snapshot -> continueOffServerThread(
						() -> evaluateLiveRewardDecision(user, stableOptions, snapshot)))
				.thenCompose(decision -> continueOffServerThread(
						() -> finishRewardAsync(user, stableOptions, decision)))
				.exceptionallyCompose(failure -> CompletableFuture.failedFuture(
						// A nested reward's won chance is in the shared state that its parent saves.
						stableOptions.getAsyncReplayCheckpointConsumer() != null
						&& hasApprovedReplayChance(stableOptions)
						? replayFailureWithSnapshot(stableOptions, failure) : failure));
	}

	/** Deterministic player-context check, invoked only on the owning scheduler. */
	public boolean checkPlayerEligibility(AdvancedCoreUser user, RewardOptions options) {
		if (bypassesPlayerEligibility(options) || !RewardEligibility.isConfigured(plugin, getConfig().getConfigData())) return true;
		RewardEligibility eligibility = plugin.getRewardHandler().getRewardEligibility();
		boolean allowed = eligibility.isEligible(getConfig().getConfigData(), user);
		if (!allowed && (options.isGiveOffline() || options.isTimedQueueReplay())) eligibility.deferred(user);
		return allowed;
	}

	private boolean bypassesPlayerEligibility(RewardOptions options) {
		return options.isIgnoreRequirements() || options.isForceOffline() || isForceOffline();
	}

	private static final class PlayerEligibilityDeferredException extends IllegalStateException {
		private static final long serialVersionUID = 1L;
		private PlayerEligibilityDeferredException() { super("Player reward context remains unavailable"); }
	}

	/** Internal cross-package signal: a player action must remain queued for eligibility. */
	public static RuntimeException playerEligibilityDeferred() {
		return new PlayerEligibilityDeferredException();
	}

	public static boolean isPlayerEligibilityDeferred(Throwable failure) {
		for (Throwable current = failure; current != null; current = current.getCause()) {
			if (current instanceof PlayerEligibilityDeferredException) return true;
		}
		return false;
	}

	private String chanceReplayKey(RewardOptions options) {
		String key = options.getAsyncReplayKey() == null ? getRewardName() : options.getAsyncReplayKey();
		return REPLAY_CHANCE_PREFIX + Base64.getUrlEncoder().withoutPadding()
				.encodeToString(key.getBytes(StandardCharsets.UTF_8));
	}

	private boolean hasApprovedReplayChance(RewardOptions options) {
		String key = chanceReplayKey(options);
		return "1".equals(options.getPlaceholders().get(key)) || (options.getAsyncReplayState() != null
				&& "1".equals(options.getAsyncReplayState().replayMetadata(key)));
	}

	/** Captures only live player state; no scripts, placeholders or custom providers run here. */
	private LiveRewardDecision captureLiveRewardDecision(AdvancedCoreUser user, RewardOptions options) {
		boolean liveOnline = options.isLivePlayerStateSet() ? options.isOnline() : user.isOnline();
		boolean vanished = plugin.getOptions().isTreatVanishAsOffline()
				&& (options.isLivePlayerStateSet() ? options.isLivePlayerVanished() : user.isVanished());
		if (!options.isLivePlayerStateSet()) options.captureLivePlayerState(liveOnline, vanished);
		boolean eligible = checkPlayerEligibility(user, options);
		boolean verifyOnline = !options.isOnline() || options.getServer() != null;
		return new LiveRewardDecision(eligible, !eligible, vanished, verifyOnline && !liveOnline, false, !eligible);
	}

	private CompletionStage<LiveRewardDecision> evaluateLiveRewardDecision(AdvancedCoreUser user,
			RewardOptions options, LiveRewardDecision snapshot) {
		for (RewardPlaceholderHandle handle : plugin.getRewardHandler().getPlaceholders()) {
			if (handle.isPreProcess()) options.addPlaceholder(handle.getKey(), handle.getValue(this, user));
		}
		CompletionStage<LiveRewardDecision> decision = CompletableFuture.completedFuture(snapshot);
		if (!options.isIgnoreRequirements()) {
			for (RequirementInject inject : plugin.getRewardHandler().getInjectedRequirements()) {
				decision = decision.thenCompose(current -> {
					if (current.terminalDenied() || ("Chance".equals(inject.getPath())
							&& hasApprovedReplayChance(options))) return CompletableFuture.completedFuture(current);
					return requestRequirementAsync(inject, user, options).handle((allowed, failure) -> {
						if (failure != null) {
							plugin.debug("Failed to check requirement " + inject.getPath());
							plugin.debug(failure);
							if (isDurableReplay(options)) throw new java.util.concurrent.CompletionException(
									new IllegalStateException("Failed to evaluate reward requirement " + inject.getPath(), failure));
							return new LiveRewardDecision(false, current.allowOffline(), current.vanished(),
									current.liveOffline(), false, current.playerEligibilityDenied());
						}
						if (!allowed) return new LiveRewardDecision(false, inject.isAllowReattempt() || current.allowOffline(),
								current.vanished(), current.liveOffline(), !inject.isAllowReattempt(),
								current.playerEligibilityDenied() || "GameModes".equals(inject.getPath()));
						if ("Chance".equals(inject.getPath())
								&& (isDurableReplay(options)
										|| RewardEligibility.isConfigured(plugin, getConfig().getConfigData()))) {
							String key = chanceReplayKey(options);
							options.addPlaceholder(key, "1");
							if (options.getAsyncReplayState() != null) options.getAsyncReplayState().recordReplayMetadata(key, "1");
						}
						return current;
					});
				});
			}
		}
		return decision;
	}

	private CompletionStage<Void> finishRewardAsync(AdvancedCoreUser user, RewardOptions rewardOptions,
			LiveRewardDecision decision) {
		if (decision.terminalDenied()) return CompletableFuture.completedFuture(null);
		if (decision.playerEligibilityDenied() && rewardOptions.isTimedQueueReplay()
				&& !isForceOffline() && !rewardOptions.isForceOffline()) {
			return CompletableFuture.failedFuture(playerEligibilityDeferred());
		}
		boolean vanished = decision.vanished();
		if (plugin.getOptions().isPauseRewards() || vanished) {
			return deferRewardWithoutBlockingOwner(user, rewardOptions);
		}
		if ((decision.liveOffline() || decision.allowOffline()) && !isForceOffline()
				&& !rewardOptions.isForceOffline()) {
			if (rewardOptions.isGiveOffline()) {
				return deferRewardWithoutBlockingOwner(user, rewardOptions);
			}
			return CompletableFuture.completedFuture(null);
		}
		if (decision.canGive() || isForceOffline() || rewardOptions.isForceOffline()) {
			plugin.debug(name + ": Passed requirements, attempting to give to " + user.getPlayerName() + "/"
					+ user.getUUID());
			return giveRewardUserAsync(user, rewardOptions.getPlaceholders(), rewardOptions);
		}
		return CompletableFuture.completedFuture(null);
	}

	private CompletionStage<Void> deferRewardWithoutBlockingOwner(AdvancedCoreUser user,
			RewardOptions rewardOptions) {
		if (rewardOptions.isTimedQueueReplay()
				|| (isDurableReplay(rewardOptions) && rewardOptions.getAsyncReplayCheckpointConsumer() == null)) {
			return deferRewardAsync(user, rewardOptions);
		}
		return continueOffServerThread(() -> {
			checkRewardFile();
			preserveReplayState(rewardOptions);
			return deferRewardAsync(user, rewardOptions);
		});
	}

	private record LiveRewardDecision(boolean canGive, boolean allowOffline, boolean vanished, boolean liveOffline,
			boolean terminalDenied, boolean playerEligibilityDenied) { }

	/** Resolve the live session globally, then evaluate native requirement state on its owner. */
	public <T> CompletionStage<T> evaluatePlayerRequirement(AdvancedCoreUser user,
			Function<Player, CompletionStage<T>> request) {
		return requestOnServerThread(plugin, user, request, getServerThreadDispatchTimeoutMillis(), null);
	}

	/** Await potentially blocking requirement-provider work on the existing reward worker. */
	public <T> CompletionStage<T> evaluateAsyncRequirement(Supplier<T> request) {
		return continueOffServerThread(() -> {
			if (!plugin.isEnabled()) return CompletableFuture.failedFuture(
					new IllegalStateException("Plugin disabled before reward requirement evaluation"));
			return CompletableFuture.completedFuture(request.get());
		});
	}

	private <T> CompletionStage<T> continueOffServerThread(Supplier<CompletionStage<T>> request) {
		CompletableFuture<CompletionStage<T>> handoff = new CompletableFuture<>();
		try {
			plugin.getBukkitScheduler().runTaskAsynchronously(plugin, () -> {
				CompletableFuture<T> result = new CompletableFuture<>();
				if (!handoff.complete(result)) return;
				try {
					CompletionStage<T> stage = request.get();
					if (stage == null) {
						result.completeExceptionally(
								new IllegalStateException("Reward continuation returned no completion stage"));
						return;
					}
					stage.whenComplete((value, failure) -> {
						if (failure == null) result.complete(value);
						else result.completeExceptionally(failure);
					});
				} catch (Throwable failure) {
					result.completeExceptionally(failure);
				}
			});
		} catch (Throwable failure) {
			handoff.completeExceptionally(failure);
		}
		return handoff.orTimeout(getServerThreadDispatchTimeoutMillis(), TimeUnit.MILLISECONDS)
				.thenCompose(stage -> stage);
	}

	private CompletionStage<Void> deferRewardAsync(AdvancedCoreUser user, RewardOptions rewardOptions) {
		if (rewardOptions.isTimedQueueReplay()) {
			return CompletableFuture.failedFuture(
					new IllegalStateException("Timed reward replay remains deferred in its original queue"));
		}
		if (isDurableReplay(rewardOptions) && rewardOptions.getAsyncReplayCheckpointConsumer() == null) {
			return CompletableFuture.failedFuture(new OfflineReplayDeferredException());
		}
		user.addOfflineRewards(this, rewardOptions.getPlaceholders(), rewardOptions);
		if (!isDurableReplay(rewardOptions) && RewardEligibility.isConfigured(plugin, getConfig().getConfigData())) {
			plugin.getRewardHandler().getRewardEligibility().queued(user);
		}
		return rewardOptions.getAsyncReplayCheckpointConsumer() == null
				? CompletableFuture.completedFuture(null)
				: CompletableFuture.failedFuture(new OfflineReplayDeferredException());
	}

	private RewardReplayFailure replayFailureWithSnapshot(RewardOptions options, Throwable cause) {
		RewardReplayFailure previous = findReplayFailure(cause);
		ReplayState state = previous == null ? replayStateFor(options) : previous.replayState;
		HashMap<String, String> snapshot = new HashMap<>(previous == null
				? options.getPlaceholders() : previous.getReplayPlaceholders());
		HashMap<String, String> optionMetadata = new HashMap<>();
		mergeReplayMetadata(optionMetadata, options.getPlaceholders());
		optionMetadata.forEach(snapshot::putIfAbsent);
		String key = options.getAsyncReplayKey() == null ? getRewardName() : options.getAsyncReplayKey();
		String queuedKey = state.replayPlaceholderKey(key, options.getAsyncReplayCheckpointConsumer() != null);
		if (queuedKey != null) snapshot.put("__AdvancedCoreAsyncReplayKey", queuedKey);
		return new RewardReplayFailure(state, snapshot, cause);
	}

	/**
	 * Give reward user.
	 *
	 * @param user          the user
	 * @param phs           placeholders
	 * @param rewardOptions rewardOptions
	 */
	public void giveRewardUser(AdvancedCoreUser user, HashMap<String, String> phs, RewardOptions rewardOptions) {
		RewardOptions effectiveOptions = rewardOptions == null ? new RewardOptions() : rewardOptions;
		if (requiresAwaitedDelivery(effectiveOptions)) {
			Consumer<Throwable> observer = effectiveOptions.getAsyncFailureObserver();
			giveRewardUserAsync(user, phs, effectiveOptions).exceptionally(failure -> {
				logRewardUserFailure(failure, observer);
				return null;
			});
			return;
		}

		HashMap<String, String> placeholders;
		try {
			placeholders = prepareRewardUser(user, phs);
		} catch (UserDataLoadingException loading) {
			// Nothing was given yet. The asynchronous path waits for the player's data.
			Consumer<Throwable> observer = effectiveOptions.getAsyncFailureObserver();
			giveRewardUserAsync(user, phs, effectiveOptions).exceptionally(failure -> {
				logRewardUserFailure(failure, observer);
				return null;
			});
			return;
		}
		if (placeholders == null) {
			return;
		}
		giveInjectedRewards(user, placeholders);
		plugin.debug("Gave " + user.getPlayerName() + " reward " + name);
	}

	/**
	 * Asynchronously gives a reward to a user when an injection opts into the
	 * asynchronous API. Player-dependent preparation is handed to the player's
	 * owning scheduler before the opted-in injection chain continues.
	 *
	 * @param user          receiving user
	 * @param phs           placeholders
	 * @param rewardOptions reward options (reserved for API symmetry)
	 * @return completion stage that completes after reward injections finish
	 */
	public CompletionStage<Void> giveRewardUserAsync(AdvancedCoreUser user, HashMap<String, String> phs,
			RewardOptions rewardOptions) {
		// This public API may hand preparation to the player's scheduler. Preserve the
		// caller's values before that boundary so a reused mutable map cannot alter a
		// queued reward or its durable replay checkpoint.
		HashMap<String, String> placeholders = phs == null ? new HashMap<>() : new HashMap<>(phs);
		RewardOptions deliveryOptions = rewardOptions.copyForDispatch();
		boolean outermost = startsReplay(deliveryOptions);
		ReplayState replayState = replayStateFor(deliveryOptions);
		deliveryOptions.setAsyncReplayState(replayState);
		List<RewardInject> orderedRewards = orderedInjectedRewards();
		String registryFingerprint = injectionRegistryFingerprint(orderedRewards);
		String replayKey = rewardOptions.getAsyncReplayKey();
		if (replayKey == null) {
			String parentKey = ACTIVE_REPLAY_KEY.get();
			replayKey = parentKey == null ? getRewardName() : parentKey + "/" + getRewardName();
		}
		if (!replayState.matchesRegistryFingerprint(registryFingerprint)) {
			return CompletableFuture.failedFuture(new IncompatibleReplayCheckpointException(replayKey));
		}
		String occurrenceId = rewardOptions.getAsyncReplayOccurrenceId();
		if (occurrenceId == null || occurrenceId.isEmpty()) {
			occurrenceId = ACTIVE_REPLAY_OCCURRENCE_ID.get();
			// A pre-occurrence persisted entry cannot safely survive an ambiguous
			// side effect, so leave it on the legacy compatibility path rather than
			// inventing a different id for each retry.
			if (occurrenceId == null && rewardOptions.getAsyncReplayCheckpointConsumer() == null) {
				occurrenceId = UUID.randomUUID().toString();
			}
		}
		final String stableReplayKey = replayKey;
		final String stableOccurrenceId = occurrenceId;
		deliveryOptions.setAsyncReplayOccurrenceId(stableOccurrenceId);
		deliveryOptions.setAsyncReplayKey(stableReplayKey);
		String queuedReplayKey = replayState.replayPlaceholderKey(stableReplayKey,
				deliveryOptions.getAsyncReplayCheckpointConsumer() != null);
		if (queuedReplayKey != null) {
			deliveryOptions.addPlaceholder("__AdvancedCoreAsyncReplayKey", queuedReplayKey);
			placeholders.put("__AdvancedCoreAsyncReplayKey", queuedReplayKey);
		}
		CompletionStage<Void> given = requestOnServerThread(user,
				() -> prepareAndGiveRewardUserAsync(user, placeholders, deliveryOptions, replayState, stableReplayKey,
						stableOccurrenceId, registryFingerprint, !orderedRewards.isEmpty(), USER_DATA_LOAD_ATTEMPTS));
		// Before the deferral below, so a reward that moved to the queue is not reported as failed.
		if (outermost) given = replayState.reportCommandFailure(given, placeholders);
		return given.exceptionallyCompose(failure -> {
					if (!isPlayerEligibilityDeferred(failure)) return CompletableFuture.failedFuture(failure);
					RewardReplayFailure replayFailure = findReplayFailure(failure);
					if (replayFailure != null) deliveryOptions.withPlaceHolder(replayFailure.getReplayPlaceholders());
					if (!deliveryOptions.isGiveOffline() && !deliveryOptions.isTimedQueueReplay()) {
						return CompletableFuture.completedFuture(null);
					}
					// A restored durable occurrence still needs a future eligibility wake-up.
					// Retirement can defer it without reaching another live mode check.
					plugin.getRewardHandler().getRewardEligibility().queued(user);
					if (deliveryOptions.isTimedQueueReplay()) return CompletableFuture.failedFuture(failure);
					return deferRewardWithoutBlockingOwner(user, deliveryOptions);
				});
	}

	private CompletionStage<Void> prepareAndGiveRewardUserAsync(AdvancedCoreUser user, HashMap<String, String> phs,
			RewardOptions rewardOptions, ReplayState replayState, String replayKey, String occurrenceId,
			String registryFingerprint, boolean hasInjections, int loadAttempts) {
		final HashMap<String, String> placeholders;
		try {
			placeholders = prepareRewardUser(user, phs);
		} catch (UserDataLoadingException loading) {
			// Only placeholders were read so far, so preparing again cannot repeat an effect.
			if (loadAttempts <= 0) return CompletableFuture.failedFuture(loading);
			return loadUserData(user).thenCompose(ignored -> requestOnServerThread(user,
					() -> prepareAndGiveRewardUserAsync(user, phs, rewardOptions, replayState, replayKey,
							occurrenceId, registryFingerprint, hasInjections, loadAttempts - 1)));
		} catch (Throwable throwable) {
			return CompletableFuture.failedFuture(throwable);
		}
		if (placeholders == null) {
			IllegalStateException unavailable =
					new IllegalStateException("Player became unavailable before asynchronous reward delivery");
			if (!hasInjections) return CompletableFuture.failedFuture(unavailable);
			replayState.setRegistryFingerprint(replayKey, registryFingerprint);
			return CompletableFuture.failedFuture(new RewardReplayFailure(replayState,
					phs == null ? new HashMap<>() : phs, unavailable));
		}
		return giveInjectedRewardsAsync(user, placeholders, rewardOptions.getCompletedAsyncInjections(), replayState,
				replayKey, occurrenceId, rewardOptions)
				.thenRun(() -> plugin.debug("Gave " + user.getPlayerName() + " reward " + name));
	}

	/** Loads the player's data on the storage worker, never on the server thread. */
	private CompletionStage<Void> loadUserData(AdvancedCoreUser user) {
		CompletableFuture<Void> loaded = new CompletableFuture<>();
		try {
			plugin.getUserManager().getDataManager().getTimer().execute(() -> {
				try {
					user.cache();
					loaded.complete(null);
				} catch (Throwable failure) {
					loaded.completeExceptionally(failure);
				}
			});
		} catch (RuntimeException rejected) {
			loaded.completeExceptionally(rejected);
		}
		// Shutdown can discard a queued load. After the timeout a late load cannot continue the reward.
		return loaded.orTimeout(getServerThreadDispatchTimeoutMillis(), TimeUnit.MILLISECONDS);
	}

	private static boolean hasPersistedReplayCheckpoint(RewardOptions options) {
		return options.isLegacyAsyncReplayCheckpoint() || options.getCompletedAsyncInjections() > 0
				|| !options.getAsyncReplayProgress().isEmpty() || !options.getAsyncReplayRegistryFingerprints().isEmpty()
				|| (options.getAsyncReplayState() != null && options.getAsyncReplayState().hasPersistedCheckpoint());
	}

	private boolean requiresAwaitedDelivery(RewardOptions options) {
		return RewardEligibility.isConfigured(plugin, getConfig().getConfigData())
				|| options.getAsyncReplayCheckpointConsumer() != null || hasAsyncRewardInjection()
				|| hasPersistedReplayCheckpoint(options);
	}

	private HashMap<String, String> prepareRewardUser(AdvancedCoreUser user, HashMap<String, String> phs) {

		Player player = user.getPlayer();
		if (player == null) {
			String playerName = user.getPlayerName();
			if (playerName != null && !playerName.isBlank()) player = Bukkit.getPlayer(playerName);
		}
		if (player != null || isForceOffline()) {

			// placeholders
			if (phs == null) {
				phs = new HashMap<>();
			}
			final String playerName = user.getPlayerName();
			phs.put("player", playerName);
			if (player != null) {
				phs.put("displayname", player.getDisplayName());
			}
			phs.put("@p", playerName);
			LocalDateTime ldt = LocalDateTime.now();
			Date date = Date.from(ldt.atZone(ZoneId.systemDefault()).toInstant());
			phs.put("CurrentDate", "" + new SimpleDateFormat("EEE, d MMM yyyy HH:mm").format(date));
			phs.put("uuid", user.getUUID());

			for (RewardPlaceholderHandle handle : plugin.getRewardHandler().getPlaceholders()) {
				if (!handle.isPreProcess()) {
					phs.put(handle.getKey(), handle.getValue(this, user));
				}
			}

			return new HashMap<>(phs);
		} else {
			plugin.debug(getRewardName() + ": Player == null & forceoffline false, player: " + user.getPlayerName()
					+ "/" + user.getUUID());
			return null;
		}
	}

	private void logRewardUserFailure(Throwable failure, Consumer<Throwable> observer) {
		if (observer != null) {
			try {
				observer.accept(failure);
			} catch (Throwable ignored) {
				// Best-effort diagnostics must not suppress or replace the original failure.
			}
		}
		if (plugin.getLogger() != null) {
			plugin.getLogger().log(Level.WARNING, "Failed to give reward " + getRewardName(), failure);
		} else {
			failure.printStackTrace();
		}
	}

	/**
	 * Load.
	 *
	 * @param folder the folder
	 * @param reward the reward
	 */
	public void load(File folder, String reward) {
		name = reward;
		if (folder.isDirectory()) {
			file = new File(folder, reward + ".yml");
		} else {
			file = folder;
		}
		config = new RewardFileData(this, folder);
		loadValues();
	}

	public void load(String name, ConfigurationSection section) {
		config = new RewardFileData(this, section);
		this.name = name;
		loadValues();
	}

	public void loadValues() {
		forceOffline = getConfig().getForceOffline();

		setDelayEnabled(getConfig().getDelayedEnabled());
		if (delayEnabled) {
			setDelayHours(getConfig().getDelayedHours());
			setDelayMinutes(getConfig().getDelayedMinutes());
			setDelaySeconds(getConfig().getDelayedSeconds());
			setDelayMilliSeconds(getConfig().getDelayedMilliSeconds());
		}

		setTimedEnabled(getConfig().getTimedEnabled());
		if (timedEnabled) {
			setTimedHour(getConfig().getTimedHour());
			setTimedMinute(getConfig().getTimedMinute());
		}

		new AnnotationHandler().load(getConfig().getConfigData(), this);
	}

	public Reward needsRewardFile(boolean value) {
		needsRewardFile = value;
		return this;
	}

	@SuppressWarnings("deprecation")
	private void setRewardFile() {
		Reward reward = plugin.getRewardHandler().getRewardLoader().getSnapshotTarget(name);
		ConfigurationSection section = getConfig().getConfigData();
		reward.getConfig().setData(section);
		reward.getConfig().getFileData().options()
				.header("Directly defined reward file. WRONG PLACE TO EDIT THIS! DO NOT EDIT");
		reward.getConfig().setDirectlyDefinedReward(true);
		reward.getConfig().save(reward.getConfig().getFileData());
		// Set even if the save failed: an unreadable snapshot keeps the queued reward for a later replay,
		// while a normal reference would resolve to an empty reward and count as given.
		generatedSnapshotCreated = true;
	}

	public void validate() {
		if (getName().equalsIgnoreCase("examplebasic") || getName().equalsIgnoreCase("exampleadvanced")) {
			return;
		}
		plugin.getRewardHandler().getRewardValidator().checkCommands(getRewardName(), getConfig().getConfigData());
		for (RequirementInject inject : plugin.getRewardHandler().getInjectedRequirements()) {
			inject.validate(this, getConfig().getConfigData());
		}
		for (RewardInject inject : plugin.getRewardHandler().getInjectedRewards()) {
			inject.validate(this, getConfig().getConfigData());
		}
		for (String str : getConfig().getConfigData().getKeys(false)) {
			boolean valid = false;
			for (RequirementInject inject : plugin.getRewardHandler().getInjectedRequirements()) {
				if (inject.hasValidator()) {
					if (inject.getValidate().isValid(inject, str)) {
						valid = true;
					}
				} else if (inject.getPath().startsWith(str)) {
					valid = true;
				}
			}
			for (RewardInject inject : plugin.getRewardHandler().getInjectedRewards()) {
				if (inject.isAlwaysValid()) {
					valid = true;
				} else {
					if (inject.hasValidator()) {
						if (inject.getValidate().isValid(inject, str)) {
							valid = true;
						}
					} else if (inject.getPath().startsWith(str)) {
						valid = true;
					}
				}
			}
			if (plugin.getRewardHandler().getValidPaths().contains(str)) {
				valid = true;
			}
			if (!valid) {
				plugin.getLogger().warning(str + " possibly not valid in reward " + getRewardName());
			}
		}
	}

}
