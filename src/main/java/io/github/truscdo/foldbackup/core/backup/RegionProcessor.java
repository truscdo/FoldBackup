package io.github.truscdo.foldbackup.core.backup;

import io.github.truscdo.foldbackup.core.HashUtil;
import io.github.truscdo.foldbackup.core.LogUtil;
import io.github.truscdo.foldbackup.core.store.FileEntry;
import io.github.truscdo.foldbackup.core.store.RegionEntry;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import io.github.truscdo.foldbackup.core.store.BlobStore;
import io.github.truscdo.foldbackup.core.store.MetadataIndex;
import io.github.truscdo.foldbackup.core.store.EntryMetadata;
import io.github.truscdo.foldbackup.core.store.SourceMetadata;
import io.github.truscdo.foldbackup.core.format.AnvilFormat;
import io.github.truscdo.foldbackup.core.format.LrhFormat;
import io.github.truscdo.foldbackup.core.format.McaStream;
import io.github.truscdo.foldbackup.core.format.RegionStream;
import io.github.truscdo.foldbackup.core.format.ZstdStream;
import io.github.truscdo.foldbackup.core.format.McaHasher;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Scans a Minecraft world directory and produces snapshot region/file entries.
 * <p>
 * Traversal and processing are decoupled by {@link BoundedWork}: files are
 * submitted while the tree is visited, the in-flight window is bounded, and
 * results are sorted deterministically by path when finalized. No path list,
 * full file, full region or compressed buffer is retained.
 * <p>
 * Regions and regular files use source metadata from the latest snapshot for
 * a path fast path, then a path-independent XXH3-128 content identity for blob
 * reuse. Region content identity excludes timestamps through {@link RegionStream}.
 */
public class RegionProcessor {

    private static final LogUtil LOG = LogUtil.getLogger(RegionProcessor.class);

    private final BlobStore blobStore;
    private final int compressionLevel;
    private final java.util.function.Supplier<MetadataIndex> indexSupplier;
    private final BackupFilter backupFilter;
    private final int regionThreads;
    private final long regionMemoryLimitMB;

    /**
     * @param metadataIndex in-memory index for contentHash dedup lookups;
     *                      may be {@code null} when no content index is available
     */
    public RegionProcessor(BlobStore blobStore, int compressionLevel,
            MetadataIndex metadataIndex) {
        this(blobStore, compressionLevel, metadataIndex, BackupFilter.defaults(), 0, 0);
    }

    /**
     * @param metadataIndex in-memory index for contentHash dedup lookups;
     *                      may be {@code null} when no content index is available
     * @param backupFilter  backup target filter (glob rules); {@code null} falls
     *                      back to {@link BackupFilter#defaults()}
     */
    public RegionProcessor(BlobStore blobStore, int compressionLevel,
            MetadataIndex metadataIndex, BackupFilter backupFilter) {
        this(blobStore, compressionLevel, metadataIndex, backupFilter, 0, 0);
    }

    /**
     * Create a region processor with adaptive resource limits.
     *
     * @param regionThreads       CPU worker count; zero selects automatic mode
     * @param regionMemoryLimitMB in-flight region memory limit; zero selects
     *                            automatic mode
     */
    public RegionProcessor(BlobStore blobStore, int compressionLevel,
            MetadataIndex metadataIndex, BackupFilter backupFilter,
            int regionThreads, long regionMemoryLimitMB) {
        this(() -> metadataIndex, blobStore, compressionLevel, backupFilter,
                regionThreads, regionMemoryLimitMB);
    }

    /**
     * Query the store's current committed index, including after later
     * saves/deletions.
     */
    public RegionProcessor(java.util.function.Supplier<MetadataIndex> indexSupplier,
            BlobStore blobStore, int compressionLevel) {
        this(indexSupplier, blobStore, compressionLevel, BackupFilter.defaults(), 0, 0);
    }

    /** Create a processor backed by a replaceable committed index. */
    public RegionProcessor(java.util.function.Supplier<MetadataIndex> indexSupplier,
            BlobStore blobStore, int compressionLevel, BackupFilter backupFilter,
            int regionThreads, long regionMemoryLimitMB) {
        this.blobStore = blobStore;
        this.compressionLevel = compressionLevel;
        this.indexSupplier = java.util.Objects.requireNonNull(indexSupplier);
        this.backupFilter = backupFilter != null ? backupFilter : BackupFilter.defaults();
        this.regionThreads = Math.max(0, regionThreads);
        this.regionMemoryLimitMB = Math.max(0, regionMemoryLimitMB);
    }

