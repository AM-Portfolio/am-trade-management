package am.trade.api.service.impl;

import am.trade.api.dto.MetricsResponse;
import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.TradeDetails;
import am.trade.dashboard.service.metrics.PerformanceMetricsService;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.services.service.TradeDetailsService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class TradeMetricsTrendTests {
    @Test
    void readsOnceGroupsByRealizedDateAndExcludesOpenOrUnsoldTrades() {
        TradeDetailsService trades = mock(TradeDetailsService.class);
        var performance = mock(PerformanceMetricsService.class);
        var service = new TradeMetricsServiceImpl(trades, performance, null, null, null, null, null);
        LocalDate jan = LocalDate.of(2026, 1, 1);
        LocalDate feb = jan.plusMonths(1);
        LocalDate mar = feb.plusMonths(1);
        LocalDate end = mar.plusDays(2);
        List<String> portfolios = List.of("fixture");

        var januaryTrade = closedTrade("january", jan);
        var februaryTrade = closedTrade("february", feb);
        var endTrade = closedTrade("end", end);
        var openHolding = TradeDetails.builder()
                .tradeId("open-holding")
                .status(TradeStatus.OPEN)
                .entryInfo(EntryExitInfo.builder().timestamp(jan.atStartOfDay()).price(BigDecimal.TEN).quantity(5).build())
                .build();
        var undatedHolding = TradeDetails.builder()
                .tradeId("legacy-unsold")
                .status(TradeStatus.OPEN)
                .build();

        when(trades.findByPortfolioIdIn(portfolios))
                .thenReturn(List.of(endTrade, openHolding, januaryTrade, undatedHolding, februaryTrade));

        var trends = service.getMetricsTrends(portfolios, Set.of("PERFORMANCE"), jan, end, "MONTH");

        assertEquals(List.of("JANUARY 2026", "FEBRUARY 2026", "MARCH 2026"), List.copyOf(trends.keySet()));
        assertEquals(List.of(1, 1, 1), trends.values().stream()
                .flatMap(List::stream).map(MetricsResponse::getTotalTradesCount).toList());
        assertEquals(end, trends.get("MARCH 2026").get(0).getEndDate());
        verify(performance).calculateMetrics(List.of(januaryTrade));
        verify(performance).calculateMetrics(List.of(februaryTrade));
        verify(performance).calculateMetrics(List.of(endTrade));
        verify(trades).findByPortfolioIdIn(portfolios);
        verifyNoMoreInteractions(trades);
    }

    private TradeDetails closedTrade(String id, LocalDate date) {
        return TradeDetails.builder()
                .tradeId(id)
                .status(TradeStatus.WIN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(date.atTime(9, 30))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(date.atTime(10, 30))
                        .price(new BigDecimal("110"))
                        .quantity(10)
                        .build())
                .build();
    }
}
