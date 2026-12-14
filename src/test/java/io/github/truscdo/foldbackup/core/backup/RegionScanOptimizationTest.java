package io.github.truscdo.foldbackup.core.backup;

import io.github.truscdo.foldbackup.core.HashUtil;
import io.github.truscdo.foldbackup.core.format.AnvilFormat;
import io.github.truscdo.foldbackup.core.format.AnvilTestSupport;
import io.github.truscdo.foldbackup.core.format.ChunkData;
import io.github.truscdo.foldbackup.core.format.McaHasher;
import io.github.truscdo.foldbackup.core.format.Region;
import io.github.truscdo.foldbackup.core.format.RegionStream;
import io.github.truscdo.foldbackup.core.store.BlobStore;
import io.github.truscdo.foldbackup.core.store.FileEntry;
import io.github.truscdo.foldbackup.core.store.MetadataIndex;
import io.github.truscdo.foldbackup.core.store.RegionEntry;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import io.github.truscdo.foldbackup.core.store.SourceMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖目录级 .mcc 反向索引、walkFileTree 目录栈与过滤子目录安全性及并发 .mcc 竞态兜底。
 */
class RegionScanOptimizationTest {

    @TempDir
    Path temp;

    private static Region region(int rx, int rz, byte value) {
        Region r = new Region(rx, rz, 0);
        r.setChunk(0, new ChunkData(new byte[] { value, (byte) rx, (byte) rz }, rx * 32, rz * 32));
        r.setTimestamp(0, 42);
        return r;
    }

    private static Region overflowRegion(int rx, int rz, int salt) {
        Region r = new Region(rx, rz, 0);
        byte[] raw = new byte[1_060_000];
        long state = 0x9E3779B97F4A7C15L ^ (((long) rx << 32) | (rz & 0xffffffffL)) ^ (salt * 0xBF58476D1CE4E5B9L);
        for (int i = 0; i < raw.length; i++) {
            state ^= state >>> 12;
            state ^= state << 25;
            state ^= state >>> 27;
            raw[i] = (byte) ((state * 0x2545F4914F6CDD1DL) >>> 56);
        }
        r.setChunk(0, new ChunkData(raw, rx * 32, rz * 32));
        r.setTimestamp(0, 100 + salt);
        return r;
    }

    @Test
    void mccDirectoryIndexMatchesFindMccFilesForRegionAndHandlesEdgeCases() throws Exception {
        Path emptyDir = Files.createDirectory(temp.resolve("empty"));
        assertSame(McaHasher.MccDirectoryIndex.EMPTY, McaHasher.indexMccDirectory(emptyDir));
        assertSame(McaHasher.MccDirectoryIndex.EMPTY, McaHasher.indexMccDirectory(temp.resolve("missing")));

        Path regionDir = Files.createDirectory(temp.resolve("region"));
        Files.createFile(regionDir.resolve("c.-1.-1.mcc")); // 0 字节，属 r.-1.-1.mca
        Files.writeString(regionDir.resolve("c.-32.0.mcc"), "neg-boundary-a"); // 属 r.-1.0.mca
        Files.writeString(regionDir.resolve("c.-1.31.mcc"), "neg-boundary-b"); // 属 r.-1.0.mca
        Files.writeString(regionDir.resolve("c.-33.0.mcc"), "neg-boundary-c"); // 属 r.-2.0.mca
        Files.writeString(regionDir.resolve("c.0.0.mcc"), "origin-a"); // 属 r.0.0.mca
        Files.writeString(regionDir.resolve("c.31.31.mcc"), "origin-b"); // 属 r.0.0.mca
        Files.writeString(regionDir.resolve("c.999999999999.0.mcc"), "overflow-int"); // 超 int 应忽略
        Files.writeString(regionDir.resolve("c.bad.0.mcc"), "invalid"); // 非法格式应忽略
        Files.writeString(regionDir.resolve("r.0.0.mca"), "not-mcc");

        McaHasher.MccDirectoryIndex dirIndex = McaHasher.indexMccDirectory(regionDir);
        assertFalse(dirIndex.isEmpty());

        int[][] coords = { { -1, -1 }, { -1, 0 }, { -2, 0 }, { 0, 0 }, { 1, 0 } };
        for (int[] c : coords) {
            List<Path> expected = McaHasher.findMccFilesForRegion(regionDir, c[0], c[1]);
            assertEquals(expected, dirIndex.forRegion(c[0], c[1]),
                    "Mismatch for region (" + c[0] + "," + c[1] + ")");
        }
        assertEquals(1, dirIndex.forRegion(-1, -1).size());
        assertEquals(2, dirIndex.forRegion(-1, 0).size());
        assertEquals(1, dirIndex.forRegion(-2, 0).size());
        assertEquals(2, dirIndex.forRegion(0, 0).size());
        assertTrue(dirIndex.forRegion(1, 0).isEmpty());

        // 测试 indexMccFiles 跨目录与未规范化路径查询一致性
        Path unnormalizedParent = regionDir.resolve(".").resolve("..").resolve("region");
        List<Path> collected;
        try (var stream = Files.list(regionDir)) {
            collected = stream.toList();
        }
        Map<Path, McaHasher.MccDirectoryIndex> map = McaHasher.indexMccFiles(collected);
        assertEquals(dirIndex.forRegion(-1, 0),
                map.get(unnormalizedParent.normalize()).forRegion(-1, 0));
    }

