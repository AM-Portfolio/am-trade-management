package am.trade.services.config;

import io.micrometer.observation.ObservationRegistry;
import am.trade.common.models.market.MarketDataResponse;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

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
}
