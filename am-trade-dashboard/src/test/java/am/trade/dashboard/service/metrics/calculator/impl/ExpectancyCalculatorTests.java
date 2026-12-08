package am.trade.dashboard.service.metrics.calculator.impl;

import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ExpectancyCalculatorTests {

    private final ExpectancyCalculator calculator = new ExpectancyCalculator();

    @Test
    void ignoresTradesWithoutProfitLossWhenCalculatingProbabilities() {
        List<TradeDetails> trades = List.of(
                trade("100"),
                trade("-50"),
                TradeDetails.builder().build());

        assertEquals(new BigDecimal("25.0000"), calculator.calculate(trades));
    }

    @Test
    void returnsZeroWhenNoTradesHaveProfitLoss() {
        List<TradeDetails> trades = List.of(
                TradeDetails.builder().build(),
                TradeDetails.builder().metrics(TradeMetrics.builder().build()).build());

        assertEquals(BigDecimal.ZERO, calculator.calculate(trades));
    }

    private static TradeDetails trade(String profitLoss) {
        return TradeDetails.builder()
                .metrics(TradeMetrics.builder()
                        .profitLoss(new BigDecimal(profitLoss))
                        .build())
                .build();
    }
}
