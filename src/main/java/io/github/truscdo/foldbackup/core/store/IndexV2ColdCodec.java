package io.github.truscdo.foldbackup.core.store;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code index.db} v2 冷帧编解码器：
 * <ol>
 *   <li>冷辅助路径字典表</li>
 *   <li>文件系统标识字典表</li>
 *   <li>历史源属性去重表（固定 0 号代表空源属性）</li>
 *   <li>历史快照源属性引用区段（第 1 条起，首条强制全量，支持按需滚动双缓冲解码）</li>
 *   <li>稀疏 region 文件原始未压缩大小修正表</li>
 * </ol>
 */
final class IndexV2ColdCodec {

    private static final int MAX_SOURCE_FILES = 1025;
    private static final int SF_FLAG_SAME_AS_MAIN = 1 << 0;
    private static final int SF_FLAG_HAS_FILE_KEY = 1 << 1;
    private static final int SF_VALID_MASK = SF_FLAG_SAME_AS_MAIN | SF_FLAG_HAS_FILE_KEY;

    private IndexV2ColdCodec() {}

    /** 紧凑的历史源文件属性去重记录（索引 0 固定为空，表内下标 1..N）。 */
    record ColdSourceRecord(int[] pathIds, long[] sizes, long[] modifiedMillis, int[] fileKeyIds) {
        int fileCount() {
            return pathIds.length;
        }
    }

    /** 稀疏 region 文件原始大小修正记录。 */
    record RegionSizeOverride(int snapshotIdx, int entryPos, long exactUncompressedBytes) {}

    /** 完整冷帧内存表示（仅在冷帧重组期短暂存在，用完即弃）。 */
    record ColdData(
            String[] auxPaths,
            String[] fileKeys,
            ColdSourceRecord[] records, // 索引 0 为 null（占位），1..N 为真实去重记录
            int[][] histSourceMetaIds,  // 长度 = max(0, hotSnapshotCount - 1)
            RegionSizeOverride[] overrides
    ) {
        static final ColdData EMPTY = new ColdData(
                new String[0], new String[0], new ColdSourceRecord[1], new int[0][], new RegionSizeOverride[0]);
    }

    /** 单条历史快照按需提取结果。 */
    record HistoricalSnapshotExtras(SourceMetadata[] sourceMetadata, Map<Integer, Long> regionSizeOverrides) {}

    static IndexV2Format.EncodedFrame encode(ColdData cold, MetadataIndex hotIndex) throws IOException {
        return IndexV2Format.encodeZstdFrame(out -> writePayload(cold, hotIndex, out));
    }

    static void writePayload(ColdData cold, MetadataIndex hotIndex, DataOutputStream out) throws IOException {
        int snapCount = hotIndex.snapshotCount();
        int expectedHist = Math.max(0, snapCount - 1);
        if (cold.histSourceMetaIds().length != expectedHist) {
            throw new IllegalStateException("histSourceMetaIds count mismatch: expected "
                    + expectedHist + ", got " + cold.histSourceMetaIds().length);
        }

        // 1. 冷辅助路径字典表
        IndexV2Format.writeOrderedDict(out, cold.auxPaths(), "cold.auxPaths");

        // 2. 文件系统标识字典表
        IndexV2Format.writeOrderedDict(out, cold.fileKeys(), "cold.fileKeys");

        // 3. 历史源属性去重表（磁盘写出 1..N 记录数，0 号空属性隐式保留）
        int dedupCount = Math.max(0, cold.records().length - 1);
        out.writeInt(dedupCount);
        for (int i = 1; i <= dedupCount; i++) {
            ColdSourceRecord rec = cold.records()[i];
            int fc = rec.fileCount();
            out.writeShort(fc);
            for (int j = 0; j < fc; j++) {
                int pathId = rec.pathIds()[j];
                int keyId = rec.fileKeyIds()[j];
                int flags = (pathId < 0 ? SF_FLAG_SAME_AS_MAIN : 0) | (keyId >= 0 ? SF_FLAG_HAS_FILE_KEY : 0);
                out.writeByte(flags);
                if (pathId >= 0) {
                    out.writeInt(pathId);
                }
                out.writeLong(rec.sizes()[j]);
                out.writeLong(rec.modifiedMillis()[j]);
                if (keyId >= 0) {
                    out.writeInt(keyId);
                }
            }
        }

        // 4. 历史快照源属性引用区段（借用热帧主路径有序序列双指针对齐，首条强制全量）
        out.writeInt(expectedHist);
        int[] mapPathIds = hotIndex.mapPathIdsArray();
        int[] mapBlobIds = hotIndex.mapBlobIdsArray();
        byte[] blobTypes = hotIndex.blobTypesArray();
        int[] prevMetaIds = null;
        int[] prevAlignKeys = null;
        for (int h = 0; h < expectedHist; h++) {
            MetadataIndex.HotSnapshot snap = hotIndex.snapshotAt(h + 1);
            int[] curMetaIds = cold.histSourceMetaIds()[h];
            if (curMetaIds.length != snap.mappingIds().length) {
                throw new IllegalStateException("Cold entry count mismatch at hist[" + h + "]");
            }
            int[] curAlignKeys = IndexV2HotCodec.buildAlignKeys(snap.mappingIds(), mapPathIds, mapBlobIds, blobTypes);
            IndexV2Format.writeIntSequence(out, curMetaIds, curAlignKeys, prevMetaIds, prevAlignKeys, h == 0);
            prevMetaIds = curMetaIds;
            prevAlignKeys = curAlignKeys;
        }

        // 5. 稀疏 region 文件原始大小修正表
        RegionSizeOverride[] overrides = cold.overrides();
        out.writeInt(overrides.length);
        for (RegionSizeOverride ov : overrides) {
            out.writeInt(ov.snapshotIdx());
            out.writeInt(ov.entryPos());
            out.writeLong(ov.exactUncompressedBytes());
        }
    }

