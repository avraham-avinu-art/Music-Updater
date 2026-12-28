package com.musicupdater.app;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Canonical public catalog fields. Reviewed removals affect catalog rows only,
 * not the user's downloaded files or history. No network or library traversal. */
final class CatalogRecordPolicy {
    private static final Set<String> excludedBotDrives=new HashSet<>();
    private static final Set<String> excludedBotRevisions=new HashSet<>();
    private static final Map<String,String> excludedPlaceholders=new HashMap<>();
    private static final Set<String> excludedIds=new HashSet<>();
    private static final Map<String,String[]> reviewed=new HashMap<>();
    private static final Pattern DELIMITER=Pattern.compile("\\s+(?:-|–|—|\\||│|:)\\s+|\\s*[–—│]\\s*");
    private static final Pattern NON_AUDIO=Pattern.compile("(?iu).+\\.(?:jpe?g|png|gif|webp|bmp|ico|svg|pdf|txt|nfo|docx?|m3u8?)$");
    static {
        for(String[] r:CatalogData.EXCLUDED_PLACEHOLDERS)excludedPlaceholders.put(r[0],r[1]);
        for(String[] r:CatalogData.EXCLUSIONS)
            if("bot".equals(r[0])){
                excludedBotDrives.add(r[2]);
                if(r.length>=5){excludedBotDrives.add(r[3]);excludedBotRevisions.add(key(r[1],r[4]));}
            }else excludedIds.add(key(r[0],r[1]));
        for(String[] r:CatalogData.NAMES)reviewed.put(key(r[0],r[1]),r);
    }
    private CatalogRecordPolicy(){}
    private static final java.time.ZoneId ISRAEL=java.time.ZoneId.of("Asia/Jerusalem");
    // Date-only publications use the existing SQLite day-boundary representation.
    // Feed revisions, observation times, recording lengths and date ranges are independent.
    static void publicationDay(Song song){
        if(song.date<=0||song.dateEnd>song.date||!"publication".equals(song.dateKind)
                ||!("news".equals(song.source)||"nigun".equals(song.source)))return;
        song.date=java.time.Instant.ofEpochMilli(song.date).atZone(ISRAEL).toLocalDate()
                .atStartOfDay(ISRAEL).toInstant().toEpochMilli();
        song.dateEnd=0;
    }
    private static String key(String source,String id){return source+"\u0000"+id;}
    static boolean excluded(Song s){
        if(s!=null&&"bot".equals(s.source)&&s.botIdentity.isEmpty()&&s.botKey().startsWith("shirbot_row_")){
            String title=excludedPlaceholders.get(s.id);
            if(title!=null&&s.botKey().equals("shirbot_row_"+s.id.substring(2))
                    &&(title.equals(s.title)||title.equals(s.sourceTitle)))return true;
        }
        return s!=null&&("bot".equals(s.source)?excludedBotDrives.contains(s.botKey())
                ||excludedBotDrives.contains(s.botIdentity)
                ||!s.botRevision.isEmpty()&&s.botKey().startsWith("shirbot_row_")&&excludedBotRevisions.contains(key(s.id,s.botRevision))
                :excludedIds.contains(key(s.source,s.id)));
    }
    static boolean explicitNonAudioBot(String title,String filename,String mime){
        String type=mime==null?"":mime.toLowerCase(Locale.ROOT).split(";",2)[0].trim();
        if(type.startsWith("audio/"))return false;
        if(type.startsWith("image/")||type.startsWith("text/")||type.equals("application/pdf")||
                type.equals("application/vnd.google-apps.folder")||type.equals("application/msword"))return true;
        if(SourceRepository.isAudio(filename,type)||SourceRepository.isAudio(title,type)
                ||CompressedFile.is(filename,type)||CompressedFile.is(title,type))return false;
        for(String value:new String[]{title,filename}){
            if(value==null)continue;
            String name=value.trim();
            if(NON_AUDIO.matcher(name).matches()||name.equalsIgnoreCase("folder")||name.equalsIgnoreCase("AlbumArtSmall"))
                return true;
        }
        return false;
    }
    private static boolean same(String a,String b){
        String n=MusicIdentity.normalize(a);
        return !n.isEmpty()&&n.equals(MusicIdentity.normalize(b));
    }
    private static boolean explicitCreditContains(String credit,String artist){
        if(!credit.contains("&")&&!credit.contains(",")&&!credit.contains(" יחד עם "))return false;
        for(String part:credit.split("\\s*(?:&|,)\\s*|\\s+יחד עם\\s+"))
            if(same(part,artist))return true;
        return false;
    }
    /** Operates only at ingestion or on the build host, never as an extra scan. */
    private static final Pattern CATEGORY=Pattern.compile("(?iu)^(?:סינגלים|סינגל|סינגלים מצוי+נים|singles?|ווקאלי|ווקלי|וואקלי|אלבומים|שירים חדשים)$");
    static void cleanBotCredit(Song song){
        if(!"bot".equals(song.source))return;
        StringBuilder credit=new StringBuilder();
        boolean changed=false;
        for(String part:song.artist.split(",",-1)){
            if(CATEGORY.matcher(part.trim()).matches()){changed=true;continue;}
            if(credit.length()>0)credit.append(", ");
            credit.append(part.trim());
        }
        if(!changed)return;
        String prefix=song.artist+" - ";
        if(song.title.startsWith(prefix))song.title=song.title.substring(prefix.length()).trim();
        if(song.sourceTitle.startsWith(prefix))song.sourceTitle=song.sourceTitle.substring(prefix.length()).trim();
        song.artist=credit.toString();
        String[] match=reviewed.get(key(song.source,song.id));
        if(song.artist.isEmpty()&&match!=null&&same(song.title,match[2])){
            if(song.sourceTitle.isEmpty())song.sourceTitle=song.title;
            song.artist=match[3];song.title=match[4];
        }
        song.catalogAnalysis=null;
        song.duplicateStamp="";
    }
    static void normalize(Song song){
        if(song==null||!CatalogAnalysis.publicSource(song.source)||excluded(song))return;
        String before=song.title,artistBefore=song.artist,albumBefore=song.album;
        cleanBotCredit(song);
        String[] repair=reviewed.get(key(song.source,song.id));
        if(repair!=null&&(same(song.title,repair[2])||same(song.sourceTitle,repair[2])||same(song.title,repair[4]))){
            // A newer explicit source artist wins if its title no longer
            // matches the reviewed evidence. No duration/size/URL inference.
            if(song.artist.trim().isEmpty()||MusicIdentity.websiteCredit(song.artist)||same(song.artist,repair[3])
                    ||explicitCreditContains(repair[3],song.artist)){
                song.artist=repair[3];song.title=repair[4];
                if(song.album.isEmpty()&&!repair[5].isEmpty())song.album=repair[5];
            }
        }
        String artist=song.artist.trim(),title=song.title.trim();
        if(!artist.isEmpty()&&!MusicIdentity.websiteCredit(artist)){
            // A source credit may list several artists while its artist field
            // includes only the first. Promote only an explicit delimited
            // credit containing an exact, separately listed known artist.
            Matcher lead=DELIMITER.matcher(title);
            if("bot".equals(song.source)&&lead.find()&&explicitCreditContains(title.substring(0,lead.start()).trim(),artist)){
                artist=title.substring(0,lead.start()).trim();
                song.artist=artist;
            }
            for(int i=0;i<8;i++){
                Matcher m=DELIMITER.matcher(title);
                int firstStart=-1,firstEnd=-1,lastStart=-1,lastEnd=-1;
                while(m.find()){
                    if(firstStart<0){firstStart=m.start();firstEnd=m.end();}
                    lastStart=m.start();lastEnd=m.end();
                }
                if(firstStart<0)break;
                if(firstEnd<title.length()&&same(title.substring(0,firstStart),artist)){
                    title=title.substring(firstEnd).trim();continue;
                }
                if(lastStart>0&&same(title.substring(lastEnd),artist)){
                    title=title.substring(0,lastStart).trim();continue;
                }
                break;
            }
            // Shmil sometimes publishes the full structured multiword artist
            // followed directly by the title, without any punctuation.
            if("shmil".equals(song.source)&&artist.contains(" ")&&title.startsWith(artist+" ")&&title.length()>artist.length()+1)
                title=title.substring(artist.length()+1).trim();
            if(!title.isEmpty())song.title=title;
        }
        if(!before.equals(song.title)){
            if(song.sourceTitle.isEmpty())song.sourceTitle=before;
        }
        if(!before.equals(song.title)||!artistBefore.equals(song.artist)||!albumBefore.equals(song.album)){
            song.catalogAnalysis=null;song.duplicateStamp="";
        }
    }
}
