package com.musicupdater.app;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.HashSet;
import java.util.Set;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class HistoricalSearchInstrumentedTest {
    @Test public void streamingPreviewDoesNotLoadGroupingTablesForOneSong(){
        AppSettings settings=AppSettings.load(InstrumentationRegistry.getInstrumentation().getTargetContext());
        settings.filterDuplicates=true;
        try(android.database.sqlite.SQLiteDatabase db=android.database.sqlite.SQLiteDatabase.create(null)){
            db.execSQL("CREATE TABLE search_results(query TEXT)");
            db.execSQL("INSERT INTO search_results VALUES('other')");
            assertEquals(0,SearchGrouping.build(db,"preview",settings,"grouped"));
            db.execSQL("INSERT INTO search_results VALUES('preview')");
            assertEquals(0,SearchGrouping.build(db,"preview",settings,"grouped"));
        }
    }
    @Test public void botIndexOnlySkipsVerifiedPreparedRows() throws Exception {
        String hash="0123456789abcdef0123456789abcdef";
        JSONObject index=new JSONObject("{'revision':'r1','artists':[['Singer']],'albums':['Singles'],'months':[]}");
        org.json.JSONArray entries=new org.json.JSONArray();
        for(int i=1;i<=4;i++)entries.put(new org.json.JSONArray().put(""+i).put("Song").put(0).put(0).put(0).put(hash));
        index.put("songs",entries);
        try(android.database.sqlite.SQLiteDatabase db=android.database.sqlite.SQLiteDatabase.create(null)){
            db.execSQL("CREATE TABLE items(source TEXT,id TEXT,item TEXT,words TEXT)");
            for(int i=1;i<=4;i++){
                JSONObject item=new JSONObject().put("artist","Singer").put("title","Song")
                        .put("botIdentity",i==2?"another":hash);
                db.execSQL("INSERT INTO items VALUES(?,?,?,?)",new Object[]{i==4?"news":"bot","s:"+i,item.toString(),i==3?"pending":"\nSong"});
            }
            BotSearchDelta delta=new BotSearchDelta(index,()->false);
            assertEquals(2,SearchArchive.compareBotRows(db,delta,()->false));
            Set<String> remaining=new HashSet<>();
            for(org.json.JSONArray row:delta.rows())remaining.add(row.getString(0));
            assertEquals(new HashSet<>(java.util.Arrays.asList("2","3","4")),remaining);
            try{
                SearchArchive.compareBotRows(db,new BotSearchDelta(index,()->false),()->true);
                fail("Cancelled comparison ran to completion");
            }catch(java.io.InterruptedIOException expected){}
        }
    }
    @Test public void movePreferencesWithoutDeviceCredentials() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        AppSettings origin=AppSettings.load(ctx);
        origin.searchPageSize="50";
        origin.driveApiKey="test-key";
        origin.treeUri="content://example.org/test";
        origin.autoEnabled=true;
        java.io.ByteArrayOutputStream data=new java.io.ByteArrayOutputStream();
        new PortableBackup().exportFile(ctx,PortableBackup.SETTINGS,data,origin);
        AppSettings target=AppSettings.load(ctx);
        target.autoEnabled=false;
        target.searchPageSize="20";
        new PortableBackup().importFile(ctx,PortableBackup.SETTINGS,new java.io.ByteArrayInputStream(data.toByteArray()),obj->{
            for(String key:new String[]{"driveApiKey","treeUri","autoEnabled"})assertFalse(obj.has(key));
            target.apply(obj);
        });
        assertEquals("50",target.searchPageSize);assertFalse(target.autoEnabled);
    }

    @Test public void preparedAndLegacyArchiveRowsFindAlternateSpellingsOffline() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        SearchArchive archive=SearchArchive.get(ctx);
        for(String source:new String[]{"bot","news","nigun","shmil"}) {
            Song song=new Song();song.source=source;song.id="qa:alternate-spelling";
            song.title="צפורים קטנות";song.artist="אוריאל רזנברג";
            if("bot".equals(source))song.driveId="fixtureAlternateSpelling123";
            try {
                archive.save(source,java.util.Collections.singletonList(song),0,0,false,()->false);
                for(boolean legacy:new boolean[]{false,true}) {
                    if(legacy)archive.getWritableDatabase().execSQL("UPDATE items SET words=? WHERE source=? AND id=?",
                            new Object[]{SongSearch.normalize(song.title+" "+song.artist),song.source,song.id});
                    java.util.List<Song> matches=new java.util.ArrayList<>();
                    archive.read(source,0,Long.MAX_VALUE,"ציפורים רוזנברג",()->false,matches::add,()->false);
                    assertEquals(source+" legacy="+legacy,1,matches.stream().filter(s->song.id.equals(s.id)).count());
                }
            } finally {
                for(String table:new String[]{"items","catalog_analysis","catalog_file_info"})
                    archive.getWritableDatabase().delete(table,"source=? AND id=?",new String[]{song.source,song.id});
            }
        }
    }

    // Sample the application process during the operation, rather than
    // interpreting endpoint samples as its actual peak. No renderer is included.
    private static final class ProcessSamples implements AutoCloseable {
        private final java.util.concurrent.atomic.AtomicBoolean running=new java.util.concurrent.atomic.AtomicBoolean(true);
        private final java.util.concurrent.atomic.AtomicLong peakPss=new java.util.concurrent.atomic.AtomicLong(),peakSwap=new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicInteger count=new java.util.concurrent.atomic.AtomicInteger();
        private final Thread worker;
        ProcessSamples() {
            worker=new Thread(()->{
                while(running.get()) {
                    android.os.Debug.MemoryInfo info=new android.os.Debug.MemoryInfo();android.os.Debug.getMemoryInfo(info);
                    peakPss.accumulateAndGet(info.getTotalPss(),Math::max);
                    String swap=info.getMemoryStat("summary.total-swap");
                    if(swap!=null&&!swap.isEmpty())try {peakSwap.accumulateAndGet(Long.parseLong(swap),Math::max);}catch(NumberFormatException ignored){}
                    count.incrementAndGet();
                    try{Thread.sleep(100);}catch(InterruptedException done){break;}
                }
            },"catalog-benchmark-sampler");
            worker.start();
        }
        public void close() throws InterruptedException {running.set(false);worker.interrupt();worker.join();}
        String report(){return " sampledPssPeakKiB="+peakPss.get()+" sampledSwapPeakKiB="+peakSwap.get()+" samples="+count.get();}
    }

    @Test public void measureOfflineNameSearchAndCheckLiteralReference() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        AppSettings settings=new AppSettings();
        settings.sourceBot=settings.sourceNews=settings.sourceNigun=settings.sourceShmil=true;
        settings.driveEnabled=false;
        SearchArchive archive=SearchArchive.get(ctx);
        Set<String> expected=new HashSet<>();
        try(android.database.Cursor c=archive.getReadableDatabase().rawQuery("SELECT item FROM items",null)) {
            while(c.moveToNext()) {
                Song s=Song.fromJson(new JSONObject(c.getString(0)));
                if((" "+SongSearch.normalize(s.title+" "+s.artist)+" ").contains(" ניגון "))expected.add(searchIdentity(s));
            }
        }
        Set<String> prior=null;
        for(int pass=0;pass<2;pass++) {
            long started=android.os.SystemClock.elapsedRealtime(),pss=android.os.Debug.getPss(),cpu=android.os.Debug.threadCpuTimeNanos();
            android.os.Debug.MemoryInfo before=new android.os.Debug.MemoryInfo();android.os.Debug.getMemoryInfo(before);
            long[] first={-1};
            SourceRepository.Result result;
            ProcessSamples samples=new ProcessSamples();
            try {
                result=new SourceRepository(ctx,settings,()->false).search("ניגון",(added,statuses,label)->{
                    if(first[0]<0&&!added.isEmpty())first[0]=android.os.SystemClock.elapsedRealtime()-started;
                });
            } finally {samples.close();}
            long elapsed=android.os.SystemClock.elapsedRealtime()-started;
            Set<String> actual=new HashSet<>();
            for(Song s:result.songs)actual.add(searchIdentity(s));
            assertTrue("Every literal whole word remains available",actual.containsAll(expected));
            assertFalse("Offline search must not attempt a network request",result.networkAttempted);
            assertTrue("At least one result must have been published",first[0]>=0);
            if(prior!=null)assertEquals(prior,actual);
            prior=actual;
            android.os.Debug.MemoryInfo after=new android.os.Debug.MemoryInfo();android.os.Debug.getMemoryInfo(after);
            android.util.Log.i("CatalogQA","NAME_BENCH cpuMs="+((android.os.Debug.threadCpuTimeNanos()-cpu)/1000000)+" swapBeforeKiB="+before.getMemoryStat("summary.total-swap")+" swapAfterKiB="+after.getMemoryStat("summary.total-swap")+" pass="+pass+" literal="+expected.size()+" results="+actual.size()+
                    " firstMs="+first[0]+" totalMs="+elapsed+" pssBeforeKiB="+pss+" pssAfterKiB="+android.os.Debug.getPss()+
                    " dbBytes="+ctx.getDatabasePath("search-archive.db").length()+" networkAttempted="+result.networkAttempted+samples.report());
        }
    }
    private static String searchIdentity(Song s) {
        return s.source+":"+("bot".equals(s.source)&&!s.driveId.isEmpty()?s.driveId:
                "shmil".equals(s.source)?MusicShmil.fileIdentity(s):s.id);
    }

    @Test public void botPromptOnlyForActualOverlappingPartialMonth() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Store store=Store.get(ctx); SearchArchive archive=SearchArchive.get(ctx);
        // The real catalog may now contain zero month-only records. Exercise the
        // same SQL and UI policy with a self-contained, temporary archive row.
        java.time.ZoneId sourceZone=java.time.ZoneId.of("Asia/Jerusalem");
        java.time.LocalDate firstDay=java.time.LocalDate.of(1971,3,1);
        java.time.LocalDate lastDay=firstDay.plusMonths(1).minusDays(1);
        long start=firstDay.atStartOfDay(sourceZone).toInstant().toEpochMilli();
        long end=lastDay.plusDays(1).atStartOfDay(sourceZone).toInstant().toEpochMilli()-1;
        Song fixture=new Song();
        fixture.source="bot";fixture.id="qa:isolated-month-precision";
        fixture.title="QA month precision";fixture.driveId="qaMonthPrecisionFixture";
        fixture.date=start;fixture.dateEnd=end;fixture.dateKind="archive-month";
        android.database.sqlite.SQLiteDatabase db=archive.getWritableDatabase();
        String[] key={fixture.source,fixture.id};
        try {
            assertFalse("No uncertainty without an overlapping month-only record",
                    archive.hasUncertainBotMonth(store,start+86400000L,start+86400000L*2-1,sourceZone));
            // This policy queries the items table directly; do not mutate the
            // real catalog's duplicate index, metadata, or coverage counters.
            db.execSQL("INSERT INTO items(source,id,start,end,item,words) VALUES(?,?,?,?,?,?)",
                    new Object[]{fixture.source,fixture.id,start,end,fixture.toJson().toString(),"qa month precision"});
            assertFalse(archive.hasUncertainBotMonth(store,start-86400000L*60,start-86400000L*59,sourceZone));
            assertFalse(archive.hasUncertainBotMonth(store,start,end,sourceZone));
            assertTrue(archive.hasUncertainBotMonth(store,start+86400000L,start+86400000L*2-1,sourceZone));
            AppSettings range=new AppSettings();range.sourceBot=true;range.continuousUpdates=false;range.dateMode="range";
            range.dateFrom=firstDay.toString();range.dateTo=lastDay.toString();
            String fullKey=BotRangePolicy.manualKey(range),fullPrevious=store.readState(fullKey,BotRangePolicy.ASK);
            try {
                store.state(fullKey,BotRangePolicy.ASK);
                assertFalse("A full source month must never require a choice because the device timezone differs",BotRangePolicy.requiresChoiceForDateSearch(store,range));
                range.dateTo=firstDay.plusDays(1).toString();
                String manual=BotRangePolicy.manualKey(range),automatic=BotRangePolicy.key(range);
                String previous=store.readState(manual,BotRangePolicy.ASK),autoPrevious=store.readState(automatic,BotRangePolicy.ASK);
                try {
                    store.state(manual,BotRangePolicy.ASK);store.state(automatic,BotRangePolicy.INCLUDE);
                    assertTrue("A genuine partial month still requires an inline choice",BotRangePolicy.requiresChoiceForDateSearch(store,range));
                    store.state(manual,BotRangePolicy.EXCLUDE);
                    assertTrue(BotRangePolicy.hasUncertainDateSearch(store,range));
                    assertFalse(BotRangePolicy.requiresChoiceForDateSearch(store,range));
                    assertEquals("Manual choice leaked into automatic updates",BotRangePolicy.INCLUDE,BotRangePolicy.choice(store,range));
                    store.state(manual,BotRangePolicy.INCLUDE);
                    assertEquals(BotRangePolicy.INCLUDE,BotRangePolicy.manualChoice(store,range));
                    range.dateTo=lastDay.minusDays(1).toString();
                    assertTrue("Partial source month silently treated as full",BotRangePolicy.hasUncertainDateSearch(store,range));
                    // Completing the publication day must remove the prompt
                    // without requiring an empty catalog or changing its rows.
                    fixture.date=firstDay.plusDays(1).atStartOfDay(sourceZone).toInstant().toEpochMilli();
                    fixture.dateEnd=0;fixture.dateKind="external-release";
                    db.execSQL("UPDATE items SET start=?,end=?,item=? WHERE source=? AND id=?",
                            new Object[]{fixture.date,fixture.date,fixture.toJson().toString(),fixture.source,fixture.id});
                    range.dateTo=firstDay.plusDays(1).toString();
                    store.state(manual,BotRangePolicy.ASK);
                    assertFalse("Exact dates must not require a month-only choice",BotRangePolicy.requiresChoiceForDateSearch(store,range));
                }finally{store.state(manual,previous);store.state(automatic,autoPrevious);}
            }finally{store.state(fullKey,fullPrevious);}
        }finally{
            db.delete("items","source=? AND id=?",key);
        }
    }
    @Test public void updateDetailsAreOptionalAndPersistAcrossUnrelatedEdits() throws Exception {
        AppSettings settings=new AppSettings();
        assertFalse(settings.lookupUpdateDetails);
        assertFalse(AppSettings.fromPersistedJson(new org.json.JSONObject()).lookupUpdateDetails);
        settings.apply(new org.json.JSONObject().put("lookupUpdateDetails",true).put("lookupSearchSizes",true));
        settings.apply(new org.json.JSONObject().put("theme","light"));
        assertTrue(settings.lookupUpdateDetails);
        assertTrue("Unrelated settings edit must not disable search enrichment",settings.lookupSearchSizes);
        assertTrue(AppSettings.fromPersistedJson(settings.toJson()).lookupUpdateDetails);
        assertFalse(AppSettings.fromPersistedJson(settings.toJson().put("lookupUpdateDetails",false)).lookupUpdateDetails);
    }
    @Test public void headerDetailsFillOnlyUnchangedSearchMembership() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Store store=Store.get(ctx);
        Song song=new Song();song.id="qa:search-header-details";song.source="nigun";song.title="Header details";
        song.url="https://example.com/header.mp3";song.revision="a";
        String query="qa header details";
        store.beginSearch(query);
        try{
            store.appendSearchResults(query,java.util.Collections.singletonList(song),null,"");
            long now=System.currentTimeMillis();
            assertFalse(store.applySearchDetails(query,song,10000,9000,now,()->false));
            Song wrong=Song.fromJson(song.toJson());wrong.revision="b";
            assertFalse(store.applySearchDetails(query,wrong,10000,9000,now,()->true));
            wrong.revision="a";wrong.source="news";
            assertFalse(store.applySearchDetails(query,wrong,10000,9000,now,()->true));
            assertTrue(store.applySearchDetails(query,song,10000,9000,now,()->true));
            Song saved=store.searchSizeCandidate(query,song.id);
            assertEquals(10000,saved.size);assertEquals(9000,saved.durationMs);
            assertEquals(now,saved.durationCheckedAt);
            assertEquals("audio-container-header",saved.fileEvidence.getJSONArray("durationMs").getString(1));
            assertFalse(store.applySearchDetails(query,song,10001,8000,now+1,()->true));
            assertTrue(store.applySearchDetails(query,song,10000,8000,now+1,()->true));
            assertEquals(9000,store.searchSizeCandidate(query,song.id).durationMs);
            store.recordProbedDetails(song,10000,9000,now);
            store.appendSearchResults(query,java.util.Collections.singletonList(song),null,"");
            assertEquals(9000,store.searchSizeCandidate(query,song.id).durationMs);
            assertFalse(SearchSizeResolver.durationDue(store.searchSizeCandidate(query,song.id),now));
            store.clearSearch();
            assertFalse(store.applySearchDetails(query,song,10000,9000,now,()->true));
        }finally{store.clearSearch();}
    }
    @Test public void repeatedRowsWithinAndAcrossBatchesRetainMeasurements()throws Exception{
        Store db=Store.get(InstrumentationRegistry.getInstrumentation().getTargetContext());
        String query="qa batch";
        java.util.List<Song> rows=new java.util.ArrayList<>();
        for(int i=0;i<130;i++){
            Song row=new Song();
            row.source="nigun";row.id="qa:batch-"+(i==1||i==128?0:i);
            row.url="https://example.org/"+row.id+".mp3";row.title="Song "+i;
            if(i==0)row.size=75000;
            rows.add(row);
        }
        try{
            db.beginSearch(query);
            db.appendSearchResults(query,rows,null,"");
            Song refreshed=db.searchSizeCandidate(query,"qa:batch-0");
            assertEquals(75000,refreshed.size);
            assertEquals("Song 128",refreshed.title);
            AppSettings settings=new AppSettings();settings.filterDuplicates=false;
            assertEquals(128,db.visibleSearchCount(settings,query));
            assertEquals(0,db.visibleSearchCount(settings,"stale query"));
            // Finish with a changed membership, reusing files already in the store.
            db.mergeSearchResults(query,java.util.Arrays.asList(rows.get(129),rows.get(128)),new org.json.JSONArray());
            assertEquals(2,db.visibleSearchCount(settings,query));
            assertEquals(75000,db.searchSizeCandidate(query,"qa:batch-0").size);
            assertEquals("Song 128",db.searchSizeCandidate(query,"qa:batch-0").title);
        }finally{db.clearSearch();}
    }
    @Test public void savedResultsIncludeEveryPageAndSurviveClearingAndRenaming() throws Exception {
        Store db=Store.get(InstrumentationRegistry.getInstrumentation().getTargetContext());
        String query="qa saved list";
        java.util.List<Song> all=new java.util.ArrayList<>();
        for(int i=0;i<67;i++){
            Song row=new Song();row.id="qa:snapshot-"+i;row.source="nigun";
            row.title="Snapshot "+i;row.date=100+i;all.add(row);
        }
        long id=-1;
        try{
            db.beginSearch(query);
            db.appendSearchResults(query,all,null,"");
            assertFalse(db.saveList("unfinished",query,"oldest"));
            db.mergeSearchResults(query,all,new org.json.JSONArray());
            assertFalse(db.saveList("  ",query,"oldest"));
            assertTrue(db.saveList("first",query,"oldest"));
            id=db.savedLists().get(0).id;
            assertTrue(db.changeList(id,"renamed"));
            assertEquals("renamed",db.savedLists().get(0).name);
            assertEquals("oldest",db.savedLists().get(0).sort);
            android.content.Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
            java.io.ByteArrayOutputStream backup=new java.io.ByteArrayOutputStream();
            new PortableBackup().exportFile(ctx,PortableBackup.SEARCHES,backup);
            byte[] data=backup.toByteArray();
            int prior=db.savedLists().size();
            try{
                new PortableBackup().importFile(ctx,PortableBackup.SEARCHES,new java.io.ByteArrayInputStream(data,0,data.length-10),values->fail());
                fail("Truncated backup accepted");
            }catch(java.io.IOException expected){assertEquals(prior,db.savedLists().size());}
            new PortableBackup().importFile(ctx,PortableBackup.SEARCHES,new java.io.ByteArrayInputStream(data),values->fail());
            Store.SavedList copy=db.savedLists().get(0);
            assertEquals("renamed (2)",copy.name);
            assertTrue(db.restoreList(copy.id));
            assertEquals(67,db.searchResultCount());
            for(Store.SavedList saved:db.savedLists())if(saved.id>id)db.changeList(saved.id,null);
            db.clearSearch();
            assertNull(db.song(all.get(66).id));
            assertTrue(db.restoreList(id));
            assertEquals(67,db.searchResultCount());
            assertEquals(query,db.searchQuery());
            assertEquals("Snapshot 66",db.song(all.get(66).id).title);
            AppSettings options=new AppSettings();
            for(int offset=0;offset<67;offset+=20){
                Store.SongPage page=db.nativeSearchPage(options,offset,"oldest",20);
                assertEquals(Math.min(20,67-offset),page.rows.length());
                for(int i=0;i<page.rows.length();i++)
                    assertEquals(all.get(offset+i).id,page.rows.getJSONObject(i).getString("id"));
            }
            db.beginSearch("another query");
            assertFalse(db.restoreList(id));
            db.clearSearch();
            assertTrue(db.restoreList(id));
            assertTrue(db.changeList(id,null));
            assertFalse(db.restoreList(id));
            assertEquals(0,android.database.DatabaseUtils.longForQuery(db.getReadableDatabase(),
                    "SELECT count(*) FROM saved_rows WHERE list_id=CAST(? AS INTEGER)",new String[]{Long.toString(id)}));
            assertEquals(67,db.searchResultCount());
        }finally{if(id>0)db.changeList(id,null);db.clearSearch();}
    }

    @Test public void searchSortAndClearOnlyAffectSearchMembership() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Store store=Store.get(ctx);AppSettings settings=AppSettings.load(ctx);
        Song first=new Song();first.id="qa:sort-first";first.source="nigun";first.title="Alpha";first.artist="Zeta";first.size=200;first.durationMs=3000;first.date=100;
        Song second=new Song();second.id="qa:sort-second";second.source="nigun";second.title="Beta";second.artist="Alpha";second.size=100;second.durationMs=1000;second.date=200;
        Song unknown=new Song();unknown.id="qa:sort-unknown";unknown.source="nigun";unknown.title="Unknown";
        store.beginSearch("qa sort");
        try {
            store.appendSearchResults("qa sort",java.util.Arrays.asList(first,unknown,second),null,"");
            for(String sort:new String[]{"artist","smallest","shortest","newest"}) {
                Store.SongPage page=store.searchPage(settings,40,sort);
                assertEquals(sort,second.id,page.rows.getJSONObject(0).getString("id"));
                assertEquals(unknown.id,page.rows.getJSONObject(2).getString("id"));
            }
            assertEquals(first.id,store.searchPage(settings,40,"largest").rows.getJSONObject(0).getString("id"));
            store.clearSearch();
            assertEquals("",store.searchQuery());assertEquals(0,store.searchResultCount());
            assertNull("Unused search-only placeholders are reclaimed",store.song(first.id));
            assertTrue(SearchArchive.get(ctx).count("nigun")>=9552);
        } finally {store.clearSearch();store.getWritableDatabase().delete("songs","id IN (?,?,?)",new String[]{first.id,second.id,unknown.id});}
    }

    @Test public void mixedIndexRetainsCandidatesAndRejectsStaleStamps() throws Exception {
        java.io.File file=java.io.File.createTempFile("snapshot-", ".db",
                InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir());
        String version=CatalogAnalysis.SNAPSHOT_FORMAT+"-"+new String(new char[64]).replace((char)0,'a');
        String prior=PreparedDuplicates.useThreadGeneration(version);
        try(android.database.sqlite.SQLiteDatabase archive=android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file,null)){
            archive.execSQL(PreparedDuplicates.CREATE);archive.execSQL(PreparedDuplicates.KEYS);
            Song fresh=fixture("fresh","news","Morning Light","Blue River",200000);
            Song same=fixture("record","bot",fresh.title,fresh.artist,200000);
            Song other=fixture("other","bot","Winter Garden","Silver Mountains",450000);
            other.size=4567890;
            java.util.List<Song> rows=java.util.Arrays.asList(fresh,same,other);
            java.util.Map<String,String> stamps=new java.util.HashMap<>();
            java.util.Map<Long,byte[]> keys=new java.util.HashMap<>();
            for(int n=1;n<=2;n++){
                Song song=rows.get(n);
                song.duplicateStamp=PreparedDuplicates.stamp(song,version,n,n);
                stamps.put(song.id,Integer.toString(n));
                archive.execSQL("INSERT INTO catalog_duplicate_index VALUES(?,?,?,?,?,?)",
                        new Object[]{song.source,song.id,song.duplicateStamp,n,n,n});
                for(long hash:PreparedDuplicates.keys(song,CatalogAnalysis.profile(song)))
                    keys.put(hash,CatalogPostings.replaceAndAppend(keys.get(hash),0,n));
            }
            for(java.util.Map.Entry<Long,byte[]> entry:keys.entrySet())
                archive.execSQL("INSERT INTO catalog_duplicate_postings VALUES(?,?)",new Object[]{entry.getKey(),entry.getValue()});
            Set<String> outside=ArchiveDuplicateIndex.outsideMetadataCandidates(archive,rows,stamps);
            assertFalse(outside.contains(same.id));assertTrue(outside.contains(other.id));
            archive.beginTransactionNonExclusive();
            try{
                archive.execSQL("DELETE FROM catalog_duplicate_index");
                assertEquals(outside,SearchArchive.readCommittedCandidates(file,rows,stamps));
            }finally{archive.endTransaction();}
            java.util.List<RecordingGroups.Membership> full=RecordingGroups.compile(rows,stamps);
            java.util.List<RecordingGroups.Membership> indexed=RecordingGroups.compile(rows,stamps,
                    java.util.Collections.emptyMap(),java.util.Collections.emptyMap(),outside);
            for(int n=0;n<rows.size();n++){
                assertEquals(full.get(n).smart,indexed.get(n).smart);
                assertEquals(full.get(n).exact,indexed.get(n).exact);
            }
            other.title=fresh.title;
            assertTrue(ArchiveDuplicateIndex.outsideMetadataCandidates(archive,rows,stamps).isEmpty());
        }finally{
            PreparedDuplicates.restoreThreadGeneration(prior);
            android.database.sqlite.SQLiteDatabase.deleteDatabase(file);
        }
    }

    @Test public void groupedSearchShowsPreferredCopyAndRetainsAlternatives() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Store store=Store.get(ctx); AppSettings settings=new AppSettings();
        settings.sourceBot=settings.sourceNews=settings.sourceNigun=settings.sourceShmil=true;
        Song first=new Song();first.id="qa:group-first";first.source="nigun";first.title="Morning Lanterns";first.artist="Daniel Moran";first.size=400;first.durationMs=123000;
        Song second=new Song();second.id="qa:group-second";second.source="news";second.title=first.title;second.artist=first.artist;second.size=500;second.durationMs=123000;
        Song distinct=new Song();distinct.id="qa:group-distinct";distinct.source="news";distinct.title=first.title+" (Live)";distinct.artist=first.artist;distinct.size=600;distinct.durationMs=900000;
        for(Song song:java.util.Arrays.asList(first,second,distinct))CatalogAnalysis.prepare(song);
        settings.preferSmaller=false;
        store.beginSearch("qa grouped");
        try {
            store.appendSearchResults("qa grouped",java.util.Arrays.asList(first,second,distinct),null,"");
            android.database.sqlite.SQLiteDatabase db=store.getWritableDatabase();
            db.beginTransaction();
            try{
                db.execSQL("CREATE TEMP TABLE checked_groups(id TEXT PRIMARY KEY, representative TEXT, priority INTEGER)");
                for(int limit:new int[]{0,1,512}){
                    db.execSQL("DELETE FROM checked_groups");
                    assertEquals(1,SearchGrouping.ranked(db,"qa grouped",settings,"checked_groups",false,limit));
                    try(android.database.Cursor c=db.rawQuery("SELECT id,representative FROM checked_groups",null)){
                        assertTrue(c.moveToFirst());
                        assertEquals(second.id,c.getString(0));assertEquals(first.id,c.getString(1));
                    }
                }
            }finally{db.endTransaction();}
            Store.SongPage page=store.searchPage(settings,40,"largest");
            assertEquals(3,page.info.getInt("rawTotal"));
            assertEquals(2,page.info.getInt("total"));
            assertEquals(distinct.id,page.rows.getJSONObject(0).getString("id"));
            assertEquals(first.id,page.rows.getJSONObject(1).getString("id"));
            assertEquals(second.id,page.rows.getJSONObject(1).getJSONArray("catalogAlternatives").getJSONObject(0).getString("id"));
        } finally {store.clearSearch();}
    }
    @Test public void missingMetadataAndLiteralQueryChecksHaveIndependentDurableCooldowns() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Store store=Store.get(ctx);long now=System.currentTimeMillis();
        Song song=fixture("missing-cooldown","nigun","Fixture","Unrelated",0);
        song.url+="?test="+now;
        assertFalse(store.recentMissingProbe(song,false,now));
        store.recordMissingProbe(song,false,now);
        assertTrue(store.recentMissingProbe(song,false,now+1000));
        assertFalse(store.recentMissingProbe(song,true,now+1000));
        song.revision="new";assertFalse(store.recentMissingProbe(song,false,now+1000));
        song.revision="";assertFalse(store.recentMissingProbe(song,false,now+24L*60*60*1000));
        SearchArchive archive=SearchArchive.get(ctx);
        String query="qa literal observation "+now;
        archive.markNameObservation("nigun",query,now);
        assertTrue(archive.recentNameObservation("nigun",query,now+1000,60000));
        assertFalse(archive.recentNameObservation("nigun",query,now+60001,60000));
        assertFalse(archive.recentNameObservation("news",query,now+1000,60000));
    }
    @Test public void packagedByteIdenticalMirrorsRetainPlaybackAndDownloadLinks() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Store store=Store.get(ctx);
        AppSettings settings=new AppSettings();settings.sourceBot=true;
        settings.fallbackPlayback=false;settings.fallbackDownload=false;
        java.util.Map<java.util.List<String>,java.util.List<Song>> groups=new java.util.HashMap<>();
        try(android.database.Cursor c=SearchArchive.get(ctx).getReadableDatabase().rawQuery(
                "SELECT item FROM items WHERE source='bot' AND instr(item,'sha256')>0",null)){
            while(c.moveToNext()){
                Song item=Song.fromJson(new JSONObject(c.getString(0)));
                java.util.List<String> key=SourceFallback.mirrorKey(item);
                if(key!=null)groups.computeIfAbsent(key,unused->new java.util.ArrayList<>()).add(item);
            }
        }
        int checked=0,differentDates=0;
        String query="qa verified public mirrors";
        for(java.util.List<Song> group:groups.values()){
            if(group.size()<2)continue;
            store.beginSearch(query);
            try{
                store.appendSearchResults(query,group,null,"");
                Store.SongPage page=store.searchPage(settings,40,"largest");
                assertEquals(group.size(),page.info.getInt("rawTotal"));
                assertEquals(1,page.info.getInt("total"));
                String id=page.rows.getJSONObject(0).getString("id");
                assertFalse(page.rows.getJSONObject(0).has("catalogAlternatives"));
                assertEquals(0,store.nativeSearchAlternatives(settings,query,id,0).rows.length());
                for(boolean download:new boolean[]{false,true}){
                    SourceFallback chain=new SourceFallback();chain.tried(store.previewSong(id,query));
                    Song backup=store.fallbackSearchSong(settings,query,id,chain,download);
                    assertNotNull(id,backup);assertTrue(chain.backup(backup));assertNotEquals(id,backup.id);
                }
                if(group.get(0).date!=group.get(1).date)differentDates++;
                checked++;
            }finally{store.clearSearch();}
        }
        assertTrue("Missing full file evidence",checked>0);
        System.out.println("SHIRBOT_MIRRORS verified="+checked+" differentDates="+differentDates);
    }

    @Test public void identicalSameSiteFilesAreHiddenButRetriedInBothPaths() throws Exception {
        Store store=Store.get(InstrumentationRegistry.getInstrumentation().getTargetContext());
        AppSettings settings=new AppSettings();settings.sourceBot=true;
        settings.fallbackPlayback=false;settings.fallbackDownload=false;
        String query="qa identical mirrors";
        java.util.List<Song> copies=new java.util.ArrayList<>();
        for(int i=0;i<3;i++){
            Song song=fixture("mirror"+i,"bot","מנגינת הלב לבדיקה","אברהם כהן",187000);
            song.date=1700000000000L+i*100L*86400000L;
            song.observedMd5="123456789abcdef0123456789abcdef0";
            song.fileEvidence=new JSONObject().put("sha256",new org.json.JSONArray()
                    .put(song.observedMd5+song.observedMd5).put(song.size).put(song.observedMd5).put(1));
            CatalogAnalysis.prepare(song);copies.add(song);
        }
        store.beginSearch(query);
        try{
            store.appendSearchResults(query,copies,null,"");
            Store.SongPage page=store.searchPage(settings,40,"largest");
            assertEquals(3,page.info.getInt("rawTotal"));assertEquals(1,page.info.getInt("total"));
            JSONObject row=page.rows.getJSONObject(0);
            assertFalse(row.has("catalogAlternatives"));
            String id=row.getString("id");
            assertEquals(0,store.nativeSearchAlternatives(settings,query,id,0).rows.length());
            for(boolean download:new boolean[]{false,true}){
                SourceFallback chain=new SourceFallback();chain.tried(store.previewSong(id,query));
                for(int n=0;n<2;n++){
                    Song next=store.fallbackSearchSong(settings,query,id,chain,download);
                    assertNotNull(next);assertTrue(chain.backup(next));chain.tried(next);
                }
                assertNull(store.fallbackSearchSong(settings,query,id,chain,download));
            }
        }finally{store.clearSearch();}
    }
    @Test public void threeProviderSerialsKeepBothAlternativesAndShowMeasuredDetails() throws Exception {
        Store store=Store.get(InstrumentationRegistry.getInstrumentation().getTargetContext());
        AppSettings settings=new AppSettings();settings.sourceBot=true;
        String query="qa provider transfer";
        java.util.List<Song> copies=new java.util.ArrayList<>();
        for(int i=0;i<3;i++){
            Song song=fixture("provider"+i,"bot","מנגינת הלב לבדיקה","אברהם כהן",0);
            Song previous=Song.fromJson(song.toJson());
            previous.durationMs=187000;previous.url="https://example.com/prior"+i;
            song.size=0;song.restoreBotDetails(previous);
            assertTrue(song.priorBotDetails);
            CatalogAnalysis.prepare(song);copies.add(song);
        }
        store.beginSearch(query);
        try {
            store.appendSearchResults(query,copies,null,"");
            Store.SongPage page=store.searchPage(settings,40,"largest");
            assertEquals(3,page.info.getInt("rawTotal"));
            assertEquals(1,page.info.getInt("total"));
            assertEquals(2,page.rows.getJSONObject(0).getJSONArray("catalogAlternatives").length());
            JSONObject first=store.searchSizeCandidate(query,copies.get(0).id).toJson();
            String shown=NativeUi.resultDetails(first);
            assertTrue(shown,shown.contains("3:07"));
            first.remove("priorBotDetails");
            assertEquals(shown,NativeUi.resultDetails(first));
            assertTrue(store.applySearchDetails(query,copies.get(0),2097152,191000,System.currentTimeMillis(),()->true));
            Song saved=store.searchSizeCandidate(query,copies.get(0).id);
            assertEquals(191000,saved.durationMs);assertFalse(saved.priorBotDetails);
        } finally {store.clearSearch();}
    }
    @Test public void sameBotCopiesFromArchiveAndLiveResultsKeepAnAlternative() throws Exception {
        Song archived=fixture("qa:bot-archive","bot","נחמן פילמר - סט ווקאלי חסידי תשפ״ו","נחמן פילמר",5839000);
        Song live=fixture("qa:bot-live","bot","03. סט ווקאלי חסידי","נחמן פילמר",5846000);
        verifyArchiveAndSearch(archived,live);
    }
    @Test public void mixedArtistCreditsInNativeResultsAndPreparedArchive() throws Exception {
        Song archived=fixture("qa:mixed-old","bot","שושנת יעקב לבדיקה - דודי קאליש ומוטי פיקסלר.mp3","דודי קאליש",414452);
        Song live=fixture("qa:mixed-new","bot","שושנת יעקב לבדיקה","מוטי פיקסלר & דודי קאליש",419452);
        verifyArchiveAndSearch(archived,live);
    }
    @Test public void bilingualAliasesInLiveResultsAndPreparedArchive() throws Exception {
        Song hebrew=fixture("qa:bilingual-1","bot","ברכת הבית לבדיקה","יעקב שוואקי",205000);
        Song english=fixture("qa:bilingual-2","bot","ברכת הבית לבדיקה","Yaakov Shwekey",219000);
        verifyArchiveAndSearch(hebrew,english);
    }
    @Test public void copyMarkerAndAdditionalArtistSpellingInNativeResults() throws Exception {
        Song original=fixture("qa:spelling-a","bot","ברכת הלב לבדיקה","יעקב שוואקי",218000);
        Song copied=fixture("qa:spelling-b","bot","ברכת הלב לבדיקה - עותק 2.mp3","Jacob Shwekey",218100);
        verifyArchiveAndSearch(original,copied);
    }
    @Test public void omittedVocalMarkerWithLongVideoIntroAndCloseRelease() throws Exception {
        Song a=fixture("qa:caption-a","bot","07 - אורי כהן - מחר בהיר [media.example.org]","אורי כהן",190000);
        Song b=fixture("qa:caption-b","bot","מחר בהיר - ווקאלי","אורי כהן & דני לוי",257000);
        a.date=1700000000000L;b.date=a.date+9L*86400000;
        a.dateKind=b.dateKind="published";
        verifyArchiveAndSearch(a,b);
    }
    private void verifyArchiveAndSearch(Song archived,Song live) throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        SearchArchive archive=SearchArchive.get(ctx);
        Store store=Store.get(ctx);
        AppSettings settings=new AppSettings();
        settings.sourceBot=true;
        live.size=9500000;
        String query="qa bot duplicate";
        try{
            archive.save("bot",java.util.Collections.singletonList(archived),0,0,false,()->false);
            for(int phase=0;phase<2;phase++){
                if(phase==1){
                    archive.save("bot",java.util.Collections.singletonList(live),0,0,false,()->false);
                    assertFalse(PreparedDuplicates.group(archived,false).isEmpty());
                    assertEquals(PreparedDuplicates.group(archived,false),PreparedDuplicates.group(live,false));
                }
                store.beginSearch(query);
                store.appendSearchResults(query,java.util.Arrays.asList(archived,live),null,"");
                store.finishSearch(query,"complete","fixture");
                assertEquals(1,store.visibleSearchCount(settings,query));
                Store.SongPage page=store.nativeSearchPage(settings,0,"relevance");
                assertEquals(2,page.info.getInt("rawTotal"));
                assertEquals(1,page.info.getInt("total"));
                assertEquals(1,page.rows.getJSONObject(0).getInt("catalogAlternativeCount"));
                store.clearSearch();
            }
        }finally{
            store.clearSearch();
            removePreparedFixture(archive.getWritableDatabase(),archived);
            removePreparedFixture(archive.getWritableDatabase(),live);
        }
    }
    @Test public void unrelatedRecordsAreSearchableBeforeAndAfterBackgroundIndex()throws Exception{
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        SearchArchive archive=SearchArchive.get(ctx);
        android.database.sqlite.SQLiteDatabase db=archive.getWritableDatabase();
        Song song=fixture("deferred","news","מנגינתזריחה","בדיקהכסופה",146000);
        song.dateKind="publication";
        song.date=java.time.Instant.parse("2026-12-23T23:45:00Z").toEpochMilli();
        String[] identity={song.source,song.id};
        try{
            archive.saveDiscovery(song.source,java.util.Collections.singletonList(song),s->false,()->false);
            for(int pass=0;pass<2;pass++){
                java.util.List<Song> rows=new java.util.ArrayList<>();
                archive.read("news",0,Long.MAX_VALUE,"מנגינתזריחה",()->false,
                        s->{if(s.id.equals(song.id))rows.add(s);},()->false);
                assertEquals(1,rows.size());
                assertEquals(java.time.Instant.parse("2026-12-23T22:00:00Z").toEpochMilli(),rows.get(0).date);
                if(pass==0){
                    archive.resumeIndexing();
                    long limit=android.os.SystemClock.elapsedRealtime()+60000;
                    while(android.database.DatabaseUtils.longForQuery(db,"SELECT count(*) FROM pending_groups WHERE source=? AND id=?",identity)>0){
                        assertTrue(android.os.SystemClock.elapsedRealtime()<limit);
                        android.os.SystemClock.sleep(100);
                    }
                }else assertFalse(PreparedDuplicates.indexKey(rows.get(0)).isEmpty());
            }
        }finally{
            db.delete("pending_groups","source=? AND id=?",identity);
            removePreparedFixture(db,song);
        }
    }
    @Test public void preparedArchiveClassifiesEveryRowAndIndexesOnlyChangedObservations() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        SearchArchive archive=SearchArchive.get(ctx);
        android.database.sqlite.SQLiteDatabase db=archive.getWritableDatabase();
        long itemCount,classified;
        try(android.database.Cursor c=db.rawQuery("SELECT count(*) FROM items",null)){assertTrue(c.moveToFirst());itemCount=c.getLong(0);}
        try(android.database.Cursor c=db.rawQuery("SELECT count(*) FROM items i JOIN catalog_duplicate_index d USING(source,id)",null)){assertTrue(c.moveToFirst());classified=c.getLong(0);}
        assertTrue("Packaged duplicate index not installed",classified>=25835);
        // Prior test-only locally observed rows may exist; every packaged
        // identity is classified, and new observations below must be durable.
        assertTrue(itemCount>=classified);
        Song first=fixture("prepared-index-first","nigun","שירת המלך","אברהם כהן",120000);
        Song second=fixture("prepared-index-second","news","שירת המלך","אברהם כהן",120100);
        first.title+=" בדיקת מפתח";second.title=first.title;
        archive.save(first.source,java.util.Collections.singletonList(first),0,0,false,()->false);
        archive.save(second.source,java.util.Collections.singletonList(second),0,0,false,()->false);
        try{
            assertFalse(PreparedDuplicates.group(first,false).isEmpty());
            assertEquals(PreparedDuplicates.group(first,false),PreparedDuplicates.group(second,false));
            assertNotEquals(PreparedDuplicates.group(first,true),PreparedDuplicates.group(second,true));
            String stamp=second.duplicateStamp;
            archive.save(second.source,java.util.Collections.singletonList(second),0,0,false,()->false);
            assertEquals("Unchanged record was reclassified",stamp,second.duplicateStamp);
            // A changed duration refreshes the stamp without splitting the recording.
            second.durationMs=900000;
            archive.save(second.source,java.util.Collections.singletonList(second),0,0,false,()->false);
            assertEquals(PreparedDuplicates.group(first,false),PreparedDuplicates.group(second,false));
            Store store=Store.get(ctx);AppSettings settings=new AppSettings();
            settings.sourceNigun=settings.sourceNews=true;
            Song copy=Song.fromJson(first.toJson());
            Song alias=fixture("prepared-index-alias","news",first.title,first.artist,first.durationMs);
            archive.save(alias.source,java.util.Collections.singletonList(alias),0,0,false,()->false);
            try{
                String query="qa prepared duplicates";
                store.beginSearch(query);
                store.appendSearchResults(query,java.util.Arrays.asList(copy,alias),null,"");
                store.finishSearch(query,"complete","fixture");
                Store.SongPage page=store.nativeSearchPage(settings,0,"relevance");
                assertEquals(1,page.info.getInt("total"));
                assertEquals(1,page.rows.length());
                assertEquals(1,page.rows.getJSONObject(0).getInt("catalogAlternativeCount"));
            }finally{store.clearSearch();removePreparedFixture(db,alias);}
        }finally{removePreparedFixture(db,first);removePreparedFixture(db,second);}
    }
    private static void removePreparedFixture(android.database.sqlite.SQLiteDatabase db,Song song){
        String[] identity={song.source,song.id};
        // The monotonic posting number is never reused. Test cleanup removes
        // the authoritative membership; any old posting cannot resolve.
        for(String table:new String[]{"catalog_duplicate_index","catalog_analysis","catalog_file_info","items"})db.delete(table,"source=? AND id=?",identity);
    }
    @Test public void nativeGroupingFindsAliasesBeforePaginationAndSorting() throws Exception {
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        Store store=Store.get(ctx);AppSettings settings=new AppSettings();
        settings.sourceBot=settings.sourceNews=settings.sourceNigun=settings.sourceShmil=true;
        Song preferred=fixture("alias-preferred","nigun","כוכב קטן","נועם ארבל",123000);
        Song transliterated=fixture("alias-other","news","Kokhav Katan","Noam Arbel",123000);
        Song longer=fixture("alias-long","news","כוכב קטן","נועם ארבל",900000);
        Song driveOne=fixture("drive-one","bot","Recording A","Artist A",200000);
        Song driveTwo=fixture("drive-two","bot","Alternate file label","",200000);
        driveOne.driveId=driveTwo.driveId="qaSharedDriveId";
        java.util.ArrayList<Song> sample=new java.util.ArrayList<>();
        sample.add(preferred);sample.add(longer);sample.add(driveOne);
        for(int i=0;i<42;i++)sample.add(fixture("filler-"+i,"shmil","Fixture song "+i,"Unrelated Artist "+i,340000L+i*60000L));
        sample.add(transliterated);sample.add(driveTwo);
        for(Song song:sample){CatalogAnalysis.prepare(song);CatalogAnalysis.trimForSearch(song);}
        // Primary metadata group keys differ between Hebrew and Latin names.
        assertNotEquals(preferred.catalogAnalysis.optString("group"),transliterated.catalogAnalysis.optString("group"));
        assertTrue(MusicIdentity.compare(CatalogAnalysis.profile(preferred),CatalogAnalysis.profile(transliterated)).automaticMatch());
        String query="qa global duplicates";
        store.beginSearch(query);
        try{
            store.appendSearchResults(query,sample,null,"");
            store.finishSearch(query,"complete","fixture");
            for(String sort:new String[]{"relevance","title","newest","largest"}){
                Store.SongPage first=store.nativeSearchPage(settings,0,sort);
                Store.SongPage second=store.nativeSearchPage(settings,40,sort);
                assertEquals(sample.size(),first.info.getInt("rawTotal"));
                java.util.Set<String> shown=new java.util.HashSet<>();
                for(Store.SongPage page:java.util.Arrays.asList(first,second))
                    for(int i=0;i<page.rows.length();i++)assertTrue(shown.add(page.rows.getJSONObject(i).getString("id")));
                assertTrue("Hebrew representative missing",shown.contains(preferred.id));
                assertFalse("Transliterated duplicate leaked",shown.contains(transliterated.id));
                assertFalse("Duration alone split an alias",shown.contains(longer.id));
                assertEquals("Exact Drive alias must have one representative",1,(shown.contains(driveOne.id)?1:0)+(shown.contains(driveTwo.id)?1:0));
                assertEquals(shown.size(),first.info.getInt("total"));
            }
            Store.SongPage alternate=store.nativeSearchAlternatives(settings,query,preferred.id,0);
            assertEquals(2,alternate.rows.length());
            java.util.Set<String> ids=new java.util.HashSet<>();
            for(int i=0;i<alternate.rows.length();i++)ids.add(alternate.rows.getJSONObject(i).getString("id"));
            assertTrue(ids.contains(transliterated.id));
            assertTrue(ids.contains(longer.id));
            assertEquals("One exact alias also in pending Home grouping",1,UpdateQueue.alternativeIds(java.util.Arrays.asList(driveOne,driveTwo),settings).size());
            settings.duplicateMode="content";
            Store.SongPage exactOnly=store.nativeSearchPage(settings,0,"relevance");
            assertEquals("Content-only policy keeps different metadata spellings",sample.size()-1,exactOnly.info.getInt("total"));
            android.database.sqlite.SQLiteDatabase db=store.getWritableDatabase();
            db.beginTransaction();
            try(android.database.Cursor scratch=db.rawQuery("SELECT COUNT(*) FROM sqlite_temp_master WHERE name='native_search_order_scratch'",null)){
                assertTrue(scratch.moveToFirst());
                assertEquals("Transient ordered identity table must be removed",0,scratch.getInt(0));
                db.setTransactionSuccessful();
            }finally{db.endTransaction();}
        }finally{store.clearSearch();}
    }
    private static Song fixture(String id,String source,String title,String artist,long duration){
        Song song=new Song();song.id="qa:global-group:"+id;song.source=source;song.title=title;song.artist=artist;
        song.durationMs=duration;song.size=2097152;song.url="https://example.com/"+id+".mp3";return song;
    }
    @Test public void offlineMonthReturnsFourSourcesTwiceWithoutChangingDownloadHistory() throws Exception {
        Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
        AppSettings settings = new AppSettings();
        settings.sourceBot = settings.sourceNews = settings.sourceNigun = settings.sourceShmil = true;
        settings.driveEnabled = false;
        SourceRepository repository = new SourceRepository(ctx, settings, () -> false);
        String key = SongSearch.parseRequest(new JSONObject().put("mode","dates")
                .put("dateFrom","2026-10-12").put("dateTo","2026-11-10"));
        Set<String> before = null;
        SearchArchive archive = SearchArchive.get(ctx);
        // Verify all historical data is already installed before the first search.
        assertTrue("Packaged Bot catalog",archive.count("bot")>=9000);
        try(android.database.Cursor c=archive.getReadableDatabase().rawQuery("SELECT (SELECT count(*) FROM items WHERE id<>'qa:retained-live-catalog'),(SELECT count(*) FROM catalog_analysis WHERE id<>'qa:retained-live-catalog')",null)) {
            assertTrue(c.moveToFirst());assertEquals("All source profiles are prebuilt",c.getLong(0),c.getLong(1));
        }
        java.util.List<Song> probe=new java.util.ArrayList<>();
        archive.read("news",0,Long.MAX_VALUE,"ניגון",()->false,probe::add,()->probe.size()>=1);
        assertFalse(probe.isEmpty());
        Song observed=probe.get(0);
        assertFalse("Prepared identity membership missing",PreparedDuplicates.group(observed,false).isEmpty());
        assertNull("Ordinary archive result unnecessarily loaded a full matching profile",observed.catalogAnalysis);
        // The original build-host profile still exists for the exceptional
        // comparison with a new recording or the user's library.
        try(android.database.Cursor profile=archive.getReadableDatabase().rawQuery(
                "SELECT analysis FROM catalog_analysis WHERE source=? AND id=?",new String[]{observed.source,observed.id})){
            assertTrue(profile.moveToFirst());Song copy=Song.fromJson(observed.toJson());
            CatalogAnalysis.attach(copy,profile.getString(0));assertNotNull(CatalogAnalysis.cached(copy));
        }
        long originalSize=observed.size;
        long testSize=originalSize>0?originalSize:1234567L;
        archive.recordSize(observed,testSize);
        probe.clear();
        archive.read("news",0,Long.MAX_VALUE,"ניגון",()->false,probe::add,()->probe.size()>=1);
        assertEquals("Same identity retains an exact observed size",testSize,probe.get(0).size);
        assertTrue(probe.get(0).sizeCheckedAt>0);
        assertTrue("Packaged News catalog",archive.count("news")>=5131);
        assertTrue("News snapshot name coverage",archive.coversName("news","snapshot-qa",false));
        java.time.ZoneId israel=java.time.ZoneId.of("Asia/Jerusalem");
        assertTrue("Reconciled News historical coverage",archive.covers("news",CoreRules.startOfDay("2015-02-01",israel),CoreRules.endOfDay("2026-12-02",israel)));
        java.util.List<Song> recovered=new java.util.ArrayList<>();
        archive.read("news",0,Long.MAX_VALUE,"יהודה ברוך ידיד נפש",()->false,recovered::add,()->false);
        assertTrue("Recovered untitled source record is searchable",recovered.stream().anyMatch(s->"h:70a8d6823928003ee22ea3e7".equals(s.id)&&!s.title.isEmpty()));
        assertTrue("Packaged Nigun catalog",archive.count("nigun")>=9552);
        assertTrue("Packaged Shmil catalog",archive.count("shmil")>=900);
        long started=android.os.SystemClock.elapsedRealtime();
        for (int i = 0; i < 2; i++) {
            SourceRepository.Result result = repository.search(key);
            Set<String> ids = new HashSet<>(), sources = new HashSet<>();
            for (Song song : result.songs) {
                assertTrue(ids.add(song.id));
                sources.add(song.source);
            }
            assertEquals("Sources="+sources+" statuses="+result.statuses,4,sources.size());
            for (int j=0; j<result.statuses.length(); j++) {
                JSONObject status=result.statuses.getJSONObject(j);
                if (!"drive".equals(status.getString("id")))
                    assertEquals(status.toString(),"ok",status.getString("status"));
            }
            java.util.Map<String,Long> actual=new java.util.HashMap<>();
            for(Song song:result.songs)actual.put(song.source,actual.getOrDefault(song.source,0L)+1);
            assertEquals("Nigun reference",Long.valueOf(160),actual.get("nigun"));
            assertEquals("News reference",Long.valueOf(33),actual.get("news"));
            java.util.Set<String> expectedBot=new java.util.HashSet<>(), actualBot=new java.util.HashSet<>();
            try(android.database.Cursor rows=archive.getReadableDatabase().rawQuery(
                    "SELECT id FROM items WHERE source='bot' AND start>0 AND end>=? AND start<=?",
                    new String[]{Long.toString(CoreRules.startOfDay("2026-10-12",israel)),
                                 Long.toString(CoreRules.endOfDay("2026-11-10",israel))})){
                while(rows.moveToNext())expectedBot.add(rows.getString(0));
            }
            for(Song song:result.songs)if("bot".equals(song.source))actualBot.add(song.id);
            assertFalse("Missing Bot reference month",expectedBot.isEmpty());
            assertEquals("Exact Bot IDs in the installed month",expectedBot,actualBot);
            assertEquals("Shmil reference",Long.valueOf(51),actual.get("shmil"));
            assertEquals("Historical reference IDs",244+expectedBot.size(),ids.size());
            android.util.Log.i("CatalogQA","pass="+i+" count="+ids.size()+" elapsedMs="+(android.os.SystemClock.elapsedRealtime()-started));
            if (before != null) assertEquals(before, ids);
            before = ids;
        }
        for(String source:new String[]{"bot","news","nigun","shmil"}) {
            long count=archive.count(source);
            assertTrue("Missing seed rows: "+source,count>0);
            android.util.Log.i("CatalogQA","archive "+source+"="+count);
        }
        assertTrue(archive.count("bot")>=9000);
        String name=SongSearch.parseRequest(new JSONObject().put("mode","name").put("query","ניגון"));
        SourceRepository.Result named=repository.search(name);
        assertTrue("Name query must work offline",!named.songs.isEmpty());
        assertTrue(named.songs.stream().anyMatch(song->"bot".equals(song.source)));
        assertTrue(named.songs.stream().anyMatch(song->"news".equals(song.source)));
        assertTrue(named.songs.stream().anyMatch(song->"nigun".equals(song.source)));
        android.util.Log.i("CatalogQA","offline name count="+named.songs.size());
        AppSettings onlyNigun=new AppSettings();
        onlyNigun.sourceBot=onlyNigun.sourceNews=onlyNigun.sourceShmil=onlyNigun.driveEnabled=false;
        onlyNigun.sourceNigun=true;
        String broad=SongSearch.parseRequest(new JSONObject().put("mode","dates")
                .put("dateFrom","2018-08-01").put("dateTo","2026-11-30"));
        SourceRepository.Result historical=new SourceRepository(ctx,onlyNigun,()->false).search(broad);
        assertTrue("Complete broad local catalog",historical.songs.size()>9000);
        Store store=Store.get(ctx);
        store.beginSearch(broad);
        store.mergeSearchResults(broad,historical.songs,historical.statuses);
        assertEquals(historical.songs.size(),store.searchResultCount());
        assertEquals(40,store.searchPage(onlyNigun,40).rows.length());
        assertEquals(1540,store.searchPage(onlyNigun,1540).rows.length());
        android.util.Log.i("CatalogQA","wide local search count="+historical.songs.size());
    }

    // Public catalog IDs from the two screenshot sets, then focused regressions.
    // Keep only IDs here. No user images or local filenames are packaged.
    @Test public void catalogScreenshotRowsInNativeSearch() throws Exception {
        String[] cases={
            "n:18if0wr shmil:1162 h:921c6bc6240d611410b4405a",
            "n:9i5en5 n:1h4l87g n:118wclc",
            "n:9i5en5 n:1h4l87g n:118wclc",
            "n:118wclc shmil:1164 n:vlrv37",
            "n:1kbb6dz h:535a976020b9b3fb1cf51092 shmil:1160",
            "s:72803 n:20h08z n:2q3f4a shmil:1163",
            "n:qcl2fa s:72153",
            "n:xh93e9 h:b9134e2d5c9dd45692231b04 s:4810",
            "n:17sfpx3 h:2dfd5e2830d4312ad3772323 s:4800",
            "n:1v8dt4v h:10dde6eabd1ec2fda3ad477d n:s878a2",
            "s:4692 s:4803 s:4663",
            "s:4672 s:4693 s:4660 s:4650",
            "n:1dra518 h:6218c2aaf5049f858cf3d3ea n:st0qz9",
            "n:u0lnmc h:233c5569b3c0add795fb2f8f n:15v6kap",
            "n:1qvo5rs s:70853 shmil:79",
            "s:4653 s:4740 s:2134 s:4684",
            "n:1js4tr9 s:4676",
            "s:4650 s:4709 s:4660",
            "s:4693 n:1tfm1vj s:4672",
            "h:de640d4393669ae15ad4712b s:4732 n:xkxi9h",
            "n:n26d0h s:4673 n:u0lnmc",
            "s:4710 n:1wx0lg1 s:72288",
            "n:i3fmwe s:4689 n:12pahlb",
            "n:172eaix s:4652 s:4717",
            "s:4658 n:dca42t",
            "s:4745 n:1ctdl4t n:1ld8aaq s:4737",
            "h:6218c2aaf5049f858cf3d3ea n:1dra518 n:b4dghj",
            "s:72719 n:w45q4h",
            "s:5892 h:a476e624aca87aaf38f91a67 s:5871",
            "s:5864 s:5878 n:c90u4o h:f8a1e782d7f25778222fe010",
            "n:j4e9oo s:2291",
            "s:2444 s:5863 n:1ni4plg n:129xmy9",
            "s:5866 s:5863 n:1ni4plg",
            "n:1lgmv1r s:5870 s:5874",
            "s:5989 n:ombzx2",
            "n:1ilvp1s h:95b6671463eb166064dd2154 s:5891",
            "s:5891 s:5867 s:5872",
            "s:5861 n:m1ilec n:i9kat2",
            "s:2409 s:5884 n:fkzw7i",
            "n:1cwi41k s:70175 n:1wu1or8",
            "h:b49741ec5c93b8e31091f1ce s:6139",
            "n:1pq6gwu s:6134 h:28183cb894b503696291fb9e",
            "s:6134 h:28183cb894b503696291fb9e s:6175 n:3n7noe",
            "h:a762aabefa06ba2a12c3f058 s:6133 n:1t55u03",
            "h:83bce535097ca11f4978376f s:6172 n:j8nesn h:00d399cb67d2ff240b323b8f",
            "h:23ef785982b1f376a003577d s:3174 n:hq9duq",
            "s:6168 n:4u2zl3 n:1p7qh47",
            "h:7d34e1f74fc60f09dd5b7c04 s:6165 n:8i66ta",
            "s:6144 n:2fisap n:1bd9gdu",
            "n:14ayd7n s:2399",
            "n:1e9xqsd s:6131 n:e6nn8k",
            "s:5007 n:1o4hlkb s:6159",
            "s:5491 n:157lx0 n:m20d1x",
            "s:6145 s:6152 s:6132",
            "s:6140 n:16djgl1 s:6128",
            "s:1337 n:8kcyyh n:r3duno",
            "h:19fb55c4d823941f11810ea1 n:12q04w4 s:6136",
            "h:f9330b25d752290622997069 s:6157 n:wyr24i",
            "s:6137 n:1fep9cx h:a1ba10cedf7734e92f85b94b",
            "s:4377 s:4419 s:4424",
            "s:4376 s:4433 s:4370",
            "h:fa97e04109647b308fe721fe s:4440 shmil:539 n:dfndcn",
            "s:4430 s:4442 n:2krg8a",
            "s:4401 n:1ayb0g3",
            "s:4445 n:1bryq4 s:4395",
            "s:70535 n:jxots1 s:4417",
            "s:4443 n:1rqzqgw",
            "s:71512 shmil:515 n:ahp2a5",
            "n:zebilk s:4367",
            "s:5314 s:5222",
            "n:173w1av shmil:858 h:ed4521fca92cb460b570fd39 s:5219",
            "n:1yxo7ep h:9cee10b0c677a349cec471ac s:5281 n:frm9ei",
            "s:5301 s:5276",
            "s:5311 n:e7qjc n:mfodtw",
            "s:5252 n:ycdrv2 n:rs30ey",
            "n:8lont8 s:5284",
            "s:5318 s:5208 n:14k5cv0",
            "s:5235 s:5269 h:0ea0e42863ee29e451e159e5",
            "s:5270 s:5282 n:g37rlv",
            "s:5262 s:5209 s:5226 s:5306",
            "h:0e25f5d115aeca728b60b702 n:1peq7fz n:ijzxof",
            "n:18q9r7z s:5285 h:9fc8529667ca258cd5446d03 s:5237",
            "s:5287 n:ufixa3 s:5227",
            "s:5246 s:5288 n:yl4g6q",
            "n:1x6hc36 s:377",
            "n:1uwc582 s:5254 s:5277 n:jalibw",
            "s:850 n:1c0nr17 n:np81ml",
            "s:5302 s:5256 n:15zooab",
            "n:138dd4i h:ae4ba094ff2781239aa3bee7 n:16s9z8o",
            "s:5313 s:2081",
            "s:5253 n:krk2l",
            "shmil:930 h:6d441c6e60f1130535e64939",
            "n:f0iw9u h:fe556949249a41ff3a9600d9",
            "n:1e8j8og s:70592 n:uhylzc",
            "n:1kza25f n:19zgpps",
            "n:1oar97k n:yeucmi",
            "n:1cispsr h:382d6888c70142dd33e3ef6b n:2ttfjt",
            "n:xa4pje s:6874 n:1907pne",
            "n:z0sbxx h:1e3d8374bd2f5bd400c7be03 n:1emdxh5",
            "n:qabl3b s:70105",
            "s:2546 n:2c776p",
            "n:1xvg11v s:4632",
            "n:nugnan shmil:37 n:yghy4o",
            "n:11h8wex s:7188",
            "n:181dnd2 s:4336",
            "n:1j8hnuf shmil:972",
            "n:1ln8yir s:3935",
            "h:61460cd2670f055e80627aad s:3917 s:3937",
            "n:1cjdi6m s:70001 n:8981sd",
            "s:7190 h:5bb1130f0048295afc0a63da s:3931",
            "s:3913 n:6qtqa8 s:4063",
            "n:gmj9wj n:1mygk93 s:3942",
            "n:1mygk93 s:3942 h:c49990130a49a80204636242",
            "n:19gpwyf shmil:592 s:3920",
            "s:6018 h:8a96606b640eae060118f2d5 h:51b76a3b04ef5d26657694bb",
            "s:2259 n:lgqqmj h:b45703559d2e9a8d6d5d419e",
            "s:71089 shmil:236 shmil:124",
            "n:1xkuvr2 shmil:277 shmil:124",
            "n:1rbkqf1 shmil:124 s:7355",
            "shmil:610 s:71089 shmil:236",
            "s:7353 n:1xkuvr2 shmil:277",
            "s:71107 shmil:261 s:71818",
            "n:lomusu shmil:726",
            "s:2863 s:2861 s:2873 s:2866",
            "n:4y3dd7 s:2872",
            "n:ta8n7g n:mg2w5b s:471",
            "s:4634 h:fc75000dfccd9e1f40c9b0c1 n:9amwov",
            "s:2835 s:4642 s:4629",
            "n:132lvyu h:63fc4fcdd054f7971cd1e52a",
            "h:a27003b5915f9fd19e128136 s:4627",
            "n:yfl9mw s:2850",
            "n:u1kzgv s:2848",
            "n:2lms57 h:e45be79e8bbd97e485bc760c n:1w9u9aq",
            "n:d231ib s:2851 n:5nmmdp",
            "n:tlttl7 s:2853 n:50p1qb",
            "n:vi3e3c s:3235",
            "n:l72oo6 s:3256",
            "n:l72oo6 s:3256 s:3258",
            "n:ujf67l h:2497a085121440543396ef1b",
            "n:jmv01r s:5643",
            "n:1rmoxn3 s:72447",
            "n:1y7cii7 s:5666",
            "s:5615 n:1dd3eag",
            "n:43yytc shmil:931",
            "n:hq9ve1 s:5649",
            "n:14qlf75 s:5669",
            "s:5645 s:5651 s:5618 s:5634",
            "n:1f1sqh9 s:5622 s:5647 shmil:933",
            "n:ombzx2 s:5989 n:1phse7j",
            "n:oepaoo s:1335",
            "n:uj0th3 s:5667 n:lnw82h",
            "n:1s23loe s:5623",
            "s:5629 s:5639 h:04f67e587ca9ac098007f8d2",
            "s:7076 h:ccae49c564837005b25140a5 n:1tjbkx7",
            "n:1p1ijrp n:lb2jq7 s:5663",
            "n:1yic2tx shmil:930 s:72308",
            "shmil:179 s:70990 s:71276",
            "shmil:685 s:71756 h:63de50e6480c5b8b9d870392",
            "n:zdxr5z shmil:26 h:21ec58713a3ae15a80ad238f",
            "n:11h8wex s:7188",
            "n:hzteg6 s:6829",
            "s:3831 h:296f0de686d86984ad828be3",
            "s:3846 n:181dnd2",
            "n:181dnd2 s:4349 s:4336",
            "n:1rhqhcy n:1tajknj",
            "s:72798 n:x6oyal n:fp9mv7",
            "h:c84134f5c9bf8171ed7b0da5 shmil:972",
            "n:1rmoxn3 s:72447",
            "n:1ln8yir s:3935",
            "n:sqxosd n:19lg40g s:3868",
            "n:17ojems s:1863 n:j7qr1s",
            "n:s88lcs s:5991",
            "n:1pl1l3j shmil:1020",
            "n:b65uiv s:3857",
            "n:b65uiv s:3857 s:4144",
            "n:1ar5nwj s:72274",
            "n:1db8pin n:196pfe s:70071",
            "n:106pvjq n:1wzxsd1 n:esimaw",
            "n:1gfb39t shmil:54",
            "n:vmhynz s:3876 n:1uowaoz",
            "n:4dozot s:5078",
            "n:1ga10dl shmil:403",
            "n:1h2d0ax s:3903 n:uuvykk",
            "n:za7yzk s:3870 h:e03c1a7c4756553d70712b60",
            "s:5988 n:1nvdnfd",
            "s:3843 s:3892 h:81a9bf773cabfd433305827d",
            "s:3877 h:b15977aa8610af22b1cba636 s:2531",
            "s:2531 h:872c732fd61be4d67a5306a2",
            "n:15tp1ek s:3879 n:c6xjdy",
            "n:12jsxjn s:3887",
            "h:0ea769a435647e8a55263bfd s:6845 s:3794",
            "n:1aa5dx9 n:1ybz4nl s:70415",
            "s:291 h:853a8ee77854ccffc51c4645 s:3864",
            "s:5979 n:1a6e7q3",
            "s:71626 shmil:584",
            "n:fwrcgz h:228bba6c35185025096d5110 n:6qry29",
            "n:53ayvn s:3897 s:3457",
            "s:71089 shmil:236 shmil:246",
            "s:70914 shmil:124 n:1rbkqf1",
            "s:71128 shmil:275 n:1xkuvr2",
            "s:71107 shmil:261",
            "s:70990 shmil:179",
            "s:2872 n:4y3dd7",
            "s:471 n:mg2w5b",
            "s:4634 h:fc75000dfccd9e1f40c9b0c1",
            "s:6175 n:1bd9gdu h:28183cb894b503696291fb9e",
            "s:2853 n:tlttl7",
            "s:70948 h:e45be79e8bbd97e485bc760c",
            "s:2848 n:u1kzgv",
            "s:2850 n:yfl9mw",
            "s:3257 s:3258 n:l72oo6",
            "s:2873 s:2861",
            "s:5669 n:14qlf75",
            "s:72447 n:1rmoxn3",
            "s:5667 n:uj0th3",
            "s:3830 n:53ayvn",
            "s:71310 shmil:403",
            "s:5649 n:hq9ve1",
            "s:72435 shmil:931",
            "s:6845 s:3891 h:0ea769a435647e8a55263bfd",
            "s:3892 s:3843 h:81a9bf773cabfd433305827d",
            "s:3870 h:e03c1a7c4756553d70712b60",
            "s:71817 n:lomusu",
            "s:2850 n:yfl9mw",
            "s:2851 n:d231ib",
            "s:5617 s:5643 n:jmv01r",
            "s:5666 n:1y7cii7",
            "s:5622 s:5647",
            "s:5989 n:ombzx2",
            "s:1335 n:oepaoo",
            "s:5623 n:1s23loe",
            "s:5658 s:7076",
            "s:72308 shmil:930",
            "s:71756 shmil:685",
            "s:70831 s:3841",
            "s:7143 n:11h8wex",
            "s:6829 s:6830 n:hzteg6",
            "s:3831 h:296f0de686d86984ad828be3",
            "s:3846 s:4336 s:4349 s:5978 n:181dnd2",
            "s:72798 n:x6oyal",
            "s:72533 shmil:972 h:c84134f5c9bf8171ed7b0da5",
            "s:3935 n:1ln8yir",
            "s:3868 n:19lg40g",
            "s:1863 n:17ojems",
            "s:5991 n:s88lcs",
            "shmil:1020 n:1pl1l3j",
            "s:3857 s:4144 n:b65uiv",
            "s:72274 n:1ar5nwj",
            "s:70071 n:196pfe",
            "s:70845 shmil:54",
            "s:3836 s:3876",
            "s:5064 s:5078 s:5090",
            "s:3903 n:1h2d0ax",
            "s:5988 n:1nvdnfd",
            "s:2508 s:2531",
            "s:3879 n:15tp1ek",
            "s:70415 n:1aa5dx9",
            "s:71626 shmil:584",
            "s:3835 s:3863",
            "s:71490 h:8a98871cdbe29dfe988bdbf9 n:1kormc4 s:71852 n:15euhgo",
            "s:72474 n:xs52e6",
            "h:62347ab9a3e7ec5d52ac5be9 n:g8epzy",
            "h:0bf633b6dc9c69f4e4aa6332 s:2586",
            "n:lanc3y s:2605 n:1xdzdn5",
            "n:4pavhl s:1875",
            "n:1797cul n:99xzpd",
            "n:1eimfci s:3595 n:3wssox",
            "n:dx5t5l s:3589 n:o6c6y1",
            "n:zyg2t3 s:3580",
            "n:11rxosm n:1e7cgr8 h:a1e74947130af994a34fed6b",
            "h:fca566769b51b42208de0d5e n:1uyws7b n:2w293l",
            "n:1oar97k n:yeucmi",
            "h:3596439899a4207a05b7a0d3 s:2425 s:2360",
            "n:42p7oe s:2446 h:7d1f8d0dc426892dbd0498cd",
            "n:1ilrzhz n:hdho4y h:706e5e788ce50187331526c0",
            "s:2321 n:19w02ec s:2468 s:2436",
            "s:2443 n:j4e9oo",
            "n:1rd6i08 s:2469",
            "s:2311 s:2379 h:b422b2d6f379da2b24be87aa",
            "n:q8dc3t s:2407",
            "h:49e392b45ef93f487298bdfe s:2402 h:d28b40e29d7dbc72172cc414",
            "n:w497cc n:1nrw317",
            "n:v1ire2 s:3003",
            "n:lmk80z s:2396 n:1n8n7xw",
            "s:6843 n:17rinhk",
            "n:teiq3l n:hpa8dj s:2516",
            "h:d05b6722314b42bd64620475 s:2527 n:vnsymw",
            "n:gtrn35 shmil:1007",
            "s:5622 s:5647",
            "s:72798 n:x6oyal",
            "s:471 h:456ee433844fbb9a05fd19c5 n:mg2w5b",
            "s:4653 s:4740 s:2134",
            "h:3157688c3c40b509194ca0e6 s:4719",
            "s:4695 s:4699",
            "n:1js4tr9 s:4676",
            "n:u0lnmc h:233c5569b3c0add795fb2f8f",
            "h:d9ecf917142b5f8243685770 s:4687",
            "n:dca42t s:70723",
            "s:6928 s:6902",
            "n:173a6h1 s:6869",
            "s:6898 s:6912",
            "h:6d759981553ad862e5aff170 s:6632",
            "n:11mhite s:6678",
            "n:zeydf7 shmil:300",
            "s:5999 s:6047",
            "n:1b9hrte n:w65hnd s:6069",
            "n:hxvotu s:6066",
            "n:5aeytx s:6004",
            "n:cveyj9 h:203f131e14e0e2b3cef80f04",
            "n:xw3pls n:cveyj9 h:203f131e14e0e2b3cef80f04 h:962051eb10686c5ec58a94ac",
            "n:48hr9y s:6003",
            "n:kstgxe h:d632c8046cb9fb647653392a",
            "h:8a96606b640eae060118f2d5 h:51b76a3b04ef5d26657694bb",
            "s:6040 s:6020",
            "n:fmhxx5 s:3004",
            "n:wxvdyw s:3807",
            "h:0985d88fe4c7658b7288a9e5 s:5752",
            "n:10ikmlo h:76d6495c244d9dfc2c717b6f",
            "n:1kje1f s:72225",
            "s:2471 s:2453",
            "h:6b2d1eb902babc196a433b65 s:2952",
            "n:tpk511 n:1kz0kmr",
            "h:3bc3421177c79151029e5c8b s:2974",
            "n:1v7ldlx h:13ac2183e8d6b59730e728c7",
            "n:rkfb22 s:2925",
            "s:4906 n:1g4yi9b",
            "n:1d93dou s:2927",
            "n:8ld0yb h:d4fa276d08fb3ffb15a7e7ae",
            "n:uv5ytb h:50433150e5c9cdd0ee64d18d",
            "n:1q3keft s:3497",
            "n:170sp66 s:3499",
            "n:1qkxhq1 s:3505",
            "n:1qkxhq1 s:3505",
            "n:1rej65z h:cee55a659391164381450804",
            "n:jxlxfb s:189",
            "n:1d93dou s:2927",
            "n:qq3i75 n:yaqp1x",
            "n:1nrsmd5 s:3502",
            "n:116gje8 h:2abd3f2fe87c920f413ab394",
            "s:72714 shmil:1102",
            "n:11b699c s:70176",
            "n:skt0wl h:be8048c266a7b7c205f3dc26",
            "h:eaa59f04a6499a8fc3093245 s:4999",
            "s:4999 s:5057",
            "s:5026 s:907",
            "s:5041 h:b291ea8e2befed2720a357c8",
            "n:gdhyhs h:ec6e08a4b6f74a8dee3bc34f",
            "n:19ogq9h h:46d7b9d8ca80ff6680bc64cc",
            "s:5048 h:01835decfc850c0ba844c226",
            "s:5042 h:25d2d46ac6b77f41d7c04744",
            "h:25d2d46ac6b77f41d7c04744 s:4997",
            "s:5022 s:5032",
            "n:4u2zl3 h:1a2e78ab8875e5482c5291e6",
            "s:5016 s:5023 h:a63173bbd2f1cf6417455d47",
            "n:18692py shmil:605",
            "n:oj5b6g s:71346",
            "n:tbi33d h:2c560b60c51f1c9bcea29bb3",
            "n:zq2t08 shmil:689",
            "n:1mpacp9 s:72714",
            "n:2kjilq h:beb5351e6cacf55eb791be47 s:72251",
            "h:87c685bd743d63b92a8220de n:1qru3hr",
            "n:1g0ujmg s:5329",
            "n:1g0ujmg s:5329 h:44186e73cdbf062baadb6444",
            "s:3712 s:5328 h:e7c42d3818ad15151edd8d26",
            "n:1datsw4 h:8891b23ad5db7b988a4ad2b2",
            "h:7c5148a310cb9d68c4286dc2 n:1ix2zg0",
            "n:17ow9xs h:49f0ace1b65a017343a066e5 shmil:1107",
            "n:1nsjq9h h:121d5162a1fcfd1ad3871274",
            "n:15le7zm s:70877",
            "n:m1ilec s:5861",
            "s:2611 s:2597",
            "s:4241 s:4203",
            "s:4191 h:7d19b8c7c72292b7b1af5431",
            "s:4199 n:1t5mch0",
            "n:1plyv4h s:4192 s:4168",
            "s:4197 s:4160",
            "n:1fhgywf s:4239",
            "s:3251 n:1kusiol s:3243",
            "s:2126 n:1whgtr",
            "n:fogop4 s:383",
            "n:19zgpps h:7ecab2f9b69db27ad1f92532",
            "n:1qpwsok shmil:778",
            "s:6289 h:e89ddf7dbdfc47a6c334bca7",
            "s:6296 n:zum3p6",
            "s:6294 s:6285 n:qaev14 s:6286 n:iwc1d6 h:03304812533c202fa31e1c54",
            "n:18nls14 s:6282",
            "n:vpx4uj s:5490",
            "s:2675 s:2692",
            "n:1p8q2yt s:2683",
            "h:cccd2b7130364c4df4720d4c n:x3mkga",
            "n:15j728 h:7a2ca4be395166b2b8cc5e67",
            "s:2665 s:2649",
            "s:4345 s:4342",
            "n:1nixxuz h:90c79f9f73bf177f9a7d44b1",
            "s:3412 h:f9abdbe84227ebc3dca99aa1",
            "n:ci3xgz s:7132",
            "s:7111 s:7063",
            "s:7063 n:mu69fx",
            "h:a2a39c07695c60d847d463ff s:7039",
            "s:7124 h:6c1447a4975a679d1bec1b44",
            "s:5955 s:3279",
            "n:8neyko s:5950",
            "n:1n7bvtm s:70402",
            "s:72638 n:18yv38w",
            "n:979f1r s:5379",
            "shmil:826 n:l3ib5e",
            "s:5334 n:tw9b9",
            "n:17gd4b6 s:5365",
            "n:1aa5dx9 s:70415",
            "n:16128l3 s:5340",
            "s:5354 s:5364",
            "n:fwrcgz h:228bba6c35185025096d5110",
            "s:5357 h:b5385f97a59937d5a20d62bd",
            "n:1tmcv0m s:5356 s:5366",
            "n:1pyz7iv s:5359",
            // Chronological screenshot pairs. The second and last are different songs.
            "s:4654 s:4678",
            "s:3903 n:uuvykk",
            "s:3871 s:3873",
            "s:4342 s:7164",
            "s:1049 n:1a8wl2w",
            "s:7295 h:d5b89b771975172af7f38ffd",
            "h:bdf66ae74806f183c942d60f n:h92w2i",
            "n:1s4g6oa shmil:729",
            "shmil:267 n:4alk8f",
            "n:1s4g6oa shmil:729",
            "h:14c8b5a15203d2be12b9bdab n:1xt06if",
            "h:26531e5bc399babd6dbfc480 n:1o4hlkb",
            "s:71756 shmil:685",
            "s:72549 h:59cc646b0815514d5c8f3a91",
            "n:1dv1lwc s:1936",
            "h:82e61eb27e8814d5b5f1b527 n:t89bae",
            "s:70018 n:y3dcu2",
            "n:uuvykk s:5990",
            "s:294 s:295",
            "s:3844 h:cbf705b7f216a38d3e497b7d",
            "n:jjsiqn s:3804",
            "s:3886 n:fyrlb",
            "h:f970300a4c5e713cada18a69 s:354",
            "n:bx2jrn s:3873",
            "n:24n6ra s:3899",
            "n:1yxkynl h:9417957f7e02fcd39c4e5ce6",
            "s:3888 n:4u632l",
            "n:6z2st shmil:368",
            "n:1jqrs9s s:71740",
            "h:ec02b9137f7987e5da5152e5 n:hxojlp",
            "h:9acabd54247f9eb7db81e1f1 shmil:966",
            "s:7190 h:5bb1130f0048295afc0a63da",
            "n:6z2st shmil:368",
            "h:ca26206f90c35881d3aa74f5 h:19266227e0baee17be6f8a03",
            "n:19x4nb5 s:70926",
            "shmil:1050 n:1hnebr1",
            "n:12hohtb n:di04q4",
        };
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        SearchArchive archive=SearchArchive.get(context);
        android.database.sqlite.SQLiteDatabase db=archive.getReadableDatabase();
        // The removed H.264 file must stay excluded while its audio peer survives.
        try(android.database.Cursor c=db.rawQuery("SELECT id FROM items WHERE source='bot' AND id IN ('s:3902','s:3903')",null)){
            assertTrue(c.moveToFirst());
            assertEquals("s:3903",c.getString(0));
            assertFalse(c.moveToNext());
        }
        Store store=Store.get(context);
        AppSettings settings=new AppSettings();
        java.util.Map<String,Song> rows=new java.util.LinkedHashMap<>();
        java.util.Map<String,Integer> groups=new java.util.HashMap<>();
        for(String sample:cases)for(String id:sample.split(" ")){
            if(rows.containsKey(id))continue;
            String source=id.startsWith("s:")?"bot":id.startsWith("n:")?"nigun":id.startsWith("h:")?"news":"shmil";
            try(android.database.Cursor c=db.rawQuery("SELECT i.item,d.stamp,d.smart_group FROM items i JOIN catalog_duplicate_index d USING(source,id) WHERE i.source=? AND i.id=?",new String[]{source,id})){
                assertTrue(id,c.moveToFirst());
                Song song=Song.fromJson(new JSONObject(c.getString(0)));
                archive.restoreKnownFileInfo(song);
                PreparedDuplicates.attach(song,c.getString(1));
                assertEquals(id,c.getString(2),PreparedDuplicates.group(song,false));
                rows.put(id,song);
                groups.put(id,c.getInt(2));
            }
        }
        // Replay each search page separately to verify actual alternative badges.
        try {
            int grouped=0;
            org.json.JSONArray report=new org.json.JSONArray();
            for(int i=0;i<cases.length;i++){
                String query="catalog regression "+i;
                java.util.List<Song> songs=new java.util.ArrayList<>();
                java.util.Map<Integer,Integer> counts=new java.util.HashMap<>();
                for(String id:cases[i].split(" ")){
                    songs.add(rows.get(id));
                    Integer g=groups.get(id);
                    counts.put(g,counts.getOrDefault(g,0)+1);
                }
                if(cases[i].startsWith("s:6294 ")){
                    assertEquals(3,counts.size());
                    assertEquals(Integer.valueOf(1),counts.get(groups.get("s:6294")));
                    assertEquals(Integer.valueOf(1),counts.get(groups.get("s:6285")));
                    assertEquals(Integer.valueOf(4),counts.get(groups.get("n:qaev14")));
                }else if(i>=415){
                    int screenshot=i-414;
                    assertEquals(cases[i],screenshot==2||screenshot==37?2:1,counts.size());
                }else if(i>=291){
                    // Expected partitions are independent of the precomputed group IDs.
                    int screenshot=i-291;
                    boolean separate=screenshot==2||screenshot==21||screenshot==30;
                    assertEquals(cases[i],separate?songs.size():1,counts.size());
                    if(screenshot==53)assertFalse(groups.get("s:5026").equals(groups.get("s:5057")));
                }else if(i>=262){
                    String[] expected={"00","002","00","00","011","002","00","011","002","00","002","000","010",
                            "0113","00","00","011","00","002","00","00","002","00","010","002","00","00","00","000"};
                    String partition=expected[i-262];
                    String[] ids=cases[i].split(" ");
                    for(int j=0;j<ids.length;j++)for(int k=0;k<j;k++)
                        assertEquals(cases[i],partition.charAt(j)==partition.charAt(k),groups.get(ids[j]).equals(groups.get(ids[k])));
                }
                store.beginSearch(query);
                store.appendSearchResults(query,songs,null,"");
                store.finishSearch(query,"complete","fixture");
                Store.SongPage page=store.nativeSearchPage(settings,0,"relevance");
                assertEquals(cases[i],songs.size(),page.info.getInt("rawTotal"));
                assertEquals(cases[i],counts.size(),page.rows.length());
                for(int j=0;j<page.rows.length();j++){
                    JSONObject row=page.rows.getJSONObject(j);
                    int size=counts.remove(groups.get(row.getString("id")));
                    assertEquals(cases[i],size-1,row.getInt("catalogAlternativeCount"));
                }
                assertTrue(counts.isEmpty());
                if(page.rows.length()<songs.size())grouped++;
                JSONObject evidence=new JSONObject();
                evidence.put("set",i<116?"116":i<197?"81":i<223?"focused":i<259?"complex":i<262?"context":i<288?"new174":i<291?"language":i<415?"evidence":"captions");
                evidence.put("number",i<116?i+1:i<197?i-115:i<223?i-196:i<259?i-222:i<262?i-258:i<288?i-261:i<291?i-287:i<415?i-290:i-414);
                org.json.JSONArray entries=new org.json.JSONArray();
                for(Song item:songs)entries.put(new JSONObject().put("id",item.id)
                        .put("artist",item.artist).put("title",item.title).put("group",groups.get(item.id)));
                evidence.put("matchedCatalogRows",entries).put("displayed",page.rows.length());
                report.put(evidence);
                store.clearSearch();
            }
            try(java.io.FileOutputStream file=context.openFileOutput("catalog-replay.json",Context.MODE_PRIVATE)){
                file.write(report.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            android.util.Log.i("CatalogQA","CATALOG_REPLAY cases="+cases.length+" grouped="+grouped+" unique="+rows.size());
            assertEquals(groups.get("s:71490"),groups.get("h:8a98871cdbe29dfe988bdbf9"));
            assertEquals(groups.get("s:71852"),groups.get("n:15euhgo"));
            assertNotEquals(groups.get("s:71490"),groups.get("s:71852"));
            assertEquals(groups.get("s:72474"),groups.get("n:xs52e6"));
            assertEquals(groups.get("h:62347ab9a3e7ec5d52ac5be9"),groups.get("n:g8epzy"));
            assertEquals(groups.get("s:1335"),groups.get("n:oepaoo"));
            assertEquals(groups.get("s:72308"),groups.get("shmil:930"));
            assertEquals(groups.get("s:5988"),groups.get("n:1nvdnfd"));
            // Both public downloads have the same whole-file SHA-256. Only
            // one listing supplies the vocal label. Keep both source options.
            assertEquals(groups.get("s:70415"),groups.get("n:1aa5dx9"));
        } finally {store.clearSearch();}
    }
}
