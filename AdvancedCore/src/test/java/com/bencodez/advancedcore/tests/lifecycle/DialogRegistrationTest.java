package com.bencodez.advancedcore.tests.lifecycle;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.simpleapi.dialog.UniDialogService;

class DialogRegistrationTest {
    private AdvancedCorePlugin register(boolean supported) throws Exception {
        var plugin = mock(AdvancedCorePlugin.class);
        when(plugin.getName()).thenReturn("test");
        when(plugin.getDialogService()).thenCallRealMethod();
        ClassLoader loader = new ClassLoader(null) {
            @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
                if (supported && name.equals("org.bukkit.event.player.PlayerCustomClickEvent")) return Object.class;
                throw new ClassNotFoundException(name);
            }
        };
        var method = AdvancedCorePlugin.class.getDeclaredMethod("registerDialogs", ClassLoader.class);
        method.setAccessible(true);
        method.invoke(plugin, loader);
        return plugin;
    }

    @Test void noEventSkipsConstruction() throws Exception {
        try (var dialogs = mockConstruction(UniDialogService.class)) {
            assertNull(register(false).getDialogService());
            assertTrue(dialogs.constructed().isEmpty());
        }
    }

    @Test void publishesSuccessfulRegistration() throws Exception {
        try (var dialogs = mockConstruction(UniDialogService.class)) {
            var plugin = register(true);
            var service = dialogs.constructed().get(0);
            verify(service).register();
            verify(service, never()).unregister();
            assertSame(service, plugin.getDialogService());
        }
    }

    @Test void missingListenerDependencyLeavesServiceUnavailable() throws Exception {
        try (var dialogs = mockConstruction(UniDialogService.class, (service, context) ->
                doThrow(new NoClassDefFoundError("dialog API")).when(service).register())) {
            assertNull(register(true).getDialogService());
            verify(dialogs.constructed().get(0)).register();
            verify(dialogs.constructed().get(0)).unregister();
        }
    }
}
