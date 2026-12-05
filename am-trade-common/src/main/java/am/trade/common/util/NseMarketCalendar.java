package am.trade.common.util;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Shared NSE trading calendar and market-hours rules in {@code Asia/Kolkata}.
 */
public final class NseMarketCalendar {

    public static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    public static final LocalTime SESSION_OPEN = LocalTime.of(9, 15);
    public static final LocalTime SESSION_CLOSE = LocalTime.of(15, 30);
    private static final int MAX_LOOKBACK_DAYS = 31;

    private NseMarketCalendar() {}

    public static Set<LocalDate> parseHolidays(String csv) {
        if (csv == null || csv.isBlank()) {
            return Collections.emptySet();
        }
        Set<LocalDate> parsed = new LinkedHashSet<>();
        for (String token : csv.split("[,\\s]+")) {
            String trimmed = token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                parsed.add(LocalDate.parse(trimmed));
            } catch (DateTimeParseException ignored) {
                // Ignore malformed holiday entries rather than breaking pricing lookups.
            }
        }
        return parsed.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(parsed);
    }

    public static boolean isTradingDay(LocalDate date, Set<LocalDate> holidays) {
        if (date == null) {
            return false;
        }
        DayOfWeek day = date.getDayOfWeek();
        if (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY) {
            return false;
        }
        return holidays == null || !holidays.contains(date);
    }

    public static boolean isMarketOpen(ZonedDateTime instant, Set<LocalDate> holidays) {
        if (instant == null) {
            return false;
        }
        ZonedDateTime ist = instant.withZoneSameInstant(MARKET_ZONE);
        if (!isTradingDay(ist.toLocalDate(), holidays)) {
            return false;
        }
        LocalTime time = ist.toLocalTime();
        return !time.isBefore(SESSION_OPEN) && !time.isAfter(SESSION_CLOSE);
    }

    public static ZonedDateTime sessionOpenIst(LocalDate date) {
        return ZonedDateTime.of(date, SESSION_OPEN, MARKET_ZONE);
    }

    public static LocalDate latestTradingDayOnOrBefore(LocalDate date, Set<LocalDate> holidays) {
        LocalDate cursor = date;
        for (int i = 0; i < MAX_LOOKBACK_DAYS; i++) {
            if (isTradingDay(cursor, holidays)) {
                return cursor;
            }
            cursor = cursor.minusDays(1);
        }
        return date;
    }

    /**
     * Previous NSE session strictly prior to {@link #latestTradingDayOnOrBefore(LocalDate, Set)}.
     * On Mondays this resolves to Friday; on Saturdays/Sundays it resolves to Thursday (prior to
     * Friday's latest close); and after any configured holiday it skips both the holiday and weekend.
     */
    public static LocalDate previousTradingDay(LocalDate referenceDate, Set<LocalDate> holidays) {
        LocalDate activeSession = latestTradingDayOnOrBefore(referenceDate, holidays);
        LocalDate cursor = activeSession.minusDays(1);
        for (int i = 0; i < MAX_LOOKBACK_DAYS; i++) {
            if (isTradingDay(cursor, holidays)) {
                return cursor;
            }
            cursor = cursor.minusDays(1);
        }
        return activeSession.minusDays(1);
    }
}
