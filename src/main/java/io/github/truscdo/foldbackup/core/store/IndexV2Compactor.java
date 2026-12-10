package io.github.truscdo.foldbackup.core.store;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 写期隔离状态构建器与位图化热冷联合 GC 紧缩重排器。
 * <p>
 * 负责快照增删阶段的输入校验、空间规划只读视图构造，以及最终提交时的单次热冷联合 GC 与冷帧重组。
 */
final class IndexV2Compactor {

    @FunctionalInterface
    interface ColdDataLoader {
        IndexV2ColdCodec.ColdData load() throws IOException;
    }

    record CompactResult(MetadataIndex hotIndex, IndexV2ColdCodec.ColdData coldData) {}

    /** 已校验并排序的待写入快照条目视图（用于新增快照或 v1 迁移）。 */
    static final class ValidatedEntry {
        final byte typeOrd;
        final String filename;
        final long hashHi;
        final long hashLo;
        final long sizeCompressed;
        final long sizeUncompressed;
        final SourceMetadata sourceMetadata;

        ValidatedEntry(byte typeOrd, String filename, long hashHi, long hashLo,
                       long sizeCompressed, long sizeUncompressed, SourceMetadata sourceMetadata) {
            this.typeOrd = typeOrd;
            this.filename = filename;
            this.hashHi = hashHi;
            this.hashLo = hashLo;
            this.sizeCompressed = sizeCompressed;
            this.sizeUncompressed = sizeUncompressed;
            this.sourceMetadata = sourceMetadata == null ? SourceMetadata.empty() : sourceMetadata;
        }
    }

    static final class StagedNewSnapshot {
        final SnapshotHeader header;
        final ValidatedEntry[] entries; // 已按“先 REGION 后 FILE，同类 filename 升序”排列
        final int regionCount;

        StagedNewSnapshot(SnapshotHeader header, ValidatedEntry[] entries, int regionCount) {
            this.header = header;
            this.entries = entries;
            this.regionCount = regionCount;
        }
    }

    private sealed interface SnapOrigin permits ExistingOrigin, NewOrigin {}
    private record ExistingOrigin(int oldIdx, SnapshotHeader header) implements SnapOrigin {}
    private record NewOrigin(StagedNewSnapshot staged) implements SnapOrigin {}

    /** 写期隔离状态：不影响冻结 {@code baseHot}，支持增删与生成规划期视图。 */
    static final class WriteStage {
        private final MetadataIndex baseHot;
        private final List<SnapOrigin> active = new ArrayList<>();
        private final Set<Long> epochs = new HashSet<>();
        private final Set<String> snapshotIds = new HashSet<>();
        private boolean hasNewSnapshots;
        private boolean modified;

        WriteStage(MetadataIndex baseHot) {
            this.baseHot = baseHot;
            int n = baseHot.snapshotCount();
            for (int i = 0; i < n; i++) {
                SnapshotHeader h = baseHot.snapshotAt(i).header();
                active.add(new ExistingOrigin(i, h));
                epochs.add(h.epochSeconds());
                snapshotIds.add(h.snapshotId());
            }
        }

        void addSnapshot(SnapshotManifest manifest) throws IOException {
            Objects.requireNonNull(manifest, "manifest");
            StagedNewSnapshot staged = validateManifest(manifest, baseHot);
            SnapshotHeader h = staged.header;
            if (!epochs.add(h.epochSeconds())) {
                throw new IOException("Snapshot epoch already exists: " + h.epochSeconds());
            }
            if (!snapshotIds.add(h.snapshotId())) {
                epochs.remove(h.epochSeconds());
                throw new IOException("Snapshot ID already exists: " + h.snapshotId());
            }
            active.add(new NewOrigin(staged));
            sortNewestFirst();
            hasNewSnapshots = true;
            modified = true;
        }

        boolean removeSnapshot(long epochSeconds) {
            for (int i = 0; i < active.size(); i++) {
                SnapshotHeader h = headerOf(active.get(i));
                if (h.epochSeconds() == epochSeconds) {
                    active.remove(i);
                    epochs.remove(epochSeconds);
                    snapshotIds.remove(h.snapshotId());
                    modified = true;
                    return true;
                }
            }
            return false;
        }

        boolean isModified() {
            return modified;
        }

        List<SnapshotHeader> headers() {
            List<SnapshotHeader> list = new ArrayList<>(active.size());
            for (SnapOrigin o : active) {
                list.add(headerOf(o));
            }
            return list;
        }

