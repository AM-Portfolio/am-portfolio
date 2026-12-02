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
    public CompletableFuture<Void> cachePortfolioSummary(PortfolioSummaryV1 summary, String userId, TimeInterval interval) {
        if (!isRedisEnabled) return java.util.concurrent.CompletableFuture.completedFuture(null);
        return cachePortfolioSummary(summary, userId, interval, null);
    }

    @Async("taskExecutor")
    public CompletableFuture<Void> cachePortfolioSummary(PortfolioSummaryV1 summary, String userId, TimeInterval interval, String portfolioId) {
        if (!isRedisEnabled) return java.util.concurrent.CompletableFuture.completedFuture(null);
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
        } catch (Exception e) {
            log.error("Error caching portfolio summary - User: {}, Key: {}, Error: {}", 
                userId, key, e.getMessage(), e);
        }
        return CompletableFuture.completedFuture(null);
    }

    public Optional<PortfolioSummaryV1> getLatestSummary(String userId, TimeInterval interval) {
        if (!isRedisEnabled) return java.util.Optional.empty();
        return getLatestSummary(userId, interval, null);
    }

    public Optional<PortfolioSummaryV1> getLatestSummary(String userId, TimeInterval interval, String portfolioId) {
        if (!isRedisEnabled) return java.util.Optional.empty();
        log.debug("Retrieving latest portfolio summary - User: {}, Interval: {}", 
            userId, interval != null ? interval.getCode() : "null");
            
        String key = buildKey(userId, interval, portfolioId);
        log.debug("Generated cache key: {} for user: {}", key, userId);
        
        try {
            PortfolioSummaryV1 summary = portfolioSummaryRedisTemplate.opsForValue().get(key);
            
            if (summary != null) {
                log.debug("Found portfolio summary in cache - User: {}, Key: {}", userId, key);
                
                // Summary cache freshness follows the configured calc TTL, not the chart interval.
                if (portfolioSummaryTtl != null && portfolioSummaryTtl > 0 && summary.getLastUpdated() != null) {
                    Instant cutoff = Instant.now().minusSeconds(portfolioSummaryTtl.longValue());

                    if (summary.getLastUpdated().atZone(java.time.ZoneId.systemDefault()).toInstant().isAfter(cutoff)) {
                        log.debug("Found fresh portfolio summary in cache - User: {}, Key: {}, LastUpdated: {}",
                            userId, key, summary.getLastUpdated());
                        return Optional.of(summary);
                    } else {
                        log.debug("Found stale portfolio summary in cache - User: {}, Key: {}, LastUpdated: {}, deleting",
                            userId, key, summary.getLastUpdated());
                        portfolioSummaryRedisTemplate.delete(key);
                    }
                } else {
                    log.debug("Found portfolio summary in cache with no interval constraint - User: {}, Key: {}", 
                        userId, key);
                    return Optional.of(summary);
                }
            } else {
                log.debug("No portfolio summary found in cache - User: {}, Key: {}", userId, key);
            }
        } catch (Exception e) {
            log.error("Error retrieving portfolio summary from cache - User: {}, Key: {}, Error: {}", 
                userId, key, e.getMessage(), e);
        }
        
        return Optional.empty();
    }

    private String buildKey(String userId, TimeInterval interval, String portfolioId) {
        String intervalCode = interval != null ? interval.getCode() : "all";
        String portPart = (portfolioId != null && !portfolioId.trim().isEmpty()) ? portfolioId : "all";
        String key = portfolioSummaryKeyPrefix + userId + ":" + portPart + ":" + intervalCode;
        log.trace("Built cache key: {} for user: {}, interval: {}", key, userId, intervalCode);
        return key;
    }

    public void evictPortfolioSummary(String userId, String portfolioId) {
        if (!isRedisEnabled) return;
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
            log.error("Error evicting portfolio summary cache for user {} portfolio {}: {}", userId, portfolioId, e.getMessage());
        }
    }
}

