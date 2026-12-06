package am.trade.dashboard.service.metrics.calculator.impl;

import am.trade.common.models.TradeDetails;
import am.trade.dashboard.service.metrics.calculator.MetricsCalculator;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/** Calculator for trade expectancy metrics. */
@Component
public class ExpectancyCalculator implements MetricsCalculator {

    private static final int SCALE = 4;
    private static final RoundingMode ROUNDING_MODE = RoundingMode.HALF_UP;

    @Override
    public BigDecimal calculate(List<TradeDetails> trades) {
        if (trades == null || trades.isEmpty()) {
            return BigDecimal.ZERO;
        }

        long eligibleCount = trades.stream()
                .filter(ExpectancyCalculator::hasProfitLoss)
                .count();
        if (eligibleCount == 0) {
            return BigDecimal.ZERO;
        }

        BigDecimal totalWin = BigDecimal.ZERO;
        BigDecimal totalLoss = BigDecimal.ZERO;
        int winCount = 0;
        int lossCount = 0;

        for (TradeDetails trade : trades) {
            if (!hasProfitLoss(trade)) {
                continue;
            }
            BigDecimal profitLoss = trade.getMetrics().getProfitLoss();
            if (profitLoss.signum() > 0) {
                totalWin = totalWin.add(profitLoss);
                winCount++;
            } else if (profitLoss.signum() < 0) {
                totalLoss = totalLoss.add(profitLoss.abs());
                lossCount++;
            }
        }

        BigDecimal winProbability = BigDecimal.valueOf(winCount)
                .divide(BigDecimal.valueOf(eligibleCount), SCALE, ROUNDING_MODE);
        BigDecimal lossProbability = BigDecimal.valueOf(lossCount)
                .divide(BigDecimal.valueOf(eligibleCount), SCALE, ROUNDING_MODE);
        BigDecimal averageWin = winCount == 0 ? BigDecimal.ZERO
                : totalWin.divide(BigDecimal.valueOf(winCount), SCALE, ROUNDING_MODE);
        BigDecimal averageLoss = lossCount == 0 ? BigDecimal.ZERO
                : totalLoss.divide(BigDecimal.valueOf(lossCount), SCALE, ROUNDING_MODE);

        return winProbability.multiply(averageWin)
                .subtract(lossProbability.multiply(averageLoss))
                .setScale(SCALE, ROUNDING_MODE);
    }

    private static boolean hasProfitLoss(TradeDetails trade) {
        return trade != null && trade.getMetrics() != null
                && trade.getMetrics().getProfitLoss() != null;
    }

    @Override
    public String getMetricName() {
        return "Trade Expectancy";
    }
}
