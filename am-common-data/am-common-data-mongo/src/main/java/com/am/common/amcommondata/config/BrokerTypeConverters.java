package com.am.common.amcommondata.config;

import org.springframework.core.convert.converter.Converter;
import org.springframework.data.convert.ReadingConverter;
import org.springframework.data.convert.WritingConverter;

import com.am.common.amcommondata.model.enums.BrokerType;

/**
 * Fail-open BrokerType mapping: unknown Mongo strings become null instead of
 * failing the whole portfolio read (EMAIL-style enum storms).
 */
public final class BrokerTypeConverters {

    private BrokerTypeConverters() {}

    @ReadingConverter
    public static class StringToBrokerTypeConverter implements Converter<String, BrokerType> {
        @Override
        public BrokerType convert(String source) {
            if (source == null || source.isBlank()) {
                return null;
            }
            return BrokerType.fromCode(source);
        }
    }

    @WritingConverter
    public static class BrokerTypeToStringConverter implements Converter<BrokerType, String> {
        @Override
        public String convert(BrokerType source) {
            return source == null ? null : source.name();
        }
    }
}
