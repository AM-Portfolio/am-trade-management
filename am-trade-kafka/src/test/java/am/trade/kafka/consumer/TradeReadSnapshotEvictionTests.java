package am.trade.kafka.consumer;

import am.trade.kafka.service.KafkaIdempotencyService;
import am.trade.services.publisher.TradeHoldingEventPublisher;
import am.trade.services.service.PortfolioService;
import am.trade.common.models.PortfolioModel;
import am.trade.services.service.PortfolioSyncInstrumentResolver;
import am.trade.services.service.TradeDetailsService;
import am.trade.services.service.TradeProcessingService;
import am.trade.services.service.TradeSummaryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.kafka.support.Acknowledgment;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class TradeReadSnapshotEvictionTests {
    @Test
    void ignoredPortfolioEchoDoesNotClearReadSnapshots() throws Exception {
        CacheManager caches = mock(CacheManager.class);
        var consumer = new PortfolioUpdateConsumerService(new ObjectMapper(),
                mock(TradeDetailsService.class), mock(PortfolioService.class),
                mock(TradeProcessingService.class), mock(TradeSummaryService.class),
                mock(PortfolioSyncInstrumentResolver.class), caches);
        Acknowledgment acknowledgment = mock(Acknowledgment.class);

        consumer.consume("{\"source\":\"TRADE\"}", acknowledgment);

        verify(acknowledgment).acknowledge();
        verifyNoInteractions(caches);
    }

    @Test
    void processedPortfolioUpdateClearsReadSnapshots() throws Exception {
        CacheManager caches = mock(CacheManager.class);
        Cache snapshot = mock(Cache.class);
        when(caches.getCache("tradeReadSnapshot")).thenReturn(snapshot);
        PortfolioService portfolios = mock(PortfolioService.class);
        when(portfolios.findByPortfolioId("portfolio"))
                .thenReturn(Optional.of(PortfolioModel.builder()
                        .portfolioId("portfolio").ownerId("fixture-user").build()));
        var consumer = new PortfolioUpdateConsumerService(new ObjectMapper(),
                mock(TradeDetailsService.class), portfolios,
                mock(TradeProcessingService.class), mock(TradeSummaryService.class),
                mock(PortfolioSyncInstrumentResolver.class), caches);
        Acknowledgment acknowledgment = mock(Acknowledgment.class);

        consumer.consume("{\"source\":\"BROKER\",\"portfolioId\":\"portfolio\","
                + "\"userId\":\"fixture-user\",\"equities\":[]}", acknowledgment);

        verify(snapshot).clear();
        verify(acknowledgment).acknowledge();
    }

    @Test
    void processedPortfolioUpdateBumpsOnlyTargetUserVersionWhenVersionCachePresent() throws Exception {
        CacheManager caches = mock(CacheManager.class);
        Cache snapshot = mock(Cache.class);
        Cache versions = new ConcurrentMapCache("tradeReadSnapshotVersion");
        when(caches.getCache("tradeReadSnapshot")).thenReturn(snapshot);
        when(caches.getCache("tradeReadSnapshotVersion")).thenReturn(versions);
        PortfolioService portfolios = mock(PortfolioService.class);
        when(portfolios.findByPortfolioId("portfolio"))
                .thenReturn(Optional.of(PortfolioModel.builder()
                        .portfolioId("portfolio").ownerId("fixture-user").build()));
        var consumer = new PortfolioUpdateConsumerService(new ObjectMapper(),
                mock(TradeDetailsService.class), portfolios,
                mock(TradeProcessingService.class), mock(TradeSummaryService.class),
                mock(PortfolioSyncInstrumentResolver.class), caches);
        Acknowledgment acknowledgment = mock(Acknowledgment.class);

        consumer.consume("{\"source\":\"BROKER\",\"portfolioId\":\"portfolio\","
                + "\"userId\":\"fixture-user\",\"equities\":[]}", acknowledgment);

        assertNotNull(versions.get("fixture-user", String.class));
        verify(snapshot, never()).clear();
        verify(acknowledgment).acknowledge();
    }

    @Test
    void failedTradeEventWithMissingUserIdDoesNotClearReadSnapshots() {
        CacheManager caches = mock(CacheManager.class);
        var consumer = new TradeConsumerService(
                new ObjectMapper(),
                mock(TradeProcessingService.class),
                mock(TradeDetailsService.class),
                mock(TradeHoldingEventPublisher.class),
                mock(PortfolioSyncInstrumentResolver.class),
                mock(KafkaIdempotencyService.class));
        consumer.setCacheManager(caches);

        assertThrows(IllegalArgumentException.class,
                () -> consumer.consume("{\"trades\":[]}", mock(Acknowledgment.class)));

        verifyNoInteractions(caches);
    }
}
