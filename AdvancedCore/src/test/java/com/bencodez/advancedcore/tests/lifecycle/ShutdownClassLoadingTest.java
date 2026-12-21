package com.bencodez.advancedcore.tests.lifecycle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.item.FullInventoryHandler;
import com.bencodez.advancedcore.data.ServerData;
import com.bencodez.simpleapi.file.DurableFiles;
import com.bencodez.simpleapi.scheduler.BukkitScheduler;

class ShutdownClassLoadingTest {
    @Test
    void inventoryPublicationCanFinishAfterPluginJarCloses() throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        ServerData data = mock(ServerData.class);
        when(plugin.getServerDataFile()).thenReturn(data);
        when(data.getData()).thenReturn(new YamlConfiguration());
        when(data.mutateFinalData(any())).thenReturn(CompletableFuture.completedFuture(null));

        // Only the handler and its own nested types belong to this throwaway loader.
        // Closing it must prevent a fallback to already-loaded copies in Surefire.
        ArrayDeque<Runnable> work = new ArrayDeque<>();
        CompletionStage<?> publication;
        try (HandlerLoader loader = new HandlerLoader(FullInventoryHandler.class)) {
            Class<?> type = loader.loadClass(FullInventoryHandler.class.getName());
            Object handler = type.getConstructor(AdvancedCorePlugin.class).newInstance(plugin);
            publication = (CompletionStage<?>) type.getMethod("shutdownAsync", Executor.class)
                    .invoke(handler, (Executor) work::add);
            assertFalse(publication.toCompletableFuture().isDone());
        }
        while (!work.isEmpty()) work.remove().run();
        publication.toCompletableFuture().get(5, TimeUnit.SECONDS);
        verify(data).mutateFinalData(any());
    }

    @Test
    void firstDirectoryForceCanRunAfterPluginJarCloses(@TempDir Path directory) throws Exception {
        AdvancedCorePlugin plugin = mock(AdvancedCorePlugin.class);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        Object owner;
        java.lang.reflect.Method force;
        try (MockedConstruction<BukkitScheduler> scheduler = mockConstruction(BukkitScheduler.class);
                HandlerLoader loader = new HandlerLoader(ServerData.class, DurableFiles.class)) {
            Class<?> type = loader.loadClass(ServerData.class.getName());
            owner = type.getConstructor(AdvancedCorePlugin.class).newInstance(plugin);
            force = type.getDeclaredMethod("forceDirectory", Path.class);
            force.setAccessible(true);
        }
        force.invoke(owner, directory);
    }

    private static final class HandlerLoader extends URLClassLoader {
        private final String[] owners;

        HandlerLoader(Class<?>... types) {
            super(new URL[0], types[0].getClassLoader());
            owners = new String[types.length];
            for (int i = 0; i < types.length; i++) {
                addURL(types[i].getProtectionDomain().getCodeSource().getLocation());
                owners[i] = types[i].getName();
            }
        }

        @Override protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            for (String owner : owners) {
                if (name.equals(owner) || name.startsWith(owner + "$")) {
                    Class<?> type = findLoadedClass(name);
                    if (type == null) type = findClass(name);
                    if (resolve) resolveClass(type);
                    return type;
                }
            }
            return super.loadClass(name, resolve);
        }
    }
}
