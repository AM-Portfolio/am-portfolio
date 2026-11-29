package com.am.common.amcommondata.service.price;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StockPriceMongoServicePreviousCloseGateTest {

    @Test
    void keepsStoredPrevWhenKafkaDriftsMoreThan15Bps() {
        Double kept = StockPriceMongoService.resolvePreviousCloseForWrite(2640.3, 2517.3, 2572.5);
        assertEquals(2640.3, kept);
    }

    @Test
    void acceptsIncomingWhenNoStoredPrev() {
        Double written = StockPriceMongoService.resolvePreviousCloseForWrite(null, 2640.3, 2572.5);
        assertEquals(2640.3, written);
    }

    @Test
    void acceptsIncomingWhenWithin15Bps() {
        Double written = StockPriceMongoService.resolvePreviousCloseForWrite(2640.3, 2640.5, 2572.5);
        assertEquals(2640.5, written);
    }

    @Test
    void replacesCollapsedStoredPrev() {
        Double written = StockPriceMongoService.resolvePreviousCloseForWrite(2572.5, 2640.3, 2572.5);
        assertEquals(2640.3, written);
    }
}
