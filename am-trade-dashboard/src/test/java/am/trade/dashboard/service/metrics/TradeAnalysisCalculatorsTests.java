package am.trade.dashboard.service.metrics;

import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.RiskMetrics;
import am.trade.common.models.StrategyPerformanceMetrics;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeDistributionMetrics;
import am.trade.common.models.TradeMetrics;
import am.trade.common.models.TradeTimingMetrics;
import am.trade.dashboard.service.metrics.calculator.impl.TimeBasedReturnCalculator;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradeAnalysisCalculatorsTests {

    @Test
    void timeBasedReturnCalculatorHandlesLargeRupeeProfitsAndLossesWithoutOverflow() {
        TimeBasedReturnCalculator calc = new TimeBasedReturnCalculator();

        TradeDetails bigWin = closedTrade("t1", 1000, 1250, 100, "25000", 0);
        TradeDetails bigLoss = closedTrade("t2", 1000, 500, 100, "-50000", 10);

        BigDecimal winAnn = assertDoesNotThrow(() -> calc.calculate(List.of(bigWin)));
        BigDecimal lossAnn = assertDoesNotThrow(() -> calc.calculate(List.of(bigWin, bigLoss)));

        assertTrue(winAnn.compareTo(BigDecimal.ZERO) > 0);
        assertTrue(lossAnn.compareTo(BigDecimal.ZERO) < 0);
    }

    @Test
    void riskMetricsServiceSetsMaxPositionSizeAndExcludesOpenTrades() {
        RiskMetricsService service = new RiskMetricsService();
        TradeDetails smallWin = closedTrade("t1", 100, 120, 10, "200", 0);   // pos 1000
        TradeDetails bigLoss = closedTrade("t2", 500, 400, 10, "-1000", 1);  // pos 5000
        TradeDetails openHuge = TradeDetails.builder()
                .tradeId("open")
                .status(TradeStatus.OPEN)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 5, 5, 10, 0))
                        .price(new BigDecimal("99999"))
                        .quantity(100)
                        .build())
                .metrics(TradeMetrics.builder().profitLoss(BigDecimal.ZERO).build())
                .build();

        RiskMetrics risk = service.calculateMetrics(List.of(smallWin, bigLoss, openHuge));

        assertEquals(0, new BigDecimal("5000").compareTo(risk.getLargestPositionSize()));
        assertEquals(0, new BigDecimal("1000").compareTo(risk.getMaxDrawdown()));
        assertNotNull(risk.getMaxDrawdownPercentage());
        assertTrue(risk.getMaxDrawdownPercentage().compareTo(BigDecimal.ZERO) > 0);
        // 2 daily returns (+200, -1000) => 95% historical daily VaR = 1000
        assertEquals(0, new BigDecimal("1000").compareTo(risk.getValueAtRisk()));
        // winRate == lossRate (0.5) => probabilityOfRuin = 100.00% on 0..100 scale
        assertEquals(0, new BigDecimal("100.00").compareTo(risk.getProbabilityOfRuin()));
        // half of maxPositionSize (2500) / avgLoss (1000) => 3 consecutive losses to 50% drawdown
        assertEquals(3, risk.getConsecutiveLossesToRuin());
        assertNotNull(risk.getStandardDeviation());
    }

    @Test
    void laterRecoveryDoesNotChangeHistoricalDrawdownPercentage() {
        RiskMetricsService service = new RiskMetricsService();
        TradeDetails loss = closedTrade("loss", 100, 50, 1, "-50", 0);
        TradeDetails recovery = closedTrade("recovery", 100, 1050, 1, "950", 1);
        TradeDetails largerLaterPosition = closedTrade("later", 1000, 1200, 1, "200", 2);

        RiskMetrics risk = service.calculateMetrics(List.of(loss, recovery, largerLaterPosition));

        assertEquals(0, new BigDecimal("50").compareTo(risk.getMaxDrawdownPercentage()));
        assertEquals(0, new BigDecimal("50").compareTo(risk.getMaxDrawdown()));
    }

    @Test
    void distributionServiceIgnoresOpenHoldings() {
        TradeDistributionMetricsService service = new TradeDistributionMetricsService();
        TradeDetails open = TradeDetails.builder()
                .tradeId("open-1")
                .status(TradeStatus.OPEN)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 6, 1, 9, 30))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .metrics(TradeMetrics.builder().profitLoss(BigDecimal.ZERO).build())
                .build();
        TradeDetails closed = closedTrade("c-1", 100, 110, 10, "100", 0);

        TradeDistributionMetrics dist = service.calculateMetrics(List.of(open, closed));

        assertEquals(1, dist.getTradesBySession().get("SESSION_0915_1100"));
        assertEquals(1, dist.getEligibleTradesBySession().get("SESSION_0915_1100"));
        assertEquals(1, dist.getOpenOrMissingPnlCount());
    }

    @Test
    void strategyMetricsServiceUsesEligibleClosedTradesAndComputesDrawdown() {
        StrategyMetricsService service = new StrategyMetricsService();
        TradeDetails t1 = closedTrade("s1", 100, 120, 10, "200", 0);
        t1.setStrategy("ORB");
        TradeDetails t2 = closedTrade("s2", 100, 90, 10, "-100", 1);
        t2.setStrategy("ORB");
        TradeDetails openSameStrategy = TradeDetails.builder()
                .tradeId("s3")
                .strategy("ORB")
                .status(TradeStatus.OPEN)
                .metrics(TradeMetrics.builder().profitLoss(BigDecimal.ZERO).build())
                .build();

        Map<String, StrategyPerformanceMetrics> result =
                service.calculateMetrics(List.of(t1, t2, openSameStrategy));

        StrategyPerformanceMetrics orb = result.get("ORB");
        assertNotNull(orb);
        assertEquals(0, new BigDecimal("100").compareTo(orb.getTotalProfitLoss()));
        assertEquals(0, new BigDecimal("50.0000").compareTo(orb.getWinRate()));
        assertEquals(0, new BigDecimal("50.0000").compareTo(orb.getExpectancy()));
        assertEquals(0, new BigDecimal("100").compareTo(orb.getMaxDrawdown()));
    }

    @Test
    void timingMetricsServiceHandlesMissingTimestampsWithoutNpe() {
        TradeTimingMetricsService service = new TradeTimingMetricsService();
        TradeDetails openNoEntry = TradeDetails.builder().tradeId("x").status(TradeStatus.OPEN).build();
        TradeTimingMetrics result = assertDoesNotThrow(() -> service.calculateMetrics(List.of(openNoEntry)));
        assertNotNull(result);
    }

    private static TradeDetails closedTrade(
            String id, double entryPx, double exitPx, int qty, String pnl, int dayOffset) {
        LocalDateTime entryTs = LocalDateTime.of(2026, 6, 1, 9, 30).plusDays(dayOffset);
        return TradeDetails.builder()
                .tradeId(id)
                .status(new BigDecimal(pnl).signum() > 0 ? TradeStatus.WIN : TradeStatus.LOSS)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(entryTs)
                        .price(BigDecimal.valueOf(entryPx))
                        .quantity(qty)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(entryTs.plusHours(1))
                        .price(BigDecimal.valueOf(exitPx))
                        .quantity(qty)
                        .build())
                .metrics(TradeMetrics.builder().profitLoss(new BigDecimal(pnl)).build())
                .build();
    }
}
