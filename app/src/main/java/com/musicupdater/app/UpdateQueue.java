package com.musicupdater.app;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** A session queue: source order inside each generation, with new discoveries optionally first. */
final class UpdateQueue {
    private final List<String> sourceOrder;
    private final AppSettings settings;
    private final Set<String> seen = new HashSet<>(), attempted = new HashSet<>(), fresh = new HashSet<>();
    private final ArrayDeque<Song> pending = new ArrayDeque<>();

    UpdateQueue(List<Song> initial, AppSettings settings) {
        this.settings = settings; sourceOrder = new ArrayList<>(settings.sourceOrder);
        for (Song song : initial) seen.add(identity(song));
        replace(initial, false);
    }

    /** Replace only pending work; failed/deferred items are attempted once per session. */
    void refresh(List<Song> current) { replace(current, true); }

    private void replace(List<Song> current, boolean promote) {
        LinkedHashMap<String, Song> unique = new LinkedHashMap<>();
        Set<String> identities = new HashSet<>();
        for (Song song : current) {
            String identity = identity(song);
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
        List<List<Song>> groups = new ArrayList<>();
        java.util.Map<String,List<List<Song>>> artistGroups = new java.util.HashMap<>();
        java.util.Map<String,List<Song>> exact = new java.util.HashMap<>();
        for (Song item : ordered) {
            MusicIdentity.Profile profile = MusicIdentity.profile(item.title, item.artist, item.album, item.title);
            java.util.Set<List<Song>> possible = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (String key : MusicIdentity.candidateArtistKeys(profile)) possible.addAll(artistGroups.getOrDefault(key, java.util.Collections.emptyList()));
            List<Song> group = !item.driveId.isEmpty() ? exact.get("drive:" + item.driveId) : null;
            if (group == null && !item.md5.isEmpty()) group = exact.get("md5:" + item.md5);
            if (group == null) for (List<Song> candidate : possible) {
                Song first = candidate.get(0);
                if (DuplicateDetector.compatibleDuration(item.durationMs, first.durationMs)
                        && MusicIdentity.compare(profile, MusicIdentity.profile(first.title, first.artist, first.album, first.title)).automaticMatch()) {
                    group = candidate; break;
                }
            }
            if (group == null) { group = new ArrayList<>(); groups.add(group); }
            group.add(item);
            for (String key : MusicIdentity.candidateArtistKeys(profile)) {
                List<List<Song>> values = artistGroups.computeIfAbsent(key, unused -> new ArrayList<>());
                if (!values.contains(group)) values.add(group);
            }
            if (!item.driveId.isEmpty()) exact.put("drive:" + item.driveId, group);
            if (!item.md5.isEmpty()) exact.put("md5:" + item.md5, group);
        }
        Comparator<Song> language = Comparator.comparingInt(item -> item.title.matches("(?s).*[\\u05D0-\\u05EA].*") ? 0 : 1);
        Comparator<Song> size = Comparator.comparingLong(item -> item.size > 0 ? item.size : Long.MAX_VALUE);
        Comparator<Song> preference = !settings.preferSmaller ? language : "size".equals(settings.duplicatePriority)
                ? size.thenComparing(language) : language.thenComparing(size);
        for (List<Song> group : groups) group.sort(preference);
        groups.sort(Comparator.comparingInt(group -> Math.max(group.get(0).size, group.get(0).sizeLowerBound) > settings.deferFileBytes() ? 1 : 0));
        pending.clear(); for (List<Song> group : groups) pending.addAll(group);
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
