package io.github.truscdo.foldbackup.core.archive;

import io.github.truscdo.foldbackup.core.LogUtil;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;

/**
 * 归档目录扫描：列出 {@code *.tar}、解析 snapshot.bin、区分 full/diff。
 * <p>
 * CLI 与 TUI 共用的领域查询逻辑（无控制台 IO）。
 * 扫描结果按归档元数据中的 Epoch 秒倒序。
 */
public final class ArchiveTarScanner {

    private static final LogUtil LOG = LogUtil.getLogger(ArchiveTarScanner.class);

    private ArchiveTarScanner() {
    }

    /** 归档目录下的一个 tar 及其解析出的元数据。 */
    public record ArchiveTarInfo(Path tar, String fileName, ArchiveSnapshot meta, long size) {
    }

    /** 已解析出的目标归档与其所需基准归档路径；全量归档的 {@code diffTar} 为 {@code null}。 */
    record ResolvedArchive(Path fullTar, Path diffTar) {
        boolean isDiff() {
            return diffTar != null;
        }
    }

    /**
     * 目标/基准归档定位失败异常，标记是否属于归档目录不可用（供校验器区分是否带文件名前缀）。
     */
    static final class ArchiveResolutionException extends IOException {
        final boolean rootError;

        ArchiveResolutionException(String message, boolean rootError) {
            super(message);
            this.rootError = rootError;
        }

        ArchiveResolutionException(String message, Throwable cause) {
            super(message, cause);
            this.rootError = false;
        }
    }

    /** 解析单个归档（full 直接返回自身；diff 自动定位其基准 full 归档）。 */
    static ResolvedArchive resolveArchive(Path archiveRoot, Path archiveFile) throws IOException {
        return resolveArchive(archiveRoot, archiveFile, null);
    }

    /**
     * 解析单个归档及其基准；若提供 {@code tarSupplier}，仅在定位差异归档基准时按需获取目录扫描结果。
     */
    static ResolvedArchive resolveArchive(Path archiveRoot, Path archiveFile,
            Supplier<List<ArchiveTarInfo>> tarSupplier) throws IOException {
        if (!Files.isDirectory(archiveRoot)) {
            throw new ArchiveResolutionException("Archive root not found: " + archiveRoot, true);
        }
        if (!Files.isRegularFile(archiveFile)) {
            throw new ArchiveResolutionException("Archive file not found: " + archiveFile, false);
        }
        ArchiveSnapshot meta = ArchiveFormatUtil.readSnapshot(archiveFile);
        if (meta == null) {
            throw new ArchiveResolutionException("Cannot read snapshot metadata from archive: " + archiveFile, false);
        }
        if (meta.isFull()) {
            return new ResolvedArchive(archiveFile, null);
        }
        if (meta.isDiff()) {
            List<ArchiveTarInfo> tars = tarSupplier != null ? tarSupplier.get() : scan(archiveRoot);
            Path fullTar;
            try {
                fullTar = fullAtEpoch(tars, meta.baseEpoch);
            } catch (IOException e) {
                throw new ArchiveResolutionException(
                        ArchiveFormatUtil.baselineArchiveErrorMessage(meta.baseEpoch, e), e);
            }
            return new ResolvedArchive(fullTar, archiveFile);
        }
        throw new ArchiveResolutionException("Unknown archive type in " + archiveFile + ": " + meta.type, false);
    }

