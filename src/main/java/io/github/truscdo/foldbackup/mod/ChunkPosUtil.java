package io.github.truscdo.foldbackup.mod;

import net.minecraft.world.level.ChunkPos;

/**
 * 跨 MC 版本的 {@link ChunkPos} 通用访问辅助类。
 * <p>
 * MC 26.1+ 将 {@code ChunkPos} 改为 record（移除公有 {@code x}/{@code z} 字段并把
 * {@code toLong()} 改名为 {@code pack()}），通过 {@code getMinBlockX/Z() >> 4} 与
 * 显式位打包保持 1.21.1 ~ 26.3+ 源码与语义完全等价。
 */
public final class ChunkPosUtil {

    private ChunkPosUtil() {}

    public static int x(ChunkPos pos) {
        return pos.getMinBlockX() >> 4;
    }

    public static int z(ChunkPos pos) {
        return pos.getMinBlockZ() >> 4;
    }

    public static long pack(int chunkX, int chunkZ) {
        return ((long) chunkX & 0xFFFFFFFFL) | (((long) chunkZ & 0xFFFFFFFFL) << 32);
    }

    public static long pack(ChunkPos pos) {
        return pack(x(pos), z(pos));
    }
}
