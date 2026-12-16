package com.musicupdater.app;

import java.util.*;

/** One chain per user action. Never retry aliases of the same remote file. */
final class SourceFallback {
    private final Set<String> seen = new HashSet<>();
    private Song last;
    void tried(Song song) {
        last=song;
        seen.add("id:"+song.id);
        seen.add("url:"+song.url);
        if(!song.driveId.isEmpty())seen.add("drive:"+song.driveId);
    }
    boolean accepts(Song s) {
        return last!=null && s!=null && !s.url.isEmpty() && !seen.contains("id:"+s.id)
                && !seen.contains("url:"+s.url) && (s.driveId.isEmpty()||!seen.contains("drive:"+s.driveId))
                && !CompressedFile.is(last) && !CompressedFile.is(s);
    }
    static boolean grouped(Song a,Song b,AppSettings settings){
        return !a.id.equals(b.id)&&!UpdateQueue.representativeGroups(Arrays.asList(a,b),settings).isEmpty();
    }
}
