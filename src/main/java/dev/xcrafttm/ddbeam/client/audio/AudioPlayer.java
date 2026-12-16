package dev.xcrafttm.ddbeam.client.audio;

import dev.xcrafttm.ddbeam.DdBeam;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;
import org.lwjgl.openal.ALC10;
import org.lwjgl.system.MemoryUtil;

import java.nio.ShortBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Plays a cast's audio from its display, in the game's own OpenAL context: a streaming mono source at the display
 * (mono, so OpenAL places it in the world), fading out with distance like a jukebox. Samples come in from any
 * thread; {@link #pump} feeds them to OpenAL on the client thread.
 */
public final class AudioPlayer {
    /** Up to this much audio waits; above it the oldest is dropped (keeps the delay short after a hiccup). */
    private static final int MAX_QUEUED = AudioCapture.RATE / 2;
    /** Playback starts (and restarts after running dry) once this much is buffered. */
    private static final int START_SAMPLES = AudioCapture.RATE * 3 / 20;
    private static final int MAX_BUFFERS = 24;
    private static final int AL_SOURCE_DISTANCE_MODEL = 0x200;
    private static final int AL_DISTANCE_MODEL = 0xD000;

    private final ConcurrentLinkedQueue<short[]> incoming = new ConcurrentLinkedQueue<>();
    private final AtomicInteger incomingSamples = new AtomicInteger();
    private final ArrayDeque<Integer> freeBuffers = new ArrayDeque<>();
    private long context;
    private int source;
    private int queuedBuffers;
    private volatile boolean closed;
    private volatile boolean failed;
    private volatile long lastPushNs = System.nanoTime();
    private final AtomicLong pushed = new AtomicLong();
    private final AtomicLong played = new AtomicLong();

    public void push(short[] pcm) {
        if (closed || failed || pcm == null || pcm.length == 0) return;
        lastPushNs = System.nanoTime();
        pushed.addAndGet(pcm.length);
        incoming.add(pcm);
        incomingSamples.addAndGet(pcm.length);
        while (incomingSamples.get() > MAX_QUEUED) {
            short[] old = incoming.poll();
            if (old == null) break;
            incomingSamples.addAndGet(-old.length);
        }
    }

    /** Seconds of audio received and handed to OpenAL. */
    public String stats() {
        return String.format(java.util.Locale.ROOT, "%.1f s in, %.1f s played%s", pushed.get() / (double) AudioCapture.RATE,
                played.get() / (double) AudioCapture.RATE, failed && source == 0 ? " (no OpenAL source)" : "");
    }

    public long lastPushNs() {
        return lastPushNs;
    }

    /** Client thread: moves waiting audio into OpenAL, places the source and starts it. */
    public void pump(Vec3 at, float gain, float range) {
        if (closed) return;
        long current = ALC10.alcGetCurrentContext();
        if (current == 0L) return;
        if (context != 0L && current != context) {
            // Sound engine reloaded (F3+T / audio device switch): old OpenAL handles are gone
            source = 0;
            queuedBuffers = 0;
            freeBuffers.clear();
            context = 0L;
            failed = false;
        }
        if (failed) return;
        if (source == 0 && !create(current)) return;
        int processed = AL10.alGetSourcei(source, AL10.AL_BUFFERS_PROCESSED);
        for (int i = 0; i < processed; i++) {
            int buf = AL10.alSourceUnqueueBuffers(source);
            if (buf != 0) freeBuffers.add(buf);
            if (queuedBuffers > 0) queuedBuffers--;
        }
        boolean wasEmpty = queuedBuffers == 0;
        // ~40 ms per OpenAL buffer
        while (!incoming.isEmpty() && queuedBuffers < MAX_BUFFERS) {
            short[] first = incoming.peek();
            if (first == null) break;
            int want = AudioCapture.RATE / 25;
            ShortBuffer data = MemoryUtil.memAllocShort(Math.max(want * 2, first.length));
            try {
                int n = 0;
                short[] next;
                while (n < want && (next = incoming.peek()) != null) {
                    if (data.remaining() < next.length) break;
                    incoming.poll();
                    incomingSamples.addAndGet(-next.length);
                    data.put(next);
                    n += next.length;
                }
                data.flip();
                if (n == 0) break;
                AL10.alGetError();
                int buffer = freeBuffers.isEmpty() ? AL10.alGenBuffers() : freeBuffers.poll();
                if (buffer == 0 || AL10.alGetError() != AL10.AL_NO_ERROR) break;
                AL10.alBufferData(buffer, AL10.AL_FORMAT_MONO16, data, AudioCapture.RATE);
                AL10.alSourceQueueBuffers(source, buffer);
                if (AL10.alGetError() != AL10.AL_NO_ERROR) {
                    freeBuffers.add(buffer);
                    break;
                }
                queuedBuffers++;
                played.addAndGet(n);
            } finally {
                MemoryUtil.memFree(data);
            }
        }
        AL10.alSource3f(source, AL10.AL_POSITION, (float) at.x, (float) at.y, (float) at.z);
        AL10.alSourcef(source, AL10.AL_GAIN, Math.max(0f, gain));
        AL10.alSourcef(source, AL10.AL_MAX_DISTANCE, Math.max(2.1f, range));
        int state = AL10.alGetSourcei(source, AL10.AL_SOURCE_STATE);
        int buffered = queuedBuffers * (AudioCapture.RATE / 25);
        if (state != AL10.AL_PLAYING && (buffered >= START_SAMPLES || (!wasEmpty && queuedBuffers > 0 && state == AL10.AL_PAUSED))) {
            AL10.alSourcePlay(source);
        }
    }

    private boolean create(long current) {
        AL10.alGetError();
        source = AL10.alGenSources();
        if (AL10.alGetError() != AL10.AL_NO_ERROR || source == 0) {
            DdBeam.LOGGER.warn("No OpenAL source free for cast audio");
            source = 0;
            failed = true;
            return false;
        }
        context = current;
        if (AL10.alIsExtensionPresent("AL_EXT_source_distance_model")) {
            AL10.alEnable(AL_SOURCE_DISTANCE_MODEL);
        }
        AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
        AL10.alSourcei(source, AL10.AL_LOOPING, AL10.AL_FALSE);
        // like the game's own sounds: linear fade from the source to the range
        AL10.alSourcei(source, AL_DISTANCE_MODEL, AL11.AL_LINEAR_DISTANCE_CLAMPED);
        AL10.alSourcef(source, AL10.AL_ROLLOFF_FACTOR, 1f);
        AL10.alSourcef(source, AL10.AL_REFERENCE_DISTANCE, 2f);
        AL10.alGetError();
        return true;
    }

    /** Client thread. */
    public void close() {
        closed = true;
        failed = true;
        incoming.clear();
        incomingSamples.set(0);
        if (source == 0) {
            freeBuffers.clear();
            context = 0L;
            queuedBuffers = 0;
            return;
        }
        if (context != 0L && ALC10.alcGetCurrentContext() == context) {
            AL10.alSourceStop(source);
            int queued = AL10.alGetSourcei(source, AL10.AL_BUFFERS_QUEUED);
            for (int i = 0; i < queued; i++) {
                int buf = AL10.alSourceUnqueueBuffers(source);
                if (buf != 0) freeBuffers.add(buf);
            }
            AL10.alDeleteSources(source);
            for (int buffer : freeBuffers) AL10.alDeleteBuffers(buffer);
            AL10.alGetError();
        }
        freeBuffers.clear();
        source = 0;
        queuedBuffers = 0;
        context = 0L;
    }
}
