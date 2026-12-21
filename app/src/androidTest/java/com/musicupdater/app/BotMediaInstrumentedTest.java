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
        Song s=new Song();s.id="s:72832";s.source="bot";s.title="קודש";s.botIdentity="abf84f8f4c24566e6aaa9ed39cb77a62";
        s.url=SourceRepository.botPage(s.id);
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
                android.util.Log.i("MusicUpdaterQA","SHIRBOT_MEDIA bytes="+saved.length()+" validated="+hashes.mime+" saved=true");
            }finally{saved.delete();}
        }finally{file.delete();}
    }
}
