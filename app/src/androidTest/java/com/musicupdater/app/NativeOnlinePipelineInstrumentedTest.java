package com.musicupdater.app;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;

/** Real native dispatch, TLS, foreground service, saved bytes and WorkManager. */
@RunWith(AndroidJUnit4.class)
public final class NativeOnlinePipelineInstrumentedTest {
    private final Instrumentation instrumentation=InstrumentationRegistry.getInstrumentation();
    private final Context context=instrumentation.getTargetContext();
    private final List<UUID> workIds=new ArrayList<>();
    private MainActivity activity;
    private Store previousStore,store;
    private SearchArchive previousArchive,archive;
    private Field storeField,archiveField;
    private AppSettings previousSettings;
    private File databaseDirectory;

    private void await(String label,BooleanSupplier ready) {
        long deadline=SystemClock.elapsedRealtime()+45000;
        while(SystemClock.elapsedRealtime()<deadline){
            if(ready.getAsBoolean())return;
            SystemClock.sleep(50);
        }
        fail(label+"; state="+(store==null?"":store.readState("sync","{}")));
    }
    @Before public void prepare() throws Exception {
        assertTrue(BuildConfig.NATIVE_UI);
        ConnectivityManager network=context.getSystemService(ConnectivityManager.class);
        await("Actual Internet-capable route required",()->{
            NetworkCapabilities caps=network==null?null:network.getNetworkCapabilities(network.getActiveNetwork());
            return caps!=null&&caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        });
        WorkManager.getInstance(context).cancelUniqueWork(Scheduler.PERIODIC).getResult().get(10,TimeUnit.SECONDS);
        WorkManager.getInstance(context).cancelUniqueWork(Scheduler.MANUAL).getResult().get(10,TimeUnit.SECONDS);
        await("Previous session must be idle",ManualUpdateProbe::idle);
        App.prepareData(context);
        previousSettings=AppSettings.load(context);
        previousStore=Store.get(context);
        storeField=Store.class.getDeclaredField("instance");storeField.setAccessible(true);
        databaseDirectory=new File(context.getCacheDir(),"native-online-db-"+UUID.randomUUID());
        assertTrue(databaseDirectory.mkdirs());
        Context isolated=new ContextWrapper(context){
            @Override public Context getApplicationContext(){return this;}
            @Override public File getDatabasePath(String name){return new File(databaseDirectory,name);}
            @Override public SQLiteDatabase openOrCreateDatabase(String name,int mode,SQLiteDatabase.CursorFactory factory){
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name),factory);
            }
            @Override public SQLiteDatabase openOrCreateDatabase(String name,int mode,SQLiteDatabase.CursorFactory factory,DatabaseErrorHandler handler){
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).getPath(),factory,handler);
            }
        };
        Constructor<Store> constructor=Store.class.getDeclaredConstructor(Context.class);constructor.setAccessible(true);
        store=constructor.newInstance(isolated);storeField.set(null,store);
        archiveField=SearchArchive.class.getDeclaredField("instance");archiveField.setAccessible(true);
        previousArchive=(SearchArchive)archiveField.get(null);
        Constructor<SearchArchive> ac=SearchArchive.class.getDeclaredConstructor(Context.class,String.class);ac.setAccessible(true);
        // A fake generation makes SearchArchive.get() asynchronously merge the
        // packaged public catalog into this empty, controlled HTTPS database.
        try(java.io.BufferedReader version=new java.io.BufferedReader(new java.io.InputStreamReader(
                context.getAssets().open("catalog-version.txt"),java.nio.charset.StandardCharsets.UTF_8))){
            String generation=version.readLine();
            assertNotNull(generation);
            archive=ac.newInstance(isolated,generation);
        }
        archiveField.set(null,archive);
        AppSettings settings=new AppSettings();settings.apply(previousSettings.toJson());
        settings.treeUri=Uri.fromFile(ManagedMusicDirectory.create(context)).toString();
        settings.treeName="Native online QA";settings.autoEnabled=false;settings.folderMode="none";
        settings.searchRetention="keep";settings.save(context);
        store.state("lastSync","0");store.state("lastAttempt","0");store.state("sync","{\"phase\":\"idle\",\"running\":false}");
    }
    private void launch(){
        activity=(MainActivity)instrumentation.startActivitySync(new Intent(context,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        instrumentation.waitForIdleSync();
    }
    private ExecutorService executor(String name) throws Exception {
        Field f=MainActivity.class.getDeclaredField(name);f.setAccessible(true);return (ExecutorService)f.get(activity);
    }
    private void fence(String name) throws Exception {
        executor(name).submit(()->{}).get(15,TimeUnit.SECONDS);
    }
    private void command(String action,JSONObject payload) throws Exception {
        instrumentation.runOnMainSync(()->activity.nativeCommand(action,payload));
        fence("stop".equals(action)||"stopSearch".equals(action)||"cancelWaiting".equals(action)?"urgent":"commands");
    }
    private void dispatch(String action) throws Exception {command(action,new JSONObject());}
    private ManualUpdateProbe probe(boolean second) throws Exception {
        ManualUpdateProbe result=new ManualUpdateProbe(context,instrumentation.getContext(),this::dispatch,
                "MainActivity.nativeCommand / foreground service",LocalDate.now().toString(),second);
        try{launch();return result;}catch(Throwable failure){result.close();throw failure;}
    }
    private long attempt(){return Long.parseLong(store.readState("lastAttempt","0"));}
    private JSONObject terminal() throws Exception {return new JSONObject(store.readState("sync","{}"));}
    private void complete(String action,JSONObject payload) throws Exception {
        long before=attempt();command(action,payload);
        await("Actual session must start: "+action,()->attempt()>before);
        await("Actual session must finish: "+action,ManualUpdateProbe::idle);
        assertEquals(terminal().toString(),"done",terminal().getString("phase"));
    }
    @Test public void cancelledSearchCountsOnlyPersistedMembers() throws Exception {
        String query="test search";
        store.beginSearch(query);
        Song a=new Song();a.source="news";a.id="h:qa";a.url="https://example.org/a.mp3";a.title=query;
        store.appendSearchResults(query,java.util.Collections.singletonList(a),
                new JSONArray().put(new JSONObject().put("id","news").put("count",30).put("status","running")),"");
        store.finishSearch(query,"cancelled","stopped");
        assertEquals(1,store.searchSourceStates().getJSONObject(0).getInt("count"));
    }
    @Test public void completeManualUpdateAndAvoidDuplicate() throws Exception {
        try(ManualUpdateProbe p=probe(false)){p.successfulUpdateThenNoDuplicate();}
    }
    @Test public void allSourceErrorsDoNotReportSuccess() throws Exception {
        try(ManualUpdateProbe p=probe(false)){p.allSourcesFailureIsTerminal();}
    }
    @Test public void cancelAndResumeWithoutLosingTransferOnThemeChange() throws Exception {
        try(ManualUpdateProbe p=probe(false)){
            SyncSession late=new SyncSession(context,"sync","",()->false,null);
            p.cancelThenResume(()->{
                long generation=App.CANCEL_GENERATION.get(),stamp=attempt();
                String theme=AppSettings.load(context).theme.equals("dark")?"light":"dark";
                command("saveSettings",new JSONObject().put("theme",theme));
                assertEquals(theme,AppSettings.load(context).theme);
                assertEquals(generation,App.CANCEL_GENERATION.get());assertEquals(stamp,attempt());
                assertEquals("downloading",terminal().getString("phase"));
                assertTrue(ManualUpdateService.isRequested());
            });
            String done=store.readState("sync","{}");
            assertEquals(SyncSession.Outcome.SUCCESS,late.run());
            assertEquals(done,store.readState("sync","{}"));
        }
    }
    @Test public void realAutomaticWorkerCompletes() throws Exception {
        WorkManager manager=WorkManager.getInstance(context);
        ManualUpdateProbe.Dispatch dispatch=action->{
            if("stop".equals(action)){
                for(UUID id:workIds)manager.cancelWorkById(id).getResult().get(10,TimeUnit.SECONDS);
                return;
            }
            OneTimeWorkRequest request=new OneTimeWorkRequest.Builder(SyncWorker.class)
                .setInputData(new Data.Builder().putString("mode","auto").build())
                .setConstraints(Scheduler.constraints(AppSettings.load(context),false)).build();
            workIds.add(request.getId());
            manager.enqueueUniqueWork("native-online-"+request.getId(),ExistingWorkPolicy.KEEP,request).getResult().get(10,TimeUnit.SECONDS);
        };
        try(ManualUpdateProbe p=new ManualUpdateProbe(context,instrumentation.getContext(),dispatch,"Real WorkManager / SyncWorker")){
            p.scheduledOneTimeUpdate();
            assertEquals(1,workIds.size());
            await("WorkManager must finish successfully",()->{
                try{return manager.getWorkInfoById(workIds.get(0)).get(5,TimeUnit.SECONDS).getState()==WorkInfo.State.SUCCEEDED;}
                catch(Exception failure){return false;}
            });
        }
    }
    @Test public void selectedDownloadAfterRefreshNeverRescansOrDownloadsUnselected() throws Exception {
        try(ManualUpdateProbe p=probe(true)){
            p.server.releaseCatalog();p.server.releaseAudio();
            AppSettings settings=AppSettings.load(context);
            settings.duplicateMode="content";settings.freshUpdatesPolicy="newFirst";settings.save(context);
            complete("refresh",new JSONObject());
            assertEquals(1,p.server.catalogRequests.get());assertEquals(0,p.server.audioRequests.get());
            assertEquals("new",store.statusForSong(p.server.songId));assertEquals("new",store.statusForSong(p.server.dateSongId));
            long before=attempt();
            command("downloadSelected",new JSONObject().put("ids",new JSONArray().put(p.server.dateSongId).put(7)));
            assertEquals(before,attempt());assertTrue(ManualUpdateProbe.idle());
            complete("downloadSelected",new JSONObject().put("ids",new JSONArray().put(p.server.dateSongId)));
            assertEquals("Selected download must not scan again",1,p.server.catalogRequests.get());
            assertEquals(1,p.server.audioRequests.get());assertEquals(1,p.server.dateAudioRequests.get());
            assertEquals("new",store.statusForSong(p.server.songId));assertEquals("",store.uriForSong(p.server.songId));
            assertEquals("downloaded",store.statusForSong(p.server.dateSongId));
            File saved=ManagedMusicDirectory.requireFile(context,Uri.parse(store.uriForSong(p.server.dateSongId)),false);
            assertEquals(p.server.dateSha256,AudioHasher.hash(saved,()->false).fullSha256);
            assertEquals(0,store.pendingFiles().length());assertTrue(p.server.failures.toString(),p.server.failures.isEmpty());
        }
    }
    @Test public void stopInvalidatesQueuedUpdateBeforeAdmission() throws Exception {
        try(ManualUpdateProbe p=probe(false)){
            long before=attempt();
            CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
            executor("commands").submit(()->{entered.countDown();try{release.await(20,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}});
            try{
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                instrumentation.runOnMainSync(()->activity.nativeCommand("sync",new JSONObject()));
                dispatch("stop");
            }finally{release.countDown();}
            fence("commands");
            assertEquals("A stopped queued command must not start later",before,attempt());
            assertTrue(ManualUpdateProbe.idle());assertEquals(0,p.server.catalogRequests.get());assertEquals(0,p.server.audioRequests.get());
        }
    }
    @Test public void onlineSearchOpensMarkedDuplicateInNativeUi() throws Exception {
        try(ManualUpdateProbe p=probe(false)){
            p.server.addDuplicateSearchResult();
            p.server.releaseCatalog();p.server.releaseAudio();
            AppSettings settings=AppSettings.load(context);
            settings.lookupSearchSizes=false;settings.save(context);
            String query=p.server.title;
            long before=Long.parseLong(store.readState("lastSearchAttempt","0"));
            command("searchSongs",new JSONObject().put("query",query));
            await("Search starts",()->Long.parseLong(store.readState("lastSearchAttempt","0"))>before);
            await("Search finishes",ManualUpdateProbe::idle);
            Store.SongPage page=store.nativeSearchPage(settings,0,"relevance");
            assertEquals(2,page.info.getInt("rawTotal"));
            assertEquals(1,page.info.getInt("total"));
            assertEquals(1,page.rows.getJSONObject(0).getInt("catalogAlternativeCount"));
            instrumentation.runOnMainSync(()->{
                android.view.ViewGroup nav=activity.getWindow().getDecorView().findViewWithTag("bottom-navigation");
                nav.getChildAt(1).performClick();
            });
            java.util.concurrent.atomic.AtomicBoolean clicked=new java.util.concurrent.atomic.AtomicBoolean();
            await("Open native alternative button",()->{
                instrumentation.runOnMainSync(()->{
                    android.view.View button=activity.getWindow().getDecorView().findViewWithTag("result-alternatives");
                    if(button!=null&&button.isShown())clicked.set(button.performClick());
                });
                return clicked.get();
            });
            Field ui=MainActivity.class.getDeclaredField("nativeUi");ui.setAccessible(true);
            Field dialog=NativeUi.class.getDeclaredField("alternativesDialog");dialog.setAccessible(true);
            java.util.concurrent.atomic.AtomicBoolean loaded=new java.util.concurrent.atomic.AtomicBoolean();
            await("Alternative is displayed",()->{
                instrumentation.runOnMainSync(()->{
                    try{
                        android.app.Dialog d=(android.app.Dialog)dialog.get(ui.get(activity));
                        if(d==null||!d.isShowing())return;
                        android.widget.ListView list=d.getWindow().getDecorView().findViewWithTag("alternatives-list");
                        if(list!=null&&list.isShown()&&list.getCount()==1){loaded.set(true);d.dismiss();}
                    }catch(IllegalAccessException e){throw new AssertionError(e);}
                });
                return loaded.get();
            });
            assertEquals(0,p.server.audioRequests.get());
        }
    }
    @Test public void searchUsesPublicPageDurationWithoutAudioProbe() throws Exception {
        try(ManualUpdateProbe p=probe(false)){
            p.server.publishDurationOnlyOnPublicPage=true;
            p.server.releaseCatalog();p.server.releaseAudio();
            AppSettings settings=AppSettings.load(context);
            settings.lookupSearchSizes=true;settings.save(context);
            String query=p.server.title;
            long before=Long.parseLong(store.readState("lastSearchAttempt","0"));
            command("searchSongs",new JSONObject().put("query",query));
            await("Actual search starts",()->Long.parseLong(store.readState("lastSearchAttempt","0"))>before);
            await("Search finished",ManualUpdateProbe::idle);
            Song row=store.searchSizeCandidate(query,p.server.songId);
            assertNotNull(row);
            assertEquals(10000,row.durationMs);
            assertEquals(p.server.wave.length,row.size);
            assertEquals(1,p.server.publicPageMetadataRequests.get());
            assertEquals(0,p.server.audioMetadataRequests.get());
            assertEquals(0,p.server.audioRequests.get());
            assertTrue(p.server.failures.toString(),p.server.failures.isEmpty());
        }
    }
    @Test public void searchDownloadStartsWhileIndependentMetadataIsStillPending() throws Exception {
        try(ManualUpdateProbe p=probe(false)){
            p.server.releaseCatalog();p.server.releaseAudio();p.server.holdMetadata=true;
            AppSettings settings=AppSettings.load(context);
            settings.lookupSearchSizes=true;settings.preferSmaller=false;settings.maxFileMb=0;settings.deferFileMb=0;
            settings.duplicateMode="content";settings.save(context);
            String query=p.server.title,homeBefore=store.readState("sync","{}");
            long lastUpdate=attempt(),lastSearch=Long.parseLong(store.readState("lastSearchAttempt","0"));
            int scansBeforeDownload;
            try{
                command("searchSongs",new JSONObject().put("query",query));
                await("Search session starts",()->Long.parseLong(store.readState("lastSearchAttempt","0"))>lastSearch);
                await("Search results available independently",ManualUpdateProbe::idle);
                await("Metadata request is held; search="+store.nativeSearchState()+" fixture="+p.server.failures,()->p.server.activeMetadataRequests.get()>0);
                assertTrue(SearchSizeResolver.info(query).toString(),SearchSizeResolver.info(query).optBoolean("active"));
                assertEquals(query,store.searchQuery());
                scansBeforeDownload=p.server.catalogRequests.get();
                assertEquals("One recent-feed request and one indexed search, not a duplicate scan",2,scansBeforeDownload);
                command("downloadSearchSelected",new JSONObject().put("requestKey",query).put("ids",new JSONArray().put(p.server.songId)));
                await("Audio GET must start before the held metadata response is released",()->p.server.audioRequests.get()>0);
                assertTrue("Independent metadata connection must still be held at admission",p.server.audioStartedDuringMetadata.get()>0);
            }finally{p.server.releaseMetadata();}
            await("Search download completes",ManualUpdateProbe::idle);
            JSONObject result=new JSONObject(store.readState("searchDownloadSync","{}"));
            assertEquals(result.toString(),"done",result.getString("phase"));
            assertEquals(query,result.getString("requestKey"));
            assertEquals(homeBefore,store.readState("sync","{}"));assertEquals(lastUpdate,attempt());
            assertEquals("downloaded",store.statusForSong(p.server.songId));
            File saved=ManagedMusicDirectory.requireFile(context,Uri.parse(store.uriForSong(p.server.songId)),false);
            assertEquals(p.server.sha256,AudioHasher.hash(saved,()->false).fullSha256);
            assertEquals("Selected download must not repeat either search request",scansBeforeDownload,p.server.catalogRequests.get());
            await("Metadata resolver finishes before fixture cleanup",()->!SearchSizeResolver.info(query).optBoolean("active"));
        }
    }
    @Test public void updateIntentDuringMandatorySizeCheckReusesPreparedList() throws Exception {
        try(ManualUpdateProbe p=probe(false)){
            p.server.releaseCatalog();p.server.releaseAudio();p.server.holdMetadata=true;
            AppSettings settings=AppSettings.load(context);
            settings.preferSmaller=true;settings.lookupUpdateDetails=false;settings.save(context);
            long before=attempt();
            try{
                dispatch("refresh");
                await("Refresh reaches held size check",()->ManualUpdateService.isPreparedMetadata()&&p.server.audioMetadataRequests.get()>0);
                dispatch("sync");
                assertTrue("Download intent accepted during size calculation",ManualUpdateService.preparedDownloadQueued());
                assertEquals(1,p.server.catalogRequests.get());
                assertEquals("Mandatory size rule still applies",0,p.server.audioRequests.get());
            }finally{p.server.releaseMetadata();}
            await("Accepted update finishes from prepared list",ManualUpdateProbe::idle);
            assertEquals(terminal().toString(),"done",terminal().getString("phase"));
            assertEquals("No repeat provider scan",1,p.server.catalogRequests.get());
            assertEquals(1,p.server.audioRequests.get());assertEquals("downloaded",store.statusForSong(p.server.songId));
            assertTrue(attempt()>before);
        }
    }
    private Song transferFixture(String id,String title,String artist,String path,long size){
        Song song=new Song();song.id=id;song.source="nigun";song.title=title;song.artist=artist;
        song.url="https://"+LocalUpdateFixture.AUDIO_HOST+path;song.fileName=path.substring(1);
        song.mime="audio/wav";song.size=size;song.date=CoreRules.startOfDay(LocalDate.now().toString(),java.time.ZoneId.systemDefault());
        return song;
    }
    @Test public void twoActualHttpsBodiesOverlapButFinalPublicationIsOrdered() throws Exception {
        try(ManualUpdateProbe p=probe(true)){
            p.server.releaseCatalog();
            AppSettings settings=AppSettings.load(context);settings.parallelDownloads=2;settings.save(context);
            Song a=transferFixture(p.server.songId,p.server.title,"Fixture Morning Ensemble","/tone.wav",p.server.wave.length);
            Song b=transferFixture(p.server.dateSongId,p.server.dateTitle,"Fixture Evening Orchestra","/date-only.wav",p.server.dateWave.length);
            assertTrue(ParallelDownloadPolicy.canPair(a,b,a.size,a.size+b.size));
            store.merge(java.util.Arrays.asList(a,b));
            long before=store.todayBytes(),savedBefore=store.downloadTodayBytes(),started=SystemClock.elapsedRealtime();
            try{
                command("downloadSelected",new JSONObject().put("ids",new JSONArray().put(a.id).put(b.id)));
                await("Both real HTTPS bodies must start while the shared response gate is closed",()->p.server.audioRequests.get()==2);
                assertEquals(java.util.Arrays.asList("/tone.wav","/date-only.wav"),p.server.audioRequestPaths);
                assertEquals("",store.uriForSong(a.id));assertEquals("",store.uriForSong(b.id));
                android.util.Log.i("MusicUpdaterQA","PARALLEL_TRANSFER admitted_ms="+(SystemClock.elapsedRealtime()-started)+" bodies=2 baseline_serial_bodies=1");
            }finally{p.server.releaseAudio();}
            await("Both files must be verified, published, and the worker joined",ManualUpdateProbe::idle);
            assertEquals(terminal().toString(),"done",terminal().getString("phase"));
            assertEquals("downloaded",store.statusForSong(a.id));assertEquals("downloaded",store.statusForSong(b.id));
            assertEquals(p.server.sha256,AudioHasher.hash(ManagedMusicDirectory.requireFile(context,Uri.parse(store.uriForSong(a.id)),false),()->false).fullSha256);
            assertEquals(p.server.dateSha256,AudioHasher.hash(ManagedMusicDirectory.requireFile(context,Uri.parse(store.uriForSong(b.id)),false),()->false).fullSha256);
            assertEquals(a.size+b.size,store.todayBytes()-before);
            assertEquals(a.size+b.size,store.downloadTodayBytes()-savedBefore);
            assertEquals(0,store.pendingFiles().length());
            assertEquals(0,p.server.catalogRequests.get());
            assertTrue(p.server.failures.toString(),p.server.failures.isEmpty());
        }
    }
    // The single-transfer setting is the released serial policy; both
    // measurements use the same candidate runtime, TLS fixture and byte count.
    @Test public void benchmarkSerialTransferPolicy() throws Exception { benchmarkTransferPolicy(1); }
    @Test public void benchmarkParallelTransferPolicy() throws Exception { benchmarkTransferPolicy(2); }
    private void benchmarkTransferPolicy(int limit) throws Exception {
        try(ManualUpdateProbe p=probe(true)){
            p.server.releaseCatalog();p.server.releaseAudio();p.server.bodyDelayMs=1500;
            AppSettings settings=AppSettings.load(context);settings.parallelDownloads=limit;settings.save(context);
            Song a=transferFixture(p.server.songId,p.server.title,"Fixture Morning Ensemble","/tone.wav",p.server.wave.length);
            Song b=transferFixture(p.server.dateSongId,p.server.dateTitle,"Fixture Evening Orchestra","/date-only.wav",p.server.dateWave.length);
            store.merge(java.util.Arrays.asList(a,b));
            long general=store.todayBytes(),saved=store.downloadTodayBytes(),beforeAttempt=attempt();
            long start=SystemClock.elapsedRealtime();
            command("downloadSelected",new JSONObject().put("ids",new JSONArray().put(a.id).put(b.id)));
            await("Benchmark starts",()->attempt()>beforeAttempt);
            await("Benchmark saves both files and joins worker",ManualUpdateProbe::idle);
            long elapsed=SystemClock.elapsedRealtime()-start;
            assertEquals(terminal().toString(),"done",terminal().getString("phase"));
            assertEquals("downloaded",store.statusForSong(a.id));assertEquals("downloaded",store.statusForSong(b.id));
            assertEquals(p.server.sha256,AudioHasher.hash(ManagedMusicDirectory.requireFile(context,Uri.parse(store.uriForSong(a.id)),false),()->false).fullSha256);
            assertEquals(p.server.dateSha256,AudioHasher.hash(ManagedMusicDirectory.requireFile(context,Uri.parse(store.uriForSong(b.id)),false),()->false).fullSha256);
            assertEquals(a.size+b.size,store.todayBytes()-general);
            assertEquals(a.size+b.size,store.downloadTodayBytes()-saved);
            assertEquals(2,p.server.audioRequests.get());assertEquals(limit,p.server.peakAudioBodies.get());
            assertEquals(0,store.pendingFiles().length());assertEquals(0,p.server.catalogRequests.get());
            assertTrue(p.server.failures.toString(),p.server.failures.isEmpty());
            android.util.Log.i("MusicUpdaterQA","TRANSFER_BENCH limit="+limit+" elapsed_ms="+elapsed+" bytes="+(a.size+b.size)+" peak="+p.server.peakAudioBodies.get()+" integrity=PASS");
        }
    }
    @Test public void verifiedHttpRangeSavesPreviouslyReceivedBytes() throws Exception {
        exerciseResume(false);
    }
    @Test public void durableResumeSurvivesStartupCleanupOfAbandonedStaging() throws Exception {
        try(ManualUpdateProbe p=probe(false)){
            p.server.releaseCatalog();p.server.releaseAudio();p.server.resumeTone=true;p.server.truncateTone=true;
            AppSettings settings=AppSettings.load(context);
            Song song=transferFixture(p.server.songId,p.server.title,p.server.artist,"/tone.wav",p.server.wave.length);
            String address=SourceRepository.transferAddress(song);
            File stageDir=new File(context.getCacheDir(),"staging");
            assertTrue(stageDir.isDirectory()||stageDir.mkdirs());
            File stage=File.createTempFile("download-",".part",stageDir),result=null;
            ResumeCheckpoint checkpoint=new ResumeCheckpoint(new File(context.getCacheDir(),"download-resume"),
                    new JSONArray().put(song.source).put(song.id).put(song.url).put(song.driveId)
                    .put(song.resourceKey).put(song.revision).put(song.md5).put(song.observedMd5).put(address).toString());
            checkpoint.discard();
            try {
                // Obtain the exact prefix and validator over the actual TLS
                // fixture connection before simulating an abandoned stage.
                java.net.HttpURLConnection c=NetClient.open(address,java.util.Collections.emptyMap(),()->false);
                try {
                    int code=NetClient.responseCode(c);
                    ResumePolicy.Validator validator=ResumePolicy.fromFull(code,c.getURL().toExternalForm(),
                            c.getHeaderField("ETag"),c.getHeaderField("Content-Encoding"),c.getContentLengthLong());
                    assertNotNull(validator);
                    byte[] prefix=new byte[32768];int at=0;
                    try(java.io.InputStream input=NetClient.responseBody(c);java.io.FileOutputStream out=new java.io.FileOutputStream(stage)){
                        while(at<prefix.length){int n=input.read(prefix,at,prefix.length-at);assertTrue(n>0);at+=n;}
                        out.write(prefix);
                    }
                    java.security.MessageDigest digest=ResumePolicy.digest();digest.update(prefix);
                    assertTrue("Android SHA-256 provider must support a durable digest snapshot",checkpoint.saveProgress(stage,validator,prefix.length,digest));
                    assertArrayEquals(ResumePolicy.digest().digest(prefix),digest.digest());
                }finally{c.disconnect();NetClient.releaseTracked(c);}
                p.server.truncateTone=false;
                DownloadEngine.cleanInterrupted(context);
                assertFalse(stage.exists());assertNotNull(checkpoint.inspect());
                long before=store.todayBytes();
                result=new DownloadEngine(context,store,settings,()->false,false).download(song,(received,total)->{});
                assertEquals(1,p.server.resumedRequests.get());assertEquals(32768,p.server.resumedOffset.get());
                assertEquals(song.size-32768,store.todayBytes()-before);
                assertEquals(p.server.sha256,AudioHasher.hash(result,()->false).fullSha256);
                assertNull(checkpoint.inspect());assertEquals("",store.uriForSong(song.id));
            }finally{stage.delete();checkpoint.discard();DownloadEngine.discardStagedFile(store,result);}
        }
    }
    @Test public void changedHttpValidatorRestartsRatherThanSplicingAudio() throws Exception {
        exerciseResume(true);
    }
    private void exerciseResume(boolean changed) throws Exception{
        try(ManualUpdateProbe p=probe(false)){
            p.server.releaseCatalog();p.server.releaseAudio();p.server.resumeTone=true;p.server.truncateTone=true;
            AppSettings settings=AppSettings.load(context);
            Song song=transferFixture(p.server.songId,p.server.title,p.server.artist,"/tone.wav",p.server.wave.length);
            long before=store.todayBytes(),savedBefore=store.downloadTodayBytes();
            DownloadEngine engine=new DownloadEngine(context,store,settings,()->false,false);
            assertThrows(java.io.IOException.class,()->engine.download(song,(received,length)->{}));
            assertEquals(32768,store.todayBytes()-before);
            assertEquals("",store.uriForSong(song.id));assertEquals(savedBefore,store.downloadTodayBytes());
            p.server.truncateTone=false;p.server.changedRangeTag=changed;
            if(changed)p.server.expectCancelledConnection();
            File file=null;
            try{
                file=engine.download(song,(received,length)->{});
                assertEquals(1,p.server.resumedRequests.get());assertEquals(32768,p.server.resumedOffset.get());
                assertEquals(changed?p.server.alternateSha256:p.server.sha256,AudioHasher.hash(file,()->false).fullSha256);
                assertEquals(changed?3:2,p.server.audioRequests.get());
                long network=store.todayBytes()-before;
                assertEquals(song.size+(changed?32768:0),network);
                android.util.Log.i("MusicUpdaterQA","RESUME changed="+changed+" received="+network+" baseline_full_retry="+(song.size+32768));
                assertEquals(savedBefore,store.downloadTodayBytes());assertEquals("",store.uriForSong(song.id));
            }finally{DownloadEngine.discardStagedFile(store,file);}
        }
    }
    @After public void cleanup() throws Exception {
        try{
            for(UUID id:workIds)WorkManager.getInstance(context).cancelWorkById(id).getResult().get(10,TimeUnit.SECONDS);
            if(!ManualUpdateProbe.idle()){Scheduler.stop(context);await("Session must release",ManualUpdateProbe::idle);}
            if(activity!=null){fence("commands");fence("urgent");instrumentation.runOnMainSync(activity::finish);instrumentation.waitForIdleSync();}
        }finally{
            if(previousSettings!=null)previousSettings.save(context);
            if(storeField!=null&&previousStore!=null)storeField.set(null,previousStore);
            if(archiveField!=null)archiveField.set(null,previousArchive);
            if(store!=null)store.close();if(archive!=null)archive.close();
            if(databaseDirectory!=null){File[] files=databaseDirectory.listFiles();if(files!=null)for(File f:files)assertTrue(f.delete());assertTrue(databaseDirectory.delete());}
        }
    }
}
