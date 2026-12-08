package am.trade.api.service.impl;

import am.trade.api.client.MarketDataApiClient;
import am.trade.common.models.InstrumentInfo;
import am.trade.common.models.TradeDetails;
import am.trade.common.util.ValidationUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PortfolioSyncInstrumentResolverImplTest {

    private static final String RELIANCE_ISIN = "INE002A01018";

    @Mock
    private MarketDataApiClient marketDataApiClient;
    @Mock
    private ValidationUtils validationUtils;

    private PortfolioSyncInstrumentResolverImpl resolver;

    @BeforeEach
    void setUp() {
        resolver = new PortfolioSyncInstrumentResolverImpl(marketDataApiClient, validationUtils);
    }

    @Test
    void resolveForSync_isinHit_skipsSymbolNameFallback() {
        TradeDetails trade = TradeDetails.builder()
                .tradeId("t-isin")
                .symbol(RELIANCE_ISIN)
                .instrumentInfo(InstrumentInfo.builder().isin(RELIANCE_ISIN).build())
                .build();

        when(validationUtils.isValidIsin(RELIANCE_ISIN)).thenReturn(true);
        when(validationUtils.isValidIsin("RELIANCE")).thenReturn(false);

        Map<String, String> isinInfo = new HashMap<>();
        isinInfo.put("symbol", "RELIANCE");
        isinInfo.put("description", "Reliance Industries Ltd");
        when(marketDataApiClient.resolveTickersByIsins(List.of(RELIANCE_ISIN)))
                .thenReturn(Map.of(RELIANCE_ISIN, isinInfo));

        resolver.resolveForSync(trade);

        assertEquals("RELIANCE", trade.getSymbol());
        assertEquals("Reliance Industries Ltd", trade.getInstrumentInfo().getDescription());
        verify(marketDataApiClient, never()).resolveTickersByQueries(anyList(), anyList());
    }

    @Test
    void resolveForSync_symbolNoOp_fallsThroughToNameAlias() {
        TradeDetails trade = TradeDetails.builder()
                .tradeId("t-alias")
                .symbol("IDEA")
                .instrumentInfo(InstrumentInfo.builder()
                        .symbol("IDEA")
                        .description("Vodafone Idea Limited")
                        .build())
                .build();

        when(validationUtils.isValidIsin("IDEA")).thenReturn(false);
        when(validationUtils.isValidIsin("VODAFONEIDEA")).thenReturn(false);

        Map<String, String> symbolHit = Map.of("symbol", "IDEA", "description", "Idea Cellular");
        Map<String, String> nameHit = Map.of("symbol", "VODAFONEIDEA", "description", "Vodafone Idea Limited");
        Map<String, Map<String, String>> byQuery = new HashMap<>();
        byQuery.put("IDEA", symbolHit);
        byQuery.put("VODAFONE IDEA LIMITED", nameHit);

        when(marketDataApiClient.resolveTickersByQueries(
                anyList(), eq(List.of("SYMBOL", "COMPANY_NAME")))).thenReturn(byQuery);

        resolver.resolveForSync(trade);

        assertEquals("VODAFONEIDEA", trade.getSymbol());
        assertEquals("Vodafone Idea Limited", trade.getInstrumentInfo().getDescription());
    }

    @Test
    void stripBrokerSeriesSuffix_removesEqAndBe() {
        assertEquals("RELIANCE", PortfolioSyncInstrumentResolverImpl.stripBrokerSeriesSuffix("RELIANCE-EQ"));
        assertEquals("YESBANK", PortfolioSyncInstrumentResolverImpl.stripBrokerSeriesSuffix("YESBANK - BE"));
        assertEquals("TCS", PortfolioSyncInstrumentResolverImpl.stripBrokerSeriesSuffix("TCS"));
    }

    @Test
    void resolveForSync_nullAndEmpty_noop() {
        resolver.resolveForSync((TradeDetails) null);
        resolver.resolveForSync(List.of());
        verify(marketDataApiClient, never()).resolveTickersByIsins(anyList());
    }

    @Test
    void resolveForSync_schemeMfIsin_humanNameSkipsMarketData() {
        String mfIsin = "INF247L01999";
        TradeDetails trade = TradeDetails.builder()
                .tradeId("t-mf")
                .symbol("829REC34")
                .instrumentInfo(InstrumentInfo.builder()
                        .isin(mfIsin)
                        .description("MOTILAL OSWAL AMC LTD#MOTILAL OSWAL MF- MOTILAL OSWAL SMALL CAP FUND-DIRECT-GROWTH")
                        .build())
                .build();

        resolver.resolveForSync(trade);

        assertEquals(mfIsin, trade.getInstrumentInfo().getIsin());
        // Symbol/Company must be human fund name — not INF* or REC poison.
        org.junit.jupiter.api.Assertions.assertFalse(
                trade.getSymbol().startsWith("INF"),
                "symbol should not be bare ISIN: " + trade.getSymbol());
        org.junit.jupiter.api.Assertions.assertFalse(
                "829REC34".equalsIgnoreCase(trade.getSymbol()));
        org.junit.jupiter.api.Assertions.assertTrue(
                trade.getInstrumentInfo().getDescription().toUpperCase().contains("SMALL CAP"));
        verify(marketDataApiClient, never()).resolveTickersByIsins(anyList());
        verify(marketDataApiClient, never()).resolveTickersByQueries(anyList(), anyList());
    }

    @Test
    void resolveForSync_schemeMfSymbolOnly_replacesIsinWithFallbackLabel() {
        String mfIsin = "INF194KB1AL4";
        TradeDetails trade = TradeDetails.builder()
                .tradeId("t-mf-sym")
                .symbol(mfIsin)
                .instrumentInfo(InstrumentInfo.builder().isin(mfIsin).build())
                .build();

        resolver.resolveForSync(List.of(trade));

        assertEquals(mfIsin, trade.getInstrumentInfo().getIsin());
        // No broker description → ISIN remains last-resort display label.
        assertEquals(mfIsin, trade.getSymbol());
        verify(marketDataApiClient, never()).resolveTickersByIsins(anyList());
    }

    @Test
    void resolveForSync_poisonedRecLimitedDescription_dropsIssuerLabel() {
        String mfIsin = "INF194KB1AL4";
        TradeDetails trade = TradeDetails.builder()
                .tradeId("t-mf-poison")
                .symbol("829REC34")
                .instrumentInfo(InstrumentInfo.builder()
                        .isin(mfIsin)
                        .description("REC LIMITED")
                        .build())
                .build();

        resolver.resolveForSync(trade);

        assertEquals(mfIsin, trade.getInstrumentInfo().getIsin());
        assertEquals(mfIsin, trade.getSymbol());
        assertEquals(mfIsin, trade.getInstrumentInfo().getDescription());
        verify(marketDataApiClient, never()).resolveTickersByIsins(anyList());
        verify(marketDataApiClient, never()).resolveTickersByQueries(anyList(), anyList());
    }

    @Test
    void resolveForSync_realRecEquity_stillUsesMarketData() {
        String recIsin = "INE020B01018";
        TradeDetails trade = TradeDetails.builder()
                .tradeId("t-rec")
                .symbol(recIsin)
                .instrumentInfo(InstrumentInfo.builder()
                        .isin(recIsin)
                        .description("REC Limited")
                        .build())
                .build();

        when(validationUtils.isValidIsin(recIsin)).thenReturn(true);
        when(validationUtils.isValidIsin("RECLTD")).thenReturn(false);
        when(marketDataApiClient.resolveTickersByIsins(List.of(recIsin)))
                .thenReturn(Map.of(recIsin, Map.of(
                        "symbol", "RECLTD",
                        "description", "REC Limited")));

        resolver.resolveForSync(trade);

        assertEquals("RECLTD", trade.getSymbol());
        verify(marketDataApiClient).resolveTickersByIsins(List.of(recIsin));
    }

    @Test
    void resolveForSync_schemeMfAlreadyCleanLabel_preservesSchemeNameAndSkipsRewrite() {
        String mfIsin = "INF247L01999";
        String cleanDesc = "Motilal Oswal Large and Midcap Fund - Direct Plan";
        String cleanSym = "Motilal Oswal Large and Midcap Fund";
        TradeDetails trade = TradeDetails.builder()
                .tradeId("t-mf-clean")
                .symbol(cleanSym)
                .instrumentInfo(InstrumentInfo.builder()
                        .isin(mfIsin)
                        .symbol(cleanSym)
                        .description(cleanDesc)
                        .build())
                .build();

        resolver.resolveForSync(trade);

        assertEquals(cleanSym, trade.getSymbol());
        assertEquals(cleanDesc, trade.getInstrumentInfo().getDescription());
        verify(marketDataApiClient, never()).resolveTickersByIsins(anyList());
        verify(marketDataApiClient, never()).resolveTickersByQueries(anyList(), anyList());
    }

    @Test
    void resolveForSync_listedEtfWithInfIsin_resolvesTickerViaMarketData() {
        String etfIsin = "INF204KB17I5";
        TradeDetails etfTrade = TradeDetails.builder()
                .tradeId("t-etf")
                .symbol(etfIsin)
                .instrumentInfo(InstrumentInfo.builder()
                        .symbol(etfIsin)
                        .isin(etfIsin)
                        .description("NIPPON INDIA ETF GOLD BEES")
                        .build())
                .build();

        when(validationUtils.isValidIsin(etfIsin)).thenReturn(true);
        when(validationUtils.isValidIsin("GOLDBEES")).thenReturn(false);
        when(marketDataApiClient.resolveTickersByIsins(List.of(etfIsin)))
                .thenReturn(Map.of(etfIsin, Map.of(
                        "symbol", "GOLDBEES",
                        "description", "NIPPON INDIA ETF GOLD BEES")));

        resolver.resolveForSync(etfTrade);

        assertEquals("GOLDBEES", etfTrade.getSymbol());
        assertEquals("GOLDBEES", etfTrade.getInstrumentInfo().getSymbol());
        assertEquals(etfIsin, etfTrade.getInstrumentInfo().getIsin());
        verify(marketDataApiClient).resolveTickersByIsins(List.of(etfIsin));
    }
}
