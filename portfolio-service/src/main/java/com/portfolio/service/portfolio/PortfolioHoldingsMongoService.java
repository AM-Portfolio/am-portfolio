package com.portfolio.service.portfolio;

import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import com.portfolio.model.TimeInterval;
import com.portfolio.model.portfolio.PortfolioHoldings;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import java.time.LocalDateTime;

@Service
@Slf4j
@RequiredArgsConstructor
public class PortfolioHoldingsMongoService {

    private final MongoTemplate mongoTemplate;

    @Value("${portfolio.snapshot.freshness-minutes:15}")
    private int freshnessMinutes;

    @Async("taskExecutor")
    public void cachePortfolioHoldings(PortfolioHoldings holdings, String userId, TimeInterval interval, String portfolioId) {
        // Redis is the calc cache; stop writing duplicate portfolio_holdings_cache docs.
        log.trace("Skipping Mongo portfolio_holdings_cache write for user={}", userId);
    }

    public Optional<PortfolioHoldings> getLatestHoldings(String userId, TimeInterval interval, String portfolioId) {
        // Intentionally empty: Redis + SoT portfolios are the read path.
        return Optional.empty();
    }

    public void deleteCache(String userId, TimeInterval interval, String portfolioId) {
        String key = buildKey(userId, interval, portfolioId);
        try {
            Query query = new Query(Criteria.where("_id").is(key));
            mongoTemplate.remove(query, "portfolio_holdings_cache");
            log.debug("Deleted stale portfolio holdings from Mongo for key: {}", key);
        } catch (Exception e) {
            log.error("Error deleting portfolio holdings from Mongo cache for key {}: {}", key, e.getMessage());
        }
    }

    private String buildKey(String userId, TimeInterval interval, String portfolioId) {
        String intervalCode = interval != null ? interval.getCode() : "default";
        String portPart = (portfolioId != null && !portfolioId.trim().isEmpty()) ? portfolioId : "all";
        return userId + ":" + portPart + ":" + intervalCode;
    }

    @lombok.Data
    private static class MongoCacheDoc {
        private String id;
        private PortfolioHoldings holdings;
        private LocalDateTime updatedAt;
    }
}