        /** 为保留策略规划构建轻量化热索引视图（不触碰冷帧，不压缩编码）。 */
        MetadataIndex buildPlanningView() throws IOException {
            if (!hasNewSnapshots) {
                if (!modified) return baseHot;
                // 仅移除若干快照时的规划视图：复用原池数组即可，由 SnapshotReclamationEstimator 按存活快照统计
                MetadataIndex.HotSnapshot[] snaps = new MetadataIndex.HotSnapshot[active.size()];
                for (int i = 0; i < active.size(); i++) {
                    ExistingOrigin ex = (ExistingOrigin) active.get(i);
                    snaps[i] = baseHot.snapshotAt(ex.oldIdx());
                }
                return MetadataIndex.createFrozen(
                        baseHot.pathsArray(),
                        baseHot.blobTypesArray(),
                        baseHot.blobHashHiArray(),
                        baseHot.blobHashLoArray(),
                        baseHot.blobCompressedSizesArray(),
                        baseHot.blobUncompressedSizesArray(),
                        MetadataIndex.buildBlobHashTable(
                                baseHot.blobCount(), baseHot.blobTypesArray(),
                                baseHot.blobHashHiArray(), baseHot.blobHashLoArray()),
                        baseHot.mapPathIdsArray(),
                        baseHot.mapBlobIdsArray(),
                        snaps,
                        new SourceMetadata[0],
                        null,
                        null
                );
            }
            return compactInternal(false, () -> IndexV2ColdCodec.ColdData.EMPTY).hotIndex();
        }

        /** 执行最终热冷联合 GC 紧缩重排，返回新冻结热索引与可释放的临时新冷帧。 */
        CompactResult compactFinal(ColdDataLoader coldLoader) throws IOException {
            return compactInternal(true, coldLoader);
        }

