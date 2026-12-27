package com.musicupdater.app;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.IOException;
import java.net.URL;
import java.util.Collections;

public class DriveAccessTest {
    @Test public void sharedWithMeRequiresListPermissionButNotOwnershipOrMyDrive() throws Exception {
        DriveSource shared=new DriveSource("https://drive.google.com/drive/u/2/folders/Shared_123456?usp=sharing&resourcekey=Abcde123456","",true);
        assertTrue(DriveAccess.folderUrl(shared).startsWith("https://www.googleapis.com/drive/v3/files/Shared_123456?supportsAllDrives=true"));
        assertEquals("Abcde123456",shared.resourceKey());
        org.json.JSONObject rights=new org.json.JSONObject().put("canListChildren",true).put("canEdit",false);
        org.json.JSONObject folder=new org.json.JSONObject().put("id",shared.folderId())
                .put("mimeType","application/vnd.google-apps.folder").put("ownedByMe",false)
                .put("capabilities",rights);
        assertTrue(DriveAccess.readable(shared,folder));
        assertTrue(DriveAccess.readable(shared,folder.put("driveId","TeamDrive12345")));
        rights.put("canListChildren",false);
        assertFalse(DriveAccess.readable(shared,folder));
        rights.put("canListChildren",true);
        assertFalse(DriveAccess.readable(shared,folder.put("trashed",true)));
        assertFalse(DriveAccess.readable(shared,folder.put("trashed",false).put("id","AnotherFolder123")));
    }

    @Test public void accessIsLimitedToExactGoogleFilesEndpoint() throws Exception {
        String address=DriveAccess.media("AbcdEfg1234_-");
        assertTrue(DriveAccess.mediaAddress(address));
        for(String target:new String[]{address.replace("https:","http:"),address+"#test",
                address.replace("www.googleapis.com","www.googleapis.com.example.org"),
                address.replace("files/","files/../"),address+"&key=other",
                address.replace("media","json"),address.replace("www.","user@www.")}){
            assertFalse(target,DriveAccess.mediaAddress(target));
            assertThrows(IOException.class,()->DriveAccess.headers(null,"drive:AbcdEfg1234_-",target));
        }
        for(String file:new String[]{"../file","short","test_123456?x","file000000%2Fpath"})
            assertThrows(IOException.class,()->DriveAccess.media(file));
    }
    @Test public void publicDriveAndWebSourcesDoNotAcquireAccountHeaders() throws Exception {
        Song song=new Song();
        song.source="drive";song.driveSourceId="drive:AbcdEfg1234_-";
        assertEquals("drive",DriveAccess.source(null,song));
        String file=DriveAccess.media("AbcdEfg1234_-");
        assertTrue(DriveAccess.headers(null,"drive",file).isEmpty());
        assertTrue(DriveAccess.headers(null,"site:other.example:77",file).isEmpty());
        assertTrue(NetClient.headersAfterRedirect(new URL(file),new URL("https://cdn.example/music"),
                Collections.singletonMap("Authorization","Bearer test")).isEmpty());
    }
}
