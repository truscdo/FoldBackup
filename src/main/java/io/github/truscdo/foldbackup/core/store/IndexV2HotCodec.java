package io.github.truscdo.foldbackup.core.store;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code index.db} v2 热帧编解码器：
 * <ol>
 *   <li>主路径字典表</li>
 *   <li>物理副本表</li>
 *   <li>内容映射表</li>
 *   <li>快照热区段（不可变快照头 + 全量/差量内容映射编号序列）</li>
 *   <li>最新快照源属性区段</li>
 * </ol>
 */
final class IndexV2HotCodec {

    private static final int MAX_SOURCE_FILES = 1025;
    private static final int SF_FLAG_SAME_AS_MAIN = 1 << 0;
    private static final int SF_FLAG_EMPTY_FILE_KEY = 1 << 1;
    private static final int SF_VALID_MASK = SF_FLAG_SAME_AS_MAIN | SF_FLAG_EMPTY_FILE_KEY;

    private static final int SNAP_FLAG_PINNED = 1 << 0;
    private static final int SNAP_VALID_MASK = SNAP_FLAG_PINNED;

    private IndexV2HotCodec() {}

    static IndexV2Format.EncodedFrame encode(MetadataIndex index) throws IOException {
        return IndexV2Format.encodeZstdFrame(out -> writePayload(index, out));
    }

    static void writePayload(MetadataIndex index, DataOutputStream out) throws IOException {
        // 1. 主路径字典表
        String[] paths = index.pathsArray();
        IndexV2Format.writeOrderedDict(out, paths, "hot.paths");

        // 2. 物理副本表
        int blobCount = index.blobCount();
        byte[] blobTypes = index.blobTypesArray();
        long[] blobHashHi = index.blobHashHiArray();
        long[] blobHashLo = index.blobHashLoArray();
        long[] blobComp = index.blobCompressedSizesArray();
        long[] blobUncomp = index.blobUncompressedSizesArray();
        out.writeInt(blobCount);
        for (int i = 0; i < blobCount; i++) {
            out.writeByte(blobTypes[i]);
            out.writeLong(blobHashHi[i]);
            out.writeLong(blobHashLo[i]);
            out.writeLong(blobComp[i]);
            out.writeLong(blobUncomp[i]);
        }

        // 3. 内容映射表
        int mappingCount = index.mappingCount();
        int[] mapPathIds = index.mapPathIdsArray();
        int[] mapBlobIds = index.mapBlobIdsArray();
        out.writeInt(mappingCount);
        for (int i = 0; i < mappingCount; i++) {
            out.writeInt(mapPathIds[i]);
            out.writeInt(mapBlobIds[i]);
        }

        // 4. 快照热区段
        int snapCount = index.snapshotCount();
        out.writeInt(snapCount);
        int[] prevMappings = null;
        int[] prevAlignKeys = null;
        for (int s = 0; s < snapCount; s++) {
            MetadataIndex.HotSnapshot snap = index.snapshotAt(s);
            SnapshotHeader h = snap.header();
            IndexV2Format.writeUtf(out, h.snapshotId(), "snapshot[" + s + "].snapshotId");
            out.writeLong(h.epochSeconds());
            IndexV2Format.writeUtf(out, h.worldName(), "snapshot[" + s + "].worldName");
            IndexV2Format.writeUtf(out, h.minecraftVersion() != null ? h.minecraftVersion() : "",
                    "snapshot[" + s + "].mcVersion");
            out.writeByte(h.pinned() ? SNAP_FLAG_PINNED : 0);

            List<String> extraTags = h.extraTags();
            out.writeShort(extraTags.size());
            for (int t = 0; t < extraTags.size(); t++) {
                IndexV2Format.writeUtf(out, extraTags.get(t), "snapshot[" + s + "].tags[" + t + "]");
            }

            SnapshotHeader.Summary sum = h.summary();
            out.writeInt(sum.regionsTotal());
            out.writeInt(sum.regionsChanged());
            out.writeInt(sum.extraFilesTotal());
            out.writeInt(sum.extraFilesChanged());
            out.writeLong(sum.totalCompressedBytes());
            out.writeLong(sum.totalUncompressedBytes());
            out.writeLong(sum.newBlobBytes());

            int[] curMappings = snap.mappingIds();
            int[] curAlignKeys = buildAlignKeys(curMappings, mapPathIds, mapBlobIds, blobTypes);
            IndexV2Format.writeIntSequence(out, curMappings, curAlignKeys, prevMappings, prevAlignKeys, s == 0);
            prevMappings = curMappings;
            prevAlignKeys = curAlignKeys;
        }

        // 5. 最新快照源属性区段
        if (snapCount > 0) {
            MetadataIndex.HotSnapshot latest = index.snapshotAt(0);
            int[] latestMappings = latest.mappingIds();
            SourceMetadata[] latestMeta = index.latestSourceMetadataArray();
            if (latestMeta.length != latestMappings.length) {
                throw new IllegalStateException("latestSourceMetadata length mismatch");
            }
            for (int i = 0; i < latestMappings.length; i++) {
                String mainPath = paths[mapPathIds[latestMappings[i]]];
                List<SourceMetadata.SourceFile> files = latestMeta[i].files();
                out.writeShort(files.size());
                for (SourceMetadata.SourceFile sf : files) {
                    boolean sameMain = sf.relativePath().equals(mainPath);
                    boolean emptyKey = sf.fileKey().isEmpty();
                    int flags = (sameMain ? SF_FLAG_SAME_AS_MAIN : 0) | (emptyKey ? SF_FLAG_EMPTY_FILE_KEY : 0);
                    out.writeByte(flags);
                    if (!sameMain) {
                        IndexV2Format.writeUtf(out, sf.relativePath(), "latestSource[" + i + "].path");
                    }
                    out.writeLong(sf.size());
                    out.writeLong(sf.modifiedMillis());
                    if (!emptyKey) {
                        IndexV2Format.writeUtf(out, sf.fileKey(), "latestSource[" + i + "].fileKey");
                    }
                }
            }
        }
    }

