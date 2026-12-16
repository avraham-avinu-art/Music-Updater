package com.musicupdater.app;

import org.junit.Test;
import java.util.concurrent.CancellationException;
import static org.junit.Assert.*;

public class SearchUpgradeTest {
    @Test public void abandonedPageDoesNotCancelNextRead() {
        PageRead.begin(()->true);
        try {PageRead.checkpoint();fail();}
        catch(CancellationException expected){}
        finally {PageRead.end();}
        PageRead.checkpoint();
    }
    @Test public void modifiedDayRequiresSameBindingAndMonth(){
        Song saved=month(),observed=month();
        observed.botIdentity="different";
        assertFalse(saved.applyModifiedDay(observed,15,20));
        observed.botIdentity=saved.botIdentity;
        assertFalse(saved.applyModifiedDay(observed,21,30));
        assertFalse(saved.applyModifiedDay(observed,18,17));
        assertTrue(saved.applyModifiedDay(observed,15,20));
        assertEquals(15,saved.date);
        assertEquals(0,saved.dateEnd);
        assertFalse(saved.applyModifiedDay(observed,16,20));
    }
    private Song month(){
        Song s=new Song();s.source="bot";s.botIdentity="original";s.dateKind="archive-month";s.date=10;s.dateEnd=20;return s;
    }
}
