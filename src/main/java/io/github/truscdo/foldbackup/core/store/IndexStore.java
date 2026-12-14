package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.StreamingHash;
import io.github.truscdo.foldbackup.core.cleanup.WriteSpaceBudget;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code index.db} 的二进制索引存储（支持 v1 只读兼容与 v2 双帧热冷分层格式）。
 * <p>
 * 具备崩溃安全性：先写入 {@code index.db.tmp} 并 {@code force(true)}，再通过原子重命名覆盖正式文件；
 * 实例内维护基于明文头三元组 {@code (generation, fileId, fileLength)} 的热索引只读缓存。
 */
public class IndexStore implements AutoCloseable {

    private record CachedIndex(IndexV2Format.HeaderInfo header, MetadataIndex index) {}

    sealed interface ColdSource permits ColdSource.Encoded, ColdSource.RawSlice {
        record Encoded(IndexV2Format.EncodedFrame frame) implements ColdSource {}
        record RawSlice(Path sourceFile, IndexV2Format.HeaderInfo sourceHeader) implements ColdSource {}
    }

    private final Path path;
    private final Path tmpPath;
    private volatile CachedIndex cachedIndex;

    public IndexStore(Path path) {
        this.path = path;
        this.tmpPath = path.resolveSibling(path.getFileName() + RepositoryLayout.TMP_SUFFIX);
    }

