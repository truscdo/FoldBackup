package io.github.truscdo.foldbackup.mod.preview;

import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;

/** 跨 MC 版本的区块数据包坐标读取适配器（1.21.1 ~ 26.2 实现）。 */
final class PreviewPacketCompat {
    private PreviewPacketCompat() {}

    static int chunkX(ClientboundLevelChunkWithLightPacket packet) {
        return packet.getX();
    }

    static int chunkZ(ClientboundLevelChunkWithLightPacket packet) {
        return packet.getZ();
    }
}
