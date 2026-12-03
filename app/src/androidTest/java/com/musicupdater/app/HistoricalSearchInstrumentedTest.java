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
        for (int i = 0; i < 2; i++) {
            SourceRepository.Result result = repository.search(key);
            Set<String> ids = new HashSet<>(), sources = new HashSet<>();
            for (Song song : result.songs) {
                assertTrue(ids.add(song.id));
                sources.add(song.source);
            }
            assertEquals(4, sources.size());
            for (int j=0; j<result.statuses.length(); j++) {
                JSONObject status=result.statuses.getJSONObject(j);
                if (!"drive".equals(status.getString("id")))
                    assertEquals(status.toString(),"ok",status.getString("status"));
            }
            assertTrue(ids.size() >= 300);
            if (before != null) assertEquals(before, ids);
            before = ids;
        }
    }
}
