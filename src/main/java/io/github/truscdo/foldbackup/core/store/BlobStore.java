package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.cleanup.WriteSpaceBudget;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * Content-addressed blob storage.
 * <p>
 * Blobs are stored as {@code blobs/{hash_prefix}/{hash}.{ext}} where
 * {@code hash_prefix} is the first 2 hex characters of the hash.
 * <p>
 * Region LRHs use their XXH3-128 contentHash; regular files use their
 * XXH3-128 sourceHash.
 * <p>
 * All new bytes go through {@link #newWriteSession()}: the session owns a
 * temporary file next to the target, counts every block against the active
 * {@link WriteSpaceBudget}, fsyncs and then atomically moves the result into
 * place. Compression happens in the caller's streaming writer, so a complete
 * blob is never buffered here.
 */
public class BlobStore {

    private final Path rootDir;
    private volatile WriteScope activeScope;

    public void checkBackupWrites() throws IOException {
        WriteScope scope = activeScope;
        if (scope != null)
            scope.budget.checkFailed();
    }

    /** 由持有仓库写锁的备份协调器安装，所有 region worker 共用同一预算。 */
    public synchronized WriteScope beginBackupWrites(long indexBytes, long maxBlobBytes) {
        if (activeScope != null)
            throw new IllegalStateException("Backup write budget already active");
        WriteScope scope = new WriteScope(new WriteSpaceBudget(rootDir, indexBytes, maxBlobBytes));
        activeScope = scope;
        return scope;
    }

    public final class WriteScope implements AutoCloseable {
        private final WriteSpaceBudget budget;
        private volatile boolean blobsDirReady;
        private final long[] bucketMask = new long[4];

        private WriteScope(WriteSpaceBudget budget) {
            this.budget = budget;
        }

        public void check() throws IOException {
            budget.check();
        }

        @Override
        public void close() {
            activeScope = null;
        }
    }

    /**
     * @param rootDir          backup store root directory
     * @param compressionLevel zstd level of the surrounding pipeline; the store
     *                         itself does not compress, callers streaming into a
     *                         {@link WriteSession} choose their own level
     */
    public BlobStore(Path rootDir, int compressionLevel) {
        this.rootDir = rootDir;
    }

    /**
     * Check if a blob with the given hash already exists.
     */
    public boolean exists(String hash, String extension) {
        return getPath(hash, extension).toFile().exists();
    }

    /** Check whether a manifest-referenced blob path still exists. */
    public boolean existsPath(String blobPath) {
        return Files.isRegularFile(rootDir.resolve(blobPath));
    }

    /**
     * Return the size of an existing regular blob file, or {@code -1L} if absent
     * or not a regular file.
     */
    public long regularFileSize(String blobPath) throws IOException {
        Path fullPath = rootDir.resolve(blobPath);
        try {
            BasicFileAttributes attrs = Files.readAttributes(fullPath, BasicFileAttributes.class);
            return attrs.isRegularFile() ? attrs.size() : -1L;
        } catch (NoSuchFileException | NotDirectoryException e) {
            return -1L;
        }
    }

    /**
     * Store a pre-compressed .lrh blob.
     *
     * @param hash    XXH3-128 content hash of the Region
     * @param lrhData complete .lrh file bytes
     * @return the relative path of the stored blob
     */
    public String storeLrh(String hash, byte[] lrhData) throws IOException {
        Path path = getPath(hash, "lrh");
        if (!path.toFile().exists()) {
            atomicWrite(path, lrhData);
        }
        return getRelativePath(hash, "lrh");
    }

    /**
     * 原子性地将数据写入目标文件：先写入 {@code <destination>.wip}，然后原子性移动。
     */
    private synchronized void atomicWrite(Path destination, byte[] data) throws IOException {
        try {
            writeAtomicChecked(destination, data);
        } catch (IOException e) {
            WriteScope scope = activeScope;
            if (scope != null)
                scope.budget.fail(e);
            throw e;
        }
    }

    private WriteSpaceBudget activeOrFallbackBudget() throws IOException {
        WriteScope scope = activeScope;
        if (scope != null) return scope.budget;
        Path index = rootDir.resolve(RepositoryLayout.INDEX_FILE);
        return new WriteSpaceBudget(rootDir, Files.exists(index) ? Files.size(index) : 0, 0);
    }

    private void ensureBlobsDir(WriteScope scope, Path pending) throws IOException {
        if (scope == null) {
            Files.createDirectories(pending);
            return;
        }
        if (scope.blobsDirReady) {
            return;
        }
        synchronized (BlobStore.this) {
            if (!scope.blobsDirReady) {
                Files.createDirectories(pending);
                scope.blobsDirReady = true;
            }
        }
    }

    private static void ensureBucketDirLocked(WriteScope scope, Path bucketDir, int bucket) throws IOException {
        if (scope == null || bucket < 0) {
            Files.createDirectories(bucketDir);
            return;
        }
        int word = bucket >>> 6;
        long bit = 1L << (bucket & 63);
        if ((scope.bucketMask[word] & bit) == 0L) {
            Files.createDirectories(bucketDir);
            scope.bucketMask[word] |= bit;
        }
    }

    private static int parseHexBucket(String hash) {
        if (hash == null || hash.length() < 2) {
            return -1;
        }
        int hi = Character.digit(hash.charAt(0), 16);
        int lo = Character.digit(hash.charAt(1), 16);
        return (hi < 0 || lo < 0) ? -1 : (hi << 4) | lo;
    }

    private static boolean moveIntoPlace(Path source, Path destination) throws IOException {
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException race) {
            // On Windows, an atomic move to an existing target can be
            // reported as AccessDeniedException instead of
            // FileAlreadyExistsException. Only treat it as a race when
            // the target is actually present; preserve real IO errors.
            if (!Files.exists(destination)) {
                throw race;
            }
            return false;
        }
    }

    private void writeAtomicChecked(Path destination, byte[] data) throws IOException {
        Files.createDirectories(destination.getParent());
        if (Files.exists(destination)) {
            return;
        }
        WriteSpaceBudget budget = activeOrFallbackBudget();
        budget.beforeWrite(data.length);

        // A unique temporary file prevents concurrent producers of the same
        // content-addressed blob from truncating or moving one another's WIP.
        Path wip = null;
        try {
            wip = Files.createTempFile(destination.getParent(),
                    destination.getFileName().toString() + ".", RepositoryLayout.WIP_SUFFIX);
            Files.write(wip, data);
            moveIntoPlace(wip, destination);
            budget.check();
        } catch (IOException e) {
            budget.fail(e);
            throw e;
        } finally {
            if (wip != null)
                Files.deleteIfExists(wip);
        }
    }

    /**
     * 读取数据块的原始字节。
     *
     * @param blobPath 相对路径（由 storeLrh 或 WriteSession.commit 返回）
     * @return 数据块文件内容
     */
    public byte[] read(String blobPath) throws IOException {
        Path fullPath = rootDir.resolve(blobPath);
        return Files.readAllBytes(fullPath);
    }

    /**
     * 读取并解压缩 .lrh 数据块。
     */
    public byte[] readLrh(String blobPath) throws IOException {
        return read(blobPath); // .lrh is self-contained, read as-is
    }

    /**
     * 读取数据块的前 {@code n} 字节（用于轻量读取 .lrh preheader 等）。
     */
    public byte[] readPrefix(String blobPath, int n) throws IOException {
        Path fullPath = rootDir.resolve(blobPath);
        try (var in = Files.newInputStream(fullPath)) {
            byte[] buf = new byte[n];
            int read = in.read(buf);
            if (read < n) {
                return java.util.Arrays.copyOf(buf, read);
            }
            return buf;
        }
    }

    /**
     * 读取并解压缩 .zst 文件数据块。
     */
    public byte[] readFile(String blobPath) throws IOException {
        try (var input = openFile(blobPath)) {
            return input.readAllBytes();
        }
    }

    public java.io.InputStream open(String blobPath) throws IOException {
        return Files.newInputStream(rootDir.resolve(blobPath));
    }

    public java.io.InputStream openFile(String blobPath) throws IOException {
        var in = open(blobPath);
        try {
            return new com.github.luben.zstd.ZstdInputStream(in);
        } catch (IOException | RuntimeException e) {
            in.close();
            throw e;
        }
    }

    public WriteSession newWriteSession() throws IOException {
        return new WriteSession();
    }

    public record Commit(String path, long size, boolean created) {
    }

    /** Storage owns temporary paths, space accounting, durability and commit. */
    public final class WriteSession implements AutoCloseable {
        private final Path temp;
        private final java.nio.channels.FileChannel file;
        private final WriteScope scope;
        private final WriteSpaceBudget budget;
        private boolean closed;
        private long pos;
        private long size;
        private final java.nio.channels.SeekableByteChannel channel;

        private WriteSession() throws IOException {
            scope = activeScope;
            budget = scope != null ? scope.budget : activeOrFallbackBudget();
            Path pending = rootDir.resolve(RepositoryLayout.BLOBS_DIR);
            Path created = null;
            try {
                ensureBlobsDir(scope, pending);
                budget.beginBlob();
                created = Files.createTempFile(pending, "stream-", RepositoryLayout.WIP_SUFFIX);
                file = java.nio.channels.FileChannel.open(created, java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.StandardOpenOption.READ);
                temp = created;
            } catch (IOException e) {
                budget.fail(e);
                if (created != null)
                    Files.deleteIfExists(created);
                throw e;
            }
            channel = new java.nio.channels.SeekableByteChannel() {
                public int write(ByteBuffer src) throws IOException {
                    try {
                        io.github.truscdo.foldbackup.core.format.StreamIo.checkCancelled();
                        long end = Math.addExact(pos, src.remaining());
                        long nextSize = Math.max(end, size);
                        budget.beforeBlock(nextSize, Math.max(0L, end - size));
                        int written = file.write(src);
                        pos += written;
                        if (pos > size) {
                            size = pos;
                        }
                        return written;
                    } catch (IOException e) {
                        budget.fail(e);
                        throw e;
                    }
                }

                public int read(ByteBuffer dst) throws IOException {
                    int n = file.read(dst);
                    if (n > 0) {
                        pos += n;
                    }
                    return n;
                }

                public long position() {
                    return pos;
                }

                public java.nio.channels.SeekableByteChannel position(long p) throws IOException {
                    file.position(p);
                    pos = p;
                    return this;
                }

                public long size() {
                    return size;
                }

                public java.nio.channels.SeekableByteChannel truncate(long n) throws IOException {
                    file.truncate(n);
                    size = Math.min(size, n);
                    if (pos > size) {
                        pos = size;
                    }
                    return this;
                }

                public boolean isOpen() {
                    return file.isOpen();
                }

                public void close() {
                } // session owns the file
            };
        }

        public java.nio.channels.SeekableByteChannel channel() {
            return channel;
        }

        public java.io.OutputStream output() {
            return io.github.truscdo.foldbackup.core.format.StreamIo.output(channel);
        }

        public Commit commit(String hash, String extension) throws IOException {
            if (closed)
                throw new IOException("Closed write session");
            try {
                io.github.truscdo.foldbackup.core.format.StreamIo.checkCancelled();
                io.github.truscdo.foldbackup.core.format.IoBudget.call(() -> { file.force(true); return null; });
                file.close();
                Path destination = getPath(hash, extension);
                int bucket = parseHexBucket(hash);
                synchronized (BlobStore.this) {
                    budget.checkCommitSpace();
                    ensureBucketDirLocked(scope, destination.getParent(), bucket);
                    boolean created = moveCommitTemp(destination, bucket);
                    long committedSize = created ? size : Files.size(destination);
                    return new Commit(getRelativePath(hash, extension), committedSize, created);
                }
            } catch (IOException e) {
                budget.fail(e);
                throw e;
            }
        }

        private boolean moveCommitTemp(Path destination, int bucket) throws IOException {
            if (Files.exists(destination)) {
                return false;
            }
            try {
                return moveIntoPlace(temp, destination);
            } catch (NoSuchFileException missingDir) {
                if (scope != null && bucket >= 0) {
                    scope.bucketMask[bucket >>> 6] &= ~(1L << (bucket & 63));
                    ensureBucketDirLocked(scope, destination.getParent(), bucket);
                    return !Files.exists(destination) && moveIntoPlace(temp, destination);
                }
                throw missingDir;
            }
        }

        public void close() throws IOException {
            if (closed)
                return;
            closed = true;
            try {
                file.close();
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    /**
     * 删除单个数据块。
     */
    public void delete(String blobPath) throws IOException {
        Path fullPath = rootDir.resolve(blobPath);
        Files.deleteIfExists(fullPath);
    }

    /**
     * 获取数据块的大小。
     */
    public long size(String blobPath) throws IOException {
        Path fullPath = rootDir.resolve(blobPath);
        return Files.size(fullPath);
    }

    /**
     * 获取给定哈希 + 扩展名的完整路径。
     */
    public Path getPath(String hash, String ext) {
        String prefix = hash.substring(0, 2);
        return rootDir.resolve(RepositoryLayout.BLOBS_DIR).resolve(prefix).resolve(hash + "." + ext);
    }

    /**
     * 获取给定哈希 + 扩展名的相对路径（用于清单存储）。
     */
    public String getRelativePath(String hash, String ext) {
        String prefix = hash.substring(0, 2);
        return RepositoryLayout.BLOBS_DIR + "/" + prefix + "/" + hash + "." + ext;
    }

    public Path getRootDir() {
        return rootDir;
    }
}
