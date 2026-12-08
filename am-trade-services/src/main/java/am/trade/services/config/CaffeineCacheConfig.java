package am.trade.services.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;

import java.util.concurrent.TimeUnit;

@Configuration
@EnableCaching
@ConditionalOnProperty(name = "am.trade.cache.enabled", havingValue = "false")
public class CaffeineCacheConfig {

    @Bean
    @Primary
    public CacheManager caffeineCacheManager(
            @Value("${cache.trade-read-snapshot.expiry-seconds:20}") long readSnapshotExpirySeconds,
            @Value("${cache.trade-read-stale-snapshot.expiry-minutes:15}") long readStaleSnapshotExpiryMinutes,
            @Value("${cache.trade-read-snapshot-version.expiry-minutes:60}") long readSnapshotVersionExpiryMinutes) {
        CaffeineCacheManager cacheManager = new CaffeineCacheManager();
        cacheManager.setCaffeine(Caffeine.newBuilder()
                .expireAfterWrite(5, TimeUnit.MINUTES)
                .maximumSize(5000));
        cacheManager.registerCustomCache("tradeReadSnapshot", Caffeine.newBuilder()
                .expireAfterWrite(Math.max(1, readSnapshotExpirySeconds), TimeUnit.SECONDS)
                .maximumSize(1000)
                .build());
        cacheManager.registerCustomCache("tradeReadStaleSnapshot", Caffeine.newBuilder()
                .expireAfterWrite(Math.max(1, readStaleSnapshotExpiryMinutes), TimeUnit.MINUTES)
                .maximumSize(1000)
                .build());
        cacheManager.registerCustomCache("tradeReadSnapshotVersion", Caffeine.newBuilder()
                .expireAfterWrite(Math.max(1, readSnapshotVersionExpiryMinutes), TimeUnit.MINUTES)
                .maximumSize(10_000)
                .build());
        return cacheManager;
    }
}
