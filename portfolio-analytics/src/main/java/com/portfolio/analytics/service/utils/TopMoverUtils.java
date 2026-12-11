package com.portfolio.analytics.service.utils;


import com.portfolio.model.analytics.GainerLoser;
import com.portfolio.model.market.MarketData;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Utility class for top movers (gainers and losers) operations shared between
 * IndexTopMoversProvider and PortfolioTopMoversProvider
 * // Trigger CI/CD pipeline build
 */
@Slf4j
public class TopMoverUtils {

    /**
     * Calculate performance metrics for each stock
     * @param portfolioSymbols List of raw symbols from the portfolio
     * @param marketData Map of market data by symbol
     * @param symbolToPerformance Map to store performance metrics
     * @param symbolToChangePercent Map to store change percentages
     */
    public static void calculatePerformanceMetrics(
            List<String> portfolioSymbols,
            Map<String, MarketData> marketData,
            Map<String, Double> symbolToPerformance,
            Map<String, Double> symbolToChangePercent) {
        
        log.debug("Calculating performance metrics for {} stocks", portfolioSymbols.size());
        
        for (String symbol : portfolioSymbols) {
            MarketData data = AnalyticsUtils.resolveMarketData(marketData, symbol);
            if (data != null) {
                // Resolve lastPrice with fallback to ohlc.close to prevent NPE on unboxing
                Double rawLastPrice = data.getLastPrice();
                double lastPrice;
                if (rawLastPrice != null && rawLastPrice > 0) {
                    lastPrice = rawLastPrice;
                } else if (data.getOhlc() != null && data.getOhlc().getClose() > 0) {
                    lastPrice = data.getOhlc().getClose();
                } else {
                    log.trace("Symbol {} has no resolvable lastPrice for performance calculation, skipping", symbol);
                    continue;
                }
                
                double refPrice = 0;
                if (data.getPreviousClose() != null && data.getPreviousClose() > 0) {
                    refPrice = data.getPreviousClose();
                } else {
                    // Day % must use previousClose only (never OHLC open as a proxy).
                    log.trace("No previousClose for {}. Skipping from movers.", symbol);
                    continue;
                }
                
                double changePercent = ((lastPrice - refPrice) / refPrice) * 100;
                symbolToChangePercent.put(symbol, changePercent);
                symbolToPerformance.put(symbol, changePercent);
                
                log.trace("Symbol: {}, Performance: {}, Change: {}%", 
                        symbol, changePercent, changePercent);
            }
        }

        
        log.debug("Calculated performance metrics for {} stocks", symbolToPerformance.size());
    }

    /**
     * Get top gainers based on performance metrics
     * @param marketData Map of market data by symbol
     * @param symbolToPerformance Map of performance metrics by symbol
     * @param symbolToChangePercent Map of change percentages by symbol
     * @param limit Number of top gainers to return
     * @return List of top gainer stock movements
     */
    public static List<GainerLoser.StockMovement> getTopGainers(
            Map<String, MarketData> marketData,
            Map<String, Double> symbolToPerformance,
            Map<String, Double> symbolToChangePercent,
            int limit) {
        
        log.debug("Finding top {} gainers", limit);
        
        List<String> topGainerSymbols = symbolToPerformance.entrySet().stream()
                .filter(entry -> entry.getValue() > 0)
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(limit)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        log.debug("Found {} gainers", topGainerSymbols.size());
        return createStockMovements(topGainerSymbols, marketData, symbolToChangePercent);
    }

    /**
     * Get top losers based on performance metrics
     * @param marketData Map of market data by symbol
     * @param symbolToPerformance Map of performance metrics by symbol
     * @param symbolToChangePercent Map of change percentages by symbol
     * @param limit Number of top losers to return
     * @return List of top loser stock movements
     */
    public static List<GainerLoser.StockMovement> getTopLosers(
            Map<String, MarketData> marketData,
            Map<String, Double> symbolToPerformance,
            Map<String, Double> symbolToChangePercent,
            int limit) {
        
        log.debug("Finding top {} losers", limit);
        
        List<String> topLoserSymbols = symbolToPerformance.entrySet().stream()
                .filter(entry -> entry.getValue() < 0)
                .sorted(Map.Entry.comparingByValue())
                .limit(limit)
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());

