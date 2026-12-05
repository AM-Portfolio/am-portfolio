package com.portfolio.analytics.intelligence;

import com.am.common.amcommondata.model.PortfolioModelV1;
import com.portfolio.model.analytics.intelligence.HealthDto;
import com.portfolio.model.analytics.intelligence.PortfolioIntelligenceResponse;
import com.portfolio.model.analytics.intelligence.XRayDto;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;
import com.portfolio.redis.service.PortfolioIntelligenceRedisService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class PortfolioIntelligenceServiceResolveTest {

    private PortfolioIntelligenceService buildService(
            PortfolioIntelligenceSnapshotFactory snapshotFactory,
            PortfolioIntelligenceRedisService redisService) {
        return new PortfolioIntelligenceService(
                snapshotFactory,
                mock(HealthScoreEngine.class),
                mock(RiskRadarEngine.class),
                mock(XRaySummaryBuilder.class),
                mock(AggregatePortfolioLoader.class),
                mock(StressEngine.class),
                mock(WhatIfEngine.class),
                mock(IntelligenceSuggestService.class),
                redisService,
                new SimpleMeterRegistry());
    }

    @Test
    void resolvePortfolioIntelligence_cacheHit_alignsNavWithoutOverviewFallback() {
        PortfolioIntelligenceRedisService redis = mock(PortfolioIntelligenceRedisService.class);
        PortfolioIntelligenceService service = spy(buildService(mock(PortfolioIntelligenceSnapshotFactory.class), redis));

        String pid = UUID.randomUUID().toString();
        PortfolioIntelligenceResponse cached = PortfolioIntelligenceResponse.builder()
                .portfolioId(pid)
                .confidence(0.9)
                .health(HealthDto.builder().score(80).build())
                .xray(XRayDto.builder().totalValue(1000.0).build())
                .build();
        when(redis.get(pid)).thenReturn(Optional.of(cached));
        doReturn(cached).when(service).withSingleBookPortfolioWeights(any(), anyString(), any());

        AtomicInteger overviewCalls = new AtomicInteger();
        PortfolioModelV1 model = new PortfolioModelV1();
        model.setId(UUID.fromString(pid));

        PortfolioIntelligenceResponse res = service.resolvePortfolioIntelligence(
                model, pid, "u1", 2500.0, () -> {
                    overviewCalls.incrementAndGet();
                    return PortfolioSummaryV1.builder().currentValue(9999.0).build();
                });

        assertEquals(2500.0, res.getXray().getTotalValue());
        assertEquals(0, overviewCalls.get());
    }

    @Test
    void resolvePortfolioIntelligence_slowOverview_timesOutAndCancelsTask() throws Exception {
        PortfolioIntelligenceRedisService redis = mock(PortfolioIntelligenceRedisService.class);
        when(redis.get(anyString())).thenReturn(Optional.empty());
        PortfolioIntelligenceService service = spy(buildService(mock(PortfolioIntelligenceSnapshotFactory.class), redis));

        String pid = UUID.randomUUID().toString();
        PortfolioIntelligenceResponse computed = PortfolioIntelligenceResponse.builder()
                .portfolioId(pid)
                .confidence(0.55)
                .xray(XRayDto.builder().totalValue(1200.0).build())
                .build();
        doReturn(computed).when(service).intelligence(eq(pid), any());
        doReturn(computed).when(service).withSingleBookPortfolioWeights(any(), anyString(), any());

        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicBoolean wasInterrupted = new AtomicBoolean(false);
        PortfolioModelV1 model = new PortfolioModelV1();
        model.setId(UUID.fromString(pid));

        PortfolioIntelligenceResponse res = service.resolvePortfolioIntelligence(
                model, pid, "u1", null, () -> {
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException ie) {
                        wasInterrupted.set(true);
                        interrupted.countDown();
                        Thread.currentThread().interrupt();
                    }
                    return PortfolioSummaryV1.builder().currentValue(9999.0).build();
                });

        assertEquals(1200.0, res.getXray().getTotalValue());
        assertTrue(interrupted.await(2, TimeUnit.SECONDS));
        assertTrue(wasInterrupted.get());
    }

    @Test
    void resolveAllIntelligence_redisHitAndMiss_routesMergeCorrectly() {
        PortfolioIntelligenceRedisService redis = mock(PortfolioIntelligenceRedisService.class);
        AggregatePortfolioLoader loader = mock(AggregatePortfolioLoader.class);
        PortfolioIntelligenceService service = spy(new PortfolioIntelligenceService(
                mock(PortfolioIntelligenceSnapshotFactory.class),
                mock(HealthScoreEngine.class),
                mock(RiskRadarEngine.class),
                mock(XRaySummaryBuilder.class),
                loader,
                mock(StressEngine.class),
                mock(WhatIfEngine.class),
                mock(IntelligenceSuggestService.class),
                redis,
                new SimpleMeterRegistry()));

        String cacheKey = AggregatePortfolioKeys.cacheKey("u1");
        PortfolioIntelligenceResponse hit = PortfolioIntelligenceResponse.builder()
                .portfolioId("ALL")
                .confidence(0.9)
                .xray(XRayDto.builder().totalValue(5000.0).portfolioWeights(List.of()).build())
                .build();
        when(redis.get(cacheKey)).thenReturn(Optional.of(hit));
        doReturn(hit).when(service).withAggregatePortfolioWeights(eq("u1"), isNull(), any());

        PortfolioIntelligenceResponse hitRes = service.resolveAllIntelligence(
                "u1", null, 5000.0, () -> PortfolioSummaryV1.builder().currentValue(5000.0).build());
        assertEquals(5000.0, hitRes.getXray().getTotalValue());
        verify(loader, never()).loadMerged(anyString());

        when(redis.get(cacheKey)).thenReturn(Optional.empty());
        PortfolioModelV1 merged = new PortfolioModelV1();
        when(loader.loadMerged("u1")).thenReturn(merged);
        PortfolioIntelligenceResponse missRes = PortfolioIntelligenceResponse.builder()
                .portfolioId("ALL")
                .confidence(0.9)
                .xray(XRayDto.builder().totalValue(7000.0).build())
                .build();
        doReturn(missRes).when(service).intelligence(cacheKey, merged);
        doReturn(missRes).when(service).withAggregatePortfolioWeights(eq("u1"), isNull(), any());

        PortfolioIntelligenceResponse out = service.resolveAllIntelligence(
                "u1", null, 7000.0, () -> PortfolioSummaryV1.builder().currentValue(7000.0).build());
        assertEquals(7000.0, out.getXray().getTotalValue());
        verify(loader).loadMerged("u1");
    }
}