    @Test
    void scanWorldCollectsZeroByteAndFilteredMccAndHandlesSkippedSubtrees() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world-filter"));
        Path regionDir = Files.createDirectory(world.resolve("region"));
        Path skippedDir = Files.createDirectories(world.resolve("data/backups"));

        Path mca = regionDir.resolve("r.-1.0.mca");
        AnvilTestSupport.writeRegionAnvil(mca, region(-1, 0, (byte) 7), 6);
        Path zeroMcc = Files.createFile(regionDir.resolve("c.-32.0.mcc"));
        Path filteredMcc = regionDir.resolve("c.-1.0.mcc");
        Files.writeString(filteredMcc, "filtered-by-glob");

        // 放入会被 BackupFilter 跳过的子目录，验证目录栈不漂移
        AnvilTestSupport.writeRegionAnvil(skippedDir.resolve("r.0.0.mca"), region(0, 0, (byte) 9), 6);
        Files.writeString(skippedDir.resolve("c.0.0.mcc"), "ignored");
        Files.writeString(world.resolve("level.dat"), "ok");

        // 故意用文件过滤规则匹配 **/*.mcc，验证方式 B 仍在过滤前将 .mcc 收集进 region 源元数据
        BackupFilter filter = BackupFilter.defaultsWith(List.of("**/*.mcc"));
        BlobStore blobs = new BlobStore(temp.resolve("store-filter"), 6);
        var scan = new RegionProcessor(blobs, 6, new MetadataIndex(), filter, 2, 0).scanWorld(world, null);

