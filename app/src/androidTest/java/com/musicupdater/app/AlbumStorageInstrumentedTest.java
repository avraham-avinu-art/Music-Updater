package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.net.Uri;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import static org.junit.Assert.*;

/** Real filesystem and persisted SQLite routing; later tracks must not split an album by month. */
@RunWith(AndroidJUnit4.class)
public final class AlbumStorageInstrumentedTest {
    @Test public void extractedTracksRemainVisibleAndRequireExactBytes() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("archive-output")){
            Context context=storageContext(fixture);
            Store store=fixture.open();
            File root=ManagedMusicDirectory.create(context);
            File input=wave(new File(fixture.directory,"input.wav"));
            AppSettings settings=new AppSettings();
            settings.treeUri=Uri.fromFile(root).toString();
            Storage storage=new Storage(context,store,settings);
            Song archive=song("archive","Artist Name - Album Name",11,1);
            archive.driveId="fixture-archive";
            archive.fileName="album.zip";
            archive.mime="application/zip";
            store.merge(Collections.singletonList(archive));
            AudioHasher.Hashes hash=AudioHasher.hash(input,()->false);
            Song track=ArchiveTracks.trackSong(archive,"fixture",0,1,"song.wav");
            track.size=hash.size;
            track.mime=hash.mime;
            String uri=storage.save(input,track,hash,()->false);
            assertTrue(store.hasSavedFile(uri));
            assertTrue(storage.verifiedTrack(uri,hash,()->false));
            settings.completeAlbums=true;
            Song direct=song("direct","Artist Name - Album Name",11,1);
            store.merge(Collections.singletonList(direct));
            assertEquals(uri,storage.save(input,direct,hash,()->false));
            assertEquals(uri,store.knownUri(direct));
            store.completeExtracted(archive,"");
            assertEquals("",store.knownUri(archive));
            assertEquals(uri,store.knownUri(track));
            byte[] data=Files.readAllBytes(asFile(uri).toPath());
            data[data.length-1]^=1;
            Files.write(asFile(uri).toPath(),data);
            assertFalse(storage.verifiedTrack(uri,hash,()->false));
        }
    }

    @Test public void laterTracksKeepTheirAlbumDirectoryAfterReopenAndMonthChange() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("album-storage")) {
            Context context = storageContext(fixture); Store store = fixture.open();
            File root = ManagedMusicDirectory.create(context), input = wave(new File(fixture.directory, "input.wav"));
            AppSettings settings = new AppSettings(); settings.treeUri = Uri.fromFile(root).toString(); settings.folderMode = "gregorian";
            Song first = song("one", "Artist Name - Album Name", 11, 1);
            AudioMetadata.Value firstTags = new AudioMetadata.Value("Track One", "Artist Name", "Album Name", "Artist Name", 50);
            store.merge(Collections.singletonList(first));
            File saved = asFile(new Storage(context, store, settings).save(input, first, AudioHasher.hash(input, () -> false), () -> false, firstTags, null));
            assertEquals(new File(root, "11-2026/Artist Name - Album Name").getCanonicalFile(), saved.getParentFile().getCanonicalFile());
            byte[] original = Files.readAllBytes(saved.toPath());

            store = fixture.open(); // The remembered album folder must survive a process/database reopen.
            Song second = song("two", "Renamed Album Folder", 12, 1);
            AudioMetadata.Value secondTags = new AudioMetadata.Value("Track Two", "Guest Singer", "Changed tag spelling", 50);
            store.merge(Collections.singletonList(second));
            File later = asFile(new Storage(context, store, settings).save(input, second, AudioHasher.hash(input, () -> false), () -> false, secondTags, null));
            assertEquals(saved.getParentFile().getCanonicalFile(), later.getParentFile().getCanonicalFile());
            assertNotEquals(saved, later);
            assertArrayEquals(original, Files.readAllBytes(saved.toPath()));
            assertArrayEquals(original, Files.readAllBytes(later.toPath()));
            assertEquals(2, saved.getParentFile().listFiles().length);
            assertFalse(new File(root, "12-2026").exists());
            assertEquals("downloaded", store.statusForSong(first.id));
            assertEquals("downloaded", store.statusForSong(second.id));
            assertEquals(0, store.pendingFiles().length());

            // The same real album has a separate mapping for deliberate search
            // downloads; neither scope may redirect the other's later tracks.
            Song searched = song("search-track", "Artist Name - Album Name", 12, 1);
            store.merge(Collections.singletonList(searched));
            File searchFile = asFile(new Storage(context, store, settings, true).save(input, searched,
                    AudioHasher.hash(input, () -> false), () -> false, firstTags, null));
            assertEquals(new File(root, "שירים מחיפוש/Artist Name - Album Name").getCanonicalFile(),
                    searchFile.getParentFile().getCanonicalFile());
            assertNotEquals(saved.getParentFile(), searchFile.getParentFile());
            assertArrayEquals(original, Files.readAllBytes(searchFile.toPath()));

            store = fixture.open();
            Song afterSearch = song("ordinary-after-search", "Renamed Album Folder", 12, 1);
            store.merge(Collections.singletonList(afterSearch));
            File ordinaryAgain = asFile(new Storage(context, store, settings).save(input, afterSearch,
                    AudioHasher.hash(input, () -> false), () -> false, secondTags, null));
            assertEquals(saved.getParentFile().getCanonicalFile(), ordinaryAgain.getParentFile().getCanonicalFile());
            assertEquals(3, saved.getParentFile().listFiles().length);
            assertEquals(1, searchFile.getParentFile().listFiles().length);
            assertArrayEquals(original, Files.readAllBytes(saved.toPath()));
            assertArrayEquals(original, Files.readAllBytes(searchFile.toPath()));
            assertFalse(new File(root, "12-2026").exists());
            assertEquals(0, store.pendingFiles().length());
        }
    }

    @Test public void singlesStayFlatAndGroupingCanBeDisabledWithoutChangingExistingAlbums() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("album-options")) {
            Context context = storageContext(fixture); Store store = fixture.open();
            File root = ManagedMusicDirectory.create(context), input = wave(new File(fixture.directory, "input.wav"));
            AppSettings settings = new AppSettings(); settings.treeUri = Uri.fromFile(root).toString(); settings.folderMode = "none";
            Storage storage = new Storage(context, store, settings);
            Song single = song("single", "Music", 11, 0); store.merge(Collections.singletonList(single));
            File flat = asFile(storage.save(input, single, AudioHasher.hash(input, () -> false), () -> false));
            assertEquals(root.getCanonicalFile(), flat.getParentFile().getCanonicalFile());
            Song album = song("album", "Artist Name - Album Name", 11, 1); store.merge(Collections.singletonList(album));
            File grouped = asFile(storage.save(input, album, AudioHasher.hash(input, () -> false), () -> false));
            assertEquals(new File(root, "Artist Name - Album Name").getCanonicalFile(), grouped.getParentFile().getCanonicalFile());
            settings.driveAlbums = false;
            Song disabled = song("disabled", "Artist Name - Album Name", 11, 1); store.merge(Collections.singletonList(disabled));
            File disabledFile = asFile(storage.save(input, disabled, AudioHasher.hash(input, () -> false), () -> false));
            assertEquals(root.getCanonicalFile(), disabledFile.getParentFile().getCanonicalFile());
            assertTrue(grouped.isFile()); assertTrue(flat.isFile());
        }
    }

    @Test public void siteReleaseRequiresEveryTrackInThisDownload() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("site-release-selection")){
            Context context=storageContext(fixture);
            Store store=fixture.open();
            File root=ManagedMusicDirectory.create(context);
            File input=wave(new File(fixture.directory,"test.wav"));
            AppSettings settings=new AppSettings();
            settings.treeUri=Uri.fromFile(root).toString();
            settings.folderMode="none";
            java.util.List<Song> tracks=SourceRepository.parseNews(
                    "<div class='post-outer'><h3 class='post-title'>אלבום מלא - שלום</h3>"
                    +"<a href='https://archive.org/download/fixture/a.mp3'>1</a>"
                    +"<a href='https://archive.org/download/fixture/b.mp3'>2</a></div>",
                    "https://newsmusic.blogspot.com/");
            assertEquals(2,tracks.size());store.merge(tracks);
            Song first=store.song(tracks.get(0).id),second=store.song(tracks.get(1).id);
            AudioMetadata.Value tags=new AudioMetadata.Value("File","Artist","Misleading tag",50);
            AudioHasher.Hashes hash=AudioHasher.hash(input,()->false);
            Storage all=new Storage(context,store,settings);
            all.albums.include(first);all.albums.include(second);
            for(Song track:new Song[]{first,second}){
                File saved=asFile(all.save(input,track,hash,()->false,tags,null));
                assertEquals(new File(root,"אלבום מלא - שלום").getCanonicalFile(),saved.getParentFile().getCanonicalFile());
            }
            Storage single=new Storage(context,store,settings);
            single.albums.include(first);
            File flat=asFile(single.save(input,first,hash,()->false,tags,null));
            assertEquals(root.getCanonicalFile(),flat.getParentFile().getCanonicalFile());
        }
    }

    private static Context storageContext(StoreTestFixture fixture) {
        return new ContextWrapper(fixture.context) {
            @Override public File getFilesDir() { return new File(fixture.directory, "files"); }
            @Override public File getExternalFilesDir(String type) { return null; }
        };
    }
    private static Song song(String id, String parent, int month, int depth) {
        Song song = new Song(); song.id = "album-test:" + id; song.source = "drive"; song.title = id;
        song.parentFolderId = "stable-folder"; song.parentFolderName = parent; song.parentFolderDepth = depth; song.multiTrackFolder=depth>0;
        song.driveSourceId = "drive:fixture-root";
        song.date = LocalDate.of(2026, month, 15).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        return song;
    }
    private static File asFile(String value) { return new File(Uri.parse(value).getPath()); }
    private static File wave(File file) throws Exception {
        int bytes = 800;
        ByteBuffer data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        data.putInt(16).putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16);
        data.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        while (data.hasRemaining()) data.putShort((short) 100);
        Files.write(file.toPath(), data.array()); return file;
    }
}
