package io.github.truscdo.foldbackup.core.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import io.github.truscdo.foldbackup.core.backup.RetentionPolicy;
import io.github.truscdo.foldbackup.core.backup.BackupContext;
import io.github.truscdo.foldbackup.core.backup.BackupCoordinator;
import io.github.truscdo.foldbackup.core.backup.RegionProcessor;
import io.github.truscdo.foldbackup.core.task.TaskRegistry;
import io.github.truscdo.foldbackup.core.task.TaskType;

import static org.junit.jupiter.api.Assertions.*;

/** SnapshotStore 持久化与重启恢复测试。 */
class SnapshotStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void backupCoordinatorCommitsSnapshotAndRetentionOnce() throws Exception {
        CountingIndexStore disk = new CountingIndexStore(tempDir.resolve("index.db"));
        SnapshotStore store = new SnapshotStore(tempDir, disk);
        store.ensureInitialized();
        store.saveSnapshot(withFile("S-20260902_120000", 1000, "old"));
        Path world = Files.createDirectory(tempDir.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "current world");
        BlobStore blobs = new BlobStore(tempDir, 6);
        BackupCoordinator coordinator = new BackupCoordinator(
                new BackupContext(world, "world", "test"), store,
                new RegionProcessor(store::getIndex, blobs, 6),
                new RetentionPolicy().setMaxAgeDays(1));
        int savesBeforeBackup = disk.saves;
        var status = new TaskRegistry().startTask(TaskType.BACKUP).setRunning();
        SnapshotManifest saved = coordinator.runBackup(status);
        assertEquals(savesBeforeBackup + 1, disk.saves);
        assertEquals(List.of(saved.getSnapshotId()), store.listSnapshots());
        assertEquals(store.listSnapshots(), new SnapshotStore(tempDir).listSnapshots());
        assertFalse(Files.exists(blobFile("old")));
        for (String blob : store.getIndex().collectAllBlobPaths()) {
            assertTrue(Files.exists(tempDir.resolve(blob)));
        }
    }

    @Test
    void failedSaveAndRetentionKeepMemoryDiskAndBlobsThenRetry() throws Exception {
        CountingIndexStore disk = new CountingIndexStore(tempDir.resolve("index.db"));
        SnapshotStore store = new SnapshotStore(tempDir, disk);
        store.ensureInitialized();
        SnapshotManifest first = withFile("S-20260902_120000", 1000, "old");
        store.saveSnapshot(first);
        MetadataIndex before = store.getIndex();
        byte[] bytes = Files.readAllBytes(tempDir.resolve("index.db"));
        SnapshotManifest second = withFile("S-20260902_120001", System.currentTimeMillis() / 1000L, "new");
        Files.createDirectory(tempDir.resolve("index.db.tmp"));
        RetentionPolicy policy = new RetentionPolicy().setMaxAgeDays(1);

        assertThrows(IOException.class, () -> store.saveSnapshot(second, policy));
        assertEquals(before.snapshotCount(), store.getIndex().snapshotCount());
        assertEquals(before.collectAllBlobPaths(), store.getIndex().collectAllBlobPaths());
        assertEquals(1, before.blobCount());
        assertNull(store.loadSnapshot(second.getEpochSeconds()));
        assertArrayEquals(bytes, Files.readAllBytes(tempDir.resolve("index.db")));
        assertTrue(Files.exists(blobFile("old")));
        assertTrue(Files.exists(blobFile("new")));

        Files.delete(tempDir.resolve("index.db.tmp"));
        int attempts = disk.saves;
        store.saveSnapshot(second, policy);
        assertEquals(attempts + 1, disk.saves);
        assertEquals(List.of(second.getSnapshotId()), store.listSnapshots());
        assertEquals(store.listSnapshots(), new SnapshotStore(tempDir).listSnapshots());
        assertEquals(1, store.getIndex().blobCount());
        assertFalse(Files.exists(blobFile("old")));
        assertTrue(Files.exists(blobFile("new")));
    }

    @Test
    void failedDeleteKeepsStateAndSuccessfulDeleteCommitsOnce() throws Exception {
        CountingIndexStore disk = new CountingIndexStore(tempDir.resolve("index.db"));
        SnapshotStore store = new SnapshotStore(tempDir, disk);
        store.ensureInitialized();
        SnapshotManifest first = withFile("S-20260902_120000", 1000, "shared");
        store.saveSnapshot(first);
        SnapshotManifest second = withFile("S-20260902_120001", 1001, "shared");
        store.saveSnapshot(second);
        MetadataIndex before = store.getIndex();
        byte[] bytes = Files.readAllBytes(tempDir.resolve("index.db"));
        Files.createDirectory(tempDir.resolve("index.db.tmp"));
        assertThrows(IOException.class, () -> store.deleteSnapshot(first.getEpochSeconds()));
        assertEquals(before.snapshotCount(), store.getIndex().snapshotCount());
        assertEquals(before.collectAllBlobPaths(), store.getIndex().collectAllBlobPaths());
        assertArrayEquals(bytes, Files.readAllBytes(tempDir.resolve("index.db")));
        assertTrue(Files.exists(blobFile("shared")));
        Files.delete(tempDir.resolve("index.db.tmp"));
        int attempts = disk.saves;
        store.deleteSnapshots(List.of(first.getEpochSeconds(), first.getEpochSeconds()));
        assertEquals(attempts + 1, disk.saves);
        assertEquals(1, store.getIndex().blobCount());
        assertTrue(Files.exists(blobFile("shared")));
        store.deleteSnapshot(second.getEpochSeconds());
        assertEquals(attempts + 2, disk.saves);
        assertEquals(0, store.getIndex().blobCount());
        assertFalse(Files.exists(blobFile("shared")));
        assertTrue(new SnapshotStore(tempDir).listSnapshots().isEmpty());
    }

    @Test
    void noOpDeletionAndGcRetryNeverWriteIndex() throws Exception {
        CountingIndexStore disk = new CountingIndexStore(tempDir.resolve("index.db"));
        SnapshotStore store = new SnapshotStore(tempDir, disk);
        store.deleteSnapshots(List.of());
        store.deleteSnapshot(1000L);
        assertEquals(0, disk.saves);
        store.ensureInitialized();
        int savesBefore = disk.saves;
        store.saveSnapshot(withFile("S-20260902_120000", 1000, "live"));
        Files.writeString(tempDir.resolve("blobs/orphan"), "left over from incomplete GC");
        assertEquals(1, store.collectGarbage());
        assertEquals(0, store.collectGarbage());
        store.deleteSnapshots(List.of());
        assertEquals(savesBefore + 1, disk.saves);
        assertTrue(Files.exists(blobFile("live")));
    }

    private static String hexFor(String label) {
        return io.github.truscdo.foldbackup.core.HashUtil.xxHash128Hex(
                label.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private Path blobFile(String blob) {
        String hash = hexFor(blob);
        return tempDir.resolve("blobs/" + hash.substring(0, 2) + "/" + hash + ".zst");
    }

    private SnapshotManifest withFile(String id, long time, String blob) throws IOException {
        String hash = hexFor(blob);
        String relPath = "blobs/" + hash.substring(0, 2) + "/" + hash + ".zst";
        Path file = tempDir.resolve(relPath);
        Files.createDirectories(file.getParent());
        byte[] content = blob.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(file, content);
        SnapshotManifest manifest = snapshot(id, time);
        manifest.addExtraFile(new FileEntry("level.dat", hash, relPath, content.length, content.length));
        return manifest;
    }

    private static class CountingIndexStore extends IndexStore {
        int saves;

        CountingIndexStore(Path path) {
            super(path);
        }

        @Override
        MetadataIndex commitV2(
                MetadataIndex newHot,
                IndexV2Format.EncodedFrame hotFrame,
                ColdSource coldSource,
                long prevGeneration,
                boolean verifySelfBeforeRename) throws IOException {
            saves++;
            return super.commitV2(newHot, hotFrame, coldSource, prevGeneration, verifySelfBeforeRename);
        }
    }

    /** 验证重建 SnapshotStore 后仍保持最新优先顺序，并可直接取得最新清单。 */
    @Test
    void reloadPreservesNewestFirstOrderAndLatestSnapshot() throws Exception {
        SnapshotStore store = new SnapshotStore(tempDir);

        SnapshotManifest first = snapshot("S-20260902_120000", 1_000L);
        SnapshotManifest second = snapshot("S-20260902_120001", 1_001L);
        SnapshotManifest third = snapshot("S-20260902_120002", 1_002L);

        store.saveSnapshot(first);
        store.saveSnapshot(second);
        store.saveSnapshot(third);

        SnapshotStore reloaded = new SnapshotStore(tempDir);

        assertEquals(List.of(third.getSnapshotId(), second.getSnapshotId(), first.getSnapshotId()),
                reloaded.listSnapshots());
        assertEquals(third.getSnapshotId(), reloaded.loadAllSnapshots().get(0).getSnapshotId());
        assertEquals(third.getSnapshotId(), reloaded.loadLatestSnapshot().getSnapshotId());
    }

    @Test
    void epochIsUniqueAndUserIdResolvesWithoutParsingItsText() throws Exception {
        SnapshotStore store = new SnapshotStore(tempDir);
        SnapshotManifest first = snapshot("S-20260902_120000", 1_788_351_200L);
        store.saveSnapshot(first);

        assertEquals(2, Files.readAllBytes(tempDir.resolve("index.db"))[4] & 0xff,
                "index.db v2 format uses version 2");
        assertEquals(first.getEpochSeconds(), store.resolveEpoch(first.getSnapshotId()));
        assertEquals(first.getEpochSeconds(), new SnapshotStore(tempDir).resolveEpoch(first.getSnapshotId()));
        String localEpochZeroId = "S-" + DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)
                .format(Instant.EPOCH.atZone(ZoneId.systemDefault()));
        assertEquals(localEpochZeroId, SnapshotStore.generateSnapshotId(0));
        assertThrows(IOException.class, () -> store.resolveEpoch(localEpochZeroId));
        assertThrows(IOException.class, () -> store.saveSnapshot(snapshot("S-20260902_120001", 1_788_351_200L)));
        assertEquals(first.getSnapshotId(), store.requireSnapshot(first.getSnapshotId()).getSnapshotId());
        assertThrows(SnapshotStore.MissingSnapshotManifestException.class,
                () -> store.requireSnapshot(999_999L, "S-missing"));
    }

    @Test
    void summaryRejectsNegativeEntrySizesAndOverflow() {
        RegionEntry negativeRegion = new RegionEntry("region/r.0.0.mca", "a".repeat(32), "blobs/r", -1L, 100L);
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotManifest.Summary.summarize(List.of(negativeRegion), List.of()));

        FileEntry negativeFile = new FileEntry("level.dat", "a".repeat(32), "blobs/f", 10L, -5L);
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotManifest.Summary.summarize(List.of(), List.of(negativeFile)));

        RegionEntry huge1 = new RegionEntry("region/r.0.0.mca", "a".repeat(32), "blobs/r1", Long.MAX_VALUE, 100L);
        FileEntry huge2 = new FileEntry("level.dat", "a".repeat(32), "blobs/f1", 1L, 100L);
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotManifest.Summary.summarize(List.of(huge1), List.of(huge2)));
    }

    @Test
    void setPinnedPersistsIdempotentlyAndProtectsAgainstManualDelete() throws Exception {
        CountingIndexStore disk = new CountingIndexStore(tempDir.resolve("index.db"));
        SnapshotStore store = new SnapshotStore(tempDir, disk);
        store.ensureInitialized();
        SnapshotManifest manifest = withFile("S-20260902_120000", 1_000L, "keep");
        manifest.setExtraTags(List.of("manual", "milestone"));
        store.saveSnapshot(manifest);
        int savesAfterCreate = disk.saves;

        assertTrue(store.setPinned(1_000L, true));
        assertEquals(savesAfterCreate + 1, disk.saves);
        assertFalse(store.setPinned(1_000L, true), "Idempotent pin must skip redundant disk save");
        assertEquals(savesAfterCreate + 1, disk.saves);

        SnapshotStore reloaded = new SnapshotStore(tempDir);
        SnapshotManifest reloadedManifest = reloaded.loadSnapshot(1_000L);
        assertNotNull(reloadedManifest);
        assertTrue(reloadedManifest.isPinned());
        assertEquals(List.of("manual", "milestone"), reloadedManifest.getExtraTags());

        IOException deleteError = assertThrows(IOException.class, () -> store.deleteSnapshot(1_000L));
        assertInstanceOf(SnapshotStore.SnapshotPinnedException.class, deleteError);
        assertTrue(deleteError.getMessage().contains("unpin"));
        assertTrue(Files.exists(blobFile("keep")));

        assertTrue(store.setPinned(1_000L, false));
        assertEquals(savesAfterCreate + 2, disk.saves);
        assertFalse(store.setPinned(1_000L, false), "Idempotent unpin must skip redundant disk save");
        assertEquals(savesAfterCreate + 2, disk.saves);

        SnapshotManifest unpinnedReloaded = new SnapshotStore(tempDir).loadSnapshot(1_000L);
        assertFalse(unpinnedReloaded.isPinned());
        assertEquals(List.of("manual", "milestone"), unpinnedReloaded.getExtraTags());

        SnapshotManifest badExtraTag = snapshot("S-20260902_120001", 2_000L);
        badExtraTag.setExtraTags(List.of(SnapshotManifest.PINNED_TAG));
        assertThrows(IOException.class, () -> store.saveSnapshot(badExtraTag));

        var gc = store.deleteSnapshot(1_000L);
        assertTrue(gc.isClean());
        assertFalse(Files.exists(blobFile("keep")));
        assertTrue(new SnapshotStore(tempDir).listSnapshots().isEmpty());
    }

    @Test
    void deleteSnapshotsWithPinnedMemberRejectsEntireBatchWithoutPartialDeletion() throws Exception {
        CountingIndexStore disk = new CountingIndexStore(tempDir.resolve("index.db"));
        SnapshotStore store = new SnapshotStore(tempDir, disk);
        store.ensureInitialized();

        String h1 = hexFor("u1");
        String p1 = "blobs/" + h1.substring(0, 2) + "/" + h1 + ".zst";
        Files.createDirectories(tempDir.resolve(p1).getParent());
        Files.writeString(tempDir.resolve(p1), "u1");

        String hs = hexFor("sh");
        String ps = "blobs/" + hs.substring(0, 2) + "/" + hs + ".zst";
        Files.createDirectories(tempDir.resolve(ps).getParent());
        Files.writeString(tempDir.resolve(ps), "sh");

        SnapshotManifest s1 = snapshot("S-20260902_100000", 1_000L);
        s1.addExtraFile(new FileEntry("u1.dat", h1, p1, 2, 2));
        s1.addExtraFile(new FileEntry("sh.dat", hs, ps, 2, 2));
        store.saveSnapshot(s1);

        String h2 = hexFor("u2");
        String p2 = "blobs/" + h2.substring(0, 2) + "/" + h2 + ".zst";
        Files.createDirectories(tempDir.resolve(p2).getParent());
        Files.writeString(tempDir.resolve(p2), "u2");
        SnapshotManifest s2 = snapshot("S-20260902_110000", 2_000L);
        s2.addExtraFile(new FileEntry("u2.dat", h2, p2, 2, 2));
        s2.addExtraFile(new FileEntry("sh.dat", hs, ps, 2, 2));
        store.saveSnapshot(s2);

        String h3 = hexFor("u3");
        String p3 = "blobs/" + h3.substring(0, 2) + "/" + h3 + ".zst";
        Files.createDirectories(tempDir.resolve(p3).getParent());
        Files.writeString(tempDir.resolve(p3), "u3");
        SnapshotManifest s3 = snapshot("S-20260902_120000", 3_000L);
        s3.addExtraFile(new FileEntry("u3.dat", h3, p3, 2, 2));
        store.saveSnapshot(s3);
        assertTrue(store.setPinned(2_000L, true));
        int savesBeforeDelete = disk.saves;

        // Place unpinned epochs before and after the pinned epoch to verify atomic pre-check
        SnapshotStore.SnapshotPinnedException error = assertThrows(
                SnapshotStore.SnapshotPinnedException.class,
                () -> store.deleteSnapshots(List.of(1_000L, 2_000L, 3_000L)));
        assertEquals("S-20260902_110000", error.snapshotId());
        assertEquals(savesBeforeDelete, disk.saves, "Rejected batch delete must not write index");

        SnapshotStore reloaded = new SnapshotStore(tempDir);
        assertEquals(List.of("S-20260902_120000", "S-20260902_110000", "S-20260902_100000"),
                reloaded.listSnapshots());
        assertTrue(Files.exists(tempDir.resolve(p1)));
        assertTrue(Files.exists(tempDir.resolve(p2)));
        assertTrue(Files.exists(tempDir.resolve(p3)));
        assertTrue(Files.exists(tempDir.resolve(ps)));

        // Unpin then batch-delete s1 + s2: shared blob sh is reclaimed while s3/u3 stay intact
        assertTrue(store.setPinned(2_000L, false));
        var gc = store.deleteSnapshots(List.of(1_000L, 2_000L));
        assertTrue(gc.isClean());
        assertFalse(Files.exists(tempDir.resolve(p1)));
        assertFalse(Files.exists(tempDir.resolve(p2)));
        assertFalse(Files.exists(tempDir.resolve(ps)));
        assertTrue(Files.exists(tempDir.resolve(p3)));
        assertEquals(List.of("S-20260902_120000"), new SnapshotStore(tempDir).listSnapshots());
    }

    /** 创建用于测试的最小快照清单。 */
    private static SnapshotManifest snapshot(String id, long time) {
        return new SnapshotManifest(id, time, "world");
    }
}
