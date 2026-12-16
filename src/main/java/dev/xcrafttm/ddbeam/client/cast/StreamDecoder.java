package dev.xcrafttm.ddbeam.client.cast;

import dev.xcrafttm.ddbeam.DdBeam;
import dev.xcrafttm.ddbeam.client.capture.Ffmpeg;
import dev.xcrafttm.ddbeam.net.TsUnits;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Decodes another player's H.264/HEVC cast stream: the pieces go into an FFmpeg process (Dream Displays' FFmpeg, with
 * hardware decoding where there is some), raw RGBA frames of the cast's size come out and go to the feed.
 * <p>
 * A player usually comes in while a cast runs, in the middle of the stream. FFmpeg needs the stream's parameters
 * (SPS) right away to start, so the pieces are held back until the next key frame's SPS (one every two seconds) and
 * fed from the MPEG-TS table (PAT) just before it.
 */
final class StreamDecoder {
    /** More than this waiting for FFmpeg means it fell behind: drop it and pick up at the next key frame. */
    private static final long MAX_QUEUED = 8L << 20;
    private static final int MAX_WAIT = 4 << 20;
    private static final int KEEP_WAIT = 1 << 20;
    private static final int TS = TsUnits.TS;
    private static final byte[] END = new byte[0];

    final int width, height;
    private final CastFeed feed;
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
    private final AtomicLong queued = new AtomicLong();
    private final ArrayDeque<String> lastErrors = new ArrayDeque<>();
    private volatile Process process;
    private volatile boolean closed, dead;

    /** Client thread: incremental buffer before the first usable key frame (avoids O(N^2) rescanning). */
    private boolean awaitingKey = true;
    private byte[] waitBuf = new byte[65536];
    private int waitLen;
    private int waitSync = -1;
    private int waitPos;
    private int waitLastPat = -1;
    private final byte[] carry = new byte[4];
    private int carryLen;

    StreamDecoder(CastFeed feed, int width, int height) {
        this.feed = feed;
        this.width = width;
        this.height = height;
        Thread starter = new Thread(this::run, "ddbeam-stream-decoder");
        starter.setDaemon(true);
        starter.start();
    }

    /** True once FFmpeg ended: the next piece starts a new decoder. */
    boolean dead() {
        return dead;
    }

    /** A piece of the stream, in order. Client thread. */
    void write(byte[] data) {
        if (closed || dead || data == null || data.length == 0) return;
        if (awaitingKey) {
            appendWait(data);
            int from = scanWaitForStart();
            if (from < 0) {
                if (waitLen > MAX_WAIT) compactWait();
                return;
            }
            byte[] slice = Arrays.copyOfRange(waitBuf, from, waitLen);
            resetWait(false);
            data = slice;
        }
        if (queued.addAndGet(data.length) > MAX_QUEUED) {
            // FFmpeg cannot keep up: what waits is dropped, and the stream picks up again at the next key frame
            // (going on in the middle of a frame would show broken pictures up to there)
            queue.clear();
            queued.set(0);
            resetWait(true);
            write(data);
            return;
        }
        queue.add(data);
    }

    private void appendWait(byte[] data) {
        int needed = waitLen + data.length;
        if (needed > waitBuf.length) {
            int cap = waitBuf.length;
            while (cap < needed) cap = Math.max(cap * 2, needed);
            waitBuf = Arrays.copyOf(waitBuf, cap);
        }
        System.arraycopy(data, 0, waitBuf, waitLen, data.length);
        waitLen = needed;
    }

    private void compactWait() {
        int drop = waitLen - KEEP_WAIT;
        if (waitSync >= 0 && drop > waitSync) {
            drop = waitSync + ((drop - waitSync) / TS) * TS;
        }
        if (drop <= 0 || drop >= waitLen) {
            resetWait(true);
            return;
        }
        System.arraycopy(waitBuf, drop, waitBuf, 0, waitLen - drop);
        waitLen -= drop;
        waitSync = waitSync >= drop ? waitSync - drop : -1;
        waitPos = Math.max(0, waitPos - drop);
        waitLastPat = waitLastPat >= drop ? waitLastPat - drop : -1;
        if (waitSync < 0) carryLen = 0;
    }

