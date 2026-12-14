package com.musicupdater.app;

import android.database.sqlite.SQLiteDatabase;

/** Device-only observation layer. It is not shipped in the prepared asset.
 * Triggers run in the same transaction as the searchable materialized cache,
 * so a process death cannot acknowledge a catalog observation without its delta.
 * A new seed starts with an empty overlay; replay retains only facts still
 * absent from the authoritative seed and does not reindex unchanged rows. */
final class CatalogLocalDelta {
    static final String TABLE="catalog_local_items";
    private CatalogLocalDelta(){}
    static void create(SQLiteDatabase db){
        db.execSQL("CREATE TABLE IF NOT EXISTS "+TABLE+" (source TEXT NOT NULL,id TEXT NOT NULL,item TEXT NOT NULL,PRIMARY KEY(source,id)) WITHOUT ROWID");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS local_catalog_item_insert AFTER INSERT ON items BEGIN INSERT OR REPLACE INTO "+TABLE+" VALUES(NEW.source,NEW.id,NEW.item); END");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS local_catalog_item_update AFTER UPDATE ON items WHEN OLD.item IS NOT NEW.item OR OLD.start IS NOT NEW.start OR OLD.end IS NOT NEW.end BEGIN INSERT OR REPLACE INTO "+TABLE+" VALUES(NEW.source,NEW.id,NEW.item); END");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS local_catalog_info_insert AFTER INSERT ON catalog_file_info BEGIN INSERT OR REPLACE INTO "+TABLE+" SELECT source,id,item FROM items WHERE source=NEW.source AND id=NEW.id; END");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS local_catalog_info_update AFTER UPDATE ON catalog_file_info WHEN OLD.url IS NOT NEW.url OR OLD.revision IS NOT NEW.revision OR OLD.size IS NOT NEW.size OR OLD.estimate IS NOT NEW.estimate OR OLD.duration_ms IS NOT NEW.duration_ms OR OLD.observed_md5 IS NOT NEW.observed_md5 BEGIN INSERT OR REPLACE INTO "+TABLE+" SELECT source,id,item FROM items WHERE source=NEW.source AND id=NEW.id; END");
    }
    /** Effective facts, independent of JSON key order or observation timestamp. */
    static String facts(Song s){
        return new org.json.JSONArray()
                .put(s.id).put(s.source).put(s.title).put(s.artist).put(s.album)
                .put(s.fileName).put(s.sourceTitle).put(s.url).put(s.mime).put(s.driveId)
                .put(s.resourceKey).put(s.md5).put(s.revision).put(s.cover)
                .put(s.dateKind).put(s.archiveMonthId).put(s.archiveMonthLabel)
                .put(s.driveSourceId).put(s.driveSourceName).put(s.parentFolderId)
                .put(s.parentFolderName).put(s.albumArtist).put(s.parentFolderDepth)
                .put(s.date).put(s.dateEnd).put(s.firstSeenAt).put(s.observedNew)
                .put(s.size).put(s.sizeLowerBound).put(s.sizeEstimate).put(s.durationMs)
                .put(s.driveUploadDate).put(s.driveModifiedDate).put(s.driveUploadDatePrecision)
                .put(s.driveUploadDateNeedsReview).put(s.bitrateKbps).put(s.sampleRateHz)
                .put(s.channels).put(s.codec).put(s.observedMd5).toString();
    }
    static void remember(SQLiteDatabase db,Song song){
        db.execSQL("INSERT OR REPLACE INTO "+TABLE+" VALUES(?,?,?)",new Object[]{song.source,song.id,CatalogAnalysis.archiveItem(song).toString()});
    }
}
