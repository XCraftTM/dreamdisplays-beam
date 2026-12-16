package dev.xcrafttm.ddbeam.paper;

import dev.xcrafttm.ddbeam.net.BeamPayloads;
import dev.xcrafttm.ddbeam.net.RelayEngine;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.util.Collection;
import java.util.Collections;
import java.util.UUID;

/**
 * Dream Displays Beam's relay for Paper servers: thin adapter over the shared {@link RelayEngine} used on Fabric,
 * guaranteeing identical protocol validation, rate limiting, and congestion control.
 */
public final class BeamPaper extends JavaPlugin implements PluginMessageListener, Listener {
    private static final String PREFIX = "ddbeam:";

    private final Displays displays = new Displays();
    private Congestion congestion;
    private RelayEngine<Player> engine;
    private volatile RelayEngine.Settings settings = RelayEngine.Settings.sanitize(true, "owner", 96, 4096, 30, 0, "");

    @Override
    public void onEnable() {
        saveDefaultConfig();
        congestion = new Congestion();
        engine = new RelayEngine<>(new PaperPlatform());
        loadSettings();
        var messenger = getServer().getMessenger();
        for (String channel : BeamPayloads.TO_SERVER) messenger.registerIncomingPluginChannel(this, PREFIX + channel, this);
        for (String channel : BeamPayloads.TO_CLIENT) messenger.registerOutgoingPluginChannel(this, PREFIX + channel);
        getServer().getPluginManager().registerEvents(this, this);
        try {
            getServer().getScheduler().runTaskTimer(this, () -> engine.tickSecond(), 20, 20);
        } catch (UnsupportedOperationException e) {
            getLogger().warning("Folia / regionized scheduler is not supported by Dream Displays Beam");
        }
        if (getServer().getPluginManager().getPlugin("DreamDisplays") == null) {
            getLogger().warning("Dream Displays is not installed: there are no displays to cast onto");
        }
    }

    private void loadSettings() {
        reloadConfig();
        settings = RelayEngine.Settings.sanitize(
                getConfig().getBoolean("relay", true),
                getConfig().getString("whoCanCast", "owner"),
                getConfig().getDouble("viewDistance", 96),
                getConfig().getInt("maxKilobytesPerSecond", 4096),
                getConfig().getInt("maxFps", 30),
                getConfig().getInt("streamPort", 0),
                getConfig().getString("streamHost", ""));
        engine.startStreamPort();
    }

    @Override
    public void onDisable() {
        if (engine != null) engine.shutdown();
        getServer().getMessenger().unregisterIncomingPluginChannel(this);
        getServer().getMessenger().unregisterOutgoingPluginChannel(this);
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (engine == null || !channel.startsWith(PREFIX)) return;
        engine.handlePacket(player, channel.substring(PREFIX.length()), message);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        if (engine != null) engine.onDisconnect(event.getPlayer().getUniqueId());
    }

    private final class PaperPlatform implements RelayEngine.Platform<Player> {
        @Override
        public RelayEngine.Settings settings() {
            return settings;
        }

        @Override
        public UUID playerId(Player player) {
            return player.getUniqueId();
        }

        @Override
        public String playerName(Player player) {
            return player.getName();
        }

        @Override
        public boolean isAdmin(Player player) {
            // paper-plugin.yml declares default: op, so hasPermission respects explicit negative permissions too
            return player.hasPermission("ddbeam.cast.any");
        }

        @Override
        public Player playerById(UUID id) {
            return Bukkit.getPlayer(id);
        }

        @Override
        @SuppressWarnings("unchecked")
        public Collection<Player> onlinePlayers() {
            return (Collection<Player>) Bukkit.getOnlinePlayers();
        }

        @Override
        public Collection<Player> playersInWorld(String worldName) {
            World world = Bukkit.getWorld(worldName);
            return world == null ? Collections.emptyList() : world.getPlayers();
        }

        @Override
        public double distanceSquared(Player player, double x, double y, double z) {
            Location loc = player.getLocation();
            double dx = loc.getX() - x, dy = loc.getY() - y, dz = loc.getZ() - z;
            return dx * dx + dy * dy + dz * dz;
        }

        @Override
        public RelayEngine.DisplayInfo findDisplay(UUID displayId) {
            return displays.find(displayId);
        }

        @Override
        public boolean canSend(Player player, String channel) {
            return player.getListeningPluginChannels().contains(PREFIX + channel);
        }

        @Override
        public void send(Player player, String channel, byte[] data) {
            player.sendPluginMessage(BeamPaper.this, PREFIX + channel, data);
        }

        @Override
        public long pendingBytes(Player player) {
            return congestion.pending(player);
        }

        @Override
        public void executeOnMain(Runnable task) {
            if (!isEnabled()) return;
            try {
                Bukkit.getScheduler().runTask(BeamPaper.this, task);
            } catch (IllegalPluginAccessException | UnsupportedOperationException ignored) {
            }
        }

        @Override
        public void logInfo(String message) {
            getLogger().info(message);
        }

        @Override
        public void logWarn(String message) {
            getLogger().warning(message);
        }
    }
}
