package io.github.truscdo.foldbackup.core.store;

import java.util.*;

/**
 * Estimates snapshot space usage and blob reclamation from in-memory metadata
 * without scanning {@code blobs/}.
 */
public final class SnapshotReclamationEstimator {
    private SnapshotReclamationEstimator() {}

    /**
     * One step in a deletion chain. The step's reclaimed bytes depend on deleting all
     * older unpinned snapshots first; cumulativeReclaimedBytes includes this and all prior steps.
     */
    public record DeletionEstimate(long epochSeconds, String snapshotId, long reclaimedBytes,
                                   long cumulativeReclaimedBytes) {}

    /** 自动清理淘汰模拟链：先扣除主动抽稀待淘汰快照，再在残余存活集上按最旧优先推演硬边界限制可淘汰序列。 */
    public record CleanupDeletionChain(List<DeletionEstimate> thinningChain,
                                       List<DeletionEstimate> hardLimitChain,
                                       long deduplicatedBlobBytes) {
        public CleanupDeletionChain {
            thinningChain = List.copyOf(thinningChain);
            hardLimitChain = List.copyOf(hardLimitChain);
        }
    }

    /** Per-snapshot space breakdown derived from the full repository reference ledger. */
    public record SnapshotSpace(long epochSeconds, String snapshotId, long uniqueBytes,
                                long sharedBytes, long reclaimBytes, boolean pinned) {}

    /** Repository-level space summary derived from the in-memory index and {@code index.db} size. */
    public record RepositorySpaceSummary(long deduplicatedBlobBytes, long indexBytes,
                                         long totalUniqueBytes, long totalSharedBytes,
                                         long globalSharedBytes, long partialSharedBytes,
                                         long logicalBytes, int pinnedCount, long pinnedHeldBytes) {
        public long storedBytes() {
            return Math.addExact(deduplicatedBlobBytes, indexBytes);
        }

        public double savedPercent() {
            if (logicalBytes <= 0L) {
                return 0.0;
            }
            double pct = (1.0 - (double) deduplicatedBlobBytes / logicalBytes) * 100.0;
            return Math.max(0.0, Math.min(100.0, pct));
        }
    }

    /** One selected snapshot in a subset deletion estimate. */
    public record SnapshotDeletionItem(long epochSeconds, String snapshotId, int regions,
                                       int files, long uniqueBytes) {}

    /** Exact reclamation estimate for deleting an arbitrary non-empty subset of snapshots. */
    public record SubsetDeletionEstimate(List<SnapshotDeletionItem> snapshots,
                                         long individualUniqueSumBytes,
                                         long sharedOnlyAmongSelectedBytes,
                                         long totalReclaimBytes,
                                         long repositoryBeforeBytes,
                                         long repositoryAfterBytes) {
        public SubsetDeletionEstimate {
            snapshots = List.copyOf(snapshots);
        }
    }

    /** Full-repository reference ledger and precomputed space metrics. */
    public static final class RepositorySpaceAnalysis {
        // 轻量热索引支持（零 HashMap / Set<String> 物化）
        private final MetadataIndex hotIndex;
        private final int[] primitiveTotalRefs;

        // 兼容旧 List<SnapshotManifest> 重载的字段
        private final Map<Long, SnapshotManifest> snapshotsByEpoch;
        private final Map<Long, Set<String>> pathsByEpoch;
        private final Map<String, Long> blobSizes;
        private final Map<String, Integer> totalRefs;

        private final Map<Long, SnapshotSpace> spacesByEpoch;
        private final List<DeletionEstimate> deletionChain;
        private final RepositorySpaceSummary summary;

        private RepositorySpaceAnalysis(MetadataIndex hotIndex,
                                        int[] primitiveTotalRefs,
                                        Map<Long, SnapshotSpace> spacesByEpoch,
                                        List<DeletionEstimate> deletionChain,
                                        RepositorySpaceSummary summary) {
            this.hotIndex = hotIndex;
            this.primitiveTotalRefs = primitiveTotalRefs;
            this.snapshotsByEpoch = null;
            this.pathsByEpoch = null;
            this.blobSizes = null;
            this.totalRefs = null;
            this.spacesByEpoch = Map.copyOf(spacesByEpoch);
            this.deletionChain = List.copyOf(deletionChain);
            this.summary = summary;
        }

