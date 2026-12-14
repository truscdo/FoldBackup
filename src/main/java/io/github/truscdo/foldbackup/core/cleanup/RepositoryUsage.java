package io.github.truscdo.foldbackup.core.cleanup;

import io.github.truscdo.foldbackup.core.store.MetadataIndex;
import io.github.truscdo.foldbackup.core.store.RepositoryLayout;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import io.github.truscdo.foldbackup.core.store.SnapshotReclamationEstimator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** 写会话内采集：只统计 blobs/、index.db 和 index.db.tmp，不跟随符号链接。 */
public record RepositoryUsage(long totalBytes, long indexBytes, long usableBytes) {

    /** 附带 {@code blobs/} 占用字节与未引用文件数的详细统计结果，供提交期复用。 */
    public record DetailedUsage(RepositoryUsage usage, long blobsBytes, int unreferencedFiles) {}

    /** 基于冻结热核索引核验仓库用量（零清单物化，仅以存活快照引用的副本为真相源）。 */
    public static RepositoryUsage read(Path root, MetadataIndex index) throws IOException {
        return readDetailed(root, index).usage();
    }

    /** 基于冻结热核索引采集仓库用量与未引用副本计数（单趟 {@code walkFileTree}）。 */
    public static DetailedUsage readDetailed(Path root, MetadataIndex index) throws IOException {
        return readDetailedWithExpectedBlobs(root, index.collectLiveBlobSizes());
    }

    public static RepositoryUsage read(Path root, List<SnapshotManifest> snapshots) throws IOException {
        Map<String, Long> expectedBlobSizes;
        try {
            expectedBlobSizes = SnapshotReclamationEstimator.collectBlobSizes(snapshots);
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage(), e);
        }
        return readDetailedWithExpectedBlobs(root, expectedBlobSizes).usage();
    }

    /** 复用已核验的 {@code blobs/} 字节总额，补充测量索引文件大小与文件系统可用空间。 */
    public static RepositoryUsage fromBlobsBytes(Path root, long blobsBytes) throws IOException {
        try {
            long total = blobsBytes;
            long index = 0;
            for (String name : List.of(RepositoryLayout.INDEX_FILE, RepositoryLayout.INDEX_TMP_FILE)) {
                Path path = root.resolve(name);
                if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue;
                BasicFileAttributes attr = Files.readAttributes(path, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (!attr.isRegularFile()) throw new IOException("Not a regular index file: " + path);
                total = Math.addExact(total, attr.size());
                if (name.equals(RepositoryLayout.INDEX_FILE)) index = attr.size();
            }
            return new RepositoryUsage(total, index, Files.getFileStore(root).getUsableSpace());
        } catch (ArithmeticException | UncheckedIOException e) {
            throw new IOException("Cannot measure repository usage", e);
        }
    }

    private static DetailedUsage readDetailedWithExpectedBlobs(Path root, Map<String, Long> expectedBlobSizes)
            throws IOException {
        Set<String> foundReferencedBlobs = new HashSet<>(Math.max(4, expectedBlobSizes.size() * 2));
        long[] blobsTotal = {0L};
        int[] unreferenced = {0};
        try {
            Path blobs = root.resolve(RepositoryLayout.BLOBS_DIR);
            if (!Files.notExists(blobs, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(blobs)) throw new IOException("Symbolic blob directory: " + blobs);
                if (!Files.isDirectory(blobs, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Not a regular blob: " + blobs);
                Files.walkFileTree(blobs, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        if (attrs.isSymbolicLink()) {
                            throw new IOException("Symbolic blob directory: " + dir);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path path, BasicFileAttributes attr) throws IOException {
                        if (!attr.isRegularFile()) throw new IOException("Not a regular blob: " + path);
                        String relativePath = root.relativize(path).toString().replace('\\', '/');
                        Long expectedSize = expectedBlobSizes.get(relativePath);
                        if (expectedSize != null) {
                            if (expectedSize != attr.size())
                                throw new IOException("Blob size differs from snapshot metadata: " + relativePath);
                            foundReferencedBlobs.add(relativePath);
                        } else {
                            unreferenced[0]++;
                        }
                        blobsTotal[0] = Math.addExact(blobsTotal[0], attr.size());
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                        throw exc;
                    }
                });
            }
            for (String path : expectedBlobSizes.keySet())
                if (!foundReferencedBlobs.contains(path)) throw new IOException("Missing referenced blob: " + path);
            return new DetailedUsage(fromBlobsBytes(root, blobsTotal[0]), blobsTotal[0], unreferenced[0]);
        } catch (ArithmeticException | UncheckedIOException e) {
            throw new IOException("Cannot measure repository usage", e);
        }
    }
}
