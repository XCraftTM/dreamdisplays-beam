package dev.xcrafttm.ddbeam.net;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Shared server-side cast relay engine for both Fabric and Paper.
 * <p>
 * Enforces:
 * - Full Wire/BeamPayloads decode & re-encode on both platforms (no raw unvalidated forwarding).
 * - Overflow-safe byte/FPS/audio budgeting and viewer congestion control (no Gate or Frame bypasses).
 * - Pinned stream dimensions (prevents remote viewer FFmpeg spawn storms).
 * - One-time HELLO per player session, START rate limiting, active-cast PROBE filtering.
 * - Periodic re-validation of display existence, coordinates, relay toggle, and caster permissions.
 */
public final class RelayEngine<P> {
    private static final long IDLE_NS = 10_000_000_000L;
    private static final long START_COOLDOWN_NS = 1_000_000_000L;
    private static final long PROBE_INTERVAL_NS = 100_000_000L;
    private static final long AUDIO_MIN_INTERVAL_NS = 25_000_000L;
    private static final long VIEWER_QUEUE_LIMIT = 192 * 1024;
    private static final long VIEWER_HARD_QUEUE_LIMIT = 2 * VIEWER_QUEUE_LIMIT;

    public record DisplayInfo(String world, double x, double y, double z, UUID owner) {
    }

