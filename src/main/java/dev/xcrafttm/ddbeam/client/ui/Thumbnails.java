package dev.xcrafttm.ddbeam.client.ui;

import dev.xcrafttm.ddbeam.DdBeam;
import dev.xcrafttm.ddbeam.client.capture.CaptureSource;
import dev.xcrafttm.ddbeam.client.capture.Ffmpeg;
import dev.xcrafttm.ddbeam.client.cast.Casts;
import dev.xcrafttm.ddbeam.client.cast.LocalCast;
import dev.xcrafttm.ddbeam.client.cast.Textures;
import net.minecraft.client.Minecraft;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One still picture per source for the cast dialog: FFmpeg grabs a single frame (one source after the other, so a
 * camera is never opened twice at once), the texture is made on the render thread.
 */
public final class Thumbnails {
    static final int WIDTH = 320, HEIGHT = 180;
    private static final int MAX_JPEG_BYTES = 4 << 20;

    private static final ExecutorService GRABBER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "ddbeam-thumbnails");
        thread.setDaemon(true);
        return thread;
    });

    private record Entry(Object id, Textures.Tex texture, int width, int height) {
    }

    /** Uploaded thumbnail textures by source key (render thread). */
    private static final Map<String, Entry> TEXTURES = new HashMap<>();
    private static final Map<String, Long> REQUESTED = new HashMap<>();
    private static final Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger EPOCH = new AtomicInteger();
    private static int generation;

    private Thumbnails() {
    }

    /** The newest picture of this source, or null; asks for a new one when the last is older than {@code maxAgeMs}. */
    static Object get(CaptureSource source, long maxAgeMs) {
        String key = source.key();
        // Do not probe a camera that is currently being captured by an active cast (exclusive device access)
        LocalCast live = Casts.local();
        boolean busyCamera = source.kind() == CaptureSource.Kind.CAMERA && live != null && key.equals(live.source.key());
        Long at = REQUESTED.get(key);
        long now = System.currentTimeMillis();
        if (!source.portal() && !busyCamera && (at == null || now - at > maxAgeMs) && IN_FLIGHT.add(key)) {
            REQUESTED.put(key, now);
            int epoch = EPOCH.get();
            GRABBER.execute(() -> {
                try {
                    if (EPOCH.get() == epoch) grab(source, key, epoch);
                } finally {
                    IN_FLIGHT.remove(key);
                }
            });
        }
        Entry entry = TEXTURES.get(key);
        return entry == null ? null : entry.id();
    }

    /** Releases all cached thumbnail GPU textures (render thread; called when the dialog closes or world unloads). */
    public static void clear() {
        EPOCH.incrementAndGet();
        for (Entry entry : TEXTURES.values()) {
            Textures.release(entry.id(), entry.texture());
        }
        TEXTURES.clear();
        REQUESTED.clear();
    }

    private static void grab(CaptureSource source, String key, int epoch) {
        Process process = null;
        try {
            List<String> command = new ArrayList<>();
            command.add(Ffmpeg.path());
            command.addAll(List.of("-hide_banner", "-loglevel", "error", "-nostdin"));
            command.addAll(source.inputArgs(source.kind() == CaptureSource.Kind.TEST ? 30 : 10, true));
            command.addAll(List.of("-frames:v", "1", "-an", "-vf",
                    "scale=" + WIDTH + ":" + HEIGHT + ":force_original_aspect_ratio=decrease,pad=" + WIDTH + ":" + HEIGHT
                            + ":(ow-iw)/2:(oh-ih)/2:black,format=yuvj420p",
                    "-c:v", "mjpeg", "-q:v", "4", "-f", "image2pipe", "pipe:1"));
            process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            Process started = process;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread drain = new Thread(() -> {
                byte[] buf = new byte[16384];
                try (InputStream in = started.getInputStream()) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (out.size() + n > MAX_JPEG_BYTES) {
                            started.destroyForcibly();
                            break;
                        }
                        out.write(buf, 0, n);
                    }
                } catch (IOException ignored) {
                }
            }, "ddbeam-thumb-read");
            drain.setDaemon(true);
            drain.start();
            if (!started.waitFor(8, TimeUnit.SECONDS)) {
                started.destroyForcibly();
                started.waitFor(1, TimeUnit.SECONDS);
            }
            drain.join(500);
            if (EPOCH.get() != epoch) return;
            byte[] jpeg = out.toByteArray();
            if (jpeg.length == 0) return;
            ByteBuffer data = MemoryUtil.memAlloc(jpeg.length);
            ByteBuffer pixels;
            int w, h;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                data.put(jpeg).flip();
                IntBuffer pw = stack.mallocInt(1), ph = stack.mallocInt(1), pc = stack.mallocInt(1);
                pixels = STBImage.stbi_load_from_memory(data, pw, ph, pc, 4);
                w = pw.get(0);
                h = ph.get(0);
            } finally {
                MemoryUtil.memFree(data);
            }
            if (pixels == null || w <= 0 || h <= 0) {
                if (pixels != null) STBImage.stbi_image_free(pixels);
                return;
            }
            ByteBuffer frame = pixels;
            Minecraft.getInstance().execute(() -> upload(key, frame, w, h, epoch));
        } catch (Exception e) {
            if (process != null && process.isAlive()) process.destroyForcibly();
            DdBeam.LOGGER.debug("No thumbnail for {}: {}", key, e.toString());
        }
    }

    private static void upload(String key, ByteBuffer pixels, int w, int h, int epoch) {
        try {
            if (EPOCH.get() != epoch) return;
            Entry existing = TEXTURES.get(key);
            if (existing != null && existing.width() == w && existing.height() == h) {
                Textures.write(existing.texture(), pixels, w, h);
                return;
            }
            Textures.Tex texture = Textures.create(w, h);
            Object id = null;
            try {
                Textures.write(texture, pixels, w, h);
                id = Textures.register("thumbnail/" + (++generation), texture);
            } catch (RuntimeException e) {
                Textures.release(id, texture);
                throw e;
            }
            Entry old = TEXTURES.put(key, new Entry(id, texture, w, h));
            if (old != null) Textures.release(old.id(), old.texture());
        } finally {
            STBImage.stbi_image_free(pixels);
        }
    }
}
