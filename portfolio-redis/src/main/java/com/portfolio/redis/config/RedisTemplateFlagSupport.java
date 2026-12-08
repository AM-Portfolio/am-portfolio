package com.portfolio.redis.config;

import com.am.libraries.featureflag.service.GrowthBookService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Shared GrowthBook {@code redis-enabled} gate and dynamic proxy helpers for Redis templates.
 * When disabled, all value/hash/zset/set/key operations return safe empty defaults without I/O,
 * and {@code setIfAbsent}/{@code delete} coordinate via an in-process lock map.
 */
@Slf4j
final class RedisTemplateFlagSupport {

    static final String FLAG_KEY = "redis-enabled";

    private record LocalLockEntry(Object owner, long expiresAtMs) {
        boolean isExpired(long nowMs) {
            return nowMs >= expiresAtMs;
        }
    }

    private static final ConcurrentHashMap<Object, LocalLockEntry> LOCAL_LOCKS = new ConcurrentHashMap<>();
    static final RedisAvailabilityGuard CIRCUIT = new RedisAvailabilityGuard();

    private RedisTemplateFlagSupport() {}

    static boolean isAvailable(GrowthBookService growthBookService, AtomicReference<Boolean> lastState) {
        return isEnabled(growthBookService, lastState) && CIRCUIT.allowCall();
    }

    static <T> T executeWithCircuit(Supplier<T> call, Supplier<T> fallback) {
        try {
            T result = call.get();
            CIRCUIT.onSuccess();
            return result;
        } catch (Throwable t) {
            CIRCUIT.onFailure(t);
            if (RedisAvailabilityGuard.isTransientRedisFailure(t)) {
                return fallback.get();
            }
            throw t;
        }
    }

    static boolean isEnabled(GrowthBookService growthBookService, AtomicReference<Boolean> lastState) {
        boolean enabled = growthBookService == null || growthBookService.isOn(FLAG_KEY);
        Boolean prev = lastState.get();
        if (prev == null || prev != enabled) {
            lastState.set(enabled);
            if (enabled) {
                log.info("[Redis-FF] Redis caching is now ENABLED via GrowthBook feature flag.");
            } else {
                log.warn("[Redis-FF] Redis caching is now DISABLED via GrowthBook feature flag. Bypassing all Redis operations.");
            }
        }
        return enabled;
    }

