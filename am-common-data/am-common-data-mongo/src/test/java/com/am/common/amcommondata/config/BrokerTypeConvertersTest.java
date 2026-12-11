package com.am.common.amcommondata.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import com.am.common.amcommondata.model.enums.BrokerType;

class BrokerTypeConvertersTest {

    private final BrokerTypeConverters.StringToBrokerTypeConverter reader =
            new BrokerTypeConverters.StringToBrokerTypeConverter();
    private final BrokerTypeConverters.BrokerTypeToStringConverter writer =
            new BrokerTypeConverters.BrokerTypeToStringConverter();

    @Test
    void unknownBrokerFailsOpenToNull() {
        assertNull(reader.convert("TOTALLY_UNKNOWN_BROKER"));
        assertNull(reader.convert(""));
        assertNull(reader.convert(null));
    }

    @Test
    void knownBrokersRoundTrip() {
        assertEquals(BrokerType.EMAIL, reader.convert("EMAIL"));
        assertEquals(BrokerType.ZERODHA, reader.convert("zerodha"));
        assertEquals("KOTAK", writer.convert(BrokerType.KOTAK));
    }
}
