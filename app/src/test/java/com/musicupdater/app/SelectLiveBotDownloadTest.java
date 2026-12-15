package com.musicupdater.app;

import java.io.IOException;
import java.util.*;
import org.json.*;
import org.junit.Test;
import static org.junit.Assert.*;

public final class SelectLiveBotDownloadTest {
    private static Song song(int n){
        Song song=new Song();song.id="s:"+n;song.driveId="fixtureDriveId"+n;song.source="bot";
        song.title="Track "+n;song.url=SourceRepository.driveDownloadUrl(song.driveId,"");
        return song;
    }
    private static String preview(String id,String name,String mime,String bytes)throws Exception {
        JSONArray item=new JSONArray();
        item.put(1,name);item.put(11,mime);
        item.put(25,new JSONArray().put(JSONObject.NULL).put(JSONObject.NULL).put(bytes));
        item.put(34,new JSONArray().put(JSONObject.NULL).put(JSONObject.NULL).put(new JSONArray().put(id)));
        return "itemJson:"+item;
    }
    @Test public void requiresExactAudioPreviewIdentityAndSize()throws Exception {
        String id="fixtureDriveId1";
        assertEquals(123456,SelectLiveBotDownload.verifiedAudioSize(preview(id,"track.mp3","audio/mpeg","123456"),id));
        assertEquals(0,SelectLiveBotDownload.verifiedAudioSize(preview(id,"album.zip","application/zip","123456"),id));
        assertEquals(0,SelectLiveBotDownload.verifiedAudioSize(preview(id,"video.mp4","video/mp4","123456"),id));
        assertThrows(IOException.class,()->SelectLiveBotDownload.verifiedAudioSize(preview("differentFile1","track.mp3","audio/mpeg","123456"),id));
        assertThrows(IOException.class,()->SelectLiveBotDownload.verifiedAudioSize(preview(id,"track.mp3","audio/mpeg","0"),id));
        assertThrows(IOException.class,()->SelectLiveBotDownload.verifiedAudioSize("<html>Sign in</html>",id));
    }
    @Test public void selectsOnlyPublicPreviewBeforeMediaAndStopsAtFirstVerifiedFile()throws Exception {
        List<String> checked=new ArrayList<>();
        SelectLiveBotDownload.Selection result=SelectLiveBotDownload.select(Arrays.asList(song(1),song(2),song(3)),s->{
            checked.add(s.id);return s.id.equals("s:2")?123456:0;
        });
        assertEquals("s:2",result.song.id);assertEquals(123456,result.bytes);
        assertEquals(Arrays.asList("s:1","s:2"),checked);
    }
    @Test public void boundedMetadataAndImmediateStopOnRestriction()throws Exception {
        List<Song> songs=Arrays.asList(song(1),song(2),song(3),song(4),song(5));
        List<String> checked=new ArrayList<>();
        assertThrows(IOException.class,()->SelectLiveBotDownload.select(songs,s->{checked.add(s.id);return 0;}));
        assertEquals(4,checked.size());checked.clear();
        assertThrows(IOException.class,()->SelectLiveBotDownload.select(songs,s->{checked.add(s.id);throw new IOException("HTTP 403");}));
        assertEquals(Collections.singletonList("s:1"),checked);
    }
}
