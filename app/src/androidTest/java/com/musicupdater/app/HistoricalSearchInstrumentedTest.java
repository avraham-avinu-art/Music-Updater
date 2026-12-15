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
                if(SongSearch.normalize(s.title+" "+s.artist).contains("ניגון"))expected.add(searchIdentity(s));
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
            assertTrue("Every old literal identity remains available",actual.containsAll(expected));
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
}
