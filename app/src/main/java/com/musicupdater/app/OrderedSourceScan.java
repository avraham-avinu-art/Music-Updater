package com.musicupdater.app;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** At most two provider tasks, dispatched in priority batches. Results and
 * durable update-list publication remain on the caller thread in source order.
 * A canceled session never releases its outer lock while a provider is alive. */
final class OrderedSourceScan {
    interface Accept<T> { void accept(T value) throws Exception; }
    private OrderedSourceScan() {}
    static <T> void run(List<Callable<T>> sources, BooleanSupplier allowPair,
            BooleanSupplier cancelled, Runnable disconnect, Accept<T> accept) throws Exception {
        if(sources.isEmpty())return;
        ExecutorService executor=Executors.newFixedThreadPool(2);
        boolean complete=false;
        try {
            for(int next=0;next<sources.size();) {
                check(cancelled);
                int end=Math.min(sources.size(),next+(allowPair.getAsBoolean()?2:1));
                List<Future<T>> pending=new ArrayList<>(2);
                for(;next<end;next++)pending.add(executor.submit(sources.get(next)));
                for(Future<T> future:pending) {
                    T value;
                    for(;;) {
                        check(cancelled);
                        try { value=future.get(200,TimeUnit.MILLISECONDS);break; }
                        catch(TimeoutException waiting) { /* Recheck session cancellation. */ }
                        catch(ExecutionException failure) {
                            Throwable cause=failure.getCause();
                            if(cause instanceof Exception)throw (Exception)cause;
                            if(cause instanceof Error)throw (Error)cause;
                            throw new IllegalStateException(cause);
                        }
                    }
                    check(cancelled);accept.accept(value);
                }
            }
            complete=true;
        } finally {
            if(!complete) {
                executor.shutdownNow();
                disconnect.run();
            } else executor.shutdown();
            // Interrupted callers still join all workers. No late archive write,
            // quota refund, or connection can escape into the next sync session.
            boolean interrupted=false;
            while(!executor.isTerminated()) {
                try { executor.awaitTermination(200,TimeUnit.MILLISECONDS); }
                catch(InterruptedException stopped) { interrupted=true;executor.shutdownNow();disconnect.run(); }
            }
            if(interrupted)Thread.currentThread().interrupt();
        }
    }
    private static void check(BooleanSupplier cancelled) throws InterruptedIOException {
        if(Thread.currentThread().isInterrupted()||cancelled.getAsBoolean())throw new InterruptedIOException("Cancelled");
    }
}
