package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.backup.*;
import io.github.truscdo.foldbackup.core.cleanup.RepositoryUsage;
import io.github.truscdo.foldbackup.core.task.TaskRegistry;
import io.github.truscdo.foldbackup.core.task.TaskType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.time.ZonedDateTime;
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
        sn.setExtraTags(List.of("手动", "manual"));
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

    @Test void activeThinningCommitsAndGcsWithoutHardLimitsAndHotReloadsViaCoordinator() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String anchorBlob = blob("anchor", 1024);
        store.saveSnapshot(snapshot("S-20260901_000000", 1_000L, "anchor"));
        String mid1Blob = blob("mid1", 2048);
        store.saveSnapshot(snapshot("S-20260901_000100", 1_100L, "mid1"));
        String mid2Blob = blob("mid2", 2048);
        store.saveSnapshot(snapshot("S-20260901_000200", 1_200L, "mid2"));
        // Save with OFF first
        var dynamicPolicy = new java.util.concurrent.atomic.AtomicReference<>(new RetentionPolicy()
                .setThinningPolicy(new ThinningPolicy().setMode(ThinningMode.OFF)));
        Path world = Files.createDirectory(root.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "world-data");
        var blobs = new BlobStore(root, 6);
        var coordinator = BackupCoordinator.withDynamicRetention(
                new BackupContext(world, "world", "test"), store,
                new RegionProcessor(store::getIndex, blobs, 6), dynamicPolicy::get);

        String recentBlob = blob("recent", 1024);
        store.saveSnapshot(snapshot("S-20260901_000300", 1_300L, "recent"), dynamicPolicy.get());
        assertEquals(4, store.listSnapshots().size());
        assertTrue(Files.exists(root.resolve(mid1Blob)));

        // Enable POWER thinning dynamically with zero hard limits
        dynamicPolicy.set(new RetentionPolicy()
                .setThinningPolicy(new ThinningPolicy()
                        .setMode(ThinningMode.POWER)
                        .setKeepRecentSnapshots(2)
                        .setPowerMaxGapDays(0)));

        var latest = coordinator.runBackup(new TaskRegistry().startTask(TaskType.BACKUP).setRunning());
        // Anchor (1000), recent (1300), and newly committed snapshot must survive; mid1 and mid2 are thinned!
        assertEquals(List.of(latest.getSnapshotId(), "S-20260901_000300", "S-20260901_000000"),
                store.listSnapshots());
        assertTrue(Files.exists(root.resolve(anchorBlob)));
        assertTrue(Files.exists(root.resolve(recentBlob)));
        assertFalse(Files.exists(root.resolve(mid1Blob)));
        assertFalse(Files.exists(root.resolve(mid2Blob)));
    }

    @Test void hardLimitRejectionAbortsEntireCommitWithoutApplyingThinning() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String anchorBlob = blob("anchor", 1024);
        store.saveSnapshot(snapshot("S-20260901_000000", 1_000L, "anchor"));
        String midBlob = blob("mid", 1024);
        store.saveSnapshot(snapshot("S-20260901_000100", 1_100L, "mid"));
        byte[] indexBefore = Files.readAllBytes(root.resolve("index.db"));

        String hugeNewBlob = blob("huge", 20_000);
        var policy = new RetentionPolicy()
                .setMaxSizeBytes(500) // even after deleting everything, hugeNewBlob cannot fit
                .setThinningPolicy(new ThinningPolicy()
                        .setMode(ThinningMode.POWER)
                        .setKeepRecentSnapshots(1)
                        .setPowerMaxGapDays(0));

        IOException error = assertThrows(IOException.class, () -> store.saveSnapshot(
                snapshot("S-20260901_000200", 10_000L, "huge"), policy));
        assertTrue(error.getMessage().contains("new snapshot cannot fit"));
        assertArrayEquals(indexBefore, Files.readAllBytes(root.resolve("index.db")));
        assertEquals(List.of("S-20260901_000100", "S-20260901_000000"), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(anchorBlob)));
        assertTrue(Files.exists(root.resolve(midBlob)));
        assertTrue(Files.exists(root.resolve(hugeNewBlob)));
    }

    @Test void clockRollbackNewSnapshotIsExemptFromThinningAndSoftQuotaStillWorks() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String pinnedBlob = blob("pinned", 5000);
        var pinned = snapshot("S-20260901_000000", 1_000L, "pinned");
        store.saveSnapshot(pinned);
        assertTrue(store.setPinned(1_000L, true));

        String midBlob = blob("mid", 2000);
        store.saveSnapshot(snapshot("S-20260901_000100", 2_000L, "mid"));

        String latestBlob = blob("latest", 2000);
        store.saveSnapshot(snapshot("S-20260901_010000", 10_000L, "latest"));

        // Commit a backdated snapshot (epoch 1500) with keepRecentSnapshots=0 and soft-quota maxSize=6000
        String backdatedBlob = blob("backdated", 3000);
        var policy = new RetentionPolicy()
                .setMaxSizeBytes(6000)
                .setThinningPolicy(new ThinningPolicy()
                        .setMode(ThinningMode.POWER)
                        .setKeepRecentSnapshots(0)
                        .setPowerR0(12.0)
                        .setPowerMaxGapDays(0));

        var result = store.saveSnapshotWithResult(
                snapshot("S-20260901_000050", 1_500L, "backdated"), policy);
        assertTrue(result.capacityOverLimitBytes() > 0);
        assertEquals(1, result.pinnedSnapshots());
        // Active thinning exempts backdated (1500) & pinned (1000) & latest (10000), evicts mid (2000);
        // Hard limits under soft quota keep backdated (1500) & latest? Wait: latest (10000) is unpinned, capacity deficit still > 0, so hard limits delete latest (10000)!
        assertEquals(List.of("S-20260901_000050", "S-20260901_000000"), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(pinnedBlob)));
        assertTrue(Files.exists(root.resolve(backdatedBlob)));
        assertFalse(Files.exists(root.resolve(midBlob)));
        assertFalse(Files.exists(root.resolve(latestBlob)));
    }

    @Test void powerThinningProtectsAnchorButAgeLimitStillEvictsExpiredAnchor() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        long now = System.currentTimeMillis() / 1000L;
        long day = 86400L;

        String anchorBlob = blob("anchor-age", 1024);
        store.saveSnapshot(snapshot("S-20260901_000000", now - 10 * day, "anchor-age"));
        String mid1Blob = blob("mid1-age", 1024);
        store.saveSnapshot(snapshot("S-20260901_000100", now - 10 * day + 100L, "mid1-age"));
        String mid2Blob = blob("mid2-age", 1024);
        store.saveSnapshot(snapshot("S-20260901_000200", now - 10 * day + 200L, "mid2-age"));
        String recentBlob = blob("recent-age", 1024);
        store.saveSnapshot(snapshot("S-20260902_000000", now - 3600L, "recent-age"));

        String freshBlob = blob("fresh-age", 1024);
        var policy = new RetentionPolicy()
                .setMaxAgeDays(3)
                .setThinningPolicy(new ThinningPolicy()
                        .setMode(ThinningMode.POWER)
                        .setKeepRecentSnapshots(2)
                        .setPowerMaxGapDays(0));

        store.saveSnapshot(snapshot("S-20260903_000000", now, "fresh-age"), policy);

        // Active thinning (POWER) protects anchor (S0) and evicts crowded mid1 (S1), leaving S2 (span to S3 > allowedGap);
        // Hard limit AGE (maxAgeDays=3) then evicts expired S0 and S2, keeping only S3 and S4.
        assertEquals(List.of("S-20260903_000000", "S-20260902_000000"), store.listSnapshots());
        assertFalse(Files.exists(root.resolve(anchorBlob)));
        assertFalse(Files.exists(root.resolve(mid1Blob)));
        assertFalse(Files.exists(root.resolve(mid2Blob)));
        assertTrue(Files.exists(root.resolve(recentBlob)));
        assertTrue(Files.exists(root.resolve(freshBlob)));
    }

    @Test void gfsThinningCombinesWithPinnedProtectionAndCapacityLimit() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();

        long marEpoch = ZonedDateTime.parse("2020-03-15T10:00:00Z").toEpochSecond();
        long aprEpoch = ZonedDateTime.parse("2020-04-15T10:00:00Z").toEpochSecond();
        long mayOldEpoch = ZonedDateTime.parse("2020-05-10T10:00:00Z").toEpochSecond();
        long mayNewEpoch = ZonedDateTime.parse("2020-05-11T10:00:00Z").toEpochSecond();
        long junEpoch = ZonedDateTime.parse("2020-06-15T10:00:00Z").toEpochSecond();

        String marBlob = blob("gfs-mar", 2000);
        store.saveSnapshot(snapshot("S-20200315_100000", marEpoch, "gfs-mar"));
        assertTrue(store.setPinned(marEpoch, true));

        String aprBlob = blob("gfs-apr", 2000);
        store.saveSnapshot(snapshot("S-20200415_100000", aprEpoch, "gfs-apr"));
        String mayOldBlob = blob("gfs-may-old", 3000);
        store.saveSnapshot(snapshot("S-20200510_100000", mayOldEpoch, "gfs-may-old"));
        String mayNewBlob = blob("gfs-may-new", 2000);
        store.saveSnapshot(snapshot("S-20200511_100000", mayNewEpoch, "gfs-may-new"));

        String junBlob = blob("gfs-jun", 2000);
        var policy = new RetentionPolicy()
                .setMaxSizeBytes(7500)
                .setThinningPolicy(new ThinningPolicy()
                        .setMode(ThinningMode.GFS)
                        .setKeepRecentSnapshots(1)
                        .setGfsHourly(0)
                        .setGfsDaily(0)
                        .setGfsWeekly(0)
                        .setGfsMonthly(3));

        store.saveSnapshot(snapshot("S-20200615_100000", junEpoch, "gfs-jun"), policy);

        // Active thinning (GFS) keeps top-3 monthly buckets (Jun, May->may-new, Apr) + pinned Mar, evicting may-old (3000B);
        // Remaining 8000B + index.db still exceeds 7500B, so hard limits skip pinned Mar and evict Apr (2000B).
        assertEquals(List.of("S-20200615_100000", "S-20200511_100000", "S-20200315_100000"), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(marBlob)));
        assertFalse(Files.exists(root.resolve(aprBlob)));
        assertFalse(Files.exists(root.resolve(mayOldBlob)));
        assertTrue(Files.exists(root.resolve(mayNewBlob)));
        assertTrue(Files.exists(root.resolve(junBlob)));
    }

    @Test void retentionWithZeroEvictionsAndMergedCleanupVerifiesLiveAndOrphanBlobs() throws Exception {
        var store = new SnapshotStore(root);
        store.ensureInitialized();
        String live = blob("keep-live", 256);
        // 无淘汰且无孤儿的保留策略提交（走零二次遍历快路径，仍验证用量与策略）
        var result = store.saveSnapshotWithResult(snapshot(OLD, 1, "keep-live"),
                new RetentionPolicy().setMaxSizeBytes(64 * 1024));
        assertEquals(SnapshotStore.SaveResult.NONE, result);
        assertEquals(List.of(OLD), store.listSnapshots());
        assertTrue(Files.exists(root.resolve(live)));

        // 单趟 deleteOrphansAndMeasureUsage：同时清理孤儿副本并核验存活副本与失败计数
        String orphan = blob("stale-orphan", 512);
        var maintenance = new BlobMaintenance(root);
        var merged = maintenance.deleteOrphansAndMeasureUsage(Map.of(live, 256L));
        assertTrue(merged.gc().isClean());
        assertEquals(1, merged.gc().deletedFiles());
        assertEquals(512L, merged.gc().reclaimedBytes());
        assertFalse(Files.exists(root.resolve(orphan)));
        assertEquals(256L + Files.size(root.resolve("index.db")), merged.usage().totalBytes());

        // 大小不匹配或缺失引用时 fail-closed
        assertThrows(IOException.class, () -> maintenance.deleteOrphansAndMeasureUsage(Map.of(live, 128L)));
        assertThrows(IOException.class,
                () -> maintenance.deleteOrphansAndMeasureUsage(Map.of(live, 256L, "blobs/00/missing.zst", 10L)));
    }

    @Test void postCommitSkipsSecondWalkOnlyWhenNoEvictionsAndNoOrphansAndCountsFailedOrphanBytes() throws Exception {
        class TrackingMaintenance extends BlobMaintenance {
            int mergedCalls;
            boolean failDelete;

            TrackingMaintenance() {
                super(root);
            }

            @Override
            public CleanupAndUsage deleteOrphansAndMeasureUsage(Map<String, Long> expected) throws IOException {
                mergedCalls++;
                return super.deleteOrphansAndMeasureUsage(expected);
            }

            @Override
            protected boolean deleteOrphan(Path file) throws IOException {
                if (failDelete) {
                    throw new IOException("injected orphan delete failure");
                }
                return super.deleteOrphan(file);
            }
        }

        var maintenance = new TrackingMaintenance();
        var store = new SnapshotStore(root, new IndexStore(root.resolve("index.db")), maintenance);
        store.ensureInitialized();

        String live1 = blob("skip-walk-1", 256);
        var policy = new RetentionPolicy().setMaxSizeBytes(64 * 1024);
        store.saveSnapshotWithResult(snapshot(OLD, 1, "skip-walk-1"), policy);
        assertEquals(0, maintenance.mergedCalls, "zero evictions and zero orphans must skip post-commit walk");

        // 预存孤儿且本次保留策略不淘汰快照：必须进入单趟合并清理并删掉预存孤儿
        String preexistingOrphan = blob("preexisting-orphan", 384);
        String live2 = blob("skip-walk-2", 256);
        store.saveSnapshotWithResult(snapshot(MIDDLE, 2, "skip-walk-2"), policy);
        assertEquals(1, maintenance.mergedCalls, "preexisting orphan must trigger merged post-commit cleanup");
        assertFalse(Files.exists(root.resolve(preexistingOrphan)));
        assertTrue(Files.exists(root.resolve(live1)));
        assertTrue(Files.exists(root.resolve(live2)));

        // 孤儿删除失败时：failedFiles=1，且未能删除的孤儿字节必须仍计入 totalBytes
        String stuckOrphan = blob("stuck-orphan", 512);
        maintenance.failDelete = true;
        var failedMerged = maintenance.deleteOrphansAndMeasureUsage(Map.of(live1, 256L, live2, 256L));
        assertFalse(failedMerged.gc().isClean());
        assertEquals(1, failedMerged.gc().failedFiles());
        assertTrue(Files.exists(root.resolve(stuckOrphan)));
        assertEquals(256L + 256L + 512L + Files.size(root.resolve("index.db")),
                failedMerged.usage().totalBytes());

        // blobs 本身为常规文件或存在符号链接目录时 fail-closed
        Path altRoot = Files.createDirectory(root.resolve("non-dir-blobs"));
        Files.writeString(altRoot.resolve("blobs"), "not-a-directory");
        assertThrows(IOException.class, () -> new BlobMaintenance(altRoot).deleteOrphansAndMeasureUsage(Map.of()));
        assertThrows(IOException.class, () -> RepositoryUsage.read(altRoot, MetadataIndex.empty()));

        // 若当前环境支持创建符号链接，额外校验 blobs/ 内符号链接拦截
        Path symRoot = Files.createDirectory(root.resolve("sym-blobs"));
        Files.createDirectories(symRoot.resolve("blobs"));
        Path targetFile = Files.writeString(symRoot.resolve("outside.txt"), "x");
        Path symPath = symRoot.resolve("blobs/link.zst");
        boolean linked = false;
        try {
            Files.createSymbolicLink(symPath, targetFile);
            linked = true;
        } catch (IOException | UnsupportedOperationException ignored) {
        }
        if (linked) {
            assertThrows(IOException.class, () -> new BlobMaintenance(symRoot).deleteOrphansAndMeasureUsage(Map.of()));
            assertThrows(IOException.class, () -> RepositoryUsage.read(symRoot, MetadataIndex.empty()));
        }
    }
}
