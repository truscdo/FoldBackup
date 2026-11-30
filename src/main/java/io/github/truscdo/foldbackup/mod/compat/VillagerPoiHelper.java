package io.github.truscdo.foldbackup.mod.compat;

import io.github.truscdo.foldbackup.core.format.ChunkCoordinates;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;

/** 跨 MC 版本的村民 POI 票据统计共享实现，避免各版本的 {@link EntityCompat} 重复维护循环逻辑。 */
final class VillagerPoiHelper {
    private VillagerPoiHelper() {}

    record PoiMemoryClaim<D, P>(D dimension, BlockPos pos, Predicate<P> typePredicate) {}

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
        List<List<PoiMemoryClaim<ResourceKey<Level>, Holder<PoiType>>>> villagerMemories =
                new ArrayList<>(villagers.size());
        for (V villager : villagers) {
            List<PoiMemoryClaim<ResourceKey<Level>, Holder<PoiType>>> claims = new ArrayList<>();
            for (Map.Entry<MemoryModuleType<GlobalPos>, BiPredicate<V, Holder<PoiType>>> memory
                    : poiMemories.entrySet()) {
                var position = villager.getBrain().getMemory(memory.getKey());
                if (position.isEmpty()) continue;
                GlobalPos globalPos = position.get();
                BiPredicate<V, Holder<PoiType>> predicate = memory.getValue();
                claims.add(new PoiMemoryClaim<>(
                        globalPos.dimension(),
                        globalPos.pos(),
                        type -> predicate.test(villager, type)));
            }
            villagerMemories.add(claims);
        }
        return countHolders(villagerMemories, level.dimension(), targetChunkX, targetChunkZ, poiManager::getType);
    }

    static <D, P> Map<BlockPos, Integer> countHolders(
            Iterable<? extends Iterable<PoiMemoryClaim<D, P>>> villagerMemories,
            D targetDimension,
            int targetChunkX,
            int targetChunkZ,
            Function<BlockPos, Optional<P>> poiTypeLookup) {
        Map<BlockPos, Integer> counts = new HashMap<>();
        for (Iterable<PoiMemoryClaim<D, P>> memories : villagerMemories) {
            Set<BlockPos> counted = new HashSet<>();
            for (PoiMemoryClaim<D, P> claim : memories) {
                if (!Objects.equals(claim.dimension(), targetDimension)) continue;
                BlockPos pos = claim.pos();
                if (ChunkCoordinates.blockToChunk(pos.getX()) != targetChunkX
                        || ChunkCoordinates.blockToChunk(pos.getZ()) != targetChunkZ) continue;
                Optional<P> type = poiTypeLookup.apply(pos);
                if (type.isEmpty() || !claim.typePredicate().test(type.get())) continue;
                // One villager holds at most one ticket at a given position.
                if (counted.add(pos)) counts.merge(pos, 1, Integer::sum);
            }
        }
        return counts;
    }
}
