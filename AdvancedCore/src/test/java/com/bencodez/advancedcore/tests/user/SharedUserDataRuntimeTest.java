package com.bencodez.advancedcore.tests.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.bencodez.advancedcore.api.user.UserDataFetchMode;
import com.bencodez.advancedcore.api.user.UserStorage;
import com.bencodez.advancedcore.core.user.runtime.SharedUserDataRuntime;
import com.bencodez.advancedcore.core.user.runtime.UserCacheOwner;
import com.bencodez.advancedcore.core.user.storage.SqlUserStorage;
import com.bencodez.advancedcore.core.user.storage.sql.SqlUserBackend;
import com.bencodez.simpleapi.sql.Column;
import com.bencodez.simpleapi.sql.data.DataValue;
import com.bencodez.simpleapi.sql.data.DataValueInt;
import com.bencodez.simpleapi.sql.data.DataValueString;

class SharedUserDataRuntimeTest {
    @Test
    void committedPredecessorRetiresWhenAfterCommitThrows() {
        assertCommittedCleanupAfterFailure(false);
    }

    @Test
    void retainedFlushRejectsAnInlineExecutorHoldingReadAdmission() throws Exception {
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        var rejected = new java.util.concurrent.CompletableFuture<Boolean>();
        // A regression deadlocks this thread, so it must not keep the test JVM alive.
        Thread caller = new Thread(() -> rejected.complete(runtime.withStorageReadAdmission(() -> {
            runtime.retainForIncompleteShutdown();
            return runtime.flushRetainedAsync(Runnable::run).toCompletableFuture().isCompletedExceptionally();
        })), "inline-retained-flush");
        caller.setDaemon(true);
        caller.start();
        assertTrue(rejected.get(5, TimeUnit.SECONDS));
        runtime.flushRetainedAsync(Runnable::run).toCompletableFuture().join();
    }

