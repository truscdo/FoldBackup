package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.LogUtil;
import io.github.truscdo.foldbackup.core.backup.RetentionPolicy;
import io.github.truscdo.foldbackup.core.cleanup.RepositoryUsage;
import io.github.truscdo.foldbackup.core.cleanup.SnapshotCleanupPlanner;
import io.github.truscdo.foldbackup.core.cleanup.WriteSpaceBudget;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 基于单文件双压缩帧 {@code index.db}（v2）的快照仓库管理器。
 * <p>
 * 热数据（路径池、物理副本池、内容映射池、快照头与条目映射、最新快照源属性）冻结常驻内存，
 * 全程无锁并发读；历史快照源属性驻留磁盘冷帧，按需在共享读锁保护下流式解压读取。
 * 写会话与全量校验获取目录排他写锁，并做缺失保护与头部三元组一致校验。
 */
public class SnapshotStore {

    /** 快照 ID 的权威格式正则：{@code S-yyyyMMdd_HHmmss}。 */
    public static final Pattern SNAPSHOT_ID_PATTERN = Pattern.compile("S-\\d{8}_\\d{6}");
    private static final DateTimeFormatter SNAPSHOT_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT);

    private static final LogUtil LOG = LogUtil.getLogger(SnapshotStore.class);

    private final IndexStore indexStore;
    private final Path backupRoot;
    private volatile MetadataIndex metadataIndex;
    private final BlobMaintenance blobMaintenance;
    private final BackupDirectoryLock directoryLock;
    private final long lockTimeoutMillis;
    private final ThreadLocal<Integer> writeDepth = ThreadLocal.withInitial(() -> 0);
    private final ThreadLocal<SaveResult[]> pendingSaveResult = new ThreadLocal<>();

    public SnapshotStore(Path backupRoot) throws IOException {
        this(backupRoot, new IndexStore(backupRoot.resolve(RepositoryLayout.INDEX_FILE)));
    }

    SnapshotStore(Path backupRoot, IndexStore indexStore) throws IOException {
        this(backupRoot, indexStore, new BlobMaintenance(backupRoot));
    }

    SnapshotStore(Path backupRoot, IndexStore indexStore, BlobMaintenance blobMaintenance) throws IOException {
        this(backupRoot, indexStore, blobMaintenance, BackupDirectoryLock.DEFAULT_TIMEOUT_MILLIS);
    }

    SnapshotStore(Path backupRoot, IndexStore indexStore, BlobMaintenance blobMaintenance,
                  long lockTimeoutMillis) throws IOException {
        this.backupRoot = backupRoot;
        this.indexStore = indexStore;
        this.blobMaintenance = blobMaintenance;
        this.lockTimeoutMillis = Math.max(0L, lockTimeoutMillis);
        this.directoryLock = BackupDirectoryLock.forRoot(backupRoot);
        try (WriteSession ignored = beginWrite()) {
            // beginWrite 负责加锁、缺失保护与首次热加载
        }
    }

    /**
     * 加锁后校验缺失保护并刷新热索引；锁须覆盖 Blob 生成、去重查询、索引提交与 GC。
     * 可在同一线程嵌套使用，必须通过 try-with-resources 在原线程关闭。
     */
    public WriteSession beginWrite() throws IOException {
        directoryLock.lock(this, lockTimeoutMillis);
        try {
            if (writeDepth.get() == 0) {
                verifyIndexPresenceOrEmptyBlobs();
                metadataIndex = indexStore.load().freeze();
            }
            writeDepth.set(writeDepth.get() + 1);
            return new WriteSession();
        } catch (IOException | RuntimeException e) {
            try {
                directoryLock.unlock();
            } catch (IOException closeError) {
                e.addSuppressed(closeError);
            }
            throw e;
        }
    }

    /** 缺失保护：若 index.db 不存在而 blobs/ 存在任意常规有效副本文件（非 .wip），立即硬拦截。 */
    private void verifyIndexPresenceOrEmptyBlobs() throws IOException {
        Path indexFile = backupRoot.resolve(RepositoryLayout.INDEX_FILE);
        if (!Files.notExists(indexFile, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(indexFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Not a regular index file: " + indexFile);
            }
            return;
        }
        Path blobsDir = backupRoot.resolve(RepositoryLayout.BLOBS_DIR);
        if (Files.notExists(blobsDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(blobsDir) || !Files.isDirectory(blobsDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid blob directory while index.db is missing: " + blobsDir);
        }
        try (var stream = Files.walk(blobsDir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (p.equals(blobsDir)) continue;
                BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink()) {
                    throw new IOException("Symbolic link inside blobs/ while index.db is missing: " + p);
                }
                if (attrs.isRegularFile() && !p.getFileName().toString().endsWith(RepositoryLayout.WIP_SUFFIX)) {
                    throw new IOException("Index file index.db is missing while valid blob files exist in blobs/: "
                            + backupRoot.relativize(p));
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause() != null ? e.getCause() : new IOException("Failed to scan blobs/", e);
        }
    }

    /**
     * 统一空库占位：在全新空仓库首次准备写入任何物理副本前，原子落盘 0 快照空 v2 {@code index.db}。
     */
    public void ensureInitialized() throws IOException {
        try (WriteSession ignored = beginWrite()) {
            Path indexFile = backupRoot.resolve(RepositoryLayout.INDEX_FILE);
            if (Files.notExists(indexFile, LinkOption.NOFOLLOW_LINKS)) {
                metadataIndex = indexStore.saveEmptyPlaceholder();
            }
        }
    }

    public final class WriteSession implements AutoCloseable {
        private final Thread owner = Thread.currentThread();
        private boolean closed;

        private WriteSession() {}

        @Override
        public void close() throws IOException {
            if (Thread.currentThread() != owner) throw new IllegalStateException("Wrong lock owner");
            if (closed) return;
            closed = true;
            int depth = writeDepth.get() - 1;
            if (depth == 0) writeDepth.remove();
            else writeDepth.set(depth);
            directoryLock.unlock();
        }
    }

    /** Generate a display ID from the snapshot's Unix epoch seconds in the system's local time zone. */
    public static String generateSnapshotId(long epochSeconds) {
        return "S-" + SNAPSHOT_ID_TIME.format(Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault()));
    }

    /** 判断快照 ID 是否符合规定的格式。 */
    public static boolean isValidSnapshotId(String id) {
        return id != null && SNAPSHOT_ID_PATTERN.matcher(id).matches();
    }

    /** Thrown when an epoch resolved in the index has no corresponding loaded manifest. */
    public static final class MissingSnapshotManifestException extends IOException {
        public MissingSnapshotManifestException(String snapshotId) {
            super("Snapshot not found: " + snapshotId);
        }
    }

    /** Thrown when attempting to delete a pinned snapshot without unpinning it first. */
    public static final class SnapshotPinnedException extends IOException {
        private final String snapshotId;

        public SnapshotPinnedException(String snapshotId) {
            super("Snapshot is pinned: " + snapshotId + " (unpin it before deleting)");
            this.snapshotId = snapshotId;
        }

        public String snapshotId() {
            return snapshotId;
        }
    }

    /** Snapshot save outcome carrying soft-quota capacity overrun details caused by pinned snapshots. */
    public record SaveResult(long capacityOverLimitBytes, int pinnedSnapshots) {
        public static final SaveResult NONE = new SaveResult(0L, 0);
    }

    /** Resolve a user-facing snapshot ID to its unique internal epoch identity. */
    public long resolveEpoch(String snapshotId) throws IOException {
        if (!isValidSnapshotId(snapshotId)) throw new IOException("Invalid snapshot ID: " + snapshotId);
        var epoch = metadataIndex.findEpochBySnapshotId(snapshotId);
        if (epoch.isEmpty()) throw new IOException("Snapshot not found: " + snapshotId);
        return epoch.getAsLong();
    }

    /** Resolves {@code snapshotId} and returns its non-null manifest. */
    public SnapshotManifest requireSnapshot(String snapshotId) throws IOException {
        return requireSnapshot(resolveEpoch(snapshotId), snapshotId);
    }

    /** Loads the manifest for a resolved epoch and fails if absent. */
    public SnapshotManifest requireSnapshot(long epochSeconds, String snapshotId) throws IOException {
        SnapshotManifest manifest = loadSnapshot(epochSeconds);
        if (manifest == null) throw new MissingSnapshotManifestException(snapshotId);
        return manifest;
    }

    // ──────────────────────────────────────────────
    // Writes
    // ──────────────────────────────────────────────

    /** 将快照及其条目写入索引，并原子提交索引文件。 */
    public void saveSnapshot(SnapshotManifest manifest) throws IOException {
        saveSnapshot(manifest, null);
    }

    /** 在副本上新增快照并应用保留策略，一次提交后回收 blob。 */
    public void saveSnapshot(SnapshotManifest manifest, RetentionPolicy retentionPolicy) throws IOException {
        try (WriteSession ignored = beginWrite()) {
            SaveResult result = saveSnapshotLocked(manifest.copy(), retentionPolicy);
            SaveResult[] holder = pendingSaveResult.get();
            if (holder != null) {
                holder[0] = result;
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("snapshot metadata: " + e.getMessage(), e);
        }
    }

    /** 在副本上新增快照并应用保留策略，返回软配额超额告警信息（若有）。 */
    public SaveResult saveSnapshotWithResult(SnapshotManifest manifest, RetentionPolicy retentionPolicy)
            throws IOException {
        SaveResult[] holder = new SaveResult[] { SaveResult.NONE };
        SaveResult[] previous = pendingSaveResult.get();
        pendingSaveResult.set(holder);
        try {
            saveSnapshot(manifest, retentionPolicy);
            return holder[0];
        } finally {
            if (previous == null) {
                pendingSaveResult.remove();
            } else {
                pendingSaveResult.set(previous);
            }
        }
    }

    /**
     * 更新快照的保护状态（幂等）；状态未变时跳过写盘并返回 {@code false}。
     * 在 v2 仓库下直接复用热池引用并原样拷贝已压缩冷帧切片，不解压也不重压缩冷帧。
     */
    public boolean setPinned(long epochSeconds, boolean pinned) throws IOException {
        try (WriteSession ignored = beginWrite()) {
            if (metadataIndex.findHeader(epochSeconds) == null) {
                throw new MissingSnapshotManifestException(String.valueOf(epochSeconds));
            }
            MetadataIndex updated = metadataIndex.withSnapshotPinned(epochSeconds, pinned);
            if (updated == null) {
                return false;
            }
            if (metadataIndex.isFromV1()) {
                var stage = new IndexV2Compactor.WriteStage(updated);
                var compacted = stage.compactFinal(() -> IndexV2ColdCodec.ColdData.EMPTY);
                metadataIndex = indexStore.saveFull(compacted.hotIndex(), compacted.coldData(), 0L, true);
            } else {
                metadataIndex = indexStore.saveLightweight(updated, metadataIndex.headerInfo());
            }
            return true;
        }
    }

    private SaveResult saveSnapshotLocked(SnapshotManifest manifest, RetentionPolicy retentionPolicy) throws IOException {
        if (!isValidSnapshotId(manifest.getSnapshotId())) {
            throw new IOException("Invalid snapshot ID: " + manifest.getSnapshotId());
        }
        if (metadataIndex.findHeader(manifest.getEpochSeconds()) != null) {
            throw new IOException("Snapshot epoch already exists: " + manifest.getEpochSeconds());
        }
        if (metadataIndex.findEpochBySnapshotId(manifest.getSnapshotId()).isPresent()) {
            throw new IOException("Snapshot ID already exists: " + manifest.getSnapshotId());
        }

        var stage = new IndexV2Compactor.WriteStage(metadataIndex);
        stage.addSnapshot(manifest);

        // 清理崩溃遗留的 index.db.tmp，避免被 RepositoryUsage 计入 plannedBytes 导致保留策略静默过删。
        long discardedTempBytes = indexStore.discardTemporary();
        if (discardedTempBytes > 0) {
            LOG.info("Discarded stale temporary index ({} bytes) before retention planning", discardedTempBytes);
        }

        long newEntryCount = (manifest.getRegions() != null ? manifest.getRegions().size() : 0L)
                + (manifest.getExtraFiles() != null ? manifest.getExtraFiles().size() : 0L);
        CleanupAssessment cleanup = planCleanup(stage, retentionPolicy, newEntryCount, manifest.getEpochSeconds());
        SnapshotCleanupPlanner.Plan plan = cleanup != null ? cleanup.plan() : null;
        int pinnedCount = countPinnedSnapshots(stage.headers());
        List<Long> expiredEpochs = List.of();
        boolean allowCapacityOverLimit = false;
        if (plan != null) {
            SnapshotCleanupPlanner.Deletion newSnapshotDeletion = findDeletion(plan, manifest.getEpochSeconds());
            if (newSnapshotDeletion != null) {
                if (pinnedCount == 0 || newSnapshotDeletion.reasons().contains(SnapshotCleanupPlanner.Reason.AGE)) {
                    throw new IOException("Backup not committed: new snapshot cannot fit retention limits: "
                            + manifest.getSnapshotId());
                }
                List<Long> epochsWithoutNew = plan.snapshotEpochs().stream()
                        .filter(epoch -> epoch != manifest.getEpochSeconds())
                        .toList();
                long reclaimedWithoutNew = epochsWithoutNew.isEmpty()
                        ? 0L
                        : SnapshotReclamationEstimator
                                .estimateSubsetDeletion(cleanup.planningView(), epochsWithoutNew, 0L)
                                .totalReclaimBytes();
                long estimatedFreeAfterOldDeletions = Math.addExact(cleanup.freeAfterCommit(), reclaimedWithoutNew);
                if (retentionPolicy.freeSpaceDeficit(estimatedFreeAfterOldDeletions) > 0) {
                    throw new IOException("Backup not committed: insufficient free space even after deleting all "
                            + "unpinned snapshots (" + pinnedCount + " pinned snapshot(s) protected): "
                            + manifest.getSnapshotId());
                }
                expiredEpochs = epochsWithoutNew;
                allowCapacityOverLimit = true;
            } else {
                expiredEpochs = plan.snapshotEpochs();
                if (!plan.targetSatisfied() && pinnedCount > 0) {
                    long estimatedFreeAfterDeletions = Math.addExact(cleanup.freeAfterCommit(), plan.reclaimedBytes());
                    if (retentionPolicy.freeSpaceDeficit(estimatedFreeAfterDeletions) > 0) {
                        throw new IOException("Backup not committed: insufficient free space even after deleting all "
                                + "unpinned snapshots (" + pinnedCount + " pinned snapshot(s) protected): "
                                + manifest.getSnapshotId());
                    }
                    allowCapacityOverLimit = true;
                }
            }
        }

        // 移除全部待淘汰快照后，统一仅执行唯一一次热冷联合 GC 与编码压缩
        SaveResult[] resultHolder = new SaveResult[] { SaveResult.NONE };
        boolean softQuotaAllowed = allowCapacityOverLimit;
        boolean skipPostCommitBlobWalk = expiredEpochs.isEmpty()
                && cleanup != null
                && cleanup.usage().unreferencedFiles() == 0
                && !overridesDeleteOrphansDetailed();
        PostCommitHandler postCommit = plan != null
                ? () -> {
                    BlobMaintenance.GcResult gc;
                    RepositoryUsage verifiedUsage;
                    if (skipPostCommitBlobWalk) {
                        gc = new BlobMaintenance.GcResult(0, 0, 0, true);
                        verifiedUsage = RepositoryUsage.fromBlobsBytes(backupRoot, cleanup.usage().blobsBytes());
                    } else if (!overridesDeleteOrphansDetailed()) {
                        BlobMaintenance.CleanupAndUsage merged =
                                blobMaintenance.deleteOrphansAndMeasureUsage(metadataIndex.collectLiveBlobSizes());
                        gc = logGcResult(merged.gc());
                        verifiedUsage = merged.usage();
                    } else {
                        gc = collectGarbageDetailedLocked();
                        verifiedUsage = RepositoryUsage.read(backupRoot, metadataIndex);
                    }
                    resultHolder[0] = verifyCleanup(retentionPolicy, plan, gc, verifiedUsage, softQuotaAllowed);
                    return gc;
                }
                : null;
        removeAndCommit(stage, expiredEpochs, manifest, postCommit);
        return resultHolder[0];
    }

    private boolean overridesDeleteOrphansDetailed() {
        if (blobMaintenance.getClass() == BlobMaintenance.class) {
            return false;
        }
        try {
            return blobMaintenance.getClass().getMethod("deleteOrphansDetailed", java.util.Set.class)
                    .getDeclaringClass() != BlobMaintenance.class;
        } catch (NoSuchMethodException e) {
            return true;
        }
    }

    private static int countPinnedSnapshots(List<SnapshotHeader> headers) {
        int count = 0;
        for (SnapshotHeader h : headers) {
            if (h.pinned()) count++;
        }
        return count;
    }

    private static SnapshotCleanupPlanner.Deletion findDeletion(SnapshotCleanupPlanner.Plan plan, long epochSeconds) {
        for (SnapshotCleanupPlanner.Deletion deletion : plan.deletions()) {
            if (deletion.epochSeconds() == epochSeconds) {
                return deletion;
            }
        }
        return null;
    }

    /** 明确区分快照已提交但回收未完成，调用者不可将其视为未生成备份立即重试。 */
    public static final class CommittedCleanupException extends IOException {
        private final long epochSeconds;
        private final String snapshotId;
        public CommittedCleanupException(long epochSeconds, String snapshotId, Throwable cause) {
            super("Snapshot " + snapshotId + " committed, but cleanup verification failed: " + cause.getMessage(), cause);
            this.epochSeconds = epochSeconds;
            this.snapshotId = snapshotId;
        }
        public long epochSeconds() { return epochSeconds; }
        public String snapshotId() { return snapshotId; }
    }

    /** 写入新 blob 前检查空间并确保空库占位已原子落盘；外层写锁应持续覆盖后续扫描与提交。 */
    public long prepareBackup() throws IOException {
        try (WriteSession ignored = beginWrite()) {
            ensureInitialized();
            long indexBytes = Files.size(backupRoot.resolve(RepositoryLayout.INDEX_FILE));
            new WriteSpaceBudget(backupRoot, indexBytes, 0).check();
            return indexBytes;
        }
    }

    private record CleanupAssessment(
            SnapshotCleanupPlanner.Plan plan, long freeAfterCommit, MetadataIndex planningView,
            RepositoryUsage.DetailedUsage usage) {}

    private CleanupAssessment planCleanup(
            IndexV2Compactor.WriteStage stage, RetentionPolicy policy,
            long newEntryCount, long newSnapshotEpoch) throws IOException {
        if (policy == null || !policy.hasActiveRules()) return null;
        MetadataIndex planningView = stage.buildPlanningView();
        RepositoryUsage.DetailedUsage detailed = RepositoryUsage.readDetailed(backupRoot, planningView);
        RepositoryUsage usage = detailed.usage();
        long conservativeDelta = Math.max(256L, Math.multiplyExact(newEntryCount, 64L));
        long estNextIndexBytes = Math.addExact(usage.indexBytes(), conservativeDelta);
        long plannedBytes = Math.addExact(usage.totalBytes() - usage.indexBytes(), estNextIndexBytes);
        long freeAfterCommit = Math.max(0L, usage.usableBytes() - conservativeDelta);
        return new CleanupAssessment(
                policy.plan(planningView, plannedBytes, freeAfterCommit,
                        System.currentTimeMillis() / 1000L, newSnapshotEpoch, ZoneId.systemDefault()),
                freeAfterCommit,
                planningView,
                detailed);
    }

    private SaveResult verifyCleanup(RetentionPolicy policy, SnapshotCleanupPlanner.Plan plan,
                                     BlobMaintenance.GcResult gc, RepositoryUsage usage,
                                     boolean allowCapacityOverLimit) throws IOException {
        if (plan == null) return SaveResult.NONE;
        var headers = metadataIndex.getSnapshotHeaders();
        long oldest = headers.stream().mapToLong(SnapshotHeader::epochSeconds).min().orElse(0);
        long newest = headers.stream().mapToLong(SnapshotHeader::epochSeconds).max().orElse(0);
        LOG.info("Cleanup: deletions={}, expectedBytes={}, actualBytes={}, repositoryBytes={}, usableBytes={}, "
                        + "remainingSnapshots={}, oldestEpochSeconds={}, newestEpochSeconds={}, gc={}",
                plan.deletions(), plan.reclaimedBytes(), gc.reclaimedBytes(), usage.totalBytes(),
                usage.usableBytes(), headers.size(), oldest, newest, gc);
        long capacityDeficit = policy.capacityDeficit(usage.totalBytes());
        long freeSpaceDeficit = policy.freeSpaceDeficit(usage.usableBytes());
        if (!gc.isClean() || freeSpaceDeficit > 0) {
            throw new IOException("Cleanup incomplete: capacity deficit=" + capacityDeficit
                    + ", free-space deficit=" + freeSpaceDeficit + ", gc=" + gc);
        }
        if (capacityDeficit > 0) {
            if (!allowCapacityOverLimit) {
                throw new IOException("Cleanup incomplete: capacity deficit=" + capacityDeficit
                        + ", free-space deficit=" + freeSpaceDeficit + ", gc=" + gc);
            }
            int pinnedSnapshots = countPinnedSnapshots(headers);
            LOG.warn("Repository size exceeds maxSize limit by {} bytes after cleanup due to {} pinned snapshot(s); "
                    + "snapshot committed under soft quota", capacityDeficit, pinnedSnapshots);
            return new SaveResult(capacityDeficit, pinnedSnapshots);
        }
        return SaveResult.NONE;
    }

    @FunctionalInterface
    private interface PostCommitHandler {
        BlobMaintenance.GcResult run() throws IOException;
    }

    private BlobMaintenance.GcResult removeAndCommit(
            IndexV2Compactor.WriteStage stage,
            Collection<Long> epochsToRemove,
            SnapshotManifest committedManifest,
            PostCommitHandler postCommit
    ) throws IOException {
        for (long epoch : epochsToRemove) {
            stage.removeSnapshot(epoch);
        }
        if (stage.isModified()) {
            commitStage(stage);
        }
        try {
            if (postCommit != null) {
                return postCommit.run();
            }
            return collectGarbageDetailedLocked();
        } catch (IOException | RuntimeException e) {
            if (committedManifest != null) {
                throw new CommittedCleanupException(
                        committedManifest.getEpochSeconds(), committedManifest.getSnapshotId(), e);
            }
            throw e;
        }
    }

    private void commitStage(IndexV2Compactor.WriteStage stage) throws IOException {
        boolean upgradingFromV1 = metadataIndex.isFromV1();
        long prevGen = (!upgradingFromV1 && metadataIndex.headerInfo() != null)
                ? metadataIndex.headerInfo().generation()
                : 0L;
        var compacted = stage.compactFinal(() -> indexStore.loadFullColdForReorg(metadataIndex));
        metadataIndex = indexStore.saveFull(compacted.hotIndex(), compacted.coldData(), prevGen, upgradingFromV1);
    }

    /** 从索引删除一个快照，并回收不再引用的 metadata 与 blob；返回 GC 结果以暴露清理未完成状态。 */
    public BlobMaintenance.GcResult deleteSnapshot(long epochSeconds) throws IOException {
        return deleteSnapshots(List.of(epochSeconds));
    }

    /** 批量删除快照并执行一次联合 GC 与 blob 垃圾回收；返回 GC 结果以暴露清理未完成状态。 */
    public BlobMaintenance.GcResult deleteSnapshots(Collection<Long> snapshotEpochs) throws IOException {
        try (WriteSession ignored = beginWrite()) {
            for (long epoch : snapshotEpochs) {
                SnapshotHeader header = metadataIndex.findHeader(epoch);
                if (header != null && header.pinned()) {
                    throw new SnapshotPinnedException(header.snapshotId());
                }
            }
            var stage = new IndexV2Compactor.WriteStage(metadataIndex);
            return removeAndCommit(stage, snapshotEpochs, null, null);
        }
    }

    /** 按当前已提交索引重试 Blob GC；不写索引，失败文件留待下次重试。 */
    public int collectGarbage() throws IOException {
        try (WriteSession ignored = beginWrite()) {
            return collectGarbageLocked();
        }
    }

    private int collectGarbageLocked() {
        return collectGarbageDetailedLocked().deletedFiles();
    }

    public BlobMaintenance.GcResult collectGarbageDetailed() throws IOException {
        try (WriteSession ignored = beginWrite()) {
            return collectGarbageDetailedLocked();
        }
    }

    private BlobMaintenance.GcResult collectGarbageDetailedLocked() {
        return logGcResult(blobMaintenance.deleteOrphansDetailed(metadataIndex.collectAllBlobPaths()));
    }

    private static BlobMaintenance.GcResult logGcResult(BlobMaintenance.GcResult result) {
        if (!result.isClean())
            LOG.warn("Blob GC incomplete: {}", result);
        else if (result.deletedFiles() > 0)
            LOG.info("Blob GC: {}", result);
        return result;
    }

    /**
     * 独立只读全量完整性校验：在目录锁保护下绕过进程内缓存，
     * 端到端校验文件头、热帧、冷帧与文件尾。
     */
    public void verifyIndex() throws IOException {
        directoryLock.lock(this, lockTimeoutMillis);
        try {
            verifyIndexPresenceOrEmptyBlobs();
            indexStore.verifyFull();
        } finally {
            directoryLock.unlock();
        }
    }

    // ──────────────────────────────────────────────
    // Reads (热查询零冷帧读盘，历史完整清单按需提取)
    // ──────────────────────────────────────────────

    /** 返回按最新优先排列的全部快照 ID（直读热头，零冷帧读取）。 */
    public List<String> listSnapshots() {
        List<SnapshotHeader> headers = metadataIndex.getSnapshotHeaders();
        List<String> ids = new ArrayList<>(headers.size());
        for (SnapshotHeader h : headers) {
            ids.add(h.snapshotId());
        }
        return ids;
    }

    /** 返回按最新优先排列的全部不可变快照头（零冷帧读取、零拷贝）。 */
    public List<SnapshotHeader> listSnapshotHeaders() {
        return metadataIndex.getSnapshotHeaders();
    }

    /** 按 Epoch 秒直查不可变快照头（零冷帧读取）。 */
    public SnapshotHeader findSnapshotHeader(long epochSeconds) {
        return metadataIndex.findHeader(epochSeconds);
    }

    /** 返回内存中的全部快照清单，顺序为最新优先（按需拼装冷元数据；列表/统计等请使用热头接口）。 */
    public List<SnapshotManifest> loadAllSnapshots() throws IOException {
        List<SnapshotHeader> headers = metadataIndex.getSnapshotHeaders();
        List<SnapshotManifest> result = new ArrayList<>(headers.size());
        for (SnapshotHeader h : headers) {
            SnapshotManifest m = loadSnapshot(h.epochSeconds());
            if (m != null) result.add(m);
        }
        return result;
    }

    /**
     * 按 Epoch 秒返回完整快照清单。
     * 最新快照与 v1 快照直接由热缓存构建；v2 历史快照在共享读锁保护下按需流式读取冷帧后立即释放临时内存。
     */
    public SnapshotManifest loadSnapshot(long epochSeconds) throws IOException {
        MetadataIndex current = metadataIndex;
        int idx = current.findSnapshotIndex(epochSeconds);
        if (idx < 0) return null;
        if (idx == 0) return current.materializeLatestSnapshot();
        if (current.isFromV1()) {
            return current.materializeSnapshot(idx, current.v1ColdData().sourceMetadataBySnap()[idx]);
        }

        directoryLock.lockRead(lockTimeoutMillis);
        try {
            MetadataIndex latest = metadataIndex;
            int latestIdx = latest.findSnapshotIndex(epochSeconds);
            if (latestIdx < 0) return null;
            if (latestIdx == 0) return latest.materializeLatestSnapshot();
            if (latest.isFromV1()) {
                return latest.materializeSnapshot(latestIdx, latest.v1ColdData().sourceMetadataBySnap()[latestIdx]);
            }
            return indexStore.loadHistoricalSnapshot(latest, epochSeconds);
        } finally {
            directoryLock.unlockRead();
        }
    }

    /** 返回最新快照清单；仓库为空时返回 {@code null}（直读热缓存，零磁盘 I/O）。 */
    public SnapshotManifest loadLatestSnapshot() {
        return metadataIndex.materializeLatestSnapshot();
    }

    /** 返回当前已提交的只读稳定热索引；长期使用者应在每次查询时重新获取。 */
    public MetadataIndex getIndex() {
        return metadataIndex;
    }

    /** 返回 {@code index.db} 的单文件字节大小（不扫描 {@code blobs/}）；文件不存在或读取异常时计 0。 */
    public long indexFileSizeBytes() {
        Path indexFile = backupRoot.resolve(RepositoryLayout.INDEX_FILE);
        try {
            return Files.exists(indexFile) ? Files.size(indexFile) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }
}
