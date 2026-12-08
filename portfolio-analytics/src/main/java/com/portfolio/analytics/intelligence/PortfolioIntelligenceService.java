package com.portfolio.analytics.intelligence;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.portfolio.model.analytics.intelligence.IntelligenceSuggestResponse;
import com.portfolio.model.analytics.intelligence.HealthDto;
import com.portfolio.model.analytics.intelligence.PortfolioIntelligenceResponse;
import com.portfolio.model.analytics.intelligence.ReportPreviewRequest;
import com.portfolio.model.analytics.intelligence.ReportPreviewResponse;
import com.portfolio.model.analytics.intelligence.RiskDto;
import com.portfolio.model.analytics.intelligence.StressRequest;
import com.portfolio.model.analytics.intelligence.StressResponse;
import com.portfolio.model.analytics.intelligence.WhatIfRequest;
import com.portfolio.model.analytics.intelligence.WhatIfResponse;
import com.portfolio.model.analytics.intelligence.XRayDto;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.redis.service.PortfolioIntelligenceRedisService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Orchestrates snapshot → health + risk + xray; stress; what-if; report
 * preview.
 * Intelligence responses use fail-open Redis cache + in-process single-flight
 * (WS7).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PortfolioIntelligenceService {

    private final PortfolioIntelligenceSnapshotFactory snapshotFactory;
    private final HealthScoreEngine healthScoreEngine;
    private final RiskRadarEngine riskRadarEngine;
    private final XRaySummaryBuilder xRaySummaryBuilder;
    private final AggregatePortfolioLoader aggregatePortfolioLoader;
    private final StressEngine stressEngine;
    private final WhatIfEngine whatIfEngine;
    private final IntelligenceSuggestService intelligenceSuggestService;
    @org.springframework.lang.Nullable
    private final PortfolioIntelligenceRedisService intelligenceRedisService;
    private final MeterRegistry meterRegistry;

    private final ConcurrentHashMap<String, CompletableFuture<PortfolioIntelligenceResponse>> inFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, FutureTask<PortfolioSummaryV1>> overviewInFlight = new ConcurrentHashMap<>();

    @Autowired(required = false)
    @Qualifier("taskExecutor")
    @Nullable
    private Executor taskExecutor;

    private volatile Executor fallbackOverviewExecutor;

    private final ConcurrentHashMap<String, CachedStress> stressL1 = new ConcurrentHashMap<>();
    private static final long STRESS_L1_TTL_MS = 30_000L;
    /** Short guard so ASSUMED cold misses do not re-pay soft-wait on click spam. */
    private static final long STRESS_ASSUMED_L1_TTL_MS = 10_000L;

    private record CachedStress(StressResponse response, long expiresAtMs, boolean assumed) {
    }

    @PostConstruct
    void wireHistoryWarmedListener() {
        snapshotFactory.setHistoryWarmedListener(this::onHistoryWarmed);
    }

    /**
     * After hist Redis warm: drop sticky ASSUMED stress L1 so stress upgrades to
     * empirical beta.
     */
    void onHistoryWarmed(String portfolioId) {
        evictStressL1(portfolioId);
    }

    /** Drop sticky ASSUMED stress entries after hist Redis warm. */
    void evictStressL1(String portfolioId) {
        if (portfolioId == null || portfolioId.isBlank()) {
            return;
        }
        String prefix = portfolioId + "|";
        Iterator<Map.Entry<String, CachedStress>> it = stressL1.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, CachedStress> e = it.next();
            if (e.getKey().startsWith(prefix)) {
                it.remove();
            }
        }
    }

    public PortfolioIntelligenceResponse intelligence(String portfolioId) {
        return intelligence(portfolioId, null);
    }

    /** Attach By Portfolio weights for the All-books aggregate view. */
    public PortfolioIntelligenceResponse withAggregatePortfolioWeights(
            String userId, String persona, PortfolioIntelligenceResponse response) {
        if (response == null) {
            return null;
        }
        XRayDto xray = response.getXray();
        if (xray == null) {
            xray = XRayDto.builder().build();
            response.setXray(xray);
        }
        xray.setPortfolioWeights(
                xRaySummaryBuilder.portfolioWeightsFromBookValues(
                        aggregatePortfolioLoader.loadBrokerBookValues(userId, persona)));
        return response;
    }

    /** Attach a single 100% weight slice for one owned book. */
    public PortfolioIntelligenceResponse withSingleBookPortfolioWeights(
            PortfolioModelV1 portfolio, String portfolioId, PortfolioIntelligenceResponse response) {
        if (response == null || portfolio == null) {
            return response;
        }
        XRayDto xray = response.getXray();
        if (xray == null) {
            xray = XRayDto.builder().build();
            response.setXray(xray);
        }
        String name = portfolio.getName() != null && !portfolio.getName().isBlank()
                ? portfolio.getName().trim()
                : (portfolio.getBrokerType() != null
                        ? portfolio.getBrokerType().name()
                        : portfolioId);
        double value = portfolio.getTotalValue() != null ? portfolio.getTotalValue() : 0.0;
        if (value <= 0 && xray.getTotalValue() != null) {
            value = xray.getTotalValue();
        }
        xray.setPortfolioWeights(
                xRaySummaryBuilder.portfolioWeightsFromBookValues(Map.of(name, value)));
        return response;
    }

    public PortfolioIntelligenceResponse intelligence(String portfolioId, PortfolioModelV1 ownedPortfolio) {
        Timer.Sample sample = Timer.start(meterRegistry);
        boolean cacheHit = false;
        try {
            var cached = intelligenceRedisService != null
                    ? intelligenceRedisService.get(portfolioId)
                    : java.util.Optional.<PortfolioIntelligenceResponse>empty();
            if (cached.isPresent()) {
                cacheHit = true;
                return cached.get();
            }

            CompletableFuture<PortfolioIntelligenceResponse> created = new CompletableFuture<>();
            CompletableFuture<PortfolioIntelligenceResponse> existing = inFlight.putIfAbsent(portfolioId, created);
            if (existing == null) {
                try {
                    // leanSecurity=true: Overview/Health/X-Ray must not wait 12s on sector HTTP.
                    PortfolioIntelligenceSnapshot snapshot = buildSnapshot(portfolioId, ownedPortfolio, true, true, 0L,
                            true);
                    PortfolioIntelligenceResponse response = toIntelligenceResponse(snapshot);
                    if (intelligenceRedisService != null && isWarmEnoughToCache(snapshot, response)) {
                        intelligenceRedisService.put(portfolioId, response);
                    }
                    created.complete(response);
                    return response;
                } catch (Throwable t) {
                    created.completeExceptionally(t);
                    throw unwrapStatus(t);
                } finally {
                    inFlight.remove(portfolioId, created);
                }
            }

            try {
                return existing.join();
            } catch (java.util.concurrent.CompletionException e) {
                throw unwrapStatus(e);
            }
        } finally {
            sample.stop(Timer.builder("portfolio.intel.intelligence")
                    .tag("cache", cacheHit ? "hit" : "miss")
                    .register(meterRegistry));
        }
    }

    private PortfolioIntelligenceSnapshot buildSnapshot(
            String portfolioId, PortfolioModelV1 ownedPortfolio, boolean includeHistory) {
        return buildSnapshot(portfolioId, ownedPortfolio, includeHistory, true, 0L);
    }

    private PortfolioIntelligenceSnapshot buildSnapshot(
            String portfolioId,
            PortfolioModelV1 ownedPortfolio,
            boolean includeHistory,
            boolean fetchHistoryIfMiss) {
        return buildSnapshot(portfolioId, ownedPortfolio, includeHistory, fetchHistoryIfMiss, 0L);
    }

    private PortfolioIntelligenceSnapshot buildSnapshot(
            String portfolioId,
            PortfolioModelV1 ownedPortfolio,
            boolean includeHistory,
            boolean fetchHistoryIfMiss,
            long historyTimeoutOverrideMs) {
        return buildSnapshot(
                portfolioId, ownedPortfolio, includeHistory, fetchHistoryIfMiss, historyTimeoutOverrideMs, false);
    }

    private PortfolioIntelligenceSnapshot buildSnapshot(
            String portfolioId,
            PortfolioModelV1 ownedPortfolio,
            boolean includeHistory,
            boolean fetchHistoryIfMiss,
            long historyTimeoutOverrideMs,
            boolean leanSecurity) {
        if (ownedPortfolio == null) {
            return snapshotFactory.build(portfolioId, includeHistory, historyTimeoutOverrideMs, leanSecurity);
        }
        if (isAggregateCacheKey(portfolioId)) {
            return snapshotFactory.buildFromPortfolio(
                    ownedPortfolio,
                    includeHistory,
                    AggregatePortfolioKeys.RESPONSE_PORTFOLIO_ID,
                    portfolioId,
                    fetchHistoryIfMiss,
                    historyTimeoutOverrideMs,
                    leanSecurity);
        }
        return snapshotFactory.buildFromPortfolio(
                ownedPortfolio,
                includeHistory,
                null,
                null,
                fetchHistoryIfMiss,
                historyTimeoutOverrideMs,
                leanSecurity);
    }

    private static boolean isAggregateCacheKey(String portfolioId) {
        return portfolioId != null && portfolioId.startsWith("user:") && portfolioId.endsWith(":all");
    }

    private static RuntimeException unwrapStatus(Throwable t) {
        Throwable cur = t;
        while (cur instanceof java.util.concurrent.CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        if (cur instanceof ResponseStatusException rse) {
            return rse;
        }
        if (cur instanceof RuntimeException re) {
            return re;
        }
        return new RuntimeException(cur);
    }

    public IntelligenceSuggestResponse suggest(
            String portfolioId,
            String context,
            String query,
            String wire,
            int limit,
            PortfolioModelV1 ownedPortfolio) {
        PortfolioIntelligenceSnapshot snapshot = buildSnapshot(portfolioId, ownedPortfolio, false);
        IntelligenceSuggestResponse response = intelligenceSuggestService.suggest(snapshot, context, query, wire,
                limit);
        if (isAggregateCacheKey(portfolioId) && response != null) {
            response.setPortfolioId(AggregatePortfolioKeys.RESPONSE_PORTFOLIO_ID);
        }
        return response;
    }

    public java.util.Optional<StressResponse> getCachedStress(String portfolioId, StressRequest request) {
        StressRequest effective = request != null ? request : new StressRequest();
        CachedStress hit = stressL1.get(stressCacheKey(portfolioId, effective));
        if (hit != null && hit.expiresAtMs() > System.currentTimeMillis()) {
            return java.util.Optional.ofNullable(hit.response());
        }
        return java.util.Optional.empty();
    }

    public StressResponse stress(String portfolioId, StressRequest request) {
        return stress(portfolioId, request, null);
    }

    public StressResponse stress(String portfolioId, StressRequest request, PortfolioModelV1 ownedPortfolio) {
        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            StressRequest effective = request != null ? request : new StressRequest();
            String l1Key = stressCacheKey(portfolioId, effective);
            CachedStress hit = stressL1.get(l1Key);
            if (hit != null && hit.expiresAtMs() > System.currentTimeMillis()) {
                return hit.response();
            }

            // Soft fail-open on cold intel-hist (default 2.5s). Lean security skips
            // peer/index enrich.
            PortfolioIntelligenceSnapshot snapshot = buildSnapshot(
                    portfolioId,
                    ownedPortfolio,
                    true,
                    true,
                    snapshotFactory.getHistoryTimeoutStressSoftMs(),
                    true);
            StressResponse response = stressEngine.run(snapshot, effective);
            StressResponse finalized = stressEngine.finalizeAbs(response, snapshot.getTotalValue());
            if (isAggregateCacheKey(portfolioId) && finalized != null) {
                finalized.setPortfolioId(AggregatePortfolioKeys.RESPONSE_PORTFOLIO_ID);
            }
            if (finalized != null) {
                boolean assumed = Boolean.TRUE.equals(finalized.getBetaAssumed());
                long ttl = assumed ? STRESS_ASSUMED_L1_TTL_MS : STRESS_L1_TTL_MS;
                stressL1.put(l1Key, new CachedStress(finalized, System.currentTimeMillis() + ttl, assumed));
            }
            return finalized;
        } finally {
            sample.stop(Timer.builder("portfolio.intel.stress").register(meterRegistry));
        }
    }

    private static String stressCacheKey(String portfolioId, StressRequest request) {
        StringBuilder sb = new StringBuilder(portfolioId != null ? portfolioId : "");
        sb.append('|');
        if (request.getCustom() != null) {
            sb.append("C:").append(request.getCustom().getSector())
                    .append(':').append(request.getCustom().getShockPct());
        } else if (request.getPresets() != null && !request.getPresets().isEmpty()) {
            sb.append("P:").append(String.join(",", request.getPresets()));
        } else {
            sb.append("p:").append(request.getPreset() != null ? request.getPreset() : "NIFTY_DOWN_10");
        }
        return sb.toString();
    }

    public WhatIfResponse whatIf(String portfolioId, WhatIfRequest request) {
        return whatIf(portfolioId, request, null);
    }

    public WhatIfResponse whatIf(String portfolioId, WhatIfRequest request, PortfolioModelV1 ownedPortfolio) {
        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            PortfolioIntelligenceSnapshot snapshot = buildSnapshot(portfolioId, ownedPortfolio, false);
            return whatIfEngine.simulate(snapshot, request);
        } finally {
            sample.stop(Timer.builder("portfolio.intel.whatif").register(meterRegistry));
        }
    }

    public ReportPreviewResponse reportPreview(String portfolioId, ReportPreviewRequest request) {
        return reportPreview(portfolioId, request, null);
    }

    public ReportPreviewResponse reportPreview(
            String portfolioId, ReportPreviewRequest request, PortfolioModelV1 ownedPortfolio) {
        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            String period = request != null && request.getPeriod() != null
                    ? request.getPeriod().trim().toUpperCase(Locale.ROOT)
                    : "WEEKLY";
            if (!"WEEKLY".equals(period) && !"MONTHLY".equals(period)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "period must be WEEKLY or MONTHLY");
            }

            PortfolioIntelligenceResponse intel = intelligence(portfolioId, ownedPortfolio);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("portfolioId", portfolioId);
            summary.put("confidence", intel.getConfidence());

            return ReportPreviewResponse.builder()
                    .period(period)
                    .asOf(intel.getAsOf())
                    .summary(summary)
                    .health(intel.getHealth())
                    .risk(intel.getRisk())
                    .xray(intel.getXray())
                    .movers(null)
                    .stressSnapshot(null)
                    .build();
        } finally {
            sample.stop(Timer.builder("portfolio.intel.report").register(meterRegistry));
        }
    }

    private PortfolioIntelligenceResponse toIntelligenceResponse(PortfolioIntelligenceSnapshot snapshot) {
        long start = System.currentTimeMillis();
        HealthDto health = healthScoreEngine.compute(snapshot);
        RiskDto risk = riskRadarEngine.compute(snapshot);
        XRayDto xray = xRaySummaryBuilder.build(snapshot);
        double confidence = confidence(snapshot);

        PortfolioIntelligenceResponse response = PortfolioIntelligenceResponse.builder()
                .portfolioId(snapshot.getPortfolioId())
                .asOf(Instant.now())
                .confidence(confidence)
                .health(health)
                .risk(risk)
                .xray(xray)
                .build();

        log.info(
                "Intel computed portfolioId={} holdings={} historyPoints={} confidence={} health={} durationMs={}",
                snapshot.getPortfolioId(),
                snapshot.getHoldingsCount(),
                snapshot.getHistoryPoints(),
                confidence,
                health != null ? health.getScore() : null,
                System.currentTimeMillis() - start);
        return response;
    }

    private static double confidence(PortfolioIntelligenceSnapshot snapshot) {
        if (snapshot.getHoldingsCount() <= 0 || snapshot.getTotalValue() <= 0) {
            return 0.0;
        }
        if (snapshot.getHistoryPoints() >= HealthScoreConstants.MIN_HISTORY_POINTS
                && snapshot.getPortRetPct() != null
                && snapshot.getDailyVolPct() != null
                && snapshot.getBeta() != null) {
            return 0.9;
        }
        return 0.55;
    }

    /** Cache only when hist metrics are measured (confidence 0.9) and equities have sectors. */
    static boolean isWarmEnoughToCache(
            PortfolioIntelligenceSnapshot snapshot, PortfolioIntelligenceResponse response) {
        if (snapshot == null || response == null) {
            return false;
        }
        if (snapshot.getHistoryPoints() < HealthScoreConstants.MIN_HISTORY_POINTS) {
            return false;
        }
        Double conf = response.getConfidence();
        if (conf == null || conf < 0.9) {
            return false;
        }
        if (snapshot.getHoldings() != null) {
            for (PortfolioIntelligenceSnapshot.Holding h : snapshot.getHoldings()) {
                if (h != null && HealthScoreEngine.ASSET_EQUITY.equals(h.getAssetClass())
                        && (h.getSector() == null || h.getSector().isBlank()
                                || "Unknown".equalsIgnoreCase(h.getSector().trim()))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Resolve all-portfolios intelligence (cache check, weight enrichment, and NAV alignment).
     */
    public PortfolioIntelligenceResponse resolveAllIntelligence(
            String userId,
            @Nullable String persona,
            @Nullable Double nav,
            Supplier<PortfolioSummaryV1> overviewSupplier) {
        String cleanPersona = (persona == null || persona.isBlank()) ? null : persona.trim();
        String cacheKey = AggregatePortfolioKeys.cacheKey(userId)
                + (cleanPersona == null ? "" : ":" + cleanPersona);

        var cached = intelligenceRedisService != null
                ? intelligenceRedisService.get(cacheKey)
                : java.util.Optional.<PortfolioIntelligenceResponse>empty();
        if (cached.isPresent() && isUsableIntelCache(cached.get())) {
            log.debug("Intelligence cache=hit scope=ALL user={}", userId);
            PortfolioIntelligenceResponse hit = cached.get();
            PortfolioIntelligenceResponse enriched = (hit.getXray() == null
                    || hit.getXray().getPortfolioWeights() == null
                    || hit.getXray().getPortfolioWeights().isEmpty())
                            ? withAggregatePortfolioWeights(userId, cleanPersona, hit)
                            : hit;
            return alignXrayNavToValue(enriched, nav != null && nav > 0 ? nav : 0);
        }

        String overviewKey = userId + ":ALL:" + (cleanPersona == null ? "" : cleanPersona);
        FutureTask<PortfolioSummaryV1> overviewFuture = startOverviewFallbackIfNeeded(
                nav, overviewKey, overviewSupplier);

        PortfolioModelV1 merged = cleanPersona == null
                ? aggregatePortfolioLoader.loadMerged(userId)
                : aggregatePortfolioLoader.loadMerged(userId, cleanPersona);
        log.debug("Intelligence cache=miss scope=ALL user={}", userId);
        PortfolioIntelligenceResponse intel = withAggregatePortfolioWeights(
                userId, cleanPersona, intelligence(cacheKey, merged));
        if (intelligenceRedisService != null && isUsableIntelCache(intel)) {
            intelligenceRedisService.put(cacheKey, intel);
        }
        return alignIntelNav(intel, nav, overviewKey, overviewFuture);
    }

    /**
     * Resolve single-portfolio intelligence (cache check, weight enrichment, and NAV alignment).
     */
    public PortfolioIntelligenceResponse resolvePortfolioIntelligence(
            PortfolioModelV1 portfolio,
            String portfolioId,
            String userId,
            @Nullable Double nav,
            Supplier<PortfolioSummaryV1> overviewSupplier) {
        var cachedBook = intelligenceRedisService != null
                ? intelligenceRedisService.get(portfolioId)
                : java.util.Optional.<PortfolioIntelligenceResponse>empty();
        if (cachedBook.isPresent() && isUsableIntelCache(cachedBook.get())) {
            PortfolioIntelligenceResponse enriched = withSingleBookPortfolioWeights(
                    portfolio, portfolioId, cachedBook.get());
            return alignXrayNavToValue(enriched, nav != null && nav > 0 ? nav : 0);
        }

        String overviewKey = userId + ":" + portfolioId;
        FutureTask<PortfolioSummaryV1> overviewFuture = startOverviewFallbackIfNeeded(
                nav, overviewKey, overviewSupplier);

        PortfolioIntelligenceResponse intel = intelligence(portfolioId, portfolio);
        intel = withSingleBookPortfolioWeights(portfolio, portfolioId, intel);
        return alignIntelNav(intel, nav, overviewKey, overviewFuture);
    }

    private @Nullable FutureTask<PortfolioSummaryV1> startOverviewFallbackIfNeeded(
            @Nullable Double clientNav,
            String overviewKey,
            Supplier<PortfolioSummaryV1> overviewSupplier) {
        if (clientNav != null && clientNav > 0) {
            return null;
        }
        boolean[] created = {false};
        FutureTask<PortfolioSummaryV1> task = overviewInFlight.computeIfAbsent(overviewKey, key -> {
            created[0] = true;
            return new FutureTask<>(() -> {
                try {
                    return overviewSupplier.get();
                } finally {
                    overviewInFlight.remove(key);
                }
            });
        });
        if (created[0]) {
            overviewExecutor().execute(task);
        }
        return task;
    }

    private Executor overviewExecutor() {
        if (taskExecutor != null) {
            return taskExecutor;
        }
        if (fallbackOverviewExecutor == null) {
            synchronized (this) {
                if (fallbackOverviewExecutor == null) {
                    fallbackOverviewExecutor = Executors.newFixedThreadPool(4, r -> {
                        Thread t = new Thread(r, "intel-overview-fallback");
                        t.setDaemon(true);
                        return t;
                    });
                }
            }
        }
        return fallbackOverviewExecutor;
    }

    private PortfolioIntelligenceResponse alignIntelNav(
            PortfolioIntelligenceResponse intel,
            @Nullable Double clientNav,
            String overviewKey,
            @Nullable FutureTask<PortfolioSummaryV1> overviewFuture) {
        if (clientNav != null && clientNav > 0) {
            return alignXrayNavToValue(intel, clientNav);
        }
        if (overviewFuture == null) {
            return intel;
        }
        try {
            PortfolioSummaryV1 summary = overviewFuture.get(2_000, TimeUnit.MILLISECONDS);
            return alignXrayNavToSummary(intel, summary);
        } catch (TimeoutException te) {
            overviewInFlight.remove(overviewKey, overviewFuture);
            overviewFuture.cancel(true);
            log.warn("Intel NAV overview fallback timed out (>2000ms); cancelled in-flight task");
            return intel;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            overviewInFlight.remove(overviewKey, overviewFuture);
            overviewFuture.cancel(true);
            return intel;
        } catch (Exception e) {
            log.warn("Intel NAV align skipped overview fallback: {}", e.getMessage());
            return intel;
        }
    }

    static boolean isUsableIntelCache(@Nullable PortfolioIntelligenceResponse cached) {
        if (cached == null) {
            return false;
        }
        XRayDto xray = cached.getXray();
        return xray != null && xray.getTotalValue() != null && xray.getTotalValue() > 0;
    }

    private static PortfolioIntelligenceResponse alignXrayNavToSummary(
            PortfolioIntelligenceResponse intel, @Nullable PortfolioSummaryV1 summary) {
        if (intel == null || summary == null || summary.getCurrentValue() == null
                || summary.getCurrentValue() <= 0) {
            return intel;
        }
        return alignXrayNavToValue(intel, summary.getCurrentValue());
    }

    private static PortfolioIntelligenceResponse alignXrayNavToValue(
            PortfolioIntelligenceResponse intel, double nav) {
        if (intel == null || nav <= 0) {
            return intel;
        }
        XRayDto xray = intel.getXray();
        if (xray == null) {
            xray = XRayDto.builder().build();
            intel.setXray(xray);
        }
        xray.setTotalValue(nav);
        return intel;
    }
}
