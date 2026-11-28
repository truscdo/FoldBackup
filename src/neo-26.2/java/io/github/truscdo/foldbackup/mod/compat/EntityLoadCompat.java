package io.github.truscdo.foldbackup.mod.compat;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntitySpawnRequest;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;

import java.util.Optional;

/** 跨 MC 版本的实体 NBT 反序列化适配器（26.2+ 实现）。 */
final class EntityLoadCompat {
    private EntityLoadCompat() {}

    static Optional<Entity> loadEntity(CompoundTag tag, ServerLevel level) {
        ValueInput input = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag);
        return EntityType.create(input, level, new EntitySpawnRequest(EntitySpawnReason.LOAD, false));
    }
}
