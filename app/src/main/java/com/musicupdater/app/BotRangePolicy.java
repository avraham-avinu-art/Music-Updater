package com.musicupdater.app;

import java.time.*;
import java.time.temporal.ChronoUnit;

/** Archive dates are observed, not inferred from the first day of a source month. */
final class BotRangePolicy {
    static final String ASK = "ask", INCLUDE = "include", EXCLUDE = "exclude";
    static final int FULL = 0, OBSERVED = 1, UNCERTAIN = 2;
    private BotRangePolicy() {}
    static String key(AppSettings settings) {
        if (settings.continuousUpdates && settings.hasHistoryRange())
            return "bot-history:" + settings.historyStart() + ":" + settings.historyEnd();
        return "bot-range:" + ("recent".equals(settings.dateMode) ? "recent:" + settings.lookbackDays
                : settings.rangeStart(LocalDate.now(), ZoneId.systemDefault()) + ":" + (settings.dateTo == null ? "" : settings.dateTo));
    }
    static String choice(Store store, AppSettings settings) { return store.readState(key(settings), ASK); }
    static LocalDate day(long timestamp, ZoneId zone) { return Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate(); }
    static int classification(Store store, long monthStart, long monthEnd, long earliest, long latest) {
        return classification(store,monthStart,monthEnd,earliest,latest,ZoneId.systemDefault());
    }
    static int classification(Store store, long monthStart, long monthEnd, long earliest, long latest, ZoneId zone) {
        LocalDate start = day(monthStart, zone), end = day(monthEnd, zone), today = LocalDate.now(zone);
        if (today.isBefore(end)) end = today;
        LocalDate requestedStart = day(earliest, zone), requestedEnd = day(latest, zone);
        LocalDate from = requestedStart.isAfter(start) ? requestedStart : start;
        LocalDate to = requestedEnd.isBefore(end) ? requestedEnd : end;
        if (to.isBefore(from)) return UNCERTAIN;
        long omitted = ChronoUnit.DAYS.between(start, from) + ChronoUnit.DAYS.between(to, end);
        if (omitted <= 5) return FULL;
        return store != null && store.hasBotObservationDays(monthStart, from, to) ? OBSERVED : UNCERTAIN;
    }
    static boolean requiresChoice(Store store, AppSettings settings) {
        if (!settings.sourceBot || settings.newOnly() || !ASK.equals(choice(store, settings))) return false;
        ZoneId zone = ZoneId.systemDefault();
        long earliest = settings.continuousUpdates ? settings.historyStart() : settings.earliestDate();
        long latest = settings.continuousUpdates ? settings.historyEnd() : settings.latestDate();
        LocalDate from = day(earliest, zone), end = day(latest, zone), month = NativeCalendar.monthStart(from, zone);
        if (end.isAfter(LocalDate.now(zone))) end = LocalDate.now(zone);
        while (!month.isAfter(end)) {
            LocalDate next = NativeCalendar.monthStart(month.plusDays(32), zone);
            if (!next.isAfter(month)) break;
            long start = month.atStartOfDay(zone).toInstant().toEpochMilli();
            long finish = next.atStartOfDay(zone).toInstant().toEpochMilli() - 1;
            if (classification(store, start, finish, earliest, latest) == UNCERTAIN) return true;
            month = next;
        }
        return false;
    }
    static boolean observedWithin(Song song, long earliest, long latest) {
        return song.observedNew && song.firstSeenAt >= earliest && song.firstSeenAt <= latest;
    }
}