        private RepositorySpaceAnalysis(Map<Long, SnapshotManifest> snapshotsByEpoch,
                                        Map<Long, Set<String>> pathsByEpoch,
                                        Map<String, Long> blobSizes,
                                        Map<String, Integer> totalRefs,
                                        Map<Long, SnapshotSpace> spacesByEpoch,
                                        List<DeletionEstimate> deletionChain,
                                        RepositorySpaceSummary summary) {
            this.hotIndex = null;
            this.primitiveTotalRefs = null;
            this.snapshotsByEpoch = snapshotsByEpoch;
            this.pathsByEpoch = pathsByEpoch;
            this.blobSizes = blobSizes;
            this.totalRefs = totalRefs;
            this.spacesByEpoch = Map.copyOf(spacesByEpoch);
            this.deletionChain = List.copyOf(deletionChain);
            this.summary = summary;
        }

        public RepositorySpaceSummary summary() {
            return summary;
        }

        public SnapshotSpace spaceFor(long epochSeconds) {
            return spacesByEpoch.get(epochSeconds);
        }

        public Map<Long, SnapshotSpace> spacesByEpoch() {
            return spacesByEpoch;
        }

        public List<DeletionEstimate> deletionChain() {
            return deletionChain;
        }

        /**
         * Algorithm 1: exact reclamation estimate for deleting an arbitrary non-empty subset of snapshots.
         */
        public SubsetDeletionEstimate estimateDeletion(Collection<Long> targetEpochs) {
            if (targetEpochs == null || targetEpochs.isEmpty()) {
                throw new IllegalArgumentException("Target snapshot epochs must not be empty");
            }
            Set<Long> uniqueEpochs = new LinkedHashSet<>(targetEpochs);
            List<SnapshotDeletionItem> items = new ArrayList<>(uniqueEpochs.size());
            long individualUniqueSum = 0L;

            if (hotIndex != null) {
                for (long epoch : uniqueEpochs) {
                    SnapshotHeader header = hotIndex.findHeader(epoch);
                    SnapshotSpace space = spacesByEpoch.get(epoch);
                    if (header == null || space == null) {
                        throw new IllegalArgumentException("Unknown snapshot epoch: " + epoch);
                    }
                    int regions = header.summary().regionsTotal();
                    int files = header.summary().extraFilesTotal();
                    items.add(new SnapshotDeletionItem(epoch, header.snapshotId(), regions, files, space.uniqueBytes()));
                    individualUniqueSum = Math.addExact(individualUniqueSum, space.uniqueBytes());
                }
                long totalReclaim = computeSubsetReclaimPrimitive(uniqueEpochs, hotIndex, primitiveTotalRefs);
                long sharedOnlyAmongSelected = Math.subtractExact(totalReclaim, individualUniqueSum);
                long before = summary.storedBytes();
                long after = Math.max(0L, before - totalReclaim);
                return new SubsetDeletionEstimate(items, individualUniqueSum, sharedOnlyAmongSelected,
                        totalReclaim, before, after);
            }

            for (long epoch : uniqueEpochs) {
                SnapshotManifest manifest = snapshotsByEpoch.get(epoch);
                SnapshotSpace space = spacesByEpoch.get(epoch);
                if (manifest == null || space == null) {
                    throw new IllegalArgumentException("Unknown snapshot epoch: " + epoch);
                }
                int regions = manifest.getSummary() != null
                        ? manifest.getSummary().getRegionsTotal()
                        : (manifest.getRegions() != null ? manifest.getRegions().size() : 0);
                int files = manifest.getSummary() != null
                        ? manifest.getSummary().getExtraFilesTotal()
                        : (manifest.getExtraFiles() != null ? manifest.getExtraFiles().size() : 0);
                items.add(new SnapshotDeletionItem(epoch, manifest.getSnapshotId(), regions, files,
                        space.uniqueBytes()));
                individualUniqueSum = Math.addExact(individualUniqueSum, space.uniqueBytes());
            }

            long totalReclaim = computeSubsetReclaim(uniqueEpochs, pathsByEpoch, totalRefs, blobSizes);
            long sharedOnlyAmongSelected = Math.subtractExact(totalReclaim, individualUniqueSum);
            long before = summary.storedBytes();
            long after = Math.max(0L, before - totalReclaim);
            return new SubsetDeletionEstimate(items, individualUniqueSum, sharedOnlyAmongSelected,
                    totalReclaim, before, after);
        }
    }

