package io.github.truscdo.foldbackup.core.store;

import java.nio.file.Path;

/**
 * 全局备份目录到游戏存档快照仓库的映射规则。
 * <p>
 * 专用服务器只有一个游戏存档，快照仓库即全局备份目录；单机（集成服务器）允许同一实例内
 * 存在多个游戏存档，每个游戏存档使用全局备份目录下的独立子目录。索引、blob 与计时状态
 * 都位于各自的快照仓库下，因此不同游戏存档互不共享。
 * <p>
 * 纯函数，不依赖 Minecraft 类型，便于单元测试。
 */
public final class RepositoryLayout {

    /** 无法从存档路径推出目录名时使用的名称。 */
    public static final String FALLBACK_WORLD_NAME = "world";

    /** 仓库内部文件名与子目录常量（由 store 与 cleanup 共用）。 */
    public static final String INDEX_FILE = "index.db";
    public static final String TMP_SUFFIX = ".tmp";
    public static final String INDEX_TMP_FILE = INDEX_FILE + TMP_SUFFIX;
    public static final String INDEX_LOCK_FILE = INDEX_FILE + ".lock";
    public static final String BLOBS_DIR = "blobs";
    public static final String WIP_SUFFIX = ".wip";

    private RepositoryLayout() {
    }

    /**
     * 从游戏存档目录推出游戏存档目录名。
     *
     * @param worldSavePath 游戏存档目录（对应 {@code LevelResource.ROOT}）
     * @return 游戏存档目录名；路径缺失父目录时返回 {@link #FALLBACK_WORLD_NAME}
     */
    public static String worldName(Path worldSavePath) {
        if (worldSavePath == null) {
            return FALLBACK_WORLD_NAME;
        }
        Path parent = worldSavePath.getParent();
        if (parent == null) {
            return FALLBACK_WORLD_NAME;
        }
        Path name = parent.getFileName();
        if (name == null) {
            return FALLBACK_WORLD_NAME;
        }
        String text = name.toString();
        return text.isBlank() ? FALLBACK_WORLD_NAME : text;
    }

    /**
     * 解析游戏存档的快照仓库目录。
     *
     * @param baseRoot        全局备份目录（{@code general.backupPath} 解析结果）
     * @param worldSavePath   游戏存档目录
     * @param dedicatedServer 是否为专用服务器
     * @return 专用服务器返回 {@code baseRoot}，单机返回 {@code baseRoot/<游戏存档目录名>}
     */
    public static Path repoRoot(Path baseRoot, Path worldSavePath, boolean dedicatedServer) {
        if (baseRoot == null) {
            throw new IllegalArgumentException("baseRoot must not be null");
        }
        return dedicatedServer ? baseRoot : baseRoot.resolve(worldName(worldSavePath));
    }
}
