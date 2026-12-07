package am.trade.api.service.impl;

import am.trade.common.logger.AppLogger;
import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import am.trade.common.models.market.MarketDataResponse;
import am.trade.api.client.MarketDataApiClient;
import am.trade.api.client.MutualFundNavClient;
import am.trade.api.client.MutualFundNavMark;
import am.trade.common.models.InstrumentInfo;
import am.trade.common.util.ValidationUtils;
import am.trade.models.enums.TradePositionType;
import am.trade.models.enums.TradeStatus;
import am.trade.persistence.repository.PortfolioRepository;
import am.trade.services.cache.TradeReadSnapshotCache;
import am.trade.services.service.TradeDetailsService;
import com.am.security.context.UserContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TradeReadSnapshotTests {
    @Test
    void holdingsSnapshotReusesEnrichedPageAndIsScopedToUser() {
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        when(caches.getCache("tradeReadSnapshot")).thenReturn(new ConcurrentMapCache("tradeReadSnapshot"));
        var service = service(details, caches);
        var page = PageRequest.of(0, 250);
        when(details.findModelsByUserIdAndPortfolioId(eq("user-a"), eq("portfolio"), any()))
                .thenReturn(new PageImpl<>(List.of(closedTrade())));
        when(details.findModelsByUserIdAndPortfolioId(eq("user-b"), eq("portfolio"), any()))
                .thenReturn(new PageImpl<>(List.of(closedTrade())));

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("user-a", "user-a", "user-b");
            assertEquals(1, service.getTradesBySymbolsPage("portfolio", List.of(), page).getTotalElements());
            assertEquals(1, service.getTradesBySymbolsPage("portfolio", List.of(), page).getTotalElements());
            assertEquals(1, service.getTradesBySymbolsPage("portfolio", List.of(), page).getTotalElements());
        }

        verify(details, times(1)).findModelsByUserIdAndPortfolioId(eq("user-a"), eq("portfolio"), any());
        verify(details, times(1)).findModelsByUserIdAndPortfolioId(eq("user-b"), eq("portfolio"), any());
    }

    @Test
    void calendarSnapshotPreservesPnlAndAvoidsSecondRead() {
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        when(caches.getCache("tradeReadSnapshot")).thenReturn(new ConcurrentMapCache("tradeReadSnapshot"));
        var service = service(details, caches);
        LocalDate date = LocalDate.of(2026, 12, 1);
        TradeDetails trade = closedTrade();
        when(details.findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(
                eq("user-a"), eq("portfolio"), any(), any())).thenReturn(List.of(trade));

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("user-a");
            assertEquals(trade.getTradeId(), service.getTradeDetailsByDateRange(date, date, "portfolio")
                    .get("portfolio").get(0).getTradeId());
            assertEquals(trade.getTradeId(), service.getTradeDetailsByDateRange(date, date, "portfolio")
                    .get("portfolio").get(0).getTradeId());
            assertEquals(new BigDecimal("123.45"), service.getTradeDetailsByDateRange(date, date, "portfolio")
                    .get("portfolio").get(0).getMetrics().getProfitLoss());
        }
        verify(details, times(1)).findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(
                eq("user-a"), eq("portfolio"), any(), any());
    }

    @Test
    void calendarFallsBackWithoutWaitingForBlockedVersionLookup() throws Exception {
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        Cache versions = mock(Cache.class);
        when(caches.getCache(TradeReadSnapshotCache.VERSION_CACHE)).thenReturn(versions);
        CountDownLatch lookupStarted = new CountDownLatch(1);
        CountDownLatch releaseLookup = new CountDownLatch(1);
        when(versions.get("user-a", String.class)).thenAnswer(invocation -> {
            lookupStarted.countDown();
            releaseLookup.await(5, TimeUnit.SECONDS);
            return "known-version";
        });
        when(details.findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(
                eq("user-a"), eq("portfolio"), any(), any())).thenReturn(List.of(closedTrade()));
        var service = service(details, caches);
        ReflectionTestUtils.setField(service, "snapshotLookupBudgetMs", 250L);

        try {
            var response = requestCalendar(service);
            assertTrue(lookupStarted.await(2, TimeUnit.SECONDS));
            assertEquals(1, response.get(2, TimeUnit.SECONDS));
        } finally {
            releaseLookup.countDown();
            service.shutdownFallbackExecutor();
        }
    }

    @Test
    void calendarReturnsWhileSnapshotWriteIsBlocked() throws Exception {
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        Cache fresh = mock(Cache.class);
        when(caches.getCache(TradeReadSnapshotCache.SNAPSHOT_CACHE)).thenReturn(fresh);
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        doAnswer(invocation -> {
            writeStarted.countDown();
            releaseWrite.await(5, TimeUnit.SECONDS);
            return null;
        }).when(fresh).put(any(), any());
        when(details.findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(
                eq("user-a"), eq("portfolio"), any(), any())).thenReturn(List.of(closedTrade()));
        var service = service(details, caches);
        ReflectionTestUtils.setField(service, "asyncSnapshotWrites", true);

        try {
            var response = requestCalendar(service);
            assertTrue(writeStarted.await(2, TimeUnit.SECONDS));
            assertEquals(1, response.get(2, TimeUnit.SECONDS));
        } finally {
            releaseWrite.countDown();
            service.shutdownFallbackExecutor();
        }
    }

    private static CompletableFuture<Integer> requestCalendar(TradeManagementServiceImpl service) {
        LocalDate date = LocalDate.of(2026, 12, 1);
        return CompletableFuture.supplyAsync(() -> {
            UserContext.setUserId("user-a");
            try {
                return service.getTradeDetailsByDateRange(date, date, "portfolio", false)
                        .get("portfolio").size();
            } finally {
                UserContext.clear();
            }
        });
    }

    @Test
    void cacheFailureFallsBackToOriginalHoldingsRead() {
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        when(caches.getCache("tradeReadSnapshot")).thenThrow(new IllegalStateException("cache unavailable"));
        var service = service(details, caches);
        when(details.findModelsByUserIdAndPortfolioId(eq("user-a"), eq("portfolio"), any()))
                .thenReturn(new PageImpl<>(List.of(closedTrade())));

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("user-a");
            assertEquals(1, service.getTradesBySymbolsPage("portfolio", List.of(), PageRequest.of(0, 250))
                    .getTotalElements());
        }
        verify(details).findModelsByUserIdAndPortfolioId(eq("user-a"), eq("portfolio"), any());
    }

    @Test
    void openHoldingKeepsOverallAndDayPnlOnCacheHit() {
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        when(caches.getCache("tradeReadSnapshot")).thenReturn(new ConcurrentMapCache("tradeReadSnapshot"));
        MarketDataApiClient market = mock(MarketDataApiClient.class);
        var service = new TradeManagementServiceImpl(details, mock(PortfolioRepository.class), null, null,
                mock(AppLogger.class), market, new ValidationUtils(), null, null, caches,
                new ObjectMapper().findAndRegisterModules());
        TradeDetails holding = TradeDetails.builder().tradeId("fixture-open").portfolioId("portfolio")
                .symbol("INFY").status(TradeStatus.OPEN).tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder().quantity(10).price(new BigDecimal("90"))
                        .timestamp(LocalDate.of(2026, 12, 1).atStartOfDay()).build())
                .build();
        when(details.findModelsByUserIdAndPortfolioId(eq("user-a"), eq("portfolio"), any()))
                .thenReturn(new PageImpl<>(List.of(holding)));
        when(market.getQuotes(List.of("INFY"))).thenReturn(Map.of("INFY",
                MarketDataResponse.builder().lastPrice(110.0).previousClose(100.0).build()));

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("user-a");
            var first = service.getTradesBySymbolsPage("portfolio", List.of(), PageRequest.of(0, 250))
                    .getContent().get(0).getMetrics();
            var cached = service.getTradesBySymbolsPage("portfolio", List.of(), PageRequest.of(0, 250))
                    .getContent().get(0).getMetrics();
            assertEquals(first.getProfitLoss(), cached.getProfitLoss());
            assertEquals(first.getProfitLossPercentage(), cached.getProfitLossPercentage());
            assertEquals(first.getTodayProfitLoss(), cached.getTodayProfitLoss());
            assertEquals(first.getTodayProfitLossPercentage(), cached.getTodayProfitLossPercentage());
            assertEquals(new BigDecimal("200.0"), cached.getProfitLoss());
        }
        verify(market, times(1)).getQuotes(List.of("INFY"));
    }

    @Test
    void openValuationsBatchOnlyReadsTheCallerAndKeepsShortPnlSigned() {
        TradeDetailsService details = mock(TradeDetailsService.class);
        MarketDataApiClient market = mock(MarketDataApiClient.class);
        var service = new TradeManagementServiceImpl(details, mock(PortfolioRepository.class), null, null,
                mock(AppLogger.class), market, new ValidationUtils(), null, null, null,
                new ObjectMapper().findAndRegisterModules());
        TradeDetails trade = TradeDetails.builder().tradeId("short").portfolioId("portfolio")
                .symbol("INFY").status(TradeStatus.OPEN).tradePositionType(TradePositionType.SHORT)
                .entryInfo(EntryExitInfo.builder().quantity(10).price(new BigDecimal("130")).build())
                .build();
        when(details.findOpenModelsByUserIdAndTradeIds("user-a", List.of("short", "other-user")))
                .thenReturn(List.of(trade));
        when(market.getQuotes(List.of("INFY"))).thenReturn(Map.of("INFY",
                MarketDataResponse.builder().lastPrice(110.0).previousClose(100.0).build()));

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("user-a");
            var valuations = service.getOpenTradeValuations(List.of("short", "other-user", "short"));
            assertEquals(1, valuations.size());
            assertEquals("short", valuations.get(0).tradeId());
            assertEquals(new BigDecimal("110.0"), valuations.get(0).currentPrice());
            assertEquals(new BigDecimal("200.0"), valuations.get(0).profitLoss());
            assertEquals(new BigDecimal("-100.0"), valuations.get(0).todayProfitLoss());
        }
        verify(details).findOpenModelsByUserIdAndTradeIds("user-a", List.of("short", "other-user"));
        verifyNoMoreInteractions(details);
    }

    @Test
    void historicalCloseCanConfirmAnUnchangedSession() {
        TradeDetailsService details = mock(TradeDetailsService.class);
        MarketDataApiClient market = mock(MarketDataApiClient.class);
        var service = new TradeManagementServiceImpl(details, mock(PortfolioRepository.class), null, null,
                mock(AppLogger.class), market, new ValidationUtils(), null, null, null,
                new ObjectMapper().findAndRegisterModules());
        TradeDetails trade = TradeDetails.builder().tradeId("flat").symbol("INFY")
                .status(TradeStatus.OPEN).tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder().quantity(10).price(new BigDecimal("90")).build()).build();
        when(details.findOpenModelsByUserIdAndTradeIds("user-a", List.of("flat"))).thenReturn(List.of(trade));
        when(market.getQuotes(List.of("INFY"))).thenReturn(Map.of("INFY",
                MarketDataResponse.builder().lastPrice(110.0).previousClose(110.0).build()));
        when(market.getClosesOnOrBefore(eq(List.of("INFY")), any(LocalDate.class))).thenReturn(Map.of("INFY", 110.0));

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("user-a");
            var valuation = service.getOpenTradeValuations(List.of("flat")).get(0);
            assertNotNull(valuation.todayProfitLoss());
            assertEquals(0, valuation.todayProfitLoss().signum());
        } finally {
            service.shutdownFallbackExecutor();
        }
    }

    @Test
    void coldMissCoalescesConcurrentRequestsToSingleReadAndQuoteCall() throws Exception {
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        when(caches.getCache("tradeReadSnapshot")).thenReturn(new ConcurrentMapCache("tradeReadSnapshot"));
        MarketDataApiClient market = mock(MarketDataApiClient.class);
        var service = new TradeManagementServiceImpl(details, mock(PortfolioRepository.class), null, null,
                mock(AppLogger.class), market, new ValidationUtils(), null, null, caches,
                new ObjectMapper().findAndRegisterModules());

        CountDownLatch dbStarted = new CountDownLatch(1);
        CountDownLatch allowDbReturn = new CountDownLatch(1);
        TradeDetails holding = TradeDetails.builder().tradeId("fixture-open").portfolioId("portfolio")
                .symbol("INFY").status(TradeStatus.OPEN).tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder().quantity(10).price(new BigDecimal("90"))
                        .timestamp(LocalDate.of(2026, 12, 1).atStartOfDay()).build())
                .build();
        when(details.findModelsByUserIdAndPortfolioId(eq("user-a"), eq("portfolio"), any()))
                .thenAnswer(inv -> {
                    dbStarted.countDown();
                    assertTrue(allowDbReturn.await(3, TimeUnit.SECONDS));
                    return new PageImpl<>(List.of(holding));
                });
        when(market.getQuotes(List.of("INFY"))).thenReturn(Map.of("INFY",
                MarketDataResponse.builder().lastPrice(110.0).previousClose(100.0).build()));

        var page = PageRequest.of(0, 250);
        CompletableFuture<Long> first = CompletableFuture.supplyAsync(() -> {
            UserContext.setUserId("user-a");
            try {
                return service.getTradesBySymbolsPage("portfolio", List.of(), page).getTotalElements();
            } finally {
                UserContext.clear();
            }
        });
        assertTrue(dbStarted.await(3, TimeUnit.SECONDS));
        CompletableFuture<Long> second = CompletableFuture.supplyAsync(() -> {
            UserContext.setUserId("user-a");
            try {
                return service.getTradesBySymbolsPage("portfolio", List.of(), page).getTotalElements();
            } finally {
                UserContext.clear();
            }
        });
        Thread.sleep(50);
        allowDbReturn.countDown();

        assertEquals(1L, first.get(5, TimeUnit.SECONDS));
        assertEquals(1L, second.get(5, TimeUnit.SECONDS));
        verify(details, times(1)).findModelsByUserIdAndPortfolioId(eq("user-a"), eq("portfolio"), any());
        verify(market, times(1)).getQuotes(List.of("INFY"));
    }

    @Test
    void staleSnapshotServesImmediatelyAndInvalidationIsScopedPerUser() throws Exception {
        TradeDetailsService details = mock(TradeDetailsService.class);
        Cache fresh = new ConcurrentMapCache(TradeReadSnapshotCache.SNAPSHOT_CACHE);
        Cache stale = new ConcurrentMapCache(TradeReadSnapshotCache.STALE_SNAPSHOT_CACHE);
        Cache versions = new ConcurrentMapCache(TradeReadSnapshotCache.VERSION_CACHE);
        CacheManager caches = mock(CacheManager.class);
        when(caches.getCache(TradeReadSnapshotCache.SNAPSHOT_CACHE)).thenReturn(fresh);
        when(caches.getCache(TradeReadSnapshotCache.STALE_SNAPSHOT_CACHE)).thenReturn(stale);
        when(caches.getCache(TradeReadSnapshotCache.VERSION_CACHE)).thenReturn(versions);

        MarketDataApiClient market = mock(MarketDataApiClient.class);
        var service = new TradeManagementServiceImpl(details, mock(PortfolioRepository.class), null, null,
                mock(AppLogger.class), market, new ValidationUtils(), null, null, caches,
                new ObjectMapper().findAndRegisterModules());
        TradeDetails holdingA = TradeDetails.builder().tradeId("fixture-a").portfolioId("portfolio")
                .symbol("INFY").status(TradeStatus.OPEN).tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder().quantity(10).price(new BigDecimal("90"))
                        .timestamp(LocalDate.of(2026, 12, 1).atStartOfDay()).build())
                .build();
        TradeDetails holdingB = TradeDetails.builder().tradeId("fixture-b").portfolioId("portfolio")
                .symbol("INFY").status(TradeStatus.OPEN).tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder().quantity(5).price(new BigDecimal("90"))
                        .timestamp(LocalDate.of(2026, 12, 1).atStartOfDay()).build())
                .build();
        when(details.findModelsByUserIdAndPortfolioId(eq("user-a"), eq("portfolio"), any()))
                .thenReturn(new PageImpl<>(List.of(holdingA)));
        when(details.findModelsByUserIdAndPortfolioId(eq("user-b"), eq("portfolio"), any()))
                .thenReturn(new PageImpl<>(List.of(holdingB)));
        CountDownLatch refreshed = new CountDownLatch(1);
        when(market.getQuotes(List.of("INFY")))
                .thenReturn(Map.of("INFY", MarketDataResponse.builder().lastPrice(110.0).previousClose(100.0).build()))
                .thenReturn(Map.of("INFY", MarketDataResponse.builder().lastPrice(110.0).previousClose(100.0).build()))
                .thenAnswer(inv -> {
                    refreshed.countDown();
                    return Map.of("INFY", MarketDataResponse.builder().lastPrice(120.0).previousClose(100.0).build());
                });

        var page = PageRequest.of(0, 250);
        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("user-a", "user-b", "user-a", "user-b", "user-a");
            assertEquals(new BigDecimal("200.0"),
                    service.getTradesBySymbolsPage("portfolio", List.of(), page)
                            .getContent().get(0).getMetrics().getProfitLoss());
            assertEquals(new BigDecimal("100.0"),
                    service.getTradesBySymbolsPage("portfolio", List.of(), page)
                            .getContent().get(0).getMetrics().getProfitLoss());

            // Expire fresh tier for user-a while stale tier remains valid -> serves stale immediately and refreshes.
            fresh.clear();
            assertEquals(new BigDecimal("200.0"),
                    service.getTradesBySymbolsPage("portfolio", List.of(), page)
                            .getContent().get(0).getMetrics().getProfitLoss());
            assertTrue(refreshed.await(3, TimeUnit.SECONDS));

            // Targeted invalidation for user-a must leave user-b's warm snapshot intact.
            fresh.put("holdings|user-b|" + TradeReadSnapshotCache.versionForUser(caches, "user-b")
                    + "|portfolio|0|250|entryInfo.timestamp: DESC,tradeId: ASC|",
                    stale.get("holdings|user-b|" + TradeReadSnapshotCache.versionForUser(caches, "user-b")
                            + "|portfolio|0|250|entryInfo.timestamp: DESC,tradeId: ASC|", String.class));
            TradeReadSnapshotCache.invalidateUser(caches, "user-a");
            assertNotNull(versions.get("user-a", String.class));

            service.getTradesBySymbolsPage("portfolio", List.of(), page);
            verify(details, times(1)).findModelsByUserIdAndPortfolioId(eq("user-b"), eq("portfolio"), any());
        }
    }

    @Test
    void mixedPortfolioEnrichesMfCatalogAndEquityQuotesConcurrently() throws Exception {
        TradeDetailsService details = mock(TradeDetailsService.class);
        CacheManager caches = mock(CacheManager.class);
        when(caches.getCache("tradeReadSnapshot")).thenReturn(new ConcurrentMapCache("tradeReadSnapshot"));
        MarketDataApiClient market = mock(MarketDataApiClient.class);
        MutualFundNavClient mfClient = mock(MutualFundNavClient.class);
        var service = new TradeManagementServiceImpl(details, mock(PortfolioRepository.class), null, null,
                new AppLogger(), market, new ValidationUtils(), null, mfClient, caches,
                new ObjectMapper().findAndRegisterModules());

        TradeDetails mfTrade = TradeDetails.builder().tradeId("fixture-mf").portfolioId("portfolio")
                .symbol("INF174K01LS2").status(TradeStatus.OPEN).tradePositionType(TradePositionType.LONG)
                .instrumentInfo(InstrumentInfo.builder().symbol("INF174K01LS2").isin("INF174K01LS2")
                        .description("Kotak Flexicap").build())
                .entryInfo(EntryExitInfo.builder().quantity(10).price(new BigDecimal("50"))
                        .timestamp(LocalDate.of(2026, 12, 1).atStartOfDay()).build())
                .build();
        TradeDetails eqTrade = TradeDetails.builder().tradeId("fixture-eq").portfolioId("portfolio")
                .symbol("INFY").status(TradeStatus.OPEN).tradePositionType(TradePositionType.LONG)
                .entryInfo(EntryExitInfo.builder().quantity(10).price(new BigDecimal("90"))
                        .timestamp(LocalDate.of(2026, 12, 1).atStartOfDay()).build())
                .build();
        when(details.findModelsByUserIdAndPortfolioId(eq("user-a"), eq("portfolio"), any()))
                .thenReturn(new PageImpl<>(List.of(mfTrade, eqTrade)));

        CountDownLatch bothStarted = new CountDownLatch(2);
        boolean[] concurrent = new boolean[1];
        when(mfClient.resolveMarks(any())).thenAnswer(inv -> {
            bothStarted.countDown();
            bothStarted.await(3, TimeUnit.SECONDS);
            return Map.of("INF174K01LS2", new MutualFundNavMark("INF174K01LS2", "Kotak Flexicap", 60.0, 58.0, null));
        });
        when(market.getQuotes(List.of("INFY"))).thenAnswer(inv -> {
            bothStarted.countDown();
            concurrent[0] = bothStarted.await(3, TimeUnit.SECONDS);
            return Map.of("INFY", MarketDataResponse.builder().lastPrice(110.0).previousClose(100.0).build());
        });

        try (var user = mockStatic(UserContext.class)) {
            user.when(UserContext::getUserIdOrThrow).thenReturn("user-a");
            var page = service.getTradesBySymbolsPage("portfolio", List.of(), PageRequest.of(0, 250));
            verify(mfClient).resolveMarks(any());
            assertTrue(concurrent[0], "MF catalog and equity quotes did not run concurrently");
            assertEquals(new BigDecimal("100.0"), page.getContent().get(0).getMetrics().getProfitLoss());
            assertEquals(new BigDecimal("200.0"), page.getContent().get(1).getMetrics().getProfitLoss());
        }
    }

    private static TradeDetails closedTrade() {
        return TradeDetails.builder().tradeId("fixture-trade").portfolioId("portfolio")
                .status(TradeStatus.WIN).tradePositionType(TradePositionType.LONG)
                .metrics(TradeMetrics.builder().profitLoss(new BigDecimal("123.45")).build())
                .entryInfo(EntryExitInfo.builder().timestamp(LocalDate.of(2026, 12, 1).atStartOfDay()).build())
                .build();
    }

    private static TradeManagementServiceImpl service(TradeDetailsService details, CacheManager caches) {
        return new TradeManagementServiceImpl(details, mock(PortfolioRepository.class), null, null,
                mock(AppLogger.class), null, null, null, null, caches,
                new ObjectMapper().findAndRegisterModules());
    }
}
