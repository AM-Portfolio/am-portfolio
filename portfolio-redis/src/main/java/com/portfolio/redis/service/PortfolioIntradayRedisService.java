package com.portfolio.redis.service;

import org.springframework.beans.factory.annotation.Value;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import com.portfolio.model.portfolio.IntradayDataPoint;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
public class PortfolioIntradayRedisService {

    @org.springframework.beans.factory.annotation.Value("${cache.redis.enabled:true}")
    private boolean isRedisEnabled;
    private final RedisTemplate<String, IntradayDataPoint[]> portfolioIntradayRedisTemplate;

    @Value("${REDIS_KEY_PREFIX:portfolio:}")
    private String redisKeyPrefix;

    private static final String KEY_SUFFIX = "intraday:v12:";
    @Value("${spring.data.redis.portfolio-intraday.cash-hours-minutes:5}")
    private int marketHoursTtlMinutes;
    @Value("${spring.data.redis.portfolio-intraday.off-hours-minutes:30}")
    private int offMarketHoursTtlMinutes;

    private String buildKey(String userId, String portfolioId) {
        String safePortfolioId = (portfolioId != null && !portfolioId.trim().isEmpty()) ? portfolioId : "all";
        return redisKeyPrefix + KEY_SUFFIX + userId + ":" + safePortfolioId;
    }

    public void cacheIntradayData(String userId, String portfolioId, List<IntradayDataPoint> data,
            boolean isMarketOpen) {
        if (!isRedisEnabled || portfolioIntradayRedisTemplate == null || data == null)
            return;
        String key = buildKey(userId, portfolioId);
        try {
            int mins = isMarketOpen ? Math.max(1, marketHoursTtlMinutes) : Math.max(1, offMarketHoursTtlMinutes);
            Duration ttl = Duration.ofMinutes(mins);
            IntradayDataPoint[] array = data.toArray(new IntradayDataPoint[0]);
            portfolioIntradayRedisTemplate.opsForValue().set(key, array, ttl);
        } catch (Throwable e) {
            log.warn("Failed to cache intraday data (fail-open) key={}: {}", key, e.getMessage());
        }
    }

    public Optional<List<IntradayDataPoint>> getIntradayData(String userId, String portfolioId) {
        if (!isRedisEnabled || portfolioIntradayRedisTemplate == null)
            return Optional.empty();
        String key = buildKey(userId, portfolioId);
        try {
            IntradayDataPoint[] array = portfolioIntradayRedisTemplate.opsForValue().get(key);
            if (array != null) {
                log.debug("Cache hit for intraday data key: {}", key);
                return Optional.of(Arrays.asList(array));
            }
        } catch (Throwable e) {
            log.warn("Failed to fetch intraday data from cache (fail-open) key={}: {}", key, e.getMessage());
        }
        return Optional.empty();
    }
}
