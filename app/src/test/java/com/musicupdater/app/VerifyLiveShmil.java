package com.musicupdater.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.Instant;
import org.json.JSONArray;
import org.json.JSONObject;

/** Compare the server's published catalog with the production decoder.
 * Do not fetch audio or change the source's download routes. */
final class VerifyLiveShmil {
    static JSONObject verify() throws Exception {
        HttpURLConnection c=(HttpURLConnection)new URL(MusicShmil.URL).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);c.setReadTimeout(25000);
        c.setRequestProperty("User-Agent","Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 MusicUpdater/1.0");
        String html;
        try{
            if(c.getResponseCode()!=200)throw new java.io.IOException("MusicShmil HTTP "+c.getResponseCode());
            try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] buf=new byte[16384];int n;
                while((n=in.read(buf))!=-1){if(out.size()+n>6*1024*1024)throw new java.io.IOException("Oversized Shmil page");out.write(buf,0,n);}
                html=new String(out.toByteArray(),StandardCharsets.UTF_8);
            }
        }finally{c.disconnect();}
        JSONArray rows=MusicShmil.parseCatalog(html,()->false);
        ZoneId zone=ZoneId.of("Asia/Jerusalem");
        int audio=0,dates=0,sizes=0,declared=0,durations=0;
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.getJSONObject(i);
            Song song=MusicShmil.song(row,zone);
            if(song==null)continue; // non-audio records are intentionally excluded
            audio++;
            String label=row.optString("file_size","");
            long size=CatalogAnalysis.publishedSize(label);
            if(size>0){
                declared++;
                if(song.size<=0&&song.sizeEstimate!=size)
                    throw new AssertionError("Published Shmil file size not retained: "+song.id);
            }
            if(song.catalogSize()>0)sizes++;
            String created=row.optString("created_at","").trim();
            String date=created.isEmpty()?row.optString("update_date","").trim():created;
            if(date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}(?: [0-9]{2}:[0-9]{2}:[0-9]{2})?")){
                LocalDate expected=LocalDate.parse(date.substring(0,10));
                if(song.date<=0||!Instant.ofEpochMilli(song.date).atZone(zone).toLocalDate().equals(expected))
                    throw new AssertionError("Published Shmil upload date not retained: "+song.id);
            }
            if(song.date>0)dates++;
            if(song.durationMs>0)durations++;
        }
        JSONObject result=new JSONObject().put("rows",rows.length()).put("audioRows",audio)
                .put("publishedSizeRows",declared).put("retainedSizeRows",sizes)
                .put("datedRows",dates).put("durationRows",durations);
        System.out.println("LIVE_SHMIL "+result);
        if(audio<=0||declared<=0||dates<=0)throw new AssertionError("Missing published Shmil catalog fields");
        return result;
    }
}