    // ──────────────────────────────────────────────
    // 轻量化热核分析（基于冻结 MetadataIndex + 原始整型数组）
    // ──────────────────────────────────────────────

    public static RepositorySpaceAnalysis analyze(MetadataIndex index) {
        return analyze(index, 0L);
    }

    /**
     * 基于冻结热核 {@link MetadataIndex} 与原始整型数组执行全库空间分析，全程零清单物化、零冷帧读取。
     * 仅统计存活快照引用的物理副本（绝不误算悬空池项）。
     */
    public static RepositorySpaceAnalysis analyze(MetadataIndex index, long indexBytes) {
        Objects.requireNonNull(index, "index");
        if (indexBytes < 0L) {
            throw new IllegalArgumentException("indexBytes must be nonnegative");
        }
        int snapCount = index.snapshotCount();
        int blobCount = index.blobCount();
        HotRefLedger ledger = buildHotRefLedger(index);

        // Algorithm 2: 最旧优先删除链（s = snapCount - 1 .. 0）
        int[] simRefs = ledger.totalRefs().clone();
        int[] seenMark = new int[blobCount];
        int mark = 0;
        List<DeletionEstimate> chain = new ArrayList<>(snapCount);
        Map<Long, Long> reclaimByEpoch = new HashMap<>(Math.max(4, snapCount * 2));
        long cumulativeReclaimed = 0L;
        for (int s = snapCount - 1; s >= 0; s--) {
            MetadataIndex.HotSnapshot snap = index.snapshotAt(s);
            SnapshotHeader header = snap.header();
            if (header.pinned()) {
                continue;
            }
            mark++;
            long step = decrementHotSnapshotRefs(index, snap, simRefs, seenMark, mark);
            cumulativeReclaimed = Math.addExact(cumulativeReclaimed, step);
            chain.add(new DeletionEstimate(header.epochSeconds(), header.snapshotId(), step, cumulativeReclaimed));
            reclaimByEpoch.put(header.epochSeconds(), cumulativeReclaimed);
        }

        // 每快照 Unique / Shared / Reclaim
        int[] totalRefs = ledger.totalRefs();
        Map<Long, SnapshotSpace> spacesByEpoch = new HashMap<>(Math.max(4, snapCount * 2));
        long totalUniqueBytes = 0L;
        for (int s = 0; s < snapCount; s++) {
            MetadataIndex.HotSnapshot snap = index.snapshotAt(s);
            SnapshotHeader header = snap.header();
            long unique = 0L;
            long shared = 0L;
            mark++;
            for (int m : snap.mappingIds()) {
                int blobId = index.mappingBlobId(m);
                if (seenMark[blobId] != mark) {
                    seenMark[blobId] = mark;
                    long size = index.blobCompressedSize(blobId);
                    if (totalRefs[blobId] == 1) {
                        unique = Math.addExact(unique, size);
                    } else {
                        shared = Math.addExact(shared, size);
                    }
                }
            }
            totalUniqueBytes = Math.addExact(totalUniqueBytes, unique);
            long reclaim = header.pinned() ? 0L : reclaimByEpoch.getOrDefault(header.epochSeconds(), 0L);
            spacesByEpoch.put(header.epochSeconds(), new SnapshotSpace(
                    header.epochSeconds(), header.snapshotId(), unique, shared, reclaim, header.pinned()));
        }

        // 仓库级统计：仅计算 totalRefs[b] > 0 的存活物理副本
        long deduplicatedBlobBytes = 0L;
        long totalSharedBytes = 0L;
        long globalSharedBytes = 0L;
        for (int b = 0; b < blobCount; b++) {
            int ref = totalRefs[b];
            if (ref <= 0) continue;
            long size = index.blobCompressedSize(b);
            deduplicatedBlobBytes = Math.addExact(deduplicatedBlobBytes, size);
            if (ref >= 2) {
                totalSharedBytes = Math.addExact(totalSharedBytes, size);
                if (snapCount >= 2 && ref == snapCount) {
                    globalSharedBytes = Math.addExact(globalSharedBytes, size);
                }
            }
        }
        long partialSharedBytes = Math.subtractExact(totalSharedBytes, globalSharedBytes);

        List<Long> pinnedEpochs = ledger.pinnedEpochs();
        long pinnedHeldBytes = pinnedEpochs.isEmpty()
                ? 0L
                : computeSubsetReclaimPrimitive(pinnedEpochs, index, totalRefs);

        RepositorySpaceSummary summary = new RepositorySpaceSummary(
                deduplicatedBlobBytes, indexBytes, totalUniqueBytes, totalSharedBytes,
                globalSharedBytes, partialSharedBytes, ledger.logicalBytes(),
                pinnedEpochs.size(), pinnedHeldBytes);

        return new RepositorySpaceAnalysis(index, totalRefs, spacesByEpoch, chain, summary);
    }

