package am.trade.services.cache;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

import java.util.UUID;

/**
 * Shared cache-key versioning and targeted per-user invalidation helpers for
 * Trade read snapshots ({@code tradeReadSnapshot} and {@code tradeReadStaleSnapshot}).
 */
@Slf4j
public final class TradeReadSnapshotCache {

    public static final String SNAPSHOT_CACHE = "tradeReadSnapshot";
    public static final String STALE_SNAPSHOT_CACHE = "tradeReadStaleSnapshot";
    public static final String VERSION_CACHE = "tradeReadSnapshotVersion";
    private static final String DEFAULT_VERSION = "0";

    private TradeReadSnapshotCache() {}

    /**
     * Returns the current per-user snapshot version token, failing open to {@code "0"}.
     */
    public static String versionForUser(CacheManager cacheManager, String userId) {
        if (cacheManager == null || userId == null || userId.isBlank()) {
            return DEFAULT_VERSION;
        }
        try {
            Cache versionCache = cacheManager.getCache(VERSION_CACHE);
            if (versionCache == null) {
                return DEFAULT_VERSION;
            }
            String version = versionCache.get(userId, String.class);
            return (version == null || version.isBlank()) ? DEFAULT_VERSION : version;
        } catch (Exception e) {
            log.warn("Trade read snapshot version lookup failed: {}", e.getClass().getSimpleName());
            return DEFAULT_VERSION;
        }
    }

    /**
     * Invalidates all cached holdings/calendar snapshots for {@code userId} by bumping their
     * version token. Falls back to clearing the snapshot caches when no version cache or userId
     * is available.
     */
    public static void invalidateUser(CacheManager cacheManager, String userId) {
        if (cacheManager == null) {
            return;
        }
        try {
            if (userId != null && !userId.isBlank()) {
                Cache versionCache = cacheManager.getCache(VERSION_CACHE);
                if (versionCache != null) {
                    versionCache.put(userId, UUID.randomUUID().toString());
                    return;
                }
            }
            clearCache(cacheManager, SNAPSHOT_CACHE);
            clearCache(cacheManager, STALE_SNAPSHOT_CACHE);
        } catch (Exception e) {
            log.warn("Trade read snapshot invalidation failed: {}", e.getClass().getSimpleName());
        }
    }

    private static void clearCache(CacheManager cacheManager, String cacheName) {
        Cache cache = cacheManager.getCache(cacheName);
        if (cache != null) {
            cache.clear();
        }
    }
}

