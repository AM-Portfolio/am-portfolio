package com.portfolio.kafka.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.kafka.support.Acknowledgment;

import com.am.common.amcommondata.document.price.StockPriceDocument;
import com.am.common.amcommondata.service.price.StockPriceHistoryMongoService;
import com.am.common.amcommondata.service.price.StockPriceMongoService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.marketdata.service.MarketDataService;
import com.portfolio.redis.service.PortfolioMarketDataRedisService;
import com.portfolio.redis.session.CashSessionClock;

@ExtendWith(MockitoExtension.class)
class StockPriceUpdateConsumerServiceTest {

    private static final LocalDate DEC_1 = LocalDate.of(2026, 12, 1);
    private static final long TICK_EPOCH_DEC_2_1527_IST =
            ZonedDateTime.of(2026, 12, 2, 15, 27, 44, 0, PreviousCloseSession.IST).toEpochSecond();

    @Mock private StockPriceMongoService mongoService;
    @Mock private StockPriceHistoryMongoService historyService;
    @Mock private ObjectProvider<CashSessionClock> clockProvider;
    @Mock private ObjectProvider<PortfolioMarketDataRedisService> redisProvider;
    @Mock private ObjectProvider<MarketDataService> marketDataProvider;
    @Mock private CashSessionClock clock;
    @Mock private Acknowledgment ack;

    private StockPriceUpdateConsumerService consumer;

    @BeforeEach
    void setUp() {
        Executor direct = Runnable::run;
        lenient().when(clockProvider.getIfAvailable()).thenReturn(clock);
        lenient().when(clock.isCashOpen()).thenReturn(true);
        consumer = new StockPriceUpdateConsumerService(new ObjectMapper(), mongoService, historyService, direct,
                clockProvider, redisProvider, marketDataProvider);
    }

    private static String message(String previousCloseDateJson) {
        String dateField = previousCloseDateJson == null ? "" : ",\"previousCloseDate\":" + previousCloseDateJson;
        return "{\"eventType\":\"EQUITY_PRICE_UPDATE\",\"timestamp\":[2026,12,2,18,42,0,0],\"equityPrices\":[{"
                + "\"symbol\":\"TCS\",\"time\":" + TICK_EPOCH_DEC_2_1527_IST + ".0,\"lastPrice\":2480.5,"
                + "\"previousClose\":2472.1,\"change\":8.4,\"changePercent\":0.34,"
                + "\"ohlcv\":{\"open\":2470.0,\"high\":2490.0,\"low\":2465.0}" + dateField + "}]}";
    }

    @SuppressWarnings("unchecked")
    private StockPriceDocument savedDoc() {
        ArgumentCaptor<List<StockPriceDocument>> captor = ArgumentCaptor.forClass(List.class);
        verify(mongoService).saveAll(captor.capture());
        assertEquals(1, captor.getValue().size());
        return captor.getValue().get(0);
    }

    @Test
    void matchingPreviousCloseDate_isWrittenWithDate() {
        when(clock.priorSessionDateAt(any())).thenReturn(DEC_1);

        consumer.consumeBatch(List.of(message("[2026,12,1]")), ack);

        StockPriceDocument doc = savedDoc();
        assertEquals(2472.1, doc.getPreviousClose());
        assertEquals("2026-12-01", doc.getPreviousCloseDate());
        assertEquals(8.4, doc.getChange());
        verify(ack).acknowledge();
    }

    @Test
    void utcInstantOfIstMidnight_countsAsThatIstTradingDate() {
        when(clock.priorSessionDateAt(any())).thenReturn(DEC_1);

        consumer.consumeBatch(List.of(message("\"2026-11-30T18:30:00Z\"")), ack);

        StockPriceDocument doc = savedDoc();
        assertEquals(2472.1, doc.getPreviousClose());
        assertEquals("2026-12-01", doc.getPreviousCloseDate());
    }

    @Test
    void staleAndGarbageDates_areNotWrittenButLastPriceIs() {
        when(clock.priorSessionDateAt(any())).thenReturn(DEC_1);

        consumer.consumeBatch(List.of(message("\"2026-11-27\"")), ack);

        StockPriceDocument doc = savedDoc();
        assertNull(doc.getPreviousClose());
        assertNull(doc.getPreviousCloseDate());
        assertNull(doc.getChange());
        assertNull(doc.getChangePercent());
        assertEquals(2480.5, doc.getLastPrice());
        verify(ack).acknowledge();
    }

    @Test
    void unparseablePreviousCloseDate_isRejected() {
        when(clock.priorSessionDateAt(any())).thenReturn(DEC_1);

        consumer.consumeBatch(List.of(message("\"yesterday\"")), ack);

        assertNull(savedDoc().getPreviousClose());
    }

