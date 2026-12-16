package dev.xcrafttm.ddbeam.client.capture;

import dev.xcrafttm.ddbeam.DdBeam;
import dev.xcrafttm.ddbeam.client.BeamConfig;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One FFmpeg process that captures a source and writes it as a stream of JPEG frames ({@code mpjpeg}: every frame
 * comes with its length, so frames are cut exactly). The frames go to {@code onFrame} on the reader thread.
 */
public final class FfmpegCapture implements AutoCloseable {
    /** Tracks every live capture subprocess so the JVM shutdown hook never leaves orphaned ffmpeg/helper processes. */
    private static final Set<Process> ACTIVE_PROCESSES = ConcurrentHashMap.newKeySet();

    private final CaptureSource source;
    private final int width, height, fps;
    private final Consumer<byte[]> onFrame;
    private final Consumer<byte[]> onStream;
    private final Consumer<String> onEnd;
    private final Object lock = new Object();
    private volatile boolean streaming;
    private ServerSocket streamSocket;
    private final ArrayDeque<String> lastLines = new ArrayDeque<>();
    private Process process;
    private volatile boolean closed;
    private volatile long frames;
    private volatile int exitCode = -1;

    public FfmpegCapture(CaptureSource source, int width, int height, int fps, Consumer<byte[]> onFrame, Consumer<String> onEnd) {
        this(source, width, height, fps, onFrame, null, onEnd);
    }

    public FfmpegCapture(CaptureSource source, int width, int height, int fps, Consumer<byte[]> onFrame,
                         Consumer<byte[]> onStream, Consumer<String> onEnd) {
        this.source = source;
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.onFrame = onFrame;
        this.onStream = onStream;
        this.onEnd = onEnd;
    }

    /** Called from the JVM shutdown hook: forcefully kills any remaining capture processes and their descendants. */
    public static void killAllActive() {
        for (Process p : ACTIVE_PROCESSES) {
            destroyTree(p, true);
        }
        ACTIVE_PROCESSES.clear();
    }

    public static void destroyTree(Process p, boolean force) {
        if (p == null) return;
        try {
            p.descendants().forEach(h -> {
                if (force) h.destroyForcibly();
                else h.destroy();
            });
        } catch (RuntimeException ignored) {
        }
        if (force) p.destroyForcibly();
        else p.destroy();
    }

    public boolean streaming() {
        return streaming;
    }

    public long frames() {
        return frames;
    }

    public int exitCode() {
        return exitCode;
    }

    public CaptureSource source() {
        return source;
    }

    private volatile String codec = VideoEncoder.H264, encoderInUse;

    public void useCodec(String codec) {
        this.codec = codec;
    }

    private String streamEncoder() {
        String encoder = VideoEncoder.get(codec);
        if (encoder == null && !codec.equals(VideoEncoder.H264)) encoder = VideoEncoder.get(VideoEncoder.H264);
        encoderInUse = encoder;
        return encoder;
    }

    public String streamCodec() {
        String encoder = encoderInUse;
        return encoder == null ? "" : VideoEncoder.codecOf(encoder);
    }

    private String filter() {
        return scaleFilter() + ",format=yuvj420p";
    }

    private String scaleFilter() {
        String size = width + ":" + height;
        String fit = BeamConfig.get().fit;
        String scale = switch ((fit == null ? "fit" : fit).toLowerCase(Locale.ROOT)) {
            case "stretch" -> "scale=" + size;
            case "fill" -> "scale=" + size + ":force_original_aspect_ratio=increase,crop=" + size;
            default -> "scale=" + size + ":force_original_aspect_ratio=decrease,pad=" + size + ":(ow-iw)/2:(oh-ih)/2:black";
        };
        return "fps=" + fps + "," + scale + ",setsar=1";
    }

