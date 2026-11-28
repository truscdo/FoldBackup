package io.github.truscdo.foldbackup.mod.preview;

import io.github.truscdo.foldbackup.core.rollback.PreviewDifference;
import io.github.truscdo.foldbackup.core.store.BlobStore;
import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import io.github.truscdo.foldbackup.mod.DimensionPath;
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.stream.StreamSupport;

/** 集成测试探针：在真实服务端环境中端到端验证 {@link PreviewData} 与 {@link PreviewPacketFilter}。 */
public final class PreviewIntegrationProbe {

    private PreviewIntegrationProbe() {}

    public static String run(
            ServerLevel level,
            SnapshotStore store,
            BlobStore blobs,
            long epochSeconds,
            int chunkX,
            int chunkZ,
            int probeY) throws IOException {
        LevelChunk liveChunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        LevelChunk neighborChunk = level.getChunkSource().getChunkNow(chunkX + 1, chunkZ);
        if (liveChunk == null || neighborChunk == null) {
            throw new IllegalStateException("Target or neighbor chunk not loaded: [" + chunkX + ", " + chunkZ + "]");
        }

        ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        PreviewData.Raw raw = PreviewData.read(store, blobs, pos, epochSeconds, DimensionPath.forLevel(level));
        PreviewData.State target = PreviewData.decode(raw, level, pos);
        PreviewData.State baseline = PreviewData.capture(level, liveChunk);
        var blockCounts = PreviewData.blockCounts(baseline, target);
        var beCounts = PreviewData.blockEntityCounts(baseline, target);

        if (raw.entities().error() != null) {
            throw new IllegalStateException("Historical entity error: " + raw.entities().error());
        }
        var liveEntities = PreviewData.captureEntities(level, liveChunk);
        var entityCounts = PreviewDifference.counts(liveEntities, raw.entities().entities());

        verifyPacketFilter(level, liveChunk, neighborChunk, pos, target, probeY);

        return String.format(Locale.ROOT,
                "PREVIEW_PROBE_OK blocks=+%d/-%d/~%d be=+%d/-%d/~%d entities=+%d/-%d/~%d filter=ok",
                blockCounts.added(), blockCounts.removed(), blockCounts.changed(),
                beCounts.added(), beCounts.removed(), beCounts.changed(),
                entityCounts.added(), entityCounts.removed(), entityCounts.changed());
    }

    private static void verifyPacketFilter(
            ServerLevel level,
            LevelChunk liveChunk,
            LevelChunk neighborChunk,
            ChunkPos pos,
            PreviewData.State target,
            int probeY) {
        int sectionIndex = level.getSectionIndex(probeY);
        int sectionY = level.getSectionYFromSectionIndex(sectionIndex);
        LevelChunkSection liveSection = liveChunk.getSection(sectionIndex);
        var states = liveSection.getStates().recreate();
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    states.set(x, y, z, target.blocks()[PreviewData.blockIndex(sectionIndex, x, y, z)]);
                }
            }
        }
        LevelChunkSection previewSection = new LevelChunkSection(states, liveSection.getBiomes());
        LevelChunkSection neighborSection = neighborChunk.getSection(sectionIndex);
        ShortOpenHashSet all = new ShortOpenHashSet(4096);
        for (short i = 0; i < 4096; i++) {
            all.add(i);
        }

        var targetChunkPacket = new ClientboundLevelChunkWithLightPacket(liveChunk, level.getLightEngine(), null, null);
        var neighborChunkPacket = new ClientboundLevelChunkWithLightPacket(
                neighborChunk, level.getLightEngine(), null, null);
        var targetSectionPacket = new ClientboundSectionBlocksUpdatePacket(
                SectionPos.of(pos, sectionY), all, previewSection);
        var neighborSectionPacket = new ClientboundSectionBlocksUpdatePacket(
                SectionPos.of(neighborChunk.getPos(), sectionY), all, neighborSection);

        BlockPos targetBlockPos = new BlockPos(pos.getMinBlockX() + 1, probeY, pos.getMinBlockZ() + 1);
        BlockPos neighborBlockPos = new BlockPos(
                neighborChunk.getPos().getMinBlockX() + 1, probeY, neighborChunk.getPos().getMinBlockZ() + 1);
        var targetUpdate = new ClientboundBlockUpdatePacket(targetBlockPos, Blocks.STONE.defaultBlockState());
        var neighborUpdate = new ClientboundBlockUpdatePacket(neighborBlockPos, Blocks.STONE.defaultBlockState());
        var targetEvent = new ClientboundBlockEventPacket(targetBlockPos, Blocks.CHEST, 1, 1);
        var bundle = new ClientboundBundlePacket(List.of(targetUpdate, neighborUpdate));
        var forget = new ClientboundForgetLevelChunkPacket(pos);

        EmbeddedChannel channel = new EmbeddedChannel();
        PreviewPacketFilter filter = new PreviewPacketFilter(channel, pos);
        channel.runPendingTasks();
        try {
            check(!channel.writeOutbound(targetChunkPacket), "Target chunk packet must be filtered");
            check(channel.readOutbound() == null, "Filtered target chunk packet must not emit outbound");

            check(channel.writeOutbound(neighborChunkPacket), "Neighbor chunk packet must pass");
            check(channel.readOutbound() == neighborChunkPacket, "Neighbor chunk packet identity mismatch");

            check(!channel.writeOutbound(targetSectionPacket), "Target section packet must be filtered");
            check(channel.readOutbound() == null, "Filtered target section packet must not emit outbound");

            check(channel.writeOutbound(neighborSectionPacket), "Neighbor section packet must pass");
            check(channel.readOutbound() == neighborSectionPacket, "Neighbor section packet identity mismatch");

            filter.send(targetSectionPacket);
            channel.runPendingTasks();
            check(channel.readOutbound() == targetSectionPacket, "Preview filter.send must bypass filtering");

            check(!channel.writeOutbound(targetUpdate), "Target block update must be filtered");
            check(!channel.writeOutbound(targetEvent), "Target block event must be filtered");
            check(channel.writeOutbound(neighborUpdate), "Neighbor block update must pass");
            check(channel.readOutbound() == neighborUpdate, "Neighbor block update identity mismatch");

            check(channel.writeOutbound(bundle), "Bundle with neighbor update must pass");
            Packet<?> outboundBundle = channel.readOutbound();
            check(outboundBundle instanceof ClientboundBundlePacket, "Outbound must remain a bundle packet");
            List<?> subPackets = StreamSupport.stream(
                    ((ClientboundBundlePacket) outboundBundle).subPackets().spliterator(), false).toList();
            check(subPackets.size() == 1 && subPackets.getFirst() == neighborUpdate,
                    "Filtered bundle must keep only neighbor update, got: " + subPackets);

            check(channel.writeOutbound(forget), "Forget chunk packet must pass");
            check(channel.readOutbound() == forget, "Forget chunk packet identity mismatch");
            check(filter.isInvalidated(), "Forget chunk packet must invalidate preview filter");

            check(channel.writeOutbound(targetUpdate), "Post-invalidation target update must pass");
            check(channel.readOutbound() == targetUpdate, "Post-invalidation update identity mismatch");
        } finally {
            filter.close(null);
            channel.runPendingTasks();
            channel.finishAndReleaseAll();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}

