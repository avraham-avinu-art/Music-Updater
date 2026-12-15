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
    private static final long MAX_SAMPLE=64L*1024*1024;
    private static final int MAX_PREVIEW_REQUESTS=4;
    interface Preview { long size(Song song) throws Exception; }
    static final class Selection {
        final Song song; final long bytes;
        Selection(Song song,long bytes){this.song=song;this.bytes=bytes;}
    }
    // Zero means an explicitly unavailable or unsuitable individual file,
    // not a provider denial or unrecognized page. All other errors stop selection.
    static Selection select(List<Song> songs,Preview preview) throws Exception {
        int checked=0;
        for(Song song:songs){
            if(CompressedFile.is(song)||song.size>MAX_SAMPLE||!song.id.matches("s:[0-9]{1,20}"))continue;
            if(!song.resourceKey.isEmpty()&&!song.resourceKey.matches("[A-Za-z0-9_-]{1,200}"))continue;
            if(checked>=MAX_PREVIEW_REQUESTS)break;
            checked++;
            long size=preview.size(song);
            if(size>0&&size<=MAX_SAMPLE)return new Selection(song,size);
            System.out.println("PUBLIC_SAMPLE_INELIGIBLE serial="+song.id+" preview_bytes="+size);
        }
        throw new IOException("No verified public audio preview within "+MAX_PREVIEW_REQUESTS+" metadata requests");
    }
    // Reuse the production identity-checked byte parser; require audio, not
    // just a recognized archive. An unfamiliar 200 HTML page is not proof of
    // access and must not trigger requests for more files.
    static long verifiedAudioSize(String html,String id)throws IOException {
        java.util.regex.Matcher marker=java.util.regex.Pattern.compile("\\bitemJson:\\s*(?=\\[)").matcher(html);
        if(!marker.find())throw new IOException("Missing public Drive preview identity");
        try{
            org.json.JSONArray item=(org.json.JSONArray)new org.json.JSONTokener(html.substring(marker.end())).nextValue();
            org.json.JSONArray ids=item.getJSONArray(34).getJSONArray(2);
            if(ids.length()!=1||!id.equals(ids.optString(0)))throw new IOException("Public Drive preview identity mismatch");
            if(!SourceRepository.isAudio(item.optString(1),item.optString(11))||CompressedFile.is(item.optString(1),item.optString(11))){
                System.out.println("PUBLIC_PREVIEW_NOT_AUDIO");return 0;
            }
            long size=NetClient.publicDrivePreviewSize(html,id);
            if(size<=0)throw new IOException("Public Drive preview has no verified exact size");
            return size;
        }catch(IOException invalid){throw invalid;}catch(Exception invalid){throw new IOException("Unrecognized public Drive preview",invalid);}
    }
    private static long preview(Song song)throws Exception {
        String address=SourceRepository.driveViewer(SourceRepository.transferAddress(song));
        URI uri=URI.create(address);
        if(!"https".equals(uri.getScheme())||!"drive.google.com".equals(uri.getHost())
                ||uri.getUserInfo()!=null||uri.getPort()!=-1||!song.driveId.equals(SourceRepository.driveFileId(address)))
            throw new IOException("Invalid public preview address");
        Thread.sleep(1000);
        HttpURLConnection c=(HttpURLConnection)uri.toURL().openConnection();
        c.setInstanceFollowRedirects(false);c.setConnectTimeout(8000);c.setReadTimeout(10000);
        c.setRequestProperty("User-Agent","MusicUpdater-CatalogMetadata/1.0");
        c.setRequestProperty("Accept","text/html");c.setRequestProperty("Accept-Encoding","identity");
        try{
            int status=c.getResponseCode();
            System.out.println("PUBLIC_PREVIEW serial="+song.id+" status="+status);
            if(c.getHeaderField("Retry-After")!=null||status==401||status==403||status==429)
                throw new IOException("Drive metadata restriction; no further sample or media request: HTTP "+status);
            // This status alone does not tell us whether the file was deleted
            // or is private. Do not attempt a download for that identity.
            if(status==404||status==410)return 0;
            if(status!=200||c.getContentType()==null||!c.getContentType().toLowerCase(Locale.ROOT).startsWith("text/html"))
                throw new IOException("Unexpected public Drive preview: HTTP "+status);
            if(c.getContentLengthLong()>512*1024)throw new IOException("Oversized public Drive preview");
            try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] buffer=new byte[8192];int n;
                while((n=in.read(buffer))!=-1){
                    if(out.size()+n>512*1024)throw new IOException("Oversized public Drive preview");
                    out.write(buffer,0,n);
                }
                return verifiedAudioSize(new String(out.toByteArray(),StandardCharsets.UTF_8),song.driveId);
            }
        }finally{c.disconnect();}
    }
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
        // Select an independently confirmed public audio file before ANY media
        // request. An HTTP 404 on a previous media request is not proof that
        // a different catalog file is inaccessible. No sample switching is
        // allowed after the single subsequent media request.
        Selection choice=select(songs,SelectLiveBotDownload::preview);
        Song selected=choice.song;
        String address=SourceRepository.transferAddress(selected);
        if(!selected.driveId.equals(SourceRepository.driveFileId(address)))throw new IOException("Transfer identity mismatch");
        JSONObject evidence=new JSONObject().put("sourceSha",System.getenv("GITHUB_SHA"))
            .put("month",month.id).put("parsedRows",songs.size()).put("serial",selected.id.substring(2))
            .put("driveId",selected.driveId).put("resourceKey",selected.resourceKey).put("address",address)
            .put("previewBytes",choice.bytes);
        // Android's javac boot classpath does not expose Files.writeString,
        // even though Gradle itself runs on JDK 17. Use the supported API.
        if(args.length!=1)throw new IllegalArgumentException("Expected output manifest path");
        Path output=Paths.get(args[0]).toAbsolutePath();
        Files.createDirectories(output.getParent());
        Files.write(output,evidence.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("SHIRBOT_PRODUCTION_SELECTION month="+month.id+" rows="+songs.size()+" serial="+selected.id);
        System.out.println("PUBLIC_PREVIEW_VERIFIED serial="+selected.id+" bytes="+choice.bytes);
    }
}