    public static SubsetDeletionEstimate estimateSubsetDeletion(MetadataIndex index,
                                                                Collection<Long> targetEpochs,
                                                                long indexBytes) {
        return analyze(index, indexBytes).estimateDeletion(targetEpochs);
    }

    public static List<DeletionEstimate> evaluateDeletionChain(MetadataIndex index) {
        return analyze(index, 0L).deletionChain();
    }

    /**
     * 基于冻结热核索引推演清理淘汰链：先扣除主动抽稀淘汰集合的引用计数，
     * 再在残余存活快照上按最旧优先继续计算硬边界限制的累计可回收字节。
     */
    public static CleanupDeletionChain evaluateCleanupDeletionChain(
            MetadataIndex index, Collection<Long> thinningEpochs) {
        Objects.requireNonNull(index, "index");
        Objects.requireNonNull(thinningEpochs, "thinningEpochs");
        if (thinningEpochs.isEmpty()) {
            RepositorySpaceAnalysis analysis = analyze(index, 0L);
            return new CleanupDeletionChain(
                    List.of(), analysis.deletionChain(), analysis.summary().deduplicatedBlobBytes());
        }

        HotRefLedger ledger = buildHotRefLedger(index);
        int[] totalRefs = ledger.totalRefs();
        long deduplicatedBlobBytes = 0L;
        for (int b = 0; b < totalRefs.length; b++) {
            if (totalRefs[b] > 0) {
                deduplicatedBlobBytes = Math.addExact(deduplicatedBlobBytes, index.blobCompressedSize(b));
            }
        }

        List<Long> sortedThinning = validateAndSortThinning(thinningEpochs, epoch -> {
            SnapshotHeader h = index.findHeader(epoch);
            if (h == null) {
                throw new IllegalArgumentException("Unknown thinning snapshot epoch: " + epoch);
            }
            if (h.pinned()) {
                throw new IllegalArgumentException("Active thinning cannot evict pinned snapshot: " + h.snapshotId());
            }
        });
        Set<Long> thinningSet = new HashSet<>(sortedThinning);

        int[] simRefs = totalRefs.clone();
        int[] seenMark = new int[index.blobCount()];
        int mark = 0;
        long cumulativeReclaimed = 0L;

        List<DeletionEstimate> thinningChain = new ArrayList<>(sortedThinning.size());
        for (long epoch : sortedThinning) {
            int idx = index.findSnapshotIndex(epoch);
            MetadataIndex.HotSnapshot snap = index.snapshotAt(idx);
            mark++;
            long step = decrementHotSnapshotRefs(index, snap, simRefs, seenMark, mark);
            cumulativeReclaimed = Math.addExact(cumulativeReclaimed, step);
            thinningChain.add(new DeletionEstimate(
                    epoch, snap.header().snapshotId(), step, cumulativeReclaimed));
        }

        int snapCount = index.snapshotCount();
        List<DeletionEstimate> hardLimitChain = new ArrayList<>(Math.max(0, snapCount - sortedThinning.size()));
        for (int s = snapCount - 1; s >= 0; s--) {
            MetadataIndex.HotSnapshot snap = index.snapshotAt(s);
            SnapshotHeader header = snap.header();
            if (header.pinned() || thinningSet.contains(header.epochSeconds())) {
                continue;
            }
            mark++;
            long step = decrementHotSnapshotRefs(index, snap, simRefs, seenMark, mark);
            cumulativeReclaimed = Math.addExact(cumulativeReclaimed, step);
            hardLimitChain.add(new DeletionEstimate(
                    header.epochSeconds(), header.snapshotId(), step, cumulativeReclaimed));
        }

        return new CleanupDeletionChain(thinningChain, hardLimitChain, deduplicatedBlobBytes);
    }

