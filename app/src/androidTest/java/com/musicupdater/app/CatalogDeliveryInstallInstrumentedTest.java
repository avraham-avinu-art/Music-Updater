package com.musicupdater.app;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.*;
import java.util.Collections;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPOutputStream;
import static org.junit.Assert.*;

/** Real Android SQLite replacement, including restart. QA signature never
 * enters the production trust store; the private verified stage is exercised
 * after verifying the disposable fixture signature. */
@RunWith(AndroidJUnit4.class)
public final class CatalogDeliveryInstallInstrumentedTest {
    private static long scalar(SQLiteDatabase db,String sql,String... args){
        try(Cursor c=db.rawQuery(sql,args)){assertTrue(c.moveToFirst());return c.getLong(0);}
    }
    private static String text(SQLiteDatabase db,String sql,String... args){
        try(Cursor c=db.rawQuery(sql,args)){assertTrue(c.moveToFirst());return c.getString(0);}
    }
    private static String sha(File file) throws Exception{
        MessageDigest hash=MessageDigest.getInstance("SHA-256");
        byte[] buffer=new byte[65536];
        try(InputStream in=new FileInputStream(file)){int n;while((n=in.read(buffer))!=-1)hash.update(buffer,0,n);}
        return CatalogDeliveryPackage.hex(hash.digest());
    }
    private static String generation(String value) throws Exception{
        return CatalogAnalysis.SNAPSHOT_FORMAT+"-"+CatalogDeliveryPackage.hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
    private static CatalogDeliveryPackage.Manifest signed(JSONObject value,KeyPair key) throws Exception{
        byte[] bytes=value.toString().getBytes(StandardCharsets.UTF_8);
        Signature signer=Signature.getInstance("SHA256withRSA");signer.initSign(key.getPrivate());
        signer.update((CatalogDeliveryPackage.FORMAT+"\n").getBytes(StandardCharsets.UTF_8));signer.update(bytes);
        return CatalogDeliveryPackage.verifySignedManifest(bytes,signer.sign(),key.getPublic(),System.currentTimeMillis());
    }
    private static boolean install(SearchArchive archive,File gzip,CatalogDeliveryPackage.Manifest manifest,BooleanSupplier cancelled) throws Exception{
        Method method=SearchArchive.class.getDeclaredMethod("installVerifiedCatalog",File.class,CatalogDeliveryPackage.Manifest.class,BooleanSupplier.class);
        method.setAccessible(true);
        try{return (Boolean)method.invoke(archive,gzip,manifest,cancelled);}
        catch(InvocationTargetException wrapped){Throwable cause=wrapped.getCause();if(cause instanceof Exception)throw (Exception)cause;throw new AssertionError(cause);}
    }
    @Test public void verifiedReplacementPreservesLocalObservationsHistoryAndSurvivesRestart() throws Exception{
        Context ctx=InstrumentationRegistry.getInstrumentation().getTargetContext();
        SearchArchive archive=SearchArchive.get(ctx);Store store=Store.get(ctx);
        String original=text(archive.getReadableDatabase(),"SELECT version FROM seed_imports WHERE source='news'");
        String next=generation("catalog-delivery-instrumentation");
        assertNotEquals(original,next);
        Song local=new Song();local.source="news";local.id="qa:device-delivery-local-only";local.title="Local delivery fixture";
        local.artist="Fixture artist";local.url="https://example.invalid/local-fixture.mp3";local.revision="local-observation";local.date=System.currentTimeMillis()-10000;local.dateKind="publication";
        archive.save("news",Collections.singletonList(local),0,0,false,()->false);
        PersonalSite site=new PersonalSite("https://music.example/list",true);
        Song personal=site.audio("<audio title='Private catalog test' src='/song.mp3'></audio>",java.time.ZoneOffset.UTC).get(0);
        archive.save(site.id,Collections.singletonList(personal),0,0,false,()->false);
        assertEquals(1,scalar(archive.getReadableDatabase(),"SELECT count(*) FROM "+CatalogLocalDelta.TABLE+" WHERE source=? AND id=?",site.id,personal.id));
        SearchArchive.rememberHeaderDetails(ctx,local,12345,5432);
        assertEquals(1,scalar(archive.getReadableDatabase(),"SELECT count(*) FROM "+CatalogLocalDelta.TABLE+" WHERE source=? AND id=?",local.source,local.id));
        store.merge(Collections.singletonList(local));store.complete(local,"content://fixture/delivery",false);
        String history=store.statusForSong(local.id);long downloads=store.visibleLibrarySavedCount();
        File dir=ctx.getCacheDir(),raw=File.createTempFile("delivery-fixture-",".sqlite",dir),packed=File.createTempFile("delivery-fixture-",".gz",dir),bad=File.createTempFile("delivery-bad-",".gz",dir);
        try{
            try(InputStream input=ctx.getAssets().open("catalog-ready-20261203.db")){Files.copy(input,raw.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);}
            long rows;
            try(SQLiteDatabase db=SQLiteDatabase.openDatabase(raw.getPath(),null,SQLiteDatabase.OPEN_READWRITE|SQLiteDatabase.NO_LOCALIZED_COLLATORS)){
                db.execSQL("UPDATE seed_imports SET version=?",new Object[]{next});
                db.execSQL("UPDATE "+PreparedDuplicates.TABLE+" SET stamp=replace(stamp,?,?)",new Object[]{original,next});
                rows=scalar(db,"SELECT count(*) FROM items");
            }
            try(InputStream in=new FileInputStream(raw);GZIPOutputStream out=new GZIPOutputStream(new FileOutputStream(packed))){
                byte[] buffer=new byte[65536];int n;while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
            }
            Files.copy(packed.toPath(),bad.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try(RandomAccessFile damaged=new RandomAccessFile(bad,"rw")){damaged.seek(20);int b=damaged.read();damaged.seek(20);damaged.write(b^1);}
            String commit=String.join("",Collections.nCopies(40,"a"));
            JSONObject json=new JSONObject().put("format",CatalogDeliveryPackage.FORMAT).put("schema",CatalogAnalysis.SNAPSHOT_FORMAT)
                    .put("generation",next).put("dbSha256",sha(raw)).put("gzipSha256",sha(packed)).put("dbBytes",raw.length()).put("gzipBytes",packed.length())
                    .put("rows",rows).put("catalogCommit",commit).put("scanCommit",commit).put("buildCommit",commit).put("publishedAt",System.currentTimeMillis());
            KeyPairGenerator keys=KeyPairGenerator.getInstance("RSA");keys.initialize(2048);KeyPair key=keys.generateKeyPair();
            CatalogDeliveryPackage.Manifest manifest=signed(json,key);
            try{archive.installSignedCatalog(packed,"{}",()->false);fail("Unsigned package accepted");}catch(Exception expected){}
            try{install(archive,bad,manifest,()->false);fail("Tampered gzip accepted");}catch(GeneralSecurityException expected){}
            try{install(archive,packed,manifest,()->true);fail("Cancelled replacement accepted");}catch(InterruptedIOException expected){}
            assertEquals(original,text(archive.getReadableDatabase(),"SELECT version FROM seed_imports WHERE source='news'"));
            assertTrue("Valid replacement failed",install(archive,packed,manifest,()->false));
            assertEquals(next,PreparedDuplicates.generation());
            File[] remnants=ctx.getDatabasePath("search-archive.db").getParentFile().listFiles((folder,name)->
                    name.startsWith("catalog-delivery-")||name.startsWith("catalog-replacement-")||name.startsWith("ready-archive-"));
            assertNotNull(remnants);
            assertEquals("Closed stage and journals must be removed",0,remnants.length);
            assertEquals(1,scalar(archive.getReadableDatabase(),"SELECT count(*) FROM "+CatalogLocalDelta.TABLE+" WHERE source=? AND id=?",local.source,local.id));
            assertEquals(1,scalar(archive.getReadableDatabase(),"SELECT count(*) FROM items WHERE source=? AND id=?",site.id,personal.id));
            assertEquals(next,text(archive.getReadableDatabase(),"SELECT generation FROM catalog_delivery_state WHERE id=1"));
            assertEquals(12345,scalar(archive.getReadableDatabase(),"SELECT size FROM catalog_file_info WHERE source='news' AND id=?",local.id));
            assertEquals(5432,scalar(archive.getReadableDatabase(),"SELECT duration_ms FROM catalog_file_info WHERE source='news' AND id=?",local.id));
            assertEquals(history,store.statusForSong(local.id));assertEquals(downloads,store.visibleLibrarySavedCount());
            assertFalse("Same generation replay",install(archive,packed,manifest,()->false));
            JSONObject old=new JSONObject(json.toString()).put("generation",generation("rollback-fixture")).put("publishedAt",manifest.publishedAt-1);
            assertFalse("Older signed package accepted",install(archive,packed,signed(old,key),()->false));
            archive.close();Field instance=SearchArchive.class.getDeclaredField("instance");instance.setAccessible(true);instance.set(null,null);
            PreparedDuplicates.setGeneration(original);SearchArchive.restoreInstalledGeneration(ctx);
            assertEquals(next,PreparedDuplicates.generation());
            SearchArchive reopened=SearchArchive.get(ctx);
            assertEquals(1,scalar(reopened.getReadableDatabase(),"SELECT count(*) FROM items WHERE source=? AND id=?",site.id,personal.id));
            assertEquals(1,scalar(reopened.getReadableDatabase(),"SELECT count(*) FROM "+CatalogLocalDelta.TABLE+" WHERE source=? AND id=?",site.id,personal.id));
            assertEquals(next,text(reopened.getReadableDatabase(),"SELECT version FROM seed_imports WHERE source='news'"));
            assertEquals(1,scalar(reopened.getReadableDatabase(),"SELECT count(*) FROM items WHERE source='news' AND id=?",local.id));
            assertEquals(12345,scalar(reopened.getReadableDatabase(),"SELECT size FROM catalog_file_info WHERE source='news' AND id=?",local.id));
            assertEquals(history,store.statusForSong(local.id));
        }finally{raw.delete();packed.delete();bad.delete();}
    }
}