        assertTrue(scan.getErrors().isEmpty(), scan.getErrors().toString());
        assertEquals(1, scan.getRegionCount());
        RegionEntry entry = scan.getRegions().getFirst();
        assertEquals("region/r.-1.0.mca", entry.getFilename());
        List<String> recorded = entry.getSourceMetadata().files().stream()
                .map(SourceMetadata.SourceFile::relativePath)
                .toList();
        assertTrue(recorded.contains("region/r.-1.0.mca"));
        assertTrue(recorded.contains("region/c.-32.0.mcc"), "0-byte .mcc must be included");
        assertTrue(recorded.contains("region/c.-1.0.mcc"), "filter-matched .mcc must still be included");
        assertTrue(Files.exists(zeroMcc) && Files.exists(filteredMcc));
    }

    @Test
    void unexpectedNewExternalMccDuringReadMarksSourceChangedAndClearsMetadata() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world-new-mcc"));
        Path regionDir = Files.createDirectory(world.resolve("region"));
        Path mca = regionDir.resolve("r.0.0.mca");
        AnvilTestSupport.writeRegionAnvil(mca, region(0, 0, (byte) 1), 6);

        Path root = temp.resolve("store-new-mcc");
        BlobStore blobs = new BlobStore(root, 6) {
            @Override
            public WriteSession newWriteSession() throws IOException {
                // 在索引构建完成后（无 .mcc）、写入读取前，模拟外部进程溢出生成了 c.0.0.mcc
                AnvilTestSupport.writeRegionAnvil(mca, overflowRegion(0, 0, 1), 0);
                return super.newWriteSession();
            }
        };
        var scan = new RegionProcessor(blobs, 6, new MetadataIndex(), BackupFilter.defaults(), 1, 0)
                .scanWorld(world, null);
        assertTrue(scan.getErrors().isEmpty(), scan.getErrors().toString());
        assertEquals(1, scan.getRegionCount());
        RegionEntry entry = scan.getRegions().getFirst();
        assertTrue(entry.getSourceMetadata().isEmpty(),
                "Unexpected external .mcc opened during read must mark source changed and clear SourceMetadata");
        assertTrue(Files.exists(regionDir.resolve("c.0.0.mcc")));
        assertEquals(
                HashUtil.bytesToHex(RegionStream.inspect(RegionStream.of(overflowRegion(0, 0, 1))).hash()),
                entry.getContentHash());
    }

    @Test
    void deletedIndexedMccBeforeWorkerReadDoesNotFailBackupAndClearsMetadata() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world-del-mcc"));
        Path regionDir = Files.createDirectory(world.resolve("region"));
        Path mca = regionDir.resolve("r.0.0.mca");
        AnvilTestSupport.writeRegionAnvil(mca, region(0, 0, (byte) 3), 6);
        // 放一个孤立的 .mcc，会在 walkFileTree 时被收进目录索引
        Path orphanMcc = regionDir.resolve("c.1.0.mcc");
        Files.writeString(orphanMcc, "will-vanish");

        Path root = temp.resolve("store-del-mcc");
        BlobStore blobs = new BlobStore(root, 6);
        var processor = new RegionProcessor(blobs, 6, new MetadataIndex(), BackupFilter.defaults(), 1, 0);
        // 在 ScanEvent.Region 触发（即 postVisitDirectory 已建好索引、worker 尚未采集 before）时删掉孤立 .mcc
        var scan = processor.scanWorld(world, null, event -> {
            if (event instanceof ScanEvent.Region) {
                try {
                    Files.deleteIfExists(orphanMcc);
                } catch (IOException ignored) {
                }
            }
        });
        assertTrue(scan.getErrors().isEmpty(), scan.getErrors().toString());
        assertEquals(1, scan.getRegionCount());
        assertTrue(scan.getRegions().getFirst().getSourceMetadata().isEmpty(),
                "Missing indexed .mcc must taint metadata without failing the backup");
    }

    @Test
    void outOfRangeAndNonCanonicalMcaFilesFallBackToExtraFilesWithoutFailingBackup() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world-oob-mca"));
        Path regionDir = Files.createDirectory(world.resolve("region"));
        AnvilTestSupport.writeRegionAnvil(regionDir.resolve("r.0.0.mca"), region(0, 0, (byte) 5), 6);
        Files.writeString(regionDir.resolve("r.999999999999.0.mca"), "int-overflow");
        Files.writeString(regionDir.resolve("r." + (AnvilFormat.MAX_REGION_COORD + 1) + ".0.mca"), "region-mul-overflow");
        Files.writeString(regionDir.resolve("r.00.0.mca"), "non-canonical-zero");
        Files.writeString(regionDir.resolve("c.00.0.mcc"), "non-canonical-mcc");

        BlobStore blobs = new BlobStore(temp.resolve("store-oob-mca"), 6);
        var scan = new RegionProcessor(blobs, 6, new MetadataIndex(), BackupFilter.defaults(), 2, 0)
                .scanWorld(world, null);

        assertTrue(scan.getErrors().isEmpty(), scan.getErrors().toString());
        assertEquals(1, scan.getRegionCount());
        RegionEntry validRegion = scan.getRegions().getFirst();
        assertEquals("region/r.0.0.mca", validRegion.getFilename());
        assertEquals(List.of("region/r.0.0.mca"),
                validRegion.getSourceMetadata().files().stream().map(SourceMetadata.SourceFile::relativePath).toList(),
                "non-canonical c.00.0.mcc must not bind to region (0,0)");
        Set<String> extraFiles = scan.getFiles().stream().map(FileEntry::getFilename).collect(Collectors.toSet());
        assertEquals(Set.of(
                "region/r.999999999999.0.mca",
                "region/r." + (AnvilFormat.MAX_REGION_COORD + 1) + ".0.mca",
                "region/r.00.0.mca"), extraFiles);
    }

    @Test
    void metadataFastPathUsesActualSourceSizeInsteadOfIndexReferenceSize() throws Exception {
        Path world = Files.createDirectory(temp.resolve("world-fastpath-size"));
        Path entitiesDir = Files.createDirectory(world.resolve("entities"));
        Path mca0 = entitiesDir.resolve("r.0.0.mca");
        Path mca1 = entitiesDir.resolve("r.0.1.mca");
        Region empty = new Region(0, 0, 0);
        AnvilTestSupport.writeRegionAnvil(mca0, empty, 6);
        AnvilTestSupport.writeRegionAnvil(mca1, empty, 6);
        // 在 r.0.1.mca 尾部追加 32 KiB 闲置零扇区：contentHash 保持一致，但磁盘文件大小不同
        try (var out = Files.newOutputStream(mca1, java.nio.file.StandardOpenOption.APPEND)) {
            out.write(new byte[32768]);
        }
        long size0 = Files.size(mca0);
        long size1 = Files.size(mca1);
        assertNotEquals(size0, size1);

        Path storeDir = Files.createDirectory(temp.resolve("store-fastpath-size"));
        var snapshotStore = new SnapshotStore(storeDir);
        snapshotStore.ensureInitialized();
        BlobStore blobs = new BlobStore(storeDir, 6);

        var processor = new RegionProcessor(snapshotStore::getIndex, blobs, 6);

        var scan1 = processor.scanWorld(world, null);
        assertTrue(scan1.getErrors().isEmpty(), scan1.getErrors().toString());
        SnapshotManifest first = new SnapshotManifest("S-20260910_100000", 1000L, "world");
        scan1.populateManifest(first);
        snapshotStore.saveSnapshot(first);

        SnapshotManifest latest = snapshotStore.loadLatestSnapshot();
        assertNotNull(latest);
        assertEquals(2, latest.getRegions().size());
        assertEquals(latest.getRegions().get(0).getContentHash(), latest.getRegions().get(1).getContentHash());
        assertEquals(size0, latest.getRegions().get(0).getSizeUncompressed());
        assertEquals(size0, latest.getRegions().get(1).getSizeUncompressed());

        // 无文件变更再做一次增量扫描（命中元数据快路径）
        var scan2 = processor.scanWorld(world, latest);
        assertTrue(scan2.getErrors().isEmpty(), scan2.getErrors().toString());
        assertEquals(2, scan2.unchangedRegions);
        assertEquals(0, scan2.changedRegions);

        Map<String, RegionEntry> byPath = scan2.getRegions().stream()
                .collect(Collectors.toMap(RegionEntry::getFilename, r -> r));
        assertEquals(size0, byPath.get("entities/r.0.0.mca").getSizeUncompressed());
        assertEquals(size1, byPath.get("entities/r.0.1.mca").getSizeUncompressed());
        SnapshotManifest.Summary summary2 = SnapshotManifest.Summary.summarize(scan2.getRegions(), scan2.getFiles());
        assertEquals(size0 + size1, summary2.getTotalUncompressedBytes());
    }
}