    private record HotRefLedger(int[] totalRefs, List<Long> pinnedEpochs, long logicalBytes) {}

    private static HotRefLedger buildHotRefLedger(MetadataIndex index) {
        int snapCount = index.snapshotCount();
        int blobCount = index.blobCount();
        int[] totalRefs = new int[blobCount];
        int[] seenMark = new int[blobCount];
        int mark = 0;
        List<Long> pinnedEpochs = new ArrayList<>();
        long logicalBytes = 0L;

        // MetadataIndex 内快照严格按 epoch 降序（最新在 0，最旧在 snapCount - 1）
        for (int s = snapCount - 1; s >= 0; s--) {
            MetadataIndex.HotSnapshot snap = index.snapshotAt(s);
            SnapshotHeader header = snap.header();
            if (header.pinned()) {
                pinnedEpochs.add(header.epochSeconds());
            }
            logicalBytes = Math.addExact(logicalBytes, header.summary().totalCompressedBytes());

            mark++;
            for (int m : snap.mappingIds()) {
                int blobId = index.mappingBlobId(m);
                if (seenMark[blobId] != mark) {
                    seenMark[blobId] = mark;
                    totalRefs[blobId]++;
                }
            }
        }
        return new HotRefLedger(totalRefs, pinnedEpochs, logicalBytes);
    }

    private static long decrementHotSnapshotRefs(
            MetadataIndex index, MetadataIndex.HotSnapshot snap, int[] simRefs, int[] seenMark, int mark) {
        long step = 0L;
        for (int m : snap.mappingIds()) {
            int blobId = index.mappingBlobId(m);
            if (seenMark[blobId] != mark) {
                seenMark[blobId] = mark;
                if (--simRefs[blobId] == 0) {
                    step = Math.addExact(step, index.blobCompressedSize(blobId));
                }
            }
        }
        return step;
    }

    private static List<Long> validateAndSortThinning(
            Collection<Long> thinningEpochs, java.util.function.LongConsumer validator) {
        Set<Long> unique = new LinkedHashSet<>(thinningEpochs);
        List<Long> sorted = new ArrayList<>(unique.size());
        for (long epoch : unique) {
            validator.accept(epoch);
            sorted.add(epoch);
        }
        sorted.sort(Long::compare);
        return sorted;
    }

    private static long computeSubsetReclaimPrimitive(Collection<Long> subsetEpochs,
                                                      MetadataIndex index,
                                                      int[] totalRefs) {
        int blobCount = index.blobCount();
        int[] subsetRefs = new int[blobCount];
        int[] seenMark = new int[blobCount];
        int mark = 0;
        for (long epoch : subsetEpochs) {
            int idx = index.findSnapshotIndex(epoch);
            if (idx < 0) continue;
            mark++;
            for (int m : index.snapshotAt(idx).mappingIds()) {
                int b = index.mappingBlobId(m);
                if (seenMark[b] != mark) {
                    seenMark[b] = mark;
                    subsetRefs[b]++;
                }
            }
        }
        long reclaimed = 0L;
        for (int b = 0; b < blobCount; b++) {
            if (subsetRefs[b] > 0 && subsetRefs[b] == totalRefs[b]) {
                reclaimed = Math.addExact(reclaimed, index.blobCompressedSize(b));
            }
        }
        return reclaimed;
    }

    // ──────────────────────────────────────────────
    // 兼容基于 List<SnapshotManifest> 的纯内存分析重载
    // ──────────────────────────────────────────────

    /**
     * Analyzes all surviving snapshots in the repository using in-memory manifest metadata only.
     */
    public static RepositorySpaceAnalysis analyze(List<SnapshotManifest> snapshots) {
        return analyze(snapshots, 0L);
    }

