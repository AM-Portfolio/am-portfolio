package com.portfolio.redis.service;

import java.util.Collections;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import com.portfolio.model.TimeInterval;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
public class PortfolioSummaryRedisService {

    @org.springframework.beans.factory.annotation.Value("${cache.redis.enabled:true}")
    private boolean isRedisEnabled;
    private final RedisTemplate<String, PortfolioSummaryV1> portfolioSummaryRedisTemplate;

    @Value("${spring.data.redis.portfolio-summary.ttl}")
    private Integer portfolioSummaryTtl;

    @Value("${spring.data.redis.portfolio-summary.key-prefix}")
    private String portfolioSummaryKeyPrefix;

    @Async("taskExecutor")
    public CompletableFuture<Void> cachePortfolioSummary(PortfolioSummaryV1 summary, String userId,
            TimeInterval interval) {
        if (!isRedisEnabled)
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        return cachePortfolioSummary(summary, userId, interval, null);
    }

    @Async("taskExecutor")
    public CompletableFuture<Void> cachePortfolioSummary(PortfolioSummaryV1 summary, String userId,
            TimeInterval interval, String portfolioId) {
        if (!isRedisEnabled)
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        log.info("Starting async caching of portfolio summary - User: {}, Interval: {}",
                userId, interval != null ? interval.getCode() : "null");

        String key = buildKey(userId, interval, portfolioId);
        log.debug("Generated cache key: {} for user: {}", key, userId);

        try {
            // For short intervals, use the interval duration as TTL
            Duration ttl = interval != null && interval.getDuration() != null &&
                    interval.getDuration().compareTo(Duration.ofSeconds(portfolioSummaryTtl)) < 0
                            ? interval.getDuration()
                            : Duration.ofSeconds(portfolioSummaryTtl);

            log.debug("Setting cache with TTL: {} seconds for key: {}", ttl.getSeconds(), key);
            portfolioSummaryRedisTemplate.opsForValue().set(key, summary, ttl);
            log.info("Successfully cached portfolio summary - User: {}, Key: {}, TTL: {} seconds",
                    userId, key, ttl.getSeconds());
        } catch (Throwable e) {
            log.warn("Error caching portfolio summary (fail-open) - Key: {}, Error: {}",
                    key, e.getMessage());
        }
        return CompletableFuture.completedFuture(null);
    }

    public Optional<PortfolioSummaryV1> getLatestSummary(String userId, TimeInterval interval) {
        if (!isRedisEnabled)
            return java.util.Optional.empty();
        return getLatestSummary(userId, interval, null);
    }

    public Optional<PortfolioSummaryV1> getLatestSummary(String userId, TimeInterval interval, String portfolioId) {
        if (!isRedisEnabled)
            return java.util.Optional.empty();
        log.debug("Retrieving latest portfolio summary - User: {}, Interval: {}",
                userId, interval != null ? interval.getCode() : "null");

        String key = buildKey(userId, interval, portfolioId);
        log.debug("Generated cache key: {} for user: {}", key, userId);

        try {
            PortfolioSummaryV1 summary = portfolioSummaryRedisTemplate.opsForValue().get(key);

            if (summary != null) {
                if (portfolioSummaryTtl != null && portfolioSummaryTtl > 0 && summary.getLastUpdated() != null) {
                    Instant cutoff = Instant.now().minusSeconds(portfolioSummaryTtl.longValue());
                    // Timestamps are written in Asia/Kolkata; fall back to UTC only when IST skew
                    // looks future-dated.
                    Instant updatedIst = summary.getLastUpdated().atZone(java.time.ZoneId.of("Asia/Kolkata"))
                            .toInstant();
                    Instant effective = updatedIst.isAfter(Instant.now().plusSeconds(60))
                            ? summary.getLastUpdated().toInstant(ZoneOffset.UTC)
                            : updatedIst;
                    if (effective.isAfter(cutoff)) {
                        return Optional.of(summary);
                    }
                    // Let Redis TTL expire or async overwrite instead of sync delete on read.
                    return Optional.empty();
                }
                return Optional.of(summary);
            }
        } catch (Throwable e) {
            log.warn("Error retrieving portfolio summary from cache (fail-open) - Key: {}, Error: {}",
                    key, e.getMessage());
        }

        return Optional.empty();
    }

