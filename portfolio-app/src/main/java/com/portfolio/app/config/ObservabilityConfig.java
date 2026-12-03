package com.portfolio.app.config;

import java.util.concurrent.TimeUnit;

import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.aop.ObservedAspect;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.observability.MongoObservationCommandListener;
import org.springframework.boot.autoconfigure.mongo.MongoClientSettingsBuilderCustomizer;

/**
 * Central observability wiring:
 * 1. Enables @Observed annotation support via AOP
 * 2. Wires MongoDB command-level tracing for Spring Boot 3.2.x
 * 3. Bounds Mongo connect/socket so health and request threads fail-open fast
 */
@Configuration
public class ObservabilityConfig {

    @Bean
    public ObservedAspect observedAspect(ObservationRegistry observationRegistry) {
        return new ObservedAspect(observationRegistry);
    }

    @Bean
    public MongoClientSettingsBuilderCustomizer mongoObservabilityCustomizer(
            ObservationRegistry observationRegistry) {
        return builder -> {
            builder.applyToSocketSettings(socket -> socket
                    .connectTimeout(3, TimeUnit.SECONDS)
                    .readTimeout(3, TimeUnit.SECONDS));
            builder.applyToClusterSettings(cluster -> cluster
                    .serverSelectionTimeout(3, TimeUnit.SECONDS));
            builder.addCommandListener(
                    new MongoObservationCommandListener(observationRegistry));
        };
    }
}