    public record Settings(boolean relay, String whoCanCast, double viewDistance, int maxKilobytesPerSecond,
                           int maxFps, int streamPort, String streamHost) {
        public static Settings sanitize(boolean relay, String whoCanCast, double viewDistance,
                                        int maxKilobytesPerSecond, int maxFps, int streamPort, String streamHost) {
            String who = normalizeWho(whoCanCast);
            double dist = Double.isFinite(viewDistance) && viewDistance >= 0 ? Math.min(viewDistance, 1024.0) : 96.0;
            int kbps = Math.max(0, Math.min(maxKilobytesPerSecond, 65536));
            int fps = Math.max(1, Math.min(maxFps, 120));
            int port = (streamPort >= 0 && streamPort <= 65535) ? streamPort : 0;
            String host = streamHost == null ? "" : streamHost.trim();
            return new Settings(relay, who, dist, kbps, fps, port, host);
        }

        public static String normalizeWho(String raw) {
            if (raw == null) return "operators";
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "everyone" -> "everyone";
                case "owner" -> "owner";
                case "operators" -> "operators";
                default -> "operators"; // fail closed on unknown values/typos
            };
        }
    }

    public interface Platform<P> {
        Settings settings();
        UUID playerId(P player);
        String playerName(P player);
        boolean isAdmin(P player);
        P playerById(UUID id);
        Collection<P> onlinePlayers();
        Collection<P> playersInWorld(String world);
        double distanceSquared(P player, double x, double y, double z);
        DisplayInfo findDisplay(UUID displayId);
        boolean canSend(P player, String channel);
        void send(P player, String channel, byte[] data);
        long pendingBytes(P player);
        void executeOnMain(Runnable task);
        void logInfo(String message);
        void logWarn(String message);
    }

    private static final class Session {
        final UUID display;
        final UUID caster;
        String world;
        double x, y, z;
        final int width, height;
        final Set<UUID> viewers = new HashSet<>();
        long lastDataNs = System.nanoTime();
        long lastFrameNs;
        long lastAudioNs;
        long lastProbeNs;
        boolean keeping;
        int keepSeq;
        int keepParts;
        int nextPart;
        double budget;
        long budgetNs = System.nanoTime();
        final TsUnits.Gate budgetGate = new TsUnits.Gate(true);
        final Map<UUID, TsUnits.Gate> viewerGates = new HashMap<>();

        Session(UUID display, UUID caster, DisplayInfo info, int width, int height, double initialBudget) {
            this.display = display;
            this.caster = caster;
            this.world = info.world();
            this.x = info.x();
            this.y = info.y();
            this.z = info.z();
            this.width = width;
            this.height = height;
            this.budget = initialBudget;
        }
    }

    private final Platform<P> platform;
    private final StreamPortServer streamPort;
    private final Map<UUID, Session> sessions = new HashMap<>();
    /** Fast lock-free lookup of currently active casters (queried from StreamPort reader threads). */
    private final Set<UUID> activeCasters = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> decoders = new HashMap<>();
    private final Map<UUID, Integer> told = new HashMap<>();
    private final Map<UUID, Long> lastStartNs = new HashMap<>();
    private int tickCounter;

    public RelayEngine(Platform<P> platform) {
        this.platform = platform;
        this.streamPort = new StreamPortServer(new StreamPortServer.Host() {
            @Override
            public void executeOnMain(Runnable task) {
                platform.executeOnMain(task);
            }

            @Override
            public void fromLink(UUID playerId, int type, byte[] data) {
                RelayEngine.this.fromLink(playerId, type, data);
            }

            @Override
            public void linkLost(UUID playerId) {
                RelayEngine.this.linkLost(playerId);
            }

            @Override
            public boolean hasActiveCast(UUID playerId) {
                return activeCasters.contains(playerId);
            }

            @Override
            public void sendPort(UUID playerId, byte[] encodedPortPayload) {
                P p = platform.playerById(playerId);
                if (p != null && platform.canSend(p, BeamPayloads.PORT)) {
                    platform.send(p, BeamPayloads.PORT, encodedPortPayload);
                }
            }

            @Override
            public void logInfo(String message) {
                platform.logInfo(message);
            }

            @Override
            public void logWarn(String message) {
                platform.logWarn(message);
            }
        });
    }

    public void startStreamPort() {
        Settings s = platform.settings();
        streamPort.start(s.streamPort(), s.streamHost());
    }

    public void shutdown() {
        for (Session session : sessions()) end(session);
        streamPort.stop();
        sessions.clear();
        activeCasters.clear();
        decoders.clear();
        told.clear();
        lastStartNs.clear();
    }

    public void handlePacket(P player, String channel, byte[] data) {
        if (player == null || data == null || data.length > BeamPayloads.maxPacketBytes(channel)) return;
        try {
            switch (channel) {
                case BeamPayloads.START -> start(player, BeamPayloads.Start.decode(data));
                case BeamPayloads.STOP -> {
                    Session session = sessions.get(BeamPayloads.Stop.decode(data).display());
                    if (session != null && session.caster.equals(platform.playerId(player))) end(session);
                }
                case BeamPayloads.FRAME -> frame(player, BeamPayloads.Frame.decode(data));
                case BeamPayloads.STREAM -> stream(player, BeamPayloads.Stream.decode(data));
                case BeamPayloads.AUDIO -> audio(player, BeamPayloads.Audio.decode(data));
                case BeamPayloads.HELLO -> hello(player, BeamPayloads.Hello.decode(data));
                case BeamPayloads.PROBE -> probe(player, data);
                default -> {
                }
            }
        } catch (IllegalArgumentException ignored) {
            // malformed packet ignored
        }
    }

    public void onDisconnect(UUID playerId) {
        for (Session session : sessions()) {
            if (session.caster.equals(playerId)) {
                end(session);
            } else {
                session.viewers.remove(playerId);
                session.viewerGates.remove(playerId);
            }
        }
        activeCasters.remove(playerId);
        boolean hadDecoder = decoders.remove(playerId) != null;
        told.remove(playerId);
        lastStartNs.remove(playerId);
        streamPort.forget(playerId);
        if (hadDecoder) shareCodecs(playerId);
    }

    /** Called once per second on the server thread. */
    public void tickSecond() {
        tickCounter++;
        if (tickCounter % 5 == 0) shareCodecs();
        long now = System.nanoTime();
        Settings settings = platform.settings();
        boolean revalidate = tickCounter % 2 == 0;
        for (Session session : sessions()) {
            if (now - session.lastDataNs > IDLE_NS) {
                end(session);
                continue;
            }
            if (revalidate) {
                if (!settings.relay()) {
                    end(session);
                    continue;
                }
                P caster = platform.playerById(session.caster);
                DisplayInfo info = platform.findDisplay(session.display);
                if (caster == null || info == null || !mayCast(caster, info, settings)) {
                    end(session);
                    continue;
                }
                session.world = info.world();
                session.x = info.x();
                session.y = info.y();
                session.z = info.z();
            }
        }
    }

    private void hello(P player, BeamPayloads.Hello hello) {
        UUID id = platform.playerId(player);
        // accept HELLO once per session to prevent codec-thrashing spam
        if (decoders.containsKey(id)) return;
        decoders.put(id, BeamPayloads.H264 | (hello.decoders() & BeamPayloads.HEVC));
        shareCodecs();
    }

    private void probe(P player, byte[] data) {
        if (data.length != 8) return;
        UUID id = platform.playerId(player);
        Session session = activeSessionOf(id);
        if (session == null) return;
        long now = System.nanoTime();
        if (now - session.lastProbeNs < PROBE_INTERVAL_NS) return;
        session.lastProbeNs = now;
        if (platform.canSend(player, BeamPayloads.PROBE)) platform.send(player, BeamPayloads.PROBE, data);
    }

    private void start(P player, BeamPayloads.Start payload) {
        Settings settings = platform.settings();
        UUID id = payload.display();
        UUID playerId = platform.playerId(player);
        if (!settings.relay()) {
            notice(player, id, "relay_off");
            return;
        }
        if (payload.width() < BeamPayloads.MIN_DIM || payload.width() > BeamPayloads.MAX_DIM
                || payload.height() < BeamPayloads.MIN_DIM || payload.height() > BeamPayloads.MAX_DIM) {
            return;
        }
        long now = System.nanoTime();
        Long prevStart = lastStartNs.get(playerId);
        if (prevStart != null && now - prevStart < START_COOLDOWN_NS) return;
        lastStartNs.put(playerId, now);

        DisplayInfo info = platform.findDisplay(id);
        if (info == null) {
            notice(player, id, "unknown_display");
            return;
        }
        if (!mayCast(player, info, settings)) {
            notice(player, id, "not_allowed");
            return;
        }
        Session current = sessions.get(id);
        if (current != null && !current.caster.equals(playerId) && platform.playerById(current.caster) != null) {
            notice(player, id, "busy");
            return;
        }
        // one cast per player: a new one ends the previous one
        for (Session session : sessions()) {
            if (session.caster.equals(playerId) && !session.display.equals(id)) end(session);
        }
        if (current != null) end(current);
        double initialBudget = settings.maxKilobytesPerSecond() * 1024.0;
        sessions.put(id, new Session(id, playerId, info, payload.width(), payload.height(), initialBudget));
        activeCasters.add(playerId);
        platform.logInfo(platform.playerName(player) + " casts onto display " + id
                + " (" + payload.width() + " x " + payload.height() + ")");
        notice(player, id, "shared");
    }

    private boolean mayCast(P player, DisplayInfo info, Settings settings) {
        boolean admin = platform.isAdmin(player);
        return switch (settings.whoCanCast()) {
            case "everyone" -> true;
            case "owner" -> admin || platform.playerId(player).equals(info.owner());
            default -> admin;
        };
    }

    private void refillBudget(Session session, long now, double rate) {
        double dt = Math.max(0.0, (now - session.budgetNs) / 1e9);
        session.budget = Math.min(rate, session.budget + rate * dt);
        session.budgetNs = now;
    }

    /** A part of a JPEG frame: whole frames are kept or dropped, strictly ordered, every part billed. */
    private void frame(P player, BeamPayloads.Frame payload) {
        UUID playerId = platform.playerId(player);
        Session session = sessions.get(payload.display());
        if (session == null || !session.caster.equals(playerId)) return;
        int parts = payload.parts(), part = payload.part();
        if (parts < 1 || parts > BeamPayloads.MAX_PARTS || part < 0 || part >= parts) return;

        Settings settings = platform.settings();
        long now = System.nanoTime();
        session.lastDataNs = now;
        double rate = settings.maxKilobytesPerSecond() * 1024.0;
        refillBudget(session, now, rate);

        int len = payload.data().length;
        if (part == 0) {
            long minIntervalNs = 1_000_000_000L / Math.max(1, settings.maxFps) * 9 / 10;
            boolean tooSoon = session.lastFrameNs != 0 && now - session.lastFrameNs < minIntervalNs;
            if (tooSoon || len > session.budget) {
                session.keeping = false;
                return;
            }
            session.keeping = true;
            session.keepSeq = payload.seq();
            session.keepParts = parts;
            session.nextPart = 1;
            session.lastFrameNs = now;
        } else {
            if (!session.keeping || payload.seq() != session.keepSeq || parts != session.keepParts
                    || part != session.nextPart || len > session.budget) {
                session.keeping = false;
                return;
            }
            session.nextPart = part + 1;
        }
        session.budget = Math.max(0.0, session.budget - len);
        if (part == parts - 1) session.keeping = false;

        byte[] out = new BeamPayloads.Frame(session.display, session.caster, payload.seq(),
                part, parts, payload.data()).encode();
        deliver(player, session, BeamPayloads.FRAME, out, viewer -> {
            UUID vid = platform.playerId(viewer);
            StreamLink link = streamPort.link(vid);
            long behind = link != null ? link.queued() : platform.pendingBytes(viewer);
            if (behind > VIEWER_QUEUE_LIMIT) return false;
            if (link != null) {
                return !link.send(StreamLink.FRAME, out);
            }
            return true;
        });
    }

    /** A piece of an H.264/HEVC MPEG-TS stream, gated on whole units with hard mid-unit caps. */
    private void stream(P player, BeamPayloads.Stream payload) {
        UUID playerId = platform.playerId(player);
        Session session = sessions.get(payload.display());
        if (session == null || !session.caster.equals(playerId)) return;
        // enforce pinned dimensions from START to prevent viewer FFmpeg spawn storms
        if (payload.width() != session.width || payload.height() != session.height) return;

        Settings settings = platform.settings();
        long now = System.nanoTime();
        session.lastDataNs = now;
        double rate = settings.maxKilobytesPerSecond() * 1024.0;
        refillBudget(session, now, rate);

        byte[] data = payload.data();
        boolean unitStart = TsUnits.startsUnit(data);
        boolean key = unitStart && TsUnits.holdsKey(data);
        // hard mid-unit budget cap prevents forged non-TS pieces from bypassing rate limits
        boolean hardBudget = data.length > session.budget && session.budget <= 0.0;
        if (!session.budgetGate.pass(unitStart, key, data.length > session.budget, data.length <= session.budget, hardBudget)) {
            return;
        }
        session.budget = Math.max(0.0, session.budget - data.length);

        byte[] out = new BeamPayloads.Stream(session.display, session.caster, payload.seq(),
                session.width, session.height, data).encode();
        deliver(player, session, BeamPayloads.STREAM, out, viewer -> {
            UUID vid = platform.playerId(viewer);
            StreamLink link = streamPort.link(vid);
            long behind = link != null ? link.queued() : platform.pendingBytes(viewer);
            TsUnits.Gate gate = session.viewerGates.computeIfAbsent(vid, id -> new TsUnits.Gate(true));
            boolean hardQueue = behind > VIEWER_HARD_QUEUE_LIMIT;
            if (!gate.pass(unitStart, key, behind > VIEWER_QUEUE_LIMIT, behind < VIEWER_QUEUE_LIMIT / 2, hardQueue)) {
                return false;
            }
            if (link != null) {
                if (link.send(StreamLink.STREAM, out)) return false;
                // link failed mid-send: drop until next keyframe instead of leaking mid-GOP bytes onto game connection
                gate.drop();
                return false;
            }
            return true;
        });
    }

    /** Audio packet: validated, rate-limited, billed against budget, and skipped for congested viewers. */
    private void audio(P player, BeamPayloads.Audio payload) {
        UUID playerId = platform.playerId(player);
        Session session = sessions.get(payload.display());
        if (session == null || !session.caster.equals(playerId)) return;
        long now = System.nanoTime();
        if (session.lastAudioNs != 0 && now - session.lastAudioNs < AUDIO_MIN_INTERVAL_NS) return;
        session.lastAudioNs = now;

        Settings settings = platform.settings();
        double rate = settings.maxKilobytesPerSecond() * 1024.0;
        refillBudget(session, now, rate);
        int len = payload.data().length;
        if (len > session.budget) return;
        session.budget = Math.max(0.0, session.budget - len);

        byte[] out = new BeamPayloads.Audio(session.display, session.caster, payload.seq(), payload.data()).encode();
        for (UUID vid : session.viewers) {
            P viewer = platform.playerById(vid);
            if (viewer == null || !platform.canSend(viewer, BeamPayloads.AUDIO)) continue;
            if (platform.pendingBytes(viewer) > VIEWER_QUEUE_LIMIT) continue;
            platform.send(viewer, BeamPayloads.AUDIO, out);
        }
    }

    private void fromLink(UUID playerId, int type, byte[] data) {
        P player = platform.playerById(playerId);
        if (player == null) return;
        try {
            if (type == StreamLink.STREAM) stream(player, BeamPayloads.Stream.decode(data));
            else if (type == StreamLink.FRAME) frame(player, BeamPayloads.Frame.decode(data));
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void linkLost(UUID playerId) {
        for (Session session : sessions()) {
            TsUnits.Gate gate = session.viewerGates.get(playerId);
            if (gate != null) gate.drop();
            if (session.caster.equals(playerId)) session.budgetGate.drop();
        }
        // re-offer a fresh single-use token if the player is still online
        P player = platform.playerById(playerId);
        if (player != null && platform.canSend(player, BeamPayloads.PORT)) {
            streamPort.offer(playerId);
        }
    }

    private void deliver(P caster, Session session, String channel, byte[] out, Predicate<P> sendOnGameConn) {
        Settings settings = platform.settings();
        double range2 = settings.viewDistance() * settings.viewDistance();
        UUID casterId = platform.playerId(caster);
        Set<UUID> reached = new HashSet<>();
        for (P viewer : platform.playersInWorld(session.world)) {
            UUID vid = platform.playerId(viewer);
            if (vid.equals(casterId) || platform.distanceSquared(viewer, session.x, session.y, session.z) > range2) continue;
            if (!platform.canSend(viewer, channel)) continue;
            if (sendOnGameConn.test(viewer)) platform.send(viewer, channel, out);
            reached.add(vid);
        }
        for (Iterator<UUID> it = session.viewers.iterator(); it.hasNext(); ) {
            UUID vid = it.next();
            if (reached.contains(vid)) continue;
            it.remove();
            session.viewerGates.remove(vid);
            sendStop(vid, session.display);
        }
        session.viewers.addAll(reached);
    }

    public void shareCodecs() {
        shareCodecs(null);
    }

    private void shareCodecs(UUID excluding) {
        int everyone = BeamPayloads.H264 | BeamPayloads.HEVC;
        List<P> beam = new ArrayList<>();
        for (P player : platform.onlinePlayers()) {
            UUID pid = platform.playerId(player);
            if (pid.equals(excluding)) continue;
            if (!platform.canSend(player, BeamPayloads.STREAM)) continue;
            beam.add(player);
            if (platform.canSend(player, BeamPayloads.PORT)) streamPort.offer(pid);
            everyone &= decoders.getOrDefault(pid, BeamPayloads.H264);
        }
        byte[] out = new BeamPayloads.Codecs(everyone).encode();
        for (P player : beam) {
            UUID pid = platform.playerId(player);
            if (!platform.canSend(player, BeamPayloads.CODECS) || Integer.valueOf(everyone).equals(told.get(pid))) continue;
            platform.send(player, BeamPayloads.CODECS, out);
            told.put(pid, everyone);
        }
    }

    private Session activeSessionOf(UUID casterId) {
        for (Session s : sessions.values()) {
            if (s.caster.equals(casterId)) return s;
        }
        return null;
    }

    private void notice(P player, UUID display, String key) {
        if (platform.canSend(player, BeamPayloads.NOTICE)) {
            platform.send(player, BeamPayloads.NOTICE, new BeamPayloads.Notice(display, key).encode());
        }
    }

    private void sendStop(UUID viewerId, UUID display) {
        P player = platform.playerById(viewerId);
        if (player != null && platform.canSend(player, BeamPayloads.STOP)) {
            platform.send(player, BeamPayloads.STOP, new BeamPayloads.Stop(display).encode());
        }
    }

    private void end(Session session) {
        if (sessions.get(session.display) != session) return;
        sessions.remove(session.display);
        boolean stillCasting = false;
        for (Session other : sessions.values()) {
            if (other.caster.equals(session.caster)) {
                stillCasting = true;
                break;
            }
        }
        if (!stillCasting) activeCasters.remove(session.caster);
        for (UUID viewer : session.viewers) sendStop(viewer, session.display);
        platform.logInfo("Cast onto display " + session.display + " ended");
    }

    private Session[] sessions() {
        return sessions.values().toArray(new Session[0]);
    }
}