    /**
     * 两阶段短前缀加载索引：
     * <ul>
     *   <li>v1：进入只读兼容分支并校验内容哈希与规范路径；</li>
     *   <li>v2：校验 70B 文件头并检查进程内三元组缓存，未命中时仅流式加载并校验热帧（不读冷帧）。</li>
     * </ul>
     */
    public MetadataIndex load() throws IOException {
        if (Files.notExists(path)) {
            invalidateCache();
            return MetadataIndex.empty();
        }

        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            if (fileSize < IndexV2Format.PREFIX_SIZE) {
                invalidateCache();
                throw new IOException("Corrupt index.db: truncated prefix (" + fileSize + " bytes)");
            }
            InputStream raw = new BufferedInputStream(Channels.newInputStream(channel));
            byte[] prefix = new byte[IndexV2Format.PREFIX_SIZE];
            IndexV2Format.readFullyRaw(raw, prefix, "header.prefix");
            if (prefix[0] != 'M' || prefix[1] != 'C' || prefix[2] != 'B' || prefix[3] != 'I') {
                invalidateCache();
                throw new IOException("Invalid index.db magic");
            }
            int version = prefix[4] & 0xff;
            if (version == IndexV2Format.VERSION_V1) {
                invalidateCache();
                return loadV1AfterPrefix(raw, fileSize - IndexV2Format.PREFIX_SIZE);
            }
            if (version != IndexV2Format.VERSION_V2) {
                invalidateCache();
                throw new IOException("Unsupported index.db version: " + version);
            }

            if (fileSize < IndexV2Format.ENVELOPE_OVERHEAD) {
                invalidateCache();
                throw new IOException("Corrupt index.db v2: file too small (" + fileSize + " bytes)");
            }
            byte[] header70 = new byte[IndexV2Format.HEADER_SIZE];
            System.arraycopy(prefix, 0, header70, 0, IndexV2Format.PREFIX_SIZE);
            IndexV2Format.readFullyRaw(raw, header70, IndexV2Format.PREFIX_SIZE,
                    IndexV2Format.HEADER_SIZE - IndexV2Format.PREFIX_SIZE, "header.v2");

            IndexV2Format.HeaderInfo header = IndexV2Format.parseHeader(header70, fileSize);
            CachedIndex cached = this.cachedIndex;
            if (cached != null && header.sameIdentity(cached.header())) {
                return cached.index();
            }

            MetadataIndex loadedHot;
            try (var frame = new IndexV2Format.FrameReader(
                    raw, header70, header.hotCompressedLen(), header.hotUncompressedLen(),
                    header.hotCompressed(), "hot")) {
                loadedHot = IndexV2HotCodec.readPayload(frame.data(), header);
                frame.finishAndVerifyChecksum();
            }
            this.cachedIndex = new CachedIndex(header, loadedHot);
            return loadedHot;
        } catch (IOException | RuntimeException e) {
            invalidateCache();
            throw e instanceof IOException io ? io : new IOException("Corrupt index.db: " + e.getMessage(), e);
        }
    }

    /**
     * 按需读取单条历史快照完整清单：
     * 核验盘上文件头三元组仍与热索引一致（不一致则自动重载），跳过热帧单遍解压并校验冷帧。
     */
    SnapshotManifest loadHistoricalSnapshot(MetadataIndex currentHot, long epochSeconds) throws IOException {
        MetadataIndex hot = currentHot;
        for (int attempt = 0; attempt < 2; attempt++) {
            int snapIdx = hot.findSnapshotIndex(epochSeconds);
            if (snapIdx < 0) return null;
            if (snapIdx == 0) return hot.materializeLatestSnapshot();
            if (hot.isFromV1()) {
                MetadataIndex.V1ColdData v1 = hot.v1ColdData();
                return hot.materializeSnapshot(snapIdx, v1.sourceMetadataBySnap()[snapIdx]);
            }

            if (Files.notExists(path)) {
                invalidateCache();
                throw new IOException("Index file index.db is missing");
            }

            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
                long fileSize = channel.size();
                if (fileSize < IndexV2Format.ENVELOPE_OVERHEAD) {
                    invalidateCache();
                    throw new IOException("Corrupt index.db v2: file too small");
                }
                byte[] header70 = readHeader70(channel);
                IndexV2Format.HeaderInfo diskHeader = IndexV2Format.parseHeader(header70, fileSize);
                if (!diskHeader.sameIdentity(hot.headerInfo())) {
                    // 外部进程已更新 index.db，重新加载一致视图后再提取
                    hot = load();
                    continue;
                }
                channel.position(diskHeader.coldFrameOffset());
                InputStream raw = new BufferedInputStream(Channels.newInputStream(channel));
                try (var frame = new IndexV2Format.FrameReader(
                        raw, header70, diskHeader.coldCompressedLen(), diskHeader.coldUncompressedLen(),
                        diskHeader.coldCompressed(), "cold")) {
                    SourceMetadata[] sourceMetas = IndexV2ColdCodec.decodeSingleHistoricalSnapshot(frame.data(), hot, snapIdx);
                    frame.finishAndVerifyChecksum();
                    return hot.materializeSnapshot(snapIdx, sourceMetas);
                }
            } catch (IOException | RuntimeException e) {
                invalidateCache();
                throw e instanceof IOException io ? io : new IOException("Failed to read cold frame: " + e.getMessage(), e);
            }
        }
        throw new IOException("Index updated concurrently while reading historical snapshot " + epochSeconds);
    }

    /** 在增删快照提交时单遍流式读取旧冷帧完整内容（用于重组与位图 GC）。 */
    IndexV2ColdCodec.ColdData loadFullColdForReorg(MetadataIndex currentHot) throws IOException {
        if (Files.notExists(path)) {
            throw new IOException("Index file index.db is missing");
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            if (fileSize < IndexV2Format.ENVELOPE_OVERHEAD) {
                throw new IOException("Corrupt index.db v2: file too small");
            }
            byte[] header70 = readHeader70(channel);
            IndexV2Format.HeaderInfo diskHeader = IndexV2Format.parseHeader(header70, fileSize);
            if (!diskHeader.sameIdentity(currentHot.headerInfo())) {
                throw new IOException("Stale hot index while loading cold frame for reorganization");
            }
            channel.position(diskHeader.coldFrameOffset());
            InputStream raw = new BufferedInputStream(Channels.newInputStream(channel));
            try (var frame = new IndexV2Format.FrameReader(
                    raw, header70, diskHeader.coldCompressedLen(), diskHeader.coldUncompressedLen(),
                    diskHeader.coldCompressed(), "cold")) {
                IndexV2ColdCodec.ColdData cold = IndexV2ColdCodec.decodeFull(frame.data(), currentHot);
                frame.finishAndVerifyChecksum();
                return cold;
            }
        } catch (IOException | RuntimeException e) {
            invalidateCache();
            throw e instanceof IOException io ? io : new IOException("Failed to read cold frame: " + e.getMessage(), e);
        }
    }

    /** 独立只读全量完整性校验：绕过进程内头部缓存，逐字节校验文件头、热帧、冷帧与文件尾。 */
    public void verifyFull() throws IOException {
        verifyFileFull(path);
    }

    private void verifyFileFull(Path targetFile) throws IOException {
        if (Files.notExists(targetFile)) {
            if (targetFile.equals(path)) invalidateCache();
            throw new IOException("Index file does not exist: " + targetFile);
        }
        try (FileChannel channel = FileChannel.open(targetFile, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            if (fileSize < IndexV2Format.PREFIX_SIZE) {
                if (targetFile.equals(path)) invalidateCache();
                throw new IOException("Corrupt index file: truncated prefix");
            }
            InputStream raw = new BufferedInputStream(Channels.newInputStream(channel));
            byte[] prefix = new byte[IndexV2Format.PREFIX_SIZE];
            IndexV2Format.readFullyRaw(raw, prefix, "header.prefix");
            if (prefix[0] != 'M' || prefix[1] != 'C' || prefix[2] != 'B' || prefix[3] != 'I') {
                throw new IOException("Invalid index magic");
            }
            int version = prefix[4] & 0xff;
            if (version == IndexV2Format.VERSION_V1) {
                loadV1AfterPrefix(raw, fileSize - IndexV2Format.PREFIX_SIZE);
                return;
            }
            if (version != IndexV2Format.VERSION_V2) {
                throw new IOException("Unsupported index version: " + version);
            }
            if (fileSize < IndexV2Format.ENVELOPE_OVERHEAD) {
                throw new IOException("Corrupt v2 index: file too small");
            }
            byte[] header70 = new byte[IndexV2Format.HEADER_SIZE];
            System.arraycopy(prefix, 0, header70, 0, IndexV2Format.PREFIX_SIZE);
            IndexV2Format.readFullyRaw(raw, header70, IndexV2Format.PREFIX_SIZE,
                    IndexV2Format.HEADER_SIZE - IndexV2Format.PREFIX_SIZE, "header.v2");

            IndexV2Format.HeaderInfo header = IndexV2Format.parseHeader(header70, fileSize);
            MetadataIndex hot;
            try (var hotReader = new IndexV2Format.FrameReader(
                    raw, header70, header.hotCompressedLen(), header.hotUncompressedLen(),
                    header.hotCompressed(), "hot")) {
                hot = IndexV2HotCodec.readPayload(hotReader.data(), header);
                hotReader.finishAndVerifyChecksum();
            }
            try (var coldReader = new IndexV2Format.FrameReader(
                    raw, header70, header.coldCompressedLen(), header.coldUncompressedLen(),
                    header.coldCompressed(), "cold")) {
                IndexV2ColdCodec.verifyFull(coldReader.data(), hot);
                coldReader.finishAndVerifyChecksum();
            }
            if (raw.read() != -1) {
                throw new IOException("Corrupt v2 index: trailing bytes after cold checksum");
            }
        } catch (IOException | RuntimeException e) {
            if (targetFile.equals(path)) invalidateCache();
            throw e instanceof IOException io ? io : new IOException("Index verification failed: " + e.getMessage(), e);
        }
    }

    // ──────────────────────────────────────────────
    // 写入与原子提交
    // ──────────────────────────────────────────────

    /** 原子写出空 v2 索引占位文件（0 个快照，整文件不足 100 字节）。 */
    MetadataIndex saveEmptyPlaceholder() throws IOException {
        IndexV2Format.EncodedFrame hotFrame = IndexV2HotCodec.encode(MetadataIndex.empty());
        IndexV2Format.EncodedFrame coldFrame = IndexV2ColdCodec.encode(IndexV2ColdCodec.ColdData.EMPTY, MetadataIndex.empty());
        return commitV2(MetadataIndex.empty(), hotFrame, new ColdSource.Encoded(coldFrame), 0L, false);
    }

    /** 提交完整热冷索引（用于快照增删或 v1 原地升级）。 */
    MetadataIndex saveFull(MetadataIndex newHot, IndexV2ColdCodec.ColdData newCold,
                           long prevGeneration, boolean upgradingFromV1) throws IOException {
        IndexV2Format.EncodedFrame hotFrame = IndexV2HotCodec.encode(newHot);
        IndexV2Format.EncodedFrame coldFrame = IndexV2ColdCodec.encode(newCold, newHot);
        return commitV2(newHot, hotFrame, new ColdSource.Encoded(coldFrame), prevGeneration, upgradingFromV1);
    }

    /** 轻量提交仅变更快照保护状态等热元数据：重编热帧，原样流式直拷旧冷帧切片。 */
    MetadataIndex saveLightweight(MetadataIndex updatedHot, IndexV2Format.HeaderInfo prevHeader) throws IOException {
        IndexV2Format.EncodedFrame hotFrame = IndexV2HotCodec.encode(updatedHot);
        return commitV2(updatedHot, hotFrame, new ColdSource.RawSlice(path, prevHeader),
                prevHeader.generation(), false);
    }

    /**
     * 直接保存最多含 1 条快照的内存热索引（测试便捷入口；多快照请使用 {@link SnapshotStore}）。
     */
    public void save(MetadataIndex index) throws IOException {
        if (index.snapshotCount() > 1 && !index.isFromV1()) {
            throw new IllegalArgumentException("Direct IndexStore.save only supports empty or single-snapshot index");
        }
        long prevGen = index.headerInfo() != null ? index.headerInfo().generation() : 0L;
        if (index.isFromV1()) {
            var stage = new IndexV2Compactor.WriteStage(index);
            var compacted = stage.compactFinal(() -> IndexV2ColdCodec.ColdData.EMPTY);
            saveFull(compacted.hotIndex(), compacted.coldData(), 0L, true);
        } else {
            IndexV2Format.EncodedFrame hotFrame = IndexV2HotCodec.encode(index);
            IndexV2Format.EncodedFrame coldFrame = IndexV2ColdCodec.encode(IndexV2ColdCodec.ColdData.EMPTY, index);
            commitV2(index, hotFrame, new ColdSource.Encoded(coldFrame), prevGen, false);
        }
    }

    /** 统一五段封包写盘、磁盘可用空间二次核验、v1 升级自检、原子替换与缓存刷新入口。 */
    MetadataIndex commitV2(
            MetadataIndex newHot,
            IndexV2Format.EncodedFrame hotFrame,
            ColdSource coldSource,
            long prevGeneration,
            boolean verifySelfBeforeRename
    ) throws IOException {
        long nextGen;
        try {
            nextGen = prevGeneration == 0L ? 1L : Math.addExact(prevGeneration, 1L);
        } catch (ArithmeticException e) {
            throw new IOException("Index generation overflow", e);
        }

        boolean coldCompressed;
        long coldUncompLen;
        long coldCompLen;
        if (coldSource instanceof ColdSource.Encoded enc) {
            coldCompressed = enc.frame().compressed();
            coldUncompLen = enc.frame().uncompressedLen();
            coldCompLen = enc.frame().payload().length;
        } else {
            var slice = (ColdSource.RawSlice) coldSource;
            coldCompressed = slice.sourceHeader().coldCompressed();
            coldUncompLen = slice.sourceHeader().coldUncompressedLen();
            coldCompLen = slice.sourceHeader().coldCompressedLen();
        }

        IndexV2Format.HeaderInfo newHeader = IndexV2Format.buildHeader(
                nextGen,
                hotFrame.compressed(), hotFrame.uncompressedLen(), hotFrame.payload().length,
                coldCompressed, coldUncompLen, coldCompLen);
        long required = Math.addExact(newHeader.fileSize(), WriteSpaceBudget.SAFETY_BYTES);
        if (Files.getFileStore(path.toAbsolutePath().normalize().getParent()).getUsableSpace() < required) {
            throw new IOException("Insufficient space for atomic index commit (requires " + required + " bytes)");
        }

        long hotChecksum = IndexV2Format.frameChecksum(newHeader.rawHeader(), hotFrame.payload());

        try (FileChannel channel = FileChannel.open(tmpPath, StandardOpenOption.WRITE,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)))) {
            out.write(newHeader.rawHeader());
            out.write(hotFrame.payload());
            out.writeLong(hotChecksum);

            if (coldSource instanceof ColdSource.Encoded enc) {
                long coldChecksum = IndexV2Format.frameChecksum(newHeader.rawHeader(), enc.frame().payload());
                out.write(enc.frame().payload());
                out.writeLong(coldChecksum);
            } else {
                copyRawColdSlice((ColdSource.RawSlice) coldSource, newHeader.rawHeader(), out);
            }
            out.flush();
            forceTemporary(channel);
        }

        if (verifySelfBeforeRename) {
            verifyFileFull(tmpPath);
        }

        replaceTemporary();
        MetadataIndex published = newHot.withHeaderInfo(newHeader);
        this.cachedIndex = new CachedIndex(newHeader, published);
        return published;
    }

    private static void copyRawColdSlice(
            ColdSource.RawSlice slice, byte[] newHeader70, DataOutputStream out) throws IOException {
        IndexV2Format.HeaderInfo srcHdr = slice.sourceHeader();
        var oldHash = new StreamingHash.Hash64(0L);
        oldHash.update(srcHdr.rawHeader(), 0, IndexV2Format.HEADER_SIZE);
        var newHash = new StreamingHash.Hash64(0L);
        newHash.update(newHeader70, 0, IndexV2Format.HEADER_SIZE);

        byte[] storedOldChecksumBytes = new byte[IndexV2Format.CHECKSUM_SIZE];
        try (FileChannel srcChannel = FileChannel.open(slice.sourceFile(), StandardOpenOption.READ)) {
            srcChannel.position(srcHdr.coldFrameOffset());
            InputStream srcIn = Channels.newInputStream(srcChannel);
            byte[] buf = new byte[16384];
            long remaining = srcHdr.coldCompressedLen();
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int n = srcIn.read(buf, 0, toRead);
                if (n < 0) {
                    throw new EOFException("Source cold frame truncated during lightweight commit");
                }
                oldHash.update(buf, 0, n);
                newHash.update(buf, 0, n);
                out.write(buf, 0, n);
                remaining -= n;
            }
            IndexV2Format.readFullyRaw(srcIn, storedOldChecksumBytes, "source.cold.checksum");
        }
        long storedOldChecksum = ByteBuffer.wrap(storedOldChecksumBytes).order(ByteOrder.BIG_ENDIAN).getLong();
        if (storedOldChecksum != oldHash.digest()) {
            throw new IOException("Corrupt source cold frame checksum detected during lightweight commit");
        }
        out.writeLong(newHash.digest());
    }

    /** 写会话内回收崩溃遗留的索引临时文件；正式索引绝不由临时文件恢复。 */
    long discardTemporary() throws IOException {
        if (Files.notExists(tmpPath, LinkOption.NOFOLLOW_LINKS)) return 0;
        var attrs = Files.readAttributes(tmpPath, java.nio.file.attribute.BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile()) throw new IOException("Not a regular temporary index: " + tmpPath);
        Files.delete(tmpPath);
        return attrs.size();
    }

    void forceTemporary(FileChannel channel) throws IOException {
        channel.force(true);
    }

    void replaceTemporary() throws IOException {
        Files.move(tmpPath, path,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    void invalidateCache() {
        this.cachedIndex = null;
    }

    @Override
    public void close() {
        // 每次 load/save 均独立打开并关闭通道
    }

    // ──────────────────────────────────────────────
    // v1 只读兼容加载分支（含严格哈希与规范路径校验）
    // ──────────────────────────────────────────────

    private MetadataIndex loadV1AfterPrefix(InputStream rawAfterPrefix, long remainingBytes) throws IOException {
        try (IndexInput in = new IndexInput(rawAfterPrefix, remainingBytes)) {
            int metaCount = in.count("metadata_count", 29);
            Map<String, EntryMetadata> metadataByHash = new HashMap<>(Math.max(4, metaCount * 2));
            Map<String, Long> compressedSizeByTypedHash = new HashMap<>();

            for (int i = 0; i < metaCount; i++) {
                String field = "metadata[" + i + "]";
                int len = in.i32(field + ".length");
                if (len < 29) throw new IOException(field + ".length: invalid " + len);
                byte[] data = in.bytes(len, field);
                EntryMetadata meta;
                try {
                    meta = EntryMetadata.fromBytes(data);
                } catch (IOException | IllegalArgumentException e) {
                    throw new IOException(field + ": " + e.getMessage(), e);
                }
                if (metadataByHash.putIfAbsent(meta.getMetadataHash(), meta) != null) {
                    throw new IOException("duplicate metadata hash");
                }
                IndexV2Format.validateCanonicalBlob(meta.getType(), meta.getBlobHash(), meta.getBlobPath(), field);
                String typedKey = meta.getType().ordinal() + ":" + meta.getBlobHash();
                Long prevComp = compressedSizeByTypedHash.putIfAbsent(typedKey, meta.getSizeCompressed());
                if (prevComp != null && prevComp != meta.getSizeCompressed()) {
                    throw new IOException(field + ": conflicting compressed size for blob " + meta.getBlobHash());
                }
            }

            int snapCount = in.count("snapshot_count", 68);
            Set<String> ids = new HashSet<>();
            Set<Long> epochs = new HashSet<>();
            List<IndexV2Compactor.StagedNewSnapshot> loaded = new ArrayList<>(snapCount);
            for (int i = 0; i < snapCount; i++) {
                String field = "snapshot[" + i + "]";
                String sid = in.utf(field + ".snapshotId");
                if (!SnapshotStore.isValidSnapshotId(sid) || !ids.add(sid)) {
                    throw new IOException(field + ".snapshotId: invalid or duplicate " + sid);
                }
                long timeSeconds = in.i64(field + ".timeSeconds");
                if (!epochs.add(timeSeconds)) {
                    throw new IOException(field + ".timeSeconds: duplicate epoch " + timeSeconds);
                }
                String wn = in.utf(field + ".worldName");
                String mv = in.utf(field + ".mcVersion");
                in.i64(field + ".worldVersion"); // v2 忽略未使用的 worldVersion
                int tagCount = in.u16(field + ".tags_count");
                boolean pinned = false;
                List<String> extraTags = new ArrayList<>(tagCount);
                for (int j = 0; j < tagCount; j++) {
                    String tag = in.utf(field + ".tags[" + j + "]");
                    if (SnapshotManifest.PINNED_TAG.equals(tag)) {
                        pinned = true;
                    } else {
                        extraTags.add(tag);
                    }
                }

                SnapshotManifest.Summary summary = new SnapshotManifest.Summary();
                summary.setRegionsTotal(in.i32(field + ".summary.RegionsTotal"));
                summary.setRegionsChanged(in.i32(field + ".summary.RegionsChanged"));
                summary.setExtraFilesTotal(in.i32(field + ".summary.ExtraFilesTotal"));
                summary.setExtraFilesChanged(in.i32(field + ".summary.ExtraFilesChanged"));
                summary.setTotalCompressedBytes(in.i64(field + ".summary.TotalCompressedBytes"));
                summary.setTotalUncompressedBytes(in.i64(field + ".summary.TotalUncompressedBytes"));
                summary.setNewBlobBytes(in.i64(field + ".summary.NewBlobBytes"));
                validateSummary(summary, field);

                int entryCount = in.count(field + ".entry_count", 32);
                SnapshotManifest manifest = new SnapshotManifest(sid, timeSeconds, wn);
                manifest.setMinecraftVersion(mv.isEmpty() ? null : mv);
                manifest.setPinned(pinned);
                manifest.setExtraTags(extraTags);
                manifest.setSummary(summary);
                for (int j = 0; j < entryCount; j++) {
                    String hash = IndexInput.decode(in.bytes(32, field + ".entries[" + j + "]"),
                            field + ".entries[" + j + "]", true);
                    EntryMetadata meta = metadataByHash.get(hash);
                    if (meta == null || !IndexV2Format.isValidLowerHex32(hash)) {
                        throw new IOException(field + ".entries[" + j + "]: invalid or missing metadata reference " + hash);
                    }
                    if (meta.getType() == EntryMetadata.Type.REGION) {
                        manifest.addRegion(new RegionEntry(
                                meta.getFilename(), meta.getBlobHash(), meta.getBlobPath(),
                                meta.getSizeCompressed(), meta.getSizeUncompressed(), meta.getSourceMetadata()));
                    } else {
                        manifest.addExtraFile(new FileEntry(
                                meta.getFilename(), meta.getBlobHash(), meta.getBlobPath(),
                                meta.getSizeCompressed(), meta.getSizeUncompressed(), meta.getSourceMetadata()));
                    }
                }
                loaded.add(IndexV2Compactor.validateManifest(manifest, null));
            }
            in.end(RepositoryLayout.INDEX_FILE);
            loaded.sort(Comparator.comparingLong((IndexV2Compactor.StagedNewSnapshot s) -> s.header.epochSeconds()).reversed());
            return IndexV2Compactor.buildFromV1Snapshots(loaded);
        }
    }

    private static byte[] readHeader70(FileChannel channel) throws IOException {
        byte[] header70 = new byte[IndexV2Format.HEADER_SIZE];
        ByteBuffer buf = ByteBuffer.wrap(header70);
        while (buf.hasRemaining()) {
            if (channel.read(buf) < 0) {
                throw new EOFException("header.v2: truncated");
            }
        }
        return header70;
    }

    private static void validateSummary(SnapshotManifest.Summary s, String field) throws IOException {
        if (s.getRegionsTotal() < 0 || s.getRegionsChanged() < 0 || s.getExtraFilesTotal() < 0
                || s.getExtraFilesChanged() < 0 || s.getTotalCompressedBytes() < 0
                || s.getTotalUncompressedBytes() < 0 || s.getNewBlobBytes() < 0) {
            throw new IOException(field + ".summary: negative count or size");
        }
    }
}
