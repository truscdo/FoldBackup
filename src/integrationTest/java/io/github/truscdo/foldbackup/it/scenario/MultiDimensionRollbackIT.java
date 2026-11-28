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
 * 集成测试：多维度备份与内存回档。
 *
 * <p>
 * 场景（对应测试方案 §6.4）：
 * <ul>
 * <li>D-1: 下界（Nether）方块回档</li>
 * <li>D-2: 末地（End）方块回档</li>
 * <li>D-3: 多维度回档隔离性（单次备份覆盖三维度，分别回档验证互不干扰）</li>
 * </ul>
 *
 * <p>
 * 关键修复：{@code ChunkRollbackSupport.resolve()} 原先硬编码
 * {@code "region/r.X.Z.mca"} 作为快照清单查找路径，未考虑下界
 * ({@code DIM-1/region/}) 和末地 ({@code DIM1/region/}) 的路径前缀。
 * 现将 {@link io.github.truscdo.foldbackup.mod.rollback.InMemoryChunkRollbackHandler} 中通过
 * {@code ServerLevel.dimension()} 推导维度子路径并传入 resolve 方法。
 *
 * <p>
 * 从 v2 开始，{@code /foldbackup rollback chunk from <snapshotId>} 新增 {@code in <dimension> at <x> <z>}
 * 子命令支持显式指定维度（例如 {@code in minecraft:the_nether at 0 0}），
 * 不再需要 {@code /execute in <dim> run} 包裹。
 *
 * <p>
 * 注意：测试之间服务器不重启。每个测试使用独立的区块坐标以避免状态冲突。
 * 下界和末地维度需通过首次 {@code /execute in <dim> run setblock} 触发加载。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("Multi-dimension backup & rollback (Scenario D)")
public class MultiDimensionRollbackIT extends IntegrationTestBase {

    // ── Nether D-1: 下界区块坐标 ──
    private static final BlockPos NETHER_POS = BlockPos.fromChunk(0, 0, 8, 64, 8);
    private static final BlockPos NETHER_ADJ_POS = BlockPos.fromChunk(1, 0, 8, 64, 8);

    // ── End D-2: 末地区块坐标 ──
    private static final BlockPos END_POS = BlockPos.fromChunk(0, 0, 8, 80, 8);
    private static final BlockPos END_POS2 = BlockPos.fromChunk(1, 0, 8, 80, 8);

    // ── D-3: 隔离性测试 — 使用 chunk [0,0] 但偏移 (12,12) 以避免冲突 ──
    // D-1 使用 Nether (8,8), D-2 使用 End (8,8); D-3 使用偏移 (12,12)
    private static final BlockPos ISO_OW_POS = BlockPos.fromChunk(0, 0, 12, 64, 12);
    private static final BlockPos ISO_NETHER_POS = BlockPos.fromChunk(0, 0, 12, 64, 12);
    private static final BlockPos ISO_END_POS = BlockPos.fromChunk(0, 0, 12, 80, 12);

    // ── 维度命令前缀 ──
    private static final String NETHER = "execute in minecraft:the_nether run ";
    private static final String END = "execute in minecraft:the_end run ";

    // ══════════════════════════════════════════════════════════════════
    // D-1: 下界（Nether）方块回档
    // ══════════════════════════════════════════════════════════════════

