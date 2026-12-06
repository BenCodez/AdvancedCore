package com.bencodez.advancedcore.tests.lifecycle;

import java.util.concurrent.CompletableFuture;
import org.mockito.Mockito;
import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.core.platform.RuntimePlatform;
import com.bencodez.advancedcore.core.user.runtime.SharedUserDataRuntime;

/** Old lifecycle fixtures with the optional producer capability absent/drained. */
public final class StorageProducerFixture {
    private StorageProducerFixture() {}
    public static RuntimePlatform platform() {
        var platform = Mockito.mock(RuntimePlatform.class);
        Mockito.when(platform.producerShutdown()).thenCallRealMethod();
        return platform;
    }
    public static AdvancedCorePlugin plugin() {
        var plugin = Mockito.mock(AdvancedCorePlugin.class);
        bindAdmission(plugin);
        Mockito.when(plugin.captureSharedUserStorageShutdown()).thenCallRealMethod();
        return plugin;
    }
    private static void bindAdmission(AdvancedCorePlugin plugin) {
        try {
            var lock = AdvancedCorePlugin.class.getDeclaredField("lifecycleLock");
            lock.setAccessible(true);
            lock.set(plugin, new Object());
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        // Let the real metadata owner create and reset its private proof/cohort together.
        Mockito.when(plugin.getSharedUserStorageAdmission()).thenCallRealMethod();
        Mockito.when(plugin.getUserStorageShutdownManager()).thenCallRealMethod();
    }
    public static AdvancedCorePlugin deepPlugin() {
        var plugin = Mockito.mock(AdvancedCorePlugin.class, Mockito.RETURNS_DEEP_STUBS);
        bindAdmission(plugin);
        return plugin;
    }
}
