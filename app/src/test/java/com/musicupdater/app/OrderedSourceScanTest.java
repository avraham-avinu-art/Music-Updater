package com.musicupdater.app;

import org.junit.Test;
import java.io.InterruptedIOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

public class OrderedSourceScanTest {
    @Test public void scansOverlapButPublicationUsesPriorityOrder() throws Exception {
        AtomicInteger active=new AtomicInteger(),peak=new AtomicInteger();
        CountDownLatch firstPair=new CountDownLatch(2);
        List<Integer> results=new ArrayList<>();
        Thread caller=Thread.currentThread();
        List<Callable<Integer>> tasks=new ArrayList<>();
        for(int i=0;i<5;i++){
            final int id=i;
            tasks.add(()->{
                int n=active.incrementAndGet();peak.accumulateAndGet(n,Math::max);
                try{
                    if(id<2){firstPair.countDown();assertTrue(firstPair.await(3,TimeUnit.SECONDS));}
                    if(id==0)Thread.sleep(80);
                    return id;
                }finally{active.decrementAndGet();}
            });
        }
        OrderedSourceScan.run(tasks,()->true,()->false,()->{},x->{assertSame(caller,Thread.currentThread());results.add(x);});
        assertEquals(Arrays.asList(0,1,2,3,4),results);
        assertEquals(2,peak.get());assertEquals(0,active.get());
    }
    @Test public void discoveredPageReachesCallerBeforeOptionalMetadataAndLaterProviderWaits() throws Exception {
        CountDownLatch metadataRelease=new CountDownLatch(1),secondReady=new CountDownLatch(1);
        List<String> publication=new ArrayList<>();Thread caller=Thread.currentThread();
        List<OrderedSourceScan.StreamTask<String,String>> tasks=Arrays.asList(
                emit->{emit.accept("first-page");assertTrue(metadataRelease.await(3,TimeUnit.SECONDS));return "first-final";},
                emit->{emit.accept("second-page");secondReady.countDown();return "second-final";});
        OrderedSourceScan.runStreaming(tasks,()->true,()->false,()->{},page->{
            assertSame(caller,Thread.currentThread());
            if(page.equals("first-page")){assertTrue(secondReady.await(3,TimeUnit.SECONDS));metadataRelease.countDown();}
            publication.add(page);
        },value->{assertSame(caller,Thread.currentThread());publication.add(value);});
        assertEquals(Arrays.asList("first-page","first-final","second-page","second-final"),publication);
    }
    @Test public void cancellationJoinsWorkerBlockedByBoundedPreviewQueue() throws Exception {
        AtomicBoolean cancelled=new AtomicBoolean();AtomicInteger active=new AtomicInteger();
        CountDownLatch buffered=new CountDownLatch(1);
        List<OrderedSourceScan.StreamTask<Integer,Integer>> tasks=Arrays.asList(
                emit->{active.incrementAndGet();try{assertTrue(buffered.await(3,TimeUnit.SECONDS));cancelled.set(true);Thread.sleep(10000);return 0;}finally{active.decrementAndGet();}},
                emit->{active.incrementAndGet();try{for(int i=0;i<4;i++)emit.accept(i);buffered.countDown();emit.accept(4);return 1;}finally{active.decrementAndGet();}});
        assertThrows(InterruptedIOException.class,()->OrderedSourceScan.runStreaming(tasks,()->true,cancelled::get,()->{},
                ignored->fail("No later source may publish before the first source"),ignored->fail("Cancelled source published")));
        assertEquals(0,active.get());
    }
    @Test public void refillsFreeSlotWhileSecondProviderIsStillBusy() throws Exception {
        CountDownLatch thirdStarted=new CountDownLatch(1);
        List<Integer> results=new ArrayList<>();
        List<Callable<Integer>> tasks=Arrays.asList(
                ()->1,
                ()->{assertTrue(thirdStarted.await(3,TimeUnit.SECONDS));return 2;},
                ()->{thirdStarted.countDown();return 3;});
        OrderedSourceScan.run(tasks,()->true,()->false,()->{},results::add);
        assertEquals(Arrays.asList(1,2,3),results);
    }
    @Test public void fallingQuotaPreventsRefillUntilSecondResultIsCommitted() throws Exception {
        AtomicInteger published=new AtomicInteger();
        List<Callable<Integer>> tasks=Arrays.asList(()->1,()->2,()->{
            assertEquals(2,published.get());return 3;
        });
        OrderedSourceScan.run(tasks,()->published.get()==0,()->false,()->{},n->published.incrementAndGet());
        assertEquals(3,published.get());
    }
    @Test public void lowQuotaPolicyUsesOneWorkerAtATime() throws Exception {
        AtomicInteger active=new AtomicInteger(),peak=new AtomicInteger();
        List<Callable<Integer>> tasks=new ArrayList<>();
        for(int i=0;i<4;i++)tasks.add(()->{int n=active.incrementAndGet();peak.accumulateAndGet(n,Math::max);try{Thread.sleep(5);return 1;}finally{active.decrementAndGet();}});
        List<Integer> result=new ArrayList<>();
        OrderedSourceScan.run(tasks,()->false,()->false,()->{},result::add);
        assertEquals(4,result.size());assertEquals(1,peak.get());
    }
    @Test public void cancellationJoinsBothProvidersBeforeReturning() throws Exception {
        AtomicBoolean stopped=new AtomicBoolean(),disconnected=new AtomicBoolean();
        CountDownLatch running=new CountDownLatch(2);
        AtomicInteger active=new AtomicInteger(),published=new AtomicInteger();
        Callable<Integer> task=()->{active.incrementAndGet();try{
            running.countDown();assertTrue(running.await(3,TimeUnit.SECONDS));stopped.set(true);
            Thread.sleep(10000);return 1;
        }finally{active.decrementAndGet();}};
        assertThrows(InterruptedIOException.class,()->OrderedSourceScan.run(Arrays.asList(task,task),()->true,
                stopped::get,()->disconnected.set(true),x->published.incrementAndGet()));
        assertTrue(disconnected.get());assertEquals(0,active.get());assertEquals(0,published.get());
    }

    @Test public void interactiveSearchStartsFourProvidersAndPublishesInPriorityOrder() throws Exception {
        CountDownLatch ready=new CountDownLatch(4);
        List<OrderedSourceScan.StreamTask<Integer,Integer>> tasks=new ArrayList<>();
        List<Integer> events=new ArrayList<>();
        for(int i=0;i<5;i++){
            final int id=i;
            tasks.add(emit->{
                ready.countDown();
                assertTrue(ready.await(5,TimeUnit.SECONDS));
                emit.accept(id);
                return id+10;
            });
        }
        OrderedSourceScan.runStreaming(tasks,4,()->true,()->false,()->{},events::add,events::add);
        assertEquals(Arrays.asList(0,10,1,11,2,12,3,13,4,14),events);
    }

    @Test public void lowQuotaLimitsInteractiveSearchToOneProvider() throws Exception {
        AtomicInteger committed=new AtomicInteger();
        List<OrderedSourceScan.StreamTask<Integer,Integer>> tasks=new ArrayList<>();
        for(int i=0;i<4;i++){
            final int id=i;
            tasks.add(emit->{assertEquals(id,committed.get());return id;});
        }
        OrderedSourceScan.runStreaming(tasks,4,()->false,()->false,()->{},page->{},id->committed.incrementAndGet());
        assertEquals(4,committed.get());
    }
}
