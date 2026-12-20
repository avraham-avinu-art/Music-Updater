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
        DownloadEngine engine=new DownloadEngine(ctx,store,settings,()->false,false);
        File file=engine.download(s,(read,length)->{});
        try {
            assertTrue(file.length()>0);
            AudioContent.validate(file);
            AudioHasher.Hashes hashes=AudioHasher.hash(file,()->false);
            assertEquals(file.length(),hashes.size);
            android.util.Log.i("MusicUpdaterQA","SHIRBOT_MEDIA bytes="+file.length()+" validated="+hashes.mime);
        }finally{file.delete();}
    }
}
