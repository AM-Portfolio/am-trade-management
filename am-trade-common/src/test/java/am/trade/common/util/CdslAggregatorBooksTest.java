package am.trade.common.util;

import am.trade.common.models.PortfolioMetrics;
import am.trade.common.models.PortfolioModel;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CdslAggregatorBooksTest {

    @Test
    void looksLikeCdslAggregator_brokerOrName() {
        assertTrue(CdslAggregatorBooks.looksLikeCdslAggregator("CDSL CAS", "CDSL"));
        assertTrue(CdslAggregatorBooks.looksLikeCdslAggregator("cdsl cas", null));
        assertTrue(CdslAggregatorBooks.looksLikeCdslAggregator(null, "CDSL"));
        assertFalse(CdslAggregatorBooks.looksLikeCdslAggregator("Zerodha", "ZERODHA"));
        assertFalse(CdslAggregatorBooks.looksLikeCdslAggregator("Mutual Funds", "CAS_DEMAT"));
    }

    @Test
    void isEmptyTradeShell_requiresNoTradesAndNoValue() {
        assertTrue(CdslAggregatorBooks.isEmptyTradeShell(
                PortfolioModel.builder().portfolioId("p1").name("CDSL CAS").build()));
        assertFalse(CdslAggregatorBooks.isEmptyTradeShell(
                PortfolioModel.builder()
                        .portfolioId("p2")
                        .tradeIds(List.of("t1"))
                        .build()));
        assertFalse(CdslAggregatorBooks.isEmptyTradeShell(
                PortfolioModel.builder()
                        .portfolioId("p3")
                        .metrics(PortfolioMetrics.builder().totalValue(BigDecimal.TEN).build())
                        .build()));
    }
}
