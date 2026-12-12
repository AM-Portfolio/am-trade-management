package am.trade.dashboard.service.metrics;

import am.trade.common.models.StrategyPerformanceMetrics;
import am.trade.common.models.TradeDetails;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Service for calculating strategy-specific metrics from trade data
 */
@Service
@Slf4j
public class StrategyMetricsService {

    private static final int SCALE = 4;
    private static final RoundingMode ROUNDING_MODE = RoundingMode.HALF_UP;

    /**
     * Calculate metrics grouped by strategy
     */
    public Map<String, StrategyPerformanceMetrics> calculateMetrics(List<TradeDetails> trades) {
        if (trades == null || trades.isEmpty()) {
            return new HashMap<>();
        }

        Map<String, StrategyPerformanceMetrics> result = new HashMap<>();

        // Group closed realized trades by strategy (exclude unsold/OPEN positions)
        Map<String, List<TradeDetails>> tradesByStrategy = trades.stream()
                .filter(t -> t != null && t.isClosedRealizedTrade()
                        && t.getStrategy() != null && !t.getStrategy().trim().isEmpty())
                .collect(Collectors.groupingBy(TradeDetails::getStrategy));

        for (Map.Entry<String, List<TradeDetails>> entry : tradesByStrategy.entrySet()) {
            String strategyName = entry.getKey();
            List<TradeDetails> strategyTrades = entry.getValue();
            
            result.put(strategyName, calculateMetricsForStrategy(strategyName, strategyTrades));
        }

        return result;
    }

    private StrategyPerformanceMetrics calculateMetricsForStrategy(String strategyName, List<TradeDetails> trades) {
        StrategyPerformanceMetrics metrics = new StrategyPerformanceMetrics();
        metrics.setStrategyName(strategyName);
        
        if (trades == null || trades.isEmpty()) {
            return metrics;
        }
        
        int eligibleTrades = 0;
        int winningTrades = 0;
        BigDecimal totalProfit = BigDecimal.ZERO;
        BigDecimal totalLoss = BigDecimal.ZERO;
        BigDecimal totalProfitLoss = BigDecimal.ZERO;
        BigDecimal cumulative = BigDecimal.ZERO;
        BigDecimal peak = BigDecimal.ZERO;
        BigDecimal maxDrawdown = BigDecimal.ZERO;
        List<BigDecimal> pnls = new java.util.ArrayList<>();

        List<TradeDetails> ordered = trades.stream()
                .sorted(java.util.Comparator.comparing(
                        t -> t.getExitInfo() != null && t.getExitInfo().getTimestamp() != null
                                ? t.getExitInfo().getTimestamp()
                                : (t.getEntryInfo() != null ? t.getEntryInfo().getTimestamp() : null),
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                .toList();

        for (TradeDetails trade : ordered) {
            if (trade.getMetrics() != null && trade.getMetrics().getProfitLoss() != null) {
                BigDecimal pl = trade.getMetrics().getProfitLoss();
                eligibleTrades++;
                pnls.add(pl);
                totalProfitLoss = totalProfitLoss.add(pl);

                cumulative = cumulative.add(pl);
                if (cumulative.compareTo(peak) > 0) {
                    peak = cumulative;
                } else {
                    BigDecimal dd = peak.subtract(cumulative);
                    if (dd.compareTo(maxDrawdown) > 0) {
                        maxDrawdown = dd;
                    }
                }
                
                if (pl.compareTo(BigDecimal.ZERO) > 0) {
                    winningTrades++;
                    totalProfit = totalProfit.add(pl);
                } else if (pl.compareTo(BigDecimal.ZERO) < 0) {
                    totalLoss = totalLoss.add(pl.abs());
                }
            }
        }
        
        // Total P&L
        metrics.setTotalProfitLoss(totalProfitLoss);
        
        // Win Rate (over eligible closed trades, not total raw records)
        BigDecimal winRate = eligibleTrades > 0
                ? BigDecimal.valueOf(winningTrades)
                        .divide(BigDecimal.valueOf(eligibleTrades), SCALE, ROUNDING_MODE)
                        .multiply(BigDecimal.valueOf(100))
                : BigDecimal.ZERO;
        metrics.setWinRate(winRate);
        
        // Profit Factor
        BigDecimal profitFactor = BigDecimal.ZERO;
        if (totalLoss.compareTo(BigDecimal.ZERO) > 0) {
            profitFactor = totalProfit.divide(totalLoss, SCALE, ROUNDING_MODE);
        } else if (totalProfit.compareTo(BigDecimal.ZERO) > 0) {
            profitFactor = BigDecimal.valueOf(999.99);
        }
        metrics.setProfitFactor(profitFactor);
        
        // Expectancy (Average P&L per eligible closed trade)
        BigDecimal expectancy = eligibleTrades > 0
                ? totalProfitLoss.divide(BigDecimal.valueOf(eligibleTrades), SCALE, ROUNDING_MODE)
                : BigDecimal.ZERO;
        metrics.setExpectancy(expectancy);
        metrics.setMaxDrawdown(maxDrawdown);

        // Trade-level Sharpe (mean / stddev) when sample >= 2
        BigDecimal sharpe = BigDecimal.ZERO;
        if (pnls.size() >= 2) {
            BigDecimal mean = expectancy;
            BigDecimal variance = BigDecimal.ZERO;
            for (BigDecimal p : pnls) {
                BigDecimal diff = p.subtract(mean);
                variance = variance.add(diff.multiply(diff));
            }
            variance = variance.divide(BigDecimal.valueOf(pnls.size() - 1), SCALE, ROUNDING_MODE);
            double std = Math.sqrt(variance.doubleValue());
            if (std > 0) {
                sharpe = mean.divide(BigDecimal.valueOf(std), SCALE, ROUNDING_MODE);
            }
        }
        metrics.setSharpeRatio(sharpe);
        
        return metrics;
    }
}
