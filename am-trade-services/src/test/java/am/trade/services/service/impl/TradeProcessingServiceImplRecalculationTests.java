package am.trade.services.service.impl;

import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.PortfolioModel;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import am.trade.services.metrics.TradeBusinessMetrics;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.TradeDetailsService;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TradeProcessingServiceImplRecalculationTests {

    @Test
    void processTradeDetailsSkipsIncompleteClosedTradeInsteadOfThrowingNpe() {
        TradeDetailsService tradeDetailsService = mock(TradeDetailsService.class);
        PortfolioPersistenceService portfolioPersistenceService = mock(PortfolioPersistenceService.class);
        TradeBusinessMetrics tradeBusinessMetrics = mock(TradeBusinessMetrics.class);
        MongoTemplate mongoTemplate = mock(MongoTemplate.class);

        TradeProcessingServiceImpl service = new TradeProcessingServiceImpl(
                tradeDetailsService,
                portfolioPersistenceService,
                tradeBusinessMetrics,
                ObservationRegistry.NOOP,
                mongoTemplate);

        // Legacy closed record missing entryInfo price => computeRealizedTradeMetrics returns null
        TradeDetails incompleteClosed = TradeDetails.builder()
                .tradeId("t-incomplete")
                .portfolioId("pf-recalc")
                .status(TradeStatus.WIN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 1, 10, 0))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 2, 10, 0))
                        .price(new BigDecimal("120"))
                        .quantity(10)
                        .build())
                .build();

        TradeDetails validClosed = TradeDetails.builder()
                .tradeId("t-valid")
                .portfolioId("pf-recalc")
                .status(TradeStatus.WIN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 3, 10, 0))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 3, 12, 0))
                        .price(new BigDecimal("125"))
                        .quantity(10)
                        .build())
                .build();

        PortfolioModel existing = PortfolioModel.builder()
                .portfolioId("pf-recalc")
                .ownerId("u-1")
                .tradeIds(List.of("t-incomplete", "t-valid"))
                .build();

        when(portfolioPersistenceService.findByPortfolioId("pf-recalc")).thenReturn(Optional.of(existing));
        when(tradeDetailsService.findModelsByTradeIds(any())).thenReturn(List.of(incompleteClosed, validClosed));
        when(portfolioPersistenceService.savePortfolio(any())).thenAnswer(inv -> inv.getArgument(0));

        assertDoesNotThrow(() -> service.processTradeDetails(
                List.of("t-incomplete", "t-valid"), "pf-recalc", "u-1"));

        assertNotNull(validClosed.getMetrics());
        assertEquals(0, new BigDecimal("250").compareTo(validClosed.getMetrics().getProfitLoss()));
        assertEquals(0, BigDecimal.ZERO.compareTo(existing.getMetrics().getTotalValue()));
        assertEquals(0, new BigDecimal("250").compareTo(existing.getMetrics().getNetProfitLoss()));
        verify(tradeDetailsService).saveAllTradeDetails(List.of(validClosed));
    }

    @Test
    void realizedMetricsReplaceStaleZeroAndPreserveBreakEven() {
        TradeDetails staleZero = TradeDetails.builder()
                .tradeId("stale")
                .status(TradeStatus.BREAK_EVEN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 10, 10, 0))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 10, 15, 0))
                        .price(new BigDecimal("125"))
                        .quantity(10)
                        .build())
                .metrics(TradeMetrics.builder().profitLoss(BigDecimal.ZERO).build())
                .build();

        TradeDetails genuineBreakEven = TradeDetails.builder()
                .tradeId("be")
                .status(TradeStatus.BREAK_EVEN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 11, 10, 0))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 11, 15, 0))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .build())
                .metrics(TradeMetrics.builder().profitLoss(BigDecimal.ZERO).build())
                .build();

        TradeProcessingServiceImpl.populateRealizedTradeMetrics(staleZero);
        TradeProcessingServiceImpl.populateRealizedTradeMetrics(genuineBreakEven);

        assertEquals(0, new BigDecimal("250").compareTo(staleZero.getMetrics().getProfitLoss()));
        assertEquals(TradeStatus.WIN, staleZero.getStatus());
        assertEquals(0, BigDecimal.ZERO.compareTo(genuineBreakEven.getMetrics().getProfitLoss()));
        assertEquals(TradeStatus.BREAK_EVEN, genuineBreakEven.getStatus());
    }
}
