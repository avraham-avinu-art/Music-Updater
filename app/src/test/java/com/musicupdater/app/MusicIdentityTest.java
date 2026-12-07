package com.musicupdater.app;

import org.junit.Test;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import static org.junit.Assert.*;

/** Synthetic metadata only: no catalogue, external artist database, or music files. */
public final class MusicIdentityTest {
    private static MusicIdentity.Profile p(String title, String artist) {
        return MusicIdentity.profile(title, artist, "", "");
    }
    private static MusicIdentity.Match match(String a, String artistA, String b, String artistB) {
        return compared(p(a, artistA), p(b, artistB));
    }
    private static MusicIdentity.Match compared(MusicIdentity.Profile a, MusicIdentity.Profile b) {
        MusicIdentity.Match result = MusicIdentity.compare(a, b);
        if (result.automaticMatch()) {
            assertArtistRetrieval(a, b);
            assertFalse("Every STRONG pair must survive title candidate retrieval: "+a+" / "+b,
                    Collections.disjoint(MusicIdentity.candidateTitleKeys(a),MusicIdentity.candidateTitleKeys(b)));
            // Every STRONG identity fixture must retain a compatible search
            // alias in both directions. No separate hand-written spelling list.
            assertSearchAliases(a.titleAliases,b.titleAliases);
            assertSearchAliases(a.artistAliases,b.artistAliases);
        }
        return result;
    }
    private static void assertSearchAliases(java.util.List<String> a,java.util.List<String> b) {
        assertTrue("Duplicate name rules must also be searchable: "+a+" / "+b,
                a.stream().anyMatch(left->b.stream().anyMatch(right->MusicIdentity.searchVariant(left,right)&&MusicIdentity.searchVariant(right,left))));
    }
    private static void assertArtistRetrieval(MusicIdentity.Profile a, MusicIdentity.Profile b) {
        assertFalse("Every STRONG pair must survive artist candidate retrieval",
                Collections.disjoint(MusicIdentity.candidateArtistKeys(a), MusicIdentity.candidateArtistKeys(b)));
    }
    private static void strong(MusicIdentity.Match result) {
        assertEquals(result.toString(), MusicIdentity.Decision.STRONG, result.decision);
        assertTrue(result.automaticMatch()); assertTrue(result.confidence >= 94);
    }
    private static void notAutomatic(MusicIdentity.Match result) { assertFalse(result.toString(), result.automaticMatch()); }

    private static java.util.List<MusicIdentity.Profile> evidence(String st, String sa, String tt, String ta, String name) {
        return MusicIdentity.evidenceProfiles(st, sa, "", tt, ta, "", name);
    }
    @Test public void arbitraryRenameDoesNotOverrideMatchingSongDetails() {
        assertTrue(MusicIdentity.strongEvidenceMatch(
                evidence("Morning Waves", "Daniel Moran", "", "", "renamed-file.wav"),
                evidence("Morning Waves", "Daniel Moran", "", "", "export-copy.m4a")));
    }
    @Test public void incorrectTagsAndAnInformativeFilenameRequireJudgmentNotBlindPriority() {
        java.util.List<MusicIdentity.Profile> incoming = evidence("Morning Waves", "Daniel Moran", "Morning Waves", "Other Singer", "Daniel Moran - Morning Waves.mp3");
        java.util.List<MusicIdentity.Profile> saved = evidence("Morning Waves", "Daniel Moran", "", "", "Morning Waves.wav");
        assertFalse(MusicIdentity.strongEvidenceMatch(incoming, saved));
        assertTrue(MusicIdentity.suspectedEvidenceMatch(incoming, saved));
        assertFalse(MusicIdentity.strongEvidenceMatch(
                evidence("Morning Waves", "Other Singer", "", "", "Daniel Moran - Morning Waves.mp3"), saved));
        assertTrue(MusicIdentity.suspectedEvidenceMatch(
                evidence("Morning Waves", "Other Singer", "", "", "Daniel Moran - Morning Waves.mp3"), saved));
        assertFalse(MusicIdentity.suspectedEvidenceMatch(
                evidence("Evening Trails", "Daniel Moran", "", "", "evening-trails.mp3"), saved));
    }
    @Test public void filenamesCanSupplyCompleteIdentityWithoutStructuredTags() {
        assertTrue(MusicIdentity.strongEvidenceMatch(
                evidence("", "", "", "", "Daniel Moran - Morning Waves.mp3"),
                evidence("Morning Waves", "Daniel Moran", "", "", "renamed-file.wav")));
    }

