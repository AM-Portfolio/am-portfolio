package com.portfolio.service.calculator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.portfolio.marketdata.model.MutualFundNavMark;
import com.portfolio.marketdata.service.MarketDataService;
import com.portfolio.marketdata.service.MutualFundNavService;
import com.portfolio.marketdata.service.QuoteFreshness;
import com.portfolio.marketdata.service.SessionQuoteService;
import com.portfolio.model.market.MarketData;
import com.portfolio.model.portfolio.EquityHoldings;
import com.portfolio.model.reference.ListedEquitySectorCatalog;
import com.portfolio.model.resolver.TradingSymbolResolver;
import com.portfolio.model.portfolio.HoldingInstrumentClassifier;
import com.portfolio.model.portfolio.SchemeMfDisplayNames;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.redis.service.PortfolioSectorRedisService;
import com.portfolio.redis.session.CashSessionClock;
import com.am.common.amcommondata.service.price.StockPriceMongoService;
import com.am.common.amcommondata.document.price.StockPriceDocument;
import com.am.common.amcommondata.service.marketcap.MarketCapMongoService;
import com.am.common.amcommondata.document.marketcap.MarketCapDocument;

import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;

import org.springframework.lang.Nullable;

import io.micrometer.observation.annotation.Observed;

@Component
@Slf4j
public class PortfolioCalculator {

    private final MarketDataService marketDataService;
    private final SessionQuoteService sessionQuoteService;
    private final MarketCapMongoService marketCapMongoService;
    private final StockPriceMongoService stockPriceMongoService;
    private final MutualFundNavService mutualFundNavService;
    private final PortfolioSectorRedisService portfolioSectorRedisService;
    private final com.portfolio.basket.client.EtfApiClient etfApiClient;
    private final java.util.concurrent.Executor taskExecutor;
    private final CashSessionClock cashSessionClock;

    public PortfolioCalculator(
            MarketDataService marketDataService,
            @Nullable SessionQuoteService sessionQuoteService,
            MarketCapMongoService marketCapMongoService,
            StockPriceMongoService stockPriceMongoService,
            @Nullable MutualFundNavService mutualFundNavService,
            @Nullable PortfolioSectorRedisService portfolioSectorRedisService,
            com.portfolio.basket.client.EtfApiClient etfApiClient,
            @org.springframework.beans.factory.annotation.Qualifier("taskExecutor") java.util.concurrent.Executor taskExecutor,
            @Nullable CashSessionClock cashSessionClock) {
        this.marketDataService = marketDataService;
        this.sessionQuoteService = sessionQuoteService;
        this.marketCapMongoService = marketCapMongoService;
        this.stockPriceMongoService = stockPriceMongoService;
        this.mutualFundNavService = mutualFundNavService;
        this.portfolioSectorRedisService = portfolioSectorRedisService;
        this.etfApiClient = etfApiClient;
        this.taskExecutor = taskExecutor;
        this.cashSessionClock = cashSessionClock;
    }

    /**
     * Stamp sector / industry / productClass without quote enrich.
     * Used for MF/ETF demat rows that skip {@link #enrichHoldings} so X-Ray expand
     * can join product-bucket slices the same way heatmap forces ETF/MF sectors.
     */
    public void classifyInstrumentMeta(List<EquityHoldings> holdings) {
        if (holdings == null || holdings.isEmpty()) {
            return;
        }
        for (EquityHoldings holding : holdings) {
            if (holding == null) {
                continue;
            }
            String symbol = holding.getSymbol();
            String isin = holding.getIsin();
            String assetClass = holding.getAssetClass();
            String name = holding.getName();
            String priceSource = holding.getPriceSource() != null
                    ? holding.getPriceSource()
                    : HoldingInstrumentClassifier.PRICE_COST;
            holding.setSector(HoldingInstrumentClassifier.resolveSector(
                    holding.getSector(), symbol, isin, priceSource, assetClass, name));
            holding.setIndustry(HoldingInstrumentClassifier.resolveIndustry(
                    holding.getIndustry(), symbol, isin, priceSource, assetClass, name));
            holding.setProductClass(HoldingInstrumentClassifier.productClass(
                    assetClass, symbol, isin, priceSource, name));
        }
    }

    /**
     * Enriches equity holdings with real-time market data (price, value, P&L) and
     * market cap info using a 3-Tier Waterfall (Redis -> Mongo -> API).
     */
    @Observed(name = "portfolio.enrich.holdings", contextualName = "enrich-equity-holdings")
    public List<EquityHoldings> enrichHoldings(List<EquityHoldings> equityHoldings) {
        return enrichHoldings(equityHoldings, false);
    }

    public List<EquityHoldings> enrichHoldingsForPublication(List<EquityHoldings> equityHoldings) {
        return enrichHoldings(equityHoldings, true);
    }

