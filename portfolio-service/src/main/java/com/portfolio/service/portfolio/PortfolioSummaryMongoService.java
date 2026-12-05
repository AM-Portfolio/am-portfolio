package com.portfolio.service.portfolio;

import java.util.Optional;
import java.time.LocalDateTime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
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

    @Value("${portfolio.snapshot.freshness-minutes:15}")
    private int freshnessMinutes;

    @Async("taskExecutor")
    public void cachePortfolioSummary(PortfolioSummaryV1 summary, String userId, TimeInterval interval, String portfolioId) {
        if (summary == null || userId == null || userId.isBlank()) {
            return;
        }
        String key = buildKey(userId, interval, portfolioId);
        try {
            Query query = new Query(Criteria.where("_id").is(key));
            Update update = new Update()
                    .set("summary", summary)
                    .set("updatedAt", LocalDateTime.now());
            mongoTemplate.upsert(query, update, "portfolio_summary_cache");
        } catch (Exception e) {
            log.warn("Failed Mongo summary cache upsert key={}: {}", key, e.getMessage());
        }
    }

    public Optional<PortfolioSummaryV1> getLatestFreshSummary(String userId, TimeInterval interval, String portfolioId) {
        String key = buildKey(userId, interval, portfolioId);
        try {
            Query query = new Query(Criteria.where("_id").is(key));
            MongoCacheDoc doc = mongoTemplate.findOne(query, MongoCacheDoc.class, "portfolio_summary_cache");
            if (doc == null || doc.getSummary() == null) {
                return Optional.empty();
            }
            LocalDateTime last = doc.getUpdatedAt();
            if (last == null || last.isBefore(LocalDateTime.now().minusMinutes(Math.max(1, freshnessMinutes)))) {
                return Optional.empty();
            }
            return Optional.of(doc.getSummary());
        } catch (Exception e) {
            log.warn("Failed Mongo summary cache read key={}: {}", key, e.getMessage());
            return Optional.empty();
        }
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
        // Match Redis portPart/interval (OVERALL and null -> "all").
        String intervalCode = interval != null ? interval.getCode() : "all";
        String portPart = (portfolioId != null && !portfolioId.trim().isEmpty()) ? portfolioId : "all";
        return userId + ":" + portPart + ":" + intervalCode;
    }

    @lombok.Data
    private static class MongoCacheDoc {
        private String id;
        private PortfolioSummaryV1 summary;
        private LocalDateTime updatedAt;
    }
}
