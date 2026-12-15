#!/usr/bin/env python3
"""Host-only controlled comparison of ordered source admission and staging I/O.
Network speeds, Android providers, and end-to-end device times are measured separately."""
import pathlib
import subprocess
import tempfile

ROOT=pathlib.Path(__file__).resolve().parents[2]
PACKAGE=ROOT/"app/src/main/java/com/musicupdater/app"
HARNESS=r'''
package com.musicupdater.app;
import java.io.*;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

public class ComparePipeline {
    static long now(){return System.nanoTime();}
    static double ms(long n){return n/1e6;}
    static List<Callable<Integer>> tasks(AtomicInteger active,AtomicInteger peak){
        List<Callable<Integer>> result=new ArrayList<>();
        for(int i=0;i<4;i++){
            final int id=i;
            result.add(()->{
                int n=active.incrementAndGet();peak.accumulateAndGet(n,Math::max);
                try{Thread.sleep(120);return id;}finally{active.decrementAndGet();}
            });
        }
        return result;
    }
    static void scan() throws Exception{
        AtomicInteger active=new AtomicInteger(),peak=new AtomicInteger();
        List<Integer> baseline=new ArrayList<>(),candidate=new ArrayList<>();
        long start=now();
        for(Callable<Integer> task:tasks(active,peak))baseline.add(task.call());
        long serial=now()-start;int serialPeak=peak.get();peak.set(0);
        final long pairedStart=now();final long[] first={0};
        OrderedSourceScan.run(tasks(active,peak),()->true,()->false,()->{},item->{
            if(candidate.isEmpty())first[0]=now()-pairedStart;
            candidate.add(item);
        });
        long paired=now()-pairedStart;
        if(!baseline.equals(candidate)||peak.get()!=2||serialPeak!=1)throw new AssertionError("Source priority or concurrency changed");
        System.out.printf(Locale.ROOT,"SOURCE_SCAN baseline_ms=%.3f candidate_ms=%.3f baseline_peak=%d candidate_peak=%d first_ordered_result_ms=%.3f baseline_all_results_ms=%.3f ordered=PASS%n",ms(serial),ms(paired),serialPeak,peak.get(),ms(first[0]),ms(serial));
    }
    static void discovery() throws Exception{
        // Identical controlled discovery/metadata delays. The released policy
        // returned the page only after its metadata operation completed.
        long start=now();Thread.sleep(30);Thread.sleep(150);long baseline=now()-start;
        final long began=now();final long[] first={0};
        java.util.concurrent.CountDownLatch release=new java.util.concurrent.CountDownLatch(1);
        List<OrderedSourceScan.StreamTask<Integer,Integer>> work=Collections.singletonList(emit->{
            Thread.sleep(30);emit.accept(1);
            if(!release.await(2,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("Discovery waited for metadata");
            Thread.sleep(150);return 1;
        });
        OrderedSourceScan.runStreaming(work,()->false,()->false,()->{},page->{first[0]=now()-began;release.countDown();},result->{});
        if(first[0]<=0)throw new AssertionError("Missing discovery preview");
        System.out.printf(Locale.ROOT,"DISCOVERY_PREVIEW baseline_ms=%.3f candidate_ms=%.3f metadata_independent=PASS%n",ms(baseline),ms(first[0]));
    }
    static class Counted extends ByteArrayOutputStream{
        int calls;
        @Override public synchronized void write(byte[] b,int off,int len){calls++;super.write(b,off,len);}
    }
    static void copy() throws Exception{
        byte[] input=new byte[16*1024*1024+17];new Random(7).nextBytes(input);
        Counted old=new Counted(),candidate=new Counted();
        long start=now();
        try(InputStream in=new ByteArrayInputStream(input)){
            byte[] b=new byte[65536];int n;
            while((n=in.read(b))!=-1)old.write(b,0,n);
            old.flush();
        }
        long previous=now()-start;
        start=now();StagedCopy.copy(new ByteArrayInputStream(input),candidate,input.length,()->false);
        long current=now()-start;
        if(!Arrays.equals(old.toByteArray(),candidate.toByteArray())||candidate.calls>=old.calls)throw new AssertionError("Copy mismatch");
        System.out.printf(Locale.ROOT,"STAGED_COPY bytes=%d baseline_write_calls=%d candidate_write_calls=%d baseline_ms=%.3f candidate_ms=%.3f identity=PASS%n",input.length,old.calls,candidate.calls,ms(previous),ms(current));
    }
    public static void main(String[] args)throws Exception{scan();discovery();copy();}
}
'''
with tempfile.TemporaryDirectory(prefix="music-updater-pipeline-") as temp:
    work=pathlib.Path(temp)
    (work/"ComparePipeline.java").write_text(HARNESS,encoding="utf-8")
    (work/"AppText.java").write_text('package com.musicupdater.app; class AppText { static final String download_engine_check="Cancelled"; }',encoding="utf-8")
    subprocess.run(["javac","-encoding","UTF-8","-d",temp,str(PACKAGE/"OrderedSourceScan.java"),str(PACKAGE/"StagedCopy.java"),str(work/"ComparePipeline.java"),str(work/"AppText.java")],check=True)
    print("Baseline policy: released 1.0.167 serial source loop and 64 KiB copy",flush=True)
    subprocess.run(["java","-cp",temp,"com.musicupdater.app.ComparePipeline"],check=True)
