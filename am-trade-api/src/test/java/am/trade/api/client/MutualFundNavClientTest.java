package am.trade.api.client;

import org.junit.jupiter.api.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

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
        org.mockito.Mockito.verifyNoMoreInteractions(restTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveMarks_ignoresUnrequestedRegularIdcwNavForDirectGrowth() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        MutualFundNavClient client = new MutualFundNavClient(restTemplate, "https://mf-catalog.local", 200, 10);
        when(restTemplate.exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/nav/batch")),
                eq(HttpMethod.POST), any(HttpEntity.class), any(ParameterizedTypeReference.class)))
                .thenReturn(ResponseEntity.ok(Map.of("marks", List.of(Map.of(
                        "isin", "INF879O01324", "schemeName", "Parag Parikh Flexi Cap Regular IDCW",
                        "nav", 88.1102)))));

        assertTrue(client.resolveMarks(Map.of(
                "INF879O01027", "Parag Parikh Flexi Cap Direct Growth")).isEmpty());
        verify(restTemplate).exchange(eq(URI.create("https://mf-catalog.local/v1/mutual-fund/nav/batch")),
                eq(HttpMethod.POST), any(HttpEntity.class), any(ParameterizedTypeReference.class));
        org.mockito.Mockito.verifyNoMoreInteractions(restTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveMarks_sharesConcurrentBatchAndRetriesAfterFailureWithNormalizedKeys() throws Exception {
        RestTemplate restTemplate = mock(RestTemplate.class);
        MutualFundNavClient client = new MutualFundNavClient(restTemplate, "https://mf-catalog.local", 200, 10);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Map<String, Object> successBody = Map.of(
                "marks", List.of(Map.of(
                        "isin", "INF247L01999",
                        "schemeName", "Motilal Oswal Large and Midcap Fund",
                        "nav", 45.0,
                        "previousNav", 44.5,
                        "navDate", "2026-12-04")));
        when(restTemplate.exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/nav/batch")),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class)))
                .thenThrow(new RestClientException("500 upstream"))
                .thenAnswer(inv -> {
                    entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    return ResponseEntity.ok(successBody);
                });

        // Failed request must neither poison negative cache nor wedge inFlightBatches:
        assertTrue(client.getMarks(List.of("INF247L01999")).isEmpty());

        // Concurrent callers share one HTTP batch call after recovery:
        var first = new FutureTask<>(() -> client.getMarks(List.of(" inf247l01999 ")));
        var second = new FutureTask<>(() -> client.getMarks(List.of("INF247L01999")));
        new Thread(first).start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        new Thread(second).start();
        Thread.sleep(25);
        release.countDown();

        assertEquals(45.0, first.get(5, TimeUnit.SECONDS).get("INF247L01999").nav(), 1e-6);
        assertEquals(45.0, second.get(5, TimeUnit.SECONDS).get("INF247L01999").nav(), 1e-6);
        // Normalized cache hit serves without extra HTTP calls:
        assertEquals(45.0, client.getMarks(List.of("inf247l01999")).get("INF247L01999").nav(), 1e-6);
        verify(restTemplate, times(2)).exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/nav/batch")),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void catalogFailureUsesOnlyVerifiedLastKnownNavAndKeepsItsDate() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        MutualFundNavClient client = new MutualFundNavClient(restTemplate, "https://mf-catalog.local", 200, 10);
        String isin = "INF247L01999";
        when(restTemplate.exchange(any(URI.class), eq(HttpMethod.POST),
                any(HttpEntity.class), any(ParameterizedTypeReference.class)))
                .thenReturn(ResponseEntity.ok(Map.of("marks", List.of(Map.of(
                        "isin", isin, "nav", 42.5, "navDate", "2026-12-04")))))
                .thenThrow(new RestClientException("catalog unavailable"));

        assertTrue(!client.getMarks(List.of(isin)).get(isin).lastKnown());
        var freshCache = (com.github.benmanes.caffeine.cache.Cache<?, ?>)
                org.springframework.test.util.ReflectionTestUtils.getField(client, "markByIsin");
        freshCache.invalidateAll();

        var fallback = client.getMarks(List.of(isin, "INF000000001"));
        assertEquals(1, fallback.size());
        assertEquals(LocalDate.of(2026, 12, 4), fallback.get(isin).navDate());
        assertEquals(42.5, fallback.get(isin).nav(), 1e-6);
        assertTrue(fallback.get(isin).lastKnown());
        verify(restTemplate, times(2)).exchange(any(URI.class), eq(HttpMethod.POST),
                any(HttpEntity.class), any(ParameterizedTypeReference.class));
        org.mockito.Mockito.verifyNoMoreInteractions(restTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveMarks_warmHitLatencyRegressionUnderPartialProviderResponses() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        MutualFundNavClient client = new MutualFundNavClient(restTemplate, "https://mf-catalog.local", 200, 10);

        List<Map<String, Object>> marks = new java.util.ArrayList<>();
        Map<String, String> inputs = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) {
            String isin = String.format("INF100A01%03d", i);
            inputs.put(isin, "Fund " + i + " Direct Growth");
            if (i < 32) {
                marks.add(Map.of("isin", isin, "schemeName", "Fund " + i, "nav", 50.0 + i, "navDate", "2026-12-04"));
            }
        }
        when(restTemplate.exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/nav/batch")),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class)))
                .thenReturn(ResponseEntity.ok(Map.of("marks", marks)));
        Map<String, MutualFundNavMark> cold = client.resolveMarks(inputs);
        assertEquals(32, cold.size());

        // Verify warm L1 hit (including negative-cached misses) completes rapidly across 20 runs with zero extra I/O:
        long[] durationsNs = new long[20];
        for (int run = 0; run < durationsNs.length; run++) {
            long start = System.nanoTime();
            assertEquals(32, client.resolveMarks(inputs).size());
            durationsNs[run] = System.nanoTime() - start;
        }
        java.util.Arrays.sort(durationsNs);
        long p95Ms = TimeUnit.NANOSECONDS.toMillis(durationsNs[18]);
        assertTrue(p95Ms < 50, "Expected warm L1 resolveMarks p95 < 50ms, was " + p95Ms + "ms");
        verify(restTemplate, times(1)).exchange(
                eq(URI.create("https://mf-catalog.local/v1/mutual-fund/nav/batch")),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class));
    }
}
