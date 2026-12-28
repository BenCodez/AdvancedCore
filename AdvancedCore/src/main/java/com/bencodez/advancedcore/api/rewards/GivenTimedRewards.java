package com.bencodez.advancedcore.api.rewards;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Timed rewards this server gave in the last 30 days. Another server that shares the
 * database can write its old copy of one back, also after this server restarted.
 *
 * <p>One line per reward is appended. A line that is missing never costs a player a
 * reward, it only removes this protection.
 */
final class GivenTimedRewards {
	private static final long KEPT_MILLIS = TimeUnit.DAYS.toMillis(30);

	private final Path file;
	private final Logger logger;
	/** Occurrence to the time it was given, oldest first. */
	private final Map<String, Long> given = new LinkedHashMap<>();
	private final StringBuilder unwritten = new StringBuilder();
	private final Object fileLock = new Object();
	private volatile boolean failureReported;

	GivenTimedRewards(Path file, Logger logger) {
		this.file = file;
		this.logger = logger;
		try {
			if (Files.exists(file)) {
				for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) read(line);
				forgetOld();
				rewrite();
			}
		} catch (IOException | RuntimeException failure) {
			report(failure);
		}
	}

	/** Only changes memory, because rewards can finish on the server thread. {@link #write()} saves it. */
	synchronized void add(String occurrence) {
		long now = System.currentTimeMillis();
		if (given.putIfAbsent(occurrence, now) != null) return;
		forgetOld();
		unwritten.append(now).append(' ').append(occurrence).append('\n');
	}

	/** Appends what was added since the last call, without making {@link #add} wait for the disk. */
	void write() {
		synchronized (fileLock) {
			String lines;
			synchronized (this) {
				if (unwritten.isEmpty()) return;
				lines = unwritten.toString();
				unwritten.setLength(0);
			}
			try {
				Files.createDirectories(file.getParent());
				Files.writeString(file, lines, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
						StandardOpenOption.APPEND);
			} catch (IOException | RuntimeException failure) {
				// Kept for the next write. The new line ends a line this one may have left unfinished.
				synchronized (this) { unwritten.insert(0, "\n" + lines); }
				report(failure);
			}
		}
	}

	synchronized boolean contains(String occurrence) {
		return given.containsKey(occurrence);
	}

	private void read(String line) {
		String[] parts = line.split(" ", 2);
		try {
			// A crash can leave a line unfinished, so only complete ids count.
			if (parts.length == 2 && UUID.fromString(parts[1]).toString().equals(parts[1])) {
				given.put(parts[1], Long.parseLong(parts[0]));
			}
		} catch (IllegalArgumentException unfinished) {
			// Skipped, see above.
		}
	}

	private void forgetOld() {
		long oldest = System.currentTimeMillis() - KEPT_MILLIS;
		Iterator<Entry<String, Long>> entries = given.entrySet().iterator();
		while (entries.hasNext() && entries.next().getValue() < oldest) entries.remove();
	}

	private void rewrite() throws IOException {
		StringBuilder content = new StringBuilder();
		given.forEach((occurrence, time) -> content.append(time).append(' ').append(occurrence).append('\n'));
		Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
		Files.writeString(temporary, content, StandardCharsets.UTF_8);
		try {
			Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} catch (AtomicMoveNotSupportedException unsupported) {
			Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private void report(Exception failure) {
		if (failureReported) return;
		failureReported = true;
		logger.log(Level.WARNING, "Could not use " + file.getFileName()
				+ "; a delayed reward another server writes back could be given again after a restart", failure);
	}
}
