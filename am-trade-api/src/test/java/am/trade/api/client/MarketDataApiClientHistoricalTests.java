package am.trade.api.client;

import am.trade.api.config.MarketDataApiConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.client.MockServerRestTemplateCustomizer;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class MarketDataApiClientHistoricalTests {
    @Test
    void usesMarketDataCacheByDefaultAndKeepsTheProviderRefreshOverride() {
        var config = new MarketDataApiConfig();
        config.setBaseUrl("http://market-data.test");
        config.setOhlcEndpoint("/v1/market-data/ohlc");
        var customizer = new MockServerRestTemplateCustomizer();
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "");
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
        var client = new MarketDataApiClient(config, new RestTemplateBuilder(customizer), "");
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
}
