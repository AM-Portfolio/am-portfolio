package com.portfolio.analytics.intelligence;

import com.portfolio.model.analytics.intelligence.XRayDto;
import com.portfolio.model.portfolio.HoldingInstrumentClassifier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds X-Ray sector / industry / market-cap / asset-class weight slices from snapshot money weights.
 * Sector/Industry/Cap use full-book {@code weightPct} (same denominator as holdings Weight).
 * Mutual Funds are included on Sector; cash/NPS/FI/commodity roll into an Other residual so the pie ~100%.
 */
@Component
public class XRaySummaryBuilder {

    static final String SECTOR_OTHER = "Other";

    /** Asset classes excluded from Sector / Industry / Cap tabs (not Mutual Fund). */
    private static final java.util.Set<String> NON_SECTOR_CLASSES = java.util.Set.of(
            HealthScoreEngine.ASSET_FIXED_INCOME,
            HealthScoreEngine.ASSET_COMMODITY,
            HealthScoreEngine.ASSET_CASH,
            HealthScoreEngine.ASSET_NPS
    );

    public XRayDto build(PortfolioIntelligenceSnapshot snapshot) {
        return XRayDto.builder()
                .sectorWeights(withOtherResidual(snapshot,
                        groupWeights(snapshot, this::sectorKey, h -> !isNonSectorClass(h))))
                .industryWeights(withOtherResidual(snapshot,
                        groupWeights(snapshot, this::industryKey, h -> !isNonSectorClass(h))))
                .marketCapWeights(withOtherResidual(snapshot,
                        groupWeights(snapshot, this::marketCapKey, h -> !isNonSectorClass(h))))
                .assetClassWeights(groupWeights(
                        snapshot, h -> HealthScoreEngine.normalizeAssetClass(h.getAssetClass()), h -> true))
                .totalValue(PortfolioIntelligenceSnapshotFactory.round2(snapshot.getTotalValue()))
                .build();
    }

    /**
     * Builds By-Portfolio slices from book display name → current value (INR).
     * Used for All-Portfolios X-Ray; single-book callers pass one entry.
     */
    public List<XRayDto.WeightSliceDto> portfolioWeightsFromBookValues(Map<String, Double> bookValues) {
        if (bookValues == null || bookValues.isEmpty()) {
            return List.of();
        }
        double total = 0.0;
        for (Double v : bookValues.values()) {
            if (v != null && v > 0) {
                total += v;
            }
        }
        if (total <= 0) {
            return List.of();
        }
        List<XRayDto.WeightSliceDto> slices = new ArrayList<>();
        for (Map.Entry<String, Double> e : bookValues.entrySet()) {
            double value = e.getValue() != null ? e.getValue() : 0.0;
            if (value <= 0) {
                continue;
            }
            String name = e.getKey() == null || e.getKey().isBlank() ? "Unknown" : e.getKey().trim();
            slices.add(XRayDto.WeightSliceDto.builder()
                    .name(name)
                    .weightPct(PortfolioIntelligenceSnapshotFactory.round2((value / total) * 100.0))
                    .value(PortfolioIntelligenceSnapshotFactory.round2(value))
                    .build());
        }
        slices.sort(Comparator.comparingDouble(XRayDto.WeightSliceDto::getWeightPct).reversed());
        return slices;
    }

    private boolean isNonSectorClass(PortfolioIntelligenceSnapshot.Holding h) {
        String ac = HealthScoreEngine.normalizeAssetClass(h.getAssetClass());
        return NON_SECTOR_CLASSES.contains(ac);
    }

    private String sectorKey(PortfolioIntelligenceSnapshot.Holding h) {
        String ac = HealthScoreEngine.normalizeAssetClass(h.getAssetClass());
        // Same product-bucket force as PortfolioHeatmapProvider.forceProductSector.
        if (HealthScoreEngine.ASSET_MUTUAL_FUND.equals(ac)) {
            return HoldingInstrumentClassifier.SECTOR_MUTUAL_FUND;
        }
        if (HealthScoreEngine.ASSET_ETF.equals(ac)) {
            return HoldingInstrumentClassifier.SECTOR_ETF;
        }
        String key = h.getSector();
        if (key == null || key.isBlank() || HoldingInstrumentClassifier.isMissingSector(key)) {
            return "Unknown";
        }
        String t = key.trim();
        if ("Mutual_fund_demat".equalsIgnoreCase(t)
                || "MUTUAL_FUND".equalsIgnoreCase(t)
                || "Mutual Fund".equalsIgnoreCase(t)) {
            return HoldingInstrumentClassifier.SECTOR_MUTUAL_FUND;
        }
        if ("ETF".equalsIgnoreCase(t)
                || "ETFs".equalsIgnoreCase(t)
                || HoldingInstrumentClassifier.SECTOR_ETF.equalsIgnoreCase(t)) {
            return HoldingInstrumentClassifier.SECTOR_ETF;
        }
        return t;
    }

