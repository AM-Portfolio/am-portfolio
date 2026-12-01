package com.portfolio.service.cache;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import com.portfolio.redis.service.PortfolioHoldingsRedisService;
import com.portfolio.redis.service.PortfolioSummaryRedisService;
import com.portfolio.redis.service.PortfolioHeatmapRedisService;
import com.portfolio.redis.service.PortfolioIntelligenceRedisService;
import com.portfolio.redis.service.PortfolioIntelligenceHistoryRedisService;
import com.portfolio.service.portfolio.PortfolioHoldingsService;
import com.portfolio.service.accounts.AccountsHubService;
import com.portfolio.analytics.intelligence.AggregatePortfolioLoader;
import com.portfolio.mongo.service.PortfolioSummaryMongoService;
import com.portfolio.model.TimeInterval;

/**
 * Centralized portfolio cache invalidation service.
 * Phase 2.1 - Sprint 1
 * 
 * Single entry point for complete cache eviction after portfolio delete,
 * ensuring all cache tiers are cleared to prevent stale data.
 */
@Slf4j
@Service
public class PortfolioCacheInvalidationService {

    private final PortfolioSummaryRedisService summaryRedisService;
    private final PortfolioHoldingsRedisService holdingsRedisService;
    private final PortfolioHoldingsService holdingsService;
    
    @Nullable
    private final PortfolioHeatmapRedisService heatmapRedisService;
    
    @Nullable
    private final PortfolioIntelligenceRedisService intelligenceRedisService;
    
    @Nullable
    private final PortfolioIntelligenceHistoryRedisService intelligenceHistoryRedisService;
    
    @Nullable
    private final AggregatePortfolioLoader aggregatePortfolioLoader;
    
    @Nullable
    private final AccountsHubService accountsHubService;
    
    @Nullable
    private final PortfolioSummaryMongoService summaryMongoService;
    
    @Nullable
    private final CacheManager cacheManager;

    public PortfolioCacheInvalidationService(
            PortfolioSummaryRedisService summaryRedisService,
            PortfolioHoldingsRedisService holdingsRedisService,
            PortfolioHoldingsService holdingsService,
            @Nullable PortfolioHeatmapRedisService heatmapRedisService,
            @Nullable PortfolioIntelligenceRedisService intelligenceRedisService,
            @Nullable PortfolioIntelligenceHistoryRedisService intelligenceHistoryRedisService,
            @Nullable AggregatePortfolioLoader aggregatePortfolioLoader,
            @Nullable AccountsHubService accountsHubService,
            @Nullable PortfolioSummaryMongoService summaryMongoService,
            @Nullable CacheManager cacheManager) {
        this.summaryRedisService = summaryRedisService;
        this.holdingsRedisService = holdingsRedisService;
        this.holdingsService = holdingsService;
        this.heatmapRedisService = heatmapRedisService;
        this.intelligenceRedisService = intelligenceRedisService;
        this.intelligenceHistoryRedisService = intelligenceHistoryRedisService;
        this.aggregatePortfolioLoader = aggregatePortfolioLoader;
        this.accountsHubService = accountsHubService;
        this.summaryMongoService = summaryMongoService;
        this.cacheManager = cacheManager;
    }