    @Test
    void publisherThatSwallowsAFailedCommitCannotRetireThePredecessor() {
        SqlUserBackend a = mock(SqlUserBackend.class), b = mock(SqlUserBackend.class);
        when(a.isOpen()).thenReturn(true);
        when(b.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        IllegalStateException binding = new IllegalStateException("binding failed");
        when(cache.prepareBackendBinding(org.mockito.ArgumentMatchers.same(b), org.mockito.ArgumentMatchers.any()))
                .thenReturn(() -> { throw binding; });
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(a, cache);
        Runnable afterCommit = mock(Runnable.class);
        IllegalStateException reported = assertThrows(IllegalStateException.class, () -> runtime.replaceBackend(b,
                commit -> { try { commit.run(); } catch (IllegalStateException swallowed) { } },
                afterCommit, () -> false));
        assertSame(binding, reported.getCause());
        verify(afterCommit, never()).run();
        verify(a, never()).close();
        verify(cache).cancelRetirement();
        assertSame(a, runtime.backend());
    }

    @Test
    void committedPredecessorRetiresWhenPublisherThrowsAfterCommit() {
        assertCommittedCleanupAfterFailure(true);
    }

    private void assertCommittedCleanupAfterFailure(boolean publisherFails) {
        SqlUserBackend a = mock(SqlUserBackend.class), b = mock(SqlUserBackend.class);
        when(a.isOpen()).thenReturn(true);
        when(b.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        when(cache.prepareBackendBinding(org.mockito.ArgumentMatchers.same(b), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> call.getArgument(1, SharedUserDataRuntime.BindingAdmission.class)
                        .preparedCommit(() -> cache.bindBackend(b)));
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(a, cache);
        IllegalStateException original = new IllegalStateException("post-commit hook");
        org.mockito.Mockito.doThrow(new IllegalStateException("first predecessor close")).doNothing().when(a).close();
        assertSame(original, assertThrows(IllegalStateException.class, () -> runtime.replaceBackend(b,
                commit -> { commit.run(); if (publisherFails) throw original; },
                () -> { if (!publisherFails) throw original; }, () -> true)));
        assertSame(b, runtime.backend());
        verify(a).close();
        runtime.closeAsync(Runnable::run).toCompletableFuture().join();
        verify(a, times(2)).close();
        verify(b).close();
    }

    @Test
    void preparedCommitCannotBeReplayedAfterThePublisherReturns() {
        SqlUserBackend predecessor = mock(SqlUserBackend.class), replacement = mock(SqlUserBackend.class);
        when(predecessor.isOpen()).thenReturn(true);
        when(replacement.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(predecessor, cache);
        var retained = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        assertThrows(IllegalStateException.class, () -> runtime.replaceBackend(replacement,
                retained::set, () -> {}, () -> false));
        assertSame(predecessor, runtime.backend());
        assertThrows(IllegalStateException.class, () -> retained.get().run());
        assertSame(predecessor, runtime.backend());
        verify(cache, never()).bindBackend(replacement);
    }

    @Test
    void preparedCommitRejectsAnotherThreadBeforeRouteMutation() {
        SqlUserBackend predecessor = mock(SqlUserBackend.class), replacement = mock(SqlUserBackend.class);
        when(predecessor.isOpen()).thenReturn(true);
        when(replacement.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(predecessor, cache);
        runtime.replaceBackend(replacement, commit -> {
            var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Thread wrongOwner = new Thread(() -> {
                try { commit.run(); } catch (Throwable thrown) { failure.set(thrown); }
            }, "wrong-publication-owner");
            wrongOwner.start();
            try { wrongOwner.join(5000); }
            catch (InterruptedException interrupted) { throw new RuntimeException(interrupted); }
            assertFalse(wrongOwner.isAlive());
            assertTrue(failure.get() instanceof IllegalStateException, "foreign thread must not mutate the route");
            assertSame(predecessor, runtime.backend());
            commit.run();
        }, () -> {}, () -> false);
        assertSame(replacement, runtime.backend());
    }

    @Test
    void legacyThrowingCallbackKeepsTheOriginalPredecessorUsableAndClosable() throws Exception {
        SqlUserBackend predecessor = mock(SqlUserBackend.class), replacement = mock(SqlUserBackend.class);
        when(predecessor.isOpen()).thenReturn(true);
        when(replacement.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(predecessor, cache);
        assertThrows(IllegalStateException.class, () -> runtime.replaceBackend(replacement,
                () -> { throw new IllegalStateException("legacy validation failure"); }));
        assertFalse(runtime.isRetiring(), "legacy callback failure must preserve c100 behavior");
        assertEquals("A", runtime.withStorageReadAdmission(() -> "A"));
        verify(cache).cancelRetirement();
        runtime.closeAsync(Runnable::run).toCompletableFuture().get(5, TimeUnit.SECONDS);
        verify(predecessor).close();
    }

    @Test
    void knownNativePrecommitFailureDoesNotFenceThePredecessorRoute() {
        SqlUserBackend predecessor = mock(SqlUserBackend.class), replacement = mock(SqlUserBackend.class);
        when(predecessor.isOpen()).thenReturn(true);
        when(replacement.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(predecessor, cache);
        assertThrows(IllegalStateException.class, () -> runtime.replaceBackend(replacement,
                commit -> { throw new IllegalStateException("predecessor changed before native publication"); },
                () -> { throw new AssertionError("retirement cannot start before publication"); }, () -> false));
        assertFalse(runtime.isRetiring());
        assertEquals("A", runtime.withStorageReadAdmission(() -> "A"));
        verify(cache).cancelRetirement();
        verify(cache, never()).bindBackend(replacement);
        verify(predecessor, never()).close();
    }

    @Test
    void backendCloseFailureRetainsUnconfirmedNativeCustody() throws Exception {
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        org.mockito.Mockito.doThrow(new IllegalStateException("synthetic backend close uncertainty")).when(backend).close();
        var close = runtime.closeAsync(Runnable::run);
        assertThrows(java.util.concurrent.ExecutionException.class, () -> close.toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertFalse(runtime.storageAdmission().nativeStateConfirmed());
        assertFalse(runtime.isClosed());
    }

    @Test
    void incompleteRetentionAfterCloseDispatchPreventsBackendRetirement() throws Exception {
        SqlUserBackend backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        var queued = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        var close = runtime.closeAsync(queued::set);
        var beforeWriter = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            beforeWriter.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null;
        }).when(cache).requireBlockingAllowed();
        Thread writer = new Thread(queued.get(), "retirement-before-write-admission");
        try {
            writer.start(); assertTrue(beforeWriter.await(5, TimeUnit.SECONDS));
            runtime.retainForIncompleteShutdown();
            release.countDown(); writer.join(5000); assertFalse(writer.isAlive());
            assertThrows(java.util.concurrent.ExecutionException.class, () -> close.toCompletableFuture().get(5, TimeUnit.SECONDS));
            org.mockito.Mockito.verify(backend, org.mockito.Mockito.never()).close();
            assertTrue(backend.isOpen());
        } finally { release.countDown(); writer.join(5000); }
    }

    @Test
    void concurrentCloseCannotBypassLaterUnconfirmedPublication() throws Exception {
        SqlUserBackend predecessor = mock(SqlUserBackend.class), replacement = mock(SqlUserBackend.class);
        when(predecessor.isOpen()).thenReturn(true);
        when(replacement.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(predecessor, cache);
        org.mockito.Mockito.doThrow(new IllegalStateException("route binding failed"))
                .when(cache).bindBackend(replacement);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var writerFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Thread writer = new Thread(() -> {
            try { runtime.replaceBackend(replacement, commit -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { throw new RuntimeException(interrupted); }
                commit.run();
            }, () -> {}, () -> true); } catch (Throwable failure) { writerFailure.set(failure); }
        }, "publication-before-queued-close");
        var queued = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        try {
            writer.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var close = runtime.closeAsync(queued::set);
            assertNull(queued.get(), "a competing transition must reject before writer submission");
            assertTrue(close.toCompletableFuture().isCompletedExceptionally());
            release.countDown();
            writer.join(5000);
            assertFalse(writer.isAlive());
            assertTrue(writerFailure.get() instanceof IllegalStateException);
            assertTrue(runtime.closeAsync(queued::set).toCompletableFuture().isCompletedExceptionally(),
                    "a later close must still reject unconfirmed publication");
            assertNull(queued.get());
            verify(predecessor, never()).close();
            verify(replacement, never()).close();
        } finally { release.countDown(); writer.join(5000); }
    }

    @Test
    void failedBindingAfterPlatformPublicationFencesReadersAndRetirement() {
        SqlUserBackend predecessor = mock(SqlUserBackend.class), replacement = mock(SqlUserBackend.class);
        when(predecessor.isOpen()).thenReturn(true);
        when(replacement.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(predecessor, cache);
        org.mockito.Mockito.doThrow(new IllegalStateException("route binding failed"))
                .when(cache).bindBackend(replacement);
        var published = new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(IllegalStateException.class, () -> runtime.replaceBackend(replacement,
                commit -> { published.set(true); commit.run(); }, () -> {}, published::get));
        assertTrue(published.get());
        assertTrue(runtime.isRetiring(), "unknown visible owner must not reopen predecessor route");
        assertThrows(IllegalStateException.class, () -> runtime.withStorageReadAdmission(() -> "mixed pair"));
        assertTrue(runtime.closeAsync(Runnable::run).toCompletableFuture().isCompletedExceptionally());
        verify(cache, never()).cancelRetirement();
        verify(cache, never()).dispatchAllNotifications();
        verify(predecessor, never()).close();
        verify(replacement, never()).close();
    }

    @Test
    void failureBeforePublicationRetainsOpenPredecessor() {
        SqlUserBackend predecessor = mock(SqlUserBackend.class), replacement = mock(SqlUserBackend.class);
        when(predecessor.isOpen()).thenReturn(true);
        when(replacement.isOpen()).thenReturn(true);
        UserCacheOwner cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(predecessor, cache);
        org.mockito.Mockito.doThrow(new IllegalStateException("cache preparation failed"))
                .when(cache).clearAfterFlush();
        var published = new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(IllegalStateException.class, () -> runtime.replaceBackend(replacement, () -> published.set(true)));
        assertFalse(published.get());
        assertFalse(runtime.isRetiring());
        assertEquals("A", runtime.withStorageReadAdmission(() -> "A"));
        verify(cache).cancelRetirement();
        verify(predecessor, never()).close();
    }

	@Test
	void backendReplacementDiscardsNotificationsFromRetiredCacheGeneration() {
		SqlUserBackend first = mock(SqlUserBackend.class);
		SqlUserBackend replacement = mock(SqlUserBackend.class);
		UserCacheOwner cache = mock(UserCacheOwner.class);
		when(first.isOpen()).thenReturn(true);
		when(replacement.isOpen()).thenReturn(true);
		SharedUserDataRuntime runtime = new SharedUserDataRuntime(first, cache);

		runtime.replaceBackend(replacement);

		verify(cache).discardAllNotifications();
		verify(cache, never()).dispatchAllNotifications();
	}
    @Test
    void preservesTempCacheThenCacheThenStoragePrecedenceAcrossFetchModes() {
        UUID uuid = UUID.randomUUID();
        FakeBackend backend = new FakeBackend();
        backend.put(uuid, "value", new DataValueString("storage"));
        FakeCacheOwner cache = new FakeCacheOwner();
        cache.populate(uuid, values("value", new DataValueString("cache")));
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);

        HashMap<String, DataValue> temp = values("value", new DataValueString("temp"));
        assertEquals("temp", runtime.read(uuid, "value", UserDataFetchMode.DEFAULT, temp,
                new DataValueString("default")).getString());
        assertEquals("cache", runtime.read(uuid, "value", UserDataFetchMode.CACHE_ONLY, null,
                new DataValueString("default")).getString());
        assertEquals("storage", runtime.read(uuid, "value", UserDataFetchMode.NO_CACHE, null,
                new DataValueString("default")).getString());
        assertEquals("default", runtime.read(uuid, "missing", UserDataFetchMode.TEMP_ONLY, temp,
                new DataValueString("default")).getString());
        assertEquals("default", runtime.read(uuid, "missing", UserDataFetchMode.NO_DB_LOOKUP, null,
                new DataValueString("default")).getString());

        UUID uncached = UUID.randomUUID();
        backend.put(uncached, "value", new DataValueString("direct"));
        int populations = cache.populateCalls;
        assertEquals("direct", runtime.read(uncached, "value", UserDataFetchMode.NO_WAIT, null,
                new DataValueString("default")).getString());
        assertEquals(populations, cache.populateCalls);
    }

    @Test
    void startupEnumerationCanPopulateExistingCacheOwner() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        FakeBackend backend = new FakeBackend();
        backend.put(first, "Points", new DataValueInt(2));
        backend.put(second, "Points", new DataValueInt(7));
        FakeCacheOwner cache = new FakeCacheOwner();
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        Set<UUID> seen = new HashSet<>();

        int count = runtime.startupForEach((uuid, values) -> seen.add(uuid), true);

        assertEquals(2, count);
        assertEquals(Set.of(first, second), seen);
        assertEquals(2, cache.getIfPresent(first, "Points").getInt());
        assertEquals(7, cache.getIfPresent(second, "Points").getInt());
    }

    @Test
    void queuedChangesFlushBeforeShutdownAndBackendReplacement() {
        UUID uuid = UUID.randomUUID();
        FakeBackend first = new FakeBackend();
        first.put(uuid, "Points", new DataValueInt(1));
        FakeCacheOwner cache = new FakeCacheOwner();
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(first, cache);

        runtime.queueChange(uuid, "Points", new DataValueInt(5));
        runtime.flush(uuid);
        assertEquals(5, first.value(uuid, "Points").getInt());

        FakeBackend second = new FakeBackend();
        runtime.queueChange(uuid, "Points", new DataValueInt(9));
        runtime.replaceBackend(second);
        assertEquals(9, first.value(uuid, "Points").getInt());
        assertFalse(first.isOpen());
        assertSame(second, runtime.backend());
        assertTrue(cache.cachedUsers().isEmpty());

        runtime.queueChange(uuid, "Points", new DataValueInt(11));
        runtime.close();
        assertEquals(11, second.value(uuid, "Points").getInt());
        assertFalse(second.isOpen());
        assertTrue(cache.shutdown);
        assertTrue(runtime.isClosed());
    }

	@Test
	void failedOldBackendCloseDoesNotTearDownThePublishedReplacement() {
		SqlUserBackend old = mock(SqlUserBackend.class);
		SqlUserBackend replacement = mock(SqlUserBackend.class);
		SqlUserBackend laterReplacement = mock(SqlUserBackend.class);
		when(old.isOpen()).thenReturn(true);
		when(replacement.isOpen()).thenReturn(true);
		when(laterReplacement.isOpen()).thenReturn(true);
		when(old.storageType()).thenReturn(UserStorage.SQLITE);
		when(replacement.storageType()).thenReturn(UserStorage.MYSQL);
		when(laterReplacement.storageType()).thenReturn(UserStorage.SQLITE);
		java.util.concurrent.atomic.AtomicBoolean firstClose = new java.util.concurrent.atomic.AtomicBoolean(true);
		doAnswer(ignored -> {
			if (firstClose.getAndSet(false)) throw new IllegalStateException("old close failed");
			return null;
		}).when(old).close();
		SharedUserDataRuntime runtime = new SharedUserDataRuntime(old, new FakeCacheOwner());

		assertDoesNotThrow(() -> runtime.replaceBackend(replacement));
		assertSame(replacement, runtime.backend());
		assertDoesNotThrow(() -> runtime.replaceBackend(laterReplacement));
		assertSame(laterReplacement, runtime.backend());
		verify(old, times(2)).close();
	}

	@Test
	void successfulShutdownDiscardsFinalFlushNotifications() {
		UUID uuid = UUID.randomUUID();
		FakeBackend backend = new FakeBackend();
		backend.put(uuid, "Points", new DataValueInt(1));
		FakeCacheOwner cache = new FakeCacheOwner();
		SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
		runtime.queueChange(uuid, "Points", new DataValueInt(2));
		boolean[] notified = { false };
		cache.notifyAfterFlush(uuid, () -> notified[0] = true);

		runtime.close();

		assertEquals(2, backend.value(uuid, "Points").getInt());
		assertFalse(notified[0]);
		assertTrue(cache.notifications.isEmpty());
	}

	@Test
	void failedFlushDoesNotDiscardQueueOrCloseBackend() {
        UUID uuid = UUID.randomUUID();
        FakeBackend backend = new FakeBackend();
        backend.put(uuid, "Points", new DataValueInt(1));
        FakeCacheOwner cache = new FakeCacheOwner();
        SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
        runtime.queueChange(uuid, "Points", new DataValueInt(3));
        backend.failWrites = true;

        assertThrows(IllegalStateException.class, runtime::close);
        assertTrue(backend.isOpen());
        assertFalse(runtime.isClosed());
        assertTrue(cache.hasPending(uuid));

        backend.failWrites = false;
        runtime.close();
		assertEquals(3, backend.value(uuid, "Points").getInt());
	}

	@Test
	void failedFinalShutdownDiscardsQueuedNotifications() {
		UUID uuid = UUID.randomUUID();
		FakeBackend backend = new FakeBackend();
		backend.put(uuid, "Points", new DataValueInt(1));
		FakeCacheOwner cache = new FakeCacheOwner();
		SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
		runtime.queueChange(uuid, "Points", new DataValueInt(3));
		boolean[] notified = { false };
		cache.notifyAfterFlush(uuid, () -> notified[0] = true);
		backend.failWrites = true;

		assertThrows(IllegalStateException.class, runtime::close);

		assertFalse(notified[0]);
		assertTrue(cache.notifications.isEmpty());
	}

	@Test
	void changeNotificationCanRequestExclusiveUserWorkAfterFlushAdmissionIsReleased() throws Exception {
		UUID uuid = UUID.randomUUID();
		FakeBackend backend = new FakeBackend();
		backend.put(uuid, "Points", new DataValueInt(1));
		FakeCacheOwner cache = new FakeCacheOwner();
		SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);
		runtime.queueChange(uuid, "Points", new DataValueInt(2));
		cache.notifyAfterFlush(uuid, () -> runtime.remove(uuid));
		ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
			Thread thread = new Thread(task, "shared-user-notification-test");
			thread.setDaemon(true);
			return thread;
		});
		try {
			Future<?> flush = worker.submit(() -> runtime.flush(uuid));
			flush.get(2, TimeUnit.SECONDS);
			assertFalse(backend.rows.containsKey(uuid));
		} finally {
			worker.shutdownNow();
		}
	}


	@Test
	void unrelatedUsersDoNotShareExclusiveAdmissionWhenOldStripesWouldCollide() throws Exception {
		UUID first = UUID.randomUUID();
		int stripe = (first.hashCode() & Integer.MAX_VALUE) % 64;
		UUID candidate;
		do {
			candidate = UUID.randomUUID();
		} while (candidate.equals(first) || ((candidate.hashCode() & Integer.MAX_VALUE) % 64) != stripe);
		final UUID second = candidate;

		FakeBackend backend = new FakeBackend();
		backend.put(first, "Points", new DataValueInt(1));
		backend.put(second, "Points", new DataValueInt(2));
		FakeCacheOwner cache = new FakeCacheOwner();
		cache.populate(first, values("Points", new DataValueInt(1)));
		cache.populate(second, values("Points", new DataValueInt(2)));
		java.util.concurrent.CountDownLatch firstEntered = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);
		cache.blockQueueChange(first, firstEntered, releaseFirst);
		SharedUserDataRuntime runtime = new SharedUserDataRuntime(backend, cache);

		ExecutorService workers = Executors.newFixedThreadPool(2);
		try {
			Future<?> heldRead = workers.submit(() -> runtime.queueChange(first, "Points", new DataValueInt(3)));
			assertTrue(firstEntered.await(1, TimeUnit.SECONDS));
			Future<?> unrelatedWrite = workers.submit(() -> runtime.remove(second));
			unrelatedWrite.get(1, TimeUnit.SECONDS);
			releaseFirst.countDown();
			heldRead.get(1, TimeUnit.SECONDS);
		} finally {
			releaseFirst.countDown();
			workers.shutdownNow();
		}
	}

    private static HashMap<String, DataValue> values(String key, DataValue value) {
        HashMap<String, DataValue> result = new HashMap<>();
        result.put(key, value);
        return result;
    }

    private static final class FakeCacheOwner implements UserCacheOwner {
        private final Map<UUID, HashMap<String, DataValue>> cache = new HashMap<>();
        private final Map<UUID, HashMap<String, DataValue>> pending = new HashMap<>();
		private final Map<UUID, Runnable> notifications = new HashMap<>();
        private int populateCalls;
        private boolean shutdown;
        private UUID blockedQueueUuid;
        private java.util.concurrent.CountDownLatch blockedQueueEntered;
        private java.util.concurrent.CountDownLatch blockedQueueRelease;

        @Override
        public boolean isCached(UUID uuid) {
            return cache.containsKey(uuid);
        }

        @Override
        public DataValue getIfPresent(UUID uuid, String key) {
            HashMap<String, DataValue> values = cache.get(uuid);
            return values == null ? null : values.get(key);
        }

        @Override
        public void populate(UUID uuid, HashMap<String, DataValue> values) {
            populateCalls++;
            cache.put(uuid, new HashMap<>(values));
        }

        @Override
        public void queueChange(UUID uuid, String key, DataValue value) {
            if (uuid.equals(blockedQueueUuid) && blockedQueueEntered != null && blockedQueueRelease != null) {
                blockedQueueEntered.countDown();
                try {
                    if (!blockedQueueRelease.await(2, TimeUnit.SECONDS)) throw new IllegalStateException("queue test timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
            cache.computeIfAbsent(uuid, ignored -> new HashMap<>()).put(key, value);
            pending.computeIfAbsent(uuid, ignored -> new HashMap<>()).put(key, value);
        }

        void blockQueueChange(UUID uuid, java.util.concurrent.CountDownLatch entered,
                java.util.concurrent.CountDownLatch release) {
            blockedQueueUuid = uuid;
            blockedQueueEntered = entered;
            blockedQueueRelease = release;
        }

        @Override
        public void flush(UUID uuid, SqlUserStorage storage) {
            HashMap<String, DataValue> changes = pending.get(uuid);
            if (changes == null || changes.isEmpty()) {
                return;
            }
            storage.writeValues(UserStorage.SQLITE, new HashMap<>(changes));
            pending.remove(uuid);
        }

		void notifyAfterFlush(UUID uuid, Runnable notification) {
			notifications.put(uuid, notification);
		}

		@Override
		public void dispatchNotifications(UUID uuid) {
			Runnable notification = notifications.remove(uuid);
			if (notification != null) notification.run();
		}

		@Override
		public void dispatchAllNotifications() {
			for (UUID uuid : Set.copyOf(notifications.keySet())) dispatchNotifications(uuid);
		}

		@Override
		public void discardAllNotifications() { notifications.clear(); }

        @Override
        public Set<UUID> cachedUsers() {
            return new HashSet<>(cache.keySet());
        }

        @Override
        public void remove(UUID uuid) {
            cache.remove(uuid);
            pending.remove(uuid);
        }

        @Override
        public void clearAfterFlush() {
            cache.clear();
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        boolean hasPending(UUID uuid) {
            return pending.containsKey(uuid) && !pending.get(uuid).isEmpty();
        }
    }

    private static final class FakeBackend implements SqlUserBackend {
        private final Map<UUID, LinkedHashMap<String, DataValue>> rows = new LinkedHashMap<>();
        private boolean open = true;
        private boolean failWrites;

        void put(UUID uuid, String key, DataValue value) {
            rows.computeIfAbsent(uuid, ignored -> new LinkedHashMap<>()).put(key, value);
        }

        DataValue value(UUID uuid, String key) {
            Map<String, DataValue> row = rows.get(uuid);
            return row == null ? null : row.get(key);
        }

        @Override
        public UserStorage storageType() {
            return UserStorage.SQLITE;
        }

        @Override
        public SqlUserStorage user(UUID uuid) {
            if (!open) {
                throw new IllegalStateException("closed");
            }
            return new SqlUserStorage() {
                @Override
                public List<Column> readRow(UserStorage storage) {
                    ArrayList<Column> result = new ArrayList<>();
                    Map<String, DataValue> row = rows.get(uuid);
                    if (row != null) {
                        for (Map.Entry<String, DataValue> entry : row.entrySet()) {
                            result.add(new Column(entry.getKey(), entry.getValue()));
                        }
                    }
                    return result;
                }

                @Override
                public boolean contains(UserStorage storage) {
                    return rows.containsKey(uuid);
                }

                @Override
                public void delete(UserStorage storage) {
                    rows.remove(uuid);
                }

                @Override
                public void write(UserStorage storage, String key, DataValue value) {
                    if (failWrites) {
                        throw new IllegalStateException("write failed");
                    }
                    put(uuid, key, value);
                }

                @Override
                public void writeValues(UserStorage storage, HashMap<String, DataValue> values) {
                    if (failWrites) {
                        throw new IllegalStateException("write failed");
                    }
                    rows.computeIfAbsent(uuid, ignored -> new LinkedHashMap<>()).putAll(values);
                }
            };
        }

        @Override
        public List<UUID> enumerateUsers() {
            return new ArrayList<>(rows.keySet());
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }
}
