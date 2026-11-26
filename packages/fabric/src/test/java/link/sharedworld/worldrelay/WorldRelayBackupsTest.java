package link.sharedworld.worldrelay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldRelayBackupsTest {
    @TempDir
    Path temp;

    private Path world() throws Exception {
        Path world = temp.resolve("world");
        write(world.resolve("level.dat"), "level-v1");
        write(world.resolve("region/r.0.0.mca"), "region-v1");
        write(world.resolve("session.lock"), "lock");
        write(world.resolve("data/DistantHorizons.sqlite"), "lod-cache");
        return world;
    }

    private static void write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private WorldRelayBackups backups(int keep) {
        return new WorldRelayBackups(temp.resolve("backups"), keep, Executors.newSingleThreadExecutor());
    }

    @Test
    void backupCopiesWorldFilesButNotLocalCaches() throws Exception {
        Path world = world();
        WorldRelayBackups.Backup backup = backups(3).createBackup("w1", "My World", "snap-1", world, "20261126-120000");
        assertEquals("region-v1", Files.readString(backup.directory().resolve("region/r.0.0.mca")));
        assertEquals("level-v1", Files.readString(backup.directory().resolve("level.dat")));
        assertFalse(Files.exists(backup.directory().resolve("session.lock")));
        assertFalse(Files.exists(backup.directory().resolve("data/DistantHorizons.sqlite")));
        assertEquals("snap-1", backup.snapshotId());
        assertEquals("My World", backup.worldName());
    }

    @Test
    void rotationKeepsNewestAndDropsPartials() throws Exception {
        Path world = world();
        WorldRelayBackups backups = backups(2);
        Files.createDirectories(temp.resolve("backups/w1/20261126-090000.partial"));
        backups.createBackup("w1", "W", "", world, "20261126-100000");
        backups.createBackup("w1", "W", "", world, "20261126-110000");
        backups.createBackup("w1", "W", "", world, "20261126-120000");
        List<String> names = backups.list("w1").stream().map(WorldRelayBackups.Backup::name).toList();
        assertEquals(List.of("20261126-120000", "20261126-110000"), names);
        assertFalse(Files.exists(temp.resolve("backups/w1/20261126-090000.partial")));
    }

    @Test
    void restoreReplacesWorldFilesAndKeepsLocalCaches() throws Exception {
        Path world = world();
        WorldRelayBackups backups = backups(3);
        backups.createBackup("w1", "W", "", world, "20261126-100000");
        // Play on: files change, one new file appears.
        write(world.resolve("region/r.0.0.mca"), "region-v2");
        write(world.resolve("region/r.1.0.mca"), "new-region");
        write(world.resolve("data/DistantHorizons.sqlite"), "lod-cache-v2");

        assertTrue(backups.applyPendingRestore("w1", world).isEmpty(), "nothing scheduled yet");
        backups.requestRestore(backups.latest("w1").orElseThrow());
        assertTrue(backups.pendingRestore("w1").isPresent());

        assertTrue(backups.applyPendingRestore("w1", world).isPresent());
        assertEquals("region-v1", Files.readString(world.resolve("region/r.0.0.mca")));
        assertFalse(Files.exists(world.resolve("region/r.1.0.mca")));
        assertFalse(Files.exists(world.resolve(WorldRelayBackups.METADATA_FILE)));
        assertEquals("lod-cache-v2", Files.readString(world.resolve("data/DistantHorizons.sqlite")));
        assertTrue(backups.pendingRestore("w1").isEmpty(), "marker consumed");
        assertTrue(Files.exists(backups.latest("w1").orElseThrow().directory().resolve("level.dat")), "backup kept");
    }

    @Test
    void asyncBackupIsAwaitable() throws Exception {
        Path world = world();
        WorldRelayBackups backups = backups(3);
        backups.startBackup("w1", "W", "snap", world);
        backups.awaitPendingBackup("w1");
        assertEquals(1, backups.list("w1").size());
    }

    @Test
    void keepSettingIsCreatedWithDefaultAndRead() throws Exception {
        Path file = temp.resolve("config/worldrelay.properties");
        assertEquals(WorldRelayBackups.DEFAULT_KEEP, WorldRelayBackups.readKeepSetting(file));
        Files.writeString(file, "backupsToKeep=5\n");
        assertEquals(5, WorldRelayBackups.readKeepSetting(file));
        Files.writeString(file, "backupsToKeep=oops\n");
        assertEquals(WorldRelayBackups.DEFAULT_KEEP, WorldRelayBackups.readKeepSetting(file));
    }
}
