package am.trade.api.client;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import am.trade.common.util.SchemeMfDisplayNames;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Scheme EOD NAV from am-parser {@code POST /v1/mutual-fund/nav/batch}.
 * Fail-open: empty map when URL unset or catalog unavailable.
 * Batch size / cache TTL / timeouts come from {@code mf.catalog.*} config (env/Vault).
 */
@Component
@Slf4j
public class MutualFundNavClient {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {};
    private static final long NEGATIVE_CACHE_MAX_TTL_MS = TimeUnit.MINUTES.toMillis(2);
    private static final int SEARCH_CONCURRENCY = 4;
    private final AtomicInteger searchThreadSeq = new AtomicInteger(1);
    private final Object executorLock = new Object();
    private volatile Executor searchExecutor;
    private volatile ExecutorService fallbackSearchExecutor;

    @Autowired(required = false)
    @Qualifier("mfCatalogSearchExecutor")
    public void setSearchExecutor(Executor searchExecutor) {
        this.searchExecutor = searchExecutor;
    }

    private Executor getSearchExecutor() {
        Executor configured = this.searchExecutor;
        if (configured != null) {
            return configured;
        }
        ExecutorService existing = this.fallbackSearchExecutor;
        if (existing != null && !existing.isShutdown()) {
            return existing;
        }
        synchronized (executorLock) {
            if (fallbackSearchExecutor == null || fallbackSearchExecutor.isShutdown()) {
                fallbackSearchExecutor = Executors.newFixedThreadPool(
                        SEARCH_CONCURRENCY,
                        r -> {
                            Thread t = new Thread(r, "mf-nav-search-" + searchThreadSeq.getAndIncrement());
                            t.setDaemon(true);
                            return t;
                        });
            }
            return fallbackSearchExecutor;
        }
    }

    @PreDestroy
    void shutdownFallbackExecutor() {
        ExecutorService pool = this.fallbackSearchExecutor;
        if (pool != null) {
            pool.shutdown();
        }
    }

    private record BatchFetchResult(Map<String, MutualFundNavMark> marks, boolean succeeded) {}
    private record SearchFetchResult(MutualFundNavMark mark, boolean succeeded) {}

    private final RestTemplate restTemplate;
    private final String catalogBaseUrl;
    private final int maxBatch;
    private final long cacheTtlMs;
    private final Cache<String, MutualFundNavMark> markByIsin;
    private final Cache<String, Boolean> missedBatchIsins;
    private final Cache<String, MutualFundNavMark> searchHitByQuery;
    private final Cache<String, Boolean> missedSearchQueries;
    private final ConcurrentHashMap<List<String>, CompletableFuture<BatchFetchResult>> inFlightBatches =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<SearchFetchResult>> inFlightSearches =
            new ConcurrentHashMap<>();

    @Autowired
    public MutualFundNavClient(
            @Value("${mf.catalog.api.url:}") String catalogBaseUrl,
            @Value("${mf.catalog.batch-size:200}") int maxBatch,
            @Value("${mf.catalog.cache-ttl-minutes:10}") int cacheTtlMinutes,
            @Value("${mf.catalog.connect-timeout-ms:800}") int connectTimeoutMs,
            @Value("${mf.catalog.read-timeout-ms:2500}") int readTimeoutMs) {
        this(createRestTemplate(connectTimeoutMs, readTimeoutMs),
                catalogBaseUrl,
                maxBatch,
                cacheTtlMinutes);
    }

    /** Test entry point (defaults match application-common.yml). */
    MutualFundNavClient(RestTemplate restTemplate) {
        this(restTemplate, "", 200, 10);
    }

