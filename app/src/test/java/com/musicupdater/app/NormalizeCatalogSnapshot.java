package com.musicupdater.app;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import org.json.JSONArray;
import org.json.JSONObject;

/** Apply the same reviewed policy to the retained source snapshot, preserving
 * unrelated raw fields and evidence. No new source scan is required. */
public final class NormalizeCatalogSnapshot {
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("Snapshot JSON path required");
        Path path=java.nio.file.Paths.get(args[0]);
        JSONObject doc=new JSONObject(new String(Files.readAllBytes(path),StandardCharsets.UTF_8));
        JSONArray old=doc.getJSONArray("items"),rows=new JSONArray(),removed=new JSONArray();
        int changed=0,filled=0;
        for(int i=0;i<old.length();i++){
            JSONObject row=old.getJSONObject(i);
            Song song=Song.fromJson(row);
            if(CatalogRecordPolicy.excluded(song)){
                removed.put(new JSONObject().put("source",song.source).put("id",song.id).put("title",song.title));continue;
            }
            String title=row.optString("title"),artist=row.optString("artist"),album=song.album;
            CatalogRecordPolicy.normalize(song);
            if(!title.equals(song.title)||!artist.equals(song.artist)||!album.equals(song.album)){
                changed++;
                if(artist.isEmpty()&&!song.artist.isEmpty())filled++;
                row.put("title",song.title).put("artist",song.artist).put("album",song.album);
                if(!song.sourceTitle.isEmpty())row.put("sourceTitle",song.sourceTitle);
            }
            rows.put(row);
        }
        JSONObject audit=new JSONObject().put("before",old.length()).put("after",rows.length())
                .put("removed",removed).put("changedNamingRows",changed).put("filledArtists",filled);
        doc.put("items",rows).put("reviewedCleanupAudit",audit);
        Path tmp=Files.createTempFile(path.toAbsolutePath().getParent(),"reviewed-",".json");
        Files.write(tmp,doc.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp,path,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        System.out.println("REVIEWED_CATALOG_CLEANUP "+audit);
    }
}
