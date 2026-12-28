package com.musicupdater.app;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bounded, local metadata matching. A STRONG result is a conservative naming
 * heuristic, not proof that two recordings contain the same audio. Keep exact
 * content identity authoritative and use close durations as supporting evidence.
 * POSSIBLE results must never silently discard a recording.
 *
 * Hebrew/Latin phonetic keys recognize some transliterations, not translations.
 * Only acoustic/content evidence can resolve unrelated translated names without
 * an explicit bilingual alias in the metadata.
 */
public final class MusicIdentity {
    private static final ThreadLocal<java.util.IdentityHashMap<Pattern,Matcher>> migrationMatchers=new ThreadLocal<>();
    private static final int MAX_INPUT = 512, MAX_CANDIDATES = 12, MAX_ALIASES = 6;
    // Avoid repeatedly compiling native ICU patterns when rebuilding archived identities.
    private static final Pattern SURFACE_EXTENSION = Pattern.compile("(?i)\\.(?:mp3|m4a|aac|flac|ogg|opus|wav|wma|aiff|aif|alac|mp4)$");
    private static final Pattern SURFACE_TRACK_PREFIX = Pattern.compile("^\\d{1,3}\\s*[._-]\\s+");
    private static final Pattern SURFACE_HASH_SUFFIX = Pattern.compile("\\s*\\[[a-fA-F0-9]{10}(?:-\\d+)?\\]$");
    private static final Pattern SURFACE_EDGE = Pattern.compile("^[\\s|:;–—-]+|[\\s|:;–—-]+$");
    private static final Pattern MARKS = Pattern.compile("\\p{M}");
    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern NON_LETTER = Pattern.compile("[^\\p{L}]");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern VOWELS = Pattern.compile("[aeiou]");
    private static final Pattern REPEATED_LATIN = Pattern.compile("([a-z])\\1+");
    private static final Pattern BRACKETS = Pattern.compile("\\(([^()]*)\\)|\\[([^\\[\\]]*)\\]");
    private static final Pattern SEPARATOR = Pattern.compile("\\s*[-–—|]\\s*|\\s+[:：]\\s+");
    private static final String PROMO = "(?:official(?: music| lyric| lyrics)? (?:video|audio|clip)"
            + "|(?:music|lyric|lyrics) video|official|(?:brand new|new) (?:single|song|release)"
            + "|out now|free download|download|hd|hq|4k|1080p|720p|320\\s?kbps"
            + "|וידאו קליפ רשמי|קליפ רשמי|קליפ חדש|אודיו רשמי|סינגל חדש|שיר חדש|להיט חדש"
            + "|להורדה ישירה|להורדה|להאזנה|איכות גבוהה|בכורה)";
    private static final Pattern PROMO_ONLY = Pattern.compile("^(?:" + PROMO + "[\\s!.,|:;–—-]*)+$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROMO_EDGE = Pattern.compile("^(?:" + PROMO + ")[\\s!.,|:;–—-]+|[\\s!.,|:;–—-]+(?:" + PROMO + ")[\\s!.,|:;–—-]*$", Pattern.CASE_INSENSITIVE);
    private static final Set<String> GENERIC_TITLE = set("track", "audio", "song", "music", "unknown", "untitled", "שיר", "מוזיקה", "קובץ", "רצועה", "ללא שם", "ללא כותרת");
    private static final Set<String> GENERIC_ARTIST = set("unknown", "unknown artist", "various", "various artists", "anonymous", "artist", "va", "לא ידוע", "לא ידועה", "אמן לא ידוע", "אמנים שונים", "ללא שם");
    private static final String[][] VARIANTS = {
            {"live", "live", "concert", "בהופעה", "הופעה חיה", "ביצוע חי", "בהופעה חיה", "לייב"},
            {"remix", "remix", "רמיקס", "רימיקס", "מיקס חדש", "re mix", "rmx", "club mix", "dub mix", "bootleg", "vip mix"},
            {"instrumental", "instrumental", "אינסטרומנטלי", "אינסטרומנטל", "כלי", "ללא שירה"},
            {"karaoke", "karaoke", "קריוקי", "פלייבק", "playback", "מינוס וואן"},
            {"acoustic", "acoustic", "אקוסטי", "אקוסטית", "unplugged"},
            {"cover", "cover", "קאבר", "גירסת כיסוי", "גרסת כיסוי"},
            {"demo", "demo", "דמו", "סקיצה"},
            {"mashup", "mashup", "mash up", "מאשאפ", "מאש אפ"},
            {"radio_edit", "radio edit", "radio version", "גרסת רדיו", "גירסת רדיו"},
            {"extended", "extended", "גרסה מורחבת", "גרסה ארוכה", "גירסה ארוכה"},
            {"remaster", "remaster", "remastered", "רימאסטר", "רמאסטר"},
            {"sped_up", "sped up", "speed up", "nightcore", "מואץ"},
            {"slowed", "slowed", "slow version", "מואט"},
            {"a_cappella", "a cappella", "acapella", "acappella", "אקפלה", "א קפלה", "ווקאלי", "ווקאלית", "וואקלי", "ווקלי"},
            {"studio", "studio version", "studio recording", "גרסת אולפן", "הקלטת אולפן"}
    };
    // A Hebrew personal name may include Leib. Do not mask standalone
    // performance labels or cross field boundaries when recognizing names.
    private static final Pattern LEIB=Pattern.compile("(?<![א-ת])((?:אריה|יהודה|מרדכי|משה|יעקב|יוספ|יוסף|יצחק|שמואל|חיים|אברהם|דוד|מנחם|אהרן|צבי|זלמן|דב|בנימין)\\s+)לייב(?=\\s+[א-ת]{2,}|$)");
    static String protectNames(String value){
        if(value==null||!value.contains("לייב"))return value;
        return batchMatcher(LEIB,value).replaceAll("$1ליב");
    }
    private static final String[][] NORMALIZED_VARIANTS = normalizedVariants();

    private MusicIdentity() { }

    // Each Android ICU matcher owns native memory. During a legacy archive
    // upgrade, reuse only non-recursive matchers on the migration thread.
    // Bracket scans call surface() recursively and must stay independent.
    // Scope matcher reuse to one synchronous grouping pass. Nested callers
    // must not discard a pool owned by a surrounding migration.
    static <T> T withBatchMatchers(java.util.function.Supplier<T> action){
        if(migrationMatchers.get()!=null)return action.get();
        beginMigration();
        try{return action.get();}finally{endMigration();}
    }
    static void beginMigration(){migrationMatchers.set(new java.util.IdentityHashMap<>());}
    static void endMigration(){migrationMatchers.remove();}
    static Matcher batchMatcher(Pattern pattern,String value){
        java.util.IdentityHashMap<Pattern,Matcher> pool=migrationMatchers.get();
        if(pool==null)return pattern.matcher(value);
        Matcher matcher=pool.get(pattern);
        if(matcher!=null)return matcher.reset(value);
        matcher=pattern.matcher(value);
        pool.put(pattern,matcher);
        return matcher;
    }

    public enum Decision { STRONG, POSSIBLE, DIFFERENT }

    public static final class Match {
        public final Decision decision;
        /** Rule strength, not a calibrated probability that two recordings are identical. */
        public final int confidence;
        /** Stable reason code for explanation/localization; contains no input text. */
        public final String reason;
        public final boolean versionConflict;
        private Match(Decision decision, int confidence, String reason, boolean conflict) {
            this.decision = decision; this.confidence = Math.max(0, Math.min(100, confidence));
            this.reason = reason; versionConflict = conflict;
        }
        public boolean automaticMatch() { return decision == Decision.STRONG; }
        @Override public String toString() { return decision + ":" + confidence + ":" + reason; }
    }

    public static final class Profile {
        public final String normalizedTitle, normalizedArtist, displayTitle, displayArtist;
        public final List<String> titleAliases, artistAliases;
        public final Set<String> versions;
        /** Candidate-retrieval hints only. Sharing a key is never a duplicate decision. */
        public final Set<String> indexKeys;
        public final boolean meaningfulTitle, meaningfulArtist;
        public final boolean inputLimited;
        private final List<Candidate> candidates;
        private final String originalTitle,originalArtist;
        private Profile(List<Candidate> candidates, Set<String> versions, boolean inputLimited) {
            this(candidates,versions,inputLimited,"","");
        }
        private Profile(List<Candidate> candidates, Set<String> versions, boolean inputLimited,String rawTitle,String rawArtist){
            this.candidates = Collections.unmodifiableList(candidates);
            this.inputLimited = inputLimited;
            this.versions = Collections.unmodifiableSet(new LinkedHashSet<>(versions));
            Candidate primary = candidates.isEmpty() ? new Candidate("", "", false) : candidates.get(0);
            normalizedTitle = primary.title.normalized; normalizedArtist = primary.artist.normalized;
            displayTitle = primary.title.display; displayArtist = primary.artist.display;
            boolean structured=!rawTitle.trim().isEmpty()&&!rawArtist.trim().isEmpty();
            originalTitle=structured?rawTitle:displayTitle;
            originalArtist=structured?rawArtist:displayArtist;
            LinkedHashSet<String> titles = new LinkedHashSet<>(), artists = new LinkedHashSet<>(), keys = new LinkedHashSet<>();
            boolean hasTitle = false, hasArtist = false;
            for (Candidate candidate : candidates) {
                if (!candidate.title.normalized.isEmpty()) titles.add(candidate.title.normalized);
                if (!candidate.artist.normalized.isEmpty()) artists.add(candidate.artist.normalized);
                hasTitle |= candidate.title.meaningful(false); hasArtist |= candidate.artist.meaningful(true);
                addKeys(keys, "t:", candidate.title); addKeys(keys, "a:", candidate.artist);
            }
            titleAliases = Collections.unmodifiableList(new ArrayList<>(titles));
            artistAliases = Collections.unmodifiableList(new ArrayList<>(artists));
            indexKeys = Collections.unmodifiableSet(keys);
            meaningfulTitle = hasTitle; meaningfulArtist = hasArtist;
        }
        @Override public String toString() { return normalizedArtist + " | " + normalizedTitle; }
    }

    private static final class Candidate {
        final Field title, artist;
        final boolean anchoredArtist;
        Candidate(String title, String artist, boolean anchored) {
            this.title = new Field(title); this.artist = new Field(artist); anchoredArtist = anchored;
        }
    }
    private static final class Field {
        final String display, normalized, compact;
        final String[] words;
        final Set<String> phonetic, numbers;
        final int script, letters;
        Field(String raw) { this(raw,false,true); }
        Field(String raw,boolean prepared,boolean withPhonetics) {
            display = prepared?raw:surface(raw); normalized = prepared?raw:identityText(display); compact = normalized.replace(" ", "");
            words = normalized.isEmpty() ? new String[0] : normalized.split(" ");
            letters = batchMatcher(NON_LETTER,compact).replaceAll("").length(); script = script(normalized);
            numbers = new TreeSet<>();
            Matcher numeric = batchMatcher(DIGITS,normalized);
            while (numeric.find()) numbers.add(numeric.group());
            phonetic = withPhonetics ? phoneticKeys(normalized, script) : Collections.emptySet();
        }
        boolean meaningful(boolean artist) {
            String withoutNumbers = batchMatcher(DIGITS,normalized).replaceAll("").trim();
            // Reversed filename candidates must not turn an unknown/generic
            // title into a supposedly meaningful artist (or vice versa).
            if (GENERIC_ARTIST.contains(withoutNumbers) || GENERIC_TITLE.contains(withoutNumbers)) return false;
            return letters >= (words.length >= 2 ? (artist ? 6 : 7) : 6);
        }
    }
    private static final class Similarity {
        final double score;
        final boolean strong;
        final String kind;
        Similarity(double score, boolean strong, String kind) { this.score = score; this.strong = strong; this.kind = kind; }
    }

    public static Profile profile(String title, String artist, String album, String filename) {
        return profile(title,artist,album,filename,false);
    }
    // Retain the full label for local comparisons even when parsing has
    // shortened a compound artist credit or stripped it from the title.
    private static Profile profile(String title,String artist,String album,String filename,boolean keepLabel) {
        album = Song.albumLabel(album);
        boolean limited = tooLong(title) || tooLong(artist) || tooLong(album) || tooLong(filename);
        title = RecordingText.withoutSite(bounded(title)); artist = bounded(artist); album = bounded(album); filename = RecordingText.withoutSite(basename(bounded(filename)));
        Set<String> versions = variants(protectNames(title) + " " + protectNames(artist) + " " + protectNames(album) + " " + protectNames(filename));
        List<String> artistForms = aliases(artist);
        if (GENERIC_ARTIST.contains(normalize(artist))) artistForms = Collections.singletonList("");
        List<String> inputs = new ArrayList<>();
        if (!title.trim().isEmpty()) inputs.add(title);
        if (!filename.trim().isEmpty() && !filename.equals(title)) inputs.add(filename);
        List<Candidate> candidates = new ArrayList<>();
        for (String input : inputs) {
            List<String> parts = pieces(input);
            if (parts.size() == 2) {
                String first = parts.get(0), second = parts.get(1);
                boolean firstArtist = matchesAlias(first, artistForms), secondArtist = matchesAlias(second, artistForms);
                if (secondArtist && !firstArtist) addCandidate(candidates, first, second, true);
                if (firstArtist) addCandidate(candidates, second, first, true);
                if (artistForms.isEmpty() || firstArtist || secondArtist) {
                    // Both orders are considered. The field called artist in
                    // older source metadata may itself have been guessed from
                    // the first half of a reversed filename.
                    addCandidate(candidates, second, first, firstArtist);
                    addCandidate(candidates, first, second, secondArtist);
                }
            }
            for (String form : aliases(input)) {
                if (artistForms.isEmpty()) addCandidate(candidates, form, "", false);
                else for (String singer : artistForms) addCandidate(candidates, stripArtist(form, singer), singer, !singer.isEmpty());
            }
        }
        return new Profile(candidates, versions, limited,keepLabel?title:"",keepLabel?artist:"");
    }

    /**
     * Lossless artist retrieval for the current STRONG rules; never a duplicate decision.
     * Compact exact keys preserve spacing changes, phonetic keys preserve transliteration,
     * and sorted word initials cover exact reordering and bounded spelling edits. Strong
     * non-exact artist edits require the same word count and unchanged first Java chars.
     * Every parsed artist alias participates, including reversed filename interpretations.
     */
    public static Set<String> candidateArtistKeys(Profile profile) {
        if (profile == null || !profile.meaningfulArtist) return Collections.emptySet();
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (String key : profile.indexKeys) if (key.startsWith("a:")) keys.add(key);
        for (String alias : profile.artistAliases) {
            if (alias.isEmpty()) continue;
            String[] words = alias.split(" ");
            char[] initials = new char[words.length];
            for (int index = 0; index < words.length; index++) initials[index] = words[index].charAt(0);
            Arrays.sort(initials);
            keys.add("a:i:" + words.length + ":" + new String(initials));
        }
        return Collections.unmodifiableSet(keys);
    }

    /**
     * Necessary title retrieval hints for every STRONG metadata match.
     * Exact compact names and cross-script phonetics already have index keys.
     * Same-script bounded edits preserve word count and initials: ordinary
     * strong edits require artistWordSafe, and Hebrew weakSkeleton retains
     * the first character. These are retrieval hints, never identity proof.
     */
    static Set<String> candidateTitleKeys(Profile profile) {
        if(profile==null||!profile.meaningfulTitle)return Collections.emptySet();
        LinkedHashSet<String> keys=new LinkedHashSet<>();
        for(String key:profile.indexKeys)if(key.startsWith("t:"))keys.add(key);
        for(String alias:profile.titleAliases){
            if(alias.replace(" ","").length()<7)continue;
            String[] words=alias.split(" ");
            if(words.length>12)continue;
            StringBuilder initials=new StringBuilder();
            for(String word:words)if(!word.isEmpty())initials.append(word.charAt(0));
            if(initials.length()>0)keys.add("t:i:"+words.length+":"+initials);
        }
        return Collections.unmodifiableSet(keys);
    }

    /**
     * Source fields, embedded tags and filename are independent identity clues.
     * An informative artist/title filename may contradict structured metadata.
     * An arbitrary title-only rename is not a contradictory complete identity.
     */
    private static final Set<String> SITE_CREDITS = set(
            "שיר חדש", "חדשות המוזיקה", "חדשות מוזיקה", "שיר בוט", "שירבוט",
            "מיוזיק שמיל", "מוזיק שמיל", "music shmil", "shir bot", "shirbot",
            "newsmusic", "music news updates", "google drive", "music updater", "מעדכן music");
    private static final Pattern WEBSITE_CREDIT = Pattern.compile(
            "(?iu)^(?:(?:https?://|www\\.)\\S+|(?:[\\p{L}\\p{N}][\\p{L}\\p{N}-]*\\.)+(?:com|net|org|co|il|dev|top|click|info|me|io|app|site|online|xyz|biz|tv|fm)(?:[/?:#]\\S*)?)$");
    private static final Pattern SITE_PREFIX=Pattern.compile("(?iu)^(?:downloaded from|download from|source:|website:|הורד מאתר|הורדה מאתר|מקור:|אתר:)\\s*");
    private static final Pattern SITE_BRACKETS=Pattern.compile("^\\s*[(\\[]|[)\\]]\\s*$");
    /** Ignore clearly identified site attribution, not merely unfamiliar artists. */
    static boolean websiteCredit(String value) {
        String text = batchMatcher(SITE_PREFIX,bounded(value).trim()).replaceAll("");
        text = batchMatcher(SITE_BRACKETS,text).replaceAll("").trim();
        return batchMatcher(WEBSITE_CREDIT,text).matches() || SITE_CREDITS.contains(normalize(text));
    }
    private static String creditFree(String field) { return websiteCredit(field) ? "" : field; }

    static List<Profile> evidenceProfiles(String sourceTitle, String sourceArtist, String sourceAlbum,
                                          String tagTitle, String tagArtist, String tagAlbum, String filename) {
        List<Profile> evidence = new ArrayList<>();
        sourceArtist = creditFree(sourceArtist); sourceAlbum = creditFree(sourceAlbum);
        tagArtist = creditFree(tagArtist); tagAlbum = creditFree(tagAlbum);
        Profile source = profile(sourceTitle, sourceArtist, sourceAlbum, "",true);
        Profile tags = profile(tagTitle, tagArtist, tagAlbum, "",true);
        Profile parsedName = profile("", "", "", filename);
        List<Candidate> filenameCandidates = new ArrayList<>();
        for (Candidate c : parsedName.candidates) {
            if (websiteCredit(c.title.display)) continue;
            if (websiteCredit(c.artist.display)) filenameCandidates.add(new Candidate(c.title.display, "", false));
            else filenameCandidates.add(c);
        }
        Profile name = new Profile(filenameCandidates, parsedName.versions, parsedName.inputLimited);
        evidence.add(source); evidence.add(tags); evidence.add(name);
        // If actual title metadata is missing, a title-only filename may
        // complement an available artist. Do not blend a contradictory name
        // with an unrelated artist to fabricate a complete identity.
        if (!hasSearchableTitle(source) && !hasSearchableTitle(tags) && !name.meaningfulArtist) {
            if (!bounded(sourceArtist).trim().isEmpty()) evidence.add(profile("", sourceArtist, sourceAlbum, filename));
            if (!bounded(tagArtist).trim().isEmpty()) evidence.add(profile("", tagArtist, tagAlbum, filename));
        }
        return evidence;
    }
    static boolean nonGenericTitle(String value){
        // This predicate only needs the normalized title and letter count.
        String normalized=identityText(surface(value));
        return batchMatcher(NON_LETTER,normalized.replace(" ","")).replaceAll("").length()>=3
                && searchableText(normalized);
    }
    private static boolean searchableTitle(Field title) {
        return title.letters>=2 && searchableText(title.normalized);
    }
    private static boolean searchableText(String normalized){
        String bare=batchMatcher(DIGITS,normalized).replaceAll("").trim();
        return !GENERIC_TITLE.contains(bare)&&!GENERIC_ARTIST.contains(bare);
    }
    private static boolean hasSearchableTitle(Profile p) {
        for (Candidate c : p.candidates) if (searchableTitle(c.title)) return true;
        return false;
    }
    static Set<String> evidenceArtistKeys(List<Profile> evidence) {
        Set<String> keys = new LinkedHashSet<>();
        for (Profile p : evidence) {
            keys.addAll(candidateArtistKeys(p));
            CatalogDuplicateMatch.addArtistHints(keys,p.displayTitle,p.displayArtist);
            if(!p.originalTitle.equals(p.displayTitle)||!p.originalArtist.equals(p.displayArtist))
                CatalogDuplicateMatch.addArtistHints(keys,p.originalTitle,p.originalArtist);
        }
        return keys;
    }
    /** Retrieval hints, never automatic duplicate decisions. */
    static Set<String> evidenceTitleKeys(List<Profile> evidence) {
        Set<String> keys = new LinkedHashSet<>();
        for (Profile p : evidence) {
            CatalogDuplicateMatch.addTitleHints(keys,p.displayTitle,p.displayArtist);
            if(!p.originalTitle.equals(p.displayTitle)||!p.originalArtist.equals(p.displayArtist))
                CatalogDuplicateMatch.addTitleHints(keys,p.originalTitle,p.originalArtist);
        }
        for (Profile p : evidence) for (Candidate c : p.candidates) {
            Field t = c.title;
            if (!searchableTitle(t)) continue;
            keys.add("t:c:" + t.compact);
            for (String phonetic : t.phonetic) if (phonetic.replace(" ", "").length() >= 4) keys.add("t:p:" + phonetic);
            for (int n : new int[]{2, 3}) for (int i = 0; i + n <= t.compact.length(); i++)
                keys.add("t:g" + n + ":" + t.compact.substring(i, i + n));
        }
        return keys;
    }
    private static boolean completeEvidence(Profile p) {
        if (p.inputLimited) return false;
        for (Candidate c : p.candidates) if (c.title.meaningful(false) && c.artist.meaningful(true)) return true;
        return false;
    }
    private static boolean conflictingEvidence(List<Profile> evidence,boolean allowCorroboratedVersion) {
        for (int i = 0; i < evidence.size(); i++) {
            Profile a = evidence.get(i);
            if (!a.versions.isEmpty() && !(allowCorroboratedVersion && a.versions.size()==1
                    &&(a.versions.contains("cover")||a.versions.contains("a_cappella")||a.versions.contains("live")))) return true;
            if (!completeEvidence(a)) continue;
            for (int j = i + 1; j < evidence.size(); j++) {
                Profile b = evidence.get(j);
                if (completeEvidence(b) && compare(a, b).decision == Decision.DIFFERENT) return true;
            }
        }
        return false;
    }
    /** A contradictory full identity requires audio; no field wins merely by origin. */
    static boolean sameNamedRecording(List<Profile> a,List<Profile> b,long da,long db) {
        if(da<=0||db<=0||Math.abs(da-db)>1000||conflictingEvidence(a,false)||conflictingEvidence(b,false))return false;
        for(Profile x:a)for(Profile y:b){
            if(x.inputLimited||y.inputLimited||!x.meaningfulTitle||!y.meaningfulTitle||!x.meaningfulArtist||!y.meaningfulArtist)continue;
            if(!x.versions.equals(y.versions)||!retainsVersion(x,a)||!retainsVersion(y,b))continue;
            if(x.normalizedTitle.equals(y.normalizedTitle)&&x.normalizedArtist.equals(y.normalizedArtist)
                    &&compare(x,y).decision==Decision.POSSIBLE)return true;
        }
        return false;
    }
    static boolean strongEvidenceMatch(List<Profile> a, List<Profile> b) {
        if (conflictingEvidence(a,false) || conflictingEvidence(b,false)) return false;
        for (Profile left : a) for (Profile right : b) if (compare(left, right).automaticMatch()) return true;
        return false;
    }
    /** Compare catalog, tag and filename identities with available evidence. Conflicting
     * embedded tags or filename evidence still require acoustic verification. */
    private static boolean retainsVersion(Profile candidate,List<Profile> evidence){
        for(Profile p:evidence)if(!p.versions.isEmpty()&&!candidate.versions.containsAll(p.versions))return false;
        return true;
    }
    static boolean recordingEvidenceMatch(List<Profile> a,List<Profile> b,long da,long db,Song incoming,Song origin,long fileSize){
        if(conflictingEvidence(a,true)||conflictingEvidence(b,true))return false;
        for(Profile left:a)for(Profile right:b){
            if(left.inputLimited||right.inputLimited||!left.meaningfulArtist||!right.meaningfulArtist)continue;
            if(!retainsVersion(left,a)||!retainsVersion(right,b))continue;
            Song x=new Song(),y=new Song();
            x.size=incoming.size;x.sizeEstimate=incoming.sizeEstimate;x.date=incoming.date;x.dateKind=incoming.dateKind;
            y.size=fileSize;
            if(origin!=null){
                if(y.size<=0){y.size=origin.size;y.sizeEstimate=origin.sizeEstimate;}
                y.date=origin.date;y.dateKind=origin.dateKind;
            }
            x.title=left.displayTitle;x.artist=left.displayArtist;x.durationMs=da;
            y.title=right.displayTitle;y.artist=right.displayArtist;y.durationMs=db>0||origin==null?db:origin.matchingDuration();
            if(CatalogDuplicateMatch.compatible(x,left,y,right))return true;
            if(x.title.equals(left.originalTitle)&&x.artist.equals(left.originalArtist)
                    &&y.title.equals(right.originalTitle)&&y.artist.equals(right.originalArtist))continue;
            x.title=left.originalTitle;x.artist=left.originalArtist;
            y.title=right.originalTitle;y.artist=right.originalArtist;
            if(CatalogDuplicateMatch.compatible(x,left,y,right))return true;
        }
        return false;
    }
    static boolean suspectedEvidenceMatch(List<Profile> a, List<Profile> b) {
        for (Profile x : a) for (Profile y : b)
            for (Candidate left : x.candidates) for (Candidate right : y.candidates) {
                if (!searchableTitle(left.title) || !searchableTitle(right.title)) continue;
                if (similar(left.title, right.title, false).score >= .70) return true;
                if (!left.title.numbers.equals(right.title.numbers)) continue;
                String l = left.title.compact, r = right.title.compact;
                String shorter = l.length() <= r.length() ? l : r, longer = l.length() <= r.length() ? r : l;
                if (shorter.length() >= 6 && shorter.length() * 5 >= longer.length() * 3 && longer.contains(shorter)) return true;
            }
        return false;
    }

    /** Conservative exact primary group; versions and ambiguous names stay separate. */
    static String preparedPrimaryKey(Profile p) {
        if(p==null||p.inputLimited||!p.versions.isEmpty()||p.candidates.isEmpty())return "";
        Candidate c=p.candidates.get(0);
        if(!c.anchoredArtist||!c.title.meaningful(false)||!c.artist.meaningful(true))return "";
        return c.artist.compact+"|"+c.title.compact;
    }

    static org.json.JSONObject encodePrepared(Profile p) throws org.json.JSONException {
        org.json.JSONArray candidates=new org.json.JSONArray();
        for(Candidate c:p.candidates)candidates.put(new org.json.JSONArray().put(c.title.display).put(c.artist.display).put(c.anchoredArtist));
        return new org.json.JSONObject().put("candidates",candidates)
                .put("versions",new org.json.JSONArray(p.versions)).put("limited",p.inputLimited);
    }

    static Profile decodePrepared(org.json.JSONObject stored) throws org.json.JSONException {
        org.json.JSONArray rows=stored.getJSONArray("candidates"), labels=stored.getJSONArray("versions");
        if(rows.length()>MAX_CANDIDATES||labels.length()>VARIANTS.length)throw new IllegalArgumentException("Invalid prepared identity");
        List<Candidate> candidates=new ArrayList<>();
        for(int i=0;i<rows.length();i++) {
            org.json.JSONArray c=rows.getJSONArray(i);
            String title=c.getString(0),artist=c.getString(1);
            if(tooLong(title)||tooLong(artist))throw new IllegalArgumentException("Invalid prepared identity");
            candidates.add(new Candidate(title,artist,c.getBoolean(2)));
        }
        Set<String> versions=new LinkedHashSet<>();
        for(int i=0;i<labels.length();i++)versions.add(labels.getString(i));
        return new Profile(candidates,versions,stored.getBoolean("limited"));
    }

    public static Match compare(Profile left, Profile right) {
        if (left == null || right == null) return result(Decision.DIFFERENT, 0, "missing_identity");
        Match best = result(Decision.DIFFERENT, 0, "title_or_artist_conflict");
        for (Candidate a : left.candidates) for (Candidate b : right.candidates) {
            Similarity title = similar(a.title, b.title, false);
            if (title.score < .70) continue;
            Similarity artist = similar(a.artist, b.artist, true);
            Match found;
            if (a.artist.normalized.isEmpty() || b.artist.normalized.isEmpty()) {
                found = result(Decision.POSSIBLE, Math.min(65, (int)(title.score * 65)), "unknown_artist");
            } else if (artist.score < .76) {
                found = result(Decision.DIFFERENT, 0, "artist_conflict");
            } else {
                int confidence = (int)Math.round(100 * Math.min(title.score, artist.score));
                boolean meaningful = a.title.meaningful(false) && b.title.meaningful(false)
                        && a.artist.meaningful(true) && b.artist.meaningful(true);
                boolean exactFields = title.kind.equals("exact") && (artist.kind.equals("exact") || artist.kind.equals("order"));
                boolean anchored = a.anchoredArtist || b.anchoredArtist || exactFields;
                boolean strong = meaningful && anchored && title.strong && artist.strong;
                String kind = title.kind.equals("transliteration") || artist.kind.equals("transliteration") ? "transliteration"
                        : title.kind.equals("hebrew_spelling") || artist.kind.equals("hebrew_spelling") ? "hebrew_spelling"
                        : exactFields ? "exact_metadata" : "minor_spelling";
                if (kind.equals("transliteration") && (phoneticAnchors(a.title) < 4 || phoneticAnchors(b.title) < 4
                        || phoneticAnchors(a.artist) < 4 || phoneticAnchors(b.artist) < 4)) strong = false;
                found = result(strong ? Decision.STRONG : Decision.POSSIBLE,
                        strong ? Math.max(94, confidence) : Math.min(89, confidence),
                        !meaningful ? "short_or_generic_identity" : !anchored ? "ambiguous_artist_title_order" : kind);
            }
            if (better(found, best)) best = found;
        }
        if (best.decision != Decision.DIFFERENT && !left.versions.equals(right.versions)) {
            boolean bothExplicit = !left.versions.isEmpty() && !right.versions.isEmpty();
            return new Match(bothExplicit ? Decision.DIFFERENT : Decision.POSSIBLE,
                    bothExplicit ? 0 : Math.min(69, best.confidence), "version_conflict", true);
        }
        // Matching a generic "live"/"remix" label does not prove the same
        // performance or mix. Let audio evidence, not metadata, resolve it.
        if (best.decision == Decision.STRONG && !left.versions.isEmpty())
            return result(Decision.POSSIBLE, 79, "version_requires_audio");
        if (best.decision == Decision.STRONG && (left.inputLimited || right.inputLimited))
            return result(Decision.POSSIBLE, 69, "input_truncated");
        return best;
    }

    private static boolean better(Match a, Match b) {
        int left = a.decision == Decision.STRONG ? 2 : a.decision == Decision.POSSIBLE ? 1 : 0;
        int right = b.decision == Decision.STRONG ? 2 : b.decision == Decision.POSSIBLE ? 1 : 0;
        return left > right || (left == right && a.confidence > b.confidence);
    }
    private static Match result(Decision decision, int confidence, String reason) { return new Match(decision, confidence, reason, false); }

    /** Search shares identity comparison, but a discovery hit never means a
     * duplicate or permission to hide an alternative recording. Inputs are
     * normalized phrases. Short ambiguous words stay literal. */
    static boolean searchVariant(String left,String right) {
        return new SearchVariant(left).matches(right);
    }
    // Each query phrase is normalized once. In particular, a Hebrew phrase
    // with fewer than four phonetic anchors can never satisfy the duplicate
    // transliteration rule; do not generate phonetic variants for every miss.
    static final class SearchVariant {
        final String left,compact,sorted;
        final String[] lw;
        final int ls;
        Field leftPlain,leftPhonetic;
        SearchVariant(String left) {
            this.left=left;compact=left.replace(" ","");lw=left.split(" ");
            ls=script(left);sorted=lw.length>1?sortedWords(lw):left;
        }
        boolean matches(String right) {
            if(left.isEmpty()||right.isEmpty())return false;
            if(left.equals(right)||compact.equals(right.replace(" ","")))return true;
            int rs=script(right);
            if(ls==rs){
                int words=1;
                for(int i=0;i<right.length();i++)if(right.charAt(i)==' ')words++;
                if(words!=lw.length||Math.abs(compact.length()-(right.length()-words+1))>3*words)return false;
                if(words==1&&ls!=1&&left.charAt(0)!=right.charAt(0))return false;
            }
            String[] rw=right.split(" ");
            if(lw.length>1&&lw.length==rw.length&&sorted.equals(sortedWords(rw)))return true;
            if(ls!=rs) {
                if(ls*rs!=2)return false;
                if(leftPhonetic==null)leftPhonetic=new Field(left,true,true);
                if(phoneticAnchors(leftPhonetic)<4)return false;
                Field b=new Field(right,true,true);
                return phoneticAnchors(b)>=4&&similar(leftPhonetic,b,false).strong;
            }
            if(lw.length!=rw.length||lw.length>12)return false;
            int lc=compact.length(),rc=right.length()-rw.length+1;
            if(Math.max(lc,rc)<8) {
                if(ls!=1||lw.length!=1||Math.min(lc,rc)<4||left.charAt(0)!=right.charAt(0)||
                        Math.abs(lc-rc)!=1||!weakSkeleton(left).equals(weakSkeleton(right)))return false;
                return editDistance(left,right,false)==1&&editDistance(left,right,true)<=.45;
            }
            for(int i=0;i<lw.length;i++) {
                if(Math.abs(lw[i].length()-rw[i].length())>3)return false;
                if(lw[i].charAt(0)!=rw[i].charAt(0)&&(ls!=1||!weakSkeleton(lw[i]).equals(weakSkeleton(rw[i]))))return false;
            }
            if(leftPlain==null)leftPlain=new Field(left,true,false);
            Field b=new Field(right,true,false);
            // Exact and reordered phrases have already been tested. The title
            // threshold is no stricter than the artist threshold; avoid a second
            // allocation-heavy distance calculation on misses.
            if(similar(leftPlain,b,false).strong)return true;
            return ls==1&&lw.length==1&&Math.min(lc,rc)>=4&&Math.max(lc,rc)<=48&&
                    weakSkeleton(left).equals(weakSkeleton(right))&&editDistance(left,right,false)==1&&editDistance(left,right,true)<=.45;
        }
    }

    private static Similarity similar(Field a, Field b, boolean artist) {
        if (a.normalized.isEmpty() || b.normalized.isEmpty() || !a.numbers.equals(b.numbers)) return new Similarity(0, false, "different");
        if (a.compact.equals(b.compact)) return new Similarity(1, true, "exact");
        if (artist && a.words.length == b.words.length && sortedWords(a.words).equals(sortedWords(b.words)))
            return new Similarity(.99, true, "order");
        if ((a.script == 1 && b.script == 2) || (a.script == 2 && b.script == 1)) {
            for (String key : a.phonetic) if (b.phonetic.contains(key)) return new Similarity(.96, true, "transliteration");
            return new Similarity(0, false, "different");
        }
        if (a.script != b.script || a.words.length != b.words.length || a.words.length > 12)
            return new Similarity(0, false, "different");
        double weighted = 0, ordinary = 0;
        boolean hebrewOnly = a.script == 1;
        boolean artistWordSafe = true, changedTokenSafe = true;
        for (int i = 0; i < a.words.length; i++) {
            String first = a.words[i], second = b.words[i];
            if (first.length() > 48 || second.length() > 48 || Math.abs(first.length() - second.length()) > 3)
                return new Similarity(0, false, "different");
            double edits = editDistance(first, second, false);
            ordinary += edits; weighted += editDistance(first, second, true);
            if (edits > 1 || (!first.isEmpty() && !second.isEmpty() && first.charAt(0) != second.charAt(0))) artistWordSafe = false;
            // A one-letter change in a short Hebrew word can change its
            // meaning completely. Surrounding unchanged words must not dilute
            // that edit into a deceptively high whole-title score.
            int shorter = Math.min(first.length(), second.length());
            if (edits > 0 && (shorter < 4 || (shorter < 6 && edits > 1))) changedTokenSafe = false;
            if (!weakSkeleton(first).equals(weakSkeleton(second))) hebrewOnly = false;
        }
        int length = Math.max(a.compact.length(), b.compact.length());
        double score = Math.max(0, 1 - weighted / Math.max(1, length));
        boolean strong = ordinary <= (artist || length < 18 ? 1 : 2)
                && length >= 8 && score >= (artist ? .94 : .92) && artistWordSafe && changedTokenSafe;
        if (hebrewOnly) strong = ordinary <= 3 && length >= 8 && score >= .94 && changedTokenSafe && (!artist || artistWordSafe);
        return new Similarity(score, strong, hebrewOnly ? "hebrew_spelling" : "minor_spelling");
    }

    // Complete title comparison after credit extraction. Keep duplicates
    // in the word lists, and reject edits to short content words.
    static boolean nearTitleWords(List<String> left,List<String> right){
        if(left.size()!=right.size()||left.size()<2||left.size()>12)return false;
        int length=0,changes=0;
        for(int i=0;i<left.size();i++){
            String a=left.get(i),b=right.get(i);
            length+=Math.max(a.length(),b.length());
            if(a.equals(b))continue;
            if(++changes>1||Math.min(a.length(),b.length())<5||Math.max(a.length(),b.length())>32
                    ||a.charAt(0)!=b.charAt(0)||Math.abs(a.length()-b.length())>1
                    ||editDistance(a,b,false)>1)return false;
        }
        return changes==1&&length>=10;
    }
    /** Weighted Damerau-Levenshtein: retain consonants; permit only bounded edits. */
    // Fixed per-thread scratch: ordinary matcher tokens are at most 48
    // characters. Reuse storage without sharing mutable buffers.
    private static final ThreadLocal<double[][]> EDIT_ROWS=ThreadLocal.withInitial(()->new double[3][65]);
    static boolean crossScript(String a,String b){
        int left=script(a),right=script(b);
        if(left==0||right==0||left==right)return false;
        Set<String> other=phoneticKeys(b,right);
        for(String key:phoneticKeys(a,left))
            if(key.replace(" ","").length()>=4&&other.contains(key))return true;
        return false;
    }
    static boolean lightTitleChanges(String a,String b){
        String[] x=a.split(" "),y=b.split(" ");
        if(x.length!=y.length||a.length()>160||b.length()>160)return false;
        int total=0;
        for(int i=0;i<x.length;i++){
            String u=x[i],v=y[i];
            if(u.equals(v))continue;
            if(Math.abs(u.length()-v.length())>4-total)return false;
            String core=CatalogDuplicateMatch.consonants(u);
            if(core.isEmpty()||!core.equals(CatalogDuplicateMatch.consonants(v)))return false;
            total+=(int)editDistance(u,v,false);
            if(total>4)return false;
        }
        return total>0;
    }
    private static double editDistance(String a, String b, boolean weighted) {
        double[][] scratch=b.length()<65?EDIT_ROWS.get():new double[3][b.length()+1];
        double[] twoBack=scratch[0],previous=scratch[1],current=scratch[2];
        previous[0]=0;
        for(int j=1;j<=b.length();j++)previous[j]=previous[j-1]+editCost(b,j-1,weighted);
        for(int i=1;i<=a.length();i++){
            current[0]=previous[0]+editCost(a,i-1,weighted);
            for(int j=1;j<=b.length();j++){
                double substitution=a.charAt(i-1)==b.charAt(j-1)?0:1;
                if(weighted&&substitution>0&&i>1&&j>1&&isAlefAyin(a.charAt(i-1))&&isAlefAyin(b.charAt(j-1)))substitution=.45;
                current[j]=Math.min(previous[j]+editCost(a,i-1,weighted),
                        Math.min(current[j-1]+editCost(b,j-1,weighted),previous[j-1]+substitution));
                if(i>1&&j>1&&a.charAt(i-1)==b.charAt(j-2)&&a.charAt(i-2)==b.charAt(j-1))
                    current[j]=Math.min(current[j],twoBack[j-2]+(weighted?.65:1));
            }
            double[] reuse=twoBack;twoBack=previous;previous=current;current=reuse;
        }
        return previous[b.length()];
    }
    private static double editCost(String value, int index, boolean weighted) {
        if (!weighted || index == 0 || value.length() < 4) return 1;
        char c = value.charAt(index);
        return c == 'ו' || c == 'י' ? .25 : isAlefAyin(c) ? .4 : 1;
    }
    private static boolean isAlefAyin(char c) { return c == 'א' || c == 'ע'; }
    private static String weakSkeleton(String word) {
        // This is only an edit classifier. The retained normalized string,
        // edit count, original length and artist/title evidence remain required.
        if(word.isEmpty())return "";
        StringBuilder kept=null;
        for(int i=1;i<word.length();i++){
            char c=word.charAt(i);
            boolean weak=c=='ו'||c=='י'||c=='א'||c=='ע';
            if(weak){if(kept==null)kept=new StringBuilder(word.length()).append(word,0,i);}
            else if(kept!=null)kept.append(c);
        }
        return kept==null?word:kept.toString();
    }

    private static void addCandidate(List<Candidate> target, String title, String artist, boolean anchored) {
        if (target.size() >= MAX_CANDIDATES) return;
        Candidate item = new Candidate(title, artist, anchored);
        if (item.title.normalized.isEmpty()) return;
        for (Candidate existing : target) if (existing.title.normalized.equals(item.title.normalized)
                && existing.artist.normalized.equals(item.artist.normalized)) return;
        target.add(item);
    }
    private static boolean matchesAlias(String text, List<String> aliases) {
        String key = normalize(surface(text)).replace(" ", "");
        for (String alias : aliases) if (!key.isEmpty() && key.equals(normalize(surface(alias)).replace(" ", ""))) return true;
        return false;
    }
    private static String stripArtist(String title, String artist) {
        String t = normalize(surface(title)), a = normalize(surface(artist));
        if (a.isEmpty()) return title;
        if (t.startsWith(a + " ")) return t.substring(a.length() + 1);
        if (t.endsWith(" " + a)) return t.substring(0, t.length() - a.length() - 1);
        return title;
    }
    private static List<String> pieces(String value) {
        List<String> result = new ArrayList<>();
        for (String part : SEPARATOR.split(surface(value))) {
            String clean = surface(part);
            if (!clean.isEmpty() && !batchMatcher(PROMO_ONLY,clean).matches()) result.add(clean);
        }
        return result;
    }
    private static List<String> aliases(String value) {
        value = surface(value);
        LinkedHashSet<String> result = new LinkedHashSet<>();
        Matcher brackets = BRACKETS.matcher(value);
        StringBuffer base = new StringBuffer();
        while (brackets.find()) {
            String inside = brackets.group(1) == null ? brackets.group(2) : brackets.group(1);
            String outside = value.substring(0, brackets.start()) + value.substring(brackets.end());
            int innerScript = script(normalize(inside)), outerScript = script(normalize(outside));
            if (((innerScript == 1 && outerScript == 2) || (innerScript == 2 && outerScript == 1))
                    && variants(inside).isEmpty() && inside.length() >= 4 && inside.length() <= 160) {
                result.add(surface(inside)); brackets.appendReplacement(base, " ");
            } else brackets.appendReplacement(base, Matcher.quoteReplacement(brackets.group()));
        }
        brackets.appendTail(base);
        String main = surface(base.toString());
        String[] bilingual = main.split("\\s*[/|]\\s*");
        if (bilingual.length == 2 && script(normalize(bilingual[0])) * script(normalize(bilingual[1])) == 2) {
            result.add(surface(bilingual[0])); result.add(surface(bilingual[1]));
        } else if (!main.isEmpty()) {
            LinkedHashSet<String> ordered = new LinkedHashSet<>(); ordered.add(main); ordered.addAll(result); result = ordered;
        }
        List<String> forms = new ArrayList<>(result);
        return forms.size() > MAX_ALIASES ? forms.subList(0, MAX_ALIASES) : forms;
    }

    private static String surface(String raw) {
        String value = bounded(raw).replace('&', ' ').replace('_', ' ').trim();
        if (value.isEmpty()) return "";
        value = batchMatcher(SURFACE_EXTENSION,value).replaceAll("");
        value = batchMatcher(SURFACE_TRACK_PREFIX,value).replaceAll("");
        value = batchMatcher(SURFACE_HASH_SUFFIX,value).replaceAll("");
        Matcher brackets = BRACKETS.matcher(value);
        StringBuffer out = new StringBuffer();
        while (brackets.find()) {
            String inside = brackets.group(1) == null ? brackets.group(2) : brackets.group(1);
            brackets.appendReplacement(out, batchMatcher(PROMO_ONLY,inside.trim()).matches() ? " " : Matcher.quoteReplacement(brackets.group()));
        }
        brackets.appendTail(out); value = out.toString();
        for (int i = 0; i < 8; i++) {
            String clean = batchMatcher(PROMO_EDGE,value).replaceAll("").trim();
            if (clean.equals(value)) break; value = clean;
        }
        if (batchMatcher(PROMO_ONLY,value).matches()) return "";
        return batchMatcher(SURFACE_EDGE,value).replaceAll("").trim();
    }

    /** Normalization never deletes Hebrew vowel letters or whole name tokens. */
    public static String normalize(String value) {
        if (value == null || value.isEmpty()) return "";
        String s = batchMatcher(MARKS,Normalizer.normalize(bounded(value), Normalizer.Form.NFKD)).replaceAll("")
                .toLowerCase(Locale.ROOT).replace('ך', 'כ').replace('ם', 'מ').replace('ן', 'נ').replace('ף', 'פ').replace('ץ', 'צ');
        return batchMatcher(SPACES,batchMatcher(NON_WORD,s).replaceAll(" ").trim()).replaceAll(" ");
    }
    private static String identityText(String value) {
        String text = " " + normalize(protectNames(value)) + " ";
        for (String[] family : NORMALIZED_VARIANTS) for (int i = family.length - 1; i >= 1; i--)
            text = text.replace(family[i], " ");
        return batchMatcher(SPACES,text.trim()).replaceAll(" ");
    }
    private static Set<String> variants(String raw) {
        String text = " " + normalize(raw) + " ";
        Set<String> result = new LinkedHashSet<>();
        for (String[] family : NORMALIZED_VARIANTS) for (int i = 1; i < family.length; i++)
            if (text.contains(family[i])) { result.add(family[0]); break; }
        return result;
    }
    private static String[][] normalizedVariants() {
        String[][] result = new String[VARIANTS.length][];
        for (int family = 0; family < VARIANTS.length; family++) {
            result[family] = VARIANTS[family].clone();
            for (int item = 1; item < result[family].length; item++) result[family][item] = " " + normalize(result[family][item]) + " ";
        }
        return result;
    }
    /** A second, audio-supported cross-script check for long full names.
     * Preserve token count and initial consonants. Allow one uncertain
     * romanization in the whole name, never one error per word. */
    static boolean nearRomanization(String one,String two){
        String a=normalize(one),b=normalize(two);
        int x=script(a),y=script(b);
        if(x+y!=3||a.length()>64||b.length()>64)return false;
        String[] left=a.split(" "),right=b.split(" ");
        if(left.length<2||left.length>3||left.length!=right.length)return false;
        for(String u:phoneticKeys(a,x))for(String v:phoneticKeys(b,y)){
            if(Math.min(u.length(),v.length())<8||Math.abs(u.length()-v.length())>1)continue;
            String[] us=u.split(" "),vs=v.split(" ");
            if(us.length!=left.length||vs.length!=left.length)continue;
            boolean compatible=true;
            for(int i=0;i<us.length;i++)if(Math.min(us[i].length(),vs[i].length())<2
                    ||us[i].charAt(0)!=vs[i].charAt(0))compatible=false;
            if(compatible&&editDistance(u,v,false)<=1)return true;
        }
        return false;
    }
    private static int script(String value) {
        int hebrew = 0, latin = 0, other = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 'א' && c <= 'ת') hebrew++;
            else if (c >= 'a' && c <= 'z') latin++;
            else if (Character.isLetter(c)) other++;
        }
        return hebrew > 0 && latin == 0 && other == 0 ? 1 : latin > 0 && hebrew == 0 && other == 0 ? 2 : 0;
    }
    // A translated multi-word caption may retain only the last name or noun.
    static void addEndingHints(Set<String> keys,String token){
        for(String key:phoneticKeys(token,script(token)))if(key.length()>=2)keys.add("t:end:"+key);
    }
    static boolean alignedEnding(String hebrew,String latin){
        if(script(hebrew)!=1||script(latin)!=2||hebrew.length()>90||latin.length()>90)return false;
        String[] x=hebrew.split(" "),y=latin.split(" ");
        if(x.length<2||x.length!=y.length)return false;
        String key=latinKey(y[y.length-1]);
        return key.length()>=(x.length>=3?2:3)&&phoneticKeys(x[x.length-1],1).contains(key);
    }
    static boolean sameRomanization(String hebrew,String latin){
        if(script(hebrew)!=1||script(latin)!=2||hebrew.length()>64||latin.length()>64)return false;
        String key=latinKey(latin);
        if(hebrew.endsWith("ה")&&key.endsWith("h"))key=key.substring(0,key.length()-1);
        return key.length()>=3&&phoneticKeys(hebrew,1).contains(key);
    }
    private static Set<String> phoneticKeys(String text, int script) {
        if (script == 2) return Collections.singleton(latinKey(text));
        if (script != 1) return Collections.emptySet();
        Set<String> result = new LinkedHashSet<>();
        // Sixteen bounded representations cover consonantal/vowel vav and yod,
        // plus the first two kaf positions' common romanizations. No language dictionary or
        // remote service is consulted.
        for (int mask = 0; mask < 16; mask++) {
            StringBuilder out = new StringBuilder();
            int kaf = 0;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case 'א': case 'ע': break;
                    case 'ב': out.append('b'); break;
                    case 'ג': out.append('g'); break;
                    case 'ד': out.append('d'); break;
                    case 'ה': if (i + 1 < text.length() && text.charAt(i + 1) != ' ') out.append('h'); break;
                    case 'ו': if ((mask & 1) != 0) out.append('b'); break;
                    case 'י': if ((mask & 2) != 0) out.append('y'); break;
                    case 'ז': out.append('z'); break;
                    case 'ח': out.append('h'); break;
                    case 'ט': case 'ת': out.append('t'); break;
                    case 'כ': out.append((mask & (1 << (2 + Math.min(1, kaf++)))) == 0 ? 'k' : 'h'); break;
                    case 'ל': out.append('l'); break;
                    case 'מ': out.append('m'); break;
                    case 'נ': out.append('n'); break;
                    case 'ס': case 'ש': out.append('s'); break;
                    case 'פ': out.append('f'); break;
                    case 'צ': out.append('z'); break;
                    case 'ק': out.append('k'); break;
                    case 'ר': out.append('r'); break;
                    default: out.append(c);
                }
            }
            String key = collapse(out.toString()); if (!key.isEmpty()) result.add(key);
        }
        return result;
    }
    private static String latinKey(String value) {
        return collapse(batchMatcher(VOWELS,value.replace("sch", "s").replace("sh", "s").replace("ch", "h").replace("kh", "h")
                .replace("ph", "f").replace("th", "t").replace("tz", "z").replace("ts", "z")
                .replace("ck", "k").replace("qu", "k").replace('v', 'b').replace('w', 'b')
                .replace('p', 'f').replace('c', 'k').replace('q', 'k').replace('j', 'y')
                .replace("x", "ks")).replaceAll(""));
    }
    private static String collapse(String value) { return batchMatcher(SPACES,batchMatcher(REPEATED_LATIN,value).replaceAll("$1").trim()).replaceAll(" "); }
    private static int phoneticAnchors(Field field) {
        int smallest = Integer.MAX_VALUE;
        for (String key : field.phonetic) smallest = Math.min(smallest, key.replace(" ", "").length());
        return smallest == Integer.MAX_VALUE ? 0 : smallest;
    }
    private static void addKeys(Set<String> keys, String prefix, Field field) {
        if (!field.meaningful(prefix.equals("a:"))) return;
        keys.add(prefix + field.compact);
        for (String key : field.phonetic) if (key.replace(" ", "").length() >= 4) keys.add(prefix + "p:" + key);
    }
    private static String sortedWords(String[] words) { String[] copy = words.clone(); Arrays.sort(copy); return String.join(" ", copy); }
    private static String bounded(String value) { return value == null ? "" : value.substring(0, Math.min(MAX_INPUT, value.length())); }
    private static boolean tooLong(String value) { return value != null && value.length() > MAX_INPUT; }
    private static String basename(String value) { return value.substring(Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\')) + 1); }
    private static Set<String> set(String... values) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String value : values) out.add(normalize(value));
        return Collections.unmodifiableSet(out);
    }
}
