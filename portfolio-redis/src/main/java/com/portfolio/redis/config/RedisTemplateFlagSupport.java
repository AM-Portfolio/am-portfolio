package com.portfolio.redis.config;

import com.am.libraries.featureflag.service.GrowthBookService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared GrowthBook {@code redis-enabled} gate and dynamic proxy helpers for Redis templates.
 * When disabled, all value/hash/zset/set/key operations return safe empty defaults without I/O.
 */
@Slf4j
final class RedisTemplateFlagSupport {

    static final String FLAG_KEY = "redis-enabled";

    private RedisTemplateFlagSupport() {}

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
                    if (!isEnabled(growthBookService, lastState)) {
                        return defaultReturn(method.getName(), args, method.getReturnType());
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getCause() != null ? ite.getCause() : ite;
                    }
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
            // setIfAbsent acts like lock acquired when Redis is disabled (local single-pod behavior)
            if ("setIfAbsent".equals(methodName)) {
                return true;
            }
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