    static int[] buildAlignKeys(int[] mappingIds, int[] mapPathIds, int[] mapBlobIds, byte[] blobTypes) {
        int[] keys = new int[mappingIds.length];
        for (int i = 0; i < mappingIds.length; i++) {
            int m = mappingIds[i];
            int pathId = mapPathIds[m];
            boolean isFile = blobTypes[mapBlobIds[m]] != 0;
            // REGION 排在 FILE 之前，编码高位区分以匹配序列规范排序
            keys[i] = isFile ? (pathId | 0x4000_0000) : pathId;
        }
        return keys;
    }

    static MetadataIndex readPayload(IndexV2Format.SafeDataReader in, IndexV2Format.HeaderInfo headerInfo)
            throws IOException {
        // 1. 主路径字典表
        String[] paths = IndexV2Format.readOrderedDict(in, "hot.paths");
        int pathCount = paths.length;

        // 2. 物理副本表（渐进扩容，不预信未校验计数）
        int blobCount = in.nonNegativeCount("hot.blobs.count");
        int blobCap = Math.min(blobCount, IndexV2Format.SAFE_INITIAL_CAP);
        byte[] blobTypes = new byte[blobCap];
        long[] blobHashHi = new long[blobCap];
        long[] blobHashLo = new long[blobCap];
        long[] blobComp = new long[blobCap];
        long[] blobUncomp = new long[blobCap];
        for (int i = 0; i < blobCount; i++) {
            String f = "hot.blobs[" + i + "]";
            int type = in.u8(f + ".type");
            if (type != 0 && type != 1) {
                throw new IOException(f + ".type: invalid " + type);
            }
            long hi = in.i64(f + ".hashHi");
            long lo = in.i64(f + ".hashLo");
            long comp = in.i64(f + ".sizeCompressed");
            long uncomp = in.i64(f + ".sizeUncompressed");
            if (comp < 0 || uncomp < 0) {
                throw new IOException(f + ": negative size");
            }
            if (i == blobTypes.length) {
                int nextCap = Math.min(blobCount, IndexV2Format.growCap(blobTypes.length));
                blobTypes = Arrays.copyOf(blobTypes, nextCap);
                blobHashHi = Arrays.copyOf(blobHashHi, nextCap);
                blobHashLo = Arrays.copyOf(blobHashLo, nextCap);
                blobComp = Arrays.copyOf(blobComp, nextCap);
                blobUncomp = Arrays.copyOf(blobUncomp, nextCap);
            }
            blobTypes[i] = (byte) type;
            blobHashHi[i] = hi;
            blobHashLo[i] = lo;
            blobComp[i] = comp;
            blobUncomp[i] = uncomp;
        }
        if (blobTypes.length != blobCount) {
            blobTypes = Arrays.copyOf(blobTypes, blobCount);
            blobHashHi = Arrays.copyOf(blobHashHi, blobCount);
            blobHashLo = Arrays.copyOf(blobHashLo, blobCount);
            blobComp = Arrays.copyOf(blobComp, blobCount);
            blobUncomp = Arrays.copyOf(blobUncomp, blobCount);
        }
        int[] blobHashTable = MetadataIndex.buildBlobHashTableStrict(blobCount, blobTypes, blobHashHi, blobHashLo);

        // 3. 内容映射表
        int mappingCount = in.nonNegativeCount("hot.mappings.count");
        int mapCap = Math.min(mappingCount, IndexV2Format.SAFE_INITIAL_CAP);
        int[] mapPathIds = new int[mapCap];
        int[] mapBlobIds = new int[mapCap];
        for (int i = 0; i < mappingCount; i++) {
            String f = "hot.mappings[" + i + "]";
            int pathId = in.i32(f + ".pathId");
            int blobId = in.i32(f + ".blobId");
            if (pathId < 0 || pathId >= pathCount) {
                throw new IOException(f + ".pathId: out of bounds " + pathId);
            }
            if (blobId < 0 || blobId >= blobCount) {
                throw new IOException(f + ".blobId: out of bounds " + blobId);
            }
            if (i == mapPathIds.length) {
                int nextCap = Math.min(mappingCount, IndexV2Format.growCap(mapPathIds.length));
                mapPathIds = Arrays.copyOf(mapPathIds, nextCap);
                mapBlobIds = Arrays.copyOf(mapBlobIds, nextCap);
            }
            mapPathIds[i] = pathId;
            mapBlobIds[i] = blobId;
        }
        if (mapPathIds.length != mappingCount) {
            mapPathIds = Arrays.copyOf(mapPathIds, mappingCount);
            mapBlobIds = Arrays.copyOf(mapBlobIds, mappingCount);
        }

        // 4. 快照热区段
        int snapCount = in.nonNegativeCount("hot.snapshots.count");
        int snapCap = Math.min(snapCount, IndexV2Format.SAFE_INITIAL_CAP);
        MetadataIndex.HotSnapshot[] snapshots = new MetadataIndex.HotSnapshot[snapCap];
        Set<String> seenIds = new HashSet<>();
        Map<String, String> internedStrings = new HashMap<>();
        long prevEpoch = 0L;
        int[] prevMappings = null;

        for (int s = 0; s < snapCount; s++) {
            String f = "hot.snapshots[" + s + "]";
            String sid = in.utf(f + ".snapshotId");
            if (!SnapshotStore.isValidSnapshotId(sid) || !seenIds.add(sid)) {
                throw new IOException(f + ".snapshotId: invalid or duplicate " + sid);
            }
            long epochSeconds = in.i64(f + ".epochSeconds");
            if (s > 0 && epochSeconds >= prevEpoch) {
                throw new IOException(f + ".epochSeconds: not strictly descending (" + epochSeconds + " >= " + prevEpoch + ")");
            }
            prevEpoch = epochSeconds;

            String worldName = intern(internedStrings, in.utf(f + ".worldName"));
            String mcRaw = in.utf(f + ".mcVersion");
            String mcVersion = mcRaw.isEmpty() ? null : intern(internedStrings, mcRaw);
            int snapFlags = in.u8(f + ".flags");
            if ((snapFlags & ~SNAP_VALID_MASK) != 0) {
                throw new IOException(f + ".flags: invalid 0x" + Integer.toHexString(snapFlags));
            }
            boolean pinned = (snapFlags & SNAP_FLAG_PINNED) != 0;

            int tagCount = in.u16(f + ".tagsCount");
            String[] tagsArr = new String[tagCount];
            for (int t = 0; t < tagCount; t++) {
                String tag = in.utf(f + ".tags[" + t + "]");
                if (SnapshotManifest.PINNED_TAG.equals(tag)) {
                    throw new IOException(f + ".tags[" + t + "]: reserved pinned tag in extraTags");
                }
                tagsArr[t] = intern(internedStrings, tag);
            }

            int rTot = in.i32(f + ".summary.regionsTotal");
            int rChg = in.i32(f + ".summary.regionsChanged");
            int fTot = in.i32(f + ".summary.extraFilesTotal");
            int fChg = in.i32(f + ".summary.extraFilesChanged");
            long tComp = in.i64(f + ".summary.totalCompressedBytes");
            long tUncomp = in.i64(f + ".summary.totalUncompressedBytes");
            long newBytes = in.i64(f + ".summary.newBlobBytes");
            SnapshotHeader.Summary summary;
            try {
                summary = new SnapshotHeader.Summary(rTot, rChg, fTot, fChg, tComp, tUncomp, newBytes);
            } catch (IllegalArgumentException e) {
                throw new IOException(f + ".summary: " + e.getMessage(), e);
            }
            SnapshotHeader header = new SnapshotHeader(
                    sid, epochSeconds, worldName, mcVersion, pinned, List.of(tagsArr), summary);

            int[] entryMappings = IndexV2Format.readIntSequence(
                    in, -1, s == 0 ? null : prevMappings, mappingCount, f + ".entries");
            int regionCount = validateAndCountRegions(entryMappings, mapPathIds, mapBlobIds, blobTypes, f + ".entries");

            if (s == snapshots.length) {
                snapshots = Arrays.copyOf(snapshots, Math.min(snapCount, IndexV2Format.growCap(snapshots.length)));
            }
            snapshots[s] = new MetadataIndex.HotSnapshot(header, entryMappings, regionCount);
            prevMappings = entryMappings;
        }
        if (snapshots.length != snapCount) {
            snapshots = Arrays.copyOf(snapshots, snapCount);
        }

        // 5. 最新快照源属性区段
        SourceMetadata[] latestSourceMetadata;
        if (snapCount == 0) {
            latestSourceMetadata = new SourceMetadata[0];
        } else {
            int[] latestMappings = snapshots[0].mappingIds();
            latestSourceMetadata = new SourceMetadata[latestMappings.length];
            for (int i = 0; i < latestMappings.length; i++) {
                String mainPath = paths[mapPathIds[latestMappings[i]]];
                String f = "hot.latestSource[" + i + "]";
                int fileCount = in.u16(f + ".fileCount");
                if (fileCount > MAX_SOURCE_FILES) {
                    throw new IOException(f + ".fileCount: exceeds " + MAX_SOURCE_FILES);
                }
                if (fileCount == 0) {
                    latestSourceMetadata[i] = SourceMetadata.empty();
                    continue;
                }
                SourceMetadata.SourceFile[] sfArr = new SourceMetadata.SourceFile[fileCount];
                String prevPath = null;
                for (int j = 0; j < fileCount; j++) {
                    String sfField = f + "[" + j + "]";
                    int sfFlags = in.u8(sfField + ".flags");
                    if ((sfFlags & ~SF_VALID_MASK) != 0) {
                        throw new IOException(sfField + ".flags: invalid 0x" + Integer.toHexString(sfFlags));
                    }
                    boolean sameMain = (sfFlags & SF_FLAG_SAME_AS_MAIN) != 0;
                    boolean emptyKey = (sfFlags & SF_FLAG_EMPTY_FILE_KEY) != 0;
                    String relPath = sameMain ? mainPath : in.utf(sfField + ".path");
                    if (relPath.isEmpty()) {
                        throw new IOException(sfField + ".path: empty");
                    }
                    if (prevPath != null && prevPath.compareTo(relPath) >= 0) {
                        throw new IOException(sfField + ".path: not strictly ascending or duplicate " + relPath);
                    }
                    prevPath = relPath;
                    long size = in.i64(sfField + ".size");
                    long mtime = in.i64(sfField + ".modifiedMillis");
                    if (size < 0) {
                        throw new IOException(sfField + ".size: negative");
                    }
                    String fileKey = emptyKey ? "" : in.utf(sfField + ".fileKey");
                    sfArr[j] = new SourceMetadata.SourceFile(relPath, size, mtime, fileKey);
                }
                latestSourceMetadata[i] = new SourceMetadata(List.of(sfArr));
            }
        }

        return MetadataIndex.createFrozen(
                paths, blobTypes, blobHashHi, blobHashLo, blobComp, blobUncomp, blobHashTable,
                mapPathIds, mapBlobIds, snapshots, latestSourceMetadata, headerInfo, null);
    }