    /**
     * Analyzes all surviving snapshots in the repository using in-memory manifest metadata
     * combined with the single {@code index.db} file size.
     */
    public static RepositorySpaceAnalysis analyze(List<SnapshotManifest> snapshots, long indexBytes) {
        if (indexBytes < 0L) {
            throw new IllegalArgumentException("indexBytes must be nonnegative");
        }
        ManifestLedger ledger = buildManifestLedger(snapshots);
        List<SnapshotManifest> sorted = ledger.sorted();
        Map<Long, Set<String>> pathsByEpoch = ledger.pathsByEpoch();
        Map<String, Integer> totalRefs = ledger.totalRefs();
        Map<String, Long> sizes = ledger.sizes();

        // Algorithm 2: continuous oldest-first deletion chain skipping pinned snapshots
        Map<String, Integer> simRefs = new HashMap<>(totalRefs);
        List<DeletionEstimate> chain = new ArrayList<>(sorted.size());
        Map<Long, Long> reclaimByEpoch = new HashMap<>(sorted.size());
        long cumulativeReclaimed = 0L;
        for (SnapshotManifest snapshot : sorted) {
            if (snapshot.isPinned()) {
                continue;
            }
            long epochSeconds = snapshot.getEpochSeconds();
            long step = decrementManifestRefs(pathsByEpoch.get(epochSeconds), simRefs, sizes);
            cumulativeReclaimed = Math.addExact(cumulativeReclaimed, step);
            chain.add(new DeletionEstimate(epochSeconds, snapshot.getSnapshotId(), step, cumulativeReclaimed));
            reclaimByEpoch.put(epochSeconds, cumulativeReclaimed);
        }

        // Per-snapshot Unique(S) and Shared(S) directly from blobs(S)
        Map<Long, SnapshotSpace> spacesByEpoch = new HashMap<>(sorted.size());
        long totalUniqueBytes = 0L;
        for (SnapshotManifest snapshot : sorted) {
            long epochSeconds = snapshot.getEpochSeconds();
            long unique = 0L;
            long shared = 0L;
            for (String path : pathsByEpoch.get(epochSeconds)) {
                int ref = totalRefs.get(path);
                long size = sizes.get(path);
                if (ref == 1) {
                    unique = Math.addExact(unique, size);
                } else {
                    shared = Math.addExact(shared, size);
                }
            }
            totalUniqueBytes = Math.addExact(totalUniqueBytes, unique);
            long reclaim = snapshot.isPinned() ? 0L : reclaimByEpoch.getOrDefault(epochSeconds, 0L);
            spacesByEpoch.put(epochSeconds, new SnapshotSpace(
                    epochSeconds, snapshot.getSnapshotId(), unique, shared, reclaim, snapshot.isPinned()));
        }

        // Repository-level Shared = All + Partial
        int snapshotCount = sorted.size();
        long deduplicatedBlobBytes = 0L;
        long totalSharedBytes = 0L;
        long globalSharedBytes = 0L;
        for (Map.Entry<String, Integer> entry : totalRefs.entrySet()) {
            long size = sizes.get(entry.getKey());
            int ref = entry.getValue();
            deduplicatedBlobBytes = Math.addExact(deduplicatedBlobBytes, size);
            if (ref >= 2) {
                totalSharedBytes = Math.addExact(totalSharedBytes, size);
                if (snapshotCount >= 2 && ref == snapshotCount) {
                    globalSharedBytes = Math.addExact(globalSharedBytes, size);
                }
            }
        }
        long partialSharedBytes = Math.subtractExact(totalSharedBytes, globalSharedBytes);

        // Held(P) = Reclaim(P) via Algorithm 1
        List<Long> pinnedEpochs = ledger.pinnedEpochs();
        long pinnedHeldBytes = pinnedEpochs.isEmpty()
                ? 0L
                : computeSubsetReclaim(pinnedEpochs, pathsByEpoch, totalRefs, sizes);

        RepositorySpaceSummary summary = new RepositorySpaceSummary(
                deduplicatedBlobBytes, indexBytes, totalUniqueBytes, totalSharedBytes,
                globalSharedBytes, partialSharedBytes, ledger.logicalBytes(),
                pinnedEpochs.size(), pinnedHeldBytes);

        return new RepositorySpaceAnalysis(ledger.snapshotsByEpoch(), pathsByEpoch, sizes, totalRefs,
                spacesByEpoch, chain, summary);
    }

