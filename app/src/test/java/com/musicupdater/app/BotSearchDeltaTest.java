package com.musicupdater.app;
import org.json.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class BotSearchDeltaTest {
    static final String HASH="0123456789abcdef0123456789abcdef";
    private JSONObject index() throws Exception {
        JSONObject obj=new JSONObject("{'revision':'r1','artists':[['Singer']],'albums':['Singles','Month'],'months':[['Month']]}");
        JSONArray rows=new JSONArray();
        for(int i=1;i<=3;i++)rows.put(new JSONArray().put(""+i).put("Song").put(i%2).put(0).put(0).put(HASH));
        return obj.put("songs",rows);
    }
    private JSONObject saved() throws Exception {
        return new JSONObject().put("title","Song").put("artist","Singer").put("botIdentity",HASH);
    }
    @Test public void exactHitsNeedNoSongParsingAndNewIdsRemain() throws Exception {
        BotSearchDelta d=new BotSearchDelta(index(),()->false);
        d.check("s:2",saved());
        d.check("s:1",saved().put("archiveMonthLabel","Month"));
        assertEquals(1,d.size());
        JSONArray row=d.rows().iterator().next();
        assertEquals("3",d.item(row).getString("serial"));
        assertTrue(d.dated(row));
        assertEquals(HASH,d.item(row).getString("botIdentity"));
    }
    @Test public void changedOrUnverifiedInputsStayInTheLivePass() throws Exception {
        for(String key:new String[]{"artist","title","album","botIdentity","archiveMonthLabel"}){
            BotSearchDelta d=new BotSearchDelta(index(),()->false);
            d.check("s:2",saved().put(key,"changed"));
            assertEquals(key,3,d.size());
        }
    }
    @Test public void priorityAndResponseValidation() throws Exception {
        BotSearchDelta d=new BotSearchDelta(index(),()->false);
        java.util.Iterator<JSONArray> entries=d.rows().iterator();
        assertEquals("3",entries.next().getString(0));
        assertEquals("1",entries.next().getString(0));
        assertEquals("2",entries.next().getString(0));
        byte[] digest={1,2};
        d.rememberDigest(digest);
        digest[0]=3;
        assertFalse(d.unchanged(digest));
        assertTrue(d.unchanged(new byte[]{1,2}));
    }
    @Test public void rejectDuplicateSerialsAndHonorCancellation() throws Exception {
        JSONObject input=index();
        input.getJSONArray("songs").put(input.getJSONArray("songs").getJSONArray(0));
        assertThrows(IllegalArgumentException.class,()->new BotSearchDelta(input,()->false));
        assertThrows(java.io.InterruptedIOException.class,()->new BotSearchDelta(index(),()->true));
    }
}
