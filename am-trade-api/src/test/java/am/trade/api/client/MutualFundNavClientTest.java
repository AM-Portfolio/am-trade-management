package am.trade.api.client;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MutualFundNavClientTest {

    @Test
    void parseBatchResponse_extractsMarks() {
        Map<String, Object> body = Map.of(
                "marks", List.of(
                        Map.of(
                                "isin", "INF247L01999",
                                "schemeName", "Motilal Oswal Large and Midcap Fund",
                                "nav", 40.6665,
                                "previousNav", 40.513,
                                "navDate", "2026-11-27"),
                        Map.of(
                                "isin", "INE002A01018",
                                "schemeName", "Not MF",
                                "nav", 100.0)));

        Map<String, MutualFundNavMark> marks = MutualFundNavClient.parseBatchResponse(body);
        assertEquals(1, marks.size());
        MutualFundNavMark mark = marks.get("INF247L01999");
        assertNotNull(mark);
        assertTrue(mark.schemeName().contains("Motilal"));
        assertEquals(40.6665, mark.nav(), 1e-6);
        assertEquals(40.513, mark.previousNav(), 1e-6);
        assertEquals(LocalDate.of(2026, 11, 27), mark.navDate());
    }

    @Test
    void parseBatchMark_rejectsMissingNav() {
        assertNull(MutualFundNavClient.parseBatchMark(Map.of(
                "isin", "INF247L01999",
                "schemeName", "Example")));
    }

    @Test
    void parseBatchResponse_nullSafe() {
        assertTrue(MutualFundNavClient.parseBatchResponse(null).isEmpty());
        assertTrue(MutualFundNavClient.parseBatchResponse(Map.of()).isEmpty());
    }

    @Test
    void parseSearchFirst_takesFirstPricedItem() {
        Map<String, Object> body = Map.of(
                "items", List.of(
                        Map.of(
                                "isin", "INF206A01022",
                                "schemeName", "QUANT SMALL CAP FUND REGULAR PLAN",
                                "nav", 221.7667,
                                "navDate", "2026-11-26")));
        MutualFundNavMark mark = MutualFundNavClient.parseSearchFirst(body);
        assertNotNull(mark);
        assertTrue(mark.schemeName().toUpperCase().contains("QUANT SMALL CAP"));
        assertEquals(221.7667, mark.nav(), 1e-4);
    }
}
