package com.portfolio.api;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.am.security.context.UserContext;
import com.portfolio.analytics.intelligence.AggregatePortfolioKeys;
import com.portfolio.analytics.intelligence.AggregatePortfolioLoader;
import com.portfolio.analytics.intelligence.PortfolioIntelligenceService;
import com.portfolio.analytics.service.HeatmapLookthroughService;
import com.portfolio.analytics.service.providers.portfolio.PortfolioAnalyticsFacade;
import com.portfolio.api.security.PortfolioOwnerAssert;
import com.portfolio.model.analytics.intelligence.IntelligenceSuggestResponse;
import com.portfolio.model.analytics.intelligence.PortfolioIntelligenceResponse;
import com.portfolio.model.analytics.intelligence.ReportPreviewRequest;
import com.portfolio.model.analytics.intelligence.ReportPreviewResponse;
import com.portfolio.model.analytics.intelligence.StressRequest;
import com.portfolio.model.analytics.intelligence.StressResponse;
import com.portfolio.model.analytics.intelligence.WhatIfRequest;
import com.portfolio.model.analytics.intelligence.WhatIfResponse;
import com.portfolio.model.analytics.intelligence.XRayDto;
import com.portfolio.model.analytics.lookthrough.HeatmapLookthroughResponse;
import com.portfolio.model.analytics.request.AdvancedAnalyticsRequest;
import com.portfolio.model.analytics.request.CoreIdentifiers;
import com.portfolio.model.analytics.request.FeatureToggles;
import com.portfolio.model.analytics.response.AdvancedAnalyticsResponse;
import com.portfolio.model.TimeInterval;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.redis.service.PortfolioIntelligenceRedisService;
import com.portfolio.service.PortfolioDashboardService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * REST controller for portfolio analytics.
 * Literal {@code /all/**} routes are registered before
 * {@code /{portfolioId}/**}.
 */
@RestController
@RequestMapping("/v1/analytics/portfolio")
@RequiredArgsConstructor
@Slf4j
@Tag(name = "Portfolio Analytics", description = "Advanced analytics endpoints for portfolio data")
public class PortfolioAnalyticsController {

    private final PortfolioAnalyticsFacade portfolioAnalyticsFacade;
    private final PortfolioDashboardService portfolioDashboardService;
    private final PortfolioOwnerAssert portfolioOwnerAssert;
    private final PortfolioIntelligenceService portfolioIntelligenceService;
    private final AggregatePortfolioLoader aggregatePortfolioLoader;
    @org.springframework.lang.Nullable
    private final PortfolioIntelligenceRedisService portfolioIntelligenceRedisService;
    private final HeatmapLookthroughService heatmapLookthroughService;

    // ── All-Portfolios aggregate (literal paths; before /{portfolioId}/**) ──

    @Operation(summary = "All-portfolios advanced analytics", operationId = "getAllPortfoliosAdvancedAnalytics")
    @PostMapping("/all/advanced")
    public ResponseEntity<AdvancedAnalyticsResponse> getAllAdvancedAnalytics(
            @RequestBody(required = false) AdvancedAnalyticsRequest request,
            @RequestParam(required = false) String persona) {
        String userId = UserContext.getUserIdOrThrow();
        request = normalizeAdvancedRequest(request, AggregatePortfolioKeys.RESPONSE_PORTFOLIO_ID);
        request.setCacheOwnerUserId(userId);
        request.setCachePersona(persona);
        var cachedAdv = portfolioAnalyticsFacade.getCachedAdvancedAnalytics(request);
        if (cachedAdv.isPresent()) {
            AdvancedAnalyticsResponse hit = cachedAdv.get();
            hit.setPortfolioId(AggregatePortfolioKeys.RESPONSE_PORTFOLIO_ID);
            return ResponseEntity.ok(hit);
        }
        PortfolioModelV1 merged = (persona == null || persona.isBlank())
                ? aggregatePortfolioLoader.loadMerged(userId)
                : aggregatePortfolioLoader.loadMerged(userId, persona);
        request.setPrefetchedPortfolio(merged);
        log.info("REST request for advanced analytics on ALL portfolios user={}", userId);

        AdvancedAnalyticsResponse response = portfolioAnalyticsFacade.calculateAdvancedAnalytics(request);
        if (response.getSummary() == null) {
            try {
                TimeInterval interval = TimeInterval.ONE_DAY;
                if (request.getTimeFrame() != null) {
                    interval = TimeInterval.fromCode(request.getTimeFrame().name());
                }
                PortfolioSummaryV1 summary = portfolioDashboardService.overviewPortfolio(userId, interval, persona);
                if (summary != null) {
                    summary.setMarketCapHoldings(null);
                    summary.setSectorialHoldings(null);
                    summary.setBrokerPortfolios(null);
                    response.setSummary(summary);
                }
            } catch (Exception e) {
                log.warn("Failed to attach all-portfolios summary to advanced analytics", e);
            }
        }
        response.setPortfolioId(AggregatePortfolioKeys.RESPONSE_PORTFOLIO_ID);
        return ResponseEntity.ok(response);
    }

    @Operation(summary = "All-portfolios intelligence suggest", operationId = "suggestAllPortfoliosIntelligence")
    @GetMapping("/all/suggest")
    public ResponseEntity<IntelligenceSuggestResponse> suggestAll(
            @RequestParam String context,
            @RequestParam(required = false, defaultValue = "") String q,
            @RequestParam(required = false) String wire,
            @RequestParam(required = false, defaultValue = "8") int limit) {
        String userId = UserContext.getUserIdOrThrow();
        String cacheKey = AggregatePortfolioKeys.cacheKey(userId);
        PortfolioModelV1 merged = aggregatePortfolioLoader.loadMerged(userId);
        log.info("REST suggest ALL context={} q={}", context, q);
        return ResponseEntity.ok(
                portfolioIntelligenceService.suggest(cacheKey, context, q, wire, limit, merged));
    }

    @Operation(summary = "All-portfolios intelligence", operationId = "getAllPortfoliosIntelligence")
    @PostMapping("/all/intelligence")
    public ResponseEntity<PortfolioIntelligenceResponse> getAllIntelligence(
            @RequestParam(required = false) String persona,
            @RequestParam(required = false) Double nav) {
        String userId = UserContext.getUserIdOrThrow();
        String cacheKey = AggregatePortfolioKeys.cacheKey(userId)
                + (persona == null || persona.isBlank() ? "" : ":" + persona.trim());
        // Skip Mongo merge when Overview intel is already warm in Redis.
        var cached = portfolioIntelligenceRedisService != null
                ? portfolioIntelligenceRedisService.get(cacheKey)
                : java.util.Optional.<PortfolioIntelligenceResponse>empty();
        PortfolioIntelligenceResponse intel;
        if (cached.isPresent() && isUsableIntelCache(cached.get())) {
            log.debug("REST request for intelligence on ALL portfolios user={} cache=hit", userId);
            PortfolioIntelligenceResponse hit = cached.get();
            if (hit.getXray() == null || hit.getXray().getPortfolioWeights() == null
                    || hit.getXray().getPortfolioWeights().isEmpty()) {
                intel = portfolioIntelligenceService.withAggregatePortfolioWeights(userId, persona, hit);
            } else {
                intel = hit;
            }
            return ResponseEntity.ok(alignXrayNavToValue(intel, nav != null && nav > 0 ? nav : 0));
        }
        java.util.concurrent.CompletableFuture<PortfolioSummaryV1> overviewFuture = (nav == null || nav <= 0)
                ? java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> portfolioDashboardService.overviewPortfolio(userId, TimeInterval.ONE_DAY, persona))
                : null;
        PortfolioModelV1 merged = (persona == null || persona.isBlank())
                ? aggregatePortfolioLoader.loadMerged(userId)
                : aggregatePortfolioLoader.loadMerged(userId, persona);
        log.debug("REST request for intelligence on ALL portfolios user={} cache=miss", userId);
        intel = portfolioIntelligenceService.withAggregatePortfolioWeights(
                userId, persona, portfolioIntelligenceService.intelligence(cacheKey, merged));
        if (portfolioIntelligenceRedisService != null && isUsableIntelCache(intel)) {
            portfolioIntelligenceRedisService.put(cacheKey, intel);
        }
        return ResponseEntity.ok(alignIntelNav(
                intel,
                nav,
                overviewFuture != null
                        ? overviewFuture::join
                        : () -> portfolioDashboardService.overviewPortfolio(userId, TimeInterval.ONE_DAY, persona)));
    }

    /**
     * Empty / zero-NAV poison must not stick as a warm hit (confidence alone was
     * keeping 0 NAV).
     */
    private static boolean isUsableIntelCache(
            com.portfolio.model.analytics.intelligence.PortfolioIntelligenceResponse cached) {
        if (cached == null) {
            return false;
        }
        var xray = cached.getXray();
        return xray != null && xray.getTotalValue() != null && xray.getTotalValue() > 0;
    }

    /**
     * Summary KPIs are SoT; pin X-Ray headline NAV to the sticky overview window.
     */
    private static PortfolioIntelligenceResponse alignXrayNavToSummary(
            PortfolioIntelligenceResponse intel, PortfolioSummaryV1 summary) {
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

    /**
     * Prefer client NAV (already painted KPI) over a second live overview call.
     * Overview fallback is soft-bounded — dig verify showed it can hang for tens of
     * seconds on some books; never block intelligence behind that.
     */
    private PortfolioIntelligenceResponse alignIntelNav(
            PortfolioIntelligenceResponse intel,
            Double clientNav,
            java.util.function.Supplier<PortfolioSummaryV1> overviewSupplier) {
        if (clientNav != null && clientNav > 0) {
            return alignXrayNavToValue(intel, clientNav);
        }
        try {
            PortfolioSummaryV1 summary = java.util.concurrent.CompletableFuture
                    .supplyAsync(overviewSupplier)
                    .orTimeout(350, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        log.warn("Intel NAV overview fallback soft-timeout: {}", ex.getMessage());
                        return null;
                    })
                    .join();
            return alignXrayNavToSummary(intel, summary);
        } catch (Exception e) {
            log.warn("Intel NAV align skipped overview fallback: {}", e.getMessage());
            return intel;
        }
    }

    @Operation(summary = "All-portfolios stress", operationId = "runAllPortfoliosStress")
    @PostMapping("/all/stress")
    public ResponseEntity<StressResponse> runAllStress(
            @RequestBody(required = false) StressRequest request,
            @RequestParam(required = false) String persona) {
        String userId = UserContext.getUserIdOrThrow();
        String cacheKey = AggregatePortfolioKeys.cacheKey(userId)
                + (persona == null || persona.isBlank() ? "" : ":" + persona.trim());
        var cachedStress = portfolioIntelligenceService.getCachedStress(cacheKey, request);
        if (cachedStress.isPresent()) {
            StressResponse hit = cachedStress.get();
            hit.setPortfolioId(AggregatePortfolioKeys.RESPONSE_PORTFOLIO_ID);
            return ResponseEntity.ok(hit);
        }
        PortfolioModelV1 merged = (persona == null || persona.isBlank())
                ? aggregatePortfolioLoader.loadMerged(userId)
                : aggregatePortfolioLoader.loadMerged(userId, persona);
        log.info("REST request for stress on ALL portfolios user={} persona={}", userId, persona);
        return ResponseEntity.ok(portfolioIntelligenceService.stress(cacheKey, request, merged));
    }

    @Operation(summary = "All-portfolios what-if", operationId = "runAllPortfoliosWhatIf")
    @PostMapping("/all/what-if")
    public ResponseEntity<WhatIfResponse> runAllWhatIf(@RequestBody WhatIfRequest request) {
        String userId = UserContext.getUserIdOrThrow();
        String cacheKey = AggregatePortfolioKeys.cacheKey(userId);
        PortfolioModelV1 merged = aggregatePortfolioLoader.loadMerged(userId);
        log.info("REST request for what-if on ALL portfolios user={}", userId);
        return ResponseEntity.ok(portfolioIntelligenceService.whatIf(cacheKey, request, merged));
    }

    // ── Single portfolio ──

    @Operation(summary = "Heatmap scheme lookthrough", description = "Fund → sector → stock constituents for one ETF/MF tile. Requires portfolio ownership.", operationId = "getHeatmapLookthrough")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Lookthrough resolved", content = @Content(mediaType = "application/json", schema = @Schema(implementation = HeatmapLookthroughResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid portfolioId or schemeIsin"),
            @ApiResponse(responseCode = "403", description = "Caller is not the portfolio owner"),
            @ApiResponse(responseCode = "404", description = "Portfolio not found")
    })
    @GetMapping("/{portfolioId}/heatmap/lookthrough")
    public ResponseEntity<HeatmapLookthroughResponse> getHeatmapLookthrough(
            @PathVariable String portfolioId,
            @RequestParam String schemeIsin,
            @RequestParam(required = false) Double schemeValue) {
        if (isReservedAll(portfolioId) || invalidPortfolioId(portfolioId)) {
            return ResponseEntity.badRequest().build();
        }
        if (schemeIsin == null || schemeIsin.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        portfolioOwnerAssert.requireOwner(portfolioId);
        log.info("REST heatmap lookthrough portfolio={} schemeIsin={}", portfolioId, schemeIsin);
        return ResponseEntity.ok(heatmapLookthroughService.lookthrough(schemeIsin, schemeValue));
    }

    @Operation(summary = "Get advanced portfolio analytics", description = "Retrieves comprehensive analytics for a portfolio with customizable components and timeframes. Requires portfolio ownership.", operationId = "getAdvancedPortfolioAnalytics")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Analytics data retrieved successfully", content = @Content(mediaType = "application/json", schema = @Schema(implementation = AdvancedAnalyticsResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid request parameters"),
            @ApiResponse(responseCode = "403", description = "Caller is not the portfolio owner"),
            @ApiResponse(responseCode = "404", description = "Portfolio not found")
    })
    @PostMapping("/{portfolioId}/advanced")
    public ResponseEntity<AdvancedAnalyticsResponse> getAdvancedAnalytics(
            @PathVariable String portfolioId,
            @RequestBody(required = false) AdvancedAnalyticsRequest request) {
        if (isReservedAll(portfolioId) || invalidPortfolioId(portfolioId)) {
            log.warn("REST request for advanced analytics on invalid portfolio: {}", portfolioId);
            return ResponseEntity.badRequest().build();
        }

        portfolioOwnerAssert.requireOwner(portfolioId);
        request = normalizeAdvancedRequest(request, portfolioId);
        request.setCacheOwnerUserId(UserContext.getUserIdOrThrow());

        log.info("REST request for advanced analytics on portfolio: {} with timeframe: {} to {}",
                portfolioId, request.getTimeFrame());

        AdvancedAnalyticsResponse response = portfolioAnalyticsFacade.calculateAdvancedAnalytics(request);

        if (response.getSummary() == null) {
            try {
                String userId = UserContext.getUserIdOrThrow();
                TimeInterval interval = TimeInterval.ONE_DAY;
                if (request.getTimeFrame() != null) {
                    interval = TimeInterval.fromCode(request.getTimeFrame().name());
                }
                PortfolioSummaryV1 summary = portfolioDashboardService.overviewPortfolio(userId, portfolioId, interval);
                if (summary != null) {
                    summary.setMarketCapHoldings(null);
                    summary.setSectorialHoldings(null);
                    summary.setBrokerPortfolios(null);

                    response.setSummary(summary);
                }
            } catch (Exception e) {
                log.warn("Failed to attach portfolio summary to advanced analytics response", e);
            }
        }

        return ResponseEntity.ok(response);
    }

    @Operation(summary = "Portfolio intelligence", description = "Health, Risk, and X-Ray summary. Requires portfolio ownership.", operationId = "getPortfolioIntelligence")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Intelligence computed", content = @Content(mediaType = "application/json", schema = @Schema(implementation = PortfolioIntelligenceResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid portfolioId"),
            @ApiResponse(responseCode = "401", description = "Unauthenticated"),
            @ApiResponse(responseCode = "403", description = "Caller is not the portfolio owner"),
            @ApiResponse(responseCode = "404", description = "Portfolio not found")
    })
    @PostMapping("/{portfolioId}/intelligence")
    public ResponseEntity<PortfolioIntelligenceResponse> getIntelligence(
            @PathVariable String portfolioId,
            @RequestParam(required = false) Double nav) {
        if (isReservedAll(portfolioId) || invalidPortfolioId(portfolioId)) {
            return ResponseEntity.badRequest().build();
        }
        var portfolio = portfolioOwnerAssert.requireOwner(portfolioId);
        log.info("REST request for intelligence on portfolio: {}", portfolioId);
        String userId = UserContext.getUserIdOrThrow();
        var cachedBook = portfolioIntelligenceRedisService != null
                ? portfolioIntelligenceRedisService.get(portfolioId)
                : java.util.Optional.<PortfolioIntelligenceResponse>empty();
        if (cachedBook.isPresent() && isUsableIntelCache(cachedBook.get())) {
            PortfolioIntelligenceResponse intel = portfolioIntelligenceService.withSingleBookPortfolioWeights(
                    portfolio, portfolioId, cachedBook.get());
            return ResponseEntity.ok(alignXrayNavToValue(intel, nav != null && nav > 0 ? nav : 0));
        }
        java.util.concurrent.CompletableFuture<PortfolioSummaryV1> overviewFuture = (nav == null || nav <= 0)
                ? java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> portfolioDashboardService.overviewPortfolio(userId, portfolioId, TimeInterval.ONE_DAY))
                : null;
        PortfolioIntelligenceResponse intel = portfolioIntelligenceService.intelligence(portfolioId, portfolio);
        intel = portfolioIntelligenceService.withSingleBookPortfolioWeights(portfolio, portfolioId, intel);
        return ResponseEntity.ok(alignIntelNav(
                intel,
                nav,
                overviewFuture != null
                        ? overviewFuture::join
                        : () -> portfolioDashboardService.overviewPortfolio(userId, portfolioId, TimeInterval.ONE_DAY)));
    }

    @Operation(summary = "Intelligence typeahead suggest", description = "Context-aware suggestions: STRESS_SECTOR | WHAT_IF_SYMBOL | WHAT_IF_SECTOR | CLASS_ADD_NAME", operationId = "suggestPortfolioIntelligence")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Suggestions", content = @Content(mediaType = "application/json", schema = @Schema(implementation = IntelligenceSuggestResponse.class))),
            @ApiResponse(responseCode = "401", description = "Unauthenticated"),
            @ApiResponse(responseCode = "403", description = "Caller is not the portfolio owner"),
            @ApiResponse(responseCode = "404", description = "Portfolio not found")
    })
    @GetMapping("/{portfolioId}/suggest")
    public ResponseEntity<IntelligenceSuggestResponse> suggest(
            @PathVariable String portfolioId,
            @RequestParam String context,
            @RequestParam(required = false, defaultValue = "") String q,
            @RequestParam(required = false) String wire,
            @RequestParam(required = false, defaultValue = "8") int limit) {
        if (isReservedAll(portfolioId) || invalidPortfolioId(portfolioId)) {
            return ResponseEntity.badRequest().build();
        }
        var portfolio = portfolioOwnerAssert.requireOwner(portfolioId);
        log.info("REST suggest portfolio={} context={} q={}", portfolioId, context, q);
        return ResponseEntity.ok(
                portfolioIntelligenceService.suggest(portfolioId, context, q, wire, limit, portfolio));
    }

    @Operation(summary = "Stress scenarios", description = "Scenario estimate shocks. Requires portfolio ownership. No Mongo writes. Supports single preset or presets[] batch.", operationId = "runPortfolioStress")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Stress estimate", content = @Content(mediaType = "application/json", schema = @Schema(implementation = StressResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid preset or custom shock"),
            @ApiResponse(responseCode = "401", description = "Unauthenticated"),
            @ApiResponse(responseCode = "403", description = "Caller is not the portfolio owner"),
            @ApiResponse(responseCode = "404", description = "Portfolio not found")
    })
    @PostMapping("/{portfolioId}/stress")
    public ResponseEntity<StressResponse> runStress(
            @PathVariable String portfolioId,
            @RequestBody(required = false) StressRequest request) {
        if (isReservedAll(portfolioId) || invalidPortfolioId(portfolioId)) {
            return ResponseEntity.badRequest().build();
        }
        var portfolio = portfolioOwnerAssert.requireOwner(portfolioId);
        log.info("REST request for stress on portfolio: {}", portfolioId);
        return ResponseEntity.ok(portfolioIntelligenceService.stress(portfolioId, request, portfolio));
    }

    @Operation(summary = "What-if simulation", description = "Stateless before/after health and weights. Requires portfolio ownership. No Mongo writes.", operationId = "runPortfolioWhatIf")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "What-if result", content = @Content(mediaType = "application/json", schema = @Schema(implementation = WhatIfResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid mode or parameters"),
            @ApiResponse(responseCode = "401", description = "Unauthenticated"),
            @ApiResponse(responseCode = "403", description = "Caller is not the portfolio owner"),
            @ApiResponse(responseCode = "404", description = "Portfolio not found")
    })
    @PostMapping("/{portfolioId}/what-if")
    public ResponseEntity<WhatIfResponse> runWhatIf(
            @PathVariable String portfolioId,
            @RequestBody WhatIfRequest request) {
        if (isReservedAll(portfolioId) || invalidPortfolioId(portfolioId)) {
            return ResponseEntity.badRequest().build();
        }
        var portfolio = portfolioOwnerAssert.requireOwner(portfolioId);
        log.info("REST request for what-if on portfolio: {}", portfolioId);
        return ResponseEntity.ok(portfolioIntelligenceService.whatIf(portfolioId, request, portfolio));
    }

    @Operation(summary = "Report preview", description = "Weekly/monthly JSON payload for future PDF. Requires portfolio ownership. No PDF/email.", operationId = "getPortfolioReportPreview")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Report preview", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ReportPreviewResponse.class))),
            @ApiResponse(responseCode = "400", description = "Invalid period"),
            @ApiResponse(responseCode = "401", description = "Unauthenticated"),
            @ApiResponse(responseCode = "403", description = "Caller is not the portfolio owner"),
            @ApiResponse(responseCode = "404", description = "Portfolio not found")
    })
    @PostMapping("/{portfolioId}/report/preview")
    public ResponseEntity<ReportPreviewResponse> reportPreview(
            @PathVariable String portfolioId,
            @RequestBody(required = false) ReportPreviewRequest request) {
        if (isReservedAll(portfolioId) || invalidPortfolioId(portfolioId)) {
            return ResponseEntity.badRequest().build();
        }
        var portfolio = portfolioOwnerAssert.requireOwner(portfolioId);
        log.info("REST request for report preview on portfolio: {}", portfolioId);
        return ResponseEntity.ok(portfolioIntelligenceService.reportPreview(portfolioId, request, portfolio));
    }

    private static AdvancedAnalyticsRequest normalizeAdvancedRequest(
            AdvancedAnalyticsRequest request, String portfolioId) {
        if (request == null) {
            request = new AdvancedAnalyticsRequest();
        }
        if (request.getCoreIdentifiers() == null) {
            request.setCoreIdentifiers(new CoreIdentifiers());
        }
        if (request.getFeatureToggles() == null) {
            request.setFeatureToggles(new FeatureToggles());
        }
        var toggles = request.getFeatureToggles();
        if (!toggles.isIncludeHeatmap()
                && !toggles.isIncludeMovers()
                && !toggles.isIncludeSectorAllocation()
                && !toggles.isIncludeMarketCapAllocation()) {
            toggles.setIncludeHeatmap(true);
            toggles.setIncludeMovers(true);
            toggles.setIncludeSectorAllocation(true);
            toggles.setIncludeMarketCapAllocation(true);
        }
        request.getCoreIdentifiers().setPortfolioId(portfolioId);
        return request;
    }

    private static boolean isReservedAll(String portfolioId) {
        return portfolioId != null && portfolioId.equalsIgnoreCase("all");
    }

    private static boolean invalidPortfolioId(String portfolioId) {
        return portfolioId == null || portfolioId.equals("undefined") || portfolioId.equals("null");
    }
}