    /**
     * 基于快照清单列表推演清理淘汰链（先扣除主动抽稀集合，再推演硬边界限制最旧优先链）。
     */
    public static CleanupDeletionChain evaluateCleanupDeletionChain(
            List<SnapshotManifest> snapshots, Collection<Long> thinningEpochs) {
        Objects.requireNonNull(snapshots, "snapshots");
        Objects.requireNonNull(thinningEpochs, "thinningEpochs");
        if (thinningEpochs.isEmpty()) {
            RepositorySpaceAnalysis analysis = analyze(snapshots, 0L);
            return new CleanupDeletionChain(
                    List.of(), analysis.deletionChain(), analysis.summary().deduplicatedBlobBytes());
        }

        ManifestLedger ledger = buildManifestLedger(snapshots);
        Map<Long, SnapshotManifest> byEpoch = ledger.snapshotsByEpoch();
        Map<Long, Set<String>> pathsByEpoch = ledger.pathsByEpoch();
        Map<String, Integer> totalRefs = ledger.totalRefs();
        Map<String, Long> sizes = ledger.sizes();

        long deduplicatedBlobBytes = 0L;
        for (String path : totalRefs.keySet()) {
            deduplicatedBlobBytes = Math.addExact(deduplicatedBlobBytes, sizes.get(path));
        }

        List<Long> sortedThinning = validateAndSortThinning(thinningEpochs, epoch -> {
            SnapshotManifest m = byEpoch.get(epoch);
            if (m == null) {
                throw new IllegalArgumentException("Unknown thinning snapshot epoch: " + epoch);
            }
            if (m.isPinned()) {
                throw new IllegalArgumentException("Active thinning cannot evict pinned snapshot: " + m.getSnapshotId());
            }
        });
        Set<Long> thinningSet = new HashSet<>(sortedThinning);

        Map<String, Integer> simRefs = new HashMap<>(totalRefs);
        long cumulativeReclaimed = 0L;

        List<DeletionEstimate> thinningChain = new ArrayList<>(sortedThinning.size());
        for (long epoch : sortedThinning) {
            SnapshotManifest m = byEpoch.get(epoch);
            long step = decrementManifestRefs(pathsByEpoch.get(epoch), simRefs, sizes);
            cumulativeReclaimed = Math.addExact(cumulativeReclaimed, step);
            thinningChain.add(new DeletionEstimate(epoch, m.getSnapshotId(), step, cumulativeReclaimed));
        }

        List<SnapshotManifest> sorted = ledger.sorted();
        List<DeletionEstimate> hardLimitChain = new ArrayList<>(Math.max(0, sorted.size() - sortedThinning.size()));
        for (SnapshotManifest snapshot : sorted) {
            long epoch = snapshot.getEpochSeconds();
            if (snapshot.isPinned() || thinningSet.contains(epoch)) {
                continue;
            }
            long step = decrementManifestRefs(pathsByEpoch.get(epoch), simRefs, sizes);
            cumulativeReclaimed = Math.addExact(cumulativeReclaimed, step);
            hardLimitChain.add(new DeletionEstimate(epoch, snapshot.getSnapshotId(), step, cumulativeReclaimed));
        }

        return new CleanupDeletionChain(thinningChain, hardLimitChain, deduplicatedBlobBytes);
    }

    private record ManifestLedger(
            List<SnapshotManifest> sorted,
            Map<Long, SnapshotManifest> snapshotsByEpoch,
            Map<Long, Set<String>> pathsByEpoch,
            Map<String, Long> sizes,
            Map<String, Integer> totalRefs,
            List<Long> pinnedEpochs,
            long logicalBytes) {}

    private static ManifestLedger buildManifestLedger(List<SnapshotManifest> snapshots) {
        Map<String, Long> sizes = collectBlobSizes(snapshots);
        List<SnapshotManifest> sorted = new ArrayList<>(snapshots);
        sorted.sort(Comparator.comparingLong(SnapshotManifest::getEpochSeconds));

        Map<Long, SnapshotManifest> snapshotsByEpoch = new HashMap<>(sorted.size());
        Map<Long, Set<String>> pathsByEpoch = new HashMap<>(sorted.size());
        Map<String, Integer> totalRefs = new HashMap<>(sizes.size());
        List<Long> pinnedEpochs = new ArrayList<>();
        long logicalBytes = 0L;

        for (SnapshotManifest snapshot : sorted) {
            long epochSeconds = snapshot.getEpochSeconds();
            String id = Objects.requireNonNull(snapshot.getSnapshotId(), "snapshotId");
            Set<String> paths = new HashSet<>();
            if (snapshot.getRegions() != null) {
                snapshot.getRegions().forEach(entry -> paths.add(entry.getBlobPath()));
            }
            if (snapshot.getExtraFiles() != null) {
                snapshot.getExtraFiles().forEach(entry -> paths.add(entry.getBlobPath()));
            }
            if (pathsByEpoch.putIfAbsent(epochSeconds, paths) != null) {
                throw new IllegalArgumentException("Duplicate snapshot epoch: " + epochSeconds);
            }
            snapshotsByEpoch.put(epochSeconds, snapshot);
            if (snapshot.isPinned()) {
                pinnedEpochs.add(epochSeconds);
            }
            if (snapshot.getSummary() != null) {
                logicalBytes = Math.addExact(logicalBytes, snapshot.getSummary().getTotalCompressedBytes());
            }
            for (String path : paths) {
                if (path == null || path.isBlank()) {
                    throw new IllegalArgumentException("Missing blob path in " + id);
                }
                Long size = sizes.get(path);
                if (size == null || size < 0) {
                    throw new IllegalArgumentException("Missing or negative manifest blob size: " + path);
                }
                totalRefs.merge(path, 1, Math::addExact);
            }
        }
        return new ManifestLedger(sorted, snapshotsByEpoch, pathsByEpoch, sizes, totalRefs, pinnedEpochs, logicalBytes);
    }

