package com.musicupdater.app;

import org.json.JSONException;
import org.json.JSONObject;

/** A source item. A zero date means that the source did not provide a usable date. */
public final class Song {
    static final String ARCHIVE_ARRIVAL = "archive-arrival";
    public String id = "", source = "", title = "", artist = "", album = "";
    public String fileName = "";
    public String url = "", mime = "audio/mpeg", driveId = "", resourceKey = "", md5 = "";
    public String revision = "", cover = "", dateKind = "unknown";
    /** Source-provided month precision is distinct from an exact publication day. */
    public String archiveMonthId = "", archiveMonthLabel = "";
    public String driveSourceId = "", driveSourceName = "", parentFolderId = "", parentFolderName = "", albumArtist = "";
    public int parentFolderDepth;
    public long date, dateEnd, firstSeenAt, size, sizeLowerBound, durationMs;
    // The legacy sizeEstimate column contains the size explicitly published by the source.
    // It is complete catalog information; size retains actual transport bytes when available.
    public long sizeEstimate, sizeCheckedAt, durationCheckedAt;
    public long catalogSize() { return size>0 ? size : Math.max(0,sizeEstimate); }
    // Provider-reported encoding bitrate, in kbps. Zero denotes unknown.
    public int bitrateKbps, sampleRateHz, channels;
    public String codec="";
    public String observedMd5="", fileInfoMethod="";
    JSONObject catalogAnalysis;
    String duplicateStamp="";
    JSONObject fileEvidence;

    void recordEvidence(String field,long value,String method,long time) {
        if(value<=0 || time<=0 || method.isEmpty())return;
        try {
            if(fileEvidence==null)fileEvidence=new JSONObject();
            org.json.JSONArray previous=fileEvidence.optJSONArray(field);
            if(previous!=null && previous.optLong(0)==value && previous.optLong(2)>=time)return;
            fileEvidence.put(field,new org.json.JSONArray().put(value).put(method).put(time));
        } catch(JSONException impossible){throw new IllegalStateException(impossible);}
    }
    void retainEvidence(JSONObject evidence) {
        if(evidence==null)return;
        for(String field:new String[]{"size","durationMs","bitrateKbps","sampleRateHz","channels"}) {
            org.json.JSONArray record=evidence.optJSONArray(field);
            long expected="size".equals(field)?size:"durationMs".equals(field)?durationMs:
                    "sampleRateHz".equals(field)?sampleRateHz:"channels".equals(field)?channels:bitrateKbps;
            if(record!=null && record.optLong(0)==expected)
                recordEvidence(field,expected,record.optString(1),record.optLong(2));
        }
    }
    /** The provider's verified creation date is the canonical date, not a month range. */
    void applyDriveDate(long created){
        if(ARCHIVE_ARRIVAL.equals(dateKind)||created<=0||created>System.currentTimeMillis()+300000L)return;
        date=created;dateEnd=0;dateKind="drive-created";
    }
    void retainArchiveArrival(Song previous) {
        if(previous==null||!ARCHIVE_ARRIVAL.equals(previous.dateKind)||
                !"bot".equals(source)||!source.equals(previous.source)||
                driveId.isEmpty()||!driveId.equals(previous.driveId))return;
        date=previous.date;dateEnd=0;dateKind=ARCHIVE_ARRIVAL;
        firstSeenAt=previous.firstSeenAt;observedNew=previous.observedNew;
        if(archiveMonthId.isEmpty()) {
            archiveMonthId=previous.archiveMonthId;archiveMonthLabel=previous.archiveMonthLabel;
        }
    }
    void retainDriveDate(Song previous){
        retainArchiveArrival(previous);
        if(previous!=null&&!"drive-created".equals(dateKind)&&"drive-created".equals(previous.dateKind)
                &&source.equals(previous.source)&&id.equals(previous.id)&&url.equals(previous.url)&&revision.equals(previous.revision))
            applyDriveDate(previous.date);
    }
    /** True only for a new stable identity observed after its month's initial baseline. */
    public boolean observedNew;