    private void resetWait(boolean awaiting) {
        awaitingKey = awaiting;
        waitLen = 0;
        waitSync = -1;
        waitPos = 0;
        waitLastPat = -1;
        carryLen = 0;
        if (!awaiting && waitBuf.length > 65536) waitBuf = new byte[0];
        else if (awaiting && waitBuf.length == 0) waitBuf = new byte[65536];
    }

    /** Incrementally scans newly arrived TS packets in {@link #waitBuf} for the last PAT before a keyframe NAL. */
    private int scanWaitForStart() {
        if (waitSync < 0) {
            for (int i = 0; i + 2 * TS < waitLen; i++) {
                if (waitBuf[i] == 0x47 && waitBuf[i + TS] == 0x47 && waitBuf[i + 2 * TS] == 0x47) {
                    waitSync = i;
                    waitPos = i;
                    waitLastPat = -1;
                    carryLen = 0;
                    break;
                }
            }
            if (waitSync < 0) return -1;
        }
        while (waitPos + TS <= waitLen) {
            int p = waitPos;
            if (waitBuf[p] != 0x47) {
                // Lost sync: rescan from the next byte
                int resync = -1;
                for (int i = p + 1; i + 2 * TS < waitLen; i++) {
                    if (waitBuf[i] == 0x47 && waitBuf[i + TS] == 0x47 && waitBuf[i + 2 * TS] == 0x47) {
                        resync = i;
                        break;
                    }
                }
                if (resync < 0) {
                    waitSync = -1;
                    waitLastPat = -1;
                    carryLen = 0;
                    return -1;
                }
                waitSync = resync;
                waitPos = resync;
                waitLastPat = -1;
                carryLen = 0;
                continue;
            }
            waitPos += TS;
            int pid = ((waitBuf[p + 1] & 0x1F) << 8) | (waitBuf[p + 2] & 0xFF);
            if (pid == 0) {
                waitLastPat = p;
                carryLen = 0;
                continue;
            }
            if (waitLastPat < 0 || pid == 0x1000) continue;
            if (packetHasKeyNal(waitBuf, p, carry, carryLen)) return waitLastPat;
            carryLen = updateCarry(waitBuf, p, carry);
        }
        return -1;
    }

    private static int payloadStart(byte[] d, int p) {
        int afc = (d[p + 3] >> 4) & 0x3;
        if ((afc & 1) == 0) return -1;
        int payload = p + 4;
        if (afc == 3) payload += 1 + (d[p + 4] & 0xFF);
        return payload < p + TS ? payload : -1;
    }

