package com.musicupdater.app;

import android.content.Context;
import android.database.Cursor;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.*;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class PersonalEditionInstrumentedTest {
    @Test public void noBuiltInMusicIsIndexed() throws Exception {
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        if(!BuildConfig.PERSONAL_EDITION){
            assertEquals("com.musicupdater.app",context.getPackageName());
            return;
        }
        assertEquals("com.musicupdater.app.personal",context.getPackageName());
        for(String asset:context.getAssets().list(""))assertFalse(asset.startsWith("catalog-"));
        AppSettings preferences=AppSettings.load(context);
        preferences.apply(new JSONObject().put("sourceNews",true).put("sourceBot",true));
        assertFalse(preferences.sourceEnabled("news"));
        assertFalse(preferences.sourceEnabled("bot"));
        assertEquals(Collections.singletonList("drive"),preferences.scanOrder());
        SearchArchive archive=SearchArchive.get(context);
        try(Cursor c=archive.getReadableDatabase().rawQuery("SELECT count(*) FROM items",null)){
            assertTrue(c.moveToFirst());
            assertEquals(0,c.getInt(0));
        }
    }
}