    /**
     * Batch-fetch summaries for multiple portfolioIds in a single Redis multiGet
     * chunked by 500 keys.
     * Avoids N*2 sequential Redis round-trips in /list, /accounts-hub, and X-Ray
     * weights.
     */
    public java.util.Map<String, PortfolioSummaryV1> getLatestSummariesBatch(
            String userId, TimeInterval interval, java.util.List<String> portfolioIds) {
        java.util.Map<String, PortfolioSummaryV1> result = new java.util.HashMap<>();
        if (!isRedisEnabled || userId == null || userId.isBlank()
                || portfolioIds == null || portfolioIds.isEmpty()) {
            return result;
        }
        int chunkSize = RedisPipelineSupport.CHUNK_SIZE;
        Instant cutoff = (portfolioSummaryTtl != null && portfolioSummaryTtl > 0)
                ? Instant.now().minusSeconds(portfolioSummaryTtl.longValue())
                : null;
        for (int i = 0; i < portfolioIds.size(); i += chunkSize) {
            int end = Math.min(i + chunkSize, portfolioIds.size());
            java.util.List<String> chunk = portfolioIds.subList(i, end);
            java.util.List<String> keys = chunk.stream()
                    .map(pid -> buildKey(userId, interval, pid))
                    .toList();
            try {
                java.util.List<PortfolioSummaryV1> values = portfolioSummaryRedisTemplate.opsForValue().multiGet(keys);
                if (values == null) {
                    continue;
                }
                for (int idx = 0; idx < chunk.size() && idx < values.size(); idx++) {
                    PortfolioSummaryV1 summary = values.get(idx);
                    if (summary == null) {
                        continue;
                    }
                    if (cutoff != null && summary.getLastUpdated() != null) {
                        Instant updatedIst = summary.getLastUpdated().atZone(java.time.ZoneId.of("Asia/Kolkata"))
                                .toInstant();
                        Instant effective = updatedIst.isAfter(Instant.now().plusSeconds(60))
                                ? summary.getLastUpdated().toInstant(ZoneOffset.UTC)
                                : updatedIst;
                        if (!effective.isAfter(cutoff)) {
                            continue;
                        }
                    }
                    result.put(chunk.get(idx), summary);
                }
            } catch (Throwable e) {
                log.warn("Error batch retrieving portfolio summaries (fail-open): {}", e.getMessage());
            }
        }
        return result;
    }

    private String buildKey(String userId, TimeInterval interval, String portfolioId) {
        String intervalCode = interval != null ? interval.getCode() : "all";
        String portPart = (portfolioId != null && !portfolioId.trim().isEmpty()) ? portfolioId : "all";
        String key = portfolioSummaryKeyPrefix + userId + ":" + portPart + ":" + intervalCode;
        log.trace("Built cache key: {} for user: {}, interval: {}", key, userId, intervalCode);
        return key;
    }

    public void evictPortfolioSummary(String userId, String portfolioId) {
        if (!isRedisEnabled)
            return;
        try {
            for (TimeInterval interval : TimeInterval.values()) {
                String key = buildKey(userId, interval, portfolioId);
                portfolioSummaryRedisTemplate.delete(key);
                log.debug("Evicted portfolio summary cache for key: {}", key);

                String allKey = buildKey(userId, interval, null);
                portfolioSummaryRedisTemplate.delete(allKey);
                log.debug("Evicted 'all' portfolio summary cache for key: {}", allKey);

                // Persona aggregates (parity with holdings evict)
                String allYou = buildKey(userId, interval, "all:you");
                portfolioSummaryRedisTemplate.delete(allYou);
            }
        } catch (Exception e) {
            log.error("Error evicting portfolio summary cache for user {} portfolio {}: {}", userId, portfolioId,
                    e.getMessage());
        }
    }
}
