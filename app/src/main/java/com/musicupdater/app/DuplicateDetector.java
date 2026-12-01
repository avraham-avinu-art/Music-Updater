package com.musicupdater.app;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Session-local decisions. Only strong evidence may suppress a transfer or a second saved copy. */
public final class DuplicateDetector {
    public static final class Match {
        public final String uri, kind, reason;
        Match(String uri, String kind, String reason) { this.uri = uri; this.kind = kind; this.reason = reason; }
        public boolean found() { return !uri.isEmpty(); }
    }
    private static final Match NONE = new Match("", "", "");
    private static final class Candidate {
        final Store.AudioFile file;
        final int order;
        final boolean historical;
        MusicIdentity.Profile profile;
        Set<String> artistKeys;
        long durationMs;
        boolean analyzed;
        Candidate(Store.AudioFile file, int order) {
            this(file, order, false);
        }
        Candidate(Store.AudioFile file, int order, boolean historical) {
            this.file = file; this.order = order; this.historical = historical; durationMs = file.metadata.durationMs;
            // A historical record is never decoded through its old file path. Its
            // current analysis (including later verified enrichment) comes from SQLite.
            analyzed = historical || file.acousticVersion >= AcousticFingerprint.ANALYSIS_VERSION;
        }
        MusicIdentity.Profile profile() {
            if (profile == null) profile = MusicIdentity.profile(file.metadata.title, file.metadata.artist, file.metadata.album, file.name);
            return profile;
        }
    }
    private final Store store;
    private final Storage storage;
    private final AppSettings settings;
    private final BooleanSupplier cancelled;
    private final List<Candidate> files = new ArrayList<>();
    private final Set<String> historicalRefs = new LinkedHashSet<>();
    private Map<String, List<Candidate>> artistIndex;
    private int nextCandidateOrder;
    private final Map<String, String> signatures = new LinkedHashMap<String, String>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 32; }
    };
    public DuplicateDetector(Store store, Storage storage, AppSettings settings, BooleanSupplier cancelled) throws InterruptedException {
        this.store = store; this.storage = storage; this.settings = settings; this.cancelled = cancelled;
        for (Store.AudioFile file : store.audioFiles()) { check(); files.add(new Candidate(file, nextCandidateOrder++)); }
        for (Store.HistoricalAudio previous : store.downloadedAudioHistory()) { check(); addHistory(previous); }
    }
    private void check() throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new InterruptedException("בדיקת הכפילויות נעצרה");
    }
    static boolean compatibleDuration(long a, long b) {
        // Retrieval guard only; the acoustic comparator applies its stricter independent threshold.
        return a <= 0 || b <= 0 || Math.abs(a - b) <= Math.max(2500, Math.max(a, b) / 50);
    }
    public Match beforeDownload(Song song) throws InterruptedException {
        return metadataMatch(song, AudioMetadata.empty().fallback(song));
    }
    public Match metadataMatch(Song song, AudioMetadata.Value metadata) throws InterruptedException {
        check(); // Both conservative metadata and audio comparison are always active.
        AudioMetadata.Value details = metadata.fallback(song);
        MusicIdentity.Profile incoming = MusicIdentity.profile(details.title, details.artist, details.album, song.title);
        if (!canMatchMetadata(incoming)) return NONE;
        for (Candidate candidate : artistCandidates(incoming)) {
            check();
            if (!compatibleDuration(details.durationMs, candidate.durationMs)) continue;
            MusicIdentity.Match match = MusicIdentity.compare(incoming, candidate.profile());
            if (!match.automaticMatch()) continue;
            if (!candidate.historical && !storage.unchanged(candidate.file)) { forget(null, candidate); continue; }
            return new Match(candidate.file.uri, "metadata", candidate.historical
                    ? "כבר הורד בעבר שיר עם שם ואמן תואמים" : "כבר קיים שיר עם שם ואמן תואמים");
        }
        return NONE;
    }
    private static boolean canMatchMetadata(MusicIdentity.Profile profile) {
        // compare() cannot return STRONG for any of these cases, even with identical other metadata.
        return profile.meaningfulTitle && profile.meaningfulArtist && !profile.inputLimited && profile.versions.isEmpty();
    }
    private static void indexCandidate(Map<String, List<Candidate>> index, Candidate candidate) {
        MusicIdentity.Profile profile = candidate.profile();
        if (!canMatchMetadata(profile)) return;
        candidate.artistKeys = MusicIdentity.candidateArtistKeys(profile);
        for (String key : candidate.artistKeys) index.computeIfAbsent(key, ignored -> new ArrayList<>()).add(candidate);
    }
    private List<Candidate> artistCandidates(MusicIdentity.Profile incoming) throws InterruptedException {
        if (artistIndex == null) {
            Map<String, List<Candidate>> built = new HashMap<>();
            for (Candidate candidate : files) { check(); indexCandidate(built, candidate); }
            // Publish only a complete index; cancellation cannot leave a silently partial retrieval map.
            check(); artistIndex = built;
        }
        Set<Candidate> selected = new LinkedHashSet<>();
        for (String key : MusicIdentity.candidateArtistKeys(incoming)) {
            check(); List<Candidate> matches = artistIndex.get(key);
            if (matches != null) selected.addAll(matches);
        }
        List<Candidate> ordered = new ArrayList<>(selected);
        // Preserve the old full-library iteration order when several candidates satisfy the same rules.
        ordered.sort(Comparator.comparingInt(candidate -> candidate.order));
        return ordered;
    }
    public boolean needsAcoustic(long durationMs) throws InterruptedException {
        for (Candidate candidate : files) {
            check();
            if (compatibleDuration(durationMs, candidate.durationMs)) return true;
        }
        return false;
    }
    public Match acousticMatch(AcousticFingerprint.Result incoming) throws InterruptedException {
        check(); if (incoming == null || !incoming.usable) return NONE;
        for (Iterator<Candidate> iterator = files.iterator(); iterator.hasNext();) {
            check(); Candidate candidate = iterator.next();
            if (!compatibleDuration(incoming.durationMs, candidate.durationMs)) continue;
            if (!candidate.historical && !storage.unchanged(candidate.file)) { forget(iterator, candidate); continue; }
            String signature = signatures.get(candidate.file.uri);
            if (!candidate.analyzed) {
                try {
                    AcousticFingerprint.Result value = storage.fingerprint(candidate.file.uri, cancelled);
                    check(); store.recordFingerprint(candidate.file.uri, value);
                    // Verified analysis can enrich a legacy delivery. Drop bounded
                    // historical cache entries so an earlier empty result is not stale.
                    signatures.keySet().removeIf(key -> key.startsWith("history:"));
                    candidate.analyzed = true; signature = value.signature;
                    if (value.durationMs > 0) candidate.durationMs = value.durationMs;
                } catch (InterruptedException stopped) { throw stopped; }
                catch (Exception unavailable) {
                    // Retry a transient provider failure next session, but not for every song in this session.
                    candidate.analyzed = true; signature = "";
                }
                signatures.put(candidate.file.uri, signature);
            } else if (signature == null) {
                signature = candidate.historical ? store.historicalFingerprintFor(candidate.file.uri) : store.fingerprintFor(candidate.file.uri);
                signatures.put(candidate.file.uri, signature);
            }
            if (!signature.isEmpty() && AcousticSignature.compare(incoming.signature, signature).sameRecording)
                return new Match(candidate.file.uri, "acoustic", candidate.historical
                        ? "השמע תואם לשיר שהורד בעבר דרך האפליקציה"
                        : "לא נשמר עותק נוסף: השמע תואם להקלטה שכבר קיימת");
        }
        return NONE;
    }
    private void forget(Iterator<Candidate> iterator, Candidate candidate) {
        store.forgetUnavailableFile(candidate.file.uri); signatures.remove(candidate.file.uri);
        if (artistIndex != null && candidate.artistKeys != null) for (String key : candidate.artistKeys) {
            List<Candidate> matches = artistIndex.get(key);
            if (matches == null) continue;
            matches.remove(candidate);
            if (matches.isEmpty()) artistIndex.remove(key);
        }
        if (iterator == null) files.remove(candidate); else iterator.remove();
    }
    public void saved(String uri, AcousticFingerprint.Result acoustic) {
        // This runs after the commit point; a late cancel must not undo a completed song's status.
        Store.AudioFile file = store.audioFile(uri);
        if (file == null) return;
        Candidate candidate = new Candidate(file, nextCandidateOrder++);
        files.add(candidate);
        if (artistIndex != null) indexCandidate(artistIndex, candidate);
        if (acoustic != null) signatures.put(uri, acoustic.signature);
    }
    public void saved(Song song, String uri, AcousticFingerprint.Result acoustic) {
        saved(uri, acoustic);
        String ref = store.historicalUri(song);
        if (!ref.isEmpty()) {
            Store.HistoricalAudio previous = store.historicalAudio(ref);
            if (previous != null) addHistory(previous);
        }
    }
    private void addHistory(Store.HistoricalAudio previous) {
        if (!historicalRefs.add(previous.ref)) return;
        Store.AudioFile file = new Store.AudioFile(previous.ref, previous.name, previous.metadata,
                previous.acousticVersion, 0, 0);
        Candidate candidate = new Candidate(file, nextCandidateOrder++, true);
        files.add(candidate);
        if (artistIndex != null) indexCandidate(artistIndex, candidate);
    }
}
