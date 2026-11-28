package io.github.truscdo.foldbackup.mod.compat;

import io.github.truscdo.foldbackup.core.format.ChunkCoordinates;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

/** 跨 MC 版本的村民 POI 票据统计共享实现，避免各版本的 {@link EntityCompat} 重复维护循环逻辑。 */
final class VillagerPoiHelper {
    private VillagerPoiHelper() {}

    static <V extends LivingEntity> Map<BlockPos, Integer> countHolders(
            ServerLevel level,
            AABB area,
            int targetChunkX,
            int targetChunkZ,
            PoiManager poiManager,
            Class<V> villagerClass,
            Map<MemoryModuleType<GlobalPos>, BiPredicate<V, Holder<PoiType>>> poiMemories) {
        List<V> villagers = level.getEntitiesOfClass(
                villagerClass, area, villager -> !villager.isRemoved());

        Map<BlockPos, Integer> counts = new HashMap<>();
        for (V villager : villagers) {
            Set<BlockPos> counted = new HashSet<>();
            for (Map.Entry<MemoryModuleType<GlobalPos>, BiPredicate<V, Holder<PoiType>>> memory
                    : poiMemories.entrySet()) {
                var position = villager.getBrain().getMemory(memory.getKey());
                if (position.isEmpty()) continue;
                GlobalPos globalPos = position.get();
                if (!globalPos.dimension().equals(level.dimension())) continue;
                BlockPos pos = globalPos.pos();
                if (ChunkCoordinates.blockToChunk(pos.getX()) != targetChunkX
                        || ChunkCoordinates.blockToChunk(pos.getZ()) != targetChunkZ) continue;
                var type = poiManager.getType(pos);
                if (type.isEmpty() || !memory.getValue().test(villager, type.get())) continue;
                // One villager holds at most one ticket at a given position.
                if (counted.add(pos)) counts.merge(pos, 1, Integer::sum);
            }
        }
        return counts;
    }
}
