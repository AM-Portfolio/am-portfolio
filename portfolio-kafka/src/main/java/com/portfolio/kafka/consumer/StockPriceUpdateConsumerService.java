package com.portfolio.kafka.consumer;

import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;

import com.portfolio.model.events.StockPriceUpdateEvent;
import com.am.common.amcommondata.document.price.StockPriceDocument;
import com.am.common.amcommondata.service.price.StockPriceMongoService;
import com.portfolio.model.market.MarketData;
import com.portfolio.model.util.SymbolResolver;
import com.portfolio.redis.service.PortfolioMarketDataRedisService;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.springframework.beans.factory.annotation.Qualifier;
import java.util.concurrent.Executor;

@Slf4j
@Service
@ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = false)
public class StockPriceUpdateConsumerService {

    private final ObjectMapper objectMapper;
    private final StockPriceMongoService stockPriceMongoService;
    private final com.am.common.amcommondata.service.price.StockPriceHistoryMongoService stockPriceHistoryMongoService;
    
    @Qualifier("historyWriterExecutor")
    private final Executor historyWriterExecutor;

    private final org.springframework.beans.factory.ObjectProvider<com.portfolio.redis.session.CashSessionClock> cashSessionClock;
    private final org.springframework.beans.factory.ObjectProvider<PortfolioMarketDataRedisService> marketDataRedis;
    private final org.springframework.beans.factory.ObjectProvider<com.portfolio.marketdata.service.MarketDataService> marketDataService;

    public StockPriceUpdateConsumerService(
            ObjectMapper objectMapper,
            StockPriceMongoService stockPriceMongoService,
            com.am.common.amcommondata.service.price.StockPriceHistoryMongoService stockPriceHistoryMongoService,
            @Qualifier("historyWriterExecutor") Executor historyWriterExecutor,
            org.springframework.beans.factory.ObjectProvider<com.portfolio.redis.session.CashSessionClock> cashSessionClock,
            org.springframework.beans.factory.ObjectProvider<PortfolioMarketDataRedisService> marketDataRedis,
            org.springframework.beans.factory.ObjectProvider<com.portfolio.marketdata.service.MarketDataService> marketDataService) {
        this.objectMapper = objectMapper;
        this.stockPriceMongoService = stockPriceMongoService;
        this.stockPriceHistoryMongoService = stockPriceHistoryMongoService;
        this.historyWriterExecutor = historyWriterExecutor;
        this.cashSessionClock = cashSessionClock;
        this.marketDataRedis = marketDataRedis;
        this.marketDataService = marketDataService;
    }

    private boolean isMarketHours() {
        com.portfolio.redis.session.CashSessionClock clock =
                cashSessionClock != null ? cashSessionClock.getIfAvailable() : null;
        if (clock != null) {
            return clock.isCashOpen();
        }
        return PortfolioMarketDataRedisService.isCashMarketHours(
                ZonedDateTime.now(ZoneId.of("Asia/Kolkata")));
    }

    @KafkaListener(topics = "${app.kafka.stock.topic:${app.kafka.stock.consumer.topic:am-stock-price-update}}", 
                  groupId = "${app.kafka.stock.consumer.id:am-stock-group.v2}",
                  containerFactory = "kafkaListenerContainerFactory")
    public void consume(String message, Acknowledgment acknowledgment) {
        try {
            log.info("Received stock price update message: {}", message);
            
            StockPriceUpdateEvent event = objectMapper.readValue(message, StockPriceUpdateEvent.class);
            log.info("Converted to stock price event: {}", event);
            
            processStockPriceUpdate(event);
            
            if (acknowledgment != null) {
                acknowledgment.acknowledge();
            }
            log.info("Stock price update processed and acknowledged successfully");
        } catch (Exception e) {
            log.error("Failed to process stock price update message: {}. Error: {}", message, e.getMessage(), e);
            if (acknowledgment != null) {
                acknowledgment.nack(java.time.Duration.ofSeconds(5));
                log.info("Message nacked and will be retried");
            }
        }
    }

