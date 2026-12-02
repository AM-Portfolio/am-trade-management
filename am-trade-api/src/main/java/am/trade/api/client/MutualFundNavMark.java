package am.trade.api.client;

import java.time.LocalDate;

/** Latest and prior published end-of-day NAV for one mutual-fund scheme (am-parser catalog). */
public record MutualFundNavMark(
        String isin,
        String schemeName,
        double nav,
        Double previousNav,
        LocalDate navDate) {
}