        private CompactResult compactInternal(boolean buildCold, ColdDataLoader coldLoader) throws IOException {
            int snapCount = active.size();
            if (snapCount == 0) {
                return new CompactResult(MetadataIndex.empty(), IndexV2ColdCodec.ColdData.EMPTY);
            }

            boolean needsOldCold = false;
            if (buildCold) {
                for (int s = 0; s < snapCount; s++) {
                    if (active.get(s) instanceof ExistingOrigin ex && ex.oldIdx() >= 1) {
                        needsOldCold = true;
                        break;
                    }
                }
            }
            IndexV2ColdCodec.ColdData oldCold = null;
            MetadataIndex.V1ColdData v1Cold = baseHot.v1ColdData();
            if (needsOldCold && v1Cold == null) {
                oldCold = coldLoader.load();
            }

            // 1. 收集所有存活主路径并严格升序去重
            Set<String> pathSet = new HashSet<>();
            String[] oldPaths = baseHot.pathsArray();
            int[] oldMapPathIds = baseHot.mapPathIdsArray();
            int[] oldMapBlobIds = baseHot.mapBlobIdsArray();
            byte[] oldBlobTypes = baseHot.blobTypesArray();
            long[] oldBlobHi = baseHot.blobHashHiArray();
            long[] oldBlobLo = baseHot.blobHashLoArray();
            long[] oldBlobComp = baseHot.blobCompressedSizesArray();
            long[] oldBlobUncomp = baseHot.blobUncompressedSizesArray();

            for (SnapOrigin o : active) {
                if (o instanceof ExistingOrigin ex) {
                    int[] oldMappings = baseHot.snapshotAt(ex.oldIdx()).mappingIds();
                    for (int m : oldMappings) {
                        pathSet.add(oldPaths[oldMapPathIds[m]]);
                    }
                } else {
                    for (ValidatedEntry ve : ((NewOrigin) o).staged().entries) {
                        pathSet.add(ve.filename);
                    }
                }
            }
            String[] newPaths = pathSet.toArray(new String[0]);
            Arrays.sort(newPaths);
            Map<String, Integer> pathToId = new HashMap<>(Math.max(4, newPaths.length * 2));
            for (int i = 0; i < newPaths.length; i++) {
                pathToId.put(newPaths[i], i);
            }

            // 2. 按最新优先顺序入池物理副本与内容映射（校验同类型+哈希压缩大小不冲突）
            PoolBuilder pool = new PoolBuilder();
            MetadataIndex.HotSnapshot[] newSnapshots = new MetadataIndex.HotSnapshot[snapCount];

            // 若需构建冷帧：预先索引旧稀疏 region 修正值以便快速查询 (oldIdx, pos) -> exactSize
            Map<Long, Long> oldOverrideLookup = Map.of();
            if (buildCold && oldCold != null && oldCold.overrides().length > 0) {
                oldOverrideLookup = new HashMap<>(oldCold.overrides().length * 2);
                for (var ov : oldCold.overrides()) {
                    oldOverrideLookup.put(packPair(ov.snapshotIdx(), ov.entryPos()), ov.exactUncompressedBytes());
                }
            }

            List<IndexV2ColdCodec.RegionSizeOverride> newOverrides = buildCold ? new ArrayList<>() : null;

            for (int s = 0; s < snapCount; s++) {
                SnapOrigin o = active.get(s);
                if (o instanceof ExistingOrigin ex) {
                    int oldIdx = ex.oldIdx();
                    MetadataIndex.HotSnapshot oldSnap = baseHot.snapshotAt(oldIdx);
                    int[] oldMappings = oldSnap.mappingIds();
                    int[] newMappings = new int[oldMappings.length];
                    int regionCount = oldSnap.regionCount();
                    for (int pos = 0; pos < oldMappings.length; pos++) {
                        int oldM = oldMappings[pos];
                        String p = oldPaths[oldMapPathIds[oldM]];
                        int newPathId = pathToId.get(p);
                        int oldB = oldMapBlobIds[oldM];
                        byte type = oldBlobTypes[oldB];
                        long exactUncomp = oldBlobUncomp[oldB];
                        if (buildCold && type == 0 && oldIdx >= 1) {
                            if (v1Cold != null) {
                                exactUncomp = v1Cold.regionUncompressedBySnap()[oldIdx][pos];
                            } else {
                                Long ov = oldOverrideLookup.get(packPair(oldIdx, pos));
                                if (ov != null) exactUncomp = ov;
                            }
                        }
                        int newBlobId = pool.internBlob(type, oldBlobHi[oldB], oldBlobLo[oldB], oldBlobComp[oldB], exactUncomp);
                        int newMappingId = pool.internMapping(newPathId, newBlobId);
                        newMappings[pos] = newMappingId;
                        if (buildCold && s >= 1 && type == 0 && exactUncomp != pool.uncomp(newBlobId)) {
                            newOverrides.add(new IndexV2ColdCodec.RegionSizeOverride(s, pos, exactUncomp));
                        }
                    }
                    // 对现有快照条目若路径重排仍需保证同类别内按 newPathId 升序（字符串排序与路径字典一致，顺序不变）
                    newSnapshots[s] = new MetadataIndex.HotSnapshot(ex.header(), newMappings, regionCount);
                } else {
                    StagedNewSnapshot staged = ((NewOrigin) o).staged();
                    ValidatedEntry[] entries = staged.entries;
                    int[] newMappings = new int[entries.length];
                    for (int pos = 0; pos < entries.length; pos++) {
                        ValidatedEntry ve = entries[pos];
                        int newPathId = pathToId.get(ve.filename);
                        int newBlobId = pool.internBlob(
                                ve.typeOrd, ve.hashHi, ve.hashLo, ve.sizeCompressed, ve.sizeUncompressed);
                        newMappings[pos] = pool.internMapping(newPathId, newBlobId);
                        if (buildCold && s >= 1 && ve.typeOrd == 0
                                && ve.sizeUncompressed != pool.uncomp(newBlobId)) {
                            newOverrides.add(new IndexV2ColdCodec.RegionSizeOverride(s, pos, ve.sizeUncompressed));
                        }
                    }
                    newSnapshots[s] = new MetadataIndex.HotSnapshot(staged.header, newMappings, staged.regionCount);
                }
            }

            // 3. 构建第 0 条最新快照的源属性热缓存
            SourceMetadata[] latestSource = buildCold
                    ? extractLatestSourceMetadata(
                            active.get(0), newSnapshots[0], newPaths, newSnapshots[0].mappingIds(),
                            pool.mapPathIds(), baseHot, oldCold, v1Cold)
                    : new SourceMetadata[0];

            // 4. 若需要构建完整冷帧（历史快照 s = 1 .. N-1），执行位图 GC 与零展开重编码
            IndexV2ColdCodec.ColdData newCold = IndexV2ColdCodec.ColdData.EMPTY;
            if (buildCold && snapCount > 1) {
                newCold = buildCompactColdData(
                        active, newSnapshots, newPaths, pool.mapPathIds(),
                        baseHot, oldCold, v1Cold, newOverrides);
            }

            MetadataIndex newHot = MetadataIndex.createFrozen(
                    newPaths,
                    pool.blobTypes(),
                    pool.blobHashHi(),
                    pool.blobHashLo(),
                    pool.blobComp(),
                    pool.blobUncomp(),
                    MetadataIndex.buildBlobHashTable(pool.blobCount, pool.blobTypes(), pool.blobHashHi(), pool.blobHashLo()),
                    pool.mapPathIds(),
                    pool.mapBlobIds(),
                    newSnapshots,
                    latestSource,
                    null,
                    null
            );
            return new CompactResult(newHot, newCold);
        }

        private void sortNewestFirst() {
            active.sort((a, b) -> Long.compare(headerOf(b).epochSeconds(), headerOf(a).epochSeconds()));
        }

        private static SnapshotHeader headerOf(SnapOrigin o) {
            return o instanceof ExistingOrigin ex ? ex.header() : ((NewOrigin) o).staged().header;
        }
    }