    /** Starts FFmpeg and its reader threads; blocks while FFmpeg is located (do not call it on the render thread). */
    public void start() throws IOException {
        if (closed) return;
        int quality = Math.max(2, Math.min(31, BeamConfig.get().quality));
        List<String> command = new ArrayList<>();
        java.nio.file.Path helper = null;
        if (source.portal()) {
            try {
                helper = WaylandPortal.helper();
            } catch (IOException e) {
                DdBeam.LOGGER.warn("Native Wayland helper unavailable ({}); falling back to Python helper", e.toString());
            }
        }
        ServerSocket pendingSocket = null;
        int acceptMs = 15_000;
        if (source.portal() && helper == null) {
            command.addAll(List.of("python3", WaylandPortal.script().toString(), Integer.toString(width), Integer.toString(height),
                    Integer.toString(fps), Integer.toString(Math.max(30, 100 - quality * 3)), BeamConfig.get().showCursor ? "1" : "0",
                    source.kind() == CaptureSource.Kind.WINDOW ? "2" : "1", WaylandPortal.tokenFile(source.kind()).toString()));
        } else {
            if (helper != null) {
                command.addAll(List.of(helper.toString(), Integer.toString(fps), BeamConfig.get().showCursor ? "1" : "0",
                        source.kind() == CaptureSource.Kind.WINDOW ? "2" : "1", WaylandPortal.tokenFile(source.kind()).toString(), "--"));
            }
            command.add(Ffmpeg.path());
            command.addAll(List.of("-hide_banner", "-loglevel", "error"));
            if (helper == null) command.add("-nostdin");
            String encoder = onStream != null ? streamEncoder() : null;
            if (encoder != null) command.addAll(VideoEncoder.deviceArgs(encoder));
            command.addAll(source.inputArgs(fps));
            if (encoder != null) {
                // Explicitly bind IPv4 127.0.0.1 so IPv6-preferring JVMs match FFmpeg's tcp://127.0.0.1
                pendingSocket = new ServerSocket(0, 1, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
                synchronized (lock) {
                    if (closed) {
                        closeQuietly(pendingSocket);
                        return;
                    }
                    streamSocket = pendingSocket;
                }
                int kbps = VideoEncoder.bitrateKbps(width, height, fps);
                command.addAll(List.of("-an", "-filter_complex", "[0:v]" + scaleFilter()
                                + ",split=2[a][b];[a]format=yuvj420p[local];[b]format=" + VideoEncoder.inputFormat(encoder) + "[net]",
                        "-map", "[local]", "-c:v", "mjpeg", "-q:v", Integer.toString(quality), "-f", "mpjpeg", "pipe:1",
                        "-map", "[net]"));
                command.addAll(VideoEncoder.options(encoder, kbps, fps));
                command.addAll(List.of("-f", "mpegts", "-mpegts_start_pid", "256", "-mpegts_pmt_start_pid", "4096",
                        "-muxdelay", "0", "-muxpreload", "0", "-flush_packets", "1",
                        "tcp://127.0.0.1:" + pendingSocket.getLocalPort()));
                streaming = true;
                acceptMs = helper != null ? 600_000 : 15_000;
            } else {
                command.addAll(List.of("-an", "-vf", filter(), "-c:v", "mjpeg",
                        "-q:v", Integer.toString(quality), "-f", "mpjpeg", "pipe:1"));
            }
        }
        DdBeam.LOGGER.info("Capturing {}: {}", source.kind(), String.join(" ", command));
        Process started;
        try {
            started = new ProcessBuilder(command).start();
        } catch (IOException e) {
            close();
            throw e;
        }
        synchronized (lock) {
            if (closed) {
                destroyTree(started, true);
                closeQuietly(streamSocket);
                streamSocket = null;
                return;
            }
            process = started;
            ACTIVE_PROCESSES.add(started);
        }
        if (pendingSocket != null) {
            ServerSocket sock = pendingSocket;
            int timeout = acceptMs;
            Thread stream = new Thread(() -> readStream(sock, timeout), "ddbeam-ffmpeg-stream");
            stream.setDaemon(true);
            stream.start();
        }
        Thread errors = new Thread(() -> readErrors(started), "ddbeam-ffmpeg-log");
        errors.setDaemon(true);
        errors.start();
        Thread framesThread = new Thread(() -> readFrames(started), "ddbeam-ffmpeg-frames");
        framesThread.setDaemon(true);
        framesThread.start();
    }

    private void readStream(ServerSocket socket, int acceptMs) {
        try (socket) {
            socket.setSoTimeout(acceptMs);
            try (Socket client = socket.accept(); InputStream in = client.getInputStream()) {
                byte[] buf = new byte[64 * 1024];
                ByteArrayOutputStream pending = new ByteArrayOutputStream(128 * 1024);
                int n;
                while (!closed && (n = in.read(buf)) != -1) {
                    pending.write(buf, 0, n);
                    if (pending.size() >= 64 * 1024 || in.available() == 0) {
                        onStream.accept(pending.toByteArray());
                        pending.reset();
                    }
                }
            }
        } catch (IOException e) {
            if (!closed) DdBeam.LOGGER.warn("The stream for the other players stopped: {}", e.toString());
        }
    }

    private void readErrors(Process p) {
        try (InputStreamReader in = new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8)) {
            StringBuilder line = new StringBuilder();
            int c;
            while ((c = in.read()) != -1) {
                if (c == '\n' || c == '\r') {
                    flushErrorLine(line);
                } else if (line.length() < 1024) {
                    line.append((char) c);
                }
            }
            flushErrorLine(line);
        } catch (IOException ignored) {
        }
    }

