package io.github.truscdo.foldbackup.mod.rollback;

import com.mojang.serialization.Lifecycle;
import io.github.truscdo.foldbackup.mod.compat.ChunkCompat;
import net.minecraft.SharedConstants;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class InMemoryChunkRollbackHandlerTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 16, 32})
    void copiedStatesCanGrowWithoutChangingSource(int paletteSize) {
        BlockState initial = Block.BLOCK_STATE_REGISTRY.byId(0);
        var source = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, initial,
                PalettedContainer.Strategy.SECTION_STATES);
        for (int i = 0; i < paletteSize; i++) {
            source.set(i & 15, 0, i >> 4, Block.BLOCK_STATE_REGISTRY.byId(i));
        }

        var copy = InMemoryChunkRollbackHandler.copyWritableStates(source);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertSame(source.get(x, y, z), copy.get(x, y, z));
                }
            }
        }

        BlockState added = Block.BLOCK_STATE_REGISTRY.byId(paletteSize);
        copy.set(15, 15, 15, added);
        assertSame(added, copy.get(15, 15, 15));
        assertSame(initial, source.get(15, 15, 15));

        // 源容器仍能独立扩容，不影响已交给活动区块的副本。
        source.set(15, 15, 15, Block.BLOCK_STATE_REGISTRY.byId(paletteSize + 1));
        assertSame(added, copy.get(15, 15, 15));
    }

    @Test
    void createAirStatesClearsNonAirTemplate() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState air = Blocks.AIR.defaultBlockState();
        var stoneTemplate = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, stone,
                PalettedContainer.Strategy.SECTION_STATES);

        var airStates = InMemoryChunkRollbackHandler.createAirStates(stoneTemplate);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertSame(air, airStates.get(x, y, z));
                    assertSame(stone, stoneTemplate.get(x, y, z));
                }
            }
        }
    }

    @Test
    void chunkCompatMarkUnsavedMarksChunkUnsaved() {
        MappedRegistry<Biome> biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.experimental());
        Biome minimalBiome = new Biome.BiomeBuilder()
                .hasPrecipitation(false)
                .temperature(0.5f)
                .downfall(0.5f)
                .specialEffects(new BiomeSpecialEffects.Builder()
                        .fogColor(0)
                        .waterColor(0)
                        .waterFogColor(0)
                        .skyColor(0)
                        .build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY)
                .generationSettings(BiomeGenerationSettings.EMPTY)
                .build();
        biomes.register(Biomes.PLAINS, minimalBiome, net.minecraft.core.RegistrationInfo.BUILT_IN);

        ProtoChunk chunk = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY,
                LevelHeightAccessor.create(0, 16), biomes, null);
        chunk.setUnsaved(false);
        assertFalse(chunk.isUnsaved());

        ChunkCompat.markUnsaved(chunk);
        assertTrue(chunk.isUnsaved());
    }
}
