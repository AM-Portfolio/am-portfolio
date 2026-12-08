package com.portfolio.app.config;

import java.util.concurrent.TimeUnit;

import org.springframework.boot.autoconfigure.mongo.MongoClientSettingsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration
@Profile("!web-test")
public class MongoClientTimeoutConfig {

    @Bean
    public MongoClientSettingsBuilderCustomizer mongoClientTimeoutCustomizer() {
        return builder -> builder.applyToSocketSettings(socket -> socket
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS));
    }
}
