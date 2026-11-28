package io.github.truscdo.foldbackup.it.scenario;

import io.github.truscdo.foldbackup.it.BlockPos;
import io.github.truscdo.foldbackup.it.IntegrationTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 集成测试：多维度备份与内存回档（隔离区 {@code chunkZ = 4}）。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("Multi-dimension backup & rollback (Scenario D)")
public class MultiDimensionRollbackIT extends IntegrationTestBase {

    private static final int CHUNK_Z = 4;
    private static final int Z0 = CHUNK_Z << 4;

    // ── Nether D-1: 下界区块坐标 ──
    private static final BlockPos NETHER_POS = BlockPos.fromChunk(0, CHUNK_Z, 8, 64, 8);
    private static final BlockPos NETHER_ADJ_POS = BlockPos.fromChunk(1, CHUNK_Z, 8, 64, 8);

    // ── End D-2: 末地区块坐标 ──
    private static final BlockPos END_POS = BlockPos.fromChunk(0, CHUNK_Z, 8, 80, 8);
    private static final BlockPos END_POS2 = BlockPos.fromChunk(1, CHUNK_Z, 8, 80, 8);

    // ── D-3: 隔离性测试 — 使用 chunk [0,4] 但偏移 (12,12) 以避免冲突 ──
    private static final BlockPos ISO_OW_POS = BlockPos.fromChunk(0, CHUNK_Z, 12, 64, 12);
    private static final BlockPos ISO_NETHER_POS = BlockPos.fromChunk(0, CHUNK_Z, 12, 64, 12);
    private static final BlockPos ISO_END_POS = BlockPos.fromChunk(0, CHUNK_Z, 12, 80, 12);

    // ── 维度命令前缀 ──
    private static final String NETHER = "execute in minecraft:the_nether run ";
    private static final String END = "execute in minecraft:the_end run ";

    @Test
    @Order(1)
    @DisplayName("D-1: Nether block rollback")
    void testNetherRollback() throws Exception {
        System.out.println("--- D-1 Step 1: Ensure Nether dimension and load chunks ---");
        rcon.sendCommand(NETHER + "setblock 0 64 " + Z0 + " minecraft:air");
        forceLoadChunks("minecraft:the_nether", 0, CHUNK_Z, 1, CHUNK_Z);
        System.out.println("  Nether chunks [0," + CHUNK_Z + "] and [1," + CHUNK_Z + "] force-loaded");

        System.out.println("--- D-1 Step 2: Place gold_block and adjacent beacon in Nether ---");
        rcon.sendCommand(NETHER + "setblock " + NETHER_POS.x() + " " + NETHER_POS.y()
                + " " + NETHER_POS.z() + " minecraft:gold_block");
        rcon.sendCommand(NETHER + "setblock " + NETHER_ADJ_POS.x() + " " + NETHER_ADJ_POS.y()
                + " " + NETHER_ADJ_POS.z() + " minecraft:beacon");

        assertBlockInDimension("minecraft:the_nether", NETHER_POS, "minecraft:gold_block",
                "gold_block should be placed in Nether");
        assertBlockInDimension("minecraft:the_nether", NETHER_ADJ_POS, "minecraft:beacon",
                "beacon should be placed in adjacent Nether chunk [1," + CHUNK_Z + "]");

        System.out.println("--- D-1 Step 3: Take backup ---");
        String snapshotId = doBackup();

        System.out.println("--- D-1 Step 4: Modify blocks in Nether ---");
        rcon.sendCommand(NETHER + "setblock " + NETHER_POS.x() + " " + NETHER_POS.y()
                + " " + NETHER_POS.z() + " minecraft:diamond_block");
        rcon.sendCommand(NETHER + "setblock " + NETHER_ADJ_POS.x() + " " + NETHER_ADJ_POS.y()
                + " " + NETHER_ADJ_POS.z() + " minecraft:bookshelf");

        assertBlockInDimension("minecraft:the_nether", NETHER_POS, "minecraft:diamond_block",
                "diamond_block should be present after modification");
        assertBlockInDimension("minecraft:the_nether", NETHER_ADJ_POS, "minecraft:bookshelf",
                "bookshelf should be present in adjacent Nether chunk [1," + CHUNK_Z + "] after modification");

        System.out.println("--- D-1 Step 5: Rollback Nether chunk [0, " + CHUNK_Z + "] ---");
        String rollbackResponse = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:the_nether at 0 " + CHUNK_Z);
        assertTrue(rollbackResponse.contains("restored") || rollbackResponse.contains("✓"),
                "Nether rollback should succeed, got: " + rollbackResponse);

        assertBlockInDimension("minecraft:the_nether", NETHER_POS, "minecraft:gold_block",
                "gold_block should be restored in Nether");
        assertBlockInDimension("minecraft:the_nether", NETHER_ADJ_POS, "minecraft:bookshelf",
                "Adjacent Nether chunk [1," + CHUNK_Z + "] should remain bookshelf after rolling back [0," + CHUNK_Z + "]");
    }

