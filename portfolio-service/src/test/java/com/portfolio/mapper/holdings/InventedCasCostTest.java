package com.portfolio.mapper.holdings;

import com.am.common.amcommondata.model.asset.equity.EquityModel;
import com.am.common.amcommondata.model.enums.BrokerType;
import com.portfolio.model.portfolio.EquityHoldings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InventedCasCostTest {

    private final EquityHoldingsMapper mapper = new EquityHoldingsMapper();

    @Test
    void zerodhaAvgEqualsLtp_isNotInvented_keepsCost() {
        EquityModel equity = EquityModel.builder()
                .symbol("RELIANCE")
                .quantity(10.0)
                .avgBuyingPrice(1400.0)
                .currentPrice(1400.0)
                .build();

        assertFalse(PortfolioHoldingsMapper.looksLikeInventedCasCost(equity, BrokerType.ZERODHA));

        EquityHoldings holding = mapper.toEquityHoldings(equity, BrokerType.ZERODHA);
        assertEquals(1400.0, holding.getAverageBuyingPrice());
        assertEquals(14000.0, holding.getInvestmentCost());
    }

    @Test
    void cdslAvgEqualsLtp_withoutInvestment_isInvented() {
        EquityModel equity = EquityModel.builder()
                .symbol("RELIANCE")
                .quantity(10.0)
                .avgBuyingPrice(1400.0)
                .currentPrice(1400.0)
                .build();

        assertTrue(PortfolioHoldingsMapper.looksLikeInventedCasCost(equity, BrokerType.CDSL));
        assertTrue(PortfolioHoldingsMapper.looksLikeInventedCasCost(equity, BrokerType.CAS_DEMAT));

        EquityHoldings holding = mapper.toEquityHoldings(equity, BrokerType.CDSL);
        assertNull(holding.getAverageBuyingPrice());
        assertNull(holding.getInvestmentCost());
        assertNotNull(holding.getImportMarkPrice());
    }

    @Test
    void cdslWithRealInvestmentValue_keepsCost() {
        EquityModel equity = EquityModel.builder()
                .symbol("INFY")
                .quantity(5.0)
                .avgBuyingPrice(1500.0)
                .currentPrice(1500.0)
                .investmentValue(7500.0)
                .build();

        assertFalse(PortfolioHoldingsMapper.looksLikeInventedCasCost(equity, BrokerType.CDSL));
        EquityHoldings holding = mapper.toEquityHoldings(equity, BrokerType.CDSL);
        assertEquals(1500.0, holding.getAverageBuyingPrice());
        assertEquals(7500.0, holding.getInvestmentCost());
    }
}
