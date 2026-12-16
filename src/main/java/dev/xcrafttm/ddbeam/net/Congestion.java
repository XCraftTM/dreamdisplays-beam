package dev.xcrafttm.ddbeam.net;

import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import net.minecraft.network.Connection;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Optional;

/**
 * How far a game connection is behind: the bytes Netty has not handed to the socket yet.
 * Uses per-class {@link ClassValue} caches so fake players / custom packet listeners never poison real players,
 * and prefers Netty's thread-safe {@link Channel#bytesBeforeUnwritable()} over {@code Channel.unsafe()}.
 */
public final class Congestion {
    private static final ClassValue<Optional<Field>> CONNECTION_FIELD = new ClassValue<>() {
        @Override
        protected Optional<Field> computeValue(Class<?> type) {
            return findField(type, Connection.class);
        }
    };

    private static final ClassValue<Optional<Field>> CHANNEL_FIELD = new ClassValue<>() {
        @Override
        protected Optional<Field> computeValue(Class<?> type) {
            return findField(type, Channel.class);
        }
    };

    private Congestion() {
    }

    /** Bytes waiting on the connection of a packet listener (a player's connection, either side). */
    public static long pending(Object listener) {
        if (listener == null) return 0;
        try {
            Object connection;
            if (listener instanceof Connection) {
                connection = listener;
            } else {
                Field f = CONNECTION_FIELD.get(listener.getClass()).orElse(null);
                if (f == null) return 0;
                connection = f.get(listener);
            }
            if (connection == null) return 0;
            Field cf = CHANNEL_FIELD.get(connection.getClass()).orElse(null);
            if (cf == null) return 0;
            Channel channel = (Channel) cf.get(connection);
            if (channel == null) return 0;
            return pendingOnChannel(channel);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return 0;
        }
    }

    private static long pendingOnChannel(Channel channel) {
        // Thread-safe Netty water-mark estimate: highWaterMark - bytesBeforeUnwritable()
        long high = channel.config().getWriteBufferHighWaterMark();
        long before = channel.bytesBeforeUnwritable();
        if (before > 0 && high > before) return high - before;
        if (!channel.isWritable()) {
            // above high water mark: fall back to outboundBuffer only when already congested
            ChannelOutboundBuffer out = channel.unsafe().outboundBuffer();
            return out != null ? Math.max(high, out.totalPendingWriteBytes()) : high;
        }
        return 0;
    }

    private static Optional<Field> findField(Class<?> owner, Class<?> type) {
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (type.isAssignableFrom(f.getType()) && !Modifier.isStatic(f.getModifiers())) {
                    try {
                        f.setAccessible(true);
                        return Optional.of(f);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
        return Optional.empty();
    }
}
