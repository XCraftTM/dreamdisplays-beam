package dev.xcrafttm.ddbeam.client.ui;

import dev.xcrafttm.ddbeam.DdBeam;
import dev.xcrafttm.ddbeam.client.capture.CaptureSource;
import dev.xcrafttm.ddbeam.client.capture.Ffmpeg;
import net.minecraft.client.Minecraft;
import dev.xcrafttm.ddbeam.client.cast.Textures;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * One still picture per source for the cast dialog: FFmpeg grabs a single frame (one source after the other, so a
 * camera is never opened twice at once), the texture is made on the render thread.
 */
final class Thumbnails {
    static final int WIDTH = 320, HEIGHT = 180;

    private static final ExecutorService GRABBER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "ddbeam-thumbnails");
        thread.setDaemon(true);
        return thread;
    });
    private record Entry(Object id, Textures.Tex texture) {
    }

    /** Uploaded thumbnail textures by source key (render thread). */
    private static final Map<String, Entry> TEXTURES = new HashMap<>();
    private static final Map<String, Long> REQUESTED = new HashMap<>();
    private static int generation;

    private Thumbnails() {
    }

    /** The newest picture of this source, or null; asks for a new one when the last is older than {@code maxAgeMs}. */
    static Object get(CaptureSource source, long maxAgeMs) {
        String key = source.key();
        Long at = REQUESTED.get(key);
        long now = System.currentTimeMillis();
        if (!source.portal() && (at == null || now - at > maxAgeMs)) {
            REQUESTED.put(key, now);
            GRABBER.execute(() -> grab(source, key));
        }
        Entry entry = TEXTURES.get(key);
        return entry == null ? null : entry.id();
    }

    private static void grab(CaptureSource source, String key) {
        try {
            List<String> command = new ArrayList<>();
            command.add(Ffmpeg.path());
            command.addAll(List.of("-hide_banner", "-loglevel", "error", "-nostdin"));
            command.addAll(source.inputArgs(source.kind() == CaptureSource.Kind.TEST ? 30 : 10, true));
            command.addAll(List.of("-frames:v", "1", "-an", "-vf",
                    "scale=" + WIDTH + ":" + HEIGHT + ":force_original_aspect_ratio=decrease,pad=" + WIDTH + ":" + HEIGHT
                            + ":(ow-iw)/2:(oh-ih)/2:black,format=yuvj420p",
                    "-c:v", "mjpeg", "-q:v", "4", "-f", "image2pipe", "pipe:1"));
            Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = process.getInputStream()) {
                in.transferTo(out);
            }
            if (!process.waitFor(8, TimeUnit.SECONDS)) process.destroyForcibly();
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
            if (pixels == null) return;
            ByteBuffer frame = pixels;
            Minecraft.getInstance().execute(() -> upload(key, frame, w, h));
        } catch (Exception e) {
            DdBeam.LOGGER.debug("No thumbnail for {}: {}", key, e.toString());
        }
    }

    private static void upload(String key, ByteBuffer pixels, int w, int h) {
        try {
            Textures.Tex texture = Textures.create(w, h);
            Textures.write(texture, pixels, w, h);
            Object id = Textures.register("thumbnail/" + (++generation), texture);
            Entry old = TEXTURES.put(key, new Entry(id, texture));
            if (old != null) Textures.release(old.id(), old.texture());
        } finally {
            STBImage.stbi_image_free(pixels);
        }
    }
}
