package com.portfolio.analytics.service.providers.portfolio;

import com.portfolio.analytics.model.AnalyticsType;
import com.portfolio.analytics.service.AnalyticsFactory;
import com.portfolio.model.analytics.AnalyticsComponent;
import com.portfolio.model.analytics.GainerLoser;
import com.portfolio.model.analytics.Heatmap;
import com.portfolio.model.analytics.MarketCapAllocation;
import com.portfolio.model.analytics.SectorAllocation;
import com.portfolio.model.analytics.request.AdvancedAnalyticsRequest;
import com.portfolio.model.analytics.response.AdvancedAnalyticsResponse;
import com.am.common.amcommondata.service.PortfolioService;
import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.asset.equity.EquityModel;
import com.portfolio.analytics.intelligence.AggregatePortfolioKeys;
import com.portfolio.marketdata.service.MarketDataService;
import com.portfolio.marketdata.service.SessionQuoteService;
import com.portfolio.model.market.MarketData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.springframework.beans.factory.annotation.Qualifier;

import java.util.concurrent.ConcurrentHashMap;
import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Facade service for portfolio analytics that delegates to the appropriate
 * providers
 * This service follows the same pattern as IndexAnalyticsFacade but for
 * portfolio-specific analytics
 */
@Service
@Slf4j
public class PortfolioAnalyticsFacade {

    private final AnalyticsFactory analyticsFactory;
    private final Executor taskExecutor;
    private final PortfolioService portfolioService;
    private final MarketDataService marketDataService;
    private final SessionQuoteService sessionQuoteService;
    private final com.portfolio.analytics.service.utils.SecurityDetailsService securityDetailsService;
    private final Map<String, CachedResponse> fastCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<AdvancedAnalyticsResponse>> advancedInFlight = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @Nullable
    private com.portfolio.redis.service.PortfolioAdvancedRedisService advancedRedisService;

    private static class CachedResponse {
        final AdvancedAnalyticsResponse response;
        final long createdAt;

        CachedResponse(AdvancedAnalyticsResponse response) {
            this.response = response;
            this.createdAt = System.currentTimeMillis();
        }

        boolean isExpired() {
            return System.currentTimeMillis() - createdAt > 120_000; // 120s L1 Cache
        }
    }

    public PortfolioAnalyticsFacade(AnalyticsFactory analyticsFactory,
            @Qualifier("taskExecutor") Executor taskExecutor,
            PortfolioService portfolioService,
            MarketDataService marketDataService,
            @Nullable SessionQuoteService sessionQuoteService,
            com.portfolio.analytics.service.utils.SecurityDetailsService securityDetailsService) {
        this.analyticsFactory = analyticsFactory;
        this.taskExecutor = taskExecutor;
        this.portfolioService = portfolioService;
        this.marketDataService = marketDataService;
        this.sessionQuoteService = sessionQuoteService;
        this.securityDetailsService = securityDetailsService;
    }

    /**
     * Generate sector heatmap for a portfolio
     * 
     * @param request The request containing the portfolio ID
     * @return Heatmap containing sector performances
     */
    public Heatmap generateSectorHeatmap(AdvancedAnalyticsRequest request) {
        log.info("Generating sector heatmap for portfolio: {}", request.getCoreIdentifiers().getPortfolioId());
        return analyticsFactory.generatePortfolioAnalytics(AnalyticsType.SECTOR_HEATMAP, request);
    }

    /**
     * Get top gainers and losers for a portfolio
     * 
     * @param request The request
     * @return GainerLoser object containing top performers and underperformers
     */
    public GainerLoser getTopGainersLosers(AdvancedAnalyticsRequest request) {
        log.info("Getting top {} gainers and losers for portfolio: {}",
                request.getFeatureConfiguration().getMoversLimit(), request.getCoreIdentifiers().getPortfolioId());
        return analyticsFactory.generatePortfolioAnalytics(AnalyticsType.TOP_MOVERS, request);
    }

    /**
     * Calculate sector and industry allocation percentages for a portfolio`
     * 
     * @param request The request
     * @return SectorAllocation containing sector and industry weights
     */
    public SectorAllocation calculateSectorAllocations(AdvancedAnalyticsRequest request) {
        log.info("Calculating sector allocations for portfolio: {}", request.getCoreIdentifiers().getPortfolioId());
        return analyticsFactory.generatePortfolioAnalytics(AnalyticsType.SECTOR_ALLOCATION, request);
    }