    /** 从 v1 已校验快照列表直接构造冻结 {@link MetadataIndex}（带 {@link MetadataIndex.V1ColdData}）。 */
    static MetadataIndex buildFromV1Snapshots(List<StagedNewSnapshot> sortedNewestFirst) throws IOException {
        if (sortedNewestFirst.isEmpty()) {
            return MetadataIndex.createFrozen(
                    new String[0], new byte[0], new long[0], new long[0], new long[0], new long[0],
                    new int[0], new int[0], new int[0], new MetadataIndex.HotSnapshot[0],
                    new SourceMetadata[0], null,
                    new MetadataIndex.V1ColdData(new SourceMetadata[0][], new long[0][]));
        }
        int snapCount = sortedNewestFirst.size();
        Set<String> pathSet = new HashSet<>();
        for (StagedNewSnapshot sn : sortedNewestFirst) {
            for (ValidatedEntry ve : sn.entries) {
                pathSet.add(ve.filename);
            }
        }
        String[] paths = pathSet.toArray(new String[0]);
        Arrays.sort(paths);
        Map<String, Integer> pathToId = new HashMap<>(Math.max(4, paths.length * 2));
        for (int i = 0; i < paths.length; i++) {
            pathToId.put(paths[i], i);
        }

        PoolBuilder pool = new PoolBuilder();
        MetadataIndex.HotSnapshot[] snapshots = new MetadataIndex.HotSnapshot[snapCount];
        SourceMetadata[][] v1Sources = new SourceMetadata[snapCount][];
        long[][] v1RegionUncomp = new long[snapCount][];

        for (int s = 0; s < snapCount; s++) {
            StagedNewSnapshot sn = sortedNewestFirst.get(s);
            ValidatedEntry[] entries = sn.entries;
            int[] mappings = new int[entries.length];
            SourceMetadata[] srcs = new SourceMetadata[entries.length];
            long[] regUncomp = new long[sn.regionCount];
            for (int pos = 0; pos < entries.length; pos++) {
                ValidatedEntry ve = entries[pos];
                int pathId = pathToId.get(ve.filename);
                int blobId = pool.internBlob(ve.typeOrd, ve.hashHi, ve.hashLo, ve.sizeCompressed, ve.sizeUncompressed);
                mappings[pos] = pool.internMapping(pathId, blobId);
                srcs[pos] = ve.sourceMetadata;
                if (pos < sn.regionCount) {
                    regUncomp[pos] = ve.sizeUncompressed;
                }
            }
            snapshots[s] = new MetadataIndex.HotSnapshot(sn.header, mappings, sn.regionCount);
            v1Sources[s] = srcs;
            v1RegionUncomp[s] = regUncomp;
        }

        return MetadataIndex.createFrozen(
                paths,
                pool.blobTypes(),
                pool.blobHashHi(),
                pool.blobHashLo(),
                pool.blobComp(),
                pool.blobUncomp(),
                MetadataIndex.buildBlobHashTable(pool.blobCount, pool.blobTypes(), pool.blobHashHi(), pool.blobHashLo()),
                pool.mapPathIds(),
                pool.mapBlobIds(),
                snapshots,
                v1Sources[0],
                null,
                new MetadataIndex.V1ColdData(v1Sources, v1RegionUncomp)
        );
    }

