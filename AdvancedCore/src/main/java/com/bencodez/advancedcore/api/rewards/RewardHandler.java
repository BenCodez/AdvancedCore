package com.bencodez.advancedcore.api.rewards;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.bukkit.configuration.Configuration;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.rewards.injected.RewardInject;
import com.bencodez.advancedcore.api.rewards.injectedrequirement.RequirementInject;
import com.bencodez.advancedcore.api.user.AdvancedCoreUser;
import com.bencodez.advancedcore.api.user.PersistedQueueReference;
import com.bencodez.advancedcore.command.gui.RewardEditGUI;

import lombok.Getter;

/**
 * Public reward facade. Specialized reward state and service responsibilities are
 * delegated to focused classes while this class preserves the existing API.
 */
public class RewardHandler {

    @Getter
    private final RewardRegistry rewardRegistry;
    @Getter
    private final RewardLoader rewardLoader;
    @Getter
    private final RewardValidator rewardValidator;
    @Getter
    private final SubRewardResolver subRewardResolver;
    @Getter
    private final RewardInjectionRegistry rewardInjectionRegistry;
    @Getter
    private final RewardExecutor rewardExecutor;
    @Getter
    private final RewardEligibility rewardEligibility;

    AdvancedCorePlugin plugin;

    private final Object replayAdmissionLock = new Object();
    private final CompletableFuture<Void> replayChecksDrained = new CompletableFuture<>();
    private boolean replayAdmissionClosed;
    private int activeReplayChecks;

    /**
     * Admit the synchronous claim/registration part of a persisted queue check.
     * Closing its token means every async replay tail has been registered, not
     * that its reward or durable acknowledgement has completed.
     */
    public PersistedReplayCheck admitPersistedReplayCheck() {
        synchronized (replayAdmissionLock) {
            if (replayAdmissionClosed) return null;
            activeReplayChecks++;
            return new PersistedReplayCheck();
        }
    }

    public final class PersistedReplayCheck implements AutoCloseable {
        private boolean closed;
        private PersistedReplayCheck() { }
        @Override public void close() {
            boolean drained;
            synchronized (replayAdmissionLock) {
                if (closed) return;
                closed = true;
                drained = --activeReplayChecks == 0 && replayAdmissionClosed;
            }
            // Completion callbacks may enter the manager. Never run them while
            // holding the admission lock or doing blocking storage work.
            if (drained) replayChecksDrained.complete(null);
        }
    }

    private GivenTimedRewards givenTimedRewards;
    /** Login timers still waiting, so a player who reconnects does not add more. */
    private final Set<String> resumedChecks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final CompletableFuture<Void> delayedTimerTermination = new CompletableFuture<>();
    private final CompletionStage<Void> delayedTimerRetirement = delayedTimerTermination.minimalCompletionStage();
    @Getter
    private ScheduledExecutorService delayedTimer = new ScheduledThreadPoolExecutor(1,
            com.bencodez.advancedcore.core.runtime.AdvancedCoreRuntime.daemonThreads("AdvancedCore-DelayedRewards")) {
        @Override protected void terminated() {
            try { writeGivenTimedRewards(); }
            finally { delayedTimerTermination.complete(null); }
        }
    };

    public RewardHandler(AdvancedCorePlugin plugin) {
        this.plugin = plugin;
        rewardRegistry = new RewardRegistry(plugin);
        rewardInjectionRegistry = new RewardInjectionRegistry(this, plugin);
        rewardValidator = new RewardValidator(this, plugin);
        subRewardResolver = new SubRewardResolver(this, plugin);
        rewardLoader = new RewardLoader(this, plugin);
        rewardExecutor = new RewardExecutor(this, plugin);
        rewardEligibility = new RewardEligibility(plugin, this);
    }

    public void addDirectlyDefined(DirectlyDefinedReward directlyDefinedReward) {
        rewardRegistry.addDirectlyDefined(directlyDefinedReward);
    }

    public void addInjectedRequirements(RequirementInject inject) {
        rewardInjectionRegistry.addInjectedRequirement(inject);
    }

    public void addInjectedReward(RewardInject inject) {
        rewardInjectionRegistry.addInjectedReward(inject);
    }

    public void addPlaceholder(RewardPlaceholderHandle handle) {
        rewardInjectionRegistry.addPlaceholder(handle);
    }

    public void addRewardFolder(File file) {
        rewardLoader.addRewardFolder(file);
    }

    public void addRewardFolder(File file, boolean load, boolean create) {
        rewardLoader.addRewardFolder(file, load, create);
    }

    public void addSubDirectlyDefined(SubDirectlyDefinedReward subDirectlyDefinedReward) {
        rewardRegistry.addSubDirectlyDefined(subDirectlyDefinedReward);
    }

    public void addValidPath(String path) {
        rewardValidator.addValidPath(path);
    }

    public void checkDirectlyDefinedRewardFiles() {
        rewardValidator.checkDirectlyDefinedRewardFiles();
    }

