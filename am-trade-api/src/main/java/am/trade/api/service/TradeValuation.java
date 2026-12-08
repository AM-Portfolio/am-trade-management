package am.trade.api.service;

import java.math.BigDecimal;
import java.time.Instant;

public record TradeValuation(
        String tradeId,
        BigDecimal currentPrice,
        BigDecimal profitLoss,
        BigDecimal profitLossPercentage,
        BigDecimal todayProfitLoss,
        BigDecimal todayProfitLossPercentage,
        String unrealizedBasis,
        Instant quoteTimestamp,
        boolean priceStale) {

    public TradeValuation(String tradeId, BigDecimal currentPrice, BigDecimal profitLoss,
            BigDecimal profitLossPercentage, BigDecimal todayProfitLoss, BigDecimal todayProfitLossPercentage,
            String unrealizedBasis) {
        this(tradeId, currentPrice, profitLoss, profitLossPercentage,
                todayProfitLoss, todayProfitLossPercentage, unrealizedBasis, null, false);
    }
}
