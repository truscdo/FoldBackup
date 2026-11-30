package io.github.truscdo.foldbackup.mod.compat;

import io.github.truscdo.foldbackup.mod.compat.VillagerPoiHelper.PoiMemoryClaim;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VillagerPoiHelperTest {

    @Test
    void ignoresClaimsFromOtherDimensions() {
        BlockPos overworldPos = new BlockPos(3, 64, 5);
        BlockPos netherPos = new BlockPos(4, 64, 5);
        Map<BlockPos, String> pois = Map.of(
                overworldPos, "job",
                netherPos, "job");

        List<List<PoiMemoryClaim<String, String>>> villagers = List.of(
                List.of(
                        new PoiMemoryClaim<>("minecraft:the_nether", netherPos, "job"::equals),
                        new PoiMemoryClaim<>("minecraft:overworld", overworldPos, "job"::equals)));

        List<BlockPos> lookedUp = new ArrayList<>();
        Map<BlockPos, Integer> counts = VillagerPoiHelper.countHolders(
                villagers,
                "minecraft:overworld",
                0,
                0,
                pos -> {
                    lookedUp.add(pos);
                    return Optional.ofNullable(pois.get(pos));
                });

        assertEquals(Map.of(overworldPos, 1), counts);
        assertEquals(List.of(overworldPos), lookedUp);
    }

    @Test
    void ignoresClaimsOutsideTargetChunkIncludingNegativeBoundaries() {
        BlockPos inOriginMin = new BlockPos(0, 64, 0);
        BlockPos inOriginMax = new BlockPos(15, 64, 15);
        BlockPos westNeighbor = new BlockPos(-1, 64, 0);
        BlockPos northNeighbor = new BlockPos(0, 64, -1);
        BlockPos eastNeighbor = new BlockPos(16, 64, 0);
        BlockPos southNeighbor = new BlockPos(0, 64, 16);

        List<List<PoiMemoryClaim<String, String>>> originVillagers = List.of(List.of(
                new PoiMemoryClaim<>("overworld", inOriginMin, "bed"::equals),
                new PoiMemoryClaim<>("overworld", inOriginMax, "bed"::equals),
                new PoiMemoryClaim<>("overworld", westNeighbor, "bed"::equals),
                new PoiMemoryClaim<>("overworld", northNeighbor, "bed"::equals),
                new PoiMemoryClaim<>("overworld", eastNeighbor, "bed"::equals),
                new PoiMemoryClaim<>("overworld", southNeighbor, "bed"::equals)));

        List<BlockPos> originLookedUp = new ArrayList<>();
        Map<BlockPos, Integer> originCounts = VillagerPoiHelper.countHolders(
                originVillagers,
                "overworld",
                0,
                0,
                pos -> {
                    originLookedUp.add(pos);
                    return Optional.of("bed");
                });

        assertEquals(Map.of(inOriginMin, 1, inOriginMax, 1), originCounts);
        assertEquals(List.of(inOriginMin, inOriginMax), originLookedUp);

        BlockPos inNegMax = new BlockPos(-1, 64, -1);
        BlockPos inNegMin = new BlockPos(-16, 64, -16);
        BlockPos negOutEast = new BlockPos(0, 64, -1);
        BlockPos negOutSouth = new BlockPos(-1, 64, 0);
        BlockPos negOutWest = new BlockPos(-17, 64, -16);
        BlockPos negOutNorth = new BlockPos(-16, 64, -17);

        List<List<PoiMemoryClaim<String, String>>> negVillagers = List.of(List.of(
                new PoiMemoryClaim<>("overworld", inNegMax, "bed"::equals),
                new PoiMemoryClaim<>("overworld", inNegMin, "bed"::equals),
                new PoiMemoryClaim<>("overworld", negOutEast, "bed"::equals),
                new PoiMemoryClaim<>("overworld", negOutSouth, "bed"::equals),
                new PoiMemoryClaim<>("overworld", negOutWest, "bed"::equals),
                new PoiMemoryClaim<>("overworld", negOutNorth, "bed"::equals)));

        List<BlockPos> negLookedUp = new ArrayList<>();
        Map<BlockPos, Integer> negCounts = VillagerPoiHelper.countHolders(
                negVillagers,
                "overworld",
                -1,
                -1,
                pos -> {
                    negLookedUp.add(pos);
                    return Optional.of("bed");
                });

        assertEquals(Map.of(inNegMax, 1, inNegMin, 1), negCounts);
        assertEquals(List.of(inNegMax, inNegMin), negLookedUp);
    }

    @Test
    void ignoresMissingOrMismatchedPoiTypes() {
        BlockPos missingPoi = new BlockPos(1, 64, 1);
        BlockPos wrongType = new BlockPos(2, 64, 2);
        BlockPos matchedPoi = new BlockPos(3, 64, 3);
        Map<BlockPos, String> pois = Map.of(
                wrongType, "home",
                matchedPoi, "job");

        List<List<PoiMemoryClaim<String, String>>> villagers = List.of(List.of(
                new PoiMemoryClaim<>("overworld", missingPoi, "job"::equals),
                new PoiMemoryClaim<>("overworld", wrongType, "job"::equals),
                new PoiMemoryClaim<>("overworld", matchedPoi, "job"::equals)));

        Map<BlockPos, Integer> counts = VillagerPoiHelper.countHolders(
                villagers,
                "overworld",
                0,
                0,
                pos -> Optional.ofNullable(pois.get(pos)));

        assertEquals(Map.of(matchedPoi, 1), counts);
    }

    @Test
    void deduplicatesMultipleMemoriesOfSameVillagerAtSamePosition() {
        BlockPos posCopy1 = new BlockPos(4, 64, 4);
        BlockPos posCopy2 = new BlockPos(4, 64, 4);
        BlockPos posCopy3 = new BlockPos(4, 64, 4);

        List<List<PoiMemoryClaim<String, String>>> villagers = List.of(List.of(
                new PoiMemoryClaim<>("overworld", posCopy1, "home"::equals),
                new PoiMemoryClaim<>("overworld", posCopy2, "job"::equals),
                new PoiMemoryClaim<>("overworld", posCopy3, "job"::equals)));

        Map<BlockPos, Integer> counts = VillagerPoiHelper.countHolders(
                villagers,
                "overworld",
                0,
                0,
                pos -> Optional.of("job"));

        assertEquals(Map.of(new BlockPos(4, 64, 4), 1), counts);
    }

    @Test
    void aggregatesMultipleVillagersAcrossPositionsAndHandlesEmptyInput() {
        BlockPos sharedJob = new BlockPos(5, 64, 5);
        BlockPos secondPos = new BlockPos(8, 65, 9);
        Map<BlockPos, String> pois = Map.of(
                sharedJob, "job",
                secondPos, "bell");

        List<List<PoiMemoryClaim<String, String>>> villagers = List.of(
                List.of(
                        new PoiMemoryClaim<>("overworld", sharedJob, "job"::equals),
                        new PoiMemoryClaim<>("overworld", secondPos, "bell"::equals)),
                List.of(
                        new PoiMemoryClaim<>("overworld", new BlockPos(5, 64, 5), "job"::equals)),
                List.of());

        Map<BlockPos, Integer> counts = VillagerPoiHelper.countHolders(
                villagers,
                "overworld",
                0,
                0,
                pos -> Optional.ofNullable(pois.get(pos)));

        assertEquals(Map.of(sharedJob, 2, secondPos, 1), counts);

        Map<BlockPos, Integer> emptyCounts = VillagerPoiHelper.countHolders(
                List.of(),
                "overworld",
                0,
                0,
                pos -> Optional.ofNullable(pois.get(pos)));
        assertTrue(emptyCounts.isEmpty());
    }
}
