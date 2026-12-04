package com.portfolio.analytics.service.utils;

import com.am.common.amcommondata.model.MarketCapType;
import com.am.common.amcommondata.model.security.SecurityKeyModel;
import com.am.common.amcommondata.model.security.SecurityMetadataModel;
import com.am.common.amcommondata.model.security.SecurityModel;
import com.am.common.amcommondata.service.SecurityService;
import com.am.common.amcommondata.service.marketcap.MarketCapMongoService;
import com.am.common.amcommondata.document.marketcap.MarketCapDocument;
import com.portfolio.marketdata.model.BatchSearchResponse;
import com.portfolio.model.reference.ListedEquitySectorCatalog;
import com.portfolio.marketdata.model.indices.IndexConstituent;
import com.portfolio.marketdata.service.MarketDataService;
import com.portfolio.marketdata.service.NseIndicesService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

/**
 * Utility service for retrieving security details like market cap, sector, and
 * industry information
 * with per-symbol L1 + Redis sector cache and bounded non-blocking enrichment.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SecurityDetailsService {
    private static final long SYMBOL_L1_TTL_MS = 3_600_000L; // 1 hour
    private static final long INDEX_L1_TTL_MS = 3_600_000L;

    private record CachedSec(SecurityModel model, long expiresAtMs) {
    }

    private record CachedIdx(Set<String> symbols, long expiresAtMs) {
    }

    private final SecurityService securityService;
    private final MarketCapMongoService marketCapMongoService;
    private final com.portfolio.basket.client.EtfApiClient etfApiClient;
    private final MarketDataService marketDataService;
    @Nullable
    private final NseIndicesService nseIndicesService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @Nullable
    private com.portfolio.redis.service.PortfolioSectorRedisService sectorRedisService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.beans.factory.annotation.Qualifier("externalApiExecutor")
    @Nullable
    private Executor asyncExecutor;

    private final ConcurrentHashMap<String, CachedSec> perSymbolL1 = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> missCooldownL1 = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedIdx> indexL1 = new ConcurrentHashMap<>();

    /**
     * Retrieves security details per symbol with L1 + Redis L2 batch cache and
     * Mongo/API fallback.
     */
    public Map<String, SecurityModel> getSecurityDetails(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return Collections.emptyMap();
        }

        long startMs = System.currentTimeMillis();
        Map<String, SecurityModel> resultMap = new HashMap<>();
        List<String> cacheMissSymbols = new ArrayList<>();
        long now = startMs;
        for (String sym : symbols) {
            if (sym == null || sym.isBlank()) {
                continue;
            }
            CachedSec hit = perSymbolL1.get(sym.toUpperCase(Locale.ROOT));
            if (hit != null && hit.expiresAtMs() > now) {
                resultMap.put(sym, hit.model());
            } else {
                cacheMissSymbols.add(sym);
            }
        }
        if (cacheMissSymbols.isEmpty()) {
            return resultMap;
        }

        if (sectorRedisService != null) {
            Map<String, com.portfolio.redis.service.PortfolioSectorRedisService.SectorMeta> redisHits = sectorRedisService
                    .getBySymbols(cacheMissSymbols);
            if (redisHits != null && !redisHits.isEmpty()) {
                List<String> stillNeed = new ArrayList<>();
                for (String sym : cacheMissSymbols) {
                    var meta = redisHits.get(sym);
                    if (meta != null && !isMissingSector(meta.sector()) && meta.marketCapType() != null) {
                        SecurityModel model = SecurityModel.builder()
                                .key(SecurityKeyModel.builder().symbol(sym).build())
                                .metadata(SecurityMetadataModel.builder()
                                        .securityName(meta.companyName())
                                        .sector(meta.sector())
                                        .industry(meta.industry())
                                        .marketCapType(parseMarketCapType(meta.marketCapType()))
                                        .marketCapValue(meta.marketCapValue())
                                        .build())
                                .companyInfo(meta.companyName() != null
                                        ? com.am.common.amcommondata.model.security.CompanyInfoModel.builder()
                                                .legalName(meta.companyName()).build()
                                        : null)
                                .build();
                        resultMap.put(sym, model);
                        perSymbolL1.put(sym.toUpperCase(Locale.ROOT), new CachedSec(model, now + SYMBOL_L1_TTL_MS));
                    } else {
                        stillNeed.add(sym);
                    }
                }
                cacheMissSymbols = stillNeed;
            }
        }
        if (cacheMissSymbols.isEmpty()) {
            return resultMap;
        }
        final List<String> lookupSymbols = cacheMissSymbols;
        log.debug("Fetching security details for {} uncached symbols (total={})", lookupSymbols.size(), symbols.size());

        try {
            List<SecurityModel> securityModels = securityService.findBySymbols(lookupSymbols);

            if (securityModels != null) {
                for (SecurityModel model : securityModels) {
                    if (model != null && model.getKey() != null && model.getKey().getSymbol() != null) {
                        String sym = model.getKey().getSymbol();
                        boolean currentValid = !isMissingSector(
                                model.getMetadata() != null ? model.getMetadata().getSector() : null);
                        if (!resultMap.containsKey(sym) || currentValid) {
                            resultMap.put(sym, model);
                        }
                    }
                }
            }
            int securityHits = resultMap.size();

            List<String> missingOrIncomplete = lookupSymbols.stream()
                    .filter(s -> isMissingSectorMeta(resultMap.get(s)))
                    .collect(Collectors.toList());

            int mongoMcHits = 0;
            if (!missingOrIncomplete.isEmpty() && marketCapMongoService != null) {
                try {
                    Map<String, MarketCapDocument> marketCapDocs = marketCapMongoService
                            .getBySymbols(missingOrIncomplete);
                    if (marketCapDocs != null && !marketCapDocs.isEmpty()) {
                        mongoMcHits = marketCapDocs.size();
                        for (Map.Entry<String, MarketCapDocument> entry : marketCapDocs.entrySet()) {
                            applyMarketCapDocument(resultMap, entry.getKey(), entry.getValue());
                        }
                    }
                } catch (Exception e) {
                    log.warn("Error fetching fallback market cap details: {}", e.getMessage());
                }
            }

            List<String> stillMissing = lookupSymbols.stream()
                    .filter(s -> isMissingSectorMeta(resultMap.get(s)))
                    .collect(Collectors.toList());

            int apiHits = 0;
            if (!stillMissing.isEmpty() && marketDataService != null) {
                if (asyncExecutor != null) {
                    applyListedSectorCatalog(resultMap, lookupSymbols);
                    long missNow = System.currentTimeMillis();
                    List<String> apiQuery = stillMissing.stream()
                            .filter(s -> isMissingSectorMeta(resultMap.get(s)))
                            .filter(s -> !s.toUpperCase(Locale.ROOT).startsWith("INF"))
                            .filter(s -> missCooldownL1.getOrDefault(s.toUpperCase(Locale.ROOT), 0L) <= missNow)
                            .toList();
                    if (!apiQuery.isEmpty()) {
                        CompletableFuture<Map<String, BatchSearchResponse.SecurityMatch>> apiFut = CompletableFuture
                                .supplyAsync(() -> {
                                    try {
                                        return marketDataService.getMarketCapData(apiQuery);
                                    } catch (Exception e) {
                                        log.warn("Error fetching async market-data fallback: {}", e.getMessage());
                                        return Map.<String, BatchSearchResponse.SecurityMatch>of();
                                    }
                                }, asyncExecutor);
                        apiFut.whenComplete((apiMatches, err) -> {
                            if (err != null) {
                                return;
                            }
                            long expAt = System.currentTimeMillis() + SYMBOL_L1_TTL_MS;
                            long coolAt = System.currentTimeMillis() + 300_000L;
                            List<MarketCapDocument> toPersist = new ArrayList<>();
                            if (apiMatches != null) {
                                for (Map.Entry<String, BatchSearchResponse.SecurityMatch> entry : apiMatches.entrySet()) {
                                    String sym = entry.getKey();
                                    BatchSearchResponse.SecurityMatch match = entry.getValue();
                                    if (match == null) {
                                        continue;
                                    }
                                    SecurityModel model = SecurityModel.builder()
                                            .key(SecurityKeyModel.builder().symbol(sym).build())
                                            .metadata(SecurityMetadataModel.builder()
                                                    .securityName(match.getCompanyName())
                                                    .sector(match.getSector())
                                                    .industry(match.getIndustry())
                                                    .marketCapType(parseMarketCapType(match.getMarketCapType()))
                                                    .marketCapValue(match.getMarketCapValue() != null
                                                            ? match.getMarketCapValue().doubleValue()
                                                            : null)
                                                    .build())
                                            .build();
                                    perSymbolL1.put(sym.toUpperCase(Locale.ROOT), new CachedSec(model, expAt));
                                    toPersist.add(MarketCapDocument.builder()
                                            .symbol(sym)
                                            .sector(match.getSector())
                                            .industry(match.getIndustry())
                                            .marketCapType(match.getMarketCapType())
                                            .marketCapValue(match.getMarketCapValue() != null
                                                    ? match.getMarketCapValue().doubleValue()
                                                    : null)
                                            .companyName(match.getCompanyName())
                                            .updatedAt(LocalDateTime.now())
                                            .build());
                                }
                            }
                            for (String q : apiQuery) {
                                if (apiMatches == null || !apiMatches.containsKey(q)) {
                                    missCooldownL1.put(q.toUpperCase(Locale.ROOT), coolAt);
                                }
                            }
                            if (!toPersist.isEmpty() && marketCapMongoService != null) {
                                try {
                                    marketCapMongoService.saveAll(toPersist);
                                } catch (Exception e) {
                                    log.warn("Failed to write-through market_cap docs: {}", e.getMessage());
                                }
                            }
                        });
                        try {
                            Map<String, BatchSearchResponse.SecurityMatch> apiMatches = apiFut
                                    .get(400, java.util.concurrent.TimeUnit.MILLISECONDS);
                            if (apiMatches != null && !apiMatches.isEmpty()) {
                                apiHits = apiMatches.size();
                                for (Map.Entry<String, BatchSearchResponse.SecurityMatch> entry : apiMatches.entrySet()) {
                                    if (entry.getValue() != null) {
                                        applySecurityMatch(resultMap, entry.getKey(), entry.getValue());
                                    }
                                }
                            }
                        } catch (Exception ignored) {
                            // Continue in background to warm L1/Mongo without stalling analytics HTTP
                        }
                    }
                } else {
                    try {
                        Map<String, BatchSearchResponse.SecurityMatch> apiMatches = marketDataService
                                .getMarketCapData(stillMissing);
                        if (apiMatches != null && !apiMatches.isEmpty()) {
                            apiHits = apiMatches.size();
                            List<MarketCapDocument> toPersist = new ArrayList<>();
                            for (Map.Entry<String, BatchSearchResponse.SecurityMatch> entry : apiMatches.entrySet()) {
                                String sym = entry.getKey();
                                BatchSearchResponse.SecurityMatch match = entry.getValue();
                                if (match == null) {
                                    continue;
                                }
                                applySecurityMatch(resultMap, sym, match);
                                toPersist.add(MarketCapDocument.builder()
                                        .symbol(sym)
                                        .sector(match.getSector())
                                        .industry(match.getIndustry())
                                        .marketCapType(match.getMarketCapType())
                                        .marketCapValue(match.getMarketCapValue() != null
                                                ? match.getMarketCapValue().doubleValue()
                                                : null)
                                        .companyName(match.getCompanyName())
                                        .updatedAt(LocalDateTime.now())
                                        .build());
                            }
                            if (!toPersist.isEmpty() && marketCapMongoService != null) {
                                marketCapMongoService.saveAll(toPersist);
                            }
                        }
                    } catch (Exception e) {
                        log.warn("Error fetching market-data fallback: {}", e.getMessage());
                    }
                }
            }

            int indexCapHits = enrichMarketCapFromIndices(resultMap, lookupSymbols);
            // Move slow 40-way /fundamentals peer harvesting strictly async off request
            // threads in runtime, while running inline in unit tests without asyncExecutor.
            List<String> needPeerCap = lookupSymbols.stream()
                    .filter(s -> isMissingMarketCap(resultMap.get(s)))
                    .toList();
            if (!needPeerCap.isEmpty()) {
                if (asyncExecutor != null) {
                    Map<String, SecurityModel> detachedMap = new HashMap<>();
                    for (String sym : needPeerCap) {
                        SecurityModel existing = resultMap.get(sym);
                        if (existing != null) {
                            detachedMap.put(sym, existing);
                        }
                    }
                    CompletableFuture.runAsync(() -> {
                        int updated = enrichMarketCapFromPeerHarvest(detachedMap, needPeerCap);
                        if (updated > 0) {
                            needPeerCap.forEach(s -> perSymbolL1.remove(s.toUpperCase(Locale.ROOT)));
                        }
                    }, asyncExecutor);
                } else {
                    enrichMarketCapFromPeerHarvest(resultMap, needPeerCap);
                }
            }

            applyListedSectorCatalog(resultMap, lookupSymbols);

            long exp = System.currentTimeMillis() + SYMBOL_L1_TTL_MS;
            Map<String, com.portfolio.redis.service.PortfolioSectorRedisService.SectorMeta> toRedis = new HashMap<>();
            for (String sym : lookupSymbols) {
                SecurityModel sm = resultMap.get(sym);
                if (sm != null) {
                    perSymbolL1.put(sym.toUpperCase(Locale.ROOT), new CachedSec(sm, exp));
                    if (sectorRedisService != null && sm.getMetadata() != null
                            && !isMissingSector(sm.getMetadata().getSector())) {
                        toRedis.put(sym, new com.portfolio.redis.service.PortfolioSectorRedisService.SectorMeta(
                                sym,
                                sm.getMetadata().getSector(),
                                sm.getMetadata().getIndustry(),
                                sm.getMetadata().getMarketCapType() != null
                                        ? sm.getMetadata().getMarketCapType().name()
                                        : null,
                                sm.getMetadata().getMarketCapValue(),
                                sm.getMetadata().getSecurityName() != null
                                        ? sm.getMetadata().getSecurityName()
                                        : (sm.getCompanyInfo() != null ? sm.getCompanyInfo().getLegalName() : null)));
                    }
                }
            }
            if (sectorRedisService != null && !toRedis.isEmpty()) {
                sectorRedisService.putAll(toRedis);
            }

            log.debug("SecurityDetails coverage symbols={} secHits={} mongoMc={} apiHits={} indexCap={} durationMs={}",
                    symbols.size(), securityHits, mongoMcHits, apiHits, indexCapHits,
                    System.currentTimeMillis() - startMs);
            return resultMap;
        } catch (Exception e) {
            log.error("Error retrieving security details for {} symbols: {}", lookupSymbols.size(), e.getMessage());
            resultMap.putAll(retrieveWithFallback(lookupSymbols));
            return resultMap;
        }
    }

    private void applyMarketCapDocument(Map<String, SecurityModel> resultMap, String sym, MarketCapDocument doc) {
        if (doc == null) {
            return;
        }
        SecurityModel existing = resultMap.get(sym);
        MarketCapType mcType = parseMarketCapType(doc.getMarketCapType());
        if (mcType == null && doc.getMarketCapValue() != null && doc.getMarketCapValue() > 0) {
            mcType = MarketCapType.fromMarketCap(doc.getMarketCapValue());
        }
        if (existing == null) {
            SecurityMetadataModel meta = SecurityMetadataModel.builder()
                    .securityName(doc.getCompanyName())
                    .sector(doc.getSector())
                    .industry(doc.getIndustry())
                    .marketCapType(mcType)
                    .marketCapValue(doc.getMarketCapValue())
                    .build();
            resultMap.put(sym, SecurityModel.builder()
                    .key(SecurityKeyModel.builder().symbol(sym).build())
                    .metadata(meta)
                    .build());
            return;
        }
        if (existing.getMetadata() == null) {
            existing.setMetadata(SecurityMetadataModel.builder().build());
        }
        SecurityMetadataModel meta = existing.getMetadata();
        if (isMissingSector(meta.getSector()) && doc.getSector() != null) {
            meta.setSector(doc.getSector());
        }
        if (isMissingSector(meta.getIndustry()) && doc.getIndustry() != null) {
            meta.setIndustry(doc.getIndustry());
        }
        if (meta.getMarketCapType() == null && mcType != null) {
            meta.setMarketCapType(mcType);
        }
        if (meta.getMarketCapValue() == null && doc.getMarketCapValue() != null) {
            meta.setMarketCapValue(doc.getMarketCapValue());
        }
        if (meta.getSecurityName() == null && doc.getCompanyName() != null) {
            meta.setSecurityName(doc.getCompanyName());
        }
    }

    private void applySecurityMatch(
            Map<String, SecurityModel> resultMap, String sym, BatchSearchResponse.SecurityMatch match) {
        MarketCapType mcType = parseMarketCapType(match.getMarketCapType());
        if (mcType == null && match.getMarketCapValue() != null && match.getMarketCapValue() > 0) {
            mcType = MarketCapType.fromMarketCap(match.getMarketCapValue().doubleValue());
        }
        SecurityModel existing = resultMap.get(sym);
        if (existing == null) {
            SecurityMetadataModel meta = SecurityMetadataModel.builder()
                    .securityName(match.getCompanyName())
                    .sector(match.getSector())
                    .industry(match.getIndustry())
                    .marketCapType(mcType)
                    .marketCapValue(match.getMarketCapValue() != null
                            ? match.getMarketCapValue().doubleValue()
                            : null)
                    .build();
            resultMap.put(sym, SecurityModel.builder()
                    .key(SecurityKeyModel.builder().symbol(sym).build())
                    .metadata(meta)
                    .build());
            return;
        }
        if (existing.getMetadata() == null) {
            existing.setMetadata(SecurityMetadataModel.builder().build());
        }
        SecurityMetadataModel meta = existing.getMetadata();
        if (isMissingSector(meta.getSector()) && !isMissingSector(match.getSector())) {
            meta.setSector(match.getSector().trim());
        }
        if (isMissingSector(meta.getIndustry()) && match.getIndustry() != null) {
            meta.setIndustry(match.getIndustry());
        }
        if (meta.getMarketCapType() == null && mcType != null) {
            meta.setMarketCapType(mcType);
        }
        if (meta.getMarketCapValue() == null && match.getMarketCapValue() != null) {
            meta.setMarketCapValue(match.getMarketCapValue().doubleValue());
        }
        if (meta.getSecurityName() == null && match.getCompanyName() != null) {
            meta.setSecurityName(match.getCompanyName());
        }
    }

    private void applyListedSectorCatalog(Map<String, SecurityModel> resultMap, List<String> symbols) {
        for (String symbol : symbols) {
            if (!isMissingSectorMeta(resultMap.get(symbol))) {
                continue;
            }
            ListedEquitySectorCatalog.Profile profile = ListedEquitySectorCatalog.find(symbol, null);
            if (profile == null || isMissingSector(profile.sector())) {
                continue;
            }
            SecurityModel existing = resultMap.get(symbol);
            if (existing == null || existing.getMetadata() == null) {
                resultMap.put(symbol, SecurityModel.builder()
                        .key(SecurityKeyModel.builder().symbol(symbol).build())
                        .metadata(SecurityMetadataModel.builder()
                                .sector(profile.sector())
                                .industry(profile.industry())
                                .securityName(profile.symbol())
                                .build())
                        .build());
                continue;
            }
            SecurityMetadataModel meta = existing.getMetadata();
            meta.setSector(profile.sector());
            if (isMissingSector(meta.getIndustry()) && profile.industry() != null) {
                meta.setIndustry(profile.industry());
            }
        }
    }

    static boolean isMissingSector(String sector) {
        if (sector == null) {
            return true;
        }
        String t = sector.trim();
        return t.isEmpty() || "-".equals(t) || "Unknown".equalsIgnoreCase(t);
    }

    private static boolean isMissingSectorMeta(SecurityModel sm) {
        if (sm == null || sm.getMetadata() == null) {
            return true;
        }
        return isMissingSector(sm.getMetadata().getSector());
    }

    /**
     * Parse labeled cap type. Null/blank/unrecognized → null (never invent
     * MICRO_CAP).
     */
    MarketCapType parseMarketCapType(String typeStr) {
        return MarketCapType.fromMarketCap(typeStr);
    }

    static boolean isMissingMarketCap(SecurityModel sm) {
        return sm == null || sm.getMetadata() == null || sm.getMetadata().getMarketCapType() == null;
    }

    /**
     * SEBI-style buckets via NSE index membership when market-data omits
     * marketCapType.
     * Large = Nifty 50 + Next 50; Mid = Midcap 150; Small = Smallcap 250.
     */
    int enrichMarketCapFromIndices(Map<String, SecurityModel> resultMap, List<String> symbols) {
        if (nseIndicesService == null || symbols == null || symbols.isEmpty()) {
            return 0;
        }
        List<String> need = symbols.stream().filter(s -> isMissingMarketCap(resultMap.get(s))).toList();
        if (need.isEmpty()) {
            return 0;
        }
        try {
            Executor exec = asyncExecutor != null ? asyncExecutor : Runnable::run;
            CompletableFuture<Set<String>> n50 = CompletableFuture.supplyAsync(() -> loadIndexSymbols("NIFTY 50"),
                    exec);
            CompletableFuture<Set<String>> nn50 = CompletableFuture.supplyAsync(() -> loadIndexSymbols("NIFTY NEXT 50"),
                    exec);
            CompletableFuture<Set<String>> m150 = CompletableFuture
                    .supplyAsync(() -> loadIndexSymbols("NIFTY MIDCAP 150"), exec);
            CompletableFuture<Set<String>> s250 = CompletableFuture
                    .supplyAsync(() -> loadIndexSymbols("NIFTY SMLCAP 250"), exec);
            CompletableFuture.allOf(n50, nn50, m150, s250)
                    .get(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
            Set<String> large = new HashSet<>(n50.getNow(Set.of()));
            large.addAll(nn50.getNow(Set.of()));
            Set<String> mid = m150.getNow(Set.of());
            Set<String> small = s250.getNow(Set.of());
            if (large.isEmpty() && mid.isEmpty() && small.isEmpty()) {
                log.info("Index cap enrich skipped — no constituents loaded");
                return 0;
            }
            int hits = 0;
            List<MarketCapDocument> persist = new ArrayList<>();
            for (String sym : need) {
                String key = normalizeSymbolKey(sym);
                MarketCapType type = null;
                if (large.contains(key)) {
                    type = MarketCapType.LARGE_CAP;
                } else if (mid.contains(key)) {
                    type = MarketCapType.MID_CAP;
                } else if (small.contains(key)) {
                    type = MarketCapType.SMALL_CAP;
                }
                if (type != null) {
                    applyCapTypeOnly(resultMap, sym, type, null);
                    hits++;
                    persist.add(MarketCapDocument.builder()
                            .symbol(sym)
                            .marketCapType(type.getName())
                            .updatedAt(LocalDateTime.now())
                            .build());
                }
            }
            writeThroughCaps(persist);
            return hits;
        } catch (Exception e) {
            log.warn("Index market-cap enrich failed: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * Fundamentals peers expose company market-cap (crore INR) under
     * sectorMarketCapInr.
     * Seed with holdings that still lack a cap type; apply harvested peer caps.
     */
    int enrichMarketCapFromPeerHarvest(Map<String, SecurityModel> resultMap, List<String> symbols) {
        if (marketDataService == null || symbols == null || symbols.isEmpty()) {
            return 0;
        }
        List<String> need = symbols.stream().filter(s -> isMissingMarketCap(resultMap.get(s))).toList();
        if (need.isEmpty()) {
            return 0;
        }
        try {
            Map<String, Double> croresBySymbol = marketDataService.harvestPeerMarketCapCrores(need);
            if (croresBySymbol == null || croresBySymbol.isEmpty()) {
                return 0;
            }
            int hits = 0;
            List<MarketCapDocument> persist = new ArrayList<>();
            for (String sym : need) {
                Double crores = croresBySymbol.get(normalizeSymbolKey(sym));
                if (crores == null) {
                    continue;
                }
                MarketCapType type = MarketCapType.fromMarketCapCrores(crores);
                if (type == null) {
                    continue;
                }
                double absolute = crores * 10_000_000D;
                applyCapTypeOnly(resultMap, sym, type, absolute);
                hits++;
                persist.add(MarketCapDocument.builder()
                        .symbol(sym)
                        .marketCapType(type.getName())
                        .marketCapValue(absolute)
                        .updatedAt(LocalDateTime.now())
                        .build());
            }
            writeThroughCaps(persist);
            return hits;
        } catch (Exception e) {
            log.warn("Peer market-cap harvest enrich failed: {}", e.getMessage());
            return 0;
        }
    }

    private Set<String> loadIndexSymbols(String indexSymbol) {
        long now = System.currentTimeMillis();
        CachedIdx hit = indexL1.get(indexSymbol);
        if (hit != null && hit.expiresAtMs() > now) {
            return hit.symbols();
        }
        try {
            List<IndexConstituent> constituents = nseIndicesService.getIndexConstituents(indexSymbol);
            if (constituents == null || constituents.isEmpty()) {
                return Set.of();
            }
            Set<String> out = new HashSet<>();
            for (IndexConstituent c : constituents) {
                if (c == null || c.getSymbol() == null) {
                    continue;
                }
                out.add(normalizeSymbolKey(c.getSymbol()));
            }
            if (!out.isEmpty()) {
                indexL1.put(indexSymbol, new CachedIdx(out, now + INDEX_L1_TTL_MS));
            }
            return out;
        } catch (Exception e) {
            log.warn("Index constituents miss for {}: {}", indexSymbol, e.getMessage());
            return Set.of();
        }
    }

    private static String normalizeSymbolKey(String symbol) {
        if (symbol == null) {
            return "";
        }
        String s = symbol.trim().toUpperCase(Locale.ROOT);
        int colon = s.lastIndexOf(':');
        if (colon >= 0 && colon < s.length() - 1) {
            s = s.substring(colon + 1);
        }
        return s;
    }

    private void applyCapTypeOnly(
            Map<String, SecurityModel> resultMap, String sym, MarketCapType type, Double absoluteValue) {
        SecurityModel existing = resultMap.get(sym);
        if (existing == null) {
            SecurityMetadataModel meta = SecurityMetadataModel.builder()
                    .marketCapType(type)
                    .marketCapValue(absoluteValue)
                    .build();
            resultMap.put(sym, SecurityModel.builder()
                    .key(SecurityKeyModel.builder().symbol(sym).build())
                    .metadata(meta)
                    .build());
            return;
        }
        if (existing.getMetadata() == null) {
            existing.setMetadata(SecurityMetadataModel.builder().build());
        }
        if (existing.getMetadata().getMarketCapType() == null) {
            existing.getMetadata().setMarketCapType(type);
        }
        if (absoluteValue != null && existing.getMetadata().getMarketCapValue() == null) {
            existing.getMetadata().setMarketCapValue(absoluteValue);
        }
    }

    private void writeThroughCaps(List<MarketCapDocument> persist) {
        if (persist == null || persist.isEmpty() || marketCapMongoService == null) {
            return;
        }
        try {
            marketCapMongoService.saveAll(persist);
        } catch (Exception e) {
            log.warn("Failed to write-through {} cap docs: {}", persist.size(), e.getMessage());
        }
    }

    /**
     * Fallback method to retrieve security details one by one when bulk retrieval
     * fails
     * 
     * @param symbols List of security symbols to retrieve details for
     * @return Map of successfully retrieved symbols to their SecurityModel objects
     */
    private Map<String, SecurityModel> retrieveWithFallback(List<String> symbols) {
        log.info("Attempting fallback retrieval for {} symbols", symbols.size());
        Map<String, SecurityModel> resultMap = new HashMap<>();

        for (String rawSymbol : symbols) {
            try {
                List<SecurityModel> models = securityService.findBySymbols(Collections.singletonList(rawSymbol));
                if (!models.isEmpty()) {
                    resultMap.put(rawSymbol, models.get(0));
                }
            } catch (Exception e) {
                log.warn("Failed to retrieve details for symbol: {}", rawSymbol, e);
            }
        }

        log.info("Fallback retrieval completed. Retrieved {} out of {} symbols", resultMap.size(), symbols.size());
        return resultMap;
    }

    public String resolveSector(String symbol, String rawSector) {
        if (rawSector != null && !rawSector.trim().isEmpty() && !rawSector.trim().equals("-")
                && !rawSector.trim().equalsIgnoreCase("Unknown")) {
            return rawSector.trim();
        }
        if (etfApiClient.isEtf(symbol)) {
            return "Exchange Traded Funds (ETFs)";
        }
        return "Unknown";
    }

    public String resolveIndustry(String symbol, String rawIndustry) {
        if (rawIndustry != null && !rawIndustry.trim().isEmpty() && !rawIndustry.trim().equals("-")
                && !rawIndustry.trim().equalsIgnoreCase("Unknown")) {
            return rawIndustry.trim();
        }
        if (etfApiClient.isEtf(symbol)) {
            return "ETFs & Index Funds";
        }
        return "Unknown";
    }

    /**
     * Gets a map of symbols to their sector names
     * 
     * @param symbols List of security symbols
     * @return Map of symbol to sector name
     */
    @Cacheable(value = "symbolSectors", key = "#symbols.toString()")
    public Map<String, String> getSymbolMapSectors(List<String> symbols) {
        Map<String, SecurityModel> securityDetails = getSecurityDetails(symbols);
        Map<String, String> sectorMap = new HashMap<>();

        for (String symbol : symbols) {
            SecurityModel security = securityDetails.get(symbol);
            String rawSector = (security != null && security.getMetadata() != null
                    && security.getMetadata().getSector() != null) ? security.getMetadata().getSector() : null;
            // Avoid ETF probe on map path; Unknown is fine for LIVE paint / allocations.
            sectorMap.put(symbol, usableLabel(rawSector) ? rawSector.trim() : "Unknown");
        }

        return sectorMap;
    }

    /**
     * Groups symbols by their sectors
     * 
     * @param symbols List of security symbols to group
     * @return Map of sectors to lists of symbols in each sector
     */
    @Cacheable(value = "sectorGroupings", key = "#symbols.toString()")
    public Map<String, List<String>> groupSymbolsBySector(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            log.info("No symbols provided for sector grouping");
            return Collections.emptyMap();
        }

        log.info("Grouping {} symbols by sector", symbols.size());
        Map<String, SecurityModel> securityDetails = getSecurityDetails(symbols);
        return groupSymbolsBySector(symbols, securityDetails);
    }

    public Map<String, List<String>> groupSymbolsBySector(List<String> symbols,
            Map<String, SecurityModel> securityDetails) {
        if (symbols == null || symbols.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, List<String>> sectorToSymbols = new HashMap<>();
        Map<String, SecurityModel> details = securityDetails != null ? securityDetails : Collections.emptyMap();

        for (String symbol : symbols) {
            SecurityModel securityModel = details.get(symbol);
            String rawSector = (securityModel != null && securityModel.getMetadata() != null)
                    ? securityModel.getMetadata().getSector()
                    : null;
            // Do NOT call resolveSector → etfApiClient here. That is ~300ms × N and starves
            // LIVE advanced heatmap. Callers (HeatmapProvider) remap Unknown via
            // EquityModel.sector.
            String sector = usableLabel(rawSector) ? rawSector.trim() : "Unknown";

            sectorToSymbols.computeIfAbsent(sector, k -> new ArrayList<>()).add(symbol);
        }

        log.info("Identified {} unique sectors across {} symbols", sectorToSymbols.size(), symbols.size());
        sectorToSymbols.forEach((sector, sectorSymbols) -> {
            log.debug("Sector '{}' contains {} symbols", sector, sectorSymbols.size());
        });

        return sectorToSymbols;
    }

    private static boolean usableLabel(String raw) {
        return raw != null
                && !raw.trim().isEmpty()
                && !"-".equals(raw.trim())
                && !"Unknown".equalsIgnoreCase(raw.trim());
    }

    /**
     * Groups symbols by their industries
     * 
     * @param symbols List of security symbols to group
     * @return Map of industries to lists of symbols in each industry
     */
    @Cacheable(value = "industryGroupings", key = "#symbols.toString()")
    public Map<String, List<String>> groupSymbolsByIndustry(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            log.info("No symbols provided for industry grouping");
            return Collections.emptyMap();
        }

        log.info("Grouping {} symbols by industry", symbols.size());
        Map<String, SecurityModel> securityDetails = getSecurityDetails(symbols);
        return groupSymbolsByIndustry(symbols, securityDetails);
    }

    public Map<String, List<String>> groupSymbolsByIndustry(List<String> symbols,
            Map<String, SecurityModel> securityDetails) {
        if (symbols == null || symbols.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, List<String>> industryToSymbols = new HashMap<>();
        Map<String, SecurityModel> details = securityDetails != null ? securityDetails : Collections.emptyMap();

        for (String symbol : symbols) {
            SecurityModel securityModel = details.get(symbol);
            String rawIndustry = (securityModel != null && securityModel.getMetadata() != null)
                    ? securityModel.getMetadata().getIndustry()
                    : null;
            // Same as sector grouping: never ETF-probe per symbol on the analytics hot
            // path.
            String industry = usableLabel(rawIndustry) ? rawIndustry.trim() : "Unknown";

            industryToSymbols.computeIfAbsent(industry, k -> new ArrayList<>()).add(symbol);
        }

        log.info("Identified {} unique industries across {} symbols", industryToSymbols.size(), symbols.size());
        industryToSymbols.forEach((industry, industrySymbols) -> {
            log.debug("Industry '{}' contains {} symbols", industry, industrySymbols.size());
        });

        return industryToSymbols;
    }

    /**
     * Groups symbols by their market type
     * 
     * @param symbols List of security symbols to group
     * @return Map of market types to lists of symbols in each market type
     */
    @Cacheable(value = "marketTypeGroupings", key = "#symbols.toString()")
    public Map<String, List<String>> groupSymbolsByMarketType(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            log.info("No symbols provided for market type grouping");
            return Collections.emptyMap();
        }

        log.info("Grouping {} symbols by market cap type", symbols.size());
        Map<String, SecurityModel> securityDetails = getSecurityDetails(symbols);
        return groupSymbolsByMarketType(symbols, securityDetails);
    }

    public Map<String, List<String>> groupSymbolsByMarketType(List<String> symbols,
            Map<String, SecurityModel> securityDetails) {
        if (symbols == null || symbols.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, List<String>> marketTypeToSymbols = new HashMap<>();

        for (String symbol : symbols) {
            SecurityModel securityModel = securityDetails.get(symbol);
            String marketCapName = "UNKNOWN";

            if (securityModel != null && securityModel.getMetadata() != null
                    && securityModel.getMetadata().getMarketCapType() != null) {
                marketCapName = securityModel.getMetadata().getMarketCapType().name();
            } else {
                log.debug("Symbol {} has no market cap type information, using 'UNKNOWN'", symbol);
            }

            marketTypeToSymbols.computeIfAbsent(marketCapName, k -> new ArrayList<>()).add(symbol);
        }

        log.info("Identified {} unique market cap types across {} symbols", marketTypeToSymbols.size(), symbols.size());
        marketTypeToSymbols.forEach((marketType, marketTypeSymbols) -> {
            log.debug("Market cap type '{}' contains {} symbols", marketType, marketTypeSymbols.size());
        });

        return marketTypeToSymbols;
    }
}
