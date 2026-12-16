package dev.xcrafttm.ddbeam.paper;

import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * How far a player's connection is behind: the bytes Netty has not handed to the socket yet.
 * Works behind Velocity/BungeeCord proxies (no remote-address equality check), caches reflective handles per class
 * via {@link ClassValue} so NPCs/fake players never disable throttling for real players, and uses thread-safe
 * Netty water-mark inspection.
 */
final class Congestion {
    private record HandleAccess(Method getHandle, Field[] path) {
    }

    private final ClassValue<Optional<HandleAccess>> accessByClass = new ClassValue<>() {
        @Override
        protected Optional<HandleAccess> computeValue(Class<?> type) {
            try {
                Method getHandle = type.getMethod("getHandle");
                return Optional.of(new HandleAccess(getHandle, null));
            } catch (NoSuchMethodException e) {
                return Optional.empty();
            }
        }
    };

    private final java.util.concurrent.ConcurrentHashMap<Class<?>, Field[]> resolvedPaths = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<Class<?>> unsupportedHandles = java.util.concurrent.ConcurrentHashMap.newKeySet();

    long pending(Player player) {
        if (player == null) return 0;
        Optional<HandleAccess> access = accessByClass.get(player.getClass());
        if (access.isEmpty()) return 0;
        try {
            Object handle = access.get().getHandle().invoke(player);
            if (handle == null) return 0;
            Class<?> handleClass = handle.getClass();
            if (unsupportedHandles.contains(handleClass)) return 0;
            Field[] path = resolvedPaths.get(handleClass);
            if (path == null) {
                path = find(handle);
                if (path == null) {
                    unsupportedHandles.add(handleClass);
                    return 0;
                }
                resolvedPaths.put(handleClass, path);
            }
            Object at = handle;
            for (Field f : path) {
                at = f.get(at);
                if (at == null) return 0;
            }
            if (!(at instanceof Channel channel)) return 0;
            return pendingOnChannel(channel);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return 0;
        }
    }

    private static long pendingOnChannel(Channel channel) {
        long high = channel.config().getWriteBufferHighWaterMark();
        long before = channel.bytesBeforeUnwritable();
        if (before > 0 && high > before) return high - before;
        if (!channel.isWritable()) {
            ChannelOutboundBuffer out = channel.unsafe().outboundBuffer();
            return out != null ? Math.max(high, out.totalPendingWriteBytes()) : high;
        }
        return 0;
    }

    /** Player -> ServerGamePacketListenerImpl -> Connection -> Netty Channel (no remote IP equality check). */
    private static Field[] find(Object handle) throws ReflectiveOperationException {
        for (Field a : fields(handle.getClass())) {
            Object listener = a.get(handle);
            if (listener == null) continue;
            for (Field b : fields(listener.getClass())) {
                Object connection = b.get(listener);
                if (connection == null) continue;
                for (Field c : fields(connection.getClass())) {
                    if (!Channel.class.isAssignableFrom(c.getType())) continue;
                    Channel channel = (Channel) c.get(connection);
                    if (channel != null) return new Field[]{a, b, c};
                }
            }
        }
        return null;
    }

    private static List<Field> fields(Class<?> type) {
        List<Field> out = new ArrayList<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive() || f.getType().isArray()) continue;
                String name = f.getType().getName();
                if (!name.startsWith("net.minecraft.") && !Channel.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                } catch (RuntimeException e) {
                    continue;
                }
                out.add(f);
            }
        }
        return out;
    }
}
