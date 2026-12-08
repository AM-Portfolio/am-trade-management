package am.trade.api.client;

import java.time.LocalDate;

/** Latest and prior published end-of-day NAV for one mutual-fund scheme (am-parser catalog). */
public record MutualFundNavMark(
        String isin,
        String schemeName,
        double nav,
        Double previousNav,
        LocalDate navDate,
        boolean lastKnown) {

    public MutualFundNavMark(String isin, String schemeName, double nav, Double previousNav, LocalDate navDate) {
        this(isin, schemeName, nav, previousNav, navDate, false);
    }

    MutualFundNavMark asLastKnown() {
        return new MutualFundNavMark(isin, schemeName, nav, previousNav, navDate, true);
    }
}
