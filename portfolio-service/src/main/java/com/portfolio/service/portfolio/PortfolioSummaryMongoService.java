package com.portfolio.service.portfolio;

import java.util.Optional;

import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import com.portfolio.model.TimeInterval;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
public class PortfolioSummaryMongoService {

    private final MongoTemplate mongoTemplate;

    @Async("taskExecutor")
    public void cachePortfolioSummary(PortfolioSummaryV1 summary, String userId, TimeInterval interval, String portfolioId) {
        // Redis is the calc cache; stop writing duplicate portfolio_summary_cache docs.
        log.trace("Skipping Mongo portfolio_summary_cache write for user={}", userId);
    }

    public Optional<PortfolioSummaryV1> getLatestFreshSummary(String userId, TimeInterval interval, String portfolioId) {
        return Optional.empty();
    }

    public void deleteCache(String userId, TimeInterval interval, String portfolioId) {
        String key = buildKey(userId, interval, portfolioId);
        try {
            Query query = new Query(Criteria.where("_id").is(key));
            mongoTemplate.remove(query, "portfolio_summary_cache");
            log.debug("Deleted stale portfolio summary from Mongo for key: {}", key);
        } catch (Exception e) {
            log.error("Error deleting portfolio summary from Mongo cache for key {}: {}", key, e.getMessage());
        }
    }

    private String buildKey(String userId, TimeInterval interval, String portfolioId) {
        String intervalCode = interval != null ? interval.getCode() : "default";
        String portPart = (portfolioId != null && !portfolioId.trim().isEmpty()) ? portfolioId : "all";
        return userId + ":" + portPart + ":" + intervalCode;
    }
}