    /** 按需流式解码冷帧，仅提取全局序号为 {@code targetGlobalIdx}（>= 1）的单条历史快照辅助数据，并完整验证整帧结构。 */
    static HistoricalSnapshotExtras decodeSingleHistoricalSnapshot(
            IndexV2Format.SafeDataReader in, MetadataIndex hotIndex, int targetGlobalIdx) throws IOException {
        if (targetGlobalIdx < 1 || targetGlobalIdx >= hotIndex.snapshotCount()) {
            throw new IllegalArgumentException("Invalid historical snapshot index: " + targetGlobalIdx);
        }
        String[] auxPaths = IndexV2Format.readOrderedDict(in, "cold.auxPaths");
        String[] fileKeys = IndexV2Format.readOrderedDict(in, "cold.fileKeys");
        ColdSourceRecord[] records = readDedupTable(in, auxPaths.length, fileKeys.length);

        int histCount = in.nonNegativeCount("cold.histSnapshots.count");
        int expectedHist = Math.max(0, hotIndex.snapshotCount() - 1);
        if (histCount != expectedHist) {
            throw new IOException("cold.histSnapshots.count: expected " + expectedHist + ", got " + histCount);
        }

        int targetHistIdx = targetGlobalIdx - 1;
        int[] prevRow = null;
        int[] targetRow = null;
        for (int h = 0; h < histCount; h++) {
            MetadataIndex.HotSnapshot hotSnap = hotIndex.snapshotAt(h + 1);
            int[] curRow = IndexV2Format.readIntSequence(
                    in, hotSnap.mappingIds().length, h == 0 ? null : prevRow, records.length,
                    "cold.histSnapshots[" + h + "]");
            if (h == targetHistIdx) {
                targetRow = curRow;
            }
            prevRow = curRow;
        }

        // 拼装目标快照的 SourceMetadata[]，并即时结合热帧主路径校验严格升序唯一性
        MetadataIndex.HotSnapshot targetHot = hotIndex.snapshotAt(targetGlobalIdx);
        int[] targetMappings = targetHot.mappingIds();
        String[] mainPaths = hotIndex.pathsArray();
        int[] mapPathIds = hotIndex.mapPathIdsArray();
        SourceMetadata[] resultMeta = new SourceMetadata[targetMappings.length];
        for (int i = 0; i < targetMappings.length; i++) {
            int recId = targetRow[i];
            String mainPath = mainPaths[mapPathIds[targetMappings[i]]];
            resultMeta[i] = materializeSourceMetadata(
                    records[recId], mainPath, auxPaths, fileKeys,
                    "cold.histSnapshots[" + targetHistIdx + "][" + i + "]");
        }

        RegionSizeOverride[] allOverrides = readOverrides(in, hotIndex, targetGlobalIdx);
        Map<Integer, Long> overrideMap = Map.of();
        if (allOverrides.length > 0) {
            overrideMap = new HashMap<>(allOverrides.length * 2);
            for (RegionSizeOverride ov : allOverrides) {
                overrideMap.put(ov.entryPos(), ov.exactUncompressedBytes());
            }
        }
        return new HistoricalSnapshotExtras(resultMeta, overrideMap);
    }

