package dev.xcrafttm.ddbeam.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.xcrafttm.ddbeam.DdBeam;
import dev.xcrafttm.ddbeam.net.RelayEngine;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Server side settings, {@code config/ddbeam-server.json}. */
public final class ServerConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static volatile ServerConfig instance = new ServerConfig();

    /** Relay casts to other players at all. */
    public boolean relay = true;
    /** Who may cast onto a display: "everyone", "owner" (the display's owner and operators) or "operators". */
    public String whoCanCast = "owner";
    /** Players within this many blocks of a display receive its cast. */
    public double viewDistance = 96;
    /**
     * Per caster: bandwidth that is relayed to each viewer, in kilobytes per second; data above it is dropped. A
     * 1440p60 cast as H.264 needs about 1500.
     */
    public int maxKilobytesPerSecond = 4096;
    /** Per caster: frames per second that are relayed at most. */
    public int maxFps = 30;
    /**
     * A TCP port for casts' video next to the game connection (0: off), so the game's packets never wait behind
     * video. Players whose Beam cannot reach it use the game connection.
     */
    public int streamPort = 0;
    /** The host players reach the stream port at ("": the one they joined the game at), e.g. behind a proxy. */
    public String streamHost = "";

    public static ServerConfig get() {
        return instance;
    }

    public RelayEngine.Settings toSettings() {
        return RelayEngine.Settings.sanitize(relay, whoCanCast, viewDistance, maxKilobytesPerSecond, maxFps, streamPort, streamHost);
    }

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("ddbeam-server.json");
    }

    public static void load() {
        Path path = path();
        boolean fileExists = Files.exists(path);
        boolean parseFailed = false;
        ServerConfig loaded = null;
        if (fileExists) {
            try (Reader reader = Files.newBufferedReader(path)) {
                loaded = GSON.fromJson(reader, ServerConfig.class);
            } catch (IOException | RuntimeException e) {
                parseFailed = true;
                DdBeam.LOGGER.warn("Could not read {}, keeping file untouched and using defaults: {}", path, e.toString());
            }
        }
        if (loaded == null) loaded = new ServerConfig();
        loaded.sanitize();
        instance = loaded;
        if (!parseFailed && !fileExists) save(path, loaded);
    }

    private void sanitize() {
        RelayEngine.Settings s = toSettings();
        relay = s.relay();
        whoCanCast = s.whoCanCast();
        viewDistance = s.viewDistance();
        maxKilobytesPerSecond = s.maxKilobytesPerSecond();
        maxFps = s.maxFps();
        streamPort = s.streamPort();
        streamHost = s.streamHost();
    }

    private static void save(Path path, ServerConfig cfg) {
        try {
            Path dir = path.getParent();
            Files.createDirectories(dir);
            Path tmp = dir.resolve(path.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(cfg));
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            DdBeam.LOGGER.warn("Could not write {}: {}", path, e.toString());
        }
    }
}
