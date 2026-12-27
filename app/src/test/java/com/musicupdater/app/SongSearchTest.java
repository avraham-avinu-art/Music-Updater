package com.musicupdater.app;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class SongSearchTest {
    @Test public void liveAliasesRequireMatchingIdentityFields() throws Exception {
        Song song=new Song();song.title="Morning Waves";song.artist="Daniel Moran";song.album="Sunrise";
        song.sourceTitle="Daniel Moran - Morning Waves";
        JSONObject saved=CatalogAnalysis.archiveItem(song);
        assertTrue(SongSearch.sameDocumentInputs(song,saved));
        for(String field:new String[]{"title","artist","album","fileName","sourceTitle"})
            assertFalse(field,SongSearch.sameDocumentInputs(song,new JSONObject(saved.toString()).put(field,"changed")));
    }
    @Test public void namesRemainPlainAndTrimmed() throws Exception {
        assertEquals("Artist Track", SongSearch.parseRequest(new JSONObject().put("query", "  Artist Track  ")));
        assertEquals("א", SongSearch.validateQuery("א"));
        assertEquals("x".repeat(256), SongSearch.validateQuery("x".repeat(256)));
    }

    @Test public void punctuationAndHebrewMarksDoNotPreventArtistTitleSearch() {
        SongSearch.Query query = new SongSearch.Query("צפון, שָׁקֵט");
        assertTrue(query.matches("שקט - גרסה", "צָפוֹן"));
        assertFalse(query.matches("שקט", "דרום"));
        assertTrue(new SongSearch.Query("TRACK ARTIST").matches("Track", "Artist"));
    }

    @Test public void alternateSpellingsUseTheIdentityRulesWithoutSuppressingResults() {
        assertTrue(new SongSearch.Query("ציפורים קטנות").matches("צפורים קטנות","נועם ארבל"));
        assertTrue(new SongSearch.Query("אוריאל רוזנברג").matches("צפורים קטנות","אוריאל רזנברג"));
        assertTrue(new SongSearch.Query("רוזנברג ציפורים").matches("צפורים קטנות","אוריאל רזנברג"));
        assertFalse(new SongSearch.Query("Morning Lanterns").matches("Morning Lantens","Daniel Moran"));
        assertFalse(new SongSearch.Query("Daneil Moran").matches("Morning Lanterns","Daniel Moran"));
        assertFalse(new SongSearch.Query("Kokhav Katan Noam Arbel").matches("כוכב קטן","נועם ארבל"));
        assertFalse(new SongSearch.Query("כוכב קטן").matches("Kokhav Katan","Noam Arbel"));
        assertTrue(new SongSearch.Query("Noam Arbel").matches("כוכב קטן","נועם ארבל (Noam Arbel)"));
        assertFalse(new SongSearch.Query("אלון כהן").matches("ציפור קטנה","אילן כהן"));
        assertFalse(new SongSearch.Query("יום חדש").matches("ים חדש","נועם ארבל"));
        assertFalse(new SongSearch.Query("Small Star").matches("כוכב קטן","נועם ארבל"));
        assertFalse(new SongSearch.Query("רוזנברג ציפורים").matches("צפורים קטנות","נועם ארבל"));
    }

    @Test public void sharedSearchRulesIncludeFilenameAliasesAndSpacing() {
        assertTrue(new SongSearch.Query("מסלול המוזיקה החדש").matches("מסלול המוסיקה החדש","נועם ארבל"));
        assertTrue(new SongSearch.Query("Daniel Moran").matches("Morning Waves","Moran Daniel"));
        assertFalse(new SongSearch.Query("DanielMoran").matches("Morning Waves","Daniel Moran"));
        assertFalse(new SongSearch.Query("Daniel Mo ran").matches("Morning Waves","DanielMoran"));
        Song song=new Song();song.title="Unrelated label";song.artist="Other Name";
        song.fileName="Daniel Moran - Morning Lanterns.mp3";
        assertTrue(new SongSearch.Query("Morning Lanterns Daniel Moran").matches(song));
        assertFalse(new SongSearch.Query("iel Mor").matches(song));
        assertFalse(new SongSearch.Query("Morning Lantens Daniel Moran").matches(song));
        assertFalse(new SongSearch.Query("Morning Waves 2").matches("Morning Waves 3","Daniel Moran"));
        assertFalse(new SongSearch.Query("יום חדש").matches("ים חדש","נועם ארבל"));
    }

    @Test public void malformedNameInputNeverStartsABroadSearch() {
        for (String value : new String[]{null, "", "  ", "!!!", "x".repeat(257), "abc\nname", "\u001edates:2010-01-01:2010-01-31"}) {
            try { SongSearch.validateQuery(value); fail("Invalid query accepted"); }
            catch (IllegalArgumentException expected) { /* Expected. */ }
        }
    }

    @Test public void explicitDatesHaveAnUnambiguousInternalKey() throws Exception {
        String key = SongSearch.parseRequest(new JSONObject().put("mode", "dates").put("dateFrom", "2020-02-29").put("dateTo", "2020-03-01"));
        assertTrue(SongSearch.isDateRequest(key));
        assertEquals(key, SongSearch.validateRequestKey(key));
        assertEquals("2020-02-29", SongSearch.dateFrom(key)); assertEquals("2020-03-01", SongSearch.dateTo(key));
        assertEquals("", SongSearch.displayQuery(key));
    }

    @Test public void typedDateLookingNamesAreNeverDateRequests() throws Exception {
        String text = "dates:2020-01-01:2020-02-01";
        assertEquals(text, SongSearch.parseRequest(new JSONObject().put("query", text)));
        assertFalse(SongSearch.isDateRequest(text)); assertEquals(text, SongSearch.displayQuery(text));
    }

    @Test public void invalidDatesModesAndDateOrderAreRejected() throws Exception {
        for (String[] dates : new String[][]{{"2021-02-29", "2021-03-01"}, {"2020-02-10", "2020-02-01"}, {"2020-2-01", "2020-03-01"}, {"", "2020-01-01"}}) {
            try { SongSearch.parseRequest(new JSONObject().put("mode", "dates").put("dateFrom", dates[0]).put("dateTo", dates[1])); fail("Invalid dates accepted"); }
            catch (IllegalArgumentException expected) { /* Expected. */ }
        }
        try { SongSearch.parseRequest(new JSONObject().put("mode", "anything").put("query", "Track")); fail(); }
        catch (IllegalArgumentException expected) { /* Expected. */ }
    }

    @Test public void candidateFilterPreservesSpellingVariantsAndWholeWords() {
        for(String word:new String[]{"ציפורים","שוואקי","מוזיקה","אהבה","שלום","רוזנברג","אברהם"}){
            SongSearch.Query query=new SongSearch.Query(word);
            String normalized=word.replace('ם','מ');
            java.util.List<String> variants=new java.util.ArrayList<>();
            variants.add(normalized);
            for(int at=1;at<normalized.length();at++){
                for(char added:new char[]{'ו','י'})
                    variants.add(normalized.substring(0,at)+added+normalized.substring(at));
                if(normalized.length()>4 && "וי".indexOf(normalized.charAt(at))>=0)
                    variants.add(normalized.substring(0,at)+normalized.substring(at+1));
            }
            if(word.equals("מוזיקה"))variants.add("מוסיקה");
            for(String variant:variants){
                String doc="\nאמן אחר\n"+variant+" שיר";
                assertTrue(variant,query.matchesDocument(doc));
                String[] fragments=query.requiredFragments();
                assertTrue(variant,fragments.length==0||java.util.Arrays.stream(fragments).anyMatch(doc::contains));
                assertFalse(query.matchesDocument("א"+variant+"ב"));
            }
        }
        assertArrayEquals(new String[]{"live"},new SongSearch.Query("Live שוואקי").requiredFragments());
        assertEquals(0,new SongSearch.Query("א").requiredFragments().length);
        assertFalse(new SongSearch.Query("שוואקי").matchesDocument("שוו אקי"));
        assertTrue(new SongSearch.Query("שוואקי").matchesDocument("שוואקית שוואקי"));
    }
}
