package com.portfolio.service.portfolio;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.common.amcommondata.model.asset.equity.EquityModel;
import com.am.common.amcommondata.model.enums.PortfolioKind;
import com.am.common.amcommondata.service.PortfolioService;
import com.portfolio.mapper.holdings.PortfolioHoldingsMapper;
import com.portfolio.model.TimeInterval;
import com.portfolio.model.portfolio.EquityHoldings;
import com.portfolio.model.portfolio.HoldingInstrumentClassifier;
import com.portfolio.model.portfolio.PortfolioHoldings;
import com.portfolio.model.resolver.TradingSymbolResolver;
import com.portfolio.redis.service.PortfolioHoldingsRedisService;
import com.portfolio.redis.session.CashSessionClock;
import com.portfolio.service.calculator.PortfolioCalculator;
import com.portfolio.service.resolver.PortfolioEquitySymbolNormalizer;

import io.micrometer.observation.annotation.Observed;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class PortfolioHoldingsService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /**
     * Match portfolio-summary cash-hours sticky window so LIVE marks and summary
     * TTL agree.
     */
    private static final long LIVE_MAX_AGE_SECONDS = 90;
    private static final long PAINT_TTL_MS = 45_000L;

    private final ConcurrentHashMap<String, PaintCache> paintCache = new ConcurrentHashMap<>();
    /** Coalesce concurrent summary+holdings enrich so cold path pays once. */
    private final ConcurrentHashMap<String, CompletableFuture<PortfolioHoldings>> enrichInFlight = new ConcurrentHashMap<>();
    /**
     * Throttle background symbol heal per portfolio so unresolved ISINs never
     * hammer market-data.
     */
    private static final long HEAL_COOLDOWN_MS = 30 * 60_000L;
    private final ConcurrentHashMap<String, Long> healLastAttemptMs = new ConcurrentHashMap<>();

    private final PortfolioService portfolioService;
    private final PortfolioHoldingsMapper portfolioHoldingsMapper;
    @Nullable
    private final PortfolioHoldingsRedisService portfolioHoldingsRedisService;
    private final PortfolioCalculator portfolioCalculator;
    private final PortfolioHoldingsMongoService portfolioHoldingsMongoService;
    private final java.util.concurrent.Executor taskExecutor;
    @Nullable
    private final CashSessionClock cashSessionClock;
    @Nullable
    private final PortfolioEquitySymbolNormalizer portfolioEquitySymbolNormalizer;

    public PortfolioHoldingsService(
            PortfolioService portfolioService,
            PortfolioHoldingsMapper portfolioHoldingsMapper,
            @Nullable PortfolioHoldingsRedisService portfolioHoldingsRedisService,
            PortfolioCalculator portfolioCalculator,
            PortfolioHoldingsMongoService portfolioHoldingsMongoService,
            @Qualifier("taskExecutor") java.util.concurrent.Executor taskExecutor,
            @Nullable CashSessionClock cashSessionClock,
            @Nullable PortfolioEquitySymbolNormalizer portfolioEquitySymbolNormalizer) {
        this.portfolioService = portfolioService;
        this.portfolioHoldingsMapper = portfolioHoldingsMapper;
        this.portfolioHoldingsRedisService = portfolioHoldingsRedisService;
        this.portfolioCalculator = portfolioCalculator;
        this.portfolioHoldingsMongoService = portfolioHoldingsMongoService;
        this.taskExecutor = taskExecutor;
        this.cashSessionClock = cashSessionClock;
        this.portfolioEquitySymbolNormalizer = portfolioEquitySymbolNormalizer;
    }

    @Value("${portfolio.redis.enabled:true}")
    private boolean isRedisEnabled;

    @Observed(name = "portfolio.get.holdings", contextualName = "get-portfolio-holdings")
    public PortfolioHoldings getPortfolioHoldings(String userId, TimeInterval interval) {
        return getPortfolioHoldings(userId, interval, true);
    }

    public PortfolioHoldings getPortfolioHoldings(String userId, TimeInterval interval, boolean enrich) {
        return getPortfolioHoldings(userId, interval, enrich, null);
    }

    public PortfolioHoldings getPortfolioHoldings(String userId, TimeInterval interval, boolean enrich,
            String persona) {
        String cacheId = com.am.common.amcommondata.model.family.HoldingsPersona.cacheId(persona);
        log.info("Starting getPortfolioHoldings - User: {}, Interval: {}, Enrich: {}, Persona: {}", userId,
                interval != null ? interval.getCode() : "null", enrich, persona);

        if (enrich) {
            PortfolioHoldings painted = freshPaint(userId, interval, cacheId);
            if (painted != null) {
                return painted;
            }
            return coalesceEnrich(userId, interval, cacheId, () -> {
                PortfolioHoldings paintedInside = freshPaint(userId, interval, cacheId);
                if (paintedInside != null) {
                    return paintedInside;
                }
                Optional<PortfolioHoldings> cachedHoldings = getCachedHoldings(userId, interval, cacheId);
                if (cachedHoldings.isPresent()) {
                    return serveCachedHoldings(userId, interval, cacheId, cachedHoldings.get());
                }
                return loadAggregateHoldings(userId, interval, cacheId, persona, true);
            });
        }

        return loadAggregateHoldings(userId, interval, cacheId, persona, false);
    }

    private PortfolioHoldings loadAggregateHoldings(
            String userId, TimeInterval interval, String cacheId, String persona, boolean enrich) {
        log.info("Cache miss or skip for portfolio holdings - User: {}, fetching from source", userId);
        var portfolios = portfolioService.getPortfoliosByUserId(userId);
        if (portfolios == null || portfolios.isEmpty()) {
            log.info("No portfolios found for user: {} - Returning empty holdings", userId);
            return PortfolioHoldings.empty();
        }
        portfolios = portfolios.stream()
                .filter(p -> PortfolioKind.isBroker(p.getPortfolioKind()))
                .filter(p -> com.am.common.amcommondata.model.family.HoldingsPersona.matches(p.getFamilyMemberId(),
                        persona))
                .collect(Collectors.toList());
        log.info("Found {} BROKER portfolios for user All-view: {} persona={}", portfolios.size(), userId, persona);

        return buildPortfolioHoldings(portfolios, userId, cacheId, interval, enrich);
    }

    public PortfolioHoldings getPortfolioHoldings(String userId, String portfolioId, TimeInterval interval) {
        return getPortfolioHoldings(userId, portfolioId, interval, true);
    }

    public PortfolioHoldings getPortfolioHoldings(String userId, String portfolioId, TimeInterval interval,
            boolean enrich) {
        log.info(
                "Starting getPortfolioHoldings for specific portfolio - User: {}, Portfolio: {}, Interval: {}, Enrich: {}",
                userId, portfolioId, interval != null ? interval.getCode() : "null", enrich);

        if (portfolioId == null || portfolioId.trim().isEmpty()) {
            throw new IllegalArgumentException("portfolioId cannot be blank");
        }

        // Always prefer cache. Discover/basket (enrich=false) needs structure + ISINs
        // only —
        // skip price overlay so the request path stays sub-second.
        if (enrich) {
            PortfolioHoldings painted = freshPaint(userId, interval, portfolioId);
            if (painted != null) {
                return painted;
            }
            return coalesceEnrich(
                    userId,
                    interval,
                    portfolioId,
                    () -> {
                        PortfolioHoldings paintedInside = freshPaint(userId, interval, portfolioId);
                        if (paintedInside != null) {
                            return paintedInside;
                        }
                        Optional<PortfolioHoldings> cachedHoldings = getCachedHoldings(userId, interval, portfolioId);
                        if (cachedHoldings.isPresent()) {
                            return serveCachedHoldings(userId, interval, portfolioId, cachedHoldings.get());
                        }
                        return loadBookHoldings(userId, portfolioId, interval, true);
                    });
        }
        Optional<PortfolioHoldings> cachedHoldings = getCachedHoldings(userId, interval, portfolioId);
        if (cachedHoldings.isPresent()) {
            log.debug("Serving cached holdings structure (no price overlay) for portfolio {}", portfolioId);
            return cachedHoldings.get();
        }
        return loadBookHoldings(userId, portfolioId, interval, false);
    }

    private PortfolioHoldings loadBookHoldings(
            String userId, String portfolioId, TimeInterval interval, boolean enrich) {
        log.info("Cache miss for specific portfolio holdings - User: {}, Portfolio: {}", userId, portfolioId);
        UUID id;
        try {
            id = UUID.fromString(portfolioId);
        } catch (IllegalArgumentException ex) {
            log.warn("Invalid portfolioId: {}", portfolioId);
            return null;
        }
        PortfolioModelV1 portfolio = portfolioService.getPortfolioById(id);
        if (portfolio == null) {
            log.warn("No portfolio found with ID: {}", portfolioId);
            return null;
        }
        if (portfolio.getOwner() == null || !portfolio.getOwner().equals(userId)) {
            log.warn("Portfolio {} owner mismatch for user {}", portfolioId, userId);
            return null;
        }
        if (PortfolioKind.DELETED.equals(portfolio.getPortfolioKind())) {
            log.warn("Portfolio {} is DELETED", portfolioId);
            return null;
        }

        return buildPortfolioHoldings(List.of(portfolio), userId, portfolioId, interval, enrich);
    }

    private PortfolioHoldings coalesceEnrich(
            String userId,
            TimeInterval interval,
            String portfolioId,
            java.util.function.Supplier<PortfolioHoldings> loader) {
        String key = enrichFlightKey(userId, interval, portfolioId);
        CompletableFuture<PortfolioHoldings> created = new CompletableFuture<>();
        CompletableFuture<PortfolioHoldings> existing = enrichInFlight.putIfAbsent(key, created);
        if (existing != null) {
            try {
                return existing.join();
            } catch (Exception e) {
                log.warn("Coalesced enrich join failed key={}: {}", key, e.getMessage());
                return loader.get();
            }
        }
        try {
            PortfolioHoldings result = loader.get();
            created.complete(result);
            return result;
        } catch (RuntimeException e) {
            created.completeExceptionally(e);
            throw e;
        } catch (Exception e) {
            created.completeExceptionally(e);
            throw new RuntimeException(e);
        } finally {
            enrichInFlight.remove(key, created);
        }
    }

    private static String enrichFlightKey(String userId, TimeInterval interval, String portfolioId) {
        String intervalCode = interval != null ? interval.getCode() : "null";
        String book = portfolioId != null && !portfolioId.isBlank() ? portfolioId : "all";
        return userId + "|" + intervalCode + "|" + book;
    }

    private static boolean sectorMissing(EquityHoldings h) {
        if (h == null) {
            return false;
        }
        String sector = h.getSector();
        if (sector == null) {
            return false;
        }
        return sector.isBlank()
                || "-".equals(sector)
                || "Unknown".equalsIgnoreCase(sector);
    }

    /** True when any equity holding still uses an ISIN as its trading symbol. */
    private static boolean hasIsinShapedSymbols(PortfolioHoldings holdings) {
        if (holdings == null || holdings.getEquityHoldings() == null) {
            return false;
        }
        return holdings.getEquityHoldings().stream()
                .anyMatch(h -> h != null && TradingSymbolResolver.looksLikeIsin(h.getSymbol()));
    }

    /**
     * An unresolved listing (ISIN still the symbol) must not throw away the cache.
     * Heal runs in the background at most every 15 minutes. The response reprices
     * the book that is already stored.
     */
    private PortfolioHoldings serveCachedHoldings(String userId, TimeInterval interval, String portfolioId,
            PortfolioHoldings cached) {
        PortfolioHoldings painted = freshPaint(userId, interval, portfolioId);
        if (painted != null) {
            return painted;
        }
        if (hasIsinShapedSymbols(cached)) {
            LocalDateTime last = cached.getLastUpdated();
            if (last == null || last.isBefore(LocalDateTime.now().minusMinutes(15))) {
                triggerAsyncStructureRebuild(userId, interval, portfolioId);
            }
            log.info("Unresolved ISIN kept; overlaying cached holdings user={} portfolio={}", userId, portfolioId);
        }
        return overlayAndReturn(userId, interval, portfolioId, cached);
    }

    private PortfolioHoldings overlayAndReturn(String userId, TimeInterval interval, String portfolioId,
            PortfolioHoldings cached) {
        List<EquityHoldings> list = cached.getEquityHoldings();
        if (list != null && !list.isEmpty()) {
            try {
                // A stored "Unknown" or "-" on a listed ticker still needs a sector lookup.
                // Null sector and unresolved ISINs stay on the price overlay.
                boolean needsSectorEnrich = list.stream()
                        .anyMatch(h -> sectorMissing(h) && !TradingSymbolResolver.looksLikeIsin(h.getSymbol()));
                if (needsSectorEnrich) {
                    list = portfolioCalculator.enrichHoldings(list);
                } else {
                    list = portfolioCalculator.repriceHoldings(list);
                }
                portfolioCalculator.calculateWeights(list);
                cached.setEquityHoldings(list);
            } catch (Exception e) {
                log.warn("Price overlay failed; serving structure with cached prices: {}", e.getMessage());
            }
        }
        stampFreshness(cached, "TICK");
        rememberPaint(userId, interval, portfolioId, cached);
        log.info("Serving holdings with price overlay asOf={} freshness={}",
                cached.getAsOf(), cached.getPriceFreshness());
        return cached;
    }

    private PortfolioHoldings freshPaint(String userId, TimeInterval interval, String portfolioId) {
        PaintCache hit = paintCache.get(paintKey(userId, interval, portfolioId));
        if (hit == null || hit.expiresAtMs() <= System.currentTimeMillis()) {
            return null;
        }
        return hit.holdings();
    }

    private void rememberPaint(String userId, TimeInterval interval, String portfolioId, PortfolioHoldings holdings) {
        if (holdings == null) {
            return;
        }
        paintCache.put(paintKey(userId, interval, portfolioId),
                new PaintCache(holdings, System.currentTimeMillis() + PAINT_TTL_MS));
    }

    /**
     * Drop in-process paint entries for a user (household / all:you / member / book
     * keys)
     * so All holdings is not stuck on a stale 45s paint after document/CAS upsert.
     */
    public void evictPaintCacheForUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String prefix = userId + "|";
        int removed = 0;
        for (String key : paintCache.keySet()) {
            if (key != null && key.startsWith(prefix)) {
                paintCache.remove(key);
                removed++;
            }
        }
        if (removed > 0) {
            log.info("Evicted {} paint-cache entries for user={}", removed, userId);
        }
    }

    private static String paintKey(String userId, TimeInterval interval, String portfolioId) {
        String intervalCode = interval != null ? interval.getCode() : "all";
        String book = portfolioId == null || portfolioId.isBlank() ? "all" : portfolioId;
        return userId + "|" + intervalCode + "|" + book;
    }

    private record PaintCache(PortfolioHoldings holdings, long expiresAtMs) {
    }

    private void stampFreshness(PortfolioHoldings holdings, String priceSource) {
        LocalDateTime now = LocalDateTime.now(IST);
        holdings.setLastUpdated(now);
        holdings.setPriceSource(priceSource != null ? priceSource : "CACHE");

        LocalDateTime maxTick = null;
        if (holdings.getEquityHoldings() != null) {
            for (EquityHoldings h : holdings.getEquityHoldings()) {
                if (h.getPriceAsOf() != null && (maxTick == null || h.getPriceAsOf().isAfter(maxTick))) {
                    maxTick = h.getPriceAsOf();
                }
            }
        }
        holdings.setAsOf(maxTick != null ? maxTick : now);

        boolean cashOpen = cashSessionClock != null ? cashSessionClock.isCashOpen() : isCashOpenIst(now);
        boolean freshEnough = maxTick != null
                && java.time.Duration.between(maxTick, now).getSeconds() <= LIVE_MAX_AGE_SECONDS;
        holdings.setPriceFreshness(cashOpen && freshEnough ? "LIVE" : "AS_OF");

        if (cashSessionClock != null) {
            holdings.setSessionDate(cashSessionClock.sessionDate());
        } else if (!cashOpen) {
            holdings.setSessionDate(now.toLocalDate().minusDays(now.getDayOfWeek().getValue() >= 6 ? 2 : 0));
        } else {
            holdings.setSessionDate(now.toLocalDate());
        }
    }

    public static boolean isCashOpenIst(LocalDateTime nowIst) {
        var t = nowIst.toLocalTime();
        var day = nowIst.getDayOfWeek();
        if (day.getValue() >= 6) {
            return false;
        }
        return !t.isBefore(java.time.LocalTime.of(9, 15)) && t.isBefore(java.time.LocalTime.of(15, 30));
    }

    private PortfolioHoldings buildPortfolioHoldings(List<PortfolioModelV1> portfolios, String userId,
            String portfolioId, TimeInterval interval, boolean enrich) {
        String context = portfolioId != null ? "portfolio: " + portfolioId : "all portfolios";
        log.debug("Building portfolio holdings for user: {} and {}", userId, context);

        // Symbol heal hits market-data; skip on lean Discover/basket reads (ISINs
        // already on book).
        if (enrich) {
            healShortOrIsinSymbols(portfolios);
        }

        var portfolioHoldings = portfolioHoldingsMapper.toPortfolioHoldingsV1(portfolios);
        // Allocation availableQuantity is set in PortfolioHoldingsMapper — do not
        // re-query ledger here

        if (enrich) {
            log.info("Enriching stock prices for {} equity holdings for {}",
                    portfolioHoldings.getEquityHoldings() != null ? portfolioHoldings.getEquityHoldings().size() : 0,
                    context);
            List<EquityHoldings> all = portfolioHoldings.getEquityHoldings() != null
                    ? portfolioHoldings.getEquityHoldings()
                    : List.of();
            // Enrich equities + mutual_fund_demat together so MF gets NAV/previousNav
            // (1D %) and weights use the same mark as heatmap, not CAS-only classRows.
            List<EquityHoldings> enriched = portfolioCalculator.enrichHoldings(new ArrayList<>(all));
            portfolioCalculator.classifyInstrumentMeta(enriched);
            portfolioCalculator.calculateWeights(enriched);
            portfolioHoldings.setEquityHoldings(enriched);
            stampFreshness(portfolioHoldings, "OHLC");
        } else {
            stampFreshness(portfolioHoldings, "CACHE");
        }

        if (enrich) {
            List<EquityHoldings> eh = portfolioHoldings.getEquityHoldings();
            long priced = eh == null ? 0
                    : eh.stream()
                            .filter(h -> h.getCurrentPrice() != null && h.getCurrentPrice() > 0)
                            .count();
            int total = eh == null ? 0 : eh.size();
            boolean cacheOk = total == 0 || priced * 2 >= total; // ≥50% priced
            if (cacheOk) {
                log.info("Caching portfolio holdings for user: {} priced={}/{}", userId, priced, total);
                CompletableFuture.runAsync(() -> {
                    try {
                        if (isRedisEnabled && portfolioHoldingsRedisService != null) {
                            portfolioHoldingsRedisService.cachePortfolioHoldings(
                                    portfolioHoldings, userId, interval, portfolioId);
                        }
                        portfolioHoldingsMongoService.cachePortfolioHoldings(
                                portfolioHoldings, userId, interval, portfolioId);
                    } catch (Exception e) {
                        log.error("Failed to update persistent cache", e);
                    }
                }, taskExecutor);
            } else {
                log.warn("Skipping cache update for user {} — only {}/{} priced", userId, priced, total);
            }
            rememberPaint(userId, interval, portfolioId, portfolioHoldings);
        }

        return portfolioHoldings;
    }

    /**
     * Read-path heal: blank / ISIN-as-symbol / scheme ISIN (INF…) / ISIN present
     * with
     * scheme-prefix symbol / previously invented broker-name display tickers —
     * re-run normalizer (ISIN → real NSE ticker from market-data only) and persist
     * only on change. Never length≤4 tickers alone (valid NSE: ITC, SBIN).
     */
    private void healShortOrIsinSymbols(List<PortfolioModelV1> portfolios) {
        if (portfolioEquitySymbolNormalizer == null || portfolios == null || portfolios.isEmpty()) {
            return;
        }
        for (PortfolioModelV1 portfolio : portfolios) {
            if (portfolio == null || portfolio.getEquityModels() == null) {
                continue;
            }
            boolean needsHeal = false;
            for (EquityModel e : portfolio.getEquityModels()) {
                if (e == null) {
                    continue;
                }
                String isin = e.getIsin();
                String sym = e.getSymbol();
                String name = e.getName();
                boolean hasIsin = isin != null && !isin.isBlank();
                boolean isinAsSymbol = TradingSymbolResolver.looksLikeIsin(sym);
                boolean schemeIsin = hasIsin && isin.trim().toUpperCase().startsWith("INF");
                boolean schemeSymbol = sym != null && sym.trim().toUpperCase().startsWith("INF");
                // Poisoned equity tickers on scheme MF rows (RECLTD × many INF*) must re-heal
                // to ISIN.
                boolean poisonedSchemeTicker = hasIsin
                        && HoldingInstrumentClassifier.mustKeepIsinBookKey(
                                e.getAssetClass(), sym, isin, name)
                        && (sym == null || !isin.trim().equalsIgnoreCase(sym.trim()));
                // Broker-name display tickers (PR #95) must keep healing so MD can upgrade
                // later (PR #72).
                boolean brokerDerivedDisplay = false;
                if (hasIsin && name != null && !name.isBlank() && sym != null && !sym.isBlank()) {
                    String suggested = HoldingInstrumentClassifier.suggestDisplayTickerFromName(name);
                    brokerDerivedDisplay = suggested != null && suggested.equalsIgnoreCase(sym.trim());
                }
                if (sym == null || sym.isBlank() || isinAsSymbol || schemeIsin || schemeSymbol
                        || poisonedSchemeTicker || brokerDerivedDisplay) {
                    if (!hasIsin && !isinAsSymbol && !schemeSymbol && !brokerDerivedDisplay) {
                        continue;
                    }
                    needsHeal = true;
                    break;
                }
            }
            if (!needsHeal) {
                continue;
            }
            String healKey = portfolio.getId() != null ? portfolio.getId().toString() : "unknown";
            long nowMs = System.currentTimeMillis();
            Long prevMs = healLastAttemptMs.get(healKey);
            if (prevMs != null && (nowMs - prevMs) < HEAL_COOLDOWN_MS) {
                continue;
            }
            healLastAttemptMs.put(healKey, nowMs);
            final PortfolioModelV1 target = portfolio;
            CompletableFuture.runAsync(() -> {
                try {
                    if (portfolioEquitySymbolNormalizer.normalizePortfolioAndDetectChange(target)) {
                        // savePortfolioDocument updates this id only — does NOT run broker twin dedupe.
                        portfolioService.savePortfolioDocument(target);
                        log.info("Healed short/ISIN equity symbols for portfolio {}", target.getId());
                    }
                } catch (Exception ex) {
                    log.warn("Symbol heal skipped for portfolio {}: {}", target.getId(), ex.getMessage());
                }
            }, taskExecutor);
        }
    }

    protected List<EquityHoldings> getHoldings(List<PortfolioModelV1> portfolios) {
        healShortOrIsinSymbols(portfolios);
        var allHoldings = portfolioHoldingsMapper.toEquityHoldings(portfolios);
        // One enrich pass: equities get LTP; scheme MF get NAV + previousNav for 1D %.
        // Skipping MF here left 1D as "—" and weights on stale CAS marks vs heatmap
        // NAV.
        List<EquityHoldings> enriched = portfolioCalculator.enrichHoldings(allHoldings);
        portfolioCalculator.classifyInstrumentMeta(enriched);
        portfolioCalculator.calculateWeights(enriched);
        return enriched;
    }

    private Optional<PortfolioHoldings> getCachedHoldings(String userId, TimeInterval interval, String portfolioId) {
        Optional<PortfolioHoldings> cachedHoldings = Optional.empty();

        if (isRedisEnabled && portfolioHoldingsRedisService != null) {
            cachedHoldings = portfolioId == null
                    ? portfolioHoldingsRedisService.getLatestHoldings(userId, interval)
                    : portfolioHoldingsRedisService.getLatestHoldings(userId, interval, portfolioId);
            if (cachedHoldings.isPresent()) {
                log.info("Holdings structure from Redis — will overlay live prices - User: {}", userId);
                return cachedHoldings;
            }
        }

        cachedHoldings = portfolioHoldingsMongoService.getLatestHoldings(userId, interval, portfolioId);
        if (cachedHoldings.isPresent()) {
            log.info("Holdings structure from Mongo — will overlay live prices - User: {}", userId);
            // Async SWR rebuild of structure when older than 15m
            LocalDateTime last = cachedHoldings.get().getLastUpdated();
            if (last == null || last.isBefore(LocalDateTime.now().minusMinutes(15))) {
                triggerAsyncStructureRebuild(userId, interval, portfolioId);
            }
            return cachedHoldings;
        }

        return Optional.empty();
    }

    private void triggerAsyncStructureRebuild(String userId, TimeInterval interval, String portfolioId) {
        CompletableFuture.runAsync(() -> {
            try {
                log.info("Async holdings cold rebuild for user: {}", userId);
                if (portfolioId != null && portfolioId.startsWith("all:")) {
                    String persona = com.am.common.amcommondata.model.family.HoldingsPersona
                            .personaFromCacheId(portfolioId);
                    getPortfolioHoldings(userId, interval, true, persona);
                } else if (portfolioId != null && !portfolioId.isBlank()) {
                    UUID id = UUID.fromString(portfolioId);
                    PortfolioModelV1 p = portfolioService.getPortfolioById(id);
                    if (p != null && userId.equals(p.getOwner())) {
                        buildPortfolioHoldings(List.of(p), userId, portfolioId, interval, true);
                    }
                } else {
                    var portfolios = portfolioService.getPortfoliosByUserId(userId);
                    if (portfolios != null && !portfolios.isEmpty()) {
                        portfolios = portfolios.stream()
                                .filter(x -> PortfolioKind.isBroker(x.getPortfolioKind()))
                                .collect(Collectors.toList());
                        if (!portfolios.isEmpty()) {
                            buildPortfolioHoldings(portfolios, userId, null, interval, true);
                        }
                    }
                }
            } catch (Exception ex) {
                log.error("Async rebuild failed for user: {}", userId, ex);
            }
        }, taskExecutor);
    }
}
