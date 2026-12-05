package com.portfolio.redis.service;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import com.portfolio.model.analytics.Heatmap;
import com.portfolio.model.analytics.request.TimeFrameRequest;
import com.portfolio.redis.session.CashSessionClock;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
public class PortfolioHeatmapRedisService {

    @org.springframework.beans.factory.annotation.Value("${cache.redis.enabled:true}")
    private boolean isRedisEnabled;
    private final RedisTemplate<String, Heatmap> portfolioHeatmapRedisTemplate;
    private final ObjectProvider<CashSessionClock> cashSessionClock;

    @Value("${spring.data.redis.portfolio-heatmap.key-prefix:${REDIS_KEY_PREFIX:portfolio:}heatmap:}")
    private String portfolioHeatmapKeyPrefix;

    @Value("${spring.data.redis.portfolio-heatmap.ttl:900}")
    private Integer portfolioHeatmapTtl;

    /** Cash-hours mosaic TTL so tile % tracks quote TTL (~2 min), not 15 min. */
    @Value("${spring.data.redis.portfolio-heatmap.cash-hours-ttl:90}")
    private Integer portfolioHeatmapCashHoursTtl;

    @Async("taskExecutor")
    public CompletableFuture<Void> cacheHeatmap(Heatmap heatmap, String portfolioId, TimeFrameRequest interval) {
        return cacheHeatmap(heatmap, portfolioId, interval, null, null);
    }

    @Async("taskExecutor")
    public CompletableFuture<Void> cacheHeatmap(
            Heatmap heatmap, String portfolioId, TimeFrameRequest interval, String userId, String persona) {
        if (!isRedisEnabled)
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        if (heatmap == null || heatmap.getSectors() == null || heatmap.getSectors().isEmpty()) {
            log.debug("Skipping cache of empty heatmap for portfolio: {}", portfolioId);
            return CompletableFuture.completedFuture(null);
        }
        log.info("Starting async caching of portfolio heatmap - Portfolio: {}, Interval: {}",
                portfolioId, interval != null ? interval.getTimeFrame() : "null");

        String key = buildKey(portfolioId, interval, userId, persona);
        log.debug("Generated cache key: {} for portfolio: {}", key, portfolioId);

        try {
            Duration ttl = resolveTtl();
            log.debug("Setting cache with TTL: {} seconds for key: {}", ttl.getSeconds(), key);
            portfolioHeatmapRedisTemplate.opsForValue().set(key, heatmap, ttl);
            log.info("Successfully cached portfolio heatmap - Portfolio: {}, Key: {}, TTL: {} seconds",
                    portfolioId, key, ttl.getSeconds());
        } catch (Throwable e) {
            log.warn("Error caching portfolio heatmap (fail-open) key={}: {}", key, e.getMessage());
        }
        return CompletableFuture.completedFuture(null);
    }

    Duration resolveTtl() {
        if (isCashOpen()) {
            int cashTtl = portfolioHeatmapCashHoursTtl != null && portfolioHeatmapCashHoursTtl > 0
                    ? portfolioHeatmapCashHoursTtl
                    : 90;
            return Duration.ofSeconds(cashTtl);
        }
        int offHours = portfolioHeatmapTtl != null && portfolioHeatmapTtl > 0 ? portfolioHeatmapTtl : 900;
        return Duration.ofSeconds(offHours);
    }

