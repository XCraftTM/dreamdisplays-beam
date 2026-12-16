package dev.xcrafttm.ddbeam.client.capture;

import dev.xcrafttm.ddbeam.DdBeam;
import dev.xcrafttm.ddbeam.client.BeamConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Finds the FFmpeg binary: the configured one, the one Dream Displays downloaded, or the one on the PATH. */
public final class Ffmpeg {
    private static final int MAX_PROBE_BYTES = 2 * 1024 * 1024;
    private static volatile String path;
    private static final Map<String, Boolean> FILTERS = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> DECODERS = new ConcurrentHashMap<>();

    public record Result(int exitCode, boolean timedOut, String output) {
        public boolean ok() {
            return !timedOut && exitCode == 0;
        }
    }

    private Ffmpeg() {
    }

    /** Clears cached binary path and capability probes (e.g. on /ddbeam reload). */
    public static synchronized void reset() {
        path = null;
        FILTERS.clear();
        DECODERS.clear();
    }

    /** Escapes colons in DirectShow device names so FFmpeg does not split them into extra stream specifiers. */
    public static String dshowEscape(String device) {
        return device == null ? "" : device.replace(":", "\\:");
    }

    /** Can block (Dream Displays may still be downloading FFmpeg): never call it on the render thread. */
    public static String path() {
        String configured = BeamConfig.get().ffmpegPath;
        if (configured != null && !configured.isBlank()) return configured;
        String cached = path;
        if (cached != null) return cached;
        synchronized (Ffmpeg.class) {
            if (path != null) return path;
            String found = null;
            try {
                found = com.dreamdisplays.media.player.process.FFmpegBinary.INSTANCE.getPath();
            } catch (RuntimeException | LinkageError e) {
                DdBeam.LOGGER.warn("Dream Displays' FFmpeg is not available ({}); using the one on the PATH", e.toString());
            }
            if (found != null && !found.isBlank()) {
                path = found;
                DdBeam.LOGGER.info("FFmpeg: {}", path);
                return path;
            }
            DdBeam.LOGGER.info("FFmpeg: ffmpeg (PATH)");
            return "ffmpeg";
        }
    }

    /** Whether this FFmpeg has a filter (cached once probe succeeds). Blocks: not on the render thread. */
    public static boolean hasFilter(String name) {
        Boolean cached = FILTERS.get(name);
        if (cached != null) return cached;
        try {
            Result res = runResult(List.of("-filters"), 8000);
            if (!res.ok()) return false;
            boolean found = false;
            for (String line : res.output().split("\\R")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2 && parts[1].equals(name)) {
                    found = true;
                    break;
                }
            }
            FILTERS.put(name, found);
            return found;
        } catch (IOException e) {
            DdBeam.LOGGER.warn("Could not ask FFmpeg for its filters: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /** Whether this FFmpeg can decode [name] (e.g. "hevc"). Blocks: not on the render thread. */
    public static boolean hasDecoder(String name) {
        Boolean cached = DECODERS.get(name);
        if (cached != null) return cached;
        try {
            Result res = runResult(List.of("-decoders"), 8000);
            if (!res.ok()) return false;
            boolean found = false;
            for (String line : res.output().split("\\R")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2 && parts[1].equals(name)) {
                    found = true;
                    break;
                }
            }
            DECODERS.put(name, found);
            return found;
        } catch (IOException e) {
            DdBeam.LOGGER.warn("Could not ask FFmpeg for its decoders: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /** Runs FFmpeg with these arguments and returns what it wrote to stderr/stdout. */
    public static String run(List<String> args, long timeoutMs) throws IOException, InterruptedException {
        return runResult(args, timeoutMs).output();
    }

    /** Runs FFmpeg with these arguments and returns exit status, timeout flag, and capped output. */
    public static Result runResult(List<String> args, long timeoutMs) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(path());
        command.add("-hide_banner");
        command.addAll(args);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.PIPE).start();
        try {
            process.getOutputStream().close();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                byte[] buf = new byte[8192];
                try (InputStream in = process.getInputStream()) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        int room = MAX_PROBE_BYTES - out.size();
                        if (room > 0) out.write(buf, 0, Math.min(n, room));
                    }
                } catch (IOException ignored) {
                }
            }, "ddbeam-ffmpeg-probe");
            reader.setDaemon(true);
            reader.start();
            boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) process.destroyForcibly();
            reader.join(1000);
            int code = finished ? process.exitValue() : -1;
            return new Result(code, !finished, out.toString(StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