    public void checkDirectlyDefined() {
        rewardLoader.checkDirectlyDefined();
    }

    public void checkSubRewards() {
        synchronized (rewardRegistry) {
            subRewardResolver.checkSubRewards();
        }
    }

    public void checkSubRewards(DefinedReward direct) {
        synchronized (rewardRegistry) {
            subRewardResolver.checkSubRewards(direct);
        }
    }

    public File getDefaultFolder() {
        return rewardLoader.getDefaultFolder();
    }

    public DirectlyDefinedReward getDirectlyDefined(String path) {
        return rewardRegistry.getDirectlyDefined(path);
    }

    public CopyOnWriteArrayList<DirectlyDefinedReward> getDirectlyDefinedRewards() {
        return rewardRegistry.getDirectlyDefinedRewards();
    }

    public CopyOnWriteArrayList<RequirementInject> getInjectedRequirements() {
        return rewardInjectionRegistry.getInjectedRequirements();
    }

    public CopyOnWriteArrayList<RewardInject> getInjectedRewards() {
        return rewardInjectionRegistry.getInjectedRewards();
    }

    public CopyOnWriteArrayList<RewardPlaceholderHandle> getPlaceholders() {
        return rewardInjectionRegistry.getPlaceholders();
    }

    public Reward getReward(ConfigurationSection data, String path, RewardOptions rewardOptions) {
        return rewardExecutor.getReward(data, path, rewardOptions);
    }

    public Reward getReward(String reward) {
        return rewardRegistry.getReward(reward);
    }

    public Reward getRewardDirectlyDefined(String reward) {
        return rewardLoader.getRewardDirectlyDefined(reward);
    }

    public Reward getQueuedGeneratedReward(String reward, String userUuid) {
        return rewardLoader.getQueuedGeneratedReward(reward, userUuid);
    }

    public ArrayList<String> getRewardFiles(File folder) {
        return rewardLoader.getRewardFiles(folder);
    }

    public ArrayList<String> getRewardNames(File file) {
        return rewardLoader.getRewardNames(file);
    }

    public List<Reward> getRewards() {
        return rewardRegistry.getRewards();
    }

    public SubDirectlyDefinedReward getSubDirectlyDefined(String path) {
        return rewardRegistry.getSubDirectlyDefined(path);
    }

    public CopyOnWriteArrayList<SubDirectlyDefinedReward> getSubDirectlyDefinedRewards() {
        return rewardRegistry.getSubDirectlyDefinedRewards();
    }

    public Set<String> getValidPaths() {
        return rewardValidator.getValidPaths();
    }

    public void setValidPaths(Set<String> validPaths) {
        rewardValidator.setValidPaths(validPaths);
    }

    public void giveChoicesReward(Reward mainReward, AdvancedCoreUser user, String choice) {
        rewardExecutor.giveChoicesReward(mainReward, user, choice);
    }

    public void giveReward(AdvancedCoreUser user, ConfigurationSection data, String path, RewardOptions rewardOptions) {
        rewardExecutor.giveReward(user, data, path, rewardOptions);
    }

    public CompletionStage<Void> giveRewardAsync(AdvancedCoreUser user, ConfigurationSection data, String path,
            RewardOptions rewardOptions) {
        return rewardExecutor.giveRewardAsync(user, data, path, rewardOptions);
    }

    public void giveReward(AdvancedCoreUser user, Reward reward, RewardOptions rewardOptions) {
        rewardExecutor.giveReward(user, reward, rewardOptions);
    }

    public CompletionStage<Void> giveRewardAsync(AdvancedCoreUser user, Reward reward, RewardOptions rewardOptions) {
        return rewardExecutor.giveRewardAsync(user, reward, rewardOptions);
    }

    public void giveReward(AdvancedCoreUser user, String reward, RewardOptions rewardOptions) {
        rewardExecutor.giveReward(user, reward, rewardOptions);
    }

    public CompletionStage<Void> giveRewardAsync(AdvancedCoreUser user, String reward, RewardOptions rewardOptions) {
        return rewardExecutor.giveRewardAsync(user, reward, rewardOptions);
    }

    public void givePersistedQueueReward(AdvancedCoreUser user, PersistedQueueReference rewardReference,
            RewardOptions rewardOptions) {
        if (rewardReference == null) {
            return;
        }
        rewardExecutor.givePersistedQueueReward(user, rewardReference.getReference(), rewardOptions);
    }

