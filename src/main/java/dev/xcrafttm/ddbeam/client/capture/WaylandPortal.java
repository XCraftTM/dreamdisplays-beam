package dev.xcrafttm.ddbeam.client.capture;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Locale;

/**
 * The Wayland capture helpers, written next to the config, where they also keep the portal's restore tokens.
 */
public final class WaylandPortal {
    private WaylandPortal() {
    }

    private static Path dir() throws IOException {
        Path dir = FabricLoader.getInstance().getConfigDir().resolve("ddbeam");
        Files.createDirectories(dir);
        return dir;
    }

    public static synchronized Path script() throws IOException {
        Path d = dir();
        Path script = d.resolve("wayland-cast.py");
        byte[] bytes;
        try (InputStream in = WaylandPortal.class.getResourceAsStream("/ddbeam/wayland-cast.py")) {
            if (in == null) throw new IOException("wayland-cast.py is missing from the mod");
            bytes = in.readAllBytes();
        }
        if (!Files.exists(script) || !Arrays.equals(Files.readAllBytes(script), bytes)) {
            Path part = Files.createTempFile(d, "wayland-cast-", ".part");
            try {
                Files.write(part, bytes);
                moveAtomic(part, script);
            } catch (IOException e) {
                Files.deleteIfExists(part);
                throw e;
            }
        }
        return script;
    }

    /** The native helper for this processor, written out if needed; null when the mod has none for it. */
    public static synchronized Path helper() throws IOException {
        String arch = switch (System.getProperty("os.arch", "").toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            default -> null;
        };
        if (arch == null) return null;
        byte[] bytes;
        try (InputStream in = WaylandPortal.class.getResourceAsStream("/ddbeam/native/linux-" + arch + "/ddbeam-wayland")) {
            if (in == null) return null;
            bytes = in.readAllBytes();
        }
        Path d = dir();
        Path helper = d.resolve("ddbeam-wayland");
        if (!Files.exists(helper) || !Arrays.equals(Files.readAllBytes(helper), bytes)) {
            Path part = Files.createTempFile(d, "ddbeam-wayland-", ".part");
            try {
                Files.write(part, bytes);
                if (!part.toFile().setExecutable(true)) {
                    throw new IOException("cannot make " + part + " executable");
                }
                moveAtomic(part, helper);
            } catch (IOException e) {
                Files.deleteIfExists(part);
                throw e;
            }
        } else if (!helper.toFile().canExecute() && !helper.toFile().setExecutable(true)) {
            throw new IOException("cannot make " + helper + " executable");
        }
        return helper;
    }

    private static void moveAtomic(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static Path tokenFile(CaptureSource.Kind kind) throws IOException {
        return dir().resolve("portal-" + kind.name().toLowerCase(Locale.ROOT) + ".token");
    }

    /** Drops the remembered choice, so the next cast of this kind shows the desktop's picker. */
    public static void forget(CaptureSource.Kind kind) {
        try {
            Files.deleteIfExists(tokenFile(kind));
        } catch (IOException ignored) {
        }
    }

    /** What a helper exit code means, as a translation key (null: no known reason). */
    public static String reason(int exitCode) {
        return switch (exitCode) {
            case 2 -> "ddbeam.error.portal.cancelled";
            case 3 -> "ddbeam.error.portal.gi";
            case 4 -> "ddbeam.error.portal.gstreamer";
            case 5 -> "ddbeam.error.portal.failed";
            case 6 -> "ddbeam.error.portal.pipewire";
            case 7 -> "ddbeam.error.no_ffmpeg";
            default -> null;
        };
    }
}
