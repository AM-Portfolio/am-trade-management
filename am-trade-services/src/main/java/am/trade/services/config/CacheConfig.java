package am.trade.services.config;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.databind.jsontype.PolymorphicTypeValidator;
import io.lettuce.core.resource.DefaultClientResources;
import io.lettuce.core.tracing.MicrometerTracing;
import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.cache.BatchStrategies;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Configuration for caching using Redis.
 * This can be toggled on or off via am.trade.cache.enabled
 *
 * Redis tracing is enabled by injecting MicrometerTracing into the Lettuce
 * client resources, exactly mirroring am-portfolio's approach. This is
 * required because the Spring Boot YAML property
 * spring.data.redis.client.observation.enabled only works for the
 * auto-configured connection factory. Since we declare a custom bean here,
 * we must wire tracing manually.
 */
@Slf4j
@Configuration
@EnableCaching
@ConditionalOnProperty(name = "am.trade.cache.enabled", havingValue = "true", matchIfMissing = true)
public class CacheConfig implements CachingConfigurer {

        @Value("${cache.trade-details.expiry-minutes:10}")
        private long tradeDetailsExpiryMinutes;

        @Value("${cache.portfolio-summary.expiry-minutes:5}")
        private long portfolioSummaryExpiryMinutes;

        @Value("${cache.trade-read-snapshot.expiry-seconds:20}")
        private long tradeReadSnapshotExpirySeconds;

        @Value("${cache.trade-read-stale-snapshot.expiry-minutes:15}")
        private long tradeReadStaleSnapshotExpiryMinutes;

        @Value("${cache.trade-read-snapshot-version.expiry-minutes:60}")
        private long tradeReadSnapshotVersionExpiryMinutes;

        @Value("${cache.market-data-last-known.expiry-hours:72}")
        private long marketDataLastKnownExpiryHours = 72L;

        @Value("${spring.data.redis.host:localhost}")
        private String redisHost;

        @Value("${spring.data.redis.port:6379}")
        private int redisPort;

        @Value("${spring.data.redis.username:}")
        private String redisUsername;

        @Value("${spring.data.redis.password:}")
        private String redisPassword;

        @Value("${spring.data.redis.key-prefix:${REDIS_KEY_PREFIX:}}")
        private String redisKeyPrefix;

        /**
         * Custom Lettuce connection factory with MicrometerTracing injected.
         * This is what makes "redis.get", "redis.set" spans appear in Grafana Tempo.
         * Mirrors portfolio-redis RedisConfig exactly.
         */
        @Bean
        @Primary
        public RedisConnectionFactory redisConnectionFactory(ObservationRegistry observationRegistry) {
                RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration();
                redisConfig.setHostName(redisHost);
                redisConfig.setPort(redisPort);

                if (redisUsername != null && !redisUsername.isBlank()) {
                        redisConfig.setUsername(redisUsername);
                }

                if (redisPassword != null && !redisPassword.isBlank()) {
                        redisConfig.setPassword(redisPassword);
                }

                LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                                .commandTimeout(Duration.ofSeconds(5))
                                .clientResources(DefaultClientResources.builder()
                                                .tracing(new MicrometerTracing(observationRegistry, "redis"))
                                                .build())
                                .build();

                return new LettuceConnectionFactory(redisConfig, clientConfig);
        }