    @Test
    @Order(2)
    @DisplayName("D-2: End block rollback")
    void testEndRollback() throws Exception {
        System.out.println("--- D-2 Step 1: Ensure End dimension and load chunks ---");
        rcon.sendCommand(END + "setblock 0 80 " + Z0 + " minecraft:air");
        forceLoadChunks("minecraft:the_end", 0, CHUNK_Z, 1, CHUNK_Z);
        System.out.println("  End chunks [0," + CHUNK_Z + "] and [1," + CHUNK_Z + "] force-loaded");

        System.out.println("--- D-2 Step 2: Place gold_block and adjacent beacon in End ---");
        rcon.sendCommand(END + "setblock " + END_POS.x() + " " + END_POS.y()
                + " " + END_POS.z() + " minecraft:gold_block");
        rcon.sendCommand(END + "setblock " + END_POS2.x() + " " + END_POS2.y()
                + " " + END_POS2.z() + " minecraft:beacon");

        assertBlockInDimension("minecraft:the_end", END_POS, "minecraft:gold_block",
                "gold_block should be placed in End");
        assertBlockInDimension("minecraft:the_end", END_POS2, "minecraft:beacon",
                "beacon should be placed in adjacent End chunk [1," + CHUNK_Z + "]");

        System.out.println("--- D-2 Step 3: Take backup ---");
        String snapshotId = doBackup();

        System.out.println("--- D-2 Step 4: Modify blocks in End ---");
        rcon.sendCommand(END + "setblock " + END_POS.x() + " " + END_POS.y()
                + " " + END_POS.z() + " minecraft:diamond_block");
        rcon.sendCommand(END + "setblock " + END_POS2.x() + " " + END_POS2.y()
                + " " + END_POS2.z() + " minecraft:bookshelf");

        assertBlockInDimension("minecraft:the_end", END_POS, "minecraft:diamond_block",
                "diamond_block should be present after modification");
        assertBlockInDimension("minecraft:the_end", END_POS2, "minecraft:bookshelf",
                "bookshelf should be present in adjacent End chunk [1," + CHUNK_Z + "] after modification");

        System.out.println("--- D-2 Step 5: Rollback End chunk [0, " + CHUNK_Z + "] ---");
        String rollbackResponse = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:the_end at 0 " + CHUNK_Z);
        assertTrue(rollbackResponse.contains("restored") || rollbackResponse.contains("✓"),
                "End rollback should succeed, got: " + rollbackResponse);

        assertBlockInDimension("minecraft:the_end", END_POS, "minecraft:gold_block",
                "gold_block should be restored in End");
        assertBlockInDimension("minecraft:the_end", END_POS2, "minecraft:bookshelf",
                "Adjacent End chunk [1," + CHUNK_Z + "] should remain bookshelf after rolling back [0," + CHUNK_Z + "]");
    }

