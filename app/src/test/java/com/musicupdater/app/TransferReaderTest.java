package com.musicupdater.app;

import org.junit.Test;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import static org.junit.Assert.*;

public final class TransferReaderTest {
    private static final class Budget implements NetClient.Budget {
        int remaining, used, reservations, refunds, maximumOutstanding;
        Budget(int available) { remaining = available; }
        @Override public int reserve(int requested) {
            assertTrue(requested > 0 && requested <= 65536);
            reservations++; int amount = Math.min(requested, remaining); remaining -= amount; used += amount;
            maximumOutstanding = Math.max(maximumOutstanding, amount); return amount;
        }
        @Override public void refund(int unused) { assertTrue(unused > 0 && unused <= 65536); refunds++; used -= unused; remaining += unused; }
    }
    private static class Chunks extends InputStream {
        final int length, chunk; int position, calls, eof; boolean closed;
        Chunks(int length, int chunk) { this.length = length; this.chunk = chunk; }
        @Override public int read() { throw new AssertionError("Buffered reads expected"); }
        @Override public int read(byte[] bytes, int offset, int requested) throws IOException {
            calls++; if (position == length) { eof++; return -1; }
            int n = Math.min(Math.min(requested, chunk), length - position);
            for (int i = 0; i < n; i++) bytes[offset + i] = (byte)(position + i);
            position += n; return n;
        }
        @Override public void close() { closed = true; }
    }
    @Test public void oneMiBInEightKiBTlsReadsNeedsOnlySixteenDurableReservations() throws Exception {
        int size = 1024 * 1024; Chunks input = new Chunks(size, 8192); Budget budget = new Budget(size);
        byte[] buffer = new byte[65536]; int total = 0;
        try (TransferReader reader = new TransferReader(input, budget, size, "quota")) {
            int n; while ((n = reader.read(buffer, buffer.length)) >= 0) {
                for (int i = 0; i < n; i++) assertEquals((byte)(total + i), buffer[i]);
                total += n;
            }
        }
        assertEquals(size, total); assertEquals(128, input.calls); assertEquals(0, input.eof);
        assertEquals(16, budget.reservations); assertEquals(0, budget.refunds); assertEquals(size, budget.used);
        assertEquals(65536, budget.maximumOutstanding);
    }
    @Test public void unknownLengthRefundsItsFinalPartialBlockExactlyOnce() throws Exception {
        Chunks input = new Chunks(65543, 1024); Budget budget = new Budget(200000); byte[] bytes = new byte[65536];
        try (TransferReader reader = new TransferReader(input, budget, -1, "quota")) { while (reader.read(bytes, bytes.length) >= 0) { } }
        assertEquals(65543, budget.used); assertEquals(2, budget.reservations); assertEquals(1, budget.refunds); assertEquals(1, input.eof);
    }
    @Test public void failedShortReadPreservesKnownBytesAndRefundsUnconsumedRemainder() throws Exception {
        Chunks input = new Chunks(100000, 1024) {
            @Override public int read(byte[] b, int o, int n) throws IOException {
                if (position > 0) throw new IOException("network failed"); return super.read(b,o,n);
            }
        };
        Budget budget = new Budget(100000); byte[] bytes = new byte[65536];
        try (TransferReader reader = new TransferReader(input,budget,-1,"quota")) {
            assertEquals(1024,reader.read(bytes,bytes.length));
            assertThrows(IOException.class,()->reader.read(bytes,bytes.length));
        }
        assertEquals(1024,budget.used);assertEquals(1,budget.reservations);assertEquals(1,budget.refunds);
    }
    @Test public void explicitPartialInterruptedBytesRemainCharged() throws Exception {
        InputStream input = new Chunks(100000, 1024) {
            @Override public int read(byte[] b,int o,int n)throws IOException {
                InterruptedIOException error=new InterruptedIOException("interrupted after bytes");error.bytesTransferred=19;throw error;
            }
        };
        Budget budget=new Budget(100000);byte[] bytes=new byte[65536];
        try(TransferReader reader=new TransferReader(input,budget,-1,"quota")){
            assertThrows(InterruptedIOException.class,()->reader.read(bytes,bytes.length));
        }
        assertEquals(19,budget.used);assertEquals(1,budget.refunds);
    }
    @Test public void partialQuotaCannotBeReadPastEvenWhenTheStreamHasMore() throws Exception {
        Chunks input=new Chunks(100,100);Budget budget=new Budget(30);byte[] bytes=new byte[65536];
        try(TransferReader reader=new TransferReader(input,budget,100,"quota")){
            assertEquals(30,reader.read(bytes,bytes.length));
            assertThrows(TransferReader.QuotaExceededException.class,()->reader.read(bytes,bytes.length));
        }
        assertEquals(30,input.position);assertEquals(1,input.calls);assertEquals(30,budget.used);
    }
    @Test public void invalidZeroByteReadFailsAndRefundsInsteadOfSpinning() throws Exception {
        InputStream input=new Chunks(1,1){@Override public int read(byte[] b,int o,int n){return 0;}};
        Budget budget=new Budget(100);byte[] bytes=new byte[65536];
        try(TransferReader reader=new TransferReader(input,budget,-1,"quota")){
            assertThrows(IOException.class,()->reader.read(bytes,bytes.length));
        }
        assertEquals(0,budget.used);assertEquals(1,budget.refunds);
    }
    @Test public void closeIsIdempotentAndTheCallerOwnsTheStream() throws Exception {
        Chunks input=new Chunks(100,1);Budget budget=new Budget(100);byte[] bytes=new byte[65536];
        TransferReader reader=new TransferReader(input,budget,-1,"quota");assertEquals(1,reader.read(bytes,bytes.length));
        reader.close();reader.close();
        assertEquals(1,budget.used);assertEquals(1,budget.refunds);assertFalse(input.closed);
        assertThrows(IOException.class,()->reader.read(bytes,bytes.length));
        input.close();assertTrue(input.closed);
    }
}
