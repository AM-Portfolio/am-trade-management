package am.trade.kafka.service;

import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.PortfolioMetrics;
import am.trade.common.models.TradeDetails;
import am.trade.kafka.model.OmsFillEvent;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.models.kafka.PortfolioSyncEvent;
import am.trade.persistence.entity.PortfolioEntity;
import am.trade.persistence.mapper.PortfolioMapper;
import am.trade.persistence.mapper.TradeDetailsMapper;
import am.trade.persistence.repository.PortfolioRepository;
import am.trade.persistence.repository.TradeDetailsRepository;
import am.trade.persistence.repository.TradeDetailsRepositoryCustomImpl;
import am.trade.services.publisher.TradeHoldingEventPublisher;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.PortfolioSyncInstrumentResolver;
import am.trade.services.service.impl.TradeDetailsServiceImpl;
import am.trade.services.service.impl.TradeProcessingServiceImpl;
import com.mongodb.client.MongoClients;
import io.micrometer.observation.ObservationRegistry;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.ArgumentCaptor;
import org.springframework.cache.support.NoOpCacheManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.repository.support.MongoRepositoryFactory;
import org.springframework.data.repository.core.support.RepositoryComposition.RepositoryFragments;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@EnabledIfSystemProperty(named = "oms.test.mongo.url", matches = ".+")
class OmsSellJournalMongoTests {
    @Test
    void resumesAfterPartialWriteAndBrokerFailureWithoutRepeatingSalesOrCounterDeltas() {
        try (var client = MongoClients.create(System.getProperty("oms.test.mongo.url"))) {
            var mongo = new MongoTemplate(client, "oms_sell_test_" + UUID.randomUUID().toString().replace("-", ""));
            try {
                runSellScenarios(mongo);
            } finally {
                mongo.getDb().drop();
            }
        }
    }

    private static void runSellScenarios(MongoTemplate mongo) {
        var factory = new MongoRepositoryFactory(mongo);
        var customQueries = new TradeDetailsRepositoryCustomImpl();
        ReflectionTestUtils.setField(customQueries, "mongoTemplate", mongo);
        var repository = factory.getRepository(TradeDetailsRepository.class, RepositoryFragments.just(customQueries));
        var portfolios = factory.getRepository(PortfolioRepository.class);
        var mapper = new TradeDetailsMapper();
        var portfolioService = new PortfolioPersistenceService(portfolios, new PortfolioMapper(mapper), mapper);
        var tradeService = spy(new TradeDetailsServiceImpl(repository, mapper, mongo));
        var processing = new TradeProcessingServiceImpl(
                tradeService, portfolioService, null, ObservationRegistry.NOOP, mongo);
        var publisher = mock(TradeHoldingEventPublisher.class);
        var journal = new OmsSellJournal(mongo, tradeService, processing, publisher);
        var fills = new OmsFillJournalService(portfolioService, tradeService, processing, publisher,
                mock(PortfolioSyncInstrumentResolver.class), new NoOpCacheManager(), journal);

        portfolios.save(PortfolioEntity.builder().portfolioId("paper").ownerId("owner")
                .currentCapital(new BigDecimal("1000"))
                .metrics(PortfolioMetrics.builder().totalTrades(2).openPositions(2)
                        .totalProfit(new BigDecimal("12.50")).totalLoss(new BigDecimal("2.50")).build())
                .build());
        tradeService.saveTradeDetails(buy("first", 1));
        tradeService.saveTradeDetails(buy("second", 2));

        var liveTradeService = new TradeDetailsServiceImpl(repository, mapper, mongo);
        doAnswer(invocation -> {
            List<TradeDetails> before = invocation.getArgument(0);
            List<TradeDetails> after = invocation.getArgument(1);
            liveTradeService.saveOmsSellTrades(before,
                    after.stream().filter(t -> t.getStatus() != TradeStatus.OPEN).toList(),
                    invocation.getArgument(2));
            throw new IllegalStateException("stop after writing the closed slice");
        }).doCallRealMethod().when(tradeService).saveOmsSellTrades(anyList(), anyList(), anyLong());
        doThrow(new IllegalStateException("broker unavailable"))
                .doNothing().when(publisher).publishHoldingUpdateAndWait(any());

        OmsFillEvent partial = sell("sell-five", 5);
        assertThrows(IllegalStateException.class, () -> fills.apply(partial));
        assertEquals(10, quantity(tradeService, "first"));
        assertThrows(IllegalStateException.class, () -> fills.apply(partial));
        assertEquals(5, quantity(tradeService, "first"));
        assertEquals(3, metrics(portfolios).getTotalTrades());
        assertEquals(2, metrics(portfolios).getOpenPositions());

        // Another sell first resumes publishing the pending event, then closes the remaining FIFO lot.
        OmsFillEvent finalSale = sell("sell-rest", 5);
        fills.apply(finalSale);
        fills.apply(partial);
        fills.apply(finalSale);
        assertEquals(TradeStatus.WIN, tradeService.findModelByTradeId("first").orElseThrow().getStatus());
        assertEquals(TradeStatus.OPEN, tradeService.findModelByTradeId("second").orElseThrow().getStatus());
        assertEquals(10, quantity(tradeService, "second"));
        assertEquals(3, repository.count());
        assertEquals(3, metrics(portfolios).getTotalTrades());
        assertEquals(1, metrics(portfolios).getOpenPositions());
        assertEquals(2, metrics(portfolios).getWinningTrades());
        assertEquals(0, new BigDecimal("262.50").compareTo(metrics(portfolios).getTotalProfit()));
        assertEquals(0, new BigDecimal("260").compareTo(metrics(portfolios).getNetProfitLoss()));

        var events = ArgumentCaptor.forClass(PortfolioSyncEvent.class);
        verify(publisher, times(3)).publishHoldingUpdateAndWait(events.capture());
        assertEquals(events.getAllValues().get(0).getEventId(), events.getAllValues().get(1).getEventId());
        for (PortfolioSyncEvent event : events.getAllValues()) {
            assertEquals("SELL", event.getAction());
            assertEquals(1, event.getEquities().size());
            assertEquals(0, BigDecimal.valueOf(5).compareTo(event.getEquities().get(0).getSellQuantity()));
        }
    }

    private static PortfolioMetrics metrics(PortfolioRepository portfolios) {
        return portfolios.findById("paper").orElseThrow().getMetrics();
    }

    private static int quantity(TradeDetailsServiceImpl trades, String id) {
        return trades.findModelByTradeId(id).orElseThrow().getEntryInfo().getQuantity();
    }

    private static TradeDetails buy(String id, int day) {
        return TradeDetails.builder().tradeId(id).sourceOrderId(id).portfolioId("paper").userId("owner")
                .symbol("FIXTURE").status(TradeStatus.OPEN).tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder().quantity(10).price(BigDecimal.valueOf(100))
                        .timestamp(LocalDateTime.of(2026, 10, day, 10, 0)).build()).build();
    }

    private static OmsFillEvent sell(String id, int qty) {
        return OmsFillEvent.builder().id("paper").ownerId("owner").orderId(id).symbol("FIXTURE")
                .action("SELL").quantity(Integer.toString(qty)).price("125")
                .timestamp("2026-10-03T10:00:00+05:30").build();
    }
}