    @Test
    @Order(1)
    @DisplayName("D-1: Nether block rollback")
    void testNetherRollback() throws Exception {
        // ── 步骤 1：确保下界维度已存在并强制加载区块 ──
        System.out.println("--- D-1 Step 1: Ensure Nether dimension and load chunks ---");
        // 先 setblock 触发生成，再 forceload 保持加载
        rcon.sendCommand(NETHER + "setblock 0 64 0 minecraft:air");
        rcon.sendCommand(NETHER + "forceload add 0 0");
        rcon.sendCommand(NETHER + "forceload add 16 0"); // block x=16 → chunk [1,0]
        Thread.sleep(500);
        System.out.println("  Nether chunks [0,0] and [1,0] force-loaded");

        // ── 步骤 2：放置金块（[0,0]）和信标（相邻 [1,0]） ──
        System.out.println("--- D-1 Step 2: Place gold_block and adjacent beacon in Nether ---");
        rcon.sendCommand(NETHER + "setblock " + NETHER_POS.x() + " " + NETHER_POS.y()
                + " " + NETHER_POS.z() + " minecraft:gold_block");
        rcon.sendCommand(NETHER + "setblock " + NETHER_ADJ_POS.x() + " " + NETHER_ADJ_POS.y()
                + " " + NETHER_ADJ_POS.z() + " minecraft:beacon");
        System.out.println("  Placed gold_block at " + NETHER_POS + " and beacon at " + NETHER_ADJ_POS);

        // 验证
        assertBlockInDimension("minecraft:the_nether", NETHER_POS, "minecraft:gold_block",
                "gold_block should be placed in Nether");
        assertBlockInDimension("minecraft:the_nether", NETHER_ADJ_POS, "minecraft:beacon",
                "beacon should be placed in adjacent Nether chunk [1,0]");
        System.out.println("  ✓ gold_block and adjacent beacon verified in Nether");

        // ── 步骤 3：备份 ──
        System.out.println("--- D-1 Step 3: Take backup ---");
        rcon.sendCommand("/save-all");
        Thread.sleep(1000);
        String snapshotId = doBackup();
        System.out.println("  Backup completed, snapshot ID: " + snapshotId);

        // ── 步骤 4：修改为钻石块（[0,0]）与书架（相邻 [1,0]） ──
        System.out.println("--- D-1 Step 4: Modify blocks in Nether ---");
        rcon.sendCommand(NETHER + "setblock " + NETHER_POS.x() + " " + NETHER_POS.y()
                + " " + NETHER_POS.z() + " minecraft:diamond_block");
        rcon.sendCommand(NETHER + "setblock " + NETHER_ADJ_POS.x() + " " + NETHER_ADJ_POS.y()
                + " " + NETHER_ADJ_POS.z() + " minecraft:bookshelf");
        System.out.println("  Changed to diamond_block at " + NETHER_POS + " and bookshelf at " + NETHER_ADJ_POS);

        assertBlockInDimension("minecraft:the_nether", NETHER_POS, "minecraft:diamond_block",
                "diamond_block should be present after modification");
        assertBlockInDimension("minecraft:the_nether", NETHER_ADJ_POS, "minecraft:bookshelf",
                "bookshelf should be present in adjacent Nether chunk [1,0] after modification");
        System.out.println("  ✓ modified blocks verified");

        // ── 步骤 5：回档下界 chunk [0, 0] ──
        System.out.println("--- D-1 Step 5: Rollback Nether chunk [0, 0] ---");
        String rollbackResponse = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:the_nether at 0 0");
        System.out.println("  Rollback response: " + rollbackResponse);
        assertTrue(rollbackResponse.contains("restored") || rollbackResponse.contains("✓"),
                "Nether rollback should succeed, got: " + rollbackResponse);

        // ── 步骤 6：验证金块已还原 ──
        System.out.println("--- D-1 Step 6: Verify gold_block restored ---");
        assertBlockInDimension("minecraft:the_nether", NETHER_POS, "minecraft:gold_block",
                "gold_block should be restored in Nether");
        System.out.println("  ✓ gold_block restored in Nether");

        // ── 步骤 7：验证相邻下界 chunk [1, 0] 未受影响 ──
        System.out.println("--- D-1 Step 7: Verify adjacent Nether chunk unaffected ---");
        assertBlockInDimension("minecraft:the_nether", NETHER_ADJ_POS, "minecraft:bookshelf",
                "Adjacent Nether chunk [1,0] should remain bookshelf after rolling back [0,0]");
        System.out.println("  ✓ Adjacent Nether chunk [1,0] unaffected");

        System.out.println("=== D-1 Nether rollback TEST PASSED ===");
    }

