package am.trade.common.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchemeMfInstrumentClassifierTest {

    @Test
    void isSchemeMfIsin_infScheme_true() {
        assertTrue(SchemeMfInstrumentClassifier.isSchemeMfIsin("INF247L01999"));
        assertTrue(SchemeMfInstrumentClassifier.isSchemeMfIsin("inf194kb1al4"));
    }

    @Test
    void isSchemeMfIsin_listedEtfOrEquity_false() {
        assertFalse(SchemeMfInstrumentClassifier.isSchemeMfIsin("INFY"));
        assertFalse(SchemeMfInstrumentClassifier.isSchemeMfIsin("NIFTYBEES"));
        assertFalse(SchemeMfInstrumentClassifier.isSchemeMfIsin("INE002A01018"));
        assertFalse(SchemeMfInstrumentClassifier.isSchemeMfIsin(null));
    }

    @Test
    void mustKeepIsinBookKey_schemeMf_true() {
        assertTrue(SchemeMfInstrumentClassifier.mustKeepIsinBookKey(
                "829REC34", "INF247L01999", "Bandhan Mutual Fund"));
        assertTrue(SchemeMfInstrumentClassifier.mustKeepIsinBookKey(
                "INF247L01999", "INF247L01999", null));
    }

    @Test
    void mustKeepIsinBookKey_listedEtf_false() {
        assertFalse(SchemeMfInstrumentClassifier.mustKeepIsinBookKey(
                "NIFTYBEES", "INF204KB1V68", "Nippon India ETF Nifty BeES"));
    }

    @Test
    void quarantineEquityLtp_poisonedRecTicker_true() {
        assertTrue(SchemeMfInstrumentClassifier.quarantineEquityLtp(
                "RECLTD", "INF194KB1AL4", "Bandhan Large Cap Fund"));
        assertTrue(SchemeMfInstrumentClassifier.quarantineEquityLtp(
                "829REC34", "INF247L01999", null));
    }

    @Test
    void schemeMfIsinKey_prefersInstrumentIsin() {
        assertEquals("INF247L01999",
                SchemeMfInstrumentClassifier.schemeMfIsinKey("829REC34", "INF247L01999"));
        assertEquals("INF247L01999",
                SchemeMfInstrumentClassifier.schemeMfIsinKey("INF247L01999", null));
    }

    @Test
    void realRecEquity_notQuarantined() {
        assertFalse(SchemeMfInstrumentClassifier.mustKeepIsinBookKey(
                "RECLTD", "INE020B01018", "REC Limited"));
        assertFalse(SchemeMfInstrumentClassifier.quarantineEquityLtp(
                "829REC34", "INE020B08BX3", "REC LIMITED"));
        assertFalse(SchemeMfInstrumentClassifier.isUnsafeNameToTickerMap(
                "REC Limited", "RECLTD"));
    }

    @Test
    void usableBrokerDescription_dropsPoisonedRecOnInf() {
        assertEquals(null, SchemeMfInstrumentClassifier.usableSchemeMfBrokerDescription(
                "REC LIMITED", "INF247L01999"));
        assertEquals("Bandhan Mutual Fund",
                SchemeMfInstrumentClassifier.usableSchemeMfBrokerDescription(
                        "Bandhan Mutual Fund", "INF194KB1AL4"));
    }
}
