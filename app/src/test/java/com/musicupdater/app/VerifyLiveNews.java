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
    static JSONObject verify() throws Exception{
        String base="https://newsmusic.blogspot.com/";
        HttpURLConnection c=(HttpURLConnection)new URL(base).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);c.setReadTimeout(25000);
        c.setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 MusicUpdater/1.0");
        String html;
        try{
            if(c.getResponseCode()!=200)throw new java.io.IOException("NewsMusic HTTP "+c.getResponseCode());
            try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] buffer=new byte[16384];int n;
                while((n=in.read(buffer))!=-1){if(out.size()+n>6*1024*1024)throw new java.io.IOException("Oversized blog");out.write(buffer,0,n);}
                html=new String(out.toByteArray(),StandardCharsets.UTF_8);
            }
        }finally{c.disconnect();}
        List<Song> songs=SourceRepository.parseNews(html,base);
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
        JSONObject result=new JSONObject().put("rows",songs.size()).put("attempts",attempts).put("measured",measured)
                .put("metadataBytesRead",3L*1024*1024-available[0]).put("files",evidence);
        System.out.println("LIVE_NEWS "+result);
        if(measured<=0)throw new AssertionError("No current NewsMusic exact published file metadata recovered");
        return result;
    }
}
