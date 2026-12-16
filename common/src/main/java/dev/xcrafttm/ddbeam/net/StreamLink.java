package dev.xcrafttm.ddbeam.net;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Beam's own connection next to the game's, to a server that offers one (its streamPort): a cast's video goes over
 * it, so the game's packets never wait behind video. A frame is a VarInt length, a type byte and the bytes the
 * channel of that type carries. The client opens it and introduces itself: "DDBEAMS1", its player's UUID and the
 * token the server sent it over the game connection; the server answers one byte, 1 when it took it. Both ends fall
 * back to the game connection when it is not there (or breaks).
 */
public final class StreamLink implements AutoCloseable {
    private static final byte[] MAGIC = "DDBEAMS1".getBytes(StandardCharsets.US_ASCII);
    public static final int STREAM = 1, FRAME = 2;
    /** Longest frame taken (a piece is at most BeamPayloads.MAX_PART plus its header). */
    public static final int MAX_FRAME = 64 * 1024;
    public static final int TOKEN = 16;
    /** Hard bounds on outbound buffering so a slow peer can never cause OOM. */
    private static final int MAX_QUEUE_FRAMES = 64;
    private static final long MAX_QUEUE_BYTES = 512 * 1024;
    private static final int CONNECT_MS = 3000;
    private static final long HANDSHAKE_NS = 5_000_000_000L;
    private static final byte[] SENTINEL = new byte[0];

    public interface Receiver {
        void frame(int type, byte[] data);
    }

    /** Who a new connection said it is. */
    public record Hello(UUID player, byte[] token) {
    }

    private final Socket socket;
    private final String name;
    private final DataOutputStream out;
    private final DataInputStream in;
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>(MAX_QUEUE_FRAMES + 2);
    private final AtomicLong queued = new AtomicLong();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Receiver receiver;
    private final Consumer<StreamLink> onClose;

