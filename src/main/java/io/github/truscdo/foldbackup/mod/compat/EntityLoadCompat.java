package io.github.truscdo.foldbackup.mod.compat;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;

import java.util.Optional;

/** 跨 MC 版本的实体 NBT 反序列化适配器（1.21.1 基线实现）。 */
final class EntityLoadCompat {
    private EntityLoadCompat() {}

    static Optional<Entity> loadEntity(CompoundTag tag, ServerLevel level) {
        return EntityType.create(tag, level);
    }
}
