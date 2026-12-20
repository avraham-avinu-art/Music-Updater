package com.musicupdater.app;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Locale;
import java.util.List;
import java.util.Set;

/** A session queue: source order inside each generation, with new discoveries optionally first. */
final class UpdateQueue {
    private final List<String> sourceOrder;
    private final AppSettings settings;
    private final Set<String> seen = new HashSet<>(), attempted = new HashSet<>(), fresh = new HashSet<>();
    private final Map<String,String> fallbackRoots=new HashMap<>();
    private final Set<String> alternatives = new HashSet<>();
    private final Map<String,List<Song>> representativeGroups=new LinkedHashMap<>();
    private final Map<List<String>,ArrayDeque<Song>> backupLinks=new HashMap<>();
    private final Set<List<String>> handledFiles=new HashSet<>();
    private final ArrayDeque<Song> pending = new ArrayDeque<>();
    private final boolean buildQueue,buildRepresentativeGroups;
    private static final java.util.regex.Pattern HEBREW=java.util.regex.Pattern.compile("[\\u05D0-\\u05EA]");

    UpdateQueue(List<Song> initial, AppSettings settings) {this(initial,settings,true,true);}
    private UpdateQueue(List<Song> initial,AppSettings settings,boolean buildQueue,boolean buildRepresentativeGroups){
        this.settings=settings;this.buildQueue=buildQueue;this.buildRepresentativeGroups=buildRepresentativeGroups;
        sourceOrder=new ArrayList<>(settings.sourceOrder);
        if(buildQueue)for(Song song:initial)seen.add(identity(song));
        replace(initial,false);
    }

    /** Replace only pending work; failed/deferred items are attempted once per session. */
    void refresh(List<Song> current) { replace(current, true); }

