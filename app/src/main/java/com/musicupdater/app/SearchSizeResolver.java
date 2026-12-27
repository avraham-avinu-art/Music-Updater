package com.musicupdater.app;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import org.json.JSONObject;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Optional enrichment of published search rows. Independent cancellation,
 * a bounded queue and the same durable general-network quota as downloads. */
final class SearchSizeResolver {
    static final int MAX_PROBES=64;
    static final long MAX_WINDOW_MS=60000L, DURATION_RETRY_MS=5L*60*1000;
    private static final AtomicReference<SearchSizeResolver> CURRENT=new AtomicReference<>();
    private final Context context;
    private final Store store;
    private final AppSettings settings;
    private final String query;
    private final NetClient.SizeProbeScope scope=new NetClient.SizeProbeScope();
    private final ExecutorService workers=Executors.newFixedThreadPool(3,task->new Thread(task,"search-file-info"));
    private final Set<String> offered=new HashSet<>();
    private final AtomicInteger total=new AtomicInteger(),checked=new AtomicInteger();
    private volatile boolean cancelled;
    private volatile long deadline;
    private long nextPolicyCheck;
    private boolean allowed;

    private SearchSizeResolver(Context context,Store store,AppSettings settings,String query){
        this.context=context.getApplicationContext();this.store=store;this.settings=settings;this.query=query;
    }
    static SearchSizeResolver begin(Context context,Store store,AppSettings settings,String query){
        SearchSizeResolver next=new SearchSizeResolver(context,store,settings,query);
        SearchSizeResolver previous=CURRENT.getAndSet(next);
        if(previous!=null)previous.close();
        Store.uiChanged();return next;
    }
    static void cancelCurrent(){
        SearchSizeResolver previous=CURRENT.getAndSet(null);
        if(previous!=null)previous.close();
        Store.uiChanged();
    }
    void cancel(){CURRENT.compareAndSet(this,null);close();Store.uiChanged();}
    private void close(){
        cancelled=true;scope.close();workers.shutdownNow();
        synchronized(offered){offered.clear();}
    }
    private boolean current(){return !cancelled&&CURRENT.get()==this;}
    private long remaining(){return deadline==0?MAX_WINDOW_MS:deadline-SystemClock.elapsedRealtime();}
    void finishInput(){workers.shutdown();Store.uiChanged();}
    static JSONObject info(String query){
        SearchSizeResolver resolver=CURRENT.get();JSONObject out=new JSONObject();
        try{
            boolean matches=resolver!=null&&resolver.query.equals(query)&&resolver.current();
            int total=matches?resolver.total.get():0,checked=matches?resolver.checked.get():0;
            out.put("requestKey",query).put("total",total).put("checked",checked).put("active",checked<total);
        }catch(org.json.JSONException impossible){throw new IllegalStateException(impossible);}
        return out;
    }
    static boolean durationDue(Song song,long now){
        return !CompressedFile.is(song)&&song.durationMs<=0&&(song.durationCheckedAt<=0||now<song.durationCheckedAt||now-song.durationCheckedAt>=DURATION_RETRY_MS);
    }
    void published(java.util.List<Song> rows){
        for(Song row:rows){
            if(total.get()>=MAX_PROBES||!current())break;
            if(row.needsBotDay()||row.needsSizeProbe()||durationDue(row,System.currentTimeMillis()))offer(row.id);
        }
    }
    void offer(String id){
        // Store.writeSearchResults already merges durable local observations.
        // A blocked network cannot supply anything further; avoid decoding
        // and querying every retained result solely to reject its network probe.
        if(!current()||total.get()>=MAX_PROBES||remaining()<=0||!permitted())return;
        Song song=store.searchSizeCandidate(query,id);
        if(song==null||song.url.isEmpty())return;
        long now=System.currentTimeMillis();
        boolean duration=durationDue(song,now);
        Long cached=song.size<=0?store.cachedProbe(song,now):null;
        if(cached!=null&&cached>0){store.applySearchSize(query,song,cached,this::current);song.size=cached;}
        if(!duration&&!song.needsBotDay()&&(!song.needsSizeProbe()||cached!=null))return;
        if(!permitted())return;
        if(duration&&store.recentMissingProbe(song,true,now))duration=false;
        if(!duration&&!song.needsBotDay()&&(!song.needsSizeProbe()||cached!=null||store.recentMissingProbe(song,false,now)))return;
        final boolean probeDuration=duration;
        String key=song.source+"\n"+song.id+"\n"+song.url+"\n"+song.revision;
        synchronized(offered){
            if(!current()||workers.isShutdown()||total.get()>=MAX_PROBES||remaining()<=0||!offered.add(key))return;
            if(deadline==0)deadline=SystemClock.elapsedRealtime()+MAX_WINDOW_MS;
            total.incrementAndGet();
            try{workers.execute(()->resolve(song,probeDuration));}
            catch(RejectedExecutionException closed){offered.remove(key);total.decrementAndGet();return;}
        }
        Store.uiChanged();
    }
    private synchronized boolean permitted(){
        long now=SystemClock.elapsedRealtime();
        if(now>=nextPolicyCheck){
            nextPolicyCheck=now+2000;
            allowed=UpdateConditions.blockedReason(context,settings,false).isEmpty()&&store.remainingGeneralBytes(settings)>0;
        }
        return allowed;
    }
    private boolean stopped(){return !current()||remaining()<=0||!permitted();}
    private void resolve(Song song,boolean duration){
        long length=0,seconds=0;boolean attempted=false;
        try{
            if(stopped())return;
            NetClient.setBudget(new NetClient.Budget(){
                private Store.Reservation reservation;
                public int reserve(int requested){reservation=store.reserve(requested,settings,NetworkUsage.METADATA,"");return reservation.amount;}
                public void refund(int unused){store.refund(reservation,unused);}
            });
            if(DriveAccess.skipPublicProbe(context,song))return;
            attempted=true;
            String address=SourceRepository.publicTransfer(song,this::stopped);
            if(duration){
                NetClient.HeaderDetails details=NetClient.probeSearchMissingDuration(address,this::stopped,scope,remaining());
                length=details.size;seconds=details.duration;
            }else length=NetClient.probeSearchSize(address,this::stopped,scope,remaining());
            if(length>0&&(song.size<=0||length==song.size))
                song.applyModifiedDay(song,scope.modified.getOrDefault(address,0L),System.currentTimeMillis());
        }catch(java.io.IOException unavailable){
            // Missing metadata is not a failed search. Never invent a duration.
        }catch(RuntimeException failure){Log.w("MusicUpdater","Search metadata lookup unavailable",failure);}
        finally{
            NetClient.setBudget(null);
            try{
                if(current()&&attempted){
                    long now=System.currentTimeMillis();
                    boolean checkedOnline=remaining()>0&&permitted();
                    long durationChecked=duration&&(length>0||checkedOnline)?now:0;
                    if(checkedOnline){
                        if(duration&&seconds<=0)store.recordMissingProbe(song,true,now);
                        if(length<=0&&song.size<=0)store.recordMissingProbe(song,false,now);
                    }
                    if(store.applySearchDetails(query,song,length,seconds,durationChecked,this::current)){
                        if(length>0&&(song.size<=0||song.size==length)){song.size=length;store.cacheProbe(song,now);}
                        else if(length<=0&&song.size<=0&&permitted())store.cacheProbe(song,now);
                        if(duration||"source-modified".equals(song.dateKind)){
                            if(durationChecked>0)store.recordProbedDetails(song,length,seconds,durationChecked);
                            if(length>0)SearchArchive.rememberHeaderDetails(context,song,length,seconds);
                        }else if(length>0){store.recordProbedSize(song);SearchArchive.rememberSize(context,song,length);}
                    }
                }
            }catch(RuntimeException failure){Log.w("MusicUpdater","Could not persist search metadata",failure);}
            finally{checked.incrementAndGet();Store.uiChanged();}
        }
    }
}