    MutualFundNavClient(
            RestTemplate restTemplate,
            String catalogBaseUrl,
            int maxBatch,
            int cacheTtlMinutes) {
        this.restTemplate = restTemplate;
        this.catalogBaseUrl = catalogBaseUrl != null ? catalogBaseUrl : "";
        this.maxBatch = maxBatch > 0 ? maxBatch : 200;
        int ttlMinutes = cacheTtlMinutes > 0 ? cacheTtlMinutes : 10;
        this.cacheTtlMs = TimeUnit.MINUTES.toMillis(ttlMinutes);
        long negativeTtlMs = Math.min(this.cacheTtlMs, NEGATIVE_CACHE_MAX_TTL_MS);
        this.markByIsin = Caffeine.newBuilder()
                .expireAfterWrite(this.cacheTtlMs, TimeUnit.MILLISECONDS)
                .maximumSize(10_000)
                .build();
        this.missedBatchIsins = Caffeine.newBuilder()
                .expireAfterWrite(negativeTtlMs, TimeUnit.MILLISECONDS)
                .maximumSize(10_000)
                .build();
        this.searchHitByQuery = Caffeine.newBuilder()
                .expireAfterWrite(this.cacheTtlMs, TimeUnit.MILLISECONDS)
                .maximumSize(10_000)
                .build();
        this.missedSearchQueries = Caffeine.newBuilder()
                .expireAfterWrite(negativeTtlMs, TimeUnit.MILLISECONDS)
                .maximumSize(10_000)
                .build();
    }

