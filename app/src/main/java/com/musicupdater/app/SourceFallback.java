package com.musicupdater.app;

import java.util.*;

/** One chain per user action. Never retry aliases of the same remote file. */
final class SourceFallback {
    private final Set<String> seen = new HashSet<>();
    private Song first,last;
    // A backup link does not participate in metadata-based song matching.
    // Only a measured full-file digest bound to these bytes is conclusive.
    static List<String> mirrorKey(Song song){
        if(song==null||song.source.isEmpty()||song.title.isEmpty()||song.fileEvidence==null
                ||song.size<=0||song.durationMs<=0||CompressedFile.is(song))return null;
        org.json.JSONArray proof=song.fileEvidence.optJSONArray("sha256");
        if(proof==null||proof.optLong(1)!=song.size||!proof.optString(0).matches("[0-9a-f]{64}")
                ||!proof.optString(2).equalsIgnoreCase(song.observedMd5)||song.observedMd5.isEmpty()
                ||!song.md5.isEmpty()&&!song.md5.equalsIgnoreCase(song.observedMd5))return null;
        // Dates belong to listings, not to the bytes. Keep different versions,
        // sources and display details individually accessible.
        return Arrays.asList(song.source,song.driveSourceId,proof.optString(0),song.title,song.artist,
                Song.albumLabel(song.album),song.fileName,song.mime,String.valueOf(song.size),
                String.valueOf(song.durationMs),song.codec,String.valueOf(song.channels),
                String.valueOf(song.bitrateKbps),String.valueOf(song.sampleRateHz));
    }
    static boolean sameFile(Song a,Song b){
        List<String> key=mirrorKey(a);
        return key!=null&&key.equals(mirrorKey(b));
    }
    boolean backup(Song candidate){return sameFile(first,candidate);}
    boolean hasBackupProof(){return mirrorKey(first)!=null;}
    void tried(Song song) {
        if(first==null)first=song;
        last=song;
        seen.add("id:"+song.id);
        seen.add("url:"+song.url);
        if(!song.botIdentity.isEmpty())seen.add("bot:"+song.botIdentity);
        if(!song.driveId.isEmpty())seen.add("drive:"+song.driveId);
    }
    boolean accepts(Song s) {
        return last!=null && s!=null && !s.url.isEmpty() && !seen.contains("id:"+s.id)
                && !seen.contains("url:"+s.url) && (s.driveId.isEmpty()||!seen.contains("drive:"+s.driveId))
                && (s.botIdentity.isEmpty()||!seen.contains("bot:"+s.botIdentity))
                && !CompressedFile.is(last) && !CompressedFile.is(s);
    }
    static boolean grouped(Song a,Song b,AppSettings settings){
        return !a.id.equals(b.id)&&!UpdateQueue.representativeGroups(Arrays.asList(a,b),settings).isEmpty();
    }
}