    /**
     * 列出归档目录下的所有 {@code .tar} 常规文件，按文件名升序排列。
     */
    static List<Path> listTarFiles(Path archiveRoot) throws IOException {
        List<Path> tars = new ArrayList<>();
        try (var stream = Files.list(archiveRoot)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (path.getFileName().toString().endsWith(".tar") && Files.isRegularFile(path)) {
                    tars.add(path);
                }
            }
        }
        tars.sort(Comparator.comparing(path -> path.getFileName().toString()));
        return tars;
    }

    /**
     * 扫描归档目录下所有 {@code .tar}，解析 snapshot.bin，按 Epoch 秒倒序（最新在前）。
     * 目录不存在或为空时返回空列表。
     */
    public static List<ArchiveTarInfo> scan(Path archiveRoot) {
        List<ArchiveTarInfo> tars = new ArrayList<>();
        if (!Files.isDirectory(archiveRoot)) {
            return tars;
        }
        try {
            for (Path p : listTarFiles(archiveRoot)) {
                String name = p.getFileName().toString();
                long size = 0;
                try {
                    size = Files.size(p);
                } catch (IOException ignored) {
                    // fall through
                }
                tars.add(new ArchiveTarInfo(p, name, ArchiveFormatUtil.readSnapshot(p), size));
            }
        } catch (IOException ignored) {
            // fall through
        }
        tars.sort(Comparator
                .comparingLong((ArchiveTarInfo info) -> info.meta() == null ? Long.MIN_VALUE : info.meta().epoch)
                .reversed()
                .thenComparing(ArchiveTarInfo::fileName, Comparator.reverseOrder()));
        return tars;
    }

    /** 过滤出 full 归档（保持输入顺序：文件名倒序，最新在前）。 */
    public static List<ArchiveTarInfo> fulls(List<ArchiveTarInfo> tars) {
        List<ArchiveTarInfo> fulls = new ArrayList<>();
        for (ArchiveTarInfo t : tars) {
            if (t.meta() != null && t.meta().isFull()) {
                fulls.add(t);
            }
        }
        return fulls;
    }

    /**
     * Find the full archive whose metadata has the requested epoch.
     * <p>
     * When multiple full archives share the same epoch: identical
     * {@code snapshot.bin}
     * contents keep the first by ascending filename with a warning; conflicting
     * contents
     * throw an {@link IOException} listing every conflicting file.
     */
    public static Path fullAtEpoch(List<ArchiveTarInfo> tars, long epochSeconds) throws IOException {
        List<ArchiveTarInfo> matches = tars.stream()
                .filter(info -> info.meta() != null && info.meta().isFull()
                        && info.meta().epoch == epochSeconds)
                .sorted(Comparator.comparing(ArchiveTarInfo::fileName))
                .toList();
        if (matches.isEmpty())
            throw new IOException("No full archive for epoch: " + epochSeconds);
        if (matches.size() == 1)
            return matches.getFirst().tar();

        List<String> fileNames = matches.stream().map(ArchiveTarInfo::fileName).toList();
        byte[] baseline = readFullSnapshotBytes(matches.getFirst(), epochSeconds, fileNames);
        for (int i = 1; i < matches.size(); i++) {
            byte[] candidate = readFullSnapshotBytes(matches.get(i), epochSeconds, fileNames);
            if (!Arrays.equals(baseline, candidate)) {
                throw new IOException(ArchiveFormatUtil.conflictingFullMessage(epochSeconds, fileNames));
            }
        }
        ArchiveTarInfo kept = matches.getFirst();
        for (int i = 1; i < matches.size(); i++) {
            LOG.warn("{}", ArchiveFormatUtil.duplicateFullWarning(
                    epochSeconds, kept.fileName(), matches.get(i).fileName()));
        }
        return kept.tar();
    }

    private static byte[] readFullSnapshotBytes(ArchiveTarInfo info, long epochSeconds, List<String> fileNames)
            throws IOException {
        byte[] bytes;
        try {
            bytes = ArchiveFormatUtil.readSnapshotBytes(info.tar());
        } catch (IOException e) {
            throw new IOException(ArchiveFormatUtil.conflictingFullMessage(epochSeconds, fileNames), e);
        }
        if (bytes == null) {
            throw new IOException(ArchiveFormatUtil.conflictingFullMessage(epochSeconds, fileNames));
        }
        return bytes;
    }

    /**
     * Find a diff archive by target epoch and use the requested base when
     * available.
     */
    public static Path diffAtEpoch(List<ArchiveTarInfo> tars, long baseEpochSeconds, long targetEpochSeconds)
            throws IOException {
        List<ArchiveTarInfo> targetMatches = tars.stream()
                .filter(info -> info.meta() != null && info.meta().isDiff()
                        && info.meta().epoch == targetEpochSeconds)
                .toList();
        List<ArchiveTarInfo> baseMatches = targetMatches.stream()
                .filter(info -> info.meta().baseEpoch == baseEpochSeconds)
                .toList();
        if (baseMatches.size() == 1)
            return baseMatches.getFirst().tar();
        if (baseMatches.size() > 1)
            return uniqueTar(baseMatches, "diff", targetEpochSeconds);
        // A uniquely identified target with a bad baseline should reach
        // ArchiveRestorePlan, which reports the baseline mismatch explicitly.
        return uniqueTar(targetMatches, "diff", targetEpochSeconds);
    }

    private static Path uniqueTar(List<ArchiveTarInfo> matches, String type, long epochSeconds) throws IOException {
        if (matches.isEmpty())
            throw new IOException("No " + type + " archive for epoch: " + epochSeconds);
        if (matches.size() > 1) {
            throw new IOException("Multiple " + type + " archives for epoch " + epochSeconds + ": "
                    + matches.stream().map(ArchiveTarInfo::fileName).toList());
        }
        return matches.getFirst().tar();
    }

}