    private boolean isCashOpen() {
        CashSessionClock clock = cashSessionClock != null ? cashSessionClock.getIfAvailable() : null;
        if (clock != null) {
            return clock.isCashOpen();
        }
        return PortfolioMarketDataRedisService.isCashMarketHours(
                java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata")));
    }

    public Optional<Heatmap> getCachedHeatmap(String portfolioId, TimeFrameRequest interval) {
        return getCachedHeatmap(portfolioId, interval, null, null);
    }

    public Optional<Heatmap> getCachedHeatmap(
            String portfolioId, TimeFrameRequest interval, String userId, String persona) {
        if (!isRedisEnabled)
            return java.util.Optional.empty();
        log.info("Retrieving latest portfolio heatmap - Portfolio: {}, Interval: {}",
                portfolioId, interval != null ? interval.getTimeFrame() : "null");

        String key = buildKey(portfolioId, interval, userId, persona);
        log.debug("Generated cache key: {} for portfolio: {}", key, portfolioId);

        try {
            Heatmap heatmap = portfolioHeatmapRedisTemplate.opsForValue().get(key);

            if (heatmap != null && heatmap.getSectors() != null && !heatmap.getSectors().isEmpty()) {
                log.info("Found portfolio heatmap in cache - Portfolio: {}, Key: {}", portfolioId, key);
                return Optional.of(heatmap);
            } else {
                log.debug("No portfolio heatmap found in cache - Portfolio: {}, Key: {}", portfolioId, key);
            }
        } catch (Throwable e) {
            log.warn("Error retrieving portfolio heatmap from cache (fail-open) key={}: {}", key, e.getMessage());
        }

        return Optional.empty();
    }

    private String buildKey(String portfolioId, TimeFrameRequest interval) {
        return buildKey(portfolioId, interval, null, null);
    }

    private String buildKey(String portfolioId, TimeFrameRequest interval, String userId, String persona) {
        String intervalCode = interval != null && interval.getTimeFrame() != null ? interval.getTimeFrame().getValue()
                : "all";
        String fromDate = interval != null && interval.getFromDate() != null ? interval.getFromDate().toString()
                : "null";
        String toDate = interval != null && interval.getToDate() != null ? interval.getToDate().toString() : "null";
        String scope = "ALL";
        String owner = userId;
        String personaPart = persona;
        if (interval instanceof com.portfolio.model.analytics.request.AdvancedAnalyticsRequest advanced) {
            String raw = advanced.getAssetScope();
            if (raw != null && !raw.isBlank()) {
                scope = raw.trim().toUpperCase(java.util.Locale.ROOT);
            }
            if (owner == null || owner.isBlank()) {
                owner = advanced.getCacheOwnerUserId();
            }
            if (personaPart == null || personaPart.isBlank()) {
                personaPart = advanced.getCachePersona();
            }
        }
        String ownerPart = (owner != null && !owner.isBlank()) ? owner : "anon";
        String personaKey = (personaPart != null && !personaPart.isBlank()) ? personaPart.trim() : "household";
        // sec4: user+persona scoped so All-portfolios ALL id cannot leak across users.
        String key = portfolioHeatmapKeyPrefix + "sec4:" + ownerPart + ":" + personaKey + ":" + portfolioId
                + ":" + intervalCode + ":" + fromDate + ":" + toDate + ":scope:" + scope;
        log.trace("Built cache key: {} for portfolio: {}, interval: {}, from: {}, to: {}, scope: {}",
                key, portfolioId, intervalCode, fromDate, toDate, scope);
        return key;
    }

    public void evictForUser(String userId) {
        if (!isRedisEnabled || userId == null || userId.isBlank()) {
            return;
        }
        try {
            String pattern = portfolioHeatmapKeyPrefix + "sec4:" + userId + ":*";
            java.util.List<String> matched = new java.util.ArrayList<>();
            var scanOptions = org.springframework.data.redis.core.ScanOptions.scanOptions()
                    .match(pattern)
                    .count(200)
                    .build();
            try (var cursor = portfolioHeatmapRedisTemplate.scan(scanOptions)) {
                cursor.forEachRemaining(matched::add);
            }
            if (!matched.isEmpty()) {
                portfolioHeatmapRedisTemplate.delete(matched);
                log.info("Evicted {} heatmap cache keys for user {}", matched.size(), userId);
            }
        } catch (Throwable e) {
            log.warn("Heatmap evict failed for user {}: {}", userId, e.getMessage());
        }
    }
}
