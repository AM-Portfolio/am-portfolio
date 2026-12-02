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

    @org.springframework.beans.factory.annotation.Value("${KAFKA_STOCK_AUDIT_SYMBOLS:}")
    private String auditSymbolsCsv;

    private volatile java.util.Set<String> auditSymbols;

    private boolean isAudited(String symbol) {
        java.util.Set<String> cached = auditSymbols;
        if (cached == null) {
            cached = auditSymbolsCsv == null || auditSymbolsCsv.isBlank()
                    ? java.util.Set.of()
                    : java.util.Arrays.stream(auditSymbolsCsv.split(","))
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .map(s -> s.toUpperCase(java.util.Locale.ROOT))
                            .collect(java.util.stream.Collectors.toUnmodifiableSet());
            auditSymbols = cached;
        }
        return !cached.isEmpty() && cached.contains(symbol.toUpperCase(java.util.Locale.ROOT));
    }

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
                  containerFactory = "stockPriceBatchKafkaListenerContainerFactory")
    public void consumeBatch(List<String> messages, Acknowledgment acknowledgment) {
        if (messages == null || messages.isEmpty()) {
            if (acknowledgment != null) {
                acknowledgment.acknowledge();
            }
            return;
        }
        try {
            Map<String, StockPriceDocument> latestBySymbol = new java.util.LinkedHashMap<>();
            long nowMs = System.currentTimeMillis();
            LocalDateTime nowDt = LocalDateTime.now();
            int parseErrors = 0;

            for (String message : messages) {
                if (message == null || message.isBlank()) {
                    continue;
                }
                log.debug("Received stock price update message: {}", message);
                try {
                    StockPriceUpdateEvent event = objectMapper.readValue(message, StockPriceUpdateEvent.class);
                    if (event == null || event.getData() == null || event.getData().isEmpty()) {
                        continue;
                    }
                    for (StockPriceUpdateEvent.StockPriceData sd : event.getData()) {
                        if (sd == null || sd.getSymbol() == null) {
                            continue;
                        }
                        String sym = cleanSymbol(sd.getSymbol());
                        if (sym == null || sym.isBlank()) {
                            continue;
                        }
                        if (isAudited(sym)) {
                            log.info("[PriceAudit] symbol={} lastPrice={} previousClose={} change={} changePercent={}",
                                    sym, sd.getLastPrice(), sd.getPreviousClose(), sd.getChange(), sd.getChangePercent());
                        }
                        StockPriceDocument doc = StockPriceDocument.builder()
                                .symbol(sym)
                                .lastPrice(sd.getLastPrice())
                                .previousClose(sd.getPreviousClose())
                                .openPrice(sd.getOpen())
                                .highPrice(sd.getDayHigh())
                                .lowPrice(sd.getDayLow())
                                .change(sd.getChange())
                                .changePercent(sd.getChangePercent())
                                .exchange(sd.getExchange())
                                .timestamp(nowMs)
                                .updatedAt(nowDt)
                                .build();
                        latestBySymbol.put(sym, doc);
                    }
                } catch (Exception parseEx) {
                    parseErrors++;
                    log.warn("Skipping malformed stock price message: {}", parseEx.getMessage());
                }
            }

            if (!latestBySymbol.isEmpty()) {
                List<StockPriceDocument> docs = new java.util.ArrayList<>(latestBySymbol.values());
                stockPriceMongoService.saveAll(docs);
                boolean redisOk = cacheTicksInRedis(docs);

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
                log.info("[LivePrice] Batch processed msgs={} uniqueSymbols={} redisOk={} parseErrors={}",
                        messages.size(), docs.size(), redisOk, parseErrors);
            }

            if (acknowledgment != null) {
                acknowledgment.acknowledge();
            }
        } catch (Exception e) {
            log.error("Failed to process stock price batch (size={}): {}", messages.size(), e.getMessage(), e);
            if (acknowledgment != null) {
                acknowledgment.nack(0, java.time.Duration.ofSeconds(5));
            }
        }
    }

    private boolean cacheTicksInRedis(List<StockPriceDocument> docs) {
        PortfolioMarketDataRedisService redis =
                marketDataRedis != null ? marketDataRedis.getIfAvailable() : null;
        if (docs == null || docs.isEmpty()) {
            return false;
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
        if (batch.isEmpty()) {
            return false;
        }
        boolean redisOk = false;
        if (redis != null) {
            try {
                redisOk = redis.cacheMarketData(batch);
            } catch (Exception e) {
                log.warn("[LivePrice] Redis quote warm failed: {}", e.getMessage());
            }
        }
        // Always refresh in-pod L1 cache so holdings/overview see fresh ticks even if Redis is degraded
        com.portfolio.marketdata.service.MarketDataService mdService =
                marketDataService != null ? marketDataService.getIfAvailable() : null;
        if (mdService != null) {
            mdService.refreshLocalCache(batch);
            log.debug("[L1Sync] Refreshed L1 cache for {} symbols", batch.size());
        }
        return redisOk;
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
