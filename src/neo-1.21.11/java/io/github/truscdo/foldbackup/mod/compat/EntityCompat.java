package io.github.truscdo.foldbackup.mod.compat;

import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;

import java.util.Map;
import java.util.Optional;

/** 跨 MC 版本的实体序列化/加载、骑乘与村民 POI 适配器（1.21.11 ~ 26.2+ 实现）。 */
public final class EntityCompat {
    private EntityCompat() {}

    public static Optional<Entity> loadEntity(CompoundTag tag, ServerLevel level) {
        return EntityLoadCompat.loadEntity(tag, level);
    }

    /** 将实体及其类型 ID 序列化为 NBT；不可保存时返回 {@code null}。 */
    public static CompoundTag saveEntity(Entity entity, ServerLevel level) {
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
        return entity.save(output) ? output.buildResult() : null;
    }

    /** 将实体状态序列化为不含类型 ID 的 NBT（预览统计使用）。 */
    public static CompoundTag saveEntityWithoutId(Entity entity, ServerLevel level) {
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
        entity.saveWithoutId(output);
        return output.buildResult();
    }

    public static boolean startRidingForced(Entity passenger, Entity vehicle) {
        return passenger.startRiding(vehicle, true, false);
    }

    /**
     * 原版只在 Villager#die 里释放 POI 票据。discard() 不经过 die，而 LivingEntity#remove 会清空 brain，
     * 之后 releasePoi 已读不到记忆，所以必须在删除前手工释放，否则区块外的票据会永久占用。
     */
    public static void releaseVillagerPoiClaims(Entity entity) {
        if (!(entity instanceof Villager villager)) return;
        for (MemoryModuleType<GlobalPos> memory : Villager.POI_MEMORIES.keySet()) {
            villager.releasePoi(memory);
        }
    }

    /** 统计给定包围盒内已加载村民在目标区块中持有的 POI 票据数量。 */
    public static Map<BlockPos, Integer> countVillagerPoiHolders(
            ServerLevel level, AABB area, int targetChunkX, int targetChunkZ, PoiManager poiManager) {
        return VillagerPoiHelper.countHolders(
                level, area, targetChunkX, targetChunkZ, poiManager, Villager.class, Villager.POI_MEMORIES);
    }
}