    /** 单遍解码完整冷帧（用于增删快照时的冷帧重组）。 */
    static ColdData decodeFull(IndexV2Format.SafeDataReader in, MetadataIndex hotIndex) throws IOException {
        String[] auxPaths = IndexV2Format.readOrderedDict(in, "cold.auxPaths");
        String[] fileKeys = IndexV2Format.readOrderedDict(in, "cold.fileKeys");
        ColdSourceRecord[] records = readDedupTable(in, auxPaths.length, fileKeys.length);

        int histCount = in.nonNegativeCount("cold.histSnapshots.count");
        int expectedHist = Math.max(0, hotIndex.snapshotCount() - 1);
        if (histCount != expectedHist) {
            throw new IOException("cold.histSnapshots.count: expected " + expectedHist + ", got " + histCount);
        }

        int[][] histRows = new int[histCount][];
        int[] prevRow = null;
        for (int h = 0; h < histCount; h++) {
            MetadataIndex.HotSnapshot hotSnap = hotIndex.snapshotAt(h + 1);
            int[] curRow = IndexV2Format.readIntSequence(
                    in, hotSnap.mappingIds().length, h == 0 ? null : prevRow, records.length,
                    "cold.histSnapshots[" + h + "]");
            histRows[h] = curRow;
            prevRow = curRow;
        }
        RegionSizeOverride[] overrides = readOverrides(in, hotIndex, -1);
        return new ColdData(auxPaths, fileKeys, records, histRows, overrides);
    }

    /** 独立只读全量校验冷帧（流式滚动双缓冲，验证每一条历史快照的每个源属性拼装与全部覆盖项）。 */
    static void verifyFull(IndexV2Format.SafeDataReader in, MetadataIndex hotIndex) throws IOException {
        String[] auxPaths = IndexV2Format.readOrderedDict(in, "cold.auxPaths");
        String[] fileKeys = IndexV2Format.readOrderedDict(in, "cold.fileKeys");
        ColdSourceRecord[] records = readDedupTable(in, auxPaths.length, fileKeys.length);

        int histCount = in.nonNegativeCount("cold.histSnapshots.count");
        int expectedHist = Math.max(0, hotIndex.snapshotCount() - 1);
        if (histCount != expectedHist) {
            throw new IOException("cold.histSnapshots.count: expected " + expectedHist + ", got " + histCount);
        }

        String[] mainPaths = hotIndex.pathsArray();
        int[] mapPathIds = hotIndex.mapPathIdsArray();
        int[] prevRow = null;
        for (int h = 0; h < histCount; h++) {
            MetadataIndex.HotSnapshot hotSnap = hotIndex.snapshotAt(h + 1);
            int[] mappings = hotSnap.mappingIds();
            int[] curRow = IndexV2Format.readIntSequence(
                    in, mappings.length, h == 0 ? null : prevRow, records.length,
                    "cold.histSnapshots[" + h + "]");
            for (int i = 0; i < mappings.length; i++) {
                int recId = curRow[i];
                if (recId > 0) {
                    String mainPath = mainPaths[mapPathIds[mappings[i]]];
                    validateRecordForMainPath(records[recId], mainPath, auxPaths,
                            "cold.histSnapshots[" + h + "][" + i + "]");
                }
            }
            prevRow = curRow;
        }
        readOverrides(in, hotIndex, -1);
    }

    private static ColdSourceRecord[] readDedupTable(
            IndexV2Format.SafeDataReader in, int auxPathCount, int fileKeyCount) throws IOException {
        int dedupCount = in.nonNegativeCount("cold.dedup.count");
        ColdSourceRecord[] table = new ColdSourceRecord[Math.min(dedupCount + 1, IndexV2Format.SAFE_INITIAL_CAP)];
        for (int i = 1; i <= dedupCount; i++) {
            String f = "cold.dedup[" + i + "]";
            int fileCount = in.u16(f + ".fileCount");
            if (fileCount < 1 || fileCount > MAX_SOURCE_FILES) {
                throw new IOException(f + ".fileCount: invalid " + fileCount);
            }
            int[] pathIds = new int[fileCount];
            long[] sizes = new long[fileCount];
            long[] mtimes = new long[fileCount];
            int[] keyIds = new int[fileCount];
            for (int j = 0; j < fileCount; j++) {
                String sf = f + "[" + j + "]";
                int flags = in.u8(sf + ".flags");
                if ((flags & ~SF_VALID_MASK) != 0) {
                    throw new IOException(sf + ".flags: invalid 0x" + Integer.toHexString(flags));
                }
                boolean sameMain = (flags & SF_FLAG_SAME_AS_MAIN) != 0;
                boolean hasKey = (flags & SF_FLAG_HAS_FILE_KEY) != 0;
                int pathId = -1;
                if (!sameMain) {
                    pathId = in.i32(sf + ".auxPathId");
                    if (pathId < 0 || pathId >= auxPathCount) {
                        throw new IOException(sf + ".auxPathId: out of bounds " + pathId);
                    }
                }
                long size = in.i64(sf + ".size");
                long mtime = in.i64(sf + ".modifiedMillis");
                if (size < 0) {
                    throw new IOException(sf + ".size: negative");
                }
                int keyId = -1;
                if (hasKey) {
                    keyId = in.i32(sf + ".fileKeyId");
                    if (keyId < 0 || keyId >= fileKeyCount) {
                        throw new IOException(sf + ".fileKeyId: out of bounds " + keyId);
                    }
                }
                pathIds[j] = pathId;
                sizes[j] = size;
                mtimes[j] = mtime;
                keyIds[j] = keyId;
            }
            if (i == table.length) {
                table = Arrays.copyOf(table, Math.min(dedupCount + 1, IndexV2Format.growCap(table.length)));
            }
            table[i] = new ColdSourceRecord(pathIds, sizes, mtimes, keyIds);
        }
        return table.length == dedupCount + 1 ? table : Arrays.copyOf(table, dedupCount + 1);
    }

