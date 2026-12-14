package com.musicupdater.app;

import android.content.Context;
import java.io.File;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** One optional secondary transfer, owned and joined by the session thread. */
final class PrefetchedDownload {
    final String trafficId=UUID.randomUUID().toString();
    private final String identity;
    private final DownloadEngine engine;
    private final FutureTask<File> task;
    private final Thread thread;
    private volatile boolean stopped;
    private volatile File staged;
    PrefetchedDownload(Context ctx,Store store,AppSettings settings,Song candidate,File destination,
                       boolean scheduled,BooleanSupplier cancelled){
        Song song=Song.fromJson(candidate.toJson());
        identity=ParallelDownloadPolicy.identity(candidate);
        engine=new DownloadEngine(ctx,store,settings,()->stopped||cancelled.getAsBoolean(),scheduled);
        task=new FutureTask<>(()->{
            staged=engine.download(song,(received,length)->{},true,trafficId,destination,null,song.size);
            return staged;
        });
        thread=new Thread(task,"MusicUpdater-secondary-transfer");
    }
    void start(){thread.start();}
    boolean matches(Song song){return identity.equals(ParallelDownloadPolicy.identity(song));}
    File file(){return staged;}
    File await(BooleanSupplier cancelled) throws Exception{
        for(;;){
            if(cancelled.getAsBoolean())throw new InterruptedException(AppText.sync_stopped);
            try{return task.get(200,TimeUnit.MILLISECONDS);}
            catch(TimeoutException waiting){/* recheck session conditions */}
            catch(ExecutionException failed){
                Throwable cause=failed.getCause();
                if(cause instanceof Exception)throw (Exception)cause;
                if(cause instanceof Error)throw (Error)cause;
                throw new IllegalStateException(cause);
            }
        }
    }
    void stop(){stopped=true;thread.interrupt();engine.abort();UpdatePause.wakeWaiters();}
    void stopAndJoin(){
        stop();boolean interrupted=false;
        while(thread.isAlive())try{thread.join(250);}
        catch(InterruptedException waiting){interrupted=true;stop();}
        if(interrupted)Thread.currentThread().interrupt();
    }
}
