package com.musicupdater.app;

import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;

/** A source item. A zero date means that the source did not provide a usable date. */
public final class Song {
    static final String ARCHIVE_ARRIVAL = "archive-arrival";
    // Reuse the native regular expression across bulk archive decoding.
    private static final java.util.regex.Pattern SINGLE_YEAR_LABEL = java.util.regex.Pattern.compile("singles? (?:[0-9]{4}|[0-9]{4} [0-9]{4})");
    public String id = "", source = "", title = "", artist = "", album = "";
    public String fileName = "", sourceTitle = "";
    public String url = "", mime = "audio/mpeg", driveId = "", resourceKey = "", md5 = "";
    public String revision = "", cover = "", dateKind = "unknown";
    /** Source-provided month precision is distinct from an exact publication day. */
    public String archiveMonthId = "", archiveMonthLabel = "";
    public String driveSourceId = "", driveSourceName = "", parentFolderId = "", parentFolderName = "", albumArtist = "";
    public int parentFolderDepth;
    // Source inventory only. Audio tags may describe an individual track.
    boolean multiTrackFolder;
    String releaseId="", releaseTitle="";
    int releaseTracks;
    void retainRelease(Song prior){
        if(prior==null||!releaseId.isEmpty()||prior.releaseId.isEmpty()||
                !source.equals(prior.source)||!id.equals(prior.id))return;
        releaseId=prior.releaseId;releaseTitle=prior.releaseTitle;releaseTracks=prior.releaseTracks;
    }
    String botIdentity="",botRevision="";
    // The archive historically called both an opaque binding and an index
    // placeholder "driveId". Preserve its observation key independently.
    String botArchiveKey="";
    String botKey(){
        if(!botArchiveKey.isEmpty())return botArchiveKey;
        return !driveId.isEmpty()?driveId:botIdentity;
    }
    private static final java.util.regex.Pattern HEX_32=java.util.regex.Pattern.compile("[a-f0-9]{32}");
    private static final java.util.regex.Pattern HEX_64=java.util.regex.Pattern.compile("[a-f0-9]{64}");
    void normalizeBotLink(){
        if(!"bot".equals(source))return;
        if(driveId.startsWith("shirbot_row_") || (driveId.length()==32&&HEX_32.matcher(driveId).matches())){
            if(botArchiveKey.isEmpty())botArchiveKey=driveId;
            if(botIdentity.isEmpty()&&!driveId.startsWith("shirbot_row_"))botIdentity=driveId;
            driveId="";
        }
        if(url.isEmpty()||driveId.isEmpty()&&url.startsWith("https://drive.google.com/uc?")){
            String page=SourceRepository.botPage(id);
            if(!page.isEmpty())url=page;
        }
    }
    boolean priorBotDetails;
    static boolean directDuration(String method){
        return "whole-audio-packets".equals(method)||"full-decoded-audio".equals(method)
                ||"verified-audio-header".equals(method)||"audio-container-header".equals(method)
                ||"audio-header".equals(method)||"inline-media-player".equals(method);
    }
    private JSONArray durationEvidence(){
        JSONArray record=fileEvidence==null?null:fileEvidence.optJSONArray("durationMs");
        return record!=null&&record.optLong(0)==durationMs&&record.optLong(2)>0?record:null;
    }
    void preferMeasuredDuration(Song old){
        if(old==null||old.durationMs<=0||url.isEmpty()
                ||!sameFile(old)&&!("bot".equals(source)&&source.equals(old.source)&&id.equals(old.id)
                        &&!botIdentity.isEmpty()&&botIdentity.equals(old.botIdentity))
                ||size>0&&old.size>0&&size!=old.size
                ||!observedMd5.isEmpty()&&!old.observedMd5.isEmpty()&&!observedMd5.equalsIgnoreCase(old.observedMd5)
                ||CompressedFile.is(this))return;
        JSONArray previous=old.durationEvidence(),current=durationEvidence();
        if(previous==null||!directDuration(previous.optString(1)))return;
        if(durationMs>0&&current!=null&&!("provider-catalog-metadata".equals(current.optString(1))
                ||current.optString(1).startsWith("external-audio-")))return;
        durationMs=old.durationMs;durationCheckedAt=previous.optLong(2);
        if(fileEvidence!=null)fileEvidence.remove("durationMs");
        recordEvidence("durationMs",durationMs,previous.optString(1),durationCheckedAt);
    }
    void restoreBotDetails(Song old){
        if(old==null||!"bot".equals(source)||!"bot".equals(old.source)||!id.equals(old.id)
                ||id.isEmpty())return;
        boolean sameBinding=!botIdentity.isEmpty()&&botIdentity.equals(old.botIdentity);
        boolean sameName=!recordingKey().isEmpty()&&recordingKey().equals(old.recordingKey());
        boolean sameOriginal=!sourceTitle.isEmpty()&&sourceTitle.equals(old.sourceTitle)&&artist.equals(old.artist);
        if(!sameBinding&&!sameName&&!sameOriginal)return;
        if(botIdentity.isEmpty()&&(!botKey().isEmpty()&&botKey().equals(old.botKey())||!botRevision.isEmpty()))botIdentity=old.botIdentity;
        if(sameFile(old)&&!old.priorBotDetails){preferMeasuredDuration(old);return;}
        if(!botIdentity.isEmpty()&&!old.botIdentity.isEmpty()&&!botIdentity.equals(old.botIdentity))return;
        if(size>0&&old.size>0&&size!=old.size)return;
        // A rounded duration from a provider must not erase an independently
        // observed size, date or codec on the same catalog entry.
        if(sameBinding)preferMeasuredDuration(old);
        if(durationMs<=0&&old.durationMs>0){durationMs=old.durationMs;priorBotDetails=true;}
        if(size<=0&&old.size>0){size=old.size;priorBotDetails=true;}
        inheritSizeEstimate(old);
        if(bitrateKbps<=0)bitrateKbps=old.bitrateKbps;
        if(sampleRateHz<=0)sampleRateHz=old.sampleRateHz;
        if(channels<=0)channels=old.channels;
        if(codec.isEmpty())codec=old.codec;
        if(!clearUnassignedBotDate()&&old.date>0&&(date<=0||"archive-month".equals(dateKind)&&dateFitsMonth(old.date)
                &&!"archive-month".equals(old.dateKind))){
            date=old.date;dateEnd=old.dateEnd;dateKind=old.dateKind;priorBotDetails=true;
        }
        if(sameBinding&&old.fileEvidence!=null&&old.fileEvidence.has("sha256")&&size==old.size
                &&(observedMd5.isEmpty()||observedMd5.equalsIgnoreCase(old.observedMd5))){
            observedMd5=old.observedMd5;
            retainEvidence(old.fileEvidence);
        }
    }
    // Comparison-only evidence for other providers without a verified migration.
    long recordingDurationHint;
    long matchingDuration(){return durationMs>0?durationMs:recordingDurationHint;}
    String recordingKey(){
        String t=MusicIdentity.normalize(title),a=MusicIdentity.normalize(artist);
        if(source.isEmpty()||id.isEmpty()||t.isEmpty()||a.isEmpty())return "";
        return source+"\0"+id+"\0"+t+"\0"+a;
    }
    void retainRecordingHint(Song previous){
        if(previous==null||matchingDuration()>0||previous.matchingDuration()<=0)return;
        String key=recordingKey();
        if(!key.isEmpty()&&key.equals(previous.recordingKey()))recordingDurationHint=previous.matchingDuration();
    }

