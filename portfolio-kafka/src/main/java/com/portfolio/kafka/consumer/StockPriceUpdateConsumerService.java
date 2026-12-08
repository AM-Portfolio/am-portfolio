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

    private static final long PRIOR_SESSION_TTL_MS = 10 * 60 * 1000L;
    private static final int PRIOR_SESSION_CACHE_MAX = 64;
    private static final int REJECT_SAMPLE_LIMIT = 3;

    private record CachedPrior(java.time.LocalDate date, long expiresAtMs) {
    }

    private final java.util.concurrent.ConcurrentHashMap<String, CachedPrior> priorSessionCache = new java.util.concurrent.ConcurrentHashMap<>();

    private java.time.LocalDate expectedPriorSession(ZonedDateTime quoteTimeIst) {
        String key = quoteTimeIst.toLocalDate()
                + (PreviousCloseSession.sessionStarted(quoteTimeIst) ? "/live" : "/pre");
        long now = System.currentTimeMillis();
        CachedPrior cached = priorSessionCache.get(key);
        if (cached != null && cached.expiresAtMs() > now) {
            return cached.date();
        }
        com.portfolio.redis.session.CashSessionClock clock = cashSessionClock != null
                ? cashSessionClock.getIfAvailable()
                : null;
        java.time.LocalDate prior;
        try {
            prior = clock != null
                    ? clock.priorSessionDateAt(quoteTimeIst)
                    : PreviousCloseSession.weekdayPriorSession(quoteTimeIst);
        } catch (Exception e) {
            log.warn("[PrevClose] calendar prior-session lookup failed, using weekday fallback: {}", e.getMessage());
            prior = PreviousCloseSession.weekdayPriorSession(quoteTimeIst);
        }
        if (priorSessionCache.size() >= PRIOR_SESSION_CACHE_MAX) {
            priorSessionCache.clear();
        }
        priorSessionCache.put(key, new CachedPrior(prior, now + PRIOR_SESSION_TTL_MS));
        return prior;
    }

    private PreviousCloseSession.Verdict previousCloseVerdict(
            StockPriceUpdateEvent.StockPriceData sd, ZonedDateTime quoteTimeIst) {
        if (sd.getPreviousClose() == null || sd.getPreviousCloseDate() == null) {
            return PreviousCloseSession.Verdict.UNVERIFIED;
        }
        return PreviousCloseSession.check(sd.getPreviousCloseDate(), expectedPriorSession(quoteTimeIst));
    }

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
        com.portfolio.redis.session.CashSessionClock clock = cashSessionClock != null
                ? cashSessionClock.getIfAvailable()
                : null;
        if (clock != null) {
            return clock.isCashOpen();
        }
        return PortfolioMarketDataRedisService.isCashMarketHours(
                ZonedDateTime.now(ZoneId.of("Asia/Kolkata")));
    }

    @KafkaListener(topics = "${app.kafka.stock.topic:${app.kafka.stock.consumer.topic:am-stock-price-update}}", groupId = "${app.kafka.stock.consumer.id:am-stock-group.v2}", containerFactory = "stockPriceBatchKafkaListenerContainerFactory")
    public void consumeBatch(List<String> messages, Acknowledgment acknowledgment) {
        if (messages == null || messages.isEmpty()) {
            if (acknowledgment != null) {
                acknowledgment.acknowledge();
            }
            return;
        }
        try {
            Map<String, StockPriceDocument> latestBySymbol = new java.util.LinkedHashMap<>();
             Map<String, StockPriceDocument> sessionBySymbol = new java.util.LinkedHashMap<>();
            long nowMs = System.currentTimeMillis();
            ZonedDateTime nowIst = ZonedDateTime.now(PreviousCloseSession.IST);
            int parseErrors = 0;
            int prevVerified = 0;
            int prevUnverified = 0;
            List<String> rejectedSamples = new java.util.ArrayList<>();
            int prevRejected = 0;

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
                        ZonedDateTime quoteTime = PreviousCloseSession.quoteTimeIst(sd.getTime(), event.getTimestamp(),
                                nowIst);
                        PreviousCloseSession.Verdict verdict = previousCloseVerdict(sd, quoteTime);
                        if (isAudited(sym)) {
                            log.info("[PriceAudit] symbol={} lastPrice={} previousClose={} previousCloseDate={} "
                                    + "quoteTimeIst={} verdict={} change={} changePercent={}",
                                    sym, sd.getLastPrice(), sd.getPreviousClose(), sd.getPreviousCloseDate(),
                                    quoteTime, verdict, sd.getChange(), sd.getChangePercent());
                        }
                        boolean usePrev = verdict != PreviousCloseSession.Verdict.REJECTED;
                        switch (verdict) {
                            case VERIFIED -> prevVerified++;
                            case UNVERIFIED -> prevUnverified++;
                            case REJECTED -> {
                                prevRejected++;
                                if (rejectedSamples.size() < REJECT_SAMPLE_LIMIT) {
                                    rejectedSamples.add(sym + "(prevCloseDate=" + sd.getPreviousCloseDate()
                                            + ",expected=" + expectedPriorSession(quoteTime) + ")");
                                }
                            }
                        }
                        java.time.LocalDate prevDate = verdict == PreviousCloseSession.Verdict.VERIFIED
                                ? PreviousCloseSession.parseSessionDate(sd.getPreviousCloseDate())
                                : null;
                        long tickMs = quoteTime != null ? quoteTime.toInstant().toEpochMilli() : nowMs;
                        LocalDateTime tickDt = quoteTime != null
                                ? quoteTime.withZoneSameInstant(PreviousCloseSession.IST).toLocalDateTime()
                                : nowIst.toLocalDateTime();
                        StockPriceDocument doc = StockPriceDocument.builder()
                                .symbol(sym)
                                .lastPrice(sd.getLastPrice())
                                .previousClose(usePrev ? sd.getPreviousClose() : null)
                                .previousCloseDate(prevDate != null ? prevDate.toString() : null)
                                .openPrice(sd.getOpen())
                                .highPrice(sd.getDayHigh())
                                .lowPrice(sd.getDayLow())
                                .change(usePrev ? sd.getChange() : null)
                                .changePercent(usePrev ? sd.getChangePercent() : null)
                                .exchange(sd.getExchange())
                                .timestamp(tickMs)
                                .updatedAt(tickDt)
                                .build();
                        putIfNewer(latestBySymbol, sym, doc);
                        if (isSessionTick(quoteTime)) {
                            putIfNewer(sessionBySymbol, sym, doc);
                        }
                    }
                } catch (Exception parseEx) {
                    parseErrors++;
                    log.warn("Skipping malformed stock price message: {}", parseEx.getMessage());
                }
            }

            if (!latestBySymbol.isEmpty()) {
                List<StockPriceDocument> docs = new java.util.ArrayList<>(latestBySymbol.values());
                boolean marketOpenNow = isMarketHours();
                // Refresh Redis and L1 caches during live market hours only so draining an
                // after-hours backlog never saturates Redis pipelines.
                boolean redisOk = marketOpenNow && cacheTicksInRedis(docs);

                // Persist to Mongo stock_prices_cache & history ONLY for ticks from market hours
                // (09:15-15:30 IST) so after-hours ticks never overwrite closing prices while
                // catching up a late market-session backlog still updates Mongo.
                if (!sessionBySymbol.isEmpty()) {
                    List<StockPriceDocument> sessionDocs = new java.util.ArrayList<>(sessionBySymbol.values());
                    stockPriceMongoService.saveAll(sessionDocs);
                    final List<StockPriceDocument> snapshot = List.copyOf(sessionDocs);
                    CompletableFuture.runAsync(() -> {
                        try {
                            stockPriceHistoryMongoService.saveAll(snapshot);
                        } catch (Exception e) {
                            log.warn("[PriceHistory] Non-critical: history tick failed: {}", e.getMessage());
                        }
                    }, historyWriterExecutor);
                }
                if (prevRejected > 0) {
                    log.warn("[PrevClose] rejected previousClose (date mismatch) count={} samples={}",
                            prevRejected, rejectedSamples);
                }
                log.debug("[LivePrice] Batch processed msgs={} uniqueSymbols={} redisOk={} parseErrors={} "
                        + "prevVerified={} prevUnverified={} prevRejected={}",
                        messages.size(), docs.size(), redisOk, parseErrors,
                        prevVerified, prevUnverified, prevRejected);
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
        PortfolioMarketDataRedisService redis = marketDataRedis != null ? marketDataRedis.getIfAvailable() : null;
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
        // Always refresh in-pod L1 cache so holdings/overview see fresh ticks even if
        // Redis is degraded
        com.portfolio.marketdata.service.MarketDataService mdService = marketDataService != null
                ? marketDataService.getIfAvailable()
                : null;
        if (mdService != null) {
            mdService.refreshLocalCache(batch);
            log.debug("[L1Sync] Refreshed L1 cache for {} symbols", batch.size());
        }
        return redisOk;
    }

    private static void putIfNewer(
            Map<String, StockPriceDocument> map, String sym, StockPriceDocument incoming) {
        StockPriceDocument existing = map.get(sym);
        if (existing == null || existing.getTimestamp() == null || incoming.getTimestamp() == null
                || incoming.getTimestamp() >= existing.getTimestamp()) {
            map.put(sym, incoming);
        }
    }

    private boolean isSessionTick(ZonedDateTime quoteTime) {
        if (isMarketHours()) {
            return true;
        }
        if (quoteTime == null) {
            return false;
        }
        ZonedDateTime ist = quoteTime.withZoneSameInstant(PreviousCloseSession.IST);
        java.time.DayOfWeek day = ist.getDayOfWeek();
        if (day == java.time.DayOfWeek.SATURDAY || day == java.time.DayOfWeek.SUNDAY) {
            return false;
        }
        java.time.LocalTime t = ist.toLocalTime();
        return !t.isBefore(java.time.LocalTime.of(9, 15))
                && !t.isAfter(java.time.LocalTime.of(16, 0));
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