    public CompletionStage<Void> givePersistedQueueRewardAsync(AdvancedCoreUser user,
            PersistedQueueReference rewardReference, RewardOptions rewardOptions) {
        if (rewardReference == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
        return rewardExecutor.givePersistedQueueRewardAsync(user, rewardReference.getReference(), rewardOptions);
    }

    public boolean hasDirectRewardHandle(String reward) {
        return rewardRegistry.hasDirectRewardHandle(reward);
    }

    public boolean hasRewards(FileConfiguration data, String path) {
        return rewardValidator.hasRewards(data, path);
    }

    public void loadInjectedRequirements() {
        rewardInjectionRegistry.loadInjectedRequirements();
    }

    public void loadInjectedRewards() {
        rewardInjectionRegistry.loadInjectedRewards();
    }

    public void loadRewards() {
        synchronized (rewardRegistry) {
            rewardLoader.loadRewards();
        }
    }

    public void openSubReward(Player player, String path, RewardEditData reward) {
        if (!reward.getData().contains(path)) {
            reward.createSection(path);
        }
        RewardEditGUI.getInstance().openRewardGUI(player, new RewardEditData(new DirectlyDefinedReward(path) {
            @Override
            public void createSection(String path) {
                reward.createSection(path);
            }

            @Override
            public ConfigurationSection getFileData() {
                return reward.getData();
            }

            @Override
            public void save() {
                reward.save();
            }

            @Override
            public void setData(String path, Object value) {
                reward.setValue(path, value);
            }
        }, reward), reward.getName() + "." + path);
    }

    public boolean rewardExist(String reward) {
        return rewardRegistry.rewardExist(reward);
    }

    public void setDefaultFolder(File defaultFolder) {
        rewardLoader.setDefaultFolder(defaultFolder);
    }

    public void setupExample() {
        rewardLoader.setupExample();
    }

    public void shutdown() {
        shutdown(10, TimeUnit.SECONDS);
    }

    /**
     * Close delayed-task and persisted-replay admission without blocking.
     * Completion means the actual worker and admitted synchronous replay checks
     * have exited, including tasks that ignored interruption.
     * Persisted replay callbacks can outlive that worker; the storage lifecycle
     * separately drains their existing per-user replay tails before retiring.
     */
    public CompletionStage<Void> beginShutdown() {
        boolean drained;
        synchronized (replayAdmissionLock) {
            replayAdmissionClosed = true;
            drained = activeReplayChecks == 0;
        }
        rewardEligibility.close();
        if (drained) replayChecksDrained.complete(null);
        delayedTimer.shutdown();
        return CompletableFuture.allOf(delayedTimerRetirement.toCompletableFuture(), replayChecksDrained)
                .minimalCompletionStage();
    }

    /** Lifecycle callers share their remaining disable budget; legacy shutdown keeps its ten-second grace. */
    public void shutdown(long timeout, TimeUnit unit) {
        java.util.Objects.requireNonNull(unit, "unit");
        beginShutdown();
        try {
            if (timeout > 0) delayedTimer.awaitTermination(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            delayedTimer.shutdownNow();
            writeGivenTimedRewards();
        }
    }

    public void sortInjectedRequirements() {
        rewardInjectionRegistry.sortInjectedRequirements();
    }

    public void sortInjectedRewards() {
        rewardInjectionRegistry.sortInjectedRewards();
    }

    /**
     * Timed rewards are restored when their player joins.
     *
     * @deprecated does nothing; see {@link AdvancedCoreUser#resumeTimedRewards()}
     */
    @Deprecated
    public void startup() {
    }

    private synchronized GivenTimedRewards givenTimedRewards() {
        if (givenTimedRewards == null) {
            givenTimedRewards = new GivenTimedRewards(
                    plugin.getDataFolder().toPath().resolve("GivenTimedRewards.txt"), plugin.getLogger());
        }
        return givenTimedRewards;
    }

    /** Shutdown can drop a queued write, so both ways to shut down finish it here. */
    private void writeGivenTimedRewards() {
        GivenTimedRewards given;
        synchronized (this) { given = givenTimedRewards; }
        if (given != null) given.write();
    }

    /** Remembers for 30 days, also over restarts, that this server gave a timed reward. */
    public void rememberGivenTimedReward(String occurrence) {
        GivenTimedRewards given = givenTimedRewards();
        given.add(occurrence);
        try {
            getDelayedTimer().execute(given::write);
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            given.write(); // Only while the plugin is disabling.
        }
    }

    public boolean wasTimedRewardGiven(String occurrence) { return givenTimedRewards().contains(occurrence); }

    /** Schedules a login's timed reward check unless an earlier login's check with this key is still waiting. */
    public void scheduleResumedCheck(String key, Runnable check, long delayMillis) {
        if (!resumedChecks.add(key)) return;
        try {
            getDelayedTimer().schedule(() -> {
                resumedChecks.remove(key);
                check.run();
            }, delayMillis, TimeUnit.MILLISECONDS);
        } catch (RuntimeException rejected) {
            resumedChecks.remove(key);
            throw rejected;
        }
    }

    public void updateReward(Configuration data, String path, RewardOptions rewardOptions) {
        rewardExecutor.updateReward(data, path, rewardOptions);
    }

    public void updateReward(Reward reward) {
        rewardRegistry.updateReward(reward);
    }
}
