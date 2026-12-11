package am.trade.services.service.impl;

import am.trade.common.models.ExecutionInfo;
import am.trade.common.models.InstrumentInfo;
import am.trade.common.models.TradeModel;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.models.enums.TradeType;
import am.trade.services.metrics.TradeBusinessMetrics;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.TradeDetailsService;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class TradeProcessingServiceCycleSplittingTests {

    @Test
    void splitsReversalFillAndStartsTheNextCycleOnTheOppositeSide() {
        TradeProcessingServiceImpl service = new TradeProcessingServiceImpl(
                mock(TradeDetailsService.class), mock(PortfolioPersistenceService.class),
                mock(TradeBusinessMetrics.class), ObservationRegistry.NOOP, mock(MongoTemplate.class));
        List<TradeModel> executions = List.of(
                execution("sell-1", TradeType.SELL, 505, "100"),
                execution("reverse-buy", TradeType.BUY, 1010, "90"),
                execution("sell-2", TradeType.SELL, 505, "110"));

        List<List<TradeModel>> cycles = service.identifyTradeCycles(executions);

        assertEquals(2, cycles.size());
        assertCycle(cycles.get(0), TradeType.SELL, 505, TradeType.BUY, 505);
        assertCycle(cycles.get(1), TradeType.BUY, 505, TradeType.SELL, 505);
    }

    @Test
    void allocatesExecutionFeesProportionallyAcrossAReversal() {
        TradeProcessingServiceImpl service = new TradeProcessingServiceImpl(
                mock(TradeDetailsService.class), mock(PortfolioPersistenceService.class),
                mock(TradeBusinessMetrics.class), ObservationRegistry.NOOP, mock(MongoTemplate.class));
        TradeModel reversal = execution("reverse-buy", TradeType.BUY, 10, "90");
        reversal.setCharges(TradeModel.Charges.builder().totalTaxes(new BigDecimal("12.00")).build());

        List<List<TradeModel>> cycles = service.identifyTradeCycles(List.of(
                execution("sell-1", TradeType.SELL, 5, "100"), reversal));

        assertEquals(2, cycles.size());
        assertEquals(0, new BigDecimal("6.00").compareTo(cycles.get(0).get(1).getCharges().getTotalTaxes()));
        assertEquals(0, new BigDecimal("6.00").compareTo(cycles.get(1).get(0).getCharges().getTotalTaxes()));
    }

    @Test
    void fullyClosedReversalProducesClosedTradesAndStableIdsOnReimport() {
        TradeProcessingServiceImpl service = new TradeProcessingServiceImpl(
                mock(TradeDetailsService.class), mock(PortfolioPersistenceService.class),
                mock(TradeBusinessMetrics.class), ObservationRegistry.NOOP, mock(MongoTemplate.class));
        List<TradeModel> executions = List.of(
                execution("sell-1", TradeType.SELL, 505, "100"),
                execution("reverse-buy", TradeType.BUY, 1010, "90"),
                execution("sell-2", TradeType.SELL, 505, "110"));

        List<am.trade.common.models.TradeDetails> firstImport =
                service.processTradeModels(executions, "portfolio", "owner");
        List<am.trade.common.models.TradeDetails> reimport =
                service.processTradeModels(executions, "portfolio", "owner");

        assertEquals(2, firstImport.size());
        assertTrue(firstImport.stream().noneMatch(t -> t.getStatus() == TradeStatus.OPEN));
        assertEquals(505, firstImport.get(0).getEntryInfo().getQuantity());
        assertEquals(505, firstImport.get(0).getExitInfo().getQuantity());
        assertEquals(firstImport.stream().map(am.trade.common.models.TradeDetails::getTradeId).toList(),
                reimport.stream().map(am.trade.common.models.TradeDetails::getTradeId).toList());
    }

    private static void assertCycle(List<TradeModel> cycle,
            TradeType firstSide, int firstQuantity, TradeType secondSide, int secondQuantity) {
        assertEquals(firstSide, cycle.get(0).getBasicInfo().getTradeType());
        assertEquals(firstQuantity, cycle.get(0).getExecutionInfo().getQuantity());
        assertEquals(secondSide, cycle.get(1).getBasicInfo().getTradeType());
        assertEquals(secondQuantity, cycle.get(1).getExecutionInfo().getQuantity());
    }

    private static TradeModel execution(String id, TradeType side, int quantity, String price) {
        return TradeModel.builder()
                .basicInfo(TradeModel.BasicInfo.builder()
                        .tradeId(id)
                        .orderExecutionTime(LocalDateTime.parse("2026-01-01T10:00:00"))
                        .tradeType(side)
                        .build())
                .instrumentInfo(InstrumentInfo.builder().symbol("TEST").build())
                .executionInfo(ExecutionInfo.builder()
                        .tradeType(side)
                        .quantity(quantity)
                        .price(new BigDecimal(price))
                        .build())
                .build();
    }
}
