package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.HashUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class IndexStoreValidationTest {
    @TempDir Path root;

    private static final String LIVE_HASH = HashUtil.xxHash128Hex("live".getBytes(StandardCharsets.UTF_8));
    private static final String LIVE_BLOB = "blobs/" + LIVE_HASH.substring(0, 2) + "/" + LIVE_HASH + ".zst";

    static SnapshotManifest snapshot(int n) {
        SnapshotManifest sn = new SnapshotManifest("S-20260907_1300%02d".formatted(n), n, "world");
        sn.addExtraFile(new FileEntry("file", LIVE_HASH, LIVE_BLOB, 1, 2));
        return sn;
    }

    private byte[] savedV2() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        store.saveSnapshot(snapshot(0));
        return Files.readAllBytes(root.resolve("index.db"));
    }

    private IOException rejects(byte[] bytes) throws Exception {
        Files.write(root.resolve("index.db"), bytes);
        IOException error = assertThrows(IOException.class, () -> {
            try (IndexStore disk = new IndexStore(root.resolve("index.db"))) {
                disk.load();
            }
        });
        assertNotNull(error.getMessage());
        assertFalse(error.getMessage().isBlank());
        return error;
    }

    @Test void everyTruncationAndTrailingByteIsRejectedOnV2() throws Exception {
        byte[] valid = savedV2();
        for (int length = 0; length < valid.length; length++) {
            rejects(Arrays.copyOf(valid, length));
        }
        rejects(Arrays.copyOf(valid, valid.length + 1));
    }

    @Test void rejectsCorruptHeaderAndFrameChecksumsOnV2() throws Exception {
        byte[] valid = savedV2();
        // 篡改文件头字段
        byte[] badHeader = valid.clone();
        badHeader[10] ^= 0x01;
        assertTrue(rejects(badHeader).getMessage().contains("checksum"));

        // 篡改保留标志位（需同步重算头校验和）
        byte[] badFlags = valid.clone();
        badFlags[5] = (byte) 0x80;
        long flagsChecksum = IndexV2Format.xxh3_64(badFlags, 0, 62);
        ByteBuffer.wrap(badFlags).order(ByteOrder.BIG_ENDIAN).putLong(62, flagsChecksum);
        assertTrue(rejects(badFlags).getMessage().contains("flags"));

        // 篡改热帧末尾校验和
        long hotCompLen = ByteBuffer.wrap(valid).order(ByteOrder.BIG_ENDIAN).getLong(38);
        int hotChecksumOffset = (int) (IndexV2Format.HEADER_SIZE + hotCompLen);
        byte[] badHotCsum = valid.clone();
        badHotCsum[hotChecksumOffset] ^= (byte) 0xff;
        assertTrue(rejects(badHotCsum).getMessage().contains("hot"));

        // 篡改冷帧末尾校验和（需用 verifyFull 检测冷帧损坏）
        byte[] badColdCsum = valid.clone();
        badColdCsum[badColdCsum.length - 1] ^= (byte) 0xff;
        Files.write(root.resolve("index.db"), badColdCsum);
        try (IndexStore disk = new IndexStore(root.resolve("index.db"))) {
            assertThrows(IOException.class, disk::verifyFull);
        }
    }

    @Test void v1CompatibilityRejectsCorruptCountsInvalidHashesAndDuplicateEpochs() throws Exception {
        EntryMetadata meta = new EntryMetadata(EntryMetadata.Type.FILE, "file", LIVE_HASH, LIVE_BLOB,
                1, 2, SourceMetadata.empty());
        byte[] validV1 = buildV1Bytes(List.of(meta), List.of(snapshot(0), snapshot(1)));

        // 任意截断与尾部多余字节均拦截
        for (int length = 0; length < validV1.length; length++) {
            rejects(Arrays.copyOf(validV1, length));
        }
        rejects(Arrays.copyOf(validV1, validV1.length + 1));

        // metadata_count / snapshot_count 负值或超大值均拦截
        for (int badCount : new int[]{-1, Integer.MAX_VALUE}) {
            byte[] bad = validV1.clone();
            ByteBuffer.wrap(bad).putInt(5, badCount);
            rejects(bad);
        }

        // 非法 metadata.type
        byte[] badType = validV1.clone();
        badType[13] = 2;
        assertTrue(rejects(badType).getMessage().contains("metadata.type"));

        // v1 非规范路径 / 非法内容哈希拒绝
        EntryMetadata badPathMeta = new EntryMetadata(EntryMetadata.Type.FILE, "file", LIVE_HASH, "blobs/wrong",
                1, 2, SourceMetadata.empty());
        byte[] badPathV1 = buildV1Bytes(List.of(badPathMeta), List.of(snapshot(0)));
        assertTrue(rejects(badPathV1).getMessage().contains("non-canonical"));

        // v1 重复 epoch 拒绝
        SnapshotManifest dup0 = new SnapshotManifest("S-20260907_130000", 100, "world");
        SnapshotManifest dup1 = new SnapshotManifest("S-20260907_130001", 100, "world");
        byte[] dupEpochV1 = buildV1Bytes(List.of(), List.of(dup0, dup1));
        assertTrue(rejects(dupEpochV1).getMessage().contains("duplicate epoch"));
    }

    @Test void metadataRejectsInvalidEncodingLengthsSizesAndTrailingBytes() throws Exception {
        EntryMetadata entry = new EntryMetadata(EntryMetadata.Type.FILE, "f", LIVE_HASH, LIVE_BLOB, 1, 2,
                SourceMetadata.empty());
        byte[] valid = entry.toBytes();
        for (int length = 0; length < valid.length; length++) {
            byte[] truncated = Arrays.copyOf(valid, length);
            assertThrows(IOException.class, () -> EntryMetadata.fromBytes(truncated));
        }
        byte[] bad = valid.clone();
        bad[3] = (byte) 0xff;
        assertTrue(assertThrows(IOException.class, () -> EntryMetadata.fromBytes(bad)).getMessage().contains("filename"));
        byte[] negative = valid.clone();
        Arrays.fill(negative, negative.length - 8, negative.length, (byte) 0xff);
        assertThrows(IOException.class, () -> EntryMetadata.fromBytes(negative));
        assertThrows(IOException.class, () -> EntryMetadata.fromBytes(Arrays.copyOf(valid, valid.length + 1)));
    }

    @Test void metadataEncodingRejectsEveryShortFieldOverflowAndLossyText() {
        String oversized = "x".repeat(65536);
        for (int field = 0; field < 3; field++) {
            String[] values = {"file", "hash", "blob"};
            values[field] = oversized;
            EntryMetadata entry = new EntryMetadata(EntryMetadata.Type.REGION,
                    values[0], values[1], values[2], 1, 2, SourceMetadata.empty());
            assertThrows(IllegalArgumentException.class, entry::toBytes);
        }
        assertThrows(NullPointerException.class, () -> new EntryMetadata(
                null, "file", "hash", "blob", 1, 2, SourceMetadata.empty()).toBytes());
        assertThrows(IllegalArgumentException.class, () -> new EntryMetadata(
                EntryMetadata.Type.FILE, "file", "非ASCII", "blob", 1, 2, SourceMetadata.empty()).toBytes());
        assertThrows(IllegalArgumentException.class, () -> new EntryMetadata(
                EntryMetadata.Type.FILE, "\uD800", "hash", "blob", 1, 2, SourceMetadata.empty()).toBytes());
    }

    @Test void unsignedShortBoundariesRoundTripAndOverflowPreservesOldIndex() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        SnapshotManifest boundary = snapshot(0);
        boundary.setWorldName("界".repeat(21845)); // 65535 UTF-8 bytes
        boundary.setExtraTags(new ArrayList<>(Collections.nCopies(65535, "")));
        store.saveSnapshot(boundary);
        assertEquals(boundary.getWorldName(), new SnapshotStore(root).loadSnapshot(boundary.getEpochSeconds()).getWorldName());
        byte[] old = Files.readAllBytes(root.resolve("index.db"));
        for (int variant = 0; variant < 4; variant++) {
            SnapshotManifest bad = snapshot(1);
            if (variant == 0) bad.setWorldName("界".repeat(21846));
            if (variant == 1) bad.setExtraTags(new ArrayList<>(Collections.nCopies(65536, "")));
            if (variant == 2) bad.getExtraTags().add("x".repeat(65536));
            if (variant == 3) bad.addExtraFile(new FileEntry("x".repeat(65536), LIVE_HASH, LIVE_BLOB, 1, 1));
            assertThrows(IOException.class, () -> store.saveSnapshot(bad));
            assertArrayEquals(old, Files.readAllBytes(root.resolve("index.db")));
            assertEquals(1, store.listSnapshots().size());
        }
        EntryMetadata max = new EntryMetadata(EntryMetadata.Type.FILE, "x".repeat(65535), LIVE_HASH, "b", 0, 0,
                SourceMetadata.empty());
        assertEquals(max.getFilename(), EntryMetadata.fromBytes(max.toBytes()).getFilename());
    }

    @Test void summarizedImportedSummaryRoundTripsThroughSnapshotStoreAndRejectsNegativeDeltas() throws Exception {
        assertThrows(IllegalArgumentException.class, () ->
                SnapshotManifest.Summary.summarize(List.of(), List.of(), -1, 0, 0L));

        String hash = "a".repeat(32);
        String blob = "blobs/aa/" + hash + ".zst";
        SnapshotManifest imported = new SnapshotManifest("S-20260907_130005", 5, "world");
        FileEntry entry = new FileEntry("file", hash, blob, 10, 20);
        imported.addExtraFile(entry);
        imported.setSummary(SnapshotManifest.Summary.summarize(List.of(), List.of(entry)));

        SnapshotStore store = new SnapshotStore(root);
        store.saveSnapshot(imported);

        SnapshotManifest reloaded = new SnapshotStore(root).loadSnapshot(5);
        assertNotNull(reloaded);
        assertEquals(1, reloaded.getSummary().getExtraFilesTotal());
        assertEquals(10, reloaded.getSummary().getTotalCompressedBytes());
        assertEquals(20, reloaded.getSummary().getTotalUncompressedBytes());
        assertEquals(0, reloaded.getSummary().getRegionsChanged());
        assertEquals(0, reloaded.getSummary().getExtraFilesChanged());
        assertEquals(0L, reloaded.getSummary().getNewBlobBytes());
    }

    @Test void validationRejectsDuplicateIdsAndBadEntriesBeforeOpeningTemp() throws Exception {
        byte[] old = savedV2();
        SnapshotStore store = new SnapshotStore(root);
        assertThrows(IOException.class, () -> store.saveSnapshot(snapshot(0)));
        SnapshotManifest badEntry = snapshot(1);
        badEntry.addExtraFile(new FileEntry("bad", "0".repeat(32), "blobs/invalid", 1, 1));
        assertThrows(IOException.class, () -> store.saveSnapshot(badEntry));
        assertArrayEquals(old, Files.readAllBytes(root.resolve("index.db")));
        assertFalse(Files.exists(root.resolve("index.db.tmp")));
    }

    @Test void forceAndAtomicMoveFailuresPreserveDiskMemoryAndBlobs() throws Exception {
        SnapshotStore init = new SnapshotStore(root);
        init.ensureInitialized();
        Path liveFile = root.resolve(LIVE_BLOB);
        Files.createDirectories(liveFile.getParent());
        Files.writeString(liveFile, "live");
        byte[] old = savedV2();
        for (boolean failForce : new boolean[]{true, false}) {
            IndexStore failing = new IndexStore(root.resolve("index.db")) {
                @Override void forceTemporary(FileChannel channel) throws IOException {
                    try (IndexStore staged = new IndexStore(root.resolve("index.db.tmp"))) {
                        assertEquals(0, staged.load().snapshotCount());
                    }
                    if (failForce) throw new IOException("force failure");
                    super.forceTemporary(channel);
                }
                @Override void replaceTemporary() throws IOException {
                    throw new AtomicMoveNotSupportedException("tmp", "index", "test");
                }
            };
            SnapshotStore store = new SnapshotStore(root, failing);
            assertThrows(IOException.class, () -> store.deleteSnapshot(snapshot(0).getEpochSeconds()));
            assertArrayEquals(old, Files.readAllBytes(root.resolve("index.db")));
            assertEquals(1, store.listSnapshots().size());
            assertTrue(Files.exists(liveFile));
        }
    }

    @Test void staleTempNeverOverridesValidMissingOrCorruptIndex() throws Exception {
        byte[] valid = savedV2();
        Files.write(root.resolve("index.db.tmp"), valid);
        Files.delete(root.resolve("index.db"));
        assertEquals(0, new SnapshotStore(root).listSnapshots().size());
        rejects(new byte[]{0});
        Files.write(root.resolve("index.db"), valid);
        Files.writeString(root.resolve("index.db.tmp"), "partial");
        SnapshotStore store = new SnapshotStore(root);
        assertEquals(1, store.listSnapshots().size());
        store.saveSnapshot(snapshot(1));
        assertFalse(Files.exists(root.resolve("index.db.tmp")));
        assertEquals(2, new SnapshotStore(root).listSnapshots().size());
    }

    @Test void processExitBeforeAndAfterAtomicReplaceRecoversCompleteIndexAndGc() throws Exception {
        SnapshotStore init = new SnapshotStore(root);
        init.ensureInitialized();
        Path liveFile = root.resolve(LIVE_BLOB);
        Files.createDirectories(liveFile.getParent());
        Files.writeString(liveFile, "live");
        savedV2();
        String classpath = System.getProperty("foldbackup.testClasspath");
        for (String phase : List.of("before", "after")) {
            Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath, IndexCrashProcess.class.getName(), root.toString(), phase)
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try {
                assertTrue(child.waitFor(15, TimeUnit.SECONDS));
                assertEquals(23, child.exitValue());
            } finally { child.destroyForcibly(); }
            SnapshotStore recovered = new SnapshotStore(root);
            assertEquals(phase.equals("before") ? 1 : 2, recovered.listSnapshots().size());
            recovered.collectGarbage();
            assertTrue(Files.exists(liveFile));
            assertEquals(phase.equals("before"), Files.exists(root.resolve("index.db.tmp")));
        }
    }

    static byte[] buildV1Bytes(List<EntryMetadata> metas, List<SnapshotManifest> snapshots) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.write(new byte[]{'M', 'C', 'B', 'I'});
        out.write(1);
        out.writeInt(metas.size());
        Map<String, EntryMetadata> metaByKey = new HashMap<>();
        for (EntryMetadata m : metas) {
            byte[] b = m.toBytes();
            out.writeInt(b.length);
            out.write(b);
            metaByKey.put(m.getType() + "|" + m.getFilename() + "|" + m.getBlobHash() + "|" + m.getSizeUncompressed(), m);
        }
        out.writeInt(snapshots.size());
        for (SnapshotManifest sn : snapshots) {
            writeV1Utf(out, sn.getSnapshotId());
            out.writeLong(sn.getEpochSeconds());
            writeV1Utf(out, sn.getWorldName() != null ? sn.getWorldName() : "");
            writeV1Utf(out, sn.getMinecraftVersion() != null ? sn.getMinecraftVersion() : "");
            out.writeLong(sn.getWorldVersion());
            List<String> tags = new ArrayList<>();
            if (sn.getExtraTags() != null) tags.addAll(sn.getExtraTags());
            if (sn.isPinned()) tags.add(SnapshotManifest.PINNED_TAG);
            out.writeShort(tags.size());
            for (String t : tags) writeV1Utf(out, t);
            SnapshotManifest.Summary s = sn.getSummary() != null ? sn.getSummary() : new SnapshotManifest.Summary();
            out.writeInt(s.getRegionsTotal());
            out.writeInt(s.getRegionsChanged());
            out.writeInt(s.getExtraFilesTotal());
            out.writeInt(s.getExtraFilesChanged());
            out.writeLong(s.getTotalCompressedBytes());
            out.writeLong(s.getTotalUncompressedBytes());
            out.writeLong(s.getNewBlobBytes());

            List<String> entryHashes = new ArrayList<>();
            if (sn.getRegions() != null) {
                for (RegionEntry re : sn.getRegions()) {
                    EntryMetadata found = metaByKey.get(EntryMetadata.Type.REGION + "|" + re.getFilename()
                            + "|" + re.getContentHash() + "|" + re.getSizeUncompressed());
                    if (found == null) {
                        found = new EntryMetadata(EntryMetadata.Type.REGION, re.getFilename(), re.getContentHash(),
                                re.getBlobPath(), re.getSizeCompressed(), re.getSizeUncompressed(), re.getSourceMetadata());
                    }
                    entryHashes.add(found.getMetadataHash());
                }
            }
            if (sn.getExtraFiles() != null) {
                for (FileEntry fe : sn.getExtraFiles()) {
                    EntryMetadata found = metaByKey.get(EntryMetadata.Type.FILE + "|" + fe.getFilename()
                            + "|" + fe.getSourceHash() + "|" + fe.getSizeUncompressed());
                    if (found == null) {
                        found = new EntryMetadata(EntryMetadata.Type.FILE, fe.getFilename(), fe.getSourceHash(),
                                fe.getBlobPath(), fe.getSizeCompressed(), fe.getSizeUncompressed(), fe.getSourceMetadata());
                    }
                    entryHashes.add(found.getMetadataHash());
                }
            }
            out.writeInt(entryHashes.size());
            for (String h : entryHashes) {
                out.write(h.getBytes(StandardCharsets.US_ASCII));
            }
        }
        out.flush();
        return baos.toByteArray();
    }

    private static void writeV1Utf(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeShort(bytes.length);
        out.write(bytes);
    }
}
