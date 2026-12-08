package am.trade.api.client;

import com.am.security.context.UserContext;

import am.trade.api.config.MarketDataApiConfig;
import am.trade.common.models.market.MarketDataResponse;
import am.trade.common.models.market.MarketDataResponseWrapper;
import am.trade.common.models.market.OhlcDataRequest;
import am.trade.common.util.NseMarketCalendar;
import am.trade.exceptions.MarketDataUnavailableException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.beans.factory.annotation.Value;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Slf4j
@Component
public class MarketDataApiClient {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** Refresh service JWT a minute before expiry. */
    private static final long SERVICE_TOKEN_TTL_MS = TimeUnit.HOURS.toMillis(1);
    private static final long SERVICE_TOKEN_REFRESH_SKEW_MS = TimeUnit.MINUTES.toMillis(1);
    private static final int HISTORICAL_SYMBOL_BATCH_SIZE = 20;
    private static final int QUOTE_SYMBOL_BATCH_SIZE = 50;
    private static final int QUOTE_CHUNK_CONCURRENCY = 4;
    private static final int QUOTE_CHUNK_QUEUE_CAPACITY = 32;
    private static final int L2_WRITE_CONCURRENCY = 2;
    private static final int L2_WRITE_QUEUE_CAPACITY = 64;
    private static final String LAST_KNOWN_QUOTE_CACHE_NAME = "marketDataLastKnownQuotes";
    private static final java.time.ZoneId MARKET_ZONE = NseMarketCalendar.MARKET_ZONE;
    private static final Duration MAX_FUTURE_QUOTE_SKEW = Duration.ofMinutes(5);

    private final MarketDataApiConfig config;
    private final RestTemplate restTemplate;
    private final String jwtSecret;
    @Autowired(required = false)
    private CacheManager cacheManager;
    private volatile Executor quoteBatchExecutor;
    private volatile Executor lastKnownWriteExecutor;
    private final Object quoteExecutorLock = new Object();
    private final Object lastKnownWriteExecutorLock = new Object();
    private final ConcurrentHashMap<QuoteRequest, CompletableFuture<Map<String, MarketDataResponse>>> quoteRequests =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<HistoricalRequest, CompletableFuture<Map<String, Double>>> historicalRequests =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<IsinBatchRequest, CompletableFuture<Map<String, Map<String, String>>>> isinRequests =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<QueryBatchRequest, CompletableFuture<Map<String, Map<String, String>>>> queryRequests =
            new ConcurrentHashMap<>();

    // Live equity quotes are shared market data, so identity is deliberately not part of the cache key.
    private record QuoteRequest(List<String> symbols, boolean refresh) {}
    private record CachedQuote(MarketDataResponse response, Instant cachedAt) {}
    private record HistoricalRequest(String authorization, List<String> symbols, LocalDate asOf) {}
    private record HistoricalCloseKey(String symbol, LocalDate asOf) {}
    private record IsinBatchRequest(String authorization, List<String> isins) {}
    private record QueryBatchRequest(String authorization, List<String> queries, List<String> searchFields) {}
    private record QueryCacheKey(List<String> searchFields, String query) {}

    @Value("${am.trade.market-data.l1-cache.enabled:true}")
    private boolean isL1CacheEnabled;

    @Value("${am.trade.market-data.quotes.force-refresh:false}")
    private boolean forceQuoteRefresh;

    @Value("${am.trade.market-data.quotes.bypass-during-market-hours:false}")
    private boolean bypassQuoteCacheDuringMarketHours;

    @Value("${am.trade.market-data.quotes.max-age-seconds:120}")
    private long quoteMaxAgeSeconds = 120;

    @Value("${am.trade.market-data.quotes.total-timeout-seconds:28}")
    private long totalQuoteTimeoutSeconds = 28L;

    @Value("${am.trade.market-data.nse-holidays:}")
    private String nseHolidaysCsv = "";

    private Clock clock = Clock.systemUTC();

    private final long quoteTtlSeconds;
    private final com.github.benmanes.caffeine.cache.LoadingCache<String, Double> localCache;
    private final com.github.benmanes.caffeine.cache.Cache<String, CachedQuote> quoteCache;
    private final com.github.benmanes.caffeine.cache.Cache<String, MarketDataResponse> lastKnownQuoteCache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .expireAfterWrite(6, TimeUnit.HOURS)
                    .maximumSize(10_000)
                    .build();
    private final com.github.benmanes.caffeine.cache.Cache<String, Instant> missedQuoteCache;
    private final com.github.benmanes.caffeine.cache.Cache<HistoricalCloseKey, Double> historicalCloseCache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .expireAfterWrite(30, TimeUnit.MINUTES)
                    .maximumSize(20_000)
                    .build();
    private final com.github.benmanes.caffeine.cache.Cache<HistoricalCloseKey, Boolean> missedHistoricalCloseCache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .expireAfterWrite(2, TimeUnit.MINUTES)
                    .maximumSize(20_000)
                    .build();
    private final com.github.benmanes.caffeine.cache.Cache<String, Map<String, String>> isinResolutionCache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .expireAfterWrite(15, TimeUnit.MINUTES)
                    .maximumSize(10_000)
                    .build();
    private final com.github.benmanes.caffeine.cache.Cache<String, Boolean> missedIsinCache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .expireAfterWrite(2, TimeUnit.MINUTES)
                    .maximumSize(10_000)
                    .build();
    private final com.github.benmanes.caffeine.cache.Cache<QueryCacheKey, Map<String, String>> queryResolutionCache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .expireAfterWrite(15, TimeUnit.MINUTES)
                    .maximumSize(10_000)
                    .build();
    private final com.github.benmanes.caffeine.cache.Cache<QueryCacheKey, Boolean> missedQueryCache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .expireAfterWrite(2, TimeUnit.MINUTES)
                    .maximumSize(10_000)
                    .build();

    private volatile String cachedServiceToken;
    private volatile long serviceTokenExpiresAtMs;

