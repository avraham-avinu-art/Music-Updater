package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import java.net.URI;
import java.time.*;
import java.util.*;

final class PersonalSite {
    final String url,id,host,name;
    final boolean enabled;
    static int findIndex(java.util.List<PersonalSite> sites,String id){
        for(int i=0;i<sites.size();i++)if(sites.get(i).id.equals(id))return i;
        return -1;
    }
    PersonalSite(String address,boolean enabled){this(address,enabled,"");}
    PersonalSite(String address,boolean enabled,String label){
        try {
            URI parsed=URI.create(address.trim()).normalize();
            host=parsed.getHost().toLowerCase(Locale.ROOT);
            if(!"https".equalsIgnoreCase(parsed.getScheme()) || parsed.getUserInfo()!=null ||
                    (parsed.getPort()!=-1 && parsed.getPort()!=443) ||
                    !host.matches("[a-z0-9.-]+\\.[a-z]{2,63}") || host.endsWith(".local") ||
                    host.endsWith(".localhost") || host.endsWith(".internal") ||
                    address.length()>2048)throw new IllegalArgumentException();
            String path=parsed.getRawPath();
            url="https://"+host+(path.isEmpty()?"/":path)+(parsed.getRawQuery()==null?"":"?"+parsed.getRawQuery());
            id="site:"+host+":"+SourceRepository.shortHash(url);
            this.enabled=enabled;
            name=label.trim().isEmpty()?host:label.trim();
        }catch(RuntimeException invalid){throw new UserMessage.Input(AppText.personal_site_invalid);}
    }
    static PersonalSite entered(String value,String name){
        String url=value.trim();
        if(!url.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*"))url="https://"+url;
        return new PersonalSite(url,true,name);
    }
    static String label(String key){
        return key.startsWith("site:") && key.lastIndexOf(':')>5 ? key.substring(5,key.lastIndexOf(':')):key;
    }
    static List<PersonalSite> parse(JSONArray array){
        Map<String,PersonalSite> unique=new LinkedHashMap<>();
        if(array==null)throw new UserMessage.Input(AppText.personal_site_invalid);
        for(int i=0;i<array.length();i++){
            JSONObject row=array.optJSONObject(i);
            if(row==null)throw new UserMessage.Input(AppText.personal_site_invalid);
            PersonalSite site=new PersonalSite(row.optString("url"),row.optBoolean("enabled",true),row.optString("name"));
            if(unique.put(site.id,site)!=null)throw new UserMessage.Input(AppText.personal_site_duplicate);
        }
        return new ArrayList<>(unique.values());
    }
    static JSONArray encode(List<PersonalSite> sites){
        JSONArray array=new JSONArray();
        for(PersonalSite site:sites){
            Map<String,Object> row=new LinkedHashMap<>();
            row.put("url",site.url);row.put("name",site.name);
            row.put("enabled",site.enabled);
            array.put(new JSONObject(row));
        }
        return array;
    }
    static long date(String raw,ZoneId zone){
        String value=raw.trim();
        if(value.isEmpty())return 0;
        try{return OffsetDateTime.parse(value).toInstant().toEpochMilli();}catch(DateTimeException ignored){}
        try{return LocalDateTime.parse(value).atZone(zone).toInstant().toEpochMilli();}catch(DateTimeException ignored){}
        try{return ZonedDateTime.parse(value,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();}catch(DateTimeException ignored){}
        java.util.regex.Matcher match=DATE.matcher(value);
        if(!match.find())return 0;
        try{
            if(match.group(1).length()!=4 && match.group(3).length()!=4)return 0;
            int first=Integer.parseInt(match.group(1)),month=Integer.parseInt(match.group(2)),last=Integer.parseInt(match.group(3));
            LocalDate day=match.group(1).length()==4 ? LocalDate.of(first,month,last) : LocalDate.of(last,month,first);
            return day.atStartOfDay(zone).toInstant().toEpochMilli();
        }catch(DateTimeException ignored){return 0;}
    }
    private static final java.util.regex.Pattern DATE=java.util.regex.Pattern.compile(
            "(?<![0-9])([0-9]{4}|[0-9]{1,2})[-./]([0-9]{1,2})[-./]([0-9]{4}|[0-9]{1,2})(?![0-9])");
    private static String field(Element group,String selector){
        Element e=group.selectFirst(selector);
        if(e==null)return "";
        for(String attr:new String[]{"content","datetime","data-date","data-published","data-discovered","data-modified"})
            if(!e.attr(attr).isEmpty())return e.attr(attr).trim();
        return e.text().trim();
    }
    private static long publicationDate(Element group,ZoneId zone){
        String[] selectors=group instanceof Document?new String[]{
            "head meta[property=article:published_time],head meta[itemprop=datePublished],head meta[name=date]",
            "head meta[property=article:modified_time],head meta[itemprop=dateModified]"
        }:new String[]{
            "[itemprop=datePublished],[itemprop=uploadDate],pubDate,.published,[data-published]",
            "time,.date,.post-date,[data-date]","[data-discovered],.discovery-date",
            "[itemprop=dateModified],[data-modified],.updated"
        };
        for(String selector:selectors){
            long timestamp=date(field(group,selector),zone);
            if(timestamp>0)return timestamp;
        }
        if(!(group instanceof Document))return date(group.ownText(),zone);
        return 0;
    }

    static final class Page {
        final List<Song> tracks;
        final Set<String> pages=new LinkedHashSet<>(),posts=new LinkedHashSet<>();
        Page(List<Song> tracks){this.tracks=tracks;}
    }

    private static boolean hasRelation(Element link,String expected){
        String relations=link.attr("rel");
        if(relations.isEmpty())return false;
        for(String token:relations.split("\\s+"))if(expected.equalsIgnoreCase(token))return true;
        return false;
    }

    Page parsePage(String address,String html,ZoneId zone,boolean follow){
        Document page=Jsoup.parse(html,address);
        Page result=new Page(audio(page,zone));
        if(follow)for(Element link:page.select("a[href],link[rel][href]")){
            boolean next=hasRelation(link,"next");
            if(!next&&link.normalName().equals("link"))continue;
            if(SourceRepository.explicitVideo(link.absUrl("href"),link.attr("type")) || link.closest("video")!=null)continue;
            String target;
            try{target=new PersonalSite(link.absUrl("href"),true).url;}
            catch(UserMessage.Input invalid){continue;}
            if(!host.equalsIgnoreCase(URI.create(target).getHost())||address.equals(target)
                    ||SourceRepository.isAudio(target,"")||CompressedFile.is(target,""))continue;
            if(next||link.is(".next,.next-page,.page-numbers,.older-posts")||
                    link.closest(".pagination,nav[aria-label*=pagination],nav[aria-label*=עמודים],.pager")!=null)
                result.pages.add(target);
            else if(hasRelation(link,"bookmark")||link.is("[itemprop=url],.song-link,.track-link,.entry-title a")||
                    link.closest("article h1,article h2,article h3,.song-title,.post-title,.entry-title,[itemtype$=MusicRecording]")!=null)
                result.posts.add(target);
        }
        return result;
    }
    List<Song> audio(String html,ZoneId zone){
        return audio(Jsoup.parse(html,url),zone);
    }
    private List<Song> audio(Document page,ZoneId zone){
        boolean singlePlayer=page.select("audio").size()==1;
        boolean singlePost=page.select("article").size()==1;
        Map<String,Song> found=new LinkedHashMap<>();
        for(Element link:page.select("audio[src],audio source[src],a[href],meta[property=og:audio][content],enclosure[url],meta[itemprop=contentUrl][content]")){
            String attr=link.hasAttr("url")?"url":link.hasAttr("src")?"src":link.hasAttr("href")?"href":"content";
            String address=link.absUrl(attr);
            if(address.isEmpty())continue;
            String mime=link.attr("type").split(";",2)[0].trim().toLowerCase(Locale.ROOT);
            String target;
            if(SourceRepository.explicitVideo(address,mime)||link.closest("video")!=null)continue;
            try{target=new PersonalSite(address,true).url;}
            catch(UserMessage.Input invalid){continue;}
            String name=URI.create(target).getPath();
            name=name.substring(name.lastIndexOf('/')+1);
            if(("meta".equals(link.tagName()) && !"og:audio".equals(link.attr("property")) && !SourceRepository.isAudio(name,mime)))continue;
            if(!SourceRepository.isAudio(name,mime)&&!("audio".equals(link.tagName())||
                    "source".equals(link.tagName())||"meta".equals(link.tagName())))continue;
            if(SourceRepository.explicitVideo(name,mime)||CompressedFile.is(name,mime))continue;
            Element group=link.closest("article,li,tr,item,.track,.song,[itemtype$=MusicRecording]");
            if(group==null)group=page;
            String title=link.attr("title").trim();
            if(title.isEmpty())title=link.attr("aria-label").trim();
            Element heading=group==page?null:group.selectFirst("h1,h2,h3,[itemprop=name]");
            if(title.isEmpty()&&group!=page)title=field(group,"[itemprop=name],.track-title,.song-title,title");
            if(title.isEmpty()&&heading!=null&&group!=page)title=heading.text();
            if(title.isEmpty()&&group==page&&singlePlayer)title=field(page,"head meta[property=og:title],h1");
            if(title.isEmpty()&&link.tagName().equals("a")&&!link.text().matches("(?iu)(download|play|listen|הורדה|להורדה|השמעה|להאזנה)"))title=link.text();
            if(title.isEmpty()&&!name.isEmpty())title=name.replaceFirst("(?i)\\.(mp3|m4a|aac|flac|ogg|opus|wav)$","");
            if(title.isEmpty())title=page.title();
            if(title.isEmpty()||title.length()>512)continue;
            Song song=new Song();
            song.source=id;
            song.id="web:"+SourceRepository.shortHash(id+"\n"+target);
            song.url=target;
            song.fileName=name;
            song.mime=mime.startsWith("audio/")?mime:"";
            song.title=song.sourceTitle=title;
            if(group!=page){
                song.artist=field(group,"[itemprop=byArtist],.artist,.performer");
                song.album=field(group,"[itemprop=inAlbum],.album-title");
                String duration=field(group,"[itemprop=duration],.duration");
                try{
                    if(duration.startsWith("PT"))song.durationMs=Duration.parse(duration).toMillis();
                    else if(duration.matches("[0-9]{1,3}:[0-5][0-9]")){
                        String[] parts=duration.split(":");
                        song.durationMs=(60000L*Long.parseLong(parts[0]))+1000L*Long.parseLong(parts[1]);
                    }
                }catch(DateTimeException|ArithmeticException ignored){}
            }
            if(link.tagName().equals("enclosure")&&link.attr("length").matches("[0-9]{1,12}"))
                song.size=Long.parseLong(link.attr("length"));
            song.date=publicationDate(group,zone);
            if(song.date==0 && group!=page && (singlePlayer || singlePost))
                song.date=publicationDate(page,zone);
            if(song.date>0)song.dateKind="source-published";
            found.putIfAbsent(target,song);
            if(found.size()>=5000)throw new UserMessage.Input(AppText.personal_site_large);
        }
        return new ArrayList<>(found.values());
    }
}