        @Bean
        public CacheManager cacheManager(RedisConnectionFactory redisConnectionFactory, ObjectMapper objectMapper) {
                ObjectMapper cacheObjectMapper = objectMapper.copy();
                cacheObjectMapper.findAndRegisterModules();

                PolymorphicTypeValidator ptv = BasicPolymorphicTypeValidator.builder()
                                .allowIfSubType(Object.class)
                                .build();

                cacheObjectMapper.activateDefaultTyping(ptv, ObjectMapper.DefaultTyping.NON_FINAL,
                                JsonTypeInfo.As.PROPERTY);

                GenericJackson2JsonRedisSerializer serializer = new GenericJackson2JsonRedisSerializer(
                                cacheObjectMapper);

                RedisCacheConfiguration defaultConfig = RedisCacheConfiguration.defaultCacheConfig()
                                .serializeValuesWith(
                                                RedisSerializationContext.SerializationPair.fromSerializer(serializer))
                                .entryTtl(Duration.ofMinutes(10));
                String normalizedPrefix = normalizeKeyPrefix(redisKeyPrefix);
                if (!normalizedPrefix.isEmpty()) {
                        defaultConfig = defaultConfig.prefixCacheNameWith(normalizedPrefix);
                }

                Map<String, RedisCacheConfiguration> cacheConfigurations = new HashMap<>();

                cacheConfigurations.put("tradeDetails",
                                defaultConfig.entryTtl(Duration.ofMinutes(tradeDetailsExpiryMinutes)));
                cacheConfigurations.put("portfolioSummary",
                                defaultConfig.entryTtl(Duration.ofMinutes(portfolioSummaryExpiryMinutes)));
                cacheConfigurations.put("tradeDomainCache", defaultConfig.entryTtl(Duration.ofMinutes(10)));
                cacheConfigurations.put("tradeReadSnapshot", defaultConfig.entryTtl(
                                Duration.ofSeconds(Math.max(1, tradeReadSnapshotExpirySeconds))));
                cacheConfigurations.put("tradeReadStaleSnapshot", defaultConfig.entryTtl(
                                Duration.ofMinutes(Math.max(1, tradeReadStaleSnapshotExpiryMinutes))));
                cacheConfigurations.put("tradeReadSnapshotVersion", defaultConfig.entryTtl(
                                Duration.ofMinutes(Math.max(1, tradeReadSnapshotVersionExpiryMinutes))));
                cacheConfigurations.put("marketDataLastKnownQuotes", defaultConfig.entryTtl(
                                Duration.ofHours(Math.max(1, marketDataLastKnownExpiryHours))));

                // allEntries cache eviction must not use Redis KEYS: the runtime Redis ACL
                // intentionally blocks KEYS because it can scan the entire production DB.
                // SCAN keeps eviction compatible with that least-privilege account.
                RedisCacheWriter cacheWriter = RedisCacheWriter.nonLockingRedisCacheWriter(
                                redisConnectionFactory, BatchStrategies.scan(1_000));

                return RedisCacheManager.builder(cacheWriter)
                                .cacheDefaults(defaultConfig)
                                .withInitialCacheConfigurations(cacheConfigurations)
                                .build();
        }

        /**
         * Degrade gracefully when Redis is unavailable so declarative {@code @Cacheable},
         * {@code @CachePut}, and {@code @CacheEvict} operations fall back to the primary
         * data store instead of failing requests with HTTP 500.
         */
        @Override
        public CacheErrorHandler errorHandler() {
                return new CacheErrorHandler() {
                        @Override
                        public void handleCacheGetError(RuntimeException exception, Cache cache, Object key) {
                                log.warn("Cache GET failed (cache={}, key={}, type={}): {}",
                                                cacheName(cache), key, exception.getClass().getSimpleName(),
                                                exception.getMessage());
                        }

                        @Override
                        public void handleCachePutError(RuntimeException exception, Cache cache, Object key,
                                        Object value) {
                                log.warn("Cache PUT failed (cache={}, key={}, type={}): {}",
                                                cacheName(cache), key, exception.getClass().getSimpleName(),
                                                exception.getMessage());
                        }

                        @Override
                        public void handleCacheEvictError(RuntimeException exception, Cache cache, Object key) {
                                log.warn("Cache EVICT failed (cache={}, key={}, type={}): {}",
                                                cacheName(cache), key, exception.getClass().getSimpleName(),
                                                exception.getMessage());
                        }

                        @Override
                        public void handleCacheClearError(RuntimeException exception, Cache cache) {
                                log.warn("Cache CLEAR failed (cache={}, type={}): {}",
                                                cacheName(cache), exception.getClass().getSimpleName(),
                                                exception.getMessage());
                        }

                        private String cacheName(Cache cache) {
                                return cache != null ? cache.getName() : "<unknown>";
                        }
                };
        }

        static String normalizeKeyPrefix(String rawPrefix) {
                if (rawPrefix == null) {
                        return "";
                }
                String trimmed = rawPrefix.trim();
                if (trimmed.isEmpty()) {
                        return "";
                }
                return trimmed.endsWith(":") ? trimmed : trimmed + ":";
        }
}
