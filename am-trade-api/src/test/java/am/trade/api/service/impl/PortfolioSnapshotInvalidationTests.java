package am.trade.api.service.impl;

import am.trade.api.client.AmPortfolioDeleteClient;
import am.trade.api.service.TradeApiService;
import am.trade.common.models.PortfolioModel;
import am.trade.services.cache.TradeReadSnapshotCache;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.TradeDetailsService;
import com.am.security.context.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCache;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.*;

class PortfolioSnapshotInvalidationTests {
    @Test
    void deletingPortfolioTradesInvalidatesFreshAndStaleSnapshotVersions() {
        PortfolioPersistenceService portfolios = mock(PortfolioPersistenceService.class);
        TradeApiService tradeApi = mock(TradeApiService.class);
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        var versions = new ConcurrentMapCache(TradeReadSnapshotCache.VERSION_CACHE);
        when(caches.getCache(TradeReadSnapshotCache.VERSION_CACHE)).thenReturn(versions);
        when(portfolios.findByPortfolioId("portfolio"))
                .thenReturn(Optional.of(PortfolioModel.builder()
                        .portfolioId("portfolio").ownerId("fixture-user").name("Fixture").build()));
        AmPortfolioDeleteClient brokerDelete = mock(AmPortfolioDeleteClient.class);
        var service = new PortfolioApiServiceImpl(portfolios, tradeApi, details, brokerDelete, caches);

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("fixture-user");
            service.deletePortfolio("portfolio", true);
        }

        verify(details).deleteOwnedPortfolioTrades("portfolio", "fixture-user");
        verify(portfolios).deleteByPortfolioId("portfolio");
        verify(tradeApi).publishBulkPortfolioSyncEvent(
                "portfolio", "Fixture", "fixture-user", java.util.List.of(), "DELETE_PORTFOLIO");
        verifyNoInteractions(brokerDelete);
        assertNotNull(versions.get("fixture-user", String.class));
    }

    @Test
    void deletingPortfolioOnlyBrokerBookQueuesOwnerScopedDeleteWithoutSynchronousHttpCall() {
        String brokerPortfolioId = UUID.randomUUID().toString();
        PortfolioPersistenceService portfolios = mock(PortfolioPersistenceService.class);
        TradeApiService tradeApi = mock(TradeApiService.class);
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        AmPortfolioDeleteClient brokerDelete = mock(AmPortfolioDeleteClient.class);
        when(portfolios.findByPortfolioId(brokerPortfolioId)).thenReturn(Optional.empty());
        var service = new PortfolioApiServiceImpl(portfolios, tradeApi, details, brokerDelete, caches);

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("fixture-user");
            service.deletePortfolio(brokerPortfolioId, true);
        }

        verify(details).deleteOwnedPortfolioTrades(brokerPortfolioId, "fixture-user");
        verify(tradeApi).publishBulkPortfolioSyncEvent(
                brokerPortfolioId, brokerPortfolioId, "fixture-user", java.util.List.of(), "DELETE_PORTFOLIO");
        verifyNoInteractions(brokerDelete);
        verify(portfolios, never()).deleteByPortfolioId(anyString());
    }
}
