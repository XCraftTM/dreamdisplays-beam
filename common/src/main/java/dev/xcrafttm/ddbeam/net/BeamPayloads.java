package dev.xcrafttm.ddbeam.net;

import java.util.UUID;

/**
 * Everything Beam sends between a client and the server. The server only relays: a caster announces a cast
 * ({@link Start}), sends its video ({@link Stream}, or {@link Frame}s without an H.264 encoder) and audio, and ends
 * it ({@link Stop}); the server passes it on to the players near the display and tells everyone when a cast ends.
 * <p>
 * Each packet goes on its own channel ({@code ddbeam:<name>}) as plain bytes in the {@link Wire} format, so it is the
 * same on every Minecraft version and in the Paper plugin. Every packet stays below Minecraft's size limits (about
 * 32 KB to the server). Data from the server carries the caster right after the display, in place of the zero UUID
 * the caster sends.
 */
public final class BeamPayloads {
    /** Largest piece of data in one packet. */
    public static final int MAX_PART = 30_000;
    /** Largest JPEG frame (sent in parts). */
    public static final int MAX_FRAME_BYTES = 1 << 20;
    /** Maximum number of JPEG frame parts accepted. */
    public static final int MAX_PARTS = MAX_FRAME_BYTES / MAX_PART + 2;
    /** Valid cast picture dimensions. */
    public static final int MIN_DIM = 16, MAX_DIM = 3840;

    public static final String START = "start", STOP = "stop", FRAME = "frame", STREAM = "stream", AUDIO = "audio", NOTICE = "notice";
    /** A caster's delay probe (8 bytes), which the server sends straight back: see DelayProbe. */
    public static final String PROBE = "probe";
    /** What a player's client can decode ({@link Hello}), and what everyone on the server can ({@link Codecs}). */
    public static final String HELLO = "hello", CODECS = "codecs";
    /** The server's stream port, for the video next to the game connection ({@link Port}, see StreamLink). */
    public static final String PORT = "port";
    /** Video codecs, as bits. */
    public static final int H264 = 1, HEVC = 2;
    /** Beam's protocol version in {@link Hello}. */
    public static final int PROTOCOL = 2;
    /** Channels a client sends on, and the ones the server sends on. */
    public static final String[] TO_SERVER = {START, STOP, FRAME, STREAM, AUDIO, PROBE, HELLO};
    public static final String[] TO_CLIENT = {STOP, FRAME, STREAM, AUDIO, NOTICE, PROBE, CODECS, PORT};

    private BeamPayloads() {
    }

    /** Hard byte cap for raw packets on [channel] before decoding. */
    public static int maxPacketBytes(String channel) {
        return switch (channel) {
            case PROBE -> 8;
            case STOP -> 16;
            case HELLO, CODECS -> 16;
            case START -> 32;
            case NOTICE, PORT -> 512;
            case AUDIO -> Audio.MAX_BYTES + 64;
            default -> MAX_PART + 64;
        };
    }

    /** Caster to server: "I am casting onto this display now", with the picture size. */
    public record Start(UUID display, int width, int height) {
        public byte[] encode() {
            return new Wire.Writer().uuid(display).varInt(width).varInt(height).done();
        }

        public static Start decode(byte[] data) {
            Wire.Reader r = new Wire.Reader(data);
            Start p = new Start(r.uuid(), r.varInt(), r.varInt());
            r.expectEnd();
            return p;
        }
    }

    /** To the server, once: the client's protocol version and the codecs it can decode (bits). */
    public record Hello(int protocol, int decoders) {
        public byte[] encode() {
            return new Wire.Writer().varInt(protocol).varInt(decoders).done();
        }

        public static Hello decode(byte[] data) {
            Wire.Reader r = new Wire.Reader(data);
            Hello p = new Hello(r.varInt(), r.varInt());
            r.expectEnd();
            return p;
        }
    }

