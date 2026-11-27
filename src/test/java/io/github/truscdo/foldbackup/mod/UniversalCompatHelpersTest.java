package io.github.truscdo.foldbackup.mod;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class UniversalCompatHelpersTest {

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void chunkPosUtilMatchesChunkPosCoordinatesAndPackEncoding() {
        int[][] cases = {
                {0, 0},
                {1, -1},
                {-1, 1},
                {-32768, 32767},
                {1875000, -1875000}
        };
        for (int[] c : cases) {
            ChunkPos pos = new ChunkPos(c[0], c[1]);
            assertEquals(c[0], ChunkPosUtil.x(pos));
            assertEquals(c[1], ChunkPosUtil.z(pos));
            assertEquals(pos.toLong(), ChunkPosUtil.pack(pos));
            assertEquals(pos.toLong(), ChunkPosUtil.pack(c[0], c[1]));
        }
    }

    @Test
    void nbtReadHandlesPrimitivesCompoundsListsUuidsAndDataVersion() {
        int currentVersion = NbtRead.currentDataVersion();
        assertTrue(currentVersion > 0);
        assertEquals(SharedConstants.getCurrentVersion().getDataVersion().getVersion(), currentVersion);

        CompoundTag tag = new CompoundTag();
        tag.putInt("DataVersion", currentVersion);
        tag.putByte("Y", (byte) -4);
        tag.putString("id", "minecraft:chest");
        tag.putLong("notInt", 42L);
        tag.put("nested", new CompoundTag());
        tag.put("longs", new LongArrayTag(new long[] {1L, 2L}));

        UUID uuid = UUID.fromString("12345678-9abc-def0-1234-56789abcdef0");
        tag.put("UUID", new IntArrayTag(new int[] {
                (int) (uuid.getMostSignificantBits() >> 32),
                (int) uuid.getMostSignificantBits(),
                (int) (uuid.getLeastSignificantBits() >> 32),
                (int) uuid.getLeastSignificantBits()
        }));
        tag.put("badUuid", new IntArrayTag(new int[] {1, 2}));

        ListTag items = new ListTag();
        CompoundTag c1 = new CompoundTag();
        c1.putString("k", "v1");
        CompoundTag c2 = new CompoundTag();
        c2.putString("k", "v2");
        items.add(c1);
        items.add(c2);
        tag.put("items", items);

        CompoundTag props = new CompoundTag();
        props.putString("axis", "y");
        props.putString("waterlogged", "false");

        assertEquals(currentVersion, NbtRead.dataVersion(tag));
        assertEquals(-1, NbtRead.dataVersion(new CompoundTag()));

        assertTrue(NbtRead.hasInt(tag, "DataVersion"));
        assertFalse(NbtRead.hasInt(tag, "notInt"));
        assertTrue(NbtRead.hasByte(tag, "Y"));
        assertFalse(NbtRead.hasByte(tag, "DataVersion"));

        assertEquals(currentVersion, NbtRead.getInt(tag, "DataVersion"));
        assertEquals(0, NbtRead.getInt(tag, "missing"));
        assertEquals((byte) -4, NbtRead.getByte(tag, "Y"));
        assertEquals((byte) 0, NbtRead.getByte(tag, "missing"));
        assertEquals("minecraft:chest", NbtRead.getString(tag, "id"));
        assertEquals("", NbtRead.getString(tag, "missing"));
        assertEquals("hello", NbtRead.asString(StringTag.valueOf("hello")));
        assertEquals("", NbtRead.asString(IntTag.valueOf(1)));
        assertEquals("", NbtRead.asString(ByteTag.valueOf((byte) 1)));

        assertNotNull(NbtRead.getCompoundOrNull(tag, "nested"));
        assertNull(NbtRead.getCompoundOrNull(tag, "id"));
        assertArrayEquals(new long[] {1L, 2L}, NbtRead.getLongArrayOrNull(tag, "longs"));
        assertNull(NbtRead.getLongArrayOrNull(tag, "id"));

        assertEquals(uuid, NbtRead.getUuidOrNull(tag, "UUID"));
        assertNull(NbtRead.getUuidOrNull(tag, "badUuid"));
        assertNull(NbtRead.getUuidOrNull(tag, "missing"));

        assertEquals(List.of(c1, c2), NbtRead.getCompoundList(tag, "items"));
        assertEquals(List.of(), NbtRead.getCompoundList(tag, "missing"));
        assertEquals(Map.of("axis", "y", "waterlogged", "false"), NbtRead.getStringMap(props));
    }
}
