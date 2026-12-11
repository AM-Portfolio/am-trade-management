package am.trade.kafka.consumer;

import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.InstrumentInfo;
import am.trade.common.models.TradeDetails;
import am.trade.kafka.service.KafkaIdempotencyService;
import am.trade.models.enums.TradeStatus;
import am.trade.models.kafka.PortfolioSyncEvent;
import am.trade.services.publisher.TradeHoldingEventPublisher;
import am.trade.services.service.PortfolioSyncInstrumentResolver;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.TradeProcessingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.Acknowledgment;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentCaptor.forClass;

class TradeConsumerServicePortfolioSnapshotTests {

    @Test
    void publishesEmptyReplacementSnapshotWhenAllImportedTradesAreClosed() throws Exception {
        TradeDetails closed = trade("closed", TradeStatus.WIN, 10, 10);
        PortfolioSyncEvent event = consumeWithSavedTrades(List.of(closed));

        assertEquals("REPLACE_ALL", event.getAction());
        assertTrue(event.getEquities().isEmpty());
    }

    @Test
    void snapshotContainsOnlyTheRemainingQuantityOfOpenPartialTrade() throws Exception {
        TradeDetails partiallySold = trade("partial", TradeStatus.OPEN, 10, 4);
        PortfolioSyncEvent event = consumeWithSavedTrades(List.of(partiallySold));

        assertEquals("REPLACE_ALL", event.getAction());
        assertEquals(1, event.getEquities().size());
        assertEquals(0, new BigDecimal("6").compareTo(event.getEquities().get(0).getQuantity()));
    }

    private static PortfolioSyncEvent consumeWithSavedTrades(List<TradeDetails> savedTrades) throws Exception {
        String eventId = UUID.randomUUID().toString();
        TradeProcessingService processing = mock(TradeProcessingService.class);
        TradeDetailsService details = mock(TradeDetailsService.class);
        TradeHoldingEventPublisher publisher = mock(TradeHoldingEventPublisher.class);
        TradeConsumerService consumer = new TradeConsumerService(new ObjectMapper(), processing, details,
                publisher, mock(PortfolioSyncInstrumentResolver.class), mock(KafkaIdempotencyService.class));
        when(processing.processTradeModels(anyList(), eq("portfolio"), eq("owner"))).thenReturn(savedTrades);
        when(details.saveAllTradeDetails(anyList())).thenAnswer(invocation -> invocation.getArgument(0));

        consumer.consume("{\"id\":\"" + eventId + "\",\"portfolioId\":\"portfolio\","
                + "\"userId\":\"owner\",\"trades\":[]}", mock(Acknowledgment.class));

        var captured = forClass(PortfolioSyncEvent.class);
        verify(publisher).publishHoldingUpdate(captured.capture());
        if (!savedTrades.isEmpty()) {
            verify(details).deleteSupersededImportedCycles(eq("portfolio"), eq("owner"),
                    org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.anyList(), anyList());
        }
        return captured.getValue();
    }

    private static TradeDetails trade(String id, TradeStatus status, int entryQuantity, int exitQuantity) {
        return TradeDetails.builder()
                .tradeId(id)
                .portfolioId("portfolio")
                .userId("owner")
                .instrumentInfo(InstrumentInfo.builder().symbol("TEST").build())
                .status(status)
                .entryInfo(EntryExitInfo.builder()
                        .quantity(entryQuantity)
                        .price(new BigDecimal("100"))
                        .timestamp(LocalDateTime.parse("2026-01-01T10:00:00"))
                        .build())
                .exitInfo(EntryExitInfo.builder()
                        .quantity(exitQuantity)
                        .price(new BigDecimal("110"))
                        .timestamp(LocalDateTime.parse("2026-01-01T11:00:00"))
                        .build())
                .build();
    }
}
