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
    private final Set<String> alternatives = new HashSet<>();
    private final Map<String,List<Song>> representativeGroups=new LinkedHashMap<>();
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
        ordered.sort(Comparator.<Song>comparingInt(song -> fresh.contains(song.id) ? 0 : 1)
                .thenComparingInt(song -> rank(song.source))
                .thenComparing(Comparator.comparingLong((Song song) ->
                        fresh.contains(song.id) && song.observedNew ? song.firstSeenAt : song.date).reversed())
                .thenComparing(song -> song.id));
        // Group strong metadata matches and exact source identities, retaining every
        // candidate so a failed preferred download never removes its alternatives.
        List<Group> groups = new ArrayList<>();
        Map<String, List<Group>> byArtist = new HashMap<>();
        Map<String, Group> exact = new HashMap<>();
        for (Song item : ordered) {
            Group group = null;
            List<String> exactKeys=exactKeys(item);
            for(String key:exactKeys){group=exact.get(key);if(group!=null)break;}
            if (group == null) {
                MusicIdentity.Profile profile = CatalogAnalysis.profile(item);
                Set<String> keys = MusicIdentity.candidateArtistKeys(profile);
                Set<Group> possible = new LinkedHashSet<>();
                if (!"content".equals(settings.duplicateMode)) {
                    for (String key : keys) possible.addAll(byArtist.getOrDefault(key, Collections.emptyList()));
                }
                for (Group candidate : possible) {
                    if (DuplicateDetector.compatibleDuration(item.durationMs, candidate.anchor.durationMs)
                            && MusicIdentity.compare(profile, candidate.profile).automaticMatch()) {
                        group = candidate;
                        break;
                    }
                }
                if (group == null) {
                    group = new Group(item, profile);
                    groups.add(group);
                    for (String key : keys) byArtist.computeIfAbsent(key, unused -> new ArrayList<>()).add(group);
                }
            }
            group.members.add(item);
            for(String key:exactKeys)exact.putIfAbsent(key,group);
        }
        List<Song> deferred = new ArrayList<>();
        long threshold = settings.deferFileBytes();
        pending.clear();
        alternatives.clear();
        representativeGroups.clear();
        for (Group cluster : groups) {
            List<Song> group = cluster.members;
            Song representative=preferredRepresentative(group,settings);
            for (Song item : group) {
                if (item != representative) {
                    alternatives.add(item.id);
                    if(buildRepresentativeGroups)representativeGroups.computeIfAbsent(representative.id,unused->new ArrayList<>()).add(item);
                }
                if(buildQueue){
                    if (Math.max(item.size, item.sizeLowerBound) > threshold) deferred.add(item);
                    else pending.addLast(item);
                }
            }
        }
        pending.addAll(deferred);
    }

    /** Same source/language/size preference for download queue and search. */
    static Song preferredRepresentative(List<Song> group,AppSettings settings){
        Comparator<Song> language=Comparator.comparingInt(item->HEBREW.matcher(item.title).find()?0:1);
        group.sort(language);
        if (settings.preferSmaller) {
            // An unknown size cannot win or lose a size comparison. Keep its fallback position.
            List<Song> sized = new ArrayList<>();
            for (Song item : group) if (item.size > 0) sized.add(item);
            Comparator<Song> bySize = Comparator.comparingLong(item -> item.size);
            sized.sort("size".equals(settings.duplicatePriority) ? bySize : language.thenComparing(bySize));
            int index = 0;
            for (int i = 0; i < group.size(); i++) if (group.get(i).size > 0) group.set(i, sized.get(index++));
        }
        long threshold=settings.deferFileBytes();
        // Deferred files follow ordinary files in the real download queue.
        Song representative = group.get(0);
        for (Song item : group) {
            if (Math.max(item.size, item.sizeLowerBound) <= threshold) { representative = item; break; }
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
        final MusicIdentity.Profile profile;
        final List<Song> members = new ArrayList<>();
        Group(Song anchor, MusicIdentity.Profile profile) { this.anchor = anchor; this.profile = profile; }
    }

    static Set<String> alternativeIds(List<Song> songs, AppSettings settings) {
        if (songs.size() < 2) return Collections.emptySet();
        return new UpdateQueue(songs,settings,false,false).alternatives;
    }

    static Map<String,List<Song>> representativeGroups(List<Song> songs,AppSettings settings) {
        return songs.size()<2?Collections.emptyMap():new UpdateQueue(songs,settings,false,true).representativeGroups;
    }

    private int rank(String source) {
        int rank = sourceOrder.indexOf(source);
        return rank < 0 ? sourceOrder.size() : rank;
    }

    private static String identity(Song song) {
        return "bot".equals(song.source) && !song.driveId.isEmpty() ? "bot:drive:" + song.driveId : song.id;
    }

    int size() { return pending.size(); }
    Song take() {
        if (pending.isEmpty()) return null;
        Song next = pending.removeFirst();
        attempted.add(identity(next)); fresh.remove(next.id);
        return next;
    }
}
