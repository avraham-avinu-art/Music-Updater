package com.musicupdater.app;

import android.icu.util.Calendar;
import android.icu.util.HebrewCalendar;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Locale;

/** Hebrew date controls use Android ICU; filtering continues to use the same canonical ISO dates. */
final class NativeCalendar {
    static final int MIN_YEAR = 5500, MAX_YEAR = 6200;
    private static final String[] MONTH_NAMES = {
            "תשרי", "חשוון", "כסלו", "טבת", "שבט", "אדר א", "אדר", "ניסן", "אייר", "סיוון", "תמוז", "אב", "אלול"
    };

    private NativeCalendar() {}

    static JSONObject calendarDate(String iso) { return calendarDate(iso, ZoneId.systemDefault()); }

    static JSONObject calendarDate(String iso, ZoneId zone) {
        JSONObject result = base();
        try {
            if (iso == null || !iso.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
                return error(result, "צריך לבחור תאריך תקין");
            LocalDate date = LocalDate.parse(iso);
            ZonedDateTime noon = date.atTime(12, 0).atZone(zone);
            if (!noon.toLocalDate().equals(date)) return error(result, "התאריך אינו קיים באזור הזמן של המכשיר");
            HebrewCalendar calendar = calendar(zone);
            calendar.setTimeInMillis(noon.toInstant().toEpochMilli());
            int year = calendar.get(Calendar.YEAR);
            if (!supportedYear(year)) return error(result, yearError());
            putYear(result, year, zone);
            return describe(result, iso, year, calendar.get(Calendar.MONTH), calendar.get(Calendar.DAY_OF_MONTH));
        } catch (Exception invalid) { return error(result, "צריך לבחור תאריך תקין"); }
    }

    static JSONObject resolveHebrewDate(int year, int month, int day) {
        return resolveHebrewDate(year, month, day, ZoneId.systemDefault());
    }

    static JSONObject resolveHebrewDate(int year, int month, int day, ZoneId zone) {
        JSONObject result = base();
        try {
            if (!supportedYear(year)) return error(result, yearError());
            putYear(result, year, zone);
            int length = monthLength(result.getJSONArray("months"), month);
            if (length == 0) return error(result, "החודש שנבחר אינו קיים בשנה הזאת");
            result.put("month", month).put("monthLength", length);
            if (day < 1 || day > length) return error(result, "בחודש שנבחר יש " + length + " ימים. צריך לבחור יום מתאים");
            HebrewCalendar calendar = calendar(zone);
            calendar.clear(); calendar.set(year, month, day, 12, 0, 0);
            long timestamp = calendar.getTimeInMillis();
            if (calendar.get(Calendar.YEAR) != year || calendar.get(Calendar.MONTH) != month
                    || calendar.get(Calendar.DAY_OF_MONTH) != day)
                return error(result, "התאריך העברי שנבחר אינו תקין");
            String iso = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate().toString();
            return describe(result, iso, year, month, day);
        } catch (Exception invalid) { return error(result, "התאריך העברי שנבחר אינו תקין"); }
    }

    /** A new date search starts in the current Hebrew month, independent of saved update settings. */
    static JSONObject defaults(long now, ZoneId zone) {
        JSONObject result = base();
        try {
            String today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString();
            JSONObject info = calendarDate(today, zone);
            result.put("defaultCalendar", "hebrew").put("today", today).put("todayInfo", info);
            if (!info.optBoolean("ok")) return error(result, info.optString("error", "לא ניתן להציג את התאריך העברי"));
            JSONObject start = resolveHebrewDate(info.getInt("year"), info.getInt("month"), 1, zone);
            if (!start.optBoolean("ok")) return error(result, start.optString("error", "לא ניתן לזהות את ראש החודש"));
            return result.put("ok", true).put("hebrewMonthStart", start.getString("iso"));
        } catch (Exception invalid) { return error(result, "לא ניתן להציג כרגע את התאריך העברי"); }
    }

    static LocalDate monthStart(LocalDate day, ZoneId zone) {
        HebrewCalendar calendar = calendar(zone);
        calendar.setTimeInMillis(day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli());
        return day.minusDays(calendar.get(Calendar.DAY_OF_MONTH) - 1L);
    }

    private static HebrewCalendar calendar(ZoneId zone) {
        // Normalizing a fixed ZoneOffset preserves it in Android ICU instead of falling back to UTC.
        android.icu.util.TimeZone local = android.icu.util.TimeZone.getTimeZone(java.util.TimeZone.getTimeZone(zone).getID());
        HebrewCalendar calendar = new HebrewCalendar(local, Locale.ROOT);
        calendar.setLenient(false);
        return calendar;
    }

    private static void putYear(JSONObject result, int year, ZoneId zone) throws JSONException {
        JSONArray months = new JSONArray();
        HebrewCalendar cursor = calendar(zone);
        cursor.clear(); cursor.set(year, HebrewCalendar.TISHRI, 1, 12, 0, 0);
        // ICU advances through the real months, skipping Adar I in common years.
        while (cursor.get(Calendar.YEAR) == year && months.length() < 13) {
            int month = cursor.get(Calendar.MONTH), length = cursor.getActualMaximum(Calendar.DAY_OF_MONTH);
            months.put(new JSONObject().put("value", month).put("label", monthLabel(year, month)).put("days", length));
            cursor.add(Calendar.MONTH, 1);
        }
        if (cursor.get(Calendar.YEAR) == year || months.length() < 12)
            throw new IllegalArgumentException("Invalid Hebrew calendar year");
        result.put("year", year).put("yearLabel", HebrewYearFormatter.format(year)).put("months", months);
    }

    private static JSONObject describe(JSONObject result, String iso, int year, int month, int day) throws JSONException {
        String monthLabel = monthLabel(year, month), yearLabel = HebrewYearFormatter.format(year);
        return result.put("ok", true).put("iso", iso).put("year", year).put("month", month).put("day", day)
                .put("yearLabel", yearLabel).put("monthLabel", monthLabel)
                .put("label", HebrewYearFormatter.format(day) + " " + monthLabel + " " + yearLabel)
                .put("monthLength", monthLength(result.getJSONArray("months"), month));
    }

    private static int monthLength(JSONArray months, int month) throws JSONException {
        for (int index = 0; index < months.length(); index++) {
            JSONObject item = months.getJSONObject(index);
            if (item.getInt("value") == month) return item.getInt("days");
        }
        return 0;
    }
    private static String monthLabel(int year, int month) {
        return month == HebrewCalendar.ADAR && Storage.isHebrewLeapYear(year) ? "אדר ב" : MONTH_NAMES[month];
    }
    private static boolean supportedYear(int year) { return year >= MIN_YEAR && year <= MAX_YEAR; }
    private static String yearError() { return "אפשר לבחור שנים עבריות בין " + MIN_YEAR + " ל־" + MAX_YEAR; }
    private static JSONObject base() {
        try { return new JSONObject().put("ok", false).put("minYear", MIN_YEAR).put("maxYear", MAX_YEAR); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    private static JSONObject error(JSONObject result, String message) {
        try { return result.put("ok", false).put("error", message); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }
}
