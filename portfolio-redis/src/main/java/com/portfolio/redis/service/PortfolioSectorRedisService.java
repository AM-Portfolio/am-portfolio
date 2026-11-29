package com.portfolio.redis.service;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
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

    @Value("${spring.data.redis.portfolio-sector.key-prefix:portfolio:sector:}")
    private String keyPrefix;

    @Value("${spring.data.redis.portfolio-sector.ttl-hours:72}")
    private long ttlHours;

    @Nullable
    private final RedisTemplate<String, Object> redisTemplate;

    public Map<String, SectorMeta> getBySymbols(List<String> symbols) {
        Map<String, SectorMeta> out = new HashMap<>();
        if (!redisEnabled || redisTemplate == null || symbols == null || symbols.isEmpty()) {
            return out;
        }
        for (String symbol : symbols) {
            if (symbol == null || symbol.isBlank()) {
                continue;
            }
            try {
                Object raw = redisTemplate.opsForValue().get(keyPrefix + symbol.toUpperCase());
                if (raw instanceof SectorMeta meta) {
                    out.put(symbol, meta);
                } else if (raw instanceof Map<?, ?> map) {
                    out.put(symbol, fromMap(symbol, map));
                }
            } catch (Exception e) {
                log.debug("Sector redis miss/read fail for {}: {}", symbol, e.getMessage());
            }
        }
        return out;
    }

    public void putAll(Map<String, SectorMeta> metas) {
        if (!redisEnabled || redisTemplate == null || metas == null || metas.isEmpty()) {
            return;
        }
        Duration ttl = Duration.ofHours(ttlHours > 0 ? ttlHours : 72);
        for (Map.Entry<String, SectorMeta> e : metas.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            try {
                SectorMeta meta = e.getValue();
                Map<String, Object> payload = new HashMap<>();
                payload.put("symbol", meta.symbol());
                payload.put("sector", meta.sector());
                payload.put("industry", meta.industry());
                payload.put("marketCapType", meta.marketCapType());
                payload.put("marketCapValue", meta.marketCapValue());
                payload.put("companyName", meta.companyName());
                redisTemplate.opsForValue().set(
                        keyPrefix + e.getKey().toUpperCase(),
                        payload,
                        ttl.toHours(),
                        TimeUnit.HOURS);
            } catch (Exception ex) {
                log.debug("Sector redis write fail for {}: {}", e.getKey(), ex.getMessage());
            }
        }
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
