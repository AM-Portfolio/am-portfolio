package com.portfolio.app.config;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.mongodb.core.convert.MongoCustomConversions;

import com.am.common.amcommondata.config.BrokerTypeConverters;

@Configuration
@Profile("!web-test")
public class MongoEnumConvertersConfig {

    @Bean
    public MongoCustomConversions mongoCustomConversions() {
        return new MongoCustomConversions(List.of(
                new BrokerTypeConverters.StringToBrokerTypeConverter(),
                new BrokerTypeConverters.BrokerTypeToStringConverter()));
    }
}
