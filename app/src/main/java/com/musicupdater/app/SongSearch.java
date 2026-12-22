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
        private static final String[] EMPTY=new String[0];
        private final String[] tokens;
        // Request-local memoization of repeated name windows. No full catalog
        // is kept in RAM and memory usage is bounded even for broad searches.
        private final java.util.Map<String,Boolean> variants=new java.util.LinkedHashMap<String,Boolean>(256,.75f,true) {
            @Override protected boolean removeEldestEntry(java.util.Map.Entry<String,Boolean> e) {return size()>2048;}
        };
        Query(String query) { tokens = SEARCH_SPACES.split(searchText(validateQuery(query))); }
        private final java.util.Map<String,MusicIdentity.SearchVariant> phrases=new java.util.LinkedHashMap<String,MusicIdentity.SearchVariant>(32,.75f,true) {
            @Override protected boolean removeEldestEntry(java.util.Map.Entry<String,MusicIdentity.SearchVariant> e){return size()>128;}
        };
        private boolean variant(String left,String right) {
            if(left.length()+right.length()>256)return MusicIdentity.searchVariant(left,right);
            String key=left+"\n"+right;
            Boolean old=variants.get(key);if(old!=null)return old;
            boolean matched=phrases.computeIfAbsent(left,MusicIdentity.SearchVariant::new).matches(right);
            variants.put(key,matched);return matched;
        }
        String[] exactTokens() { return tokens.clone(); }
        boolean matches(String title, String artist) {
            Song song=new Song();song.title=title;song.artist=artist;return matches(song);
        }
        boolean matches(Song song) {
            return exact(searchText(song.title+" "+song.artist)) || matchesDocument(document(song));
        }
        // An alias often occurs in many documents. Memoize both outcomes for
        // a single-word query without retaining items or changing its matcher.
        private final java.util.Map<String,Boolean> aliasMatches =
                new java.util.LinkedHashMap<String,Boolean>(128,.75f,true) {
                    @Override protected boolean removeEldestEntry(java.util.Map.Entry<String,Boolean> e) {
                        return size()>1024;
                    }
                };

        private boolean matchesSingle(String document) {
            String token=tokens[0];
            if(document.replace(" ","").contains(token))return true;
            if(token.length()<4)return false;
            for(String field:document.split("\n")) {
                if(field.isEmpty())continue;
                Boolean found=aliasMatches.get(field);
                if(found==null) {
                    found=false;
                    String[] words=SEARCH_SPACES.split(field);
                    for(int n=0;n<words.length;n++) {
                        if(variant(token,words[n]) ||
                                n+1<words.length && variant(token,words[n]+" "+words[n+1])) {
                            found=true;
                            break;
                        }
                    }
                    if(field.length()<=256)aliasMatches.put(field,found);
                }
                if(found)return true;
            }
            return false;
        }

        private boolean exact(String text) {
            for(String token:tokens)if(!text.contains(token))return false;
            return true;
        }
        // Compile overlapping phrases once per query. Avoid allocating a
        // builder and joined text for every rejected catalog document.
        private final java.util.Map<Integer,String> windows=new java.util.HashMap<>();
        private String phrase(int start,int end){
            int key=start*12+end-start;
            String value=windows.get(key);
            if(value==null){
                value=String.join(" ",java.util.Arrays.copyOfRange(tokens,start,end+1));
                windows.put(key,value);
            }
            return value;
        }
        boolean matchesDocument(String text) {
            if(exact(text))return true;
            if(tokens.length==1)return matchesSingle(text);
            String compact=text.replace(" ","");
            if(compact.contains(String.join("",tokens)))return true;
            String[] lines=text.split("\n");
            String[][] fields=new String[lines.length][];
            for(int k=0;k<lines.length;k++)fields[k]=lines[k].isEmpty()?EMPTY:SEARCH_SPACES.split(lines[k]);
            // Each input word must be accounted for. Permit a consecutive
            // phrase to match one alias/window (important for transliteration,
            // reordered names and spacing), or separate words across fields.
            boolean[] reachable=new boolean[tokens.length+1];reachable[0]=true;
            for(int i=0;i<tokens.length;i++) {
                if(!reachable[i])continue;
                if(text.contains(tokens[i]))reachable[i+1]=true;
                for(int end=i;end<tokens.length&&end<i+12;end++) {
                    if(reachable[end+1])continue;
                    String input=phrase(i,end);
                    // Compact exact identity permits arbitrary spacing.
                    if(compact.contains(input.replace(" ",""))){reachable[end+1]=true;continue;}
                    if(input.length()<4)continue;
                    int count=end-i+1;
                    boolean found=false;
                    for(String[] field:fields) {
                        for(int start=0;start<field.length&&!found;start++) {
                            if(field.length-start<count-1)break;
                            if(count==1 && variant(input,field[start])){found=true;break;}
                            if(field.length-start==1&&count==1)continue;
                            StringBuilder window=new StringBuilder();
                            for(int n=1;n<=Math.min(count+1,field.length-start);n++) {
                                if(n>1)window.append(' ');
                                window.append(field[start+n-1]);
                                if(n<Math.max(1,count-1)||count==1&&n==1)continue;
                                if(variant(input,window.toString())) {found=true;break;}
                            }
                        }
                        if(found)break;
                    }
                    if(found)reachable[end+1]=true;
                }
                if(reachable[tokens.length])return true;
            }
            return reachable[tokens.length];
        }
    }
}
