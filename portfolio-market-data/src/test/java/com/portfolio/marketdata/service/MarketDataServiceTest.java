package com.portfolio.marketdata.service;

import com.portfolio.marketdata.client.MarketDataApiClient;
import com.portfolio.marketdata.model.MarketDataResponse;
import com.portfolio.marketdata.model.MarketDataResponseWrapper;
import com.portfolio.model.market.MarketData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;

import java.util.concurrent.Executor;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MarketDataServiceTest {

    @Mock
    private MarketDataApiClient marketDataApiClient;

    @Mock
    private com.portfolio.redis.service.PortfolioMarketDataRedisService portfolioMarketDataRedisService;

    @Mock
    private com.am.common.amcommondata.service.price.StockPriceMongoService stockPriceMongoService;

    @Mock
    private com.am.common.amcommondata.service.price.StockPriceHistoryMongoService stockPriceHistoryMongoService;

    private Executor taskExecutor = Runnable::run;
    private Executor externalApiExecutor = Runnable::run;

    private MarketDataService marketDataService;

    @BeforeEach
    void setUp() {
        marketDataService = new MarketDataService(marketDataApiClient, portfolioMarketDataRedisService, stockPriceMongoService, stockPriceHistoryMongoService, taskExecutor, externalApiExecutor);
    }

    @Test
    void getOhlcData_Success() {
        List<String> symbols = List.of("TCS");
        MarketDataResponseWrapper wrapper = new MarketDataResponseWrapper();
        MarketDataResponse response = new MarketDataResponse();
        response.setLastPrice(3300.0);
        wrapper.setData(Map.of("NSE:TCS", response));

        when(marketDataApiClient.getOhlcData(eq(symbols), anyString(), anyBoolean()))
                .thenReturn(Mono.just(wrapper));

        Map<String, MarketData> result = marketDataService.getOhlcData(symbols, false);

        assertNotNull(result);
        assertTrue(result.containsKey("TCS"));
        assertEquals(3300.0, result.get("TCS").getLastPrice());
    }

    @Test
    void getCurrentPrices_Success() {
        List<String> symbols = List.of("INFY");
        MarketDataResponseWrapper wrapper = new MarketDataResponseWrapper();
        MarketDataResponse resp = new MarketDataResponse();
        resp.setLastPrice(1500.0);
        wrapper.setData(Map.of("INFY", resp));

        when(marketDataApiClient.getOhlcData(anyList(), anyString(), anyBoolean()))
                .thenReturn(Mono.just(wrapper));

        Map<String, Double> prices = marketDataService.getCurrentPrices(symbols);

        assertEquals(1500.0, prices.get("INFY"));
    }

    @Test
    void getMarketData_EmptyList_ReturnsEmptyMap() {
        Map<String, MarketData> result = marketDataService.getMarketData(List.of());
        assertTrue(result.isEmpty());
    }

    @Test
    void getOhlcData_WithEmptySymbols_FiltersThemOut() {
        List<String> symbols = List.of("TCS", "", " ");
        MarketDataResponseWrapper wrapper = new MarketDataResponseWrapper();
        MarketDataResponse response = new MarketDataResponse();
        response.setLastPrice(3300.0);
        wrapper.setData(Map.of("NSE:TCS", response));

        when(marketDataApiClient.getOhlcData(eq(List.of("TCS")), anyString(), anyBoolean()))
                .thenReturn(Mono.just(wrapper));

        Map<String, MarketData> result = marketDataService.getOhlcData(symbols, false);

        assertNotNull(result);
        assertTrue(result.containsKey("TCS"));
        assertEquals(3300.0, result.get("TCS").getLastPrice());
    }

    @Test
    void getMarketData_whenCashClosed_skipsRedis_usesMongoThenOhlc() {
        when(portfolioMarketDataRedisService.isCashMarketHours()).thenReturn(false);
        when(stockPriceMongoService.getPrices(eq(List.of("GROWWDEFNC"))))
                .thenReturn(Map.of());

        MarketDataResponseWrapper wrapper = new MarketDataResponseWrapper();
        MarketDataResponse response = new MarketDataResponse();
        response.setLastPrice(98.09);
        wrapper.setData(Map.of("GROWWDEFNC", response));

        when(marketDataApiClient.getOhlcData(eq(List.of("GROWWDEFNC")), anyString(), anyBoolean()))
                .thenReturn(Mono.just(wrapper));

        Map<String, MarketData> result = marketDataService.getMarketData(List.of("GROWWDEFNC"));

        assertEquals(98.09, result.get("GROWWDEFNC").getLastPrice());
        verify(portfolioMarketDataRedisService, never()).getMarketData(anyList());
        verify(stockPriceMongoService).getPrices(anyList());
        verify(portfolioMarketDataRedisService).cacheMarketData(anyMap());
    }

    @Test
    void getMarketData_whenCashClosed_prefersMongoWithoutOhlc() {
        when(portfolioMarketDataRedisService.isCashMarketHours()).thenReturn(false);
        com.am.common.amcommondata.document.price.StockPriceDocument doc =
                com.am.common.amcommondata.document.price.StockPriceDocument.builder()
                        .symbol("GROWWDEFNC")
                        .lastPrice(96.33)
                        .previousClose(95.0)
                        .timestamp(System.currentTimeMillis())
                        .updatedAt(java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata"))
                                .withHour(16))
                        .build();
        when(stockPriceMongoService.getPrices(eq(List.of("GROWWDEFNC"))))
                .thenReturn(Map.of("GROWWDEFNC", doc));

        Map<String, MarketData> result = marketDataService.getMarketData(List.of("GROWWDEFNC"));

        assertEquals(96.33, result.get("GROWWDEFNC").getLastPrice());
        verify(marketDataApiClient, never()).getOhlcData(anyList(), anyString(), anyBoolean());
        verify(portfolioMarketDataRedisService, never()).getMarketData(anyList());
    }

    @Test
    void getMarketData_l1Hit_skipsDownstream() {
        MarketData cached = MarketData.builder()
                .symbol("INFY")
                .lastPrice(1500.0)
                .previousClose(1490.0)
                .build();
        // Prime L1 via cash-open redis path
        when(portfolioMarketDataRedisService.isCashMarketHours()).thenReturn(true);
        when(portfolioMarketDataRedisService.getMarketData(eq(List.of("INFY"))))
                .thenReturn(Map.of("INFY", cached));
        marketDataService.getMarketData(List.of("INFY"));

        // Second call should be L1 only
        Map<String, MarketData> second = marketDataService.getMarketData(List.of("INFY"));
        assertEquals(1500.0, second.get("INFY").getLastPrice());
        verify(portfolioMarketDataRedisService, org.mockito.Mockito.times(1)).getMarketData(anyList());
        verify(marketDataApiClient, never()).getOhlcData(anyList(), anyString(), anyBoolean());
    }

    @Test
    void getMarketData_whenCashOpen_usesRedisLastTrade() {
        when(portfolioMarketDataRedisService.isCashMarketHours()).thenReturn(true);
        MarketData cached = MarketData.builder()
                .symbol("GROWWDEFNC")
                .lastPrice(96.33)
                .previousClose(95.0)
                .build();
        when(portfolioMarketDataRedisService.getMarketData(eq(List.of("GROWWDEFNC"))))
                .thenReturn(Map.of("GROWWDEFNC", cached));

        Map<String, MarketData> result = marketDataService.getMarketData(List.of("GROWWDEFNC"));

        assertEquals(96.33, result.get("GROWWDEFNC").getLastPrice());
        verify(marketDataApiClient, never()).getOhlcData(anyList(), anyString(), anyBoolean());
    }

    @Test
    void getHistoricalCharts_1D_preservesMongoCandlesWhenApiFailsAndCachesMiss() {
        long now = System.currentTimeMillis();
        var tick = com.am.common.amcommondata.document.price.StockPriceHistoryDocument.builder()
                .symbol("RELIANCE")
                .price(1300.0)
                .timestampMinute(now)
                .build();
        when(stockPriceHistoryMongoService.getIntradayHistory(anyList(), anyLong()))
                .thenReturn(Map.of("RELIANCE", List.of(tick)));
        when(marketDataApiClient.getHistoricalCharts(anyList(), eq("1D")))
                .thenReturn(Mono.error(new RuntimeException("simulated upstream timeout")));
        when(stockPriceMongoService.getPrices(anyList())).thenReturn(Map.of());

        var first = marketDataService.getHistoricalCharts(List.of("RELIANCE", "NSDL"), "1D");
        assertNotNull(first);
        assertTrue(first.getData().containsKey("RELIANCE"));
        assertEquals(1300.0, first.getData().get("RELIANCE").getDataPoints().get(0).getClose());

        // Second call for NSDL alone should hit the 2-min miss cache and skip external API
        marketDataService.getHistoricalCharts(List.of("NSDL"), "1D");
        verify(marketDataApiClient, org.mockito.Mockito.times(1)).getHistoricalCharts(anyList(), eq("1D"));
    }
}
