package io.github.truscdo.foldbackup.core.store;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * 冻结不可变的快照仓库热核内存索引。
 * <p>
 * 仅常驻主路径池、物理副本池、内容映射池、全部快照不可变头与条目映射编号，
 * 以及第 0 条（最新）快照的源文件属性。历史快照源文件属性驻留于磁盘冷帧，按需读取。
 * 所有只读访问全程无锁。
 */
public class MetadataIndex {

    /** 不可变热快照记录：快照头 + 按“先 REGION 后 FILE、同类 pathId 升序”排列的映射编号。 */
    record HotSnapshot(SnapshotHeader header, int[] mappingIds, int regionCount) {}

    /** 从 v1 存量索引加载时临时随热索引携带的完整 v1 历史冷元数据（升级到 v2 后释放）。 */
    record V1ColdData(SourceMetadata[][] sourceMetadataBySnap, long[][] regionUncompressedBySnap) {}

    private static final MetadataIndex EMPTY = createFrozen(
            new String[0], new byte[0], new long[0], new long[0], new long[0], new long[0],
            new int[0], new int[0], new int[0], new HotSnapshot[0], new SourceMetadata[0], null, null);

    private final String[] paths;
    private final byte[] blobTypes;
    private final long[] blobHashHi;
    private final long[] blobHashLo;
    private final long[] blobCompressedSizes;
    private final long[] blobUncompressedSizes;
    private final int[] blobHashTable;
    private final int[] mapPathIds;
    private final int[] mapBlobIds;
    private final HotSnapshot[] snapshots;
    private final SourceMetadata[] latestSourceMetadata;

    private final Map<Long, Integer> indexByEpoch;
    private final Map<String, Long> epochBySnapshotId;
    private final List<SnapshotHeader> headersView;
    private final IndexV2Format.HeaderInfo headerInfo;
    private final V1ColdData v1ColdData;

    /** 构造一个空的只读热索引（用于独立扫描等无历史索引场景）。 */
    public MetadataIndex() {
        this(EMPTY.paths, EMPTY.blobTypes, EMPTY.blobHashHi, EMPTY.blobHashLo,
                EMPTY.blobCompressedSizes, EMPTY.blobUncompressedSizes, EMPTY.blobHashTable,
                EMPTY.mapPathIds, EMPTY.mapBlobIds, EMPTY.snapshots, EMPTY.latestSourceMetadata,
                EMPTY.indexByEpoch, EMPTY.epochBySnapshotId, EMPTY.headersView, null, null);
    }

    private MetadataIndex(
            String[] paths,
            byte[] blobTypes,
            long[] blobHashHi,
            long[] blobHashLo,
            long[] blobCompressedSizes,
            long[] blobUncompressedSizes,
            int[] blobHashTable,
            int[] mapPathIds,
            int[] mapBlobIds,
            HotSnapshot[] snapshots,
            SourceMetadata[] latestSourceMetadata,
            Map<Long, Integer> indexByEpoch,
            Map<String, Long> epochBySnapshotId,
            List<SnapshotHeader> headersView,
            IndexV2Format.HeaderInfo headerInfo,
            V1ColdData v1ColdData
    ) {
        this.paths = paths;
        this.blobTypes = blobTypes;
        this.blobHashHi = blobHashHi;
        this.blobHashLo = blobHashLo;
        this.blobCompressedSizes = blobCompressedSizes;
        this.blobUncompressedSizes = blobUncompressedSizes;
        this.blobHashTable = blobHashTable;
        this.mapPathIds = mapPathIds;
        this.mapBlobIds = mapBlobIds;
        this.snapshots = snapshots;
        this.latestSourceMetadata = latestSourceMetadata;
        this.indexByEpoch = indexByEpoch;
        this.epochBySnapshotId = epochBySnapshotId;
        this.headersView = headersView;
        this.headerInfo = headerInfo;
        this.v1ColdData = v1ColdData;
    }

    static MetadataIndex empty() {
        return EMPTY;
    }

    static MetadataIndex createFrozen(
            String[] paths,
            byte[] blobTypes,
            long[] blobHashHi,
            long[] blobHashLo,
            long[] blobCompressedSizes,
            long[] blobUncompressedSizes,
            int[] blobHashTable,
            int[] mapPathIds,
            int[] mapBlobIds,
            HotSnapshot[] snapshots,
            SourceMetadata[] latestSourceMetadata,
            IndexV2Format.HeaderInfo headerInfo,
            V1ColdData v1ColdData
    ) {
        Map<Long, Integer> byEpoch = new HashMap<>(Math.max(4, snapshots.length * 2));
        Map<String, Long> byId = new HashMap<>(Math.max(4, snapshots.length * 2));
        List<SnapshotHeader> headers = new ArrayList<>(snapshots.length);
        for (int i = 0; i < snapshots.length; i++) {
            SnapshotHeader h = snapshots[i].header();
            byEpoch.put(h.epochSeconds(), i);
            byId.put(h.snapshotId(), h.epochSeconds());
            headers.add(h);
        }
        return new MetadataIndex(
                paths, blobTypes, blobHashHi, blobHashLo, blobCompressedSizes, blobUncompressedSizes,
                blobHashTable, mapPathIds, mapBlobIds, snapshots, latestSourceMetadata,
                Collections.unmodifiableMap(byEpoch), Collections.unmodifiableMap(byId),
                Collections.unmodifiableList(headers), headerInfo, v1ColdData
        );
    }

