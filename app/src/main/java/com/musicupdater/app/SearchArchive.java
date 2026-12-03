package com.musicupdater.app;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONObject;
import java.util.Collection;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Historical source observations, independent of the download queue and history. */
final class SearchArchive extends SQLiteOpenHelper {
    private static SearchArchive instance;
    static synchronized SearchArchive get(Context context) {
        if (instance == null) instance = new SearchArchive(context.getApplicationContext());
        return instance;
    }
    private SearchArchive(Context context) { super(context, "search-archive.db", null, 1); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE items(source TEXT,id TEXT,start INTEGER,end INTEGER,item TEXT,PRIMARY KEY(source,id))");
        db.execSQL("CREATE INDEX item_dates ON items(source,start,end)");
        db.execSQL("CREATE TABLE coverage(source TEXT,start INTEGER,end INTEGER,PRIMARY KEY(source,start,end))");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int before,int after) {
        throw new IllegalStateException("Unknown archive schema");
    }
    boolean covers(String source,long from,long to) {
        try (Cursor rows=getReadableDatabase().rawQuery("SELECT start,end FROM coverage WHERE source=? AND end>=? AND start<=? ORDER BY start",
                new String[]{source,Long.toString(from),Long.toString(to)})) {
            long next=from;
            while(rows.moveToNext()) {
                if(rows.getLong(0)>next) break;
                if(rows.getLong(1)>=to) return true;
                next=Math.max(next,rows.getLong(1)+1);
            }
            return false;
        }
    }
    void read(String source,long from,long to,BooleanSupplier cancelled,Consumer<Song> accept) throws Exception {
        try(Cursor rows=getReadableDatabase().rawQuery("SELECT item FROM items WHERE source=? AND end>=? AND start<=? ORDER BY start DESC",
                new String[]{source,Long.toString(from),Long.toString(to)})) {
            while(rows.moveToNext()) {
                NetClient.checkCancelled(cancelled);
                accept.accept(Song.fromJson(new JSONObject(rows.getString(0))));
            }
        }
    }
    void save(String source,Collection<Song> songs,long from,long to,boolean complete,BooleanSupplier cancelled) throws Exception {
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            if(complete) db.execSQL("DELETE FROM items WHERE source=? AND start>=? AND end<=?",new Object[]{source,from,to});
            for(Song s:songs) {
                NetClient.checkCancelled(cancelled);
                db.execSQL("INSERT OR REPLACE INTO items VALUES(?,?,?,?,?)",new Object[]{source,s.id,s.date,Math.max(s.date,s.dateEnd),s.toJson().toString()});
            }
            NetClient.checkCancelled(cancelled);
            if(complete) db.execSQL("INSERT OR IGNORE INTO coverage VALUES(?,?,?)",new Object[]{source,from,to});
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
    }
}
