package am.trade.services.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.ObservationRegistry;
import am.trade.common.models.market.MarketDataResponse;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CacheConfigTests {

    @Test
    void normalizeKeyPrefixAndConfigurePrefixedCacheManager() {
        assertEquals("", CacheConfig.normalizeKeyPrefix(null));
        assertEquals("", CacheConfig.normalizeKeyPrefix("  "));
        assertEquals("am-trade-dev:", CacheConfig.normalizeKeyPrefix("am-trade-dev"));
        assertEquals("am-trade-dev:", CacheConfig.normalizeKeyPrefix("am-trade-dev:"));

        CacheConfig config = new CacheConfig();
        ReflectionTestUtils.setField(config, "redisHost", "redis.asrax.in");
        ReflectionTestUtils.setField(config, "redisPort", 6379);
        ReflectionTestUtils.setField(config, "redisUsername", "dig_vault_seed");
        ReflectionTestUtils.setField(config, "redisPassword", "secret");
        ReflectionTestUtils.setField(config, "redisKeyPrefix", "am-trade-dev:");
        ReflectionTestUtils.setField(config, "tradeDetailsExpiryMinutes", 10L);
        ReflectionTestUtils.setField(config, "portfolioSummaryExpiryMinutes", 5L);
        ReflectionTestUtils.setField(config, "tradeReadSnapshotExpirySeconds", 20L);
        ReflectionTestUtils.setField(config, "tradeReadStaleSnapshotExpiryMinutes", 15L);
        ReflectionTestUtils.setField(config, "tradeReadSnapshotVersionExpiryMinutes", 60L);
        ReflectionTestUtils.setField(config, "marketDataLastKnownExpiryHours", 72L);

        RedisConnectionFactory factory = config.redisConnectionFactory(ObservationRegistry.NOOP);
        assertTrue(factory != null);

        RedisCacheManager manager = (RedisCacheManager) config.cacheManager(
                mock(RedisConnectionFactory.class), new com.fasterxml.jackson.databind.ObjectMapper());
        manager.initializeCaches();
        var cacheConfig = manager.getCacheConfigurations().get("tradeReadSnapshot");
        assertTrue(cacheConfig.usePrefix());
        assertEquals("am-trade-dev:tradeReadSnapshot::", cacheConfig.getKeyPrefixFor("tradeReadSnapshot"));

        var lastKnownConfig = manager.getCacheConfigurations().get("marketDataLastKnownQuotes");
        assertNotNull(lastKnownConfig);
        assertEquals("am-trade-dev:marketDataLastKnownQuotes::",
                lastKnownConfig.getKeyPrefixFor("marketDataLastKnownQuotes"));
        assertEquals(Duration.ofHours(72), lastKnownConfig.getTtlFunction().getTimeToLive("INFY", null));

        var sample = MarketDataResponse.builder()
                .lastPrice(1520.5)
                .previousClose(1500.0)
                .timestamp(Instant.parse("2026-12-07T10:00:00Z"))
                .build();
        var serializer = lastKnownConfig.getValueSerializationPair();
        Object decoded = serializer.read(serializer.write(sample));
        assertTrue(decoded instanceof MarketDataResponse);
        assertEquals(1520.5, ((MarketDataResponse) decoded).getLastPrice());
        assertEquals(Instant.parse("2026-12-07T10:00:00Z"), ((MarketDataResponse) decoded).getTimestamp());
    }

    @Test
    void errorHandlerSwallowsCacheErrorsGracefully() {
        CacheConfig config = new CacheConfig();
        CacheErrorHandler handler = config.errorHandler();
        assertNotNull(handler);

        Cache cache = mock(Cache.class);
        when(cache.getName()).thenReturn("portfolioSummary");
        RuntimeException failure = new RuntimeException("Unable to connect to Redis");

        assertDoesNotThrow(() -> handler.handleCacheGetError(failure, cache, "k1"));
        assertDoesNotThrow(() -> handler.handleCachePutError(failure, cache, "k1", "v1"));
        assertDoesNotThrow(() -> handler.handleCacheEvictError(failure, cache, "k1"));
        assertDoesNotThrow(() -> handler.handleCacheClearError(failure, cache));
        assertDoesNotThrow(() -> handler.handleCacheClearError(failure, null));
    }

    @Test
    void declarativeCacheAnnotationsDoNotFailWhenRedisThrows() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(FailingCacheTestConfig.class)) {
            DummyCachedService service = ctx.getBean(DummyCachedService.class);
            CacheManager manager = ctx.getBean(CacheManager.class);
            Cache cache = manager.getCache("portfolioSummary");

            assertEquals("loaded:abc", service.read("abc"));
            assertEquals("saved:abc", service.write("abc"));

            verify(cache).get("abc");
            verify(cache).put("abc", "loaded:abc");
            verify(cache, times(3)).clear();
        }
    }

    @Configuration
    @EnableCaching
    static class FailingCacheTestConfig extends CacheConfig {
        @Bean
        public ObservationRegistry observationRegistry() {
            return ObservationRegistry.NOOP;
        }

        @Bean
        public ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        @Primary
        public CacheManager failingCacheManager() {
            Cache failingCache = mock(Cache.class);
            when(failingCache.getName()).thenReturn("portfolioSummary");
            when(failingCache.get(any())).thenThrow(new RuntimeException("Unable to connect to Redis"));
            doThrow(new RuntimeException("Unable to connect to Redis")).when(failingCache).put(any(), any());
            doThrow(new RuntimeException("Unable to connect to Redis")).when(failingCache).evict(any());
            doThrow(new RuntimeException("Unable to connect to Redis")).when(failingCache).clear();

            CacheManager manager = mock(CacheManager.class);
            when(manager.getCache(any())).thenReturn(failingCache);
            return manager;
        }

        @Bean
        public DummyCachedService dummyCachedService() {
            return new DummyCachedService();
        }
    }

    static class DummyCachedService {
        @Cacheable(cacheNames = "portfolioSummary", key = "#id")
        public String read(String id) {
            return "loaded:" + id;
        }

        @CacheEvict(cacheNames = {"analyticsCache", "portfolioSummary", "tradeSummaryCache"}, allEntries = true)
        public String write(String id) {
            return "saved:" + id;
        }
    }
}
