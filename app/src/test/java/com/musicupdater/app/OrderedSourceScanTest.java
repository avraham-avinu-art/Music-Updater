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
}
