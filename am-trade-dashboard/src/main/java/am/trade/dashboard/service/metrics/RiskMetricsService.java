package am.trade.dashboard.service.metrics;

import am.trade.common.models.RiskMetrics;
import am.trade.common.models.TradeDetails;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static java.math.RoundingMode.HALF_UP;

/**
 * Service for calculating risk metrics from trade data
 */
@Service
@Slf4j
public class RiskMetricsService {

    private static final int SCALE = 4;
    private static final java.math.RoundingMode ROUNDING_MODE = HALF_UP;

    /**
     * Calculate risk metrics from a list of trades
     */
    public RiskMetrics calculateMetrics(List<TradeDetails> trades) {
        if (trades == null || trades.isEmpty()) {
            return new RiskMetrics();
        }

        List<TradeDetails> closedTrades = trades.stream()
                .filter(t -> t != null && t.isClosedRealizedTrade()
                        && t.getMetrics() != null && t.getMetrics().getProfitLoss() != null)
                .sorted(Comparator.comparing(RiskMetricsService::chronologicalTimestamp,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .collect(Collectors.toList());

        if (closedTrades.isEmpty()) {
            return new RiskMetrics();
        }

        RiskMetrics metrics = new RiskMetrics();

        BigDecimal cumulativeProfitLoss = BigDecimal.ZERO;
        BigDecimal maxCumulativeProfitLoss = BigDecimal.ZERO;
        BigDecimal maxDrawdown = BigDecimal.ZERO;
        BigDecimal maxDrawdownPercentage = BigDecimal.ZERO;
        BigDecimal peakCapital = BigDecimal.ZERO;
        BigDecimal largestPositionSize = BigDecimal.ZERO;
        BigDecimal currentDrawdown = BigDecimal.ZERO;

        Map<LocalDateTime, BigDecimal> dailyProfitLoss = new HashMap<>();

        BigDecimal totalLoss = BigDecimal.ZERO;
        int lossCount = 0;

        BigDecimal totalPositionSize = BigDecimal.ZERO;
        int positionSizeCount = 0;
        List<BigDecimal> positionSizes = new ArrayList<>();
        int winCount = 0;

        for (TradeDetails trade : closedTrades) {
            BigDecimal profitLoss = trade.getMetrics().getProfitLoss();
            if (profitLoss.compareTo(BigDecimal.ZERO) > 0) {
                winCount++;
            }

            BigDecimal positionSize = realizedPositionSize(trade);
            if (positionSize != null) {
                totalPositionSize = totalPositionSize.add(positionSize);
                positionSizeCount++;
                largestPositionSize = largestPositionSize.max(positionSize);
                positionSizes.add(positionSize);
            }

            LocalDateTime realizedTs = chronologicalTimestamp(trade);
            if (realizedTs != null) {
                dailyProfitLoss.merge(realizedTs.toLocalDate().atStartOfDay(), profitLoss, BigDecimal::add);
            }

            cumulativeProfitLoss = cumulativeProfitLoss.add(profitLoss);

            if (peakCapital.signum() == 0) {
                peakCapital = largestPositionSize;
            }
            if (cumulativeProfitLoss.compareTo(maxCumulativeProfitLoss) >= 0) {
                maxCumulativeProfitLoss = cumulativeProfitLoss;
                peakCapital = largestPositionSize.add(maxCumulativeProfitLoss);
                currentDrawdown = BigDecimal.ZERO;
            } else {
                currentDrawdown = maxCumulativeProfitLoss.subtract(cumulativeProfitLoss);
                if (currentDrawdown.compareTo(maxDrawdown) > 0) {
                    maxDrawdown = currentDrawdown;
                }
                if (peakCapital.signum() > 0) {
                    BigDecimal drawdownPercentage = currentDrawdown.multiply(BigDecimal.valueOf(100))
                            .divide(peakCapital, SCALE, ROUNDING_MODE);
                    maxDrawdownPercentage = maxDrawdownPercentage.max(drawdownPercentage);
                }
            }

            if (profitLoss.compareTo(BigDecimal.ZERO) < 0) {
                totalLoss = totalLoss.add(profitLoss.abs());
                lossCount++;
            }
        }

        BigDecimal averagePositionSize = positionSizeCount > 0
                ? totalPositionSize.divide(BigDecimal.valueOf(positionSizeCount), SCALE, ROUNDING_MODE)
                : BigDecimal.ZERO;

        BigDecimal positionSizeVariance = BigDecimal.ZERO;
        if (positionSizeCount > 1) {
            for (BigDecimal size : positionSizes) {
                BigDecimal diff = size.subtract(averagePositionSize);
                positionSizeVariance = positionSizeVariance.add(diff.multiply(diff));
            }
            positionSizeVariance = positionSizeVariance.divide(
                    BigDecimal.valueOf(positionSizeCount - 1), SCALE, ROUNDING_MODE);
        }

        List<BigDecimal> dailyReturns = new ArrayList<>(dailyProfitLoss.values());
        BigDecimal volatility = calculateStandardDeviation(dailyReturns);
        BigDecimal averageDailyReturn = calculateAverage(dailyReturns);
        BigDecimal sharpeRatio = volatility.compareTo(BigDecimal.ZERO) > 0
                ? averageDailyReturn.divide(volatility, SCALE, ROUNDING_MODE)
                        .multiply(BigDecimal.valueOf(Math.sqrt(252)))
                : BigDecimal.ZERO;

        List<BigDecimal> negativeReturns = dailyReturns.stream()
                .filter(r -> r.compareTo(BigDecimal.ZERO) < 0)
                .collect(Collectors.toList());
        BigDecimal downsideDeviation = calculateStandardDeviation(negativeReturns);
        BigDecimal sortinoRatio = downsideDeviation.compareTo(BigDecimal.ZERO) > 0
                ? averageDailyReturn.divide(downsideDeviation, SCALE, ROUNDING_MODE)
                        .multiply(BigDecimal.valueOf(Math.sqrt(252)))
                : BigDecimal.ZERO;

        BigDecimal calmarRatio = maxDrawdown.compareTo(BigDecimal.ZERO) > 0
                ? cumulativeProfitLoss.divide(maxDrawdown, SCALE, ROUNDING_MODE)
                : BigDecimal.ZERO;

        BigDecimal valueAtRisk = null;
        if (dailyReturns.size() >= 2) {
            List<BigDecimal> sortedDaily = new ArrayList<>(dailyReturns);
            Collections.sort(sortedDaily);
            int varIdx = (int) Math.floor(0.05 * (sortedDaily.size() - 1));
            BigDecimal sample = sortedDaily.get(varIdx);
            valueAtRisk = sample.compareTo(BigDecimal.ZERO) < 0
                    ? sample.abs().setScale(SCALE, ROUNDING_MODE)
                    : BigDecimal.ZERO;
        }

        BigDecimal winRate = BigDecimal.valueOf((double) winCount / closedTrades.size());
        BigDecimal lossRate = BigDecimal.ONE.subtract(winRate);
        BigDecimal riskOfRuin = BigDecimal.ONE;
        if (winRate.compareTo(lossRate) > 0) {
            BigDecimal ratio = lossRate.divide(winRate, SCALE, ROUNDING_MODE);
            riskOfRuin = ratio.pow(50).setScale(SCALE, ROUNDING_MODE);
        } else if (winCount == closedTrades.size()) {
            riskOfRuin = BigDecimal.ZERO;
        }
        BigDecimal probabilityOfRuinPct = riskOfRuin
                .multiply(BigDecimal.valueOf(100))
                .setScale(2, ROUNDING_MODE);

        int consecutiveLossesToHalfDrawdown = 0;
        BigDecimal capitalBaseline = largestPositionSize.compareTo(BigDecimal.ZERO) > 0
                ? largestPositionSize
                : averagePositionSize;
        if (lossCount > 0 && capitalBaseline.compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal avgLoss = totalLoss.divide(BigDecimal.valueOf(lossCount), SCALE, ROUNDING_MODE);
            if (avgLoss.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal halfCapital = capitalBaseline.multiply(new BigDecimal("0.5"));
                consecutiveLossesToHalfDrawdown = Math.max(1,
                        halfCapital.divide(avgLoss, 0, java.math.RoundingMode.CEILING).intValue());
            }
        }

        metrics.setMaxDrawdown(maxDrawdown);
        metrics.setMaxDrawdownPercentage(maxDrawdownPercentage);
        metrics.setCurrentDrawdown(currentDrawdown);
        metrics.setStandardDeviation(volatility);
        metrics.setDownside(downsideDeviation);
        metrics.setSharpeRatio(sharpeRatio);
        metrics.setSortinoRatio(sortinoRatio);
        metrics.setCalmarRatio(calmarRatio);
        metrics.setValueAtRisk(valueAtRisk);
        metrics.setAveragePositionSize(averagePositionSize);
        metrics.setLargestPositionSize(largestPositionSize);
        metrics.setPositionSizeVariance(sqrt(positionSizeVariance));
        metrics.setConsecutiveLossesToRuin(consecutiveLossesToHalfDrawdown);
        metrics.setProbabilityOfRuin(probabilityOfRuinPct);

        return metrics;
    }

    private static BigDecimal realizedPositionSize(TradeDetails trade) {
        if (trade.getEntryInfo() == null || trade.getEntryInfo().getPrice() == null
                || trade.getEntryInfo().getQuantity() == null) {
            return null;
        }
        int realizedQty = Math.min(trade.getExitInfo().getQuantity(), trade.getEntryInfo().getQuantity());
        return trade.getEntryInfo().getPrice().multiply(BigDecimal.valueOf(realizedQty));
    }

    private static LocalDateTime chronologicalTimestamp(TradeDetails trade) {
        if (trade.getExitInfo() != null && trade.getExitInfo().getTimestamp() != null) {
            return trade.getExitInfo().getTimestamp();
        }
        return trade.getEntryInfo() != null ? trade.getEntryInfo().getTimestamp() : null;
    }
    
    /**
     * Calculate square root of a BigDecimal
     */
    private BigDecimal sqrt(BigDecimal value) {
        if (value.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        
        BigDecimal x = BigDecimal.valueOf(Math.sqrt(value.doubleValue()));
        return x.setScale(SCALE, ROUNDING_MODE);
    }
    
    /**
     * Calculate standard deviation of a list of BigDecimal values
     */
    private BigDecimal calculateStandardDeviation(List<BigDecimal> values) {
        if (values == null || values.isEmpty() || values.size() < 2) {
            return BigDecimal.ZERO;
        }
        
        BigDecimal mean = calculateAverage(values);
        BigDecimal variance = BigDecimal.ZERO;
        
        for (BigDecimal value : values) {
            BigDecimal diff = value.subtract(mean);
            variance = variance.add(diff.multiply(diff));
        }
        
        variance = variance.divide(BigDecimal.valueOf(values.size() - 1), SCALE, ROUNDING_MODE);
        return sqrt(variance);
    }
    
    /**
     * Calculate average of a list of BigDecimal values
     */
    private BigDecimal calculateAverage(List<BigDecimal> values) {
        if (values == null || values.isEmpty()) {
            return BigDecimal.ZERO;
        }
        
        BigDecimal sum = values.stream()
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        
        return sum.divide(BigDecimal.valueOf(values.size()), SCALE, ROUNDING_MODE);
    }
}
