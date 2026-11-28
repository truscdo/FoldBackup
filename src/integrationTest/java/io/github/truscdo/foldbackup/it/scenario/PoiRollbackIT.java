package io.github.truscdo.foldbackup.it.scenario;

import io.github.truscdo.foldbackup.core.format.McaStream;
import io.github.truscdo.foldbackup.core.format.RegionStream;
import io.github.truscdo.foldbackup.it.IntegrationTestBase;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Online chunk rollback rebuilds the target chunk's POI column from the restored
 * blocks and recomputes ticket occupancy from loaded villagers (isolated at {@code chunkZ = 8}).
 */
public class PoiRollbackIT extends IntegrationTestBase {

    private static final int CHUNK_Z = 8;
    private static final int Z0 = CHUNK_Z << 4;

    private static final int BELL_X = 8, BELL_Y = 64, BELL_Z = Z0 + 8;
    private static final int TABLE_X = 24, TABLE_Y = 64, TABLE_Z = Z0 + 8;

    @Test
    void rollbackRestoresPoiColumnAndChargesVillagerTicket() throws Exception {
        forceLoadChunks("minecraft:overworld", 0, CHUNK_Z, 1, CHUNK_Z);

        rcon.sendCommand("/setblock " + BELL_X + " " + BELL_Y + " " + BELL_Z + " minecraft:bell");
        rcon.sendCommand("/setblock " + TABLE_X + " " + TABLE_Y + " " + TABLE_Z + " minecraft:cartography_table");
        rcon.sendCommand("/summon minecraft:villager 8 64 " + (Z0 + 9)
                + " {Tags:[\"poi_bell_holder\"],NoAI:1b,NoGravity:1b,Silent:1b,Invulnerable:1b,PersistenceRequired:1b,"
                + "Brain:{memories:{\"minecraft:meeting_point\":"
                + "{value:{dimension:\"minecraft:overworld\",pos:[I;" + BELL_X + "," + BELL_Y + "," + BELL_Z + "]}}}}}");
        assertTrue(awaitMemory("poi_bell_holder", "meeting_point"),
                "The villager's meeting memory should be applied");

        String snapshot = doBackup();

        rcon.sendCommand("/setblock " + BELL_X + " " + BELL_Y + " " + BELL_Z + " minecraft:air");

        String response = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshot + " in minecraft:overworld at 0 " + CHUNK_Z);
        System.out.println("  Rollback response: " + response);
        assertTrue(response.contains("restored"), response);

        saveAndWait();

