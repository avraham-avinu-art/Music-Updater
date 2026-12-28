package com.musicupdater.app;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Bounded provider tasks, dispatched in a sliding priority window. Results and
 * durable update-list publication remain on the caller thread in source order.
 * A canceled session never releases its outer lock while a provider is alive. */
final class OrderedSourceScan {
    interface Accept<T> { void accept(T value) throws Exception; }
    interface StreamTask<T,P> { T call(Accept<P> preview) throws Exception; }
    private static final class Pending<T,P> {
        final BlockingQueue<P> pages=new ArrayBlockingQueue<>(4);
        final Semaphore changed=new Semaphore(0);
        Future<T> future;
    }
    private OrderedSourceScan() {}
    static <T> void run(List<Callable<T>> sources, BooleanSupplier allowPair,
            BooleanSupplier cancelled, Runnable disconnect, Accept<T> accept) throws Exception {
        List<StreamTask<T,Void>> work=new ArrayList<>();
        for(Callable<T> source:sources)work.add(ignored->source.call());
        runStreaming(work,allowPair,cancelled,disconnect,ignored->{},accept);
    }
    /** Each worker can read ahead by at most four pages. Only the
     * caller drains the current priority source; neither optional metadata
     * work nor a later source can delay already discovered head pages. */
    static <T,P> void runStreaming(List<StreamTask<T,P>> sources, BooleanSupplier allowPair,
            BooleanSupplier cancelled, Runnable disconnect, Accept<P> preview, Accept<T> accept) throws Exception {
        runStreaming(sources,2,allowPair,cancelled,disconnect,preview,accept);
    }
    static <T,P> void runStreaming(List<StreamTask<T,P>> sources,int width,BooleanSupplier allowParallel,
            BooleanSupplier cancelled,Runnable disconnect,Accept<P> preview,Accept<T> accept) throws Exception {
        if(width<1||width>4)throw new IllegalArgumentException();
        if(sources.isEmpty())return;
        ExecutorService executor=Executors.newFixedThreadPool(Math.min(width,sources.size()));
        boolean complete=false;
        try {
            java.util.ArrayDeque<Pending<T,P>> pending=new java.util.ArrayDeque<>(width);
            int next=0;
            while(next<sources.size() || !pending.isEmpty()){
                check(cancelled);
                // Only refill after the preceding result has been committed by the caller.
                // Recheck the remaining quota before allowing another concurrent request.
                int limit=next<sources.size() && allowParallel.getAsBoolean()?width:1;
                while(next<sources.size() && pending.size()<limit){
                    check(cancelled);
                    StreamTask<T,P> source=sources.get(next++);
                    Pending<T,P> slot=new Pending<>();
                    FutureTask<T> task=new FutureTask<T>(()->source.call(page->{
                        java.util.Objects.requireNonNull(page);
                        for(;;){
                            check(cancelled);
                            if(slot.pages.offer(page,200,TimeUnit.MILLISECONDS)){
                                slot.changed.release();return;
                            }
                        }
                    })){
                        @Override protected void done(){slot.changed.release();}
                    };
                    slot.future=task;pending.add(slot);executor.execute(task);
                }
                Pending<T,P> slot=pending.removeFirst();
                for(;;) {
                    check(cancelled);
                    if(!slot.changed.tryAcquire(200,TimeUnit.MILLISECONDS))continue;
                    check(cancelled);
                    P page=slot.pages.poll();
                    if(page!=null){preview.accept(page);continue;}
                    if(slot.future.isDone()){
                        T value;
                        try{value=slot.future.get();}
                        catch(ExecutionException failure){
                            Throwable cause=failure.getCause();
                            if(cause instanceof Exception)throw (Exception)cause;
                            if(cause instanceof Error)throw (Error)cause;
                            throw new IllegalStateException(cause);
                        }
                        // A worker may have enqueued a page between the
                        // empty poll and the completion observation.
                        while((page=slot.pages.poll())!=null){check(cancelled);preview.accept(page);}
                        check(cancelled);accept.accept(value);break;
                    }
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
