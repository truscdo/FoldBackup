package io.github.truscdo.foldbackup.mod.preview;

import io.github.truscdo.foldbackup.core.rollback.ChunkRollbackSupport;
import io.github.truscdo.foldbackup.core.rollback.PreviewDifference;
import io.github.truscdo.foldbackup.core.rollback.PreviewDifference.Counts;
import io.github.truscdo.foldbackup.core.rollback.PreviewSnapshotReader;
import io.github.truscdo.foldbackup.core.store.BlobStore;
import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import io.github.truscdo.foldbackup.core.format.ChunkCoordinates;
import io.github.truscdo.foldbackup.core.format.EntityRegionCodec;
import io.github.truscdo.foldbackup.mod.ChunkEntityQuery;
import io.github.truscdo.foldbackup.mod.ChunkPosUtil;
import io.github.truscdo.foldbackup.mod.NbtRead;
import io.github.truscdo.foldbackup.mod.SnapshotNbt;
import com.mojang.serialization.Codec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.io.IOException;
import java.util.*;

/** 只解析数值数据：绝不构造区块、方块实体或实体对象。 */
public final class PreviewData {
    private static final Codec<List<BlockState>> PALETTE_CODEC = BlockState.CODEC.listOf();

    /** error 非空表示统计不可用，而不是历史实体集为空。 */
    public record EntityData(Map<UUID, CompoundTag> entities,
            ChunkRollbackSupport.EntitySnapshotState state, String error) {
    }

    public record Raw(long epochSeconds, String snapshotId, CompoundTag blocks, EntityData entities) {
    }

    public record State(BlockState[] blocks, Map<BlockPos, CompoundTag> blockEntities) {
    }

    private PreviewData() {
    }

    /** 单个 16x16x16 区段内的方块展平槽位数。 */
    static final int SECTION_BLOCKS = 4096;

    /** 按当前世界高度分配以空气填充前的整列方块状态数组。 */
    static BlockState[] allocateBlocks(LevelHeightAccessor level) {
        return new BlockState[level.getHeight() * 256];
    }

    /** 预览区块方块数组的唯一展平索引公式（sectionIndex, x, y, z -> array index）。 */
    static int blockIndex(int sectionIndex, int x, int y, int z) {
        return sectionIndex * SECTION_BLOCKS + y * 256 + z * 16 + x;
    }

    public static Raw read(SnapshotStore store, BlobStore blobs, ChunkPos pos, long epochSeconds, String dimension)
            throws IOException {
        var raw = PreviewSnapshotReader.read(store, blobs, ChunkPosUtil.x(pos), ChunkPosUtil.z(pos), epochSeconds, dimension);
        CompoundTag blocks = SnapshotNbt.read(raw.blocks());
        return new Raw(raw.epochSeconds(), raw.snapshotId(), blocks, decodeEntities(raw));
    }

    private static EntityData decodeEntities(PreviewSnapshotReader.Snapshot raw) {
        if (raw.entityError() != null)
            return new EntityData(Map.of(), null, raw.entityError());
        try {
            var snapshot = raw.entities();
            Map<UUID, CompoundTag> tags = new HashMap<>();
            for (var entity : snapshot.snapshot().entities())
                collectEntity(entity, null, tags);
            return new EntityData(Map.copyOf(tags), snapshot.state(), null);
        } catch (Exception e) {
            return new EntityData(Map.of(), null, "历史实体解析失败: " + e.getMessage());
        }
    }