    private void replace(List<Song> current, boolean promote) {
        LinkedHashMap<String, Song> unique = new LinkedHashMap<>();
        Set<String> identities = new HashSet<>();
        for (Song song : current) {
            // A display grouping must account for every distinct result ID,
            // including two archive entries with the same Drive identity.
            String identity = buildQueue ? identity(song) : song.id;
            if (promote && seen.add(identity) && (!"bot".equals(song.source) || song.observedNew)) fresh.add(song.id);
            if (!attempted.contains(identity) && identities.add(identity)) unique.putIfAbsent(song.id, song);
        }
        fresh.retainAll(unique.keySet());
        List<Song> ordered = new ArrayList<>(unique.values());
        Comparator<Song> priority=Comparator.<Song>comparingInt(song -> fresh.contains(song.id) ? 0 : 1)
                .thenComparingInt(song -> rank(song.source))
                .thenComparing(Comparator.comparingLong((Song song) ->
                        fresh.contains(song.id) && song.observedNew ? song.firstSeenAt : song.date).reversed())
                .thenComparing(song -> song.id);
        ordered.sort(priority);
        List<Group> groups=new ArrayList<>();
        Map<String,Group> prepared=new HashMap<>();
        List<Song> unresolved=new ArrayList<>();
        boolean exactOnly="content".equals(settings.duplicateMode);
        for(Song item:ordered){
            PageRead.checkpoint();
            String key=PreparedDuplicates.group(item,exactOnly);
            if(key.isEmpty()){unresolved.add(item);continue;}
            Group group=prepared.get(key);
            if(group==null){group=new Group(item,null);prepared.put(key,group);groups.add(group);}
            group.members.add(item);
        }
        if(!exactOnly&&!unresolved.isEmpty()&&ordered.size()>1&&ordered.size()<=512){
            Map<String,String> stamps=new HashMap<>();
            for(Map.Entry<String,Group> entry:prepared.entrySet())
                for(Song song:entry.getValue().members)stamps.put(song.id,entry.getKey());
            groups.clear();
            Map<Integer,Group> compiled=new LinkedHashMap<>();
            for(RecordingGroups.Membership row:RecordingGroups.compile(ordered,stamps))
                compiled.computeIfAbsent(row.smart,k->new Group(row.song,null)).members.add(row.song);
            groups.addAll(compiled.values());
            unresolved.clear();
        }
        // Do not construct matching profiles unless a genuinely unresolved
        // observation (private source, old schema or changed bytes) exists.
        Map<String, Set<Group>> byArtist = new HashMap<>();
        Map<String, Set<Group>> byTitle = new HashMap<>();
        Map<String, Group> exact = new HashMap<>();
        if(!unresolved.isEmpty()){
            for(Group group:groups){
                for(Song member:group.members)for(String key:exactKeys(member))exact.putIfAbsent(key,group);
                if(!exactOnly)for(Song member:group.members)indexProfile(group,member,byArtist,byTitle);
            }
        }
        for (Song item : unresolved) {
            PageRead.checkpoint();
            Group group = null;
            List<String> exactKeys=exactKeys(item);
            for(String key:exactKeys){group=exact.get(key);if(group!=null)break;}
            if (group == null) {
                MusicIdentity.Profile profile = CatalogAnalysis.profile(item);
                Set<Group> possible = new LinkedHashSet<>(),titleHits=new HashSet<>();
                if (!exactOnly) {
                    for(String key:CatalogDuplicateMatch.artistKeys(item,profile))possible.addAll(byArtist.getOrDefault(key,Collections.emptySet()));
                    for(String key:CatalogDuplicateMatch.titleKeys(item,profile))titleHits.addAll(byTitle.getOrDefault(key,Collections.emptySet()));
                }
                int best=-1;
                for (Group candidate : possible) {
                    PageRead.checkpoint();
                    if (titleHits.contains(candidate)&&compatible(item,profile,candidate)) {
                        int value=CatalogDuplicateMatch.bestEvidence(item,candidate.members);
                        if(value>best){best=value;group=candidate;}
                    }
                }
                if (group == null) {
                    group = new Group(item, profile);
                    groups.add(group);
                }
            }
            group.members.add(item);
            if(!exactOnly)indexProfile(group,item,byArtist,byTitle);
            for(String key:exactKeys)exact.putIfAbsent(key,group);
        }
        List<Song> deferred = new ArrayList<>();
        long threshold = settings.deferFileBytes();
        pending.clear();
        alternatives.clear();
        fallbackRoots.clear();
        backupLinks.clear();
        representativeGroups.clear();
        // Grouping prepared rows first must not change queue priority.
        groups.sort((a,b)->priority.compare(a.members.get(0),b.members.get(0)));
        for (Group cluster : groups) {
            PageRead.checkpoint();
            List<Song> group = cluster.members;
            if(group.size()>1)group.sort(priority);
            Song representative=preferredRepresentative(group,settings);
            for (Song item : group) {
                if(buildQueue && settings.fallbackDownload && group.size()>1)fallbackRoots.put(item.id,representative.id);
                if (item != representative) {
                    alternatives.add(item.id);
                    if(buildRepresentativeGroups)representativeGroups.computeIfAbsent(representative.id,unused->new ArrayList<>()).add(item);
                }
                if(buildQueue){
                    List<String> file=SourceFallback.mirrorKey(item);
                    if(file!=null){
                        if(handledFiles.contains(file))continue;
                        ArrayDeque<Song> mirrors=backupLinks.putIfAbsent(file,new ArrayDeque<>());
                        if(mirrors!=null){mirrors.addLast(item);continue;}
                    }
                    if (Math.max(item.catalogSize(), item.sizeLowerBound) > threshold) deferred.add(item);
                    else pending.addLast(item);
                }
            }
        }
        pending.addAll(deferred);
    }

    private static void indexProfile(Group group,Song member,Map<String,Set<Group>> artists,Map<String,Set<Group>> titles){
        if(CompressedFile.is(member))return;
        if(group.profile==null)group.profile=CatalogAnalysis.profile(group.anchor);
        MusicIdentity.Profile profile=member==group.anchor?group.profile:CatalogAnalysis.profile(member);
        for(String key:CatalogDuplicateMatch.artistKeys(member,profile))artists.computeIfAbsent(key,k->new LinkedHashSet<>()).add(group);
        for(String key:CatalogDuplicateMatch.titleKeys(member,profile))titles.computeIfAbsent(key,k->new LinkedHashSet<>()).add(group);
    }
    private static boolean compatible(Song item,MusicIdentity.Profile profile,Group group){
        for(Song member:group.members){
            if(!CatalogDuplicateMatch.compatible(item,profile,member,member==group.anchor?group.profile:CatalogAnalysis.profile(member))
                    &&!CatalogDuplicateMatch.literalAlias(item,profile,member,group.members))return false;
        }
        return true;
    }