    // ══════════════════════════════════════════════════════════════════
    // D-2: 末地（End）方块回档
    // ══════════════════════════════════════════════════════════════════

    @Test
    @Order(2)
    @DisplayName("D-2: End block rollback")
    void testEndRollback() throws Exception {
        // ── 步骤 1：确保末地维度已存在并强制加载区块 ──
        System.out.println("--- D-2 Step 1: Ensure End dimension and load chunks ---");
        rcon.sendCommand(END + "setblock 0 80 0 minecraft:air");
        rcon.sendCommand(END + "forceload add 0 0");
        rcon.sendCommand(END + "forceload add 16 0"); // block x=16 → chunk [1,0]
        Thread.sleep(500);
        System.out.println("  End chunks [0,0] and [1,0] force-loaded");

        // ── 步骤 2：放置金块（[0,0]）和信标（相邻 [1,0]） ──
        System.out.println("--- D-2 Step 2: Place gold_block and adjacent beacon in End ---");
        rcon.sendCommand(END + "setblock " + END_POS.x() + " " + END_POS.y()
                + " " + END_POS.z() + " minecraft:gold_block");
        rcon.sendCommand(END + "setblock " + END_POS2.x() + " " + END_POS2.y()
                + " " + END_POS2.z() + " minecraft:beacon");
        System.out.println("  Placed gold_block at " + END_POS + " and beacon at " + END_POS2);

        assertBlockInDimension("minecraft:the_end", END_POS, "minecraft:gold_block",
                "gold_block should be placed in End");
        assertBlockInDimension("minecraft:the_end", END_POS2, "minecraft:beacon",
                "beacon should be placed in adjacent End chunk [1,0]");
        System.out.println("  ✓ gold_block and adjacent beacon verified in End");

        // ── 步骤 3：备份 ──
        System.out.println("--- D-2 Step 3: Take backup ---");
        rcon.sendCommand("/save-all");
        Thread.sleep(1000);
        String snapshotId = doBackup();
        System.out.println("  Backup completed, snapshot ID: " + snapshotId);

        // ── 步骤 4：修改为钻石块（[0,0]）与书架（相邻 [1,0]） ──
        System.out.println("--- D-2 Step 4: Modify blocks in End ---");
        rcon.sendCommand(END + "setblock " + END_POS.x() + " " + END_POS.y()
                + " " + END_POS.z() + " minecraft:diamond_block");
        rcon.sendCommand(END + "setblock " + END_POS2.x() + " " + END_POS2.y()
                + " " + END_POS2.z() + " minecraft:bookshelf");
        System.out.println("  Changed to diamond_block at " + END_POS + " and bookshelf at " + END_POS2);

        assertBlockInDimension("minecraft:the_end", END_POS, "minecraft:diamond_block",
                "diamond_block should be present after modification");
        assertBlockInDimension("minecraft:the_end", END_POS2, "minecraft:bookshelf",
                "bookshelf should be present in adjacent End chunk [1,0] after modification");
        System.out.println("  ✓ modified blocks verified");

        // ── 步骤 5：回档末地 chunk [0, 0] ──
        System.out.println("--- D-2 Step 5: Rollback End chunk [0, 0] ---");
        String rollbackResponse = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:the_end at 0 0");
        System.out.println("  Rollback response: " + rollbackResponse);
        assertTrue(rollbackResponse.contains("restored") || rollbackResponse.contains("✓"),
                "End rollback should succeed, got: " + rollbackResponse);

        // ── 步骤 6：验证金块已还原 ──
        System.out.println("--- D-2 Step 6: Verify gold_block restored ---");
        assertBlockInDimension("minecraft:the_end", END_POS, "minecraft:gold_block",
                "gold_block should be restored in End");
        System.out.println("  ✓ gold_block restored in End");

        // ── 步骤 7：验证相邻末地 chunk [1, 0] 未受影响 ──
        System.out.println("--- D-2 Step 7: Verify adjacent End chunk unaffected ---");
        assertBlockInDimension("minecraft:the_end", END_POS2, "minecraft:bookshelf",
                "Adjacent End chunk [1,0] should remain bookshelf after rolling back [0,0]");
        System.out.println("  ✓ Adjacent End chunk unaffected");

        System.out.println("=== D-2 End rollback TEST PASSED ===");
    }

