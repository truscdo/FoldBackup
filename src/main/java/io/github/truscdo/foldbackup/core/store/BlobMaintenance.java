package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.LogUtil;
import io.github.truscdo.foldbackup.core.cleanup.RepositoryUsage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Filesystem maintenance for the content-addressed blob area.
 *
 * <p>This class owns the {@code blobs/} directory walk and temporary
 * {@code .wip} cleanup. Snapshot liveness decisions remain with the snapshot
 * index; callers provide the set of active relative blob paths.</p>
 */
public class BlobMaintenance {
    public record GcResult(int deletedFiles, long reclaimedBytes, int failedFiles, boolean scanComplete) {
        /** 扫描完整且无删除失败时返回 {@code true}。 */
        public boolean isClean() {
            return scanComplete && failedFiles == 0;
        }
    }

    /** 单趟合并清理孤儿副本与核验仓库用量的联合结果。 */
    public record CleanupAndUsage(GcResult gc, RepositoryUsage usage) {}

    private static final LogUtil LOG = LogUtil.getLogger(BlobMaintenance.class);

    private final Path rootDir;

    public BlobMaintenance(Path rootDir) {
        this.rootDir = rootDir;
    }

    /**
     * Delete regular files below {@code blobs/} that are not in the active set.
     * The caller must hold the directory write session while loading the active
     * index and performing this sweep (see {@link SnapshotStore#collectGarbage()}).
     * <p>
     * Complements {@link #cleanupWipFiles()}: write-time GC sweeps only {@code blobs/}
     * after commits, whereas startup cleanup sweeps {@code .wip} files across the
     * whole repository root under the same {@link BackupDirectoryLock}.
     *
     * @return number of deleted files
     */
    public int deleteOrphans(Set<String> activeBlobPaths) {
        return deleteOrphansDetailed(activeBlobPaths).deletedFiles();
    }

