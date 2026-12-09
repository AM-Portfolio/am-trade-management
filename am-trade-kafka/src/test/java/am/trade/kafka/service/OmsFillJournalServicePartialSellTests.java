package am.trade.kafka.service;

import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.PortfolioModel;
import am.trade.common.models.TradeDetails;
import am.trade.kafka.model.OmsFillEvent;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.services.publisher.TradeHoldingEventPublisher;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.PortfolioSyncInstrumentResolver;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.TradeProcessingService;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import am.trade.models.kafka.PortfolioSyncEvent;
import java.util.function.Supplier;
import org.mockito.ArgumentCaptor;

class OmsFillJournalServicePartialSellTests {

    @Test
    void partialSellSplitsClosedLotAtFillTimestampAndPreservesRemainingOpenShares() {
        PortfolioPersistenceService portfolioPersistence = mock(PortfolioPersistenceService.class);
        TradeDetailsService tradeDetailsService = mock(TradeDetailsService.class);
        TradeProcessingService tradeProcessingService = mock(TradeProcessingService.class);
        TradeHoldingEventPublisher publisher = mock(TradeHoldingEventPublisher.class);
        PortfolioSyncInstrumentResolver resolver = mock(PortfolioSyncInstrumentResolver.class);
        CacheManager cacheManager = mock(CacheManager.class);

        OmsSellJournal journal = mock(OmsSellJournal.class);
        OmsFillJournalService service = new OmsFillJournalService(
                portfolioPersistence,
                tradeDetailsService,
                tradeProcessingService,
                publisher,
                resolver,
                cacheManager,
                journal);

        List<TradeDetails> store = new ArrayList<>();
        TradeDetails openBuy = TradeDetails.builder()
                .tradeId("buy-10")
                .sourceOrderId("ord-buy-1")
                .portfolioId("pf-oms")
                .symbol("RELIANCE")
                .userId("u-1")
                .status(TradeStatus.OPEN)
                .tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder()
                        .timestamp(LocalDateTime.of(2026, 9, 1, 10, 0))
                        .price(new BigDecimal("100"))
                        .quantity(10)
                        .totalValue(new BigDecimal("1000"))
                        .fees(new BigDecimal("20"))
                        .build())
                .build();
        store.add(openBuy);

        when(portfolioPersistence.findByPortfolioId("pf-oms"))
                .thenReturn(Optional.of(PortfolioModel.builder().portfolioId("pf-oms").ownerId("u-1").name("Main").build()));
        when(tradeDetailsService.findModelsByUserIdAndPortfolioIdAndSymbolInIgnoreCase("u-1", "pf-oms", List.of("RELIANCE")))
                .thenAnswer(inv -> List.copyOf(store));
        doAnswer(inv -> {
            Supplier<OmsSellJournal.Plan> factory = inv.getArgument(2);
            OmsSellJournal.Plan plan = factory.get();
            for (TradeDetails saved : plan.after()) {
                store.removeIf(t -> saved.getTradeId().equals(t.getTradeId()));
                store.add(saved);
            }
            publisher.publishHoldingUpdateAndWait(plan.holdingUpdate());
            return null;
        }).when(journal).apply(any(), any(), any());

        // Sep 15: Sell 5 of 10 shares @ 150 (+250 gross, -10 fees => 240 net)
        OmsFillEvent sepSell = OmsFillEvent.builder()
                .orderId("ord-sell-sep")
                .id("pf-oms")
                .ownerId("u-1")
                .symbol("RELIANCE")
                .action("SELL")
                .quantity("5")
                .price("150")
                .timestamp("2026-09-15T10:30:00+05:30")
                .build();
        service.apply(sepSell);

        TradeDetails sepClosed = store.stream()
                .filter(t -> !"buy-10".equals(t.getTradeId()))
                .findFirst()
                .orElseThrow();
        TradeDetails remainingOpen = store.stream()
                .filter(t -> "buy-10".equals(t.getTradeId()))
                .findFirst()
                .orElseThrow();

        assertEquals(TradeStatus.WIN, sepClosed.getStatus());
        assertEquals(5, sepClosed.getEntryInfo().getQuantity());
        assertEquals(5, sepClosed.getExitInfo().getQuantity());
        assertEquals(LocalDateTime.of(2026, 9, 15, 10, 30), sepClosed.getExitInfo().getTimestamp());
        assertEquals(0, new BigDecimal("240").compareTo(sepClosed.getMetrics().getProfitLoss()));

        assertEquals(TradeStatus.OPEN, remainingOpen.getStatus());
        assertEquals(5, remainingOpen.getEntryInfo().getQuantity());
        assertNull(remainingOpen.getExitInfo());

        // Oct 5: Sell remaining 5 shares @ 180 (+400 gross, -10 remaining fees => 390 net)
        OmsFillEvent octSell = OmsFillEvent.builder()
                .orderId("ord-sell-oct")
                .id("pf-oms")
                .ownerId("u-1")
                .symbol("RELIANCE")
                .action("SELL")
                .quantity("5")
                .price("180")
                .timestamp("2026-10-05T11:15:00+05:30")
                .build();
        service.apply(octSell);

        assertEquals(TradeStatus.WIN, remainingOpen.getStatus());
        assertNotNull(remainingOpen.getExitInfo());
        assertEquals(5, remainingOpen.getExitInfo().getQuantity());
        assertEquals(LocalDateTime.of(2026, 10, 5, 11, 15), remainingOpen.getExitInfo().getTimestamp());
        assertEquals(0, new BigDecimal("390").compareTo(remainingOpen.getMetrics().getProfitLoss()));
        // September lot timestamp & P&L remained isolated
        assertEquals(LocalDateTime.of(2026, 9, 15, 10, 30), sepClosed.getExitInfo().getTimestamp());
        assertEquals(0, new BigDecimal("240").compareTo(sepClosed.getMetrics().getProfitLoss()));
        var events = ArgumentCaptor.forClass(PortfolioSyncEvent.class);
        verify(publisher, times(2)).publishHoldingUpdateAndWait(events.capture());
        for (PortfolioSyncEvent event : events.getAllValues()) {
            assertEquals("SELL", event.getAction());
            assertEquals(1, event.getEquities().size());
            assertEquals(BigDecimal.valueOf(5), event.getEquities().get(0).getSellQuantity());
        }
    }
}
