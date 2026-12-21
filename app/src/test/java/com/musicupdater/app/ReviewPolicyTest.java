package com.musicupdater.app;
import org.junit.Test;
import org.json.JSONObject;
import static org.junit.Assert.*;
public class ReviewPolicyTest {
    @Test public void botBindingIsNotDrive() throws Exception{
        String binding="abf84f8f4c24566e6aaa9ed39cb77a62";
        Song s=Song.fromJson(new JSONObject().put("source","bot").put("id","s:123").put("driveId",binding));
        assertEquals("",s.driveId);assertEquals(binding,s.botIdentity);assertEquals(SourceRepository.botPage(s.id),s.url);
        Song direct=SourceRepository.botSong(new JSONObject().put("serial","123").put("name","שמחה").put("botIdentity",binding));
        assertNotNull(direct);assertEquals("",direct.driveId);assertEquals(binding,direct.botKey());
        assertEquals(binding,Song.fromJson(s.toJson()).botKey());
        assertTrue(SourceRepository.publicEntry(s,new JSONObject().put("123",new org.json.JSONArray().put(binding).put(binding))).startsWith("https://media.shir-bot."));
    }
    @Test public void distinguishRemoteTimeoutFromCancellation(){
        assertTrue(DownloadFailurePolicy.timedOut(new DownloadFailurePolicy.NetworkException("read",new java.net.SocketTimeoutException())));
        assertFalse(DownloadFailurePolicy.timedOut(new java.io.InterruptedIOException()));
        assertFalse(DownloadFailurePolicy.timedOut(new java.net.UnknownHostException()));
    }

    @Test public void retryOnlyUsefulResponses(){
        for(int code:new int[]{401,403,404,410,429})assertFalse(DownloadFailurePolicy.retryableResponse(new NetClient.HttpFailure(code)));
        assertTrue(DownloadFailurePolicy.retryableResponse(new NetClient.HttpFailure(502)));
        assertFalse(DownloadFailurePolicy.retryableResponse(new DownloadFailurePolicy.TechnicalException("audio_content","bad")));
        assertTrue(DownloadEngine.errorDocument(" <html>".getBytes(),7));
        assertFalse(DownloadEngine.errorDocument("ID3".getBytes(),3));
    }
}
