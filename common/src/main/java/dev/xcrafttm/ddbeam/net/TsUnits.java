package dev.xcrafttm.ddbeam.net;

import java.io.ByteArrayOutputStream;
import java.util.function.Consumer;

/**
 * Where a cast's video stream (MPEG-TS as Beam's encoder writes it: H.264 or HEVC on PID 0x100, its tables on PID 0
 * and 0x1000) may be thinned out without broken pictures. The stream is cut into units, each one frame with the tables
 * written before it, and sent in pieces that start at a unit or continue one. A connection that cannot keep up drops
 * whole units, and after a dropped unit everything up to the next key frame (a unit with the stream's parameters, SPS),
 * so its players see the last whole picture a little longer instead of a broken one.
 */
public final class TsUnits {
    public static final int TS = 188;
    /** The video's packet id, set on FFmpeg's muxer ({@code -mpegts_start_pid}). */
    public static final int VIDEO_PID = 0x100;

    private TsUnits() {
    }

    public static int pid(byte[] d, int p) {
        return ((d[p + 1] & 0x1F) << 8) | (d[p + 2] & 0xFF);
    }

    /** Whether the TS packet at [p] starts a payload (a table or a frame). */
    public static boolean unitStart(byte[] d, int p) {
        return (d[p + 1] & 0x40) != 0;
    }

    /** Whether a piece begins a unit: its first packet is a PAT or the start of a frame. */
    public static boolean startsUnit(byte[] piece) {
        if (piece.length < TS || piece[0] != 0x47) return false;
        int pid = pid(piece, 0);
        return pid == 0 || (pid == VIDEO_PID && unitStart(piece, 0));
    }

    /**
     * Whether the TS packets of [piece] hold a sequence parameter set: H.264 NAL type 7, or HEVC's VPS or SPS.
     * Carries the last 4 payload bytes across consecutive video TS packets so start codes split across a 188-byte
     * boundary are still detected.
     */
    public static boolean holdsKey(byte[] piece) {
        int b0 = -1, b1 = -1, b2 = -1, b3 = -1;
        for (int p = 0; p + TS <= piece.length; p += TS) {
            if (piece[p] != 0x47 || pid(piece, p) != VIDEO_PID) continue;
            int afc = (piece[p + 3] >> 4) & 0x3;
            // afc == 0 (reserved) and afc == 2 (adaptation only) carry no payload
            if ((afc & 1) == 0) continue;
            int payload = p + 4 + (afc == 3 ? 1 + (piece[p + 4] & 0xFF) : 0);
            int end = p + TS;
            if (payload >= end) continue;
            for (int i = payload; i < end; i++) {
                int b4 = piece[i] & 0xFF;
                if (b0 == 0 && b1 == 0 && b2 == 1 && isKeyNal(b3, b4)) return true;
                b0 = b1;
                b1 = b2;
                b2 = b3;
                b3 = b4;
            }
        }
        return false;
    }

    /**
     * Whether a NAL header (the two bytes after a start code) begins a key frame's parameters: an H.264 SPS (type 7,
     * which never has nal_ref_idc 0), or HEVC's VPS or SPS (types 32, 33 of layer 0, temporal id 0). The two codecs'
     * headers do not overlap there: an H.264 slice read as HEVC can look like type 32, but its second byte never is 1.
     */
    public static boolean isKeyNal(int b0, int b1) {
        if (b0 == 0x27 || b0 == 0x47 || b0 == 0x67) return true;
        return (b0 == 0x40 || b0 == 0x42) && b1 == 0x01;
    }

    /** A unit: one frame of the video with the tables before it. */
    public record Unit(byte[] data, boolean key) {
    }

    /**
     * Cuts the byte stream from FFmpeg into units. A unit is handed on once the next one begins (a frame later), so
     * it is whole when it is sent. Synchronizes reliably on consecutive 0x47 sync bytes at stride 188 and re-syncs
     * automatically if stream alignment is ever lost.
     */
    public static final class Splitter {
        private static final int SYNC_NEEDED = 3;
        private final ByteArrayOutputStream syncBuf = new ByteArrayOutputStream(TS * (SYNC_NEEDED + 1));
        private final byte[] partial = new byte[TS];
        private int partialLength = -1;
        private final ByteArrayOutputStream unit = new ByteArrayOutputStream(64 * 1024);
        private boolean unitHasVideo;

