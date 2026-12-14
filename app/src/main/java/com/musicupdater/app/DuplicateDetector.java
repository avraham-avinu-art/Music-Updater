package com.musicupdater.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Indexed preflight, with acoustic work limited to uncertain title matches. */
public final class DuplicateDetector {
    public static final class Match {
        public final String uri, kind, reason;
        Match(String uri, String kind, String reason) { this.uri = uri; this.kind = kind; this.reason = reason; }
        public boolean found() { return !uri.isEmpty(); }
    }
    private static final Match NONE = new Match("", "", "");
    static final class Evidence {
        final Store.AudioFile file;
        final List<MusicIdentity.Profile> profiles;
        Evidence(Store.AudioFile file, Song source) {
            this.file = file;
            if (source != null && "local".equals(source.source)) source = null;
            profiles = MusicIdentity.evidenceProfiles(source == null ? "" : source.title,
                    source == null ? "" : source.artist, source == null ? "" : source.album,
                    file.metadata.title, file.metadata.artist, file.metadata.album,
                    source != null && !source.fileName.isEmpty() ? source.fileName : file.name);
        }
        boolean historical() { return file.uri.startsWith("history:"); }
        boolean reference() { return Store.referenceRef(file.uri); }
        Store.AudioFile physicalReference() { return new Store.AudioFile(Store.referencePath(file.uri),file.name,file.metadata,file.acousticVersion,file.size,file.modified); }
    }
    private final Store store;
    private final Storage storage;
    private final BooleanSupplier cancelled;
    private final Map<String,String> signatures = new LinkedHashMap<String,String>(32,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,String> eldest) { return size() > 32; }
    };
    public DuplicateDetector(Store store, Storage storage, AppSettings settings, BooleanSupplier cancelled) throws InterruptedException {
        this.store = store; this.storage = storage; this.cancelled = cancelled; check();
    }
    private void check() throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new InterruptedException(AppText.duplicate_detector_check);
    }
    static boolean compatibleDuration(long a, long b) {
        return a <= 0 || b <= 0 || Math.abs(a-b) <= Math.max(2500,Math.max(a,b)/50);
    }
    private static List<MusicIdentity.Profile> incoming(Song s, AudioMetadata.Value tags) {
        return MusicIdentity.evidenceProfiles(s.title,s.artist,s.album,tags.title,tags.artist,tags.album,s.identityFilename());
    }
    private boolean valid(Evidence candidate) {
        if (candidate.historical() || candidate.reference() || storage.unchanged(candidate.file)) return true;
        store.forgetUnavailableFile(candidate.file.uri); signatures.remove(candidate.file.uri); return false;
    }
    public Match beforeDownload(Song song) throws InterruptedException { return metadataMatch(song, AudioMetadata.empty()); }
    public Match metadataMatch(Song song, AudioMetadata.Value tags) throws InterruptedException {
        check();
        if(CompressedFile.is(song))return NONE;
        List<MusicIdentity.Profile> profiles = incoming(song,tags);
        long duration = tags.durationMs > 0 ? tags.durationMs : song.durationMs;
        Set<String> titleKeys = MusicIdentity.evidenceTitleKeys(profiles);
        Set<String> artistKeys = MusicIdentity.evidenceArtistKeys(profiles);
        Set<String> exact = new LinkedHashSet<>();
        for (String key : titleKeys) if (key.startsWith("t:c:")) exact.add(key);
        Set<String> examined = new LinkedHashSet<>();
        // Exact title candidates first; all existing evidence checks still apply.
        Match match = matchMetadata(profiles,duration,exact,artistKeys,examined);
        return match.found() || exact.equals(titleKeys) ? match
                : matchMetadata(profiles,duration,titleKeys,artistKeys,examined);
    }
    private Match matchMetadata(List<MusicIdentity.Profile> profiles, long duration, Set<String> titles,
                                Set<String> artists, Set<String> examined) throws InterruptedException {
        for (String ref : store.duplicateRefs(titles,artists,cancelled)) {
            if (!examined.add(ref)) continue;
            check(); Evidence c = store.duplicateEvidence(ref);
            if (c == null || CompressedFile.is(c.file.name,"") || !compatibleDuration(duration,c.file.metadata.durationMs)
                    || !(MusicIdentity.strongEvidenceMatch(profiles,c.profiles)
                        || MusicIdentity.measuredEvidenceMatch(profiles,c.profiles,duration,c.file.metadata.durationMs))
                    || !valid(c)) continue;
            return new Match(ref,"metadata",c.reference()?AppText.reference_duplicate_reason:c.historical()?AppText.duplicate_detector_match:AppText.duplicate_detector_match_2);
        }
        return NONE;
    }
    /** Returns only uncertain title candidates capable of yielding acoustic evidence. */
    public List<String> acousticCandidates(Song song, AudioMetadata.Value tags) throws InterruptedException {
        check();
        if(CompressedFile.is(song))return java.util.Collections.emptyList();
        List<MusicIdentity.Profile> profiles = incoming(song,tags);
        long duration = tags.durationMs > 0 ? tags.durationMs : song.durationMs;
        List<String> result = new ArrayList<>();
        for (String ref : store.duplicateRefs(MusicIdentity.evidenceTitleKeys(profiles),null,cancelled)) {
            check(); Evidence c = store.duplicateEvidence(ref);
            if (c == null || CompressedFile.is(c.file.name,"") || !compatibleDuration(duration,c.file.metadata.durationMs)) continue;
            if (c.historical() && c.file.acousticVersion < AcousticFingerprint.ANALYSIS_VERSION) continue;
            if (!MusicIdentity.suspectedEvidenceMatch(profiles,c.profiles) || !valid(c)) continue;
            if (c.historical() && store.historicalFingerprintFor(ref).isEmpty()) continue;
            if(c.reference()&&c.file.acousticVersion<AcousticFingerprint.ANALYSIS_VERSION&&!storage.unchanged(c.physicalReference()))continue;
            result.add(ref);
        }
        return result;
    }
    public Match acousticMatch(List<String> refs, AcousticFingerprint.Result incoming) throws InterruptedException {
        check(); if (incoming == null || !incoming.usable) return NONE;
        for (String ref : refs) {
            check(); Evidence c = store.duplicateEvidence(ref);
            if (c == null || !compatibleDuration(incoming.durationMs,c.file.metadata.durationMs) || !valid(c)) continue;
            String signature = signatures.get(ref);
            if (signature == null) {
                if (!c.historical() && c.file.acousticVersion < AcousticFingerprint.ANALYSIS_VERSION) {
                    try {
                        if(c.reference()&&!storage.unchanged(c.physicalReference()))continue;
                        AcousticFingerprint.Result value = storage.fingerprint(Store.referencePath(ref),cancelled);
                        check(); if(c.reference())store.recordReferenceFingerprint(ref,value);else store.recordFingerprint(ref,value);
                        signatures.keySet().removeIf(key -> key.startsWith("history:"));
                        signature = value.signature;
                    } catch (InterruptedException stopped) { throw stopped; }
                    catch (Exception unavailable) { signature = ""; }
                } else signature = c.reference()?store.referenceFingerprint(ref):c.historical()?store.historicalFingerprintFor(ref):store.fingerprintFor(ref);
                signatures.put(ref,signature);
            }
            if (!signature.isEmpty() && AcousticSignature.compare(incoming.signature,signature).sameRecording)
                return new Match(ref,"acoustic",c.reference()?AppText.reference_duplicate_reason:c.historical()?AppText.duplicate_detector_match_3:AppText.duplicate_detector_match_4);
        }
        return NONE;
    }
    public void saved(String uri, AcousticFingerprint.Result acoustic) {
        // The completed save and SQLite triggers record changed index keys durably.
        if (acoustic != null) signatures.put(uri,acoustic.signature);
    }
    public void saved(Song song,String uri,AcousticFingerprint.Result acoustic) { saved(uri,acoustic); }
}
