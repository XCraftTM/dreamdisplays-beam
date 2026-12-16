package dev.xcrafttm.ddbeam.net;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Shared hardened TCP stream-port server used by both Fabric and Paper.
 * <p>
 * Security & reliability invariants:
 * - Instance-scoped (no cross-world static leaks).
 * - Bounded handshake thread pool + per-IP concurrent-handshake cap + per-IP auth-failure backoff.
 * - Constant-time ({@link MessageDigest#isEqual}) single-use tokens (consumed on accept, re-offered on link drop).
 * - Atomic registration under {@link #lock} before calling {@link StreamLink#start()} so early-close/stop/forget
 *   never leak sockets or threads.
 * - Per-link in-flight main-thread semaphore + caster fast-reject so no client can flood the server main thread.
 */
public final class StreamPortServer {
    private static final int MAX_WAITING = 32;
    private static final int MAX_WAITING_PER_IP = 4;
    private static final int MAX_IN_FLIGHT_TASKS = 16;
    private static final int AUTH_FAIL_LIMIT = 5;
    private static final long AUTH_BAN_NS = 30_000_000_000L;
    private static final SecureRandom RANDOM = new SecureRandom();

    public interface Host {
        void executeOnMain(Runnable task);
        void fromLink(UUID player, int type, byte[] data);
        void linkLost(UUID player);
        boolean hasActiveCast(UUID player);
        void sendPort(UUID player, byte[] encodedPortPayload);
        void logInfo(String message);
        void logWarn(String message);
    }

    private static final class IpFail {
        int count;
        long blockedUntilNs;
    }

    private final Host host;
    private final Object lock = new Object();
    private volatile ServerSocket listener;
    private volatile int port;
    private volatile String advertisedHost = "";
    private ExecutorService handshakePool;

    private final Map<UUID, byte[]> tokens = new ConcurrentHashMap<>();
    private final Map<UUID, StreamLink> links = new ConcurrentHashMap<>();
    private final Set<UUID> offered = ConcurrentHashMap.newKeySet();
    private final Map<InetAddress, AtomicInteger> waitingPerIp = new ConcurrentHashMap<>();
    private final Map<InetAddress, IpFail> authFails = new ConcurrentHashMap<>();

    public StreamPortServer(Host host) {
        this.host = host;
    }

    public boolean isRunning() {
        return listener != null;
    }

    public void start(int listenPort, String streamHost) {
        stop();
        if (listenPort <= 0) return;
        if (listenPort > 65535) {
            host.logWarn("Invalid streamPort " + listenPort + " (must be 0..65535); casts go over the game connection");
            return;
        }
        String cleanHost = streamHost == null ? "" : streamHost.trim();
        if (cleanHost.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255) {
            host.logWarn("streamHost exceeds 255 UTF-8 bytes; clearing it");
            cleanHost = "";
        }
        try {
            ServerSocket socket = new ServerSocket(listenPort);
            ExecutorService pool = new ThreadPoolExecutor(
                    2, 8, 30L, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(MAX_WAITING),
                    r -> {
                        Thread t = new Thread(r, "ddbeam-stream-hello");
                        t.setDaemon(true);
                        return t;
                    });
            synchronized (lock) {
                this.port = listenPort;
                this.advertisedHost = cleanHost;
                this.listener = socket;
                this.handshakePool = pool;
            }
            Thread accepting = new Thread(() -> acceptLoop(socket, pool), "ddbeam-stream-port");
            accepting.setDaemon(true);
            accepting.start();
            host.logInfo("Stream port open on " + listenPort + ": casts' video goes over it, next to the game connection");
        } catch (IOException | IllegalArgumentException e) {
            host.logWarn("Could not open the stream port " + listenPort + ", casts go over the game connection: " + e);
        }
    }

    public void stop() {
        ServerSocket socket;
        ExecutorService pool;
        List<StreamLink> toClose;
        synchronized (lock) {
            socket = listener;
            listener = null;
            pool = handshakePool;
            handshakePool = null;
            toClose = new ArrayList<>(links.values());
            links.clear();
            tokens.clear();
            offered.clear();
        }
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        if (pool != null) pool.shutdownNow();
        // links was already cleared, so onClose will not schedule linkLost during shutdown
        for (StreamLink link : toClose) link.close();
        waitingPerIp.clear();
        authFails.clear();
    }

    private void acceptLoop(ServerSocket socket, ExecutorService pool) {
        while (!socket.isClosed()) {
            try {
                Socket client = socket.accept();
                InetAddress addr = client.getInetAddress();
                if (isBlocked(addr)) {
                    closeQuietly(client);
                    continue;
                }
                AtomicInteger ipCount = waitingPerIp.computeIfAbsent(addr, k -> new AtomicInteger());
                if (ipCount.incrementAndGet() > MAX_WAITING_PER_IP) {
                    decrementIp(addr, ipCount);
                    closeQuietly(client);
                    continue;
                }
                try {
                    pool.execute(() -> welcome(client, addr, ipCount));
                } catch (RejectedExecutionException | Error e) {
                    decrementIp(addr, ipCount);
                    closeQuietly(client);
                }
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    host.logWarn("Stream port accept error: " + e);
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }

    private void welcome(Socket client, InetAddress addr, AtomicInteger ipCount) {
        try {
            StreamLink.Hello hello = StreamLink.handshake(client);
            UUID player = hello.player();
            boolean authorized;
            synchronized (lock) {
                byte[] expected = tokens.get(player);
                authorized = listener != null && expected != null && MessageDigest.isEqual(expected, hello.token());
                if (authorized) {
                    // single-use token: consume on successful auth
                    tokens.remove(player);
                }
            }
            if (!authorized) {
                recordAuthFail(addr);
                StreamLink.refuse(client);
                return;
            }
            authFails.remove(addr);

            Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT_TASKS);
            Consumer<StreamLink> onClose = closedLink -> {
                boolean removed;
                synchronized (lock) {
                    removed = links.remove(player, closedLink);
                    if (removed && listener != null) {
                        // allow re-offering a fresh single-use token over the encrypted game channel
                        offered.remove(player);
                    }
                }
                if (removed) {
                    host.executeOnMain(() -> host.linkLost(player));
                }
            };

            StreamLink link = StreamLink.accept(client, hello, (type, data) -> {
                if (type != StreamLink.STREAM && type != StreamLink.FRAME) return;
                if (data.length > BeamPayloads.MAX_PART + 64) return;
                // fast-reject traffic from players who are not currently casting
                if (!host.hasActiveCast(player)) return;
                if (!inFlight.tryAcquire()) return;
                try {
                    host.executeOnMain(() -> {
                        try {
                            host.fromLink(player, type, data);
                        } finally {
                            inFlight.release();
                        }
                    });
                } catch (RuntimeException e) {
                    inFlight.release();
                }
            }, onClose);

            StreamLink old;
            boolean accepted;
            synchronized (lock) {
                if (listener == null) {
                    accepted = false;
                    old = null;
                } else {
                    old = links.put(player, link);
                    accepted = true;
                }
            }
            if (!accepted) {
                link.close();
                return;
            }
            if (old != null) old.close();
            link.start();
        } catch (IOException e) {
            closeQuietly(client);
        } finally {
            decrementIp(addr, ipCount);
        }
    }

    public StreamLink link(UUID player) {
        StreamLink link = links.get(player);
        return link != null && link.isOpen() ? link : null;
    }

    /** Server thread: offers a fresh single-use token to a Beam player if they don't currently have an offer/link. */
    public void offer(UUID player) {
        byte[] payload;
        synchronized (lock) {
            if (listener == null || offered.contains(player) || links.containsKey(player)) return;
            byte[] token = new byte[StreamLink.TOKEN];
            RANDOM.nextBytes(token);
            tokens.put(player, token);
            offered.add(player);
            payload = new BeamPayloads.Port(port, token, advertisedHost).encode();
        }
        host.sendPort(player, payload);
    }

    public void forget(UUID player) {
        StreamLink link;
        synchronized (lock) {
            tokens.remove(player);
            offered.remove(player);
            link = links.remove(player);
        }
        if (link != null) link.close();
    }

    private boolean isBlocked(InetAddress addr) {
        if (addr == null) return false;
        IpFail fail = authFails.get(addr);
        return fail != null && fail.blockedUntilNs > System.nanoTime();
    }

    private void recordAuthFail(InetAddress addr) {
        if (addr == null) return;
        long now = System.nanoTime();
        authFails.compute(addr, (k, f) -> {
            if (f == null) f = new IpFail();
            if (f.blockedUntilNs > 0 && now > f.blockedUntilNs) f.count = 0;
            if (++f.count >= AUTH_FAIL_LIMIT) f.blockedUntilNs = now + AUTH_BAN_NS;
            return f;
        });
        if (authFails.size() > 1024) authFails.clear();
    }

    private void decrementIp(InetAddress addr, AtomicInteger count) {
        if (count.decrementAndGet() <= 0 && addr != null) waitingPerIp.remove(addr, count);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
