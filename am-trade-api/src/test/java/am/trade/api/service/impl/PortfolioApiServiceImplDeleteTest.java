package am.trade.api.service.impl;

import am.trade.api.client.AmPortfolioDeleteClient;
import am.trade.api.service.TradeApiService;
import am.trade.common.models.PortfolioModel;
import am.trade.exceptions.TradeException;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.TradeDetailsService;
import com.am.security.context.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.cache.CacheManager;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class PortfolioApiServiceImplDeleteTest {

    @Mock
    private PortfolioPersistenceService portfolioPersistenceService;
    @Mock
    private TradeApiService tradeApiService;
    @Mock
    private TradeDetailsService tradeDetailsService;
    @Mock
    private AmPortfolioDeleteClient amPortfolioDeleteClient;
    @Mock
    private CacheManager cacheManager;

    private PortfolioApiServiceImpl service;

    @BeforeEach
    void setUp() {
        UserContext.setUserId("owner-1");
        service = new PortfolioApiServiceImpl(
                portfolioPersistenceService,
                tradeApiService,
                tradeDetailsService,
                amPortfolioDeleteClient,
                cacheManager);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void tradeCleanupAfterPortfolioDeleteIsIdempotentAndOwnerScoped() {
        String id = "bfb9e838-1eb0-49b7-822e-7378c2eb5899";
        when(portfolioPersistenceService.findByPortfolioId(id)).thenReturn(Optional.empty());

        service.deleteTradeRecords(id, true);

        verify(tradeDetailsService).deleteOwnedPortfolioTrades(id, "owner-1");
        verifyNoInteractions(amPortfolioDeleteClient, tradeApiService);
    }

    @Test
    void tradeCleanupRejectsAnotherOwnersPortfolio() {
        String id = "bfb9e838-1eb0-49b7-822e-7378c2eb5899";
        when(portfolioPersistenceService.findByPortfolioId(id)).thenReturn(Optional.of(
                PortfolioModel.builder().portfolioId(id).ownerId("other-owner").build()));

        var error = assertThrows(TradeException.class, () -> service.deleteTradeRecords(id, true));

        assertEquals(HttpStatus.FORBIDDEN, error.getStatus());
        verifyNoInteractions(tradeDetailsService, amPortfolioDeleteClient, tradeApiService);
    }

    @Test
    void deletingLegacyPortfolioWithoutTradesUnassignsItsHistory() {
        String portfolioId = "Imported history";
        when(portfolioPersistenceService.findByPortfolioId(portfolioId)).thenReturn(
                Optional.of(PortfolioModel.builder().portfolioId(portfolioId)
                        .name(portfolioId).ownerId("owner-1").build()));
        when(amPortfolioDeleteClient.deleteLegacyPortfolio(portfolioId, "owner-1")).thenReturn(true);

        service.deletePortfolio(portfolioId, false);

        verify(amPortfolioDeleteClient).deleteLegacyPortfolio(portfolioId, "owner-1");
        verify(tradeDetailsService).unassignPortfolioTrades(portfolioId, "owner-1");
        verify(tradeDetailsService, never()).deleteOwnedPortfolioTrades(anyString(), anyString());
        verify(portfolioPersistenceService).deleteByPortfolioId(portfolioId);
        verify(amPortfolioDeleteClient, never()).deleteBrokerPortfolio(anyString(), anyString());
    }

    @Test
    void legacyRemoteFailureKeepsTheTradePortfolioAvailableForRetry() {
        String id = "2 sources";
        when(portfolioPersistenceService.findByPortfolioId(id)).thenReturn(Optional.of(
                PortfolioModel.builder().portfolioId(id).name(id).ownerId("owner-1").build()));
        when(amPortfolioDeleteClient.deleteLegacyPortfolio(id, "owner-1"))
                .thenThrow(new IllegalStateException("Portfolio unavailable"));

        TradeException error = assertThrows(TradeException.class, () -> service.deletePortfolio(id, true));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatus());
        verify(portfolioPersistenceService, never()).deleteByPortfolioId(anyString());
        verify(tradeDetailsService, never()).deleteOwnedPortfolioTrades(anyString(), anyString());
    }

    @Test
    void deletePortfolio_missingInTrade_syncDeletesOnAmPortfolio() {
        String portfolioId = "bfb9e838-1eb0-49b7-822e-7378c2eb5899";
        when(portfolioPersistenceService.findByPortfolioId(portfolioId)).thenReturn(Optional.empty());
        when(amPortfolioDeleteClient.deleteBrokerPortfolio(portfolioId, "owner-1")).thenReturn(true);

        service.deletePortfolio(portfolioId, true);

        verify(amPortfolioDeleteClient, timeout(5000)).deleteBrokerPortfolio(portfolioId, "owner-1");
        verify(tradeApiService).publishBulkPortfolioSyncEvent(
                eq(portfolioId), eq(portfolioId), eq("owner-1"), anyList(), eq("DELETE_PORTFOLIO"));
        verify(portfolioPersistenceService, never()).deleteByPortfolioId(anyString());
    }

    @Test
    void deletePortfolio_missingInTrade_syncFailureMapsToServiceUnavailable() {
        String portfolioId = "bfb9e838-1eb0-49b7-822e-7378c2eb5899";
        when(portfolioPersistenceService.findByPortfolioId(portfolioId)).thenReturn(Optional.empty());
        when(amPortfolioDeleteClient.deleteBrokerPortfolio(portfolioId, "owner-1"))
                .thenThrow(new IllegalStateException("am-portfolio unreachable"));

        TradeException ex = assertThrows(TradeException.class, () -> service.deletePortfolio(portfolioId, true));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatus());

        verify(tradeApiService, never()).publishBulkPortfolioSyncEvent(
                anyString(), anyString(), anyString(), anyList(), anyString());
        verify(portfolioPersistenceService, never()).deleteByPortfolioId(anyString());
    }

    @Test
    void deletePortfolio_presentInTrade_deletesLocalAndPublishesKafka() {
        String portfolioId = "bfb9e838-1eb0-49b7-822e-7378c2eb5899";
        PortfolioModel existing = PortfolioModel.builder()
                .portfolioId(portfolioId)
                .name("Upstox")
                .ownerId("owner-1")
                .build();
        when(portfolioPersistenceService.findByPortfolioId(portfolioId)).thenReturn(Optional.of(existing));
        when(amPortfolioDeleteClient.deleteBrokerPortfolio(portfolioId, "owner-1")).thenReturn(true);

        service.deletePortfolio(portfolioId, true);

        verify(tradeDetailsService).deleteOwnedPortfolioTrades(portfolioId, "owner-1");
        verify(tradeDetailsService, never()).deleteByTradeId(anyString());
        verify(tradeApiService).publishBulkPortfolioSyncEvent(
                portfolioId, "Upstox", "owner-1", List.of(), "DELETE_PORTFOLIO");
        verify(portfolioPersistenceService).deleteByPortfolioId(portfolioId);
        verify(amPortfolioDeleteClient, timeout(5000)).deleteBrokerPortfolio(portfolioId, "owner-1");
    }

    @Test
    void deletePortfolio_presentInTrade_localDeleteSucceedsEvenIfAmPortfolioSyncFails() {
        String portfolioId = "bfb9e838-1eb0-49b7-822e-7378c2eb5899";
        PortfolioModel existing = PortfolioModel.builder()
                .portfolioId(portfolioId)
                .name("Upstox")
                .ownerId("owner-1")
                .build();
        when(portfolioPersistenceService.findByPortfolioId(portfolioId)).thenReturn(Optional.of(existing));
        when(amPortfolioDeleteClient.deleteBrokerPortfolio(portfolioId, "owner-1"))
                .thenThrow(new IllegalStateException("am-portfolio unreachable"));

        service.deletePortfolio(portfolioId, true);

        verify(portfolioPersistenceService).deleteByPortfolioId(portfolioId);
        verify(amPortfolioDeleteClient, timeout(5000)).deleteBrokerPortfolio(portfolioId, "owner-1");
        verify(tradeApiService).publishBulkPortfolioSyncEvent(
                eq(portfolioId), eq("Upstox"), eq("owner-1"), anyList(), eq("DELETE_PORTFOLIO"));
    }
}
