package com.musicupdater.app;

import org.json.JSONObject;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.Locale;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONArray;

/** Independent name/artist or date-range search. Input is never used as a file or directory name. */
public final class SongSearch {
    public static final int MAX_QUERY_CHARS = 256;
    private static final String DATE_PREFIX = "\u001edates:";
    private SongSearch() {}

    /** Date searches are selected by an explicit payload mode, never guessed from a typed name. */
    public static String parseRequest(JSONObject payload) {
        if (payload == null) throw new UserMessage.Input(AppText.song_search_parse_request);
        String mode = payload.optString("mode", "name");
        if ("name".equals(mode)) return validateQuery(payload.optString("query", ""));
        if (!"dates".equals(mode)) throw new UserMessage.Input(AppText.song_search_parse_request_2);
        return validateRequestKey(DATE_PREFIX + payload.optString("dateFrom", "") + ":" + payload.optString("dateTo", ""));
    }

    public static String validateRequestKey(String value) {
        if (value != null && value.startsWith(DATE_PREFIX)) {
            String dates = value.substring(DATE_PREFIX.length());
            if (!dates.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}:[0-9]{4}-[0-9]{2}-[0-9]{2}"))
                throw new UserMessage.Input(AppText.song_search_illegal_argument_exception);
            try {
                LocalDate from = LocalDate.parse(dates.substring(0, 10)), to = LocalDate.parse(dates.substring(11));
                if (from.isAfter(to)) throw new IllegalArgumentException();
            } catch (RuntimeException invalid) {
                throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_13);
            }
            return value;
        }
        return validateQuery(value);
    }

    public static boolean isDateRequest(String value) { return value != null && value.startsWith(DATE_PREFIX); }
    public static String dateFrom(String value) {
        String key = validateRequestKey(value); return isDateRequest(key) ? key.substring(DATE_PREFIX.length(), DATE_PREFIX.length() + 10) : "";
    }
    public static String dateTo(String value) {
        String key = validateRequestKey(value); return isDateRequest(key) ? key.substring(DATE_PREFIX.length() + 11) : "";
    }
    public static String displayQuery(String value) { return isDateRequest(value) ? "" : value == null ? "" : value; }

    public static String validateQuery(String value) {
        if (value == null) throw new UserMessage.Input(AppText.song_search_validate_query);
        // Check before trim: the internal date prefix must never become a normal query.
        for (int i = 0; i < value.length(); i++)
            if (Character.isISOControl(value.charAt(i)))
                throw new UserMessage.Input(AppText.song_search_illegal_argument_exception_2);
        String query = value.trim();
        if (query.isEmpty() || query.length() > MAX_QUERY_CHARS)
            throw new UserMessage.Input(AppText.song_search_illegal_argument_exception_3);
        if (normalize(query).isEmpty())
            throw new UserMessage.Input(AppText.song_search_validate_query);
        return query;
    }

    private static final java.util.regex.Pattern SEARCH_MARKS=java.util.regex.Pattern.compile("\\p{M}+");
    private static final java.util.regex.Pattern SEARCH_NON_WORD=java.util.regex.Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final java.util.regex.Pattern SEARCH_SPACES=java.util.regex.Pattern.compile(" +");
    static String normalize(String value) {
        String plain=SEARCH_MARKS.matcher(Normalizer.normalize(value==null?"":value,Normalizer.Form.NFKD)).replaceAll("").toLowerCase(Locale.ROOT);
        return SEARCH_NON_WORD.matcher(plain).replaceAll(" ").trim();
    }

    // Keep the legacy normalization of log and coverage keys independent of
    // name matching. Fold final letters exactly as the identity matcher does.
    private static String searchText(String text) {
        return normalize(text).replace('ך','כ').replace('ם','מ').replace('ן','נ').replace('ף','פ').replace('ץ','צ');
    }

    // A newline prefix distinguishes the prebuilt search document from legacy
    // literal-only rows. Original metadata and alternative parsed names coexist.
    static boolean preparedDocument(String text) { return text != null && text.startsWith("\n"); }
    static String document(Song song) {
        JSONObject a=CatalogAnalysis.prepare(song);
        Set<String> fields=new LinkedHashSet<>();
        fields.add(searchText(song.title+" "+song.artist));
        for(String key:new String[]{"titleAliases","artistAliases"}) {
            JSONArray aliases=a.optJSONArray(key);
            if(aliases!=null) for(int i=0;i<aliases.length();i++) {
                String alias=searchText(aliases.optString(i));
                if(!alias.isEmpty())fields.add(alias);
            }
        }
        // A filename is an independent identity clue, just as it is in
        // duplicate detection. Include its parsed aliases even if a site
        // supplied a conflicting structured artist or title.
        String filename=song.identityFilename();
        if(!filename.isEmpty()) {
            MusicIdentity.Profile name=MusicIdentity.profile("","","",filename);
            for(String alias:name.titleAliases)if(!alias.isEmpty())fields.add(searchText(alias));
            for(String alias:name.artistAliases)if(!alias.isEmpty()&&!MusicIdentity.websiteCredit(alias))fields.add(searchText(alias));
        }
        return "\n"+String.join("\n",fields);
    }

    static final class Query {
        private final String[] tokens;
        Query(String query) { tokens = SEARCH_SPACES.split(searchText(validateQuery(query))); }
        String[] exactTokens() { return tokens.clone(); }
        boolean matches(String title, String artist) {
            Song song=new Song();song.title=title;song.artist=artist;return matches(song);
        }
        boolean matches(Song song) {
            return exact(searchText(song.title+" "+song.artist)) || matchesDocument(document(song));
        }
        // Match whole normalized words, in any order, across title and artist.
        // A newline separates aliases and is a boundary just like a space.
        private boolean exact(String text) {
            for(String token:tokens) {
                int pos=-1;
                do {
                    pos=text.indexOf(token,pos+1);
                    if(pos<0)return false;
                    int end=pos+token.length();
                    if((pos==0||Character.isWhitespace(text.charAt(pos-1)))
                            &&(end==text.length()||Character.isWhitespace(text.charAt(end))))break;
                } while(true);
            }
            return true;
        }
        boolean matchesDocument(String text) { return exact(text); }
    }
}