    private static boolean packetHasKeyNal(byte[] d, int p, byte[] prev, int prevLen) {
        int payload = payloadStart(d, p);
        if (payload < 0) return false;
        int end = p + TS;
        int len = end - payload;
        // Check NAL start codes crossing the boundary between the previous TS packet's tail and this packet's payload
        if (prevLen > 0) {
            int combined = prevLen + Math.min(4, len);
            for (int start = 0; start + 4 < combined; start++) {
                int b0 = start < prevLen ? prev[start] : d[payload + start - prevLen];
                int b1 = start + 1 < prevLen ? prev[start + 1] : d[payload + start + 1 - prevLen];
                int b2 = start + 2 < prevLen ? prev[start + 2] : d[payload + start + 2 - prevLen];
                int b3 = start + 3 < prevLen ? prev[start + 3] : d[payload + start + 3 - prevLen];
                int b4 = start + 4 < prevLen ? prev[start + 4] : d[payload + start + 4 - prevLen];
                if (b0 == 0 && b1 == 0 && b2 == 1 && TsUnits.isKeyNal(b3 & 0xFF, b4 & 0xFF)) return true;
            }
        }
        for (int i = payload; i + 4 < end; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1 && TsUnits.isKeyNal(d[i + 3] & 0xFF, d[i + 4] & 0xFF)) {
                return true;
            }
        }
        return false;
    }

    private static int updateCarry(byte[] d, int p, byte[] dst) {
        int payload = payloadStart(d, p);
        if (payload < 0) return 0;
        int end = p + TS;
        int keep = Math.min(4, end - payload);
        System.arraycopy(d, end - keep, dst, 0, keep);
        return keep;
    }

    /**
     * Where FFmpeg can start: the last PAT packet before a packet that holds a key frame's parameters (an H.264 SPS, or
     * HEVC's VPS or SPS, see {@link TsUnits#isKeyNal}), or -1.
     * MPEG-TS packets are 188 bytes, each starting with 0x47.
     */
    static int startOf(byte[] d) {
        int sync = -1;
        for (int i = 0; i + 2 * TS < d.length; i++) {
            if (d[i] == 0x47 && d[i + TS] == 0x47 && d[i + 2 * TS] == 0x47) {
                sync = i;
                break;
            }
        }
        if (sync < 0) return -1;
        int lastPat = -1;
        byte[] prev = new byte[4];
        int prevLen = 0;
        for (int p = sync; p + TS <= d.length; p += TS) {
            if (d[p] != 0x47) return -1;
            int pid = ((d[p + 1] & 0x1F) << 8) | (d[p + 2] & 0xFF);
            if (pid == 0) {
                lastPat = p;
                prevLen = 0;
                continue;
            }
            if (lastPat < 0 || pid == 0x1000) continue;
            if (packetHasKeyNal(d, p, prev, prevLen)) return lastPat;
            prevLen = updateCarry(d, p, prev);
        }
        return -1;
    }

    private void run() {
        Process p = null;
        try {
            List<String> command = List.of(Ffmpeg.path(), "-hide_banner", "-loglevel", "error",
                    // no "-fflags nobuffer": it throws away what FFmpeg reads while probing, the very key frame it starts at
                    "-fflags", "discardcorrupt", "-flags", "low_delay", "-probesize", "500000", "-analyzeduration", "0",
                    "-hwaccel", "auto", "-f", "mpegts", "-i", "pipe:0",
                    "-an", "-sn", "-vf", "scale=" + width + ":" + height, "-pix_fmt", "rgba", "-fps_mode", "passthrough",
                    "-f", "rawvideo", "pipe:1");
            try {
                p = new ProcessBuilder(command).start();
            } catch (Exception e) {
                DdBeam.LOGGER.warn("Could not start the decoder for a cast: {}", e.toString());
                return;
            }
            process = p;
            if (closed) {
                p.destroyForcibly();
                return;
            }
            Process proc = p;
            Thread writer = new Thread(() -> writeLoop(proc), "ddbeam-stream-writer");
            writer.setDaemon(true);
            writer.start();
            Thread errors = new Thread(() -> readErrors(proc), "ddbeam-stream-log");
            errors.setDaemon(true);
            errors.start();
            int frameBytes = width * height * 4;
            try (InputStream in = proc.getInputStream()) {
                byte[] chunk = new byte[256 * 1024];
                while (!closed) {
                    ByteBuffer frame = MemoryUtil.memAlloc(frameBytes);
                    boolean handedOff = false;
                    try {
                        int got = 0;
                        while (got < frameBytes) {
                            int n = in.read(chunk, 0, Math.min(chunk.length, frameBytes - got));
                            if (n < 0) break;
                            frame.put(got, chunk, 0, n);
                            got += n;
                        }
                        if (got < frameBytes) break;
                        feed.submitDecoded(frame, width, height);
                        handedOff = true;
                    } finally {
                        if (!handedOff) MemoryUtil.memFree(frame);
                    }
                }
            } catch (IOException ignored) {
            }
        } finally {
            dead = true;
            queue.offer(END);
            if (p != null && !closed) {
                try {
                    p.waitFor(1, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                String why;
                synchronized (lastErrors) {
                    why = String.join(" | ", lastErrors);
                }
                DdBeam.LOGGER.warn("The decoder of a cast stopped (exit {}): {}", p.isAlive() ? "-" : p.exitValue(), why.isEmpty() ? "-" : why);
                p.destroyForcibly();
            }
        }
    }

    private void readErrors(Process p) {
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(p.getErrorStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (lastErrors) {
                    lastErrors.addLast(line.trim());
                    if (lastErrors.size() > 4) lastErrors.removeFirst();
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void writeLoop(Process p) {
        try (OutputStream out = p.getOutputStream()) {
            while (!closed && !dead) {
                byte[] data = queue.poll(500, TimeUnit.MILLISECONDS);
                if (data == null) continue;
                if (data == END) break;
                queued.addAndGet(-data.length);
                out.write(data);
                out.flush();
            }
        } catch (IOException | InterruptedException ignored) {
        }
    }

    void close() {
        closed = true;
        queue.clear();
        queued.set(0);
        queue.offer(END);
        Process p = process;
        if (p != null) p.destroyForcibly();
    }
}
