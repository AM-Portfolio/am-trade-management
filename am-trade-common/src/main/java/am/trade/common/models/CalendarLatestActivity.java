package am.trade.common.models;

import java.time.LocalDate;

/** Date and calendar coordinates of the newest trade entry. */
public record CalendarLatestActivity(LocalDate lastTradeDate, int year, int month) {
}
