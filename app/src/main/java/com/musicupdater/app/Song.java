package com.musicupdater.app;

import org.json.JSONException;
import org.json.JSONObject;

/** A source item. A zero date means that the source did not provide a usable date. */
public final class Song {
    public String id = "", source = "", title = "", artist = "", album = "";
    public String fileName = "";
    public String url = "", mime = "audio/mpeg", driveId = "", resourceKey = "", md5 = "";
    public String revision = "", cover = "", dateKind = "unknown";
    /** Source-provided month precision is distinct from an exact publication day. */
    public String archiveMonthId = "", archiveMonthLabel = "";
    public String driveSourceId = "", driveSourceName = "", parentFolderId = "", parentFolderName = "", albumArtist = "";
    public int parentFolderDepth;
    public long date, dateEnd, firstSeenAt, size, sizeLowerBound, durationMs;
    /** Verified file upload date, independent of publication date. */
    public long driveUploadDate;
    public String driveUploadDatePrecision="";
    public boolean driveUploadDateNeedsReview;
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
    /** Keep the file's verified creation date distinct from publication.
     * For month-classified Bot rows an upload within that known month is
     * the exact song day; unassigned rows and contradictory dates remain
     * evidence for review, not invented publication dates. */
    void applyDriveDate(long created){applyDriveDate(created,"timestamp");}
    void applyDriveDate(long created,String precision){
        if(created<=0||created>System.currentTimeMillis()+300000L)return;
        if(driveUploadDate>0&&driveUploadDate!=created){
            // Do not replace a verified timestamp with a rounded day.
            if("timestamp".equals(driveUploadDatePrecision)&&"day".equals(precision))return;
        }
        driveUploadDate=created;
        driveUploadDatePrecision="day".equals(precision)?"day":"timestamp";
        if("bot".equals(source)){
            reconcileBotUploadDate();
        }else{
            date=created;dateEnd=0;dateKind="drive-created";
        }
    }
    void reconcileBotUploadDate(){
        if(!"bot".equals(source)||driveUploadDate<=0)return;
        boolean assigned=!archiveMonthId.isEmpty()||!archiveMonthLabel.isEmpty()||"archive-month".equals(dateKind);
        driveUploadDateNeedsReview=!assigned;
        if(!assigned)return;
        if("publication".equals(dateKind)&&date>0){
            // Independently known exact publication remains authoritative.
            java.time.ZoneId zone=java.time.ZoneId.of("Asia/Jerusalem");
            driveUploadDateNeedsReview=!java.time.Instant.ofEpochMilli(date).atZone(zone).toLocalDate().equals(
                    java.time.Instant.ofEpochMilli(driveUploadDate).atZone(zone).toLocalDate());
            return;
        }
        if("archive-month".equals(dateKind)&&date>0&&dateEnd>=date){
            java.time.ZoneId zone=java.time.ZoneId.of("Asia/Jerusalem");
            java.time.LocalDate upload=java.time.Instant.ofEpochMilli(driveUploadDate).atZone(zone).toLocalDate();
            if(upload.isBefore(java.time.Instant.ofEpochMilli(date).atZone(zone).toLocalDate())||
               upload.isAfter(java.time.Instant.ofEpochMilli(dateEnd).atZone(zone).toLocalDate())){
                driveUploadDateNeedsReview=true;return;
            }
        }
        date=driveUploadDate;dateEnd=0;dateKind="drive-created";
        driveUploadDateNeedsReview=false;
    }
    void retainDriveDate(Song previous){
        if(previous==null||!source.equals(previous.source)||!id.equals(previous.id)||!url.equals(previous.url)||!revision.equals(previous.revision))return;
        if("bot".equals(source)&&archiveMonthId.isEmpty()&&archiveMonthLabel.isEmpty()&&!previous.archiveMonthId.isEmpty()&&date<=0){
            archiveMonthId=previous.archiveMonthId;archiveMonthLabel=previous.archiveMonthLabel;
            if(previous.date>0){date=previous.date;dateEnd=previous.dateEnd;dateKind=previous.dateKind;}
        }
        long upload=previous.driveUploadDate>0?previous.driveUploadDate:"drive-created".equals(previous.dateKind)?previous.date:0;
        if(upload>0&&driveUploadDate<=0)
            applyDriveDate(upload,previous.driveUploadDatePrecision.isEmpty()?"timestamp":previous.driveUploadDatePrecision);
        if("bot".equals(source))reconcileBotUploadDate();
        if(previous.fileEvidence!=null){
            org.json.JSONArray record=previous.fileEvidence.optJSONArray("date");
            if(record!=null&&record.optLong(0)==driveUploadDate)
                recordEvidence("date",driveUploadDate,record.optString(1),record.optLong(2));
        }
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
                    .put("driveUploadDate",driveUploadDate).put("driveUploadDatePrecision",driveUploadDatePrecision)
                    .put("driveUploadDateNeedsReview",driveUploadDateNeedsReview)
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
        song.driveUploadDate=Math.max(0,value.optLong("driveUploadDate",0));
        if(song.driveUploadDate==0&&"drive-created".equals(song.dateKind))song.driveUploadDate=song.date;
        song.driveUploadDatePrecision=text(value,"driveUploadDatePrecision");
        song.driveUploadDateNeedsReview=value.optBoolean("driveUploadDateNeedsReview",false);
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
