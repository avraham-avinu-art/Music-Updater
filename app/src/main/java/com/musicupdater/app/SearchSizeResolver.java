package com.musicupdater.app;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Best-effort, header-only enrichment of already published search rows.
 * Separate from the update lock, so completion and download selection never
 * depend on slow or unresponsive metadata hosts. One request owns its workers. */
final class SearchSizeResolver {
    private static final AtomicReference<SearchSizeResolver> CURRENT = new AtomicReference<>();
    private final Context context;
    private final Store store;
    private final AppSettings settings;
    private final String query;
    private final NetClient.SizeProbeScope scope = new NetClient.SizeProbeScope();
    private final ExecutorService workers = Executors.newFixedThreadPool(3, task -> new Thread(task, "search-file-size"));
    private final Map<String,Job> jobs = new HashMap<>();
    private final AtomicInteger total = new AtomicInteger(), checked = new AtomicInteger();
    private volatile boolean cancelled;
    private long nextPolicyCheck;
    private boolean allowed;
    private static final class Job {
        final String key;
        final Song sample;
        final List<Song> members = new ArrayList<>();
        Job(String key, Song song) { this.key=key; sample=song; members.add(song); }
    }
    private SearchSizeResolver(Context context, Store store, AppSettings settings, String query) {
        this.context=context.getApplicationContext(); this.store=store; this.settings=settings; this.query=query;
    }
    static SearchSizeResolver begin(Context context, Store store, AppSettings settings, String query) {
        SearchSizeResolver next = new SearchSizeResolver(context,store,settings,query);
        SearchSizeResolver previous = CURRENT.getAndSet(next);
        if (previous != null) previous.close();
        Store.uiChanged();
        return next;
    }
    static void cancelCurrent() {
        SearchSizeResolver previous = CURRENT.getAndSet(null);
        if (previous != null) previous.close();
        Store.uiChanged();
    }
    void cancel() {
        CURRENT.compareAndSet(this,null);
        close(); Store.uiChanged();
    }
    private void close() {
        cancelled = true;
        scope.close();
        workers.shutdownNow();
        synchronized (jobs) { jobs.clear(); }
    }
    private boolean current() { return !cancelled && CURRENT.get()==this; }
    void finishInput() { workers.shutdown(); Store.uiChanged(); }
    static JSONObject info(String query) {
        SearchSizeResolver resolver = CURRENT.get();
        JSONObject out = new JSONObject();
        try {
            boolean matches = resolver != null && resolver.query.equals(query) && resolver.current();
            int total = matches ? resolver.total.get() : 0, checked = matches ? resolver.checked.get() : 0;
            out.put("requestKey", query).put("total",total).put("checked",checked).put("active",checked < total);
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        return out;
    }
    void offer(String id) {
        if (!current()) return;
        Song song = store.searchSizeCandidate(query,id);
        if (song == null || song.size > 0 || song.url.isEmpty()) return;
        Long cached = store.cachedProbe(song,System.currentTimeMillis());
        if (cached != null) {
            store.applySearchSize(query,song,cached,this::current); return;
        }
        // With no permitted network, do not queue thousands of doomed size jobs.
        if(!permitted())return;
        String key = song.url+"\n"+song.revision;
        synchronized (jobs) {
            if (!current() || workers.isShutdown()) return;
            Job existing = jobs.get(key);
            if (existing != null) { existing.members.add(song); return; }
            Job job = new Job(key,song); jobs.put(key,job); total.incrementAndGet();
            workers.execute(() -> resolve(job));
        }
        Store.uiChanged();
    }
    private synchronized boolean permitted() {
        long now = SystemClock.elapsedRealtime();
        if (now >= nextPolicyCheck) {
            nextPolicyCheck = now + 2_000;
            allowed = UpdateConditions.blockedReason(context,settings,false).isEmpty()
                    && store.remainingGeneralBytes(settings)>0;
        }
        return allowed;
    }
    private void resolve(Job job) {
        long length = 0;
        boolean attempted = false;
        try {
            if (!current()) return;
            Long cached = store.cachedProbe(job.sample,System.currentTimeMillis());
            if (cached != null) length = cached;
            else if (permitted()) {
                attempted = true;
                length = NetClient.probeSearchSize(job.sample.url,()->!current() || !permitted(),scope);
            }
        } catch (java.io.IOException unavailable) {
            // An unresponsive source is not a failed search and is not retried in this run.
        } catch (RuntimeException failure) {
            Log.w("MusicUpdater","Search metadata lookup unavailable",failure);
        } finally {
            if (current() && attempted) {
                job.sample.size=length;
                store.cacheProbe(job.sample,System.currentTimeMillis());
            }
            List<Song> members;
            synchronized (jobs) {
                jobs.remove(job.key,job);
                members=new ArrayList<>(job.members);
            }
            if (current() && length>0)
                for (Song song:members) {
                    SearchArchive.rememberSize(context,song,length);
                    store.applySearchSize(query,song,length,this::current);
                }
            checked.incrementAndGet(); Store.uiChanged();
        }
    }
}