    /**
     * Calculate market capitalization allocation for a portfolio
     * 
     * @param request The request
     * @return MarketCapAllocation containing breakdown by market cap segments
     */
    public MarketCapAllocation calculateMarketCapAllocations(AdvancedAnalyticsRequest request) {
        log.info("Calculating market cap allocations for portfolio: {}", request.getCoreIdentifiers().getPortfolioId());
        return analyticsFactory.generatePortfolioAnalytics(AnalyticsType.MARKET_CAP_ALLOCATION, request);
    }

    /**
     * Calculate advanced analytics combining multiple data points based on request
     * parameters
     * 
     * @param request The advanced analytics request containing parameters and flags
     * @return AdvancedAnalyticsResponse with requested analytics components
     */
    /**
     * Cache-only lookup (L1 -> Redis) used by callers to skip heavy portfolio merges on hits.
     */
    public java.util.Optional<AdvancedAnalyticsResponse> getCachedAdvancedAnalytics(AdvancedAnalyticsRequest request) {
        if (request == null || request.getCoreIdentifiers() == null || request.getFeatureToggles() == null) {
            return java.util.Optional.empty();
        }
        String tfCode = request.getTimeFrame() != null ? request.getTimeFrame().getValue() : "live";
        String assetScope = request.getAssetScope() == null || request.getAssetScope().isBlank()
                ? "ALL"
                : request.getAssetScope().trim().toUpperCase(java.util.Locale.ROOT);
        String cacheKey = buildAdvancedCacheKey(request, tfCode, assetScope);
        CachedResponse cached = fastCache.get(cacheKey);
        if (cached != null && !cached.isExpired()) {
            return java.util.Optional.of(cached.response);
        }
        if (advancedRedisService != null) {
            var l2Hit = advancedRedisService.get(cacheKey);
            if (l2Hit.isPresent()) {
                AdvancedAnalyticsResponse resp = l2Hit.get();
                fastCache.put(cacheKey, new CachedResponse(resp));
                return java.util.Optional.of(resp);
            }
        }
        return java.util.Optional.empty();
    }

    private static String buildAdvancedCacheKey(AdvancedAnalyticsRequest request, String tfCode, String assetScope) {
        String owner = request.getCacheOwnerUserId() != null ? request.getCacheOwnerUserId() : "";
        String persona = request.getCachePersona() != null ? request.getCachePersona() : "";
        return String.format("%s|%s|%s|%s|%s|%s|H:%b|M:%b|S:%b|C:%b|AS:%s",
                owner,
                persona,
                request.getCoreIdentifiers().getPortfolioId(),
                request.getFromDate(),
                request.getToDate(),
                tfCode,
                request.getFeatureToggles().isIncludeHeatmap(),
                request.getFeatureToggles().isIncludeMovers(),
                request.getFeatureToggles().isIncludeSectorAllocation(),
                request.getFeatureToggles().isIncludeMarketCapAllocation(),
                assetScope);
    }

    public AdvancedAnalyticsResponse calculateAdvancedAnalytics(AdvancedAnalyticsRequest request) {
        log.info("Calculating advanced analytics for portfolio: {} from {} to {}",
                request.getCoreIdentifiers().getPortfolioId(), request.getFromDate(), request.getToDate());

        // Generate a cache key based on the request parameters (include TF enum +
        // assetScope)
        String tfCode = request.getTimeFrame() != null ? request.getTimeFrame().getValue() : "live";
        String assetScope = request.getAssetScope() == null || request.getAssetScope().isBlank()
                ? "ALL"
                : request.getAssetScope().trim().toUpperCase(java.util.Locale.ROOT);
        String cacheKey = buildAdvancedCacheKey(request, tfCode, assetScope);

        CachedResponse cached = fastCache.get(cacheKey);
        if (cached != null && !cached.isExpired()) {
            log.debug("[Optimization] Serving AdvancedAnalytics from L1 cache key={}", cacheKey);
            return cached.response;
        }

        CompletableFuture<AdvancedAnalyticsResponse> created = new CompletableFuture<>();
        CompletableFuture<AdvancedAnalyticsResponse> existing = advancedInFlight.putIfAbsent(cacheKey, created);
        if (existing != null) {
            try {
                return existing.join();
            } catch (Exception ignored) {
                // fall through
            }
        }
        try {
            CachedResponse cachedInside = fastCache.get(cacheKey);
            if (cachedInside != null && !cachedInside.isExpired()) {
                created.complete(cachedInside.response);
                return cachedInside.response;
            }
            if (advancedRedisService != null) {
                var l2Hit = advancedRedisService.get(cacheKey);
                if (l2Hit.isPresent()) {
                    AdvancedAnalyticsResponse resp = l2Hit.get();
                    fastCache.put(cacheKey, new CachedResponse(resp));
                    created.complete(resp);
                    return resp;
                }
            }
            AdvancedAnalyticsResponse built = computeAdvancedAnalyticsUncached(request, cacheKey, tfCode, assetScope);
            created.complete(built);
            return built;
        } catch (RuntimeException ex) {
            created.completeExceptionally(ex);
            throw ex;
        } finally {
            advancedInFlight.remove(cacheKey, created);
        }
    }

