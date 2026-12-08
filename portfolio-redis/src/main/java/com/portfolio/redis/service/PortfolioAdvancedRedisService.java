package com.portfolio.redis.service;

import com.portfolio.model.analytics.response.AdvancedAnalyticsResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Fail-open Redis L2 cache for {@code POST /v1/analytics/portfolio/{id}/advanced}.
 */
@Service
@Slf4j
public class PortfolioAdvancedRedisService {

    @Value("${cache.redis.enabled:true}")
    private boolean isRedisEnabled;

    @Value("${spring.data.redis.portfolio-advanced.key-prefix:${REDIS_KEY_PREFIX:portfolio:}advanced:}")
    private String keyPrefix;

    @Value("${spring.data.redis.portfolio-advanced.ttl:300}")
    private int ttlSeconds;

    @Nullable
    private final RedisTemplate<String, AdvancedAnalyticsResponse> template;

    public PortfolioAdvancedRedisService(
            @Nullable RedisTemplate<String, AdvancedAnalyticsResponse> portfolioAdvancedRedisTemplate) {
        this.template = portfolioAdvancedRedisTemplate;
    }

    public Optional<AdvancedAnalyticsResponse> get(String cacheKey) {
        if (!isRedisEnabled || template == null || cacheKey == null || cacheKey.isBlank()) {
            return Optional.empty();
        }
        String fullKey = keyPrefix + cacheKey;
        try {
            return Optional.ofNullable(template.opsForValue().get(fullKey));
        } catch (Throwable e) {
            log.warn("Advanced analytics Redis get failed (fail-open) key={}: {}", fullKey, e.getMessage());
            return Optional.empty();
        }
    }

    @Async("taskExecutor")
    public CompletableFuture<Void> putAsync(String cacheKey, AdvancedAnalyticsResponse response) {
        if (!isRedisEnabled || template == null || cacheKey == null || cacheKey.isBlank() || response == null) {
            return CompletableFuture.completedFuture(null);
        }
        String fullKey = keyPrefix + cacheKey;
        try {
            template.opsForValue().set(fullKey, response, Duration.ofSeconds(Math.max(30, ttlSeconds)));
        } catch (Throwable e) {
            log.warn("Advanced analytics Redis put failed (fail-open) key={}: {}", fullKey, e.getMessage());
        }
        return CompletableFuture.completedFuture(null);
    }
}