    private static long decrementManifestRefs(
            Set<String> paths, Map<String, Integer> simRefs, Map<String, Long> sizes) {
        long step = 0L;
        for (String path : paths) {
            int remaining = simRefs.compute(path, (key, count) -> count - 1);
            if (remaining == 0) {
                step = Math.addExact(step, sizes.get(path));
            }
        }
        return step;
    }

    /** Convenience helper for estimating reclamation of an arbitrary subset of snapshots. */
    public static SubsetDeletionEstimate estimateSubsetDeletion(List<SnapshotManifest> allSnapshots,
                                                                Collection<Long> targetEpochs,
                                                                long indexBytes) {
        return analyze(allSnapshots, indexBytes).estimateDeletion(targetEpochs);
    }

    /**
     * Estimate from manifest metadata only. Sizes are taken from each entry's
     * sizeCompressed field; this does not check whether the referenced blob exists
     * or whether its current filesystem size still matches the manifest.
     */
    public static List<DeletionEstimate> evaluateDeletionChain(List<SnapshotManifest> snapshots) {
        return analyze(snapshots, 0L).deletionChain();
    }

    /** Builds the distinct {@code blobPath -> sizeCompressed} map across all snapshots, rejecting invalid entries. */
    public static Map<String, Long> collectBlobSizes(List<SnapshotManifest> snapshots) {
        Map<String, Long> sizes = new HashMap<>();
        for (SnapshotManifest snapshot : snapshots) {
            if (snapshot.getRegions() != null) {
                for (RegionEntry entry : snapshot.getRegions())
                    addManifestSize(sizes, entry.getBlobPath(), entry.getSizeCompressed());
            }
            if (snapshot.getExtraFiles() != null) {
                for (FileEntry entry : snapshot.getExtraFiles())
                    addManifestSize(sizes, entry.getBlobPath(), entry.getSizeCompressed());
            }
        }
        return sizes;
    }

    private static long computeSubsetReclaim(Collection<Long> subsetEpochs,
                                             Map<Long, Set<String>> pathsByEpoch,
                                             Map<String, Integer> totalRefs,
                                             Map<String, Long> sizes) {
        Map<String, Integer> refInSubset = new HashMap<>();
        for (long epoch : subsetEpochs) {
            Set<String> paths = pathsByEpoch.get(epoch);
            if (paths == null) {
                continue;
            }
            for (String path : paths) {
                refInSubset.merge(path, 1, Math::addExact);
            }
        }
        long reclaimed = 0L;
        for (Map.Entry<String, Integer> entry : refInSubset.entrySet()) {
            String path = entry.getKey();
            if (entry.getValue().equals(totalRefs.get(path))) {
                reclaimed = Math.addExact(reclaimed, sizes.get(path));
            }
        }
        return reclaimed;
    }

    private static void addManifestSize(Map<String, Long> sizes, String path, long size) {
        if (path == null || path.isBlank())
            throw new IllegalArgumentException("Missing blob path in snapshot metadata");
        if (size < 0)
            throw new IllegalArgumentException("Negative blob size: " + path);
        Long previous = sizes.putIfAbsent(path, size);
        if (previous != null && previous != size)
            throw new IllegalArgumentException("Conflicting manifest blob sizes: " + path);
    }
}