    private List<EquityHoldings> enrichHoldings(List<EquityHoldings> equityHoldings, boolean forPublication) {
        log.debug("Enriching {} equity holdings with price, performance, and market cap data",
                equityHoldings != null ? equityHoldings.size() : 0);

        if (equityHoldings == null || equityHoldings.isEmpty()) {
            return equityHoldings;
        }

        // Extract all symbols
        List<String> symbols = quoteSymbols(equityHoldings);

        // 1. Fetch market cap data (MongoDB Cache first, then API)
        Map<String, MarketCapDocument> cachedMarketCap = marketCapMongoService.getBySymbols(symbols);
        List<String> missingMarketCap = symbols.stream()
                .filter(s -> !cachedMarketCap.containsKey(s))
                .collect(Collectors.toList());

        java.util.concurrent.CompletableFuture<Map<String, com.portfolio.marketdata.model.BatchSearchResponse.SecurityMatch>> marketCapFuture = null;
        if (!missingMarketCap.isEmpty()) {
            marketCapFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> marketDataService.getMarketCapData(missingMarketCap), taskExecutor)
                    .completeOnTimeout(Map.of(), 4, java.util.concurrent.TimeUnit.SECONDS)
                    .exceptionally(ex -> {
                        log.error("Market cap fetch failed: {}", ex.getMessage());
                        return Map.of();
                    });

            marketCapFuture.thenAcceptAsync(apiResults -> {
                if (apiResults != null && !apiResults.isEmpty()) {
                    List<MarketCapDocument> docs = apiResults.values().stream()
                            .map(match -> MarketCapDocument.builder()
                                    .symbol(match.getSymbol())
                                    .sector(match.getSector())
                                    .industry(match.getIndustry())
                                    .marketCapType(match.getMarketCapType())
                                    .marketCapValue(
                                            match.getMarketCapValue() != null ? match.getMarketCapValue().doubleValue()
                                                    : null)
                                    .companyName(match.getCompanyName())
                                    .updatedAt(LocalDateTime.now())
                                    .build())
                            .collect(Collectors.toList());
                    marketCapMongoService.saveAll(docs);
                }
            }, taskExecutor);
        }

        // 2+3. Equity quotes and MF NAV in parallel with single bounded 2.0s budget
        // (never 3s + 6s sequential).
        var quotesAndMf = fetchQuotesAndMfParallel(symbols, equityHoldings, "enrich", forPublication);
        final Map<String, MarketData> finalApiDataForEnrich = quotesAndMf.apiData();
        final Map<String, MutualFundNavMark> finalMfMarks = quotesAndMf.mfMarks();

        // Market Cap: do not block holdings first paint (apply when already done)
        Map<String, com.portfolio.marketdata.model.BatchSearchResponse.SecurityMatch> finalMarketCapMapTemp = Map.of();
        if (marketCapFuture != null && marketCapFuture.isDone() && !marketCapFuture.isCompletedExceptionally()) {
            try {
                finalMarketCapMapTemp = marketCapFuture.getNow(Map.of());
            } catch (Exception e) {
                log.debug("Market cap future not ready for holdings paint: {}", e.getMessage());
            }
        }
        final Map<String, com.portfolio.marketdata.model.BatchSearchResponse.SecurityMatch> finalMarketCapMap = finalMarketCapMapTemp;
        final Map<String, StockPriceDocument> batchMongoPrices = loadBatchMongoPrices(equityHoldings);
        final Map<String, PortfolioSectorRedisService.SectorMeta> batchSectors = loadBatchSectors(equityHoldings);
        final Map<String, PortfolioSectorRedisService.SectorMeta> sectorWrites = new java.util.LinkedHashMap<>();