    /**
     * Scan a world directory and produce snapshot entries.
     *
     * @param worldDir      the Minecraft world directory
     * @param latestSnapshot most recently committed snapshot, or {@code null}
     *                       for an initial backup
     * @return scan result with region and file entries
     */
    public ScanResult scanWorld(Path worldDir, SnapshotManifest latestSnapshot,
            Consumer<ScanEvent> progressCallback) throws IOException {
        return scanWorld(worldDir, latestSnapshot, progressCallback, "standalone");
    }

    public ScanResult scanWorld(Path worldDir, SnapshotManifest latestSnapshot,
            Consumer<ScanEvent> progressCallback, String snapshotId) throws IOException {
        if (!Files.isDirectory(worldDir))
            throw new IOException("World directory does not exist: " + worldDir);
        ScanResult result = new ScanResult();
        Map<String, RegionEntry> latestRegions = buildRegionMap(latestSnapshot);
        Map<String, FileEntry> latestFiles = buildFileMap(latestSnapshot);
        Map<String, Long> verifiedBlobs = new ConcurrentHashMap<>();
        DedupStats stats = new DedupStats(snapshotId, latestSnapshot != null);
        long memory = BackupResourceBudget.memoryBudgetBytes(regionMemoryLimitMB, Runtime.getRuntime().maxMemory(),
                Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory());
        var quota = BackupResourceBudget.modRegionQuota(Integer.MAX_VALUE, memory, 0,
                BackupResourceBudget.compressTaskBytes(compressionLevel),
                Runtime.getRuntime().availableProcessors(), regionThreads);
        final Object progressLock = new Object();
        try (var work = new BoundedWork<ScanResult>(quota, partial -> {
            blobStore.checkBackupWrites();
            for (var entry : partial.getRegions())
                result.addRegion(entry);
            for (var entry : partial.getFiles())
                result.addFile(entry);
            result.getErrors().addAll(partial.getErrors());
            result.changedRegions += partial.changedRegions;
            result.unchangedRegions += partial.unchangedRegions;
            result.changedFiles += partial.changedFiles;
            result.unchangedFiles += partial.unchangedFiles;
            result.newBytes += partial.newBytes;
        })) {
            Deque<DirBuffer> dirStack = new ArrayDeque<>();
            Files.walkFileTree(worldDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(worldDir) && backupFilter.skipDirectory(worldDir.relativize(dir))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    dirStack.push(new DirBuffer());
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    String name = file.getFileName().toString();
                    // .mcc 必须在空文件与过滤器检查之前收集，保证与 findMccFilesForRegion / RestoreChecker 语义一致
                    if (name.endsWith(".mcc")) {
                        DirBuffer current = dirStack.peek();
                        if (current != null) {
                            current.mccFiles.add(file);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    if (attrs.size() == 0)
                        return FileVisitResult.CONTINUE;
                    String relative = worldDir.relativize(file).toString().replace('\\', '/');
                    if (backupFilter.skipFile(relative))
                        return FileVisitResult.CONTINUE;
                    AnvilFormat.RegionCoords coords = AnvilFormat.tryParseRegionFileName(name);
                    if (coords != null) {
                        DirBuffer current = dirStack.peek();
                        if (current != null) {
                            current.regions.add(new PendingRegion(file, relative, coords));
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    submitExtraFile(work, file, relative, latestFiles, verifiedBlobs, stats, progressCallback,
                            progressLock);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    DirBuffer buffer = dirStack.poll();
                    if (exc != null) {
                        throw exc;
                    }
                    if (buffer != null && !buffer.regions.isEmpty()) {
                        McaHasher.MccDirectoryIndex mccIndex = McaHasher.indexMccDirectoryFiles(buffer.mccFiles);
                        buffer.regions.sort(Comparator.comparing(PendingRegion::relative));
                        for (PendingRegion pending : buffer.regions) {
                            submitRegion(work, worldDir, pending.file(), pending.relative(), pending.coords(),
                                    mccIndex, latestRegions, verifiedBlobs, stats, progressCallback, progressLock);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            work.finish();
            blobStore.checkBackupWrites();
            result.finalizeResult();
            return result;
        } finally {
            stats.log();
        }
    }

    private void submitRegion(BoundedWork<ScanResult> work, Path worldDir, Path file, String relative,
            AnvilFormat.RegionCoords coords, McaHasher.MccDirectoryIndex mccIndex,
            Map<String, RegionEntry> latestRegions, Map<String, Long> verifiedBlobs,
            DedupStats stats, Consumer<ScanEvent> progressCallback,
            Object progressLock) throws IOException {
        emitProgress(progressCallback, progressLock, new ScanEvent.Region(relative));
        work.submit(() -> {
            ScanResult partial = new ScanResult();
            partial.path = relative;
            partial.regionTask = true;
            boolean succeeded = false;
            try {
                blobStore.checkBackupWrites();
                RegionOutcome outcome = processRegionFile(worldDir, file, relative, coords, mccIndex, latestRegions,
                        verifiedBlobs, stats);
                partial.addRegion(outcome.entry());
                if (outcome.changed())
                    partial.changedRegions++;
                else
                    partial.unchangedRegions++;
                partial.newBytes += outcome.newBytes();
                succeeded = true;
            } catch (Exception e) {
                partial.addError(relative, e);
                stats.errors.increment();
                LOG.warn("Failed to process file: " + relative, e);
            } finally {
                // 直接在 worker 完成时触发进度事件，避免 BoundedWork 队头大文件阻塞后续已完成任务的进度更新与看门狗续期。
                emitProgress(progressCallback, progressLock,
                        new ScanEvent.Completed(relative, true, !succeeded));
            }
            return partial;
        });
    }

    private void submitExtraFile(BoundedWork<ScanResult> work, Path file, String relative,
            Map<String, FileEntry> latestFiles, Map<String, Long> verifiedBlobs,
            DedupStats stats, Consumer<ScanEvent> progressCallback,
            Object progressLock) throws IOException {
        emitProgress(progressCallback, progressLock, new ScanEvent.File(relative));
        work.submit(() -> {
            ScanResult partial = new ScanResult();
            partial.path = relative;
            partial.regionTask = false;
            boolean succeeded = false;
            try {
                blobStore.checkBackupWrites();
                processExtraFile(file, relative, latestFiles, verifiedBlobs, partial, stats);
                succeeded = true;
            } catch (Exception e) {
                partial.addError(relative, e);
                stats.errors.increment();
                LOG.warn("Failed to process file: " + relative, e);
            } finally {
                emitProgress(progressCallback, progressLock,
                        new ScanEvent.Completed(relative, false, !succeeded));
            }
            return partial;
        });
    }

    private record PendingRegion(Path file, String relative, AnvilFormat.RegionCoords coords) {}

    private static final class DirBuffer {
        final List<PendingRegion> regions = new ArrayList<>();
        final List<Path> mccFiles = new ArrayList<>();
    }

    private record MetadataSample(SourceMetadata metadata, boolean tainted) {}

    private static void emitProgress(Consumer<ScanEvent> callback, Object lock, ScanEvent event) {
        if (callback == null)
            return;
        synchronized (lock) {
            callback.accept(event);
        }
    }

    public BlobStore.WriteScope beginBackupWrites(long indexBytes, long maxBlobBytes) {
        return blobStore.beginBackupWrites(indexBytes, maxBlobBytes);
    }

    public ScanResult scanWorld(Path worldDir, SnapshotManifest latestSnapshot) throws IOException {
        return scanWorld(worldDir, latestSnapshot, null);
    }

    // ──────────────────────────────────────────────
    // Region processing
    // ──────────────────────────────────────────────

    private RegionOutcome processRegionFile(Path worldDir, Path mcaPath, String relPath,
            AnvilFormat.RegionCoords coords, McaHasher.MccDirectoryIndex mccIndex,
            Map<String, RegionEntry> latestRegions, Map<String, Long> verifiedBlobs,
            DedupStats stats) throws IOException {
        List<Path> indexedMccs = mccIndex.forRegion(coords.x(), coords.z());
        MetadataSample beforeSample = regionSourceMetadata(worldDir, mcaPath, indexedMccs);
        SourceMetadata before = beforeSample.metadata();
        RegionEntry previous = latestRegions.get(relPath);
        // 保存已暂停且并发修改由后续 hash 后的 changedDuringRead（afterCheck）兜底，无需二次重读复核
        if (!beforeSample.tainted() && previous != null && !previous.getSourceMetadata().isEmpty()
                && previous.getSourceMetadata().equals(before)
                && blobExistsCached(previous.getBlobPath(), verifiedBlobs)) {
            stats.metadataHits.increment();
            return RegionOutcome.success(new RegionEntry(relPath, previous.getContentHash(), previous.getBlobPath(),
                    previous.getSizeCompressed(), metadataSize(before), before), false, 0);
        }
        long sourceBytes = metadataSize(before);
        AtomicBoolean unexpectedMcc = new AtomicBoolean(false);
        Consumer<Path> mccObserver = externalPath -> {
            Path externalFileName = externalPath.getFileName();
            if (externalFileName == null) {
                unexpectedMcc.set(true);
                return;
            }
            String externalName = externalFileName.toString();
            for (Path known : indexedMccs) {
                Path knownName = known.getFileName();
                if (knownName != null && knownName.toString().equals(externalName)) {
                    return;
                }
            }
            unexpectedMcc.set(true);
        };
        long start = System.nanoTime();
        RegionStream.Summary checked = RegionStream.inspect(McaStream.source(mcaPath, mccObserver));
        long hashMs = (System.nanoTime() - start) / 1_000_000;
        String checkedHash = HashUtil.bytesToHex(checked.hash());
        ExistingBlob existing = findExistingBlob(EntryMetadata.Type.REGION, checkedHash, verifiedBlobs);
        stats.checks.increment();
        stats.hashMs.add(hashMs);
        MetadataSample afterCheckSample = regionSourceMetadata(worldDir, mcaPath, indexedMccs);
        SourceMetadata afterCheck = afterCheckSample.metadata();
        boolean changedDuringRead = beforeSample.tainted() || afterCheckSample.tainted()
                || unexpectedMcc.get() || !before.equals(afterCheck);
        if (existing != null) {
            stats.hits.increment();
            if (changedDuringRead)
                LOG.warn("backup_source_changed path={} kind=region action=record_content", quote(relPath));
            return RegionOutcome.success(new RegionEntry(relPath, checkedHash, existing.path(),
                    existing.size(), sourceBytes, changedDuringRead ? SourceMetadata.empty() : afterCheck), true, 0);
        }
        stats.misses.increment();
        start = System.nanoTime();
        try (var session = blobStore.newWriteSession()) {
            RegionStream.Summary actual = LrhFormat.write(session.channel(), McaStream.source(mcaPath, mccObserver),
                    compressionLevel);
            boolean changed = !checked.same(actual) || changedDuringRead || unexpectedMcc.get();
            SourceMetadata afterWrite = SourceMetadata.empty();
            try {
                MetadataSample afterWriteSample = regionSourceMetadata(worldDir, mcaPath, indexedMccs);
                afterWrite = afterWriteSample.metadata();
                changed |= afterWriteSample.tainted() || !afterCheck.equals(afterWrite);
            } catch (IOException e) {
                changed = true;
                LOG.warn("Unable to recheck source metadata: " + quote(relPath), e);
            }
            String actualHash = HashUtil.bytesToHex(actual.hash());
            if (changed)
                LOG.warn("backup_source_changed path={} kind=region action=commit_actual", quote(relPath));
            BlobStore.Commit commit = session.commit(actualHash, "lrh");
            verifiedBlobs.putIfAbsent(commit.path(), commit.size());
            long writeMs = (System.nanoTime() - start) / 1_000_000;
            stats.writeMs.add(writeMs);
            return RegionOutcome.success(new RegionEntry(relPath, actualHash, commit.path(),
                    commit.size(), sourceBytes, changed ? SourceMetadata.empty() : afterWrite), true,
                    commit.created() ? commit.size() : 0);
        }
    }

    private static MetadataSample regionSourceMetadata(Path worldDir, Path path, List<Path> indexedMccs)
            throws IOException {
        List<SourceMetadata.SourceFile> files = new ArrayList<>(1 + indexedMccs.size());
        Path relativeMca = worldDir.relativize(path);
        files.add(SourceMetadata.SourceFile.of(relativeMca.toString().replace('\\', '/'),
                Files.readAttributes(path, BasicFileAttributes.class)));
        boolean tainted = false;
        for (Path mcc : indexedMccs) {
            try {
                files.add(SourceMetadata.SourceFile.of(worldDir.relativize(mcc).toString().replace('\\', '/'),
                        Files.readAttributes(mcc, BasicFileAttributes.class)));
            } catch (NoSuchFileException e) {
                // 索引构建后至 worker 采集前该 .mcc 已被删除：忽略并标记为脏，跳过快路径且不缓存元数据
                tainted = true;
            }
        }
        return new MetadataSample(new SourceMetadata(files), tainted);
    }

    private static long metadataSize(SourceMetadata metadata) {
        return metadata.files().stream().mapToLong(SourceMetadata.SourceFile::size).sum();
    }

    // ──────────────────────────────────────────────
    // Extra file processing
    // ──────────────────────────────────────────────

    private void processExtraFile(Path file, String relPath,
            Map<String, FileEntry> latestFiles, Map<String, Long> verifiedBlobs,
            ScanResult result, DedupStats stats) throws IOException {
        SourceMetadata before = SourceMetadata.of(relPath, Files.readAttributes(file, BasicFileAttributes.class));
        FileEntry previous = latestFiles.get(relPath);
        // 并发修改竞态由后续 hash 后的 changedDuringRead（afterHash）兜底，无需二次 readAttributes 复核
        if (previous != null && !previous.getSourceMetadata().isEmpty()
                && previous.getSourceMetadata().equals(before)
                && blobExistsCached(previous.getBlobPath(), verifiedBlobs)) {
            stats.fileMetadataHits.increment();
            result.addFile(new FileEntry(
                    relPath, previous.getSourceHash(), previous.getBlobPath(),
                    previous.getSizeCompressed(), previous.getSizeUncompressed(), before));
            result.unchangedFiles++;
            return;
        }

        var inspected = inspectExtraFile(file);
        stats.fileChecks.increment();
        String hash = inspected.hash();
        SourceMetadata afterHash = SourceMetadata.of(relPath, Files.readAttributes(file, BasicFileAttributes.class));
        long size = inspected.length();
        boolean changedDuringRead = !before.equals(afterHash) || size != afterHash.files().get(0).size();

        ExistingBlob existing = findExistingBlob(EntryMetadata.Type.FILE, hash, verifiedBlobs);
        if (existing != null) {
            stats.fileHits.increment();
            result.addFile(new FileEntry(
                    relPath, hash, existing.path(),
                    existing.size(), size, changedDuringRead ? SourceMetadata.empty() : afterHash));
            if (changedDuringRead)
                LOG.warn("backup_source_changed path={} kind=file action=record_content", quote(relPath));
            result.changedFiles++;
            return;
        }

        stats.fileMisses.increment();
        try (var session = blobStore.newWriteSession(); var input = Files.newInputStream(file)) {
            var actual = ZstdStream.write(input, session.output(), compressionLevel);
            SourceMetadata afterWrite = SourceMetadata.of(relPath, Files.readAttributes(file, BasicFileAttributes.class));
            boolean changed = changedDuringRead || !hash.equals(actual.hash()) || size != actual.length()
                    || !afterHash.equals(afterWrite);
            if (changed)
                LOG.warn("backup_source_changed path={} kind=file action=commit_actual", quote(relPath));
            var commit = session.commit(actual.hash(), "zst");
            verifiedBlobs.putIfAbsent(commit.path(), commit.size());
            result.addFile(new FileEntry(relPath, actual.hash(), commit.path(), commit.size(), actual.length(),
                    changed ? SourceMetadata.empty() : afterWrite));
            result.changedFiles++;
            if (commit.created())
                result.newBytes += commit.size();
        }
    }

    // ──────────────────────────────────────────────
    // Content-hash dedup (verified once per scan)
    // ──────────────────────────────────────────────

    McaHasher.FileHash inspectExtraFile(Path file) throws IOException {
        return McaHasher.inspectFile(file);
    }

    private record ExistingBlob(String path, long size) {}

    private boolean blobExistsCached(String blobPath, Map<String, Long> verifiedBlobs) throws IOException {
        return probeVerifiedBlob(blobPath, verifiedBlobs) >= 0L;
    }

    /**
     * Checks whether a content-addressed blob is present on disk using a single
     * attribute query, caching verified paths within the active scan.
     */
    private ExistingBlob findExistingBlob(EntryMetadata.Type type, String contentHashHex,
            Map<String, Long> verifiedBlobs) throws IOException {
        if (type == EntryMetadata.Type.REGION && indexSupplier.get() == null) {
            return null;
        }
        String ext = type == EntryMetadata.Type.REGION ? "lrh" : "zst";
        String path = blobStore.getRelativePath(contentHashHex, ext);
        long size = probeVerifiedBlob(path, verifiedBlobs);
        return size >= 0L ? new ExistingBlob(path, size) : null;
    }

    private long probeVerifiedBlob(String blobPath, Map<String, Long> verifiedBlobs) throws IOException {
        Long cachedSize = verifiedBlobs.get(blobPath);
        if (cachedSize != null) {
            return cachedSize;
        }
        long diskSize = blobStore.regularFileSize(blobPath);
        if (diskSize >= 0L) {
            verifiedBlobs.putIfAbsent(blobPath, diskSize);
        }
        return diskSize;
    }

    // ──────────────────────────────────────────────
    // Region outcome and dedup logging
    // ──────────────────────────────────────────────

    private record RegionOutcome(RegionEntry entry, boolean changed, long newBytes) {
        static RegionOutcome success(RegionEntry entry, boolean changed, long newBytes) {
            return new RegionOutcome(entry, changed, newBytes);
        }
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")
                .replace("\t", "\\t") + "\"";
    }

    private static final class DedupStats {
        final String snapshot;
        final boolean hasBaseline;
        final long start = System.nanoTime();
        final java.util.concurrent.atomic.LongAdder metadataHits = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder checks = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder hits = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder misses = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder errors = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder hashMs = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder writeMs = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder fileMetadataHits = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder fileChecks = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder fileHits = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder fileMisses = new java.util.concurrent.atomic.LongAdder();

        DedupStats(String snapshot, boolean hasBaseline) {
            this.snapshot = snapshot;
            this.hasBaseline = hasBaseline;
        }

        void log() {
            long regionChecks = checks.sum();
            long extraChecks = fileChecks.sum();
            LOG.info(
                    "backup_dedup_summary snapshot={} has_baseline={} metadata_hits={} content_checks={} content_hits={} content_misses={} errors={} content_hash_ms_total={} write_ms_total={} file_metadata_hits={} file_checks={} file_hits={} file_misses={} file_hit_rate={} elapsed_ms={} content_hit_rate={}",
                    snapshot, hasBaseline, metadataHits.sum(), regionChecks, hits.sum(), misses.sum(), errors.sum(),
                    hashMs.sum(), writeMs.sum(), fileMetadataHits.sum(), extraChecks, fileHits.sum(), fileMisses.sum(),
                    extraChecks == 0 ? "n/a" : Double.toString((double) fileHits.sum() / extraChecks),
                    (System.nanoTime() - start) / 1_000_000,
                    regionChecks == 0 ? "n/a" : Double.toString((double) hits.sum() / regionChecks));
        }
    }
    // ──────────────────────────────────────────────
    // Latest-snapshot map builders
    // ──────────────────────────────────────────────

    private static Map<String, RegionEntry> buildRegionMap(SnapshotManifest snapshot) {
        if (snapshot == null)
            return Collections.emptyMap();
        Map<String, RegionEntry> map = new HashMap<>();
        if (snapshot.getRegions() != null) {
            for (RegionEntry r : snapshot.getRegions()) {
                map.put(r.getFilename(), r);
            }
        }
        return map;
    }

    private static Map<String, FileEntry> buildFileMap(SnapshotManifest snapshot) {
        if (snapshot == null)
            return Collections.emptyMap();
        Map<String, FileEntry> map = new HashMap<>();
        if (snapshot.getExtraFiles() != null) {
            for (FileEntry f : snapshot.getExtraFiles()) {
                map.put(f.getFilename(), f);
            }
        }
        return map;
    }
}