    /** 校验条目序列严格满足“先 REGION 后 FILE，同类主路径编号严格升序无重复”，并返回 REGION 数量。 */
    static int validateAndCountRegions(
            int[] mappingIds, int[] mapPathIds, int[] mapBlobIds, byte[] blobTypes, String field)
            throws IOException {
        boolean seenFile = false;
        int regionCount = 0;
        int prevPathId = -1;
        for (int i = 0; i < mappingIds.length; i++) {
            int m = mappingIds[i];
            int pathId = mapPathIds[m];
            boolean isFile = blobTypes[mapBlobIds[m]] != 0;
            if (!isFile) {
                if (seenFile) {
                    throw new IOException(field + "[" + i + "]: region entry appeared after file entry");
                }
                if (pathId <= prevPathId) {
                    throw new IOException(field + "[" + i + "]: region pathId not strictly ascending");
                }
                regionCount++;
            } else {
                if (!seenFile) {
                    seenFile = true;
                    prevPathId = -1;
                }
                if (pathId <= prevPathId) {
                    throw new IOException(field + "[" + i + "]: file pathId not strictly ascending");
                }
            }
            prevPathId = pathId;
        }
        return regionCount;
    }

    private static String intern(Map<String, String> pool, String value) {
        String existing = pool.putIfAbsent(value, value);
        return existing != null ? existing : value;
    }
}