    /**
     * To the clients: the codecs every Beam player on the server can decode (bits); a player whose Beam sends no
     * {@link Hello} counts as H.264 only.
     */
    public record Codecs(int codecs) {
        public byte[] encode() {
            return new Wire.Writer().varInt(codecs).done();
        }

        public static Codecs decode(byte[] data) {
            Wire.Reader r = new Wire.Reader(data);
            Codecs p = new Codecs(r.varInt());
            r.expectEnd();
            return p;
        }
    }

    /** To a client: the server's stream port, the token to introduce itself with, and the host ("": the game's). */
    public record Port(int port, byte[] token, String host) {
        public byte[] encode() {
            return new Wire.Writer().varInt(port).bytes(token).string(host == null ? "" : host).done();
        }

        public static Port decode(byte[] data) {
            Wire.Reader r = new Wire.Reader(data);
            Port p = new Port(r.varInt(), r.bytes(64), r.string(255));
            r.expectEnd();
            return p;
        }
    }

    /** Both ways: a cast ends (caster to server, server to the players that may have seen it). */
    public record Stop(UUID display) {
        public byte[] encode() {
            return new Wire.Writer().uuid(display).done();
        }

        public static Stop decode(byte[] data) {
            Wire.Reader r = new Wire.Reader(data);
            Stop p = new Stop(r.uuid());
            r.expectEnd();
            return p;
        }
    }

    /**
     * Both ways: part {@code part} of {@code parts} of one JPEG frame ({@code seq}); only used when the caster has no
     * H.264 encoder. {@code caster} is the casting player (filled in by the server).
     */
    public record Frame(UUID display, UUID caster, int seq, int part, int parts, byte[] data) {
        public byte[] encode() {
            return new Wire.Writer().uuid(display).uuid(caster).varInt(seq).varInt(part).varInt(parts).bytes(data).done();
        }

        public static Frame decode(byte[] bytes) {
            Wire.Reader r = new Wire.Reader(bytes);
            Frame p = new Frame(r.uuid(), r.uuid(), r.varInt(), r.varInt(), r.varInt(), r.bytes(MAX_PART));
            r.expectEnd();
            return p;
        }
    }

    /**
     * Both ways: a piece of a cast's H.264/HEVC video (MPEG-TS) at the cast's own size and frame rate. Pieces come in
     * order; a player can start anywhere, the decoder waits for the next key frame.
     */
    public record Stream(UUID display, UUID caster, int seq, int width, int height, byte[] data) {
        public byte[] encode() {
            return new Wire.Writer().uuid(display).uuid(caster).varInt(seq).varInt(width).varInt(height).bytes(data).done();
        }

        public static Stream decode(byte[] bytes) {
            Wire.Reader r = new Wire.Reader(bytes);
            Stream p = new Stream(r.uuid(), r.uuid(), r.varInt(), r.varInt(), r.varInt(), r.bytes(MAX_PART));
            r.expectEnd();
            return p;
        }
    }

    /** Both ways: one packet of a cast's audio, IMA ADPCM, 48 kHz mono (about 40 ms ≈ 964 bytes). */
    public record Audio(UUID display, UUID caster, int seq, byte[] data) {
        public static final int MAX_BYTES = 4096;

        public byte[] encode() {
            return new Wire.Writer().uuid(display).uuid(caster).varInt(seq).bytes(data).done();
        }

        public static Audio decode(byte[] bytes) {
            Wire.Reader r = new Wire.Reader(bytes);
            Audio p = new Audio(r.uuid(), r.uuid(), r.varInt(), r.bytes(MAX_BYTES));
            r.expectEnd();
            return p;
        }
    }

    /** Server to caster: whether the cast is shared, or why not (a translation key under {@code ddbeam.notice.}). */
    public record Notice(UUID display, String key) {
        public byte[] encode() {
            return new Wire.Writer().uuid(display).string(key).done();
        }

        public static Notice decode(byte[] bytes) {
            Wire.Reader r = new Wire.Reader(bytes);
            Notice p = new Notice(r.uuid(), r.string(256));
            r.expectEnd();
            return p;
        }
    }
}
