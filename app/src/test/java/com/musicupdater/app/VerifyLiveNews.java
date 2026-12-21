package com.musicupdater.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real public blog and file metadata acceptance. No audio downloads. */
final class VerifyLiveNews {
    private static final String BASE="https://newsmusic.blogspot.com/";
    private static URL checked(URL url) throws java.io.IOException {
        if(!"https".equalsIgnoreCase(url.getProtocol())||!"newsmusic.blogspot.com".equalsIgnoreCase(url.getHost())
                ||url.getUserInfo()!=null||(url.getPort()!=-1&&url.getPort()!=443))
            throw new java.io.IOException("NewsMusic redirected outside its approved HTTPS origin: "+url.getHost());
        return url;
    }
    static URL redirect(URL current,String location) throws java.io.IOException {
        if(location==null||location.trim().isEmpty())throw new java.io.IOException("Missing NewsMusic redirect location");
        return checked(new URL(current,location));
    }
    private static List<Song> fetchPosts(String address) throws Exception {
        URL url=checked(new URL(address));
        for(int hop=0;hop<=8;hop++){
            HttpURLConnection c=(HttpURLConnection)url.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);c.setReadTimeout(25000);
            c.setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 MusicUpdater/1.0");
            c.setRequestProperty("Accept-Encoding","identity");
            try{
                int code=c.getResponseCode();
                if(code==301||code==302||code==303||code==307||code==308){
                    URL next=redirect(url,c.getHeaderField("Location"));
                    System.out.println("LIVE_NEWS_REDIRECT "+code+" "+url.getPath()+" -> "+next.getPath());
                    if(hop==8||next.equals(url))throw new java.io.IOException("NewsMusic redirect loop");
                    url=next;continue;
                }
                if(code!=200)throw new java.io.IOException("NewsMusic HTTP "+code);
                try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                    byte[] buffer=new byte[16384];int n;
                    while((n=in.read(buffer))!=-1){if(out.size()+n>6*1024*1024)throw new java.io.IOException("Oversized blog");out.write(buffer,0,n);}
                    List<Song> songs=SourceRepository.parseNews(new String(out.toByteArray(),StandardCharsets.UTF_8),url.toExternalForm());
                    if(songs.isEmpty())throw new java.io.IOException("No production-parser audio rows on NewsMusic page");
                    return songs;
                }
            }finally{c.disconnect();}
        }
        throw new java.io.IOException("NewsMusic redirect limit");
    }
    static JSONObject verify() throws Exception{
        // Try only the site's ordinary public page variants. Never treat a
        // consent page, off-origin redirect or cached catalog as live evidence.
        java.time.YearMonth month=java.time.YearMonth.now(java.time.ZoneId.of("Asia/Jerusalem"));
        String monthly=BASE+month.getYear()+"/"+String.format(java.util.Locale.ROOT,"%02d",month.getMonthValue())+"/";
        List<Song> songs=null;String acceptedPage=null;java.io.IOException last=null;
        try{
            List<Song> article=RefreshHistoricalCatalog.latestNewsArticle();
            if(!article.isEmpty()){songs=article;acceptedPage=BASE+"feeds/posts/default";}
        }catch(java.io.IOException unavailable){
            if(unavailable.getMessage().startsWith("HTTP "))throw unavailable;
            last=unavailable;
        }
        if(songs==null)for(String candidate:new String[]{monthly,BASE}){
            try{songs=fetchPosts(candidate);acceptedPage=candidate;break;}
            catch(java.io.IOException unavailable){last=unavailable;System.out.println("LIVE_NEWS_PAGE_UNAVAILABLE "+candidate+" "+unavailable.getMessage());}
        }
        if(songs==null)throw new java.io.IOException("No verified live NewsMusic page",last);
        long[] available={3L*1024*1024};
        JSONArray evidence=new JSONArray();
        int attempts=0,measured=0;
        NetClient.setBudget(new NetClient.Budget(){
            public int reserve(int requested){int n=(int)Math.max(0,Math.min(available[0],requested));available[0]-=n;return n;}
            public void refund(int unused){available[0]+=unused;}
        });
        try{
            for(Song song:songs){
                if(attempts>=5)break;
                if(CompressedFile.is(song)||ArchivePublishedMetadata.address(song.url)==null)continue;
                attempts++;
                NetClient.SizeProbeScope scope=new NetClient.SizeProbeScope();
                try{
                    NetClient.HeaderDetails data=NetClient.probeArchivePublishedDetails(song.url,()->false,scope,4000);
                    evidence.put(new JSONObject().put("id",song.id).put("size",data.size).put("durationMs",data.duration));
                    if(data.size>0&&data.duration>0)measured++;
                }catch(java.io.IOException unavailable){evidence.put(new JSONObject().put("id",song.id).put("error",unavailable.getClass().getSimpleName()));}
                finally{scope.close();}
            }
        }finally{NetClient.setBudget(null);}
        JSONObject result=new JSONObject().put("page",acceptedPage).put("rows",songs.size()).put("attempts",attempts).put("measured",measured)
                .put("metadataBytesRead",3L*1024*1024-available[0]).put("files",evidence);
        System.out.println("LIVE_NEWS "+result);
        if(measured<=0)throw new AssertionError("No current NewsMusic exact published file metadata recovered");
        return result;
    }
}
