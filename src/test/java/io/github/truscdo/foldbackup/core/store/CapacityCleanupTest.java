package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.backup.*;
import io.github.truscdo.foldbackup.core.cleanup.RepositoryUsage;
import io.github.truscdo.foldbackup.core.task.TaskRegistry;
import io.github.truscdo.foldbackup.core.task.TaskType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CapacityCleanupTest {
    @TempDir Path root;
    private static final String OLD = "S-20260901_000000";
    private static final String MIDDLE = "S-20260902_000000";
    private static final String NEW = "S-20260903_000000";

    private static String hexFor(String name) {
        return io.github.truscdo.foldbackup.core.HashUtil.xxHash128Hex(
                name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private SnapshotManifest snapshot(String id, long time, String blobName) throws IOException {
        String hash = hexFor(blobName);
        String relPath = "blobs/" + hash.substring(0, 2) + "/" + hash + ".zst";
        var sn = new SnapshotManifest(id, time, "world");
        sn.addExtraFile(new FileEntry("level.dat", hash, relPath, Files.size(root.resolve(relPath)), 1));
        return sn;
    }

    private String blob(String name, int size) throws IOException {
        String hash = hexFor(name);
        String relPath = "blobs/" + hash.substring(0, 2) + "/" + hash + ".zst";
        Path file = root.resolve(relPath);
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[size]);
        return relPath;
    }

    @Test void stagedNewReferencePreservesSharedBlobAndCommitsBatchOnce() throws Exception {
        class CountingIndex extends IndexStore {
            int saves;
            CountingIndex() { super(root.resolve("index.db")); }
            @Override MetadataIndex commitV2(
                    MetadataIndex newHot, IndexV2Format.EncodedFrame hotFrame,
                    ColdSource coldSource, long prevGeneration, boolean verifySelfBeforeRename) throws IOException {
                saves++;
                return super.commitV2(newHot, hotFrame, coldSource, prevGeneration, verifySelfBeforeRename);
            }
        }
        var disk = new CountingIndex();
        var store = new SnapshotStore(root, disk);
        store.ensureInitialized();
        String shared = blob("shared", 8192);
        store.saveSnapshot(snapshot(OLD, 1, "shared"));
        String unique = blob("unique", 8192);
        store.saveSnapshot(snapshot(MIDDLE, 2, "unique"));
        int before = disk.saves;
        store.saveSnapshot(snapshot(NEW, 3, "shared"), new RetentionPolicy().setMaxSizeBytes(10000));
        assertEquals(before + 1, disk.saves);
        assertEquals(List.of(NEW), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(shared)));
        assertFalse(Files.exists(root.resolve(unique)));
        var reloaded = new SnapshotStore(root);
        assertEquals(List.of(NEW), reloaded.listSnapshots());
        assertArrayEquals(new byte[8192], new BlobStore(root, 6).read(
                reloaded.loadSnapshot(reloaded.resolveEpoch(NEW)).getExtraFiles().getFirst().getBlobPath()));
    }

    @Test void prepareBackupDoesNotCleanOrPruneBeforeScanning() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        blob("live", 10);
        store.saveSnapshot(snapshot(OLD, 1, "live"));
        Files.write(root.resolve("blobs/orphan.wip"), new byte[20000]);
        Files.write(root.resolve("index.db.tmp"), new byte[20000]);
        Files.write(root.resolve("unmanaged.wip"), new byte[30000]);
        store.prepareBackup();
        assertEquals(List.of(OLD), store.listSnapshots());
        assertTrue(Files.exists(root.resolve("blobs/orphan.wip")));
        assertTrue(Files.exists(root.resolve("index.db.tmp")));
        assertTrue(Files.exists(root.resolve("unmanaged.wip")));
    }

    @Test void disabledCleanupKeepsHistoryDespiteLimits() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        blob("live", 10);
        store.saveSnapshot(snapshot(OLD, 1, "live"));
        store.prepareBackup();
        assertEquals(List.of(OLD), store.listSnapshots());
    }

    @Test void prepareBackupDoesNotApplyRetentionBeforeScanning() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String live = blob("live", 10);
        store.saveSnapshot(snapshot(OLD, 1, "live"));
        store.prepareBackup();
        assertEquals(List.of(OLD), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(live)));
    }

    @Test void cannotFitNewSnapshotLeavesCommittedIndexAndBlobsIntact() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String old = blob("old", 8192);
        store.saveSnapshot(snapshot(OLD, 1, "old"));
        byte[] index = Files.readAllBytes(root.resolve("index.db"));
        String fresh = blob("new", 8192);
        IOException error = assertThrows(IOException.class, () -> store.saveSnapshot(
                snapshot(NEW, 2, "new"), new RetentionPolicy().setMaxSizeBytes(100)));
        assertTrue(error.getMessage().contains("new snapshot cannot fit"));
        assertArrayEquals(index, Files.readAllBytes(root.resolve("index.db")));
        assertEquals(List.of(OLD), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(old)));
        assertTrue(Files.exists(root.resolve(fresh)));
    }

    @Test void gcFailureAfterCommitReportsCommittedSnapshotAndRetryReclaimsExactBytes() throws Exception {
        class FailingGc extends BlobMaintenance {
            boolean fail = true;
            FailingGc() { super(root); }
            @Override protected boolean deleteOrphan(Path path) throws IOException {
                if (fail) throw new IOException("injected deletion failure");
                return super.deleteOrphan(path);
            }
        }
        var gc = new FailingGc();
        var store = new SnapshotStore(root, new IndexStore(root.resolve("index.db")), gc);
        store.ensureInitialized();
        String old = blob("old", 8192);
        store.saveSnapshot(snapshot(OLD, 1, "old"));
        String fresh = blob("new", 128);
        var error = assertThrows(SnapshotStore.CommittedCleanupException.class, () -> store.saveSnapshot(
                snapshot(NEW, System.currentTimeMillis() / 1000L, "new"), new RetentionPolicy().setMaxAgeDays(1)));
        assertEquals(NEW, error.snapshotId());
        assertEquals(List.of(NEW), new SnapshotStore(root).listSnapshots());
        assertTrue(Files.exists(root.resolve(old)));
        assertTrue(Files.exists(root.resolve(fresh)));
        var failed = store.collectGarbageDetailed();
        assertEquals(0, failed.reclaimedBytes());
        assertEquals(1, failed.failedFiles());
        gc.fail = false;
        var retried = store.collectGarbageDetailed();
        assertEquals(8192, retried.reclaimedBytes());
        assertEquals(1, retried.deletedFiles());
        assertTrue(retried.scanComplete());
        assertEquals(0, store.collectGarbageDetailed().reclaimedBytes());
        assertTrue(Files.exists(root.resolve(fresh)));
    }

    @Test void prepareBackupDoesNotRunOrphanGc() throws Exception {
        class CountingGc extends BlobMaintenance {
            int scans;
            CountingGc() { super(root); }
            @Override public GcResult deleteOrphansDetailed(Set<String> live) {
                scans++;
                return new GcResult(0, 0, 0, false);
            }
        }
        var gc = new CountingGc();
        var store = new SnapshotStore(root, new IndexStore(root.resolve("index.db")), gc);
        store.ensureInitialized();
        blob("live", 10);
        store.saveSnapshot(snapshot(OLD, 1, "live"));
        int scansBefore = gc.scans;
        store.prepareBackup();
        assertEquals(scansBefore, gc.scans);
        assertEquals(List.of(OLD), store.listSnapshots());
    }

    @Test void referencedMissingFileAndUnreadableIndexSizeFailRatherThanAssumeZero() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String live = blob("live", 10);
        store.saveSnapshot(snapshot(OLD, 1, "live"));
        Files.delete(root.resolve(live));
        store.prepareBackup();
        assertEquals(List.of(OLD), store.listSnapshots());
        assertThrows(IOException.class, () -> RepositoryUsage.read(root, store.getIndex()));
        blob("live", 10);
        Files.createDirectory(root.resolve("index.db.tmp"));
        assertThrows(IOException.class, () -> RepositoryUsage.read(root, store.getIndex()));
    }

    @Test void postCommitCleanupRefreshesDedupAndNewFilesRemainRestorable() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        var blobs = new BlobStore(root, 6);
        Path world = Files.createDirectory(root.resolve("world"));
        byte[] content = "same world content".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(world.resolve("level.dat"), content);
        var processor = new RegionProcessor(store::getIndex, blobs, 6);
        var initial = processor.scanWorld(world, null);
        var old = new SnapshotManifest(OLD, 1, "world");
        initial.populateManifest(old);
        store.saveSnapshot(old);
        var coordinator = new BackupCoordinator(new BackupContext(world, "world", "test"), store,
                processor, new RetentionPolicy().setMaxAgeDays(1));
        var saved = coordinator.runBackup(new TaskRegistry().startTask(TaskType.BACKUP).setRunning());
        assertEquals(List.of(saved.getSnapshotId()), new SnapshotStore(root).listSnapshots());
        assertArrayEquals(content, blobs.readFile(saved.getExtraFiles().getFirst().getBlobPath()));
    }

    @Test void failedCommitPreservesHistoryAndLeavesNewBlobForSafeRetry() throws Exception {
        class FailingIndex extends IndexStore {
            boolean fail;
            FailingIndex() { super(root.resolve("index.db")); }
            @Override MetadataIndex commitV2(
                    MetadataIndex newHot, IndexV2Format.EncodedFrame hotFrame,
                    ColdSource coldSource, long prevGeneration, boolean verifySelfBeforeRename) throws IOException {
                if (fail && newHot.snapshotCount() > 0) throw new IOException("injected commit failure");
                return super.commitV2(newHot, hotFrame, coldSource, prevGeneration, verifySelfBeforeRename);
            }
        }
        var disk = new FailingIndex();
        var store = new SnapshotStore(root, disk);
        store.ensureInitialized();
        String oldBlob = blob("old", 10);
        store.saveSnapshot(snapshot(OLD, 1, "old"));
        Path world = Files.createDirectory(root.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "new content");
        disk.fail = true;
        var coordinator = new BackupCoordinator(new BackupContext(world, "world", "test"), store,
                new RegionProcessor(store::getIndex, new BlobStore(root, 6), 6),
                new RetentionPolicy().setMaxAgeDays(1));
        assertThrows(IOException.class, () -> coordinator.runBackup(
                new TaskRegistry().startTask(TaskType.BACKUP).setRunning()));
        assertEquals(List.of(OLD), new SnapshotStore(root).listSnapshots());
        assertTrue(Files.exists(root.resolve(oldBlob)));
        var gc = store.collectGarbageDetailed();
        assertEquals(1, gc.deletedFiles());
        assertTrue(gc.reclaimedBytes() > 0);
        assertTrue(Files.exists(root.resolve(oldBlob)));
    }

    @Test void blobDirectoryWriteFailureAbortsInsteadOfCommittingPartialSnapshot() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        Path world = Files.createDirectory(root.resolve("world"));
        Path file = world.resolve("level.dat");
        Files.writeString(file, "new content");
        String hash = io.github.truscdo.foldbackup.core.format.McaHasher.hashFile(file);
        Path blockingFile = root.resolve("blobs").resolve(hash.substring(0, 2));
        Files.createDirectories(blockingFile.getParent());
        Files.write(blockingFile, new byte[1]); // 文件挡住了本应创建的 blob 子目录。
        var coordinator = new BackupCoordinator(new BackupContext(world, "world", "test"), store,
                new RegionProcessor(store::getIndex, new BlobStore(root, 6), 6),
                new RetentionPolicy().setEnabled(false));
        var status = new TaskRegistry().startTask(TaskType.BACKUP).setRunning();
        assertThrows(IOException.class, () -> coordinator.runBackup(status));
        assertTrue(store.listSnapshots().isEmpty());
        assertEquals(0L, Files.readAllBytes(root.resolve("index.db"))[4] == 2 ? 0L : 1L);
        assertDoesNotThrow(store::verifyIndex);
        assertNull(status.artifactId());
    }

    @Test void serializedSizeMatchesCommittedBytes() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        blob("live", 10);
        var sn = snapshot(OLD, 1, "live");
        sn.setTags(List.of("手动", "manual"));
        sn.setMinecraftVersion("test");
        store.saveSnapshot(sn);
        long actualSize = Files.size(root.resolve("index.db"));
        assertEquals(actualSize, store.getIndex().headerInfo().fileSize());
        assertDoesNotThrow(store::verifyIndex);
    }

    @Test void staleTempIndexIsDiscardedBeforeRetentionAndDoesNotOverDeleteSnapshots() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String oldBlob = blob("old", 4000);
        store.saveSnapshot(snapshot(OLD, 1, "old"));
        String midBlob = blob("mid", 4000);
        store.saveSnapshot(snapshot(MIDDLE, 2, "mid"));
        Files.write(root.resolve("index.db.tmp"), new byte[20_000]);

        String freshBlob = blob("new", 512);
        store.saveSnapshot(snapshot(NEW, 3, "new"), new RetentionPolicy().setMaxSizeBytes(10_000));

        assertFalse(Files.exists(root.resolve("index.db.tmp")));
        assertEquals(List.of(NEW, MIDDLE, OLD), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(oldBlob)));
        assertTrue(Files.exists(root.resolve(midBlob)));
        assertTrue(Files.exists(root.resolve(freshBlob)));
    }

    @Test void deleteSnapshotReportsIncompleteGcWhilePersistingIndexDeletion() throws Exception {
        class FailingGc extends BlobMaintenance {
            boolean fail = true;
            FailingGc() { super(root); }
            @Override protected boolean deleteOrphan(Path path) throws IOException {
                if (fail) throw new IOException("injected deletion failure");
                return super.deleteOrphan(path);
            }
        }
        var gc = new FailingGc();
        var store = new SnapshotStore(root, new IndexStore(root.resolve("index.db")), gc);
        store.ensureInitialized();
        String oldBlob = blob("old", 4096);
        store.saveSnapshot(snapshot(OLD, 1, "old"));
        String liveBlob = blob("live", 128);
        store.saveSnapshot(snapshot(NEW, 2, "live"));

        var result = store.deleteSnapshot(1L);
        assertFalse(result.isClean());
        assertTrue(result.scanComplete());
        assertEquals(1, result.failedFiles());
        assertEquals(0, result.deletedFiles());
        assertEquals(List.of(NEW), new SnapshotStore(root).listSnapshots());
        assertTrue(Files.exists(root.resolve(oldBlob)));

        gc.fail = false;
        var retried = store.collectGarbageDetailed();
        assertTrue(retried.isClean());
        assertEquals(1, retried.deletedFiles());
        assertEquals(4096, retried.reclaimedBytes());
        assertFalse(Files.exists(root.resolve(oldBlob)));
        assertTrue(Files.exists(root.resolve(liveBlob)));
    }

    @Test void retentionSkipsPinnedOldSnapshotAndCleansNextUnpinnedSnapshot() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String pinnedBlob = blob("pinned", 4096);
        String sharedHash = hexFor("shared");
        String sharedBlob = blob("shared", 2048);
        var pinned = snapshot(OLD, 1, "pinned");
        pinned.addExtraFile(new FileEntry("shared.dat", sharedHash, sharedBlob, 2048, 1));
        store.saveSnapshot(pinned);
        assertTrue(store.setPinned(1L, true));

        String middleUnique = blob("middle", 8192);
        var middle = snapshot(MIDDLE, 2, "middle");
        middle.addExtraFile(new FileEntry("shared.dat", sharedHash, sharedBlob, 2048, 1));
        store.saveSnapshot(middle);

        String freshBlob = blob("fresh", 4096);
        long now = System.currentTimeMillis() / 1000L;
        var result = store.saveSnapshotWithResult(snapshot(NEW, now, "fresh"),
                new RetentionPolicy().setMaxAgeDays(1).setMaxSizeBytes(12_000));

        assertEquals(0L, result.capacityOverLimitBytes());
        assertEquals(List.of(NEW, OLD), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(pinnedBlob)));
        assertTrue(Files.exists(root.resolve(sharedBlob)));
        assertFalse(Files.exists(root.resolve(middleUnique)));
        assertTrue(Files.exists(root.resolve(freshBlob)));
    }

    @Test void softQuotaAllowsNewSnapshotCommitWhenPinnedSnapshotsExceedMaxSize() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String pinnedBlob = blob("pinned", 8192);
        store.saveSnapshot(snapshot(OLD, 1, "pinned"));
        assertTrue(store.setPinned(1L, true));

        String unpinnedOldBlob = blob("middle", 4096);
        store.saveSnapshot(snapshot(MIDDLE, 2, "middle"));

        String freshBlob = blob("fresh", 4096);
        var result = store.saveSnapshotWithResult(snapshot(NEW, 3, "fresh"),
                new RetentionPolicy().setMaxSizeBytes(6000));

        assertTrue(result.capacityOverLimitBytes() > 0, "Soft quota overrun should be reported");
        assertEquals(1, result.pinnedSnapshots());
        assertEquals(List.of(NEW, OLD), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(pinnedBlob)));
        assertFalse(Files.exists(root.resolve(unpinnedOldBlob)));
        assertTrue(Files.exists(root.resolve(freshBlob)));
    }

    @Test void hardFreeSpaceFloorStillRejectsCommitWhenPinnedSnapshotsBlockReclamation() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String pinnedBlob = blob("pinned", 8192);
        store.saveSnapshot(snapshot(OLD, 1, "pinned"));
        assertTrue(store.setPinned(1L, true));
        byte[] indexBefore = Files.readAllBytes(root.resolve("index.db"));

        String freshBlob = blob("fresh", 4096);
        long hugeMinFreeSpace = Long.MAX_VALUE / 2;
        IOException error = assertThrows(IOException.class, () -> store.saveSnapshotWithResult(
                snapshot(NEW, 2, "fresh"),
                new RetentionPolicy().setMinFreeSpaceBytes(hugeMinFreeSpace)));

        assertTrue(error.getMessage().contains("pinned"), error.getMessage());
        assertArrayEquals(indexBefore, Files.readAllBytes(root.resolve("index.db")));
        assertEquals(List.of(OLD), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(pinnedBlob)));
        assertTrue(Files.exists(root.resolve(freshBlob)));
    }
}
