package com.musicupdater.app;
import org.junit.Test;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

public class SearchTransferTest {
    @Test public void networkIdleTimesAreLocalToOneRequest() {
        AtomicLong nanos=new AtomicLong();AtomicBoolean stop=new AtomicBoolean();
        SourceRepository.TransferProgress first=new SourceRepository.TransferProgress(stop::get,nanos::get);
        nanos.addAndGet(24_000_000_000L);assertFalse(first.getAsBoolean());
        first.receivedBytes();nanos.addAndGet(11_000_000_000L);assertFalse(first.getAsBoolean());
        first.receivedBytes();nanos.addAndGet(12_000_000_000L);assertTrue(first.getAsBoolean());
        nanos.addAndGet(60_000_000_000L);
        SourceRepository.TransferProgress next=new SourceRepository.TransferProgress(stop::get,nanos::get);
        assertFalse(next.getAsBoolean());
        stop.set(true);assertTrue(next.getAsBoolean());
    }
}
