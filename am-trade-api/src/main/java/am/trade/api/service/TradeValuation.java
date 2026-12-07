package am.trade.api.service;

import java.math.BigDecimal;

public record TradeValuation(String tradeId, BigDecimal currentPrice, BigDecimal profitLoss,
        BigDecimal profitLossPercentage, BigDecimal todayProfitLoss, BigDecimal todayProfitLossPercentage,
        String unrealizedBasis) {
}
