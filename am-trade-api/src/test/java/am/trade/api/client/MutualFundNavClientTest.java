package am.trade.api.client;

import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MutualFundNavClientTest {

    @Test
    void parseBatchResponse_extractsMarks() {
        Map<String, Object> body = Map.of(
                "marks", List.of(
                        Map.of(
                                "isin", "INF247L01999",
                                "schemeName", "Motilal Oswal Large and Midcap Fund",
                                "nav", 40.6665,
                                "previousNav", 40.513,
                                "navDate", "2026-11-27"),
                        Map.of(
                                "isin", "INE002A01018",
                                "schemeName", "Not MF",
                                "nav", 100.0)));

        Map<String, MutualFundNavMark> marks = MutualFundNavClient.parseBatchResponse(body);
        assertEquals(1, marks.size());
        MutualFundNavMark mark = marks.get("INF247L01999");
        assertNotNull(mark);
        assertTrue(mark.schemeName().contains("Motilal"));
        assertEquals(40.6665, mark.nav(), 1e-6);
        assertEquals(40.513, mark.previousNav(), 1e-6);
        assertEquals(LocalDate.of(2026, 11, 27), mark.navDate());
    }

    @Test
    void parseBatchMark_rejectsMissingNav() {
        assertNull(MutualFundNavClient.parseBatchMark(Map.of(
                "isin", "INF247L01999",
                "schemeName", "Example")));
    }

    @Test
    void parseBatchResponse_nullSafe() {
        assertTrue(MutualFundNavClient.parseBatchResponse(null).isEmpty());
        assertTrue(MutualFundNavClient.parseBatchResponse(Map.of()).isEmpty());
    }

    @Test
    void parseSearchFirst_takesFirstPricedItem() {
        Map<String, Object> body = Map.of(
                "items", List.of(
                        Map.of(
                                "isin", "INF206A01022",
                                "schemeName", "QUANT SMALL CAP FUND REGULAR PLAN",
                                "nav", 221.7667,
                                "navDate", "2026-11-26")));
        MutualFundNavMark mark = MutualFundNavClient.parseSearchFirst(body);
        assertNotNull(mark);
        assertTrue(mark.schemeName().toUpperCase().contains("QUANT SMALL CAP"));
        assertEquals(221.7667, mark.nav(), 1e-4);
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveMarks_batchesAllIsinsAndNegativeCachesMisses() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        MutualFundNavClient client = new MutualFundNavClient(restTemplate, "https://mf-catalog.local", 200, 10);

        Map<String, Object> batchBody = Map.of(
                "marks", List.of(
                        Map.of(
                                "isin", "INF247L01999",
                                "schemeName", "Motilal Oswal Large and Midcap Fund",
                                "nav", 42.5,
                                "previousNav", 42.0,
                                "navDate", "2026-12-04")));
        when(restTemplate.exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/nav/batch")),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class)))
                .thenReturn(ResponseEntity.ok(batchBody));

        when(restTemplate.exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/search?q=Missing+Fund&limit=5")),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class)))
                .thenReturn(ResponseEntity.ok(Map.of("items", List.of())));

        Map<String, String> inputs = new LinkedHashMap<>();
        inputs.put("INF247L01999", "Motilal Oswal Fund");
        inputs.put("INF000000001", "Missing Fund Direct Growth");

        Map<String, MutualFundNavMark> first = client.resolveMarks(inputs);
        assertEquals(1, first.size());
        assertEquals(42.5, first.get("INF247L01999").nav(), 1e-6);
        assertNull(first.get("INF000000001"));

        Map<String, MutualFundNavMark> second = client.resolveMarks(inputs);
        assertEquals(1, second.size());
        verify(restTemplate, times(1)).exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/nav/batch")),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class));
        verify(restTemplate, times(1)).exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/search?q=Missing+Fund&limit=5")),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveMarks_bridgesSearchHitAndSkipsRepeatSearchForSharedQuery() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        MutualFundNavClient client = new MutualFundNavClient(restTemplate, "https://mf-catalog.local", 200, 10);

        when(restTemplate.exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/nav/batch")),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class)))
                .thenReturn(ResponseEntity.ok(Map.of("marks", List.of())));

        when(restTemplate.exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/search?q=Quant+Small+Cap+Fund&limit=5")),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class)))
                .thenReturn(ResponseEntity.ok(Map.of(
                        "items", List.of(Map.of(
                                "isin", "INF966L01689",
                                "schemeName", "Quant Small Cap Fund Direct Plan",
                                "nav", 250.25,
                                "navDate", "2026-12-04")))));

        Map<String, String> inputs = new LinkedHashMap<>();
        inputs.put("INF206A01022", "Quant Small Cap Fund Regular Plan Growth");
        inputs.put("INF206A01023", "Quant Small Cap Fund Direct Plan Growth");

        Map<String, MutualFundNavMark> resolved = client.resolveMarks(inputs);
        assertEquals(2, resolved.size());
        assertEquals(250.25, resolved.get("INF206A01022").nav(), 1e-6);
        assertEquals(250.25, resolved.get("INF206A01023").nav(), 1e-6);
        verify(restTemplate, times(1)).exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/search?q=Quant+Small+Cap+Fund&limit=5")),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class));
    }
}
