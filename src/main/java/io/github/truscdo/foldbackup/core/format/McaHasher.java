package io.github.truscdo.foldbackup.core.format;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Hashes regular file bytes and locates external chunk files for a Region. */
public final class McaHasher {
    private McaHasher() {}

    /** 单目录内按 (regionX, regionZ) 归组的不可变 .mcc 索引。 */
    public static final class MccDirectoryIndex {
        public static final MccDirectoryIndex EMPTY = new MccDirectoryIndex(Map.of());

        private final Map<Long, List<Path>> byRegion;

        private MccDirectoryIndex(Map<Long, List<Path>> byRegion) {
            this.byRegion = byRegion;
        }

        public List<Path> forRegion(int regionX, int regionZ) {
            return byRegion.getOrDefault(packRegionKey(regionX, regionZ), List.of());
        }

        public boolean isEmpty() {
            return byRegion.isEmpty();
        }
    }

    /** 将 (regionX, regionZ) 无碰撞打包为 long 键。 */
    public static long packRegionKey(int regionX, int regionZ) {
        return AnvilFormat.packRegionKey(regionX, regionZ);
    }

    /** XXH3-128 of a regular file's original bytes. */
    public static String hashFile(Path filePath) throws IOException {
        return inspectFile(filePath).hash();
    }

    /** Content identity and length from the same read, independent of later file changes. */
    public record FileHash(String hash, long length) {}

    public static FileHash inspectFile(Path filePath) throws IOException {
        var hash = new io.github.truscdo.foldbackup.core.StreamingHash.Hash128();
        try (var input = Files.newInputStream(filePath)) {
            long length = io.github.truscdo.foldbackup.core.StreamingHash.read(input, hash);
            return new FileHash(hash.fileHex(), length);
        }
    }

    /** 单次扫描指定目录，构建该目录的不可变 .mcc 反向索引。 */
    public static MccDirectoryIndex indexMccDirectory(Path regionDir) throws IOException {
        if (regionDir == null || !Files.isDirectory(regionDir)) {
            return MccDirectoryIndex.EMPTY;
        }
        Map<Long, List<Path>> grouped = new HashMap<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(regionDir, "*.mcc")) {
            for (Path entry : stream) {
                addMccEntry(grouped, entry);
            }
        }
        return freezeIndex(grouped);
    }

    /** 基于已收集的单目录文件列表构建不可变 .mcc 反向索引（零额外文件系统遍历）。 */
    public static MccDirectoryIndex indexMccDirectoryFiles(Collection<Path> files) {
        if (files == null || files.isEmpty()) {
            return MccDirectoryIndex.EMPTY;
        }
        Map<Long, List<Path>> grouped = new HashMap<>();
        for (Path entry : files) {
            addMccEntry(grouped, entry);
        }
        return freezeIndex(grouped);
    }

    /** 基于已收集的跨目录文件列表，按规范化父目录分组构建 .mcc 反向索引（零额外文件系统遍历）。 */
    public static Map<Path, MccDirectoryIndex> indexMccFiles(Collection<Path> files) {
        if (files == null || files.isEmpty()) {
            return Map.of();
        }
        Map<Path, Map<Long, List<Path>>> byDir = new HashMap<>();
        for (Path entry : files) {
            if (entry == null) {
                continue;
            }
            Path fileName = entry.getFileName();
            if (fileName == null) {
                continue;
            }
            Long regionKey = parseMccRegionKey(fileName.toString());
            if (regionKey == null) {
                continue;
            }
            Path parent = entry.getParent();
            Path normalizedParent = parent != null ? parent.normalize() : null;
            byDir.computeIfAbsent(normalizedParent, k -> new HashMap<>())
                    .computeIfAbsent(regionKey, k -> new ArrayList<>())
                    .add(entry);
        }
        if (byDir.isEmpty()) {
            return Map.of();
        }
        Map<Path, MccDirectoryIndex> result = new HashMap<>(byDir.size() * 2);
        for (Map.Entry<Path, Map<Long, List<Path>>> dirEntry : byDir.entrySet()) {
            MccDirectoryIndex index = freezeIndex(dirEntry.getValue());
            if (!index.isEmpty()) {
                result.put(dirEntry.getKey(), index);
            }
        }
        return result.isEmpty() ? Map.of() : Collections.unmodifiableMap(result);
    }

    /** Find and sort all .mcc files whose chunk coordinates belong to a Region. */
    public static List<Path> findMccFilesForRegion(Path regionDir, int regionX, int regionZ) throws IOException {
        List<Path> result = new ArrayList<>();
        if (regionDir == null || !Files.isDirectory(regionDir)
                || !AnvilFormat.isValidRegionCoord(regionX) || !AnvilFormat.isValidRegionCoord(regionZ)) {
            return result;
        }
        long targetKey = packRegionKey(regionX, regionZ);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(regionDir, "*.mcc")) {
            for (Path entry : stream) {
                Path fileName = entry.getFileName();
                if (fileName == null) {
                    continue;
                }
                Long regionKey = parseMccRegionKey(fileName.toString());
                if (regionKey != null && regionKey == targetKey) {
                    result.add(entry);
                }
            }
        }
        Collections.sort(result);
        return result;
    }

    private static void addMccEntry(Map<Long, List<Path>> grouped, Path entry) {
        if (entry == null) {
            return;
        }
        Path fileName = entry.getFileName();
        if (fileName == null) {
            return;
        }
        Long regionKey = parseMccRegionKey(fileName.toString());
        if (regionKey != null) {
            grouped.computeIfAbsent(regionKey, k -> new ArrayList<>()).add(entry);
        }
    }

    private static MccDirectoryIndex freezeIndex(Map<Long, List<Path>> grouped) {
        if (grouped.isEmpty()) {
            return MccDirectoryIndex.EMPTY;
        }
        Map<Long, List<Path>> frozen = new HashMap<>(grouped.size() * 2);
        for (Map.Entry<Long, List<Path>> entry : grouped.entrySet()) {
            List<Path> list = entry.getValue();
            Collections.sort(list);
            frozen.put(entry.getKey(), List.copyOf(list));
        }
        return new MccDirectoryIndex(Collections.unmodifiableMap(frozen));
    }

    private static Long parseMccRegionKey(String fileName) {
        AnvilFormat.ChunkCoords chunk = AnvilFormat.tryParseChunkFileName(fileName);
        return chunk != null ? chunk.region().packedKey() : null;
    }
}
