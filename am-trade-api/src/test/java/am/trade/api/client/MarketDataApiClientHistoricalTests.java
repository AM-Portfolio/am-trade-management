package am.trade.api.client;

import am.trade.api.config.MarketDataApiConfig;
import am.trade.exceptions.MarketDataUnavailableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.web.client.MockServerRestTemplateCustomizer;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class MarketDataApiClientHistoricalTests {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sharesConcurrentLookupsAndFetchesAgainAfterCompletion(boolean historical) throws Exception {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20, 5);
        var server = customizer.getServer();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var path = historical ? "/v1/market-data/historical-data" : "/v1/market-data/ohlc";
        var body = historical
                ? "{\"data\":{\"TCS\":{\"candles\":[[\"2026-04-13\",1,1,1,12]]}}}"
                : "{\"data\":{\"TCS\":{\"lastPrice\":110,\"previousClose\":100}}}";
        var response = withSuccess(body, MediaType.APPLICATION_JSON);
        server.expect(requestTo(path)).andRespond(request -> {
            entered.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(e);
            }
            return response.createResponse(request);
        });
        server.expect(requestTo(path)).andRespond(response);

        Supplier<Map<String, ?>> lookup = historical
                ? () -> client.getClosesOnOrBefore(List.of("TCS"), LocalDate.of(2026, 4, 13))
                : () -> client.getQuotes(List.of("TCS"));
        var first = new FutureTask<>(lookup::get);
        var second = new FutureTask<>(lookup::get);
        new Thread(first).start();
        var follower = new Thread(second);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            follower.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (follower.getState() != Thread.State.WAITING && !second.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertEquals(Thread.State.WAITING, follower.getState());
        } finally {
            release.countDown();
        }
        var result = first.get(5, TimeUnit.SECONDS);
        assertTrue(result.containsKey("TCS"));
        assertEquals(result, second.get(5, TimeUnit.SECONDS));
        assertEquals(result, lookup.get());
        server.verify();
    }

    @Test
    void usesMarketDataCacheByDefaultAndKeepsTheProviderRefreshOverride() {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20, 5);
        var server = customizer.getServer();
        String quote = """
                {"data":{"NSE:TCS":{"lastPrice":110.0,"previousClose":100.0}}}
                """;
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andExpect(jsonPath("$.refresh").value(false))
                .andRespond(withSuccess(quote, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andExpect(jsonPath("$.refresh").value(true))
                .andRespond(withSuccess(quote, MediaType.APPLICATION_JSON));

        var cachedQuote = client.getQuotes(List.of("TCS")).get("TCS");
        assertEquals(110.0, cachedQuote.getLastPrice());
        assertEquals(100.0, cachedQuote.getPreviousClose());
        ReflectionTestUtils.setField(client, "forceQuoteRefresh", true);
        assertEquals(cachedQuote, client.getQuotes(List.of("TCS")).get("TCS"));
        server.verify();
    }

    @Test
    void limitsBatchSizeAndKeepsSuccessfulSymbolsWhenAnotherChunkFails() {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20, 5);
        var server = customizer.getServer();
        String path = "/v1/market-data/historical-data";
        List<String> symbols = IntStream.rangeClosed(1, 21).mapToObj(i -> "SYMBOL" + i).toList();

        server.expect(requestTo(path))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.symbols").value(String.join(",", symbols.subList(0, 20))))
                .andExpect(jsonPath("$.from").value("2026-04-06"))
                .andExpect(jsonPath("$.to").value("2026-04-13"))
                .andRespond(withSuccess("""
                        {"data":{"NSE:SYMBOL1":{"candles":[
                            ["2026-04-10",1,1,1,10],
                            ["2026-04-13",1,1,1,12],
                            ["2026-04-14",1,1,1,15]
                        ]},"SYMBOL2":{"data":[{"date":"2026-04-10","close":20}]}}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(path))
                .andExpect(jsonPath("$.symbols").value("SYMBOL21"))
                .andRespond(withServerError());

        assertEquals(Map.of("SYMBOL1", 12.0, "SYMBOL2", 20.0),
                client.getClosesOnOrBefore(symbols, LocalDate.of(2026, 4, 13)));
        server.verify();
    }

    @Test
    void cachesIsinQueryAndPastHistoricalLookupsWhenL1CacheEnabled() {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20, 5);
        ReflectionTestUtils.setField(client, "isL1CacheEnabled", true);
        var server = customizer.getServer();

        server.expect(requestTo("/v1/securities/batch-search"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.searchFields[0]").value("ISIN"))
                .andRespond(withSuccess("""
                        {"data":{"results":[{"query":"INE002A01018","matches":[{"ticker":"RELIANCE","companyName":"Reliance Industries"}]}]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/securities/batch-search"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.searchFields[0]").value("SYMBOL"))
                .andRespond(withSuccess("""
                        {"data":{"results":[{"query":"RELIANCE","matches":[{"ticker":"RELIANCE","companyName":"Reliance Industries"}]}]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/historical-data"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"data":{"RELIANCE":{"candles":[["2026-04-13",1,1,1,2800]]}}}
                        """, MediaType.APPLICATION_JSON));

        var isinFirst = client.resolveTickersByIsins(List.of("INE002A01018"));
        var isinSecond = client.resolveTickersByIsins(List.of("INE002A01018"));
        assertEquals("RELIANCE", isinFirst.get("INE002A01018").get("symbol"));
        assertEquals(isinFirst, isinSecond);

        var queryFirst = client.resolveTickersByQueries(List.of("RELIANCE"), List.of("SYMBOL", "COMPANY_NAME"));
        var querySecond = client.resolveTickersByQueries(List.of("RELIANCE"), List.of("SYMBOL", "COMPANY_NAME"));
        assertEquals("RELIANCE", queryFirst.get("RELIANCE").get("symbol"));
        assertEquals(queryFirst, querySecond);

        LocalDate past = LocalDate.of(2026, 4, 13);
        assertEquals(Map.of("RELIANCE", 2800.0), client.getClosesOnOrBefore(List.of("RELIANCE"), past));
        assertEquals(Map.of("RELIANCE", 2800.0), client.getClosesOnOrBefore(List.of("RELIANCE"), past));
        server.verify();
    }

    @Test
    void negativeCachesEmptyResponsesWithoutMaskingServerErrors() {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20, 5);
        ReflectionTestUtils.setField(client, "isL1CacheEnabled", true);
        var server = customizer.getServer();

        server.expect(requestTo("/v1/securities/batch-search"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.searchFields[0]").value("ISIN"))
                .andRespond(withSuccess("""
                        {"data":{"results":[{"query":"INE999999999","matches":[]}]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/securities/batch-search"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.searchFields[0]").value("SYMBOL"))
                .andRespond(withSuccess("""
                        {"data":{"results":[{"query":"UNKNOWN_TICKER","matches":[]}]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/historical-data"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"data":{"UNKNOWN_TICKER":{"candles":[]}}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/historical-data"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withServerError());
        server.expect(requestTo("/v1/market-data/historical-data"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"data":{"RECOVERED":{"candles":[["2026-04-13",1,1,1,500]]}}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"data":{"MISSING_QUOTE":{"lastPrice":null}}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withServerError());
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"data":{"RECOVERED_QUOTE":{"lastPrice":250.0,"previousClose":245.0}}}
                        """, MediaType.APPLICATION_JSON));

        assertTrue(client.resolveTickersByIsins(List.of("INE999999999")).isEmpty());
        assertTrue(client.resolveTickersByIsins(List.of("INE999999999")).isEmpty());

        assertTrue(client.resolveTickersByQueries(List.of("UNKNOWN_TICKER"), List.of("SYMBOL", "COMPANY_NAME")).isEmpty());
        assertTrue(client.resolveTickersByQueries(List.of("UNKNOWN_TICKER"), List.of("SYMBOL", "COMPANY_NAME")).isEmpty());

        LocalDate past = LocalDate.of(2026, 4, 13);
        assertTrue(client.getClosesOnOrBefore(List.of("UNKNOWN_TICKER"), past).isEmpty());
        assertTrue(client.getClosesOnOrBefore(List.of("UNKNOWN_TICKER"), past).isEmpty());

        // Server error must not be negative-cached so the next lookup retries cleanly.
        assertTrue(client.getClosesOnOrBefore(List.of("RECOVERED"), past).isEmpty());
        assertEquals(Map.of("RECOVERED", 500.0), client.getClosesOnOrBefore(List.of("RECOVERED"), past));

        assertTrue(client.getQuotes(List.of("MISSING_QUOTE")).get("MISSING_QUOTE").getLastPrice() == null);
        // Second call within TTL hits missedQuoteCache without hitting /ohlc again.
        assertTrue(client.getQuotes(List.of("MISSING_QUOTE")).isEmpty());

        assertThrows(MarketDataUnavailableException.class,
                () -> client.getQuotes(List.of("RECOVERED_QUOTE")));
        assertEquals(250.0, client.getQuotes(List.of("RECOVERED_QUOTE")).get("RECOVERED_QUOTE").getLastPrice());
        server.verify();
    }

    @Test
    void enforcesQuoteFreshnessSessionBoundariesAndBypassDuringLiveMarketHours() {
        ZoneId ist = ZoneId.of("Asia/Kolkata");
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20, 5);
        ReflectionTestUtils.setField(client, "isL1CacheEnabled", true);
        var server = customizer.getServer();

        ZonedDateTime liveOpen = ZonedDateTime.of(2026, 12, 7, 10, 30, 0, 0, ist);
        client.setClock(Clock.fixed(liveOpen.toInstant(), ist));

        // 1. Stale quote timestamp during live market hours (>120s old) is not cached.
        String staleQuote = String.format(
                "{\"data\":{\"STALE\":{\"lastPrice\":100.0,\"timestamp\":\"%s\"}}}",
                liveOpen.minusMinutes(10).toInstant());
        String freshQuote = String.format(
                "{\"data\":{\"STALE\":{\"lastPrice\":101.0,\"timestamp\":\"%s\"}}}",
                liveOpen.minusSeconds(10).toInstant());
        server.expect(requestTo("/v1/market-data/ohlc")).andRespond(withSuccess(staleQuote, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/ohlc")).andRespond(withSuccess(freshQuote, MediaType.APPLICATION_JSON));

        assertEquals(100.0, client.getQuotes(List.of("STALE")).get("STALE").getLastPrice());
        assertEquals(101.0, client.getQuotes(List.of("STALE")).get("STALE").getLastPrice());
        // Now freshQuote is cached and served cleanly without another HTTP call:
        assertEquals(101.0, client.getQuotes(List.of("stale")).get("STALE").getLastPrice());
        server.verify();
        server.reset();

        // 2. Future timestamp (>5m ahead) is rejected from L1 cache.
        String futureQuote = String.format(
                "{\"data\":{\"FUTURE\":{\"lastPrice\":200.0,\"timestamp\":\"%s\"}}}",
                liveOpen.plusMinutes(15).toInstant());
        String validQuote = String.format(
                "{\"data\":{\"FUTURE\":{\"lastPrice\":202.0,\"timestamp\":\"%s\"}}}",
                liveOpen.minusSeconds(5).toInstant());
        server.expect(requestTo("/v1/market-data/ohlc")).andRespond(withSuccess(futureQuote, MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/ohlc")).andRespond(withSuccess(validQuote, MediaType.APPLICATION_JSON));

        assertEquals(200.0, client.getQuotes(List.of("FUTURE")).get("FUTURE").getLastPrice());
        assertEquals(202.0, client.getQuotes(List.of("FUTURE")).get("FUTURE").getLastPrice());
        server.verify();
        server.reset();

        // 3. Pre-market cached quote (09:14:55 IST) is invalidated once 09:15 IST opens.
        ZonedDateTime preOpen = ZonedDateTime.of(2026, 12, 8, 9, 14, 55, 0, ist);
        client.setClock(Clock.fixed(preOpen.toInstant(), ist));
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andRespond(withSuccess("{\"data\":{\"OPENCHECK\":{\"lastPrice\":300.0}}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andRespond(withSuccess("{\"data\":{\"OPENCHECK\":{\"lastPrice\":305.0}}}", MediaType.APPLICATION_JSON));

        assertEquals(300.0, client.getQuotes(List.of("OPENCHECK")).get("OPENCHECK").getLastPrice());
        client.setClock(Clock.fixed(ZonedDateTime.of(2026, 12, 8, 9, 15, 5, 0, ist).toInstant(), ist));
        assertEquals(305.0, client.getQuotes(List.of("OPENCHECK")).get("OPENCHECK").getLastPrice());
        server.verify();
        server.reset();

        // 4. Bypass flag skips L1 cache during live NSE hours, while weekend still uses L1 cache.
        ReflectionTestUtils.setField(client, "bypassQuoteCacheDuringMarketHours", true);
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andRespond(withSuccess("{\"data\":{\"OPENCHECK\":{\"lastPrice\":306.0}}}", MediaType.APPLICATION_JSON));
        assertEquals(306.0, client.getQuotes(List.of("OPENCHECK")).get("OPENCHECK").getLastPrice());
        server.verify();
        server.reset();

        ZonedDateTime weekend = ZonedDateTime.of(2026, 12, 6, 11, 0, 0, 0, ist);
        client.setClock(Clock.fixed(weekend.toInstant(), ist));
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andRespond(withSuccess("{\"data\":{\"WKND\":{\"lastPrice\":400.0}}}", MediaType.APPLICATION_JSON));
        assertEquals(400.0, client.getQuotes(List.of("WKND")).get("WKND").getLastPrice());
        assertEquals(400.0, client.getQuotes(List.of("NSE:wknd")).get("WKND").getLastPrice());
        server.verify();
    }

    @Test
    void failedInFlightFutureCleansUpAndPartialBatchNormalizesKeys() throws Exception {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20, 5);
        ReflectionTestUtils.setField(client, "isL1CacheEnabled", true);
        var server = customizer.getServer();

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.expect(requestTo("/v1/market-data/ohlc")).andRespond(req -> {
            entered.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return withServerError().createResponse(req);
        });
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andRespond(withSuccess("{\"data\":{\"TCS\":{\"lastPrice\":510.0}}}", MediaType.APPLICATION_JSON));

        var first = new FutureTask<>(() -> client.getQuotes(List.of("TCS")));
        var second = new FutureTask<>(() -> client.getQuotes(List.of(" nse:tcs ")));
        new Thread(first).start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        new Thread(second).start();
        Thread.sleep(25);
        release.countDown();

        assertThrows(java.util.concurrent.ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
        assertThrows(java.util.concurrent.ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS));
        // Failed future was cleaned up and not negative-cached, so retry succeeds:
        assertEquals(510.0, client.getQuotes(List.of("TCS")).get("TCS").getLastPrice());
        server.verify();
        server.reset();

        // Partial batch response caches hit and only negative-caches miss on HTTP 200:
        server.expect(requestTo("/v1/securities/batch-search"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"data":{"results":[{"query":"INE002A01018","matches":[{"ticker":"RELIANCE","companyName":"Reliance Industries"}]}]}}
                        """, MediaType.APPLICATION_JSON));
        Map<String, Map<String, String>> partial = client.resolveTickersByIsins(
                List.of("  ine002a01018 ", "INE999999999"));
        assertEquals("RELIANCE", partial.get("INE002A01018").get("symbol"));
        assertTrue(!partial.containsKey("INE999999999"));
        // Normalized cache hit + negative-cached miss require zero additional HTTP calls:
        assertEquals("RELIANCE", client.resolveTickersByIsins(List.of("INE002A01018")).get("INE002A01018").get("symbol"));
        assertTrue(client.resolveTickersByIsins(List.of("ine999999999")).isEmpty());
        server.verify();
        server.reset();

        // Historical normalization deduplicates " nse:reliance " and "RELIANCE" into one batch + 1 cache hit:
        LocalDate past = LocalDate.of(2026, 4, 13);
        server.expect(requestTo("/v1/market-data/historical-data"))
                .andExpect(jsonPath("$.symbols").value("RELIANCE"))
                .andRespond(withSuccess("{\"data\":{\"RELIANCE\":{\"candles\":[[\"2026-04-13\",1,1,1,2800]]}}}",
                        MediaType.APPLICATION_JSON));
        assertEquals(Map.of("RELIANCE", 2800.0),
                client.getClosesOnOrBefore(new ArrayList<>(List.of(" nse:reliance ", "RELIANCE")), past));
        assertEquals(2800.0, client.getCloseOnOrBefore("reliance", past));
        server.verify();
        server.reset();

        // Chunks large >50-symbol quote batches and falls back to last-known quote when transport fails:
        client.setQuoteBatchExecutor(Runnable::run);
        client.setLastKnownWriteExecutor(Runnable::run);
        var l2CacheManager = new org.springframework.cache.concurrent.ConcurrentMapCacheManager("marketDataLastKnownQuotes");
        client.setCacheManager(l2CacheManager);
        List<String> largeBatch = IntStream.rangeClosed(1, 55).mapToObj(i -> "SYM" + String.format("%02d", i)).toList();
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"data\":{\"SYM01\":{\"lastPrice\":120.0,\"previousClose\":110.0}}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withServerError());

        var partialQuotes = client.getQuotes(largeBatch);
        assertEquals(1, partialQuotes.size());
        assertEquals(120.0, partialQuotes.get("SYM01").getLastPrice());
        assertTrue(!partialQuotes.get("SYM01").isStale());
        server.verify();
        server.reset();

        // Transient /ohlc error OR empty 200 falls back to L2 CacheManager even after L1 eviction/restart, marking quotes stale:
        ReflectionTestUtils.setField(client, "isL1CacheEnabled", false);
        @SuppressWarnings("unchecked")
        var l1LastKnown = (com.github.benmanes.caffeine.cache.Cache<String, am.trade.common.models.market.MarketDataResponse>)
                ReflectionTestUtils.getField(client, "lastKnownQuoteCache");
        l1LastKnown.invalidateAll();
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andRespond(withServerError());
        var fallbackQuotes = client.getQuotes(List.of("SYM01"));
        assertEquals(120.0, fallbackQuotes.get("SYM01").getLastPrice());
        assertTrue(fallbackQuotes.get("SYM01").isStale());
        assertTrue(fallbackQuotes.get("SYM01").getTimestamp() != null);
        server.verify();
        server.reset();

        l1LastKnown.invalidateAll();
        server.expect(requestTo("/v1/market-data/ohlc"))
                .andRespond(withSuccess("{\"data\":{}}", MediaType.APPLICATION_JSON));
        var emptyResponseFallback = client.getQuotes(List.of("SYM01"));
        assertEquals(120.0, emptyResponseFallback.get("SYM01").getLastPrice());
        assertTrue(emptyResponseFallback.get("SYM01").isStale());
        server.verify();
    }

    @Test
    void multiChunkQuotesSendJsonContentTypePartitionAllSymbolsAndBoundTotalTimeout() {
        var active = new java.util.concurrent.atomic.AtomicInteger();
        var maxConcurrent = new java.util.concurrent.atomic.AtomicInteger();
        var sawThreeChunks = new CountDownLatch(3);
        var chunkSymbolsSeen = java.util.Collections.synchronizedList(new ArrayList<List<String>>());
        var objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();

        org.springframework.http.client.ClientHttpRequestFactory capturingFactory = (uri, httpMethod) ->
                new org.springframework.http.client.AbstractClientHttpRequest() {
                    private final java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();

                    @Override
                    public HttpMethod getMethod() {
                        return httpMethod;
                    }

                    @Override
                    public java.net.URI getURI() {
                        return uri;
                    }

                    @Override
                    protected java.io.OutputStream getBodyInternal(org.springframework.http.HttpHeaders headers) {
                        return body;
                    }

                    @Override
                    protected org.springframework.http.client.ClientHttpResponse executeInternal(
                            org.springframework.http.HttpHeaders headers) throws java.io.IOException {
                        assertTrue(headers.getContentType() != null
                                && MediaType.APPLICATION_JSON.isCompatibleWith(headers.getContentType()));
                        var requestTree = objectMapper.readTree(body.toByteArray());
                        String symbolsCsv = requestTree.get("symbols").asText("");
                        List<String> chunkSymbols = symbolsCsv.isEmpty()
                                ? List.of()
                                : List.of(symbolsCsv.split(","));
                        chunkSymbolsSeen.add(chunkSymbols);

                        int current = active.incrementAndGet();
                        maxConcurrent.accumulateAndGet(current, Math::max);
                        sawThreeChunks.countDown();
                        try {
                            sawThreeChunks.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            active.decrementAndGet();
                        }

                        var dataNode = objectMapper.createObjectNode();
                        for (String sym : chunkSymbols) {
                            int id = Integer.parseInt(sym.substring(1));
                            var entry = objectMapper.createObjectNode();
                            entry.put("lastPrice", 100.0 + id);
                            dataNode.set(sym, entry);
                        }
                        var wrapper = objectMapper.createObjectNode();
                        wrapper.set("data", dataNode);
                        var mockResponse = new org.springframework.mock.http.client.MockClientHttpResponse(
                                objectMapper.writeValueAsBytes(wrapper), org.springframework.http.HttpStatus.OK);
                        mockResponse.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                        return mockResponse;
                    }
                };

        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var client = new MarketDataApiClient(
                config, new RestTemplateBuilder().customizers(rt -> rt.setRequestFactory(capturingFactory)), "", 20, 25);

        List<String> expectedSymbols = IntStream.rangeClosed(1, 101)
                .mapToObj(i -> "A" + String.format("%03d", i))
                .toList();
        var quotes = client.getQuotes(expectedSymbols);

        assertEquals(3, chunkSymbolsSeen.size());
        var sizes = chunkSymbolsSeen.stream().map(List::size).sorted().toList();
        assertEquals(List.of(1, 50, 50), sizes);
        var sentUnion = chunkSymbolsSeen.stream().flatMap(List::stream).collect(java.util.stream.Collectors.toSet());
        assertEquals(new java.util.HashSet<>(expectedSymbols), sentUnion);

        assertEquals(101, quotes.size());
        assertEquals(101.0, quotes.get("A001").getLastPrice());
        assertEquals(151.0, quotes.get("A051").getLastPrice());
        assertEquals(201.0, quotes.get("A101").getLastPrice());
        assertEquals(3, maxConcurrent.get());
    }

    @Test
    void multiChunkQuotesHarvestFastLaterChunksWhenFirstChunkStallsAndInterruptsSlowWorker() throws Exception {
        var objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var slowStarted = new CountDownLatch(1);
        var slowInterrupted = new java.util.concurrent.atomic.AtomicBoolean(false);
        var slowFinished = new CountDownLatch(1);

        org.springframework.http.client.ClientHttpRequestFactory timeoutFactory = (uri, httpMethod) ->
                new org.springframework.http.client.AbstractClientHttpRequest() {
                    private final java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();

                    @Override
                    public HttpMethod getMethod() {
                        return httpMethod;
                    }

                    @Override
                    public java.net.URI getURI() {
                        return uri;
                    }

                    @Override
                    protected java.io.OutputStream getBodyInternal(org.springframework.http.HttpHeaders headers) {
                        return body;
                    }

                    @Override
                    protected org.springframework.http.client.ClientHttpResponse executeInternal(
                            org.springframework.http.HttpHeaders headers) throws java.io.IOException {
                        String symbolsCsv = objectMapper.readTree(body.toByteArray()).get("symbols").asText("");
                        List<String> chunkSymbols = List.of(symbolsCsv.split(","));
                        if (symbolsCsv.contains("B001")) {
                            slowStarted.countDown();
                            try {
                                Thread.sleep(5000);
                            } catch (InterruptedException e) {
                                slowInterrupted.set(true);
                                Thread.currentThread().interrupt();
                            } finally {
                                slowFinished.countDown();
                            }
                            throw new org.springframework.web.client.ResourceAccessException("interrupted slow chunk 0");
                        }
                        var dataNode = objectMapper.createObjectNode();
                        for (String sym : chunkSymbols) {
                            int id = Integer.parseInt(sym.substring(1));
                            var entry = objectMapper.createObjectNode();
                            entry.put("lastPrice", 300.0 + id);
                            dataNode.set(sym, entry);
                        }
                        var wrapper = objectMapper.createObjectNode();
                        wrapper.set("data", dataNode);
                        var mockResponse = new org.springframework.mock.http.client.MockClientHttpResponse(
                                objectMapper.writeValueAsBytes(wrapper), org.springframework.http.HttpStatus.OK);
                        mockResponse.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                        return mockResponse;
                    }
                };

        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var client = new MarketDataApiClient(
                config, new RestTemplateBuilder().customizers(rt -> rt.setRequestFactory(timeoutFactory)), "", 20, 25);
        client.setTotalQuoteTimeoutSeconds(1);

        // 101 symbols -> 3 chunks (B001..B050 slow chunk 0, B051..B100 fast chunk 1, B101 fast chunk 2)
        List<String> symbols = IntStream.rangeClosed(1, 101)
                .mapToObj(i -> "B" + String.format("%03d", i))
                .toList();
        long startMs = System.currentTimeMillis();
        var quotes = client.getQuotes(symbols);
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertTrue(elapsedMs < 2500, "Total quote deadline should cap slow chunk 0; took " + elapsedMs);
        assertTrue(slowStarted.await(1, TimeUnit.SECONDS));
        assertTrue(slowFinished.await(2, TimeUnit.SECONDS), "Slow chunk 0 worker should exit promptly on cancel(true)");
        assertTrue(slowInterrupted.get(), "cancel(true) on ExecutorCompletionService Future must interrupt slow worker");

        // Fast chunks 1 and 2 must be harvested despite chunk 0 being first in submission order and stalling:
        assertEquals(51, quotes.size());
        assertEquals(351.0, quotes.get("B051").getLastPrice());
        assertTrue(!quotes.get("B051").isStale());
        assertEquals(401.0, quotes.get("B101").getLastPrice());
        assertTrue(!quotes.get("B101").isStale());
    }

    @Test
    void boundedQuoteQueueShedsLoadCleanlyWhenSaturated() {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(), "", 20, 25);
        client.setQuoteBatchExecutor(command -> {
            throw new java.util.concurrent.RejectedExecutionException("queue full");
        });

        List<String> symbols = IntStream.rangeClosed(1, 60)
                .mapToObj(i -> "Q" + String.format("%03d", i))
                .toList();
        assertThrows(MarketDataUnavailableException.class, () -> client.getQuotes(symbols));
    }

    @Test
    void parsesDescendingDataPointsWithTimeFieldAndSelectsLatestOnOrBeforeAsOf() {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20, 25);
        var server = customizer.getServer();

        server.expect(requestTo("/v1/market-data/historical-data"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"data":{"TCS":{"tradingSymbol":"TCS","interval":"1D","dataPoints":[
                            {"time":"2026-12-08T00:00:00","open":2665.0,"high":2702.8,"low":2609.0,"close":2667.1,"volume":3949184},
                            {"time":"2026-12-07T00:00:00","open":2563.0,"high":2665.0,"low":2555.5,"close":2664.6,"volume":6417949},
                            {"time":"2026-11-30T00:00:00","open":2581.9,"high":2627.5,"low":2539.4,"close":2600.2,"volume":5330860}
                        ],"dataPointCount":3}}}
                        """, MediaType.APPLICATION_JSON));

        Map<String, Double> closes = client.getClosesOnOrBefore(List.of("TCS"), LocalDate.of(2026, 12, 7));
        assertEquals(Map.of("TCS", 2664.6), closes);
        server.verify();
    }

    @Test
    void writesLastKnownQuotesToL2AsynchronouslyWithoutBlockingGetQuotes() {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20, 25);
        var server = customizer.getServer();

        var l2CacheManager = new org.springframework.cache.concurrent.ConcurrentMapCacheManager("marketDataLastKnownQuotes");
        client.setCacheManager(l2CacheManager);
        List<Runnable> deferredWrites = new ArrayList<>();
        client.setLastKnownWriteExecutor(deferredWrites::add);

        server.expect(requestTo("/v1/market-data/ohlc"))
                .andRespond(withSuccess("{\"data\":{\"INFY\":{\"lastPrice\":1228.9,\"previousClose\":1221.9}}}",
                        MediaType.APPLICATION_JSON));

        var quotes = client.getQuotes(List.of("INFY"));
        assertEquals(1228.9, quotes.get("INFY").getLastPrice());
        // L2 Redis cache write is queued asynchronously, not executed on the request thread:
        assertEquals(1, deferredWrites.size());
        assertEquals(null, l2CacheManager.getCache("marketDataLastKnownQuotes").get("INFY"));

        deferredWrites.get(0).run();
        var cached = l2CacheManager.getCache("marketDataLastKnownQuotes")
                .get("INFY", am.trade.common.models.market.MarketDataResponse.class);
        assertTrue(cached != null);
        assertEquals(1228.9, cached.getLastPrice());
        server.verify();
    }
}