    private StreamLink(Socket socket, String name, Receiver receiver, Consumer<StreamLink> onClose) throws IOException {
        this.socket = socket;
        this.name = name;
        this.out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 64 * 1024));
        this.in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
        this.receiver = receiver;
        this.onClose = onClose;
    }

    /** Starts reader and writer threads after the caller has registered this link. */
    public void start() {
        if (!started.compareAndSet(false, true) || closed.get()) return;
        Thread writer = new Thread(this::write, "ddbeam-link-out-" + name);
        writer.setDaemon(true);
        writer.start();
        Thread reader = new Thread(this::read, "ddbeam-link-in-" + name);
        reader.setDaemon(true);
        reader.start();
    }

    /** Client: connects and introduces itself; throws when the server does not take it. Caller must call {@link #start()}. */
    public static StreamLink connect(String host, int port, UUID player, byte[] token, Receiver receiver,
                                     Consumer<StreamLink> onClose) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), CONNECT_MS);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout((int) (HANDSHAKE_NS / 1_000_000L));
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.write(MAGIC);
            out.writeLong(player.getMostSignificantBits());
            out.writeLong(player.getLeastSignificantBits());
            out.write(token.length);
            out.write(token);
            out.flush();
            int answer = socket.getInputStream().read();
            if (answer != 1) throw new IOException("the server did not take the stream connection (" + answer + ")");
            socket.setSoTimeout(0);
            return new StreamLink(socket, player.toString().substring(0, 8), receiver, onClose);
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            if (e instanceof IOException io) throw io;
            throw new IOException(e);
        }
    }

    /** Server: reads who a new connection is within a total handshake deadline; throws for anything else. */
    public static Hello handshake(Socket socket) throws IOException {
        long deadline = System.nanoTime() + HANDSHAKE_NS;
        InputStream raw = socket.getInputStream();
        byte[] header = new byte[MAGIC.length + 16 + 1 + TOKEN];
        readExact(socket, raw, header, 0, MAGIC.length, deadline);
        if (!Arrays.equals(header, 0, MAGIC.length, MAGIC, 0, MAGIC.length)) {
            throw new IOException("not a Beam stream connection");
        }
        readExact(socket, raw, header, MAGIC.length, 16 + 1, deadline);
        long msb = readLong(header, MAGIC.length);
        long lsb = readLong(header, MAGIC.length + 8);
        int length = header[MAGIC.length + 16] & 0xFF;
        if (length != TOKEN) throw new IOException("bad token");
        readExact(socket, raw, header, MAGIC.length + 17, TOKEN, deadline);
        byte[] token = Arrays.copyOfRange(header, MAGIC.length + 17, header.length);
        return new Hello(new UUID(msb, lsb), token);
    }

    private static void readExact(Socket socket, InputStream in, byte[] buf, int off, int len, long deadline)
            throws IOException {
        int got = 0;
        while (got < len) {
            long remNs = deadline - System.nanoTime();
            if (remNs <= 0) throw new SocketTimeoutException("handshake timed out");
            int remMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, (remNs + 999_999L) / 1_000_000L));
            socket.setSoTimeout(remMs);
            int n = in.read(buf, off + got, len - got);
            if (n < 0) throw new EOFException();
            got += n;
        }
    }

    private static long readLong(byte[] b, int o) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[o + i] & 0xFF);
        return v;
    }

    /** Server: takes a connection that introduced itself properly. Caller must call {@link #start()} after registering. */
    public static StreamLink accept(Socket socket, Hello hello, Receiver receiver, Consumer<StreamLink> onClose)
            throws IOException {
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        socket.getOutputStream().write(1);
        socket.getOutputStream().flush();
        socket.setSoTimeout(0);
        return new StreamLink(socket, hello.player().toString().substring(0, 8), receiver, onClose);
    }

    public static void refuse(Socket socket) {
        try (socket) {
            socket.setSoTimeout(1000);
            socket.getOutputStream().write(0);
        } catch (IOException ignored) {
        }
    }

    /** Queues a frame; returns false when closed, oversized, or outbound queue limit is exceeded. Any thread. */
    public boolean send(int type, byte[] data) {
        if (closed.get() || data == null || data.length == 0 || data.length + 1 > MAX_FRAME) return false;
        if (queued.get() + data.length + 1 > MAX_QUEUE_BYTES) return false;
        byte[] frame = new byte[data.length + 1];
        frame[0] = (byte) type;
        System.arraycopy(data, 0, frame, 1, data.length);
        if (!queue.offer(frame)) return false;
        queued.addAndGet(frame.length);
        if (closed.get()) {
            queue.clear();
            queued.set(0);
            return false;
        }
        return true;
    }

    /** Bytes queued that are not written to the socket yet. */
    public long queued() {
        return closed.get() ? 0 : Math.max(0, queued.get());
    }

    public boolean isOpen() {
        return !closed.get();
    }

    private void write() {
        try {
            while (!closed.get()) {
                byte[] frame = queue.take();
                if (frame.length == 0) break;
                writeVarInt(out, frame.length);
                out.write(frame);
                if (queue.isEmpty()) out.flush();
                queued.addAndGet(-frame.length);
            }
        } catch (IOException | InterruptedException e) {
            // gone
        } finally {
            close();
        }
    }

    private void read() {
        try {
            while (!closed.get()) {
                int length = readVarInt(in);
                if (length < 2 || length > MAX_FRAME) throw new IOException("bad frame length " + length);
                int type = in.readUnsignedByte();
                byte[] payload = new byte[length - 1];
                in.readFully(payload);
                receiver.frame(type, payload);
            }
        } catch (IOException | RuntimeException e) {
            // gone (or sent nonsense)
        } finally {
            close();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        queue.clear();
        queued.set(0);
        queue.offer(SENTINEL);
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        if (onClose != null) onClose.accept(this);
    }

    private static void writeVarInt(DataOutputStream out, int v) throws IOException {
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    private static int readVarInt(DataInputStream in) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = in.read();
            if (b < 0) throw new EOFException();
            if (shift == 28 && (b & 0xF0) != 0) throw new IOException("VarInt overflow");
            value |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
        }
        throw new IOException("VarInt too long");
    }
}
