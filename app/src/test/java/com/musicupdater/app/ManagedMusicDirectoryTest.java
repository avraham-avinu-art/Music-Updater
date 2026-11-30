package com.musicupdater.app;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Collections;

import static org.junit.Assert.*;

public class ManagedMusicDirectoryTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private File root() throws Exception {
        File root = ManagedMusicDirectory.rootUnder(temporary.newFolder());
        assertTrue(root.mkdir()); return root;
    }

    @Test public void acceptsCanonicalDescendantWithinFixedMusicRoot() throws Exception {
        File root = root(), requested = new File(root, "2026-11/track.mp3");
        assertEquals(requested.getCanonicalFile(), ManagedMusicDirectory.withinRoots(requested, Collections.singletonList(root), false));
    }

    @Test public void configuredLocalDestinationMustBeTheFixedRoot() throws Exception {
        File root = root();
        assertEquals(root, ManagedMusicDirectory.withinRoots(root, Collections.singletonList(root), true));
        assertThrows(IOException.class, () -> ManagedMusicDirectory.withinRoots(new File(root, "subfolder"), Collections.singletonList(root), true));
    }

    @Test public void rejectsParentTraversal() throws Exception {
        File root = root();
        assertThrows(IOException.class, () -> ManagedMusicDirectory.withinRoots(new File(root, "../private.txt"), Collections.singletonList(root), false));
    }

    @Test public void rejectsSiblingWithSameTextPrefix() throws Exception {
        File root = root();
        assertThrows(IOException.class, () -> ManagedMusicDirectory.withinRoots(new File(root.getParentFile(), "Music-other/track.mp3"), Collections.singletonList(root), false));
    }

    @Test public void rejectsFileSymlinkEscapingTheMusicRoot() throws Exception {
        File root = root(), outside = temporary.newFile();
        File link = new File(root, "track.mp3");
        Files.createSymbolicLink(link.toPath(), outside.toPath());
        assertThrows(IOException.class, () -> ManagedMusicDirectory.withinRoots(link, Collections.singletonList(root), false));
        assertTrue(outside.isFile());
    }

    @Test public void rejectsDirectorySymlinkEscapingTheMusicRoot() throws Exception {
        File root = root(), outside = temporary.newFolder();
        File link = new File(root, "2026-11");
        Files.createSymbolicLink(link.toPath(), outside.toPath());
        assertThrows(IOException.class, () -> ManagedMusicDirectory.withinRoots(new File(link, "track.mp3"), Collections.singletonList(root), false));
    }

    @Test public void refusesAMusicRootReplacedByASymlink() throws Exception {
        File base = temporary.newFolder(), outside = temporary.newFolder();
        Files.createSymbolicLink(new File(base, "Music").toPath(), outside.toPath());
        assertThrows(IOException.class, () -> ManagedMusicDirectory.rootUnder(base));
    }
}