    private String industryKey(PortfolioIntelligenceSnapshot.Holding h) {
        String ac = HealthScoreEngine.normalizeAssetClass(h.getAssetClass());
        if (HealthScoreEngine.ASSET_MUTUAL_FUND.equals(ac)) {
            return HoldingInstrumentClassifier.INDUSTRY_MUTUAL_FUND;
        }
        if (HealthScoreEngine.ASSET_ETF.equals(ac)) {
            return HoldingInstrumentClassifier.INDUSTRY_ETF;
        }
        String key = h.getIndustry();
        if (key == null || key.isBlank()) {
            return "Unknown";
        }
        return key.trim();
    }

    private String marketCapKey(PortfolioIntelligenceSnapshot.Holding h) {
        String key = h.getMarketCap();
        if (key == null || key.isBlank()) {
            return "Unknown";
        }
        return key.trim();
    }

    /**
     * Full-book weights: sum holding.weightPct as-is (no equity-only renorm).
     */
    private List<XRayDto.WeightSliceDto> groupWeights(
            PortfolioIntelligenceSnapshot snapshot,
            java.util.function.Function<PortfolioIntelligenceSnapshot.Holding, String> keyFn,
            java.util.function.Predicate<PortfolioIntelligenceSnapshot.Holding> filter) {

        Map<String, Double> weightSums = new HashMap<>();
        Map<String, Double> valueSums = new HashMap<>();

        if (snapshot.getHoldings() != null) {
            for (PortfolioIntelligenceSnapshot.Holding h : snapshot.getHoldings()) {
                if (filter != null && !filter.test(h)) {
                    continue;
                }
                String key = keyFn.apply(h);
                if (key == null || key.isBlank()) {
                    key = "Unknown";
                }
                weightSums.merge(key, h.getWeightPct(), Double::sum);
                valueSums.merge(key, h.getValue(), Double::sum);
            }
        }

        List<XRayDto.WeightSliceDto> slices = new ArrayList<>();
        for (Map.Entry<String, Double> e : weightSums.entrySet()) {
            slices.add(XRayDto.WeightSliceDto.builder()
                    .name(e.getKey())
                    .weightPct(PortfolioIntelligenceSnapshotFactory.round2(e.getValue()))
                    .value(PortfolioIntelligenceSnapshotFactory.round2(
                            valueSums.getOrDefault(e.getKey(), 0.0)))
                    .build());
        }
        slices.sort(Comparator.comparingDouble(XRayDto.WeightSliceDto::getWeightPct).reversed());
        return slices;
    }

    private List<XRayDto.WeightSliceDto> withOtherResidual(
            PortfolioIntelligenceSnapshot snapshot, List<XRayDto.WeightSliceDto> slices) {
        double sumPct = 0.0;
        double sumVal = 0.0;
        for (XRayDto.WeightSliceDto s : slices) {
            sumPct += s.getWeightPct();
            if (s.getValue() != null) {
                sumVal += s.getValue();
            }
        }
        double remPct = PortfolioIntelligenceSnapshotFactory.round2(100.0 - sumPct);
        if (remPct < 0.5) {
            return slices;
        }
        double total = snapshot.getTotalValue();
        double remVal = PortfolioIntelligenceSnapshotFactory.round2(Math.max(0.0, total - sumVal));
        List<XRayDto.WeightSliceDto> out = new ArrayList<>(slices);
        out.add(XRayDto.WeightSliceDto.builder()
                .name(SECTOR_OTHER)
                .weightPct(remPct)
                .value(remVal)
                .build());
        out.sort(Comparator.comparingDouble(XRayDto.WeightSliceDto::getWeightPct).reversed());
        return out;
    }
}
