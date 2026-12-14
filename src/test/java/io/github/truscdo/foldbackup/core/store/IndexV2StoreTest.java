package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.HashUtil;
import io.github.truscdo.foldbackup.core.archive.ArchiveCreator;
import io.github.truscdo.foldbackup.core.archive.ArchiveImporter;
import io.github.truscdo.foldbackup.core.format.AnvilTestSupport;
import io.github.truscdo.foldbackup.core.format.ChunkData;
import io.github.truscdo.foldbackup.core.format.Region;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class IndexV2StoreTest {

    @TempDir
    Path root;

    private static String hexFor(String label) {
        return HashUtil.xxHash128Hex(label.getBytes(StandardCharsets.UTF_8));
    }

    private static String regionBlobPath(String hex) {
        return "blobs/" + hex.substring(0, 2) + "/" + hex + ".lrh";
    }

    private static String fileBlobPath(String hex) {
        return "blobs/" + hex.substring(0, 2) + "/" + hex + ".zst";
    }

    private void writeDummyBlob(String relPath, int size) throws IOException {
        Path p = root.resolve(relPath);
        Files.createDirectories(p.getParent());
        Files.write(p, new byte[size]);
    }

    private static SourceMetadata regionSource(String mainPath, long mcaSize, long mtime, String mccPath,
            long mccSize) {
        return new SourceMetadata(List.of(
                new SourceMetadata.SourceFile(mainPath, mcaSize, mtime, "key-" + mainPath),
                new SourceMetadata.SourceFile(mccPath, mccSize, mtime + 1, "")));
    }

    @Test
    void envelopeHeaderChecksumAndColdFrameMismatchAreRejected() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        String h1 = hexFor("r1");
        SnapshotManifest s1 = new SnapshotManifest("S-20260910_100000", 1000L, "world");
        s1.addRegion(new RegionEntry("region/r.0.0.mca", h1, regionBlobPath(h1), 100, 8192,
                regionSource("region/r.0.0.mca", 8192, 111L, "region/c.0.0.mcc", 512)));
        store.saveSnapshot(s1);

        SnapshotManifest s2 = new SnapshotManifest("S-20260910_110000", 2000L, "world");
        s2.addRegion(new RegionEntry("region/r.0.0.mca", h1, regionBlobPath(h1), 100, 12288,
                regionSource("region/r.0.0.mca", 12288, 222L, "region/c.0.0.mcc", 1024)));
        store.saveSnapshot(s2);

        byte[] fileA = Files.readAllBytes(root.resolve("index.db"));
        ByteBuffer hdrA = ByteBuffer.wrap(fileA).order(ByteOrder.BIG_ENDIAN);
        assertEquals('M', fileA[0]);
        assertEquals('C', fileA[1]);
        assertEquals('B', fileA[2]);
        assertEquals('I', fileA[3]);
        assertEquals(2, fileA[4] & 0xff);
        assertEquals(2L, hdrA.getLong(6)); // generation 2
        long hotCompA = hdrA.getLong(38);
        long coldCompA = hdrA.getLong(54);
        assertEquals(fileA.length, hotCompA + coldCompA + 86L);

        // 在另一快照上写入 generation 3 得到 fileB
        SnapshotManifest s3 = new SnapshotManifest("S-20260910_120000", 3000L, "world");
        s3.addRegion(new RegionEntry("region/r.0.0.mca", h1, regionBlobPath(h1), 100, 8192));
        store.saveSnapshot(s3);
        byte[] fileB = Files.readAllBytes(root.resolve("index.db"));
        ByteBuffer hdrB = ByteBuffer.wrap(fileB).order(ByteOrder.BIG_ENDIAN);
        long hotCompB = hdrB.getLong(38);

        // 将 fileA 的冷帧 + 冷校验和拼接到 fileB 的头 + 热帧后，并同步重算头校验和与热帧校验和，
        // 仅保留冷帧与原头错配，验证加载热帧虽成功但读取冷帧及 verifyIndex 必检出错配
        byte[] spliced = new byte[(int) (70 + hotCompB + 8 + coldCompA + 8)];
        System.arraycopy(fileB, 0, spliced, 0, (int) (70 + hotCompB + 8));
        System.arraycopy(fileA, (int) (70 + hotCompA + 8), spliced, (int) (70 + hotCompB + 8), (int) (coldCompA + 8));
        ByteBuffer.wrap(spliced).order(ByteOrder.BIG_ENDIAN).putLong(46, hdrA.getLong(46));
        ByteBuffer.wrap(spliced).order(ByteOrder.BIG_ENDIAN).putLong(54, coldCompA);
        ByteBuffer.wrap(spliced).order(ByteOrder.BIG_ENDIAN).putLong(62, IndexV2Format.xxh3_64(spliced, 0, 62));
        byte[] splicedHeader70 = Arrays.copyOf(spliced, 70);
        byte[] splicedHotPayload = Arrays.copyOfRange(spliced, 70, (int) (70 + hotCompB));
        ByteBuffer.wrap(spliced).order(ByteOrder.BIG_ENDIAN)
                .putLong((int) (70 + hotCompB), IndexV2Format.frameChecksum(splicedHeader70, splicedHotPayload));

        Files.write(root.resolve("index.db"), spliced);
        SnapshotStore reloaded = new SnapshotStore(root);
        assertThrows(IOException.class, () -> reloaded.loadSnapshot(1000L));
        assertThrows(IOException.class, reloaded::verifyIndex);
    }

    @Test
    void headerCacheHitsWithinSameStoreAndInvalidatesOnExternalCommit() throws Exception {
        IndexStore indexStore = new IndexStore(root.resolve("index.db"));
        SnapshotStore store = new SnapshotStore(root, indexStore);
        store.saveSnapshot(new SnapshotManifest("S-20260910_100000", 1000L, "world"));

        MetadataIndex first = indexStore.load();
        MetadataIndex second = indexStore.load();
        assertSame(first, second, "Same IndexStore instance must reuse frozen MetadataIndex on header hit");

        // 外部 SnapshotStore 实例更新仓库
        SnapshotStore external = new SnapshotStore(root);
        external.saveSnapshot(new SnapshotManifest("S-20260910_110000", 2000L, "world"));

        MetadataIndex reloaded = indexStore.load();
        assertNotSame(first, reloaded);
        assertEquals(2, reloaded.snapshotCount());

        // 缓存已命中时仅篡改磁盘冷帧，verifyIndex() 必须绕过缓存检出损坏
        try (var ignored = store.beginWrite()) {
            assertEquals(2, store.listSnapshotHeaders().size());
        }
        byte[] bytes = Files.readAllBytes(root.resolve("index.db"));
        long hotComp = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).getLong(38);
        int coldOffset = (int) (70 + hotComp + 8);
        bytes[coldOffset] ^= 0x01;
        Files.write(root.resolve("index.db"), bytes);

        assertEquals(2, store.listSnapshotHeaders().size()); // 热头不受影响
        assertThrows(IOException.class, store::verifyIndex);
    }

    @Test
    void missingIndexProtectionAndUnifiedPlaceholderCoverBackupAndImport() throws Exception {
        // 1. 仅存在 .wip 或空 blobs/ 时允许初始化
        Path blobsDir = root.resolve("blobs");
        Files.createDirectories(blobsDir.resolve("aa"));
        Files.writeString(blobsDir.resolve("aa/partial.wip"), "wip");
        SnapshotStore okStore = new SnapshotStore(root);
        assertEquals(0, okStore.listSnapshots().size());

        // 2. index.db 不存在而 blobs/ 存在常规有效副本时硬拦截
        String h = hexFor("orphan");
        writeDummyBlob(fileBlobPath(h), 16);
        assertThrows(IOException.class, () -> new SnapshotStore(root));
        assertThrows(IOException.class, okStore::collectGarbage);
        assertTrue(Files.exists(root.resolve(fileBlobPath(h))), "Must never delete blobs when index.db is missing");

        // 3. prepareBackup 与 ArchiveImporter 在写任何副本前先落盘空 v2 占位
        Path repoBackup = Files.createDirectory(root.resolve("repo-backup"));
        SnapshotStore backupStore = new SnapshotStore(repoBackup);
        backupStore.prepareBackup();
        Path backupIndex = repoBackup.resolve("index.db");
        assertTrue(Files.isRegularFile(backupIndex));
        byte[] placeholderBytes = Files.readAllBytes(backupIndex);
        assertEquals(2, placeholderBytes[4] & 0xff);
        assertTrue(placeholderBytes.length < 256);

        // 4. ArchiveImporter 空库导入前也先触发空库占位
        Path world = Files.createDirectory(root.resolve("world"));
        Region r = new Region(0, 0, 100);
        r.setChunk(0, new ChunkData(new byte[] { 1, 2, 3 }, 0, 0));
        AnvilTestSupport.writeRegionAnvil(world.resolve("region/r.0.0.mca"), r, 6);
        Files.writeString(world.resolve("level.dat"), "hello");
        Path sourceRepo = Files.createDirectory(root.resolve("source-repo"));
        SnapshotStore srcStore = new SnapshotStore(sourceRepo);
        srcStore.ensureInitialized();
        BlobStore srcBlobs = new BlobStore(sourceRepo, 6);
        var scan = new io.github.truscdo.foldbackup.core.backup.RegionProcessor(srcBlobs, 6, new MetadataIndex())
                .scanWorld(world, null);
        SnapshotManifest srcSn = new SnapshotManifest("S-20260910_120000", 1200L, "world");
        scan.populateManifest(srcSn);
        srcStore.saveSnapshot(srcSn);
        Path archiveDir = Files.createDirectory(root.resolve("archives"));
        new ArchiveCreator(srcStore, srcBlobs, 6).createFull(1200L, archiveDir, false, 1);

        Path importRepo = Files.createDirectory(root.resolve("import-repo"));
        int imported = new ArchiveImporter(archiveDir, importRepo, 1).importAll();
        assertEquals(1, imported);
        assertTrue(Files.isRegularFile(importRepo.resolve("index.db")));
        assertDoesNotThrow(new SnapshotStore(importRepo)::verifyIndex);
    }

    @Test
    void coldHotLifecyclePreservesSourceMetadataAndDeletesCleanly() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        store.ensureInitialized();
        String rHash = hexFor("same-content-region");
        String fHash = hexFor("level-dat");
        String rPath = regionBlobPath(rHash);
        String fPath = fileBlobPath(fHash);
        writeDummyBlob(rPath, 200);
        writeDummyBlob(fPath, 50);

        // 4 条快照，其中 region/r.0.0.mca 内容哈希相同但未压缩大小在各历史版本中不同
        long[] epochs = { 1000L, 2000L, 3000L, 4000L };
        long[] uncompSizes = { 8192L, 12288L, 16384L, 20480L };
        for (int i = 0; i < 4; i++) {
            SnapshotManifest sn = new SnapshotManifest(SnapshotStore.generateSnapshotId(epochs[i]), epochs[i], "world");
            sn.setMinecraftVersion("1.21.1");
            sn.addRegion(new RegionEntry("region/r.0.0.mca", rHash, rPath, 200, uncompSizes[i],
                    regionSource("region/r.0.0.mca", uncompSizes[i], 100L + i, "region/c.0.0.mcc", 256L + i)));
            sn.addExtraFile(new FileEntry("level.dat", fHash, fPath, 50, 128,
                    SourceMetadata.empty()));
            if (i % 2 == 0) {
                // 在第 0、2 条快照增加额外文件，测试文件增删引发下标错位时的双指针对齐
                String extraHash = hexFor("extra-" + i);
                writeDummyBlob(fileBlobPath(extraHash), 10);
                sn.addExtraFile(new FileEntry("data/extra-" + i + ".dat", extraHash, fileBlobPath(extraHash), 10, 20,
                        new SourceMetadata(List.of(
                                new SourceMetadata.SourceFile("data/extra-" + i + ".dat", 20, 500L + i, "fk-" + i)))));
            }
            sn.setSummary(SnapshotManifest.Summary.summarize(sn.getRegions(), sn.getExtraFiles()));
            store.saveSnapshot(sn);
        }

        SnapshotStore reloaded = new SnapshotStore(root);
        for (int i = 0; i < 4; i++) {
            SnapshotManifest m = reloaded.loadSnapshot(epochs[i]);
            assertNotNull(m);
            assertEquals(20480L, m.getRegions().getFirst().getSizeUncompressed(),
                    "Unified reference uncompressed region size mismatch at epoch " + epochs[i]);
            List<SourceMetadata.SourceFile> sf = m.getRegions().getFirst().getSourceMetadata().files();
            // "region/c.0.0.mcc" 按路径字典序排在 "region/r.0.0.mca" 之前
            assertEquals("region/c.0.0.mcc", sf.get(0).relativePath());
            assertEquals(256L + i, sf.get(0).size());
            assertEquals("region/r.0.0.mca", sf.get(1).relativePath());
            assertEquals(uncompSizes[i], sf.get(1).size());
            assertEquals(100L + i, sf.get(1).modifiedMillis());
        }

        // 1. 删除中间非连续历史快照 (2000L) 和原第 0 条最新快照 (4000L) -> 3000L 晋升为第 0 条，1000L
        // 成为冷帧首条强制全量锚点
        reloaded.deleteSnapshots(List.of(2000L, 4000L));
        SnapshotStore afterDelete = new SnapshotStore(root);
        assertEquals(List.of(SnapshotStore.generateSnapshotId(3000L), SnapshotStore.generateSnapshotId(1000L)),
                afterDelete.listSnapshots());
        assertDoesNotThrow(afterDelete::verifyIndex);

        SnapshotManifest promoted = afterDelete.loadLatestSnapshot();
        assertEquals(20480L, promoted.getRegions().getFirst().getSizeUncompressed());
        assertEquals(16384L, promoted.getRegions().getFirst().getSourceMetadata().files().get(1).size());
        assertEquals(102L, promoted.getRegions().getFirst().getSourceMetadata().files().get(1).modifiedMillis());

        SnapshotManifest survivingHist = afterDelete.loadSnapshot(1000L);
        assertEquals(20480L, survivingHist.getRegions().getFirst().getSizeUncompressed());
        assertEquals(8192L, survivingHist.getRegions().getFirst().getSourceMetadata().files().get(1).size());
        assertEquals(100L, survivingHist.getRegions().getFirst().getSourceMetadata().files().get(1).modifiedMillis());
        assertEquals(2, survivingHist.getExtraFiles().size());

        // 2. 删空全部快照
        afterDelete.deleteSnapshots(List.of(3000L, 1000L));
        SnapshotStore emptyReload = new SnapshotStore(root);
        assertTrue(emptyReload.listSnapshots().isEmpty());
        assertDoesNotThrow(emptyReload::verifyIndex);
    }

    @Test
    void lightweightPinCopiesColdFrameBytesVerbatimWithoutDecompression() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        store.ensureInitialized();
        String h1 = hexFor("pin-f1");
        writeDummyBlob(fileBlobPath(h1), 16);
        for (int i = 0; i < 3; i++) {
            long epoch = 1000L + i;
            SnapshotManifest sn = new SnapshotManifest(SnapshotStore.generateSnapshotId(epoch), epoch, "world");
            sn.addExtraFile(new FileEntry("a.dat", h1, fileBlobPath(h1), 16, 32,
                    new SourceMetadata(List.of(new SourceMetadata.SourceFile("a.dat", 32, 10L + i, "k")))));
            store.saveSnapshot(sn);
        }

        byte[] beforeBytes = Files.readAllBytes(root.resolve("index.db"));
        ByteBuffer beforeHdr = ByteBuffer.wrap(beforeBytes).order(ByteOrder.BIG_ENDIAN);
        int beforeColdOffset = (int) (70 + beforeHdr.getLong(38) + 8);
        int beforeColdLen = (int) beforeHdr.getLong(54);
        byte[] beforeColdSlice = Arrays.copyOfRange(beforeBytes, beforeColdOffset, beforeColdOffset + beforeColdLen);

        assertTrue(store.setPinned(1000L, true));

        byte[] afterBytes = Files.readAllBytes(root.resolve("index.db"));
        ByteBuffer afterHdr = ByteBuffer.wrap(afterBytes).order(ByteOrder.BIG_ENDIAN);
        int afterColdOffset = (int) (70 + afterHdr.getLong(38) + 8);
        int afterColdLen = (int) afterHdr.getLong(54);
        byte[] afterColdSlice = Arrays.copyOfRange(afterBytes, afterColdOffset, afterColdOffset + afterColdLen);

        assertArrayEquals(beforeColdSlice, afterColdSlice, "Lightweight pin must copy cold compressed slice verbatim");
        assertTrue(new SnapshotStore(root).findSnapshotHeader(1000L).pinned());
        assertDoesNotThrow(store::verifyIndex);
        assertEquals(10L, new SnapshotStore(root).loadSnapshot(1000L)
                .getExtraFiles().getFirst().getSourceMetadata().files().getFirst().modifiedMillis());
    }

    @Test
    void v1EmptyAndPopulatedRepositoriesReadCleanlyAndUpgradeAtomicallyToV2() throws Exception {
        // 1. 13 字节空 v1 索引兼容并原子升级
        byte[] emptyV1 = IndexStoreValidationTest.buildV1Bytes(List.of(), List.of());
        assertEquals(13, emptyV1.length);
        Files.write(root.resolve("index.db"), emptyV1);

        SnapshotStore emptyStore = new SnapshotStore(root);
        assertTrue(emptyStore.listSnapshots().isEmpty());
        emptyStore.saveSnapshot(new SnapshotManifest("S-20260910_100000", 1000L, "world"));
        assertEquals(2, Files.readAllBytes(root.resolve("index.db"))[4] & 0xff);
        assertDoesNotThrow(emptyStore::verifyIndex);

        // 2. 含历史与快照保护标签、多 .mcc、异大小 region 的 v1 索引只读兼容与原地升级
        String rHash = hexFor("v1-region");
        String rPath = regionBlobPath(rHash);
        SnapshotManifest sOld = new SnapshotManifest("S-20260910_100000", 1000L, "world");
        sOld.setPinned(true);
        sOld.setExtraTags(List.of("milestone"));
        sOld.addRegion(new RegionEntry("region/r.0.0.mca", rHash, rPath, 100, 8192,
                regionSource("region/r.0.0.mca", 8192, 11L, "region/c.0.0.mcc", 50L)));
        sOld.setSummary(SnapshotManifest.Summary.summarize(sOld.getRegions(), sOld.getExtraFiles()));

        SnapshotManifest sNew = new SnapshotManifest("S-20260910_110000", 2000L, "world");
        sNew.addRegion(new RegionEntry("region/r.0.0.mca", rHash, rPath, 100, 12288,
                regionSource("region/r.0.0.mca", 12288, 22L, "region/c.0.0.mcc", 60L)));
        sNew.setSummary(SnapshotManifest.Summary.summarize(sNew.getRegions(), sNew.getExtraFiles()));

        EntryMetadata mOld = new EntryMetadata(EntryMetadata.Type.REGION, "region/r.0.0.mca", rHash, rPath,
                100, 8192, sOld.getRegions().getFirst().getSourceMetadata());
        EntryMetadata mNew = new EntryMetadata(EntryMetadata.Type.REGION, "region/r.0.0.mca", rHash, rPath,
                100, 12288, sNew.getRegions().getFirst().getSourceMetadata());
        byte[] v1Bytes = IndexStoreValidationTest.buildV1Bytes(List.of(mOld, mNew), List.of(sNew, sOld));
        Files.write(root.resolve("index.db"), v1Bytes);

        SnapshotStore v1Store = new SnapshotStore(root);
        assertTrue(v1Store.findSnapshotHeader(1000L).pinned());
        SnapshotManifest v1Old = v1Store.loadSnapshot(1000L);
        assertTrue(v1Old.isPinned());
        assertEquals(List.of("milestone"), v1Old.getExtraTags());
        SnapshotManifest v1Latest = v1Store.loadLatestSnapshot();
        assertEquals(12288L, v1Old.getRegions().getFirst().getSizeUncompressed());
        assertEquals(12288L, v1Latest.getRegions().getFirst().getSizeUncompressed());
        assertEquals(50L, v1Old.getRegions().getFirst().getSourceMetadata().files().get(0).size());
        assertEquals(8192L, v1Old.getRegions().getFirst().getSourceMetadata().files().get(1).size());
        assertEquals(60L, v1Latest.getRegions().getFirst().getSourceMetadata().files().get(0).size());
        assertEquals(12288L, v1Latest.getRegions().getFirst().getSourceMetadata().files().get(1).size());

        // 通过写入新快照触发 v1 -> v2 原地原子升级（包含自检）
        v1Store.saveSnapshot(new SnapshotManifest("S-20260910_120000", 3000L, "world"));
        assertEquals(2, Files.readAllBytes(root.resolve("index.db"))[4] & 0xff);

        SnapshotStore upgraded = new SnapshotStore(root);
        assertDoesNotThrow(upgraded::verifyIndex);
        assertTrue(upgraded.findSnapshotHeader(1000L).pinned());
        SnapshotManifest upgradedOld = upgraded.loadSnapshot(1000L);
        assertTrue(upgradedOld.isPinned());
        assertEquals(List.of("milestone"), upgradedOld.getExtraTags());
        SnapshotManifest upgradedMid = upgraded.loadSnapshot(2000L);
        assertEquals(12288L, upgradedOld.getRegions().getFirst().getSizeUncompressed());
        assertEquals(12288L, upgradedMid.getRegions().getFirst().getSizeUncompressed());
        assertEquals(50L, upgradedOld.getRegions().getFirst().getSourceMetadata().files().get(0).size());
        assertEquals(8192L, upgradedOld.getRegions().getFirst().getSourceMetadata().files().get(1).size());
        assertEquals(60L, upgradedMid.getRegions().getFirst().getSourceMetadata().files().get(0).size());
        assertEquals(12288L, upgradedMid.getRegions().getFirst().getSourceMetadata().files().get(1).size());
    }

    @Test
    void singleSnapshotMultipleRegionsSameHashDifferentSizesLifecycle() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        store.ensureInitialized();
        String emptyHash = hexFor("empty-region");
        String blobPath = regionBlobPath(emptyHash);
        writeDummyBlob(blobPath, 128);

        SnapshotManifest s0 = new SnapshotManifest("S-20260910_100000", 1000L, "world");
        s0.addRegion(new RegionEntry("entities/r.0.0.mca", emptyHash, blobPath, 128, 8192L,
                new SourceMetadata(List.of(
                        new SourceMetadata.SourceFile("entities/r.0.0.mca", 8192L, 10L, "k0")))));
        s0.addRegion(new RegionEntry("entities/r.0.1.mca", emptyHash, blobPath, 128, 40960L,
                new SourceMetadata(List.of(
                        new SourceMetadata.SourceFile("entities/r.0.1.mca", 40960L, 20L, "k1")))));
        s0.setSummary(SnapshotManifest.Summary.summarize(s0.getRegions(), s0.getExtraFiles()));
        store.saveSnapshot(s0);
        assertDoesNotThrow(store::verifyIndex);

        SnapshotManifest loaded0 = new SnapshotStore(root).loadLatestSnapshot();
        assertEquals(2, loaded0.getRegions().size());
        assertEquals(8192L, loaded0.getRegions().get(0).getSourceMetadata().files().getFirst().size());
        assertEquals(40960L, loaded0.getRegions().get(1).getSourceMetadata().files().getFirst().size());

        // 新增更新快照使 1000L 下沉为历史快照 (s == 1)
        SnapshotManifest s1 = new SnapshotManifest("S-20260910_110000", 2000L, "world");
        s1.addRegion(new RegionEntry("entities/r.0.0.mca", emptyHash, blobPath, 128, 8192L,
                new SourceMetadata(List.of(
                        new SourceMetadata.SourceFile("entities/r.0.0.mca", 8192L, 30L, "k0")))));
        s1.setSummary(SnapshotManifest.Summary.summarize(s1.getRegions(), s1.getExtraFiles()));
        store.saveSnapshot(s1);
        assertDoesNotThrow(store::verifyIndex);

        SnapshotManifest hist1000 = new SnapshotStore(root).loadSnapshot(1000L);
        assertEquals(8192L, hist1000.getRegions().get(0).getSourceMetadata().files().getFirst().size());
        assertEquals(40960L, hist1000.getRegions().get(1).getSourceMetadata().files().getFirst().size());

        // 删除 2000L 使 1000L 重新晋升回最新快照 (s == 0)
        store.deleteSnapshot(2000L);
        assertDoesNotThrow(store::verifyIndex);
        SnapshotManifest repromoted = new SnapshotStore(root).loadLatestSnapshot();
        assertEquals(1000L, repromoted.getEpochSeconds());
        assertEquals(8192L, repromoted.getRegions().get(0).getSourceMetadata().files().getFirst().size());
        assertEquals(40960L, repromoted.getRegions().get(1).getSourceMetadata().files().getFirst().size());
    }
}
