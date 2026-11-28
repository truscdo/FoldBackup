package io.github.truscdo.foldbackup.mod.compat;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

/** 跨 MC 版本的区块反序列化适配器（1.21.1 基线实现）。 */
public final class ChunkCompat {
    private ChunkCompat() {}

    public static ChunkAccess readChunk(
            ServerLevel level,
            PoiManager poiManager,
            RegionStorageInfo storageInfo,
            ChunkPos chunkPos,
            CompoundTag chunkNbt) {
        return ChunkSerializer.read(level, poiManager, storageInfo, chunkPos, chunkNbt);
    }
}
