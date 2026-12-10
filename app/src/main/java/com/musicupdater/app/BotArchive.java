package com.musicupdater.app;

import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** The public ShirBot archive identifies a Hebrew month, never a precise release day. */
public final class BotArchive {
    static final String INDEX_URL = "https://shir-bot.ze-kal.top/archive/";
    private static final String HOST = "shir-bot.ze-kal.top";
    private static final Pattern DRIVE_ID = Pattern.compile("[A-Za-z0-9_-]{10,200}");
    private static final Pattern SERIAL = Pattern.compile("[0-9]{1,20}");

    private BotArchive() {}

    /** Calendar conversion is injectable only in JVM fixtures; production uses Android ICU. */
    interface MonthBounds { long[] resolve(int hebrewYear, int month); }

    public static final class Month {
        public final String id, label, url;
        public final int hebrewYear, month, advertisedRows;
        public final long start, end;

        Month(String id, String label, String url, int hebrewYear, int month, long start, long end) {
            this(id,label,url,hebrewYear,month,start,end,0);
        }
        Month(String id,String label,String url,int hebrewYear,int month,long start,long end,int advertisedRows){
            this.id = id; this.label = label; this.url = url;
            this.hebrewYear = hebrewYear; this.month = month; this.start = start; this.end = end;this.advertisedRows=advertisedRows;
        }

        boolean overlaps(long earliest, long latest) { return start <= latest && end >= earliest; }
    }

    /** Present only when an entire advertised monthly page was fetched and parsed successfully. */
    public static final class Snapshot {
        public final Month month;
        public final List<String> driveIds;
        public final long observedAt;

        Snapshot(Month month, List<String> driveIds, long observedAt) {
            this.month = month;
            this.driveIds = Collections.unmodifiableList(new ArrayList<>(new LinkedHashSet<>(driveIds)));
            this.observedAt = observedAt;
        }
    }

    static long[] monthBounds(int year, int month, ZoneId zone) {
        android.icu.util.TimeZone local = android.icu.util.TimeZone.getTimeZone(java.util.TimeZone.getTimeZone(zone).getID());
        android.icu.util.HebrewCalendar calendar = new android.icu.util.HebrewCalendar(local, Locale.ROOT);
        calendar.clear(); calendar.setLenient(false); calendar.set(year, month, 1);
        long start = calendar.getTimeInMillis();
        // ICU handles Adar I and year boundaries. Adding a fixed number of days would not.
        calendar.add(android.icu.util.Calendar.MONTH, 1);
        return new long[]{start, calendar.getTimeInMillis() - 1};
    }

    static Month parseMonth(String label, String url) {
        return parseMonth(label, url, (year, month) -> monthBounds(year, month, ZoneId.systemDefault()));
    }

    static Month parseMonth(String label, String url, MonthBounds resolver) {
        String display = spaces(label), plain = unquoted(display);
        int split = plain.lastIndexOf(' ');
        if (split < 1) throw new UserMessage.Input(AppText.bot_archive_parse_month);
        int year = hebrewYear(plain.substring(split + 1));
        String name = plain.substring(0, split);
        boolean leap = (7 * year + 1) % 19 < 7;
        int month;
        switch (name) {
            case "תשרי": month = 0; break;
            case "חשון": case "חשוון": case "מרחשון": case "מרחשוון": month = 1; break;
            case "כסלו": month = 2; break;
            case "טבת": month = 3; break;
            case "שבט": month = 4; break;
            case "אדר א": case "אדר ראשון":
                if (!leap) throw new UserMessage.Input(AppText.bot_adar_first_invalid);
                month = 5; break;
            case "אדר ב": case "אדר שני":
                if (!leap) throw new UserMessage.Input(AppText.bot_adar_second_invalid);
                month = 6; break;
            case "אדר":
                if (leap) throw new UserMessage.Input(AppText.bot_adar_explicit_required);
                month = 6; break;
            case "ניסן": month = 7; break;
            case "אייר": case "איר": month = 8; break;
            case "סיון": case "סיוון": month = 9; break;
            case "תמוז": month = 10; break;
            case "אב": month = 11; break;
            case "אלול": month = 12; break;
            default: throw new UserMessage.Input(AppText.bot_archive_parse_month);
        }
        long[] bounds = resolver.resolve(year, month);
        if (bounds == null || bounds.length != 2 || bounds[0] <= 0 || bounds[1] < bounds[0])
            throw new UserMessage.Input(AppText.bot_archive_illegal_argument_exception);
        String id = String.format(Locale.ROOT, "%d-%02d", year, month + 1);
        return new Month(id, display, url, year, month, bounds[0], bounds[1]);
    }

