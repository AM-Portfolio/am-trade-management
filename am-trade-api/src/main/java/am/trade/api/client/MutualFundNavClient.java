package am.trade.api.client;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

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

    private final RestTemplate restTemplate;
    private final String catalogBaseUrl;
    private final int maxBatch;
    private final long cacheTtlMs;
    private final Map<String, MutualFundNavMark> markByIsin = new ConcurrentHashMap<>();
    private volatile long batchLoadedAt;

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
        long now = System.currentTimeMillis();
        boolean cacheFresh = batchLoadedAt > 0 && (now - batchLoadedAt) < cacheTtlMs;
        for (String key : keys) {
            MutualFundNavMark cached = markByIsin.get(key);
            if (cacheFresh && cached != null && cached.nav() > 0) {
                result.put(key, cached);
            } else {
                needFetch.add(key);
            }
        }
        if (!needFetch.isEmpty()) {
            Map<String, MutualFundNavMark> batch = fetchAllChunks(needFetch);
            for (Map.Entry<String, MutualFundNavMark> e : batch.entrySet()) {
                markByIsin.put(e.getKey(), e.getValue());
                result.put(e.getKey(), e.getValue());
            }
            batchLoadedAt = System.currentTimeMillis();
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
        MutualFundNavMark batch = getMarks(List.of(key)).get(key);
        if (batch != null && batch.nav() > 0) {
            return batch;
        }
        String query = SchemeMfDisplayNames.searchQueryFromBrokerDescription(brokerDescription);
        if (query == null || query.isBlank()) {
            return null;
        }
        MutualFundNavMark searched = searchFirst(query);
        if (searched == null || searched.nav() <= 0) {
            return null;
        }
        MutualFundNavMark bridged = new MutualFundNavMark(
                key,
                searched.schemeName(),
                searched.nav(),
                searched.previousNav(),
                searched.navDate());
        markByIsin.put(key, bridged);
        return bridged;
    }

    private MutualFundNavMark searchFirst(String query) {
        String base = trimSlash(catalogBaseUrl);
        if (base == null || base.isBlank() || query == null || query.isBlank()) {
            return null;
        }
        try {
            String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
            URI uri = URI.create(base + "/v1/mutual-fund/search?q=" + encoded + "&limit=5");
            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                    uri, HttpMethod.GET, new HttpEntity<>(jsonAcceptHeaders()), MAP_TYPE);
            return parseSearchFirst(response.getBody());
        } catch (Exception e) {
            log.warn("MF catalog search failed q={} err={}", query, e.getMessage());
            return null;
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

    private Map<String, MutualFundNavMark> fetchAllChunks(List<String> isins) {
        Map<String, MutualFundNavMark> out = new HashMap<>();
        for (int i = 0; i < isins.size(); i += maxBatch) {
            List<String> chunk = isins.subList(i, Math.min(i + maxBatch, isins.size()));
            out.putAll(fetchBatch(chunk));
        }
        return out;
    }

    private Map<String, MutualFundNavMark> fetchBatch(List<String> isins) {
        String base = trimSlash(catalogBaseUrl);
        if (base == null || base.isBlank()) {
            return Map.of();
        }
        try {
            URI uri = URI.create(base + "/v1/mutual-fund/nav/batch");
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setAccept(List.of(MediaType.APPLICATION_JSON));
            Map<String, Object> body = Map.of("isins", isins);
            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                    uri, HttpMethod.POST, new HttpEntity<>(body, headers), MAP_TYPE);
            return parseBatchResponse(response.getBody());
        } catch (Exception e) {
            log.warn("MF catalog nav batch failed count={} err={}", isins.size(), e.getMessage());
            return Map.of();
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
