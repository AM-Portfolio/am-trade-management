package am.trade.api.client;

import am.trade.api.config.MarketDataApiConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.web.client.MockServerRestTemplateCustomizer;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20);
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
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20);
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
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20);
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
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "", 20);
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
}
