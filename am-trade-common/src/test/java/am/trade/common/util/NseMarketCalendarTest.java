package am.trade.common.util;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NseMarketCalendarTest {

    private static final ZoneId IST = NseMarketCalendar.MARKET_ZONE;

    @Test
    void previousTradingDay_skipsWeekendsOnMondayAndWeekendDates() {
        Set<LocalDate> none = Set.of();
        assertEquals(LocalDate.of(2026, 12, 4),
                NseMarketCalendar.previousTradingDay(LocalDate.of(2026, 12, 7), none)); // Monday -> Friday
        assertEquals(LocalDate.of(2026, 12, 3),
                NseMarketCalendar.previousTradingDay(LocalDate.of(2026, 12, 5), none)); // Saturday -> Thursday
        assertEquals(LocalDate.of(2026, 12, 3),
                NseMarketCalendar.previousTradingDay(LocalDate.of(2026, 12, 6), none)); // Sunday -> Thursday
        assertEquals(LocalDate.of(2026, 12, 7),
                NseMarketCalendar.previousTradingDay(LocalDate.of(2026, 12, 8), none)); // Tuesday -> Monday
    }

    @Test
    void previousTradingDay_skipsExchangeHolidaysAndLongWeekends() {
        Set<LocalDate> holidays = NseMarketCalendar.parseHolidays("2026-10-19, 2026-10-16");
        // Tuesday after Monday holiday + Friday holiday -> Thursday Oct 15
        assertEquals(LocalDate.of(2026, 10, 15),
                NseMarketCalendar.previousTradingDay(LocalDate.of(2026, 10, 20), holidays));
    }

    @Test
    void isMarketOpen_enforcesIstHoursWeekendsAndHolidays() {
        Set<LocalDate> holidays = Set.of(LocalDate.of(2026, 10, 19));
        assertTrue(NseMarketCalendar.isMarketOpen(ZonedDateTime.of(2026, 12, 7, 9, 15, 0, 0, IST), holidays));
        assertTrue(NseMarketCalendar.isMarketOpen(ZonedDateTime.of(2026, 12, 7, 15, 30, 0, 0, IST), holidays));
        assertFalse(NseMarketCalendar.isMarketOpen(ZonedDateTime.of(2026, 12, 7, 9, 14, 59, 0, IST), holidays));
        assertFalse(NseMarketCalendar.isMarketOpen(ZonedDateTime.of(2026, 12, 7, 15, 30, 1, 0, IST), holidays));
        assertFalse(NseMarketCalendar.isMarketOpen(ZonedDateTime.of(2026, 12, 5, 11, 0, 0, 0, IST), holidays));
        assertFalse(NseMarketCalendar.isMarketOpen(ZonedDateTime.of(2026, 10, 19, 11, 0, 0, 0, IST), holidays));
    }
}
