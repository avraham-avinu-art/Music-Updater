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
    /** Old persisted INCLUDE choices cannot expand the new verified-date update policy. */
    static void enforceVerifiedDates(Store store,AppSettings settings) {
        if(settings.sourceBot&&!settings.newOnly()&&!EXCLUDE.equals(choice(store,settings)))
            store.state(key(settings),EXCLUDE);
    }
    // Manual search permission must never expand automatic updates.
    static String manualKey(AppSettings settings) {
        return "bot-manual-date-search:" + settings.dateFrom + ":" + settings.dateTo;
    }
    static String manualChoice(Store store, AppSettings settings) {
        return store.readState(manualKey(settings), ASK);
    }
    static LocalDate day(long timestamp, ZoneId zone) { return Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate(); }
    static int classification(Store store, long monthStart, long monthEnd, long earliest, long latest) {
        return classification(store,monthStart,monthEnd,earliest,latest,ZoneId.systemDefault());
    }
    static int classification(Store store, long monthStart, long monthEnd, long earliest, long latest, ZoneId zone) {
        return classification(store,monthStart,monthEnd,earliest,latest,zone,false);
    }
    static int classificationForDateSearch(Store store,long monthStart,long monthEnd,long earliest,long latest,ZoneId zone) {
        return classification(store,monthStart,monthEnd,earliest,latest,zone,true);
    }
    private static int classification(Store store,long monthStart,long monthEnd,long earliest,long latest,ZoneId zone,boolean strict) {
        LocalDate start = day(monthStart, zone), end = day(monthEnd, zone), today = LocalDate.now(zone);
        if (today.isBefore(end)) end = today;
        LocalDate requestedStart = day(earliest, zone), requestedEnd = day(latest, zone);
        LocalDate from = requestedStart.isAfter(start) ? requestedStart : start;
        LocalDate to = requestedEnd.isBefore(end) ? requestedEnd : end;
        if (to.isBefore(from)) return UNCERTAIN;
        long omitted = ChronoUnit.DAYS.between(start, from) + ChronoUnit.DAYS.between(to, end);
        if (omitted == 0) return FULL;
        return store != null && store.hasBotObservationDays(monthStart, from, to) ? OBSERVED : UNCERTAIN;
    }
    private static boolean localUncertain(Store store,long from,long to,ZoneId zone,boolean manual) {
        if (to<from) return false;
        String sql="SELECT DISTINCT published,published_end FROM songs WHERE source='bot' "
                +"AND catalog_active=1 AND published>0 AND published_end>published "
                +"AND published_end>=? AND published<=? AND instr(json,'\"dateKind\":\"archive-month\"')>0";
        try(android.database.Cursor rows=store.getReadableDatabase().rawQuery(sql,
                new String[]{Long.toString(from),Long.toString(to)})){
            while(rows.moveToNext()){
                int kind=classification(store,rows.getLong(0),rows.getLong(1),from,to,zone,manual);
                if(kind==UNCERTAIN)return true;
            }
        }
        return false;
    }
    static boolean requiresChoice(Store store, AppSettings settings) {
        if (!settings.sourceBot || settings.newOnly() || !ASK.equals(choice(store, settings))) return false;
        ZoneId zone = ZoneId.systemDefault();
        long earliest = settings.continuousUpdates ? settings.historyStart() : settings.earliestDate();
        long latest = settings.continuousUpdates ? settings.historyEnd() : settings.latestDate();
        // Nonexistent archive months cannot require permission.
        return store.hasUncertainBotMonth(earliest,latest,zone) || localUncertain(store,earliest,latest,zone,false);
    }
    // Public-source manual date searches interpret both requested days and
    // archive month boundaries in Israel, independent of the device zone.
    static boolean requiresChoiceForDateSearch(Store store,AppSettings settings) {
        return ASK.equals(manualChoice(store,settings))&&hasUncertainDateSearch(store,settings);
    }
    static boolean hasUncertainDateSearch(Store store,AppSettings settings) {
        if(!settings.sourceBot)return false;
        ZoneId zone=ZoneId.of("Asia/Jerusalem");
        long earliest=CoreRules.startOfDay(settings.dateFrom,zone);
        long latest=CoreRules.endOfDay(settings.dateTo,zone);
        return store.hasUncertainBotDateSearch(earliest,latest,zone) || localUncertain(store,earliest,latest,zone,true);
    }
    static boolean observedWithin(Song song, long earliest, long latest) {
        return song.observedNew && song.firstSeenAt >= earliest && song.firstSeenAt <= latest;
    }
}
