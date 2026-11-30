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
    private final Set<String> seen = new HashSet<>(), attempted = new HashSet<>(), fresh = new HashSet<>();
    private final ArrayDeque<Song> pending = new ArrayDeque<>();

    UpdateQueue(List<Song> initial, AppSettings settings) {
        sourceOrder = new ArrayList<>(settings.sourceOrder);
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
        pending.clear(); pending.addAll(ordered);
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
