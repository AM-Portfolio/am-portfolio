package com.portfolio.redis.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Shared-by-symbol sector / industry / mcap metadata (not per-user).
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class PortfolioSectorRedisService {

    public record SectorMeta(
            String symbol,
            String sector,
            String industry,
            String marketCapType,
            Double marketCapValue,
            String companyName) {
    }

    @Value("${cache.redis.enabled:true}")
    private boolean redisEnabled;

    @Value("${spring.data.redis.portfolio-sector.key-prefix:${REDIS_KEY_PREFIX:portfolio:}sector:}")
    private String keyPrefix;

    @Value("${spring.data.redis.portfolio-sector.ttl-hours:72}")
    private long ttlHours;

    @Nullable
    private final RedisTemplate<String, Object> redisTemplate;

    @Autowired(required = false)
    @Qualifier("taskExecutor")
    @Nullable
    private Executor taskExecutor;

    private volatile Executor fallbackExecutor;

    private static final int REDIS_CHUNK_SIZE = 500;
    private static final long L1_TTL_MS = Duration.ofHours(6).toMillis();
    private final ConcurrentHashMap<String, L1SectorEntry> l1 = new ConcurrentHashMap<>();

    private record L1SectorEntry(SectorMeta meta, long expiresAtMs) {
    }

    public Map<String, SectorMeta> getBySymbols(List<String> symbols) {
        Map<String, SectorMeta> out = new HashMap<>();
        if (symbols == null || symbols.isEmpty()) {
            return out;
        }
        long now = System.currentTimeMillis();
        List<String> missingSymbols = new ArrayList<>();
        Map<String, List<String>> upperToOriginals = new LinkedHashMap<>();
        for (String symbol : symbols) {
            if (symbol == null || symbol.isBlank()) {
                continue;
            }
            String upper = symbol.trim().toUpperCase();
            L1SectorEntry l1Hit = l1.get(upper);
            if (l1Hit != null && l1Hit.expiresAtMs() > now) {
                out.put(symbol, l1Hit.meta());
                continue;
            }
            upperToOriginals.computeIfAbsent(upper, k -> {
                missingSymbols.add(k);
                return new ArrayList<>(1);
            }).add(symbol);
        }
        if (missingSymbols.isEmpty() || !redisEnabled || redisTemplate == null) {
            return out;
        }
        for (int i = 0; i < missingSymbols.size(); i += REDIS_CHUNK_SIZE) {
            int end = Math.min(i + REDIS_CHUNK_SIZE, missingSymbols.size());
            List<String> chunk = missingSymbols.subList(i, end);
            List<String> keys = chunk.stream().map(u -> keyPrefix + u).toList();
            try {
                List<Object> rawValues = redisTemplate.opsForValue().multiGet(keys);
                if (rawValues == null) {
                    continue;
                }
                for (int idx = 0; idx < chunk.size() && idx < rawValues.size(); idx++) {
                    Object raw = rawValues.get(idx);
                    if (raw == null) {
                        continue;
                    }
                    String upper = chunk.get(idx);
                    SectorMeta meta = raw instanceof SectorMeta m
                            ? m
                            : (raw instanceof Map<?, ?> map ? fromMap(upper, map) : null);
                    if (meta == null) {
                        continue;
                    }
                    l1.put(upper, new L1SectorEntry(meta, now + L1_TTL_MS));
                    for (String orig : upperToOriginals.getOrDefault(upper, List.of())) {
                        out.put(orig, meta);
                    }
                }
            } catch (Throwable t) {
                log.warn("Sector redis multiGet chunk failed (size={}): {}", chunk.size(), t.getMessage());
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public void putAll(Map<String, SectorMeta> metas) {
        if (metas == null || metas.isEmpty()) {
            return;
        }
        long exp = System.currentTimeMillis() + L1_TTL_MS;
        List<Map.Entry<String, SectorMeta>> valid = new ArrayList<>(metas.size());
        for (Map.Entry<String, SectorMeta> e : metas.entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null) {
                continue;
            }
            String upper = e.getKey().trim().toUpperCase();
            l1.put(upper, new L1SectorEntry(e.getValue(), exp));
            valid.add(Map.entry(upper, e.getValue()));
        }
        if (!redisEnabled || redisTemplate == null || valid.isEmpty()) {
            return;
        }
        resolveExecutor().execute(() -> writeRedisBatches(valid));
    }

    private void writeRedisBatches(List<Map.Entry<String, SectorMeta>> valid) {
        long ttlSeconds = Duration.ofHours(ttlHours > 0 ? ttlHours : 72).getSeconds();
        RedisSerializer<String> keySer = (RedisSerializer<String>) redisTemplate.getKeySerializer();
        RedisSerializer<Object> valSer = (RedisSerializer<Object>) redisTemplate.getValueSerializer();
        for (int i = 0; i < valid.size(); i += REDIS_CHUNK_SIZE) {
            int end = Math.min(i + REDIS_CHUNK_SIZE, valid.size());
            List<Map.Entry<String, SectorMeta>> chunk = valid.subList(i, end);
            try {
                redisTemplate.executePipelined((RedisCallback<?>) connection -> {
                    for (Map.Entry<String, SectorMeta> e : chunk) {
                        SectorMeta meta = e.getValue();
                        Map<String, Object> payload = new HashMap<>();
                        payload.put("symbol", meta.symbol());
                        payload.put("sector", meta.sector());
                        payload.put("industry", meta.industry());
                        payload.put("marketCapType", meta.marketCapType());
                        payload.put("marketCapValue", meta.marketCapValue());
                        payload.put("companyName", meta.companyName());
                        byte[] k = keySer.serialize(keyPrefix + e.getKey());
                        byte[] v = valSer.serialize(payload);
                        if (k != null && v != null) {
                            connection.setEx(k, ttlSeconds, v);
                        }
                    }
                    return null;
                });
            } catch (Throwable ex) {
                log.warn("Sector redis pipeline write failed (chunk={}): {}", chunk.size(), ex.getMessage());
            }
        }
    }

    private Executor resolveExecutor() {
        if (taskExecutor != null) {
            return taskExecutor;
        }
        Executor exec = fallbackExecutor;
        if (exec == null) {
            synchronized (this) {
                exec = fallbackExecutor;
                if (exec == null) {
                    ThreadPoolExecutor pool = new ThreadPoolExecutor(
                            1,
                            2,
                            60L,
                            TimeUnit.SECONDS,
                            new ArrayBlockingQueue<>(64),
                            r -> {
                                Thread t = new Thread(r, "sector-redis-writer");
                                t.setDaemon(true);
                                return t;
                            },
                            new ThreadPoolExecutor.DiscardOldestPolicy());
                    pool.allowCoreThreadTimeOut(true);
                    exec = pool;
                    fallbackExecutor = exec;
                }
            }
        }
        return exec;
    }

    private static SectorMeta fromMap(String symbol, Map<?, ?> map) {
        return new SectorMeta(
                symbol,
                stringVal(map.get("sector")),
                stringVal(map.get("industry")),
                stringVal(map.get("marketCapType")),
                doubleVal(map.get("marketCapValue")),
                stringVal(map.get("companyName")));
    }

    private static String stringVal(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Double doubleVal(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        return null;
    }
}