    /** A single or a collection of singles is not an album. */
    static String albumLabel(String label) {
        if (label == null) return "";
        String clean=label.trim();
        String key=MusicIdentity.normalize(clean);
        if (key.equals("single") || key.equals("singles") || key.equals("סינגל") || key.equals("סינגלימ")
                || key.startsWith("סינגלימ ") || key.startsWith("סינגל ")
                || key.matches("singles? (?:[0-9]{4}|[0-9]{4} [0-9]{4})")) return "";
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
        JSONObject value = new JSONObject();
        try {
            value.put("id", id).put("source", source).put("title", title).put("artist", artist)
                    .put("fileName", fileName)
                    .put("album", albumLabel(album)).put("url", url).put("mime", mime).put("driveId", driveId)
                    .put("resourceKey", resourceKey).put("md5", md5).put("revision", revision)
                    .put("cover", cover).put("dateKind", dateKind).put("date", date).put("dateEnd", dateEnd)
                    .put("archiveMonthId", archiveMonthId).put("archiveMonthLabel", archiveMonthLabel)
                    .put("firstSeenAt", firstSeenAt).put("observedNew", observedNew).put("size", size).put("sizeLowerBound", sizeLowerBound).put("durationMs", durationMs)
                    .put("codec",codec).put("sampleRateHz",sampleRateHz).put("channels",channels)
                    .put("bitrateKbps",bitrateKbps).put("sizeEstimate",sizeEstimate).put("sizeCheckedAt",sizeCheckedAt).put("durationCheckedAt",durationCheckedAt)
                    .put("observedMd5",observedMd5).put("fileInfoMethod",fileInfoMethod)
                    .put("driveSourceId", driveSourceId).put("driveSourceName", driveSourceName)
                    .put("parentFolderId", parentFolderId).put("parentFolderName", parentFolderName).put("parentFolderDepth", parentFolderDepth)
                    .put("albumArtist", albumArtist);
            if(fileEvidence!=null)value.put("fileEvidence",fileEvidence);
            if(catalogAnalysis!=null)value.put("catalogAnalysis",catalogAnalysis);
            if(!duplicateStamp.isEmpty())value.put("duplicateStamp",duplicateStamp);
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        return value;
    }

    public static Song fromJson(JSONObject value) {
        Song song = new Song();
        song.id = text(value, "id"); song.source = text(value, "source");
        song.title = text(value, "title"); song.artist = text(value, "artist");
        song.fileName = text(value, "fileName");
        song.album = albumLabel(text(value, "album")); song.url = text(value, "url");
        song.mime = value.optString("mime", "audio/mpeg");
        song.driveId = text(value, "driveId"); song.resourceKey = text(value, "resourceKey");
        song.md5 = text(value, "md5"); song.revision = text(value, "revision");
        song.cover = text(value, "cover"); song.dateKind = value.optString("dateKind", "unknown");
        song.date = Math.max(0, value.optLong("date", 0));
        song.dateEnd = song.date > 0 ? Math.max(0, value.optLong("dateEnd", 0)) : 0;
        if (song.dateEnd < song.date) song.dateEnd = 0;
        song.archiveMonthId = text(value, "archiveMonthId"); song.archiveMonthLabel = text(value, "archiveMonthLabel");
        if("bot".equals(song.source) && song.album.equals(song.archiveMonthLabel)) song.album="";
        song.firstSeenAt = Math.max(0, value.optLong("firstSeenAt", 0));
        song.observedNew = song.firstSeenAt > 0 && value.optBoolean("observedNew", false);
        song.size = Math.max(0, value.optLong("size", 0));
        song.sizeLowerBound = Math.max(0, value.optLong("sizeLowerBound", 0));
        song.durationMs = Math.max(0, value.optLong("durationMs", 0));
        song.codec=text(value,"codec");
        song.sampleRateHz=Math.max(0,value.optInt("sampleRateHz"));
        song.channels=Math.max(0,value.optInt("channels"));
        song.bitrateKbps = Math.max(0,value.optInt("bitrateKbps",0));
        song.sizeEstimate = Math.max(0,value.optLong("sizeEstimate",0));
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
        song.recoverNewsTitle();
        return song;
    }

    String identityFilename() { return fileName.isEmpty() ? title : fileName; }

    private static String text(JSONObject object, String key) {
        return object.isNull(key) ? "" : object.optString(key, "");
    }
}
