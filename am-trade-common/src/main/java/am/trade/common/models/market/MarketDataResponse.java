package am.trade.common.models.market;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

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
    @JsonAlias({"quoteTime", "quote_time", "lastTradeTime", "last_trade_time", "updatedAt"})
    private Instant timestamp;

    public MarketDataResponse(Double lastPrice, Double previousClose, Double change, Ohlc ohlc) {
        this(lastPrice, previousClose, change, ohlc, null);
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
