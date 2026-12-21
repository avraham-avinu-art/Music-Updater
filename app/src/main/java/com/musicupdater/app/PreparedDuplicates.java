package com.musicupdater.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Arrays;
import java.util.Locale;

/** Immutable build-host duplicate membership. No name comparison at read
 * time. A membership belongs to a particular identity and archive generation,
 * and can never be silently reused after a file or identifying fields change. */
final class PreparedDuplicates {
    static final String TABLE="catalog_duplicate_index";
    static final String CREATE="CREATE TABLE IF NOT EXISTS "+TABLE+" (source TEXT NOT NULL,id TEXT NOT NULL,stamp TEXT NOT NULL,smart_group INTEGER NOT NULL,exact_group INTEGER NOT NULL,number INTEGER NOT NULL UNIQUE,PRIMARY KEY(source,id))";
    static final String SMART_INDEX="CREATE INDEX IF NOT EXISTS catalog_duplicate_smart ON "+TABLE+"(smart_group)";
    static final String EXACT_INDEX="CREATE INDEX IF NOT EXISTS catalog_duplicate_exact ON "+TABLE+"(exact_group)";
    static final String KEY_TABLE="catalog_duplicate_postings";
    static final String KEYS="CREATE TABLE IF NOT EXISTS "+KEY_TABLE+" (key_hash INTEGER PRIMARY KEY,numbers BLOB NOT NULL)";
    static final String COUNTER="catalog_duplicate_counter";
    static final String CREATE_COUNTER="CREATE TABLE IF NOT EXISTS "+COUNTER+" (id INTEGER PRIMARY KEY CHECK(id=1),next INTEGER NOT NULL)";
    // Separate indexed maxima avoid scanning the inventory. Reviewed groups
    // can be numbered above the last row. Never rewind a retained counter.
    static final String NEXT_NUMBER="SELECT max("
            +"COALESCE((SELECT next FROM "+COUNTER+" WHERE id=1),1),"
            +"COALESCE((SELECT max(number) FROM "+TABLE+"),0)+1,"
            +"COALESCE((SELECT max(smart_group) FROM "+TABLE+"),0)+1,"
            +"COALESCE((SELECT max(exact_group) FROM "+TABLE+"),0)+1)";
    private static volatile String generation="";
    private static final ThreadLocal<String> threadGeneration=new ThreadLocal<>();
    private PreparedDuplicates(){}
    static void setGeneration(String value){
        generation=value!=null&&value.matches(CatalogAnalysis.SNAPSHOT_FORMAT+"-[0-9a-f]{64}")?value:"";
    }
    static String generation(){String local=threadGeneration.get();return local==null?generation:local;}
    static String useThreadGeneration(String value){String prior=threadGeneration.get();threadGeneration.set(value);return prior;}
    static void restoreThreadGeneration(String prior){if(prior==null)threadGeneration.remove();else threadGeneration.set(prior);}
    /** Recognize a persisted generation without trusting unvalidated stamps. */
    static String generationFromKey(String value){
        if(value==null||!value.startsWith("pd:"))return "";
        int end=value.indexOf(':',3);
        if(end<0)return "";
        String version=value.substring(3,end);
        return version.matches(CatalogAnalysis.SNAPSHOT_FORMAT+"-[0-9a-f]{64}")?version:"";
    }
    static String displayGeneration(java.util.List<Song> songs){
        String common="";
        for(Song song:songs){
            String version=generationFromKey(song.duplicateStamp);
            if(version.isEmpty())continue;
            if(!common.isEmpty()&&!common.equals(version))return generation();
            common=version;
        }
        return common.isEmpty()?generation():common;
    }
    static String prefix(){String value=generation();return value.isEmpty()?"pd:unconfigured:":"pd:"+value+":";}
    /** Include every positive signal used in a
     * name match so stale memberships are discarded. */
    static String basis(Song song){
        try{
            MessageDigest hash=MessageDigest.getInstance("SHA-256");
            String[] fields={song.source,song.id,song.url,song.revision,song.title,song.artist,
                    Song.albumLabel(song.album),song.identityFilename(),song.driveId,song.botIdentity,
                    song.md5.toLowerCase(Locale.ROOT),song.observedMd5.toLowerCase(Locale.ROOT),
                    Long.toString(song.catalogSize()),Long.toString(song.matchingDuration()),Long.toString(song.date),Long.toString(song.dateEnd),song.dateKind};
            // Length-prefixed UTF-8 has identical bytes on Android and the build JVM.
            for(String field:fields){
                byte[] bytes=field.getBytes(StandardCharsets.UTF_8);
                int length=bytes.length;
                hash.update((byte)(length>>>24));hash.update((byte)(length>>>16));
                hash.update((byte)(length>>>8));hash.update((byte)length);
                hash.update(bytes);
            }
            byte[] digest=hash.digest();
            return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(digest,16));
        }catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    static String stamp(Song song,String version,int smart,int exact){
        if(smart<=0||exact<=0)throw new IllegalArgumentException("Invalid duplicate membership");
        return "pd:"+version+":"+smart+":"+exact+":"+basis(song);
    }
    /** Return a compact SQL grouping key only after validating the stamp. */
    static String indexKey(Song song){
        String stamp=song.duplicateStamp,prefix=prefix();
        if(generation().isEmpty()||stamp==null||!stamp.startsWith(prefix))return "";
        int end=stamp.lastIndexOf(':');
        if(end<=prefix.length()||!stamp.substring(end+1).equals(basis(song)))return "";
        String key=stamp.substring(0,end);
        return groupFromKey(key,false).isEmpty()?"":key;
    }
    static String groupFromKey(String key,boolean exactOnly){
        String prefix=prefix();
        if(generation().isEmpty()||key==null||!key.startsWith(prefix))return "";
        int split=key.indexOf(':',prefix.length());
        if(split<=prefix.length()||split==key.length()-1)return "";
        String smart=key.substring(prefix.length(),split),exact=key.substring(split+1);
        if(!positiveDigits(smart)||!positiveDigits(exact))return "";
        return exactOnly?exact:smart;
    }
    private static boolean positiveDigits(String value){
        if(value.isEmpty()||value.length()>9||value.charAt(0)=='0')return false;
        for(int i=0;i<value.length();i++)if(value.charAt(i)<'0'||value.charAt(i)>'9')return false;
        return true;
    }
    static String group(Song song,boolean exactOnly){return groupFromKey(indexKey(song),exactOnly);}
    static void attach(Song song,String value){
        song.duplicateStamp=value==null?"":value;
        if(indexKey(song).isEmpty())song.duplicateStamp="";
    }
    // These are candidate hints only. A hash collision cannot suppress a
    // recording: full identity evidence is checked before joining a group.
    static long keyHash(String key){
        long h=0xcbf29ce484222325L;
        for(int i=0;i<key.length();i++){h^=key.charAt(i);h*=0x100000001b3L;}
        return h;
    }
    static java.util.Set<Long> keys(Song song,MusicIdentity.Profile profile){
        java.util.Set<Long> keys=new java.util.LinkedHashSet<>();
        for(String key:UpdateQueue.exactKeys(song))keys.add(keyHash(key));
        if(CompressedFile.is(song))return keys;
        for(String key:CatalogDuplicateMatch.artistKeys(song,profile))keys.add(keyHash(key));
        for(String key:CatalogDuplicateMatch.titleKeys(song,profile))keys.add(keyHash(key));
        return keys;
    }
    static void retain(Song song,Song previous){
        if(indexKey(song).isEmpty()&&previous!=null)attach(song,previous.duplicateStamp);
    }
}
