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

    @Nullable
    private final PortfolioSummaryRedisService summaryRedisService;
    @Nullable
    private final PortfolioHoldingsRedisService holdingsRedisService;
    private final PortfolioHoldingsService holdingsService;
    @Nullable
    private final PortfolioIntelligenceRedisService intelligenceRedisService;
    @Nullable
    private final PortfolioHeatmapRedisService heatmapRedisService;
    private final PortfolioSummaryMongoService summaryMongoService;

    @Nullable
    private final PortfolioIntelligenceHistoryRedisService intelligenceHistoryRedisService;

    @Nullable
    private final CacheManager cacheManager;

    public PortfolioCacheInvalidationService(
            @Autowired(required = false) PortfolioSummaryRedisService summaryRedisService,
            @Autowired(required = false) PortfolioHoldingsRedisService holdingsRedisService,
            PortfolioHoldingsService holdingsService,
            @Autowired(required = false) PortfolioIntelligenceRedisService intelligenceRedisService,
            @Autowired(required = false) PortfolioHeatmapRedisService heatmapRedisService,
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
            if (summaryRedisService != null)
                summaryRedisService.evictPortfolioSummary(owner, portfolioId);
            if (holdingsRedisService != null)
                holdingsRedisService.evictPortfolioHoldings(owner, portfolioId);
            evictedCaches++;

            if (name != null && !name.isBlank() && !name.equals(portfolioId)) {
                if (summaryRedisService != null)
                    summaryRedisService.evictPortfolioSummary(owner, name);
                if (holdingsRedisService != null)
                    holdingsRedisService.evictPortfolioHoldings(owner, name);
            }

            if (familyMemberId != null && !familyMemberId.isBlank()) {
                String personaKey = "all:" + familyMemberId;
                if (summaryRedisService != null)
                    summaryRedisService.evictPortfolioSummary(owner, personaKey);
                if (holdingsRedisService != null)
                    holdingsRedisService.evictPortfolioHoldings(owner, personaKey);
                log.debug("[CacheInvalidation] Evicted family member persona key: {}", personaKey);
            }
        } catch (Throwable e) {
            log.warn("[CacheInvalidation] Redis summary/holdings eviction failed: {}", e.getMessage());
        }

        try {
            holdingsService.evictPaintCacheForUser(owner);
            evictedCaches++;
        } catch (Exception e) {
            log.error("[CacheInvalidation] Paint cache eviction failed", e);
        }

        if (heatmapRedisService != null) {
            try {
                heatmapRedisService.evictForUser(owner);
                evictedCaches++;
            } catch (Throwable e) {
                log.warn("[CacheInvalidation] Heatmap eviction failed: {}", e.getMessage());
            }
        }

        if (intelligenceRedisService != null) {
            try {
                intelligenceRedisService.evict(portfolioId);
                intelligenceRedisService.evictAggregateForUser(owner);
                evictedCaches++;
            } catch (Throwable e) {
                log.warn("[CacheInvalidation] Intelligence eviction failed: {}", e.getMessage());
            }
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