    public static State decode(Raw raw, LevelHeightAccessor level, ChunkPos pos) throws IOException {
        CompoundTag tag = raw.blocks;
        int chunkX = ChunkPosUtil.x(pos);
        int chunkZ = ChunkPosUtil.z(pos);
        if (!NbtRead.hasInt(tag, "xPos") || !NbtRead.hasInt(tag, "zPos")
                || NbtRead.getInt(tag, "xPos") != chunkX || NbtRead.getInt(tag, "zPos") != chunkZ)
            throw new IOException("快照区块坐标不匹配");
        if (NbtRead.dataVersion(tag) != NbtRead.currentDataVersion())
            throw new IOException("预览要求快照与当前 Minecraft 数据版本相同");
        if (!NbtRead.getString(tag, "Status").equals("minecraft:full"))
            throw new IOException("快照不是完整区块");
        ListTag sections = compoundList(tag, "sections", true);
        ListTag blockEntities = compoundList(tag, "block_entities", false);
        BlockState[] blocks = allocateBlocks(level);
        Arrays.fill(blocks, Blocks.AIR.defaultBlockState());
        Set<Integer> seen = new HashSet<>();
        for (Tag entry : sections) {
            CompoundTag section = (CompoundTag) entry;
            if (!NbtRead.hasByte(section, "Y"))
                throw new IOException("缺少 section Y");
            int y = NbtRead.getByte(section, "Y");
            if (!seen.add(y))
                throw new IOException("重复的 section Y: " + y);
            int index = level.getSectionIndexFromSectionY(y);
            if (!section.contains("block_states"))
                continue;
            if (index < 0 || index >= level.getSectionsCount())
                throw new IOException("快照方块超出当前世界高度: " + y);
            CompoundTag blockStates = NbtRead.getCompoundOrNull(section, "block_states");
            if (blockStates == null)
                throw new IOException("无法解析 section " + y + ": 无效方块调色板");
            decodeSectionBlocks(blockStates, y, blocks, index);
        }
        Map<BlockPos, CompoundTag> bes = new HashMap<>();
        for (Tag entry : blockEntities) {
            CompoundTag be = (CompoundTag) entry;
            BlockPos p = new BlockPos(NbtRead.getInt(be, "x"), NbtRead.getInt(be, "y"), NbtRead.getInt(be, "z"));
            if (ChunkCoordinates.blockToChunk(p.getX()) != chunkX
                    || ChunkCoordinates.blockToChunk(p.getZ()) != chunkZ
                    || level.isOutsideBuildHeight(p)
                    || bes.put(p, be.copy()) != null)
                throw new IOException("无效或重复的方块实体位置: " + p);
        }
        return new State(blocks, Map.copyOf(bes));
    }

    private static void decodeSectionBlocks(CompoundTag blockStates, int sectionY, BlockState[] blocks, int sectionIndex)
            throws IOException {
        Tag paletteTag = blockStates.get("palette");
        if (!(paletteTag instanceof ListTag paletteList) || paletteList.isEmpty())
            throw new IOException("无法解析 section " + sectionY + ": 无效方块调色板");

        // 预检每个调色板条目的方块注册与属性合法性（26.3+ 中默认方块状态可能以 StringTag 存储，仅对 CompoundTag 检查 Properties）。
        for (Tag paletteEntry : paletteList) {
            if (paletteEntry instanceof CompoundTag state) {
                Tag nameTag = state.get("Name");
                String blockName = nameTag == null ? "" : NbtRead.asString(nameTag);
                var blockResult = nameTag == null ? null : BuiltInRegistries.BLOCK.byNameCodec().parse(NbtOps.INSTANCE, nameTag);
                if (blockResult == null || blockResult.result().isEmpty())
                    throw new IOException("未注册的方块: " + blockName + "，section Y=" + sectionY);
                Block block = blockResult.result().get();
                CompoundTag properties = NbtRead.getCompoundOrNull(state, "Properties");
                if (properties != null) {
                    for (Map.Entry<String, String> propEntry : NbtRead.getStringMap(properties).entrySet()) {
                        var property = block.getStateDefinition().getProperty(propEntry.getKey());
                        if (property == null || property.getValue(propEntry.getValue()).isEmpty())
                            throw new IOException("不支持的方块属性: " + blockName + " " + propEntry.getKey() + "，section Y=" + sectionY);
                    }
                }
            } else if (paletteEntry instanceof StringTag) {
                var blockResult = BuiltInRegistries.BLOCK.byNameCodec().parse(NbtOps.INSTANCE, paletteEntry);
                if (blockResult.result().isEmpty())
                    throw new IOException("未注册的方块: " + NbtRead.asString(paletteEntry) + "，section Y=" + sectionY);
            }
        }

        var parsedPalette = PALETTE_CODEC.parse(NbtOps.INSTANCE, paletteTag);
        List<BlockState> palette = parsedPalette.result().orElseThrow(() -> new IOException("无法解析 section " + sectionY + ": "
                + parsedPalette.error().map(error -> error.message()).orElse("无效方块调色板")));
        if (palette.isEmpty())
            throw new IOException("无法解析 section " + sectionY + ": 无效方块调色板");

        int baseOffset = sectionIndex * SECTION_BLOCKS;
        if (palette.size() == 1) {
            Arrays.fill(blocks, baseOffset, baseOffset + SECTION_BLOCKS, palette.get(0));
            return;
        }

        long[] data = NbtRead.getLongArrayOrNull(blockStates, "data");
        if (data == null)
            throw new IOException("无法解析 section " + sectionY + ": 缺少方块位存储数据");
        int bits = Math.max(4, Mth.ceillog2(palette.size()));
        SimpleBitStorage storage;
        try {
            storage = new SimpleBitStorage(bits, SECTION_BLOCKS, data);
        } catch (SimpleBitStorage.InitializationException e) {
            throw new IOException("无法解析 section " + sectionY + ": " + e.getMessage(), e);
        }
        for (int i = 0; i < SECTION_BLOCKS; i++) {
            int paletteIndex = storage.get(i);
            if (paletteIndex < 0 || paletteIndex >= palette.size())
                throw new IOException("无法解析 section " + sectionY + ": 方块调色板索引越界 " + paletteIndex);
            blocks[baseOffset + i] = palette.get(paletteIndex);
        }
    }