        List<EquityHoldings> result = equityHoldings.stream()
                .map(holding -> enrichHolding(
                        holding, finalApiDataForEnrich, finalMarketCapMap, cachedMarketCap, finalMfMarks,
                        batchMongoPrices, batchSectors, sectorWrites))
                .map(this::applySchemeMfDisplayLabels)
                .collect(Collectors.toList());
        flushSectorWrites(sectorWrites);
        return result;
    }

    /**
     * Re-apply LTP / prevClose from MarketDataService onto an existing holdings
     * structure
     * (cache hit path). Skips market-cap and ETF HTTP so warm path stays fast.
     */
    public List<EquityHoldings> repriceHoldings(List<EquityHoldings> equityHoldings) {
        if (equityHoldings == null || equityHoldings.isEmpty()) {
            return equityHoldings;
        }
        List<String> symbols = quoteSymbols(equityHoldings);
        var quotesAndMf = fetchQuotesAndMfParallel(symbols, equityHoldings, "reprice", false);
        final Map<String, MarketData> finalApiData = quotesAndMf.apiData();
        final Map<String, MutualFundNavMark> finalMfMarks = quotesAndMf.mfMarks();
        final Map<String, StockPriceDocument> batchMongoPrices = loadBatchMongoPrices(equityHoldings);
        final Map<String, PortfolioSectorRedisService.SectorMeta> batchSectors = loadBatchSectors(equityHoldings);
        final Map<String, PortfolioSectorRedisService.SectorMeta> sectorWrites = new java.util.LinkedHashMap<>();
        List<EquityHoldings> result = equityHoldings.stream()
                .map(holding -> enrichHolding(
                        holding, finalApiData, Map.of(), Map.of(), finalMfMarks,
                        batchMongoPrices, batchSectors, sectorWrites))
                .map(this::applySchemeMfDisplayLabels)
                .collect(Collectors.toList());
        flushSectorWrites(sectorWrites);
        return result;
    }

    private void flushSectorWrites(Map<String, PortfolioSectorRedisService.SectorMeta> sectorWrites) {
        if (portfolioSectorRedisService == null || sectorWrites.isEmpty()) {
            return;
        }
        try {
            portfolioSectorRedisService.putAll(sectorWrites);
        } catch (Exception e) {
            log.debug("[Holdings] batch sector redis write failed: {}", e.getMessage());
        }
    }

    private record QuotesAndMf(Map<String, MarketData> apiData, Map<String, MutualFundNavMark> mfMarks) {
    }

    private QuotesAndMf fetchQuotesAndMfParallel(
            List<String> symbols, List<EquityHoldings> equityHoldings, String phase, boolean forPublication) {
        java.util.concurrent.CompletableFuture<Map<String, MarketData>> quotesFuture = java.util.concurrent.CompletableFuture
                .supplyAsync(
                        () -> loadSessionQuotes(symbols), taskExecutor)
                .exceptionally(ex -> {
                    log.warn("[Holdings] {} quote fetch failed: {}", phase, ex.getMessage());
                    return Map.of();
                });
        java.util.concurrent.CompletableFuture<Map<String, MutualFundNavMark>> mfFuture = java.util.concurrent.CompletableFuture
                .supplyAsync(
                        () -> loadMutualFundMarks(equityHoldings, forPublication), taskExecutor)
                .exceptionally(ex -> {
                    log.warn("[Holdings] {} MF NAV fetch failed: {}", phase, ex.getMessage());
                    return Map.of();
                });
        try {
            java.util.concurrent.CompletableFuture.allOf(quotesFuture, mfFuture)
                    .get(10000, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.debug("[Holdings] {} quotes/MF combined await timed out at 10.0s: {}", phase, e.getMessage());
        }
        Map<String, MarketData> apiData = quotesFuture.getNow(Map.of());
        Map<String, MutualFundNavMark> mfMarks = mfFuture.getNow(Map.of());
        return new QuotesAndMf(apiData != null ? apiData : Map.of(), mfMarks != null ? mfMarks : Map.of());
    }

    private Map<String, StockPriceDocument> loadBatchMongoPrices(List<EquityHoldings> equityHoldings) {
        if (stockPriceMongoService == null || equityHoldings == null || equityHoldings.isEmpty()) {
            return Map.of();
        }
        java.util.LinkedHashSet<String> lookup = new java.util.LinkedHashSet<>();
        for (EquityHoldings h : equityHoldings) {
            if (h == null || h.getSymbol() == null || h.getSymbol().isBlank()) {
                continue;
            }
            boolean schemeMf = HoldingInstrumentClassifier.isSchemeMfHolding(
                    h.getAssetClass(), h.getSymbol(), h.getIsin(), h.getName());
            if (schemeMf) {
                continue;
            }
            lookup.add(h.getSymbol());
            String cleaned = cleanSymbol(h.getSymbol());
            if (cleaned != null && !cleaned.isBlank()) {
                lookup.add(cleaned);
            }
        }
        if (lookup.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, StockPriceDocument> docs = stockPriceMongoService.getPrices(new ArrayList<>(lookup));
            return docs != null ? docs : Map.of();
        } catch (Exception e) {
            log.debug("[Holdings] Batch Mongo price lookup failed: {}", e.getMessage());
            return Map.of();
        }
    }

    private Map<String, PortfolioSectorRedisService.SectorMeta> loadBatchSectors(List<EquityHoldings> equityHoldings) {
        if (portfolioSectorRedisService == null || equityHoldings == null || equityHoldings.isEmpty()) {
            return Map.of();
        }
        java.util.LinkedHashSet<String> missing = new java.util.LinkedHashSet<>();
        for (EquityHoldings h : equityHoldings) {
            if (h != null && h.getSymbol() != null && !h.getSymbol().isBlank()
                    && HoldingInstrumentClassifier.isMissingSector(h.getSector())) {
                missing.add(h.getSymbol());
            }
        }
        if (missing.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, PortfolioSectorRedisService.SectorMeta> hits = portfolioSectorRedisService
                    .getBySymbols(new ArrayList<>(missing));
            return hits != null ? hits : Map.of();
        } catch (Exception e) {
            log.debug("[Holdings] Batch sector redis read failed: {}", e.getMessage());
            return Map.of();
        }
    }

    private Map<String, MarketData> loadSessionQuotes(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return Map.of();
        }
        try {
            if (sessionQuoteService != null) {
                return sessionQuoteService.getQuotes(symbols);
            }
            boolean cashOpen = isCashOpen();
            return marketDataService.getMarketData(symbols, !cashOpen, QuoteFreshness.NORMAL);
        } catch (Exception e) {
            log.error("Session quote fetch failed: {}", e.getMessage());
            return Map.of();
        }
    }

    private Map<String, MutualFundNavMark> loadMutualFundMarks(List<EquityHoldings> equityHoldings,
            boolean forPublication) {
        if (mutualFundNavService == null || equityHoldings == null || equityHoldings.isEmpty()) {
            return Map.of();
        }
        List<String> isins = new ArrayList<>();
        for (EquityHoldings h : equityHoldings) {
            if (h == null) {
                continue;
            }
            String isin = h.getIsin();
            String symbol = h.getSymbol();
            if (HoldingInstrumentClassifier.isSchemeMfHolding(
                    h.getAssetClass(), symbol, isin, h.getName())) {
                String key = firstNonBlank(isin, symbol);
                if (key != null) {
                    isins.add(key);
                }
            }
        }
        if (isins.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, MutualFundNavMark> marks = forPublication
                    ? mutualFundNavService.getMarksForPublication(isins) : mutualFundNavService.getMarks(isins);
            return marks != null ? marks : Map.of();
        } catch (Exception e) {
            log.warn("[Holdings] MF NAV fetch failed: {}", e.getMessage());
            return Map.of();
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return null;
    }

    /**
     * Listed tickers only. Skip ISIN-shaped symbols and scheme-MF rows (book key /
     * display
     * label must not hit equity OHLC).
     */
    private static List<String> quoteSymbols(List<EquityHoldings> equityHoldings) {
        return equityHoldings.stream()
                .filter(h -> h.getSymbol() != null)
                .filter(h -> !h.getSymbol().endsWith("-F"))
                .filter(h -> !isNonQuotedAssetClass(h.getAssetClass()))
                .filter(h -> !TradingSymbolResolver.looksLikeIsin(h.getSymbol()))
                .filter(h -> !HoldingInstrumentClassifier.mustKeepIsinBookKey(
                        h.getAssetClass(), h.getSymbol(), h.getIsin(), h.getName()))
                .map(EquityHoldings::getSymbol)
                .distinct()
                .collect(Collectors.toList());
    }

    private static boolean isNonQuotedAssetClass(String assetClass) {
        if (assetClass == null || assetClass.isBlank()) {
            return false;
        }
        String norm = assetClass.trim().toUpperCase(java.util.Locale.ROOT);
        return "DEBT".equals(norm) || "FIXED_INCOME".equals(norm) || "BOND".equals(norm)
                || "CASH".equals(norm) || "NPS".equals(norm)
                || "MUTUAL_FUND_FOLIO".equals(norm);
    }

    /**
     * Read-path only: human Symbol/Company for scheme MF. Keeps {@code isin} as
     * identity;
     * does not change Mongo book keys. Broker-clean first; optional catalog
     * schemeName unused
     * in this slice.
     */
    private EquityHoldings applySchemeMfDisplayLabels(EquityHoldings holding) {
        if (holding == null) {
            return holding;
        }
        if (!HoldingInstrumentClassifier.mustKeepIsinBookKey(
                holding.getAssetClass(), holding.getSymbol(), holding.getIsin(), holding.getName())) {
            return holding;
        }
        String isinKey = holding.getIsin() != null && !holding.getIsin().isBlank()
                ? holding.getIsin().trim().toUpperCase()
                : (TradingSymbolResolver.looksLikeIsin(holding.getSymbol())
                        ? holding.getSymbol().trim().toUpperCase()
                        : null);
        if (isinKey == null) {
            return holding;
        }
        // Prefer existing isin field for identity even after symbol becomes a display
        // label.
        if (holding.getIsin() == null || holding.getIsin().isBlank()) {
            holding.setIsin(isinKey);
        }
        String brokerName = holding.getName();
        String displayName = SchemeMfDisplayNames.resolveDisplayName(null, brokerName, isinKey);
        String displaySymbol = SchemeMfDisplayNames.resolveDisplaySymbol(null, brokerName, isinKey);
        if (displayName != null) {
            holding.setName(displayName);
        }
        if (displaySymbol != null) {
            holding.setSymbol(displaySymbol);
        }
        return holding;
    }

    private EquityHoldings enrichHolding(EquityHoldings holding,
            Map<String, MarketData> marketDataMap,
            Map<String, com.portfolio.marketdata.model.BatchSearchResponse.SecurityMatch> marketCapMap,
            Map<String, MarketCapDocument> cachedMarketCap,
            Map<String, MutualFundNavMark> mfMarks,
            Map<String, StockPriceDocument> batchMongoPrices,
            Map<String, PortfolioSectorRedisService.SectorMeta> batchSectors,
            Map<String, PortfolioSectorRedisService.SectorMeta> sectorWrites) {

        String symbol = holding.getSymbol();
        if (symbol == null)
            return holding;

        // Shared Redis sector (pre-fetched in batch) before Mongo/API market-cap
        if (batchSectors != null && !batchSectors.isEmpty()
                && HoldingInstrumentClassifier.isMissingSector(holding.getSector())) {
            PortfolioSectorRedisService.SectorMeta meta = batchSectors.get(symbol);
            if (meta == null) {
                meta = batchSectors.get(symbol.toUpperCase(Locale.ROOT));
            }
            if (meta != null) {
                if (!HoldingInstrumentClassifier.isMissingSector(meta.sector())) {
                    holding.setSector(meta.sector());
                }
                if (!HoldingInstrumentClassifier.isMissingSector(meta.industry())) {
                    holding.setIndustry(meta.industry());
                }
                if (meta.marketCapType() != null) {
                    holding.setMarketCapCategory(meta.marketCapType());
                    if (holding.getMarketCap() == null) {
                        holding.setMarketCap(meta.marketCapType());
                    }
                }
                if (meta.marketCapValue() != null) {
                    holding.setMarketCapValue(meta.marketCapValue());
                }
                if (meta.companyName() != null && (holding.getName() == null || holding.getName().isBlank())) {
                    holding.setName(meta.companyName());
                }
            }
        }

        // Enrich with market cap data
        if (cachedMarketCap != null && cachedMarketCap.containsKey(symbol)) {
            var cache = cachedMarketCap.get(symbol);
            if (cache.getMarketCapValue() != null) {
                holding.setMarketCapValue(cache.getMarketCapValue());
            }
            if (cache.getMarketCapType() != null) {
                holding.setMarketCapCategory(cache.getMarketCapType());
                if (holding.getMarketCap() == null) {
                    holding.setMarketCap(cache.getMarketCapType());
                }
            }
            if (cache.getCompanyName() != null) {
                holding.setName(cache.getCompanyName());
            }
            if (!HoldingInstrumentClassifier.isMissingSector(cache.getSector())) {
                holding.setSector(cache.getSector());
            }
            if (!HoldingInstrumentClassifier.isMissingSector(cache.getIndustry())) {
                holding.setIndustry(cache.getIndustry());
            }
        } else if (marketCapMap != null && marketCapMap.containsKey(symbol)) {
            var match = marketCapMap.get(symbol);
            if (match.getMarketCapValue() != null) {
                holding.setMarketCapValue(match.getMarketCapValue().doubleValue());
            }
            if (match.getMarketCapType() != null) {
                holding.setMarketCapCategory(match.getMarketCapType());
                if (holding.getMarketCap() == null) {
                    holding.setMarketCap(match.getMarketCapType());
                }
            }
            if (match.getCompanyName() != null) {
                holding.setName(match.getCompanyName());
            }
            if (!HoldingInstrumentClassifier.isMissingSector(match.getSector())) {
                holding.setSector(match.getSector());
            }
            if (!HoldingInstrumentClassifier.isMissingSector(match.getIndustry())) {
                holding.setIndustry(match.getIndustry());
            }
        }

        Double currentPrice = null;
        Double previousClosePrice = null;
        String priceSource = null;
        // Durable import mark (not live LTP) — survives enrich overwrite of
        // currentPrice.
        Double importMarkPrice = holding.getImportMarkPrice() != null && holding.getImportMarkPrice() > 0
                ? holding.getImportMarkPrice()
                : null;

        boolean schemeMf = HoldingInstrumentClassifier.isSchemeMfHolding(
                holding.getAssetClass(), symbol, holding.getIsin(), holding.getName());

        // Scheme MF: NAV + prior NAV (never equity LTP / Kafka stock_prices_cache)
        if (schemeMf && mfMarks != null && !mfMarks.isEmpty()) {
            MutualFundNavMark navMark = resolveMfMark(mfMarks, holding.getIsin(), symbol);
            if (navMark != null && navMark.nav() > 0) {
                currentPrice = navMark.nav();
                priceSource = HoldingInstrumentClassifier.PRICE_NAV;
                if (navMark.previousNav() != null && navMark.previousNav() > 0) {
                    previousClosePrice = navMark.previousNav();
                }
                if (navMark.schemeName() != null && !navMark.schemeName().isBlank()
                        && (holding.getName() == null || holding.getName().isBlank())) {
                    holding.setName(navMark.schemeName());
                }
                if (navMark.navDate() != null) {
                    holding.setPriceAsOf(navMark.navDate().atStartOfDay());
                }
            }
        }

        if (schemeMf && currentPrice == null && HoldingInstrumentClassifier.PRICE_NAV.equals(holding.getPriceSource())
                && holding.getCurrentPrice() != null && holding.getCurrentPrice() > 0) {
            currentPrice = holding.getCurrentPrice();
            priceSource = HoldingInstrumentClassifier.PRICE_NAV;
        }

        // Equity / listed ETF waterfall (skip when scheme MF already marked)
        if (!schemeMf && marketDataMap != null) {
            MarketData apiItem = marketDataMap.get(symbol);
            if (apiItem == null) {
                String cleaned = cleanSymbol(symbol);
                apiItem = marketDataMap.get(cleaned);
            }

            if (apiItem != null) {
                Double lastPrice = apiItem.getLastPrice();
                if (lastPrice != null && lastPrice > 0) {
                    currentPrice = lastPrice;
                    priceSource = HoldingInstrumentClassifier.PRICE_LIVE;
                } else if (apiItem.getOhlc() != null && apiItem.getOhlc().getClose() > 0) {
                    currentPrice = apiItem.getOhlc().getClose();
                    priceSource = HoldingInstrumentClassifier.PRICE_LIVE;
                }

                Double prevClose = apiItem.getPreviousClose();
                if (prevClose != null && prevClose > 0) {
                    if (!isCashOpen() && MarketDataService.needsPriorSessionClose(apiItem)) {
                        log.warn(
                                "[Holdings] {} excluded from Today's P&L — collapsed last≈prev after hours (repair miss).",
                                symbol);
                    } else {
                        previousClosePrice = prevClose;
                    }
                } else {
                    log.warn(
                            "[Holdings] {} excluded from Today's P&L — no previousClose (OHLC open is not a day baseline).",
                            symbol);
                }

                if (apiItem.getTimestamp() != null) {
                    holding.setPriceAsOf(
                            LocalDateTime.ofInstant(apiItem.getTimestamp(), java.time.ZoneId.of("Asia/Kolkata")));
                }
            }
        }

        // Equity: Mongo stock_prices_cache (pre-fetched in batch) — after hours prefer
        // complete last+prev when distinct
        if (!schemeMf && batchMongoPrices != null && !batchMongoPrices.isEmpty() && symbol != null) {
            StockPriceDocument priceDoc = batchMongoPrices.get(symbol);
            if (priceDoc == null) {
                priceDoc = batchMongoPrices.get(cleanSymbol(symbol));
            }
            if (priceDoc != null) {
                Double mongoLast = priceDoc.getLastPrice() != null && priceDoc.getLastPrice() > 0
                        ? priceDoc.getLastPrice()
                        : null;
                Double mongoPrev = priceDoc.getPreviousClose() != null && priceDoc.getPreviousClose() > 0
                        ? priceDoc.getPreviousClose()
                        : null;
                boolean mongoComplete = mongoLast != null && mongoPrev != null
                        && MarketDataService.isDistinctPrior(mongoPrev, mongoLast)
                        && (isCashOpen() || MarketDataService.isUsableAfterHoursMongoDoc(priceDoc));
                if (!isCashOpen() && mongoComplete) {
                    currentPrice = mongoLast;
                    previousClosePrice = mongoPrev;
                    priceSource = HoldingInstrumentClassifier.PRICE_LAST;
                } else {
                    if (currentPrice == null && mongoLast != null) {
                        currentPrice = mongoLast;
                        priceSource = HoldingInstrumentClassifier.PRICE_LAST;
                    }
                    if (previousClosePrice == null && mongoPrev != null) {
                        if (!isCashOpen() && currentPrice != null
                                && !MarketDataService.isDistinctPrior(mongoPrev, currentPrice)) {
                            log.warn("[Holdings] {} Mongo previousClose still collapsed after hours — omit day P&L.",
                                    symbol);
                        } else {
                            previousClosePrice = mongoPrev;
                        }
                    }
                }
            }
        }

        // Fallback Tier 3: cost basis, then durable import/statement mark (never invent
        // Invested).
        if (currentPrice == null) {
            if (holding.getAverageBuyingPrice() != null && holding.getAverageBuyingPrice() > 0) {
                currentPrice = holding.getAverageBuyingPrice();
                priceSource = HoldingInstrumentClassifier.PRICE_COST;
            } else if (holding.getInvestmentCost() != null && holding.getQuantity() != null
                    && holding.getQuantity() > 0) {
                currentPrice = holding.getInvestmentCost() / holding.getQuantity();
                priceSource = HoldingInstrumentClassifier.PRICE_COST;
            } else if (importMarkPrice != null && importMarkPrice > 0) {
                currentPrice = importMarkPrice;
                priceSource = HoldingInstrumentClassifier.PRICE_COST;
            } else if (holding.getCurrentPrice() != null && holding.getCurrentPrice() > 0) {
                currentPrice = holding.getCurrentPrice();
                priceSource = HoldingInstrumentClassifier.PRICE_COST;
            }
        }

        holding.setPriceSource(priceSource);
        String isin = holding.getIsin();
        String assetClass = holding.getAssetClass();
        String name = holding.getName();
        holding.setSector(HoldingInstrumentClassifier.resolveSector(
                holding.getSector(), symbol, isin, priceSource, assetClass, name));
        holding.setIndustry(HoldingInstrumentClassifier.resolveIndustry(
                holding.getIndustry(), symbol, isin, priceSource, assetClass, name));
        holding.setProductClass(HoldingInstrumentClassifier.productClass(
                assetClass, symbol, isin, priceSource, name));

        if (currentPrice != null) {
            holding.setCurrentPrice(HoldingInstrumentClassifier.PRICE_NAV.equals(priceSource)
                    ? currentPrice : round(currentPrice));

            if (holding.getQuantity() != null) {
                double currentValue = currentPrice * holding.getQuantity();
                holding.setCurrentValue(round(currentValue));

                // Real cost only — never invent Invested/Return from mark (mail/CAS).
                Double investmentCost = holding.getInvestmentCost();
                Double averageBuyingPrice = holding.getAverageBuyingPrice();
                if ((investmentCost == null || investmentCost <= 0)
                        && averageBuyingPrice != null && averageBuyingPrice > 0
                        && holding.getQuantity() > 0) {
                    investmentCost = averageBuyingPrice * holding.getQuantity();
                    holding.setInvestmentCost(investmentCost);
                }
                if (investmentCost != null && investmentCost > 0) {
                    double gainLoss = currentValue - investmentCost;
                    double gainLossPct = (gainLoss / investmentCost) * 100;
                    holding.setGainLoss(round(gainLoss));
                    holding.setGainLossPercentage(round(gainLossPct));
                } else {
                    // Missing cost: leave investmentCost / overall P&L null (UI dashes or hides).
                    // importMarkPrice is for market value only, not overall P&L vs Invested.
                    holding.setGainLoss(null);
                    holding.setGainLossPercentage(null);
                }

                // Calculate Day's Gain/Loss (if previous close available)
                if (previousClosePrice != null && previousClosePrice > 0
                        && !HoldingInstrumentClassifier.PRICE_COST.equals(priceSource)) {
                    double previousValue = previousClosePrice * holding.getQuantity();
                    double dayGainLoss = currentValue - previousValue;
                    double dayGainLossPct = previousValue > 0 ? (dayGainLoss / previousValue) * 100 : 0.0;
                    holding.setTodayGainLoss(round(dayGainLoss));
                    holding.setTodayGainLossPercentage(round(dayGainLossPct));

                    // Price change pct
                    double priceChange = currentPrice - previousClosePrice;
                    double priceChangePct = (priceChange / previousClosePrice) * 100;
                    holding.setPercentageChange(round(priceChangePct));
                } else {
                    log.warn("[Holdings] {} excluded from Today's P&L — no previousClosePrice.", holding.getSymbol());
                    holding.setTodayGainLoss(null);
                    holding.setTodayGainLossPercentage(null);
                    holding.setPercentageChange(null);
                }
            }
        }

        if (HoldingInstrumentClassifier.isMissingSector(holding.getSector())) {
            ListedEquitySectorCatalog.Profile profile = ListedEquitySectorCatalog.find(
                    holding.getSymbol(), holding.getIsin());
            if (profile != null && !HoldingInstrumentClassifier.isMissingSector(profile.sector())) {
                holding.setSector(profile.sector());
                if (HoldingInstrumentClassifier.isMissingSector(holding.getIndustry())
                        && profile.industry() != null) {
                    holding.setIndustry(profile.industry());
                }
            }
        }

        if (portfolioSectorRedisService != null
                && !HoldingInstrumentClassifier.isMissingSector(holding.getSector())) {
            sectorWrites.put(
                    symbol,
                    new PortfolioSectorRedisService.SectorMeta(
                            symbol,
                            holding.getSector(),
                            holding.getIndustry(),
                            holding.getMarketCapCategory() != null
                                    ? holding.getMarketCapCategory()
                                    : holding.getMarketCap(),
                            holding.getMarketCapValue(),
                            holding.getName()));
        }

        return holding;
    }

    /**
     * Sum real cost basis only. Rows without known invested amount contribute 0
     * (mail/CAS) so overview Invested stays null/0 instead of Balance==Invested.
     */
    public static double sumInvestmentBasis(List<EquityHoldings> holdings) {
        if (holdings == null || holdings.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        for (EquityHoldings h : holdings) {
            if (h.getInvestmentCost() != null && h.getInvestmentCost() > 0) {
                sum += h.getInvestmentCost();
            }
        }
        return sum;
    }

    /** Book has cost when any qty&gt;0 row carries a real investmentCost. */
    public static boolean bookCostBasisKnown(List<EquityHoldings> bookHoldings) {
        return sumInvestmentBasis(bookHoldings) > 0;
    }

    /**
     * All-scope completeness: every non-empty broker book in {@code portfolios}
     * must be cost-known.
     * Empty books (no qty&gt;0 holdings) are skipped. No non-empty books →
     * incomplete.
     */
    public static boolean aggregateCostBasisComplete(
            List<com.am.common.amcommondata.model.PortfolioModelV1> portfolios,
            List<EquityHoldings> allHoldings) {
        if (portfolios == null || portfolios.isEmpty()) {
            return false;
        }
        Map<String, List<EquityHoldings>> byBook = (allHoldings == null ? List.<EquityHoldings>of() : allHoldings)
                .stream()
                .filter(h -> h.getPortfolioId() != null && !h.getPortfolioId().isBlank())
                .collect(Collectors.groupingBy(EquityHoldings::getPortfolioId));

        boolean anyNonEmpty = false;
        for (com.am.common.amcommondata.model.PortfolioModelV1 book : portfolios) {
            if (book == null || book.getId() == null) {
                continue;
            }
            if (!com.am.common.amcommondata.model.enums.PortfolioKind.isBroker(book.getPortfolioKind())) {
                continue;
            }
            String id = book.getId().toString();
            List<EquityHoldings> rows = byBook.getOrDefault(id, List.of());
            boolean nonEmpty = rows.stream()
                    .anyMatch(h -> h.getQuantity() != null && h.getQuantity() > 0);
            if (!nonEmpty) {
                continue;
            }
            anyNonEmpty = true;
            if (!bookCostBasisKnown(rows)) {
                return false;
            }
        }
        return anyNonEmpty;
    }

    /**
     * Null invested + overall return when cost is incomplete for the summary scope.
     */
    public static void applyCostBasisCompleteness(
            PortfolioSummaryV1 summary, boolean costBasisComplete) {
        if (summary == null) {
            return;
        }
        summary.setCostBasisComplete(costBasisComplete);
        if (costBasisComplete) {
            return;
        }
        summary.setInvestmentValue(null);
        summary.setTotalGainLoss(null);
        summary.setTotalGainLossPercentage(null);
    }

    public PortfolioSummaryV1 calculateSummary(List<EquityHoldings> enrichedHoldings, double totalInvestmentValue) {
        double currentValue = enrichedHoldings.stream()
                .mapToDouble(h -> {
                    if (h.getCurrentPrice() != null && h.getCurrentPrice() > 0
                            && h.getQuantity() != null && h.getQuantity() > 0) {
                        return h.getCurrentPrice() * h.getQuantity();
                    }
                    if (h.getCurrentValue() != null && h.getCurrentValue() > 0) {
                        return h.getCurrentValue();
                    }
                    if (h.getInvestmentCost() != null && h.getInvestmentCost() > 0) {
                        return h.getInvestmentCost();
                    }
                    return 0.0;
                })
                .sum();

        if (currentValue == 0.0 && totalInvestmentValue > 0) {
            currentValue = totalInvestmentValue;
        }

        // When cost basis is unknown, prefer sum of per-holding gainLoss (import-mark /
        // cost)
        // instead of treating invested=0 as "entire market value is profit".
        Double totalGainLoss;
        Double totalGainLossPct;
        if (totalInvestmentValue > 0) {
            double gain = currentValue - totalInvestmentValue;
            totalGainLoss = round(gain);
            totalGainLossPct = round((gain / totalInvestmentValue) * 100);
        } else {
            boolean anyOverall = enrichedHoldings.stream().anyMatch(h -> h.getGainLoss() != null);
            if (anyOverall) {
                double gainSum = enrichedHoldings.stream()
                        .filter(h -> h.getGainLoss() != null)
                        .mapToDouble(EquityHoldings::getGainLoss)
                        .sum();
                double baseline = currentValue - gainSum;
                totalGainLoss = round(gainSum);
                totalGainLossPct = baseline > 0 ? round((gainSum / baseline) * 100) : null;
            } else {
                totalGainLoss = null;
                totalGainLossPct = null;
            }
        }

        // Missing baselines must stay null — never collapse to 0.0 (looks like a flat
        // session).
        boolean anyDayBaseline = enrichedHoldings.stream().anyMatch(h -> h.getTodayGainLoss() != null);
        Double todayGainLoss = null;
        Double todayGainLossPct = null;
        if (anyDayBaseline) {
            double daySum = enrichedHoldings.stream()
                    .filter(h -> h.getTodayGainLoss() != null)
                    .mapToDouble(EquityHoldings::getTodayGainLoss)
                    .sum();
            // After hours, last≈prev quotes often sum to ~0 — treat as missing so overview
            // can
            // freeze day P&L from LTP mark vs prior session (not a fake flat day).
            if (!isCashOpen() && Math.abs(daySum) < 0.005) {
                todayGainLoss = null;
                todayGainLossPct = null;
            } else {
                double previousValue = currentValue - daySum;
                todayGainLoss = round(daySum);
                todayGainLossPct = previousValue > 0 ? round((daySum / previousValue) * 100) : 0.0;
            }
        }

        int gainers = count(enrichedHoldings, false, true);
        int losers = count(enrichedHoldings, false, false);
        int todayGainers = count(enrichedHoldings, true, true);
        int todayLosers = count(enrichedHoldings, true, false);

        return PortfolioSummaryV1.builder()
                .investmentValue(totalInvestmentValue > 0 ? round(totalInvestmentValue) : null)
                .currentValue(round(currentValue))
                .totalGainLoss(totalGainLoss)
                .totalGainLossPercentage(totalGainLossPct)
                .todayGainLoss(todayGainLoss)
                .todayGainLossPercentage(todayGainLossPct)
                .totalAssets((int) enrichedHoldings.stream().filter(h -> h.getQuantity() != null && h.getQuantity() > 0)
                        .count())
                .gainersCount(gainers)
                .losersCount(losers)
                .todayGainersCount(todayGainers)
                .todayLosersCount(todayLosers)
                .lastUpdated(LocalDateTime.now())
                .marketCapHoldings(groupMarketCap(enrichedHoldings))
                .sectorialHoldings(groupSector(enrichedHoldings))
                .build();
    }

    private boolean isCashOpen() {
        if (cashSessionClock != null) {
            return cashSessionClock.isCashOpen();
        }
        // Unknown clock: use IST cash hours — never assume open (weekend would fake day
        // P&L ≈ 0).
        return com.portfolio.service.portfolio.PortfolioHoldingsService.isCashOpenIst(
                LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata")));
    }

    public void calculateWeights(List<EquityHoldings> holdings) {
        double totalValue = holdings.stream()
                .filter(h -> h.getCurrentValue() != null)
                .mapToDouble(EquityHoldings::getCurrentValue)
                .sum();

        if (totalValue > 0) {
            holdings.forEach(h -> {
                if (h.getCurrentValue() != null) {
                    h.setWeightInPortfolio(round((h.getCurrentValue() / totalValue) * 100));
                }
            });
        }
    }

    private int count(List<EquityHoldings> holdings, boolean today, boolean gainers) {
        return (int) holdings.stream().filter(h -> {
            Double val = today ? h.getTodayGainLoss() : h.getGainLoss();
            if (val == null)
                return false;
            return gainers ? val > 0 : val < 0;
        }).count();
    }

    private Map<String, List<EquityHoldings>> groupSector(List<EquityHoldings> holdings) {
        return holdings.stream()
                .collect(Collectors.groupingBy(e -> {
                    String sector = e.getSector();
                    return (sector != null && !sector.trim().isEmpty()) ? sector : "-";
                }));
    }

    private Map<String, List<EquityHoldings>> groupMarketCap(List<EquityHoldings> holdings) {
        return holdings.stream()
                .collect(Collectors.groupingBy(e -> {
                    String mc = e.getMarketCap();
                    return (mc != null && !mc.trim().isEmpty()) ? mc : "UNKNOWN";
                }));
    }

    private Double round(Double value) {
        if (value == null || Double.isNaN(value) || Double.isInfinite(value)) {
            return null;
        }
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /** Request-path ETF hint only — never blocks on funds HTTP search. */
    static boolean looksLikeEtf(String symbol) {
        return HoldingInstrumentClassifier.looksLikeEtfSymbol(symbol)
                || HoldingInstrumentClassifier.looksLikeEtfOrScheme(symbol, null);
    }

    private static MutualFundNavMark resolveMfMark(
            Map<String, MutualFundNavMark> mfMarks, String isin, String symbol) {
        if (mfMarks == null || mfMarks.isEmpty()) {
            return null;
        }
        if (isin != null && !isin.isBlank()) {
            MutualFundNavMark byIsin = mfMarks.get(isin.toUpperCase(Locale.ROOT));
            if (byIsin != null) {
                return byIsin;
            }
        }
        if (symbol != null && !symbol.isBlank()) {
            return mfMarks.get(symbol.toUpperCase(Locale.ROOT));
        }
        return null;
    }

    private String cleanSymbol(String symbol) {
        if (symbol == null || symbol.isEmpty()) {
            return symbol;
        }
        int colonIndex = symbol.indexOf(':');
        String cleaned = symbol;
        if (colonIndex > 0 && colonIndex < symbol.length() - 1) {
            cleaned = symbol.substring(colonIndex + 1);
        }
        return com.portfolio.model.util.SymbolResolver.normalize(cleaned);
    }
}
