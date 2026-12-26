package com.bencodez.advancedcore.tests.user;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import com.bencodez.advancedcore.core.user.runtime.SharedUserDataRuntime;
import com.bencodez.advancedcore.core.user.runtime.UserCacheOwner;
import com.bencodez.advancedcore.core.user.storage.sql.SqlUserBackend;

class SharedUserStorageOperationTest {
    private SharedUserDataRuntime runtime() {
        var backend = mock(SqlUserBackend.class);
        when(backend.isOpen()).thenReturn(true);
        var cache = mock(UserCacheOwner.class);
        when(cache.cachedUsers()).thenReturn(Set.of());
        return new SharedUserDataRuntime(backend, cache);
    }

    @Test void nativeOnlyReservationCannotDispatchAnUnboundRuntimeCallback() {
        var admission = new SharedUserDataRuntime.StorageAdmission(new Object());
        var scope = admission.reserveClose(null);
        var tasks = new ArrayList<Runnable>();
        try {
            var result = scope.closeRuntime(tasks::add, () -> fail("no native callback without a captured runtime"));
            assertTrue(result.toCompletableFuture().isCompletedExceptionally());
            assertTrue(tasks.isEmpty());
        } finally { scope.abort(); }
    }

    @Test void rawCloseHandleAcceptsOnlyOneDispatch() throws Exception {
        var runtime = runtime();
        var scope = runtime.storageAdmission().reserveClose(runtime);
        var tasks = new ArrayList<Runnable>();
        var callbacks = new AtomicInteger();
        try {
            var first = scope.closeRuntime(tasks::add, callbacks::incrementAndGet);
            var second = scope.closeRuntime(tasks::add, callbacks::incrementAndGet);
            assertEquals(1, tasks.size(), "one reservation may not grow an arbitrary dispatch queue");
            assertTrue(second.toCompletableFuture().isCompletedExceptionally());
            tasks.getFirst().run();
            first.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, callbacks.get());
        } finally { scope.abort(); }
    }

    @Test void rawCloseHandleCannotBeUsedForReplacement() {
        var runtime = runtime();
        var scope = runtime.storageAdmission().reserveClose(runtime);
        var replacement = mock(SqlUserBackend.class);
        when(replacement.isOpen()).thenReturn(true);
        try {
            assertThrows(IllegalStateException.class, () -> scope.replace(replacement, () -> {}));
            assertTrue(runtime.backend() != replacement);
        } finally { scope.abort(); }
    }

    @Test void reservationCannotUseAnotherCoordinatorsRuntime() {
        var runtime = runtime();
        var other = new SharedUserDataRuntime.StorageAdmission(new Object());
        assertThrows(IllegalArgumentException.class, () -> other.reserve(runtime));
    }

    @Test void dispatcherCannotBorrowAWriterAfterItsActorHasExited() {
        var runtime = runtime();
        var scope = runtime.storageAdmission().reserve(runtime);
        var replacement = mock(SqlUserBackend.class);
        when(replacement.isOpen()).thenReturn(true);
        var maintenanceCalls = new AtomicInteger();
        scope.dispatchReplacement(actor -> {
            actor.run();
            assertThrows(IllegalStateException.class,
                    () -> runtime.runStorageMaintenance(maintenanceCalls::incrementAndGet));
        }, () -> scope.replace(replacement, () -> {}));
        assertEquals(0, maintenanceCalls.get());
    }
}