    private static ListTag compoundList(CompoundTag tag, String key, boolean required) throws IOException {
        if (!tag.contains(key)) {
            if (required)
                throw new IOException("快照缺少列表: " + key);
            return new ListTag();
        }
        if (!(tag.get(key) instanceof ListTag list))
            throw new IOException("快照列表类型无效: " + key);
        for (Tag item : list) {
            if (!(item instanceof CompoundTag))
                throw new IOException("快照列表类型无效: " + key);
        }
        return list;
    }

    private static void collectEntity(EntityRegionCodec.EntityTag entity, UUID vehicle, Map<UUID, CompoundTag> result)
            throws IOException {
        CompoundTag tag = SnapshotNbt.read(entity.nbt());
        tag.remove("Passengers");
        if (vehicle != null)
            tag.putString("foldbackup:preview_vehicle", vehicle.toString());
        result.put(entity.uuid(), tag);
        for (var passenger : entity.passengers())
            collectEntity(passenger, entity.uuid(), result);
    }

    /** 在服务器线程上采集方块数据；实体统计另行独立采集。 */
    public static State capture(ServerLevel level, LevelChunk chunk) throws IOException {
        BlockState[] blocks = allocateBlocks(level);
        for (int i = 0; i < chunk.getSections().length; i++) {
            var section = chunk.getSection(i);
            for (int y = 0; y < 16; y++)
                for (int z = 0; z < 16; z++)
                    for (int x = 0; x < 16; x++)
                        blocks[blockIndex(i, x, y, z)] = section.getBlockState(x, y, z);
        }
        Map<BlockPos, CompoundTag> bes = new HashMap<>();
        // 读取待加载的方块实体 NBT，但不实例化方块实体对象。
        for (BlockPos pos : chunk.getBlockEntitiesPos()) {
            var be = chunk.getBlockEntities().get(pos);
            CompoundTag tag = be == null ? chunk.getBlockEntityNbt(pos)
                    : be.saveWithFullMetadata(level.registryAccess());
            if (tag == null)
                throw new IOException("无法读取方块实体: " + pos);
            bes.put(pos.immutable(), tag.copy());
        }
        return new State(blocks, Map.copyOf(bes));
    }

    /** 包含隐藏的非玩家实体；统计失败不得阻断方块预览。 */
    public static Map<UUID, CompoundTag> captureEntities(ServerLevel level, LevelChunk chunk) throws IOException {
        if (!level.areEntitiesLoaded(ChunkPosUtil.pack(chunk.getPos())))
            throw new IOException("实体区块未加载");
        Map<UUID, CompoundTag> entities = new HashMap<>();
        for (var entity : ChunkEntityQuery.nonPlayers(level, chunk.getPos())) {
            CompoundTag tag = new CompoundTag();
            entity.saveWithoutId(tag);
            tag.putString("id", net.minecraft.world.entity.EntityType.getKey(entity.getType()).toString());
            tag.remove("Passengers");
            if (entity.getVehicle() != null)
                tag.putString("foldbackup:preview_vehicle", entity.getVehicle().getUUID().toString());
            entities.put(entity.getUUID(), tag);
        }
        return Map.copyOf(entities);
    }

    public static Counts blockCounts(State before, State after) {
        return PreviewDifference.blocks(before.blocks, after.blocks, BlockState::isAir);
    }

    public static Counts blockEntityCounts(State before, State after) {
        return PreviewDifference.counts(comparableBlockEntities(before), comparableBlockEntities(after));
    }

    private static Map<BlockPos, CompoundTag> comparableBlockEntities(State state) {
        Map<BlockPos, CompoundTag> tags = new HashMap<>();
        state.blockEntities().forEach((pos, tag) -> {
            CompoundTag copy = tag.copy();
            // 区块存储的延迟加载标记不属于方块实体内容，且不能修改原始 NBT。
            copy.remove("keepPacked");
            tags.put(pos, copy);
        });
        return tags;
    }
}