    MetadataIndex freeze() {
        return this;
    }

    MetadataIndex withHeaderInfo(IndexV2Format.HeaderInfo newHeader) {
        return new MetadataIndex(
                paths, blobTypes, blobHashHi, blobHashLo, blobCompressedSizes, blobUncompressedSizes,
                blobHashTable, mapPathIds, mapBlobIds, snapshots, latestSourceMetadata,
                indexByEpoch, epochBySnapshotId, headersView, newHeader, null);
    }

    // ──────────────────────────────────────────────
    // 轻量只读查询（全程无锁、零全量深拷贝）
    // ──────────────────────────────────────────────

    public int snapshotCount() {
        return snapshots.length;
    }

    public int blobCount() {
        return blobTypes.length;
    }

    int pathCount() {
        return paths.length;
    }

    int mappingCount() {
        return mapPathIds.length;
    }

    /** 全部快照不可变头列表，按 Epoch 严格降序（最新优先）。 */
    public List<SnapshotHeader> getSnapshotHeaders() {
        return headersView;
    }

    public SnapshotHeader findHeader(long epochSeconds) {
        Integer idx = indexByEpoch.get(epochSeconds);
        return idx == null ? null : snapshots[idx].header();
    }

    public SnapshotHeader latestHeader() {
        return snapshots.length == 0 ? null : snapshots[0].header();
    }

    public OptionalLong findEpochBySnapshotId(String snapshotId) {
        Long epoch = epochBySnapshotId.get(snapshotId);
        return epoch == null ? OptionalLong.empty() : OptionalLong.of(epoch);
    }

    int findSnapshotIndex(long epochSeconds) {
        Integer idx = indexByEpoch.get(epochSeconds);
        return idx == null ? -1 : idx;
    }

    /**
     * 按条目类型与 32 位小写十六进制内容哈希无分配查表。
     * 格式非法或未命中时直接返回 {@code null}。
     */
    public String findBlobByContentHash(EntryMetadata.Type type, String contentHash) {
        if (type == null || blobTypes.length == 0 || !IndexV2Format.isValidLowerHex32(contentHash)) {
            return null;
        }
        long hi = IndexV2Format.parseHex64Unchecked(contentHash, 0);
        long lo = IndexV2Format.parseHex64Unchecked(contentHash, 16);
        byte typeOrd = (byte) (type == EntryMetadata.Type.REGION ? 0 : 1);
        int idx = findBlobIndex(blobHashTable, blobTypes, blobHashHi, blobHashLo, typeOrd, hi, lo);
        return idx < 0 ? null : IndexV2Format.deriveBlobPath(type, contentHash);
    }

