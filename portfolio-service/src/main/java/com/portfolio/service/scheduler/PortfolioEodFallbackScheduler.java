package com.portfolio.service.scheduler;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.document.price.StockPriceDocument;
import com.am.common.amcommondata.service.PortfolioService;
import com.am.common.amcommondata.service.price.StockPriceMongoService;
import com.portfolio.marketdata.client.MarketDataApiClient;
import com.portfolio.marketdata.model.MarketDataResponse;
import com.portfolio.marketdata.model.MarketDataResponseWrapper;
import com.portfolio.model.market.TimeFrame;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor
public class PortfolioEodFallbackScheduler {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int BATCH_SIZE = 50;
    
    private final PortfolioService portfolioService;
    private final StockPriceMongoService stockPriceMongoService;
    private final MarketDataApiClient marketDataApiClient;

    @Scheduled(cron = "0 30 16 * * MON-FRI", zone = "Asia/Kolkata")
    public void syncEodPricesFromOhlc() {
        log.info("[EOD-Fallback] Starting EOD fallback sync at {}", LocalDateTime.now(IST));
        
        try {
            List<String> activeSymbols = getActivePortfolioSymbols();
            log.info("[EOD-Fallback] Active symbols: {}", activeSymbols.size());
            
            if (activeSymbols.isEmpty()) {
                log.info("[EOD-Fallback] No active symbols to sync");
                return;
            }
            
            List<String> staleSymbols = findStaleSymbols(activeSymbols);
            log.info("[EOD-Fallback] Stale symbols: {} (Fresh: {})", 
                staleSymbols.size(), activeSymbols.size() - staleSymbols.size());
            
            if (staleSymbols.isEmpty()) {
                log.info("[EOD-Fallback] All data is fresh ✅");
                return;
            }
            
            int updated = updateStaleSymbolsFromOhlc(staleSymbols);
            log.info("[EOD-Fallback] Completed: Updated {} of {} stale symbols ✅", 
                updated, staleSymbols.size());
            
        } catch (Exception e) {
            log.error("[EOD-Fallback] Critical failure in EOD fallback sync", e);
        }
    }

    public int manualSyncNow() {
        log.info("[EOD-Fallback] Manual sync triggered");
        
        List<String> activeSymbols = getActivePortfolioSymbols();
        log.info("[EOD-Fallback] Active symbols: {}", activeSymbols.size());
        
        if (activeSymbols.isEmpty()) {
            return 0;
        }
        
        List<String> staleSymbols = findStaleSymbols(activeSymbols);
        log.info("[EOD-Fallback] Stale symbols: {}", staleSymbols.size());
        
        if (staleSymbols.isEmpty()) {
            log.info("[EOD-Fallback] All data is fresh");
            return 0;
        }
        
        return updateStaleSymbolsFromOhlc(staleSymbols);
    }

    List<String> getActivePortfolioSymbols() {
        try {
            List<String> allUserIds = portfolioService.getAllUserIds();
            
            return allUserIds.stream()
                .flatMap(userId -> {
                    try {
                        return portfolioService.getPortfoliosByUserId(userId).stream();
                    } catch (Exception e) {
                        log.warn("[EOD-Fallback] Failed to load portfolios for user {}: {}", 
                            userId, e.getMessage());
                        return java.util.stream.Stream.empty();
                    }
                })
                .flatMap(portfolio -> {
                    try {
                        if (portfolio.getEquityModels() == null) {
                            return java.util.stream.Stream.empty();
                        }
                        return portfolio.getEquityModels().stream()
                            .map(equity -> equity.getSymbol())
                            .filter(symbol -> symbol != null && !symbol.isBlank());
                    } catch (Exception e) {
                        log.debug("[EOD-Fallback] Failed to process portfolio {}: {}", 
                            portfolio.getId(), e.getMessage());
                        return java.util.stream.Stream.empty();
                    }
                })
                .distinct()
                .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("[EOD-Fallback] Failed to get active portfolio symbols", e);
            return List.of();
        }
    }

