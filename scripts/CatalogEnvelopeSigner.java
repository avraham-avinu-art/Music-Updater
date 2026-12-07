import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.Certificate;
import java.util.*;
/** Domain-separated detached signature. Passwords are supplied only in the environment. */
class CatalogEnvelopeSigner {
    public static void main(String[] args)throws Exception{
        if(args.length!=5)throw new IllegalArgumentException("keystore alias manifest output certificate-sha256");
        char[] store=Objects.requireNonNull(System.getenv("CATALOG_STORE_PASS")).toCharArray();
        char[] key=Objects.requireNonNull(System.getenv("CATALOG_KEY_PASS")).toCharArray();
        try{
            KeyStore ks=KeyStore.getInstance("PKCS12");
            try(InputStream in=Files.newInputStream(Path.of(args[0]))){ks.load(in,store);}
            Certificate cert=ks.getCertificate(args[1]);
            byte[] der=cert.getEncoded();
            String fingerprint=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(der));
            if(!fingerprint.equals(args[4]))throw new GeneralSecurityException("Unexpected catalog certificate");
            byte[] manifest=Files.readAllBytes(Path.of(args[2]));
            if(manifest.length==0||manifest.length>32768)throw new GeneralSecurityException("Manifest bounds");
            Signature sig=Signature.getInstance("SHA256withRSA");
            sig.initSign((PrivateKey)ks.getKey(args[1],key));
            sig.update("music-updater-catalog-v1\n".getBytes(StandardCharsets.UTF_8));sig.update(manifest);
            byte[] signed=sig.sign();
            sig.initVerify(cert.getPublicKey());sig.update("music-updater-catalog-v1\n".getBytes(StandardCharsets.UTF_8));sig.update(manifest);
            if(!sig.verify(signed))throw new GeneralSecurityException("Signature verification failed");
            Base64.Encoder b=Base64.getEncoder();
            String envelope="{\"certificate\":\""+b.encodeToString(der)+"\",\"manifest\":\""+b.encodeToString(manifest)+"\",\"signature\":\""+b.encodeToString(signed)+"\"}";
            Files.writeString(Path.of(args[3]),envelope,StandardCharsets.UTF_8);
        }finally{Arrays.fill(store,'\0');Arrays.fill(key,'\0');}
    }
}
