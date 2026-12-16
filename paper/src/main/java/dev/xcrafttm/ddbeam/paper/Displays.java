package dev.xcrafttm.ddbeam.paper;

import dev.xcrafttm.ddbeam.net.RelayEngine;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Dream Displays' displays, through its server API ({@code com.dreamdisplays.api.server.DreamDisplaysServer}). It
 * is a Paper plugin with its own class loader, so the API is reached through that loader by reflection.
 */
final class Displays {
    private Method getDisplays, get, world, x, y, z, owner;
    private boolean missing;
    private boolean loggedRuntimeError;

    /** Null when Dream Displays is not there or does not know the display. */
    RelayEngine.DisplayInfo find(UUID id) {
        if (missing) return null;
        try {
            if (getDisplays == null) {
                Plugin dd = Bukkit.getPluginManager().getPlugin("DreamDisplays");
                if (dd == null) return null;
                ClassLoader loader = dd.getClass().getClassLoader();
                Class<?> api = Class.forName("com.dreamdisplays.api.server.DreamDisplaysServer", true, loader);
                Class<?> displays = Class.forName("com.dreamdisplays.api.server.ServerDisplays", true, loader);
                Class<?> display = Class.forName("com.dreamdisplays.api.server.ServerDisplay", true, loader);
                getDisplays = api.getMethod("getDisplays");
                get = displays.getMethod("get", UUID.class);
                world = display.getMethod("getWorld");
                x = display.getMethod("getX");
                y = display.getMethod("getY");
                z = display.getMethod("getZ");
                owner = display.getMethod("getOwnerId");
            }
            Object d = get.invoke(getDisplays.invoke(null), id);
            if (d == null) return null;
            return new RelayEngine.DisplayInfo((String) world.invoke(d), (double) x.invoke(d), (double) y.invoke(d),
                    (double) z.invoke(d), (UUID) owner.invoke(d));
        } catch (ClassNotFoundException | NoSuchMethodException e) {
            missing = true;
            Bukkit.getLogger().warning("[DDBeam] Dream Displays' server API is not there (" + e + "); casts are not relayed");
            return null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (!loggedRuntimeError) {
                loggedRuntimeError = true;
                Bukkit.getLogger().warning("[DDBeam] Error querying Dream Displays API: " + e);
            }
            return null;
        }
    }
}
