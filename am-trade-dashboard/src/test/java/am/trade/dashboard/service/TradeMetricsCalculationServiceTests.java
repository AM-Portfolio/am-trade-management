package am.trade.dashboard.service;

import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import am.trade.common.models.TradeSummary;
import am.trade.common.models.PerformanceMetrics;
import am.trade.common.models.RiskMetrics;
import am.trade.common.models.TradeDistributionMetrics;
import am.trade.common.models.TradePatternMetrics;
import am.trade.common.models.TradeTimingMetrics;
import am.trade.common.models.TradingFeedback;
import am.trade.persistence.entity.TradeDetailsEntity;
import am.trade.persistence.mapper.TradeDetailsMapper;
import am.trade.persistence.repository.TradeDetailsRepository;
import am.trade.dashboard.service.metrics.PerformanceMetricsService;
import am.trade.dashboard.service.metrics.RiskMetricsService;
import am.trade.dashboard.service.metrics.TradeDistributionMetricsService;
import am.trade.dashboard.service.metrics.TradePatternMetricsService;
import am.trade.dashboard.service.metrics.TradeTimingMetricsService;
import am.trade.dashboard.service.metrics.TradingFeedbackService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TradeMetricsCalculationServiceTests {

    @Test
    void legacyWinRateUsesOnlyTradesWithKnownProfitLoss() {
        TradeSummary summary = calculate(List.of(
                trade("100"),
                trade("-50"),
                TradeDetails.builder().build()));

        assertEquals(new BigDecimal("50.00"), summary.getWinRate());
    }

    @Test
    void legacyWinRateIsZeroWhenNoTradesHaveProfitLoss() {
        TradeSummary summary = calculate(List.of(TradeDetails.builder().build()));

        assertEquals(BigDecimal.ZERO, summary.getWinRate());
    }

    private static TradeSummary calculate(List<TradeDetails> trades) {
        TradeDetailsRepository repository = mock(TradeDetailsRepository.class);
        TradeDetailsMapper mapper = mock(TradeDetailsMapper.class);
        PerformanceMetricsService performance = mock(PerformanceMetricsService.class);
        RiskMetricsService risk = mock(RiskMetricsService.class);
        TradeDistributionMetricsService distribution = mock(TradeDistributionMetricsService.class);
        TradeTimingMetricsService timing = mock(TradeTimingMetricsService.class);
        TradePatternMetricsService pattern = mock(TradePatternMetricsService.class);
        TradingFeedbackService feedback = mock(TradingFeedbackService.class);

        List<TradeDetailsEntity> entities = new java.util.ArrayList<>();
        for (int i = 0; i < trades.size(); i++) {
            entities.add(TradeDetailsEntity.builder().tradeId("trade-" + i).build());
        }
        when(repository.findByPortfolioIdIn(List.of("portfolio-1"))).thenReturn(entities);
        for (int i = 0; i < entities.size(); i++) {
            when(mapper.toTradeDetails(entities.get(i))).thenReturn(trades.get(i));
        }
        when(performance.calculateMetrics(anyList())).thenReturn(new PerformanceMetrics());
        when(risk.calculateMetrics(anyList())).thenReturn(new RiskMetrics());
        when(distribution.calculateMetrics(anyList())).thenReturn(new TradeDistributionMetrics());
        when(timing.calculateMetrics(anyList())).thenReturn(new TradeTimingMetrics());
        when(pattern.calculateMetrics(anyList())).thenReturn(new TradePatternMetrics());
        when(feedback.generateFeedback(anyList())).thenReturn(new TradingFeedback());

        TradeMetricsCalculationService service = new TradeMetricsCalculationService(
                repository, mapper, performance, risk, distribution, timing, pattern, feedback);
        return service.calculateAllMetrics(List.of("portfolio-1"));
    }

    private static TradeDetails trade(String profitLoss) {
        return TradeDetails.builder()
                .metrics(TradeMetrics.builder()
                        .profitLoss(new BigDecimal(profitLoss))
                        .build())
                .build();
    }
}
