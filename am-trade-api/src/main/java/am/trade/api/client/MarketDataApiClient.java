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
import org.springframework.boot.web.client.RestTemplateBuilder;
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
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final java.time.ZoneId MARKET_ZONE = NseMarketCalendar.MARKET_ZONE;
    private static final Duration MAX_FUTURE_QUOTE_SKEW = Duration.ofMinutes(5);

    private final MarketDataApiConfig config;
    private final RestTemplate restTemplate;
    private final String jwtSecret;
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

    @Value("${am.trade.market-data.nse-holidays:}")
    private String nseHolidaysCsv = "";

    private Clock clock = Clock.systemUTC();

    private final long quoteTtlSeconds;
    private final com.github.benmanes.caffeine.cache.LoadingCache<String, Double> localCache;
    private final com.github.benmanes.caffeine.cache.Cache<String, CachedQuote> quoteCache;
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
            @Value("${am.trade.market-data.read-timeout-seconds:5}") long readTimeoutSeconds) {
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
            var shared = shareInFlight(quoteRequests, request,
                    () -> fetchQuotesFromApi(request.symbols(), request.refresh()));
            Instant nowInstant = clock.instant();
            ZonedDateTime fetchedAtIst = nowInstant.atZone(MARKET_ZONE);
            shared.forEach((symbol, quote) -> {
                if (quote == null) return;
                MarketDataResponse copy = copyQuote(quote);
                result.put(symbol, copy);
                if (useQuoteCache && quote.getLastPrice() != null
                        && isQuoteFresh(copy, fetchedAtIst, holidays)) {
                    quoteCache.put(symbol, new CachedQuote(copyQuote(copy), nowInstant));
                }
            });
            if (useQuoteCache) {
                for (String symbol : stableSymbols) {
                    MarketDataResponse quote = shared.get(symbol);
                    if (quote == null || quote.getLastPrice() == null) {
                        missedQuoteCache.put(symbol, nowInstant);
                    }
                }
            }
        }
        return result;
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
                quote.getTimestamp());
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
        Map<String, MarketDataResponse> quotes = new HashMap<>();
        String symbolsParam = String.join(",", missingSymbols);
        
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
        JsonNode candles = series.isArray() ? series : series.has("candles") ? series.get("candles") : series.get("data");
        if (candles == null || !candles.isArray()) {
            return null;
        }
        for (int i = candles.size() - 1; i >= 0; i--) {
            JsonNode bar = candles.get(i);
            Double close = readClose(bar);
            if (close != null && close > 0) {
                LocalDate barDate = readBarDate(bar);
                if (barDate == null || !barDate.isAfter(asOf)) {
                    return close;
                }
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
            if (bar.has("date")) {
                return java.time.LocalDate.parse(bar.get("date").asText().substring(0, 10));
            }
            if (bar.has("timestamp")) {
                String ts = bar.get("timestamp").asText();
                if (ts.length() >= 10) {
                    return java.time.LocalDate.parse(ts.substring(0, 10));
                }
            }
            if (bar.isArray() && bar.size() > 0 && bar.get(0).isTextual()) {
                String ts = bar.get(0).asText();
                if (ts.length() >= 10) {
                    return java.time.LocalDate.parse(ts.substring(0, 10));
                }
            }
        } catch (Exception ignored) {
            return null;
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