    public MarketDataApiClient(
            MarketDataApiConfig config,
            RestTemplateBuilder restTemplateBuilder,
            @Value("${app.jwt.secret:}")
            String jwtSecret,
            @Value("${am.trade.market-data.quotes.cache-ttl-seconds:20}") long quoteCacheTtlSeconds,
            @Value("${am.trade.market-data.read-timeout-seconds:25}") long readTimeoutSeconds) {
        this.config = config;
        this.jwtSecret = jwtSecret != null ? jwtSecret : "";
        long quoteTtlSeconds = Math.max(1, quoteCacheTtlSeconds);
        this.quoteTtlSeconds = quoteTtlSeconds;
        this.quoteCache = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                .expireAfterWrite(quoteTtlSeconds, TimeUnit.SECONDS)
                .maximumSize(10_000)
                .build();
        this.missedQuoteCache = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                .expireAfterWrite(quoteTtlSeconds, TimeUnit.SECONDS)
                .maximumSize(10_000)
                .build();
        this.restTemplate = restTemplateBuilder
                .rootUri(config.getBaseUrl())
                .setConnectTimeout(java.time.Duration.ofSeconds(3))
                .setReadTimeout(java.time.Duration.ofSeconds(Math.max(1, readTimeoutSeconds)))
                .defaultHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .defaultHeader("Accept", "application/json")
                .defaultHeader("Content-Type", "application/json")
                .additionalInterceptors((request, body, execution) -> {
                    String token = resolveAuthToken();
                    if (token != null && !token.isBlank()) {
                        if (token.startsWith("Bearer ")) {
                            request.getHeaders().set("Authorization", token);
                        } else {
                            request.getHeaders().setBearerAuth(token);
                        }
                    }
                    return execution.execute(request, body);
                })
                .build();
                
        this.localCache = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                .expireAfterWrite(5, java.util.concurrent.TimeUnit.MINUTES)
                .maximumSize(10_000)
                .build(new com.github.benmanes.caffeine.cache.CacheLoader<String, Double>() {
                    @Override
                    public Double load(String key) throws Exception {
                        return fetchFromApi(java.util.Collections.singletonList(key)).get(key);
                    }

                    @Override
                    public Map<String, Double> loadAll(java.util.Set<? extends String> keys) throws Exception {
                        return fetchFromApi(keys);
                    }
                });
    }

    /**
     * Prefer the inbound user JWT; for Kafka / internal threads mint an HS256 service token
     * that matches am-market-data {@code app.jwt.secret}.
     */
    private String resolveAuthToken() {
        String userToken = UserContext.getToken();
        if (userToken != null && !userToken.isBlank()) {
            return userToken;
        }
        return getOrMintServiceToken();
    }

    private String getOrMintServiceToken() {
        if (jwtSecret == null || jwtSecret.isBlank()) {
            return null;
        }
        long now = System.currentTimeMillis();
        String cached = cachedServiceToken;
        if (cached != null && now < serviceTokenExpiresAtMs - SERVICE_TOKEN_REFRESH_SKEW_MS) {
            return cached;
        }
        synchronized (this) {
            if (cachedServiceToken != null
                    && System.currentTimeMillis() < serviceTokenExpiresAtMs - SERVICE_TOKEN_REFRESH_SKEW_MS) {
                return cachedServiceToken;
            }
            try {
                long exp = now + SERVICE_TOKEN_TTL_MS;
                JWTClaimsSet claims = new JWTClaimsSet.Builder()
                        .subject("am-trade-service")
                        .claim("uid", "am-trade-service")
                        .issueTime(new Date(now))
                        .expirationTime(new Date(exp))
                        .build();
                SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
                jwt.sign(new MACSigner(jwtSecret.getBytes(StandardCharsets.UTF_8)));
                cachedServiceToken = jwt.serialize();
                serviceTokenExpiresAtMs = exp;
                return cachedServiceToken;
            } catch (Exception e) {
                log.warn("Failed to mint market-data service JWT: {}", e.getMessage());
                return null;
            }
        }
    }

    public Map<String, Double> getCurrentPrices(List<String> symbols) {
        Map<String, Double> filteredResult = new HashMap<>();
        getQuotes(symbols).forEach((symbol, quote) -> {
            if (quote != null && quote.getLastPrice() != null && quote.getLastPrice() > 0) {
                filteredResult.put(symbol, quote.getLastPrice());
            }
        });
        return filteredResult;
    }

    /**
     * Live quotes with lastPrice + previousClose for 1D P&L enrichment.
     * Uses a short-lived L1 cache containing the complete quote, including previousClose.
     */
    public Map<String, MarketDataResponse> getQuotes(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) {
            return new HashMap<>();
        }

        List<String> cleanSymbols = symbols.stream()
                .map(MarketDataApiClient::normalizeSymbol)
                .filter(s -> s != null && !s.isEmpty())
                .distinct()
                .collect(java.util.stream.Collectors.toList());

