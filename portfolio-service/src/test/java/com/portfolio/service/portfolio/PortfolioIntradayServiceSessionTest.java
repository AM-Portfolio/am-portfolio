package com.portfolio.service.portfolio;

import com.portfolio.model.portfolio.IntradayDataPoint;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortfolioIntradayServiceSessionTest {

    @Test
    void resolveSessionDate_weekend_rollsToFriday() {
        LocalDate sunday = LocalDate.of(2026, 9, 20); // Sunday
        LocalDate session = PortfolioIntradayService.resolveSessionDate(
                sunday, LocalTime.of(12, 0), false);
        assertEquals(LocalDate.of(2026, 9, 18), session); // Friday
    }

    @Test
    void resolveSessionDate_preOpenWeekday_rollsBack() {
        LocalDate monday = LocalDate.of(2026, 9, 21);
        LocalDate session = PortfolioIntradayService.resolveSessionDate(
                monday, LocalTime.of(8, 0), false);
        assertEquals(LocalDate.of(2026, 9, 18), session); // prior Friday
    }

    @Test
    void resolveSessionDate_midweekHoliday_walksToPriorWeekday() {
        LocalDate wednesday = LocalDate.of(2026, 9, 16);
        LocalDate session = PortfolioIntradayService.resolveSessionDate(
                wednesday, LocalTime.of(11, 0), false);
        assertEquals(LocalDate.of(2026, 9, 15), session);
    }

    @Test
    void resolveSessionDate_openSession_staysToday() {
        LocalDate day = LocalDate.of(2026, 9, 21);
        LocalDate session = PortfolioIntradayService.resolveSessionDate(
                day, LocalTime.of(14, 0), true);
        assertEquals(day, session);
    }

    @Test
    void fillSessionGrid_partialAfternoonCandles_carryForwardAfterFirstBar() {
        TreeMap<LocalTime, Map<String, Double>> candles = new TreeMap<>();
        candles.put(LocalTime.of(13, 55), Map.of("RELIANCE", 1400.0));
        candles.put(LocalTime.of(14, 0), Map.of("RELIANCE", 1401.0));

        TreeMap<LocalTime, Map<String, Double>> filled = PortfolioIntradayService.fillSessionGrid(
                candles, Map.of(), LocalTime.of(15, 30));

        assertFalse(filled.containsKey(LocalTime.of(9, 20)),
                "must not invent morning prices from afternoon candles");
        assertTrue(filled.containsKey(LocalTime.of(13, 55)));
        assertEquals(1400.0, filled.get(LocalTime.of(13, 55)).get("RELIANCE"));
        assertTrue(filled.containsKey(LocalTime.of(14, 5)));
        assertEquals(1401.0, filled.get(LocalTime.of(14, 5)).get("RELIANCE"));
        assertTrue(filled.containsKey(LocalTime.of(15, 30)));
    }

    @Test
    void fillSessionGrid_emptyCandles_usesFlatSeedFullSession() {
        Map<String, Double> seed = new HashMap<>();
        seed.put("RELIANCE", 100.0);
        TreeMap<LocalTime, Map<String, Double>> filled = PortfolioIntradayService.fillSessionGrid(
                new TreeMap<>(), seed, LocalTime.of(15, 30));

        assertTrue(filled.containsKey(LocalTime.of(9, 15)));
        assertTrue(filled.containsKey(LocalTime.of(15, 30)));
        assertEquals(100.0, filled.get(LocalTime.of(12, 0)).get("RELIANCE"));
    }

    @Test
    void resolveSessionEnd_liveDay_capsAtNow() {
        LocalTime end = PortfolioIntradayService.resolveSessionEnd(
                LocalTime.of(11, 42, 33),
                true,
                LocalDate.of(2026, 9, 21),
                LocalDate.of(2026, 9, 21));
        assertEquals(LocalTime.of(11, 42), end);
    }

    @Test
    void resolveSessionEnd_priorSession_fullClose() {
        LocalTime end = PortfolioIntradayService.resolveSessionEnd(
                LocalTime.of(10, 0),
                false,
                LocalDate.of(2026, 9, 18),
                LocalDate.of(2026, 9, 21));
        assertEquals(LocalTime.of(15, 30), end);
    }

    @Test
    void resolveQtySymbol_stripsExchangePrefix() {
        Map<String, Double> qty = Map.of("RELIANCE", 10.0, "TCS", 5.0);
        assertEquals("RELIANCE", PortfolioIntradayService.resolveQtySymbol("NSE_EQ:RELIANCE", qty));
        assertEquals("TCS", PortfolioIntradayService.resolveQtySymbol("TCS", qty));
        assertNull(PortfolioIntradayService.resolveQtySymbol("NSE_EQ:INFY", qty));
    }

    @Test
    void seedLastKnownFromLivePrices_fillsUncandledHoldings() {
        Map<String, Double> qty = Map.of("RELIANCE", 10.0, "ITBEES", 6200.0, "PSUBNKBEES", 1700.0);
        Map<String, Double> live = Map.of(
                "NSE_EQ:RELIANCE", 1158.0,
                "ITBEES", 35.01,
                "PSUBNKBEES", 90.68);
        Map<String, Double> lastKnown = new HashMap<>();
        // Simulate RELIANCE already having a candle close
        lastKnown.put("RELIANCE", 1160.0);

        PortfolioIntradayService.seedLastKnownFromLivePrices(lastKnown, live, qty);

        assertEquals(1160.0, lastKnown.get("RELIANCE"), "candle close must not be overwritten by LTP seed");
        assertEquals(35.01, lastKnown.get("ITBEES"));
        assertEquals(90.68, lastKnown.get("PSUBNKBEES"));

        // Wealth at 09:20 with only RELIANCE candle must include ETF LTPs (no ~23% cliff).
        double wealth = qty.entrySet().stream()
                .mapToDouble(sq -> (lastKnown.get(sq.getKey()) != null ? lastKnown.get(sq.getKey()) : 0.0) * sq.getValue())
                .sum();
        double candleOnly = 1160.0 * 10.0;
        assertTrue(wealth > candleOnly * 2, "uncandled ETFs must contribute via LTP seed");
        double baseline = 1158.0 * 10 + 35.01 * 6200 + 90.68 * 1700;
        double pctDrop = 100.0 * (baseline - wealth) / baseline;
        assertTrue(Math.abs(pctDrop) < 5.0, "seeded wealth should stay near baseline, pctDrop=" + pctDrop);
    }

    @Test
    void isDegenerateIntradaySeries_flatWealth_true() {
        List<IntradayDataPoint> flat = List.of(
                IntradayDataPoint.builder().timestamp("09:15").totalWealth(100.0).build(),
                IntradayDataPoint.builder().timestamp("09:20").totalWealth(100.0).build(),
                IntradayDataPoint.builder().timestamp("09:25").totalWealth(100.0).build());
        assertTrue(PortfolioIntradayService.isDegenerateIntradaySeries(flat));
    }

    @Test
    void isDegenerateIntradaySeries_movingWealth_false() {
        List<IntradayDataPoint> moving = List.of(
                IntradayDataPoint.builder().timestamp("09:15").totalWealth(100.0).build(),
                IntradayDataPoint.builder().timestamp("09:20").totalWealth(101.5).build());
        assertFalse(PortfolioIntradayService.isDegenerateIntradaySeries(moving));
    }

    @Test
    void getIntraday_marketOpen_matchesTopKpiAndSkipsWhitespaceAndDegenerateRedis() {
        var snapshotService = org.mockito.Mockito.mock(com.am.common.amcommondata.service.PortfolioSnapshotService.class);
        var holdingsService = org.mockito.Mockito.mock(PortfolioHoldingsService.class);
        var marketDataService = org.mockito.Mockito.mock(com.portfolio.marketdata.service.MarketDataService.class);
        var redisService = org.mockito.Mockito.mock(com.portfolio.redis.service.PortfolioIntradayRedisService.class);
        var repo = org.mockito.Mockito.mock(com.am.common.amcommondata.repository.portfolio.PortfolioDocumentRepository.class);
        var clock = org.mockito.Mockito.mock(com.portfolio.redis.session.CashSessionClock.class);

        org.mockito.Mockito.when(clock.isCashOpen()).thenReturn(true);
        org.mockito.Mockito.when(redisService.getIntradayData(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(java.util.Optional.empty());

        var equity = com.portfolio.model.portfolio.EquityHoldings.builder()
                .symbol("RELIANCE")
                .portfolioId("p1")
                .portfolioName("Zerodha")
                .quantity(10.0)
                .currentPrice(100.0)
                .todayGainLoss(50.0)
                .build();
        var mf = com.portfolio.model.portfolio.EquityHoldings.builder()
                .symbol("MIRAE ASSET MUTUAL FUND")
                .portfolioId("p1")
                .portfolioName("Zerodha")
                .quantity(1.0)
                .currentValue(500.0)
                .todayGainLoss(10.0)
                .build();
        var holdings = new com.portfolio.model.portfolio.PortfolioHoldings();
        holdings.setEquityHoldings(List.of(equity, mf));
        org.mockito.Mockito.when(holdingsService.getPortfolioHoldings("u1", com.portfolio.model.TimeInterval.ONE_DAY, true, "household"))
                .thenReturn(holdings);
        org.mockito.Mockito.when(marketDataService.getHistoricalCharts(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.eq("1D")))
                .thenReturn(new com.portfolio.marketdata.model.HistoricalChartsResponse());
        org.mockito.Mockito.when(marketDataService.getCurrentPrices(org.mockito.ArgumentMatchers.anyList()))
                .thenReturn(Map.of("RELIANCE", 100.0));

        var svc = new PortfolioIntradayService(snapshotService, holdingsService, marketDataService, redisService, repo, clock);
        List<IntradayDataPoint> points = svc.getIntraday("u1", null, "household");

        assertFalse(points.isEmpty());
        IntradayDataPoint last = points.get(points.size() - 1);
        // KPI: liveTotalValue = 1000 + 500 = 1500, todayGainLoss = 60, baseline = 1440
        assertEquals(1500.0, last.getTotalWealth(), 0.01);
        assertEquals(60.0, last.getChangeFromOpen(), 0.01);
        assertEquals((60.0 / 1440.0) * 100.0, last.getChangeFromOpenPct(), 0.001);
        org.junit.jupiter.api.Assertions.assertNotNull(last.getPortfolios());
        assertEquals(1500.0, last.getPortfolios().get(0).getValue(), 0.01);

        // Space-containing MF name must not be sent to 1D historical-charts
        org.mockito.Mockito.verify(marketDataService).getHistoricalCharts(
                org.mockito.ArgumentMatchers.argThat(syms -> syms.contains("RELIANCE") && !syms.contains("MIRAE ASSET MUTUAL FUND")),
                org.mockito.ArgumentMatchers.eq("1D"));

        // Degenerate flat series during open market must not poison Redis
        org.mockito.Mockito.verify(redisService, org.mockito.Mockito.never())
                .cacheIntradayData(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyBoolean());
    }
}
