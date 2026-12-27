package com.musicupdater.app;

import android.content.Context;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import org.junit.Test;
import static org.junit.Assert.*;

/** Opt-in diagnostic. The normal offline suite never depends on a provider. */
public final class BotMediaInstrumentedTest {
    @Test public void currentProviderFile() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        App.prepareData(ctx);
        Store store=Store.get(ctx);
        AppSettings settings=new AppSettings();settings.manualNetwork=true;
        String json=NetClient.getText("https://shir-bot.ze-kal.top/assets/data/search-index.json",
                java.util.Collections.emptyMap(),8*1024*1024,()->false);
        org.json.JSONArray rows=new org.json.JSONObject(json).getJSONArray("songs");
        java.util.TreeMap<Long,Song> latest=new java.util.TreeMap<>();
        for(int i=0;i<rows.length();i++){
            org.json.JSONArray row=rows.optJSONArray(i);
            if(row==null || !row.optString(0).matches("[0-9]{1,12}"))continue;
            long serial=Long.parseLong(row.getString(0));
            if(latest.size()==10 && serial<=latest.firstKey())continue;
            Song item=SourceRepository.botSong(new org.json.JSONObject().put("serial",row.getString(0))
                    .put("name",row.optString(1)).put("botIdentity",row.optString(5)));
            if(item==null)continue;
            latest.put(serial,item);
            if(latest.size()>10)latest.pollFirstEntry();
        }
        assertEquals(10,latest.size());
        java.util.List<String> failures=new java.util.ArrayList<>();
        for(Song item:latest.descendingMap().values()){
            try{verify(ctx,store,settings,item);}
            catch(Exception | AssertionError failure){
                android.util.Log.e("MusicUpdaterQA","SHIRBOT_FAILURE "+item.id+" "+failure.getClass().getSimpleName());
                failures.add(item.id+" "+failure.getClass().getSimpleName()+" "+failure.getMessage());
                if(failure instanceof NetClient.HttpFailure && ((NetClient.HttpFailure)failure).status==429)break;
            }
        }
        assertTrue(failures.toString(),failures.isEmpty());
    }

    private void verify(Context ctx,Store store,AppSettings settings,Song s) throws Exception {
        settings.treeUri=android.net.Uri.fromFile(ManagedMusicDirectory.create(ctx)).toString();
        settings.folderMode="none";
        store.merge(java.util.Collections.singletonList(s));
        DownloadEngine engine=new DownloadEngine(ctx,store,settings,()->false,false);
        File file=engine.download(s,(read,length)->{});
        try {
            assertTrue(file.length()>0);
            AudioContent.validate(file);
            AudioHasher.Hashes hashes=AudioHasher.hash(file,()->false);
            assertEquals(file.length(),hashes.size);
            String uri=new Storage(ctx,store,settings,true).save(file,s,hashes,()->false);
            File saved=ManagedMusicDirectory.requireFile(ctx,android.net.Uri.parse(uri),false);
            try{
                assertEquals(hashes.size,saved.length());
                assertEquals(hashes.fullSha256,AudioHasher.hash(saved,()->false).fullSha256);
                android.util.Log.i("MusicUpdaterQA","SHIRBOT_MEDIA "+s.id+" bytes="+saved.length()+" validated="+hashes.mime+" saved=true");
            }finally{saved.delete();}
        }finally{file.delete();}
    }
}
