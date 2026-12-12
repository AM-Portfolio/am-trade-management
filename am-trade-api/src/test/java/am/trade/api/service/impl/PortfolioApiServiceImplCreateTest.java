package am.trade.api.service.impl;

import am.trade.api.client.AmPortfolioDeleteClient;
import am.trade.api.dto.PortfolioCreateRequest;
import am.trade.api.service.TradeApiService;
import am.trade.common.models.PortfolioModel;
import am.trade.services.service.PortfolioPersistenceService;
import am.trade.services.service.TradeDetailsService;
import com.am.security.context.UserContext;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;

import java.math.BigDecimal;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.assertNull;

class PortfolioApiServiceImplCreateTest {

    @Test
    void paperCreationHasNoGlobalCacheEvictionAnnotation() throws NoSuchMethodException {
        var method = PortfolioApiServiceImpl.class
                .getMethod("createPortfolio", PortfolioCreateRequest.class);

        assertNull(method.getAnnotation(CacheEvict.class));
    }

    @Test
    void paperCreationEvictsOnlyTheOwnerPortfolioSummary() {
        PortfolioPersistenceService portfolios = mock(PortfolioPersistenceService.class);
        TradeApiService tradeApi = mock(TradeApiService.class);
        TradeDetailsService tradeDetails = mock(TradeDetailsService.class);
        AmPortfolioDeleteClient portfolioDelete = mock(AmPortfolioDeleteClient.class);
        CacheManager caches = mock(CacheManager.class);
        Cache portfolioSummary = mock(Cache.class);
        when(caches.getCache("portfolioSummary")).thenReturn(portfolioSummary);
        when(portfolios.findPaperByOwner("owner-1")).thenReturn(Optional.empty());
        when(portfolios.savePortfolio(any(PortfolioModel.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        var service = new PortfolioApiServiceImpl(
                portfolios, tradeApi, tradeDetails, portfolioDelete, caches);

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("owner-1");
            service.createPortfolio(PortfolioCreateRequest.builder()
                    .name("Paper")
                    .currency("INR")
                    .initialCapital(new BigDecimal("1000000"))
                    .kind("PAPER")
                    .build());
        }

        verify(portfolioSummary).evictIfPresent("owner-1");
        verify(portfolioSummary, never()).clear();
    }
}
