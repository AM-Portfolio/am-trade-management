package am.trade.api.service.impl;

import am.trade.api.client.AmPortfolioDemoClient;
import am.trade.common.models.AssetAllocation;
import am.trade.common.models.EntryExitInfo;
import am.trade.common.models.PortfolioMetrics;
import am.trade.common.models.PortfolioModel;
import am.trade.common.models.TradeDetails;
import am.trade.common.models.TradeMetrics;
import am.trade.models.enums.AssetClass;
import am.trade.services.service.PortfolioService;
import am.trade.services.service.TradeDetailsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioSummaryServiceImplNormalizeTest {

    private static final String DEMO_DISPLAY_NAME = "Demo Portfolio";

    @Mock
    private PortfolioService portfolioService;
    @Mock
    private TradeDetailsService tradeDetailsService;
    @Mock
    private AmPortfolioDemoClient amPortfolioDemoClient;

    private PortfolioSummaryServiceImpl service;

    private final String demoId = UUID.randomUUID().toString();
    private final String personalDemoId = UUID.randomUUID().toString();

    @BeforeEach
    void setUp() {
        service = new PortfolioSummaryServiceImpl(
                portfolioService, tradeDetailsService, amPortfolioDemoClient);
        ReflectionTestUtils.setField(service, "demoPortfolioId", demoId);
        lenient().when(amPortfolioDemoClient.ensurePersonalDemoId(any()))
                .thenReturn(personalDemoId);
        lenient().when(portfolioService.savePortfolio(any()))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void portfolioPerformanceCarriesForwardDaysWithoutProfitLoss() {
        LocalDate first = LocalDate.of(2026, 12, 1);
        LocalDate second = first.plusDays(1);
        LocalDate third = second.plusDays(1);
        List<String> ids = List.of("gain", "open", "incomplete", "loss", "undated");
        when(portfolioService.findByPortfolioId("fixture")).thenReturn(Optional.of(
                PortfolioModel.builder().portfolioId("fixture").tradeIds(ids).build()));
        when(tradeDetailsService.findModelsByTradeIds(ids)).thenReturn(List.of(
                performanceTrade(first, TradeMetrics.builder().profitLoss(new BigDecimal("120.50")).build()),
                performanceTrade(first, null),
                performanceTrade(second, TradeMetrics.builder().build()),
                performanceTrade(third, TradeMetrics.builder().profitLoss(new BigDecimal("-20.50")).build()),
                TradeDetails.builder().metrics(TradeMetrics.builder().profitLoss(BigDecimal.TEN).build()).build()));

        assertEquals(Map.of(first, 120.5, second, 120.5, third, 100.0),
                service.getPortfolioPerformance("fixture", first, third));
    }

    private static TradeDetails performanceTrade(LocalDate date, TradeMetrics metrics) {
        return TradeDetails.builder()
                .entryInfo(EntryExitInfo.builder().timestamp(date.atStartOfDay()).build())
                .metrics(metrics)
                .build();
    }

    @Test
    void normalize_dedupesSamePortfolioId_andRenamesDemo() {
        String owner = "owner-" + UUID.randomUUID();
        PortfolioModel a = PortfolioModel.builder()
                .portfolioId(demoId)
                .name("Upstox")
                .ownerId(owner)
                .tradeIds(List.of("t1", "t2", "t3"))
                .build();
        PortfolioModel b = PortfolioModel.builder()
                .portfolioId(demoId)
                .name("Upstox")
                .ownerId(owner)
                .tradeIds(List.of("t1"))
                .build();

        List<PortfolioModel> out = service.normalizeOwnerPortfolios(List.of(a, b), owner, personalDemoId);

        assertEquals(1, out.size());
        assertEquals(DEMO_DISPLAY_NAME, out.get(0).getName());
        assertEquals(personalDemoId, out.get(0).getPortfolioId());
        assertEquals(3, out.get(0).getTradeIds().size());
    }

    @Test
    void normalize_collapsesSameNameDifferentIds_prefersRealOverDemo() {
        String owner = "owner-" + UUID.randomUUID();
        String otherId = UUID.randomUUID().toString();
        PortfolioModel upstoxClone = PortfolioModel.builder()
                .portfolioId(otherId)
                .name("Upstox")
                .ownerId(owner)
                .tradeIds(List.of("t1", "t2", "t3"))
                .build();
        PortfolioModel demoRow = PortfolioModel.builder()
                .portfolioId(demoId)
                .name("Upstox")
                .ownerId(owner)
                .tradeIds(List.of("t1", "t2", "t3"))
                .build();

        List<PortfolioModel> out = service.normalizeOwnerPortfolios(List.of(upstoxClone, demoRow), owner, personalDemoId);

        assertEquals(1, out.size());
        assertEquals(otherId, out.get(0).getPortfolioId());
        assertEquals("Upstox", out.get(0).getName());
    }

    @Test
    void normalize_keepsTwoDistinctNonDemoPortfoliosWithSameName() {
        String owner = "owner-" + UUID.randomUUID();
        String idA = UUID.randomUUID().toString();
        String idB = UUID.randomUUID().toString();
        PortfolioModel a = PortfolioModel.builder()
                .portfolioId(idA)
                .name("Upstox")
                .ownerId(owner)
                .tradeIds(List.of("t1", "t2", "t3"))
                .build();
        PortfolioModel b = PortfolioModel.builder()
                .portfolioId(idB)
                .name("Upstox")
                .ownerId(owner)
                .tradeIds(List.of("t4"))
                .build();

        List<PortfolioModel> out = service.normalizeOwnerPortfolios(List.of(a, b), owner, personalDemoId);

        assertEquals(2, out.size());
        assertTrue(out.stream().anyMatch(p -> idA.equals(p.getPortfolioId())));
        assertTrue(out.stream().anyMatch(p -> idB.equals(p.getPortfolioId())));
    }

    @Test
    void getPortfolioSummaries_emptyOwner_injectsPersonalDemoId() {
        String owner = "owner-" + UUID.randomUUID();
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of());
        when(portfolioService.findByPortfolioId(demoId)).thenReturn(Optional.of(
                PortfolioModel.builder()
                        .portfolioId(demoId)
                        .name("Zerodha")
                        .ownerId("demo-owner")
                        .tradeIds(List.of("d1"))
                        .build()));

        List<PortfolioModel> out = service.getPortfolioSummariesByOwnerId(owner);

        assertEquals(1, out.size());
        assertEquals(DEMO_DISPLAY_NAME, out.get(0).getName());
        assertEquals(personalDemoId, out.get(0).getPortfolioId());
        assertNotEquals(demoId, out.get(0).getPortfolioId());
        assertEquals(owner, out.get(0).getOwnerId());
    }

    @Test
    void ownerSummaryBatchesTradeReadsAndPreservesPerPortfolioTotals() {
        String owner = "test-owner";
        PortfolioModel first = portfolio(owner, "first", "t1", "t1");
        PortfolioModel second = portfolio(owner, "second", "t2");
        PortfolioModel demo = portfolio(owner, demoId, "t3");
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of(first, second, demo));
        when(tradeDetailsService.findModelsByTradeIds(List.of("t1", "t2", "t3")))
                .thenReturn(List.of(trade("t1", "100"), trade("t2", "200"), trade("t3", "300")));

        List<PortfolioModel> result = service.getPortfolioSummariesByOwnerId(owner);

        assertEquals(List.of("first", "second", personalDemoId), result.stream().map(PortfolioModel::getPortfolioId).toList());
        assertEquals(List.of(new BigDecimal("100"), new BigDecimal("200"), new BigDecimal("300")),
                result.stream().map(p -> p.getMetrics().getTotalValue()).toList());
        verify(tradeDetailsService).findModelsByTradeIds(List.of("t1", "t2", "t3"));
        verify(amPortfolioDemoClient).ensurePersonalDemoId(owner);
    }

    @Test
    void ownerSummaryIncludesPersonalDemoAlongsideTradeOnlyBooks() {
        String owner = "test-owner";
        PortfolioModel tradeBook = PortfolioModel.builder()
                .portfolioId("trade-only")
                .ownerId(owner)
                .name("Zerodha")
                .tradeIds(List.of())
                .build();
        PortfolioModel template = PortfolioModel.builder()
                .portfolioId(demoId)
                .name(DEMO_DISPLAY_NAME)
                .tradeIds(List.of())
                .build();
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of(tradeBook));
        when(portfolioService.findByPortfolioId(demoId)).thenReturn(Optional.of(template));

        List<PortfolioModel> result = service.getPortfolioSummariesByOwnerId(owner);

        assertEquals(List.of("trade-only", personalDemoId),
                result.stream().map(PortfolioModel::getPortfolioId).toList());
        assertEquals(DEMO_DISPLAY_NAME, result.get(1).getName());
    }

    @Test
    void ownerSummaryKeepsSavedTotalsWhenTradeReadFails() {
        String owner = "test-owner";
        PortfolioModel first = portfolio(owner, "first", "t1");
        first.setMetrics(PortfolioMetrics.builder().totalValue(new BigDecimal("100")).build());
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of(first));
        when(tradeDetailsService.findModelsByTradeIds(List.of("t1"))).thenThrow(new IllegalStateException("test read failure"));

        List<PortfolioModel> result = service.getPortfolioSummariesByOwnerId(owner);

        assertEquals(new BigDecimal("100"), result.get(0).getMetrics().getTotalValue());
        verify(portfolioService, never()).savePortfolio(any());
    }

    @Test
    void ownerSummaryKeepsFullyClosedBooksForAnalysisButZerosCurrentValue() {
        String owner = "test-owner";
        PortfolioModel openBook = portfolio(owner, "open-book", "open-trade");
        PortfolioModel closedBook = portfolio(owner, "history-book", "closed-trade");
        closedBook.setMetrics(PortfolioMetrics.builder().totalValue(new BigDecimal("5000")).build());
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of(openBook, closedBook));
        when(tradeDetailsService.findModelsByTradeIds(List.of("open-trade", "closed-trade")))
                .thenReturn(List.of(
                        TradeDetails.builder().tradeId("open-trade").status(am.trade.models.enums.TradeStatus.OPEN).build(),
                        TradeDetails.builder().tradeId("closed-trade").status(am.trade.models.enums.TradeStatus.WIN).build()));

        List<PortfolioModel> result = service.getPortfolioSummariesByOwnerId(owner);

        assertEquals(List.of("open-book", "history-book"), result.stream().map(PortfolioModel::getPortfolioId).toList());
        assertEquals(BigDecimal.ZERO, result.get(1).getMetrics().getTotalValue());
        assertEquals(0, result.get(1).getMetrics().getOpenPositions());
        verify(portfolioService).updatePortfolioValueIfPresent(closedBook, BigDecimal.ZERO);
        verify(portfolioService, never()).savePortfolio(closedBook);
    }

    @Test
    void ownerSummaryKeepsBooksWhenTradeStatusIsUnknown() {
        String owner = "test-owner";
        PortfolioModel book = portfolio(owner, "unknown-status-book", "legacy-trade");
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of(book));
        when(tradeDetailsService.findModelsByTradeIds(List.of("legacy-trade")))
                .thenReturn(List.of(TradeDetails.builder().tradeId("legacy-trade").build()));

        List<PortfolioModel> result = service.getPortfolioSummariesByOwnerId(owner);

        assertEquals(List.of("unknown-status-book"), result.stream().map(PortfolioModel::getPortfolioId).toList());
    }

    @Test
    void ownerSummaryKeepsLegacyClosedBookForAnalysisAndZerosCurrentValue() {
        String owner = "test-owner";
        PortfolioModel legacyBook = PortfolioModel.builder()
                .ownerId(owner).portfolioId("legacy-history").name("Legacy history")
                .metrics(PortfolioMetrics.builder().totalValue(new BigDecimal("700")).build()).build();
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of(legacyBook));
        when(tradeDetailsService.findByPortfolioIdIn(List.of("legacy-history")))
                .thenReturn(List.of(TradeDetails.builder()
                        .tradeId("closed-trade").portfolioId("legacy-history")
                        .userId(owner)
                        .status(am.trade.models.enums.TradeStatus.WIN).build()));

        List<PortfolioModel> result = service.getPortfolioSummariesByOwnerId(owner);

        assertEquals(List.of(legacyBook), result);
        assertEquals(BigDecimal.ZERO, result.get(0).getMetrics().getTotalValue());
    }

    private static PortfolioModel portfolio(String owner, String id, String... tradeIds) {
        return PortfolioModel.builder().ownerId(owner).portfolioId(id).name(id).tradeIds(List.of(tradeIds)).build();
    }

    private static TradeDetails trade(String id, String cost) {
        return TradeDetails.builder().tradeId(id)
                .status(am.trade.models.enums.TradeStatus.OPEN)
                .entryInfo(EntryExitInfo.builder().totalValue(new BigDecimal(cost)).build()).build();
    }

    @Test
    void getPortfolioSummaries_emptyOwner_noPersonalDemo_skipsInject() {
        String owner = "owner-" + UUID.randomUUID();
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of());
        when(amPortfolioDemoClient.ensurePersonalDemoId(owner)).thenReturn(null);

        List<PortfolioModel> out = service.getPortfolioSummariesByOwnerId(owner);

        assertTrue(out.isEmpty());
    }

    @Test
    void getPortfolioSummaries_realBroker_dropsPersistedDemoStub() {
        String owner = "owner-" + UUID.randomUUID();
        when(amPortfolioDemoClient.ensurePersonalDemoId(owner)).thenReturn(null);
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of(
                PortfolioModel.builder()
                        .portfolioId(personalDemoId)
                        .name(DEMO_DISPLAY_NAME)
                        .ownerId(owner)
                        .tradeIds(List.of("d1"))
                        .build(),
                PortfolioModel.builder()
                        .portfolioId(UUID.randomUUID().toString())
                        .name("Zerodha")
                        .ownerId(owner)
                        .tradeIds(List.of("z1"))
                        .build()));

        List<PortfolioModel> out = service.getPortfolioSummariesByOwnerId(owner);

        assertEquals(1, out.size());
        assertEquals("Zerodha", out.get(0).getName());
    }

    @Test
    void normalize_renamesDemoIdToDemoPortfolio_withPersonalId() {
        String owner = "owner-" + UUID.randomUUID();
        PortfolioModel row = PortfolioModel.builder()
                .portfolioId(demoId)
                .name("Zerodha")
                .ownerId(owner)
                .build();

        List<PortfolioModel> out = service.normalizeOwnerPortfolios(List.of(row), owner, personalDemoId);

        assertEquals(1, out.size());
        assertEquals(DEMO_DISPLAY_NAME, out.get(0).getName());
        assertEquals(personalDemoId, out.get(0).getPortfolioId());
        assertTrue(out.get(0).getOwnerId().equals(owner));
    }

    @Test
    void normalize_dropsSharedDemoWhenEnsureReturnsNull() {
        String owner = "owner-" + UUID.randomUUID();
        PortfolioModel row = PortfolioModel.builder()
                .portfolioId(demoId)
                .name("Zerodha")
                .ownerId(owner)
                .build();

        List<PortfolioModel> out = service.normalizeOwnerPortfolios(List.of(row), owner, null);

        assertTrue(out.isEmpty());
    }

    @Test
    void normalize_cloneDemo_preservesAssetAllocations() {
        String owner = "owner-" + UUID.randomUUID();
        AssetAllocation equity = AssetAllocation.builder()
                .assetClass(AssetClass.STOCK)
                .currentPercentage(BigDecimal.valueOf(70))
                .targetPercentage(BigDecimal.valueOf(60))
                .build();
        PortfolioModel row = PortfolioModel.builder()
                .portfolioId(demoId)
                .name("Zerodha")
                .ownerId("demo-owner")
                .assetAllocations(List.of(equity))
                .build();

        List<PortfolioModel> out = service.normalizeOwnerPortfolios(List.of(row), owner, personalDemoId);

        assertEquals(1, out.size());
        assertEquals(DEMO_DISPLAY_NAME, out.get(0).getName());
        assertEquals(1, out.get(0).getAssetAllocations().size());
        assertEquals(AssetClass.STOCK, out.get(0).getAssetAllocations().get(0).getAssetClass());
    }

    @Test
    void normalize_sameId_prefersNewerLastUpdatedOverLargerTradeCount() {
        String owner = "owner-" + UUID.randomUUID();
        String id = UUID.randomUUID().toString();
        LocalDateTime older = LocalDateTime.of(2026, 1, 1, 0, 0);
        LocalDateTime newer = LocalDateTime.of(2026, 10, 1, 0, 0);
        PortfolioModel staleMoreTrades = PortfolioModel.builder()
                .portfolioId(id)
                .name("Upstox")
                .ownerId(owner)
                .tradeIds(List.of("t1", "t2", "t3"))
                .lastUpdatedDate(older)
                .build();
        PortfolioModel freshFewerTrades = PortfolioModel.builder()
                .portfolioId(id)
                .name("Upstox")
                .ownerId(owner)
                .tradeIds(List.of("t1"))
                .lastUpdatedDate(newer)
                .build();

        List<PortfolioModel> out = service.normalizeOwnerPortfolios(
                List.of(staleMoreTrades, freshFewerTrades), owner, personalDemoId);

        assertEquals(1, out.size());
        assertEquals(1, out.get(0).getTradeIds().size());
        assertEquals(newer, out.get(0).getLastUpdatedDate());
    }

    @Test
    void normalize_nullAndEmpty_returnsEmpty() {
        assertTrue(service.normalizeOwnerPortfolios(null, "o", null).isEmpty());
        assertTrue(service.normalizeOwnerPortfolios(List.of(), "o", null).isEmpty());
    }

    @Test
    void getPortfolioSummaries_blankOwner_throws() {
        try {
            service.getPortfolioSummariesByOwnerId("  ");
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException ex) {
            assertTrue(ex.getMessage().contains("Owner ID"));
        }
    }

    @Test
    void dropEmptyCdslAggregatorShells_hidesEmptyCasKeepsZerodha() {
        PortfolioModel cas = PortfolioModel.builder()
                .portfolioId(UUID.randomUUID().toString())
                .name("CDSL CAS")
                .tradeIds(List.of())
                .build();
        PortfolioModel zerodha = PortfolioModel.builder()
                .portfolioId(UUID.randomUUID().toString())
                .name("Zerodha")
                .tradeIds(List.of("z1", "z2"))
                .build();
        PortfolioModel valuedResidual = PortfolioModel.builder()
                .portfolioId(UUID.randomUUID().toString())
                .name("CDSL CAS")
                .tradeIds(List.of("r1"))
                .build();

        List<PortfolioModel> out = service.dropEmptyCdslAggregatorShells(
                List.of(cas, zerodha, valuedResidual));

        assertEquals(2, out.size());
        assertTrue(out.stream().anyMatch(p -> "Zerodha".equals(p.getName())));
        assertTrue(out.stream().anyMatch(p -> "CDSL CAS".equals(p.getName())
                && p.getTradeIds() != null && !p.getTradeIds().isEmpty()));
    }

    @Test
    void getPortfolioSummaries_hidesEmptyCdslCas() {
        String owner = "owner-" + UUID.randomUUID();
        when(amPortfolioDemoClient.ensurePersonalDemoId(owner)).thenReturn(null);
        when(portfolioService.findByOwnerId(owner)).thenReturn(List.of(
                PortfolioModel.builder()
                        .portfolioId(UUID.randomUUID().toString())
                        .name("CDSL CAS")
                        .ownerId(owner)
                        .tradeIds(List.of())
                        .build(),
                PortfolioModel.builder()
                        .portfolioId(UUID.randomUUID().toString())
                        .name("Zerodha")
                        .ownerId(owner)
                        .tradeIds(List.of("z1"))
                        .build()));

        List<PortfolioModel> out = service.getPortfolioSummariesByOwnerId(owner);

        assertEquals(1, out.size());
        assertEquals("Zerodha", out.get(0).getName());
    }
}
