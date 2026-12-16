package io.github.truscdo.foldbackup.core.archive;

import io.github.truscdo.foldbackup.core.HashUtil;
import io.github.truscdo.foldbackup.core.format.ChunkData;
import io.github.truscdo.foldbackup.core.format.LrhTestSupport;
import io.github.truscdo.foldbackup.core.format.LrhdTestSupport;
import io.github.truscdo.foldbackup.core.format.Region;
import io.github.truscdo.foldbackup.core.format.RegionStream;
import io.github.truscdo.foldbackup.core.format.ZstdStream;
import io.github.truscdo.foldbackup.core.store.BlobStore;
import io.github.truscdo.foldbackup.core.store.RegionEntry;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import io.github.truscdo.foldbackup.core.store.SourceMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Import-path behaviour that the baseline refactor introduced. */
class ArchiveImporterTest {
    @TempDir
    Path temp;
    private static final String BASE = "S-20260101_100000", TARGET = "S-20260101_110000";
    private static final long BASE_EPOCH = 1_000L, TARGET_EPOCH = 2_000L;

    // ── fixtures ──

    /**
     * full: region/r.0.0.mca with chunk 0 = {1}; diff: the same Region with chunk 0
     * = {2}.
     */
    private Path diffArchive() throws IOException {
        Path archive = Files.createDirectory(temp.resolve("archive"));
        Region baseRegion = region(new byte[] { 1 });
        String baseHash = hash(baseRegion);
        var base = new ArchiveSnapshot();
        base.type = "full";
        base.sourceSnapshotId = BASE;
        base.epoch = BASE_EPOCH;
        base.world = "world";
        base.regionCount = 1;
        base.regions.add(new ArchiveSnapshot.RegionInfo("region/r.0.0.mca", 8192, baseHash, SourceMetadata.empty()));
        writeArchive(archive.resolve(ArchiveCreator.fullTarName(BASE)), ArchiveSnapshotCodec.encode(base),
                Map.of(ArchiveCreator.regionObjectPath(baseHash),
                        LrhTestSupport.writeRegionLinearBytes(baseRegion, 3)));

        Region targetRegion = region(new byte[] { 2 });
        var target = new ArchiveSnapshot();
        target.type = "diff";
        target.sourceSnapshotId = TARGET;
        target.epoch = TARGET_EPOCH;
        target.baseEpoch = BASE_EPOCH;
        target.world = "world";
        target.regionCount = 1;
        target.regions.add(new ArchiveSnapshot.RegionInfo("region/r.0.0.mca", 8192, hash(targetRegion),
                SourceMetadata.empty()));
        writeArchive(archive.resolve(ArchiveCreator.diffTarName(BASE, TARGET)), ArchiveSnapshotCodec.encode(target),
                Map.of("region/diff.lrhd", LrhdTestSupport.write(3, List.of(
                        new LrhdTestSupport.ChunkEntry(0, 0, 0, 0, 20, new byte[] { 2 })))));
        return archive;
    }

    private static Region region(byte[] chunk) {
        var region = new Region(0, 0, 0);
        if (chunk != null)
            region.setChunk(0, new ChunkData(chunk, 0, 0));
        return region;
    }

    private static String hash(Region region) throws IOException {
        return HashUtil.bytesToHex(RegionStream.inspect(RegionStream.of(region)).hash());
    }

    private static void writeArchive(Path tar, byte[] snapshot, Map<String, byte[]> entries) throws IOException {
        try (var writer = new TarWriter(Files.newOutputStream(tar))) {
            writer.putEntry("snapshot.bin", snapshot);
            for (var entry : entries.entrySet())
                writer.putEntry(entry.getKey(), entry.getValue());
        }
    }

