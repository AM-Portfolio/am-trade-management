package am.trade.api.service.impl;

import am.trade.api.dto.DateRangeFilter;
import am.trade.api.dto.MetricsFilterRequest;
import am.trade.api.dto.MetricsResponse;
import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.InstrumentInfo;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import am.trade.dashboard.service.metrics.PerformanceMetricsService;
import am.trade.dashboard.service.metrics.RiskMetricsService;
import am.trade.dashboard.service.metrics.StrategyMetricsService;
import am.trade.dashboard.service.metrics.TradeDistributionMetricsService;
import am.trade.dashboard.service.metrics.TradePatternMetricsService;
import am.trade.dashboard.service.metrics.TradeTimingMetricsService;
import am.trade.dashboard.service.metrics.calculator.MetricsCalculator;
import am.trade.dashboard.service.metrics.calculator.MetricsRegistry;
import am.trade.dashboard.service.metrics.calculator.impl.AverageHoldingTimeCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.AverageTradeCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.BestWorstDayCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.ConsistencyMetricsCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.CurrentStreakCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.ExpectancyCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.LargestTradeCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.ProfitFactorCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.ProfitLossCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.ReturnOnCapitalCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.RiskRewardCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.StreakCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.TimeBasedReturnCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.TradeFrequencyCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.TradesPerDayCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.WinLossRatioCalculator;
import am.trade.dashboard.service.metrics.calculator.impl.WinRateCalculator;
import am.trade.dashboard.service.metrics.preprocessor.impl.DataValidationPreprocessor;
import am.trade.models.enums.MarketSegment;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.services.service.TradeDetailsService;
import com.am.security.context.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TradeMetricsServiceImplAnalysisTests {

    private TradeDetailsService tradeDetailsService;
    private TradeMetricsServiceImpl service;

    @BeforeEach
    void setUp() {
        tradeDetailsService = mock(TradeDetailsService.class);
        List<MetricsCalculator> calculators = List.of(
                new ProfitLossCalculator(),
                new WinRateCalculator(),
                new ProfitFactorCalculator(),
                new ExpectancyCalculator(),
                new TimeBasedReturnCalculator(),
                new AverageTradeCalculator(),
                new LargestTradeCalculator(),
                new AverageHoldingTimeCalculator(),
                new BestWorstDayCalculator(),
                new ConsistencyMetricsCalculator(),
                new StreakCalculator(),
                new CurrentStreakCalculator(),
                new TradeFrequencyCalculator(),
                new TradesPerDayCalculator(),
                new ReturnOnCapitalCalculator(),
                new RiskRewardCalculator(),
                new WinLossRatioCalculator()
        );
        PerformanceMetricsService perf = new PerformanceMetricsService(
                new MetricsRegistry(calculators),
                List.of(new DataValidationPreprocessor())
        );
        service = new TradeMetricsServiceImpl(
                tradeDetailsService,
                perf,
                new RiskMetricsService(),
                new TradeDistributionMetricsService(),
                new TradeTimingMetricsService(),
                mock(TradePatternMetricsService.class),
                new StrategyMetricsService()
        );
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void portfolioWithOnlyUnsoldHoldingsReturnsZeroTradesAndExcludesThem() {
        TradeDetails importedHolding = TradeDetails.builder()
                .tradeId("imp-1")
                .portfolioId("pf-1")
                .userId("u-1")
                .symbol("RELIANCE")
                .status(TradeStatus.OPEN)
                .strategy("Imported Holding")
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 10, 10, 0))
                        .price(new BigDecimal("2500"))
                        .quantity(10)
                        .build())
                // Legacy synthetic 0 P&L on OPEN position must still be ignored
                .metrics(TradeMetrics.builder().profitLoss(BigDecimal.ZERO).build())
                .build();

        TradeDetails undatedHolding = TradeDetails.builder()
                .tradeId("imp-2")
                .portfolioId("pf-1")
                .userId("u-1")
                .symbol("TCS")
                .status(TradeStatus.OPEN)
                .strategy("Imported Holding")
                .build();

        when(tradeDetailsService.findByPortfolioIdIn(List.of("pf-1")))
                .thenReturn(List.of(importedHolding, undatedHolding));

        MetricsResponse response = service.getMetrics(MetricsFilterRequest.builder()
                .portfolioIds(List.of("pf-1"))
                .dateRange(DateRangeFilter.builder()
                        .startDate(LocalDate.of(2026, 1, 1))
                        .endDate(LocalDate.of(2026, 12, 31))
                        .build())
                .metricTypes(Set.of("PERFORMANCE", "DISTRIBUTION", "RISK"))
                .build());

        assertEquals(0, response.getTotalTradesCount());
        assertEquals(2, response.getMetadata().get("excludedOpenTradesCount"));
        assertTrue(response.getDistributionMetrics().getTradesBySession().values().stream().allMatch(v -> v == 0));
    }

    @Test
    void mixedPortfolioExcludesOpenPositionsAndSelfHealsClosedTradesWithoutMetrics() {
        TradeDetails openBuy = TradeDetails.builder()
                .tradeId("open-1")
                .portfolioId("pf-1")
                .userId("u-1")
                .symbol("INFY")
                .status(TradeStatus.OPEN)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 5, 9, 30))
                        .price(new BigDecimal("1500"))
                        .quantity(10)
                        .build())
                .metrics(TradeMetrics.builder().profitLoss(BigDecimal.ZERO).build())
                .build();

        // Closed trade saved with metrics=null (the addTrade/updateTrade/OMS bug)
        TradeDetails closedLegacy = TradeDetails.builder()
                .tradeId("closed-1")
                .portfolioId("pf-1")
                .userId("u-1")
                .symbol("HDFCBANK")
                .strategy("Breakout")
                .status(TradeStatus.WIN)
                .tradePositionType(TradePositionType.LONG)
                .instrumentInfo(InstrumentInfo.builder().symbol("HDFCBANK").segment(MarketSegment.EQ).build())
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 1, 9, 45))
                        .price(new BigDecimal("1000"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 10, 11, 45))
                        .price(new BigDecimal("1100"))
                        .quantity(10)
                        .build())
                .build();

        when(tradeDetailsService.findByPortfolioIdIn(List.of("pf-1")))
                .thenReturn(List.of(openBuy, closedLegacy));

        // Window covers the exit date (Oct 10), even though entry was earlier (Oct 1)
        MetricsResponse response = service.getMetrics(MetricsFilterRequest.builder()
                .portfolioIds(List.of("pf-1"))
                .dateRange(DateRangeFilter.builder()
                        .startDate(LocalDate.of(2026, 10, 8))
                        .endDate(LocalDate.of(2026, 10, 15))
                        .build())
                .metricTypes(Set.of("PERFORMANCE", "DISTRIBUTION", "RISK", "STRATEGY"))
                .build());

        assertEquals(1, response.getTotalTradesCount());
        assertEquals(1, response.getMetadata().get("excludedOpenTradesCount"));
        assertEquals(0, new BigDecimal("1000").compareTo(response.getPerformanceMetrics().getTotalProfitLoss()));
        assertEquals(0, new BigDecimal("100.00").compareTo(response.getPerformanceMetrics().getWinRate()));
        assertEquals(1, response.getPerformanceMetrics().getLongestWinningStreak());
        assertEquals(0, new BigDecimal("10.00").compareTo(response.getPerformanceMetrics().getTotalProfitLossPercentage()));
        assertEquals(1, response.getDistributionMetrics().getTradesBySession().get("SESSION_0915_1100"));
        assertNotNull(response.getStrategyMetrics().get("Breakout"));
        assertEquals(0, new BigDecimal("1000").compareTo(response.getStrategyMetrics().get("Breakout").getTotalProfitLoss()));
    }

    @Test
    void enforcesUserOwnershipWhenAuthenticated() {
        UserContext.setUserId("user-A");

        TradeDetails userATrade = TradeDetails.builder()
                .tradeId("t-a")
                .portfolioId("pf-shared")
                .userId("user-A")
                .status(TradeStatus.WIN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 1, 9, 30))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 1, 10, 30))
                        .price(new BigDecimal("120"))
                        .quantity(10)
                        .build())
                .build();

        TradeDetails userBTrade = TradeDetails.builder()
                .tradeId("t-b")
                .portfolioId("pf-shared")
                .userId("user-B")
                .status(TradeStatus.LOSS)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 1, 9, 30))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 1, 10, 30))
                        .price(new BigDecimal("50"))
                        .quantity(10)
                        .build())
                .build();

        when(tradeDetailsService.findByPortfolioIdIn(List.of("pf-shared")))
                .thenReturn(List.of(userATrade, userBTrade));

        MetricsResponse response = service.getMetrics(MetricsFilterRequest.builder()
                .portfolioIds(List.of("pf-shared"))
                .dateRange(DateRangeFilter.builder()
                        .startDate(LocalDate.of(2026, 10, 1))
                        .endDate(LocalDate.of(2026, 10, 2))
                        .build())
                .metricTypes(Set.of("PERFORMANCE"))
                .build());

        assertEquals(1, response.getTotalTradesCount());
        assertEquals(0, new BigDecimal("200").compareTo(response.getPerformanceMetrics().getTotalProfitLoss()));
    }

    @Test
    void healsStaleStoredZeroProfitLossWhilePreservingTrueBreakEven() {
        // Closed trade stored with stale ₹0 P&L even though entry=100, exit=125, qty=10 => ₹250
        TradeDetails staleZeroTrade = TradeDetails.builder()
                .tradeId("stale-zero")
                .portfolioId("pf-heal")
                .userId("u-1")
                .symbol("SBIN")
                .status(TradeStatus.BREAK_EVEN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 2, 10, 0))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 2, 14, 0))
                        .price(new BigDecimal("125"))
                        .quantity(10)
                        .build())
                .metrics(TradeMetrics.builder().profitLoss(BigDecimal.ZERO).build())
                .build();

        // Genuine break-even trade (entry=100, exit=100) must remain ₹0
        TradeDetails trueBreakEven = TradeDetails.builder()
                .tradeId("true-be")
                .portfolioId("pf-heal")
                .userId("u-1")
                .symbol("ITC")
                .status(TradeStatus.BREAK_EVEN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 3, 10, 0))
                        .price(new BigDecimal("100"))
                        .quantity(5)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 3, 12, 0))
                        .price(new BigDecimal("100"))
                        .quantity(5)
                        .build())
                .metrics(TradeMetrics.builder().profitLoss(BigDecimal.ZERO).build())
                .build();

        when(tradeDetailsService.findByPortfolioIdIn(List.of("pf-heal")))
                .thenReturn(List.of(staleZeroTrade, trueBreakEven));

        MetricsResponse response = service.getMetrics(MetricsFilterRequest.builder()
                .portfolioIds(List.of("pf-heal"))
                .dateRange(DateRangeFilter.builder()
                        .startDate(LocalDate.of(2026, 10, 1))
                        .endDate(LocalDate.of(2026, 10, 10))
                        .build())
                .metricTypes(Set.of("PERFORMANCE"))
                .build());

        assertEquals(2, response.getTotalTradesCount());
        assertEquals(0, new BigDecimal("250").compareTo(response.getPerformanceMetrics().getTotalProfitLoss()));
        assertEquals(0, new BigDecimal("50.00").compareTo(response.getPerformanceMetrics().getWinRate()));
        assertEquals(0, new BigDecimal("250").compareTo(staleZeroTrade.getMetrics().getProfitLoss()));
        assertEquals(0, BigDecimal.ZERO.compareTo(trueBreakEven.getMetrics().getProfitLoss()));
    }

    @Test
    void includesPartiallyExitedTradeRealizedPnlWhileExcludingFullyUnsoldHoldings() {
        // 5 of 10 shares sold at +50/share => +250 realized; status remains OPEN
        TradeDetails partialOpen = TradeDetails.builder()
                .tradeId("partial-1")
                .portfolioId("pf-partial")
                .userId("u-1")
                .symbol("RELIANCE")
                .status(TradeStatus.OPEN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 1, 10, 0))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 15, 14, 0))
                        .price(new BigDecimal("150"))
                        .quantity(5)
                        .build())
                .build();

        // Completely unsold holding must still be excluded
        TradeDetails unsold = TradeDetails.builder()
                .tradeId("unsold-1")
                .portfolioId("pf-partial")
                .userId("u-1")
                .symbol("TCS")
                .status(TradeStatus.OPEN)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 2, 10, 0))
                        .price(new BigDecimal("3500"))
                        .quantity(4)
                        .build())
                .build();

        when(tradeDetailsService.findByPortfolioIdIn(List.of("pf-partial")))
                .thenReturn(List.of(partialOpen, unsold));

        MetricsResponse response = service.getMetrics(MetricsFilterRequest.builder()
                .portfolioIds(List.of("pf-partial"))
                .dateRange(DateRangeFilter.builder()
                        .startDate(LocalDate.of(2026, 9, 1))
                        .endDate(LocalDate.of(2026, 9, 30))
                        .build())
                .metricTypes(Set.of("PERFORMANCE"))
                .build());

        assertEquals(1, response.getTotalTradesCount());
        assertEquals(1, response.getMetadata().get("excludedOpenTradesCount"));
        assertEquals(0, new BigDecimal("250").compareTo(response.getPerformanceMetrics().getTotalProfitLoss()));
        assertEquals(0, new BigDecimal("50.00").compareTo(response.getPerformanceMetrics().getReturnOnCapital()));
        assertEquals(TradeStatus.OPEN, partialOpen.getStatus());
    }
}
