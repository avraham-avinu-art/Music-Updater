package com.musicupdater.app;

/** Conventional short Hebrew calendar years, independent of device locale and calendar support. */
final class HebrewYearFormatter {
    private static final int[] VALUES = {400, 300, 200, 100, 90, 80, 70, 60, 50, 40, 30, 20, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1};
    private static final String LETTERS = "תשרקצפעסנמלכיטחזוהדגבא";

    private HebrewYearFormatter() {}

    /** Omits the millennium, as in 5787 -> תשפ״ז; an exact millennium remains explicit (6000 -> ו׳). */
    static String format(int year) {
        if (year <= 0) throw new IllegalArgumentException("A Hebrew calendar year must be positive");
        int value = year % 1000;
        if (value == 0) value = year / 1000;
        StringBuilder letters = new StringBuilder();
        for (int i = 0; i < VALUES.length; i++) {
            // The conventional numeral spellings for 15 and 16 use 9 + 6 and 9 + 7.
            if (value == 15 || value == 16) {
                letters.append('ט').append(value == 15 ? 'ו' : 'ז');
                break;
            }
            while (value >= VALUES[i]) {
                letters.append(LETTERS.charAt(i));
                value -= VALUES[i];
            }
        }
        if (letters.length() == 1) return letters.append('\u05F3').toString();
        return letters.insert(letters.length() - 1, '\u05F4').toString();
    }
}