    public GcResult deleteOrphansDetailed(Set<String> activeBlobPaths) {
        Set<String> active = activeBlobPaths != null ? activeBlobPaths : Collections.emptySet();
        Path blobsDir = rootDir.resolve(RepositoryLayout.BLOBS_DIR);
        if (!Files.isDirectory(blobsDir)) {
            return new GcResult(0, 0, 0, Files.notExists(blobsDir));
        }

        GcCounters counters = new GcCounters();
        try {
            Files.walkFileTree(blobsDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                    String relPath = rootDir.relativize(file).toString().replace('\\', '/');
                    if (!active.contains(relPath)) {
                        tryDeleteOrphan(file, attrs.size(), relPath, counters);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    counters.complete = false;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    if (exc != null) {
                        counters.complete = false;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | UncheckedIOException e) {
            counters.complete = false;
            LOG.warn("Failed to walk blob store for orphan scan", e);
        }
        return counters.toResult();
    }

    /**
     * 单趟扫描 {@code blobs/}，同时删除无引用孤儿副本并核验存活副本大小与仓库空间占用。
     */
    public CleanupAndUsage deleteOrphansAndMeasureUsage(Map<String, Long> expectedBlobSizes) throws IOException {
        Map<String, Long> expected = expectedBlobSizes != null ? expectedBlobSizes : Collections.emptyMap();
        Set<String> foundReferenced = new HashSet<>(Math.max(4, expected.size() * 2));
        GcCounters counters = new GcCounters();
        long[] blobsBytes = {0L};
        IOException[] validationError = {null};

        Path blobsDir = rootDir.resolve(RepositoryLayout.BLOBS_DIR);
        if (!Files.notExists(blobsDir, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(blobsDir)) {
                throw new IOException("Symbolic blob directory: " + blobsDir);
            }
            if (!Files.isDirectory(blobsDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Not a regular blob: " + blobsDir);
            }
            try {
                Files.walkFileTree(blobsDir, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (attrs.isSymbolicLink() && validationError[0] == null) {
                            validationError[0] = new IOException("Symbolic blob directory: " + dir);
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (!attrs.isRegularFile()) {
                            if (validationError[0] == null) {
                                validationError[0] = new IOException("Not a regular blob: " + file);
                            }
                            return FileVisitResult.CONTINUE;
                        }
                        String relPath = rootDir.relativize(file).toString().replace('\\', '/');
                        Long expectedSize = expected.get(relPath);
                        if (expectedSize != null) {
                            if (expectedSize != attrs.size() && validationError[0] == null) {
                                validationError[0] = new IOException(
                                        "Blob size differs from snapshot metadata: " + relPath);
                            }
                            foundReferenced.add(relPath);
                            blobsBytes[0] = safeAdd(blobsBytes[0], attrs.size(), validationError);
                        } else if (!tryDeleteOrphan(file, attrs.size(), relPath, counters)) {
                            blobsBytes[0] = safeAdd(blobsBytes[0], attrs.size(), validationError);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        counters.complete = false;
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                        if (exc != null) {
                            counters.complete = false;
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (UncheckedIOException e) {
                throw e.getCause() != null ? e.getCause() : new IOException("Cannot measure repository usage", e);
            }
        }

        if (validationError[0] != null) {
            throw validationError[0];
        }
        for (String path : expected.keySet()) {
            if (!foundReferenced.contains(path)) {
                throw new IOException("Missing referenced blob: " + path);
            }
        }
        RepositoryUsage usage = RepositoryUsage.fromBlobsBytes(rootDir, blobsBytes[0]);
        return new CleanupAndUsage(counters.toResult(), usage);
    }

    private static long safeAdd(long total, long delta, IOException[] errorHolder) {
        try {
            return Math.addExact(total, delta);
        } catch (ArithmeticException e) {
            if (errorHolder[0] == null) {
                errorHolder[0] = new IOException("Cannot measure repository usage", e);
            }
            return total;
        }
    }

    private boolean tryDeleteOrphan(Path file, long size, String relPath, GcCounters counters) {
        try {
            long nextReclaimed = Math.addExact(counters.reclaimed, size);
            if (deleteOrphan(file)) {
                counters.deleted++;
                counters.reclaimed = nextReclaimed;
                return true;
            }
            return false;
        } catch (IOException | ArithmeticException e) {
            counters.failed++;
            LOG.debug("Could not delete orphan blob: {}", relPath);
            return false;
        }
    }

    private static final class GcCounters {
        int deleted;
        int failed;
        long reclaimed;
        boolean complete = true;

        GcResult toResult() {
            return new GcResult(deleted, reclaimed, failed, complete);
        }
    }

    protected boolean deleteOrphan(Path file) throws IOException {
        return Files.deleteIfExists(file);
    }

    /**
     * 删除原子存储操作遗留的临时文件（Mod 打开仓库时调用，扫描整个仓库根目录）。
     * 与写后只清 {@code blobs/} 无引用数据的 {@link #deleteOrphansDetailed(Set)} 时段及作用域互补，
     * 二者通过 {@link BackupDirectoryLock} 互斥。
     *
     * @throws RepositoryBusyException 仓库正被另一方占用，调用方应稍后重试
     */
    public int cleanupWipFiles() throws RepositoryBusyException {
        try {
            BackupDirectoryLock lock = BackupDirectoryLock.forRoot(rootDir);
            lock.lock(this, BackupDirectoryLock.DEFAULT_TIMEOUT_MILLIS);
            try {
                return cleanupWipFilesLocked();
            } finally {
                lock.unlock();
            }
        } catch (RepositoryBusyException e) {
            throw e;
        } catch (IOException e) {
            LOG.warn("Could not lock backup directory for temporary blob cleanup", e);
            return 0;
        }
    }

    private int cleanupWipFilesLocked() {
        int deleted = 0;
        try (var files = Files.walk(rootDir)) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                if (file.getFileName().toString().endsWith(RepositoryLayout.WIP_SUFFIX)) {
                    try {
                        if (Files.deleteIfExists(file)) {
                            deleted++;
                        }
                    } catch (IOException e) {
                        LOG.debug("Could not delete temporary blob file: {}", file);
                    }
                }
            }
        } catch (IOException e) {
            LOG.debug("Could not scan for temporary blob files", e);
        }
        return deleted;
    }
}