        log.debug("Found {} losers", topLoserSymbols.size());
        return createStockMovements(topLoserSymbols, marketData, symbolToChangePercent);
    }

    /**
     * Create stock movement objects for a list of symbols
     * @param symbols List of symbols
     * @param marketData Map of market data by symbol
     * @param symbolToChangePercent Map of change percentages by symbol
     * @return List of stock movement objects
     */
    public static List<GainerLoser.StockMovement> createStockMovements(
            List<String> symbols,
            Map<String, MarketData> marketData,
            Map<String, Double> symbolToChangePercent) {
        
        return symbols.stream()
                .<GainerLoser.StockMovement>map(symbol -> {
                    MarketData data = AnalyticsUtils.resolveMarketData(marketData, symbol);
                    if (data == null) {
                        return null;
                    }
                    
                    // Resolve lastPrice with null-safe fallback
                    Double rawLastPrice = data.getLastPrice();
                    double lastPrice;
                    if (rawLastPrice != null && rawLastPrice > 0) {
                        lastPrice = rawLastPrice;
                    } else if (data.getOhlc() != null && data.getOhlc().getClose() > 0) {
                        lastPrice = data.getOhlc().getClose();
                    } else {
                        lastPrice = 0.0;
                    }
                    
                    double refPrice = 0;
                    if (data.getPreviousClose() != null && data.getPreviousClose() > 0) {
                        refPrice = data.getPreviousClose();
                    }
                    
                    double changeAmount = 0.0;
                    if (refPrice > 0) {
                        changeAmount = lastPrice - refPrice;
                    }
                    double changePercent = symbolToChangePercent.getOrDefault(symbol, 0.0);
                    
                    // Round values to 2 decimal places
                    lastPrice = roundToTwoDecimals(lastPrice);
                    changeAmount = roundToTwoDecimals(changeAmount);
                    changePercent = roundToTwoDecimals(changePercent);
                    
                    // Get security details for company name and sector
                    String companyName = symbol; // Default to symbol if company name not available
                    
                    return GainerLoser.StockMovement.builder()
                            .symbol(symbol)
                            .companyName(companyName)
                            .lastPrice(lastPrice)
                            .previousClose(refPrice > 0 ? refPrice : null)
                            .ohlcData(data != null ? data.getOhlc() : null)
                            .changeAmount(changeAmount)
                            .changePercent(changePercent)
                            .build();
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    /**
     * Calculate sector-wise movement data
     * @param symbols List of symbols
     * @param marketData Map of market data by symbol
     * @param symbolToPerformance Map of performance metrics by symbol
     * @param symbolToChangePercent Map of change percentages by symbol
     * @param securityDetailsService Service to get security details
     * @return List of sector movement objects
     */
    public static List<GainerLoser.SectorMovement> calculateSectorMovements(
            List<String> symbols,
            Map<String, MarketData> marketData,
            Map<String, Double> symbolToPerformance,
            Map<String, Double> symbolToChangePercent,
            SecurityDetailsService securityDetailsService,
            int limit) {
        
        log.debug("Calculating sector movements for {} symbols", symbols.size());
        
        // Group symbols by sector
        Map<String, List<String>> sectorToSymbols = securityDetailsService.groupSymbolsBySector(symbols);
        log.debug("Found {} sectors: {}", sectorToSymbols.size(), sectorToSymbols.keySet());
        
        // Calculate sector movements
        List<GainerLoser.SectorMovement> sectorMovements = sectorToSymbols.entrySet().stream()
                .map(entry -> {
                    String sectorName = entry.getKey();
                    List<String> sectorSymbols = entry.getValue();
                    
                    // Calculate average change percent for the sector
                    double avgChangePercent = sectorSymbols.stream()
                            .filter(symbol -> symbolToChangePercent.containsKey(symbol))
                            .mapToDouble(symbol -> symbolToChangePercent.getOrDefault(symbol, 0.0))
                            .average()
                            .orElse(0.0);
                    
                    // Round to 2 decimal places
                    avgChangePercent = roundToTwoDecimals(avgChangePercent);
                    
                    // Get top gainers in this sector
                    List<String> topGainerSymbols = sectorSymbols.stream()
                            .filter(symbol -> symbolToPerformance.containsKey(symbol) && symbolToPerformance.get(symbol) > 0)
                            .sorted(Comparator.comparing(symbol -> -symbolToPerformance.getOrDefault(symbol, 0.0)))
                            .limit(3) // Top 3 gainers per sector
                            .collect(Collectors.toList());
                    
                    // Get top losers in this sector
                    List<String> topLoserSymbols = sectorSymbols.stream()
                            .filter(symbol -> symbolToPerformance.containsKey(symbol) && symbolToPerformance.get(symbol) < 0)
                            .sorted(Comparator.comparing(symbol -> symbolToPerformance.getOrDefault(symbol, 0.0)))
                            .limit(3) // Top 3 losers per sector
                            .collect(Collectors.toList());
                    
                    // Create stock performance map only for top gainers and losers to prevent massive JSON payload
                    java.util.Set<String> topMovers = new java.util.HashSet<>();
                    topMovers.addAll(topGainerSymbols);
                    topMovers.addAll(topLoserSymbols);
                    
                    Map<String, Double> stockPerformance = topMovers.stream()
                            .filter(symbol -> symbolToPerformance.containsKey(symbol))
                            .collect(Collectors.toMap(
                                    Function.identity(),
                                    symbol -> roundToTwoDecimals(symbolToPerformance.getOrDefault(symbol, 0.0))
                            ));
                    
                    // Build sector movement object
                    return GainerLoser.SectorMovement.builder()
                            .sectorName(sectorName)
                            .averageChangePercent(avgChangePercent)
                            .stockCount(sectorSymbols.size())
                            .topGainerSymbols(topGainerSymbols)
                            .topLoserSymbols(topLoserSymbols)
                            .stockPerformance(stockPerformance)
                            .build();
                })
                .sorted(Comparator.comparing(GainerLoser.SectorMovement::getAverageChangePercent).reversed())
                .collect(Collectors.toList());
        
        log.info("Generated sector movements for {} sectors", sectorMovements.size());
        return sectorMovements;
    }

    /**
     * Calculate weighted sector movements for portfolio
     * @param symbols List of symbols
     * @param marketData Map of market data by symbol
     * @param symbolToPerformance Map of performance metrics by symbol
     * @param symbolToChangePercent Map of change percentages by symbol
     * @param symbolToQuantity Map of quantities by symbol
     * @param securityDetailsService Service to get security details
     * @return List of sector movement objects
     */
    public static List<GainerLoser.SectorMovement> calculateWeightedSectorMovements(
            List<String> symbols,
            Map<String, MarketData> marketData,
            Map<String, Double> symbolToPerformance,
            Map<String, Double> symbolToChangePercent,
            Map<String, Double> symbolToQuantity,
            SecurityDetailsService securityDetailsService,
            Map<String, String> symbolSectors,
            int limit) {
        
        log.debug("Calculating weighted sector movements for {} symbols", symbols.size());
        
        // Group symbols by sector
        Map<String, List<String>> sectorToSymbols = securityDetailsService.groupSymbolsBySector(symbols);
        
        // Calculate total portfolio value
        double totalPortfolioValue = symbols.stream()
                .filter(symbol -> AnalyticsUtils.resolveMarketData(marketData, symbol) != null && symbolToQuantity.containsKey(symbol))
                .mapToDouble(symbol -> {
                    MarketData data = AnalyticsUtils.resolveMarketData(marketData, symbol);
                    double quantity = symbolToQuantity.getOrDefault(symbol, 0.0);
                    return data.getLastPrice() * quantity;
                })
                .sum();
        
        // Calculate sector movements with weights
        List<GainerLoser.SectorMovement> sectorMovements = sectorToSymbols.entrySet().stream()
                .map(entry -> {
                    String sectorName = entry.getKey();
                    List<String> sectorSymbols = entry.getValue();
                    
                    // Calculate sector value and weighted metrics
                    double sectorValue = 0.0;
                    double weightedChangeSum = 0.0;
                    
                    for (String symbol : sectorSymbols) {
                        MarketData data = AnalyticsUtils.resolveMarketData(marketData, symbol);
                        if (data != null && symbolToQuantity.containsKey(symbol)) {
                            double quantity = symbolToQuantity.get(symbol);
                            double value = AllocationUtils.resolvePrice(data) * quantity;
                            sectorValue += value;
                            
                            if (symbolToChangePercent.containsKey(symbol)) {
                                weightedChangeSum += symbolToChangePercent.get(symbol) * value;
                            }
                        }
                    }
                    
                    // Calculate weighted average change percent
                    double avgChangePercent = sectorValue > 0 ? weightedChangeSum / sectorValue : 0.0;
                    avgChangePercent = roundToTwoDecimals(avgChangePercent);
                    
                    // Calculate market cap weight
                    double marketCapWeight = totalPortfolioValue > 0 ? (sectorValue / totalPortfolioValue) * 100 : 0.0;
                    marketCapWeight = roundToTwoDecimals(marketCapWeight);
                    
                    // Get top gainers in this sector
                    List<String> topGainerSymbols = sectorSymbols.stream()
                            .filter(symbol -> symbolToPerformance.containsKey(symbol) && symbolToPerformance.get(symbol) > 0)
                            .sorted(Comparator.comparing(symbol -> -symbolToPerformance.getOrDefault(symbol, 0.0)))
                            .limit(3) // Top 3 gainers per sector
                            .collect(Collectors.toList());
                    
                    // Get top losers in this sector
                    List<String> topLoserSymbols = sectorSymbols.stream()
                            .filter(symbol -> symbolToPerformance.containsKey(symbol) && symbolToPerformance.get(symbol) < 0)
                            .sorted(Comparator.comparing(symbol -> symbolToPerformance.getOrDefault(symbol, 0.0)))
                            .limit(3) // Top 3 losers per sector
                            .collect(Collectors.toList());
                    
                    // Create stock performance map only for top gainers and losers to prevent massive JSON payload
                    java.util.Set<String> topMovers = new java.util.HashSet<>();
                    topMovers.addAll(topGainerSymbols);
                    topMovers.addAll(topLoserSymbols);
                    
                    Map<String, Double> stockPerformance = topMovers.stream()
                            .filter(symbol -> symbolToPerformance.containsKey(symbol))
                            .collect(Collectors.toMap(
                                    Function.identity(),
                                    symbol -> roundToTwoDecimals(symbolToPerformance.getOrDefault(symbol, 0.0))
                            ));
                    
                    // Build sector movement object
                    return GainerLoser.SectorMovement.builder()
                            .sectorName(sectorName)
                            .averageChangePercent(avgChangePercent)
                            .stockCount(sectorSymbols.size())
                            .marketCapWeight(marketCapWeight)
                            .topGainerSymbols(topGainerSymbols)
                            .topLoserSymbols(topLoserSymbols)
                            .stockPerformance(stockPerformance)
                            .build();
                })
                .sorted(Comparator.comparing(GainerLoser.SectorMovement::getAverageChangePercent).reversed())
                .collect(Collectors.toList());
        
        log.info("Generated weighted sector movements for {} sectors", sectorMovements.size());
        return sectorMovements;
    }

    /**
     * Helper method to round a double value to 2 decimal places
     * @param value The value to round
     * @return The rounded value
     */
    public static double roundToTwoDecimals(double value) {
        BigDecimal bd = BigDecimal.valueOf(value);
        bd = bd.setScale(2, RoundingMode.HALF_UP);
        return bd.doubleValue();
    }

    static void attachPortfolioPositionFields(
            List<GainerLoser.StockMovement> rows,
            Map<String, MarketData> marketData,
            Map<String, Double> symbolToQuantity,
            Map<String, Double> symbolToInvested) {
        if (rows == null || rows.isEmpty() || symbolToQuantity == null || symbolToQuantity.isEmpty()) {
            return;
        }
        for (GainerLoser.StockMovement row : rows) {
            if (row == null || row.getSymbol() == null) {
                continue;
            }
            double qty = symbolToQuantity.getOrDefault(row.getSymbol(), 0.0);
            if (qty <= 0) {
                continue;
            }
            row.setQuantity(roundToTwoDecimals(qty));
            double last = row.getLastPrice();
            if (last <= 0) {
                MarketData md = AnalyticsUtils.resolveMarketData(marketData, row.getSymbol());
                if (md != null && md.getLastPrice() != null) {
                    last = md.getLastPrice();
                }
            }
            if (last > 0) {
                row.setMarketValue(roundToTwoDecimals(last * qty));
            }
            Double invested = symbolToInvested != null ? symbolToInvested.get(row.getSymbol()) : null;
            if (invested != null && invested > 0) {
                row.setInvestedAmount(roundToTwoDecimals(invested));
                row.setAvgPrice(roundToTwoDecimals(invested / qty));
                if (row.getMarketValue() != null) {
                    row.setTotalReturn(roundToTwoDecimals(row.getMarketValue() - invested));
                }
            }
        }
    }
    
    /**
     * Build a complete GainerLoser response with top gainers and losers
     * @param marketData Market data for symbols
     * @param limit Number of top gainers/losers to include
     * @param id Portfolio or index ID
     * @param isPortfolio True if this is for a portfolio, false for an index
     * @return GainerLoser response with top gainers and losers
     */
    public static GainerLoser buildTopMoversResponse(List<String> symbols, Map<String, MarketData> marketData, int limit, String id, boolean isPortfolio, Map<String, String> symbolSectors) {
        return buildTopMoversResponse(symbols, marketData, limit, id, isPortfolio, symbolSectors, null, null);
    }

    /**
     * Portfolio movers: rank by day ₹ impact (qty × day change) when quantities are known,
     * and attach qty / invested / marketValue so the UI can render without local math.
     */
    public static GainerLoser buildTopMoversResponse(
            List<String> symbols,
            Map<String, MarketData> marketData,
            int limit,
            String id,
            boolean isPortfolio,
            Map<String, String> symbolSectors,
            Map<String, Double> symbolToQuantity,
            Map<String, Double> symbolToInvested) {

        log.debug("Building top movers response for {} {}", isPortfolio ? "portfolio" : "index", id);
        int effectiveLimit = Math.max(limit, isPortfolio ? 5 : 1);

        Map<String, Double> symbolToPerformance = new HashMap<>();
        Map<String, Double> symbolToChangePercent = new HashMap<>();
        calculatePerformanceMetrics(symbols, marketData, symbolToPerformance, symbolToChangePercent);

        Map<String, Double> rankBy = symbolToPerformance;
        if (isPortfolio && symbolToQuantity != null && !symbolToQuantity.isEmpty()) {
            Map<String, Double> dayImpact = new HashMap<>();
            for (Map.Entry<String, Double> e : symbolToChangePercent.entrySet()) {
                String sym = e.getKey();
                MarketData md = AnalyticsUtils.resolveMarketData(marketData, sym);
                if (md == null) {
                    continue;
                }
                double qty = symbolToQuantity.getOrDefault(sym, 0.0);
                if (qty <= 0) {
                    continue;
                }
                Double rawLast = md.getLastPrice();
                double last = rawLast != null && rawLast > 0
                        ? rawLast
                        : (md.getOhlc() != null ? md.getOhlc().getClose() : 0.0);
                Double prev = md.getPreviousClose();
                if (prev == null || prev <= 0 || last <= 0) {
                    continue;
                }
                dayImpact.put(sym, qty * (last - prev));
            }
            if (!dayImpact.isEmpty()) {
                rankBy = dayImpact;
            }
        }

        List<GainerLoser.StockMovement> gainers =
                getTopGainers(marketData, rankBy, symbolToChangePercent, effectiveLimit);
        List<GainerLoser.StockMovement> losers =
                getTopLosers(marketData, rankBy, symbolToChangePercent, effectiveLimit);

        if (symbolSectors != null) {
            gainers.forEach(gainer -> {
                String sector = symbolSectors.getOrDefault(gainer.getSymbol(), "Unknown");
                gainer.setSector(sector);
            });
            losers.forEach(loser -> {
                String sector = symbolSectors.getOrDefault(loser.getSymbol(), "Unknown");
                loser.setSector(sector);
            });
        }
        attachPortfolioPositionFields(gainers, marketData, symbolToQuantity, symbolToInvested);
        attachPortfolioPositionFields(losers, marketData, symbolToQuantity, symbolToInvested);
        
        // Build and return the response
        java.time.ZoneId ist = java.time.ZoneId.of("Asia/Kolkata");
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(ist);
        boolean cashOpen = now.getDayOfWeek().getValue() <= 5
                && !now.toLocalTime().isBefore(java.time.LocalTime.of(9, 15))
                && now.toLocalTime().isBefore(java.time.LocalTime.of(15, 30));
        java.time.LocalDate session = now.toLocalDate();
        if (!cashOpen) {
            session = now.toLocalDate();
            while (session.getDayOfWeek().getValue() >= 6) {
                session = session.minusDays(1);
            }
            if (now.getDayOfWeek().getValue() <= 5
                    && now.toLocalTime().isBefore(java.time.LocalTime.of(9, 15))) {
                session = session.minusDays(1);
                while (session.getDayOfWeek().getValue() >= 6) {
                    session = session.minusDays(1);
                }
            }
        }

        GainerLoser.GainerLoserBuilder builder = GainerLoser.builder()
            .topGainers(gainers)
            .topLosers(losers)
            .timestamp(Instant.now())
            .sessionDate(session.toString())
            .priceFreshness(cashOpen ? "LIVE" : "AS_OF");
        if (isPortfolio) {
            builder.portfolioId(id);
        } else {
            builder.indexSymbol(id);
        }
        return builder.build();
    }
}