    private void flushErrorLine(StringBuilder line) {
        String text = line.toString().trim();
        line.setLength(0);
        if (text.isEmpty()) return;
        synchronized (lastLines) {
            lastLines.addLast(text);
            if (lastLines.size() > 6) lastLines.removeFirst();
        }
        DdBeam.LOGGER.warn("FFmpeg: {}", text);
    }

    private void readFrames(Process p) {
        try (InputStream in = new BufferedInputStream(p.getInputStream(), 1 << 16)) {
            while (!closed) {
                int length = readHeader(in);
                if (length < 0) break;
                byte[] jpeg = in.readNBytes(length);
                if (jpeg.length < length) break;
                frames++;
                onFrame.accept(jpeg);
            }
        } catch (IOException | RuntimeException e) {
            if (!closed) DdBeam.LOGGER.warn("Reading the capture failed: {}", e.toString());
        } finally {
            ACTIVE_PROCESSES.remove(p);
        }
        if (!closed) {
            try {
                p.waitFor(2, TimeUnit.SECONDS);
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
            }
            String last;
            synchronized (lastLines) {
                last = String.join("\n", lastLines);
            }
            if (!p.isAlive()) exitCode = p.exitValue();
            onEnd.accept(last);
        }
    }

    private static int readHeader(InputStream in) throws IOException {
        int length = -1;
        boolean inHeaders = false;
        while (true) {
            String line = readLine(in);
            if (line == null) return -1;
            if (!inHeaders) {
                if (line.startsWith("--")) inHeaders = true;
                continue;
            }
            if (line.isEmpty()) {
                if (length >= 0) return length;
                inHeaders = false;
                continue;
            }
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("content-length")) {
                length = Integer.parseInt(line.substring(colon + 1).trim());
                if (length <= 0 || length > 16 << 20) throw new IOException("bad frame length " + length);
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return line.toString().replace("\r", "");
            if (line.length() < 1024) line.append((char) c);
        }
        return line.isEmpty() ? null : line.toString();
    }

    @Override
    public void close() {
        ServerSocket socket;
        Process p;
        synchronized (lock) {
            closed = true;
            socket = streamSocket;
            streamSocket = null;
            p = process;
            process = null;
        }
        closeQuietly(socket);
        if (p == null) return;
        destroyTree(p, false);
        Thread killer = new Thread(() -> {
            try {
                if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) destroyTree(p, true);
            } catch (InterruptedException ignored) {
                destroyTree(p, true);
            } finally {
                ACTIVE_PROCESSES.remove(p);
            }
        }, "ddbeam-ffmpeg-stop");
        killer.setDaemon(true);
        killer.start();
    }

    private static void closeQuietly(ServerSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public String toString() {
        return source.kind() + " " + width + "x" + height + "@" + fps;
    }
}
