package com.musicupdater.app;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;
import org.json.JSONObject;

/** Authenticated, bounded catalog transport. It never replaces a live archive.
 * A verified staged SQLite file is handed to the archive transaction separately. */
final class CatalogDeliveryPackage {
    static final String SCHEMA="20261203-ready-v29";
    static final String FORMAT="music-updater-catalog-v1";
    static final String CERTIFICATE_SHA256="bc2d55ac34f9558f399586ea60e02f3e9b8d11e38146f1d613cfb56cf77d83f4";
    static final String RELEASE_BASE="https://github.com/avraham-avinu-art/Music-Updater/releases/download/";
    static final long MAX_BYTES=128L*1024*1024;
    static final int ENVELOPE_LIMIT=64*1024;
    private static final byte[] DOMAIN=(FORMAT+"\n").getBytes(StandardCharsets.UTF_8);

    static final class Manifest {
        final String generation,dbSha256,gzipSha256,catalogCommit,scanCommit,buildCommit;
        final long publishedAt,verifiedAt,dbBytes,gzipBytes,rows;
        Manifest(JSONObject j,long now) throws Exception {
            if(!FORMAT.equals(j.getString("format"))||!SCHEMA.equals(j.getString("schema")))
                throw new GeneralSecurityException("Incompatible catalog schema");
            generation=j.getString("generation");
            if(!generation.matches(java.util.regex.Pattern.quote(SCHEMA)+"-[0-9a-f]{64}"))
                throw new GeneralSecurityException("Invalid generation");
            dbSha256=hexField(j,"dbSha256",64);gzipSha256=hexField(j,"gzipSha256",64);
            catalogCommit=hexField(j,"catalogCommit",40);scanCommit=hexField(j,"scanCommit",40);buildCommit=hexField(j,"buildCommit",40);
            publishedAt=integer(j,"publishedAt",1,now+300000L);
            verifiedAt=j.has("verifiedAt")?integer(j,"verifiedAt",0,publishedAt):0;
            dbBytes=integer(j,"dbBytes",1,MAX_BYTES);gzipBytes=integer(j,"gzipBytes",1,MAX_BYTES);
            rows=integer(j,"rows",1,1000000);
        }
        String packageUrl(){return RELEASE_BASE+"catalog-latest/catalog.sqlite.gz";}
    }
    private CatalogDeliveryPackage(){}
    private static long integer(JSONObject j,String field,long min,long max) throws Exception {
        Object v=j.get(field);
        if(!(v instanceof Integer||v instanceof Long))throw new GeneralSecurityException("Invalid integer field "+field);
        long n=((Number)v).longValue();
        if(n<min||n>max)throw new GeneralSecurityException("Invalid bounds "+field);
        return n;
    }
    private static String hexField(JSONObject j,String field,int length) throws Exception {
        String value=j.getString(field);
        if(!value.matches("[0-9a-f]{"+length+"}"))throw new GeneralSecurityException("Invalid digest field "+field);
        return value;
    }
    static String hex(byte[] bytes){
        StringBuilder out=new StringBuilder(bytes.length*2);
        for(byte b:bytes)out.append(String.format(Locale.ROOT,"%02x",b&255));
        return out.toString();
    }
    private static byte[] decode(JSONObject j,String field,int limit) throws Exception {
        String text=j.getString(field);
        if(text.length()>limit*2)throw new GeneralSecurityException("Envelope field too large");
        byte[] out=Base64.getDecoder().decode(text);
        if(out.length==0||out.length>limit)throw new GeneralSecurityException("Envelope field bounds");
        return out;
    }
    static Manifest verify(String envelope,long now) throws Exception {
        return verify(envelope,CERTIFICATE_SHA256,now);
    }
    static Manifest verify(String envelope,String pinnedCertificate,long now) throws Exception {
        if(envelope.getBytes(StandardCharsets.UTF_8).length>ENVELOPE_LIMIT)
            throw new GeneralSecurityException("Catalog envelope too large");
        JSONObject j=new JSONObject(envelope);
        byte[] certificate=decode(j,"certificate",8192);
        String fingerprint=hex(MessageDigest.getInstance("SHA-256").digest(certificate));
        if(!MessageDigest.isEqual(fingerprint.getBytes(StandardCharsets.US_ASCII),pinnedCertificate.getBytes(StandardCharsets.US_ASCII)))
            throw new GeneralSecurityException("Untrusted catalog signer");
        X509Certificate cert=(X509Certificate)CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certificate));
        if(!Arrays.equals(certificate,cert.getEncoded()))throw new GeneralSecurityException("Noncanonical signer certificate");
        return verifySignedManifest(decode(j,"manifest",32768),decode(j,"signature",8192),cert.getPublicKey(),now);
    }
    static Manifest verifySignedManifest(byte[] manifest,byte[] signature,PublicKey key,long now) throws Exception {
        if(manifest.length==0||manifest.length>32768||signature.length==0||signature.length>8192
                ||!(key instanceof java.security.interfaces.RSAPublicKey)
                ||((java.security.interfaces.RSAPublicKey)key).getModulus().bitLength()<2048)
            throw new GeneralSecurityException("Invalid signed catalog envelope");
        Signature check=Signature.getInstance("SHA256withRSA");
        check.initVerify(key);check.update(DOMAIN);check.update(manifest);
        if(!check.verify(signature))throw new GeneralSecurityException("Invalid catalog signature");
        return new Manifest(new JSONObject(new String(manifest,StandardCharsets.UTF_8)),now);
    }
    static boolean newer(Manifest m,String activeGeneration,long packageBuiltAt,long installedAt){
        return m.publishedAt>Math.max(packageBuiltAt,installedAt)&&!m.generation.equals(activeGeneration);
    }
    private static void check(BooleanSupplier cancelled) throws InterruptedIOException {
        if(cancelled.getAsBoolean()||Thread.currentThread().isInterrupted())throw new InterruptedIOException("Catalog transfer cancelled");
    }
    static void verifyAndUnpack(File compressed,File staged,Manifest manifest,BooleanSupplier cancelled) throws Exception {
        // Caller supplies two private, disposable staging files, never the live DB.
        if(compressed.getCanonicalFile().equals(staged.getCanonicalFile()))throw new IOException("Catalog staging paths overlap");
        boolean complete=false;
        try{
            if(compressed.length()!=manifest.gzipBytes)throw new IOException("Catalog compressed size mismatch");
            MessageDigest packed=MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[65536];long count=0;
            try(InputStream in=new FileInputStream(compressed)){
                int n;while((n=in.read(buffer))!=-1){check(cancelled);count+=n;if(count>manifest.gzipBytes)throw new IOException("Compressed catalog limit");packed.update(buffer,0,n);}
            }
            if(count!=manifest.gzipBytes||!hex(packed.digest()).equals(manifest.gzipSha256))throw new GeneralSecurityException("Compressed catalog digest mismatch");
            MessageDigest raw=MessageDigest.getInstance("SHA-256");count=0;
            try(InputStream in=new GZIPInputStream(new FileInputStream(compressed),65536);
                    FileOutputStream out=new FileOutputStream(staged)){
                int n;while((n=in.read(buffer))!=-1){
                    check(cancelled);count+=n;
                    if(count>manifest.dbBytes)throw new IOException("Catalog expansion exceeds signed size");
                    raw.update(buffer,0,n);out.write(buffer,0,n);
                }
                if(count!=manifest.dbBytes||!hex(raw.digest()).equals(manifest.dbSha256))throw new GeneralSecurityException("SQLite catalog digest mismatch");
                check(cancelled);out.getFD().sync();complete=true;
            }
        }finally{if(!complete)staged.delete();}
    }
}
