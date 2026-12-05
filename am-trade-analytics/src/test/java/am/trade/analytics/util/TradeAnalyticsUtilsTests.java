package am.trade.analytics.util;

import am.trade.analytics.client.MarketDataClient;
import am.trade.analytics.client.model.HistoricalMarketDataResponse;
import am.trade.analytics.client.model.MarketData;
import am.trade.analytics.client.model.MarketDataPoint;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TradeAnalyticsUtilsTests {
    @Test
    void cachesSuccessfulHistoricalWindowAndReturnsDefensiveCopies() {
        MarketDataClient client = mock(MarketDataClient.class);
        LocalDateTime from = LocalDateTime.of(2026, 12, 1, 9, 0);
        LocalDateTime to = LocalDateTime.of(2026, 12, 1, 15, 0);
        var point = MarketDataPoint.builder().time(List.of(2026, 12, 1, 9, 0))
                .open(BigDecimal.TEN).high(BigDecimal.TEN).low(BigDecimal.TEN)
                .close(BigDecimal.TEN).volume(1L).build();
        var response = HistoricalMarketDataResponse.builder()
                .data(MarketData.builder().dataPoints(List.of(point)).build()).build();
        when(client.fetchHistoricalData("RELIANCE", from, to, "1H", false)).thenReturn(response);

        var utils = new TradeAnalyticsUtils(client);
        var first = utils.fetchHistoricalPriceData("RELIANCE", from, to);
        first.clear();
        var second = utils.fetchHistoricalPriceData("RELIANCE", from, to);

        assertEquals(1, second.size());
        verify(client, times(1)).fetchHistoricalData("RELIANCE", from, to, "1H", false);
    }
}