    @SuppressWarnings("unchecked")
    static <T> T proxyOps(
            Class<T> iface,
            T delegate,
            GrowthBookService growthBookService,
            AtomicReference<Boolean> lastState) {
        return (T) Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                (proxy, method, args) -> {
                    if (!isAvailable(growthBookService, lastState)) {
                        return disabledResult(iface, method.getName(), args, method.getReturnType());
                    }
                    try {
                        Object result = method.invoke(delegate, args);
                        CIRCUIT.onSuccess();
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        Throwable cause = ite.getCause() != null ? ite.getCause() : ite;
                        CIRCUIT.onFailure(cause);
                        if (RedisAvailabilityGuard.isTransientRedisFailure(cause)) {
                            return disabledResult(iface, method.getName(), args, method.getReturnType());
                        }
                        throw cause;
                    }
                });
    }

    private static Object disabledResult(Class<?> iface, String methodName, Object[] args, Class<?> returnType) {
        if (iface == ValueOperations.class) {
            return handleDisabledValueOp(methodName, args, returnType);
        }
        return defaultReturn(methodName, args, returnType);
    }

    @SuppressWarnings("unchecked")
    static <T> Cursor<T> emptyCursor() {
        return (Cursor<T>) Proxy.newProxyInstance(
                Cursor.class.getClassLoader(),
                new Class<?>[]{Cursor.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasNext" -> Boolean.FALSE;
                    case "isClosed" -> Boolean.TRUE;
                    case "getCursorId", "getPosition" -> 0L;
                    case "next" -> throw new java.util.NoSuchElementException();
                    default -> null;
                });
    }

    static Object defaultReturn(String methodName, Object[] args, Class<?> returnType) {
        if (returnType == void.class || returnType == Void.class) {
            return null;
        }
        if (List.class.isAssignableFrom(returnType)) {
            if (("multiGet".equals(methodName) || "multiGet".equalsIgnoreCase(methodName))
                    && args != null && args.length > 0 && args[0] instanceof Collection<?> c) {
                return Collections.nCopies(c.size(), null);
            }
            return Collections.emptyList();
        }
        if (Set.class.isAssignableFrom(returnType)) {
            return Collections.emptySet();
        }
        if (Map.class.isAssignableFrom(returnType)) {
            return Collections.emptyMap();
        }
        if (returnType == Boolean.class || returnType == boolean.class) {
            return false;
        }
        if (returnType == Long.class || returnType == long.class) {
            return 0L;
        }
        if (returnType == Double.class || returnType == double.class) {
            return null;
        }
        return null;
    }

    private static Object handleDisabledValueOp(String methodName, Object[] args, Class<?> returnType) {
        if ("setIfAbsent".equals(methodName) && args != null && args.length >= 2 && args[0] != null) {
            return tryAcquireLocalLock(args);
        }
        if ("get".equals(methodName) && args != null && args.length == 1 && args[0] != null) {
            LocalLockEntry entry = LOCAL_LOCKS.get(args[0]);
            if (entry == null) {
                return null;
            }
            if (entry.isExpired(System.currentTimeMillis())) {
                LOCAL_LOCKS.remove(args[0], entry);
                return null;
            }
            return entry.owner();
        }
        return defaultReturn(methodName, args, returnType);
    }

    private static boolean tryAcquireLocalLock(Object[] args) {
        Object key = args[0];
        Object value = args[1];
        long now = System.currentTimeMillis();
        long expiresAtMs = Long.MAX_VALUE;
        if (args.length == 3 && args[2] instanceof Duration d) {
            long ttlMs = Math.max(0L, d.toMillis());
            expiresAtMs = ttlMs == 0L ? now : now + ttlMs;
        } else if (args.length == 4 && args[2] instanceof Long t && args[3] instanceof TimeUnit unit) {
            long ttlMs = Math.max(0L, unit.toMillis(t));
            expiresAtMs = ttlMs == 0L ? now : now + ttlMs;
        }
        final long finalExpires = expiresAtMs;
        boolean[] acquired = {false};
        LOCAL_LOCKS.compute(key, (k, existing) -> {
            if (existing == null || existing.isExpired(now)) {
                acquired[0] = true;
                return new LocalLockEntry(value, finalExpires);
            }
            return existing;
        });
        return acquired[0];
    }

    static boolean releaseLocalLock(Object key) {
        if (key == null) {
            return false;
        }
        return LOCAL_LOCKS.remove(key) != null;
    }

    static long releaseLocalLocks(Collection<?> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0L;
        }
        long removed = 0L;
        for (Object key : keys) {
            if (key != null && LOCAL_LOCKS.remove(key) != null) {
                removed++;
            }
        }
        return removed;
    }

    static boolean releaseLocalLockIfOwner(Object key, Object expectedOwner) {
        if (key == null) {
            return false;
        }
        boolean[] removed = {false};
        LOCAL_LOCKS.computeIfPresent(key, (k, existing) -> {
            if (Objects.equals(existing.owner(), expectedOwner)) {
                removed[0] = true;
                return null;
            }
            return existing;
        });
        return removed[0];
    }

    static <K, V> ValueOperations<K, V> wrapValueOps(
            ValueOperations<K, V> real, GrowthBookService gb, AtomicReference<Boolean> state) {
        return proxyOps(ValueOperations.class, real, gb, state);
    }

    @SuppressWarnings("unchecked")
    static <K, HK, HV> HashOperations<K, HK, HV> wrapHashOps(
            HashOperations<K, HK, HV> real, GrowthBookService gb, AtomicReference<Boolean> state) {
        return proxyOps(HashOperations.class, real, gb, state);
    }

    @SuppressWarnings("unchecked")
    static <K, V> ZSetOperations<K, V> wrapZSetOps(
            ZSetOperations<K, V> real, GrowthBookService gb, AtomicReference<Boolean> state) {
        return proxyOps(ZSetOperations.class, real, gb, state);
    }

    @SuppressWarnings("unchecked")
    static <K, V> SetOperations<K, V> wrapSetOps(
            SetOperations<K, V> real, GrowthBookService gb, AtomicReference<Boolean> state) {
        return proxyOps(SetOperations.class, real, gb, state);
    }
}