    private AdvancedAnalyticsResponse computeAdvancedAnalyticsUncached(
            AdvancedAnalyticsRequest request, String cacheKey, String tfCode, String assetScope) {

        // Start building the response
        AdvancedAnalyticsResponse.AdvancedAnalyticsResponseBuilder responseBuilder = AdvancedAnalyticsResponse.builder()
                .portfolioId(request.getCoreIdentifiers().getPortfolioId())
                .startDate(request.getFromDate())
                .endDate(request.getToDate())
                .timestamp(java.time.Instant.now());

        // Add comparison index if provided
        if (request.getCoreIdentifiers().getComparisonIndexSymbol() != null
                && !request.getCoreIdentifiers().getComparisonIndexSymbol().isEmpty()) {
            responseBuilder.comparisonIndexSymbol(request.getCoreIdentifiers().getComparisonIndexSymbol());
        }

        // --- PREFETCH MARKET DATA ONCE ---
        try {
            PortfolioModelV1 portfolio = request.getPrefetchedPortfolio();
            if (portfolio == null) {
                String pid = request.getCoreIdentifiers().getPortfolioId();
                if (pid != null && !pid.isBlank()
                        && !AggregatePortfolioKeys.RESPONSE_PORTFOLIO_ID.equalsIgnoreCase(pid)) {
                    UUID portfolioUuid = UUID.fromString(pid);
                    portfolio = portfolioService.getPortfolioById(portfolioUuid);
                    if (portfolio != null) {
                        request.setPrefetchedPortfolio(portfolio);
                    }
                }
            }
            if (portfolio != null) {
                // Scope filter before prefetch so MUTUAL_FUND does not pull equity MD/security
                // fan-out.
                portfolio = PortfolioHeatmapProvider.filterPortfolioByAssetScope(portfolio, request.getAssetScope());
                // Request-scoped: rewrite poisoned scheme tickers (RECLTD) to ISIN before MD
                // join.
                PortfolioHeatmapProvider.applyIsinBookKeys(portfolio);
                request.setPrefetchedPortfolio(portfolio);
                if (portfolio.getEquityModels() != null && !portfolio.getEquityModels().isEmpty()) {
                    List<String> symbols = quoteableSymbols(portfolio.getEquityModels());

                    boolean mfScope = "MUTUAL_FUND".equalsIgnoreCase(assetScope) || "MF".equalsIgnoreCase(assetScope);
                    // MF mosaic prices come from MutualFundNavService, not equity LTP/hist.
                    boolean skipEquityMarketPrefetch = mfScope
                            && request.getFeatureToggles().isIncludeHeatmap()
                            && !request.getFeatureToggles().isIncludeMovers()
                            && !request.getFeatureToggles().isIncludeSectorAllocation()
                            && !request.getFeatureToggles().isIncludeMarketCapAllocation();

                    // Movers-only / MF-category: skip security-details (unused).
                    // Heatmap-only MUST prefetch security — otherwise Equity tiles stay Unknown.
                    // Start security in parallel with MD so cold load is max(MD, security), not
                    // sum.
                    boolean moversOnly = request.getFeatureToggles().isIncludeMovers()
                            && !request.getFeatureToggles().isIncludeHeatmap()
                            && !request.getFeatureToggles().isIncludeSectorAllocation()
                            && !request.getFeatureToggles().isIncludeMarketCapAllocation();
                    boolean skipSecurityDetails = moversOnly || mfScope;
                    CompletableFuture<Map<String, com.am.common.amcommondata.model.security.SecurityModel>> securityFuture = null;
                    if (!symbols.isEmpty() && !skipSecurityDetails) {
                        log.info("[Optimization] Prefetching security details once for {} symbols (parallel with MD)",
                                symbols.size());
                        final List<String> securitySymbols = List.copyOf(symbols);
                        securityFuture = CompletableFuture.supplyAsync(
                                () -> securityDetailsService.getSecurityDetails(securitySymbols),
                                taskExecutor);
                    }

                    if (!symbols.isEmpty() && !skipEquityMarketPrefetch) {
                        log.info("[Optimization] Prefetching market data once for {} symbols", symbols.size());
                        boolean needsHist = request.getTimeFrameRequest() != null
                                && (request.getFeatureToggles().isIncludeHeatmap()
                                        || request.getFeatureToggles().isIncludeSectorAllocation()
                                        || request.getFeatureToggles().isIncludeMarketCapAllocation());
                        // Run period hist in parallel with session quotes when not same-day live window.
                        var tfr = request.getTimeFrameRequest();
                        boolean fetchPeriodSeparately = needsHist
                                && !com.portfolio.marketdata.util.HistoricalDataRequestFactory.isSameDayLiveWindow(tfr);
                        CompletableFuture<Map<String, MarketData>> periodFuture = null;
                        if (fetchPeriodSeparately) {
                            var histReq = com.portfolio.marketdata.util.HistoricalDataRequestFactory
                                    .forPeriodEndpoints(symbols, tfr);
                            periodFuture = CompletableFuture.supplyAsync(
                                    () -> marketDataService.getHistoricalData(histReq),
                                    taskExecutor);
                        }
                        Map<String, MarketData> livePrefetch = sessionQuoteService != null
                                ? sessionQuoteService.getQuotes(symbols)
                                : marketDataService.getMarketData(
                                        symbols, com.portfolio.marketdata.service.QuoteFreshness.SESSION_CLOSE);
                        Map<String, MarketData> periodPrefetch = null;

                        if (needsHist) {
                            if (!fetchPeriodSeparately) {
                                log.info("[SmartRoute] Same-day hist window — using live for period prefetch");
                                periodPrefetch = livePrefetch;
                            } else if (periodFuture != null) {
                                periodPrefetch = periodFuture.join();
                            }
                        }

                        Map<String, MarketData> primary = needsHist ? periodPrefetch : livePrefetch;
                        Map<String, MarketData> normalizedPrimary = normalizePrefetch(primary);
                        Map<String, MarketData> normalizedLive = normalizePrefetch(livePrefetch);

                        // Never put live into period primary — that makes period % = day %.
                        // Live stays on prefetchedLiveMarketData for movers / summary / structure
                        // paint.
                        if (needsHist && (normalizedPrimary == null || normalizedPrimary.isEmpty())) {
                            log.warn(
                                    "[Optimization] Hist prefetch empty — not using live as period primary "
                                            + "(providers may fan out; live kept for movers/summary only)");
                            request.setPrefetchAttempted(false);
                        } else if (normalizedPrimary != null && !normalizedPrimary.isEmpty()) {
                            request.setPrefetchAttempted(true);
                            request.setPrefetchedMarketData(normalizedPrimary);
                        } else {
                            request.setPrefetchAttempted(false);
                            log.warn(
                                    "[Optimization] Primary prefetch empty — providers may fan out with corrected requests");
                        }
                        if (normalizedLive != null && !normalizedLive.isEmpty()) {
                            request.setPrefetchedLiveMarketData(normalizedLive);
                        }
                    } else if (skipEquityMarketPrefetch) {
                        log.info("[Optimization] Skipping equity MD prefetch for MF heatmap-only ({} symbols)",
                                symbols.size());
                        request.setPrefetchAttempted(true);
                    }

                    if (securityFuture != null) {
                        try {
                            Map<String, com.am.common.amcommondata.model.security.SecurityModel> prefetchedSecurities = securityFuture
                                    .get(1_500, java.util.concurrent.TimeUnit.MILLISECONDS);
                            if (prefetchedSecurities != null && !prefetchedSecurities.isEmpty()) {
                                request.setPrefetchedSecurityDetails(prefetchedSecurities);
                            }
                        } catch (Exception se) {
                            log.warn("[Optimization] Parallel security prefetch timed out/failed (fail-open): {}",
                                    se.getMessage());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed to prefetch market data in facade. Providers will fallback to fetching individually.", e);
        }
        // ---------------------------------

        // Build analytics component with requested features
        AnalyticsComponent.AnalyticsComponentBuilder analyticsBuilder = AnalyticsComponent.builder();

        CompletableFuture<Heatmap> heatmapFuture = null;
        CompletableFuture<GainerLoser> moversFuture = null;
        CompletableFuture<SectorAllocation> sectorAllocationFuture = null;
        CompletableFuture<MarketCapAllocation> marketCapAllocationFuture = null;

        // Start futures with prefetched data in place
        final AdvancedAnalyticsRequest frozenRequest = request;
        if (request.getFeatureToggles().isIncludeHeatmap()) {
            heatmapFuture = CompletableFuture.supplyAsync(() -> generateSectorHeatmap(frozenRequest), taskExecutor);
        }

        if (request.getFeatureToggles().isIncludeMovers()) {
            moversFuture = CompletableFuture.supplyAsync(() -> getTopGainersLosers(frozenRequest), taskExecutor);
        }

        if (request.getFeatureToggles().isIncludeSectorAllocation()) {
            sectorAllocationFuture = CompletableFuture.supplyAsync(() -> calculateSectorAllocations(frozenRequest),
                    taskExecutor);
        }

        if (request.getFeatureToggles().isIncludeMarketCapAllocation()) {
            marketCapAllocationFuture = CompletableFuture
                    .supplyAsync(() -> calculateMarketCapAllocations(frozenRequest), taskExecutor);
        }

        // Join futures and populate builder
        java.util.List<CompletableFuture<?>> allFutures = java.util.stream.Stream
                .of(heatmapFuture, moversFuture, sectorAllocationFuture, marketCapAllocationFuture)
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toList());

        try {
            if (!allFutures.isEmpty()) {
                CompletableFuture.allOf(allFutures.toArray(new CompletableFuture[0]))
                        .get(3_500, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        } catch (java.util.concurrent.TimeoutException e) {
            log.warn("[AdvancedAnalytics] Partial timeout after 3.5s — returning completed components only");
        } catch (Exception e) {
            log.error("[AdvancedAnalytics] Error joining futures", e);
        }

        if (heatmapFuture != null && heatmapFuture.isDone() && !heatmapFuture.isCompletedExceptionally()) {
            analyticsBuilder.heatmap(heatmapFuture.getNow(null));
        }

        if (moversFuture != null) {
            try {
                if (!moversFuture.isDone()) {
                    moversFuture.get(400, java.util.concurrent.TimeUnit.MILLISECONDS);
                }
                if (moversFuture.isDone() && !moversFuture.isCompletedExceptionally()) {
                    analyticsBuilder.movers(moversFuture.getNow(null));
                }
            } catch (java.util.concurrent.TimeoutException e) {
                log.warn(
                        "[AdvancedAnalytics] Movers still running after extra wait — leaving null for client fallback");
            } catch (Exception e) {
                log.warn("[AdvancedAnalytics] Movers future error: {}", e.getMessage());
            }
        }

        if (sectorAllocationFuture != null && sectorAllocationFuture.isDone()
                && !sectorAllocationFuture.isCompletedExceptionally()) {
            analyticsBuilder.sectorAllocation(sectorAllocationFuture.getNow(null));
        }

        if (marketCapAllocationFuture != null && marketCapAllocationFuture.isDone()
                && !marketCapAllocationFuture.isCompletedExceptionally()) {
            analyticsBuilder.marketCapAllocation(marketCapAllocationFuture.getNow(null));
        }

        // Add the analytics component to the response
        responseBuilder.analytics(analyticsBuilder.build());

        // Compute lightweight summary if prefetched portfolio is available
        if (request.getPrefetchedPortfolio() != null) {
            try {
                PortfolioModelV1 portfolio = request.getPrefetchedPortfolio();
                Map<String, MarketData> mdMap = request.getPrefetchedLiveMarketData() != null
                        && !request.getPrefetchedLiveMarketData().isEmpty()
                                ? request.getPrefetchedLiveMarketData()
                                : request.getPrefetchedMarketData();
                double totalInvested = 0.0;
                double totalCurrent = 0.0;
                double todayGainLoss = 0.0;
                int gainers = 0;
                int losers = 0;
                int todayGainers = 0;
                int todayLosers = 0;
                int activeCount = 0;

                if (portfolio.getEquityModels() != null) {
                    for (EquityModel eq : portfolio.getEquityModels()) {
                        if (eq == null || eq.getQuantity() == null || eq.getQuantity() <= 0)
                            continue;
                        activeCount++;
                        double qty = eq.getQuantity();
                        Double avg = eq.getAvgBuyingPrice();
                        boolean costKnown = avg != null && avg > 0;
                        double cost = costKnown ? avg * qty : 0.0;
                        if (!costKnown
                                && eq.getInvestmentValue() != null
                                && eq.getInvestmentValue() > 0) {
                            cost = eq.getInvestmentValue();
                            costKnown = true;
                        }
                        if (costKnown) {
                            totalInvested += cost;
                        }

                        String sym = com.portfolio.model.util.SymbolResolver.normalize(eq.getSymbol());
                        MarketData md = mdMap != null ? mdMap.get(sym) : null;
                        boolean quarantine = com.portfolio.model.portfolio.HoldingInstrumentClassifier
                                .quarantineEquityLtp(
                                        eq.getAssetClass(), eq.getSymbol(), eq.getIsin(), eq.getName());
                        double ltp = 0.0;
                        Double prevClose = null;
                        if (quarantine) {
                            // Never paint scheme MF with equity cash LTP (poisoned RECLTD join).
                            var mark = com.portfolio.model.portfolio.HoldingMarkPriceResolver.tryQuarantineMark(
                                    eq.getAssetClass(),
                                    eq.getSymbol(),
                                    eq.getIsin(),
                                    eq.getName(),
                                    eq.getImportMarkPrice(),
                                    eq.getCurrentValue(),
                                    eq.getQuantity(),
                                    eq.getCurrentPrice(),
                                    eq.getAvgBuyingPrice(),
                                    eq.getInvestmentValue());
                            if (mark != null && mark.isPresent()) {
                                ltp = mark.price();
                            } else if (eq.getImportMarkPrice() != null && eq.getImportMarkPrice() > 0) {
                                ltp = eq.getImportMarkPrice();
                            } else if (avg != null && avg > 0) {
                                ltp = avg;
                            }
                        } else {
                            if (md != null && md.getLastPrice() != null && md.getLastPrice() > 0) {
                                ltp = md.getLastPrice();
                            } else if (eq.getImportMarkPrice() != null && eq.getImportMarkPrice() > 0) {
                                ltp = eq.getImportMarkPrice();
                            } else if (eq.getCurrentPrice() != null && eq.getCurrentPrice() > 0) {
                                ltp = eq.getCurrentPrice();
                            } else if (avg != null && avg > 0) {
                                ltp = avg;
                            }
                            if (md != null && md.getPreviousClose() != null && md.getPreviousClose() > 0) {
                                prevClose = md.getPreviousClose();
                            }
                        }
                        double val = ltp * qty;
                        totalCurrent += val;

                        if (costKnown) {
                            double overallGL = val - cost;
                            if (overallGL > 0)
                                gainers++;
                            else if (overallGL < 0)
                                losers++;
                        }

                        if (prevClose != null && prevClose > 0 && ltp > 0) {
                            double dayGL = (ltp - prevClose) * qty;
                            todayGainLoss += dayGL;
                            if (dayGL > 0)
                                todayGainers++;
                            else if (dayGL < 0)
                                todayLosers++;
                        }
                    }
                }

                if (totalCurrent == 0.0 && totalInvested > 0) {
                    totalCurrent = totalInvested;
                }
                Double investmentValue = totalInvested > 0
                        ? BigDecimal.valueOf(totalInvested).setScale(2, RoundingMode.HALF_UP).doubleValue()
                        : null;
                Double totalGL = null;
                Double totalGLPct = null;
                if (totalInvested > 0) {
                    double gain = totalCurrent - totalInvested;
                    totalGL = BigDecimal.valueOf(gain).setScale(2, RoundingMode.HALF_UP).doubleValue();
                    totalGLPct = BigDecimal.valueOf((gain / totalInvested) * 100.0)
                            .setScale(2, RoundingMode.HALF_UP).doubleValue();
                }
                double prevVal = totalCurrent - todayGainLoss;
                double todayGLPct = prevVal > 0 ? (todayGainLoss / prevVal) * 100.0 : 0.0;

                com.portfolio.model.portfolio.v1.PortfolioSummaryV1 summary = com.portfolio.model.portfolio.v1.PortfolioSummaryV1
                        .builder()
                        .investmentValue(investmentValue)
                        .currentValue(BigDecimal.valueOf(totalCurrent).setScale(2, RoundingMode.HALF_UP).doubleValue())
                        .totalGainLoss(totalGL)
                        .totalGainLossPercentage(totalGLPct)
                        .todayGainLoss(
                                BigDecimal.valueOf(todayGainLoss).setScale(2, RoundingMode.HALF_UP).doubleValue())
                        .todayGainLossPercentage(
                                BigDecimal.valueOf(todayGLPct).setScale(2, RoundingMode.HALF_UP).doubleValue())
                        .totalAssets(activeCount)
                        .gainersCount(gainers)
                        .losersCount(losers)
                        .todayGainersCount(todayGainers)
                        .todayLosersCount(todayLosers)
                        .lastUpdated(java.time.LocalDateTime.now())
                        .build();

                responseBuilder.summary(summary);
            } catch (Exception e) {
                log.warn("Failed to compute in-memory summary in facade", e);
            }
        }

        AdvancedAnalyticsResponse finalResponse = responseBuilder.build();
        // Never L1-cache empty heatmap/movers — CB/timeouts/collapsed day% must not
        // poison 60s.
        boolean emptyHeatmap = finalResponse.getAnalytics() == null
                || finalResponse.getAnalytics().getHeatmap() == null
                || finalResponse.getAnalytics().getHeatmap().getSectors() == null
                || finalResponse.getAnalytics().getHeatmap().getSectors().isEmpty();
        boolean moversRequested = request.getFeatureToggles() != null
                && request.getFeatureToggles().isIncludeMovers();
        boolean emptyMovers = true;
        if (finalResponse.getAnalytics() != null && finalResponse.getAnalytics().getMovers() != null) {
            var movers = finalResponse.getAnalytics().getMovers();
            boolean hasGainers = movers.getTopGainers() != null && !movers.getTopGainers().isEmpty();
            boolean hasLosers = movers.getTopLosers() != null && !movers.getTopLosers().isEmpty();
            emptyMovers = !hasGainers && !hasLosers;
        }
        boolean skipL1 = (request.getFeatureToggles() != null
                && request.getFeatureToggles().isIncludeHeatmap()
                && emptyHeatmap)
                || (moversRequested && emptyMovers);
        if (!skipL1) {
            fastCache.put(cacheKey, new CachedResponse(finalResponse));
            if (advancedRedisService != null) {
                advancedRedisService.putAsync(cacheKey, finalResponse);
            }
        } else {
            log.warn("[Optimization] Skipping L1 cache (emptyHeatmap={} emptyMovers={} key={})",
                    emptyHeatmap, emptyMovers, cacheKey);
        }

        return finalResponse;
    }

    /** Exclude scheme MF ISINs whose prices come from MutualFundNavService, not equity quotes. */
    static List<String> quoteableSymbols(List<EquityModel> equities) {
        if (equities == null || equities.isEmpty()) {
            return Collections.emptyList();
        }
        return equities.stream()
                .filter(eq -> eq != null && eq.getSymbol() != null && !eq.getSymbol().isEmpty())
                .filter(eq -> !com.portfolio.model.portfolio.HoldingInstrumentClassifier.quarantineEquityLtp(
                        eq.getAssetClass(), eq.getSymbol(), eq.getIsin(), eq.getName()))
                .map(EquityModel::getSymbol)
                .distinct()
                .collect(Collectors.toList());
    }

    private static Map<String, MarketData> normalizePrefetch(Map<String, MarketData> prefetched) {
        if (prefetched == null || prefetched.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, MarketData> normalized = new java.util.HashMap<>();
        for (Map.Entry<String, MarketData> entry : prefetched.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            String cleaned = com.portfolio.model.util.SymbolResolver.normalize(
                    entry.getKey().contains(":")
                            ? entry.getKey().substring(entry.getKey().indexOf(':') + 1)
                            : entry.getKey());
            normalized.put(cleaned, entry.getValue());
        }
        return normalized;
    }
}
