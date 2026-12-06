package com.portfolio.analytics.intelligence;

import com.am.common.amcommondata.model.MarketCapType;
import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.asset.AssetModel;
import com.am.common.amcommondata.model.asset.equity.EquityModel;
import com.am.common.amcommondata.model.security.SecurityModel;
import com.am.common.amcommondata.service.PortfolioService;
import com.portfolio.analytics.service.utils.AllocationUtils;
import com.portfolio.analytics.service.utils.SecurityDetailsService;
import com.portfolio.marketdata.model.FilterType;
import com.portfolio.marketdata.model.HistoricalDataRequest;
import com.portfolio.marketdata.model.InstrumentType;
import com.portfolio.marketdata.model.MutualFundNavMark;
import com.portfolio.marketdata.service.MarketDataService;
import com.portfolio.marketdata.service.MutualFundNavService;
import com.portfolio.model.analytics.intelligence.CachedIntelligenceHistory;
import com.portfolio.model.market.MarketData;
import com.portfolio.model.market.TimeFrame;
import com.portfolio.model.portfolio.HoldingInstrumentClassifier;
import com.portfolio.model.portfolio.HoldingMarkPriceResolver;
import com.portfolio.model.resolver.TradingSymbolResolver;
import com.portfolio.model.util.SymbolResolver;
import com.portfolio.redis.service.PortfolioIntelligenceHistoryRedisService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Builds {@link PortfolioIntelligenceSnapshot} from portfolio holdings + live
 * prices + optional history.
 * History/vol/beta/performance omitted when series unavailable or timed out
 * ({@code historyPoints < 20}).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PortfolioIntelligenceSnapshotFactory {

    /**
     * Default primary benchmark; override via
     * portfolio.intelligence.primary-benchmark-symbol (e.g. SENSEX).
     */
    public static final String NIFTY_SYMBOL = "NIFTY 50";
    public static final int HISTORY_LOOKBACK_DAYS = 60;
    public static final long HISTORY_TIMEOUT_MS = 500L;
    public static final long HISTORY_TIMEOUT_STRESS_MS = 20_000L;
    /**
     * Soft fail-open for stress when intel-hist is cold (background fetch
     * continues).
     */
    public static final long HISTORY_TIMEOUT_STRESS_SOFT_MS = 650L;
    /**
     * Overview wall clock for symbol resolve + quotes + sector, before hist
     * soft-wait.
     */
    public static final long OVERVIEW_ENRICH_BUDGET_MS = 700L;
    /**
     * Whole overview snapshot, including the hist soft-wait, stays inside one
     * second.
     */
    public static final long OVERVIEW_SNAPSHOT_BUDGET_MS = 900L;
    private static final long SYMBOL_RESOLVE_BUDGET_MS = 100L;
    /** Cold hist stays in the background. A cache hit returns immediately. */
    private static final long OVERVIEW_HIST_WAIT_MS = 80L;

    @Value("${portfolio.intelligence.primary-benchmark-symbol:NIFTY 50}")
    private String primaryBenchmarkSymbol;

    @Value("${portfolio.intelligence.history-lookback-days:60}")
    private int historyLookbackDays;

    @Value("${portfolio.intelligence.history-timeout-ms:500}")
    private long historyTimeoutMs;

    @Value("${portfolio.intelligence.history-timeout-stress-ms:20000}")
    private long historyTimeoutStressMs;

    @Value("${portfolio.intelligence.history-timeout-stress-soft-ms:650}")
    private long historyTimeoutStressSoftMs;

    private final PortfolioService portfolioService;
    private final MarketDataService marketDataService;
    private final SecurityDetailsService securityDetailsService;
    @org.springframework.lang.Nullable
    private final PortfolioIntelligenceHistoryRedisService historyCache;
    private final TradingSymbolResolver tradingSymbolResolver;
    private final MutualFundNavService mutualFundNavService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.lang.Nullable
    private com.portfolio.marketdata.service.SessionQuoteService sessionQuoteService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.lang.Nullable
    private com.portfolio.redis.service.PortfolioSectorRedisService portfolioSectorRedisService;

    private final ConcurrentHashMap<String, CompletableFuture<HistoryFields>> historyInFlight = new ConcurrentHashMap<>();

    private String benchmarkSymbol() {
        return (primaryBenchmarkSymbol == null || primaryBenchmarkSymbol.isBlank())
                ? NIFTY_SYMBOL
                : primaryBenchmarkSymbol.trim();
    }

    public PortfolioIntelligenceSnapshot build(String portfolioId) {
        return build(portfolioId, true);
    }

    public PortfolioIntelligenceSnapshot build(String portfolioId, boolean includeHistory) {
        return build(portfolioId, includeHistory, 0L);
    }

    public PortfolioIntelligenceSnapshot build(
            String portfolioId, boolean includeHistory, long historyTimeoutOverrideMs) {
        return build(portfolioId, includeHistory, historyTimeoutOverrideMs, false);
    }

    /**
     * @param leanSecurity when true, skip SecurityDetailsService (stress path —
     *                     sectors from equity docs)
     */
    public PortfolioIntelligenceSnapshot build(
            String portfolioId,
            boolean includeHistory,
            long historyTimeoutOverrideMs,
            boolean leanSecurity) {
        UUID id;
        try {
            id = UUID.fromString(portfolioId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid portfolioId");
        }
        PortfolioModelV1 portfolio = portfolioService.getPortfolioById(id);
        if (portfolio == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Portfolio not found: " + portfolioId);
        }
        return buildFromPortfolio(
                portfolio, includeHistory, null, null, true, historyTimeoutOverrideMs, leanSecurity);
    }

    public PortfolioIntelligenceSnapshot buildFromPortfolio(PortfolioModelV1 portfolio) {
        return buildFromPortfolio(portfolio, true, null, null, true);
    }

    public PortfolioIntelligenceSnapshot buildFromPortfolio(PortfolioModelV1 portfolio, boolean includeHistory) {
        return buildFromPortfolio(portfolio, includeHistory, null, null, true);
    }

    /**
     * @param responsePortfolioId optional id stamped on the snapshot (e.g.
     *                            {@code ALL})
     * @param historyCacheKey     optional Redis/history key (e.g.
     *                            {@code user:{id}:all}); falls back to response id
     *                            / portfolio UUID
     */
    public PortfolioIntelligenceSnapshot buildFromPortfolio(
            PortfolioModelV1 portfolio,
            boolean includeHistory,
            String responsePortfolioId,
            String historyCacheKey) {
        return buildFromPortfolio(portfolio, includeHistory, responsePortfolioId, historyCacheKey, true);
    }

    /**
     * @param fetchHistoryIfMiss when false, Redis/L1 hist only; joins in-flight if
     *                           present, else empty
     */
    public PortfolioIntelligenceSnapshot buildFromPortfolio(
            PortfolioModelV1 portfolio,
            boolean includeHistory,
            String responsePortfolioId,
            String historyCacheKey,
            boolean fetchHistoryIfMiss) {
        return buildFromPortfolio(
                portfolio, includeHistory, responsePortfolioId, historyCacheKey, fetchHistoryIfMiss, 0L);
    }

    /**
     * @param historyTimeoutOverrideMs when &gt; 0, used instead of
     *                                 {@code history-timeout-ms} for network fetch
     */
    public PortfolioIntelligenceSnapshot buildFromPortfolio(
            PortfolioModelV1 portfolio,
            boolean includeHistory,
            String responsePortfolioId,
            String historyCacheKey,
            boolean fetchHistoryIfMiss,
            long historyTimeoutOverrideMs) {
        return buildFromPortfolio(
                portfolio,
                includeHistory,
                responsePortfolioId,
                historyCacheKey,
                fetchHistoryIfMiss,
                historyTimeoutOverrideMs,
                false);
    }

    public PortfolioIntelligenceSnapshot buildFromPortfolio(
            PortfolioModelV1 portfolio,
            boolean includeHistory,
            String responsePortfolioId,
            String historyCacheKey,
            boolean fetchHistoryIfMiss,
            long historyTimeoutOverrideMs,
            boolean leanSecurity) {
        String portfolioId = responsePortfolioId != null
                ? responsePortfolioId
                : (portfolio.getId() != null ? portfolio.getId().toString() : null);
        String histKey = historyCacheKey != null
                ? historyCacheKey
                : portfolioId;
        List<EquityModel> equities = portfolio.getEquityModels() != null
                ? portfolio.getEquityModels()
                : List.of();
        List<AssetModel> mutualFunds = portfolio.getMutualFunds() != null
                ? portfolio.getMutualFunds()
                : List.of();
        List<AssetModel> bonds = portfolio.getBonds() != null
                ? portfolio.getBonds()
                : List.of();
        List<AssetModel> commodities = portfolio.getCommodities() != null
                ? portfolio.getCommodities()
                : List.of();
        List<AssetModel> cash = portfolio.getCash() != null
                ? portfolio.getCash()
                : List.of();
        List<AssetModel> npsModels = portfolio.getNpsModels() != null
                ? portfolio.getNpsModels()
                : List.of();

        boolean anyHoldings = !equities.isEmpty()
                || !mutualFunds.isEmpty()
                || !bonds.isEmpty()
                || !commodities.isEmpty()
                || !cash.isEmpty()
                || !npsModels.isEmpty();
        if (!anyHoldings) {
            return PortfolioIntelligenceSnapshot.builder()
                    .portfolioId(portfolioId)
                    .holdings(List.of())
                    .totalValue(0)
                    .holdingsCount(0)
                    .distinctSectors(0)
                    .historyPoints(0)
                    .build();
        }

        // One batched ISIN resolve. Per-holding lookups were serial HTTP and held
        // Overview for minutes.
        long snapshotStartedMs = System.currentTimeMillis();
        normalizeEquitySymbolsInPlace(equities, SYMBOL_RESOLVE_BUDGET_MS);

        List<String> symbols = equities.stream()
                .filter(e -> e != null && e.getSymbol() != null && !e.getSymbol().isBlank())
                .filter(e -> e.getQuantity() != null && e.getQuantity() > 0)
                .map(e -> SymbolResolver.normalize(e.getSymbol()))
                .filter(s -> s != null && !s.isBlank() && !TradingSymbolResolver.looksLikeIsin(s))
                .distinct()
                .collect(Collectors.toList());

        Map<String, Double> initialQuantities = new HashMap<>();
        for (EquityModel eq : equities) {
            if (eq == null || eq.getSymbol() == null || eq.getSymbol().isBlank()
                    || eq.getQuantity() == null || eq.getQuantity() <= 0) {
                continue;
            }
            initialQuantities.merge(SymbolResolver.normalize(eq.getSymbol()), eq.getQuantity(), Double::sum);
        }
        long histBudgetMs = historyTimeoutOverrideMs > 0 ? historyTimeoutOverrideMs : OVERVIEW_HIST_WAIT_MS;
        CompletableFuture<HistoryFields> histFut = includeHistory
                ? CompletableFuture.supplyAsync(() -> loadHistoryMetrics(
                        histKey, symbols, initialQuantities, fetchHistoryIfMiss, histBudgetMs))
                : CompletableFuture.completedFuture(HistoryFields.empty());

        Map<String, MarketData> marketData = Map.of();
        Map<String, SecurityModel> securityDetails = Map.of();
        if (!symbols.isEmpty()) {
            CompletableFuture<Map<String, MarketData>> mdFut = CompletableFuture.supplyAsync(() -> {
                try {
                    Map<String, MarketData> raw = sessionQuoteService != null
                            ? sessionQuoteService.getQuotes(symbols)
                            : marketDataService.getMarketData(symbols);
                    Map<String, MarketData> normalized = new HashMap<>();
                    if (raw != null) {
                        for (Map.Entry<String, MarketData> entry : raw.entrySet()) {
                            if (entry.getValue() != null) {
                                String key = entry.getKey().contains(":")
                                        ? entry.getKey().substring(entry.getKey().indexOf(':') + 1)
                                        : entry.getKey();
                                normalized.put(SymbolResolver.normalize(key), entry.getValue());
                            }
                        }
                    }
                    return normalized;
                } catch (Exception e) {
                    log.warn("Failed to prefetch market data for intelligence snapshot: {}", e.getMessage());
                    return Map.of();
                }
            });
            CompletableFuture<Map<String, SecurityModel>> sdFut = CompletableFuture.supplyAsync(() -> {
                try {
                    return securityDetailsService.getSecurityDetails(symbols);
                } catch (Exception e) {
                    log.warn("Failed to prefetch security details for intelligence snapshot: {}", e.getMessage());
                    return Map.of();
                }
            });
            long quoteDeadlineMs = snapshotStartedMs + 2_500L;
            long sectorDeadlineMs = snapshotStartedMs + 2_500L;
            securityDetails = awaitMap(sdFut, sectorDeadlineMs, portfolioId, "security");
            marketData = awaitMap(mdFut, quoteDeadlineMs, portfolioId, "market");
        }
        Map<String, com.portfolio.redis.service.PortfolioSectorRedisService.SectorMeta> cachedSectors =
                loadCachedSectors(symbols);

        List<String> mfIsins = equities.stream()
                .filter(e -> e != null
                        && HoldingInstrumentClassifier.quarantineEquityLtp(
                                e.getAssetClass(), e.getSymbol(), e.getIsin(),
                                firstNonBlank(e.getName(), e.getCompanyName())))
                .map(e -> e.getIsin() != null && !e.getIsin().isBlank() ? e.getIsin() : e.getSymbol())
                .filter(HoldingInstrumentClassifier::isSchemeMfIsin)
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .distinct()
                .toList();
        Map<String, MutualFundNavMark> mfMarks = mfIsins.isEmpty()
                ? Map.of()
                : mutualFundNavService.getMarks(mfIsins);

        List<PortfolioIntelligenceSnapshot.Holding> holdings = new ArrayList<>();
        Map<String, Double> quantities = new HashMap<>();
        int droppedNoPrice = 0;
        for (EquityModel eq : equities) {
            if (eq == null || eq.getSymbol() == null || eq.getSymbol().isBlank()) {
                continue;
            }
            if (eq.getQuantity() == null || eq.getQuantity() <= 0) {
                continue;
            }
            String sym = SymbolResolver.normalize(eq.getSymbol());
            String holdingName = firstNonBlank(
                    joinForClassify(eq.getName(), eq.getCompanyName()),
                    eq.getName(),
                    eq.getCompanyName());
            MarketData md = marketData.get(sym);
            double price = 0;
            String priceSourceHint = HoldingInstrumentClassifier.PRICE_COST;
            boolean quarantine = HoldingInstrumentClassifier.quarantineEquityLtp(
                    eq.getAssetClass(), sym, eq.getIsin(), holdingName);
            if (quarantine) {
                String mfKey = (eq.getIsin() != null && !eq.getIsin().isBlank() ? eq.getIsin() : sym)
                        .trim().toUpperCase(Locale.ROOT);
                MutualFundNavMark navMark = mfMarks.get(mfKey);
                if (navMark != null && navMark.nav() > 0) {
                    price = navMark.nav();
                    priceSourceHint = HoldingInstrumentClassifier.PRICE_NAV;
                    if (navMark.schemeName() != null && !navMark.schemeName().isBlank()) {
                        eq.setName(navMark.schemeName());
                        holdingName = firstNonBlank(
                                joinForClassify(eq.getName(), eq.getCompanyName()),
                                eq.getName(),
                                eq.getCompanyName());
                    }
                } else {
                    HoldingMarkPriceResolver.Mark q = HoldingMarkPriceResolver.tryQuarantineMark(
                            eq.getAssetClass(),
                            sym,
                            eq.getIsin(),
                            holdingName,
                            eq.getImportMarkPrice(),
                            eq.getCurrentValue(),
                            eq.getQuantity(),
                            eq.getCurrentPrice(),
                            eq.getAvgBuyingPrice(),
                            eq.getInvestmentValue());
                    if (q != null && q.isPresent()) {
                        price = q.price();
                        priceSourceHint = q.priceSource();
                    } else {
                        price = bookPriceFallback(eq);
                    }
                }
            } else {
                price = AllocationUtils.resolvePrice(md);
                priceSourceHint = price > 0
                        ? HoldingInstrumentClassifier.PRICE_LIVE
                        : HoldingInstrumentClassifier.PRICE_COST;
                if (price <= 0) {
                    price = bookPriceFallback(eq);
                }
            }
            if (price <= 0) {
                droppedNoPrice++;
                continue;
            }
            double value = price * eq.getQuantity();
            SecurityModel sec = securityDetails.get(sym);
            com.portfolio.redis.service.PortfolioSectorRedisService.SectorMeta cached = cachedSectors.get(sym);
            String sector = resolveSector(eq, sec, sym, priceSourceHint);
            if (usableMeta(sector) == null && cached != null) {
                sector = usableMeta(cached.sector());
            }
            String industry = resolveIndustry(eq, sec, sym, priceSourceHint);
            if (usableMeta(industry) == null && cached != null) {
                industry = usableMeta(cached.industry());
            }
            String marketCap = resolveMarketCap(eq, sec);
            if ("UNKNOWN".equals(marketCap) && cached != null
                    && cached.marketCapType() != null && !cached.marketCapType().isBlank()) {
                marketCap = cached.marketCapType();
            }

            // Class SoT: productClass wins for listed equity/ETF/MF; never trust producer
            // debt on them.
            String product = HoldingInstrumentClassifier.productClass(
                    eq.getAssetClass(), sym, eq.getIsin(), priceSourceHint, holdingName);
            String fromProduct = HealthScoreEngine.fromProductClass(product);
            String fromCas = HealthScoreEngine.normalizeAssetClass(eq.getAssetClass());
            String equityClass;
            if (HealthScoreEngine.ASSET_ETF.equals(fromProduct)
                    || HealthScoreEngine.ASSET_MUTUAL_FUND.equals(fromProduct)
                    || HealthScoreEngine.ASSET_EQUITY.equals(fromProduct)) {
                equityClass = fromProduct;
            } else if (HealthScoreEngine.ASSET_NPS.equals(fromCas)
                    || HealthScoreEngine.ASSET_CASH.equals(fromCas)
                    || HealthScoreEngine.ASSET_COMMODITY.equals(fromCas)
                    || HealthScoreEngine.ASSET_FIXED_INCOME.equals(fromCas)) {
                equityClass = fromCas;
            } else {
                equityClass = fromProduct;
            }
            holdings.add(PortfolioIntelligenceSnapshot.Holding.builder()
                    .symbol(sym)
                    .value(value)
                    .weightPct(0)
                    .sector(sector)
                    .industry(industry)
                    .marketCap(marketCap)
                    .assetClass(equityClass)
                    .build());
            quantities.put(sym, eq.getQuantity());
        }

        droppedNoPrice += appendAssetHoldings(holdings, mutualFunds, HealthScoreEngine.ASSET_MUTUAL_FUND);
        droppedNoPrice += appendAssetHoldings(holdings, bonds, HealthScoreEngine.ASSET_FIXED_INCOME);
        droppedNoPrice += appendAssetHoldings(holdings, commodities, HealthScoreEngine.ASSET_COMMODITY);
        droppedNoPrice += appendAssetHoldings(holdings, cash, HealthScoreEngine.ASSET_CASH);
        droppedNoPrice += appendAssetHoldings(holdings, npsModels, HealthScoreEngine.ASSET_NPS);

        if (droppedNoPrice > 0) {
            log.warn("Intel snapshot portfolioId={} dropped {} holdings with no usable price",
                    portfolioId, droppedNoPrice);
        }

        HistoryFields history = HistoryFields.empty();
        if (includeHistory) {
            long deadlineMs = snapshotStartedMs + Math.max(150L, histBudgetMs);
            long remMs = Math.max(20L, deadlineMs - System.currentTimeMillis());
            try {
                history = histFut.get(remMs, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                history = HistoryFields.empty();
            }
        }
        return finalizeSnapshot(
                portfolioId,
                holdings,
                history.historyPoints,
                history.portRetPct,
                history.niftyRetPct,
                history.dailyVolPct,
                history.beta,
                history.portfolioDailyReturns,
                history.niftyDailyReturns);
    }

    /**
     * Maps Option A non-equity lists into snapshot holdings using stored
     * value/price.
     * 
     * @return count of rows skipped for missing price/value
     */
    private int appendAssetHoldings(
            List<PortfolioIntelligenceSnapshot.Holding> holdings,
            List<AssetModel> assets,
            String assetClass) {
        if (assets == null || assets.isEmpty()) {
            return 0;
        }
        int dropped = 0;
        for (AssetModel asset : assets) {
            if (asset == null) {
                continue;
            }
            double value = resolveAssetValue(asset);
            if (value <= 0) {
                dropped++;
                continue;
            }
            String sym = asset.getSymbol();
            if (sym == null || sym.isBlank()) {
                sym = asset.getName() != null ? asset.getName() : assetClass;
            }
            String resolvedClass = assetClass;
            if (HealthScoreEngine.ASSET_MUTUAL_FUND.equals(assetClass)) {
                String product = HoldingInstrumentClassifier.productClass(
                        asset.getAssetClass(),
                        sym,
                        asset.getIsin(),
                        HoldingInstrumentClassifier.PRICE_COST,
                        asset.getName());
                resolvedClass = HealthScoreEngine.fromProductClass(product);
            }
            String sector = null;
            String industry = null;
            if (HealthScoreEngine.ASSET_ETF.equals(resolvedClass)) {
                sector = HoldingInstrumentClassifier.SECTOR_ETF;
                industry = HoldingInstrumentClassifier.INDUSTRY_ETF;
            } else if (HealthScoreEngine.ASSET_MUTUAL_FUND.equals(resolvedClass)) {
                sector = HoldingInstrumentClassifier.SECTOR_MUTUAL_FUND;
                industry = HoldingInstrumentClassifier.INDUSTRY_MUTUAL_FUND;
            }
            holdings.add(PortfolioIntelligenceSnapshot.Holding.builder()
                    .symbol(SymbolResolver.normalize(sym))
                    .value(value)
                    .weightPct(0)
                    .sector(sector)
                    .industry(industry)
                    .marketCap(null)
                    .assetClass(resolvedClass)
                    .build());
        }
        return dropped;
    }

    private static double resolveAssetValue(AssetModel asset) {
        if (asset.getCurrentValue() != null && asset.getCurrentValue() > 0) {
            return asset.getCurrentValue();
        }
        double qty = asset.getQuantity() != null ? asset.getQuantity() : 0.0;
        if (qty <= 0) {
            return 0.0;
        }
        double price = asset.getCurrentPrice() != null && asset.getCurrentPrice() > 0
                ? asset.getCurrentPrice()
                : (asset.getAvgBuyingPrice() != null ? asset.getAvgBuyingPrice() : 0.0);
        return qty * price;
    }

    private HistoryFields loadHistoryMetrics(
            String portfolioId, List<String> symbols, Map<String, Double> quantities) {
        return loadHistoryMetrics(portfolioId, symbols, quantities, true, 0L);
    }

    private HistoryFields loadHistoryMetrics(
            String portfolioId,
            List<String> symbols,
            Map<String, Double> quantities,
            boolean fetchHistoryIfMiss) {
        return loadHistoryMetrics(portfolioId, symbols, quantities, fetchHistoryIfMiss, 0L);
    }

    private HistoryFields loadHistoryMetrics(
            String portfolioId,
            List<String> symbols,
            Map<String, Double> quantities,
            boolean fetchHistoryIfMiss,
            long historyTimeoutOverrideMs) {
        if (symbols == null || symbols.isEmpty() || quantities == null || quantities.isEmpty()) {
            log.info("Intel hist empty portfolioId={} reason=no_symbols", portfolioId);
            return HistoryFields.empty();
        }

        var cached = historyCache != null
                ? historyCache.get(portfolioId)
                : java.util.Optional.<com.portfolio.model.analytics.intelligence.CachedIntelligenceHistory>empty();
        if (cached.isPresent()) {
            CachedIntelligenceHistory c = cached.get();
            log.debug("Intel hist cache hit portfolioId={} historyPoints={} beta={}",
                    portfolioId, c.getHistoryPoints(), c.getBeta());
            return HistoryFields.fromCache(c);
        }

        String flightKey = portfolioId != null ? portfolioId : UUID.randomUUID().toString();
        long timeoutMs = effectiveHistoryTimeoutMs(historyTimeoutOverrideMs);

        if (!fetchHistoryIfMiss) {
            CompletableFuture<HistoryFields> inflight = historyInFlight.get(flightKey);
            if (inflight != null) {
                return awaitHistory(inflight, timeoutMs, portfolioId, "inflight_join");
            }
            log.info("Intel hist empty portfolioId={} reason=cache_only_no_inflight", portfolioId);
            return HistoryFields.empty();
        }

        CompletableFuture<HistoryFields> work = historyInFlight.computeIfAbsent(flightKey, key -> {
            CompletableFuture<HistoryFields> fetch = CompletableFuture.supplyAsync(
                    () -> fetchHistory(symbols, quantities));
            fetch.whenComplete((loaded, err) -> {
                try {
                    HistoryFields result = err != null || loaded == null
                            ? HistoryFields.empty()
                            : loaded;
                    if (err != null) {
                        log.info("Intel hist empty portfolioId={} reason=fetch_failed detail={}",
                                portfolioId, err.getMessage());
                    } else if (result.historyPoints == 0) {
                        log.info("Intel hist empty portfolioId={} reason=empty_after_fetch", portfolioId);
                    }
                    if (historyCache != null
                            && result.historyPoints >= HealthScoreConstants.MIN_HISTORY_POINTS
                            && result.beta != null
                            && Double.isFinite(result.beta)
                            && portfolioId != null) {
                        historyCache.put(portfolioId, CachedIntelligenceHistory.builder()
                                .historyPoints(result.historyPoints)
                                .portRetPct(result.portRetPct)
                                .niftyRetPct(result.niftyRetPct)
                                .dailyVolPct(result.dailyVolPct)
                                .beta(result.beta)
                                .computedAtEpochMs(System.currentTimeMillis())
                                .build());
                        onHistoryWarmed(portfolioId);
                    }
                } finally {
                    historyInFlight.remove(key, fetch);
                }
            });
            return fetch;
        });

        return awaitHistory(work, timeoutMs, portfolioId, "timeout");
    }

    /**
     * Soft-wait for hist without cancelling the shared in-flight future.
     * Intel may return empty at 800ms while MD continues; stress joins the same
     * future.
     */
    private HistoryFields awaitHistory(
            CompletableFuture<HistoryFields> work,
            long timeoutMs,
            String portfolioId,
            String timeoutReason) {
        try {
            CompletableFuture<HistoryFields> softEmpty = new CompletableFuture<>();
            softEmpty.completeOnTimeout(HistoryFields.empty(), timeoutMs, TimeUnit.MILLISECONDS);
            HistoryFields result = work.applyToEither(softEmpty, v -> v != null ? v : HistoryFields.empty())
                    .join();
            if (result.historyPoints == 0 && !work.isDone()) {
                log.info("Intel hist empty portfolioId={} reason={} timeoutMs={}",
                        portfolioId, timeoutReason, timeoutMs);
            }
            return result;
        } catch (Exception e) {
            log.info("Intel hist empty portfolioId={} reason={}_failed detail={}",
                    portfolioId, timeoutReason, e.getMessage());
            return HistoryFields.empty();
        }
    }

    private long effectiveHistoryTimeoutMs(long historyTimeoutOverrideMs) {
        if (historyTimeoutOverrideMs > 0) {
            return historyTimeoutOverrideMs;
        }
        return historyTimeoutMs > 0 ? historyTimeoutMs : HISTORY_TIMEOUT_MS;
    }

    /**
     * Optional hook so stress L1 can drop sticky ASSUMED entries after hist warms.
     */
    private volatile java.util.function.Consumer<String> historyWarmedListener;

    public void setHistoryWarmedListener(java.util.function.Consumer<String> listener) {
        this.historyWarmedListener = listener;
    }

    private void onHistoryWarmed(String portfolioId) {
        java.util.function.Consumer<String> listener = historyWarmedListener;
        if (listener != null && portfolioId != null) {
            try {
                listener.accept(portfolioId);
            } catch (Exception e) {
                log.debug("historyWarmedListener failed: {}", e.getMessage());
            }
        }
    }

    public long getHistoryTimeoutStressMs() {
        return historyTimeoutStressMs > 0 ? historyTimeoutStressMs : HISTORY_TIMEOUT_STRESS_MS;
    }

    /**
     * Soft wait for cold stress (ASSUMED fail-open); in-flight hist still warms
     * Redis.
     */
    public long getHistoryTimeoutStressSoftMs() {
        return historyTimeoutStressSoftMs > 0 ? historyTimeoutStressSoftMs : HISTORY_TIMEOUT_STRESS_SOFT_MS;
    }

    private HistoryFields fetchHistory(List<String> symbols, Map<String, Double> quantities) {
        LocalDate to = LocalDate.now();
        int lookback = historyLookbackDays > 0 ? historyLookbackDays : HISTORY_LOOKBACK_DAYS;
        LocalDate from = to.minusDays(lookback);
        List<String> histSymbols = new ArrayList<>(symbols);
        String benchmark = benchmarkSymbol();
        // Do not put NIFTY on the EQ batch — INDEX overlay supplies the benchmark.

        HistoricalDataRequest histReq = HistoricalDataRequest.builder()
                .symbols(String.join(",", histSymbols))
                .fromDate(from.toString())
                .toDate(to.toString())
                .filterType(FilterType.ALL.getValue())
                .instrumentType(InstrumentType.EQ.getValue())
                .isIndexSymbol(false)
                .continuous(false)
                .interval(TimeFrame.DAY.getValue())
                .build();

        // EQ hist ∥ INDEX benchmark — save one serial MD RTT on the measured-β path.
        CompletableFuture<Map<String, MarketData>> eqFut = CompletableFuture.supplyAsync(
                () -> normalizeHistorical(marketDataService.getHistoricalData(histReq)));
        CompletableFuture<Map<String, MarketData>> indexFut = CompletableFuture.supplyAsync(
                () -> fetchBenchmarkAsIndex(benchmark, from, to));
        Map<String, MarketData> normalized = eqFut.join();
        if (normalized == null) {
            normalized = new HashMap<>();
        } else {
            normalized = new HashMap<>(normalized);
        }

        // Prefer INDEX bars for the benchmark — EQ "NIFTY 50" is often missing or flat,
        // which yields historyPoints>0 with beta=null → sticky ASSUMED_ONE.
        // Overlay writes the INDEX series under every alias so first-key-wins cannot
        // keep a flat EQ "NIFTY 50" when INDEX arrived as "NIFTY50".
        String benchmarkKey = resolveBenchmarkKey(normalized);
        Map<String, MarketData> indexBars = indexFut.join();
        MarketData indexSeries = pickUsableBenchmarkSeries(indexBars);
        if (indexSeries != null) {
            applyBenchmarkSeriesToAliases(normalized, indexSeries);
            normalized.putAll(indexBars);
            benchmarkKey = resolveBenchmarkKey(normalized);
            log.info("Intel hist benchmark filled via INDEX symbol={}", benchmark);
        } else {
            MarketData eqSeries = normalized.get(benchmarkKey);
            if (!hasNonZeroCloseVariance(eqSeries)) {
                dropBenchmarkAliases(normalized);
                benchmarkKey = resolveBenchmarkKey(normalized);
                log.info("Intel hist empty reason=no_benchmark symbol={}", benchmark);
            }
        }

        if (normalized.isEmpty()) {
            log.info("Intel hist empty reason=empty_md");
            return HistoryFields.empty();
        }

        IntelligenceHistoryMetrics.Result metrics = IntelligenceHistoryMetrics.compute(normalized, quantities,
                benchmarkKey);
        if (metrics.historyPoints() == 0) {
            log.info("Intel hist empty reason=coverage_or_align benchmarkKey={}", benchmarkKey);
        } else if (metrics.beta() == null) {
            log.info("Intel hist beta null portfolio points={} benchmarkKey={} (market var/cov undefined)",
                    metrics.historyPoints(), benchmarkKey);
        }
        return new HistoryFields(
                metrics.historyPoints(),
                metrics.portRetPct(),
                metrics.niftyRetPct(),
                metrics.dailyVolPct(),
                metrics.beta(),
                metrics.portfolioDailyReturns(),
                metrics.niftyDailyReturns());
    }

    private Map<String, MarketData> fetchBenchmarkAsIndex(String benchmark, LocalDate from, LocalDate to) {
        try {
            HistoricalDataRequest indexReq = HistoricalDataRequest.builder()
                    .symbols(benchmark)
                    .fromDate(from.toString())
                    .toDate(to.toString())
                    .filterType(FilterType.ALL.getValue())
                    .instrumentType(InstrumentType.INDEX.getValue())
                    .isIndexSymbol(true)
                    .continuous(false)
                    .interval(TimeFrame.DAY.getValue())
                    .build();
            return normalizeHistorical(marketDataService.getHistoricalData(indexReq));
        } catch (Exception e) {
            log.warn("Intel hist INDEX benchmark fetch failed: {}", e.getMessage());
            return Map.of();
        }
    }

    private static Map<String, MarketData> normalizeHistorical(Map<String, MarketData> raw) {
        Map<String, MarketData> normalized = new HashMap<>();
        if (raw == null) {
            return normalized;
        }
        for (Map.Entry<String, MarketData> entry : raw.entrySet()) {
            if (entry.getValue() != null) {
                String key = entry.getKey().contains(":")
                        ? entry.getKey().substring(entry.getKey().indexOf(':') + 1)
                        : entry.getKey();
                normalized.put(SymbolResolver.normalize(key), entry.getValue());
            }
        }
        return normalized;
    }

    private static boolean hasHistoricalPoints(MarketData md) {
        return md != null && md.getDataPoints() != null && !md.getDataPoints().isEmpty();
    }

    private void applyBenchmarkSeriesToAliases(Map<String, MarketData> normalized, MarketData series) {
        for (String alias : benchmarkAliasKeys()) {
            if (alias != null && !alias.isBlank()) {
                normalized.put(alias, series);
            }
        }
    }

    private void dropBenchmarkAliases(Map<String, MarketData> normalized) {
        for (String alias : benchmarkAliasKeys()) {
            if (alias != null) {
                normalized.remove(alias);
            }
        }
    }

    private List<String> benchmarkAliasKeys() {
        String configured = benchmarkSymbol();
        String configuredNorm = SymbolResolver.normalize(configured);
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        keys.add(configuredNorm);
        keys.add(configured);
        String upper = configured.toUpperCase(Locale.ROOT);
        if (upper.contains("NIFTY")) {
            keys.add(SymbolResolver.normalize("NIFTY50"));
            keys.add("NIFTY 50");
            keys.add("NIFTY50");
        }
        if (upper.contains("SENSEX") || upper.contains("BSE")) {
            keys.add(SymbolResolver.normalize("SENSEX"));
            keys.add("SENSEX");
            keys.add("BSE SENSEX");
        }
        return new ArrayList<>(keys);
    }

    private static MarketData pickUsableBenchmarkSeries(Map<String, MarketData> bars) {
        if (bars == null || bars.isEmpty()) {
            return null;
        }
        for (MarketData md : bars.values()) {
            if (hasNonZeroCloseVariance(md)) {
                return md;
            }
        }
        return null;
    }

    private static boolean hasNonZeroCloseVariance(MarketData md) {
        if (!hasHistoricalPoints(md)) {
            return false;
        }
        Double first = null;
        for (MarketData.MarketDataPoint p : md.getDataPoints()) {
            if (p == null || p.getOhlcData() == null) {
                continue;
            }
            Double close = p.getOhlcData().getClose();
            if (close == null || !Double.isFinite(close) || close <= 0) {
                continue;
            }
            if (first == null) {
                first = close;
            } else if (Math.abs(close - first) > 1e-9) {
                return true;
            }
        }
        return false;
    }

    private String resolveBenchmarkKey(Map<String, MarketData> normalized) {
        String configured = benchmarkSymbol();
        String configuredNorm = SymbolResolver.normalize(configured);
        List<String> candidates = new ArrayList<>();
        candidates.add(configuredNorm);
        candidates.add(configured);
        String upper = configured.toUpperCase(Locale.ROOT);
        if (upper.contains("NIFTY")) {
            candidates.add(SymbolResolver.normalize("NIFTY50"));
            candidates.add("NIFTY 50");
            candidates.add("NIFTY50");
        }
        if (upper.contains("SENSEX") || upper.contains("BSE")) {
            candidates.add(SymbolResolver.normalize("SENSEX"));
            candidates.add("SENSEX");
            candidates.add("BSE SENSEX");
        }
        for (String candidate : candidates) {
            if (normalized.containsKey(candidate)) {
                return candidate;
            }
        }
        for (String key : normalized.keySet()) {
            if (key == null) {
                continue;
            }
            String ku = key.toUpperCase(Locale.ROOT);
            if (upper.contains("SENSEX") && ku.contains("SENSEX")) {
                return key;
            }
            if (upper.contains("NIFTY") && ku.contains("NIFTY") && ku.contains("50")) {
                return key;
            }
        }
        return configuredNorm;
    }

    private record HistoryFields(
            int historyPoints,
            Double portRetPct,
            Double niftyRetPct,
            Double dailyVolPct,
            Double beta,
            List<Double> portfolioDailyReturns,
            List<Double> niftyDailyReturns) {
        static HistoryFields empty() {
            return new HistoryFields(0, null, null, null, null, null, null);
        }

        static HistoryFields fromCache(CachedIntelligenceHistory c) {
            return new HistoryFields(
                    c.getHistoryPoints(),
                    c.getPortRetPct(),
                    c.getNiftyRetPct(),
                    c.getDailyVolPct(),
                    c.getBeta(),
                    null,
                    null);
        }
    }

    /**
     * Recompute weights and aggregate metrics after what-if mutations.
     */
    public static PortfolioIntelligenceSnapshot finalizeSnapshot(
            String portfolioId,
            List<PortfolioIntelligenceSnapshot.Holding> holdings,
            int historyPoints,
            Double portRetPct,
            Double niftyRetPct,
            Double dailyVolPct,
            Double beta) {
        return finalizeSnapshot(portfolioId, holdings, historyPoints, portRetPct, niftyRetPct,
                dailyVolPct, beta, null, null);
    }

    public static PortfolioIntelligenceSnapshot finalizeSnapshot(
            String portfolioId,
            List<PortfolioIntelligenceSnapshot.Holding> holdings,
            int historyPoints,
            Double portRetPct,
            Double niftyRetPct,
            Double dailyVolPct,
            Double beta,
            List<Double> portfolioDailyReturns,
            List<Double> niftyDailyReturns) {

        double total = holdings.stream().mapToDouble(PortfolioIntelligenceSnapshot.Holding::getValue).sum();
        for (PortfolioIntelligenceSnapshot.Holding h : holdings) {
            double w = total > 0 ? (h.getValue() / total) * 100.0 : 0.0;
            h.setWeightPct(round2(w));
        }

        int holdingsCount = holdings.size();
        Set<String> sectors = new HashSet<>();
        double top1 = 0;
        String top1Symbol = null;
        Map<String, Double> sectorSums = new HashMap<>();
        double liquidValue = 0;

        for (PortfolioIntelligenceSnapshot.Holding h : holdings) {
            if (h.getSector() != null && !h.getSector().isBlank()) {
                sectors.add(h.getSector());
                sectorSums.merge(h.getSector(), h.getWeightPct(), Double::sum);
            }
            if (h.getWeightPct() > top1) {
                top1 = h.getWeightPct();
                top1Symbol = h.getSymbol();
            }
            if (isLiquidCap(h.getMarketCap())) {
                liquidValue += h.getValue();
            }
        }

        String maxSectorName = null;
        double maxSectorPct = 0;
        for (Map.Entry<String, Double> e : sectorSums.entrySet()) {
            if (e.getValue() > maxSectorPct) {
                maxSectorPct = e.getValue();
                maxSectorName = e.getKey();
            }
        }

        double liquidSharePct = total > 0 ? round2((liquidValue / total) * 100.0) : 0.0;

        boolean measuredHist = historyPoints >= HealthScoreConstants.MIN_HISTORY_POINTS;
        Double measuredBeta = measuredHist && beta != null && Double.isFinite(beta) ? beta : null;

        return PortfolioIntelligenceSnapshot.builder()
                .portfolioId(portfolioId)
                .holdings(holdings)
                .totalValue(round2(total))
                .holdingsCount(holdingsCount)
                .distinctSectors(sectors.size())
                .top1Pct(round2(top1))
                .top1Symbol(top1Symbol)
                .maxSectorPct(round2(maxSectorPct))
                .maxSectorName(maxSectorName)
                .liquidSharePct(liquidSharePct)
                .historyPoints(historyPoints)
                .portRetPct(measuredHist ? portRetPct : null)
                .niftyRetPct(measuredHist ? niftyRetPct : null)
                .dailyVolPct(measuredHist ? dailyVolPct : null)
                .beta(measuredBeta)
                .portfolioDailyReturns(portfolioDailyReturns)
                .niftyDailyReturns(niftyDailyReturns)
                .build();
    }

    /**
     * A ticker that is already a symbol does not need another securities search.
     * Point lookups are only for a blank symbol or a raw ISIN the batch missed.
     */
    static boolean needsPointSymbolLookup(String symbol) {
        return symbol == null || symbol.isBlank() || TradingSymbolResolver.looksLikeIsin(symbol);
    }

    private void normalizeEquitySymbolsInPlace(List<EquityModel> equities, long budgetMs) {
        if (equities == null || equities.isEmpty() || tradingSymbolResolver == null) {
            return;
        }
        List<String> isins = equities.stream()
                .filter(e -> e != null)
                .map(e -> {
                    // A real ticker does not need a securities search. That search was a
                    // per-overview 250ms miss and never corrected symbols that were already
                    // tickers.
                    if (!needsPointSymbolLookup(e.getSymbol())) {
                        return null;
                    }
                    if (e.getIsin() != null && !e.getIsin().isBlank()) {
                        return e.getIsin().trim().toUpperCase();
                    }
                    if (TradingSymbolResolver.looksLikeIsin(e.getSymbol())) {
                        return e.getSymbol().trim().toUpperCase();
                    }
                    return null;
                })
                .filter(s -> s != null && !s.isBlank())
                .distinct()
                .collect(Collectors.toList());
        Map<String, String> byIsin = Map.of();
        if (!isins.isEmpty()) {
            try {
                byIsin = CompletableFuture
                        .supplyAsync(() -> tradingSymbolResolver.resolveTradingSymbols(isins))
                        .get(Math.max(1L, budgetMs), TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                log.info("Intel symbol resolve soft-timeout count={} budgetMs={} detail={}",
                        isins.size(), budgetMs, e.getMessage());
            }
            if (byIsin == null) {
                byIsin = Map.of();
            }
        }
        for (EquityModel eq : equities) {
            if (eq == null) {
                continue;
            }
            String isinKey = eq.getIsin() != null && !eq.getIsin().isBlank()
                    ? eq.getIsin().trim().toUpperCase()
                    : (TradingSymbolResolver.looksLikeIsin(eq.getSymbol())
                            ? eq.getSymbol().trim().toUpperCase()
                            : null);
            String resolved = isinKey != null ? byIsin.get(isinKey) : null;
            if ((resolved == null || resolved.isBlank())
                    && isins.isEmpty()
                    && needsPointSymbolLookup(eq.getSymbol())) {
                resolved = tradingSymbolResolver.resolveTradingSymbol(eq.getSymbol(), eq.getIsin());
            }
            if (resolved != null && !resolved.isBlank() && !TradingSymbolResolver.looksLikeIsin(resolved)) {
                eq.setSymbol(resolved);
                if ((eq.getIsin() == null || eq.getIsin().isBlank()) && isinKey != null) {
                    eq.setIsin(isinKey);
                }
            }
        }
    }

    private <T> Map<String, T> awaitMap(
            CompletableFuture<Map<String, T>> future,
            long deadlineMs,
            String portfolioId,
            String kind) {
        long waitMs = Math.max(1L, deadlineMs - System.currentTimeMillis());
        try {
            Map<String, T> loaded = future.get(waitMs, TimeUnit.MILLISECONDS);
            return loaded != null ? loaded : Map.of();
        } catch (java.util.concurrent.TimeoutException e) {
            log.info("Intel {} soft-timeout portfolioId={} waitMs={}", kind, portfolioId, waitMs);
            return Map.of();
        } catch (Exception e) {
            log.info("Intel {} failed portfolioId={} detail={}", kind, portfolioId, e.getMessage());
            return Map.of();
        }
    }

    private static boolean isLiquidCap(String marketCap) {
        if (marketCap == null) {
            return false;
        }
        String u = marketCap.toUpperCase(Locale.ROOT);
        return u.contains("LARGE") || u.contains("MID");
    }

    /**
     * Live MD miss: avg / investment÷qty / importMark / statement currentPrice.
     */
    static double bookPriceFallback(EquityModel eq) {
        if (eq == null) {
            return 0.0;
        }
        if (eq.getCurrentPrice() != null && eq.getCurrentPrice() > 0) {
            return eq.getCurrentPrice();
        }
        if (eq.getCurrentValue() != null
                && eq.getQuantity() != null
                && eq.getQuantity() > 0
                && eq.getCurrentValue() > 0) {
            return eq.getCurrentValue() / eq.getQuantity();
        }
        if (eq.getAvgBuyingPrice() != null && eq.getAvgBuyingPrice() > 0) {
            return eq.getAvgBuyingPrice();
        }
        if (eq.getInvestmentValue() != null
                && eq.getQuantity() != null
                && eq.getQuantity() > 0
                && eq.getInvestmentValue() > 0) {
            return eq.getInvestmentValue() / eq.getQuantity();
        }
        if (eq.getImportMarkPrice() != null && eq.getImportMarkPrice() > 0) {
            return eq.getImportMarkPrice();
        }
        return 0.0;
    }

    private Map<String, com.portfolio.redis.service.PortfolioSectorRedisService.SectorMeta> loadCachedSectors(
            List<String> symbols) {
        if (portfolioSectorRedisService == null || symbols == null || symbols.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, com.portfolio.redis.service.PortfolioSectorRedisService.SectorMeta> hits =
                    portfolioSectorRedisService.getBySymbols(symbols);
            return hits != null ? hits : Map.of();
        } catch (Exception e) {
            log.debug("Intel sector cache lookup failed: {}", e.getMessage());
            return Map.of();
        }
    }

    static String resolveSector(EquityModel eq, SecurityModel sec, String symbol, String priceSource) {
        String isin = eq != null ? eq.getIsin() : null;
        String assetClass = eq != null ? eq.getAssetClass() : null;
        String name = eq != null
                ? firstNonBlank(joinForClassify(eq.getName(), eq.getCompanyName()), eq.getName(), eq.getCompanyName())
                : null;
        // Listed ETF / scheme-MF product only — never force Unlisted before MD/catalog
        // (COST + ISIN used to collapse every stock into Unknown/Unlisted on Sector).
        if (HoldingInstrumentClassifier.looksLikeListedEtfTicker(symbol)
                || HoldingInstrumentClassifier.nameSuggestsEtf(name)) {
            return HoldingInstrumentClassifier.SECTOR_ETF;
        }
        if (HoldingInstrumentClassifier.isMutualFundDematClass(assetClass)
                && !HoldingInstrumentClassifier.nameSuggestsEtf(name)
                && HoldingInstrumentClassifier.isSchemeMfIsin(
                        isin != null && !isin.isBlank() ? isin : symbol)) {
            return HoldingInstrumentClassifier.SECTOR_MUTUAL_FUND;
        }

        String fromEq = usableMeta(eq != null ? eq.getSector() : null);
        if (fromEq != null
                && !HoldingInstrumentClassifier.SECTOR_ETF.equalsIgnoreCase(fromEq)
                && !HoldingInstrumentClassifier.SECTOR_MUTUAL_FUND.equalsIgnoreCase(fromEq)) {
            return fromEq;
        }
        if (sec != null && sec.getMetadata() != null) {
            String fromSec = usableMeta(sec.getMetadata().getSector());
            if (fromSec != null
                    && !HoldingInstrumentClassifier.SECTOR_ETF.equalsIgnoreCase(fromSec)
                    && !HoldingInstrumentClassifier.SECTOR_MUTUAL_FUND.equalsIgnoreCase(fromSec)) {
                return fromSec;
            }
        }
        com.portfolio.model.reference.ListedEquitySectorCatalog.Profile catalog = com.portfolio.model.reference.ListedEquitySectorCatalog
                .find(symbol, isin);
        if (catalog != null && usableMeta(catalog.sector()) != null) {
            return catalog.sector();
        }
        String classified = HoldingInstrumentClassifier.resolveSector(
                fromEq, symbol, isin, priceSource, assetClass, name);
        if (classified != null && !HoldingInstrumentClassifier.isMissingSector(classified)) {
            return classified;
        }
        return "Unknown";
    }

    private static String resolveIndustry(EquityModel eq, SecurityModel sec, String symbol, String priceSource) {
        String isin = eq != null ? eq.getIsin() : null;
        String assetClass = eq != null ? eq.getAssetClass() : null;
        String name = eq != null
                ? firstNonBlank(joinForClassify(eq.getName(), eq.getCompanyName()), eq.getName(), eq.getCompanyName())
                : null;
        if (HoldingInstrumentClassifier.looksLikeListedEtfTicker(symbol)
                || HoldingInstrumentClassifier.nameSuggestsEtf(name)) {
            return HoldingInstrumentClassifier.INDUSTRY_ETF;
        }
        if (HoldingInstrumentClassifier.isMutualFundDematClass(assetClass)
                && !HoldingInstrumentClassifier.nameSuggestsEtf(name)
                && HoldingInstrumentClassifier.isSchemeMfIsin(
                        isin != null && !isin.isBlank() ? isin : symbol)) {
            return HoldingInstrumentClassifier.INDUSTRY_MUTUAL_FUND;
        }

        String fromEq = usableMeta(eq != null ? eq.getIndustry() : null);
        if (fromEq != null
                && !HoldingInstrumentClassifier.INDUSTRY_ETF.equalsIgnoreCase(fromEq)
                && !HoldingInstrumentClassifier.INDUSTRY_MUTUAL_FUND.equalsIgnoreCase(fromEq)) {
            return fromEq;
        }
        if (sec != null && sec.getMetadata() != null) {
            String fromSec = usableMeta(sec.getMetadata().getIndustry());
            if (fromSec != null
                    && !HoldingInstrumentClassifier.INDUSTRY_ETF.equalsIgnoreCase(fromSec)
                    && !HoldingInstrumentClassifier.INDUSTRY_MUTUAL_FUND.equalsIgnoreCase(fromSec)) {
                return fromSec;
            }
        }
        String classified = HoldingInstrumentClassifier.resolveIndustry(
                fromEq, symbol, isin, priceSource, assetClass, name);
        if (classified != null && !HoldingInstrumentClassifier.isMissingSector(classified)) {
            return classified;
        }
        return "Unknown";
    }

    /**
     * Blank, dash, or literal Unknown → treat as missing so security meta can
     * enrich.
     */
    static String usableMeta(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty() || "-".equals(t) || "Unknown".equalsIgnoreCase(t)) {
            return null;
        }
        return t;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    /**
     * Join name fields so ETF/BEES tokens on either side are visible to
     * productClass.
     */
    private static String joinForClassify(String a, String b) {
        String left = a != null ? a.trim() : "";
        String right = b != null ? b.trim() : "";
        if (left.isEmpty()) {
            return right.isEmpty() ? null : right;
        }
        if (right.isEmpty() || left.equalsIgnoreCase(right)) {
            return left;
        }
        return left + " " + right;
    }

    private static String resolveMarketCap(EquityModel eq, SecurityModel sec) {
        if (eq.getMarketCap() != null && !eq.getMarketCap().isBlank()) {
            return normalizeCapLabel(eq.getMarketCap());
        }
        if (sec != null && sec.getMetadata() != null && sec.getMetadata().getMarketCapType() != null) {
            MarketCapType t = sec.getMetadata().getMarketCapType();
            return t.getName();
        }
        return "UNKNOWN";
    }

    private static String normalizeCapLabel(String raw) {
        String u = raw.trim().toUpperCase(Locale.ROOT).replace(' ', '_');
        if (u.contains("LARGE")) {
            return MarketCapType.LARGE_CAP.getName();
        }
        if (u.contains("MID")) {
            return MarketCapType.MID_CAP.getName();
        }
        if (u.contains("SMALL")) {
            return MarketCapType.SMALL_CAP.getName();
        }
        if (u.contains("MICRO")) {
            return MarketCapType.MICRO_CAP.getName();
        }
        return u;
    }

    static double round2(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }
}