    static StagedNewSnapshot validateManifest(SnapshotManifest manifest, MetadataIndex existingPool) throws IOException {
        SnapshotHeader header;
        try {
            header = SnapshotHeader.fromManifest(manifest);
        } catch (IllegalArgumentException e) {
            throw new IOException("snapshot metadata: " + e.getMessage(), e);
        }
        // 验证 UTF-8 字节长度满足 2B 无符号长度前缀上限
        try {
            EntryMetadata.encode(header.snapshotId(), false, "snapshotId");
            EntryMetadata.encode(header.worldName(), false, "worldName");
            if (header.minecraftVersion() != null) {
                EntryMetadata.encode(header.minecraftVersion(), false, "mcVersion");
            }
            for (int i = 0; i < header.extraTags().size(); i++) {
                EntryMetadata.encode(header.extraTags().get(i), false, "tags[" + i + "]");
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("snapshot metadata: " + e.getMessage(), e);
        }

        List<RegionEntry> rawRegions = manifest.getRegions();
        List<FileEntry> rawFiles = manifest.getExtraFiles();
        int rLen = rawRegions == null ? 0 : rawRegions.size();
        int fLen = rawFiles == null ? 0 : rawFiles.size();

        ValidatedEntry[] regions = new ValidatedEntry[rLen];
        for (int i = 0; i < rLen; i++) {
            RegionEntry re = rawRegions.get(i);
            regions[i] = validateEntry(
                    EntryMetadata.Type.REGION, (byte) 0,
                    re.getFilename(), re.getContentHash(), re.getBlobPath(),
                    re.getSizeCompressed(), re.getSizeUncompressed(), re.getSourceMetadata(),
                    existingPool, "regions[" + i + "]");
        }
        Arrays.sort(regions, Comparator.comparing(e -> e.filename));
        for (int i = 1; i < regions.length; i++) {
            if (regions[i - 1].filename.equals(regions[i].filename)) {
                throw new IOException("Duplicate region filename in snapshot: " + regions[i].filename);
            }
        }

        ValidatedEntry[] files = new ValidatedEntry[fLen];
        for (int i = 0; i < fLen; i++) {
            FileEntry fe = rawFiles.get(i);
            files[i] = validateEntry(
                    EntryMetadata.Type.FILE, (byte) 1,
                    fe.getFilename(), fe.getSourceHash(), fe.getBlobPath(),
                    fe.getSizeCompressed(), fe.getSizeUncompressed(), fe.getSourceMetadata(),
                    existingPool, "extraFiles[" + i + "]");
        }
        Arrays.sort(files, Comparator.comparing(e -> e.filename));
        for (int i = 1; i < files.length; i++) {
            if (files[i - 1].filename.equals(files[i].filename)) {
                throw new IOException("Duplicate file filename in snapshot: " + files[i].filename);
            }
        }

        ValidatedEntry[] all = new ValidatedEntry[rLen + fLen];
        System.arraycopy(regions, 0, all, 0, rLen);
        System.arraycopy(files, 0, all, rLen, fLen);
        return new StagedNewSnapshot(header, all, rLen);
    }

    private static ValidatedEntry validateEntry(
            EntryMetadata.Type type, byte typeOrd,
            String filename, String hashHex, String blobPath,
            long sizeCompressed, long sizeUncompressed, SourceMetadata sourceMetadata,
            MetadataIndex existingPool, String field) throws IOException {
        if (filename == null || filename.isEmpty()) {
            throw new IOException(field + ": missing filename");
        }
        try {
            EntryMetadata.encode(filename, false, field + ".filename");
            if (sourceMetadata != null) {
                for (SourceMetadata.SourceFile sf : sourceMetadata.files()) {
                    EntryMetadata.encode(sf.relativePath(), false, field + ".sourcePath");
                    EntryMetadata.encode(sf.fileKey(), false, field + ".fileKey");
                }
            }
        } catch (IllegalArgumentException e) {
            throw new IOException(field + ": " + e.getMessage(), e);
        }
        if (sizeCompressed < 0 || sizeUncompressed < 0) {
            throw new IOException(field + ": negative size");
        }
        IndexV2Format.validateCanonicalBlob(type, hashHex, blobPath, field);
        long hi = IndexV2Format.parseHex64Unchecked(hashHex, 0);
        long lo = IndexV2Format.parseHex64Unchecked(hashHex, 16);

        if (existingPool != null && existingPool.blobCount() > 0) {
            int idx = existingPool.findBlobIndex(typeOrd, hi, lo);
            // 仅验证已知池内不存在压缩大小冲突
            if (idx >= 0 && existingPool.blobCompressedSize(idx) != sizeCompressed) {
                throw new IOException(field + ": conflicting compressed size for blob " + hashHex);
            }
        }
        return new ValidatedEntry(typeOrd, filename, hi, lo, sizeCompressed, sizeUncompressed, sourceMetadata);
    }

    private static SourceMetadata[] extractLatestSourceMetadata(
            SnapOrigin origin0,
            MetadataIndex.HotSnapshot snap0,
            String[] newPaths,
            int[] snap0Mappings,
            int[] newMapPathIds,
            MetadataIndex baseHot,
            IndexV2ColdCodec.ColdData oldCold,
            MetadataIndex.V1ColdData v1Cold
    ) throws IOException {
        if (origin0 instanceof NewOrigin no) {
            ValidatedEntry[] entries = no.staged().entries;
            SourceMetadata[] res = new SourceMetadata[entries.length];
            for (int i = 0; i < entries.length; i++) {
                res[i] = entries[i].sourceMetadata;
            }
            return res;
        }
        int oldIdx = ((ExistingOrigin) origin0).oldIdx();
        if (oldIdx == 0) {
            return baseHot.latestSourceMetadataArray();
        }
        if (v1Cold != null) {
            return v1Cold.sourceMetadataBySnap()[oldIdx];
        }
        // 原第 oldIdx >= 1 条从冷帧晋升为第 0 条
        int[] oldHistRow = oldCold.histSourceMetaIds()[oldIdx - 1];
        SourceMetadata[] res = new SourceMetadata[oldHistRow.length];
        for (int i = 0; i < oldHistRow.length; i++) {
            int recId = oldHistRow[i];
            if (recId == 0) {
                res[i] = SourceMetadata.empty();
            } else {
                String mainPath = newPaths[newMapPathIds[snap0Mappings[i]]];
                res[i] = IndexV2ColdCodec.materializeSourceMetadata(
                        oldCold.records()[recId], mainPath, oldCold.auxPaths(), oldCold.fileKeys(),
                        "promoteLatest[" + i + "]");
            }
        }
        return res;
    }

    private static IndexV2ColdCodec.ColdData buildCompactColdData(
            List<SnapOrigin> active,
            MetadataIndex.HotSnapshot[] newSnapshots,
            String[] newPaths,
            int[] newMapPathIds,
            MetadataIndex baseHot,
            IndexV2ColdCodec.ColdData oldCold,
            MetadataIndex.V1ColdData v1Cold,
            List<IndexV2ColdCodec.RegionSizeOverride> newOverrides
    ) {
        int snapCount = active.size();
        int histCount = snapCount - 1;

        // 1. 位图标记旧冷帧记录中哪些仍被存活历史快照引用，同时收集非旧冷来源（下沉的第0条 / 新增快照 / v1）需要的字典文本
        BitSet usedOldRecs = oldCold != null ? new BitSet(oldCold.records().length) : null;
        BitSet usedOldAux = oldCold != null ? new BitSet(oldCold.auxPaths().length) : null;
        BitSet usedOldKeys = oldCold != null ? new BitSet(oldCold.fileKeys().length) : null;

        Set<String> auxSet = new HashSet<>();
        Set<String> keySet = new HashSet<>();

        for (int s = 1; s < snapCount; s++) {
            SnapOrigin o = active.get(s);
            if (o instanceof ExistingOrigin ex && ex.oldIdx() >= 1 && v1Cold == null) {
                int[] row = oldCold.histSourceMetaIds()[ex.oldIdx() - 1];
                for (int recId : row) {
                    if (recId > 0) usedOldRecs.set(recId);
                }
            } else {
                SourceMetadata[] srcArr = sourceArrayForSinkOrNew(o, baseHot, v1Cold);
                int[] mappings = newSnapshots[s].mappingIds();
                for (int i = 0; i < srcArr.length; i++) {
                    String mainPath = newPaths[newMapPathIds[mappings[i]]];
                    for (SourceMetadata.SourceFile sf : srcArr[i].files()) {
                        if (!sf.relativePath().equals(mainPath)) {
                            auxSet.add(sf.relativePath());
                        }
                        if (!sf.fileKey().isEmpty()) {
                            keySet.add(sf.fileKey());
                        }
                    }
                }
            }
        }

        if (usedOldRecs != null) {
            for (int r = usedOldRecs.nextSetBit(1); r >= 0; r = usedOldRecs.nextSetBit(r + 1)) {
                IndexV2ColdCodec.ColdSourceRecord rec = oldCold.records()[r];
                for (int pId : rec.pathIds()) {
                    if (pId >= 0) usedOldAux.set(pId);
                }
                for (int kId : rec.fileKeyIds()) {
                    if (kId >= 0) usedOldKeys.set(kId);
                }
            }
            for (int p = usedOldAux.nextSetBit(0); p >= 0; p = usedOldAux.nextSetBit(p + 1)) {
                auxSet.add(oldCold.auxPaths()[p]);
            }
            for (int k = usedOldKeys.nextSetBit(0); k >= 0; k = usedOldKeys.nextSetBit(k + 1)) {
                keySet.add(oldCold.fileKeys()[k]);
            }
        }

        // 2. 构建紧凑有序冷辅助路径字典与 fileKey 字典
        String[] newAuxPaths = auxSet.toArray(new String[0]);
        Arrays.sort(newAuxPaths);
        Map<String, Integer> auxToId = new HashMap<>(Math.max(4, newAuxPaths.length * 2));
        for (int i = 0; i < newAuxPaths.length; i++) auxToId.put(newAuxPaths[i], i);

        String[] newFileKeys = keySet.toArray(new String[0]);
        Arrays.sort(newFileKeys);
        Map<String, Integer> keyToId = new HashMap<>(Math.max(4, newFileKeys.length * 2));
        for (int i = 0; i < newFileKeys.length; i++) keyToId.put(newFileKeys[i], i);

        // 旧字典 ID -> 新字典 ID 快速映射表
        int[] auxRemap = null;
        int[] keyRemap = null;
        int[] oldRecRemap = null;
        if (oldCold != null) {
            auxRemap = new int[oldCold.auxPaths().length];
            Arrays.fill(auxRemap, -1);
            for (int p = usedOldAux.nextSetBit(0); p >= 0; p = usedOldAux.nextSetBit(p + 1)) {
                auxRemap[p] = auxToId.get(oldCold.auxPaths()[p]);
            }
            keyRemap = new int[oldCold.fileKeys().length];
            Arrays.fill(keyRemap, -1);
            for (int k = usedOldKeys.nextSetBit(0); k >= 0; k = usedOldKeys.nextSetBit(k + 1)) {
                keyRemap[k] = keyToId.get(oldCold.fileKeys()[k]);
            }
            oldRecRemap = new int[oldCold.records().length];
        }

        // 3. 去重重编号历史源属性记录，生成 histSourceMetaIds
        List<IndexV2ColdCodec.ColdSourceRecord> dedupList = new ArrayList<>();
        dedupList.add(null); // 0 号保留代表空源属性
        Map<RecordKey, Integer> dedupMap = new HashMap<>();

        if (usedOldRecs != null) {
            for (int r = usedOldRecs.nextSetBit(1); r >= 0; r = usedOldRecs.nextSetBit(r + 1)) {
                IndexV2ColdCodec.ColdSourceRecord oldRec = oldCold.records()[r];
                int fc = oldRec.fileCount();
                int[] np = new int[fc];
                int[] nk = new int[fc];
                for (int j = 0; j < fc; j++) {
                    np[j] = oldRec.pathIds()[j] < 0 ? -1 : auxRemap[oldRec.pathIds()[j]];
                    nk[j] = oldRec.fileKeyIds()[j] < 0 ? -1 : keyRemap[oldRec.fileKeyIds()[j]];
                }
                var newRec = new IndexV2ColdCodec.ColdSourceRecord(
                        np, oldRec.sizes(), oldRec.modifiedMillis(), nk);
                oldRecRemap[r] = internRecord(newRec, dedupList, dedupMap);
            }
        }

        int[][] histRows = new int[histCount][];
        for (int s = 1; s < snapCount; s++) {
            int h = s - 1;
            SnapOrigin o = active.get(s);
            if (o instanceof ExistingOrigin ex && ex.oldIdx() >= 1 && v1Cold == null) {
                int[] oldRow = oldCold.histSourceMetaIds()[ex.oldIdx() - 1];
                int[] newRow = new int[oldRow.length];
                for (int i = 0; i < oldRow.length; i++) {
                    int oldId = oldRow[i];
                    newRow[i] = oldId == 0 ? 0 : oldRecRemap[oldId];
                }
                histRows[h] = newRow;
            } else {
                SourceMetadata[] srcArr = sourceArrayForSinkOrNew(o, baseHot, v1Cold);
                int[] mappings = newSnapshots[s].mappingIds();
                int[] newRow = new int[srcArr.length];
                for (int i = 0; i < srcArr.length; i++) {
                    SourceMetadata sm = srcArr[i];
                    if (sm == null || sm.isEmpty()) {
                        newRow[i] = 0;
                        continue;
                    }
                    String mainPath = newPaths[newMapPathIds[mappings[i]]];
                    List<SourceMetadata.SourceFile> files = sm.files();
                    int fc = files.size();
                    int[] np = new int[fc];
                    long[] ns = new long[fc];
                    long[] nm = new long[fc];
                    int[] nk = new int[fc];
                    for (int j = 0; j < fc; j++) {
                        SourceMetadata.SourceFile sf = files.get(j);
                        np[j] = sf.relativePath().equals(mainPath) ? -1 : auxToId.get(sf.relativePath());
                        ns[j] = sf.size();
                        nm[j] = sf.modifiedMillis();
                        nk[j] = sf.fileKey().isEmpty() ? -1 : keyToId.get(sf.fileKey());
                    }
                    newRow[i] = internRecord(new IndexV2ColdCodec.ColdSourceRecord(np, ns, nm, nk), dedupList, dedupMap);
                }
                histRows[h] = newRow;
            }
        }

        IndexV2ColdCodec.RegionSizeOverride[] ovArr = newOverrides.toArray(new IndexV2ColdCodec.RegionSizeOverride[0]);
        return new IndexV2ColdCodec.ColdData(
                newAuxPaths, newFileKeys,
                dedupList.toArray(new IndexV2ColdCodec.ColdSourceRecord[0]),
                histRows, ovArr);
    }

    private static SourceMetadata[] sourceArrayForSinkOrNew(
            SnapOrigin o, MetadataIndex baseHot, MetadataIndex.V1ColdData v1Cold) {
        if (o instanceof ExistingOrigin ex) {
            if (ex.oldIdx() == 0) return baseHot.latestSourceMetadataArray();
            return v1Cold.sourceMetadataBySnap()[ex.oldIdx()];
        }
        ValidatedEntry[] entries = ((NewOrigin) o).staged().entries;
        SourceMetadata[] res = new SourceMetadata[entries.length];
        for (int i = 0; i < entries.length; i++) {
            res[i] = entries[i].sourceMetadata;
        }
        return res;
    }

    private static int internRecord(
            IndexV2ColdCodec.ColdSourceRecord rec,
            List<IndexV2ColdCodec.ColdSourceRecord> dedupList,
            Map<RecordKey, Integer> dedupMap
    ) {
        RecordKey key = new RecordKey(rec);
        Integer existing = dedupMap.get(key);
        if (existing != null) return existing;
        int id = dedupList.size();
        dedupList.add(rec);
        dedupMap.put(key, id);
        return id;
    }

    private static final class RecordKey {
        private final IndexV2ColdCodec.ColdSourceRecord rec;
        private final int hash;

        RecordKey(IndexV2ColdCodec.ColdSourceRecord rec) {
            this.rec = rec;
            int h = Arrays.hashCode(rec.pathIds());
            h = 31 * h + Arrays.hashCode(rec.sizes());
            h = 31 * h + Arrays.hashCode(rec.modifiedMillis());
            h = 31 * h + Arrays.hashCode(rec.fileKeyIds());
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof RecordKey other)) return false;
            return Arrays.equals(rec.pathIds(), other.rec.pathIds())
                    && Arrays.equals(rec.sizes(), other.rec.sizes())
                    && Arrays.equals(rec.modifiedMillis(), other.rec.modifiedMillis())
                    && Arrays.equals(rec.fileKeyIds(), other.rec.fileKeyIds());
        }
    }

    private static long packPair(int a, int b) {
        return (((long) a) << 32) | (b & 0xffffffffL);
    }

    /** 写期物理副本池与内容映射池构建器（数组按需倍增，终态精确裁剪）。 */
    private static final class PoolBuilder {
        private byte[] bTypes = new byte[64];
        private long[] bHi = new long[64];
        private long[] bLo = new long[64];
        private long[] bComp = new long[64];
        private long[] bUncomp = new long[64];
        private int blobCount;
        private int[] bTable = new int[128];

        private int[] mPath = new int[64];
        private int[] mBlob = new int[64];
        private int mapCount;
        private final Map<Long, Integer> mapDedup = new HashMap<>();

        PoolBuilder() {
            Arrays.fill(bTable, -1);
        }

        int internBlob(byte typeOrd, long hi, long lo, long comp, long uncomp) throws IOException {
            int mask = bTable.length - 1;
            int slot = hashSlot(typeOrd, hi, lo, mask);
            while (bTable[slot] >= 0) {
                int id = bTable[slot];
                if (bTypes[id] == typeOrd && bHi[id] == hi && bLo[id] == lo) {
                    if (bComp[id] != comp) {
                        throw new IOException("Conflicting compressed size for blob "
                                + IndexV2Format.formatHexHash128(hi, lo));
                    }
                    return id;
                }
                slot = (slot + 1) & mask;
            }
            if (blobCount == bTypes.length) {
                int nextCap = bTypes.length * 2;
                bTypes = Arrays.copyOf(bTypes, nextCap);
                bHi = Arrays.copyOf(bHi, nextCap);
                bLo = Arrays.copyOf(bLo, nextCap);
                bComp = Arrays.copyOf(bComp, nextCap);
                bUncomp = Arrays.copyOf(bUncomp, nextCap);
            }
            int id = blobCount++;
            bTypes[id] = typeOrd;
            bHi[id] = hi;
            bLo[id] = lo;
            bComp[id] = comp;
            bUncomp[id] = uncomp;
            bTable[slot] = id;
            if (blobCount * 2 >= bTable.length) {
                bTable = MetadataIndex.buildBlobHashTable(blobCount, bTypes, bHi, bLo);
            }
            return id;
        }

        int internMapping(int pathId, int blobId) {
            long key = packPair(pathId, blobId);
            Integer existing = mapDedup.get(key);
            if (existing != null) return existing;
            if (mapCount == mPath.length) {
                int nextCap = mPath.length * 2;
                mPath = Arrays.copyOf(mPath, nextCap);
                mBlob = Arrays.copyOf(mBlob, nextCap);
            }
            int id = mapCount++;
            mPath[id] = pathId;
            mBlob[id] = blobId;
            mapDedup.put(key, id);
            return id;
        }

        long uncomp(int blobId) { return bUncomp[blobId]; }
        byte[] blobTypes() { return Arrays.copyOf(bTypes, blobCount); }
        long[] blobHashHi() { return Arrays.copyOf(bHi, blobCount); }
        long[] blobHashLo() { return Arrays.copyOf(bLo, blobCount); }
        long[] blobComp() { return Arrays.copyOf(bComp, blobCount); }
        long[] blobUncomp() { return Arrays.copyOf(bUncomp, blobCount); }
        int[] mapPathIds() { return Arrays.copyOf(mPath, mapCount); }
        int[] mapBlobIds() { return Arrays.copyOf(mBlob, mapCount); }

        private static int hashSlot(byte typeOrd, long hi, long lo, int mask) {
            long z = hi ^ (lo * 0x9E3779B97F4A7C15L) ^ ((typeOrd & 0xffL) * 0xBF58476D1CE4E5B9L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return (int) (z ^ (z >>> 31)) & mask;
        }
    }
}