    private static RestTemplate createRestTemplate(int connectMs, int readMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Math.max(connectMs, 1));
        factory.setReadTimeout(Math.max(readMs, 1));
        return new RestTemplate(factory);
    }

    public Map<String, MutualFundNavMark> getMarks(Collection<String> isins) {
        if (isins == null || isins.isEmpty()) {
            return Map.of();
        }
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (String raw : isins) {
            String key = normalize(raw);
            if (key != null && key.startsWith("INF")) {
                keys.add(key);
            }
        }
        if (keys.isEmpty()) {
            return Map.of();
        }

        Map<String, MutualFundNavMark> result = new HashMap<>();
        List<String> needFetch = new ArrayList<>();
        for (String key : keys) {
            MutualFundNavMark cached = markByIsin.getIfPresent(key);
            if (cached != null && cached.nav() > 0) {
                result.put(key, cached);
            } else if (missedBatchIsins.getIfPresent(key) == null) {
                needFetch.add(key);
            }
        }
        if (!needFetch.isEmpty()) {
            String base = trimSlash(catalogBaseUrl);
            if (base == null || base.isBlank()) {
                return result;
            }
            BatchFetchResult batchResult = fetchAllChunks(needFetch);
            for (Map.Entry<String, MutualFundNavMark> e : batchResult.marks().entrySet()) {
                markByIsin.put(e.getKey(), e.getValue());
                result.put(e.getKey(), e.getValue());
            }
            if (batchResult.succeeded()) {
                for (String requested : needFetch) {
                    if (!batchResult.marks().containsKey(requested)) {
                        missedBatchIsins.put(requested, Boolean.TRUE);
                    }
                }
            }
        }
        return result;
    }

    /**
     * Batch-resolve marks for all ISINs in a single pass: one chunked batch lookup,
     * followed by bounded-parallel deduplicated catalog search for batch misses.
     */
    public Map<String, MutualFundNavMark> resolveMarks(Map<String, String> isinToBrokerDescription) {
        if (isinToBrokerDescription == null || isinToBrokerDescription.isEmpty()) {
            return Map.of();
        }
        Map<String, String> normalizedInputs = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : isinToBrokerDescription.entrySet()) {
            String key = normalize(entry.getKey());
            if (key != null && key.startsWith("INF")) {
                normalizedInputs.putIfAbsent(key, entry.getValue());
            }
        }
        if (normalizedInputs.isEmpty()) {
            return Map.of();
        }

        Map<String, MutualFundNavMark> result = new HashMap<>(getMarks(normalizedInputs.keySet()));
        String base = trimSlash(catalogBaseUrl);
        if (base == null || base.isBlank()) {
            return result;
        }

        Map<String, List<String>> isinsByQuery = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : normalizedInputs.entrySet()) {
            String key = entry.getKey();
            MutualFundNavMark existing = result.get(key);
            if (existing != null && existing.nav() > 0) {
                continue;
            }
            String query = SchemeMfDisplayNames.searchQueryFromBrokerDescription(entry.getValue());
            if (query == null || query.isBlank()) {
                continue;
            }
            MutualFundNavMark hit = searchHitByQuery.getIfPresent(query);
            if (hit != null && hit.nav() > 0) {
                MutualFundNavMark bridged = bridgeMark(key, hit);
                markByIsin.put(key, bridged);
                result.put(key, bridged);
                continue;
            }
            if (missedSearchQueries.getIfPresent(query) != null) {
                continue;
            }
            isinsByQuery.computeIfAbsent(query, ignored -> new ArrayList<>()).add(key);
        }

        if (isinsByQuery.isEmpty()) {
            return result;
        }

        Map<String, MutualFundNavMark> queryResults = executeSearchQueries(isinsByQuery.keySet());
        for (Map.Entry<String, List<String>> entry : isinsByQuery.entrySet()) {
            MutualFundNavMark searched = queryResults.get(entry.getKey());
            if (searched == null || searched.nav() <= 0) {
                continue;
            }
            for (String key : entry.getValue()) {
                MutualFundNavMark bridged = bridgeMark(key, searched);
                markByIsin.put(key, bridged);
                result.put(key, bridged);
            }
        }
        return result;
    }

    /**
     * Batch by ISIN first; on miss, search catalog by cleaned broker fund name and
     * re-key the mark under the trade's original ISIN (name + NAV for display).
     */
    public MutualFundNavMark resolveMark(String isin, String brokerDescription) {
        String key = normalize(isin);
        if (key == null || !key.startsWith("INF")) {
            return null;
        }
        Map<String, String> single = new LinkedHashMap<>();
        single.put(key, brokerDescription);
        return resolveMarks(single).get(key);
    }

    private Map<String, MutualFundNavMark> executeSearchQueries(Collection<String> queries) {
        if (queries.size() == 1) {
            String query = queries.iterator().next();
            MutualFundNavMark mark = resolveSearchQuery(query);
            return mark != null ? Map.of(query, mark) : Map.of();
        }
        Map<String, CompletableFuture<MutualFundNavMark>> futures = new LinkedHashMap<>();
        for (String query : queries) {
            futures.put(query, CompletableFuture.supplyAsync(() -> resolveSearchQuery(query), getSearchExecutor()));
        }
        Map<String, MutualFundNavMark> results = new HashMap<>();
        for (Map.Entry<String, CompletableFuture<MutualFundNavMark>> entry : futures.entrySet()) {
            MutualFundNavMark mark = entry.getValue().join();
            if (mark != null && mark.nav() > 0) {
                results.put(entry.getKey(), mark);
            }
        }
        return results;
    }

    private MutualFundNavMark resolveSearchQuery(String query) {
        MutualFundNavMark cached = searchHitByQuery.getIfPresent(query);
        if (cached != null && cached.nav() > 0) {
            return cached;
        }
        if (missedSearchQueries.getIfPresent(query) != null) {
            return null;
        }
        SearchFetchResult res = shareInFlight(inFlightSearches, query, () -> searchFirst(query));
        if (res.mark() != null && res.mark().nav() > 0) {
            searchHitByQuery.put(query, res.mark());
            return res.mark();
        }
        if (res.succeeded()) {
            missedSearchQueries.put(query, Boolean.TRUE);
        }
        return null;
    }

    private static MutualFundNavMark bridgeMark(String isin, MutualFundNavMark source) {
        return new MutualFundNavMark(
                isin,
                source.schemeName(),
                source.nav(),
                source.previousNav(),
                source.navDate());
    }

    private SearchFetchResult searchFirst(String query) {
        String base = trimSlash(catalogBaseUrl);
        if (base == null || base.isBlank() || query == null || query.isBlank()) {
            return new SearchFetchResult(null, false);
        }
        try {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
            URI uri = URI.create(base + "/v1/mutual-fund/search?q=" + encoded + "&limit=5");
            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                    uri, HttpMethod.GET, new HttpEntity<>(jsonAcceptHeaders()), MAP_TYPE);
            return new SearchFetchResult(parseSearchFirst(response.getBody()), true);
        } catch (Exception e) {
            log.warn("MF catalog search failed q={} err={}", query, e.getMessage());
            return new SearchFetchResult(null, false);
        }
    }

    static MutualFundNavMark parseSearchFirst(Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        Object rawItems = body.get("items");
        if (!(rawItems instanceof List<?> items) || items.isEmpty()) {
            return null;
        }
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> markMap = (Map<String, Object>) rawMap;
            String isin = stringVal(markMap.get("isin"));
            String schemeName = stringVal(markMap.get("schemeName"));
            Double nav = doubleVal(markMap.get("nav"));
            if (nav == null || nav <= 0) {
                continue;
            }
            Double previous = doubleVal(markMap.get("previousNav"));
            LocalDate navDate = parseDate(stringVal(markMap.get("navDate")));
            return new MutualFundNavMark(isin, schemeName, nav, previous, navDate);
        }
        return null;
    }

    private static HttpHeaders jsonAcceptHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        return headers;
    }

    private BatchFetchResult fetchAllChunks(List<String> isins) {
        Map<String, MutualFundNavMark> out = new HashMap<>();
        boolean allSucceeded = true;
        List<String> sorted = isins.stream().distinct().sorted().toList();
        for (int i = 0; i < sorted.size(); i += maxBatch) {
            List<String> chunk = List.copyOf(sorted.subList(i, Math.min(i + maxBatch, sorted.size())));
            BatchFetchResult chunkRes = shareInFlight(inFlightBatches, chunk, () -> fetchBatch(chunk));
            out.putAll(chunkRes.marks());
            if (!chunkRes.succeeded()) {
                allSucceeded = false;
            }
        }
        return new BatchFetchResult(out, allSucceeded);
    }

    private BatchFetchResult fetchBatch(List<String> isins) {
        String base = trimSlash(catalogBaseUrl);
        if (base == null || base.isBlank()) {
            return new BatchFetchResult(Map.of(), false);
        }
        try {
            URI uri = URI.create(base + "/v1/mutual-fund/nav/batch");
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setAccept(List.of(MediaType.APPLICATION_JSON));
            Map<String, Object> body = Map.of("isins", isins);
            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                    uri, HttpMethod.POST, new HttpEntity<>(body, headers), MAP_TYPE);
            return new BatchFetchResult(parseBatchResponse(response.getBody()), true);
        } catch (Exception e) {
            log.warn("MF catalog nav batch failed count={} err={}", isins.size(), e.getMessage());
            return new BatchFetchResult(Map.of(), false);
        }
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

    static Map<String, MutualFundNavMark> parseBatchResponse(Map<String, Object> body) {
        Map<String, MutualFundNavMark> result = new HashMap<>();
        if (body == null || body.isEmpty()) {
            return result;
        }
        Object rawMarks = body.get("marks");
        if (!(rawMarks instanceof List<?> marks)) {
            return result;
        }
        for (Object raw : marks) {
            if (!(raw instanceof Map<?, ?> rawMap)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> markMap = (Map<String, Object>) rawMap;
            MutualFundNavMark mark = parseBatchMark(markMap);
            if (mark != null && mark.isin() != null) {
                result.put(mark.isin().toUpperCase(Locale.ROOT), mark);
            }
        }
        return result;
    }

    static MutualFundNavMark parseBatchMark(Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        String isin = stringVal(body.get("isin"));
        if (isin == null || !isin.toUpperCase(Locale.ROOT).startsWith("INF")) {
            return null;
        }
        Double nav = doubleVal(body.get("nav"));
        if (nav == null || nav <= 0) {
            return null;
        }
        String schemeName = stringVal(body.get("schemeName"));
        Double previous = doubleVal(body.get("previousNav"));
        LocalDate navDate = parseDate(stringVal(body.get("navDate")));
        return new MutualFundNavMark(isin, schemeName, nav, previous, navDate);
    }

    private static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    private static String trimSlash(String base) {
        if (base == null || base.isBlank()) {
            return null;
        }
        String t = base.trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t.isEmpty() ? null : t;
    }

    private static String stringVal(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() || "null".equalsIgnoreCase(s) ? null : s;
    }

    private static Double doubleVal(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim(), DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