    /**
     * 在指定快照的有序 REGION 条目中二分查找单个区域文件条目（零冷帧读取、零清单物化）。
     */
    public RegionEntry findRegionEntry(long epochSeconds, String filename) {
        if (filename == null || snapshots.length == 0) return null;
        Integer snapIdx = indexByEpoch.get(epochSeconds);
        if (snapIdx == null) return null;
        int targetPathId = Arrays.binarySearch(paths, filename);
        if (targetPathId < 0) return null;

        HotSnapshot snap = snapshots[snapIdx];
        int[] mappings = snap.mappingIds();
        int lo = 0;
        int hi = snap.regionCount() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int midMapping = mappings[mid];
            int midPathId = mapPathIds[midMapping];
            if (midPathId < targetPathId) {
                lo = mid + 1;
            } else if (midPathId > targetPathId) {
                hi = mid - 1;
            } else {
                int blobId = mapBlobIds[midMapping];
                String hashHex = IndexV2Format.formatHexHash128(blobHashHi[blobId], blobHashLo[blobId]);
                String blobPath = IndexV2Format.deriveBlobPath(EntryMetadata.Type.REGION, hashHex);
                long comp = blobCompressedSizes[blobId];
                long uncomp = blobUncompressedSizes[blobId];
                if (snapIdx == 0 && latestSourceMetadata.length > mid) {
                    return new RegionEntry(filename, hashHex, blobPath, comp, uncomp, latestSourceMetadata[mid]);
                }
                return new RegionEntry(filename, hashHex, blobPath, comp, uncomp, SourceMetadata.empty());
            }
        }
        return null;
    }

    /** 物化第 0 条（最新）快照的完整清单（直接消费常驻热内存，零冷帧 I/O）。 */
    public SnapshotManifest materializeLatestSnapshot() {
        if (snapshots.length == 0) return null;
        return materializeSnapshot(0, latestSourceMetadata, Map.of());
    }

    /** 基于热帧条目与给定冷帧源属性/稀疏大小修正拼装单个快照的完整清单。 */
    SnapshotManifest materializeSnapshot(
            int snapIdx, SourceMetadata[] sourceMetas, Map<Integer, Long> regionSizeOverrides) {
        HotSnapshot snap = snapshots[snapIdx];
        SnapshotHeader header = snap.header();
        SnapshotManifest manifest = new SnapshotManifest(header.snapshotId(), header.epochSeconds(), header.worldName());
        manifest.setMinecraftVersion(header.minecraftVersion());
        manifest.setWorldVersion(0L);
        manifest.setTags(header.allTagsMutable());
        manifest.setSummary(header.summary().toMutableSummary());

        int[] mappings = snap.mappingIds();
        for (int i = 0; i < mappings.length; i++) {
            int m = mappings[i];
            String filename = paths[mapPathIds[m]];
            int blobId = mapBlobIds[m];
            byte typeOrd = blobTypes[blobId];
            String hashHex = IndexV2Format.formatHexHash128(blobHashHi[blobId], blobHashLo[blobId]);
            String blobPath = IndexV2Format.deriveBlobPath(typeOrd, blobHashHi[blobId], blobHashLo[blobId]);
            long comp = blobCompressedSizes[blobId];
            long uncomp = blobUncompressedSizes[blobId];
            SourceMetadata src = (sourceMetas != null && i < sourceMetas.length && sourceMetas[i] != null)
                    ? sourceMetas[i] : SourceMetadata.empty();
            if (typeOrd == 0) {
                Long overrideSize = regionSizeOverrides != null ? regionSizeOverrides.get(i) : null;
                if (overrideSize != null) {
                    uncomp = overrideSize;
                }
                manifest.addRegion(new RegionEntry(filename, hashHex, blobPath, comp, uncomp, src));
            } else {
                manifest.addExtraFile(new FileEntry(filename, hashHex, blobPath, comp, uncomp, src));
            }
        }
        return manifest;
    }

    /** 仅从存活快照遍历统计全部活跃物理副本相对路径（绝不把悬空池项判为存活）。 */
    public Set<String> collectAllBlobPaths() {
        boolean[] live = collectLiveBlobs();
        int count = 0;
        for (boolean b : live) {
            if (b) count++;
        }
        Set<String> result = new HashSet<>(Math.max(4, count * 2));
        for (int b = 0; b < live.length; b++) {
            if (live[b]) {
                result.add(blobPath(b));
            }
        }
        return result;
    }

    /** 仅从存活快照遍历统计全部活跃物理副本的相对路径 -> 压缩字节大小（绝不把悬空池项判为存活）。 */
    public Map<String, Long> collectLiveBlobSizes() {
        boolean[] live = collectLiveBlobs();
        int count = 0;
        for (boolean b : live) {
            if (b) count++;
        }
        Map<String, Long> result = new HashMap<>(Math.max(4, count * 2));
        for (int b = 0; b < live.length; b++) {
            if (live[b]) {
                result.put(blobPath(b), blobCompressedSizes[b]);
            }
        }
        return result;
    }

    /** 标记所有存活快照引用的物理副本下标（以存活快照为唯一真相源）。 */
    boolean[] collectLiveBlobs() {
        boolean[] live = new boolean[blobTypes.length];
        for (HotSnapshot snap : snapshots) {
            for (int m : snap.mappingIds()) {
                live[mapBlobIds[m]] = true;
            }
        }
        return live;
    }

    /**
     * 轻量更新单个快照的保护状态：复用三张不可变池数组引用，仅替换目标快照头。
     * 状态未变更时返回 {@code null}。
     */
    MetadataIndex withSnapshotPinned(long epochSeconds, boolean pinned) {
        Integer idx = indexByEpoch.get(epochSeconds);
        if (idx == null) {
            throw new IllegalArgumentException("Snapshot epoch not found: " + epochSeconds);
        }
        HotSnapshot target = snapshots[idx];
        SnapshotHeader updatedHeader = target.header().withPinned(pinned);
        if (updatedHeader == target.header()) {
            return null;
        }
        HotSnapshot[] nextSnaps = snapshots.clone();
        nextSnaps[idx] = new HotSnapshot(updatedHeader, target.mappingIds(), target.regionCount());
        List<SnapshotHeader> nextHeaders = new ArrayList<>(headersView);
        nextHeaders.set(idx, updatedHeader);
        return new MetadataIndex(
                paths, blobTypes, blobHashHi, blobHashLo, blobCompressedSizes, blobUncompressedSizes,
                blobHashTable, mapPathIds, mapBlobIds, nextSnaps, latestSourceMetadata,
                indexByEpoch, epochBySnapshotId, Collections.unmodifiableList(nextHeaders),
                headerInfo, v1ColdData
        );
    }

    // ──────────────────────────────────────────────
    // 包内原始访问器（供编解码器与空间分析器使用）
    // ──────────────────────────────────────────────

    String[] pathsArray() { return paths; }
    byte[] blobTypesArray() { return blobTypes; }
    long[] blobHashHiArray() { return blobHashHi; }
    long[] blobHashLoArray() { return blobHashLo; }
    long[] blobCompressedSizesArray() { return blobCompressedSizes; }
    long[] blobUncompressedSizesArray() { return blobUncompressedSizes; }
    int[] mapPathIdsArray() { return mapPathIds; }
    int[] mapBlobIdsArray() { return mapBlobIds; }
    HotSnapshot snapshotAt(int idx) { return snapshots[idx]; }
    SourceMetadata[] latestSourceMetadataArray() { return latestSourceMetadata; }
    IndexV2Format.HeaderInfo headerInfo() { return headerInfo; }
    boolean isFromV1() { return v1ColdData != null; }
    V1ColdData v1ColdData() { return v1ColdData; }

    int mappingBlobId(int mappingId) { return mapBlobIds[mappingId]; }
    long blobCompressedSize(int blobId) { return blobCompressedSizes[blobId]; }
    int findBlobIndex(byte typeOrd, long hi, long lo) {
        return findBlobIndex(blobHashTable, blobTypes, blobHashHi, blobHashLo, typeOrd, hi, lo);
    }
    String blobPath(int blobId) {
        return IndexV2Format.deriveBlobPath(blobTypes[blobId], blobHashHi[blobId], blobHashLo[blobId]);
    }

    // ──────────────────────────────────────────────
    // 开放寻址物理副本哈希表构建与查找
    // ──────────────────────────────────────────────

    static int[] buildBlobHashTable(int count, byte[] types, long[] hi, long[] lo) {
        if (count == 0) return new int[0];
        int cap = tableCapacity(count);
        int[] table = new int[cap];
        Arrays.fill(table, -1);
        int mask = cap - 1;
        for (int i = 0; i < count; i++) {
            int slot = hashSlot(types[i], hi[i], lo[i], mask);
            while (table[slot] >= 0) {
                slot = (slot + 1) & mask;
            }
            table[slot] = i;
        }
        return table;
    }

    static int[] buildBlobHashTableStrict(int count, byte[] types, long[] hi, long[] lo) throws java.io.IOException {
        if (count == 0) return new int[0];
        int cap = tableCapacity(count);
        int[] table = new int[cap];
        Arrays.fill(table, -1);
        int mask = cap - 1;
        for (int i = 0; i < count; i++) {
            int slot = hashSlot(types[i], hi[i], lo[i], mask);
            while (table[slot] >= 0) {
                int existing = table[slot];
                if (types[existing] == types[i] && hi[existing] == hi[i] && lo[existing] == lo[i]) {
                    throw new java.io.IOException("Duplicate physical blob record at index " + i);
                }
                slot = (slot + 1) & mask;
            }
            table[slot] = i;
        }
        return table;
    }

    static int findBlobIndex(
            int[] table, byte[] types, long[] hiArr, long[] loArr, byte typeOrd, long hi, long lo) {
        if (table.length == 0) return -1;
        int mask = table.length - 1;
        int slot = hashSlot(typeOrd, hi, lo, mask);
        while (true) {
            int idx = table[slot];
            if (idx < 0) return -1;
            if (types[idx] == typeOrd && hiArr[idx] == hi && loArr[idx] == lo) {
                return idx;
            }
            slot = (slot + 1) & mask;
        }
    }

    private static int tableCapacity(int count) {
        int target = Math.max(8, count * 2);
        int cap = Integer.highestOneBit(target);
        return cap < target ? cap << 1 : cap;
    }

    private static int hashSlot(byte typeOrd, long hi, long lo, int mask) {
        long z = hi ^ (lo * 0x9E3779B97F4A7C15L) ^ ((typeOrd & 0xffL) * 0xBF58476D1CE4E5B9L);
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return (int) (z ^ (z >>> 31)) & mask;
    }
}
