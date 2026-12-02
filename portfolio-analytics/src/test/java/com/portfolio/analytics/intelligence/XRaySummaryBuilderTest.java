package com.portfolio.analytics.intelligence;

import com.portfolio.model.analytics.intelligence.XRayDto;
import com.portfolio.model.portfolio.HoldingInstrumentClassifier;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XRaySummaryBuilderTest {

    private final XRaySummaryBuilder builder = new XRaySummaryBuilder();

    @Test
    void groupsWeightAndValue_andSetsTotalValue() {
        PortfolioIntelligenceSnapshot snapshot = PortfolioIntelligenceSnapshot.builder()
                .portfolioId("fixture")
                .holdings(List.of(
                        holding("HDFCBANK", 250_000, 25.00, "Banking", "Banks", "LARGE_CAP"),
                        holding("ICICIBANK", 100_000, 10.00, "Banking", "Banks", "LARGE_CAP"),
                        holding("TCS", 150_000, 15.00, "IT", "Software", "LARGE_CAP"),
                        holding("INFY", 50_000, 5.00, "IT", "Software", "LARGE_CAP"),
                        holding("RELIANCE", 200_000, 20.00, "Energy", "Oil", "LARGE_CAP"),
                        holding("MIDA", 100_000, 10.00, "Pharma", "Drugs", "MID_CAP"),
                        holding("SMALLB", 150_000, 15.00, "Pharma", "Drugs", "SMALL_CAP")
                ))
                .totalValue(1_000_000)
                .build();

        XRayDto xray = builder.build(snapshot);

        assertEquals(1_000_000.0, xray.getTotalValue());

        Map<String, XRayDto.WeightSliceDto> sectors = byName(xray.getSectorWeights());
        assertEquals(35.0, sectors.get("Banking").getWeightPct());
        assertEquals(350_000.0, sectors.get("Banking").getValue());
        assertEquals(20.0, sectors.get("IT").getWeightPct());
        assertEquals(200_000.0, sectors.get("IT").getValue());
        assertEquals(25.0, sectors.get("Pharma").getWeightPct());
        assertEquals(250_000.0, sectors.get("Pharma").getValue());

        Map<String, XRayDto.WeightSliceDto> industries = byName(xray.getIndustryWeights());
        assertEquals(35.0, industries.get("Banks").getWeightPct());
        assertEquals(350_000.0, industries.get("Banks").getValue());

        Map<String, XRayDto.WeightSliceDto> caps = byName(xray.getMarketCapWeights());
        assertEquals(75.0, caps.get("LARGE_CAP").getWeightPct());
        assertEquals(750_000.0, caps.get("LARGE_CAP").getValue());
        assertEquals(10.0, caps.get("MID_CAP").getWeightPct());
        assertEquals(100_000.0, caps.get("MID_CAP").getValue());
        assertEquals(15.0, caps.get("SMALL_CAP").getWeightPct());
        assertEquals(150_000.0, caps.get("SMALL_CAP").getValue());

        Map<String, XRayDto.WeightSliceDto> classes = byName(xray.getAssetClassWeights());
        assertEquals(1, classes.size());
        assertEquals(100.0, classes.get(HealthScoreEngine.ASSET_EQUITY).getWeightPct());
        assertEquals(1_000_000.0, classes.get(HealthScoreEngine.ASSET_EQUITY).getValue());

        assertEquals("Banking", xray.getSectorWeights().get(0).getName());
        assertNotNull(xray.getSectorWeights().get(0).getValue());
    }

    @Test
    void sectorWeights_useFullBookPct_notEquityRenorm() {
        PortfolioIntelligenceSnapshot snapshot = PortfolioIntelligenceSnapshot.builder()
                .portfolioId("fixture")
                .holdings(List.of(
                        holding("EQ1", 750_000, 75, "IT", "Soft", "LARGE_CAP", HealthScoreEngine.ASSET_EQUITY),
                        holding("DEBT1", 200_000, 20, "Debt", "Bonds", "NA", HealthScoreEngine.ASSET_FIXED_INCOME),
                        holding("GOLD1", 50_000, 5, "Metal", "Gold", "NA", HealthScoreEngine.ASSET_COMMODITY)
                ))
                .totalValue(1_000_000)
                .build();

        XRayDto xray = builder.build(snapshot);
        Map<String, XRayDto.WeightSliceDto> classes = byName(xray.getAssetClassWeights());
        assertEquals(3, classes.size());
        assertEquals(75.0, classes.get(HealthScoreEngine.ASSET_EQUITY).getWeightPct());
        assertEquals(20.0, classes.get(HealthScoreEngine.ASSET_FIXED_INCOME).getWeightPct());
        assertEquals(5.0, classes.get(HealthScoreEngine.ASSET_COMMODITY).getWeightPct());

        Map<String, XRayDto.WeightSliceDto> sectors = byName(xray.getSectorWeights());
        assertEquals(75.0, sectors.get("IT").getWeightPct());
        assertNotNull(sectors.get(XRaySummaryBuilder.SECTOR_OTHER));
        assertEquals(25.0, sectors.get(XRaySummaryBuilder.SECTOR_OTHER).getWeightPct());
        assertEquals(250_000.0, sectors.get(XRaySummaryBuilder.SECTOR_OTHER).getValue());
    }

    @Test
    void sectorWeights_includeMutualFunds_andExcludeNpsIntoOther() {
        PortfolioIntelligenceSnapshot snapshot = PortfolioIntelligenceSnapshot.builder()
                .portfolioId("fixture")
                .holdings(List.of(
                        holding("EQ1", 500_000, 50, "IT", "Soft", "LARGE_CAP", HealthScoreEngine.ASSET_EQUITY),
                        holding("MF1", 300_000, 30, null, null, null, HealthScoreEngine.ASSET_MUTUAL_FUND),
                        holding("NPS1", 200_000, 20, null, null, null, HealthScoreEngine.ASSET_NPS)
                ))
                .totalValue(1_000_000)
                .build();

        XRayDto xray = builder.build(snapshot);
        Map<String, XRayDto.WeightSliceDto> classes = byName(xray.getAssetClassWeights());
        assertEquals(3, classes.size());
        assertEquals(50.0, classes.get(HealthScoreEngine.ASSET_EQUITY).getWeightPct());
        assertEquals(30.0, classes.get(HealthScoreEngine.ASSET_MUTUAL_FUND).getWeightPct());
        assertEquals(20.0, classes.get(HealthScoreEngine.ASSET_NPS).getWeightPct());

        Map<String, XRayDto.WeightSliceDto> sectors = byName(xray.getSectorWeights());
        assertEquals(50.0, sectors.get("IT").getWeightPct());
        assertEquals(30.0, sectors.get(HoldingInstrumentClassifier.SECTOR_MUTUAL_FUND).getWeightPct());
        assertNull(sectors.get(HealthScoreEngine.ASSET_NPS));
        assertEquals(20.0, sectors.get(XRaySummaryBuilder.SECTOR_OTHER).getWeightPct());
    }

    @Test
    void assetClassWeights_splitEquityEtfAndMutualFund() {
        PortfolioIntelligenceSnapshot snapshot = PortfolioIntelligenceSnapshot.builder()
                .portfolioId("fixture")
                .holdings(List.of(
                        holding("TCS", 500_000, 50, "IT", "Soft", "LARGE_CAP", HealthScoreEngine.ASSET_EQUITY),
                        holding("NIFTYBEES", 300_000, 30, "Exchange Traded Funds (ETFs)", "ETFs", "LARGE_CAP",
                                HealthScoreEngine.ASSET_ETF),
                        holding("GOLDBEES", 50_000, 5, "Exchange Traded Funds (ETFs)", "ETFs", "NA",
                                "GOLD ETF"),
                        holding("MF1", 150_000, 15, null, null, null, HealthScoreEngine.ASSET_MUTUAL_FUND)
                ))
                .totalValue(1_000_000)
                .build();

        XRayDto xray = builder.build(snapshot);
        Map<String, XRayDto.WeightSliceDto> classes = byName(xray.getAssetClassWeights());
        assertEquals(3, classes.size());
        assertEquals(50.0, classes.get(HealthScoreEngine.ASSET_EQUITY).getWeightPct());
        assertEquals(35.0, classes.get(HealthScoreEngine.ASSET_ETF).getWeightPct());
        assertEquals(350_000.0, classes.get(HealthScoreEngine.ASSET_ETF).getValue());
        assertEquals(15.0, classes.get(HealthScoreEngine.ASSET_MUTUAL_FUND).getWeightPct());

        Map<String, XRayDto.WeightSliceDto> sectors = byName(xray.getSectorWeights());
        assertEquals(50.0, sectors.get("IT").getWeightPct());
        assertEquals(35.0, sectors.get(HoldingInstrumentClassifier.SECTOR_ETF).getWeightPct());
        assertEquals(15.0, sectors.get(HoldingInstrumentClassifier.SECTOR_MUTUAL_FUND).getWeightPct());
        double sum = sectors.values().stream().mapToDouble(XRayDto.WeightSliceDto::getWeightPct).sum();
        assertTrue(Math.abs(sum - 100.0) < 0.51);
    }

    @Test
    void portfolioWeightsFromBookValues_splitsByContribution() {
        Map<String, Double> books = Map.of(
                "Zerodha", 600_000.0,
                "Groww", 400_000.0
        );
        List<XRayDto.WeightSliceDto> slices = builder.portfolioWeightsFromBookValues(books);
        assertEquals(2, slices.size());
        Map<String, XRayDto.WeightSliceDto> by = byName(slices);
        assertEquals(60.0, by.get("Zerodha").getWeightPct());
        assertEquals(600_000.0, by.get("Zerodha").getValue());
        assertEquals(40.0, by.get("Groww").getWeightPct());
        assertEquals(400_000.0, by.get("Groww").getValue());
    }

    @Test
    void blankKeysBecomeUnknown() {
        PortfolioIntelligenceSnapshot snapshot = PortfolioIntelligenceSnapshot.builder()
                .portfolioId("fixture")
                .holdings(List.of(
                        holding("A", 60, 60, null, "  ", null),
                        holding("B", 40, 40, "", null, "")
                ))
                .totalValue(100)
                .build();

        XRayDto xray = builder.build(snapshot);
        assertEquals(100.0, xray.getTotalValue());
        assertEquals(1, xray.getSectorWeights().size());
        assertEquals("Unknown", xray.getSectorWeights().get(0).getName());
        assertEquals(100.0, xray.getSectorWeights().get(0).getWeightPct());
        assertEquals(100.0, xray.getSectorWeights().get(0).getValue());
    }

    @Test
    void mutualFundDematSectorAlias_mapsToMutualFunds() {
        PortfolioIntelligenceSnapshot snapshot = PortfolioIntelligenceSnapshot.builder()
                .portfolioId("fixture")
                .holdings(List.of(
                        holding("EQ1", 700_000, 70, "IT", "Soft", "LARGE_CAP", HealthScoreEngine.ASSET_EQUITY),
                        holding("MFDEM", 300_000, 30, "Mutual_fund_demat", null, null, HealthScoreEngine.ASSET_MUTUAL_FUND)
                ))
                .totalValue(1_000_000)
                .build();

        Map<String, XRayDto.WeightSliceDto> sectors = byName(builder.build(snapshot).getSectorWeights());
        assertEquals(30.0, sectors.get(HoldingInstrumentClassifier.SECTOR_MUTUAL_FUND).getWeightPct());
        assertNull(sectors.get("Mutual_fund_demat"));
    }

    @Test
    void etfAssetClass_forcesEtfSectorEvenWhenMdSaysFinancialServices() {
        PortfolioIntelligenceSnapshot snapshot = PortfolioIntelligenceSnapshot.builder()
                .portfolioId("fixture")
                .holdings(List.of(
                        holding("NIFTYBEES", 400_000, 40, "Financial Services", "Banks", "LARGE_CAP",
                                HealthScoreEngine.ASSET_ETF),
                        holding("TCS", 600_000, 60, "Information Technology", "IT", "LARGE_CAP",
                                HealthScoreEngine.ASSET_EQUITY)
                ))
                .totalValue(1_000_000)
                .build();

        Map<String, XRayDto.WeightSliceDto> sectors = byName(builder.build(snapshot).getSectorWeights());
        assertEquals(40.0, sectors.get(HoldingInstrumentClassifier.SECTOR_ETF).getWeightPct());
        assertEquals(60.0, sectors.get("Information Technology").getWeightPct());
        assertNull(sectors.get("Financial Services"));
    }

    private static Map<String, XRayDto.WeightSliceDto> byName(List<XRayDto.WeightSliceDto> slices) {
        return slices.stream().collect(Collectors.toMap(XRayDto.WeightSliceDto::getName, s -> s, (a, b) -> a));
    }

    private static PortfolioIntelligenceSnapshot.Holding holding(
            String symbol,
            double value,
            double weightPct,
            String sector,
            String industry,
            String cap) {
        return holding(symbol, value, weightPct, sector, industry, cap, null);
    }

    private static PortfolioIntelligenceSnapshot.Holding holding(
            String symbol,
            double value,
            double weightPct,
            String sector,
            String industry,
            String cap,
            String assetClass) {
        return PortfolioIntelligenceSnapshot.Holding.builder()
                .symbol(symbol)
                .value(value)
                .weightPct(weightPct)
                .sector(sector)
                .industry(industry)
                .marketCap(cap)
                .assetClass(assetClass)
                .build();
    }
}
