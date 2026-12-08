package am.trade.api.service.impl;

import am.trade.api.dto.MetricsResponse;
import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.TradeDetails;
import am.trade.dashboard.service.metrics.PerformanceMetricsService;
import am.trade.services.service.TradeDetailsService;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class TradeMetricsTrendTests {
    @Test
    void readsTheRangeOnceAndKeepsUndatedTradesInEveryBucket() {
        TradeDetailsService trades = mock(TradeDetailsService.class);
        var performance = mock(PerformanceMetricsService.class);
        var service = new TradeMetricsServiceImpl(trades, performance, null, null, null, null, null);
        LocalDate jan = LocalDate.of(2026, 1, 1);
        LocalDate feb = jan.plusMonths(1);
        LocalDate mar = feb.plusMonths(1);
        LocalDate end = mar.plusDays(2);
        List<String> portfolios = List.of("fixture");
        var januaryTrade = datedTrade("january", jan);
        var februaryTrade = datedTrade("february", feb);
        var endTrade = datedTrade("end", end);
        var undatedTrade = TradeDetails.builder().tradeId("legacy").build();
        when(trades.findByPortfolioIdInAndEntryInfoTimestampBetween(
                portfolios, jan.atStartOfDay(), end.atTime(LocalTime.MAX)))
                .thenReturn(List.of(endTrade, januaryTrade, februaryTrade));
        when(trades.findByPortfolioIdIn(portfolios))
                .thenReturn(List.of(undatedTrade, januaryTrade, undatedTrade));

        var trends = service.getMetricsTrends(portfolios, Set.of("PERFORMANCE"), jan, end, "MONTH");

        assertEquals(List.of("JANUARY 2026", "FEBRUARY 2026", "MARCH 2026"), List.copyOf(trends.keySet()));
        assertEquals(List.of(2, 2, 2), trends.values().stream()
                .flatMap(List::stream).map(MetricsResponse::getTotalTradesCount).toList());
        assertEquals(end, trends.get("MARCH 2026").get(0).getEndDate());
        verify(performance).calculateMetrics(List.of(januaryTrade, undatedTrade));
        verify(performance).calculateMetrics(List.of(februaryTrade, undatedTrade));
        verify(performance).calculateMetrics(List.of(endTrade, undatedTrade));
        verify(trades).findByPortfolioIdInAndEntryInfoTimestampBetween(
                portfolios, jan.atStartOfDay(), end.atTime(LocalTime.MAX));
        verify(trades).findByPortfolioIdIn(portfolios);
        verifyNoMoreInteractions(trades);
    }

    private TradeDetails datedTrade(String id, LocalDate date) {
        return TradeDetails.builder().tradeId(id)
                .entryInfo(EntryExitInfo.builder().timestamp(date.atStartOfDay()).build())
                .build();
    }
}
