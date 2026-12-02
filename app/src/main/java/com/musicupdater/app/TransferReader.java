package com.musicupdater.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;

/**
 * Keeps one durable quota reservation across short network reads. Callers retain
 * per-read cancellation/progress checks; no whole response is buffered here.
 * Only returned bytes (or explicit InterruptedIOException.bytesTransferred) are
 * consumed. On ordinary failure/close the known unused reservation is refunded.
 * Abrupt process death can conservatively overcount at most one reservation block (64 KiB for catalogues, 256 KiB for audio).
 */
final class TransferReader implements AutoCloseable {
    static final int BLOCK_BYTES = 65536;
    static final class QuotaExceededException extends DownloadFailurePolicy.ControlException {
        QuotaExceededException(String message) { super(message); }
    }
    private final InputStream input;
    private final NetClient.Budget budget;
    private final long expected;
    private final String quotaMessage;
    private final int reservationBlock;
    private int remaining;
    private long received;
    private boolean ended, closed;

    TransferReader(InputStream input, NetClient.Budget budget, long expected, String quotaMessage) {
        this(input, budget, expected, quotaMessage, BLOCK_BYTES);
    }
    TransferReader(InputStream input, NetClient.Budget budget, long expected, String quotaMessage, int reservationBlock) {
        if (reservationBlock <= 0 || reservationBlock > 262144) throw new IllegalArgumentException("Invalid reservation block");
        this.input = input; this.budget = budget; this.expected = expected; this.quotaMessage = quotaMessage; this.reservationBlock = reservationBlock;
    }
    int read(byte[] buffer, int maximumRead) throws IOException {
        if (closed) throw new IOException("Transfer reader is closed");
        if (maximumRead <= 0 || maximumRead > buffer.length) throw new IllegalArgumentException("Invalid read length");
        if (ended || (expected >= 0 && received == expected)) return -1;
        if (remaining == 0) {
            int requested = (int)Math.min(reservationBlock, expected < 0 ? reservationBlock : expected - received);
            remaining = budget == null ? requested : budget.reserve(requested);
            if (remaining <= 0) { remaining = 0; throw new QuotaExceededException(quotaMessage); }
            if (remaining > requested) throw new IOException("Invalid transfer reservation");
        }
        int limit = Math.min(maximumRead, remaining), count;
        try { count = input.read(buffer, 0, limit); }
        catch (InterruptedIOException failure) {
            // Some streams report bytes delivered before interruption. Preserve
            // their charge even though the incomplete transfer will be discarded.
            consume(Math.max(0, Math.min(limit, failure.bytesTransferred)));
            throw failure;
        }
        if (count < 0) { ended = true; return -1; }
        if (count == 0 || count > limit) throw new IOException("Invalid network read length");
        consume(count); return count;
    }
    private void consume(int count) { received += count; remaining -= count; }
    @Override public void close() {
        if (closed) return;
        closed = true; int unused = remaining; remaining = 0;
        if (budget != null && unused > 0) budget.refund(unused);
    }
}