    public long date, dateEnd, firstSeenAt, size, sizeLowerBound, durationMs;
    /** Verified file upload date, independent of publication date. */
    public long driveUploadDate;
    public long driveModifiedDate;
    public String driveUploadDatePrecision="";
    public boolean driveUploadDateNeedsReview;
    // The legacy sizeEstimate column contains the size explicitly published by the source.
    // It is complete catalog information; size retains actual transport bytes when available.
    public long sizeEstimate, sizeCheckedAt, durationCheckedAt;
    // Published labels may be rounded. Reserve this flag for calculated values.
    boolean calculatedSize;
    void inheritSizeEstimate(Song previous){
        if(size>0 || previous.sizeEstimate<=0)return;
        if(sizeEstimate<=0 || calculatedSize && !previous.calculatedSize){
            sizeEstimate=previous.sizeEstimate;
            calculatedSize=previous.calculatedSize;
        }
    }
    boolean needsSizeProbe(){return size<=0 && (sizeEstimate<=0 || calculatedSize);}
    public long catalogSize() { return size>0 ? size : Math.max(0,sizeEstimate); }
    // Provider-reported encoding bitrate, in kbps. Zero denotes unknown.
    public int bitrateKbps, sampleRateHz, channels;
    public String codec="";
    public String observedMd5="", fileInfoMethod="";
    JSONObject catalogAnalysis;
    String duplicateStamp="";
    JSONObject fileEvidence;

