package com.portfolio.redis.service;

import java.util.Collections;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import com.am.common.investment.model.equity.EquityPrice;
import com.portfolio.model.cache.StockPriceCache;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class StockIndicesRedisService {

    @org.springframework.beans.factory.annotation.Value("${cache.redis.enabled:true}")
    private boolean isRedisEnabled;
    private final RedisTemplate<String, StockPriceCache> stockPriceRedisTemplate;
    private static final int BATCH_SIZE = 100;

    @Value("${spring.data.redis.stock.ttl}")
    private Integer stockTtl;

    @Value("${spring.data.redis.stock.key-prefix}")
    private String stockKeyPrefix;

    @Value("${spring.data.redis.stock.historical.key-prefix}")
    private String historicalKeyPrefix;

    @Value("${spring.data.redis.stock.historical.ttl}")
    private Integer historicalTtl;

    @Async("taskExecutor")
    public CompletableFuture<Void> cacheEquityPriceUpdateBatch(List<EquityPrice> priceUpdates) {
        if (!isRedisEnabled)
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        if (priceUpdates == null || priceUpdates.isEmpty()) {
            log.warn("Received empty or null price updates batch");
            return CompletableFuture.completedFuture(null);
        }

        log.debug("Starting to process {} price updates", priceUpdates.size());
        try {
            // Process in chunks of BATCH_SIZE
            for (int i = 0; i < priceUpdates.size(); i += BATCH_SIZE) {
                int end = Math.min(i + BATCH_SIZE, priceUpdates.size());
                List<EquityPrice> batch = priceUpdates.subList(i, end);
                log.debug("Processing batch {} to {} of {}", i, end, priceUpdates.size());
                processBatch(batch);
            }
            log.debug("Successfully processed all {} price updates", priceUpdates.size());
        } catch (Throwable e) {
            log.warn("Error processing price update batch (fail-open): {}", e.getMessage());
        }
        return CompletableFuture.completedFuture(null);
    }

    private void processBatch(List<EquityPrice> batch) {
        try {
            long startTime = System.currentTimeMillis();

            Map<String, StockPriceCache> realtimeUpdates = batch.stream()
                    .map(this::convertToStockPriceCache)
                    .peek(price -> log.debug("Creating realtime key for symbol: {}, price: {}",
                            price.getSymbol(), price.getClosePrice()))
                    .collect(Collectors.toMap(
                            price -> stockKeyPrefix + price.getSymbol(),
                            price -> price,
                            (existing, replacement) -> replacement // Keep the latest price
                    ));

            Map<String, StockPriceCache> historicalUpdates = batch.stream()
                    .map(this::convertToStockPriceCache)
                    .peek(price -> log.debug("Creating historical key for symbol: {}, timestamp: {}",
                            price.getSymbol(), price.getTimestamp()))
                    .collect(Collectors.toMap(
                            price -> historicalKeyPrefix + price.getSymbol() + ":" + price.getTimestamp().toString(),
                            price -> price,
                            (existing, replacement) -> replacement // Keep the latest in case of exact timestamp
                                                                   // collision
                    ));

            try {
                RedisPipelineSupport.pipelineSetEx(stockPriceRedisTemplate, realtimeUpdates, stockTtl);
            } catch (Throwable e) {
                log.warn("Failed to cache realtime updates (fail-open): {}", e.getMessage());
            }

            try {
                RedisPipelineSupport.pipelineSetEx(stockPriceRedisTemplate, historicalUpdates, historicalTtl);
            } catch (Throwable e) {
                log.warn("Failed to cache historical updates (fail-open): {}", e.getMessage());
            }

            long duration = System.currentTimeMillis() - startTime;
            log.debug("Batch processing completed in {}ms for {} updates", duration, batch.size());
        } catch (Throwable e) {
            log.warn("Failed to process batch (fail-open): {}", e.getMessage());
        }
    }

    private StockPriceCache convertToStockPriceCache(EquityPrice price) {
        Double prevClose = null;
        try {
            // Use reflection to call getPreviousClose so the code compiles even before
            // the Market Data team publishes the updated am-common-investment-model
            // library.
            // Once they publish it, this will automatically start working.
            java.lang.reflect.Method method = price.getClass().getMethod("getPreviousClose");
            prevClose = (Double) method.invoke(price);
        } catch (Exception e) {
            // Silently ignore: method doesn't exist yet in the current version of the
            // shared library
        }

        return StockPriceCache.builder()
                .symbol(price.getSymbol())
                .closePrice(price.getLastPrice())
                .previousClosePrice(prevClose)
                .timestamp(price.getTime())
                .build();
    }

    public Optional<StockPriceCache> getLatestPrice(String symbol) {
        if (!isRedisEnabled)
            return java.util.Optional.empty();
        try {
            String key = stockKeyPrefix + symbol;
            StockPriceCache price = stockPriceRedisTemplate.opsForValue().get(key);
            return Optional.ofNullable(price);
        } catch (Exception e) {
            log.error("Error retrieving price for symbol: {}", symbol, e);
            return Optional.empty();
        }
    }

    public Map<String, StockPriceCache> getLatestPrices(List<String> symbols) {
        if (!isRedisEnabled)
            return Collections.emptyMap();

        if (symbols == null || symbols.isEmpty()) {
            return Map.of();
        }
        try {
            List<String> keys = symbols.stream()
                    .map(symbol -> stockKeyPrefix + symbol)
                    .collect(Collectors.toList());

            List<StockPriceCache> prices = stockPriceRedisTemplate.opsForValue().multiGet(keys);
            Map<String, StockPriceCache> priceMap = new java.util.HashMap<>();

            for (int i = 0; i < symbols.size(); i++) {
                if (prices != null && i < prices.size() && prices.get(i) != null) {
                    priceMap.put(symbols.get(i), prices.get(i));
                }
            }
            return priceMap;
        } catch (Exception e) {
            log.error("Error retrieving prices batch for symbols: {}", symbols, e);
            return Map.of();
        }
    }

    public List<StockPriceCache> getHistoricalPrices(String symbol, LocalDateTime startTime, LocalDateTime endTime) {
        if (!isRedisEnabled)
            return Collections.emptyList();

        try {
            String pattern = historicalKeyPrefix + symbol + ":*";
            List<StockPriceCache> historicalPrices = new ArrayList<>();
            List<String> keys = RedisPipelineSupport.scanKeys(stockPriceRedisTemplate, pattern, 200);
            if (keys.isEmpty()) {
                return List.of();
            }
            List<String> sortedKeys = new ArrayList<>(keys);
            sortedKeys.sort((k1, k2) -> k2.compareTo(k1));
            StockPriceCache price = stockPriceRedisTemplate.opsForValue().get(sortedKeys.get(0));
            if (price != null && price.getTimestamp() != null) {
                historicalPrices.add(price);
            }
            return historicalPrices;
        } catch (Throwable e) {
            log.warn("Error retrieving historical prices for symbol {}: {}", symbol, e.getMessage());
            return List.of();
        }
    }

    public void deleteOldPrices(String symbol, LocalDateTime beforeTime) {
        if (!isRedisEnabled)
            return;
        try {
            String pattern = historicalKeyPrefix + symbol + ":*";
            List<String> keys = RedisPipelineSupport.scanKeys(stockPriceRedisTemplate, pattern, 500);
            if (keys.isEmpty())
                return;
            List<StockPriceCache> vals = stockPriceRedisTemplate.opsForValue().multiGet(keys);
            List<String> toDelete = new ArrayList<>();
            for (int i = 0; i < keys.size() && vals != null && i < vals.size(); i++) {
                StockPriceCache v = vals.get(i);
                if (v != null && v.getTimestamp() != null
                        && v.getTimestamp().isBefore(beforeTime.toInstant(ZoneOffset.UTC))) {
                    toDelete.add(keys.get(i));
                }
            }
            if (!toDelete.isEmpty()) {
                stockPriceRedisTemplate.delete(toDelete);
            }
        } catch (Throwable e) {
            log.warn("Error deleting old prices for symbol {}: {}", symbol, e.getMessage());
        }
    }
}
