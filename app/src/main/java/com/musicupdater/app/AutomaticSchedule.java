package com.musicupdater.app;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;

/** Pure calendar rules for deferring background work to a useful time. */
final class AutomaticSchedule {
    private AutomaticSchedule() {}
    static long nextAllowedAt(AppSettings settings, long earliest, ZoneId zone) {
        if (settings.updateDays == 0) return Long.MAX_VALUE;
        LocalDateTime from = Instant.ofEpochMilli(earliest).atZone(zone).toLocalDateTime();
        if (settings.automaticAllowed(from)) return earliest;
        LocalTime start = LocalTime.parse(settings.windowStart), end = LocalTime.parse(settings.windowEnd);
        long best = Long.MAX_VALUE;
        for (int i = 0; i <= 8; i++) {
            LocalDate day = from.toLocalDate().plusDays(i);
            if ((settings.updateDays & (1 << (day.getDayOfWeek().getValue() % 7))) == 0) continue;
            if (!start.isBefore(end)) {
                best = candidate(settings, day.atStartOfDay(), earliest, zone, best);
                if (!start.equals(end)) best = candidate(settings, day.atTime(start), earliest, zone, best);
            } else best = candidate(settings, day.atTime(start), earliest, zone, best);
        }
        return best;
    }
    private static long candidate(AppSettings settings, LocalDateTime local, long earliest, ZoneId zone, long best) {
        java.util.List<ZoneOffset> offsets = zone.getRules().getValidOffsets(local);
        if (offsets.isEmpty()) {
            ZoneOffsetTransition transition = zone.getRules().getTransition(local);
            if (transition == null) return best;
            local = transition.getDateTimeAfter();
            offsets = zone.getRules().getValidOffsets(local);
        }
        if (!settings.automaticAllowed(local)) return best;
        for (ZoneOffset offset : offsets) {
            long time = local.toInstant(offset).toEpochMilli();
            if (time >= earliest) best = Math.min(best, time);
        }
        return best;
    }
    static long quotaOpening(AppSettings settings, LocalDate today, ZoneId zone,
                             long downloadToday, long downloadMonth, long networkMonth) {
        LocalDate date = today;
        if (settings.activeDailyLimit() != Long.MAX_VALUE && downloadToday >= settings.activeDailyLimit())
            date = today.plusDays(1);
        if (settings.activeMonthlyLimit() != Long.MAX_VALUE && downloadMonth >= settings.activeMonthlyLimit()) {
            LocalDate reset = nextCycle(today, settings.quotaResetDay);
            if (reset.isAfter(date)) date = reset;
        }
        if (settings.generalMonthlyLimit() != Long.MAX_VALUE && networkMonth >= settings.generalMonthlyLimit()) {
            LocalDate reset = nextCycle(today, settings.generalQuotaResetDay);
            if (reset.isAfter(date)) date = reset;
        }
        return date.atStartOfDay(zone).toInstant().toEpochMilli();
    }
    private static LocalDate nextCycle(LocalDate today, int resetDay) {
        LocalDate month = AppSettings.quotaCycleStart(today, resetDay).withDayOfMonth(1).plusMonths(1);
        return month.withDayOfMonth(Math.min(Math.max(resetDay, 1), month.lengthOfMonth()));
    }
}
