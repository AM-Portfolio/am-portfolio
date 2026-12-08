package com.portfolio.analytics.service.providers.portfolio;

import com.am.common.amcommondata.model.asset.equity.EquityModel;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PortfolioAnalyticsFacadePrefetchFilterTest {

    @Test
    void quoteableSymbols_excludesSchemeMutualFundIsinsAndDeduplicates() {
        List<EquityModel> equities = List.of(
                EquityModel.builder().symbol("RELIANCE").isin("INE002A01018").assetClass("EQUITY").build(),
                EquityModel.builder().symbol("RELIANCE").isin("INE002A01018").assetClass("EQUITY").build(),
                EquityModel.builder().symbol("INF194KB1AL4").isin("INF194KB1AL4").assetClass("MUTUAL_FUND_DEMAT")
                        .name("Quant Small Cap Fund").build(),
                EquityModel.builder().symbol("GOLDBEES").isin("INF204KB17I5").assetClass("MUTUAL_FUND_DEMAT")
                        .name("Nippon India ETF Gold BeES").build());

        assertEquals(List.of("RELIANCE", "GOLDBEES"), PortfolioAnalyticsFacade.quoteableSymbols(equities));
    }
}
