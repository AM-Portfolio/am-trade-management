package am.trade.common.models.market;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MarketDataResponseTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void resolvePreviousClose_prefersExplicitField() throws Exception {
        MarketDataResponse quote = mapper.readValue(
                "{\"lastPrice\":100.0,\"previousClose\":95.5}",
                MarketDataResponse.class);
        assertEquals(95.5, quote.resolvePreviousClose());
    }

    @Test
    void resolvePreviousClose_fallsBackToDistinctOhlcClose() throws Exception {
        MarketDataResponse quote = mapper.readValue(
                "{\"lastPrice\":100.0,\"ohlc\":{\"close\":94.0}}",
                MarketDataResponse.class);
        assertEquals(94.0, quote.resolvePreviousClose());
    }

    @Test
    void resolvePreviousClose_ignoresCollapsedOhlcCloseEqualToLast() throws Exception {
        MarketDataResponse quote = mapper.readValue(
                "{\"lastPrice\":100.0,\"ohlc\":{\"close\":100.0}}",
                MarketDataResponse.class);
        assertNull(quote.resolvePreviousClose());
    }

    @Test
    void timestamp_deserializesQuoteTimestampEpochAndFallsBackGracefully() throws Exception {
        MarketDataResponse iso = mapper.readValue(
                "{\"lastPrice\":100.0,\"quoteTimestamp\":\"2026-12-07T04:45:00Z\"}",
                MarketDataResponse.class);
        assertEquals(Instant.parse("2026-12-07T04:45:00Z"), iso.getTimestamp());

        MarketDataResponse istText = mapper.readValue(
                "{\"lastPrice\":100.0,\"last_trade_time\":\"2026-12-07 10:15:00\"}",
                MarketDataResponse.class);
        assertEquals(Instant.parse("2026-12-07T04:45:00Z"), istText.getTimestamp());

        MarketDataResponse epoch = mapper.readValue(
                "{\"lastPrice\":100.0,\"quoteTime\":1796618700000}",
                MarketDataResponse.class);
        assertEquals(Instant.ofEpochMilli(1796618700000L), epoch.getTimestamp());

        MarketDataResponse invalid = mapper.readValue(
                "{\"lastPrice\":100.0,\"quoteTimestamp\":\"not-a-timestamp\"}",
                MarketDataResponse.class);
        assertNull(invalid.getTimestamp());
        assertEquals(100.0, invalid.getLastPrice());
    }
}
