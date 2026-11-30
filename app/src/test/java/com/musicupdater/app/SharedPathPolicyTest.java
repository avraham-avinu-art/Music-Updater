package com.musicupdater.app;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public final class SharedPathPolicyTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void permitsASelectedRootAndItsCanonicalDescendants() throws Exception {
        File root = temporary.newFolder().getCanonicalFile();
        assertEquals(root, SharedPathPolicy.requireWithin(root, Collections.singletonList(root), true));
        File child = new File(root, "2026-12/audio.wav");
        assertEquals(child, SharedPathPolicy.requireWithin(child, Collections.singletonList(root), false));
    }
    @Test public void destinationMustBeAnExactRegisteredRoot() throws Exception {
        File root = temporary.newFolder().getCanonicalFile();
        assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(new File(root, "child"), Collections.singletonList(root), true));
    }
    @Test public void rejectsTraversalEvenWhenItWouldReturnInsideTheRoot() throws Exception {
        File root = temporary.newFolder().getCanonicalFile();
        assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(new File(root, "child/../audio.wav"), Collections.singletonList(root), false));
        assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(new File(root, "../outside.wav"), Collections.singletonList(root), false));
    }
    @Test public void siblingWithTheSameTextPrefixIsOutside() throws Exception {
        File root = temporary.newFolder("music").getCanonicalFile();
        assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(new File(root.getParentFile(), "music-other/audio.wav"), Collections.singletonList(root), false));
    }
    @Test public void fileSymlinksCannotEscapeTheSelectedRoot() throws Exception {
        File root = temporary.newFolder().getCanonicalFile(), outside = temporary.newFile();
        File link = new File(root, "audio.wav"); Files.createSymbolicLink(link.toPath(), outside.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(link, Collections.singletonList(root), false));
    }
    @Test public void directorySymlinksCannotEscapeTheSelectedRoot() throws Exception {
        File root = temporary.newFolder().getCanonicalFile(), outside = temporary.newFolder();
        File link = new File(root, "month"); Files.createSymbolicLink(link.toPath(), outside.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(new File(link, "audio.wav"), Collections.singletonList(root), false));
    }
    @Test public void aLinkCannotCrossIntoADifferentRegisteredRoot() throws Exception {
        File first = temporary.newFolder().getCanonicalFile(), second = temporary.newFolder().getCanonicalFile();
        File link = new File(first, "other"); Files.createSymbolicLink(link.toPath(), second.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(new File(link, "audio.wav"), Arrays.asList(first, second), false));
    }
    @Test public void registeredRootCannotBeReplacedWithASymlink() throws Exception {
        File root = temporary.newFolder().getCanonicalFile(), outside = temporary.newFolder();
        Files.delete(root.toPath()); Files.createSymbolicLink(root.toPath(), outside.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(root, Collections.singletonList(root), true));
    }
    @Test public void androidPrivateAndExpansionDirectoriesStayBlocked() throws Exception {
        File root = temporary.newFolder().getCanonicalFile();
        for (String path : new String[]{"Android/data/another.app/file", "Android/obb/another.app/file", "nested/ANDROID/Data/file"}) {
            assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(new File(root, path), Collections.singletonList(root), false));
        }
        File media = new File(root, "Android/media/music/audio.wav");
        assertEquals(media, SharedPathPolicy.requireWithin(media, Collections.singletonList(root), false));
    }
    @Test public void filesystemAndPrivateSystemRootsNeverGrantAccess() throws Exception {
        for (String path : new String[]{"/", "/data/user/0/app", "/system", "/proc", "/mnt", "/storage", "/storage/emulated"}) {
            File root = new File(path);
            assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(root, Collections.singletonList(root), false));
        }
    }
    @Test public void relativePathsAreRejected() throws Exception {
        File root = temporary.newFolder().getCanonicalFile();
        assertThrows(IOException.class, () -> SharedPathPolicy.requireWithin(new File("music/audio.wav"), Collections.singletonList(root), false));
    }

    @Test public void mappedVolumeKeepsItsPolicyQualifiedNameForIo() throws Exception {
        File host = temporary.newFolder("host-profile").getCanonicalFile();
        File virtual = new File(temporary.newFolder("volumes"), "PC-USER");
        Files.createSymbolicLink(virtual.toPath(), host.toPath());
        File requested = new File(virtual, "Music/audio.wav");
        File accepted = SharedPathPolicy.requireMappedWithin(requested, virtual, host, false);
        assertEquals(requested, accepted);
        assertNotEquals(requested.getCanonicalFile(), accepted);
        assertTrue(accepted.getPath().contains("PC-USER"));
    }
    @Test public void canonicalHostAliasCannotReplaceTheVirtualVolumeName() throws Exception {
        File host = temporary.newFolder().getCanonicalFile();
        File virtual = new File(temporary.newFolder(), "PC-USER");
        Files.createSymbolicLink(virtual.toPath(), host.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File(host, "audio.wav"), virtual, host, false));
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File("/mnt/c/Users/profile/audio.wav"), virtual, host, false));
    }
    @Test public void mappedVolumeRejectsTraversalAndSiblingPrefixEscapes() throws Exception {
        File host = temporary.newFolder().getCanonicalFile();
        File virtual = new File(temporary.newFolder(), "PC-USER"); Files.createSymbolicLink(virtual.toPath(), host.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File(virtual, "Music/../audio.wav"), virtual, host, false));
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File(virtual.getParentFile(), "PC-USER-other/audio.wav"), virtual, host, false));
    }
    @Test public void aMappedVolumeCannotSilentlyChangeItsCapturedTarget() throws Exception {
        File host = temporary.newFolder().getCanonicalFile(), other = temporary.newFolder().getCanonicalFile();
        File virtual = new File(temporary.newFolder(), "PC-D"); Files.createSymbolicLink(virtual.toPath(), host.toPath());
        Files.delete(virtual.toPath()); Files.createSymbolicLink(virtual.toPath(), other.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File(virtual, "audio.wav"), virtual, host, false));
    }
    @Test public void aReparseStyleChildCannotEscapeTheMappedHostRoot() throws Exception {
        File host = temporary.newFolder().getCanonicalFile(), outside = temporary.newFolder().getCanonicalFile();
        File virtual = new File(temporary.newFolder(), "PC-USER"); Files.createSymbolicLink(virtual.toPath(), host.toPath());
        Files.createSymbolicLink(new File(host, "Music").toPath(), outside.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File(virtual, "Music/audio.wav"), virtual, host, false));
    }
    @Test public void aSelectedMappedSubdirectoryCannotBeRepointedInsideTheVolume() throws Exception {
        File host = temporary.newFolder().getCanonicalFile();
        File music = new File(host, "Music"), other = new File(host, "Other"); assertTrue(music.mkdir()); assertTrue(other.mkdir());
        File virtual = new File(temporary.newFolder(), "PC-USER"); Files.createSymbolicLink(virtual.toPath(), host.toPath());
        File selected = new File(virtual, "Music"); File captured = selected.getCanonicalFile();
        Files.delete(music.toPath()); Files.createSymbolicLink(music.toPath(), other.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File(selected, "audio.wav"), selected, captured, false));
    }
    @Test public void mappedDestinationStillRequiresTheExactSelectedRoot() throws Exception {
        File host = temporary.newFolder().getCanonicalFile();
        File virtual = new File(temporary.newFolder(), "PC-USER"); Files.createSymbolicLink(virtual.toPath(), host.toPath());
        assertEquals(virtual, SharedPathPolicy.requireMappedWithin(virtual, virtual, host, true));
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File(virtual, "Music"), virtual, host, true));
    }
    @Test public void mappedPathsKeepProtectedAndroidDirectoriesBlocked() throws Exception {
        File host = temporary.newFolder().getCanonicalFile();
        File virtual = new File(temporary.newFolder(), "PC-USER"); Files.createSymbolicLink(virtual.toPath(), host.toPath());
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File(virtual, "Android/data/app/file"), virtual, host, false));
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File(virtual, "Android/obb/app/file"), virtual, host, false));
    }
    @Test public void explicitlyReportedPrimaryCanHaveAWindowsStyleBackingLocation() throws Exception {
        File primary = new File(temporary.newFolder(), "Users/profile/Gesher/data/media/0"); assertTrue(primary.mkdirs());
        File canonical = primary.getCanonicalFile(), file = new File(canonical, "Music/audio.wav");
        assertEquals(file, SharedPathPolicy.requireMappedWithin(file, canonical, canonical, false));
    }
    @Test public void onlyExactPcVolumeNamesAreRecognized() {
        for (String path : new String[]{"/storage/PC-USER", "/storage/PC-C", "/storage/PC-Z"}) assertTrue(SharedPathPolicy.isPcVolumeRoot(new File(path)));
        for (String path : new String[]{"/storage/PC-user", "/storage/PC-d", "/storage/PC-USER2", "/storage/PC-C/Music", "/mnt/c", "/storage/PC-"})
            assertFalse(SharedPathPolicy.isPcVolumeRoot(new File(path)));
    }
    @Test public void mappedDriveCanResolveToTheHostRootWithoutExposingItsAlias() throws Exception {
        File virtual = new File("/storage/PC-C") {
            @Override public File getCanonicalFile() { return new File("/"); }
        };
        assertEquals(virtual, SharedPathPolicy.requireMappedWithin(virtual, virtual, new File("/"), false));
        assertThrows(IOException.class, () -> SharedPathPolicy.requireMappedWithin(new File("/"), virtual, new File("/"), false));
    }
}