    private static RegionSizeOverride[] readOverrides(
            IndexV2Format.SafeDataReader in, MetadataIndex hotIndex, int filterSnapshotIdx) throws IOException {
        int count = in.nonNegativeCount("cold.regionSizeOverrides.count");
        if (count == 0) return new RegionSizeOverride[0];
        int snapCount = hotIndex.snapshotCount();
        RegionSizeOverride[] buf = filterSnapshotIdx < 0
                ? new RegionSizeOverride[Math.min(count, IndexV2Format.SAFE_INITIAL_CAP)]
                : new RegionSizeOverride[16];
        int collected = 0;
        int prevSnap = -1;
        int prevPos = -1;
        for (int i = 0; i < count; i++) {
            String f = "cold.regionSizeOverrides[" + i + "]";
            int snapIdx = in.i32(f + ".snapshotIdx");
            int entryPos = in.i32(f + ".entryPos");
            long exactBytes = in.i64(f + ".exactUncompressedBytes");
            if (snapIdx < 1 || snapIdx >= snapCount) {
                throw new IOException(f + ".snapshotIdx: out of bounds " + snapIdx);
            }
            int regionCount = hotIndex.snapshotAt(snapIdx).regionCount();
            if (entryPos < 0 || entryPos >= regionCount) {
                throw new IOException(f + ".entryPos: out of bounds " + entryPos);
            }
            if (exactBytes < 0) {
                throw new IOException(f + ".exactUncompressedBytes: negative");
            }
            if (snapIdx < prevSnap || (snapIdx == prevSnap && entryPos <= prevPos)) {
                throw new IOException(f + ": overrides not strictly ascending");
            }
            prevSnap = snapIdx;
            prevPos = entryPos;
            if (filterSnapshotIdx < 0 || snapIdx == filterSnapshotIdx) {
                if (collected == buf.length) {
                    int nextCap = filterSnapshotIdx < 0
                            ? Math.min(count, IndexV2Format.growCap(buf.length))
                            : IndexV2Format.growCap(buf.length);
                    buf = Arrays.copyOf(buf, nextCap);
                }
                buf[collected++] = new RegionSizeOverride(snapIdx, entryPos, exactBytes);
            }
        }
        return buf.length == collected ? buf : Arrays.copyOf(buf, collected);
    }

    static SourceMetadata materializeSourceMetadata(
            ColdSourceRecord rec, String mainPath, String[] auxPaths, String[] fileKeys, String field)
            throws IOException {
        if (rec == null) return SourceMetadata.empty();
        int fc = rec.fileCount();
        SourceMetadata.SourceFile[] files = new SourceMetadata.SourceFile[fc];
        String prevPath = null;
        for (int i = 0; i < fc; i++) {
            int pId = rec.pathIds()[i];
            String relPath = pId < 0 ? mainPath : auxPaths[pId];
            if (relPath.isEmpty()) {
                throw new IOException(field + ": empty relativePath");
            }
            if (prevPath != null && prevPath.compareTo(relPath) >= 0) {
                throw new IOException(field + ": source metadata paths not strictly ascending or duplicate " + relPath);
            }
            prevPath = relPath;
            int kId = rec.fileKeyIds()[i];
            String key = kId < 0 ? "" : fileKeys[kId];
            files[i] = new SourceMetadata.SourceFile(relPath, rec.sizes()[i], rec.modifiedMillis()[i], key);
        }
        return new SourceMetadata(List.of(files));
    }

    private static void validateRecordForMainPath(
            ColdSourceRecord rec, String mainPath, String[] auxPaths, String field) throws IOException {
        int fc = rec.fileCount();
        String prevPath = null;
        for (int i = 0; i < fc; i++) {
            int pId = rec.pathIds()[i];
            String relPath = pId < 0 ? mainPath : auxPaths[pId];
            if (relPath.isEmpty()) {
                throw new IOException(field + ": empty relativePath");
            }
            if (prevPath != null && prevPath.compareTo(relPath) >= 0) {
                throw new IOException(field + ": source metadata paths not strictly ascending or duplicate " + relPath);
            }
            prevPath = relPath;
        }
    }
}