        public void feed(byte[] data, Consumer<Unit> out) {
            if (data == null || data.length == 0) return;
            int i = 0;
            if (partialLength < 0) {
                syncBuf.write(data, 0, data.length);
                byte[] buf = syncBuf.toByteArray();
                int offset = findSync(buf);
                if (offset < 0) {
                    // keep only the tail needed for a 3-packet sync window
                    int keep = Math.min(buf.length, TS * SYNC_NEEDED);
                    syncBuf.reset();
                    syncBuf.write(buf, buf.length - keep, keep);
                    return;
                }
                syncBuf.reset();
                partialLength = 0;
                consumeAligned(buf, offset, out);
                return;
            }
            consumeAligned(data, i, out);
        }

        private void consumeAligned(byte[] data, int start, Consumer<Unit> out) {
            int i = start;
            while (i < data.length) {
                if (partialLength == 0 && data[i] != 0x47) {
                    // lost sync mid-stream: drop incomplete unit and re-acquire 3-packet sync
                    unit.reset();
                    unitHasVideo = false;
                    partialLength = -1;
                    syncBuf.reset();
                    byte[] rest = new byte[data.length - i];
                    System.arraycopy(data, i, rest, 0, rest.length);
                    feed(rest, out);
                    return;
                }
                int take = Math.min(TS - partialLength, data.length - i);
                System.arraycopy(data, i, partial, partialLength, take);
                partialLength += take;
                i += take;
                if (partialLength < TS) break;
                packet(partial, out);
                partialLength = 0;
            }
        }

        private static int findSync(byte[] buf) {
            // require 3 consecutive 0x47 bytes at stride 188 so payload 0x47 bytes never cause false sync
            int limit = buf.length - TS * (SYNC_NEEDED - 1);
            for (int i = 0; i < limit; i++) {
                if (buf[i] == 0x47 && buf[i + TS] == 0x47 && buf[i + TS * 2] == 0x47) return i;
            }
            return -1;
        }

        private void packet(byte[] p, Consumer<Unit> out) {
            if (p[0] != 0x47) return;
            int pid = pid(p, 0);
            boolean video = pid == VIDEO_PID;
            // a PAT, or a frame after the current unit already has one, begins the next unit
            if ((pid == 0 || (video && unitStart(p, 0) && unitHasVideo)) && unit.size() > 0) flush(out);
            unit.write(p, 0, TS);
            if (video) unitHasVideo = true;
        }

        /** Hands on the unit collected so far. */
        public void flush(Consumer<Unit> out) {
            if (unit.size() == 0) return;
            byte[] data = unit.toByteArray();
            unit.reset();
            unitHasVideo = false;
            out.accept(new Unit(data, holdsKey(data)));
        }
    }

    /**
     * One connection's gate: whole units only; starts dropping until a valid key frame arrives (preventing non-TS
     * traffic from bypassing congestion/budget limits), and enforces an immediate hard drop if mid-unit limits fail.
     */
    public static final class Gate {
        private boolean dropping;
        private long dropped;

        public Gate() {
            this(true);
        }

        public Gate(boolean startDropping) {
            this.dropping = startDropping;
        }

        public synchronized boolean pass(boolean unitStart, boolean key, boolean congested, boolean roomForKey) {
            return pass(unitStart, key, congested, roomForKey, false);
        }

        /**
         * Whether a piece goes out. If [hardExceeded] is true, drops immediately even mid-unit so oversized or forged
         * non-TS packets can never bypass budget or queue ceilings.
         */
        public synchronized boolean pass(boolean unitStart, boolean key, boolean congested, boolean roomForKey,
                                         boolean hardExceeded) {
            if (hardExceeded) {
                dropping = true;
            } else if (unitStart) {
                if (dropping) {
                    if (key && roomForKey) dropping = false;
                } else if (congested) {
                    dropping = true;
                }
            }
            if (dropping) dropped++;
            return !dropping;
        }

        /** What came before was lost on the way: nothing until the next key frame. */
        public synchronized void drop() {
            dropping = true;
        }

        public synchronized long dropped() {
            return dropped;
        }
    }
}
