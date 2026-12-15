package com.musicupdater.app;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.json.JSONObject;

/** Use the production archive parser and transfer route. Metadata only;
 * exactly one later media request is performed by the bounded host verifier. */
public final class SelectLiveBotDownload {
    private static final String HOST="shir-bot.ze-kal.top";
    private static String fetch(String address) throws Exception {
        URI u=URI.create(address);Set<URI> seen=new HashSet<>();
        for(int hop=0;hop<=5;hop++){
            if(!"https".equals(u.getScheme())||!HOST.equals(u.getHost())||u.getUserInfo()!=null
                    ||(u.getPort()!=-1&&u.getPort()!=443)||!seen.add(u))
                throw new IOException("Invalid ShirBot archive origin or redirect");
            HttpURLConnection c=(HttpURLConnection)u.toURL().openConnection();
            c.setInstanceFollowRedirects(false);c.setConnectTimeout(12000);c.setReadTimeout(25000);
            c.setRequestProperty("User-Agent","MusicUpdater-Catalog/1.0 (public metadata verification)");
            c.setRequestProperty("Accept","application/json,text/html;q=0.9");
            c.setRequestProperty("Accept-Encoding","identity");
            try {
                int status=c.getResponseCode();
                if(c.getHeaderField("Retry-After")!=null||status==403||status==429)
                    throw new IOException("ShirBot metadata unavailable, respect provider restriction: HTTP "+status);
                if(status==301||status==302||status==303||status==307||status==308){
                    String location=c.getHeaderField("Location");
                    if(location==null||location.isEmpty())throw new IOException("Missing archive redirect");
                    u=u.resolve(location);continue;
                }
                if(status!=200)throw new IOException("ShirBot archive HTTP "+status);
                try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                    byte[] buffer=new byte[16384];int n;
                    while((n=in.read(buffer))!=-1){if(out.size()+n>6*1024*1024)throw new IOException("Oversized archive");out.write(buffer,0,n);}
                    return new String(out.toByteArray(),StandardCharsets.UTF_8);
                }
            }finally{c.disconnect();}
        }
        throw new IOException("Too many metadata redirects");
    }
    private static long[] bounds(int year,int month){
        com.ibm.icu.util.HebrewCalendar c=new com.ibm.icu.util.HebrewCalendar(
            com.ibm.icu.util.TimeZone.getTimeZone("Asia/Jerusalem"),Locale.ROOT);
        c.clear();c.setLenient(false);c.set(year,month,1);
        long start=c.getTimeInMillis();c.add(com.ibm.icu.util.Calendar.MONTH,1);
        return new long[]{start,c.getTimeInMillis()-1};
    }
    public static void main(String[] args)throws Exception {
        List<BotArchive.Month> months=BotArchive.parseIndex(fetch(BotArchive.INDEX_URL),SelectLiveBotDownload::bounds);
        BotArchive.Month month=months.get(0);
        Thread.sleep(1000);
        List<Song> songs=BotArchive.parseSongs(fetch(month.url),month);
        Song selected=null;
        for(Song song:songs){
            if(CompressedFile.is(song)||song.size>64L*1024*1024||!song.id.matches("s:[0-9]{1,20}"))continue;
            if(!song.resourceKey.isEmpty()&&!song.resourceKey.matches("[A-Za-z0-9_-]{1,200}"))continue;
            selected=song;break;
        }
        if(selected==null)throw new IOException("No eligible audio record in production-parsed latest month");
        String address=SourceRepository.transferAddress(selected);
        if(!selected.driveId.equals(SourceRepository.driveFileId(address)))throw new IOException("Transfer identity mismatch");
        JSONObject evidence=new JSONObject().put("sourceSha",System.getenv("GITHUB_SHA"))
            .put("month",month.id).put("parsedRows",songs.size()).put("serial",selected.id.substring(2))
            .put("driveId",selected.driveId).put("resourceKey",selected.resourceKey).put("address",address);
        // Android's javac boot classpath does not expose Files.writeString,
        // even though Gradle itself runs on JDK 17. Use the supported API.
        if(args.length!=1)throw new IllegalArgumentException("Expected output manifest path");
        Path output=Paths.get(args[0]).toAbsolutePath();
        Files.createDirectories(output.getParent());
        Files.write(output,evidence.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("SHIRBOT_PRODUCTION_SELECTION month="+month.id+" rows="+songs.size()+" serial="+selected.id);
    }
}