    // ══════════════════════════════════════════════════════════════════
    // D-3: 多维度回档隔离性
    // ══════════════════════════════════════════════════════════════════

    @Test
    @Order(3)
    @DisplayName("D-3: Multi-dimension isolation - single backup, separate rollbacks")
    void testMultiDimensionIsolation() throws Exception {
        // 所有维度均使用 chunk [0,0]（已由 D-1/D-2 加载），偏移 (12,12) 避免冲突
        final int CHUNK_X = 0, CHUNK_Z = 0;

        // ── 步骤 1-3：在三个维度各放置金块 ──
        System.out.println("--- D-3 Step 1-3: Place gold_block in all 3 dimensions ---");

        // D-1 和 D-2 已确保所有三个维度的 chunk [0,0] 已加载。
        // D-3 使用偏移 (12,12) 以避免与 D-1/D-2 的 (8,8) 冲突。
        // 直接 forceload + setblock，区块应已存在。
        rcon.sendCommand("/forceload add 0 0");
        rcon.sendCommand(NETHER + "forceload add 0 0");
        rcon.sendCommand(END + "forceload add 0 0");

        world.setBlock(ISO_OW_POS, "minecraft:gold_block");
        rcon.sendCommand(NETHER + "setblock " + ISO_NETHER_POS.x() + " " + ISO_NETHER_POS.y()
                + " " + ISO_NETHER_POS.z() + " minecraft:gold_block");
        rcon.sendCommand(END + "setblock " + ISO_END_POS.x() + " " + ISO_END_POS.y()
                + " " + ISO_END_POS.z() + " minecraft:gold_block");
        Thread.sleep(500);
        System.out.println("  Placed gold_block at overworld " + ISO_OW_POS);
        System.out.println("  Placed gold_block at nether " + ISO_NETHER_POS);
        System.out.println("  Placed gold_block at end " + ISO_END_POS);

        // ── 步骤 4：验证三个维度的金块 ──
        System.out.println("--- D-3 Step 4: Verify gold_block in all dimensions ---");

        // 等待区块完全生成后验证（setblock 触发异步生成）
        Thread.sleep(1000);

        assertBlock(ISO_OW_POS, "minecraft:gold_block", "gold_block should be placed in overworld");
        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:gold_block",
                "gold_block should be placed in nether");
        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:gold_block",
                "gold_block should be placed in end");

        System.out.println("  ✓ All 3 dimensions have gold_block");

        // ── 步骤 5：执行备份（单次备份捕获所有维度） ──
        System.out.println("--- D-3 Step 5: Take single backup (captures all dimensions) ---");
        rcon.sendCommand("/save-all");
        Thread.sleep(1000);
        String snapshotId = doBackup();
        System.out.println("  Backup completed, snapshot ID: " + snapshotId);

        // ── 步骤 7（跳过步骤 6 的快照清单检查，用实际回档间接验证）：
        // 修改三个维度的方块为钻石块 ──
        System.out.println("--- D-3 Step 7: Modify blocks in all 3 dimensions ---");
        world.setBlock(ISO_OW_POS, "minecraft:diamond_block");
        rcon.sendCommand(NETHER + "setblock " + ISO_NETHER_POS.x() + " " + ISO_NETHER_POS.y()
                + " " + ISO_NETHER_POS.z() + " minecraft:diamond_block");
        rcon.sendCommand(END + "setblock " + ISO_END_POS.x() + " " + ISO_END_POS.y()
                + " " + ISO_END_POS.z() + " minecraft:diamond_block");
        System.out.println("  All 3 dimensions changed to diamond_block");

        // 验证修改
        assertBlock(ISO_OW_POS, "minecraft:diamond_block",
                "overworld should be diamond_block after modification");
        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:diamond_block",
                "nether should be diamond_block after modification");
        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:diamond_block",
                "end should be diamond_block after modification");
        System.out.println("  ✓ All 3 dimension modifications verified");

        // ── 步骤 8-10：仅回档主世界 chunk → 验证下界/末地保持不变 ──
        System.out.println("--- D-3 Step 8-10: Rollback ONLY overworld chunk ---");
        String owRollback = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:overworld at " + CHUNK_X + " " + CHUNK_Z);
        System.out.println("  Overworld rollback: " + owRollback);
        assertTrue(owRollback.contains("restored") || owRollback.contains("✓"),
                "Overworld rollback should succeed, got: " + owRollback);

        // 验证主世界已还原
        assertBlock(ISO_OW_POS, "minecraft:gold_block", "Overworld gold_block should be restored");
        System.out.println("  ✓ Overworld gold_block restored");

        // 验证下界和末地仍为 diamond_block（未受影响）
        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:diamond_block",
                "Nether should still be diamond_block after overworld rollback");
        System.out.println("  ✓ Nether correctly unaffected by overworld rollback");

        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:diamond_block",
                "End should still be diamond_block after overworld rollback");
        System.out.println("  ✓ End correctly unaffected by overworld rollback");

        // ── 步骤 11-13：回档下界 chunk → 验证主世界/末地不变 ──
        System.out.println("--- D-3 Step 11-13: Rollback Nether chunk ---");
        String netherRollback = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:the_nether at " + CHUNK_X + " " + CHUNK_Z);
        System.out.println("  Nether rollback: " + netherRollback);
        assertTrue(netherRollback.contains("restored") || netherRollback.contains("✓"),
                "Nether rollback should succeed, got: " + netherRollback);

        // 验证下界已还原
        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:gold_block",
                "Nether gold_block should be restored");
        System.out.println("  ✓ Nether gold_block restored");

        // 验证主世界不变（仍为 gold_block）
        assertBlock(ISO_OW_POS, "minecraft:gold_block",
                "Overworld should remain gold_block after nether rollback");
        System.out.println("  ✓ Overworld unchanged after nether rollback");

        // ── 步骤 14-16：回档末地 chunk → 验证三个维度全部还原 ──
        System.out.println("--- D-3 Step 14-16: Rollback End chunk ---");
        String endRollback = rcon.sendCommand(
                "/foldbackup rollback chunk from " + snapshotId + " in minecraft:the_end at " + CHUNK_X + " " + CHUNK_Z);
        System.out.println("  End rollback: " + endRollback);
        assertTrue(endRollback.contains("restored") || endRollback.contains("✓"),
                "End rollback should succeed, got: " + endRollback);

        // 验证末地已还原
        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:gold_block",
                "End gold_block should be restored");
        System.out.println("  ✓ End gold_block restored");

        // 最终验证：三个维度全部处于回档后状态（金块）
        System.out.println("--- D-3 Final: Verify all 3 dimensions in restored state ---");
        assertBlock(ISO_OW_POS, "minecraft:gold_block", "Final verification: overworld should be gold_block");
        assertBlockInDimension("minecraft:the_nether", ISO_NETHER_POS, "minecraft:gold_block",
                "Final verification: nether should be gold_block");
        assertBlockInDimension("minecraft:the_end", ISO_END_POS, "minecraft:gold_block",
                "Final verification: end should be gold_block");
        System.out.println("  ✓ All 3 dimensions correctly restored after full rollback sequence");

        System.out.println("=== D-3 Multi-dimension isolation TEST PASSED ===");
    }
}
