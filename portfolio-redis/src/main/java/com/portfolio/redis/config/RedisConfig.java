package com.portfolio.redis.config;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import io.lettuce.core.resource.DefaultClientResources;
import io.lettuce.core.tracing.MicrometerTracing;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.annotation.Autowired;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.portfolio.model.market.IndexIndices;
import com.portfolio.model.cache.StockIndicesEventDataCache;
import com.portfolio.model.cache.StockPriceCache;
import com.portfolio.model.analytics.Heatmap;
import com.portfolio.model.analytics.intelligence.PortfolioIntelligenceResponse;
import com.portfolio.model.basket.cache.CachedEtfData;
import com.portfolio.model.basket.cache.CachedSecurityMatch;
import com.portfolio.model.portfolio.PortfolioAnalysis;
import com.portfolio.model.portfolio.PortfolioHoldings;
import com.portfolio.model.portfolio.v1.PortfolioSummaryV1;

@Configuration
@EnableCaching
public class RedisConfig {

    private static final Logger log = LoggerFactory.getLogger(RedisConfig.class);

    @Value("${spring.data.redis.host}")
    private String redisHost;

    @Value("${spring.data.redis.port:6379}")
    private int redisPort;

    @Value("${spring.data.redis.password:}")
    private String redisPassword;

    @Value("${spring.data.redis.username:}")
    private String redisUsername;

    @Value("${market.data.cache.ttl.seconds:300}")
    private long cacheTimeToLiveSeconds;

    @Value("${spring.data.redis.timeout-ms:350}")
    private long redisCommandTimeoutMs = 350L;

    @Autowired
    private ObservationRegistry observationRegistry;

    @Autowired(required = false)
    private com.am.libraries.featureflag.service.GrowthBookService growthBookService;

    @Bean
    public RedisConnectionFactory redisConnectionFactory() {
        RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration();

        log.info("Redis connection details - Host: {}, Port: {}, Username: {}",
                redisHost, redisPort,
                redisUsername != null && !redisUsername.isBlank() ? redisUsername : "(default)");
        log.info("Redis password is {}",
                redisPassword != null && !redisPassword.isEmpty() ? "provided" : "not provided");

        redisConfig.setHostName(redisHost);
        redisConfig.setPort(redisPort);

        // Kind in-cluster Redis uses requirepass only. Vault still injects Contabo ACL
        // user
        // dig_vault_seed, which gets NOPERM on portfolio:* — skip username on
        // *.svc.cluster.local.
        boolean inClusterRedis = redisHost != null && redisHost.contains(".svc.cluster.local");
        if (!inClusterRedis && redisUsername != null && !redisUsername.isBlank()) {
            redisConfig.setUsername(redisUsername);
        } else if (inClusterRedis && redisUsername != null && !redisUsername.isBlank()) {
            log.info("Skipping Redis ACL username on in-cluster host {}", redisHost);
        }

        if (redisPassword != null && !redisPassword.isEmpty()) {
            redisConfig.setPassword(redisPassword);
        } else {
            log.warn("No Redis password provided, connecting without authentication");
        }

        // 1s command timeout + Micrometer tracing for Redis spans (fail-open fast).
        // Safe only if no Redis I/O runs during bean @PostConstruct: tracing finish()
        // on the
        // epoll thread can resolve Spring beans (Prometheus exemplars); that deadlocks
        // if the
        // factory lock is still held. ETF warm moved to ApplicationReadyEvent for that
        // reason.
        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(Math.max(150L, redisCommandTimeoutMs)))
                .clientResources(DefaultClientResources.builder()
                        .tracing(new MicrometerTracing(observationRegistry, "redis"))
                        .build())
                .build();

