package com.portfolio.service.calculator;

import com.portfolio.marketdata.model.BatchSearchResponse;
import com.portfolio.marketdata.service.MarketDataService;
import com.portfolio.model.market.MarketData;
import com.portfolio.model.market.OhlcData;
import com.portfolio.model.portfolio.EquityHoldings;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.model.cache.StockPriceCache;
import com.am.common.amcommondata.service.marketcap.MarketCapMongoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import com.am.common.amcommondata.service.price.StockPriceMongoService;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioCalculatorTest {

    @Mock
    private MarketDataService marketDataService;

    @Mock
    private MarketCapMongoService marketCapMongoService;

    @Mock
    private StockPriceMongoService stockPriceMongoService;

    @Mock
    private com.portfolio.basket.client.EtfApiClient etfApiClient;

    private PortfolioCalculator portfolioCalculator;

    private EquityHoldings holding;
    private MarketData marketData;

    @BeforeEach
    void setUp() {
        portfolioCalculator = new PortfolioCalculator(
                marketDataService, null, marketCapMongoService, stockPriceMongoService, null, null, etfApiClient, Runnable::run, null);
        holding = new EquityHoldings();
        holding.setSymbol("TCS");
        holding.setQuantity(10.0);
        holding.setAverageBuyingPrice(3000.0);
        holding.setInvestmentCost(30000.0);

        marketData = MarketData.builder()
                .symbol("TCS")
                .lastPrice(3300.0)
                .ohlc(OhlcData.builder().open(3200.0).close(3250.0).build())
                .instrumentToken(12345L)
                .build();
    }

    @Test
    void enrichHoldings_Success() {
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("TCS", marketData));
        
        BatchSearchResponse.SecurityMatch match = new BatchSearchResponse.SecurityMatch();
        match.setMarketCapValue(100000000000L);
        match.setMarketCapType("Large Cap");
        when(marketDataService.getMarketCapData(anyList())).thenReturn(Map.of("TCS", match));

        List<EquityHoldings> results = portfolioCalculator.enrichHoldings(List.of(holding));

        assertEquals(1, results.size());
        EquityHoldings enriched = results.get(0);
        assertEquals(3300.0, enriched.getCurrentPrice());
        assertEquals(33000.0, enriched.getCurrentValue());
        assertEquals(3000.0, enriched.getGainLoss());
        assertEquals(10.0, enriched.getGainLossPercentage());
        assertEquals("Large Cap", enriched.getMarketCapCategory());
    }

    @Test
    void enrichHoldings_FallbackToMongo() {
        com.portfolio.model.market.MarketData apiData = new com.portfolio.model.market.MarketData();
        apiData.setSymbol("TCS");
        apiData.setLastPrice(3100.0);
        
        lenient().when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("TCS", apiData));
        lenient().when(marketDataService.getMarketCapData(anyList())).thenReturn(Collections.emptyMap());
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Collections.emptyMap());

        List<EquityHoldings> results = portfolioCalculator.enrichHoldings(List.of(holding));

        assertEquals(3100.0, results.get(0).getCurrentPrice());
    }

    @Test
    void enrichHoldings_CostBasisFallback() {
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Collections.emptyMap());
        when(marketDataService.getMarketCapData(anyList())).thenReturn(Collections.emptyMap());
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        List<EquityHoldings> results = portfolioCalculator.enrichHoldings(List.of(holding));

        // 3-Tier fallback: falls back to averageBuyingPrice (3000.0) to prevent -100% dip
        assertEquals(3000.0, results.get(0).getCurrentPrice());
        assertEquals(30000.0, results.get(0).getCurrentValue());
        assertEquals(0.0, results.get(0).getGainLoss());
        assertEquals(com.portfolio.model.portfolio.HoldingInstrumentClassifier.PRICE_COST, results.get(0).getPriceSource());
    }

    @Test
    void enrichHoldings_schemeMfUsesNavForDayPercent() {
        com.portfolio.marketdata.service.MutualFundNavService navService =
                org.mockito.Mockito.mock(com.portfolio.marketdata.service.MutualFundNavService.class);
        portfolioCalculator = new PortfolioCalculator(
                marketDataService, null, marketCapMongoService, stockPriceMongoService, navService, null, etfApiClient, Runnable::run, null);

        EquityHoldings mf = new EquityHoldings();
        mf.setSymbol("INF277KA1976");
        mf.setIsin("INF277KA1976");
        mf.setQuantity(10.0);
        mf.setAverageBuyingPrice(40.0);
        mf.setInvestmentCost(400.0);
        when(navService.getMarks(anyList())).thenReturn(Map.of(
                "INF277KA1976",
                new com.portfolio.marketdata.model.MutualFundNavMark(
                        "INF277KA1976", "Test Scheme", 41.0, 40.0, java.time.LocalDate.of(2026, 11, 27))));
        lenient().when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Collections.emptyMap());
        lenient().when(marketDataService.getMarketCapData(anyList())).thenReturn(Collections.emptyMap());
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        EquityHoldings enriched = portfolioCalculator.enrichHoldings(List.of(mf)).get(0);
        assertEquals(41.0, enriched.getCurrentPrice());
        assertEquals(com.portfolio.model.portfolio.HoldingInstrumentClassifier.PRICE_NAV, enriched.getPriceSource());
        assertEquals(2.5, enriched.getPercentageChange(), 0.01);
        assertEquals(2.5, enriched.getTodayGainLossPercentage(), 0.01);
        assertNotNull(enriched.getTodayGainLoss());
    }

    @Test
    void enrichHoldings_afterHoursPrefersMongoLastAndPrev() {
        com.portfolio.redis.session.CashSessionClock clock =
                org.mockito.Mockito.mock(com.portfolio.redis.session.CashSessionClock.class);
        when(clock.isCashOpen()).thenReturn(false);
        portfolioCalculator = new PortfolioCalculator(
                marketDataService, null, marketCapMongoService, stockPriceMongoService, null, null, etfApiClient, Runnable::run, clock);

        MarketData wrong = MarketData.builder()
                .symbol("TCS")
                .lastPrice(2572.5)
                .previousClose(2517.3)
                .build();
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("TCS", wrong));
        com.am.common.amcommondata.document.price.StockPriceDocument mongo =
                com.am.common.amcommondata.document.price.StockPriceDocument.builder()
                        .symbol("TCS")
                        .lastPrice(2572.5)
                        .previousClose(2640.3)
                        .build();
        when(stockPriceMongoService.getPrices(anyList())).thenReturn(Map.of("TCS", mongo));
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        EquityHoldings enriched = portfolioCalculator.enrichHoldings(List.of(holding)).get(0);
        assertEquals(2572.5, enriched.getCurrentPrice());
        double expectedPct = (2572.5 - 2640.3) / 2640.3 * 100.0;
        assertEquals(expectedPct, enriched.getPercentageChange(), 0.05);
    }

    @Test
    void enrichHoldings_infSchemeGetsMutualFundSector() {
        // Bare INF* without ETF/BEES name is scheme-MF book key - Mutual Funds, not ETF mosaic.
        EquityHoldings gold = new EquityHoldings();
        gold.setSymbol("INF277KA1976");
        gold.setIsin("INF277KA1976");
        gold.setQuantity(7.0);
        gold.setAverageBuyingPrice(14.68);
        gold.setInvestmentCost(102.76);
        MarketData md = MarketData.builder().symbol("INF277KA1976").lastPrice(13.3).previousClose(13.5).build();
        lenient().when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("INF277KA1976", md));
        lenient().when(marketDataService.getMarketCapData(anyList())).thenReturn(Collections.emptyMap());
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        EquityHoldings enriched = portfolioCalculator.enrichHoldings(List.of(gold)).get(0);
        assertEquals("Mutual Funds", enriched.getSector());
        assertEquals("INF277KA1976", enriched.getIsin());
    }

    @Test
    void enrichHoldings_listedEtfTickerKeepsEtfSector() {
        EquityHoldings bees = new EquityHoldings();
        bees.setSymbol("NIFTYBEES");
        bees.setIsin("INF204KB14I2");
        bees.setName("NIPPON INDIA ETF NIFTY 50 BEES");
        bees.setQuantity(10.0);
        bees.setAverageBuyingPrice(200.0);
        bees.setInvestmentCost(2000.0);
        MarketData md = MarketData.builder().symbol("NIFTYBEES").lastPrice(292.0).previousClose(295.0).build();
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("NIFTYBEES", md));
        lenient().when(marketDataService.getMarketCapData(anyList())).thenReturn(Collections.emptyMap());
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        EquityHoldings enriched = portfolioCalculator.enrichHoldings(List.of(bees)).get(0);
        assertEquals("NIFTYBEES", enriched.getSymbol());
        assertEquals("Exchange Traded Funds (ETFs)", enriched.getSector());
        assertEquals("ETF", enriched.getProductClass());
        assertEquals(292.0, enriched.getCurrentPrice());
    }

    @Test
    void enrichHoldings_schemeMfGetsDisplaySymbolFromBrokerName() {
        EquityHoldings scheme = new EquityHoldings();
        scheme.setSymbol("INF247L01CE3");
        scheme.setIsin("INF247L01CE3");
        scheme.setName("MOTILAL OSWAL AMC LTD#MOTILAL OSWAL MF- MOTILAL OSWAL LARGE CAP FUND-DIRECT-GROWTH");
        scheme.setAssetClass("mutual_fund_demat");
        scheme.setQuantity(85208.657);
        scheme.setImportMarkPrice(13.593);

        EquityHoldings equity = new EquityHoldings();
        equity.setSymbol("HDFCBANK");
        equity.setIsin("INE040A01034");
        equity.setName("HDFC BANK LIMITED");
        equity.setQuantity(10.0);
        equity.setAverageBuyingPrice(800.0);
        equity.setInvestmentCost(8000.0);

        MarketData md = MarketData.builder().symbol("HDFCBANK").lastPrice(857.0).previousClose(860.0).build();
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("HDFCBANK", md));
        lenient().when(marketDataService.getMarketCapData(anyList())).thenReturn(Collections.emptyMap());
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        List<EquityHoldings> results = portfolioCalculator.enrichHoldings(List.of(scheme, equity));
        EquityHoldings mf = results.stream()
                .filter(h -> "INF247L01CE3".equalsIgnoreCase(h.getIsin()))
                .findFirst()
                .orElseThrow();
        assertEquals("INF247L01CE3", mf.getIsin());
        assertFalse(mf.getSymbol().toUpperCase().startsWith("INF"));
        assertTrue(mf.getSymbol().toUpperCase().contains("MOTILAL OSWAL LARGE CAP"));
        assertFalse(mf.getName().contains("#"));
        assertTrue(mf.getName().toUpperCase().contains("MOTILAL OSWAL LARGE CAP"));

        EquityHoldings bank = results.stream()
                .filter(h -> "HDFCBANK".equals(h.getSymbol()))
                .findFirst()
                .orElseThrow();
        assertEquals("HDFCBANK", bank.getSymbol());
        assertEquals(857.0, bank.getCurrentPrice());
    }

    @Test
    void enrichHoldings_platformsIsinStaysCostNotJiofin() {
        EquityHoldings platforms = new EquityHoldings();
        platforms.setSymbol("INE0BJO01010");
        platforms.setIsin("INE0BJO01010");
        platforms.setName("JIO PLATFORMS LIMITED");
        platforms.setQuantity(1.0);
        platforms.setAverageBuyingPrice(1119.0);
        platforms.setInvestmentCost(1119.0);
        lenient().when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Collections.emptyMap());
        lenient().when(marketDataService.getMarketCapData(anyList())).thenReturn(Collections.emptyMap());
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        EquityHoldings enriched = portfolioCalculator.enrichHoldings(List.of(platforms)).get(0);
        assertEquals(1119.0, enriched.getCurrentPrice());
        assertEquals("COST_BASIS", enriched.getPriceSource());
        assertEquals("Private / Unlisted", enriched.getSector());
        assertEquals("UNLISTED", enriched.getProductClass());
        assertNotEquals(213.0, enriched.getCurrentPrice(), 1.0);
    }

    @Test
    void enrichHolding_shouldNotUseOhlcOpenAsPreviousCloseProxy() {
        MarketData data = MarketData.builder()
            .symbol("TCS")
            .lastPrice(3300.0)
            .ohlc(OhlcData.builder().open(3200.0).close(3250.0).build())
            // NO previousClose � open must NOT be used as day baseline
            .build();
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("TCS", data));
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        holding.setTodayGainLoss(500.0);
        holding.setTodayGainLossPercentage(5.0);
        holding.setPercentageChange(1.5);

        List<EquityHoldings> results = portfolioCalculator.enrichHoldings(List.of(holding));

        assertNull(results.get(0).getTodayGainLoss());
        assertNull(results.get(0).getTodayGainLossPercentage());
        assertNull(results.get(0).getPercentageChange());
        assertEquals(3300.0, results.get(0).getCurrentPrice());
    }

    @Test
    void enrichHolding_shouldNotCalculateDailyPnL_whenPreviousCloseIsMissing() {
        // Given: Market data with no previousClose and no open price
        MarketData data = MarketData.builder()
            .symbol("TCS")
            .lastPrice(3300.0)
            .ohlc(OhlcData.builder().close(3250.0).build())
            // NO previousClose or open set
            .build();
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("TCS", data));
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());
        
        // Seed holding with stale P&L metrics
        holding.setTodayGainLoss(500.0);
        holding.setTodayGainLossPercentage(5.0);
        holding.setPercentageChange(1.5);

        List<EquityHoldings> results = portfolioCalculator.enrichHoldings(List.of(holding));
        
        // Then: P&L fields must be cleared (not retained and not calculated)
        assertNull(results.get(0).getTodayGainLoss());
        assertNull(results.get(0).getTodayGainLossPercentage());
        assertNull(results.get(0).getPercentageChange());
    }

    @Test
    void calculateSummary_Success() {
        holding.setCurrentValue(33000.0);
        holding.setTodayGainLoss(1000.0);
        holding.setGainLoss(3000.0);
        holding.setMarketCap("Large Cap");
        holding.setSector("IT");

        PortfolioSummaryV1 summary = portfolioCalculator.calculateSummary(List.of(holding), 30000.0);

        assertEquals(30000.0, summary.getInvestmentValue());
        assertEquals(33000.0, summary.getCurrentValue());
        assertEquals(3000.0, summary.getTotalGainLoss());
        assertEquals(10.0, summary.getTotalGainLossPercentage());
        assertEquals(1000.0, summary.getTodayGainLoss());
        assertEquals(3.13, summary.getTodayGainLossPercentage()); // (1000/32000)*100
        assertEquals(1, summary.getTotalAssets());
        assertEquals(1, summary.getGainersCount());
        assertEquals(1, summary.getTodayGainersCount());
        assertNotNull(summary.getMarketCapHoldings());
        assertNotNull(summary.getSectorialHoldings());
    }

    @Test
    void calculateSummary_nullTodayGainLoss_whenNoHoldingBaselines() {
        holding.setCurrentValue(33000.0);
        holding.setTodayGainLoss(null);
        holding.setGainLoss(3000.0);

        PortfolioSummaryV1 summary = portfolioCalculator.calculateSummary(List.of(holding), 30000.0);

        assertNull(summary.getTodayGainLoss());
        assertNull(summary.getTodayGainLossPercentage());
        assertEquals(3000.0, summary.getTotalGainLoss());
    }

    @Test
    void enrichHolding_omitsDayPnL_whenCashClosedAndLastEqualsPrev() {
        com.portfolio.redis.session.CashSessionClock clock =
                org.mockito.Mockito.mock(com.portfolio.redis.session.CashSessionClock.class);
        when(clock.isCashOpen()).thenReturn(false);
        portfolioCalculator = new PortfolioCalculator(
                marketDataService, null, marketCapMongoService, stockPriceMongoService, null, null, etfApiClient, Runnable::run, clock);

        MarketData data = MarketData.builder()
                .symbol("TCS")
                .lastPrice(3300.0)
                .previousClose(3300.0)
                .build();
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("TCS", data));
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        List<EquityHoldings> results = portfolioCalculator.enrichHoldings(List.of(holding));

        assertNull(results.get(0).getTodayGainLoss());
        assertEquals(3300.0, results.get(0).getCurrentPrice());
    }

    @Test
    void enrichHolding_keepsDayPnL_whenCashOpenAndLastEqualsPrev() {
        com.portfolio.redis.session.CashSessionClock clock =
                org.mockito.Mockito.mock(com.portfolio.redis.session.CashSessionClock.class);
        when(clock.isCashOpen()).thenReturn(true);
        portfolioCalculator = new PortfolioCalculator(
                marketDataService, null, marketCapMongoService, stockPriceMongoService, null, null, etfApiClient, Runnable::run, clock);

        MarketData data = MarketData.builder()
                .symbol("TCS")
                .lastPrice(3300.0)
                .previousClose(3300.0)
                .build();
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("TCS", data));
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        List<EquityHoldings> results = portfolioCalculator.enrichHoldings(List.of(holding));

        assertEquals(0.0, results.get(0).getTodayGainLoss());
    }

    @Test
    void calculateWeights_Success() {
        holding.setCurrentValue(1000.0);
        EquityHoldings h2 = new EquityHoldings();
        h2.setSymbol("INFY");
        h2.setCurrentValue(3000.0);

        List<EquityHoldings> list = List.of(holding, h2);
        portfolioCalculator.calculateWeights(list);

        assertEquals(25.0, holding.getWeightInPortfolio());
        assertEquals(75.0, h2.getWeightInPortfolio());
    }

    @Test
    void enrichHoldings_markOnly_leavesInvestmentCostAndOverallPnLNull() {
        EquityHoldings mail = new EquityHoldings();
        mail.setSymbol("JIOFIN");
        mail.setQuantity(10.0);
        mail.setImportMarkPrice(250.0);
        // no avg / investmentCost
        MarketData md = MarketData.builder()
                .symbol("JIOFIN")
                .lastPrice(260.0)
                .previousClose(255.0)
                .build();
        when(marketDataService.getMarketData(anyList(), anyBoolean(), any())).thenReturn(Map.of("JIOFIN", md));
        when(marketDataService.getMarketCapData(anyList())).thenReturn(Collections.emptyMap());
        lenient().when(marketCapMongoService.getBySymbols(anyList())).thenReturn(Map.of());

        EquityHoldings enriched = portfolioCalculator.enrichHoldings(List.of(mail)).get(0);

        assertEquals(260.0, enriched.getCurrentPrice());
        assertEquals(2600.0, enriched.getCurrentValue());
        assertNull(enriched.getInvestmentCost());
        assertNull(enriched.getGainLoss());
        assertNull(enriched.getGainLossPercentage());
        assertEquals(50.0, enriched.getTodayGainLoss());
    }

    @Test
    void sumInvestmentBasis_sumsOnlyRealCost_notMarket() {
        EquityHoldings withCost = new EquityHoldings();
        withCost.setInvestmentCost(1000.0);
        withCost.setCurrentValue(1200.0);
        EquityHoldings markOnly = new EquityHoldings();
        markOnly.setCurrentValue(500.0);
        markOnly.setImportMarkPrice(50.0);

        assertEquals(1000.0, PortfolioCalculator.sumInvestmentBasis(List.of(withCost, markOnly)));
        assertEquals(0.0, PortfolioCalculator.sumInvestmentBasis(List.of(markOnly)));
    }

    @Test
    void calculateSummary_markOnlyBook_nullInvestedAndOverallReturn() {
        EquityHoldings mail = new EquityHoldings();
        mail.setSymbol("RELIANCE");
        mail.setQuantity(1.0);
        mail.setCurrentValue(1400.0);
        mail.setCurrentPrice(1400.0);
        mail.setTodayGainLoss(10.0);

        PortfolioSummaryV1 summary = portfolioCalculator.calculateSummary(List.of(mail), 0.0);

        assertNull(summary.getInvestmentValue());
        assertEquals(1400.0, summary.getCurrentValue());
        assertNull(summary.getTotalGainLoss());
        assertNull(summary.getTotalGainLossPercentage());
        assertEquals(10.0, summary.getTodayGainLoss());
    }

    @Test
    void aggregateCostBasisComplete_falseWhenOnlySomeBooksHaveCost() {
        java.util.UUID idA = java.util.UUID.fromString("11111111-1111-1111-1111-111111111111");
        java.util.UUID idB = java.util.UUID.fromString("22222222-2222-2222-2222-222222222222");
        com.am.common.amcommondata.model.PortfolioModelV1 bookA =
                org.mockito.Mockito.mock(com.am.common.amcommondata.model.PortfolioModelV1.class);
        com.am.common.amcommondata.model.PortfolioModelV1 bookB =
                org.mockito.Mockito.mock(com.am.common.amcommondata.model.PortfolioModelV1.class);
        org.mockito.Mockito.when(bookA.getId()).thenReturn(idA);
        org.mockito.Mockito.when(bookB.getId()).thenReturn(idB);
        org.mockito.Mockito.when(bookA.getPortfolioKind())
                .thenReturn(com.am.common.amcommondata.model.enums.PortfolioKind.BROKER);
        org.mockito.Mockito.when(bookB.getPortfolioKind())
                .thenReturn(com.am.common.amcommondata.model.enums.PortfolioKind.BROKER);

        EquityHoldings withCost = new EquityHoldings();
        withCost.setPortfolioId(idA.toString());
        withCost.setQuantity(10.0);
        withCost.setInvestmentCost(854185.0);
        withCost.setCurrentValue(900000.0);

        EquityHoldings markOnly = new EquityHoldings();
        markOnly.setPortfolioId(idB.toString());
        markOnly.setQuantity(5.0);
        markOnly.setCurrentValue(25_000_000.0);

        assertFalse(PortfolioCalculator.aggregateCostBasisComplete(
                List.of(bookA, bookB), List.of(withCost, markOnly)));

        PortfolioSummaryV1 summary = portfolioCalculator.calculateSummary(
                List.of(withCost, markOnly), 854185.0);
        summary.setInvestmentValue(854185.0);
        PortfolioCalculator.applyCostBasisCompleteness(summary, false);
        assertNull(summary.getInvestmentValue());
        assertNull(summary.getTotalGainLoss());
        assertEquals(Boolean.FALSE, summary.getCostBasisComplete());
    }

    @Test
    void aggregateCostBasisComplete_trueWhenEveryNonEmptyBookHasCost() {
        java.util.UUID idA = java.util.UUID.fromString("11111111-1111-1111-1111-111111111111");
        java.util.UUID idB = java.util.UUID.fromString("22222222-2222-2222-2222-222222222222");
        com.am.common.amcommondata.model.PortfolioModelV1 bookA =
                org.mockito.Mockito.mock(com.am.common.amcommondata.model.PortfolioModelV1.class);
        com.am.common.amcommondata.model.PortfolioModelV1 bookB =
                org.mockito.Mockito.mock(com.am.common.amcommondata.model.PortfolioModelV1.class);
        org.mockito.Mockito.when(bookA.getId()).thenReturn(idA);
        org.mockito.Mockito.when(bookB.getId()).thenReturn(idB);
        org.mockito.Mockito.when(bookA.getPortfolioKind())
                .thenReturn(com.am.common.amcommondata.model.enums.PortfolioKind.BROKER);
        org.mockito.Mockito.when(bookB.getPortfolioKind())
                .thenReturn(com.am.common.amcommondata.model.enums.PortfolioKind.BROKER);

        EquityHoldings a = new EquityHoldings();
        a.setPortfolioId(idA.toString());
        a.setQuantity(10.0);
        a.setInvestmentCost(1000.0);
        EquityHoldings b = new EquityHoldings();
        b.setPortfolioId(idB.toString());
        b.setQuantity(5.0);
        b.setInvestmentCost(2000.0);

        assertTrue(PortfolioCalculator.aggregateCostBasisComplete(
                List.of(bookA, bookB), List.of(a, b)));
    }

    @Test
    void calculateSummary_prefersCurrentLtpTimesQuantityOverStaleCurrentValue() {
        EquityHoldings h = new EquityHoldings();
        h.setSymbol("INFY");
        h.setQuantity(10.0);
        h.setCurrentPrice(1500.0);
        h.setCurrentValue(12000.0); // stale stored value
        h.setInvestmentCost(10000.0);

        PortfolioSummaryV1 summary = portfolioCalculator.calculateSummary(List.of(h), 10000.0);
        assertEquals(15000.0, summary.getCurrentValue(), 0.01);
        assertEquals(5000.0, summary.getTotalGainLoss(), 0.01);
    }
}
