package com.musicupdater.app;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.*;
import java.util.zip.GZIPOutputStream;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class CatalogDeliveryPackageTest {
    private static String sha(byte[] b)throws Exception{return CatalogDeliveryPackage.hex(MessageDigest.getInstance("SHA-256").digest(b));}
    private static byte[] pack(byte[] raw)throws Exception{
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(GZIPOutputStream gzip=new GZIPOutputStream(out)){gzip.write(raw);}
        return out.toByteArray();
    }
    private static JSONObject manifest(byte[] raw,byte[] packed,long time)throws Exception{
        return new JSONObject().put("format",CatalogDeliveryPackage.FORMAT).put("schema",CatalogAnalysis.SNAPSHOT_FORMAT)
                .put("generation",CatalogAnalysis.SNAPSHOT_FORMAT+"-"+"a".repeat(64))
                .put("publishedAt",time).put("dbBytes",raw.length).put("gzipBytes",packed.length)
                .put("dbSha256",sha(raw)).put("gzipSha256",sha(packed)).put("rows",1)
                .put("catalogCommit","b".repeat(40)).put("scanCommit","c".repeat(40)).put("buildCommit","d".repeat(40));
    }
    private static KeyPair key()throws Exception{KeyPairGenerator g=KeyPairGenerator.getInstance("RSA");g.initialize(2048);return g.generateKeyPair();}
    private static byte[] sign(byte[] content,KeyPair pair)throws Exception{
        Signature s=Signature.getInstance("SHA256withRSA");s.initSign(pair.getPrivate());
        s.update((CatalogDeliveryPackage.FORMAT+"\n").getBytes(StandardCharsets.UTF_8));s.update(content);return s.sign();
    }
    private static CatalogDeliveryPackage.Manifest signed(JSONObject json,KeyPair pair)throws Exception{
        byte[] raw=json.toString().getBytes(StandardCharsets.UTF_8);
        return CatalogDeliveryPackage.verifySignedManifest(raw,sign(raw,pair),pair.getPublic(),System.currentTimeMillis());
    }
    @Test public void authenticatedManifestAndRollbackPolicy()throws Exception{
        long now=System.currentTimeMillis();
        byte[] bytes={1,2,3},packed=pack(bytes);
        JSONObject doc=manifest(bytes,packed,now);KeyPair pair=key();
        CatalogDeliveryPackage.Manifest m=signed(doc,pair);
        assertEquals(0,m.verifiedAt);
        assertEquals(now-1000,signed(doc.put("verifiedAt",now-1000),pair).verifiedAt);
        try{
            signed(doc.put("verifiedAt",now+1),pair);
            fail("Verification cannot postdate publication");
        }catch(java.security.GeneralSecurityException expected){assertNotNull(expected.getMessage());}
        doc.remove("verifiedAt");
        assertEquals(CatalogDeliveryPackage.RELEASE_BASE+"catalog-latest/catalog.sqlite.gz",m.packageUrl());
        assertTrue(CatalogDeliveryPackage.newer(m,"older",now-1,0));
        assertFalse(CatalogDeliveryPackage.newer(m,"older",now,0));
        assertFalse(CatalogDeliveryPackage.newer(m,"older",0,now+1));
        assertFalse(CatalogDeliveryPackage.newer(m,m.generation,0,0));
        byte[] raw=doc.toString().getBytes(StandardCharsets.UTF_8),sig=sign(raw,pair);
        raw[10]^=1;
        assertThrows(GeneralSecurityException.class,()->CatalogDeliveryPackage.verifySignedManifest(raw,sig,pair.getPublic(),now));
        assertThrows(GeneralSecurityException.class,()->CatalogDeliveryPackage.verifySignedManifest(doc.toString().getBytes(StandardCharsets.UTF_8),sig,key().getPublic(),now));
        assertThrows(GeneralSecurityException.class,()->signed(doc.put("schema","wrong"),pair));
    }
    @Test public void streamingIntegrityAndExpansionLimit()throws Exception{
        byte[] raw=new byte[150000];new java.util.Random(9).nextBytes(raw);
        byte[] packed=pack(raw);long now=System.currentTimeMillis();KeyPair pair=key();
        CatalogDeliveryPackage.Manifest m=signed(manifest(raw,packed,now),pair);
        File gz=File.createTempFile("catalog-qa-",".gz"),db=File.createTempFile("catalog-qa-",".db");
        try{
            Files.write(gz.toPath(),packed);
            CatalogDeliveryPackage.verifyAndUnpack(gz,db,m,()->false);
            assertArrayEquals(raw,Files.readAllBytes(db.toPath()));
            assertThrows(InterruptedIOException.class,()->CatalogDeliveryPackage.verifyAndUnpack(gz,db,m,()->true));
            assertFalse(db.exists());
            packed[packed.length/2]^=1;Files.write(gz.toPath(),packed);
            assertThrows(GeneralSecurityException.class,()->CatalogDeliveryPackage.verifyAndUnpack(gz,db,m,()->false));
            assertFalse(db.exists());
            byte[] correct=pack(raw);Files.write(gz.toPath(),correct);
            CatalogDeliveryPackage.Manifest shortManifest=signed(manifest(raw,correct,now).put("dbBytes",10),pair);
            assertThrows(IOException.class,()->CatalogDeliveryPackage.verifyAndUnpack(gz,db,shortManifest,()->false));
            assertFalse(db.exists());
        }finally{gz.delete();db.delete();}
    }
}