    static List<Month> parseIndex(String html, MonthBounds resolver) throws IOException {
        Document document = Jsoup.parse(html, INDEX_URL);
        LinkedHashMap<String, Month> months = new LinkedHashMap<>();
        try {
            for (Element group : document.select(".archive-year-group")) {
                Element heading = group.selectFirst("h2");
                if (heading == null) throw new UserMessage.Input(AppText.bot_archive_parse_index);
                int year = hebrewYear(unquoted(heading.text()));
                for (Element link : group.select("a[href]")) {
                    String url = monthUrl(link.attr("href"));
                    String label=spaces(link.text());
                    int advertised=0;
                    // Current cards have adjacent inline title/count spans,
                    // which can concatenate without whitespace in plain text.
                    Element title=link.selectFirst(".link-card-title"),meta=link.selectFirst(".link-card-meta");
                    if(link.hasClass("link-card")&&(title!=null||meta!=null)){
                        if(title==null||meta==null||link.select(".link-card-title").size()!=1||link.select(".link-card-meta").size()!=1)
                            throw new UserMessage.Input(AppText.bot_archive_parse_index);
                        label=spaces(title.text());
                        java.util.regex.Matcher count=Pattern.compile("^([0-9]{1,6})\\s+שיר(?:ים)?$").matcher(spaces(meta.text()));
                        if(!count.matches())throw new UserMessage.Input(AppText.bot_archive_parse_index);
                        advertised=Integer.parseInt(count.group(1));
                        if(advertised<=0)throw new UserMessage.Input(AppText.bot_archive_parse_index);
                    }else if(link.hasClass("link-card")){
                        java.util.regex.Matcher count=Pattern.compile("^(.+?)\\s*([0-9]{1,6})\\s+שיר(?:ים)?$").matcher(label);
                        if(count.matches()){label=count.group(1);advertised=Integer.parseInt(count.group(2));if(advertised<=0)throw new UserMessage.Input(AppText.bot_archive_parse_index);}
                    }
                    Month parsed=parseMonth(label,url,resolver);
                    Month month=new Month(parsed.id,parsed.label,parsed.url,parsed.hebrewYear,parsed.month,parsed.start,parsed.end,advertised);
                    if (month.hebrewYear != year) throw new UserMessage.Input(AppText.bot_archive_parse_index_2);
                    String path = URLDecoder.decode(new URL(url).getPath(), StandardCharsets.UTF_8.name());
                    String slug = path.substring("/archive/".length(), path.length() - 1).replace('-', ' ');
                    if (!month.id.equals(parseMonth(slug, url, resolver).id))
                        throw new UserMessage.Input(AppText.bot_archive_illegal_argument_exception_2);
                    months.putIfAbsent(month.id, month);
                }
            }
        } catch (Exception invalid) {
            throw new UserMessage.Io(AppText.bot_archive_ioexception, invalid);
        }
        if (months.isEmpty()) throw new UserMessage.Io(AppText.bot_archive_ioexception_2);
        List<Month> result = new ArrayList<>(months.values());
        result.sort((a, b) -> Long.compare(b.start, a.start));
        return result;
    }