    private static void rewriteSnapshot(Path tar, Consumer<ArchiveSnapshot> edit) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (var reader = new TarReader(Files.newInputStream(tar))) {
            TarReader.Entry entry;
            while ((entry = reader.nextEntry()) != null)
                entries.put(entry.name, reader.readEntryData());
        }
        ArchiveSnapshot meta = ArchiveSnapshotCodec.decode(entries.get("snapshot.bin"));
        edit.accept(meta);
        entries.put("snapshot.bin", ArchiveSnapshotCodec.encode(meta));
        try (var writer = new TarWriter(Files.newOutputStream(tar))) {
            for (var entry : entries.entrySet())
                writer.putEntry(entry.getKey(), entry.getValue());
        }
    }

    private static long blobs(Path store, String extension) throws IOException {
        try (var files = Files.walk(store.resolve("blobs"))) {
            return files.filter(path -> path.toString().endsWith(extension)).count();
        }
    }

    // ── tests ──

    @Test
    void diffImportsFromOnlineBaselineAfterFullArchiveIsGone() throws Exception {
        Path archive = diffArchive(), store = temp.resolve("store");
        assertEquals(2, new ArchiveImporter(archive, store, 4).importAll());

        // The diff snapshot (and the blob only it referenced) is dropped; the full tar
        // is
        // removed from the archive library. Only the online baseline remains.
        new SnapshotStore(store).deleteSnapshot(TARGET_EPOCH);
        Files.delete(archive.resolve(ArchiveCreator.fullTarName(BASE)));

        assertEquals(1, new ArchiveImporter(archive, store, 4).importAll(), "diff imports from the snapshot baseline");
        SnapshotManifest manifest = new SnapshotStore(store).loadSnapshot(TARGET_EPOCH);
        assertNotNull(manifest);
        assertEquals(1, manifest.getRegions().size());
        var blobs = new BlobStore(store, 6);
        RegionEntry region = manifest.getRegions().get(0);
        assertTrue(blobs.existsPath(region.getBlobPath()), "merged Region was rebuilt from baseline + LRHD");
    }

    @Test
    void identicalArchivesAreSkippedAndTagsNeverDecideConflicts() throws Exception {
        Path archive = diffArchive(), store = temp.resolve("store");
        assertEquals(2, new ArchiveImporter(archive, store, 4).importAll());
        assertEquals(0, new ArchiveImporter(archive, store, 4).importAll(), "identical snapshots are skipped");

        // The archive now declares tags while the online snapshot has none: still
        // identical.
        rewriteSnapshot(archive.resolve(ArchiveCreator.fullTarName(BASE)),
                meta -> meta.tags = List.of("keep-me"));
        assertEquals(0, new ArchiveImporter(archive, store, 4).importAll(), "tags do not make a conflict");
        SnapshotManifest existing = new SnapshotStore(store).loadSnapshot(BASE_EPOCH);
        assertTrue(existing.getExtraTags() == null || existing.getExtraTags().isEmpty(),
                "skipping does not rewrite tags");
    }

    @Test
    void duplicateFullArchivesWithIdenticalMetadataAreDeduplicated() throws Exception {
        Path archive = diffArchive();
        Files.copy(archive.resolve(ArchiveCreator.fullTarName(BASE)), archive.resolve("copy-full.tar"));
        assertEquals(2, new ArchiveImporter(archive, temp.resolve("store"), 4).importAll(),
                "one full + one diff; the duplicate full is ignored");
    }

    @Test
    void duplicateFullArchivesWithDifferentMetadataAreRejected() throws Exception {
        Path archive = diffArchive(), store = temp.resolve("store");
        Path copy = archive.resolve("copy-full.tar");
        Files.copy(archive.resolve(ArchiveCreator.fullTarName(BASE)), copy);
        rewriteSnapshot(copy, meta -> meta.world = "other-world");
        var failure = assertThrows(IOException.class,
                () -> new ArchiveImporter(archive, store, 4).importAll());
        String msg = failure.getMessage();
        assertTrue(msg.contains("0 snapshot(s) imported"), msg);
        assertTrue(msg.contains(ArchiveCreator.fullTarName(BASE)), msg);
        assertTrue(msg.contains("copy-full.tar"), msg);
        assertTrue(msg.contains(ArchiveCreator.diffTarName(BASE, TARGET)), msg);
        SnapshotStore snapshots = new SnapshotStore(store);
        assertNull(snapshots.loadSnapshot(BASE_EPOCH), "conflicting full epoch must not be imported");
        assertNull(snapshots.loadSnapshot(TARGET_EPOCH), "diff depending on conflicting epoch must not be imported");
    }

    @Test
    void conflictingFullEpochListsAllFilesSkipsDependentDiffAndImportsOtherEpochs() throws Exception {
        Path archive = diffArchive(), store = temp.resolve("store");
        Path baseFull = archive.resolve(ArchiveCreator.fullTarName(BASE));
        Files.copy(baseFull, archive.resolve("a-identical-full.tar"));
        Path conflicting = archive.resolve("z-conflicting-full.tar");
        Files.copy(baseFull, conflicting);
        rewriteSnapshot(conflicting, meta -> meta.world = "other-world");

        // An independent clean epoch in the same archive root must still import.
        long otherEpoch = 3_000L;
        String otherId = SnapshotStore.generateSnapshotId(otherEpoch);
        Region otherRegion = region(new byte[] { 3 });
        String otherHash = hash(otherRegion);
        var otherMeta = new ArchiveSnapshot();
        otherMeta.type = "full";
        otherMeta.sourceSnapshotId = otherId;
        otherMeta.epoch = otherEpoch;
        otherMeta.world = "world";
        otherMeta.regionCount = 1;
        otherMeta.regions
                .add(new ArchiveSnapshot.RegionInfo("region/r.0.0.mca", 8192, otherHash, SourceMetadata.empty()));
        writeArchive(archive.resolve(ArchiveCreator.fullTarName(otherId)), ArchiveSnapshotCodec.encode(otherMeta),
                Map.of(ArchiveCreator.regionObjectPath(otherHash),
                        LrhTestSupport.writeRegionLinearBytes(otherRegion, 3)));

        var failure = assertThrows(IOException.class,
                () -> new ArchiveImporter(archive, store, 4).importAll());
        String msg = failure.getMessage();
        assertTrue(msg.contains("1 snapshot(s) imported"), msg);
        assertTrue(msg.contains("a-identical-full.tar"), msg);
        assertTrue(msg.contains(ArchiveCreator.fullTarName(BASE)), msg);
        assertTrue(msg.contains("z-conflicting-full.tar"), msg);
        assertTrue(msg.contains(ArchiveCreator.diffTarName(BASE, TARGET)), msg);

        SnapshotStore snapshots = new SnapshotStore(store);
        assertNull(snapshots.loadSnapshot(BASE_EPOCH), "conflicting epoch must be omitted");
        assertNull(snapshots.loadSnapshot(TARGET_EPOCH), "dependent diff must be omitted");
        assertNotNull(snapshots.loadSnapshot(otherEpoch), "unrelated clean epoch still imports");
    }

    @Test
    void importedSnapshotsSummarizeTotalsAndZeroDeltaStatsAcrossPersistence() throws Exception {
        Path archive = diffArchive(), store = temp.resolve("store");
        assertEquals(2, new ArchiveImporter(archive, store, 4).importAll());
        SnapshotStore reloaded = new SnapshotStore(store);
        for (long epoch : List.of(BASE_EPOCH, TARGET_EPOCH)) {
            SnapshotManifest.Summary summary = reloaded.loadSnapshot(epoch).getSummary();
            assertNotNull(summary);
            assertEquals(1, summary.getRegionsTotal());
            assertEquals(0, summary.getExtraFilesTotal());
            assertTrue(summary.getTotalCompressedBytes() > 0);
            assertEquals(8192, summary.getTotalUncompressedBytes());
            assertEquals(0, summary.getRegionsChanged());
            assertEquals(0, summary.getExtraFilesChanged());
            assertEquals(0L, summary.getNewBlobBytes());
        }
    }

    @Test
    void diffWithoutFullArchiveAndWithoutBaselineIsRejected() throws Exception {
        Path archive = diffArchive(), store = temp.resolve("store");
        Files.delete(archive.resolve(ArchiveCreator.fullTarName(BASE)));
        var failure = assertThrows(IOException.class, () -> new ArchiveImporter(archive, store, 4).importAll());
        assertTrue(failure.getMessage().contains("baseline snapshot"), failure.getMessage());
        assertNull(new SnapshotStore(store).loadSnapshot(TARGET_EPOCH));
    }

    @Test
    void regionsSharingOneContentIdentityStoreOneBlob() throws Exception {
        Path archive = Files.createDirectory(temp.resolve("archive"));
        Region empty = new Region(0, 0, 0);
        String emptyHash = hash(empty);
        var meta = new ArchiveSnapshot();
        meta.type = "full";
        meta.sourceSnapshotId = BASE;
        meta.epoch = BASE_EPOCH;
        meta.world = "world";
        meta.regionCount = 2;
        meta.regions.add(new ArchiveSnapshot.RegionInfo("region/r.0.0.mca", 0, emptyHash, SourceMetadata.empty()));
        meta.regions.add(new ArchiveSnapshot.RegionInfo("region/r.1.0.mca", 0, emptyHash, SourceMetadata.empty()));
        writeArchive(archive.resolve(ArchiveCreator.fullTarName(BASE)), ArchiveSnapshotCodec.encode(meta),
                Map.of(ArchiveCreator.regionObjectPath(emptyHash),
                        LrhTestSupport.writeRegionLinearBytes(empty, 3)));

        Path store = temp.resolve("store");
        assertEquals(1, new ArchiveImporter(archive, store, 4).importAll());
        SnapshotManifest manifest = new SnapshotStore(store).loadSnapshot(BASE_EPOCH);
        assertEquals(2, manifest.getRegions().size(), "both paths are recorded");
        assertEquals(manifest.getRegions().get(0).getBlobPath(), manifest.getRegions().get(1).getBlobPath(),
                "both paths share the content-addressed blob");
        assertEquals(1, blobs(store, ".lrh"), "parallel imports of one identity store a single blob");
    }

    @Test
    void conflictingSnapshotIsReportedInsteadOfOverwritten() throws Exception {
        Path archive = diffArchive(), store = temp.resolve("store");
        assertEquals(2, new ArchiveImporter(archive, store, 4).importAll());
        rewriteSnapshot(archive.resolve(ArchiveCreator.fullTarName(BASE)), meta -> meta.world = "other-world");
        var failure = assertThrows(IOException.class, () -> new ArchiveImporter(archive, store, 4).importAll());
        assertTrue(failure.getMessage().contains("already exists with different content"), failure.getMessage());
        assertEquals("world", new SnapshotStore(store).loadSnapshot(BASE_EPOCH).getWorldName(),
                "the existing snapshot is untouched");
    }

    @Test
    void corruptedSnapshotBinIsCollectedAsErrorWhileValidArchivesStillImport() throws Exception {
        Path archive = diffArchive(), store = temp.resolve("store");
        writeArchive(archive.resolve("corrupted.tar"), new byte[] { 1, 2, 3, 4 }, Map.of());
        var failure = assertThrows(IOException.class, () -> new ArchiveImporter(archive, store, 4).importAll());
        String msg = failure.getMessage();
        assertTrue(msg.contains("2 snapshot(s) imported"), msg);
        assertTrue(msg.contains("corrupted.tar:"), msg);
        SnapshotStore snapshots = new SnapshotStore(store);
        assertNotNull(snapshots.loadSnapshot(BASE_EPOCH));
        assertNotNull(snapshots.loadSnapshot(TARGET_EPOCH));
    }

    @Test
    void pinnedTagIsStrippedOnArchiveExportAndImport() throws Exception {
        Path sourceStore = temp.resolve("source-store");
        Path archiveDir = Files.createDirectory(temp.resolve("pinned-archive"));
        var store = new SnapshotStore(sourceStore);
        store.ensureInitialized();
        var blobs = new BlobStore(sourceStore, 6);
        Region region = region(new byte[] { 7 });
        String regionHash = hash(region);
        byte[] lrhBytes = LrhTestSupport.writeRegionLinearBytes(region, 3);
        String blobPath;
        try (var session = blobs.newWriteSession()) {
            session.output().write(lrhBytes);
            blobPath = session.commit(regionHash, "lrh").path();
        }

        SnapshotManifest manifest = new SnapshotManifest(BASE, BASE_EPOCH, "world");
        manifest.setPinned(true);
        manifest.setExtraTags(List.of("milestone"));
        manifest.addRegion(new RegionEntry("region/r.0.0.mca", regionHash, blobPath, lrhBytes.length, 8192));
        store.saveSnapshot(manifest);
        assertTrue(store.loadSnapshot(BASE_EPOCH).isPinned());

        Path fullTar = new ArchiveCreator(store, blobs, 3).createFull(BASE_EPOCH, archiveDir, false, 1);

        // Verify exported archive metadata stripped PINNED_TAG while preserving other
        // tags.
        try (var reader = new TarReader(Files.newInputStream(fullTar))) {
            TarReader.Entry entry = reader.nextEntry();
            assertNotNull(entry);
            assertEquals("snapshot.bin", entry.name);
            ArchiveSnapshot exportedMeta = ArchiveSnapshotCodec.decode(reader.readEntryData());
            assertFalse(exportedMeta.tags.contains(SnapshotManifest.PINNED_TAG));
            assertTrue(exportedMeta.tags.contains("milestone"));
        }

        // Also inject PINNED_TAG directly into the archive to verify importer-side
        // stripping.
        rewriteSnapshot(fullTar, meta -> meta.tags = List.of("milestone", SnapshotManifest.PINNED_TAG));

        Path importedStore = temp.resolve("imported-store");
        assertEquals(1, new ArchiveImporter(archiveDir, importedStore, 1).importAll());
        SnapshotManifest imported = new SnapshotStore(importedStore).loadSnapshot(BASE_EPOCH);
        assertNotNull(imported);
        assertFalse(imported.isPinned(), "Imported snapshot must not inherit pinned tag");
        assertEquals(List.of("milestone"), imported.getExtraTags());
    }

    @Test
    void idempotentReimportSucceedsForSameHashDifferentSizeRegionsAndStillRejectsRealConflicts() throws Exception {
        Path archive = Files.createDirectory(temp.resolve("reimport-archive"));
        Path store = temp.resolve("reimport-store");

        Region empty = new Region(0, 0, 0);
        String emptyHash = hash(empty);
        byte[] fileBytes = "hello".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream compressedFile = new ByteArrayOutputStream();
        String fileHash = ZstdStream.write(new ByteArrayInputStream(fileBytes), compressedFile, 3).hash();

        SourceMetadata src0 = new SourceMetadata(List.of(
                new SourceMetadata.SourceFile("entities/r.0.0.mca", 8192L, 100L, "k0")));
        SourceMetadata src1 = new SourceMetadata(List.of(
                new SourceMetadata.SourceFile("entities/r.0.1.mca", 40960L, 200L, "k1")));
        SourceMetadata srcFile = new SourceMetadata(List.of(
                new SourceMetadata.SourceFile("level.dat", fileBytes.length, 300L, "kf")));

        var base = new ArchiveSnapshot();
        base.type = "full";
        base.sourceSnapshotId = BASE;
        base.epoch = BASE_EPOCH;
        base.world = "world";
        base.regionCount = 2;
        base.regions.add(new ArchiveSnapshot.RegionInfo("entities/r.0.0.mca", 8192L, emptyHash, src0));
        base.regions.add(new ArchiveSnapshot.RegionInfo("entities/r.0.1.mca", 40960L, emptyHash, src1));
        base.files.add(new ArchiveSnapshot.FileInfo("level.dat", fileBytes.length, fileHash, srcFile));

        Path fullTar = archive.resolve(ArchiveCreator.fullTarName(BASE));
        writeArchive(fullTar, ArchiveSnapshotCodec.encode(base),
                Map.of(
                        ArchiveCreator.regionObjectPath(emptyHash), LrhTestSupport.writeRegionLinearBytes(empty, 3),
                        ArchiveCreator.fileObjectPath(fileHash), compressedFile.toByteArray()));

        assertEquals(1, new ArchiveImporter(archive, store, 4).importAll());
        SnapshotManifest importedBase = new SnapshotStore(store).loadSnapshot(BASE_EPOCH);
        assertNotNull(importedBase);
        assertEquals(8192L, importedBase.getRegions().get(0).getSizeUncompressed());
        assertEquals(8192L, importedBase.getRegions().get(1).getSizeUncompressed());
        assertEquals(src1, importedBase.getRegions().get(1).getSourceMetadata());

        // 追加基于 BASE 的差异归档后再次执行全量导入，BASE 应幂等跳过且 diff 成功导入
        Region changed0 = region(new byte[] { 2 });
        var diff = new ArchiveSnapshot();
        diff.type = "diff";
        diff.sourceSnapshotId = TARGET;
        diff.epoch = TARGET_EPOCH;
        diff.baseEpoch = BASE_EPOCH;
        diff.world = "world";
        diff.regionCount = 2;
        diff.regions.add(new ArchiveSnapshot.RegionInfo("entities/r.0.0.mca", 12288L, hash(changed0), src0));
        diff.regions.add(new ArchiveSnapshot.RegionInfo("entities/r.0.1.mca", 40960L, emptyHash, src1));
        diff.files.add(new ArchiveSnapshot.FileInfo("level.dat", fileBytes.length, fileHash, srcFile));
        writeArchive(archive.resolve(ArchiveCreator.diffTarName(BASE, TARGET)), ArchiveSnapshotCodec.encode(diff),
                Map.of("entities/diff.lrhd", LrhdTestSupport.write(3, List.of(
                        new LrhdTestSupport.ChunkEntry(0, 0, 0, 0, 20, new byte[] { 2 })))));

        assertEquals(1, new ArchiveImporter(archive, store, 4).importAll());
        SnapshotStore reloaded = new SnapshotStore(store);
        assertEquals(2, reloaded.listSnapshots().size());
        assertNotNull(reloaded.loadSnapshot(TARGET_EPOCH));

        // 反向守护 1：篡改 region 的 contentHash 必须触发冲突中止
        byte[] cleanBaseBytes = Files.readAllBytes(fullTar);
        rewriteSnapshot(fullTar, meta -> meta.regions.get(1).contentHash = HashUtil.xxHash128Hex(new byte[] { 9 }));
        IOException hashConflict = assertThrows(IOException.class,
                () -> new ArchiveImporter(archive, store, 4).importAll());
        assertTrue(hashConflict.getMessage().contains("already exists with different content"),
                hashConflict.getMessage());

        // 反向守护 2：篡改 region 的 sourceMetadata 必须触发冲突中止
        Files.write(fullTar, cleanBaseBytes);
        rewriteSnapshot(fullTar, meta -> meta.regions.get(1).sourceMetadata = new SourceMetadata(List.of(
                new SourceMetadata.SourceFile("entities/r.0.1.mca", 40960L, 999L, "k1"))));
        IOException metaConflict = assertThrows(IOException.class,
                () -> new ArchiveImporter(archive, store, 4).importAll());
        assertTrue(metaConflict.getMessage().contains("already exists with different content"),
                metaConflict.getMessage());

        // 反向守护 3：篡改非region文件的 sizeUncompressed 必须触发冲突中止
        Files.write(fullTar, cleanBaseBytes);
        rewriteSnapshot(fullTar, meta -> meta.files.get(0).sizeUncompressed = fileBytes.length + 1L);
        IOException fileSizeConflict = assertThrows(IOException.class,
                () -> new ArchiveImporter(archive, store, 4).importAll());
        assertTrue(fileSizeConflict.getMessage().contains("already exists with different content"),
                fileSizeConflict.getMessage());
    }
}
