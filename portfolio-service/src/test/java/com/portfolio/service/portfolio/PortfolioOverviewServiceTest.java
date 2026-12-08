package com.portfolio.service.portfolio;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.enums.BrokerType;
import com.am.common.amcommondata.service.PortfolioService;
import com.portfolio.marketdata.service.MarketDataService;
import com.portfolio.model.TimeInterval;
import com.portfolio.model.mapper.PortfolioMapperv1;
import com.portfolio.model.market.MarketData;
import com.portfolio.model.market.OhlcData;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.redis.service.PortfolioSummaryRedisService;
import com.portfolio.service.calculator.PortfolioCalculator;
import com.am.observability.flow.FlowLogger;
import com.am.observability.flow.FlowSpan;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PortfolioOverviewServiceTest {

    @Mock
    private PortfolioService portfolioService;

    @Mock
    private PortfolioHoldingsService portfolioHoldingsService;

    @Mock
    private PortfolioMapperv1 portfolioMapper;

    @Mock
    private PortfolioSummaryRedisService portfolioSummaryRedisService;

    @Mock
    private PortfolioCalculator portfolioCalculator;

    @Mock
    private com.am.common.amcommondata.service.PortfolioSnapshotService portfolioSnapshotService;

    @Mock
    private FlowLogger flowLogger;

    @Mock
    private MarketDataService marketDataService;

    @Mock
    private com.portfolio.redis.session.CashSessionClock cashSessionClock;

    @InjectMocks
    private PortfolioOverviewService portfolioOverviewService;

    @BeforeEach
    void cashOpenByDefault() {
        // Matches prior null-clock behavior: force live marks on cold builds.
        lenient().when(cashSessionClock.isCashOpen()).thenReturn(true);
    }

    @Test
    void overviewPortfolio_fillsTodayGainLossFromPriorSnapshot_whenLiveNull() {
        String userId = "user-1";
        UUID portId = UUID.randomUUID();
        PortfolioModelV1 book = new PortfolioModelV1();
        book.setId(portId);
        book.setOwner(userId);
        book.setBrokerType(BrokerType.ZERODHA);
        book.setTotalValue(1393.51);
        com.portfolio.model.portfolio.PortfolioHoldings holdings =
                com.portfolio.model.portfolio.PortfolioHoldings.builder()
                        .equityHoldings(List.of(
                                com.portfolio.model.portfolio.EquityHoldings.builder()
                                        .symbol("PWL")
                                        .investmentCost(1443.79)
                                        .currentValue(1393.51)
                                        .todayGainLoss(null)
                                        .build()))
                        .priceFreshness("AS_OF")
                        .build();
        com.am.common.amcommondata.model.PortfolioSnapshotModel snap =
                mock(com.am.common.amcommondata.model.PortfolioSnapshotModel.class);
        when(snap.getSnapshotDate()).thenReturn(java.time.LocalDate.of(2026, 10, 9));
        when(snap.getTotalUserWealth()).thenReturn(1443.79);
        lenient().when(snap.getPortfolios()).thenReturn(List.of());
        lenient().when(snap.getSessionDayGainLoss()).thenReturn(null);

        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY))
                .thenReturn(Optional.empty());
        when(portfolioService.getPortfoliosByUserId(userId)).thenReturn(List.of(book));
        when(portfolioHoldingsService.getPortfolioHoldings(userId, TimeInterval.ONE_DAY, true))
                .thenReturn(holdings);
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble()))
                .thenReturn(PortfolioSummaryV1.builder()
                        .currentValue(1393.51)
                        .investmentValue(1443.79)
                        .totalGainLoss(-50.28)
                        .todayGainLoss(null)
                        .build());
        when(portfolioMapper.toPortfolioModelV1(any(PortfolioModelV1.class)))
                .thenReturn(com.portfolio.model.portfolio.v1.BrokerPortfolioSummary.builder().build());
        lenient().when(portfolioSnapshotService.getHistory(eq(userId), any(), anyString()))
                .thenReturn(List.of(snap));
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, TimeInterval.ONE_DAY);

        assertNotNull(result.getTodayGainLoss());
        assertEquals(-50.28, result.getTodayGainLoss(), 0.01);
        assertEquals(-50.28, result.getTotalGainLoss(), 0.01);
        verify(portfolioSummaryRedisService).cachePortfolioSummary(any(PortfolioSummaryV1.class), eq(userId),
                eq(TimeInterval.ONE_DAY), isNull());
    }

    @Test
    void overviewPortfolio_overwritesAsOfZeroTodayGain_withLtpVsPriorSession() {
        String userId = "user-1";
        UUID portId = UUID.randomUUID();
        PortfolioModelV1 book = new PortfolioModelV1();
        book.setId(portId);
        book.setOwner(userId);
        book.setBrokerType(BrokerType.ZERODHA);
        book.setTotalValue(630255.63);
        com.portfolio.model.portfolio.PortfolioHoldings holdings =
                com.portfolio.model.portfolio.PortfolioHoldings.builder()
                        .equityHoldings(List.of(
                                com.portfolio.model.portfolio.EquityHoldings.builder()
                                        .symbol("RELIANCE")
                                        .investmentCost(634072.0)
                                        .currentValue(630255.63)
                                        .todayGainLoss(0.0)
                                        .build()))
                        .priceFreshness("AS_OF")
                        .build();
        com.am.common.amcommondata.model.PortfolioSnapshotModel friday =
                mock(com.am.common.amcommondata.model.PortfolioSnapshotModel.class);
        when(friday.getSnapshotDate()).thenReturn(java.time.LocalDate.of(2026, 10, 9));
        when(friday.getTotalUserWealth()).thenReturn(630180.26);
        lenient().when(friday.getPortfolios()).thenReturn(List.of());
        lenient().when(friday.getSessionDayGainLoss()).thenReturn(null);

        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_WEEK))
                .thenReturn(Optional.empty());
        when(portfolioService.getPortfoliosByUserId(userId)).thenReturn(List.of(book));
        when(portfolioHoldingsService.getPortfolioHoldings(userId, TimeInterval.ONE_WEEK, true))
                .thenReturn(holdings);
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble()))
                .thenReturn(PortfolioSummaryV1.builder()
                        .currentValue(630255.63)
                        .todayGainLoss(0.0)
                        .todayGainLossPercentage(0.0)
                        .build());
        when(portfolioMapper.toPortfolioModelV1(any(PortfolioModelV1.class)))
                .thenReturn(com.portfolio.model.portfolio.v1.BrokerPortfolioSummary.builder().build());
        lenient().when(portfolioSnapshotService.getHistory(eq(userId), any(), anyString()))
                .thenReturn(List.of(friday));
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, TimeInterval.ONE_WEEK);

        assertNotNull(result.getTodayGainLoss());
        assertEquals(75.37, result.getTodayGainLoss(), 0.01);
    }

    @Test
    void overviewPortfolio_prefersSnapshotSessionDayFreeze_whenOpenEqualsCloseAndHistEmpty() {
        String userId = "user-freeze";
        String portfolioId = "a63054e7-582c-4f45-aa0b-e5d7adceedc2";
        com.portfolio.model.portfolio.PortfolioHoldings holdings =
                com.portfolio.model.portfolio.PortfolioHoldings.builder()
                        .equityHoldings(List.of(
                                com.portfolio.model.portfolio.EquityHoldings.builder()
                                        .symbol("PWL")
                                        .quantity(10.0)
                                        .currentPrice(139.351)
                                        .investmentCost(1443.79)
                                        .currentValue(1393.51)
                                        .todayGainLoss(null)
                                        .build()))
                        .priceFreshness("AS_OF")
                        .build();
        com.am.common.amcommondata.model.PortfolioSnapshotEntryModel entry =
                com.am.common.amcommondata.model.PortfolioSnapshotEntryModel.builder()
                        .portfolioId(portfolioId)
                        .open(1393.51)
                        .close(1393.51)
                        .sessionDayGainLoss(-12.34)
                        .sessionDayGainLossPercentage(-0.88)
                        .build();
        com.am.common.amcommondata.model.PortfolioSnapshotModel friday =
                com.am.common.amcommondata.model.PortfolioSnapshotModel.builder()
                        .snapshotDate(java.time.LocalDate.of(2026, 10, 9))
                        .totalUserWealth(1393.51)
                        .totalUserWealthOpen(1393.51)
                        .portfolios(List.of(entry))
                        .sessionDayGainLoss(-12.34)
                        .sessionDayGainLossPercentage(-0.88)
                        .build();

        UUID id = UUID.fromString(portfolioId);
        PortfolioModelV1 book = new PortfolioModelV1();
        book.setId(id);
        book.setOwner(userId);
        book.setBrokerType(BrokerType.ZERODHA);
        book.setTotalValue(1393.51);
        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY, portfolioId))
                .thenReturn(Optional.empty());
        when(portfolioService.getPortfolioById(id)).thenReturn(book);
        when(portfolioHoldingsService.getPortfolioHoldings(userId, portfolioId, TimeInterval.ONE_DAY, true))
                .thenReturn(holdings);
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble()))
                .thenReturn(PortfolioSummaryV1.builder()
                        .currentValue(1393.51)
                        .investmentValue(1443.79)
                        .totalGainLoss(-50.28)
                        .todayGainLoss(null)
                        .build());
        when(portfolioMapper.toPortfolioModelV1(any(PortfolioModelV1.class)))
                .thenReturn(com.portfolio.model.portfolio.v1.BrokerPortfolioSummary.builder().build());
        lenient().when(portfolioSnapshotService.getHistory(eq(userId), any(), anyString()))
                .thenReturn(List.of(friday));
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result =
                portfolioOverviewService.overviewPortfolio(userId, portfolioId, TimeInterval.ONE_DAY);

        assertEquals(-12.34, result.getTodayGainLoss(), 0.01);
        assertEquals(-50.28, result.getTotalGainLoss(), 0.01);
        verify(marketDataService, never()).getMarketData(anyList());
    }

    @Test
    void overviewPortfolio_fillsTodayGainFromHoldingsHist_whenMarkEqualsFridaySnapAndOpenEqualsClose() {
        String userId = "user-upstox";
        String portfolioId = "626cccfd-7bf2-4dbd-a3ee-797e53e8922a";
        com.portfolio.model.portfolio.PortfolioHoldings holdings =
                com.portfolio.model.portfolio.PortfolioHoldings.builder()
                        .equityHoldings(List.of(
                                com.portfolio.model.portfolio.EquityHoldings.builder()
                                        .symbol("PWL")
                                        .quantity(10.0)
                                        .currentPrice(139.351)
                                        .investmentCost(1443.79)
                                        .currentValue(1393.51)
                                        .todayGainLoss(null)
                                        .build()))
                        .priceFreshness("AS_OF")
                        .build();
        // Single prior session: mark == Friday close, open == close (legacy EOD) → snapshot path fails
        com.am.common.amcommondata.model.PortfolioSnapshotModel friday =
                mock(com.am.common.amcommondata.model.PortfolioSnapshotModel.class);
        when(friday.getSnapshotDate()).thenReturn(java.time.LocalDate.of(2026, 10, 9));
        when(friday.getTotalUserWealth()).thenReturn(1393.51);
        when(friday.getPortfolios()).thenReturn(List.of());
        lenient().when(friday.getSessionDayGainLoss()).thenReturn(null);

        MarketData quote = MarketData.builder()
                .symbol("PWL")
                .lastPrice(139.351)
                .previousClose(139.351) // collapsed after hours
                .build();
        MarketData.MarketDataPoint thuBar = MarketData.MarketDataPoint.builder()
                .ohlcData(OhlcData.builder().close(144.379).open(144.379).high(144.379).low(144.379).build())
                .build();
        MarketData.MarketDataPoint friBar = MarketData.MarketDataPoint.builder()
                .ohlcData(OhlcData.builder().close(139.351).open(139.351).high(139.351).low(139.351).build())
                .build();
        MarketData hist = MarketData.builder()
                .symbol("PWL")
                .dataPoints(List.of(thuBar, friBar))
                .build();

        UUID id = UUID.fromString(portfolioId);
        PortfolioModelV1 book = new PortfolioModelV1();
        book.setId(id);
        book.setOwner(userId);
        book.setBrokerType(BrokerType.ZERODHA);
        book.setTotalValue(1393.51);
        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY, portfolioId))
                .thenReturn(Optional.empty());
        when(portfolioService.getPortfolioById(id)).thenReturn(book);
        when(portfolioHoldingsService.getPortfolioHoldings(userId, portfolioId, TimeInterval.ONE_DAY, true))
                .thenReturn(holdings);
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble()))
                .thenReturn(PortfolioSummaryV1.builder()
                        .currentValue(1393.51)
                        .investmentValue(1443.79)
                        .totalGainLoss(-50.28)
                        .todayGainLoss(null)
                        .build());
        when(portfolioMapper.toPortfolioModelV1(any(PortfolioModelV1.class)))
                .thenReturn(com.portfolio.model.portfolio.v1.BrokerPortfolioSummary.builder().build());
        lenient().when(portfolioSnapshotService.getHistory(eq(userId), any(), anyString()))
                .thenReturn(List.of(friday));
        when(marketDataService.getMarketData(anyList())).thenReturn(Map.of("PWL", quote));
        when(marketDataService.getHistoricalData(
                anyList(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Map.of("PWL", hist));
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result =
                portfolioOverviewService.overviewPortfolio(userId, portfolioId, TimeInterval.ONE_DAY);

        assertNotNull(result.getTodayGainLoss());
        assertEquals(-50.28, result.getTodayGainLoss(), 0.02);
        assertEquals(-50.28, result.getTotalGainLoss(), 0.02);
        assertEquals(1393.51 - 1443.79, result.getTotalGainLoss(), 0.02);
    }

    @Test
    void overviewPortfolio_freezesDayPnLFromTwoPriorSessions_whenMarkUnchanged() {
        String userId = "user-1";
        UUID portId = UUID.randomUUID();
        PortfolioModelV1 book = new PortfolioModelV1();
        book.setId(portId);
        book.setOwner(userId);
        book.setBrokerType(BrokerType.ZERODHA);
        book.setTotalValue(1393.51);
        com.portfolio.model.portfolio.PortfolioHoldings holdings =
                com.portfolio.model.portfolio.PortfolioHoldings.builder()
                        .equityHoldings(List.of(
                                com.portfolio.model.portfolio.EquityHoldings.builder()
                                        .symbol("PWL")
                                        .investmentCost(1443.79)
                                        .currentValue(1393.51)
                                        .todayGainLoss(null)
                                        .build()))
                        .priceFreshness("AS_OF")
                        .build();
        com.am.common.amcommondata.model.PortfolioSnapshotModel thursday =
                mock(com.am.common.amcommondata.model.PortfolioSnapshotModel.class);
        when(thursday.getSnapshotDate()).thenReturn(java.time.LocalDate.of(2026, 10, 8));
        when(thursday.getTotalUserWealth()).thenReturn(1443.79);
        lenient().when(thursday.getPortfolios()).thenReturn(List.of());
        lenient().when(thursday.getSessionDayGainLoss()).thenReturn(null);
        com.am.common.amcommondata.model.PortfolioSnapshotModel friday =
                mock(com.am.common.amcommondata.model.PortfolioSnapshotModel.class);
        when(friday.getSnapshotDate()).thenReturn(java.time.LocalDate.of(2026, 10, 9));
        when(friday.getTotalUserWealth()).thenReturn(1393.51);
        lenient().when(friday.getPortfolios()).thenReturn(List.of());
        lenient().when(friday.getSessionDayGainLoss()).thenReturn(null);

        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY))
                .thenReturn(Optional.empty());
        when(portfolioService.getPortfoliosByUserId(userId)).thenReturn(List.of(book));
        when(portfolioHoldingsService.getPortfolioHoldings(userId, TimeInterval.ONE_DAY, true))
                .thenReturn(holdings);
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble()))
                .thenReturn(PortfolioSummaryV1.builder()
                        .currentValue(1393.51)
                        .investmentValue(1443.79)
                        .totalGainLoss(-50.28)
                        .todayGainLoss(null)
                        .build());
        when(portfolioMapper.toPortfolioModelV1(any(PortfolioModelV1.class)))
                .thenReturn(com.portfolio.model.portfolio.v1.BrokerPortfolioSummary.builder().build());
        lenient().when(portfolioSnapshotService.getHistory(eq(userId), any(), anyString()))
                .thenReturn(List.of(thursday, friday));
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, TimeInterval.ONE_DAY);

        assertNotNull(result.getTodayGainLoss());
        assertEquals(-50.28, result.getTodayGainLoss(), 0.01);
        assertEquals(-50.28, result.getTotalGainLoss(), 0.01);
        verify(portfolioSummaryRedisService).cachePortfolioSummary(any(PortfolioSummaryV1.class), eq(userId),
                eq(TimeInterval.ONE_DAY), isNull());
    }

    @Test
    void overviewPortfolio_FromCache() {
        String userId = "user-1";
        PortfolioSummaryV1 cached = PortfolioSummaryV1.builder()
                .investmentValue(1000.0)
                .currentValue(1100.0)
                .todayGainLoss(5.0)
                .priceFreshness("LIVE")
                .lastUpdated(LocalDateTime.now(ZoneId.of("Asia/Kolkata")))
                .build();

        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY))
                .thenReturn(Optional.of(cached));
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, TimeInterval.ONE_DAY);

        assertNotNull(result);
        assertEquals(1100.0, result.getCurrentValue());
        assertEquals(5.0, result.getTodayGainLoss());
        assertEquals("LIVE", result.getPriceFreshness());
        verifyNoInteractions(portfolioHoldingsService);
        verifyNoInteractions(portfolioService);
    }

    @Test
    void overviewPortfolio_cashOpen_asOfDocumentNav_repricesToLive() {
        String userId = "user-1";
        String portfolioId = "75297756-0000-0000-0000-000000000001";
        PortfolioSummaryV1 documentNav = PortfolioSummaryV1.builder()
                .currentValue(12_902_008.49)
                .priceFreshness("AS_OF")
                .lastUpdated(LocalDateTime.now(ZoneId.of("Asia/Kolkata")).minusMinutes(10))
                .build();
        com.portfolio.model.portfolio.PortfolioHoldings liveHoldings =
                com.portfolio.model.portfolio.PortfolioHoldings.builder()
                        .equityHoldings(List.of(
                                com.portfolio.model.portfolio.EquityHoldings.builder()
                                        .symbol("TCS")
                                        .currentValue(13_064_277.09)
                                        .investmentCost(12_000_000.0)
                                        .build()))
                        .priceFreshness("LIVE")
                        .build();
        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY, portfolioId))
                .thenReturn(Optional.of(documentNav));
        when(portfolioHoldingsService.getPortfolioHoldings(userId, portfolioId, TimeInterval.ONE_DAY, true))
                .thenReturn(liveHoldings);
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble()))
                .thenReturn(PortfolioSummaryV1.builder()
                        .currentValue(13_064_277.09)
                        .investmentValue(12_000_000.0)
                        .todayGainLoss(-33_083.0)
                        .build());
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result =
                portfolioOverviewService.overviewPortfolio(userId, portfolioId, TimeInterval.ONE_DAY);

        assertEquals(13_064_277.09, result.getCurrentValue(), 0.01);
        assertEquals("LIVE", result.getPriceFreshness());
        verify(portfolioHoldingsService).getPortfolioHoldings(userId, portfolioId, TimeInterval.ONE_DAY, true);
    }

    @Test
    void overviewPortfolio_outsideCashHours_sticksDocumentNav() {
        String userId = "user-1";
        when(cashSessionClock.isCashOpen()).thenReturn(false);
        PortfolioSummaryV1 documentNav = PortfolioSummaryV1.builder()
                .currentValue(12_902_008.49)
                .priceFreshness("AS_OF")
                .lastUpdated(LocalDateTime.now(ZoneId.of("Asia/Kolkata")).minusHours(2))
                .build();
        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY))
                .thenReturn(Optional.of(documentNav));
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, TimeInterval.ONE_DAY);

        assertEquals(12_902_008.49, result.getCurrentValue(), 0.01);
        assertEquals("AS_OF", result.getPriceFreshness());
        verifyNoInteractions(portfolioHoldingsService);
    }

    @Test
    void overviewPortfolio_cashOpen_staleLive_reprices() {
        String userId = "user-1";
        PortfolioSummaryV1 staleLive = PortfolioSummaryV1.builder()
                .currentValue(11_000_000.0)
                .priceFreshness("LIVE")
                .lastUpdated(LocalDateTime.now(ZoneId.of("Asia/Kolkata")).minusSeconds(400))
                .build();
        com.portfolio.model.portfolio.PortfolioHoldings liveHoldings =
                com.portfolio.model.portfolio.PortfolioHoldings.builder()
                        .equityHoldings(List.of(
                                com.portfolio.model.portfolio.EquityHoldings.builder()
                                        .symbol("RELIANCE")
                                        .currentValue(13_064_277.09)
                                        .investmentCost(12_000_000.0)
                                        .build()))
                        .priceFreshness("LIVE")
                        .build();
        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY))
                .thenReturn(Optional.of(staleLive));
        when(portfolioHoldingsService.getPortfolioHoldings(userId, TimeInterval.ONE_DAY, true))
                .thenReturn(liveHoldings);
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble()))
                .thenReturn(PortfolioSummaryV1.builder()
                        .currentValue(13_064_277.09)
                        .investmentValue(12_000_000.0)
                        .build());
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, TimeInterval.ONE_DAY);

        assertEquals(13_064_277.09, result.getCurrentValue(), 0.01);
        verify(portfolioHoldingsService, atLeastOnce())
                .getPortfolioHoldings(userId, TimeInterval.ONE_DAY, true);
    }

    @Test
    void overviewPortfolio_cashOpen_swrWithin300s_returnsCachedWithoutBlocking() {
        String userId = "user-swr";
        PortfolioSummaryV1 swrLive = PortfolioSummaryV1.builder()
                .currentValue(11_500_000.0)
                .priceFreshness("LIVE")
                .lastUpdated(LocalDateTime.now(ZoneId.of("Asia/Kolkata")).minusSeconds(120))
                .build();
        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY))
                .thenReturn(Optional.of(swrLive));
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, TimeInterval.ONE_DAY);

        assertEquals(11_500_000.0, result.getCurrentValue(), 0.01);
    }

    @Test
    void overviewPortfolio_householdPersona_preservesPersonaOnStaleReprice() {
        String userId = "user-hh";
        PortfolioSummaryV1 stale = PortfolioSummaryV1.builder()
                .currentValue(5_000_000.0)
                .priceFreshness("LIVE")
                .lastUpdated(LocalDateTime.now(ZoneId.of("Asia/Kolkata")).minusSeconds(400))
                .build();
        com.portfolio.model.portfolio.PortfolioHoldings hhHoldings =
                com.portfolio.model.portfolio.PortfolioHoldings.builder()
                        .equityHoldings(List.of(
                                com.portfolio.model.portfolio.EquityHoldings.builder()
                                        .symbol("TCS")
                                        .currentValue(6_200_000.0)
                                        .investmentCost(5_000_000.0)
                                        .build()))
                        .priceFreshness("LIVE")
                        .build();
        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY, "all:household"))
                .thenReturn(Optional.of(stale));
        when(portfolioHoldingsService.getPortfolioHoldings(userId, TimeInterval.ONE_DAY, true, "household"))
                .thenReturn(hhHoldings);
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble()))
                .thenReturn(PortfolioSummaryV1.builder()
                        .currentValue(6_200_000.0)
                        .investmentValue(5_000_000.0)
                        .build());
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(
                userId, "all:household", TimeInterval.ONE_DAY);

        assertEquals(6_200_000.0, result.getCurrentValue(), 0.01);
        verify(portfolioHoldingsService).getPortfolioHoldings(userId, TimeInterval.ONE_DAY, true, "household");
    }

    @Test
    void overviewPortfolio_CacheMiss_Success() {
        String userId = "user-1";
        PortfolioModelV1 p1 = new PortfolioModelV1();
        p1.setId(UUID.randomUUID());
        p1.setBrokerType(BrokerType.ZERODHA);
        p1.setTotalValue(1000.0);

        when(portfolioSummaryRedisService.getLatestSummary(userId, TimeInterval.ONE_DAY))
                .thenReturn(Optional.empty());
        when(portfolioService.getPortfoliosByUserId(userId)).thenReturn(List.of(p1));
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble())).thenReturn(PortfolioSummaryV1.builder().build());
        when(portfolioMapper.toPortfolioModelV1(any(PortfolioModelV1.class))).thenReturn(com.portfolio.model.portfolio.v1.BrokerPortfolioSummary.builder().build());
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, TimeInterval.ONE_DAY);

        assertNotNull(result);
        verify(portfolioSummaryRedisService).cachePortfolioSummary(any(), eq(userId), any(), isNull());
    }

    @Test
    void overviewPortfolio_SpecificId_Success() {
        String userId = "user-1";
        UUID portId = UUID.randomUUID();
        PortfolioModelV1 p1 = new PortfolioModelV1();
        p1.setId(portId);
        p1.setOwner(userId);
        p1.setBrokerType(BrokerType.ZERODHA);
        p1.setTotalValue(500.0);

        when(portfolioService.getPortfolioById(portId)).thenReturn(p1);
        when(portfolioHoldingsService.getPortfolioHoldings(eq(userId), eq(portId.toString()), any(), eq(true)))
                .thenReturn(com.portfolio.model.portfolio.PortfolioHoldings.builder()
                        .equityHoldings(List.of())
                        .build());
        when(portfolioCalculator.calculateSummary(anyList(), anyDouble())).thenReturn(PortfolioSummaryV1.builder().build());
        when(portfolioMapper.toPortfolioModelV1(any(PortfolioModelV1.class))).thenReturn(com.portfolio.model.portfolio.v1.BrokerPortfolioSummary.builder().build());
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, portId.toString(), TimeInterval.ONE_DAY);

        assertNotNull(result);
    }

    @Test
    void overviewPortfolio_NoPortfolios_ReturnsEmptySummary() {
        String userId = "user-none";
        when(portfolioService.getPortfoliosByUserId(userId)).thenReturn(Collections.emptyList());
        lenient().when(flowLogger.start(anyString(), any())).thenReturn(mock(FlowSpan.class));

        PortfolioSummaryV1 result = portfolioOverviewService.overviewPortfolio(userId, TimeInterval.ONE_DAY);

        assertNotNull(result);
        assertEquals(0.0, result.getCurrentValue());
        assertNull(result.getInvestmentValue());
    }
}