        return new LettuceConnectionFactory(redisConfig, clientConfig);
    }

    @Bean
    @Primary
    @Qualifier("redisObjectMapper")
    public ObjectMapper redisObjectMapper() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        // Never crash on unknown fields from Redis — schema may evolve between
        // deployments
        objectMapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        return objectMapper;
    }

    /**
     * Creates a RedisTemplate for the given connection factory and target class.
     *
     * @param <T>               the type parameter
     * @param connectionFactory the Redis connection factory
     * @param targetClass       the target class for serialization
     * @return a configured RedisTemplate instance
     */
    private <T> RedisTemplate<String, T> createRedisTemplate(RedisConnectionFactory connectionFactory,
            Class<T> targetClass) {
        RedisTemplate<String, T> template = growthBookService != null
                ? new FeatureFlaggedRedisTemplate<>(growthBookService)
                : new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        template.setKeySerializer(new StringRedisSerializer());

        // Create Jackson serializer with JSR310 support using the non-deprecated
        // approach
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        // Production safety: don't crash if cached JSON has fields not in the current
        // model
        objectMapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

        // Use the newer constructor that takes the ObjectMapper directly
        Jackson2JsonRedisSerializer<T> serializer = new Jackson2JsonRedisSerializer<>(objectMapper, targetClass);

        template.setValueSerializer(serializer);
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(serializer);
        template.afterPropertiesSet();
        return template;
    }

    @Bean
    public RedisTemplate<String, StockPriceCache> stockPriceRedisTemplate(RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, StockPriceCache.class);
    }

    @Bean
    public RedisTemplate<String, PortfolioAnalysis> portfolioAnalysisRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, PortfolioAnalysis.class);
    }

    @Bean
    public RedisTemplate<String, PortfolioHoldings> portfolioHoldingsRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, PortfolioHoldings.class);
    }

    @Bean
    public RedisTemplate<String, PortfolioSummaryV1> portfolioSummaryRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, PortfolioSummaryV1.class);
    }

    @Bean
    public RedisTemplate<String, Heatmap> portfolioHeatmapRedisTemplate(RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, Heatmap.class);
    }

    @Bean
    public RedisTemplate<String, StockIndicesEventDataCache> stockIndicesRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, StockIndicesEventDataCache.class);
    }

    @Bean
    public RedisTemplate<String, com.portfolio.model.portfolio.IntradayDataPoint[]> portfolioIntradayRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, com.portfolio.model.portfolio.IntradayDataPoint[].class);
    }

    @Bean
    public RedisTemplate<String, IndexIndices> marketIndexIndicesRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, IndexIndices.class);
    }

    /**
     * Creates a generic RedisTemplate bean that can be used for general Redis
     * operations.
     * This bean is marked as @Primary so it will be the default when autowiring
     * RedisTemplate.
     *
     * @param connectionFactory the Redis connection factory
     * @return a configured RedisTemplate instance for generic Object values
     */
    @Bean
    public org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        if (growthBookService != null) {
            FeatureFlaggedStringRedisTemplate template = new FeatureFlaggedStringRedisTemplate(growthBookService);
            template.setConnectionFactory(connectionFactory);
            template.afterPropertiesSet();
            return template;
        }
        return new org.springframework.data.redis.core.StringRedisTemplate(connectionFactory);
    }

    @Bean
    @Primary
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String, Object> template = growthBookService != null
                ? new FeatureFlaggedRedisTemplate<>(growthBookService)
                : new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();

        // Use the newer constructor that takes the ObjectMapper directly
        Jackson2JsonRedisSerializer<Object> serializer = new Jackson2JsonRedisSerializer<>(mapper, Object.class);

        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(serializer);
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(serializer);

        return template;
    }

    @Bean
    public RedisTemplate<String, com.portfolio.model.market.MarketData> portfolioMarketDataRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, com.portfolio.model.market.MarketData.class);
    }

    @Bean
    public RedisTemplate<String, CachedEtfData> basketEtfRedisTemplate(RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, CachedEtfData.class);
    }

    @Bean
    public RedisTemplate<String, CachedSecurityMatch> basketSecurityMatchRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, CachedSecurityMatch.class);
    }

    @Bean
    public RedisTemplate<String, com.portfolio.model.basket.cache.CachedBasketCatalog> basketCatalogRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, com.portfolio.model.basket.cache.CachedBasketCatalog.class);
    }

    @Bean
    public RedisTemplate<String, PortfolioIntelligenceResponse> portfolioIntelligenceRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory, PortfolioIntelligenceResponse.class);
    }

    @Bean
    public RedisTemplate<String, com.portfolio.model.analytics.response.AdvancedAnalyticsResponse> portfolioAdvancedRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(connectionFactory,
                com.portfolio.model.analytics.response.AdvancedAnalyticsResponse.class);
    }

    @Bean
    public RedisTemplate<String, com.portfolio.model.analytics.intelligence.CachedIntelligenceHistory> portfolioIntelligenceHistoryRedisTemplate(
            RedisConnectionFactory connectionFactory) {
        return createRedisTemplate(
                connectionFactory, com.portfolio.model.analytics.intelligence.CachedIntelligenceHistory.class);
    }
}
