package com.musicupdater.app;

import org.junit.Test;
import java.util.Locale;
import static org.junit.Assert.*;

public final class HebrewYearFormatterTest {
    @Test public void contemporaryYearsUseLettersAndHebrewPunctuation() {
        assertEquals("תשפ״ד", HebrewYearFormatter.format(5784));
        assertEquals("תשפ״ה", HebrewYearFormatter.format(5785));
        assertEquals("תשפ״ו", HebrewYearFormatter.format(5786));
        assertEquals("תשפ״ז", HebrewYearFormatter.format(5787));
        assertEquals("תשפ״ח", HebrewYearFormatter.format(5788));
        assertEquals("תשפ״ט", HebrewYearFormatter.format(5789));
        assertEquals("תש״צ", HebrewYearFormatter.format(5790));
    }

    @Test public void fifteenAndSixteenKeepTheirConventionalNumeralSpelling() {
        assertEquals("ט״ו", HebrewYearFormatter.format(5015));
        assertEquals("ט״ז", HebrewYearFormatter.format(5016));
        assertEquals("תשט״ו", HebrewYearFormatter.format(5715));
        assertEquals("תשט״ז", HebrewYearFormatter.format(5716));
        assertEquals("תשי״ז", HebrewYearFormatter.format(5717));
    }

    @Test public void singleLettersAndExactMillenniaUseGeresh() {
        assertEquals("א׳", HebrewYearFormatter.format(5001));
        assertEquals("י׳", HebrewYearFormatter.format(5010));
        assertEquals("ק׳", HebrewYearFormatter.format(5100));
        assertEquals("ה׳", HebrewYearFormatter.format(5000));
        assertEquals("ו׳", HebrewYearFormatter.format(6000));
    }

    @Test public void repeatedHundredsAndFinalTensStayDeterministic() {
        assertEquals("תש״פ", HebrewYearFormatter.format(5780));
        assertEquals("ת״ת", HebrewYearFormatter.format(5800));
        assertEquals("תת״ק", HebrewYearFormatter.format(5900));
        assertEquals("תתקצ״ט", HebrewYearFormatter.format(5999));
    }

    @Test public void everyShortYearContainsOnlyLettersAndOnePunctuationMark() {
        for (int year = 5001; year < 6000; year++) {
            String formatted = HebrewYearFormatter.format(year);
            assertTrue("Year " + year + ": " + formatted,
                    formatted.matches("[א-ת]׳|[א-ת]+״[א-ת]"));
        }
    }

    @Test public void localeCannotChangeYearLettersOrPunctuation() {
        Locale original = Locale.getDefault();
        try {
            for (Locale locale : new Locale[]{Locale.US, Locale.forLanguageTag("he-IL"), Locale.forLanguageTag("ar-EG"), Locale.forLanguageTag("th-TH")}) {
                Locale.setDefault(locale);
                assertEquals("תשפ״ז", HebrewYearFormatter.format(5787));
            }
        } finally { Locale.setDefault(original); }
    }

    @Test public void nonPositiveYearsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> HebrewYearFormatter.format(0));
        assertThrows(IllegalArgumentException.class, () -> HebrewYearFormatter.format(-1));
    }
}