        assertPoi(0, CHUNK_Z, BELL_X, BELL_Y, BELL_Z, "minecraft:meeting", 31);
        assertPoi(1, CHUNK_Z, TABLE_X, TABLE_Y, TABLE_Z, "minecraft:cartographer", 1);
    }

    @Test
    void rollbackClearsStalePoiRecordAndRebuildsJobSitePoi() throws Exception {
        loadChunk(4, CHUNK_Z);
        rcon.sendCommand("/setblock 72 64 " + (Z0 + 8) + " minecraft:stone");
        String snapshot = doBackup();

        rcon.sendCommand("/setblock 72 64 " + (Z0 + 8) + " minecraft:lectern");
        rollback(4, CHUNK_Z, snapshot);
        saveAndWait();
        assertBlock(72, 64, Z0 + 8, "minecraft:stone");
        assertNoPoi(4, CHUNK_Z, 72, 64, Z0 + 8);

        rcon.sendCommand("/setblock 72 64 " + (Z0 + 8) + " minecraft:lectern");
        String secondSnapshot = doBackup();
        assertPoi(4, CHUNK_Z, 72, 64, Z0 + 8, "minecraft:librarian", 1);
        rollback(4, CHUNK_Z, secondSnapshot);
        saveAndWait();
        assertPoi(4, CHUNK_Z, 72, 64, Z0 + 8, "minecraft:librarian", 1);
    }

    @Test
    void rollbackCountsTicketsFromPostRollbackVillagersOnly() throws Exception {
        loadChunk(8, CHUNK_Z);
        rcon.sendCommand("/setblock 136 64 " + (Z0 + 8) + " minecraft:bell");
        rcon.sendCommand("/setblock 140 64 " + (Z0 + 8) + " minecraft:bell");
        String snapshot = doBackup();
        assertPoi(8, CHUNK_Z, 136, 64, Z0 + 8, "minecraft:meeting", 32);
        assertPoi(8, CHUNK_Z, 140, 64, Z0 + 8, "minecraft:meeting", 32);

        rollback(8, CHUNK_Z, snapshot);
        saveAndWait();
        assertPoi(8, CHUNK_Z, 136, 64, Z0 + 8, "minecraft:meeting", 32);
        assertPoi(8, CHUNK_Z, 140, 64, Z0 + 8, "minecraft:meeting", 32);

        rcon.sendCommand("/summon minecraft:villager 136 64 " + (Z0 + 9)
                + " {Tags:[\"poi_order_holder\"],NoAI:1b,NoGravity:1b,Silent:1b,Invulnerable:1b,"
                + "PersistenceRequired:1b,Brain:{memories:{\"minecraft:meeting_point\":"
                + "{value:{dimension:\"minecraft:overworld\",pos:[I;140,64," + (Z0 + 8) + "]}}}}}");
        assertTrue(awaitMemory("poi_order_holder", "meeting_point"),
                "The villager's meeting memory should be applied");
        String secondSnapshot = doBackup();
        rcon.sendCommand("/data merge entity @e[tag=poi_order_holder,limit=1] "
                + "{Brain:{memories:{\"minecraft:meeting_point\":"
                + "{value:{dimension:\"minecraft:overworld\",pos:[I;136,64," + (Z0 + 8) + "]}}}}}");
        String liveMemories = memories("poi_order_holder");
        assertTrue(liveMemories.contains("136"), "The live memory should name the bell at 136: " + liveMemories);
        assertFalse(liveMemories.contains("140"), "The snapshot memory should be replaced: " + liveMemories);

        rollback(8, CHUNK_Z, secondSnapshot);
        saveAndWait();
        assertTrue(entityExists("poi_order_holder"), "The villager is restored from the snapshot");
        assertPoi(8, CHUNK_Z, 136, 64, Z0 + 8, "minecraft:meeting", 32);
        assertPoi(8, CHUNK_Z, 140, 64, Z0 + 8, "minecraft:meeting", 31);
    }

    @Test
    void rollbackReleasesNeighborPoiTicketOfReplacedVillager() throws Exception {
        loadChunk(12, CHUNK_Z);
        loadChunk(13, CHUNK_Z);
        rcon.sendCommand("/fill 198 63 " + (Z0 + 4) + " 218 63 " + (Z0 + 12) + " minecraft:stone");
        rcon.sendCommand("/fill 198 64 " + (Z0 + 4) + " 218 67 " + (Z0 + 12) + " minecraft:air");
        rcon.sendCommand("/fill 198 64 " + (Z0 + 4) + " 218 67 " + (Z0 + 4) + " minecraft:stone");
        rcon.sendCommand("/fill 198 64 " + (Z0 + 12) + " 218 67 " + (Z0 + 12) + " minecraft:stone");
        rcon.sendCommand("/fill 198 64 " + (Z0 + 4) + " 198 67 " + (Z0 + 12) + " minecraft:stone");
        rcon.sendCommand("/fill 218 64 " + (Z0 + 4) + " 218 67 " + (Z0 + 12) + " minecraft:stone");
        rcon.sendCommand("/fill 198 67 " + (Z0 + 4) + " 218 67 " + (Z0 + 12) + " minecraft:stone");
        rcon.sendCommand("/setblock 216 64 " + (Z0 + 8) + " minecraft:bell");
        rcon.sendCommand("/summon minecraft:villager 202 64 " + (Z0 + 8)
                + " {Tags:[\"poi_neighbor_holder\"],Silent:1b,Invulnerable:1b,PersistenceRequired:1b}");
        assertTrue(awaitMemory("poi_neighbor_holder", "meeting_point"),
                "The villager should take the bell's ticket before the backup");
        String snapshot = doBackup();
        assertPoi(13, CHUNK_Z, 216, 64, Z0 + 8, "minecraft:meeting", 31);

        rollback(12, CHUNK_Z, snapshot);
        saveAndWait();
        assertTrue(entityExists("poi_neighbor_holder"), "The villager is restored from the snapshot");
        assertPoi(13, CHUNK_Z, 216, 64, Z0 + 8, "minecraft:meeting", 32);
    }

    @Test
    void blocksScopeRebuildsPoiAndChargesLivePreservedVillager() throws Exception {
        loadChunk(16, CHUNK_Z);
        rcon.sendCommand("/setblock 264 64 " + (Z0 + 8) + " minecraft:bell");
        String snapshot = doBackup();

        rcon.sendCommand("/setblock 264 64 " + (Z0 + 8) + " minecraft:air");
        rcon.sendCommand("/summon minecraft:villager 264 64 " + (Z0 + 9)
                + " {Tags:[\"poi_blocks_live\"],NoAI:1b,NoGravity:1b,Silent:1b,Invulnerable:1b,PersistenceRequired:1b,"
                + "Brain:{memories:{\"minecraft:meeting_point\":"
                + "{value:{dimension:\"minecraft:overworld\",pos:[I;264,64," + (Z0 + 8) + "]}}}}}");
        assertTrue(awaitMemory("poi_blocks_live", "meeting_point"));

        String response = rcon.sendCommand(
                "/foldbackup rollback chunk blocks from " + snapshot + " in minecraft:overworld at 16 " + CHUNK_Z);
        assertTrue(response.contains("restored"), response);
        saveAndWait();

        assertTrue(entityExists("poi_blocks_live"), "Live villager must be preserved in blocks mode");
        assertBlock(264, 64, Z0 + 8, "minecraft:bell");
        assertPoi(16, CHUNK_Z, 264, 64, Z0 + 8, "minecraft:meeting", 31);
    }

    @Test
    void entitiesScopeRecomputesExistingPoiTicketsAndReleasesNeighborClaim() throws Exception {
        loadChunk(20, CHUNK_Z);
        loadChunk(21, CHUNK_Z);

        // Zone A (chunk [20, CHUNK_Z], X=327..334, Z=Z0+1..Z0+7): Bell A at 328,64,Z0+4.
        rcon.sendCommand("/fill 327 63 " + (Z0 + 1) + " 334 63 " + (Z0 + 7) + " minecraft:stone");
        rcon.sendCommand("/fill 327 64 " + (Z0 + 1) + " 334 67 " + (Z0 + 7) + " minecraft:air");
        rcon.sendCommand("/setblock 328 64 " + (Z0 + 4) + " minecraft:bell");
        rcon.sendCommand("/summon minecraft:villager 328 64 " + (Z0 + 5)
                + " {Tags:[\"poi_entities_old\"],NoAI:1b,NoGravity:1b,Silent:1b,Invulnerable:1b,"
                + "PersistenceRequired:1b,Brain:{memories:{\"minecraft:meeting_point\":"
                + "{value:{dimension:\"minecraft:overworld\",pos:[I;328,64," + (Z0 + 4) + "]}}}}}");
        assertTrue(awaitMemory("poi_entities_old", "meeting_point"));

        // Room B (sealed room strictly inside chunk [20, CHUNK_Z], X=321..325, Z=Z0+1..Z0+5): Bell B at 323,64,Z0+3.
        rcon.sendCommand("/fill 321 63 " + (Z0 + 1) + " 325 63 " + (Z0 + 5) + " minecraft:stone");
        rcon.sendCommand("/fill 322 64 " + (Z0 + 2) + " 324 66 " + (Z0 + 4) + " minecraft:air");
        rcon.sendCommand("/fill 321 64 " + (Z0 + 1) + " 325 67 " + (Z0 + 1) + " minecraft:stone");
        rcon.sendCommand("/fill 321 64 " + (Z0 + 5) + " 325 67 " + (Z0 + 5) + " minecraft:stone");
        rcon.sendCommand("/fill 321 64 " + (Z0 + 1) + " 321 67 " + (Z0 + 5) + " minecraft:stone");
        rcon.sendCommand("/fill 325 64 " + (Z0 + 1) + " 325 67 " + (Z0 + 5) + " minecraft:stone");
        rcon.sendCommand("/fill 321 67 " + (Z0 + 1) + " 325 67 " + (Z0 + 5) + " minecraft:stone");
        rcon.sendCommand("/setblock 323 64 " + (Z0 + 3) + " minecraft:bell");

        // Room 2 (sealed corridor spanning [20, CHUNK_Z] -> [21, CHUNK_Z], X=322..346, Z=Z0+10..Z0+14): Bell C at 344,64,Z0+12.
        rcon.sendCommand("/fill 322 63 " + (Z0 + 10) + " 346 63 " + (Z0 + 14) + " minecraft:stone");
        rcon.sendCommand("/fill 322 64 " + (Z0 + 10) + " 346 67 " + (Z0 + 14) + " minecraft:air");
        rcon.sendCommand("/fill 322 64 " + (Z0 + 10) + " 346 67 " + (Z0 + 10) + " minecraft:stone");
        rcon.sendCommand("/fill 322 64 " + (Z0 + 14) + " 346 67 " + (Z0 + 14) + " minecraft:stone");
        rcon.sendCommand("/fill 322 64 " + (Z0 + 10) + " 322 67 " + (Z0 + 14) + " minecraft:stone");
        rcon.sendCommand("/fill 346 64 " + (Z0 + 10) + " 346 67 " + (Z0 + 14) + " minecraft:stone");
        rcon.sendCommand("/fill 322 67 " + (Z0 + 10) + " 346 67 " + (Z0 + 14) + " minecraft:stone");
        rcon.sendCommand("/setblock 344 64 " + (Z0 + 12) + " minecraft:bell");

        String snapshot = doBackup();

        rcon.sendCommand("/setblock 329 64 " + (Z0 + 6) + " minecraft:cartography_table");
        rcon.sendCommand("/data merge entity @e[tag=poi_entities_old,limit=1] "
                + "{Brain:{memories:{\"minecraft:meeting_point\":"
                + "{value:{dimension:\"minecraft:overworld\",pos:[I;323,64," + (Z0 + 3) + "]}}}}}");
        rcon.sendCommand("/summon minecraft:villager 323 64 " + (Z0 + 4)
                + " {Tags:[\"poi_entities_bell_b\"],Silent:1b,Invulnerable:1b,PersistenceRequired:1b}");
        assertTrue(awaitMemory("poi_entities_bell_b", "meeting_point"));
        rcon.sendCommand("/data merge entity @e[tag=poi_entities_bell_b,limit=1] {NoAI:1b}");

        rcon.sendCommand("/summon minecraft:villager 326 64 " + (Z0 + 12)
                + " {Tags:[\"poi_entities_neighbor\"],Silent:1b,Invulnerable:1b,PersistenceRequired:1b}");
        assertTrue(awaitMemory("poi_entities_neighbor", "meeting_point"));
        rcon.sendCommand("/data merge entity @e[tag=poi_entities_neighbor,limit=1] {NoAI:1b}");
        rcon.sendCommand("/tp @e[tag=poi_entities_neighbor,limit=1] 326 64 " + (Z0 + 12));
        saveAndWait();
        assertPoi(20, CHUNK_Z, 323, 64, Z0 + 3, "minecraft:meeting", 31);
        assertPoi(21, CHUNK_Z, 344, 64, Z0 + 12, "minecraft:meeting", 31);

        String response = rcon.sendCommand(
                "/foldbackup rollback chunk entities from " + snapshot + " in minecraft:overworld at 20 " + CHUNK_Z);
        assertTrue(response.contains("restored"), response);
        saveAndWait();

        assertTrue(entityExists("poi_entities_old"));
        assertFalse(entityExists("poi_entities_bell_b"));
        assertFalse(entityExists("poi_entities_neighbor"));
        assertBlock(329, 64, Z0 + 6, "minecraft:cartography_table");
        assertPoi(20, CHUNK_Z, 329, 64, Z0 + 6, "minecraft:cartographer", 1);
        assertPoi(20, CHUNK_Z, 328, 64, Z0 + 4, "minecraft:meeting", 31);
        assertPoi(20, CHUNK_Z, 323, 64, Z0 + 3, "minecraft:meeting", 32);
        assertPoi(21, CHUNK_Z, 344, 64, Z0 + 12, "minecraft:meeting", 32);
    }

    private void loadChunk(int chunkX, int chunkZ) throws Exception {
        forceLoadChunk("minecraft:overworld", chunkX, chunkZ);
    }

    private void rollback(int chunkX, int chunkZ, String snapshot) throws Exception {
        String response = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshot + " in minecraft:overworld at " + chunkX + " " + chunkZ);
        assertTrue(response.contains("restored"), response);
    }

    private void saveAndWait() throws IOException {
        rcon.sendCommand("/save-all flush");
    }

    private void assertBlock(int x, int y, int z, String block) throws IOException {
        String result = rcon.sendCommand("/execute if block " + x + " " + y + " " + z + " " + block);
        assertTrue(result.toLowerCase().contains("passed"),
                "Expected " + block + " at " + x + "," + y + "," + z + ": " + result);
    }

    private void assertPoi(int chunkX, int chunkZ, int x, int y, int z, String type, int freeTickets)
            throws Exception {
        retryPoiCheck(() -> {
            PoiRecord record = findPoi(chunkX, chunkZ, x, y, z);
            assertNotNull(record, "Missing POI at " + x + "," + y + "," + z
                    + " in chunk [" + chunkX + "," + chunkZ + "]");
            assertEquals(type, record.type);
            assertEquals(freeTickets, record.freeTickets,
                    "Unexpected free tickets for " + type + " at " + x + "," + y + "," + z);
        });
    }

    private void assertNoPoi(int chunkX, int chunkZ, int x, int y, int z) throws Exception {
        retryPoiCheck(() -> assertNull(findPoi(chunkX, chunkZ, x, y, z),
                "Stale POI must be removed at " + x + "," + y + "," + z));
    }

    @FunctionalInterface
    private interface PoiAssertion {
        void verify() throws IOException;
    }

    private static void retryPoiCheck(PoiAssertion check) throws Exception {
        long deadline = System.currentTimeMillis() + 2_000L;
        while (true) {
            try {
                check.verify();
                return;
            } catch (AssertionError | IOException e) {
                if (System.currentTimeMillis() >= deadline) {
                    throw e;
                }
                Thread.sleep(50);
            }
        }
    }

    private PoiRecord findPoi(int chunkX, int chunkZ, int x, int y, int z) throws IOException {
        Path poiFile = overworldDir().resolve("poi/r." + (chunkX >> 5) + "." + (chunkZ >> 5) + ".mca");
        assertTrue(Files.exists(poiFile), "POI region file should exist: " + poiFile);
        for (PoiRecord record : readPoiRecords(poiFile, chunkX, chunkZ)) {
            if (record.x == x && record.y == y && record.z == z) return record;
        }
        return null;
    }

    private boolean entityExists(String tag) throws IOException {
        return rcon.sendCommand("/data get entity @e[tag=" + tag + ",limit=1] Tags").contains(tag);
    }

    private String memories(String tag) throws IOException {
        return rcon.sendCommand("/data get entity @e[tag=" + tag + ",limit=1] Brain.memories");
    }

    private boolean awaitMemory(String tag, String memory) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            if (memories(tag).contains(memory)) return true;
            Thread.sleep(100);
        }
        return false;
    }

    private record PoiRecord(int x, int y, int z, String type, int freeTickets) {
    }

    private static List<PoiRecord> readPoiRecords(Path regionFile, int chunkX, int chunkZ) throws IOException {
        byte[] nbt = readChunk(regionFile, chunkX, chunkZ);
        if (nbt == null) return List.of();
        Map<String, Object> root = readNbt(nbt);
        if (!(root.get("Sections") instanceof Map<?, ?> sections)) return List.of();
        List<PoiRecord> result = new ArrayList<>();
        for (Object sectionValue : sections.values()) {
            if (!(sectionValue instanceof Map<?, ?> section)) continue;
            if (!(section.get("Records") instanceof List<?> records)) continue;
            for (Object recordValue : records) {
                if (!(recordValue instanceof Map<?, ?> record)) continue;
                int[] pos = (int[]) record.get("pos");
                result.add(new PoiRecord(pos[0], pos[1], pos[2], (String) record.get("type"),
                        ((Number) record.get("free_tickets")).intValue()));
            }
        }
        return result;
    }

    private static byte[] readChunk(Path regionFile, int chunkX, int chunkZ) throws IOException {
        int target = (chunkZ & 31) * 32 + (chunkX & 31);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int[] current = {-1};
        McaStream.read(regionFile, new RegionStream.Consumer() {
            @Override public void begin(int index, int timestamp) { current[0] = index; }
            @Override public void data(byte[] buffer, int offset, int length) {
                if (current[0] == target) data.write(buffer, offset, length);
            }
            @Override public void end() { }
        });
        return data.size() == 0 ? null : data.toByteArray();
    }

    private static Map<String, Object> readNbt(byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readUnsignedByte() != 10) throw new IOException("POI chunk must be a compound");
            in.readUTF();
            @SuppressWarnings("unchecked")
            Map<String, Object> root = (Map<String, Object>) readTag(in, 10);
            return root;
        }
    }

    private static Object readTag(DataInputStream in, int type) throws IOException {
        return switch (type) {
            case 1 -> in.readByte();
            case 2 -> in.readShort();
            case 3 -> in.readInt();
            case 4 -> in.readLong();
            case 5 -> in.readFloat();
            case 6 -> in.readDouble();
            case 7 -> {
                byte[] array = new byte[in.readInt()];
                in.readFully(array);
                yield array;
            }
            case 8 -> in.readUTF();
            case 9 -> {
                int elementType = in.readUnsignedByte();
                int count = in.readInt();
                List<Object> list = new ArrayList<>(count);
                for (int i = 0; i < count; i++) list.add(readTag(in, elementType));
                yield list;
            }
            case 10 -> {
                Map<String, Object> map = new LinkedHashMap<>();
                int childType;
                while ((childType = in.readUnsignedByte()) != 0) {
                    map.put(in.readUTF(), readTag(in, childType));
                }
                yield map;
            }
            case 11 -> {
                int[] array = new int[in.readInt()];
                for (int i = 0; i < array.length; i++) array[i] = in.readInt();
                yield array;
            }
            case 12 -> {
                long[] array = new long[in.readInt()];
                for (int i = 0; i < array.length; i++) array[i] = in.readLong();
                yield array;
            }
            default -> throw new IOException("Unknown NBT type " + type);
        };
    }
}
