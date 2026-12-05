package com.portfolio.service.portfolio;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.HashMap;

import org.springframework.stereotype.Service;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.enums.BrokerType;
import com.am.common.amcommondata.service.PortfolioService;
import com.portfolio.model.mapper.PortfolioMapperv1;
import com.portfolio.model.TimeInterval;
import com.portfolio.model.market.MarketData;
import com.portfolio.model.market.TimeFrame;
import com.portfolio.model.portfolio.EquityHoldings;
import com.portfolio.model.portfolio.PortfolioHoldings;
import com.portfolio.model.portfolio.v1.BrokerPortfolioSummary;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.marketdata.config.MarketDataApiConfig;
import com.portfolio.marketdata.model.FilterType;
import com.portfolio.marketdata.model.InstrumentType;
import com.portfolio.marketdata.service.MarketDataService;
import com.portfolio.model.util.InstrumentKeys;
import com.portfolio.redis.service.PortfolioSummaryRedisService;
import com.portfolio.redis.session.CashSessionClock;
import com.portfolio.service.accounts.AccountsHubService;
import com.portfolio.service.calculator.PortfolioCalculator;
import com.portfolio.service.NewUserPortfolioFallbackService;
import com.am.common.amcommondata.model.enums.PortfolioKind;
import com.am.observability.flow.FlowLogger;
import com.am.common.amcommondata.service.PortfolioSnapshotService;
import com.am.common.amcommondata.model.PortfolioSnapshotModel;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;