    @Test public void knownWebsiteCreditsDoNotOverrideRealSongInformation() {
        for (String attribution : new String[]{"שיר בוט", "חדשות המוזיקה", "מיוזיק שמיל", "https://nigun.pages.dev/", "www.example.com", "downloaded from music.newsupdates.click", "אתר: שיר חדש"}) {
            assertTrue(attribution, MusicIdentity.websiteCredit(attribution));
            assertTrue(attribution, MusicIdentity.strongEvidenceMatch(
                    MusicIdentity.evidenceProfiles("Morning Waves", "Daniel Moran", "", "Morning Waves", attribution, attribution, "Daniel Moran - Morning Waves.mp3"),
                    evidence("Morning Waves", "Daniel Moran", "", "", "renamed-file.wav")));
        }
        assertFalse(MusicIdentity.websiteCredit("Daniel Moran"));
        assertFalse(MusicIdentity.websiteCredit("Morning Music Ensemble"));
        assertFalse(MusicIdentity.websiteCredit("חדשות המוזיקה והצלילים"));
    }

    @Test public void titleRetrievalFiltersUnrelatedTracksByTheSameArtist() {
        MusicIdentity.Profile first=p("Morning Lanterns","Daniel Moran");
        MusicIdentity.Profile second=p("Evening Rivers","Daniel Moran");
        assertFalse(Collections.disjoint(MusicIdentity.candidateArtistKeys(first),MusicIdentity.candidateArtistKeys(second)));
        assertTrue(Collections.disjoint(MusicIdentity.candidateTitleKeys(first),MusicIdentity.candidateTitleKeys(second)));
        assertFalse(MusicIdentity.compare(first,second).automaticMatch());
    }
    @Test public void exactTitleArtistIgnoreCasePunctuationAndExtension() {
        strong(match("Morning, Waves!.mp3", "Daniel Moran", "MORNING WAVES", "daniel moran"));
    }
    @Test public void hebrewMarksAndFinalLettersNormalizeWithoutDroppingVowelLetters() {
        strong(match("צִפּוֹר קְטַנָּה", "נוֹעַם אַרְבֵּל", "ציפור קטנה", "נועם ארבל"));
        assertEquals("צפור קטנה", MusicIdentity.normalize("צִפּוֹר קְטַנָּה"));
        assertNotEquals(MusicIdentity.normalize("אלון"), MusicIdentity.normalize("אילן"));
    }
    @Test public void reverseArtistAndTitleWithExplicitMetadata() {
        strong(match("Daniel Moran - Morning Waves", "Daniel Moran", "Morning Waves - Daniel Moran", "Daniel Moran"));
        strong(match("Daniel Moran-Morning Waves", "Daniel Moran", "Morning Waves—Daniel Moran", "Daniel Moran"));
    }
    @Test public void reversedFilenameAndWrongPrefixDerivedArtistCanBeRecovered() {
        strong(match("Daniel Moran - Morning Waves", "Daniel Moran", "Morning Waves - Daniel Moran", "Morning Waves"));
    }
    @Test public void filenameOnlyPairSupportsBothOrders() {
        strong(compared(MusicIdentity.profile("", "", "", "/Music/Daniel Moran - Morning Waves.mp3"),
                MusicIdentity.profile("", "", "", "Morning Waves - Daniel Moran.flac")));
    }
    @Test public void missingFilenameArtistDoesNotSuppressTitleMatch() {
        notAutomatic(MusicIdentity.compare(p("Morning Waves", "Daniel Moran"), MusicIdentity.profile("", "", "", "Morning Waves.mp3")));
    }
    @Test public void knownArtistCanBeStrippedFromEitherFilenameEdgeWithoutDash() {
        strong(compared(p("Morning Waves", "Daniel Moran"), MusicIdentity.profile("", "Daniel Moran", "", "Morning Waves Daniel Moran.mp3")));
        strong(match("Daniel Moran Morning Waves", "Daniel Moran", "Morning Waves", "Daniel Moran"));
    }
    @Test public void commonPromotionalPhrasesDoNotBecomeIdentity() {
        strong(match("Daniel Moran - Morning Waves (Official Music Video)", "Daniel Moran", "Morning Waves - Official Audio", "Daniel Moran"));
        strong(match("נועם ארבל - ציפור קטנה - קליפ רשמי", "נועם ארבל", "ציפור קטנה", "נועם ארבל"));
    }
    @Test public void arbitraryExtraTextIsNotSilentlyDeleted() {
        notAutomatic(match("Morning Waves Northern Ensemble", "Daniel Moran", "Morning Waves Southern Ensemble", "Daniel Moran"));
        notAutomatic(match("Morning Waves Extended", "Daniel Moran", "Morning Waves", "Daniel Moran"));
    }
    @Test public void shortTitlesAndUnknownArtistsRequireAudio() {
        notAutomatic(match("אור", "נועם ארבל", "אור", "נועם ארבל"));
        notAutomatic(match("Sea", "Daniel Moran", "Sea", "Daniel Moran"));
        notAutomatic(match("Morning Waves", "Unknown Artist", "Morning Waves", "Unknown Artist"));
        notAutomatic(match("ציפור קטנה", "לא ידוע", "ציפור קטנה", "לא ידוע"));
    }
    @Test public void genericAndNumberOnlyTitlesDoNotAutoMatch() {
        notAutomatic(match("Track 12", "Daniel Moran", "Track 12", "Daniel Moran"));
        notAutomatic(match("123456789", "Daniel Moran", "123456789", "Daniel Moran"));
        notAutomatic(match("Untitled", "Daniel Moran", "Untitled", "Daniel Moran"));
        notAutomatic(match("Daniel Moran - Untitled", "Daniel Moran", "Untitled - Daniel Moran", "Untitled"));
    }
    @Test public void differentArtistNeverBecomesSameRecordingFromTitleAlone() {
        notAutomatic(match("Morning Waves", "Daniel Moran", "Morning Waves", "Natan Arbel"));
        notAutomatic(match("ציפור קטנה", "נועם ארבל", "ציפור קטנה", "ירון שקד"));
    }
    @Test public void differentFeaturedArtistIsNotRemovedAsPromotion() {
        notAutomatic(match("Morning Waves", "Daniel Moran feat Natan Arbel", "Morning Waves", "Daniel Moran feat Yaron Shaked"));
        notAutomatic(match("Morning Waves", "Daniel Moran", "Morning Waves", "Daniel Moran & Natan Arbel"));
    }
    @Test public void matchingArtistNameTokenOrderIsSupported() {
        strong(match("Morning Waves", "Daniel Moran", "Morning Waves", "Moran Daniel"));
    }
    @Test public void titleWordReorderingIsNotAssumedEquivalent() {
        notAutomatic(match("Blue Garden Window", "Daniel Moran", "Window Garden Blue", "Daniel Moran"));
    }
    @Test public void oneInternalSpellingErrorAndTranspositionCanMatchLongFields() {
        strong(match("Morning Lanterns", "Daniel Moran", "Morning Lantens", "Daniel Moran"));
        strong(match("Morning Lanterns", "Daniel Moran", "Morning Lanterns", "Daneil Moran"));
    }
    @Test public void multipleConsonantErrorsDoNotBecomeAutomatic() {
        notAutomatic(match("Morning Lanterns", "Daniel Moran", "Evening Painters", "Daniel Moran"));
        notAutomatic(match("Morning Lanterns", "Daniel Moran", "Morning Lanterns", "Samuel Koren"));
    }
    @Test public void hebrewPleneDefectiveVavAndYodNeedContextNotBlindDeletion() {
        strong(match("ציפורים קטנות", "נועם ארבל", "צפורים קטנות", "נועם ארבל"));
        strong(match("חלונות צבעוניים", "נועם ארבל", "חלונות צבעונים", "נועם ארבל"));
        strong(match("ציפורים קטנות", "אוריאל רוזנברג", "ציפורים קטנות", "אוריאל רזנברג"));
        notAutomatic(match("ציפור קטנה", "אלון כהן", "ציפור קטנה", "אילן כהן"));
    }
    @Test public void shortHebrewWordMeaningChangesNeverBecomeStrongFromLongerContext() {
        for (String[] words : new String[][]{{"יום", "ים"}, {"אור", "עור"}, {"שיר", "שר"}}) {
            notAutomatic(match(words[0] + " חדש", "נועם ארבל", words[1] + " חדש", "נועם ארבל"));
            notAutomatic(match(words[0] + " אחד", "נועם ארבל", words[1] + " אחד", "נועם ארבל"));
            notAutomatic(match(words[0] + " חדש עם חלונות פתוחים", "נועם ארבל", words[1] + " חדש עם חלונות פתוחים", "נועם ארבל"));
        }
        notAutomatic(match("ציפור קטנה", "נועם ארבל", "צפר קטנה", "נועם ארבל"));
    }
    @Test public void internalSingleLetterChangeInMeaningfulLongOrthographyCanMatch() {
        strong(match("מסלול המוזיקה החדש", "נועם ארבל", "מסלול המוסיקה החדש", "נועם ארבל"));
        strong(match("סיפורים חדשים", "נועם ארבל", "ספורים חדשים", "נועם ארבל"));
        notAutomatic(match("מוזיקה", "נועם ארבל", "מוסיקה", "נועם ארבל"));
    }
    @Test public void boundedInternalAlefAndAyinDifferencesCanMatchWithIndependentArtist() {
        strong(match("מסלול הניאון", "נועם ארבל", "מסלול הניון", "נועם ארבל"));
        strong(match("צלילי הנעורים", "נועם ארבל", "צלילי הנורים", "נועם ארבל"));
        notAutomatic(match("אור", "נועם ארבל", "ער", "נועם ארבל"));
    }
    @Test public void differentNumbersAreExplicitIdentityConflicts() {
        notAutomatic(match("Morning Waves 2", "Daniel Moran", "Morning Waves 3", "Daniel Moran"));
        notAutomatic(match("Route 18 Sunrise", "Daniel Moran", "Route 81 Sunrise", "Daniel Moran"));
    }
    @Test public void liveVersusUnspecifiedIsNeverAutomaticallyCollapsed() {
        MusicIdentity.Match result = match("Morning Waves (Live)", "Daniel Moran", "Morning Waves", "Daniel Moran");
        notAutomatic(result); assertTrue(result.versionConflict);
    }
    @Test public void explicitLiveAndStudioAreDifferent() {
        MusicIdentity.Match result = match("Morning Waves Live", "Daniel Moran", "Morning Waves Studio Version", "Daniel Moran");
        assertEquals(MusicIdentity.Decision.DIFFERENT, result.decision); assertTrue(result.versionConflict);
    }
    @Test public void instrumentalRemixAndCoverSignalsSurvivePromoCleanup() {
        for (String version : new String[]{"Instrumental", "Remix", "Cover", "Karaoke", "Acoustic", "Radio Edit", "Extended", "Remastered", "Sped Up", "Demo"}) {
            MusicIdentity.Match result = match("Morning Waves (" + version + ") [Official Audio]", "Daniel Moran", "Morning Waves", "Daniel Moran");
            notAutomatic(result); assertTrue(version, result.versionConflict);
        }
    }
    @Test public void hebrewVariantSignalsAreNotPromotionalNoise() {
        for (String version : new String[]{"בהופעה חיה", "רמיקס", "פלייבק", "קאבר", "גרסת אולפן"}) {
            MusicIdentity.Match result = match("ציפור קטנה " + version, "נועם ארבל", "ציפור קטנה", "נועם ארבל");
            notAutomatic(result); assertTrue(version, result.versionConflict);
        }
    }
    @Test public void sameLiveLabelDoesNotProveSameConcertRecording() {
        MusicIdentity.Match result = match("Morning Waves (Live)", "Daniel Moran", "Morning Waves (Live)", "Daniel Moran");
        notAutomatic(result); assertEquals("version_requires_audio", result.reason);
    }
    @Test public void albumVersionSignalAlsoProtectsDifferentRecording() {
        notAutomatic(MusicIdentity.compare(MusicIdentity.profile("Morning Waves", "Daniel Moran", "Live Concert", ""), p("Morning Waves", "Daniel Moran")));
    }
    @Test public void ordinaryAlbumDifferenceAloneDoesNotInventDifferentAudio() {
        strong(compared(MusicIdentity.profile("Morning Waves", "Daniel Moran", "First Collection", ""),
                MusicIdentity.profile("Morning Waves", "Daniel Moran", "Second Collection", "")));
    }
    @Test public void meaningfulHebrewLatinTransliterationMatchesBothFields() {
        MusicIdentity.Match result = match("כוכב קטן", "נועם ארבל", "Kokhav Katan", "Noam Arbel");
        strong(result); assertEquals("transliteration", result.reason);
    }
    @Test public void transliterationDoesNotOverrideDifferentArtist() {
        notAutomatic(match("כוכב קטן", "נועם ארבל", "Kokhav Katan", "Yaron Shaked"));
    }
    @Test public void semanticTranslationWithoutAliasDoesNotPretendToBeTransliteration() {
        notAutomatic(match("כוכב קטן", "נועם ארבל", "Small Star", "Noam Arbel"));
    }
    @Test public void shortLossyTransliterationNeedsAudioEvidence() {
        notAutomatic(match("אור", "נועם ארבל", "Or", "Noam Arbel"));
        notAutomatic(match("כוכב קטן", "נוי", "Kokhav Katan", "Noy"));
    }
    @Test public void explicitBilingualMetadataProvidesAliasesWithoutTranslationService() {
        strong(match("כוכב קטן (Kokhav Katan)", "נועם ארבל (Noam Arbel)", "Kokhav Katan", "Noam Arbel"));
        strong(match("כוכב קטן / Kokhav Katan", "נועם ארבל / Noam Arbel", "Kokhav Katan", "Noam Arbel"));
    }
    @Test public void matchingKeysOnlyRetrieveCandidatesAndNeverSuppressArtistConflict() {
        MusicIdentity.Profile a = p("Morning Waves", "Daniel Moran"), b = p("Morning Waves", "Yaron Shaked");
        assertTrue(a.indexKeys.stream().anyMatch(b.indexKeys::contains));
        notAutomatic(MusicIdentity.compare(a, b));
        assertTrue("A shared title must not populate the artist retrieval union",
                Collections.disjoint(MusicIdentity.candidateArtistKeys(a), MusicIdentity.candidateArtistKeys(b)));
    }
    @Test public void artistRetrievalPreservesCompactExactNamesWithDifferentSpacing() {
        MusicIdentity.Profile a = p("Morning Waves", "DanielMoran"), b = p("Morning Waves", "Daniel Moran");
        strong(compared(a, b));
        assertTrue(MusicIdentity.candidateArtistKeys(a).contains("a:danielmoran"));
        assertTrue(MusicIdentity.candidateArtistKeys(b).contains("a:danielmoran"));
    }
    @Test public void artistRetrievalIncludesAllReversedFilenameInterpretations() {
        MusicIdentity.Profile a = p("Daniel Moran - Morning Waves", "Daniel Moran");
        MusicIdentity.Profile b = p("Morning Waves - Daniel Moran", "Morning Waves");
        assertNotEquals(a.normalizedArtist, b.normalizedArtist);
        strong(compared(a, b));
        assertTrue(b.artistAliases.contains("daniel moran"));
        assertTrue(MusicIdentity.candidateArtistKeys(b).contains("a:danielmoran"));
    }
    @Test public void initialsBucketPreservesArtistWordReorderingWithoutSharedExactOrPhoneticKeys() {
        MusicIdentity.Profile a = p("Morning Waves", "Daniel Moran"), b = p("Morning Waves", "Moran Daniel");
        assertFalse(a.indexKeys.stream().filter(key -> key.startsWith("a:")).anyMatch(b.indexKeys::contains));
        strong(compared(a, b));
        assertTrue(MusicIdentity.candidateArtistKeys(a).contains("a:i:2:dm"));
        assertTrue(MusicIdentity.candidateArtistKeys(b).contains("a:i:2:dm"));
    }
    @Test public void initialsBucketPreservesAllowedConsonantTypoWithoutPhoneticEquality() {
        MusicIdentity.Profile a = p("Morning Waves", "Jonathan Silverman"), b = p("Morning Waves", "Jonathan Silveman");
        assertFalse(a.indexKeys.stream().filter(key -> key.startsWith("a:")).anyMatch(b.indexKeys::contains));
        strong(compared(a, b));
        assertTrue(MusicIdentity.candidateArtistKeys(a).contains("a:i:2:js"));
        assertTrue(MusicIdentity.candidateArtistKeys(b).contains("a:i:2:js"));
    }
    @Test public void artistPhoneticKeysPreserveCrossScriptTransliteration() {
        MusicIdentity.Profile a = p("כוכב קטן", "נועם ארבל"), b = p("Kokhav Katan", "Noam Arbel");
        strong(compared(a, b));
        Set<String> right = MusicIdentity.candidateArtistKeys(b);
        assertTrue(MusicIdentity.candidateArtistKeys(a).stream().filter(key -> key.startsWith("a:p:")).anyMatch(right::contains));
    }
    @Test public void sharedInitialsNeverBecomeAnAutomaticDecision() {
        MusicIdentity.Profile a = p("Morning Waves", "Daniel Moran"), b = p("Morning Waves", "Dorian Mason");
        assertArtistRetrieval(a, b);
        notAutomatic(compared(a, b));
        assertTrue(MusicIdentity.candidateArtistKeys(null).isEmpty());
        assertTrue(MusicIdentity.candidateArtistKeys(MusicIdentity.profile(null, null, null, null)).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> MusicIdentity.candidateArtistKeys(a).add("unsafe"));
    }
    @Test public void profilesAndCollectionsAreBoundedImmutableAndNullSafe() {
        MusicIdentity.Profile empty = MusicIdentity.profile(null, null, null, null);
        assertFalse(empty.meaningfulTitle); assertFalse(empty.meaningfulArtist);
        notAutomatic(MusicIdentity.compare(empty, empty));
        notAutomatic(MusicIdentity.compare(null, empty));
        MusicIdentity.Profile profile = MusicIdentity.profile("Morning Waves", "Daniel Moran", "", "Morning Waves - Daniel Moran.mp3");
        assertTrue(profile.meaningfulTitle); assertTrue(profile.meaningfulArtist);
        assertFalse(profile.normalizedTitle.isEmpty());
        try { profile.titleAliases.add("unsafe"); fail(); } catch (UnsupportedOperationException expected) { }
        try { profile.indexKeys.add("unsafe"); fail(); } catch (UnsupportedOperationException expected) { }
        MusicIdentity.Profile large = p("Long ".repeat(1000), "Artist ".repeat(1000));
        assertTrue(large.normalizedTitle.length() <= 512); assertTrue(large.titleAliases.size() <= 12);
        assertTrue(large.indexKeys.size() <= 408);
        assertTrue(large.inputLimited); notAutomatic(MusicIdentity.compare(large, large));
    }
    @Test public void normalizationDoesNotDependOnDeviceLocale() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            strong(match("MORNING LIGHTS", "ILAN MORAN", "morning lights", "ilan moran"));
        } finally { Locale.setDefault(previous); }
    }
    @Test public void comparisonIsSymmetricForSupportedEvidence() {
        MusicIdentity.Profile a = p("ציפור קטנה", "נועם ארבל"), b = p("צפר קטנה", "נעם ארבל");
        assertEquals(MusicIdentity.compare(a, b).decision, MusicIdentity.compare(b, a).decision);
        assertEquals(MusicIdentity.compare(a, b).confidence, MusicIdentity.compare(b, a).confidence);
    }

    @org.junit.Test public void rollingDistanceMatchesFullMatrix() throws Exception {
        java.lang.reflect.Method distance=MusicIdentity.class.getDeclaredMethod("editDistance",String.class,String.class,boolean.class);
        java.lang.reflect.Method cost=MusicIdentity.class.getDeclaredMethod("editCost",String.class,int.class,boolean.class);
        distance.setAccessible(true);cost.setAccessible(true);
        String[] words={"","abc","acb","abacus","avraham","mordechai","שלום","שלומ","יעקב","יעקוב","ישראל","ישראיל","אברהם","עברהם","שטיינמץ","שטינמץ"};
        for(String a:words)for(String b:words)for(boolean weighted:new boolean[]{false,true}){
            double[][] d=new double[a.length()+1][b.length()+1];
            for(int i=1;i<=a.length();i++)d[i][0]=d[i-1][0]+(double)cost.invoke(null,a,i-1,weighted);
            for(int j=1;j<=b.length();j++)d[0][j]=d[0][j-1]+(double)cost.invoke(null,b,j-1,weighted);
            for(int i=1;i<=a.length();i++)for(int j=1;j<=b.length();j++){
                char x=a.charAt(i-1),y=b.charAt(j-1);
                double sub=x==y?0:1;
                if(weighted&&sub>0&&i>1&&j>1&&(x=='א'||x=='ע')&&(y=='א'||y=='ע'))sub=.45;
                d[i][j]=Math.min(d[i-1][j]+(double)cost.invoke(null,a,i-1,weighted),
                        Math.min(d[i][j-1]+(double)cost.invoke(null,b,j-1,weighted),d[i-1][j-1]+sub));
                if(i>1&&j>1&&x==b.charAt(j-2)&&a.charAt(i-2)==y)
                    d[i][j]=Math.min(d[i][j],d[i-2][j-2]+(weighted?.65:1));
            }
            org.junit.Assert.assertEquals(d[a.length()][b.length()],(double)distance.invoke(null,a,b,weighted),0.0000001);
        }
    }
}
