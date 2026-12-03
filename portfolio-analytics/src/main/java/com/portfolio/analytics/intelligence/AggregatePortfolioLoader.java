package com.portfolio.analytics.intelligence;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.family.HoldingsPersona;
import com.am.common.amcommondata.service.PortfolioService;
import com.portfolio.model.TimeInterval;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.redis.service.PortfolioSummaryRedisService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Loads the authenticated owner's portfolios and merges BROKER books for All-Portfolios analytics.
 * Short L1 TTL avoids re-reading Mongo on every Overview /all/* call.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AggregatePortfolioLoader {

    static final long MERGE_TTL_MS = 45_000L;

    private final PortfolioService portfolioService;
    private final AggregatePortfolioFactory aggregatePortfolioFactory;
    private final ObjectProvider<PortfolioSummaryRedisService> portfolioSummaryRedis;

    private final ConcurrentHashMap<String, CachedMerge> mergeCache = new ConcurrentHashMap<>();

    public PortfolioModelV1 loadMerged(String userId) {
        return loadMerged(userId, null);
    }

    public PortfolioModelV1 loadMerged(String userId, String persona) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId required");
        }
        String owner = userId.trim();
        String key = owner + "|" + (HoldingsPersona.isHousehold(persona) ? HoldingsPersona.HOUSEHOLD : persona.trim());
        long now = System.currentTimeMillis();
        CachedMerge hit = mergeCache.get(key);
        if (hit != null && hit.expiresAtMs() > now) {
            return hit.model();
        }
        List<PortfolioModelV1> books = portfolioService.getPortfoliosByUserId(owner);
        List<PortfolioModelV1> scoped = books == null ? List.of() : books.stream()
                .filter(p -> p != null && HoldingsPersona.matches(p.getFamilyMemberId(), persona))
                .toList();
        PortfolioModelV1 merged = aggregatePortfolioFactory.mergeBrokerBooks(owner, scoped);
        mergeCache.put(key, new CachedMerge(merged, now + MERGE_TTL_MS));
        return merged;
    }

    /** Per-broker book values for All-Portfolios X-Ray By Portfolio tab. */
    public Map<String, Double> loadBrokerBookValues(String userId) {
        return loadBrokerBookValues(userId, null);
    }

    public Map<String, Double> loadBrokerBookValues(String userId, String persona) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId required");
        }
        List<PortfolioModelV1> books = portfolioService.getPortfoliosByUserId(userId.trim());
        List<PortfolioModelV1> scoped = books == null ? List.of() : books.stream()
                .filter(p -> p != null && HoldingsPersona.matches(p.getFamilyMemberId(), persona))
                .toList();
        for (PortfolioModelV1 p : scoped) {
            overlayStickyTotal(p);
        }
        return AggregatePortfolioFactory.brokerBookValues(scoped);
    }

    /** Prefer sticky Redis summary when line marks are cold so By-Portfolio still lists funded books. */
    private void overlayStickyTotal(PortfolioModelV1 portfolio) {
        if (portfolio == null || portfolio.getId() == null) {
            return;
        }
        PortfolioSummaryRedisService redis = portfolioSummaryRedis.getIfAvailable();
        if (redis == null) {
            return;
        }
        String owner = portfolio.getOwner();
        if (owner == null || owner.isBlank()) {
            return;
        }
        try {
            Optional<PortfolioSummaryV1> cached =
                    redis.getLatestSummary(owner, TimeInterval.OVERALL, portfolio.getId().toString());
            if (cached.isEmpty()) {
                cached = redis.getLatestSummary(owner, TimeInterval.ONE_DAY, portfolio.getId().toString());
            }
            if (cached.isEmpty() || cached.get().getCurrentValue() == null) {
                return;
            }
            double nav = cached.get().getCurrentValue();
            if (nav > 0) {
                portfolio.setTotalValue(nav);
            }
        } catch (Exception e) {
            log.debug("Sticky overlay for broker book values skipped: {}", e.getMessage());
        }
    }

    /** Drop L1 merge after holdings writes so All-Portfolios reflects new books. */
    public void evict(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String prefix = userId.trim();
        mergeCache.keySet().removeIf(k -> k.equals(prefix) || k.startsWith(prefix + "|"));
    }

    private record CachedMerge(PortfolioModelV1 model, long expiresAtMs) {}
}