import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class PortfolioOverviewService {

    private final PortfolioService portfolioService;
    private final PortfolioHoldingsService portfolioHoldingsService;
    private final PortfolioMapperv1 portfolioMapper;
    @org.springframework.lang.Nullable
    private final NewUserPortfolioFallbackService newUserPortfolioFallbackService;

    @org.springframework.lang.Nullable
    private final PortfolioSummaryRedisService portfolioSummaryRedisService;

    private final PortfolioSnapshotService portfolioSnapshotService;
    private final PortfolioSummaryMongoService portfolioSummaryMongoService;

    private final PortfolioCalculator portfolioCalculator;
    private final FlowLogger flowLogger;

    @org.springframework.lang.Nullable
    private final MarketDataService marketDataService;

    @org.springframework.lang.Nullable
    private final CashSessionClock cashSessionClock;

    @org.springframework.lang.Nullable
    private final MarketDataApiConfig marketDataApiConfig;

    @org.springframework.lang.Nullable
    private final AccountsHubService accountsHubService;

    @org.springframework.lang.Nullable
    private final PortfolioSummaryWarmService summaryWarmService;

    /**
     * While cash is open, LIVE summaries stick this long then reprice (seconds).
     */
    @Value("${spring.data.redis.portfolio-summary.cash-hours-ttl:90}")
    private int summaryCashHoursTtlSeconds = 90;

    private static final long SUMMARY_PAINT_TTL_MS = 35_000L;
    private static final long BROKER_BOOKS_L1_TTL_MS = 30_000L;
    private final java.util.concurrent.ConcurrentHashMap<String, SummaryPaintCache> summaryPaintCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<PortfolioSummaryV1>> summaryInFlight = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, CachedBrokerBooks> brokerBooksL1 = new java.util.concurrent.ConcurrentHashMap<>();

    private record SummaryPaintCache(PortfolioSummaryV1 value, long expiresAtMs) {
    }

    private record CachedBrokerBooks(List<PortfolioModelV1> books, long expiresAtMs) {
    }

    private static String summaryFlightKey(String userId, TimeInterval interval, String portfolioId) {
        String intervalCode = interval != null ? interval.getCode() : "all";
        String book = portfolioId != null && !portfolioId.isBlank() ? portfolioId : "all";
        return userId + "|" + intervalCode + "|" + book;
    }

    private PortfolioSummaryV1 freshSummaryPaint(String userId, TimeInterval interval, String portfolioId) {
        if (userId == null)
            return null;
        String key = summaryFlightKey(userId, interval, portfolioId);
        SummaryPaintCache entry = summaryPaintCache.get(key);
        if (entry != null && System.currentTimeMillis() < entry.expiresAtMs()) {
            return entry.value();
        }
        if (entry != null) {
            summaryPaintCache.remove(key, entry);
        }
        return null;
    }

    private void rememberSummaryPaint(String userId, TimeInterval interval, String portfolioId,
            PortfolioSummaryV1 value) {
        if (userId == null || value == null)
            return;
        summaryPaintCache.put(
                summaryFlightKey(userId, interval, portfolioId),
                new SummaryPaintCache(value, System.currentTimeMillis() + SUMMARY_PAINT_TTL_MS));
    }

    private PortfolioSummaryV1 coalesceSummary(
            String userId,
            TimeInterval interval,
            String portfolioId,
            java.util.function.Supplier<PortfolioSummaryV1> loader) {
        String key = summaryFlightKey(userId, interval, portfolioId);
        java.util.concurrent.CompletableFuture<PortfolioSummaryV1> created = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<PortfolioSummaryV1> existing = summaryInFlight.putIfAbsent(key, created);
        if (existing != null) {
            try {
                return existing.join();
            } catch (Exception e) {
                log.warn("Coalesced summary join failed key={}: {}", key, e.getMessage());
                return loader.get();
            }
        }
        try {
            PortfolioSummaryV1 result = loader.get();
            created.complete(result);
            return result;
        } catch (RuntimeException e) {
            created.completeExceptionally(e);
            throw e;
        } catch (Exception e) {
            created.completeExceptionally(e);
            throw new RuntimeException(e);
        } finally {
            summaryInFlight.remove(key, created);
        }
    }

    public PortfolioOverviewService(
            PortfolioService portfolioService,
            PortfolioHoldingsService portfolioHoldingsService,
            PortfolioMapperv1 portfolioMapper,
            @org.springframework.lang.Nullable PortfolioSummaryRedisService portfolioSummaryRedisService,
            PortfolioSnapshotService portfolioSnapshotService,
            PortfolioSummaryMongoService portfolioSummaryMongoService,
            PortfolioCalculator portfolioCalculator,
            FlowLogger flowLogger,
            @org.springframework.lang.Nullable MarketDataService marketDataService,
            @org.springframework.lang.Nullable CashSessionClock cashSessionClock,
            @org.springframework.lang.Nullable MarketDataApiConfig marketDataApiConfig,
            @org.springframework.lang.Nullable NewUserPortfolioFallbackService newUserPortfolioFallbackService,
            @org.springframework.lang.Nullable AccountsHubService accountsHubService,
            @org.springframework.lang.Nullable PortfolioSummaryWarmService summaryWarmService) {
        this.portfolioService = portfolioService;
        this.portfolioHoldingsService = portfolioHoldingsService;
        this.portfolioMapper = portfolioMapper;
        this.portfolioSummaryRedisService = portfolioSummaryRedisService;
        this.portfolioSnapshotService = portfolioSnapshotService;
        this.portfolioSummaryMongoService = portfolioSummaryMongoService;
        this.portfolioCalculator = portfolioCalculator;
        this.flowLogger = flowLogger;
        this.marketDataService = marketDataService;
        this.cashSessionClock = cashSessionClock;
        this.marketDataApiConfig = marketDataApiConfig;
        this.newUserPortfolioFallbackService = newUserPortfolioFallbackService;
        this.accountsHubService = accountsHubService;
        this.summaryWarmService = summaryWarmService;
    }

    /**
     * Soft-hide Demo when real broker books exist. Otherwise keep DEMO so
     * All/Summary
     * match the list for demo-only users (same scope as AggregatePortfolioFactory).
     */
    private List<PortfolioModelV1> brokerBooksForUser(String userId) {
        if (userId != null) {
            CachedBrokerBooks cached = brokerBooksL1.get(userId);
            if (cached != null && cached.expiresAtMs() > System.currentTimeMillis()) {
                return cached.books();
            }
        }
        var portfolios = portfolioService.getPortfoliosByUserId(userId);
        if (portfolios == null || portfolios.isEmpty()) {
            return List.of();
        }
        // Same CDSL/demo/DELETED scope as AggregatePortfolioFactory.filterBrokers
        // (X-Ray).
        boolean hasRealBroker = false;
        boolean hasNonCdslBroker = false;
        for (PortfolioModelV1 p : portfolios) {
            if (p == null || p.getPortfolioKind() == PortfolioKind.DELETED) {
                continue;
            }
            if (PortfolioKind.isRealBrokerBook(p.getPortfolioKind(), p.getBrokerType())) {
                hasRealBroker = true;
            }
            if (PortfolioKind.isBroker(p.getPortfolioKind())
                    && p.getBrokerType() != null
                    && !p.getBrokerType().isCdsl()) {
                hasNonCdslBroker = true;
            }
        }
        List<PortfolioModelV1> out = new java.util.ArrayList<>();
        for (PortfolioModelV1 p : portfolios) {
            if (p == null || p.getPortfolioKind() == PortfolioKind.DELETED) {
                continue;
            }
            if (PortfolioKind.isDemo(p.getPortfolioKind())) {
                if (!hasRealBroker) {
                    out.add(p);
                }
                continue;
            }
            if (!PortfolioKind.isBroker(p.getPortfolioKind())) {
                continue;
            }
            if (hasNonCdslBroker && p.getBrokerType() != null && p.getBrokerType().isCdsl()) {
                continue;
            }
            out.add(p);
        }
        if (userId != null) {
            brokerBooksL1.put(userId, new CachedBrokerBooks(List.copyOf(out),
                    System.currentTimeMillis() + BROKER_BOOKS_L1_TTL_MS));
        }
        return out;
    }

    public PortfolioSummaryV1 overviewPortfolio(String userId, TimeInterval interval) {
        return overviewPortfolio(userId, interval, null);
    }

    public PortfolioSummaryV1 overviewPortfolio(String userId, TimeInterval interval, String persona) {
        String cacheId = com.am.common.amcommondata.model.family.HoldingsPersona.cacheId(persona);
        try (var span = flowLogger.start("overviewPortfolio", "user", userId, "interval",
                interval != null ? interval.getCode() : "null", "persona", persona)) {
            // Check L1 paint cache FIRST before Mongo/Redis lifecycle checks.
            PortfolioSummaryV1 painted = freshSummaryPaint(userId, interval, cacheId);
            if (painted != null) {
                return painted;
            }
            markSummaryActive(userId);
            // Soft-hide Demo on cache miss / cold validation only.
            if (newUserPortfolioFallbackService != null) {
                try {
                    newUserPortfolioFallbackService.ensurePersonalDemoLifecycle(userId);
                } catch (Exception e) {
                    log.warn("Demo lifecycle on overview cache path failed for {}: {}", userId, e.getMessage());
                }
            }
            return coalesceSummary(userId, interval, cacheId, () -> {
                PortfolioSummaryV1 paintedInside = freshSummaryPaint(userId, interval, cacheId);
                if (paintedInside != null) {
                    return paintedInside;
                }
                Optional<PortfolioSummaryV1> cachedSummary = getCachedSummary(userId, interval, cacheId);
                if (cachedSummary.isPresent()) {
                    PortfolioSummaryV1 resolved = resolveCachedOrLive(
                            cachedSummary.get(), userId, cacheId, interval);
                    if (resolved != null) {
                        afterSummaryServed(userId, cacheId, interval, resolved);
                        rememberSummaryPaint(userId, interval, cacheId, resolved);
                        return resolved;
                    }
                }

                log.info("Cache miss for portfolio summary - User: {}, fetching from source", userId);
                var portfolios = brokerBooksForUser(userId).stream()
                        .filter(p -> com.am.common.amcommondata.model.family.HoldingsPersona
                                .matches(p.getFamilyMemberId(), persona))
                        .collect(Collectors.toList());
                log.info("Retrieved {} BROKER portfolios for user: {}", portfolios.size(), userId);

                if (portfolios.isEmpty()) {
                    log.info("No portfolios found for user: {} - Returning empty live summary", userId);
                    com.portfolio.model.portfolio.v1.PortfolioSummaryV1 emptySummary = new com.portfolio.model.portfolio.v1.PortfolioSummaryV1();
                    emptySummary.setCurrentValue(0.0);
                    emptySummary.setInvestmentValue(null);
                    emptySummary.setTotalGainLoss(null);
                    emptySummary.setTotalGainLossPercentage(null);
                    emptySummary.setTodayGainLoss(null);
                    emptySummary.setTodayGainLossPercentage(null);
                    emptySummary.setTotalAssets(0);
                    emptySummary.setGainersCount(0);
                    emptySummary.setLosersCount(0);
                    emptySummary.setTodayGainersCount(0);
                    emptySummary.setTodayLosersCount(0);
                    emptySummary.setBrokerPortfolios(new java.util.HashMap<>());
                    emptySummary.setMarketCapHoldings(new java.util.HashMap<>());
                    emptySummary.setSectorialHoldings(new java.util.HashMap<>());
                    return emptySummary;
                }

                PortfolioSummaryV1 built = buildPortfolioSummary(portfolios, userId, cacheId, interval);
                afterSummaryServed(userId, cacheId, interval, built);
                rememberSummaryPaint(userId, interval, cacheId, built);
                return built;
            });
        } catch (Exception e) {
            log.error("Error in overviewPortfolio", e);
            throw e;
        }
    }

    /**
     * Hub residual must not replace live calculator NAV (Summary == X-Ray SoT).
     * Kept as a no-op so call sites / tests can migrate off the old headline
     * override.
     */
    private PortfolioSummaryV1 applyHubResidualHeadline(
            PortfolioSummaryV1 summary, String userId, String persona) {
        return summary;
    }

    private void applyCostBasisGateOnReprice(
            PortfolioSummaryV1 summary,
            String userId,
            String portfolioId,
            List<EquityHoldings> equityHoldings) {
        boolean complete;
        if (portfolioId != null && !portfolioId.isBlank() && !portfolioId.startsWith("all:")) {
            complete = PortfolioCalculator.bookCostBasisKnown(equityHoldings);
        } else {
            String persona = portfolioId != null && portfolioId.startsWith("all:")
                    ? com.am.common.amcommondata.model.family.HoldingsPersona.personaFromCacheId(portfolioId)
                    : null;
            List<PortfolioModelV1> books = brokerBooksForUser(userId).stream()
                    .filter(p -> com.am.common.amcommondata.model.family.HoldingsPersona.matches(
                            p.getFamilyMemberId(), persona))
                    .collect(Collectors.toList());
            complete = PortfolioCalculator.aggregateCostBasisComplete(books, equityHoldings);
        }
        PortfolioCalculator.applyCostBasisCompleteness(summary, complete);
    }

    /**
     * Provides an overview of a specific portfolio for the given user, portfolio ID
     * and time interval.
     * 
     * @param userId      the ID of the user
     * @param portfolioId the ID of the specific portfolio to filter by
     * @param interval    the time interval
     * @return the portfolio summary for the specific portfolio
     */
    public PortfolioSummaryV1 overviewPortfolio(String userId, String portfolioId, TimeInterval interval) {
        try (var span = flowLogger.start("overviewPortfolioSpecific", "user", userId, "portfolio", portfolioId,
                "interval", interval != null ? interval.getCode() : "null")) {
            if (portfolioId == null || portfolioId.trim().isEmpty()) {
                log.warn("Blank portfolioId provided for specific portfolio overview - User: {}", userId);
                throw new IllegalArgumentException("portfolioId cannot be blank");
            }
            PortfolioSummaryV1 painted = freshSummaryPaint(userId, interval, portfolioId);
            if (painted != null) {
                return painted;
            }
            markSummaryActive(userId);
            return coalesceSummary(userId, interval, portfolioId, () -> {
                PortfolioSummaryV1 paintedInside = freshSummaryPaint(userId, interval, portfolioId);
                if (paintedInside != null) {
                    return paintedInside;
                }
                Optional<PortfolioSummaryV1> cachedSummary = getCachedSummary(userId, interval, portfolioId);
                if (cachedSummary.isPresent()) {
                    PortfolioSummaryV1 resolved = resolveCachedOrLive(
                            cachedSummary.get(), userId, portfolioId, interval);
                    if (resolved != null) {
                        afterSummaryServed(userId, portfolioId, interval, resolved);
                        rememberSummaryPaint(userId, interval, portfolioId, resolved);
                        return resolved;
                    }
                }

                log.info("Cache miss for specific portfolio summary - User: {}, Portfolio: {}, fetching from source",
                        userId, portfolioId);
                java.util.UUID id;
                try {
                    id = java.util.UUID.fromString(portfolioId);
                } catch (IllegalArgumentException ex) {
                    log.warn("Invalid portfolioId for overview: {}", portfolioId);
                    return null;
                }
                PortfolioModelV1 portfolio = portfolioService.getPortfolioById(id);
                if (portfolio == null || portfolio.getOwner() == null || !portfolio.getOwner().equals(userId)) {
                    log.warn("No portfolio found with ID: {} for user: {}", portfolioId, userId);
                    return null;
                }
                var filteredPortfolios = java.util.List.of(portfolio);

                log.info("Found portfolio {} for user: {}", portfolioId, userId);

                PortfolioSummaryV1 finalSummary = buildPortfolioSummary(filteredPortfolios, userId, portfolioId,
                        interval);
                afterSummaryServed(userId, portfolioId, interval, finalSummary);
                rememberSummaryPaint(userId, interval, portfolioId, finalSummary);
                return finalSummary;
            });
        } catch (Exception e) {
            log.error("Error in specific overviewPortfolio", e);
            throw e;
        }
    }

    /**
     * Refreshes the portfolio summary for a user, bypassing the cache to get live
     * data.
     */
    public PortfolioSummaryV1 refreshPortfolio(String userId, TimeInterval interval) {
        log.info("Starting refreshPortfolio (Live Update) - User: {}, Interval: {}",
                userId, interval != null ? interval.getCode() : "null");

        var portfolios = brokerBooksForUser(userId);
        if (portfolios.isEmpty()) {
            return null;
        }

        return buildPortfolioSummary(portfolios, userId, null, interval);
    }

    /**
     * Builds portfolio summary from filtered portfolios with broker grouping
     * 
     * @param portfolios  the list of portfolios to process
     * @param userId      the user ID for logging
     * @param portfolioId the portfolio ID for logging (null if processing all
     *                    portfolios)
     * @return the complete portfolio summary
     */
    private PortfolioSummaryV1 buildPortfolioSummary(List<PortfolioModelV1> portfolios, String userId,
            String portfolioId, TimeInterval interval) {
        String context = portfolioId != null ? "portfolio: " + portfolioId : "all portfolios";

        // Group by broker and create summary
        Map<String, BrokerPortfolioSummary> brokerSummaryMap = new HashMap<>();
        log.debug("Grouping portfolios by broker for user: {} and {}", userId, context);

        for (var portfolio : portfolios) {
            if (!com.am.common.amcommondata.model.enums.PortfolioKind.isBroker(portfolio.getPortfolioKind())) {
                continue;
            }
            log.debug("Processing portfolio: ID={}, Broker={}, Value={}",
                    portfolio.getId(), portfolio.getBrokerType(), portfolio.getTotalValue());

            var portfolioSummary = portfolioMapper.toPortfolioModelV1(portfolio);
            String brokerKey = portfolio.getBrokerType() != null ? portfolio.getBrokerType().name() : "UNKNOWN";
            brokerSummaryMap.merge(brokerKey, portfolioSummary,
                    (existing, incoming) -> {
                        double inc = incoming.getInvestmentValue() != null ? incoming.getInvestmentValue() : 0.0;
                        double ex = existing.getInvestmentValue() != null ? existing.getInvestmentValue() : 0.0;
                        existing.setInvestmentValue(ex + inc);
                        return existing;
                    });
        }

        log.debug("Created broker summary map with {} entries for {}", brokerSummaryMap.size(), context);

        // Create final summary
        log.debug("Creating final portfolio summary for user: {} and {}", userId, context);
        PortfolioSummaryV1 finalSummary = getPortfolioSummary(portfolios, userId, portfolioId, interval);
        finalSummary.setBrokerPortfolios(brokerSummaryMap);

        log.info("Total portfolio value for user {} and {}: {}",
                userId, context, finalSummary.getInvestmentValue());

        clearCollapsedAsOfTodayGain(finalSummary);
        // Optional 1D today backfill from distinct snapshot baseline (does not touch
        // Total Return).
        applyTimeframeGainLoss(finalSummary, userId, portfolioId, interval);
        // When previousClose is collapsed after hours, freeze Today's P&L from
        // session/hist LTP.
        applySessionDayGainLossIfMissing(finalSummary, userId, portfolioId, interval);
        // Total Return is always overall (mark − invested), never session/period.
        ensureOverallTotalGainLoss(finalSummary);

        // Store in cache
        log.debug("Caching portfolio summary for user: {}", userId);
        if (portfolioSummaryRedisService != null) {
            portfolioSummaryRedisService.cachePortfolioSummary(finalSummary, userId, interval, portfolioId);
        }
        if (portfolioSummaryMongoService != null) {
            portfolioSummaryMongoService.cachePortfolioSummary(finalSummary, userId, interval, portfolioId);
        }

        log.info("Completed overviewPortfolio for user: {}", userId);
        return finalSummary;
    }

    private PortfolioSummaryV1 getPortfolioSummary(List<PortfolioModelV1> portfolios, String userId,
            String portfolioId, TimeInterval interval) {
        log.debug("Calculating total portfolio value from {} portfolios", portfolios.size());

        List<com.portfolio.model.portfolio.EquityHoldings> equityHoldings = null;
        com.portfolio.model.portfolio.PortfolioHoldings pricedHoldings = null;
        final boolean forceRefresh = shouldForceLiveMarks();
        if (userId != null) {
            try {
                if (portfolioId != null && portfolioId.startsWith("all:")) {
                    pricedHoldings = portfolioHoldingsService.getPortfolioHoldings(
                            userId, interval, true,
                            com.am.common.amcommondata.model.family.HoldingsPersona.personaFromCacheId(portfolioId));
                } else if (portfolioId == null || portfolioId.isBlank()) {
                    pricedHoldings = portfolioHoldingsService.getPortfolioHoldings(userId, interval, true);
                } else {
                    pricedHoldings = portfolioHoldingsService.getPortfolioHoldings(userId, portfolioId, interval,
                            true);
                }
                if (pricedHoldings != null && pricedHoldings.getEquityHoldings() != null) {
                    equityHoldings = pricedHoldings.getEquityHoldings();
                }
            } catch (Exception e) {
                log.warn("Failed to get cached portfolio holdings in getPortfolioSummary: {}", e.getMessage());
            }
        }
        if (equityHoldings == null) {
            equityHoldings = portfolioHoldingsService.getHoldings(portfolios);
        }

        var investmentValue = equityHoldings.stream()
                .mapToDouble(h -> h.getInvestmentCost() != null && h.getInvestmentCost() > 0
                        ? h.getInvestmentCost()
                        : 0.0)
                .sum();

        // Use calculator to generate the summary
        PortfolioSummaryV1 summary = portfolioCalculator.calculateSummary(equityHoldings, investmentValue);
        // Unknown cost → leave investment null (do not publish 0.0 as invested).
        summary.setInvestmentValue(investmentValue > 0 ? investmentValue : null);
        applyCostBasisGate(summary, portfolios, equityHoldings);
        if (pricedHoldings != null) {
            summary.setAsOf(pricedHoldings.getAsOf());
            summary.setPriceFreshness(pricedHoldings.getPriceFreshness());
            summary.setPriceSource(pricedHoldings.getPriceSource());
            summary.setSessionDate(pricedHoldings.getSessionDate());
        } else if (!forceRefresh) {
            summary.setPriceFreshness("AS_OF");
            summary.setPriceSource("CACHED");
            if (cashSessionClock != null) {
                try {
                    summary.setSessionDate(cashSessionClock.sessionDate());
                } catch (Exception e) {
                    log.debug("[Overview] session date unavailable for cached summary: {}", e.getMessage());
                }
            }
        }
        return summary;
    }

    /**
     * All Portfolios: invested/return only when every non-empty broker book has
     * cost.
     * Single book: only when that book has cost. Partial sums must not reach the
     * UI.
     */
    private void applyCostBasisGate(
            PortfolioSummaryV1 summary,
            List<PortfolioModelV1> portfolios,
            List<EquityHoldings> equityHoldings) {
        boolean complete;
        if (portfolios != null && portfolios.size() > 1) {
            complete = PortfolioCalculator.aggregateCostBasisComplete(portfolios, equityHoldings);
        } else {
            complete = PortfolioCalculator.bookCostBasisKnown(equityHoldings);
        }
        PortfolioCalculator.applyCostBasisCompleteness(summary, complete);
    }

    /**
     * Overlay Redis/Mongo summary with live holdings marks. Empty on failure so
     * callers cold-build
     * instead of returning stale KPIs (Portfolio 1.31Cr then Dashboard 1.38Cr
     * bounce).
     */
    private Optional<PortfolioSummaryV1> repriceCachedSummary(
            PortfolioSummaryV1 cached, String userId, String portfolioId, TimeInterval interval) {
        try {
            final boolean forceRefresh = shouldForceLiveMarks();
            // Preserve persona ("household" / family member) when re-fetching aggregate
            // holdings.
            final boolean aggregate = portfolioId == null
                    || portfolioId.isBlank()
                    || portfolioId.startsWith("all:");
            String persona = (portfolioId != null && portfolioId.startsWith("all:"))
                    ? com.am.common.amcommondata.model.family.HoldingsPersona.personaFromCacheId(portfolioId)
                    : null;
            com.portfolio.model.portfolio.PortfolioHoldings ph = aggregate
                    ? (persona != null
                            ? portfolioHoldingsService.getPortfolioHoldings(userId, interval, true, persona)
                            : portfolioHoldingsService.getPortfolioHoldings(userId, interval, true))
                    : portfolioHoldingsService.getPortfolioHoldings(userId, portfolioId, interval, true);
            if (ph == null || ph.getEquityHoldings() == null || ph.getEquityHoldings().isEmpty()) {
                log.info("Summary reprice miss: no enriched holdings user={} portfolio={}",
                        userId, portfolioId);
                return Optional.empty();
            }
            // Never keep a stale cached invested figure (old Zerodha / Demo) over live
            // holdings.
            // When cost is unknown, keep investmentValue null (not 0.0) so UI hides
            // Invested/Return.
            double investmentValue = PortfolioCalculator.sumInvestmentBasis(ph.getEquityHoldings());
            PortfolioSummaryV1 live = portfolioCalculator.calculateSummary(ph.getEquityHoldings(), investmentValue);
            if (live.getCurrentValue() == null || live.getCurrentValue() <= 0) {
                log.info("Summary reprice miss: live currentValue empty user={} portfolio={}",
                        userId, portfolioId);
                return Optional.empty();
            }
            cached.setInvestmentValue(live.getInvestmentValue() != null
                    ? live.getInvestmentValue()
                    : (investmentValue > 0 ? investmentValue : null));
            cached.setCurrentValue(live.getCurrentValue());
            // Overall Total Return from calculator; session day may still be null when
            // quotes collapse.
            cached.setTotalGainLoss(live.getTotalGainLoss());
            cached.setTotalGainLossPercentage(live.getTotalGainLossPercentage());
            cached.setTodayGainLoss(live.getTodayGainLoss());
            cached.setTodayGainLossPercentage(live.getTodayGainLossPercentage());
            cached.setTotalAssets(live.getTotalAssets());
            cached.setGainersCount(live.getGainersCount());
            cached.setLosersCount(live.getLosersCount());
            cached.setTodayGainersCount(live.getTodayGainersCount());
            cached.setTodayLosersCount(live.getTodayLosersCount());
            cached.setAsOf(ph.getAsOf());
            cached.setPriceFreshness(ph.getPriceFreshness());
            cached.setPriceSource(ph.getPriceSource());
            cached.setSessionDate(ph.getSessionDate());
            cached.setLastUpdated(java.time.LocalDateTime.now(ZoneId.of("Asia/Kolkata")));
            applyCostBasisGateOnReprice(cached, userId, portfolioId, ph.getEquityHoldings());
            // AS_OF + today==0 is collapsed quote math, not a known flat session — clear
            // for freeze.
            clearCollapsedAsOfTodayGain(cached);
            applyTimeframeGainLoss(cached, userId, portfolioId, interval);
            applySessionDayGainLossIfMissing(cached, userId, portfolioId, interval);
            ensureOverallTotalGainLoss(cached);
            if (portfolioSummaryRedisService != null) {
                portfolioSummaryRedisService.cachePortfolioSummary(cached, userId, interval, portfolioId);
            }
            if (portfolioSummaryMongoService != null) {
                portfolioSummaryMongoService.cachePortfolioSummary(cached, userId, interval, portfolioId);
            }
            return Optional.of(cached);
        } catch (Exception e) {
            log.warn("Summary price overlay failed; cold-building instead of cached KPIs: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<PortfolioSummaryV1> getCachedSummary(String userId, TimeInterval interval) {
        return getCachedSummary(userId, interval, null);
    }

    private Optional<PortfolioSummaryV1> getCachedSummary(String userId, TimeInterval interval, String portfolioId) {
        log.debug("Checking cache for portfolio summary - User: {}, Interval: {}, Portfolio: {}",
                userId, interval != null ? interval.getCode() : "null", portfolioId);

        Optional<PortfolioSummaryV1> cachedSummary = Optional.empty();

        // Tier 1: Redis
        if (portfolioSummaryRedisService != null) {
            if (portfolioId == null) {
                cachedSummary = portfolioSummaryRedisService.getLatestSummary(userId, interval);
            } else {
                cachedSummary = portfolioSummaryRedisService.getLatestSummary(userId, interval, portfolioId);
            }
            if (cachedSummary.isPresent()) {
                log.info("Serving portfolio summary from Redis cache - User: {}, Interval: {}",
                        userId, interval != null ? interval.getCode() : "null");
                return cachedSummary;
            }
        }

        // Tier 2: Mongo
        if (portfolioSummaryMongoService != null) {
            cachedSummary = portfolioSummaryMongoService.getLatestFreshSummary(userId, interval, portfolioId);
            if (cachedSummary.isPresent()) {
                log.info("Serving portfolio summary from Mongo cache - User: {}, Interval: {}",
                        userId, interval != null ? interval.getCode() : "null");
                return cachedSummary;
            }
        }

        log.debug("No cached summary found for user: {}", userId);
        return cachedSummary;
    }

    private void applyTimeframeGainLoss(PortfolioSummaryV1 summary, String userId,
            String portfolioId, TimeInterval interval) {
        if (interval == null || interval == TimeInterval.OVERALL)
            return;

        // Snapshot rows store real book UUIDs; aggregate ids ("all:you",
        // "all:household") map to null.
        String snapPortfolioId = (portfolioId != null && (portfolioId.isBlank() || portfolioId.startsWith("all:")))
                ? null
                : portfolioId;

        // Fetch snapshot history for the timeframe window (1D lookback already spans
        // weekends).
        List<PortfolioSnapshotModel> history = portfolioSnapshotService.getHistory(
                userId, snapPortfolioId, interval.getCode());

        if (history == null || history.isEmpty()) {
            // Broader windows when the interval window is empty (new portfolios / catch-up
            // lag).
            history = loadSnapshotHistory(userId, snapPortfolioId);
            if (history == null || history.isEmpty())
                return;
        }

        // For 1D: prefer calendar prior-session date (CashSessionClock); else latest
        // non-today snap
        // For other timeframes: find the oldest snapshot (period start)
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        PortfolioSnapshotModel baselineSnap;

        if (TimeInterval.ONE_DAY.equals(interval)) {
            LocalDate priorSession = resolvePriorSessionDate(today);
            baselineSnap = history.stream()
                    .filter(s -> s.getSnapshotDate() != null)
                    .filter(s -> priorSession != null
                            ? !s.getSnapshotDate().isAfter(priorSession)
                            : !today.equals(s.getSnapshotDate()))
                    .max(Comparator.comparing(PortfolioSnapshotModel::getSnapshotDate))
                    .orElse(null);
        } else {
            baselineSnap = history.stream()
                    .filter(s -> s.getSnapshotDate() != null)
                    .min(Comparator.comparing(PortfolioSnapshotModel::getSnapshotDate))
                    .orElse(null);
        }

        if (baselineSnap == null)
            return;

        double baselineWealth = (portfolioId != null && !portfolioId.isEmpty()
                && baselineSnap.getPortfolios() != null)
                        ? (baselineSnap.getPortfolios().stream()
                                .filter(p -> portfolioId.equals(p.getPortfolioId()))
                                .mapToDouble(p -> p.getClose() != null ? p.getClose() : 0.0).sum())
                        : (baselineSnap.getTotalUserWealth() != null ? baselineSnap.getTotalUserWealth() : 0.0);

        if (baselineWealth <= 0
                && baselineSnap.getTotalUserWealth() != null
                && baselineSnap.getTotalUserWealth() > 0) {
            // Portfolio id may be missing from snapshot entries — use user wealth.
            baselineWealth = baselineSnap.getTotalUserWealth();
        }
        if (baselineWealth <= 0)
            return;

        double currentValue = summary.getCurrentValue() != null ? summary.getCurrentValue() : 0.0;
        double gainLoss = currentValue - baselineWealth;
        double gainLossPct = (gainLoss / baselineWealth) * 100.0;

        // Total Return stays overall (mark − invested). Only backfill Today's session
        // when distinct.
        // Skip ~0 (weekend mark == last EOD): leave null so session/hist freeze can
        // run.
        if (TimeInterval.ONE_DAY.equals(interval)
                && needsSessionDayFill(summary)
                && Math.abs(gainLoss) >= 0.005) {
            summary.setTodayGainLoss(gainLoss);
            summary.setTodayGainLossPercentage(gainLossPct);
            log.info("[Overview] Mirrored 1D snapshot baseline into todayGainLoss={}", gainLoss);
        }
    }

    /**
     * Industry freeze when quote previousClose is collapsed/missing after hours:
     * day P&L = last cash-session close − prior cash-session close (LTP mark when
     * distinct).
     * On weekends, {@code current ≈ last session}, so using current−lastSnap yields
     * ~0 —
     * prefer two non-today snapshots when available; else holdings LTP vs hist
     * priorClose.
     * Fills when todayGainLoss is null or a collapsed AS_OF zero — never overwrites
     * a live non-zero day.
     */
    private void applySessionDayGainLossIfMissing(
            PortfolioSummaryV1 summary, String userId, String portfolioId, TimeInterval interval) {
        if (summary == null || !needsSessionDayFill(summary)) {
            return;
        }
        if (userId == null || userId.isBlank()) {
            return;
        }
        try {
            if (tryFillDayGainFromSnapshots(summary, userId, portfolioId)) {
                return;
            }
            fillDayGainFromHoldingsMarketData(summary, userId, portfolioId);
        } catch (Exception e) {
            log.warn("[Overview] Session day P&L fallback failed: {}", e.getMessage());
        }
    }

    /** @return true if todayGainLoss was set from snapshots */
    private boolean tryFillDayGainFromSnapshots(
            PortfolioSummaryV1 summary, String userId, String portfolioId) {
        if (portfolioSnapshotService == null) {
            return false;
        }
        List<PortfolioSnapshotModel> history = loadSnapshotHistory(userId, portfolioId);
        if (history == null || history.isEmpty()) {
            log.info("[Overview] No snapshot history for day P&L fallback user={}", userId);
            return false;
        }
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        List<PortfolioSnapshotModel> sessionsNewestFirst = history.stream()
                .filter(s -> s.getSnapshotDate() != null)
                .sorted(Comparator.comparing(PortfolioSnapshotModel::getSnapshotDate).reversed())
                .toList();

        // Prefer explicit EOD freeze (includes today's snap after EOD write).
        for (PortfolioSnapshotModel session : sessionsNewestFirst) {
            SessionDayFreeze freeze = readSessionDayFreeze(session, portfolioId);
            if (freeze == null) {
                continue;
            }
            summary.setTodayGainLoss(freeze.gain);
            summary.setTodayGainLossPercentage(freeze.pct);
            if (summary.getPriceFreshness() == null) {
                summary.setPriceFreshness("AS_OF");
            }
            if (summary.getSessionDate() == null) {
                summary.setSessionDate(session.getSnapshotDate());
            }
            log.info("[Overview] Filled todayGainLoss via snapshot-freeze date={} gain={}",
                    session.getSnapshotDate(), freeze.gain);
            return true;
        }

        List<PortfolioSnapshotModel> priorSessions = sessionsNewestFirst.stream()
                .filter(s -> !today.equals(s.getSnapshotDate()))
                .toList();
        if (priorSessions.isEmpty()) {
            log.info("[Overview] No non-today snapshot for day P&L fallback user={} today={}", userId, today);
            return false;
        }

        PortfolioSnapshotModel lastSession = priorSessions.get(0);
        double lastWealth = snapshotWealth(lastSession, portfolioId);
        if (lastWealth <= 0) {
            log.info("[Overview] Snapshot baseline wealth <= 0 date={} portfolioId={}",
                    lastSession.getSnapshotDate(), portfolioId);
            return false;
        }

        double currentValue = summary.getCurrentValue() != null ? summary.getCurrentValue() : 0.0;
        double dayGain;
        double dayPct;
        String mode;

        if (isDistinctWealth(currentValue, lastWealth)
                && Math.abs(((currentValue - lastWealth) / lastWealth) * 100.0) <= 20.0) {
            dayGain = currentValue - lastWealth;
            dayPct = (dayGain / lastWealth) * 100.0;
            mode = "ltp-vs-last " + lastSession.getSnapshotDate();
        } else {
            double lastOpen = snapshotOpen(lastSession, portfolioId);
            if (lastOpen > 0 && isDistinctWealth(lastWealth, lastOpen)) {
                dayGain = lastWealth - lastOpen;
                dayPct = (dayGain / lastOpen) * 100.0;
                mode = "session-OHLC " + lastSession.getSnapshotDate();
            } else if (priorSessions.size() >= 2) {
                PortfolioSnapshotModel priorSession = priorSessions.get(1);
                double priorWealth = snapshotWealth(priorSession, portfolioId);
                if (priorWealth <= 0 || !isDistinctWealth(lastWealth, priorWealth)) {
                    log.info("[Overview] No distinct prior session for day P&L freeze date={} wealth={}",
                            lastSession.getSnapshotDate(), lastWealth);
                    return false;
                }
                dayGain = lastWealth - priorWealth;
                dayPct = (dayGain / priorWealth) * 100.0;
                mode = "two-session " + priorSession.getSnapshotDate() + "→" + lastSession.getSnapshotDate();
            } else {
                log.info("[Overview] Single snapshot equals LTP mark; trying holdings hist user={}", userId);
                return false;
            }
        }

        summary.setTodayGainLoss(dayGain);
        summary.setTodayGainLossPercentage(dayPct);
        log.info("[Overview] Filled todayGainLoss via {} gain={}", mode, dayGain);
        return true;
    }

    private static final class SessionDayFreeze {
        final double gain;
        final Double pct;

        SessionDayFreeze(double gain, Double pct) {
            this.gain = gain;
            this.pct = pct;
        }
    }

    /**
     * Explicit EOD freeze on snapshot entry (or user rollup when portfolioId
     * blank).
     * Near-zero values are ignored (same threshold as EOD write) so AS_OF collapsed
     * 0
     * never blocks reconstruction / holdings-hist fallbacks.
     */
    private static SessionDayFreeze readSessionDayFreeze(PortfolioSnapshotModel session, String portfolioId) {
        if (session == null) {
            return null;
        }
        if (portfolioId != null && !portfolioId.isBlank() && session.getPortfolios() != null) {
            for (var p : session.getPortfolios()) {
                if (p != null && portfolioId.equals(p.getPortfolioId())) {
                    return usableFreeze(p.getSessionDayGainLoss(), p.getSessionDayGainLossPercentage());
                }
            }
            return null;
        }
        SessionDayFreeze rollup = usableFreeze(
                session.getSessionDayGainLoss(), session.getSessionDayGainLossPercentage());
        if (rollup != null) {
            return rollup;
        }
        if (session.getPortfolios() == null || session.getPortfolios().isEmpty()) {
            return null;
        }
        double sum = 0.0;
        double prior = 0.0;
        int n = 0;
        for (var p : session.getPortfolios()) {
            if (p == null || p.getSessionDayGainLoss() == null
                    || Math.abs(p.getSessionDayGainLoss()) < 0.005) {
                continue;
            }
            sum += p.getSessionDayGainLoss();
            if (p.getOpen() != null && p.getOpen() > 0) {
                prior += p.getOpen();
            }
            n++;
        }
        if (n == 0) {
            return null;
        }
        Double pct = prior > 0 ? (sum / prior) * 100.0 : null;
        return new SessionDayFreeze(sum, pct);
    }

    private static SessionDayFreeze usableFreeze(Double gain, Double pct) {
        if (gain == null || Math.abs(gain) < 0.005) {
            return null;
        }
        return new SessionDayFreeze(gain, pct);
    }

    /**
     * Last-resort freeze: sum qty × (LTP − hist priorClose) using MarketDataService
     * repair.
     * Never uses investment cost as a day baseline.
     */
    private void fillDayGainFromHoldingsMarketData(
            PortfolioSummaryV1 summary, String userId, String portfolioId) {
        if (!needsSessionDayFill(summary) || marketDataService == null || portfolioHoldingsService == null) {
            return;
        }
        PortfolioHoldings ph;
        try {
            ph = (portfolioId == null || portfolioId.isBlank())
                    ? portfolioHoldingsService.getPortfolioHoldings(userId, TimeInterval.ONE_DAY, true)
                    : portfolioHoldingsService.getPortfolioHoldings(userId, portfolioId, TimeInterval.ONE_DAY, true);
        } catch (Exception e) {
            log.warn("[Overview] Holdings load for day P&L hist failed: {}", e.getMessage());
            return;
        }
        if (ph == null || ph.getEquityHoldings() == null || ph.getEquityHoldings().isEmpty()) {
            return;
        }

        List<String> symbols = new ArrayList<>();
        List<String> querySymbols = new ArrayList<>();
        for (EquityHoldings h : ph.getEquityHoldings()) {
            if (h.getSymbol() != null && !h.getSymbol().isBlank()) {
                symbols.add(h.getSymbol());
                addQuerySymbol(querySymbols, h.getSymbol());
            }
            if (h.getIsin() != null && !h.getIsin().isBlank()) {
                addQuerySymbol(querySymbols, h.getIsin());
            }
        }
        if (symbols.isEmpty()) {
            return;
        }

        Map<String, MarketData> quotes;
        try {
            quotes = marketDataService.getMarketData(querySymbols);
        } catch (Exception e) {
            log.warn("[Overview] getMarketData for day P&L failed: {}", e.getMessage());
            return;
        }
        if (quotes == null || quotes.isEmpty()) {
            return;
        }

        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        // Soft-bound hist: quote previousClose already covers most books after reprice.
        // Never stack a multi-tens-of-seconds hist wave on the KPI request path.
        Map<String, MarketData> hist = Map.of();
        try {
            hist = java.util.concurrent.CompletableFuture
                    .supplyAsync(() -> {
                        Map<String, MarketData> first = fetchDailyHistForPriorClose(querySymbols, today);
                        if (first != null && !first.isEmpty()) {
                            return first;
                        }
                        List<String> isins = new ArrayList<>();
                        for (EquityHoldings h : ph.getEquityHoldings()) {
                            if (h.getIsin() != null && !h.getIsin().isBlank()) {
                                addQuerySymbol(isins, h.getIsin());
                            }
                        }
                        return isins.isEmpty() ? Map.<String, MarketData>of()
                                : fetchDailyHistForPriorClose(isins, today);
                    })
                    .orTimeout(800, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        log.info("[Overview] day-P&L hist soft-timeout: {}", ex.getMessage());
                        return Map.of();
                    })
                    .join();
        } catch (Exception e) {
            log.debug("[Overview] day-P&L hist skipped: {}", e.getMessage());
            hist = Map.of();
        }

        double daySum = 0.0;
        double priorWealth = 0.0;
        int counted = 0;
        int skippedNoPrior = 0;
        for (EquityHoldings h : ph.getEquityHoldings()) {
            if (h.getSymbol() == null || h.getQuantity() == null || h.getQuantity() <= 0) {
                continue;
            }
            MarketData md = lookupMarketData(quotes, h.getSymbol());
            if (md == null && h.getIsin() != null) {
                md = lookupMarketData(quotes, h.getIsin());
            }
            Double ltp = h.getCurrentPrice();
            if ((ltp == null || ltp <= 0) && md != null) {
                ltp = md.getLastPrice();
            }
            if (ltp == null || ltp <= 0) {
                continue;
            }
            Double prior = md != null ? md.getPreviousClose() : null;
            if (prior == null || !MarketDataService.isDistinctPrior(prior, ltp)) {
                MarketData hbar = lookupMarketData(hist, h.getSymbol());
                if (hbar == null && h.getIsin() != null) {
                    hbar = lookupMarketData(hist, h.getIsin());
                }
                prior = MarketDataService.resolvePriorCloseFromHistorical(hbar, ltp);
            }
            // Last resort: session open when hist priorClose is missing (collapsed
            // after-hours).
            if ((prior == null || !MarketDataService.isDistinctPrior(prior, ltp))
                    && md != null && md.getOhlc() != null && md.getOhlc().getOpen() > 0) {
                double open = md.getOhlc().getOpen();
                if (MarketDataService.isDistinctPrior(open, ltp)) {
                    prior = open;
                }
            }
            if (prior != null && MarketDataService.isDistinctPrior(prior, ltp)) {
                daySum += (ltp - prior) * h.getQuantity();
                priorWealth += prior * h.getQuantity();
                counted++;
            } else if (h.getTodayGainLoss() != null && Math.abs(h.getTodayGainLoss()) >= 0.005) {
                daySum += h.getTodayGainLoss();
                double curVal = (h.getCurrentValue() != null && h.getCurrentValue() > 0)
                        ? h.getCurrentValue()
                        : (ltp * h.getQuantity());
                priorWealth += Math.max(0.0, curVal - h.getTodayGainLoss());
                counted++;
            } else {
                skippedNoPrior++;
            }
        }
        if (counted == 0 || priorWealth <= 0) {
            log.info(
                    "[Overview] Holdings hist day P&L unavailable user={} counted=0 skippedNoPrior={} histKeys={} quoteKeys={}",
                    userId, skippedNoPrior,
                    hist != null ? hist.size() : 0,
                    quotes.size());
            return;
        }
        summary.setTodayGainLoss(daySum);
        summary.setTodayGainLossPercentage((daySum / priorWealth) * 100.0);
        if (summary.getPriceFreshness() == null) {
            summary.setPriceFreshness("AS_OF");
        }
        log.info("[Overview] Filled todayGainLoss via holdings-hist symbols={}/{} gain={}",
                counted, symbols.size(), daySum);
    }

    private Map<String, MarketData> fetchDailyHistForPriorClose(List<String> symbols, LocalDate today) {
        if (symbols == null || symbols.isEmpty() || marketDataService == null) {
            return Map.of();
        }
        try {
            Map<String, MarketData> hist = marketDataService.getHistoricalData(
                    symbols,
                    today.minusDays(21),
                    today,
                    TimeFrame.DAY,
                    InstrumentType.EQ,
                    FilterType.ALL,
                    null,
                    null,
                    Boolean.TRUE);
            return hist != null ? hist : Map.of();
        } catch (Exception e) {
            log.debug("[Overview] Daily hist for priorClose skipped: {}", e.getMessage());
            return Map.of();
        }
    }

    /**
     * Prefer calendar prior session; null if clock unavailable (caller falls back
     * to non-today).
     */
    private LocalDate resolvePriorSessionDate(LocalDate today) {
        if (cashSessionClock == null) {
            return null;
        }
        try {
            LocalDate prior = cashSessionClock.priorSessionDate();
            if (prior != null && !prior.isAfter(today)) {
                return prior;
            }
        } catch (Exception e) {
            log.debug("[Overview] priorSessionDate unavailable: {}", e.getMessage());
        }
        return null;
    }

    private boolean shouldForceLiveMarks() {
        if (cashSessionClock == null) {
            return true;
        }
        try {
            return cashSessionClock.isCashOpen();
        } catch (Exception e) {
            log.debug("[Overview] cash open status unavailable, disable force refresh: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Off-hours: sticky AS_OF / document NAV for the Redis TTL.
     * Cash hours: LIVE sticky for cash-hours-ttl only; never serve AS_OF/document
     * (reprice or cold-build).
     * Returns null when cash is open and reprice missed so callers cold-build.
     */
    private PortfolioSummaryV1 resolveCachedOrLive(
            PortfolioSummaryV1 cached, String userId, String portfolioId, TimeInterval interval) {
        boolean poisonedCache = cached != null
                && ("CACHE".equalsIgnoreCase(cached.getPriceSource())
                        || "CACHED".equalsIgnoreCase(cached.getPriceSource())
                        || (cached.getTodayGainLossPercentage() != null
                                && Math.abs(cached.getTodayGainLossPercentage()) > 25.0));
        if (!poisonedCache && !shouldForceLiveMarks()) {
            log.debug("Returning sticky cached summary outside cash hours user={} portfolio={}",
                    userId, portfolioId);
            return cached;
        }
        // Serve Redis/Mongo cache immediately when within sticky live window OR SWR
        // window (<= 300s),
        // triggering background refresh instead of blocking HTTP on stale Kafka/reprice
        // waves.
        if (isLiveCachedFresh(cached)) {
            return cached;
        }
        long ageSec = cached != null && cached.getLastUpdated() != null
                ? ageSeconds(cached.getLastUpdated())
                : Long.MAX_VALUE;
        if (ageSec >= 0 && ageSec <= 300 && cached.getCurrentValue() != null && cached.getCurrentValue() > 0) {
            triggerAsyncSummaryReprice(cached, userId, portfolioId, interval);
            return cached;
        }
        // Cash open and older than SWR window: reprice once cleanly.
        Optional<PortfolioSummaryV1> live = repriceCachedSummary(cached, userId, portfolioId, interval);
        if (live.isPresent()) {
            log.info("Returning live-repriced summary user={} portfolio={}", userId, portfolioId);
            return live.get();
        }
        log.info("Cached summary reprice missed user={} portfolio={} - cold building",
                userId, portfolioId);
        return null;
    }

    private final java.util.concurrent.ConcurrentHashMap<String, Long> swrRepriceLastTriggeredMs = new java.util.concurrent.ConcurrentHashMap<>();

    private void triggerAsyncSummaryReprice(
            PortfolioSummaryV1 cached, String userId, String portfolioId, TimeInterval interval) {
        String key = summaryFlightKey(userId, interval, portfolioId);
        long now = System.currentTimeMillis();
        Long prev = swrRepriceLastTriggeredMs.get(key);
        if (prev != null && (now - prev) < 30_000L) {
            return;
        }
        swrRepriceLastTriggeredMs.put(key, now);
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                Optional<PortfolioSummaryV1> updated = repriceCachedSummary(cached, userId, portfolioId, interval);
                updated.ifPresent(u -> rememberSummaryPaint(userId, interval, portfolioId, u));
            } catch (Throwable e) {
                log.debug("[Overview] Async SWR reprice skipped key={}: {}", key, e.getMessage());
            }
        });
    }

    private void markSummaryActive(String userId) {
        if (summaryWarmService == null || userId == null || userId.isBlank()) {
            return;
        }
        try {
            summaryWarmService.markActive(userId);
        } catch (Exception e) {
            log.debug("[Overview] markActive skipped: {}", e.getMessage());
        }
    }

    private void afterSummaryServed(
            String userId, String portfolioId, TimeInterval interval, PortfolioSummaryV1 summary) {
        if (summaryWarmService == null || summary == null || userId == null) {
            return;
        }
        try {
            summaryWarmService.markActive(userId);
            if (summaryWarmService.isWarming()) {
                return;
            }
            // Prefetch siblings so All <-> book switches stay Redis-hot.
            if (shouldForceLiveMarks()) {
                summaryWarmService.warmSiblingsAsync(userId, portfolioId, interval);
            }
        } catch (Exception e) {
            log.debug("[Overview] sibling warm skipped: {}", e.getMessage());
        }
    }

    private boolean isLiveCachedFresh(PortfolioSummaryV1 cached) {
        if (cached == null || cached.getLastUpdated() == null) {
            return false;
        }
        if (cached.getCurrentValue() == null || cached.getCurrentValue() <= 0) {
            return false;
        }
        // Sticky window applies to recently repriced summaries even if upstream ticks
        // stamped AS_OF.
        int ttl = summaryCashHoursTtlSeconds > 0 ? summaryCashHoursTtlSeconds : 90;
        long ageSec = ageSeconds(cached.getLastUpdated());
        return ageSec >= 0 && ageSec <= ttl;
    }

    private static long ageSeconds(LocalDateTime lastUpdated) {
        Instant now = Instant.now();
        Instant ist = lastUpdated.atZone(ZoneId.of("Asia/Kolkata")).toInstant();
        long ageIst = Duration.between(ist, now).getSeconds();
        if (ageIst >= 0 && ageIst < Duration.ofDays(2).getSeconds()) {
            return ageIst;
        }
        return Duration.between(lastUpdated.toInstant(ZoneOffset.UTC), now).getSeconds();
    }

    private String equityInstrumentPrefix() {
        return marketDataApiConfig != null
                ? marketDataApiConfig.getEquityInstrumentPrefix()
                : InstrumentKeys.DEFAULT_EQUITY_PREFIX;
    }

    private void addQuerySymbol(List<String> out, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String trimmed = raw.trim();
        if (!out.contains(trimmed)) {
            out.add(trimmed);
        }
        String normalized = com.portfolio.model.util.SymbolResolver.normalize(trimmed);
        if (normalized != null && !normalized.isBlank()) {
            if (!out.contains(normalized)) {
                out.add(normalized);
            }
            String equity = InstrumentKeys.equityKey(normalized, equityInstrumentPrefix());
            if (!out.contains(equity)) {
                out.add(equity);
            }
            String nse = "NSE:" + normalized;
            if (!out.contains(nse)) {
                out.add(nse);
            }
        }
    }

    private MarketData lookupMarketData(Map<String, MarketData> map, String symbol) {
        if (map == null || symbol == null) {
            return null;
        }
        MarketData md = map.get(symbol);
        if (md != null) {
            return md;
        }
        String normalized = com.portfolio.model.util.SymbolResolver.normalize(symbol);
        if (normalized != null && !normalized.isBlank()) {
            md = map.get(normalized);
            if (md != null) {
                return md;
            }
            md = map.get(normalized.toUpperCase(java.util.Locale.ROOT));
            if (md != null) {
                return md;
            }
            md = map.get(InstrumentKeys.equityKey(normalized, equityInstrumentPrefix()));
            if (md != null) {
                return md;
            }
            md = map.get("NSE:" + normalized);
            if (md != null) {
                return md;
            }
        }
        String cleaned = symbol;
        int colon = symbol.indexOf(':');
        if (colon > 0 && colon < symbol.length() - 1) {
            cleaned = symbol.substring(colon + 1);
        }
        md = map.get(cleaned);
        if (md != null) {
            return md;
        }
        md = map.get(cleaned.toUpperCase(java.util.Locale.ROOT));
        if (md != null) {
            return md;
        }
        // Fuzzy: match any map key that normalizes to the same ticker / ISIN.
        String want = normalized != null ? normalized : cleaned;
        if (want != null) {
            String wantUpper = want.toUpperCase(java.util.Locale.ROOT);
            for (Map.Entry<String, MarketData> e : map.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                String keyNorm = com.portfolio.model.util.SymbolResolver.normalize(e.getKey());
                if (wantUpper.equalsIgnoreCase(e.getKey()) || wantUpper.equalsIgnoreCase(keyNorm)) {
                    return e.getValue();
                }
            }
        }
        return null;
    }

    /**
     * Total Return = overall unrealized P&amp;L (current mark − invested), for
     * every interval.
     * Today's P&amp;L is session-scoped and must not overwrite this field.
     */
    private static void ensureOverallTotalGainLoss(PortfolioSummaryV1 summary) {
        if (summary == null) {
            return;
        }
        // Already computed honestly (cost or import-mark path) — keep it.
        if (summary.getTotalGainLoss() != null) {
            return;
        }
        Double current = summary.getCurrentValue();
        Double invested = summary.getInvestmentValue();
        // Never invent overall P&L from invested=0/null (that made market value look
        // like profit).
        if (current == null || invested == null || invested <= 0) {
            return;
        }
        double overall = current - invested;
        summary.setTotalGainLoss(overall);
        summary.setTotalGainLossPercentage((overall / invested) * 100.0);
    }

    private List<PortfolioSnapshotModel> loadSnapshotHistory(String userId, String portfolioId) {
        List<PortfolioSnapshotModel> history = portfolioSnapshotService.getHistory(userId, portfolioId, "1M");
        if (history == null || history.isEmpty()) {
            history = portfolioSnapshotService.getHistory(userId, null, "1M");
        }
        if (history == null || history.isEmpty()) {
            history = portfolioSnapshotService.getHistory(userId, portfolioId, "1W");
        }
        if (history == null || history.isEmpty()) {
            history = portfolioSnapshotService.getHistory(userId, null, "1W");
        }
        return history;
    }

    private static double snapshotWealth(PortfolioSnapshotModel snap, String portfolioId) {
        double wealth = 0.0;
        if (portfolioId != null && !portfolioId.isEmpty() && snap.getPortfolios() != null) {
            wealth = snap.getPortfolios().stream()
                    .filter(p -> portfolioId.equals(p.getPortfolioId()))
                    .mapToDouble(p -> p.getClose() != null ? p.getClose() : 0.0)
                    .sum();
        }
        if (wealth <= 0 && snap.getTotalUserWealth() != null) {
            wealth = snap.getTotalUserWealth();
        }
        return wealth;
    }

    private static double snapshotOpen(PortfolioSnapshotModel snap, String portfolioId) {
        double open = 0.0;
        if (portfolioId != null && !portfolioId.isEmpty() && snap.getPortfolios() != null) {
            open = snap.getPortfolios().stream()
                    .filter(p -> portfolioId.equals(p.getPortfolioId()))
                    .mapToDouble(p -> p.getOpen() != null ? p.getOpen() : 0.0)
                    .sum();
        }
        if (open <= 0 && snap.getTotalUserWealthOpen() != null) {
            open = snap.getTotalUserWealthOpen();
        }
        return open;
    }

    private static boolean isDistinctWealth(double a, double b) {
        if (a <= 0 || b <= 0) {
            return false;
        }
        double abs = Math.abs(a - b);
        // Absolute rupee floor: small books and large books both need LTP ticks to
        // count
        // (₹75 on ₹6.3L is only ~1.2 bps — must not be treated as flat).
        if (abs >= 0.5) {
            return true;
        }
        double rel = abs / Math.max(Math.abs(a), Math.abs(b));
        return rel > 0.0005; // >5 bps for tiny noise on micro portfolios
    }

    /**
     * True when day P&L is unknown or a collapsed AS_OF zero (not a trusted live
     * flat day).
     */
    private static boolean needsSessionDayFill(PortfolioSummaryV1 summary) {
        if (summary.getTodayGainLoss() == null) {
            return true;
        }
        return isAsOf(summary) && Math.abs(summary.getTodayGainLoss()) < 0.005;
    }

    private static boolean isAsOf(PortfolioSummaryV1 summary) {
        String freshness = summary.getPriceFreshness();
        return freshness == null || !"LIVE".equalsIgnoreCase(freshness);
    }

    private static void clearCollapsedAsOfTodayGain(PortfolioSummaryV1 summary) {
        if (summary != null && needsSessionDayFill(summary) && summary.getTodayGainLoss() != null) {
            summary.setTodayGainLoss(null);
            summary.setTodayGainLossPercentage(null);
        }
    }
}
