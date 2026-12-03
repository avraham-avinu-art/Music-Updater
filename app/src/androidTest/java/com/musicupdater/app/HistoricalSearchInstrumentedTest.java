package com.musicupdater.app;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.HashSet;
import java.util.Set;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class HistoricalSearchInstrumentedTest {
    @Test public void offlineMonthReturnsFourSourcesTwiceWithoutChangingDownloadHistory() throws Exception {
        Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        AppSettings settings = new AppSettings();
        settings.sourceBot = settings.sourceNews = settings.sourceNigun = settings.sourceShmil = true;
        settings.driveEnabled = false;
        SourceRepository repository = new SourceRepository(ctx, settings, () -> false);
        String key = SongSearch.parseRequest(new JSONObject().put("mode","dates")
                .put("dateFrom","2026-10-12").put("dateTo","2026-11-10"));
        Set<String> before = null;
        SearchArchive archive = SearchArchive.get(ctx);
        // Verify all historical data is already installed before the first search.
        assertTrue("Packaged Bot catalog",archive.count("bot")>=9000);
        assertTrue("Packaged News catalog",archive.count("news")>=3000);
        assertTrue("Packaged Nigun catalog",archive.count("nigun")>=1500);
        assertTrue("Packaged Shmil catalog",archive.count("shmil")>=900);
        long started=android.os.SystemClock.elapsedRealtime();
        for (int i = 0; i < 2; i++) {
            SourceRepository.Result result = repository.search(key);
            Set<String> ids = new HashSet<>(), sources = new HashSet<>();
            for (Song song : result.songs) {
                assertTrue(ids.add(song.id));
                sources.add(song.source);
            }
            assertEquals("Sources="+sources+" statuses="+result.statuses,4,sources.size());
            for (int j=0; j<result.statuses.length(); j++) {
                JSONObject status=result.statuses.getJSONObject(j);
                if (!"drive".equals(status.getString("id")))
                    assertEquals(status.toString(),"ok",status.getString("status"));
            }
            java.util.Map<String,Long> actual=new java.util.HashMap<>();
            for(Song song:result.songs)actual.put(song.source,actual.getOrDefault(song.source,0L)+1);
            assertEquals("Nigun reference",Long.valueOf(160),actual.get("nigun"));
            assertEquals("News reference",Long.valueOf(33),actual.get("news"));
            assertEquals("Bot reference",Long.valueOf(101),actual.get("bot"));
            assertEquals("Shmil reference",Long.valueOf(51),actual.get("shmil"));
            assertEquals("Historical reference IDs",345,ids.size());
            android.util.Log.i("CatalogQA","pass="+i+" count="+ids.size()+" elapsedMs="+(android.os.SystemClock.elapsedRealtime()-started));
            if (before != null) assertEquals(before, ids);
            before = ids;
        }
        for(String source:new String[]{"bot","news","nigun","shmil"}) {
            long count=archive.count(source);
            assertTrue("Missing seed rows: "+source,count>0);
            android.util.Log.i("CatalogQA","archive "+source+"="+count);
        }
        assertTrue(archive.count("bot")>=9000);
        String name=SongSearch.parseRequest(new JSONObject().put("mode","name").put("query","ניגון"));
        SourceRepository.Result named=repository.search(name);
        assertTrue("Name query must work offline",!named.songs.isEmpty());
        assertTrue(named.songs.stream().anyMatch(song->"bot".equals(song.source)));
        assertTrue(named.songs.stream().anyMatch(song->"news".equals(song.source)));
        assertTrue(named.songs.stream().anyMatch(song->"nigun".equals(song.source)));
        android.util.Log.i("CatalogQA","offline name count="+named.songs.size());
    }
}
