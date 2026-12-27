package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.net.Uri;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class ReleaseAuditInstrumentedTest {
    private static Song song(String id, String source, String title) {
        Song item = new Song();
        item.id = id; item.source = source; item.title = title; item.artist = "Archive Ensemble";
        item.url = "https://example.test/" + id + ".wav";
        item.date = System.currentTimeMillis(); item.durationMs = 160000;
        return item;
    }

    @Test public void catalogShowsPreferredCopyAndFallbackSurvivesFailureAndChangesToSourceOrder() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("catalog-alternatives")) {
            Store store = fixture.open();
            AppSettings policy = new AppSettings();
            policy.dateMode = "recent"; policy.lookbackDays = 1; policy.preferSmaller = false;
            policy.sourceOrder = Arrays.asList("news","nigun","shmil","bot","drive");
            Song preferred = song("first","news","Golden Autumn Sunrise");
            Song fallback = song("alternate","nigun","Golden Autumn Sunrise");
            // An explicit remix remains separate even for a simultaneous release.
            Song remix = song("remix","shmil","Golden Autumn Sunrise (remix)");
            preferred.size = 2000; fallback.size = 900; remix.size = 500;
            store.merge(Arrays.asList(preferred,fallback,remix));
            assertEquals(2,store.songPage(false,policy,"","new").info.getInt("total"));
            assertEquals(2500,store.catalogSummary(policy).getLong("eligibleBytes"));
            assertEquals(3,store.candidates(policy,"").size());
            policy.sourceOrder = Arrays.asList("nigun","news","shmil","bot","drive");
            assertEquals(1400,store.catalogSummary(policy).getLong("eligibleBytes"));
            policy.sourceNigun = false;
            assertEquals(2500,store.catalogSummary(policy).getLong("eligibleBytes"));
            policy.sourceNigun = true;
            for (int i=0; i<FailureLog.MAX_ATTEMPTS; i++)
                store.recordTechnicalFailure(fallback,"Synthetic failure","file_size","sync");
            assertEquals(2500,store.catalogSummary(policy).getLong("eligibleBytes"));
            assertEquals(2,store.songPage(false,policy,"","new").rows.length());
            assertEquals(0,store.songList(true,policy).length());
            assertEquals(0,store.duplicateLogPage(policy,"").info.getInt("total"));
        }
    }

    @Test public void unknownLengthCacheExpiresAndDoesNotFollowAnotherRevision() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("header-cache")) {
            Store store=fixture.open();
            Song item=song("url","news","Fixture");
            store.cacheProbe(item,1000);
            assertEquals(Long.valueOf(0),store.cachedProbe(item,2000));
            item.revision="another"; assertNull(store.cachedProbe(item,2000));
            item.revision=""; assertNull(store.cachedProbe(item,1000+30*60*1000));
            item.size=345; store.cacheProbe(item,9000);
            assertEquals(Long.valueOf(345),store.cachedProbe(item,9000));
            assertNull(store.cachedProbe(item,8999));
        }
    }

    @Test public void homePageSizesDoNotLoseRowsAtFifty() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("home-page-limit")){
            Store store=fixture.open();
            AppSettings policy=new AppSettings();
            policy.sourceNews=true;
            policy.filterDuplicates=false;
            policy.dateMode="recent";
            policy.lookbackDays=1;
            java.util.List<Song> songs=new java.util.ArrayList<>();
            for(int i=0;i<101;i++)songs.add(song("news:page"+i,"news","Recording "+i));
            store.merge(songs);
            for(int size:new int[]{20,30,40,50}){
                java.util.Set<String> seen=new java.util.HashSet<>();
                for(int at=0;at<101;at+=size){
                    Store.SongPage page=store.nativeSongPage(false,policy,"",at,size);
                    assertEquals(Math.min(size,101-at),page.rows.length());
                    for(int n=0;n<page.rows.length();n++)assertTrue(seen.add(page.rows.getJSONObject(n).getString("id")));
                }
                assertEquals(101,seen.size());
            }
        }
    }

    @Test public void partialScanKeepsOnlyCompletedFilesAndCanResume() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("partial-index")){
            Context ctx=new ContextWrapper(fixture.context){
                @Override public File getExternalFilesDir(String type){return null;}
                @Override public File getFilesDir(){return new File(fixture.directory,"partial");}
            };
            Store store=fixture.open(); File root=ManagedMusicDirectory.create(ctx);
            for(int i=0;i<12;i++)Files.write(new File(root,i+".mp3").toPath(),new byte[]{1,2,3});
            String tree=Uri.fromFile(root).toString();
            AppSettings settings=new AppSettings();settings.duplicateAudio=false;
            Storage storage=new Storage(ctx,store,settings);
            AtomicInteger progress=new AtomicInteger();
            try{storage.indexReference(tree,()->progress.get()>0,x->progress.incrementAndGet());fail();}
            catch(InterruptedException stopped){assertEquals(10,store.referenceCount());}
            assertEquals(10,store.referenceStatus().getInt("lastCount"));
            assertFalse(store.referenceStatus().getJSONArray("folders").getJSONObject(0).getBoolean("complete"));
            assertEquals(12,storage.indexReference(tree,()->false,x->{}).accepted);
            assertEquals(12,store.referenceCount());
        }
    }
    @Test public void externalScanReusesFilesRollsBackCancellationAndResetsOnlyReferenceEvidence() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("external-index")) {
            Context ctx=new ContextWrapper(fixture.context) {
                @Override public File getExternalFilesDir(String type) { return null; }
                @Override public File getFilesDir() { return new File(fixture.directory,"reference"); }
            };
            Store store=fixture.open(); File root=ManagedMusicDirectory.create(ctx);
            File nested=new File(root,"nested"); assertTrue(nested.mkdir());
            String tree=Uri.fromFile(root).toString();
            File first=AcousticFingerprintInstrumentedTest.wave(nested,"first.wav",1,t->Math.sin(t*410));
            File second=AcousticFingerprintInstrumentedTest.wave(root,"second.wav",1,t->Math.sin(t*620));
            Files.write(new File(root,"other.txt").toPath(),new byte[]{1,2});
            Storage storage=new Storage(ctx,store,new AppSettings());
            String checksum=AudioHasher.hash(first,()->false).md5;
            assertEquals(2,storage.indexReference(tree,()->false,ignored->{}).hashed);
            assertEquals(2,store.referenceCount());
            assertEquals(0,storage.indexReference(tree,()->false,ignored->{}).hashed);
            Song duplicate=song("remote","news","Reference Fixture");
            Song delivery=song("saved","news","Separate History");
            duplicate.md5=checksum;
            String reference=store.referenceMd5Uri(checksum);assertTrue(Store.referenceRef(reference));
            store.merge(Arrays.asList(duplicate,delivery));store.complete(duplicate,reference,true);
            store.complete(delivery,"content://fixture/delivered",false);
            AtomicInteger checks=new AtomicInteger();
            try {
                storage.indexReference(tree,()->checks.incrementAndGet()>=3,ignored->{});
                fail("Cancelled scans must report interruption");
            } catch (InterruptedException expected) { assertEquals(2,store.referenceCount()); }
            assertTrue(second.delete());
            assertEquals(1,storage.indexReference(tree,()->false,ignored->{}).checked);
            assertEquals(1,store.referenceCount());
            assertEquals(reference,store.referenceMd5Uri(checksum));
            assertEquals("duplicate",store.statusForSong(duplicate.id));
            store.recheckReferenceMatches();
            assertEquals("new",store.statusForSong(duplicate.id));
            assertEquals(reference,store.referenceMd5Uri(checksum));
            assertFalse(store.historicalUri(delivery).isEmpty());
            store.complete(duplicate,reference,true);
            store.clearReferenceIndex();
            assertEquals(0,store.referenceCount()); assertEquals("new",store.statusForSong(duplicate.id));
            assertFalse(store.historicalUri(delivery).isEmpty());assertEquals(checksum,AudioHasher.hash(first,()->false).md5);
        }
    }

    @Test public void tenThousandRealHistoryRowsRetainIndexedAccessToTheOldestDelivery() throws Exception {
        try (StoreTestFixture fixture=new StoreTestFixture("history-scale")) {
            Store store=fixture.open();SQLiteDatabase db=store.getWritableDatabase();
            Song oldest=song("archive-0","news","Amber Morning Horizon");
            final int rows=10000;
            db.beginTransaction();
            try (SQLiteStatement statement=db.compileStatement("INSERT INTO download_history(song_id,remote_identity,song_json,metadata_json,original_uri,original_name,downloaded_at) VALUES(?,?,?,'{}',?,?,?)")) {
                for(int i=0;i<rows;i++) {
                    Song item=i==0?oldest:song("archive-"+i,"news","Archive Recording "+i);
                    statement.bindString(1,item.id);statement.bindString(2,"url:"+item.url);
                    statement.bindString(3,item.toJson().toString());statement.bindString(4,"content://fixture/"+i);
                    statement.bindString(5,item.title+".wav");statement.bindLong(6,i+1);statement.executeInsert();
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
            long start=SystemClock.elapsedRealtime();store.prepareDuplicateLookup(()->false);
            long indexed=SystemClock.elapsedRealtime();
            for(int i=0;i<200;i++)assertEquals("history:1",store.historicalUri(oldest));
            long exact=SystemClock.elapsedRealtime();
            DuplicateDetector detector=new DuplicateDetector(store,new Storage(fixture.context,store,new AppSettings()),new AppSettings(),()->false);
            assertEquals("history:1",detector.beforeDownload(song("different-id","nigun",oldest.title)).uri);
            long matched=SystemClock.elapsedRealtime();
            assertEquals("history:1",detector.beforeDownload(song("different-id-typo","nigun","Amber Morning Horizno")).uri);
            long fuzzy=SystemClock.elapsedRealtime();
            store.prepareDuplicateLookup(()->false);
            long warm=SystemClock.elapsedRealtime();
            android.util.Log.i("MusicAudit",new JSONObject().put("rows",rows).put("coldIndexMs",indexed-start)
                    .put("exact200Ms",exact-indexed).put("metadataMs",matched-exact)
                    .put("metadataFuzzyMs",fuzzy-matched).put("warmIndexMs",warm-fuzzy).toString());
        }
    }
}