        if (cleanSymbols.isEmpty()) {
            return new HashMap<>();
        }
        ZonedDateTime nowIst = clock.instant().atZone(MARKET_ZONE);
        Set<LocalDate> holidays = NseMarketCalendar.parseHolidays(nseHolidaysCsv);
        boolean useQuoteCache = isQuoteCacheAllowed(nowIst, holidays);
        Map<String, MarketDataResponse> result = new HashMap<>();
        List<String> missing = new java.util.ArrayList<>();
        for (String symbol : cleanSymbols) {
            CachedQuote cached = useQuoteCache ? quoteCache.getIfPresent(symbol) : null;
            if (cached != null && isCacheEntryValid(cached, nowIst, holidays)) {
                result.put(symbol, copyQuote(cached.response()));
            } else if (!useQuoteCache || !isMissedEntryValid(missedQuoteCache.getIfPresent(symbol), nowIst, holidays)) {
                missing.add(symbol);
            }
        }
        if (!missing.isEmpty()) {
            List<String> stableSymbols = missing.stream().distinct().sorted().toList();
            var request = new QuoteRequest(stableSymbols, forceQuoteRefresh);
            Map<String, MarketDataResponse> shared;
            try {
                shared = shareInFlight(quoteRequests, request,
                        () -> fetchQuotesFromApi(request.symbols(), request.refresh()));
            } catch (MarketDataUnavailableException unavailable) {
                Map<String, MarketDataResponse> staleFallback = loadLastKnownQuotes(stableSymbols);
                if (staleFallback.isEmpty()) {
                    throw unavailable;
                }
                log.warn("Market-data OHLC request failed ({}); returning {} last-known fallback quote(s)",
                        unavailable.getMessage(), staleFallback.size());
                result.putAll(staleFallback);
                return result;
            }
            Instant nowInstant = clock.instant();
            ZonedDateTime fetchedAtIst = nowInstant.atZone(MARKET_ZONE);
            Map<String, MarketDataResponse> l2Writes = new java.util.LinkedHashMap<>();
            List<String> residualMissing = new ArrayList<>();
            for (String symbol : stableSymbols) {
                MarketDataResponse quote = shared.get(symbol);
                if (quote != null && quote.getLastPrice() != null && quote.getLastPrice() > 0) {
                    MarketDataResponse copy = copyQuote(quote);
                    copy.setStale(false);
                    result.put(symbol, copy);
                    MarketDataResponse l2Snapshot = recordLastKnownQuoteInMemory(symbol, copy, nowInstant);
                    if (l2Snapshot != null) {
                        l2Writes.put(symbol, l2Snapshot);
                    }
                    if (useQuoteCache && isQuoteFresh(copy, fetchedAtIst, holidays)) {
                        quoteCache.put(symbol, new CachedQuote(copyQuote(copy), nowInstant));
                    }
                    continue;
                }
                MarketDataResponse fallback = readLastKnownQuote(symbol);
                if (fallback != null) {
                    result.put(symbol, fallback);
                } else {
                    if (quote != null) {
                        result.put(symbol, copyQuote(quote));
                    }
                    residualMissing.add(symbol);
                }
            }
            if (!l2Writes.isEmpty()) {
                writeLastKnownQuotesAsync(l2Writes);
            }
            if (useQuoteCache && !residualMissing.isEmpty()) {
                for (String symbol : residualMissing) {
                    missedQuoteCache.put(symbol, nowInstant);
                }
            }
        }
        return result;
    }

    void setCacheManager(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    void setQuoteBatchExecutor(Executor quoteBatchExecutor) {
        this.quoteBatchExecutor = quoteBatchExecutor;
    }

    void setLastKnownWriteExecutor(Executor lastKnownWriteExecutor) {
        this.lastKnownWriteExecutor = lastKnownWriteExecutor;
    }

    @jakarta.annotation.PreDestroy
    void shutdownExecutors() {
        if (quoteBatchExecutor instanceof java.util.concurrent.ExecutorService service) {
            service.shutdown();
        }
        if (lastKnownWriteExecutor instanceof java.util.concurrent.ExecutorService service) {
            service.shutdown();
        }
    }

    void setTotalQuoteTimeoutSeconds(long totalQuoteTimeoutSeconds) {
        this.totalQuoteTimeoutSeconds = totalQuoteTimeoutSeconds;
    }

    private Executor getQuoteBatchExecutor() {
        Executor configured = this.quoteBatchExecutor;
        if (configured != null) {
            return configured;
        }
        synchronized (quoteExecutorLock) {
            if (this.quoteBatchExecutor == null) {
                this.quoteBatchExecutor = new ThreadPoolExecutor(
                        QUOTE_CHUNK_CONCURRENCY,
                        QUOTE_CHUNK_CONCURRENCY,
                        60L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(QUOTE_CHUNK_QUEUE_CAPACITY),
                        r -> {
                            Thread thread = new Thread(r, "market-quote-batch");
                            thread.setDaemon(true);
                            return thread;
                        },
                        new ThreadPoolExecutor.AbortPolicy());
            }
            return this.quoteBatchExecutor;
        }
    }

    private Map<String, MarketDataResponse> loadLastKnownQuotes(List<String> symbols) {
        Map<String, MarketDataResponse> staleFallback = new HashMap<>();
        for (String symbol : symbols) {
            MarketDataResponse fallback = readLastKnownQuote(symbol);
            if (fallback != null) {
                staleFallback.put(symbol, fallback);
            }
        }
        return staleFallback;
    }

    private MarketDataResponse readLastKnownQuote(String symbol) {
        MarketDataResponse l1 = lastKnownQuoteCache.getIfPresent(symbol);
        if (l1 != null && l1.getLastPrice() != null && l1.getLastPrice() > 0) {
            MarketDataResponse copy = copyQuote(l1);
            copy.setStale(true);
            return copy;
        }
        CacheManager manager = this.cacheManager;
        if (manager == null) {
            return null;
        }
        try {
            Cache l2Cache = manager.getCache(LAST_KNOWN_QUOTE_CACHE_NAME);
            if (l2Cache == null) {
                return null;
            }
            MarketDataResponse l2 = l2Cache.get(symbol, MarketDataResponse.class);
            if (l2 != null && l2.getLastPrice() != null && l2.getLastPrice() > 0) {
                MarketDataResponse stored = copyQuote(l2);
                stored.setStale(false);
                lastKnownQuoteCache.put(symbol, stored);
                MarketDataResponse copy = copyQuote(stored);
                copy.setStale(true);
                return copy;
            }
        } catch (Exception e) {
            log.debug("L2 last-known quote read skipped for {}: {}", symbol, e.getMessage());
        }
        return null;
    }

    private Executor getLastKnownWriteExecutor() {
        Executor configured = this.lastKnownWriteExecutor;
        if (configured != null) {
            return configured;
        }
        synchronized (lastKnownWriteExecutorLock) {
            if (this.lastKnownWriteExecutor == null) {
                this.lastKnownWriteExecutor = new ThreadPoolExecutor(
                        L2_WRITE_CONCURRENCY,
                        L2_WRITE_CONCURRENCY,
                        60L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(L2_WRITE_QUEUE_CAPACITY),
                        r -> {
                            Thread thread = new Thread(r, "market-l2-quote-write");
                            thread.setDaemon(true);
                            return thread;
                        },
                        new ThreadPoolExecutor.DiscardOldestPolicy());
            }
            return this.lastKnownWriteExecutor;
        }
    }

    private MarketDataResponse recordLastKnownQuoteInMemory(
            String symbol, MarketDataResponse quote, Instant nowInstant) {
        if (symbol == null || quote == null || quote.getLastPrice() == null || quote.getLastPrice() <= 0) {
            return null;
        }
        MarketDataResponse copy = copyQuote(quote);
        if (copy.getTimestamp() == null) {
            copy.setTimestamp(nowInstant);
        }
        copy.setStale(false);
        lastKnownQuoteCache.put(symbol, copyQuote(copy));
        return copy;
    }

    private void writeLastKnownQuotesAsync(Map<String, MarketDataResponse> l2Writes) {
        CacheManager manager = this.cacheManager;
        if (manager == null || l2Writes == null || l2Writes.isEmpty()) {
            return;
        }
        try {
            getLastKnownWriteExecutor().execute(() -> {
                try {
                    Cache l2Cache = manager.getCache(LAST_KNOWN_QUOTE_CACHE_NAME);
                    if (l2Cache == null) {
                        return;
                    }
                    for (Map.Entry<String, MarketDataResponse> entry : l2Writes.entrySet()) {
                        try {
                            l2Cache.put(entry.getKey(), entry.getValue());
                        } catch (Exception e) {
                            log.debug("L2 last-known quote write skipped for {}: {}", entry.getKey(), e.getMessage());
                        }
                    }
                } catch (Exception e) {
                    log.debug("L2 last-known quote batch write skipped: {}", e.getMessage());
                }
            });
        } catch (RejectedExecutionException rejected) {
            log.debug("L2 last-known quote write queue saturated; skipped {} symbol(s)", l2Writes.size());
        }
    }

    void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    private boolean isQuoteCacheAllowed(ZonedDateTime nowIst, Set<LocalDate> holidays) {
        if (forceQuoteRefresh || !isL1CacheEnabled) {
            return false;
        }
        return !(bypassQuoteCacheDuringMarketHours && NseMarketCalendar.isMarketOpen(nowIst, holidays));
    }

    private boolean isCacheEntryValid(CachedQuote entry, ZonedDateTime nowIst, Set<LocalDate> holidays) {
        if (entry == null || entry.response() == null || crossedMarketOpen(entry.cachedAt(), nowIst, holidays)) {
            return false;
        }
        return isQuoteFresh(entry.response(), nowIst, holidays);
    }

    private boolean isMissedEntryValid(Instant missedAt, ZonedDateTime nowIst, Set<LocalDate> holidays) {
        return missedAt != null && !crossedMarketOpen(missedAt, nowIst, holidays);
    }

    private static boolean crossedMarketOpen(Instant cachedAt, ZonedDateTime nowIst, Set<LocalDate> holidays) {
        ZonedDateTime cachedIst = cachedAt.atZone(MARKET_ZONE);
        LocalDate today = nowIst.toLocalDate();
        if (!NseMarketCalendar.isTradingDay(today, holidays)) {
            return false;
        }
        ZonedDateTime todayOpen = NseMarketCalendar.sessionOpenIst(today);
        return !nowIst.isBefore(todayOpen) && cachedIst.isBefore(todayOpen);
    }

    private boolean isQuoteFresh(MarketDataResponse quote, ZonedDateTime nowIst, Set<LocalDate> holidays) {
        Instant timestamp = quote.getTimestamp();
        if (timestamp == null) {
            return true;
        }
        Instant now = nowIst.toInstant();
        if (timestamp.isAfter(now.plus(MAX_FUTURE_QUOTE_SKEW))) {
            return false;
        }
        if (NseMarketCalendar.isMarketOpen(nowIst, holidays)) {
            long effectiveMaxAge = Math.max(quoteTtlSeconds, quoteMaxAgeSeconds);
            if (timestamp.isBefore(now.minusSeconds(effectiveMaxAge))) {
                return false;
            }
            ZonedDateTime todayOpen = NseMarketCalendar.sessionOpenIst(nowIst.toLocalDate());
            if (timestamp.isBefore(todayOpen.toInstant())) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeSymbol(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        int colon = trimmed.lastIndexOf(':');
        String base = colon >= 0 ? trimmed.substring(colon + 1).trim() : trimmed;
        return base.isEmpty() ? null : base.toUpperCase(Locale.ROOT);
    }

    private static MarketDataResponse copyQuote(MarketDataResponse quote) {
        var ohlc = quote.getOhlc();
        return new MarketDataResponse(quote.getLastPrice(), quote.getPreviousClose(), quote.getChange(),
                ohlc == null ? null : new MarketDataResponse.Ohlc(ohlc.getOpen(), ohlc.getHigh(), ohlc.getLow(), ohlc.getClose()),
                quote.getTimestamp(), quote.isStale());
    }

    private Map<String, Double> fetchFromApi(Iterable<? extends String> missingSymbols) {
        Map<String, Double> currentPrices = new HashMap<>();
        fetchQuotesFromApi(missingSymbols, forceQuoteRefresh).forEach((symbol, quote) -> {
            if (quote != null && quote.getLastPrice() != null) {
                currentPrices.put(symbol, quote.getLastPrice());
            }
        });
        return currentPrices;
    }

    private Map<String, MarketDataResponse> fetchQuotesFromApi(
            Iterable<? extends String> missingSymbols, boolean refresh) {
        List<String> cleanSymbols = new java.util.ArrayList<>();
        if (missingSymbols != null) {
            for (String s : missingSymbols) {
                if (s != null && !s.isBlank()) {
                    cleanSymbols.add(s.trim());
                }
            }
        }
        if (cleanSymbols.isEmpty()) {
            return new HashMap<>();
        }
        if (cleanSymbols.size() <= QUOTE_SYMBOL_BATCH_SIZE) {
            return fetchQuotesChunkFromApi(cleanSymbols, refresh);
        }

        List<List<String>> chunks = new ArrayList<>();
        for (int start = 0; start < cleanSymbols.size(); start += QUOTE_SYMBOL_BATCH_SIZE) {
            chunks.add(List.copyOf(cleanSymbols.subList(start,
                    Math.min(start + QUOTE_SYMBOL_BATCH_SIZE, cleanSymbols.size()))));
        }

        String callerToken = UserContext.getToken();
        Executor executor = getQuoteBatchExecutor();
        ExecutorCompletionService<ChunkResult> completionService = new ExecutorCompletionService<>(executor);
        List<Future<ChunkResult>> pendingFutures = new ArrayList<>(chunks.size());
        Map<String, MarketDataResponse> combined = new HashMap<>();
        boolean anyChunkSucceeded = false;
        MarketDataUnavailableException lastError = null;

        for (int i = 0; i < chunks.size(); i++) {
            final int chunkIndex = i;
            final List<String> chunk = chunks.get(i);
            try {
                pendingFutures.add(completionService.submit(() -> {
                    String previousToken = UserContext.getToken();
                    if (callerToken != null && !callerToken.isBlank()) {
                        UserContext.setToken(callerToken);
                    }
                    try {
                        return ChunkResult.success(fetchQuotesChunkFromApi(chunk, refresh));
                    } catch (MarketDataUnavailableException e) {
                        log.warn("OHLC quote batch failed for {} symbols (chunk {}); keeping partial batch results",
                                chunk.size(), chunkIndex);
                        return ChunkResult.failure(e);
                    } finally {
                        if (previousToken != null && !previousToken.isBlank()) {
                            UserContext.setToken(previousToken);
                        } else {
                            UserContext.clear();
                        }
                    }
                }));
            } catch (RejectedExecutionException rejected) {
                log.warn("OHLC quote worker queue saturated at chunk {}; shedding load cleanly", chunkIndex);
                lastError = new am.trade.exceptions.MarketDataUnavailableException(
                        "Quote worker queue saturated", rejected);
            }
        }

        long budgetNanos = TimeUnit.SECONDS.toNanos(Math.max(1L, totalQuoteTimeoutSeconds));
        long deadlineNanos = System.nanoTime() + budgetNanos;
        int remainingToDrain = pendingFutures.size();
        while (remainingToDrain > 0) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0) {
                lastError = new am.trade.exceptions.MarketDataUnavailableException(
                        "Timed out waiting for OHLC quote batches");
                break;
            }
            Future<ChunkResult> completed;
            try {
                completed = completionService.poll(remainingMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                lastError = new am.trade.exceptions.MarketDataUnavailableException(
                        "Interrupted waiting for OHLC quote batches", interrupted);
                break;
            }
            if (completed == null) {
                lastError = new am.trade.exceptions.MarketDataUnavailableException(
                        "Timed out waiting for OHLC quote batches");
                break;
            }
            remainingToDrain--;
            pendingFutures.remove(completed);
            try {
                ChunkResult chunkResult = completed.get();
                if (chunkResult.error() == null) {
                    anyChunkSucceeded = true;
                    combined.putAll(chunkResult.quotes());
                } else {
                    lastError = chunkResult.error();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                lastError = new am.trade.exceptions.MarketDataUnavailableException(
                        "Interrupted waiting for OHLC quote batches", interrupted);
                break;
            } catch (java.util.concurrent.ExecutionException exec) {
                lastError = exec.getCause() instanceof MarketDataUnavailableException mde
                        ? mde
                        : new am.trade.exceptions.MarketDataUnavailableException(
                                "Quote batch execution failed", exec.getCause());
            }
        }

        if (!pendingFutures.isEmpty()) {
            log.warn("OHLC quote fetch hit total {}s budget with {} incomplete chunk(s); cancelling slow chunks",
                    totalQuoteTimeoutSeconds, pendingFutures.size());
            for (Future<ChunkResult> incomplete : pendingFutures) {
                incomplete.cancel(true);
            }
        }
        if (!anyChunkSucceeded && lastError != null) {
            throw lastError;
        }
        return combined;
    }

    private record ChunkResult(Map<String, MarketDataResponse> quotes, MarketDataUnavailableException error) {
        static ChunkResult success(Map<String, MarketDataResponse> quotes) {
            return new ChunkResult(quotes != null ? quotes : Map.of(), null);
        }

        static ChunkResult failure(MarketDataUnavailableException error) {
            return new ChunkResult(Map.of(), error);
        }
    }

    private Map<String, MarketDataResponse> fetchQuotesChunkFromApi(
            List<String> chunkSymbols, boolean refresh) {
        Map<String, MarketDataResponse> quotes = new HashMap<>();
        String symbolsParam = String.join(",", chunkSymbols);
        if (symbolsParam.isEmpty()) {
            return quotes;
        }

        OhlcDataRequest request = OhlcDataRequest.builder()
                .symbols(symbolsParam)
                .timeFrame("1D")
                .refresh(refresh)
                .indexSymbol(false)
                .build();

        log.debug("Fetching OHLC data for {} from {}", symbolsParam, config.getOhlcEndpoint());

        try {
            JsonNode responseNode = restTemplate.postForObject(
                    config.getOhlcEndpoint(),
                    request,
                    JsonNode.class);

            log.debug("Raw market data response for symbols {}: {}", symbolsParam, responseNode);

            if (responseNode != null) {
                JsonNode dataNode = responseNode.has("data") ? responseNode.get("data") : responseNode;
                
                Map<String, MarketDataResponse> responses = MAPPER.convertValue(
                        dataNode, 
                        new TypeReference<Map<String, MarketDataResponse>>() {}
                );

                if (responses != null) {
                    responses.forEach((key, response) -> {
                        String symbolKey = normalizeSymbol(key);
                        if (symbolKey == null || response == null) {
                            return;
                        }
                        Double resolvedPrev = response.resolvePreviousClose();
                        if (resolvedPrev != null) {
                            response.setPreviousClose(resolvedPrev);
                        }
                        if (response.getLastPrice() == null) {
                            log.warn("Received null price for symbol {}", symbolKey);
                        }
                        quotes.put(symbolKey, response);
                    });
                }
            }
        } catch (RestClientException e) {
            log.error("Failed to fetch market data from API for symbols: {}", symbolsParam, e);
            throw new am.trade.exceptions.MarketDataUnavailableException("Transport failure while fetching market data", e);
        }

        if (quotes.isEmpty()) {
            log.warn("No live quotes returned from market data API for symbols: {}", symbolsParam);
        }
        return quotes;
    }

    /**
     * Close on/near {@code asOf} for import-mark backfill. Never use live LTP.
     * Returns null when hist is unavailable — caller must leave overall P&L unset.
     */
    public Double getCloseOnOrBefore(String symbol, LocalDate asOf) {
        if (symbol == null || symbol.isBlank() || asOf == null) {
            return null;
        }
        String clean = normalizeSymbol(symbol);
        if (clean == null) {
            return null;
        }
        return getClosesOnOrBefore(List.of(clean), asOf).get(clean);
    }

    /** Fetch distinct equity symbols for one date, preserving the single-symbol lookback window. */
    public Map<String, Double> getClosesOnOrBefore(List<String> symbols, LocalDate asOf) {
        Map<String, Double> closes = new HashMap<>();
        if (asOf == null || symbols == null || symbols.isEmpty()) {
            return closes;
        }
        boolean cachePastDate = isL1CacheEnabled && asOf.isBefore(LocalDate.now(clock.withZone(MARKET_ZONE)));
        List<String> missing = new java.util.ArrayList<>(symbols.size());
        Set<String> seenMissing = new java.util.HashSet<>(symbols.size());
        if (cachePastDate) {
            for (String symbol : symbols) {
                String normalized = normalizeSymbol(symbol);
                if (normalized == null) {
                    continue;
                }
                HistoricalCloseKey cacheKey = new HistoricalCloseKey(normalized, asOf);
                Double cached = historicalCloseCache.getIfPresent(cacheKey);
                if (cached != null) {
                    closes.put(normalized, cached);
                } else if (missedHistoricalCloseCache.getIfPresent(cacheKey) == null && seenMissing.add(normalized)) {
                    missing.add(normalized);
                }
            }
        } else {
            for (String symbol : symbols) {
                String normalized = normalizeSymbol(symbol);
                if (normalized != null && seenMissing.add(normalized)) {
                    missing.add(normalized);
                }
            }
        }
        // Keep existing chunk boundaries and allow each caller to mutate its result.
        for (int start = 0; start < missing.size(); start += HISTORICAL_SYMBOL_BATCH_SIZE) {
            List<String> batch = List.copyOf(missing.subList(start, Math.min(start + HISTORICAL_SYMBOL_BATCH_SIZE, missing.size())));
            var request = new HistoricalRequest(resolveAuthToken(), batch, asOf);
            Map<String, Double> fetched = shareInFlight(historicalRequests, request, () -> {
                Map<String, Double> batchCloses = new HashMap<>();
                boolean ok = fetchHistoricalCloses(batch, asOf, batchCloses);
                if (ok && cachePastDate) {
                    for (String sym : batch) {
                        Double close = batchCloses.get(sym);
                        if (close == null || close <= 0) {
                            missedHistoricalCloseCache.put(new HistoricalCloseKey(sym, asOf), Boolean.TRUE);
                        }
                    }
                }
                return batchCloses;
            });
            fetched.forEach((sym, close) -> {
                closes.put(sym, close);
                if (cachePastDate && close != null && close > 0) {
                    historicalCloseCache.put(new HistoricalCloseKey(sym, asOf), close);
                }
            });
        }
        return closes;
    }

    private static <K, V> V shareInFlight(
            ConcurrentHashMap<K, CompletableFuture<V>> requests, K key, Supplier<V> lookup) {
        var pending = new CompletableFuture<V>();
        var existing = requests.putIfAbsent(key, pending);
        if (existing != null) {
            try {
                return existing.join();
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof RuntimeException cause) throw cause;
                if (failure.getCause() instanceof Error cause) throw cause;
                throw failure;
            }
        }
        try {
            V result = lookup.get();
            requests.remove(key, pending);
            pending.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            requests.remove(key, pending);
            pending.completeExceptionally(failure);
            throw failure;
        }
    }

    private boolean fetchHistoricalCloses(List<String> symbols, LocalDate asOf, Map<String, Double> closes) {
        String path = config.getHistoricalDataPath() != null
                ? config.getHistoricalDataPath()
                : "/v1/market-data/historical-data";
        try {
            java.util.Map<String, Object> body = new HashMap<>();
            body.put("symbols", String.join(",", symbols));
            body.put("from", asOf.minusDays(7).toString());
            body.put("to", asOf.toString());
            body.put("interval", "day");
            body.put("instrumentType", "EQ");
            JsonNode responseNode = restTemplate.postForObject(path, body, JsonNode.class);
            if (responseNode == null) {
                return false;
            }
            JsonNode data = responseNode.has("data") ? responseNode.get("data") : responseNode;
            for (String symbol : symbols) {
                Double close = historicalClose(data, symbol, asOf);
                if (close != null) {
                    closes.put(symbol, close);
                }
            }
            return true;
        } catch (Exception e) {
            log.debug("Historical close unavailable for batch of {} symbols on {} ({})",
                    symbols.size(), asOf, e.getClass().getSimpleName());
            return false;
        }
    }

    private static Double historicalClose(JsonNode data, String symbol, LocalDate asOf) {
        JsonNode series = data.get(symbol);
        if (series == null) {
            var fields = data.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (entry.getKey().endsWith(":" + symbol) || entry.getKey().equalsIgnoreCase(symbol)) {
                    series = entry.getValue();
                    break;
                }
            }
        }
        if (series == null) {
            return null;
        }
        JsonNode candles = extractBarsArray(series);
        if (candles == null || !candles.isArray()) {
            return null;
        }
        LocalDate bestDate = null;
        Double bestDatedClose = null;
        Double lastUndatedClose = null;
        for (JsonNode bar : candles) {
            Double close = readClose(bar);
            if (close == null || close <= 0) {
                continue;
            }
            LocalDate barDate = readBarDate(bar);
            if (barDate == null) {
                lastUndatedClose = close;
            } else if (!barDate.isAfter(asOf) && (bestDate == null || !barDate.isBefore(bestDate))) {
                bestDate = barDate;
                bestDatedClose = close;
            }
        }
        return bestDatedClose != null ? bestDatedClose : lastUndatedClose;
    }

    private static JsonNode extractBarsArray(JsonNode series) {
        if (series.isArray()) {
            return series;
        }
        for (String field : new String[]{"dataPoints", "candles", "data"}) {
            if (series.has(field)) {
                return series.get(field);
            }
        }
        return null;
    }

    private static Double readClose(JsonNode bar) {
        if (bar == null) {
            return null;
        }
        if (bar.has("close") && bar.get("close").isNumber()) {
            return bar.get("close").asDouble();
        }
        if (bar.has("c") && bar.get("c").isNumber()) {
            return bar.get("c").asDouble();
        }
        if (bar.isArray() && bar.size() >= 5 && bar.get(4).isNumber()) {
            return bar.get(4).asDouble();
        }
        return null;
    }

    private static java.time.LocalDate readBarDate(JsonNode bar) {
        if (bar == null) {
            return null;
        }
        try {
            for (String field : new String[]{"date", "timestamp", "time"}) {
                if (bar.has(field)) {
                    LocalDate parsed = parseBarDateNode(bar.get(field));
                    if (parsed != null) {
                        return parsed;
                    }
                }
            }
            if (bar.isArray() && bar.size() > 0) {
                return parseBarDateNode(bar.get(0));
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private static java.time.LocalDate parseBarDateNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            long value = node.asLong();
            Instant instant = value >= 1_000_000_000_000L
                    ? Instant.ofEpochMilli(value)
                    : Instant.ofEpochSecond(value);
            return instant.atZone(MARKET_ZONE).toLocalDate();
        }
        String ts = node.asText("").trim();
        if (ts.length() >= 10) {
            return java.time.LocalDate.parse(ts.substring(0, 10));
        }
        return null;
    }

    public Map<String, Map<String, String>> resolveTickersByIsins(List<String> isins) {
        if (isins == null || isins.isEmpty()) {
            return new HashMap<>();
        }
        List<String> cleanIsins = isins.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toUpperCase())
                .distinct()
                .toList();
        if (cleanIsins.isEmpty()) {
            return new HashMap<>();
        }

        Map<String, Map<String, String>> result = new HashMap<>();
        List<String> missing = new java.util.ArrayList<>(cleanIsins.size());
        if (isL1CacheEnabled) {
            for (String isin : cleanIsins) {
                Map<String, String> cached = isinResolutionCache.getIfPresent(isin);
                if (cached != null) {
                    result.put(isin, new HashMap<>(cached));
                } else if (missedIsinCache.getIfPresent(isin) == null) {
                    missing.add(isin);
                }
            }
        } else {
            missing.addAll(cleanIsins);
        }
        if (missing.isEmpty()) {
            return result;
        }

        var request = new IsinBatchRequest(resolveAuthToken(), List.copyOf(missing));
        Map<String, Map<String, String>> fetched = shareInFlight(
                isinRequests, request, () -> fetchTickersByIsinsFromApi(request.isins()));
        fetched.forEach((isin, info) -> {
            if (info != null && !info.isEmpty()) {
                if (isL1CacheEnabled) {
                    isinResolutionCache.put(isin, Map.copyOf(info));
                }
                result.put(isin, new HashMap<>(info));
            }
        });
        return result;
    }

    private Map<String, Map<String, String>> fetchTickersByIsinsFromApi(List<String> isins) {
        String url = "/v1/securities/batch-search";
        log.debug("Resolving {} ISINs via API", isins.size());
        
        try {
            Map<String, Object> requestPayload = new HashMap<>();
            requestPayload.put("queries", isins);
            requestPayload.put("limit", 1);
            requestPayload.put("searchFields", java.util.Arrays.asList("ISIN"));
            requestPayload.put("minMatchScore", 0.0);

            @SuppressWarnings("unchecked")
            Map<String, Object> response = restTemplate.postForObject(url, requestPayload, Map.class);

            if (response != null) {
                Map<String, Map<String, String>> result = new HashMap<>();
                
                // am-market-data-service commonly wraps responses in a "data" envelope
                Map<?, ?> dataMap = response;
                if (response.containsKey("data") && response.get("data") instanceof Map) {
                    dataMap = (Map<?, ?>) response.get("data");
                }
                
                Object resultsObj = dataMap.get("results");
                if (resultsObj instanceof List) {
                    List<?> resultsList = (List<?>) resultsObj;
                    for (Object res : resultsList) {
                        if (res instanceof Map) {
                            Map<?, ?> queryResult = (Map<?, ?>) res;
                            String query = (String) queryResult.get("query");
                            Object matchesObj = queryResult.get("matches");
                            if (matchesObj instanceof List) {
                                List<?> matchesList = (List<?>) matchesObj;
                                if (!matchesList.isEmpty()) {
                                    Map<?, ?> match = (Map<?, ?>) matchesList.get(0);
                                    Map<String, String> instrumentInfo = new HashMap<>();
                                    
                                    // am-market-data-service may return "ticker", "nseSymbol" instead of "symbol"
                                    String ticker = null;
                                    if (match.get("ticker") != null && !((String) match.get("ticker")).trim().isEmpty()) {
                                        ticker = (String) match.get("ticker");
                                    } else if (match.get("nseSymbol") != null && !((String) match.get("nseSymbol")).trim().isEmpty()) {
                                        ticker = (String) match.get("nseSymbol");
                                    } else if (match.get("symbol") != null && !((String) match.get("symbol")).trim().isEmpty()) {
                                        ticker = (String) match.get("symbol");
                                    }
                                    
                                    if (ticker != null) {
                                        instrumentInfo.put("symbol", ticker);
                                    }
                                    
                                    // am-market-data-service may return "name" instead of "companyName"
                                    if (match.get("companyName") != null && !((String) match.get("companyName")).trim().isEmpty()) {
                                        instrumentInfo.put("description", (String) match.get("companyName"));
                                    } else if (match.get("name") != null && !((String) match.get("name")).trim().isEmpty()) {
                                        instrumentInfo.put("description", (String) match.get("name"));
                                    }
                                    
                                    if (query != null) {
                                        result.put(query.trim().toUpperCase(), instrumentInfo);
                                    }
                                }
                            }
                        }
                    }
                }
                if (isL1CacheEnabled) {
                    for (String isin : isins) {
                        if (!result.containsKey(isin)) {
                            missedIsinCache.put(isin, Boolean.TRUE);
                        }
                    }
                }
                return result;
            }
        } catch (RestClientException e) {
            log.error("Failed to resolve ISINs: {}", isins, e);
        }
        
        return new HashMap<>();
    }

    /**
     * Generic securities batch-search (SYMBOL / COMPANY_NAME) keyed by the original query uppercase.
     * Market-data enum is COMPANY_NAME (not NAME) — wrong values 400 the whole batch.
     */
    public Map<String, Map<String, String>> resolveTickersByQueries(List<String> queries, List<String> searchFields) {
        if (queries == null || queries.isEmpty()) {
            return new HashMap<>();
        }
        List<String> normalizedFields = (searchFields != null && !searchFields.isEmpty()
                ? searchFields
                : java.util.Arrays.asList("SYMBOL", "COMPANY_NAME"))
                .stream()
                .map(f -> "NAME".equalsIgnoreCase(f) ? "COMPANY_NAME" : f)
                .toList();
        List<String> cleanQueries = queries.stream()
                .filter(q -> q != null && !q.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (cleanQueries.isEmpty()) {
            return new HashMap<>();
        }

        Map<String, Map<String, String>> result = new HashMap<>();
        List<String> missing = new java.util.ArrayList<>(cleanQueries.size());
        if (isL1CacheEnabled) {
            for (String q : cleanQueries) {
                QueryCacheKey cacheKey = new QueryCacheKey(normalizedFields, q.toUpperCase());
                Map<String, String> cached = queryResolutionCache.getIfPresent(cacheKey);
                if (cached != null) {
                    result.put(q.toUpperCase(), new HashMap<>(cached));
                } else if (missedQueryCache.getIfPresent(cacheKey) == null) {
                    missing.add(q);
                }
            }
        } else {
            missing.addAll(cleanQueries);
        }
        if (missing.isEmpty()) {
            return result;
        }

        var request = new QueryBatchRequest(resolveAuthToken(), List.copyOf(missing), normalizedFields);
        Map<String, Map<String, String>> fetched = shareInFlight(
                queryRequests, request, () -> fetchTickersByQueriesFromApi(request.queries(), request.searchFields()));
        fetched.forEach((key, info) -> {
            if (info != null && !info.isEmpty()) {
                if (isL1CacheEnabled) {
                    queryResolutionCache.put(new QueryCacheKey(normalizedFields, key), Map.copyOf(info));
                }
                result.put(key, new HashMap<>(info));
            }
        });
        return result;
    }

    private Map<String, Map<String, String>> fetchTickersByQueriesFromApi(List<String> queries, List<String> fields) {
        String url = "/v1/securities/batch-search";
        try {
            Map<String, Object> requestPayload = new HashMap<>();
            requestPayload.put("queries", queries);
            requestPayload.put("limit", 1);
            requestPayload.put("searchFields", fields);
            // Require a meaningful match so weak NAME hits do not overwrite symbols.
            requestPayload.put("minMatchScore", 0.6);

            @SuppressWarnings("unchecked")
            Map<String, Object> response = restTemplate.postForObject(url, requestPayload, Map.class);
            if (response == null) {
                return new HashMap<>();
            }

            Map<?, ?> dataMap = response;
            if (response.containsKey("data") && response.get("data") instanceof Map) {
                dataMap = (Map<?, ?>) response.get("data");
            }

            Map<String, Map<String, String>> result = new HashMap<>();
            Object resultsObj = dataMap.get("results");
            if (resultsObj instanceof List) {
                for (Object res : (List<?>) resultsObj) {
                    if (!(res instanceof Map)) {
                        continue;
                    }
                    Map<?, ?> queryResult = (Map<?, ?>) res;
                    String query = (String) queryResult.get("query");
                    Object matchesObj = queryResult.get("matches");
                    if (!(matchesObj instanceof List) || ((List<?>) matchesObj).isEmpty()) {
                        continue;
                    }
                    Map<?, ?> match = (Map<?, ?>) ((List<?>) matchesObj).get(0);
                    Map<String, String> instrumentInfo = new HashMap<>();
                    String ticker = null;
                    if (match.get("ticker") != null && !((String) match.get("ticker")).trim().isEmpty()) {
                        ticker = (String) match.get("ticker");
                    } else if (match.get("nseSymbol") != null && !((String) match.get("nseSymbol")).trim().isEmpty()) {
                        ticker = (String) match.get("nseSymbol");
                    } else if (match.get("symbol") != null && !((String) match.get("symbol")).trim().isEmpty()) {
                        ticker = (String) match.get("symbol");
                    }
                    if (ticker != null) {
                        instrumentInfo.put("symbol", ticker.trim().toUpperCase());
                    }
                    if (match.get("companyName") != null && !((String) match.get("companyName")).trim().isEmpty()) {
                        instrumentInfo.put("description", (String) match.get("companyName"));
                    } else if (match.get("name") != null && !((String) match.get("name")).trim().isEmpty()) {
                        instrumentInfo.put("description", (String) match.get("name"));
                    }
                    if (query != null && !instrumentInfo.isEmpty()) {
                        result.put(query.trim().toUpperCase(), instrumentInfo);
                    }
                }
            }
            if (isL1CacheEnabled) {
                for (String q : queries) {
                    String upper = q.trim().toUpperCase();
                    if (!result.containsKey(upper)) {
                        missedQueryCache.put(new QueryCacheKey(fields, upper), Boolean.TRUE);
                    }
                }
            }
            return result;
        } catch (RestClientException e) {
            log.error("Failed to resolve queries: {}", queries, e);
            return new HashMap<>();
        }
    }
}
