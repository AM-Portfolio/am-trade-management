package am.trade.api.service.impl;

import am.trade.common.models.CalendarLatestActivity;
import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.market.MarketDataResponse;
import am.trade.models.enums.TradeStatus;
import am.trade.persistence.entity.PortfolioEntity;
import am.trade.services.service.TradeDetailsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

@ExtendWith(MockitoExtension.class)
class TradeManagementServiceImplTest {

    @Mock
    private TradeDetailsService tradeDetailsService;
    @Mock
    private am.trade.persistence.repository.PortfolioRepository portfolioRepository;
    @Mock
    private am.trade.services.service.PortfolioService portfolioService;
    @Mock
    private am.trade.persistence.mapper.TradeDetailsMapper tradeDetailsMapper;
    @Mock
    private am.trade.common.logger.AppLogger appLogger;
    @Mock
    private am.trade.api.client.MarketDataApiClient marketDataApiClient;
    @Mock
    private am.trade.services.service.PortfolioSyncInstrumentResolver portfolioSyncInstrumentResolver;
    @Mock
    private am.trade.api.client.MutualFundNavClient mutualFundNavClient;
    @Mock
    private org.springframework.cache.CacheManager cacheManager;

    private TradeManagementServiceImpl tradeManagementService;

    @BeforeEach
    void setUp() {
        com.am.security.context.UserContext.setUserId("test-user");
        tradeManagementService = new TradeManagementServiceImpl(tradeDetailsService, portfolioRepository,
                portfolioService, tradeDetailsMapper, appLogger, marketDataApiClient,
                new am.trade.common.util.ValidationUtils(), portfolioSyncInstrumentResolver,
                mutualFundNavClient, cacheManager,
                new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        com.am.security.context.UserContext.clear();
    }

    @Test
    void firstV2PageRecoversLegacyImportsForThePortfolioOwner() {
        String portfolioId = "legacy-import";
        PageRequest page = PageRequest.of(0, 100, Sort.by(
                Sort.Order.desc("entryInfo.timestamp"), Sort.Order.asc("tradeId")));
        TradeDetails imported = createTrade("imported", portfolioId, LocalDateTime.of(2026, 12, 1, 9, 0));
        imported.setStatus(TradeStatus.WIN);
        when(tradeDetailsService.findModelsByUserIdAndPortfolioId("test-user", portfolioId, page))
                .thenReturn(Page.empty(page), new PageImpl<>(List.of(imported), page, 1));
        when(portfolioRepository.findByPortfolioId(portfolioId)).thenReturn(Optional.of(
                PortfolioEntity.builder().portfolioId(portfolioId).ownerId("test-user").build()));

        assertEquals(List.of(imported), tradeManagementService
                .getTradesBySymbolsPage(portfolioId, List.of(), PageRequest.of(0, 100)).getContent());
        verify(tradeDetailsService).backfillMissingUserId(portfolioId, "test-user");
    }

    @Test
    void latestCalendarActivityUsesAuthenticatedUserAndSelectedPortfolio() {
        LocalDate date = LocalDate.of(2026, 12, 3);
        when(tradeDetailsService.findLatestEntryTimestamp("test-user", "fixture", List.of()))
                .thenReturn(Optional.of(date.atTime(20, 30)));

        assertEquals(Optional.of(new CalendarLatestActivity(date, 2026, 12)),
                tradeManagementService.getLatestCalendarActivity("fixture"));
    }

    @Test
    void latestCalendarActivityExcludesPaperPortfoliosFromAllPortfoliosView() {
        when(portfolioRepository.findByOwnerId("test-user")).thenReturn(List.of(
                PortfolioEntity.builder().portfolioId("paper").kind("PAPER").build(),
                PortfolioEntity.builder().portfolioId("live").build()));
        when(tradeDetailsService.findLatestEntryTimestamp("test-user", null, List.of("paper")))
                .thenReturn(Optional.empty());

        assertTrue(tradeManagementService.getLatestCalendarActivity(null).isEmpty());
        verify(tradeDetailsService).findLatestEntryTimestamp("test-user", null, List.of("paper"));
    }

    @Test
    void getTradeDetailsByMonth_shouldFilterTradesCorrectly() {
        // Given
        String portfolioId = "test-portfolio";
        int year = 2020;
        int month = 7;

        // Trade 1: Inside July 2020 (Beginning)
        TradeDetails trade1 = createTrade("t1", portfolioId, LocalDateTime.of(2020, 7, 1, 0, 0));

        // Trade 2: Inside July 2020 (Middle)
        TradeDetails trade2 = createTrade("t2", portfolioId, LocalDateTime.of(2020, 7, 15, 12, 0));

        // Trade 3: Inside July 2020 (End)
        TradeDetails trade3 = createTrade("t3", portfolioId, LocalDateTime.of(2020, 7, 31, 23, 59, 59));

        // Trade 4: Outside (June)
        TradeDetails trade4 = createTrade("t4", portfolioId, LocalDateTime.of(2020, 6, 30, 23, 59, 59));

        // Trade 5: Outside (August)
        TradeDetails trade5 = createTrade("t5", portfolioId, LocalDateTime.of(2020, 8, 1, 0, 0));

        when(tradeDetailsService.findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(
                org.mockito.ArgumentMatchers.eq("test-user"),
                org.mockito.ArgumentMatchers.eq(portfolioId), 
                org.mockito.ArgumentMatchers.any(LocalDateTime.class), 
                org.mockito.ArgumentMatchers.any(LocalDateTime.class)))
                .thenReturn(Arrays.asList(trade1, trade2, trade3));

        // When
        Map<String, List<TradeDetails>> result = tradeManagementService.getTradeDetailsByMonth(year, month,
                portfolioId);

        // Then
        assertTrue(result.containsKey(portfolioId));
        List<TradeDetails> trades = result.get(portfolioId);
        assertEquals(3, trades.size());
        assertTrue(trades.contains(trade1));
        assertTrue(trades.contains(trade2));
        assertTrue(trades.contains(trade3));
        assertFalse(trades.contains(trade4));
        assertFalse(trades.contains(trade5));
    }

    @Test
    void ownerWideDateRangeOmitsPaperPortfolios() {
        TradeDetails broker = createTrade("t1", "broker", LocalDateTime.of(2020, 7, 15, 12, 0));
        TradeDetails paper = createTrade("t2", "paper", LocalDateTime.of(2020, 7, 15, 12, 0));
        when(tradeDetailsService.findModelsByUserIdAndEntryInfoTimestampBetween(
                org.mockito.ArgumentMatchers.eq("test-user"),
                org.mockito.ArgumentMatchers.any(LocalDateTime.class),
                org.mockito.ArgumentMatchers.any(LocalDateTime.class)))
                .thenReturn(Arrays.asList(broker, paper));
        when(portfolioRepository.findByOwnerId("test-user")).thenReturn(List.of(
                am.trade.persistence.entity.PortfolioEntity.builder().portfolioId("paper").kind("PAPER").build(),
                am.trade.persistence.entity.PortfolioEntity.builder().portfolioId("broker").kind("BROKER").build()));

        Map<String, List<TradeDetails>> result = tradeManagementService.getTradeDetailsByMonth(2020, 7, null);

        assertTrue(result.containsKey("broker"));
        assertFalse(result.containsKey("paper"));
        assertEquals(1, result.get("broker").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"holdings", "paged", "v2", "filtered", "day", "month", "quarter", "financial-year", "custom", "heatmap"})
    void holdingsAndCalendarShareBatchesWithoutChangingValuation(String route) {
        String portfolioId = "test-portfolio";
        LocalDate early = LocalDate.of(2020, 7, 10);
        LocalDate later = early.plusDays(1);
        LocalDate previous = am.trade.common.util.NseMarketCalendar.previousTradingDay(
                LocalDate.now(ZoneId.of("Asia/Kolkata")), java.util.Set.of());
        TradeDetails first = openTrade("t1", portfolioId, early, "INFY");
        TradeDetails second = openTrade("t2", portfolioId, early, "INFY");
        TradeDetails third = openTrade("t3", portfolioId, later, "INFY");
        TradeDetails missing = openTrade("t4", portfolioId, early, "TCS");
        List<TradeDetails> trades = List.of(first, second, third, missing);
        var page = PageRequest.of(0, 4, Sort.by("tradeId"));
        if ("holdings".equals(route)) {
            when(tradeDetailsService.findModelsByUserIdAndPortfolioId("test-user", portfolioId)).thenReturn(trades);
        } else if ("paged".equals(route) || "v2".equals(route)) {
            when(tradeDetailsService.findModelsByUserIdAndPortfolioId("test-user", portfolioId, page))
                    .thenReturn(new PageImpl<>(trades, page, 12));
        } else if ("filtered".equals(route)) {
            when(tradeDetailsService.findByFilters(
                    "test-user", List.of(portfolioId), null, null, null, null, null, page))
                    .thenReturn(new PageImpl<>(trades, page, 12));
        } else {
            when(tradeDetailsService.findByUserIdAndPortfolioIdAndEntryInfoTimestampBetween(
                    eq("test-user"), eq(portfolioId), any(LocalDateTime.class), any(LocalDateTime.class)))
                    .thenReturn(trades);
        }
        when(marketDataApiClient.getQuotes(List.of("INFY", "TCS"))).thenReturn(Map.of(
                "INFY", MarketDataResponse.builder().lastPrice(100.0).build(),
                "TCS", MarketDataResponse.builder().lastPrice(200.0).previousClose(190.0).build()));
        when(marketDataApiClient.getClosesOnOrBefore(List.of("INFY", "TCS"), early))
                .thenReturn(Map.of("INFY", 80.0));
        when(marketDataApiClient.getClosesOnOrBefore(List.of("INFY"), later)).thenReturn(Map.of("INFY", 85.0));
        when(marketDataApiClient.getClosesOnOrBefore(List.of("INFY"), previous)).thenReturn(Map.of("INFY", 90.0));

        List<TradeDetails> result = switch (route) {
            case "holdings" -> tradeManagementService.getAllTradesByTradePortfolioId(portfolioId);
            case "paged" -> {
                var response = tradeManagementService.getTradeDetailsByPortfolio(portfolioId, page);
                assertEquals(12, response.getTotalElements());
                yield response.getContent();
            }
            case "v2" -> {
                var response = tradeManagementService.getTradesBySymbolsPage(portfolioId, List.of(), page);
                assertEquals(12, response.getTotalElements());
                yield response.getContent();
            }
            case "filtered" -> tradeManagementService.getTradesByFilters(
                    List.of(portfolioId), null, null, null, null, null, page).getContent();
            case "day" -> tradeManagementService.getTradeDetailsByDay(early, portfolioId).get(portfolioId);
            case "month" -> tradeManagementService.getTradeDetailsByMonth(2020, 7, portfolioId).get(portfolioId);
            case "quarter" -> tradeManagementService.getTradeDetailsByQuarter(2020, 3, portfolioId).get(portfolioId);
            case "financial-year" -> tradeManagementService.getTradeDetailsByFinancialYear(2021, portfolioId).get(portfolioId);
            case "heatmap" -> tradeManagementService.getTradesByDateRange(portfolioId, early, later);
            default -> tradeManagementService.getTradeDetailsByDateRange(early, later, portfolioId).get(portfolioId);
        };

        assertEquals(trades, result);
        assertEquals(new BigDecimal("40.0"), first.getMetrics().getProfitLoss());
        assertEquals(first.getMetrics().getProfitLoss(), second.getMetrics().getProfitLoss());
        assertEquals(new BigDecimal("30.0"), third.getMetrics().getProfitLoss());
        assertEquals(new BigDecimal("20.0"), first.getMetrics().getTodayProfitLoss());
        assertEquals("IMPORT_MARK", first.getMetrics().getUnrealizedBasis());
        assertNull(missing.getMetrics().getProfitLoss());
        assertEquals(new BigDecimal("20.0"), missing.getMetrics().getTodayProfitLoss());
        verify(marketDataApiClient).getQuotes(List.of("INFY", "TCS"));
        if ("holdings".equals(route)) {
            verify(portfolioService).findByPortfolioId(portfolioId);
        } else {
            org.mockito.Mockito.verifyNoInteractions(portfolioService);
        }
        verify(marketDataApiClient).getClosesOnOrBefore(List.of("INFY", "TCS"), early);
        verify(marketDataApiClient).getClosesOnOrBefore(List.of("INFY"), later);
        verify(marketDataApiClient).getClosesOnOrBefore(List.of("INFY"), previous);
        verifyNoMoreInteractions(marketDataApiClient);
    }

    @Test
    void getAllTradesByTradePortfolioId_schemeMfTrades_usesSingleBatchResolveMarks() {
        String portfolioId = "mf-portfolio";
        TradeDetails mf1 = createTrade("t-mf-1", portfolioId, LocalDateTime.of(2026, 1, 10, 10, 0));
        mf1.setSymbol("INF247L01999");
        mf1.setStatus(TradeStatus.OPEN);
        mf1.getEntryInfo().setQuantity(10);
        mf1.setInstrumentInfo(am.trade.common.models.InstrumentInfo.builder()
                .symbol("INF247L01999")
                .isin("INF247L01999")
                .description("Motilal Oswal Midcap Fund")
                .build());

        TradeDetails mf2 = createTrade("t-mf-2", portfolioId, LocalDateTime.of(2026, 1, 12, 10, 0));
        mf2.setSymbol("INF206A01022");
        mf2.setStatus(TradeStatus.OPEN);
        mf2.getEntryInfo().setQuantity(5);
        mf2.setInstrumentInfo(am.trade.common.models.InstrumentInfo.builder()
                .symbol("INF206A01022")
                .isin("INF206A01022")
                .description("Quant Small Cap Fund")
                .build());

        when(tradeDetailsService.findModelsByUserIdAndPortfolioId("test-user", portfolioId))
                .thenReturn(List.of(mf1, mf2));
        when(mutualFundNavClient.resolveMarks(org.mockito.ArgumentMatchers.anyMap()))
                .thenReturn(Map.of(
                        "INF247L01999", new am.trade.api.client.MutualFundNavMark(
                                "INF247L01999", "Motilal Oswal Midcap Fund", 100.0, 99.0, LocalDate.of(2026, 12, 4)),
                        "INF206A01022", new am.trade.api.client.MutualFundNavMark(
                                "INF206A01022", "Quant Small Cap Fund", 200.0, 198.0, LocalDate.of(2026, 12, 4))));

        List<TradeDetails> result = tradeManagementService.getAllTradesByTradePortfolioId(portfolioId);

        assertEquals(2, result.size());
        verify(mutualFundNavClient).resolveMarks(org.mockito.ArgumentMatchers.anyMap());
        verifyNoMoreInteractions(mutualFundNavClient);
        assertEquals(BigDecimal.valueOf(100.0), result.get(0).getCurrentPrice());
        assertEquals(BigDecimal.valueOf(200.0), result.get(1).getCurrentPrice());
    }

    @Test
    void fetchHistoricalCloses_resolvesPreviousTradingSessionAcrossMondayAndHolidays() {
        String portfolioId = "holiday-portfolio";
        LocalDate importDay = LocalDate.of(2026, 10, 1);
        LocalDate tuesdayAfterHoliday = LocalDate.of(2026, 10, 20);
        LocalDate expectedPrevious = LocalDate.of(2026, 10, 16); // Monday Oct 19 holiday -> Friday Oct 16

        tradeManagementService.setNseHolidaysCsv("2026-10-19");
        tradeManagementService.setClock(java.time.Clock.fixed(
                tuesdayAfterHoliday.atTime(10, 30).atZone(ZoneId.of("Asia/Kolkata")).toInstant(),
                java.time.ZoneOffset.UTC));

        TradeDetails trade = openTrade("t-hol-1", portfolioId, importDay, "INFY");
        when(tradeDetailsService.findModelsByUserIdAndPortfolioId("test-user", portfolioId))
                .thenReturn(List.of(trade));
        when(marketDataApiClient.getQuotes(List.of("INFY")))
                .thenReturn(Map.of("INFY", MarketDataResponse.builder().lastPrice(110.0).build()));
        when(marketDataApiClient.getClosesOnOrBefore(List.of("INFY"), importDay))
                .thenReturn(Map.of("INFY", 90.0));
        when(marketDataApiClient.getClosesOnOrBefore(List.of("INFY"), expectedPrevious))
                .thenReturn(Map.of("INFY", 100.0));

        List<TradeDetails> result = tradeManagementService.getAllTradesByTradePortfolioId(portfolioId);

        assertEquals(new BigDecimal("20.0"), result.get(0).getMetrics().getTodayProfitLoss());
        verify(marketDataApiClient).getClosesOnOrBefore(List.of("INFY"), expectedPrevious);
        verify(marketDataApiClient).getClosesOnOrBefore(List.of("INFY"), importDay);
    }

    @Test
    void getOpenTradeValuations_isolatesEquityEnrichmentFromSchemeMfAndHistoricalFailures() {
        String portfolioId = "mixed-portfolio";
        LocalDate importDay = LocalDate.of(2026, 10, 1);

        TradeDetails eq = openTrade("t-eq-1", portfolioId, importDay, "HDBFS");
        TradeDetails mf = createTrade("t-mf-fail", portfolioId, importDay.atStartOfDay());
        mf.setSymbol("INF209K01157");
        mf.setStatus(TradeStatus.OPEN);
        mf.getEntryInfo().setQuantity(10);
        mf.setInstrumentInfo(am.trade.common.models.InstrumentInfo.builder()
                .symbol("INF209K01157")
                .isin("INF209K01157")
                .description("Aditya Birla Sun Life Large Cap Fund")
                .build());

        when(tradeDetailsService.findOpenModelsByUserIdAndTradeIds("test-user", List.of("t-eq-1", "t-mf-fail")))
                .thenReturn(List.of(eq, mf));
        when(marketDataApiClient.getQuotes(List.of("HDBFS")))
                .thenReturn(Map.of("HDBFS", MarketDataResponse.builder()
                        .lastPrice(745.5)
                        .previousClose(740.0)
                        .timestamp(java.time.Instant.parse("2026-12-08T05:30:00Z"))
                        .stale(true)
                        .build()));
        when(marketDataApiClient.getClosesOnOrBefore(List.of("HDBFS"), importDay))
                .thenThrow(new RuntimeException("historical service down"));
        when(mutualFundNavClient.resolveMarks(org.mockito.ArgumentMatchers.anyMap()))
                .thenThrow(new RuntimeException("mf catalog 504"));

        List<am.trade.api.service.TradeValuation> valuations =
                tradeManagementService.getOpenTradeValuations(List.of("t-eq-1", "t-mf-fail"));

        assertEquals(1, valuations.size());
        assertEquals("t-eq-1", valuations.get(0).tradeId());
        assertEquals(BigDecimal.valueOf(745.5), valuations.get(0).currentPrice());
        assertEquals(new BigDecimal("11.0"), valuations.get(0).todayProfitLoss());
        assertEquals(java.time.Instant.parse("2026-12-08T05:30:00Z"), valuations.get(0).quoteTimestamp());
        assertTrue(valuations.get(0).priceStale());
    }

    @Test
    void getOpenTradeValuationsPropagatesSchemeMfNavDateAndStaleFlag() {
        var fixedClock = java.time.Clock.fixed(
                java.time.Instant.parse("2026-12-08T08:00:00Z"),
                java.time.ZoneOffset.UTC);
        tradeManagementService.setClock(fixedClock);

        TradeDetails recentMf = openTrade("mf-recent", "p-1", LocalDate.of(2026, 12, 1), "INF174K01LS2");
        recentMf.setInstrumentInfo(am.trade.common.models.InstrumentInfo.builder()
                .symbol("INF174K01LS2")
                .isin("INF174K01LS2")
                .description("Kotak Flexicap Direct Growth")
                .build());
        TradeDetails oldMf = openTrade("mf-old", "p-1", LocalDate.of(2026, 12, 1), "INF209K01165");
        oldMf.setInstrumentInfo(am.trade.common.models.InstrumentInfo.builder()
                .symbol("INF209K01165")
                .isin("INF209K01165")
                .description("Aditya Birla Frontline Equity")
                .build());

        when(tradeDetailsService.findOpenModelsByUserIdAndTradeIds("test-user", List.of("mf-recent", "mf-old")))
                .thenReturn(List.of(recentMf, oldMf));
        when(mutualFundNavClient.resolveMarks(org.mockito.ArgumentMatchers.anyMap()))
                .thenReturn(Map.of(
                        "INF174K01LS2", new am.trade.api.client.MutualFundNavMark(
                                "INF174K01LS2", "Kotak Flexicap Direct Growth", 95.5, 95.0, LocalDate.of(2026, 12, 7)),
                        "INF209K01165", new am.trade.api.client.MutualFundNavMark(
                                "INF209K01165", "Aditya Birla Frontline Equity", 510.0, 508.0, LocalDate.of(2026, 12, 4))));

        List<am.trade.api.service.TradeValuation> valuations =
                tradeManagementService.getOpenTradeValuations(List.of("mf-recent", "mf-old"));

        assertEquals(2, valuations.size());
        var recent = valuations.stream().filter(v -> "mf-recent".equals(v.tradeId())).findFirst().orElseThrow();
        var old = valuations.stream().filter(v -> "mf-old".equals(v.tradeId())).findFirst().orElseThrow();

        assertEquals(LocalDate.of(2026, 12, 7).atTime(15, 30).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant(),
                recent.quoteTimestamp());
        assertFalse(recent.priceStale());

        assertEquals(LocalDate.of(2026, 12, 4).atTime(15, 30).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant(),
                old.quoteTimestamp());
        assertTrue(old.priceStale());
    }

    @Test
    void getOpenTradeValuations_routesListedEtfWithInfIsinToEquityQuotesInsteadOfMfCatalog() {
        TradeDetails etf = openTrade("t-etf-gold", "p-1", LocalDate.of(2026, 12, 1), "GOLDBEES");
        etf.setInstrumentInfo(am.trade.common.models.InstrumentInfo.builder()
                .symbol("GOLDBEES")
                .isin("INF204KB17I5")
                .description("NIPPON INDIA ETF GOLD BEES")
                .build());

        when(tradeDetailsService.findOpenModelsByUserIdAndTradeIds("test-user", List.of("t-etf-gold")))
                .thenReturn(List.of(etf));
        when(marketDataApiClient.getQuotes(List.of("GOLDBEES")))
                .thenReturn(Map.of("GOLDBEES", MarketDataResponse.builder()
                        .lastPrice(72.5)
                        .previousClose(71.5)
                        .timestamp(java.time.Instant.parse("2026-12-08T10:30:00Z"))
                        .stale(false)
                        .build()));

        List<am.trade.api.service.TradeValuation> valuations =
                tradeManagementService.getOpenTradeValuations(List.of("t-etf-gold"));

        assertEquals(1, valuations.size());
        assertEquals(BigDecimal.valueOf(72.5), valuations.get(0).currentPrice());
        assertEquals(new BigDecimal("2.0"), valuations.get(0).todayProfitLoss());
        assertEquals(java.time.Instant.parse("2026-12-08T10:30:00Z"), valuations.get(0).quoteTimestamp());
        assertFalse(valuations.get(0).priceStale());
        org.mockito.Mockito.verifyNoInteractions(mutualFundNavClient);
    }

    private TradeDetails openTrade(String id, String portfolioId, LocalDate date, String symbol) {
        TradeDetails trade = createTrade(id, portfolioId, date.atStartOfDay());
        trade.setSymbol(symbol);
        trade.setStatus(TradeStatus.OPEN);
        trade.getEntryInfo().setQuantity(2);
        return trade;
    }

    private TradeDetails createTrade(String id, String portfolioId, LocalDateTime entryTime) {
        return TradeDetails.builder()
                .tradeId(id)
                .portfolioId(portfolioId)
                .entryInfo(EntryExitInfo.builder().timestamp(entryTime).build())
                .build();
    }
}