    /** Selectors match the public monthly table, including its explicit inline advertisement rows. */
    static List<Song> parseSongs(String html, Month month) throws IOException {
        Document document = Jsoup.parse(html, month.url);
        Element heading = document.selectFirst("h1"), list = document.selectFirst("tbody.songs-list");
        if (heading == null || !unquoted(heading.text()).contains(unquoted(month.label)) || list == null
                || document.select("tbody.songs-list").size() != 1)
            throw new UserMessage.Io(AppText.bot_archive_ioexception_3);
        if (!document.select("a[rel=next], button.load-more, #load-more, #loadMore").isEmpty())
            throw new UserMessage.Io(AppText.bot_archive_ioexception_4);
        LinkedHashMap<String, Song> songs = new LinkedHashMap<>();
        int records = 0;
        for (Element row : list.children()) {
            if (!row.tagName().equals("tr") || row.hasClass("inline-ad-row")) continue;
            String serial = row.attr("data-song-serial"), driveId = row.attr("data-drive-id");
            Element name = row.selectFirst("td"), artist = row.selectFirst("[data-singer-name]"), album = row.selectFirst("[data-album-name]");
            String singer="",albumName="";
            if(artist!=null&&album!=null){
                singer=artist.attr("data-singer-name").trim();albumName=album.attr("data-album-name").trim();
            }else{
                // Verified current monthly HTML: explicit song-name, artist
                // and album cells; the album links to this exact archive month.
                Element modernName=row.selectFirst("td.song-name"),modernArtist=row.selectFirst("td.song-artist"),modernAlbum=row.selectFirst("td.song-album");
                if(modernName==null||modernArtist==null||modernAlbum==null||row.select("td.song-name,td.song-artist,td.song-album").size()!=3
                        ||modernAlbum.select("a[href]").size()!=1)
                    throw new UserMessage.Io(AppText.bot_archive_ioexception_5);
                Element link=modernAlbum.selectFirst("a[href]");
                try{
                    String linked=monthUrl(link.attr("href"));
                    String path=URLDecoder.decode(new URL(linked).getPath(),StandardCharsets.UTF_8.name());
                    String slug=path.substring("/archive/".length(),path.length()-1).replace('-',' ');
                    // Verify the link against the known month label and URL,
                    // without deriving a new publication day.
                    if(!unquoted(slug).equals(unquoted(month.label)))
                        throw new UserMessage.Io(AppText.bot_archive_ioexception_5);
                }catch(Exception invalid){throw new UserMessage.Io(AppText.bot_archive_ioexception_5,invalid);}
                name=modernName;singer=modernArtist.text().trim();albumName=link.text().trim();
            }
            if (!SERIAL.matcher(serial).matches() || !DRIVE_ID.matcher(driveId).matches()
                    || name == null || name.text().trim().isEmpty()
                    || !unquoted(albumName).equals(unquoted(month.label)))
                throw new UserMessage.Io(AppText.bot_archive_ioexception_5);
            records++;
            try {
                JSONObject value = new JSONObject().put("serial", serial).put("driveId", driveId)
                        .put("name", name.text().trim()).put("singer", singer)
                        .put("album", albumName);
                Song song = SourceRepository.botSong(value);
                // The existing provider policy intentionally excludes explicitly marked video files.
                if (song == null) continue;
                song.date = month.start; song.dateEnd = month.end; song.dateKind = "archive-month";
                song.archiveMonthId = month.id; song.archiveMonthLabel = month.label;
                song.album = ""; // The validated provider column is the archive month.
                songs.putIfAbsent(driveId, song);
            } catch (org.json.JSONException invalid) { throw new UserMessage.Io(AppText.bot_archive_ioexception_6, invalid); }
        }
        // An empty client-rendered/error page is not evidence that a previously known month was emptied.
        if (records == 0 || (month.advertisedRows>0&&records!=month.advertisedRows))
            throw new UserMessage.Io(AppText.bot_archive_ioexception_7);
        return new ArrayList<>(songs.values());
    }

    /** The recent public JSON feed explicitly labels Hebrew archive months.
     * It is not a precise upload day or a real album name. */
    static boolean attachFeedMonth(Song song,JSONObject item,MonthBounds bounds) {
        if(song==null||item==null)return false;
        try {
            Month month=parseMonth(item.optString("album",""),"",bounds);
            song.archiveMonthId=month.id;song.archiveMonthLabel=month.label;song.album="";
            if(song.date<=0||"archive-month".equals(song.dateKind)){
                song.date=month.start;song.dateEnd=month.end;song.dateKind="archive-month";
            }
            return true;
        }catch(IllegalArgumentException invalid){return false;}
    }

    private static String monthUrl(String href) throws Exception {
        URL url = new URL(new URL(INDEX_URL), href);
        if (!"https".equals(url.getProtocol()) || !HOST.equalsIgnoreCase(url.getHost())
                || url.getUserInfo() != null || (url.getPort() != -1 && url.getPort() != 443)
                || url.getQuery() != null || url.getRef() != null)
            throw new UserMessage.Input(AppText.bot_archive_illegal_argument_exception_3);
        String path = URLDecoder.decode(url.getPath(), StandardCharsets.UTF_8.name());
        if (!path.matches("/archive/[^/]+/")) throw new UserMessage.Input(AppText.bot_archive_illegal_argument_exception_4);
        return new URI("https", null, HOST, -1, path, null, null).toASCIIString();
    }

    private static int hebrewYear(String value) {
        String digits = unquoted(value);
        if (!digits.matches("[א-ת]{2,5}")) throw new UserMessage.Input(AppText.bot_archive_hebrew_year);
        int amount = 0;
        String letters = AppText.bot_archive_letters;
        int[] values = {1,2,3,4,5,6,7,8,9,10,20,30,40,50,60,70,80,90,100,200,300,400};
        for (int i = 0; i < digits.length(); i++) {
            int index = letters.indexOf(digits.charAt(i));
            if (index < 0) throw new UserMessage.Input(AppText.bot_archive_hebrew_year);
            amount += values[index];
        }
        int year = 5000 + amount;
        if (amount < 700 || amount > 999 || !unquoted(HebrewYearFormatter.format(year)).equals(digits))
            throw new UserMessage.Input(AppText.bot_archive_hebrew_year);
        return year;
    }

    private static String spaces(String value) { return value == null ? "" : value.replace('\u00A0', ' ').trim().replaceAll("\\s+", " "); }
    private static String unquoted(String value) { return spaces(value).replace("\u05F3", "").replace("\u05F4", "").replace("'", "").replace("\"", ""); }
}