    void recordEvidence(String field,long value,String method,long time) {
        if(value<=0 || time<=0 || method.isEmpty() || ("date".equals(field)&&value!=date))return;
        try {
            if(fileEvidence==null)fileEvidence=new JSONObject();
            org.json.JSONArray previous=fileEvidence.optJSONArray(field);
            if(previous!=null && previous.optLong(0)==value && previous.optLong(2)>=time)return;
            fileEvidence.put(field,new org.json.JSONArray().put(value).put(method).put(time));
        } catch(JSONException impossible){throw new IllegalStateException(impossible);}
    }
    void recordFullHash(String sha256,long bytes,String checksum,long checkedAt){
        if(bytes<=0||bytes!=size||sha256==null||!HEX_64.matcher(sha256).matches()||checkedAt<=0
                ||checksum==null||!HEX_32.matcher(checksum).matches())return;
        if(fileEvidence==null)fileEvidence=new JSONObject();
        try{fileEvidence.put("sha256",new JSONArray().put(sha256).put(bytes).put(checksum).put(checkedAt));}
        catch(JSONException e){throw new IllegalStateException(e);}
        observedMd5=checksum;
    }
    void retainEvidence(JSONObject evidence) {
        if(evidence==null)return;
        JSONArray proof=evidence.optJSONArray("sha256");
        if(proof!=null&&proof.optLong(1)==size&&!proof.optString(2).isEmpty()
                &&(observedMd5.isEmpty()||observedMd5.equalsIgnoreCase(proof.optString(2)))){
            if(fileEvidence==null)fileEvidence=new JSONObject();
            try{fileEvidence.put("sha256",proof);}catch(JSONException e){throw new IllegalStateException(e);}
        }
        for(String field:new String[]{"size","durationMs","bitrateKbps","sampleRateHz","channels"}) {
            org.json.JSONArray record=evidence.optJSONArray(field);
            long expected="size".equals(field)?size:"durationMs".equals(field)?durationMs:
                    "sampleRateHz".equals(field)?sampleRateHz:"channels".equals(field)?channels:bitrateKbps;
            if(record!=null && record.optLong(0)==expected)
                recordEvidence(field,expected,record.optString(1),record.optLong(2));
        }
    }
    private static java.time.LocalDate day(long millis){
        return java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.of("Asia/Jerusalem")).toLocalDate();
    }
    // Exact source day > explicit adjudication > public file upload > external fallback.
    int canonicalDateRank(){
        // Modification time is an observation, not a verified creation/publication date.
        if(date<=0||"archive-month".equals(dateKind)||"unknown".equals(dateKind)||"drive-modified".equals(dateKind)||"drive-modified-day".equals(dateKind))return 0;
        if(dateEnd>0&&!day(date).equals(day(dateEnd)))return 0;
        if("external-release".equals(dateKind)||"source-modified".equals(dateKind))return 1;
        if("drive-created".equals(dateKind)||ARCHIVE_ARRIVAL.equals(dateKind))return 2;
        if("user-approved".equals(dateKind))return 3;
        return 4;
    }
    boolean sameFile(Song other){
        return other!=null&&source.equals(other.source)&&id.equals(other.id)&&url.equals(other.url)&&revision.equals(other.revision);
    }
    boolean needsBotDay(){
        return "bot".equals(source)&&!botIdentity.isEmpty()&&"archive-month".equals(dateKind)&&date>0&&dateEnd>date;
    }
    boolean applyModifiedDay(Song observed,long timestamp,long now){
        if(!needsBotDay()||!sameFile(observed)||!botIdentity.equals(observed.botIdentity)
                ||timestamp<date||timestamp>dateEnd||timestamp>now)return false;
        date=timestamp;dateEnd=0;dateKind="source-modified";return true;
    }
    private boolean dateFitsMonth(long value){
        return !"archive-month".equals(dateKind)||date<=0||dateEnd<date
                ||(!day(value).isBefore(day(date))&&!day(value).isAfter(day(dateEnd)));
    }
    // Unassigned ShirBot entries have no reliable timeline. Apply this at
    // legacy import, enrichment and export, including local upgrade deltas.
    boolean clearUnassignedBotDate(){
        if(!"bot".equals(source)||!id.startsWith("s:")||!archiveMonthId.isEmpty()
                ||!archiveMonthLabel.isEmpty())return false;
        date=dateEnd=driveModifiedDate=0;
        dateKind="unknown";
        clearAlternativeDate();
        return true;
    }
    private void clearAlternativeDate(){
        if(fileEvidence!=null){
            org.json.JSONArray ev=fileEvidence.optJSONArray("date");
            if(ev!=null&&ev.optLong(0)!=date)fileEvidence.remove("date");
        }
        driveUploadDate="drive-created".equals(dateKind)?date:0;
        if(driveUploadDate==0)driveUploadDatePrecision="";
        driveUploadDateNeedsReview=false;
    }
    void applyDriveDate(long created){applyDriveDate(created,"timestamp");}
    void applyDriveDate(long created,String precision){
        if(clearUnassignedBotDate())return;
        if(created<=0||created>System.currentTimeMillis()+300000L)return;
        if(canonicalDateRank()>=3||ARCHIVE_ARRIVAL.equals(dateKind)){clearAlternativeDate();return;}
        if(!dateFitsMonth(created)){
            java.time.LocalDate candidate=day(created),first=day(date),last=day(dateEnd);
            if(candidate.isBefore(first.minusDays(30))||candidate.isAfter(last.plusDays(30))){
                clearAlternativeDate();return;
            }
            date=candidate.isBefore(first)?date:dateEnd;
            dateEnd=0;dateKind="external-release";
            clearAlternativeDate();return;
        }
        if(canonicalDateRank()==2&&"timestamp".equals(driveUploadDatePrecision)&&"day".equals(precision))return;
        date=created;dateEnd=0;dateKind="drive-created";
        driveUploadDatePrecision="day".equals(precision)?"day":"timestamp";
        clearAlternativeDate();
    }
    void reconcileBotUploadDate(){
        if(clearUnassignedBotDate())return;
        long candidate=driveUploadDate;String precision=driveUploadDatePrecision;
        if(candidate>0)applyDriveDate(candidate,precision);
        clearAlternativeDate();
    }
    /** Archive arrival is a dated catalog observation, not a release/upload
     * claim. Preserve it across serial changes, without replacing an already
     * verified exact date. */
    void retainArchiveArrival(Song previous){
        if(clearUnassignedBotDate())return;
        if(previous==null||!ARCHIVE_ARRIVAL.equals(previous.dateKind)||previous.date<=0
                ||!"bot".equals(source)||!source.equals(previous.source)||botKey().isEmpty()
                ||!botKey().equals(previous.botKey()))return;
        if(canonicalDateRank()>0&&!ARCHIVE_ARRIVAL.equals(dateKind))return;
        date=previous.date;dateEnd=0;dateKind=ARCHIVE_ARRIVAL;
        firstSeenAt=previous.firstSeenAt;observedNew=previous.observedNew;
        if(archiveMonthId.isEmpty()){archiveMonthId=previous.archiveMonthId;archiveMonthLabel=previous.archiveMonthLabel;}
        clearAlternativeDate();
    }
    void retainDriveDate(Song previous){
        if(clearUnassignedBotDate())return;
        retainArchiveArrival(previous);
        if(!sameFile(previous))return;
        boolean preserveExactBeforeArrival=ARCHIVE_ARRIVAL.equals(dateKind)&&!ARCHIVE_ARRIVAL.equals(previous.dateKind)&&previous.canonicalDateRank()>0;
        boolean preserveRank=!ARCHIVE_ARRIVAL.equals(previous.dateKind)&&previous.canonicalDateRank()>canonicalDateRank();
        if(preserveExactBeforeArrival||preserveRank){
            date=previous.date;dateEnd=previous.dateEnd;dateKind=previous.dateKind;
            if(archiveMonthId.isEmpty())archiveMonthId=previous.archiveMonthId;
            if(archiveMonthLabel.isEmpty())archiveMonthLabel=previous.archiveMonthLabel;
            driveUploadDatePrecision=previous.driveUploadDatePrecision;
        }else if(date<=0&&previous.date>0){
            date=previous.date;dateEnd=previous.dateEnd;dateKind=previous.dateKind;
            archiveMonthId=previous.archiveMonthId;archiveMonthLabel=previous.archiveMonthLabel;
        }
        clearAlternativeDate();
        if(previous.fileEvidence!=null){
            org.json.JSONArray record=previous.fileEvidence.optJSONArray("date");
            if(record!=null&&record.optLong(0)==date)
                recordEvidence("date",date,record.optString(1),record.optLong(2));
        }
    }
    /** True only for a new stable identity observed after its month's initial baseline. */
    public boolean observedNew;

    /** A single or a collection of singles is not an album. */
    static String albumLabel(String label) {
        if (label == null) return "";
        String clean=label.trim();
        if (clean.isEmpty()) return "";
        String key=MusicIdentity.normalize(clean);
        if (key.equals("single") || key.equals("singles") || key.equals("סינגל") || key.equals("סינגלימ")
                || key.startsWith("סינגלימ ") || key.startsWith("סינגל ")
                || SINGLE_YEAR_LABEL.matcher(key).matches()) return "";
        return clean;
    }

    /** Preserve a source-supplied filename when a News post has no title. */
    void recoverNewsTitle() {
        if(!"news".equals(source) || !title.trim().isEmpty() || fileName.trim().isEmpty())return;
        title=fileName.replaceFirst("(?i)\\.(mp3|m4a|aac|flac|ogg|opus|wav)$","").trim();
        int separator=title.indexOf(" - ");
        if(artist.isEmpty()&&separator>0)artist=title.substring(0,separator).trim();
    }

    public JSONObject toJson() {
        clearUnassignedBotDate();
        JSONObject value = new JSONObject();
        try {
            value.put("id", id).put("source", source).put("title", title).put("artist", artist)
                    .put("fileName", fileName).put("sourceTitle", sourceTitle)
                    .put("album", albumLabel(album)).put("url", url).put("mime", mime).put("driveId", driveId)
                    .put("resourceKey", resourceKey).put("md5", md5).put("revision", revision)
                    .put("cover", cover).put("dateKind", dateKind).put("date", date).put("dateEnd", dateEnd)
                    .put("archiveMonthId", archiveMonthId).put("archiveMonthLabel", archiveMonthLabel)
                    .put("firstSeenAt", firstSeenAt).put("observedNew", observedNew).put("size", size).put("sizeLowerBound", sizeLowerBound).put("durationMs", durationMs)
                    .put("codec",codec).put("sampleRateHz",sampleRateHz).put("channels",channels)
                    .put("bitrateKbps",bitrateKbps).put("calculatedSize",calculatedSize?Boolean.TRUE:null).put("sizeEstimate",sizeEstimate).put("sizeCheckedAt",sizeCheckedAt).put("durationCheckedAt",durationCheckedAt)
                    .put("observedMd5",observedMd5).put("fileInfoMethod",fileInfoMethod)
                    .put("driveSourceId", driveSourceId).put("driveSourceName", driveSourceName)
                    .put("parentFolderId", parentFolderId).put("parentFolderName", parentFolderName).put("parentFolderDepth", parentFolderDepth)
                    .put("albumArtist", albumArtist);
            if(multiTrackFolder)value.put("multiTrackFolder",true);
            if(!releaseId.isEmpty())value.put("releaseId",releaseId).put("releaseTitle",releaseTitle).put("releaseTracks",releaseTracks);
            if(!botIdentity.isEmpty())value.put("botIdentity",botIdentity);
            if(!botArchiveKey.isEmpty())value.put("botArchiveKey",botArchiveKey);
            if(!botRevision.isEmpty())value.put("botRevision",botRevision);
            if(priorBotDetails)value.put("priorBotDetails",true);
            if(durationMs<=0&&recordingDurationHint>0)value.put("recordingDurationHint",recordingDurationHint);
            if (driveModifiedDate > 0) value.put("driveModifiedDate", driveModifiedDate);
            if(fileEvidence!=null){
                JSONObject evidence=new JSONObject(fileEvidence.toString());
                org.json.JSONArray d=evidence.optJSONArray("date");
                if(d!=null&&d.optLong(0)!=date)evidence.remove("date");
                if(evidence.length()>0)value.put("fileEvidence",evidence);
            }
            if(catalogAnalysis!=null)value.put("catalogAnalysis",catalogAnalysis);
            if(!duplicateStamp.isEmpty())value.put("duplicateStamp",duplicateStamp);
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        return value;
    }

    public static Song fromJson(JSONObject value) {
        Song song = new Song();
        song.id = text(value, "id"); song.source = text(value, "source");
        song.title = text(value, "title"); song.artist = text(value, "artist");
        song.fileName = text(value, "fileName"); song.sourceTitle = text(value, "sourceTitle");
        song.album = albumLabel(text(value, "album")); song.url = text(value, "url");
        song.mime = value.optString("mime", "audio/mpeg");
        song.driveId = text(value, "driveId"); song.resourceKey = text(value, "resourceKey");
        song.md5 = text(value, "md5"); song.revision = text(value, "revision");
        song.cover = text(value, "cover"); song.dateKind = value.optString("dateKind", "unknown");
        song.date = Math.max(0, value.optLong("date", 0));
        song.dateEnd = song.date > 0 ? Math.max(0, value.optLong("dateEnd", 0)) : 0;
        if (song.dateEnd < song.date) song.dateEnd = 0;
        song.archiveMonthId = text(value, "archiveMonthId"); song.archiveMonthLabel = text(value, "archiveMonthLabel");
        song.driveModifiedDate = value.optLong("driveModifiedDate", 0);
        song.driveUploadDate=Math.max(0,value.optLong("driveUploadDate",0));
        if(song.driveUploadDate==0&&"drive-created".equals(song.dateKind))song.driveUploadDate=song.date;
        song.driveUploadDatePrecision=text(value,"driveUploadDatePrecision");
        song.driveUploadDateNeedsReview=value.optBoolean("driveUploadDateNeedsReview",false);
        if("bot".equals(song.source) && song.album.equals(song.archiveMonthLabel)) song.album="";
        song.firstSeenAt = Math.max(0, value.optLong("firstSeenAt", 0));
        song.observedNew = song.firstSeenAt > 0 && value.optBoolean("observedNew", false);
        song.size = Math.max(0, value.optLong("size", 0));
        song.sizeLowerBound = Math.max(0, value.optLong("sizeLowerBound", 0));
        song.botIdentity=text(value,"botIdentity");song.botRevision=text(value,"botRevision");
        song.botArchiveKey=text(value,"botArchiveKey");song.normalizeBotLink();
        song.priorBotDetails=value.optBoolean("priorBotDetails");
        song.recordingDurationHint=Math.max(0,value.optLong("recordingDurationHint",0));
        song.durationMs = Math.max(0, value.optLong("durationMs", 0));
        song.codec=text(value,"codec");
        song.sampleRateHz=Math.max(0,value.optInt("sampleRateHz"));
        song.channels=Math.max(0,value.optInt("channels"));
        song.bitrateKbps = Math.max(0,value.optInt("bitrateKbps",0));
        song.sizeEstimate = Math.max(0,value.optLong("sizeEstimate",0));
        song.calculatedSize=value.optBoolean("calculatedSize",false);
        song.durationCheckedAt=Math.max(0,value.optLong("durationCheckedAt",0));
        song.sizeCheckedAt = Math.max(0,value.optLong("sizeCheckedAt",0));
        song.fileEvidence=value.optJSONObject("fileEvidence");
        song.catalogAnalysis=value.optJSONObject("catalogAnalysis");
        song.duplicateStamp=text(value,"duplicateStamp");
        song.observedMd5=text(value,"observedMd5");
        song.fileInfoMethod=text(value,"fileInfoMethod");
        song.driveSourceId = text(value, "driveSourceId"); song.driveSourceName = text(value, "driveSourceName");
        song.parentFolderId = text(value, "parentFolderId"); song.parentFolderName = text(value, "parentFolderName");
        song.parentFolderDepth = Math.max(0, Math.min(100, value.optInt("parentFolderDepth")));
        song.albumArtist = text(value, "albumArtist");
        song.multiTrackFolder=value.optBoolean("multiTrackFolder");
        song.releaseId=text(value,"releaseId");song.releaseTitle=text(value,"releaseTitle");
        song.releaseTracks=value.optInt("releaseTracks");
        song.reconcileBotUploadDate(); // migrate any legacy alternative upload day into the single chosen date
        song.recoverNewsTitle();
        CatalogRecordPolicy.cleanBotCredit(song);
        return song;
    }

    String identityFilename() { return fileName.isEmpty() ? (sourceTitle.isEmpty()?title:sourceTitle) : fileName; }

    private static String text(JSONObject object, String key) {
        return object.isNull(key) ? "" : object.optString(key, "");
    }
}