    @Test
    @Order(3)
    @DisplayName("D-3: Multi-dimension isolation - single backup, separate rollbacks")
    void testMultiDimensionIsolation() throws Exception {
        final int CHUNK_X = 0;

        System.out.println("--- D-3 Step 1-3: Place gold_block in all 3 dimensions ---");
        forceLoadChunk("minecraft:overworld", CHUNK_X, CHUNK_Z);
        forceLoadChunk("minecraft:the_nether", CHUNK_X, CHUNK_Z);
        forceLoadChunk("minecraft:the_end", CHUNK_X, CHUNK_Z);

        world.setBlock(ISO_OW_POS, "minecraft:gold_block");
        rcon.sendCommand(NETHER + "setblock " + ISO_NETHER_POS.x() + " " + ISO_NETHER_POS.y()
                + " " + ISO_NETHER_POS.z() + " minecraft:gold_block");
        rcon.sendCommand(END + "setblock " + ISO_END_POS.x() + " " + ISO_END_POS.y()
                + " " + ISO_END_POS.z() + " minecraft:gold_block");

        assertBlock(ISO_OW_POS, "minecraft:gold_block", "gold_block should be placed in overworld");
        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:gold_block",
                "gold_block should be placed in nether");
        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:gold_block",
                "gold_block should be placed in end");

        System.out.println("--- D-3 Step 5: Take single backup (captures all dimensions) ---");
        String snapshotId = doBackup();

        System.out.println("--- D-3 Step 7: Modify blocks in all 3 dimensions ---");
        world.setBlock(ISO_OW_POS, "minecraft:diamond_block");
        rcon.sendCommand(NETHER + "setblock " + ISO_NETHER_POS.x() + " " + ISO_NETHER_POS.y()
                + " " + ISO_NETHER_POS.z() + " minecraft:diamond_block");
        rcon.sendCommand(END + "setblock " + ISO_END_POS.x() + " " + ISO_END_POS.y()
                + " " + ISO_END_POS.z() + " minecraft:diamond_block");

        assertBlock(ISO_OW_POS, "minecraft:diamond_block",
                "overworld should be diamond_block after modification");
        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:diamond_block",
                "nether should be diamond_block after modification");
        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:diamond_block",
                "end should be diamond_block after modification");

        System.out.println("--- D-3 Step 8-10: Rollback ONLY overworld chunk ---");
        String owRollback = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:overworld at " + CHUNK_X + " " + CHUNK_Z);
        assertTrue(owRollback.contains("restored") || owRollback.contains("✓"),
                "Overworld rollback should succeed, got: " + owRollback);

        assertBlock(ISO_OW_POS, "minecraft:gold_block", "Overworld gold_block should be restored");
        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:diamond_block",
                "Nether should still be diamond_block after overworld rollback");
        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:diamond_block",
                "End should still be diamond_block after overworld rollback");

        System.out.println("--- D-3 Step 11-13: Rollback Nether chunk ---");
        String netherRollback = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:the_nether at " + CHUNK_X + " " + CHUNK_Z);
        assertTrue(netherRollback.contains("restored") || netherRollback.contains("✓"),
                "Nether rollback should succeed, got: " + netherRollback);

        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:gold_block",
                "Nether gold_block should be restored");
        assertBlock(ISO_OW_POS, "minecraft:gold_block",
                "Overworld should remain gold_block after nether rollback");

        System.out.println("--- D-3 Step 14-16: Rollback End chunk ---");
        String endRollback = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:the_end at " + CHUNK_X + " " + CHUNK_Z);
        assertTrue(endRollback.contains("restored") || endRollback.contains("✓"),
                "End rollback should succeed, got: " + endRollback);

        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:gold_block",
                "End gold_block should be restored");

        assertBlock(ISO_OW_POS, "minecraft:gold_block", "Final verification: overworld should be gold_block");
        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:gold_block",
                "Final verification: nether should be gold_block");
        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:gold_block",
                "Final verification: end should be gold_block");
    }
}
