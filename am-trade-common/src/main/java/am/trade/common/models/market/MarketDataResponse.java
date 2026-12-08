package am.trade.common.models.market;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class MarketDataResponse {
    private Double lastPrice;
    /** Prior session close — used for 1D P&L when cost basis is unknown. */
    @JsonAlias({"previous_close", "prevClose", "prev_close", "closePrice"})
    private Double previousClose;
    /** Absolute day change (LTP − previousClose) when API omits previousClose. */
    @JsonAlias({"netChange", "net_change", "change"})
    private Double change;
    /** Some dig OHLC payloads nest prior/session close here. */
    private Ohlc ohlc;
    /** Optional upstream quote timestamp for live-session freshness validation. */
    @JsonAlias({"quoteTimestamp", "quoteTime", "quote_time", "lastTradeTime", "last_trade_time", "updatedAt"})
    @JsonDeserialize(using = LenientInstantDeserializer.class)
    private Instant timestamp;
    /** Runtime marker set only when served from last-known fallback cache (not persisted). */
    @JsonIgnore
    private boolean stale;

    static final class LenientInstantDeserializer extends JsonDeserializer<Instant> {
        private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
        private static final DateTimeFormatter IST_DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

        @Override
        public Instant deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonNode node = parser.getCodec().readTree(parser);
            if (node == null || node.isNull()) {
                return null;
            }
            if (node.isNumber()) {
                long value = node.asLong();
                return value >= 1_000_000_000_000L ? Instant.ofEpochMilli(value) : Instant.ofEpochSecond(value);
            }
            String text = node.asText("").trim();
            if (text.isEmpty()) {
                return null;
            }
            try {
                return Instant.parse(text);
            } catch (Exception ignored) {
                try {
                    return LocalDateTime.parse(text, IST_DATE_TIME).atZone(IST).toInstant();
                } catch (Exception ignoredAgain) {
                    return null;
                }
            }
        }
    }

    public MarketDataResponse(Double lastPrice, Double previousClose, Double change, Ohlc ohlc, Instant timestamp) {
        this(lastPrice, previousClose, change, ohlc, timestamp, false);
    }

    public MarketDataResponse(Double lastPrice, Double previousClose, Double change, Ohlc ohlc) {
        this(lastPrice, previousClose, change, ohlc, null, false);
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Ohlc {
        private Double open;
        private Double high;
        private Double low;
        private Double close;
    }

    /**
     * Prefer explicit previousClose; else last−change; else distinct ohlc.close.
     */
    public Double resolvePreviousClose() {
        if (previousClose != null && previousClose > 0) {
            return previousClose;
        }
        if (lastPrice != null && change != null) {
            double derived = lastPrice - change;
            if (derived > 0 && Math.abs(derived - lastPrice) > 1e-6) {
                return derived;
            }
        }
        if (ohlc != null && ohlc.getClose() != null && ohlc.getClose() > 0) {
            if (lastPrice == null || Math.abs(ohlc.getClose() - lastPrice) > 1e-6) {
                return ohlc.getClose();
            }
        }
        return previousClose;
    }
}
