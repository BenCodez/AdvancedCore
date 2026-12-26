package com.bencodez.advancedcore;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

import com.bencodez.advancedcore.api.user.userstorage.mysql.MySQL;

/** One startup generation. Only the worker opens storage. The platform owner admits it or cancels it. */
final class SqlStartupRecovery {
    private final ScheduledExecutorService worker;
    private final Consumer<Runnable> dispatch;
    private final Supplier<MySQL> open;
    private final Consumer<MySQL> install;
    private final Runnable disable;
    private final Logger logger;
    private final List<Integer> delays;
    private final int maxRetries;
    private final boolean logRecovery;
    private int retries;
    private boolean dispatchWarning;
    private ScheduledFuture<?> scheduled;
    private MySQL pending;
    private boolean closed;

    SqlStartupRecovery(ConfigurationSection settings, ScheduledExecutorService worker, Consumer<Runnable> dispatch,
            Supplier<MySQL> open, Consumer<MySQL> install, Runnable disable, Logger logger) {
        this.worker = worker;
        this.dispatch = dispatch;
        this.open = open;
        this.install = install;
        this.disable = disable;
        this.logger = logger;
        List<?> configured = settings.getList("RetryDelays", List.of(5, 10, 30, 60, 300));
        if (configured.isEmpty() || configured.stream().anyMatch(value -> !(value instanceof Integer seconds) || seconds < 1))
            throw new IllegalArgumentException("Database.AutoReconnect.RetryDelays requires positive integer seconds");
        delays = configured.stream().map(Integer.class::cast).toList();
        if (!(settings.get("MaxRetries", -1) instanceof Integer limit) || limit < -1)
            throw new IllegalArgumentException("Database.AutoReconnect.MaxRetries must be -1 or a nonnegative integer");
        maxRetries = limit;
        logRecovery = settings.getBoolean("LogRecovery", true);
    }

    synchronized void start() {
        if (closed || scheduled != null) throw new IllegalStateException("SQL startup already started");
        scheduled = worker.schedule(this::attempt, 0, TimeUnit.SECONDS);
    }

    private void attempt() {
        synchronized (this) { if (closed) return; }
        MySQL candidate;
        try {
            candidate = open.get();
        } catch (RuntimeException | LinkageError failure) {
            handoff(() -> rejected(failure));
            return;
        }
        synchronized (this) {
            if (!closed) {
                pending = candidate;
                candidate = null;
            }
        }
        if (candidate != null) candidate.close();
        else handoff(this::publish);
    }

    private void handoff(Runnable action) {
        synchronized (this) { if (closed) return; }
        try {
            dispatch.accept(action);
        } catch (RuntimeException rejected) {
            // Retain this result, never start a second pool because the platform was busy.
            synchronized (this) {
                if (closed) return;
                try {
                    scheduled = worker.schedule(() -> handoff(action), 1, TimeUnit.SECONDS);
                    if (!dispatchWarning) {
                        dispatchWarning = true;
                        logger.warning("Platform scheduler unavailable. Retrying SQL startup handoff.");
                    }
                    return;
                } catch (java.util.concurrent.RejectedExecutionException stopped) {
                    // The lifecycle worker is already retiring.
                }
            }
            // Already on the worker. Disable may have claimed the pool first.
            MySQL abandoned = cancelAndTakePending();
            if (abandoned != null) abandoned.close();
        }
    }

    // Keep credentials and JDBC URLs from driver messages out of startup diagnostics.
    private static String reason(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null) root = root.getCause();
        return root instanceof SQLException sql ? "SQL error " + sql.getErrorCode() : root.getClass().getSimpleName();
    }

    // Platform callbacks and plugin disable are serialized by the server.
    private void rejected(Throwable failure) {
        synchronized (this) {
            if (closed) return;
            if ((maxRetries < 0 || retries < maxRetries) && retryable(failure)) {
                int seconds = delays.get(Math.min(retries, delays.size() - 1));
                try {
                    scheduled = worker.schedule(this::attempt, seconds, TimeUnit.SECONDS);
                    retries++;
                    logger.warning("SQL user storage unavailable (" + reason(failure) + "). Startup paused, retrying in " + seconds + "s.");
                    return;
                } catch (java.util.concurrent.RejectedExecutionException stopped) {
                    // No retry owner remains. Fail closed below.
                }
            }
            closed = true;
        }
        logger.severe("SQL user storage startup failed (" + reason(failure) + ") after " + retries
                + " retries. Check database access and configuration. Disabling plugin.");
        disable.run();
    }

    private void publish() {
        MySQL ready;
        synchronized (this) {
            if (closed) return;
            closed = true;
            ready = pending;
            pending = null;
        }
        install.accept(ready);
        if (retries > 0 && logRecovery) logger.info("SQL user storage recovered after " + retries + " retries.");
    }

    /** Fence stale owner callbacks immediately. JDBC cleanup belongs to the retirement worker. */
    synchronized MySQL cancelAndTakePending() {
        closed = true;
        if (scheduled != null) scheduled.cancel(false);
        MySQL abandoned = pending;
        pending = null;
        return abandoned;
    }

    static boolean retryable(Throwable failure) {
        boolean temporary = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ClassNotFoundException || cause instanceof LinkageError
                    || cause instanceof javax.net.ssl.SSLHandshakeException) return false;
            if (cause instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (sql.getErrorCode() == 1045 || sql.getErrorCode() == 1044 || sql.getErrorCode() == 1049
                        || state != null && state.startsWith("28")) return false;
                if (sql.getErrorCode() == 1040 || sql instanceof SQLTransientConnectionException
                        || sql instanceof java.sql.SQLTimeoutException
                        || "08S01".equals(state) || "08001".equals(state) || "08006".equals(state)) temporary = true;
            }
            if (cause instanceof ConnectException || cause instanceof SocketTimeoutException) temporary = true;
        }
        return temporary;
    }
}
