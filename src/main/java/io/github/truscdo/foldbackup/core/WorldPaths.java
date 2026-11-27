package io.github.truscdo.foldbackup.core;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * 离线 CLI 路径使用的快照维度子路径前缀与世界根目录解析规则。
 * <p>
 * 跨版本工作说明：
 * <ul>
 *   <li>在将原版维度也统一存储于 {@code dimensions/<namespace>/<path>} 下的高版本 Minecraft 中，
 *       {@link #dimensionSubPath(Path)} 与 {@link #worldRoot(Path)} 会直接命中 {@link #CUSTOM_DIMENSIONS_DIR} 分支。</li>
 *   <li>{@link #OVERWORLD_SUBPATH}、{@link #NETHER_DIR}、{@link #END_DIR}、{@link #BUILTIN_DIMENSION_DIRS}
 *       以及 {@link #dimensionSubPath(String)} 仅为兼容低版本（如 1.21.x）存档目录结构而保留。</li>
 * </ul>
 * 不应将 {@code WorldPaths} 及其低版本兼容常量作为跨版本稳定路径契约；
 * 在线服务端维度映射应以 {@code DimensionPath}（委托给 Minecraft 运行时
 * {@code DimensionType.getStorageFolder}）为准。
 */
public final class WorldPaths {
    /** 低版本主世界子路径前缀（世界根目录），用于未统一维度目录的旧版布局。 */
    public static final String OVERWORLD_SUBPATH = "";
    /** 低版本下界目录名（1.21.x 及更早版本）。 */
    public static final String NETHER_DIR = "DIM-1";
    /** 低版本末地目录名（1.21.x 及更早版本）。 */
    public static final String END_DIR = "DIM1";
    /** 统一维度目录名，用于自定义维度以及高版本 Minecraft 的原版维度。 */
    public static final String CUSTOM_DIMENSIONS_DIR = "dimensions";

    /** 仅用于兼容旧版离线存档的内置维度目录名集合。 */
    private static final Set<String> BUILTIN_DIMENSION_DIRS = Set.of(NETHER_DIR, END_DIR);

    private WorldPaths() {}

    public static String dimensionSubPath(String worldDirName) {
        return switch (worldDirName) {
            case NETHER_DIR -> NETHER_DIR + "/";
            case END_DIR -> END_DIR + "/";
            default -> OVERWORLD_SUBPATH;
        };
    }

    public static String dimensionSubPath(Path dimensionDirectory) {
        Path directory = dimensionDirectory.toAbsolutePath().normalize();
        Path customRoot = findCustomDimensionsDir(directory);
        if (customRoot != null) {
            return customRoot.getParent().relativize(directory).toString().replace('\\', '/') + "/";
        }
        return directory.getFileName() == null
                ? OVERWORLD_SUBPATH
                : dimensionSubPath(directory.getFileName().toString());
    }

    public static Path worldRoot(Path dimensionDirectory) {
        Path directory = dimensionDirectory.toAbsolutePath().normalize();
        Path customRoot = findCustomDimensionsDir(directory);
        if (customRoot != null) {
            return customRoot.getParent();
        }
        if (directory.getFileName() != null
                && BUILTIN_DIMENSION_DIRS.contains(directory.getFileName().toString())
                && directory.getParent() != null) {
            return directory.getParent();
        }
        return directory;
    }

    /**
     * 为维度路径（{@code <worldRoot>/dimensions/<namespace>/<path...>}）定位外层的
     * {@code <worldRoot>/dimensions} 目录；若向上查找时先遇到世界根目录标记
     * （{@code level.dat} 或 {@code session.lock}），则立即停止并返回 {@code null}。
     */
    private static Path findCustomDimensionsDir(Path directory) {
        if (isWorldRootMarkerPresent(directory)) {
            return null;
        }
        for (Path p = directory.getParent(); p != null; p = p.getParent()) {
            if (isWorldRootMarkerPresent(p)) {
                return null;
            }
            if (p.getFileName() != null
                    && p.getFileName().toString().equals(CUSTOM_DIMENSIONS_DIR)
                    && p.getParent() != null
                    && p.relativize(directory).getNameCount() >= 2) {
                return p;
            }
        }
        return null;
    }

    private static boolean isWorldRootMarkerPresent(Path dir) {
        return Files.exists(dir.resolve("level.dat")) || Files.exists(dir.resolve("session.lock"));
    }
}
