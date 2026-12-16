package dev.xcrafttm.ddbeam.server;

import com.dreamdisplays.api.server.DreamDisplaysServer;
import com.dreamdisplays.api.server.ServerDisplay;
import dev.xcrafttm.ddbeam.DdBeam;
import dev.xcrafttm.ddbeam.net.BeamNet;
import dev.xcrafttm.ddbeam.net.BeamPayloads;
import dev.xcrafttm.ddbeam.net.Congestion;
import dev.xcrafttm.ddbeam.net.RelayEngine;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fabric server adapter over {@link RelayEngine}: binds one engine instance per {@link MinecraftServer}
 * lifecycle so integrated-server restarts never leak static state.
 */
public final class CastRelay {
    private static final Map<MinecraftServer, RelayEngine<ServerPlayer>> ENGINES = new ConcurrentHashMap<>();

    private CastRelay() {
    }

    public static void register() {
        for (String channel : BeamPayloads.TO_SERVER) {
            BeamNet.receive(channel, (player, data) -> {
                MinecraftServer server = serverOf(player);
                RelayEngine<ServerPlayer> engine = server == null ? null : engineOf(server);
                if (engine != null) engine.handlePacket(player, channel, data);
            });
        }
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> server.execute(() -> {
            RelayEngine<ServerPlayer> engine = ENGINES.get(server);
            if (engine != null) engine.onDisconnect(handler.player.getUUID());
        }));
        ServerLifecycleEvents.SERVER_STARTED.register(server -> engineOf(server).startStreamPort());
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            RelayEngine<ServerPlayer> engine = ENGINES.remove(server);
            if (engine != null) engine.shutdown();
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            RelayEngine<ServerPlayer> engine = ENGINES.remove(server);
            if (engine != null) engine.shutdown();
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (server.getTickCount() % 20 != 0) return;
            RelayEngine<ServerPlayer> engine = ENGINES.get(server);
            if (engine != null) engine.tickSecond();
        });
    }

    private static RelayEngine<ServerPlayer> engineOf(MinecraftServer server) {
        return ENGINES.computeIfAbsent(server, s -> new RelayEngine<>(new FabricPlatform(s)));
    }

    private static MinecraftServer serverOf(ServerPlayer player) {
        //#if MC >= 1.21.9
        return player.level().getServer();
        //#else
        return player.getServer();
        //#endif
    }

    private record FabricPlatform(MinecraftServer server) implements RelayEngine.Platform<ServerPlayer> {
        @Override
        public RelayEngine.Settings settings() {
            return ServerConfig.get().toSettings();
        }

        @Override
        public UUID playerId(ServerPlayer player) {
            return player.getUUID();
        }

        @Override
        public String playerName(ServerPlayer player) {
            return player.getScoreboardName();
        }

        @Override
        public boolean isAdmin(ServerPlayer player) {
            //#if MC >= 1.21.9
            var profile = player.nameAndId();
            //#else
            var profile = player.getGameProfile();
            //#endif
            return server.getPlayerList().isOp(profile) || server.isSingleplayerOwner(profile);
        }

        @Override
        public ServerPlayer playerById(UUID id) {
            return server.getPlayerList().getPlayer(id);
        }

        @Override
        public Collection<ServerPlayer> onlinePlayers() {
            return server.getPlayerList().getPlayers();
        }

        @Override
        public Collection<ServerPlayer> playersInWorld(String world) {
            for (ServerLevel level : server.getAllLevels()) {
                //#if MC >= 1.21.11
                var id = level.dimension().identifier();
                //#else
                var id = level.dimension().location();
                //#endif
                if (id.toString().equals(world)) return level.players();
            }
            return Collections.emptyList();
        }

        @Override
        public double distanceSquared(ServerPlayer player, double x, double y, double z) {
            return player.distanceToSqr(x, y, z);
        }

        @Override
        public RelayEngine.DisplayInfo findDisplay(UUID displayId) {
            try {
                ServerDisplay display = DreamDisplaysServer.getDisplays().get(displayId);
                if (display == null) return null;
                // ServerDisplay.getX()/getY()/getZ() already return the display box center
                return new RelayEngine.DisplayInfo(display.getWorld(), display.getX(), display.getY(), display.getZ(),
                        display.getOwnerId());
            } catch (RuntimeException | LinkageError e) {
                return null;
            }
        }

        @Override
        public boolean canSend(ServerPlayer player, String channel) {
            return BeamNet.canSend(player, channel);
        }

        @Override
        public void send(ServerPlayer player, String channel, byte[] data) {
            BeamNet.send(player, channel, data);
        }

        @Override
        public long pendingBytes(ServerPlayer player) {
            return Congestion.pending(player.connection);
        }

        @Override
        public void executeOnMain(Runnable task) {
            server.execute(task);
        }

        @Override
        public void logInfo(String message) {
            DdBeam.LOGGER.info(message);
        }

        @Override
        public void logWarn(String message) {
            DdBeam.LOGGER.warn(message);
        }
    }
}