    /**
     * Complete cache invalidation after portfolio deletion.
     * Phase 2.8 - Sprint 1
     * 
     * @param owner userId who owns the portfolio
     * @param portfolioId portfolio UUID
     * @param name portfolio name (may equal UUID or be distinct)
     * @param familyMemberId optional family member ID for persona-scoped caches
     */
    public void invalidateAfterBookDelete(
            String owner, 
            String portfolioId, 
            String name, 
            @Nullable String familyMemberId) {
        
        log.info("[CacheInvalidation] Starting complete eviction for user={}, portfolio={}, family={}", 
                owner, portfolioId, familyMemberId);
        
        int evictedCaches = 0;
        
        // 1. Redis holdings and summary (all intervals, book + household + you + family)
        try {
            for (TimeInterval interval : TimeInterval.values()) {
                summaryRedisService.evictPortfolioSummary(owner, portfolioId, interval);
                holdingsRedisService.evictPortfolioHoldings(owner, portfolioId);
                evictedCaches++;
                
                if (name != null && !name.equals(portfolioId)) {
                    summaryRedisService.evictPortfolioSummary(owner, name, interval);
                    holdingsRedisService.evictPortfolioHoldings(owner, name);
                }
                
                // Household aggregate
                summaryRedisService.evictPortfolioSummary(owner, "all", interval);
                holdingsRedisService.evictPortfolioHoldings(owner, "all");
                
                // "You" persona
                summaryRedisService.evictPortfolioSummary(owner, "all:you", interval);
                holdingsRedisService.evictPortfolioHoldings(owner, "all:you");
                
                // Family member persona (Phase 2.8 gap fix)
                if (familyMemberId != null) {
                    String personaKey = "all:" + familyMemberId;
                    summaryRedisService.evictPortfolioSummary(owner, personaKey, interval);
                    holdingsRedisService.evictPortfolioHoldings(owner, personaKey);
                    log.debug("[CacheInvalidation] Evicted family member persona key: {}", personaKey);
                }
            }
        } catch (Exception e) {
            log.error("[CacheInvalidation] Redis summary/holdings eviction failed", e);
        }
        
        // 2. Holdings paint cache (in-process, 45s) - Phase 2.8 gap fix
        try {
            holdingsService.evictPaintCacheForUser(owner);
            evictedCaches++;
            log.debug("[CacheInvalidation] Evicted paint cache for user={}", owner);
        } catch (Exception e) {
            log.error("[CacheInvalidation] Paint cache eviction failed", e);
        }
        
        // 3. Heatmap Redis - Phase 2.8 gap fix
        if (heatmapRedisService != null) {
            try {
                heatmapRedisService.evictForUser(owner);
                evictedCaches++;
                log.debug("[CacheInvalidation] Evicted heatmap for user={}", owner);
            } catch (Exception e) {
                log.error("[CacheInvalidation] Heatmap eviction failed", e);
            }
        }
        
        // 4. Intelligence Redis (per-book + aggregate)
        if (intelligenceRedisService != null) {
            try {
                intelligenceRedisService.evict(portfolioId);
                intelligenceRedisService.evictAggregateForUser(owner);
                evictedCaches++;
            } catch (Exception e) {
                log.error("[CacheInvalidation] Intelligence eviction failed", e);
            }
        }
        
        // 5. Intelligence HISTORY cache - Phase 2.8 gap fix
        if (intelligenceHistoryRedisService != null) {
            try {
                intelligenceHistoryRedisService.evictForUser(owner);
                intelligenceHistoryRedisService.evict(portfolioId);
                evictedCaches++;
                log.debug("[CacheInvalidation] Evicted intelligence history");
            } catch (Exception e) {
                log.error("[CacheInvalidation] Intelligence history eviction failed", e);
            }
        }
        
        // 6. Aggregate portfolio loader (45s merge cache) - Phase 2.8 gap fix
        if (aggregatePortfolioLoader != null) {
            try {
                aggregatePortfolioLoader.evict(owner);
                evictedCaches++;
                log.debug("[CacheInvalidation] Evicted aggregate loader cache");
            } catch (Exception e) {
                log.error("[CacheInvalidation] Aggregate loader eviction failed", e);
            }
        }
        
        // 7. XIRR cache
        if (accountsHubService != null) {
            try {
                accountsHubService.invalidateXirrCache(owner);
                evictedCaches++;
            } catch (Exception e) {
                log.error("[CacheInvalidation] XIRR cache eviction failed", e);
            }
        }
        
        // 8. Mongo tier-2 summary cache
        if (summaryMongoService != null) {
            try {
                for (TimeInterval interval : TimeInterval.values()) {
                    summaryMongoService.deleteCache(owner, portfolioId);
                    summaryMongoService.deleteCache(owner, "all");
                    if (familyMemberId != null) {
                        summaryMongoService.deleteCache(owner, "all:" + familyMemberId);
                    }
                }
                evictedCaches++;
                log.debug("[CacheInvalidation] Deleted Mongo summary cache");
            } catch (Exception e) {
                log.error("[CacheInvalidation] Mongo summary deletion failed", e);
            }
        }
        
        // 9. Spring @Cacheable portfolioCache - Phase 2.8 gap fix
        if (cacheManager != null) {
            try {
                Cache portfolioCache = cacheManager.getCache("portfolioCache");
                if (portfolioCache != null) {
                    portfolioCache.evict(portfolioId);
                    evictedCaches++;
                    log.debug("[CacheInvalidation] Evicted Spring portfolioCache");
                }
            } catch (Exception e) {
                log.error("[CacheInvalidation] Spring cache eviction failed", e);
            }
        }
        
        log.info("[CacheInvalidation] Complete eviction finished: {} cache tiers evicted for portfolio={}", 
                evictedCaches, portfolioId);
        
        // Metric for monitoring (Phase 6.2)
        // meterRegistry.counter("portfolio.cache.eviction.complete", 
        //     "triggered_by", "delete",
        //     "all_caches", "true").increment();
    }
}