    private void processStockPriceUpdate(StockPriceUpdateEvent event) {
        if (event != null && event.getData() != null && !event.getData().isEmpty()) {
            List<StockPriceDocument> docs = new java.util.ArrayList<>();
            for (StockPriceUpdateEvent.StockPriceData sd : event.getData()) {
                if (sd != null && sd.getSymbol() != null) {
                    StockPriceDocument doc = StockPriceDocument.builder()
                        .symbol(cleanSymbol(sd.getSymbol()))
                        .lastPrice(sd.getLastPrice())
                        .previousClose(sd.getPreviousClose())
                        .openPrice(sd.getOpen())
                        .highPrice(sd.getDayHigh())
                        .lowPrice(sd.getDayLow())
                        .change(sd.getChange())
                        .changePercent(sd.getChangePercent())
                        .exchange(sd.getExchange())
                        .timestamp(System.currentTimeMillis())
                        .updatedAt(LocalDateTime.now())
                        .build();
                    docs.add(doc);
                }
            }
            if (!docs.isEmpty()) {
                stockPriceMongoService.saveAll(docs);
                // Warm quote L1 so Overview/Heatmap see ticks without waiting for API fetch.
                cacheTicksInRedis(docs);

                // HISTORY WRITE — fire-and-forget, market hours only, never blocks consumer
                if (isMarketHours()) {
                    final List<StockPriceDocument> snapshot = List.copyOf(docs);
                    CompletableFuture.runAsync(() -> {
                        try {
                            stockPriceHistoryMongoService.saveAll(snapshot);
                        } catch (Exception e) {
                            log.warn("[PriceHistory] Non-critical: history tick failed: {}", e.getMessage());
                        }
                    }, historyWriterExecutor);
                }
            }
        }
    }

    private void cacheTicksInRedis(List<StockPriceDocument> docs) {
        PortfolioMarketDataRedisService redis =
                marketDataRedis != null ? marketDataRedis.getIfAvailable() : null;
        if (redis == null || docs == null || docs.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        Map<String, MarketData> batch = new HashMap<>();
        for (StockPriceDocument doc : docs) {
            if (doc == null || doc.getSymbol() == null || doc.getLastPrice() == null) {
                continue;
            }
            double last = doc.getLastPrice();
            double open = doc.getOpenPrice() != null ? doc.getOpenPrice() : last;
            double high = doc.getHighPrice() != null ? doc.getHighPrice() : last;
            double low = doc.getLowPrice() != null ? doc.getLowPrice() : last;
            double close = doc.getPreviousClose() != null ? doc.getPreviousClose() : last;
            MarketData md = MarketData.fromOhlc(doc.getSymbol(), 0L, last, open, high, low, close);
            md.setPreviousClose(doc.getPreviousClose());
            md.setTimestamp(now);
            batch.put(doc.getSymbol(), md);
        }
        if (!batch.isEmpty()) {
            try {
                redis.cacheMarketData(batch);
                log.info("[LivePrice] Cached {} quotes to Redis", batch.size());
                
                // Phase 4.1 Sprint 1: Refresh L1 cache on this pod for immediate holdings freshness
                if (isMarketHours()) {
                    com.portfolio.marketdata.service.MarketDataService mdService =
                            marketDataService != null ? marketDataService.getIfAvailable() : null;
                    if (mdService != null) {
                        mdService.refreshLocalCache(batch);
                        log.info("[L1Sync] Triggered L1 refresh for {} symbols", batch.size());
                    }
                }
            } catch (Exception e) {
                log.warn("[LivePrice] Redis quote warm failed: {}", e.getMessage());
            }
        }
    }

    String cleanSymbol(String symbol) {
        if (symbol == null || symbol.isEmpty()) {
            return symbol;
        }

        int colonIndex = symbol.indexOf(':');
        String cleaned = symbol;
        if (colonIndex > 0 && colonIndex < symbol.length() - 1) {
            cleaned = symbol.substring(colonIndex + 1);
        }

        return SymbolResolver.normalize(cleaned);
    }
}