    List<String> findStaleSymbols(List<String> symbols) {
        LocalDateTime freshnessThreshold = LocalDate.now(IST)
            .atTime(LocalTime.of(15, 15));
        
        Map<String, StockPriceDocument> priceMap = stockPriceMongoService.getPrices(symbols);
        
        return symbols.stream()
            .filter(symbol -> {
                StockPriceDocument price = priceMap.get(symbol);
                return price == null || 
                       price.getUpdatedAt() == null ||
                       price.getUpdatedAt().isBefore(freshnessThreshold);
            })
            .collect(Collectors.toList());
    }

    int updateStaleSymbolsFromOhlc(List<String> staleSymbols) {
        int totalUpdated = 0;
        
        for (int i = 0; i < staleSymbols.size(); i += BATCH_SIZE) {
            List<String> batch = staleSymbols.subList(
                i, 
                Math.min(i + BATCH_SIZE, staleSymbols.size())
            );
            
            try {
                int batchUpdated = updateBatch(batch);
                totalUpdated += batchUpdated;
                log.info("[EOD-Fallback] Batch progress: {}/{} symbols processed", 
                    Math.min(i + BATCH_SIZE, staleSymbols.size()), staleSymbols.size());
            } catch (Exception e) {
                log.error("[EOD-Fallback] Failed to update batch {}: {}", 
                    i / BATCH_SIZE + 1, e.getMessage());
            }
        }
        
        return totalUpdated;
    }

    int updateBatch(List<String> symbols) {
        try {
            Mono<MarketDataResponseWrapper> responseMono = marketDataApiClient
                .getOhlcData(symbols, TimeFrame.DAY.getValue(), true);
            
            MarketDataResponseWrapper wrapper = responseMono.block();
            
            if (wrapper == null || wrapper.getData() == null) {
                log.warn("[EOD-Fallback] Empty OHLC response for batch");
                return 0;
            }
            
            int updated = 0;
            Map<String, MarketDataResponse> dataMap = wrapper.getData();
            Map<String, StockPriceDocument> existingPrices = stockPriceMongoService.getPrices(symbols);
            List<StockPriceDocument> toSave = new java.util.ArrayList<>();
            
            for (String symbol : symbols) {
                MarketDataResponse response = dataMap.get(symbol);
                
                if (response == null) {
                    log.debug("[EOD-Fallback] No OHLC data for {}", symbol);
                    continue;
                }
                
                if (response.getLastPrice() <= 0 || !Double.isFinite(response.getLastPrice())) {
                    log.warn("[EOD-Fallback] Invalid lastPrice for {}: {}", 
                        symbol, response.getLastPrice());
                    continue;
                }
                
                try {
                    StockPriceDocument stockPrice = existingPrices.get(symbol);
                    
                    if (stockPrice == null) {
                        stockPrice = new StockPriceDocument();
                        stockPrice.setSymbol(symbol);
                    }
                    
                    stockPrice.setLastPrice(response.getLastPrice());
                    
                    if (response.getPreviousClose() != null && 
                        response.getPreviousClose() > 0 && 
                        Double.isFinite(response.getPreviousClose())) {
                        stockPrice.setPreviousClose(response.getPreviousClose());
                    }
                    
                    if (response.getOhlc() != null) {
                        stockPrice.setOpenPrice(response.getOhlc().getOpen());
                        stockPrice.setHighPrice(response.getOhlc().getHigh());
                        stockPrice.setLowPrice(response.getOhlc().getLow());
                    }
                    
                    stockPrice.setUpdatedAt(LocalDateTime.now(IST));
                    stockPrice.setTimestamp(System.currentTimeMillis());
                    
                    toSave.add(stockPrice);
                    updated++;
                    
                    log.debug("[EOD-Fallback] Prepared {}: lastPrice={}, previousClose={}", 
                        symbol, response.getLastPrice(), response.getPreviousClose());
                        
                } catch (Exception e) {
                    log.error("[EOD-Fallback] Failed to prepare {}: {}", symbol, e.getMessage());
                }
            }
            
            if (!toSave.isEmpty()) {
                stockPriceMongoService.saveAll(toSave);
                log.info("[EOD-Fallback] Saved {} prices to MongoDB", toSave.size());
            }
            
            return updated;
            
        } catch (Exception e) {
            log.error("[EOD-Fallback] OHLC API call failed for batch: {}", e.getMessage());
            return 0;
        }
    }
}
