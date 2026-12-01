package com.portfolio.service.cache;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import com.portfolio.model.TimeInterval;
import com.portfolio.redis.service.PortfolioHeatmapRedisService;
import com.portfolio.redis.service.PortfolioHoldingsRedisService;
import com.portfolio.redis.service.PortfolioIntelligenceHistoryRedisService;
import com.portfolio.redis.service.PortfolioIntelligenceRedisService;
import com.portfolio.redis.service.PortfolioSummaryRedisService;
import com.portfolio.service.accounts.AccountsHubService;
import com.portfolio.service.portfolio.PortfolioHoldingsService;
import com.portfolio.service.portfolio.PortfolioSummaryMongoService;

/**
 * Centralized portfolio cache invalidation after book delete.
 * Phase 2.1 / 2.8 - Sprint 1
 */
@Slf4j
@Service
public class PortfolioCacheInvalidationService {

    private final PortfolioSummaryRedisService summaryRedisService;
    private final PortfolioHoldingsRedisService holdingsRedisService;
    private final PortfolioHoldingsService holdingsService;
    private final PortfolioIntelligenceRedisService intelligenceRedisService;
    private final PortfolioHeatmapRedisService heatmapRedisService;
    private final PortfolioSummaryMongoService summaryMongoService;

    @Nullable
    private final PortfolioIntelligenceHistoryRedisService intelligenceHistoryRedisService;

    @Nullable
    private final CacheManager cacheManager;

    public PortfolioCacheInvalidationService(
            PortfolioSummaryRedisService summaryRedisService,
            PortfolioHoldingsRedisService holdingsRedisService,
            PortfolioHoldingsService holdingsService,
            PortfolioIntelligenceRedisService intelligenceRedisService,
            PortfolioHeatmapRedisService heatmapRedisService,
            PortfolioSummaryMongoService summaryMongoService,
            @Autowired(required = false) PortfolioIntelligenceHistoryRedisService intelligenceHistoryRedisService,
            @Autowired(required = false) CacheManager cacheManager) {
        this.summaryRedisService = summaryRedisService;
        this.holdingsRedisService = holdingsRedisService;
        this.holdingsService = holdingsService;
        this.intelligenceRedisService = intelligenceRedisService;
        this.heatmapRedisService = heatmapRedisService;
        this.summaryMongoService = summaryMongoService;
        this.intelligenceHistoryRedisService = intelligenceHistoryRedisService;
        this.cacheManager = cacheManager;
    }

    /**
     * Complete cache invalidation after portfolio deletion.
     */
    public void invalidateAfterBookDelete(
            String owner,
            String portfolioId,
            String name,
            @Nullable String familyMemberId) {

        log.info("[CacheInvalidation] Starting complete eviction for user={}, portfolio={}, family={}",
                owner, portfolioId, familyMemberId);

        int evictedCaches = 0;

        try {
            summaryRedisService.evictPortfolioSummary(owner, portfolioId);
            holdingsRedisService.evictPortfolioHoldings(owner, portfolioId);
            evictedCaches++;

            if (name != null && !name.isBlank() && !name.equals(portfolioId)) {
                summaryRedisService.evictPortfolioSummary(owner, name);
                holdingsRedisService.evictPortfolioHoldings(owner, name);
            }

            // Household + you (already included inside summary/holdings evict helpers for "all"/"all:you"
            // when portfolioId is the book id). Explicit persona key for family member.
            if (familyMemberId != null && !familyMemberId.isBlank()) {
                String personaKey = "all:" + familyMemberId;
                summaryRedisService.evictPortfolioSummary(owner, personaKey);
                holdingsRedisService.evictPortfolioHoldings(owner, personaKey);
                log.debug("[CacheInvalidation] Evicted family member persona key: {}", personaKey);
            }
        } catch (Exception e) {
            log.error("[CacheInvalidation] Redis summary/holdings eviction failed", e);
        }

        try {
            holdingsService.evictPaintCacheForUser(owner);
            evictedCaches++;
        } catch (Exception e) {
            log.error("[CacheInvalidation] Paint cache eviction failed", e);
        }

        try {
            heatmapRedisService.evictForUser(owner);
            evictedCaches++;
        } catch (Exception e) {
            log.error("[CacheInvalidation] Heatmap eviction failed", e);
        }

        try {
            intelligenceRedisService.evict(portfolioId);
            intelligenceRedisService.evictAggregateForUser(owner);
            evictedCaches++;
        } catch (Exception e) {
            log.error("[CacheInvalidation] Intelligence eviction failed", e);
        }

        if (intelligenceHistoryRedisService != null) {
            try {
                intelligenceHistoryRedisService.evict(portfolioId);
                intelligenceHistoryRedisService.evict("user:" + owner + ":all");
                evictedCaches++;
            } catch (Exception e) {
                log.error("[CacheInvalidation] Intelligence history eviction failed", e);
            }
        }

        try {
            AccountsHubService.invalidateXirrCache(owner);
            evictedCaches++;
        } catch (Exception e) {
            log.error("[CacheInvalidation] XIRR cache eviction failed", e);
        }

        try {
            for (TimeInterval interval : TimeInterval.values()) {
                summaryMongoService.deleteCache(owner, interval, portfolioId);
                summaryMongoService.deleteCache(owner, interval, "all");
                summaryMongoService.deleteCache(owner, interval, "all:you");
                if (familyMemberId != null && !familyMemberId.isBlank()) {
                    summaryMongoService.deleteCache(owner, interval, "all:" + familyMemberId);
                }
                if (name != null && !name.isBlank() && !name.equals(portfolioId)) {
                    summaryMongoService.deleteCache(owner, interval, name);
                }
            }
            evictedCaches++;
        } catch (Exception e) {
            log.error("[CacheInvalidation] Mongo summary deletion failed", e);
        }

        if (cacheManager != null) {
            try {
                Cache portfolioCache = cacheManager.getCache("portfolioCache");
                if (portfolioCache != null) {
                    portfolioCache.evict(portfolioId);
                    evictedCaches++;
                }
            } catch (Exception e) {
                log.error("[CacheInvalidation] Spring cache eviction failed", e);
            }
        }

        log.info("[CacheInvalidation] Complete eviction finished: {} cache tiers evicted for portfolio={}",
                evictedCaches, portfolioId);
    }
}
