package io.github.truscdo.foldbackup.mod;

import io.github.truscdo.foldbackup.core.WorldPaths;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.dimension.DimensionType;

import java.nio.file.Path;

/** 将服务端维度映射到世界快照中的区域文件路径。 */
public final class DimensionPath {
    private DimensionPath() {}

    public static String forLevel(ServerLevel level) {
        Path folder = DimensionType.getStorageFolder(level.dimension(), Path.of(""));
        String rel = folder.normalize().toString().replace('\\', '/');
        if (rel.isEmpty() || ".".equals(rel)) {
            return WorldPaths.OVERWORLD_SUBPATH;
        }
        return rel.endsWith("/") ? rel : rel + "/";
    }
}
