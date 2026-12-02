package am.trade.api.client;

import lombok.extern.slf4j.Slf4j;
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
 */
@Component
@Slf4j
public class MutualFundNavClient {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {};
    private static final int MAX_BATCH = 200;
    private static final long CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(10);

    private final RestTemplate restTemplate;
    private final Map<String, MutualFundNavMark> markByIsin = new ConcurrentHashMap<>();
    private volatile long batchLoadedAt;

    @Value("${mf.catalog.api.url:}")
    private String catalogBaseUrl;

    public MutualFundNavClient() {
        this(createRestTemplate(800, 2500));
    }

    MutualFundNavClient(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    private static RestTemplate createRestTemplate(int connectMs, int readMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectMs);
        factory.setReadTimeout(readMs);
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
        boolean cacheFresh = batchLoadedAt > 0 && (now - batchLoadedAt) < CACHE_TTL_MS;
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
            return batch;
        }
        MutualFundNavMark searched = searchFirst(query);
        if (searched == null) {
            return batch;
        }
        // Keep caller's ISIN as map key / identity; adopt catalog name + NAV.
        MutualFundNavMark bridged = new MutualFundNavMark(
                key,
                searched.schemeName() != null ? searched.schemeName() : batch != null ? batch.schemeName() : null,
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
                    uri, HttpMethod.GET, new HttpEntity<>(acceptJson()), MAP_TYPE);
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
        for (Object raw : items) {
            if (!(raw instanceof Map<?, ?> row)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> item = (Map<String, Object>) row;
            Double nav = asDouble(item.get("nav"));
            if (nav == null || nav <= 0) {
                continue;
            }
            String isin = normalize(asString(item.get("isin")));
            String schemeName = asString(item.get("schemeName"));
            LocalDate navDate = parseIsoDate(asString(item.get("navDate")));
            Double previous = asDouble(item.get("previousNav"));
            if (previous == null) {
                previous = asDouble(item.get("prevNav"));
            }
            if (isin == null) {
                isin = "INF000000000";
            }
            return new MutualFundNavMark(isin, schemeName, nav, previous, navDate);
        }
        return null;
    }

    private static HttpHeaders acceptJson() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        return headers;
    }

    private Map<String, MutualFundNavMark> fetchAllChunks(List<String> isins) {
        Map<String, MutualFundNavMark> out = new HashMap<>();
        for (int i = 0; i < isins.size(); i += MAX_BATCH) {
            List<String> chunk = isins.subList(i, Math.min(i + MAX_BATCH, isins.size()));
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
            if (!(raw instanceof Map<?, ?> row)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> markMap = (Map<String, Object>) row;
            MutualFundNavMark mark = parseBatchMark(markMap);
            if (mark != null) {
                result.put(mark.isin(), mark);
            }
        }
        return result;
    }

    static MutualFundNavMark parseBatchMark(Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        Double nav = asDouble(body.get("nav"));
        if (nav == null || nav <= 0) {
            return null;
        }
        String isin = normalize(asString(body.get("isin")));
        if (isin == null || !isin.startsWith("INF")) {
            return null;
        }
        String schemeName = asString(body.get("schemeName"));
        LocalDate navDate = parseIsoDate(asString(body.get("navDate")));
        Double previous = asDouble(body.get("previousNav"));
        return new MutualFundNavMark(isin, schemeName, nav, previous, navDate);
    }

    static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    private static String trimSlash(String url) {
        if (url == null) {
            return null;
        }
        String t = url.trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() || "null".equalsIgnoreCase(s) ? null : s;
    }

    private static Double asDouble(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        String s = asString(value);
        if (s == null) {
            return null;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate parseIsoDate(String raw) {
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
