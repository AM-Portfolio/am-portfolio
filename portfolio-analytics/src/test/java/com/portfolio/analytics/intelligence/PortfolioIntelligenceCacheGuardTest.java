package com.portfolio.analytics.intelligence;

import com.portfolio.model.analytics.intelligence.PortfolioIntelligenceResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortfolioIntelligenceCacheGuardTest {

    @Test
    void isWarmEnoughToCache_rejectsUnknownEquitySector() {
        PortfolioIntelligenceSnapshot snapshot = PortfolioIntelligenceSnapshot.builder()
                .historyPoints(30)
                .holdings(List.of(
                        PortfolioIntelligenceSnapshot.Holding.builder()
                                .symbol("RELIANCE")
                                .assetClass(HealthScoreEngine.ASSET_EQUITY)
                                .sector("Unknown")
                                .build()))
                .build();
        PortfolioIntelligenceResponse resp = PortfolioIntelligenceResponse.builder()
                .confidence(0.9)
                .build();

        assertFalse(PortfolioIntelligenceService.isWarmEnoughToCache(snapshot, resp));
    }

    @Test
    void isWarmEnoughToCache_acceptsWarmResolvedEquities() {
        PortfolioIntelligenceSnapshot snapshot = PortfolioIntelligenceSnapshot.builder()
                .historyPoints(30)
                .holdings(List.of(
                        PortfolioIntelligenceSnapshot.Holding.builder()
                                .symbol("RELIANCE")
                                .assetClass(HealthScoreEngine.ASSET_EQUITY)
                                .sector("Energy")
                                .build()))
                .build();
        PortfolioIntelligenceResponse resp = PortfolioIntelligenceResponse.builder()
                .confidence(0.9)
                .build();

        assertTrue(PortfolioIntelligenceService.isWarmEnoughToCache(snapshot, resp));
    }
}
