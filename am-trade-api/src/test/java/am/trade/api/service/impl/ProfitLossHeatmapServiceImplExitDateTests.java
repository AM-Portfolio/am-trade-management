package am.trade.api.service.impl;

import am.trade.services.service.TradeDetailsService;
import com.am.security.context.UserContext;
import org.junit.jupiter.api.AfterEach;
import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.ProfitLossHeatmapData;
import am.trade.common.models.PeriodProfitLossData;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProfitLossHeatmapServiceImplExitDateTests {

    @AfterEach
    void clearUser() {
        UserContext.clear();
    }

    @Test
    void heatmapAttributesCrossMonthTradeToRealizedExitDateNotEntryDate() {
        UserContext.setUserId("owner");
        TradeDetailsService tradeDetailsService = mock(TradeDetailsService.class);
        ProfitLossHeatmapServiceImpl service = new ProfitLossHeatmapServiceImpl(tradeDetailsService);

        TradeDetails crossMonthClosed = TradeDetails.builder()
                .tradeId("cross-1")
                .portfolioId("pf-heat")
                .symbol("RELIANCE")
                .status(TradeStatus.WIN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 28, 10, 0))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 2, 14, 30))
                        .price(new BigDecimal("125"))
                        .quantity(10)
                        .build())
                // Also verify stale stored zero gets self-healed to ₹250
                .metrics(TradeMetrics.builder().profitLoss(new BigDecimal("500")).build())
                .build();

        TradeDetails openHolding = TradeDetails.builder()
                .tradeId("open-1")
                .portfolioId("pf-heat")
                .symbol("TCS")
                .status(TradeStatus.OPEN)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 15, 11, 0))
                        .price(new BigDecimal("3500"))
                        .quantity(2)
                        .build())
                .build();

        TradeDetails partial = TradeDetails.builder()
                .status(TradeStatus.OPEN)
                .entryInfo(crossMonthClosed.getEntryInfo())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 10, 3, 14, 30))
                        .price(new BigDecimal("125"))
                        .quantity(5)
                        .build())
                .metrics(TradeMetrics.builder().profitLoss(new BigDecimal("500")).build())
                .build();
        when(tradeDetailsService.findModelsByUserIdAndPortfolioId("owner", "pf-heat"))
                .thenReturn(List.of(crossMonthClosed, openHolding, partial));

        ProfitLossHeatmapData septemberDaily = service.getDailyHeatmap("pf-heat", 2026, 9, false);
        assertEquals(0, BigDecimal.ZERO.compareTo(septemberDaily.getTotalProfitLoss()));
        assertTrue(septemberDaily.getPeriodData().isEmpty());

        ProfitLossHeatmapData octoberDaily = service.getDailyHeatmap("pf-heat", 2026, 10, false);
        assertEquals(0, new BigDecimal("375").compareTo(octoberDaily.getTotalProfitLoss()));
        assertEquals(2, octoberDaily.getPeriodData().size());
        assertEquals(List.of("2026-10-02", "2026-10-03"), octoberDaily.getPeriodData().stream()
                .map(PeriodProfitLossData::getPeriodId).sorted().toList());

        ProfitLossHeatmapData fyMonthly = service.getMonthlyHeatmap("pf-heat", 2026, false);
        assertEquals(1, fyMonthly.getPeriodData().size());
        assertEquals("2026-10", fyMonthly.getPeriodData().get(0).getPeriodId());
        assertEquals(0, new BigDecimal("375").compareTo(fyMonthly.getTotalProfitLoss()));
    }
}