    /** Same source/language/size preference for download queue and search. */
    static Song preferredRepresentative(List<Song> group,AppSettings settings){
        Comparator<Song> language=Comparator.comparingInt(item->HEBREW.matcher(item.title).find()?0:1);
        group.sort(language);
        if (settings.preferSmaller) {
            // An unknown size cannot win or lose a size comparison. Keep its fallback position.
            List<Song> sized = new ArrayList<>();
            for (Song item : group) if (item.catalogSize() > 0) sized.add(item);
            Comparator<Song> bySize = Comparator.comparingLong(Song::catalogSize);
            sized.sort("size".equals(settings.duplicatePriority) ? bySize : language.thenComparing(bySize));
            int index = 0;
            for (int i = 0; i < group.size(); i++) if (group.get(i).catalogSize() > 0) group.set(i, sized.get(index++));
        }
        long threshold=settings.deferFileBytes();
        // Deferred files follow ordinary files in the real download queue.
        Song representative = group.get(0);
        for (Song item : group) {
            if (Math.max(item.catalogSize(), item.sizeLowerBound) <= threshold) { representative = item; break; }
        }
        return representative;
    }
    static List<String> exactKeys(Song song){
        List<String> keys=new ArrayList<>(3);
        if(!song.driveId.isEmpty())keys.add("drive:"+song.driveId);
        if(!song.md5.isEmpty())keys.add("md5:"+song.md5.toLowerCase(Locale.ROOT));
        if(!song.observedMd5.isEmpty()){
            String key="md5:"+song.observedMd5.toLowerCase(Locale.ROOT);
            if(!keys.contains(key))keys.add(key);
        }
        return keys;
    }

    private static final class Group {
        final Song anchor;
        MusicIdentity.Profile profile;
        final List<Song> members = new ArrayList<>();
        Group(Song anchor, MusicIdentity.Profile profile) { this.anchor = anchor; this.profile = profile; }
    }

    static Set<String> alternativeIds(List<Song> songs, AppSettings settings) {
        if (songs.size() < 2) return Collections.emptySet();
        String previous=PreparedDuplicates.useThreadGeneration(PreparedDuplicates.displayGeneration(songs));
        try{return new UpdateQueue(songs,settings,false,false).alternatives;}
        finally{PreparedDuplicates.restoreThreadGeneration(previous);}
    }

    static Map<String,List<Song>> representativeGroups(List<Song> songs,AppSettings settings) {
        if(songs.size()<2)return Collections.emptyMap();
        String previous=PreparedDuplicates.useThreadGeneration(PreparedDuplicates.displayGeneration(songs));
        try{return new UpdateQueue(songs,settings,false,true).representativeGroups;}
        finally{PreparedDuplicates.restoreThreadGeneration(previous);}
    }

    private int rank(String source) {
        int rank = sourceOrder.indexOf(source);
        return rank < 0 ? sourceOrder.size() : rank;
    }

    private static String identity(Song song) {
        return "bot".equals(song.source) && !song.driveId.isEmpty() ? "bot:drive:" + song.driveId : song.id;
    }

    int size() { return pending.size(); }
    Song peek() { return pending.peekFirst(); }
    Song takeAlternative(Song original,SourceFallback chain){
        List<String> file=SourceFallback.mirrorKey(original);
        ArrayDeque<Song> mirrors=file==null?null:backupLinks.get(file);
        while(mirrors!=null&&!mirrors.isEmpty()){
            Song alternate=mirrors.removeFirst();
            if(!chain.accepts(alternate)||settings.sizeBlocked(alternate))continue;
            attempted.add(identity(alternate));fresh.remove(alternate.id);return alternate;
        }
        String root=fallbackRoots.get(original.id);
        if(root==null)return null;
        for(java.util.Iterator<Song> it=pending.iterator();it.hasNext();){
            Song s=it.next();
            if(!chain.accepts(s)||settings.sizeBlocked(s)||!root.equals(fallbackRoots.get(s.id)))continue;
            it.remove();attempted.add(identity(s));fresh.remove(s.id);
            return s;
        }
        return null;
    }
    Song take() {
        if (pending.isEmpty()) return null;
        Song next = pending.removeFirst();
        List<String> file=SourceFallback.mirrorKey(next);
        if(file!=null)handledFiles.add(file);
        attempted.add(identity(next)); fresh.remove(next.id);
        return next;
    }
}