    @Test
    void missingPreviousCloseDate_isTrustedForOlderProducers() {
        consumer.consumeBatch(List.of(message(null)), ack);

        StockPriceDocument doc = savedDoc();
        assertEquals(2472.1, doc.getPreviousClose());
        assertNull(doc.getPreviousCloseDate());
        verify(clock, never()).priorSessionDateAt(any());
    }

    @Test
    void priorSessionLookupIsCachedAcrossBatches() {
        when(clock.priorSessionDateAt(any())).thenReturn(DEC_1);

        consumer.consumeBatch(List.of(message("\"2026-12-01\"")), ack);
        consumer.consumeBatch(List.of(message("\"2026-12-01\"")), ack);

        verify(clock, times(1)).priorSessionDateAt(any());
    }

    @Test
    void mongoFailure_nacksSoBatchIsRetried() {
        doThrow(new IllegalStateException("mongo down")).when(mongoService).saveAll(any());

        consumer.consumeBatch(List.of(message(null)), ack);

        verify(ack, never()).acknowledge();
        verify(ack).nack(0, Duration.ofSeconds(5));
    }

    @Test
    void afterMarketHours_skipsMongoSaveAll() {
        when(clock.isCashOpen()).thenReturn(false);
        // Tick time at 18:00 IST (after market close) must not overwrite Mongo.
        long afterCloseEpoch = ZonedDateTime.of(2026, 12, 2, 18, 0, 0, 0, java.time.ZoneId.of("Asia/Kolkata")).toEpochSecond();
        String afterCloseMsg = "{\"eventType\":\"EQUITY_PRICE_UPDATE\",\"timestamp\":[2026,12,2,18,0,0,0],\"equityPrices\":[{"
                + "\"symbol\":\"TCS\",\"time\":" + afterCloseEpoch + ".0,\"lastPrice\":2480.5,"
                + "\"previousClose\":2472.1,\"change\":8.4,\"changePercent\":0.34}]}";

        consumer.consumeBatch(List.of(afterCloseMsg), ack);

        verify(mongoService, never()).saveAll(any());
        verify(historyService, never()).saveAll(any());
        verify(ack).acknowledge();
    }

    @Test
    void exact1530ClosingTick_isPersistedWithQuoteTime() {
        when(clock.isCashOpen()).thenReturn(false);
        ZonedDateTime closingIst = ZonedDateTime.of(2026, 12, 8, 15, 30, 30, 0, java.time.ZoneId.of("Asia/Kolkata"));
        long epoch = closingIst.toEpochSecond();
        String msg = "{\"eventType\":\"EQUITY_PRICE_UPDATE\",\"timestamp\":[2026,12,8,15,30,30,0],\"equityPrices\":[{"
                + "\"symbol\":\"TCS\",\"time\":" + epoch + ".0,\"lastPrice\":2667.1,"
                + "\"previousClose\":2664.6,\"change\":2.5,\"changePercent\":0.09}]}";

        consumer.consumeBatch(List.of(msg), ack);

        StockPriceDocument doc = savedDoc();
        assertEquals(2667.1, doc.getLastPrice());
        assertEquals(2664.6, doc.getPreviousClose());
        assertEquals(closingIst.toLocalDateTime(), doc.getUpdatedAt());
        assertEquals(epoch * 1000L, doc.getTimestamp());
        verify(ack).acknowledge();
    }

    @Test
    void outOfOrderTicksInBatch_keepsLatestQuoteTime() {
        when(clock.isCashOpen()).thenReturn(false);
        ZonedDateTime newerIst = ZonedDateTime.of(2026, 12, 8, 15, 29, 0, 0, java.time.ZoneId.of("Asia/Kolkata"));
        ZonedDateTime olderIst = ZonedDateTime.of(2026, 12, 8, 10, 15, 0, 0, java.time.ZoneId.of("Asia/Kolkata"));
        String newerMsg = "{\"eventType\":\"EQUITY_PRICE_UPDATE\",\"equityPrices\":[{"
                + "\"symbol\":\"TCS\",\"time\":" + newerIst.toEpochSecond() + ".0,\"lastPrice\":2667.1,"
                + "\"previousClose\":2664.6,\"change\":2.5,\"changePercent\":0.09}]}";
        String olderMsg = "{\"eventType\":\"EQUITY_PRICE_UPDATE\",\"equityPrices\":[{"
                + "\"symbol\":\"TCS\",\"time\":" + olderIst.toEpochSecond() + ".0,\"lastPrice\":2681.0,"
                + "\"previousClose\":2500.0,\"change\":181.0,\"changePercent\":7.24}]}";

        consumer.consumeBatch(List.of(newerMsg, olderMsg), ack);

        StockPriceDocument doc = savedDoc();
        assertEquals(2667.1, doc.getLastPrice());
        assertEquals(2664.6, doc.getPreviousClose());
        assertEquals(newerIst.toLocalDateTime(), doc.getUpdatedAt());
    }
}
