package io.github.truscdo.foldbackup.it.scenario;

import io.github.truscdo.foldbackup.it.BlockPos;
import io.github.truscdo.foldbackup.it.IntegrationTestBase;
import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** 跨版本验证 Preview 数据解析/发包过滤、交互式快照列表分页以及基础兼容工具。 */
public class PreviewAndListIT extends IntegrationTestBase {

    private static final Pattern PAGE_FRACTION = Pattern.compile("page=(\\d+)/(\\d+)");
    private static final Pattern DATA_VERSION = Pattern.compile("dataVersion=(\\d+)");
    private static final Pattern BLOCKS_COUNTS = Pattern.compile("blocks=\\+(\\d+)/-(\\d+)/~(\\d+)");

    @Test
    void previewPipelineAndPacketFilterWorkAcrossVersions() throws Exception {
        disableMobSpawning();
        disableRandomTicks();
        rcon.sendCommand("/forceload add 0 0 31 15");
        Thread.sleep(1000);

        rcon.sendCommand("/fill 8 99 8 11 103 11 minecraft:air");
        rcon.sendCommand("/kill @e[distance=0..,type=!minecraft:player,x=0,y=-64,z=0,dx=15,dy=512,dz=15]");
        Thread.sleep(1100);

        BlockPos changedPos = new BlockPos(8, 100, 8);
        BlockPos removedPos = new BlockPos(8, 101, 8);
        BlockPos addedPos = new BlockPos(8, 102, 8);
        BlockPos chestPos = new BlockPos(9, 100, 8);

        world.setBlock(changedPos, "minecraft:gold_block");
        world.setBlock(addedPos, "minecraft:iron_block");
        world.setBlock(chestPos, "minecraft:chest");
        world.mergeBlockData(chestPos,
                "{Items:[{Slot:0,id:\"minecraft:diamond\",count:1}]," + customNameNbt("preview-before") + "}");
        rcon.sendCommand("/summon minecraft:armor_stand 10 101 8 {Tags:[\"preview_old\"],NoGravity:1b}");
        Thread.sleep(500);

        rcon.sendCommand("/save-all");
        Thread.sleep(1000);
        String snapshotId = doBackup();

        world.setBlock(changedPos, "minecraft:diamond_block");
        world.setBlock(removedPos, "minecraft:emerald_block");
        world.setBlock(addedPos, "minecraft:air");
        world.mergeBlockData(chestPos,
                "{Items:[{Slot:0,id:\"minecraft:emerald\",count:5}]," + customNameNbt("preview-after") + "}");
        rcon.sendCommand("/kill @e[distance=0..,tag=preview_old]");
        rcon.sendCommand("/summon minecraft:marker 10 101 8 {Tags:[\"preview_new\"]}");
        Thread.sleep(500);

        String nonPlayerReject = rcon.sendCommand("/foldbackup preview from " + snapshotId + " at 0 0");
        assertTrue(nonPlayerReject.toLowerCase(java.util.Locale.ROOT).contains("player"), nonPlayerReject);
        assertFalse(nonPlayerReject.contains("Summary"), nonPlayerReject);

        String probe = rcon.sendCommand("/foldbackup _test preview " + snapshotId + " 0 0 100");
        assertTrue(probe.contains("PREVIEW_PROBE_OK"), probe);
        Matcher blocks = BLOCKS_COUNTS.matcher(probe);
        assertTrue(blocks.find(), probe);
        assertTrue(Integer.parseInt(blocks.group(1)) >= 1, probe);
        assertTrue(Integer.parseInt(blocks.group(2)) >= 1, probe);
        assertTrue(Integer.parseInt(blocks.group(3)) >= 1, probe);
        assertTrue(probe.contains("be=+0/-0/~1"), probe);
        assertTrue(probe.contains("entities=+1/-1/~0"), probe);
        assertTrue(probe.contains("filter=ok"), probe);
    }

    @Test
    void interactiveSnapshotListPaginationAndCompatHelpersWorkAcrossVersions() throws Exception {
        String s1 = doBackup();
        String s2 = doBackup();
        String s3 = doBackup();

        String pinAck = rcon.sendCommand("/foldbackup pin " + s2);
        assertFalse(pinAck.contains("Failed") || pinAck.contains("Invalid") || pinAck.contains("not found"), pinAck);
        awaitPinnedState(s2, true);

        String listPage1 = rcon.sendCommand("/foldbackup list 1");
        assertTrue(listPage1.contains(s1) && listPage1.contains(s2) && listPage1.contains(s3), listPage1);
        assertTrue(listPage1.contains("[PIN]"), listPage1);

        String outOfRange = rcon.sendCommand("/foldbackup list 99");
        assertTrue(outOfRange.contains("out of range") || outOfRange.contains("1.."), outOfRange);

        String page1 = rcon.sendCommand("/foldbackup _test list-interactive 1 1");
        assertTrue(page1.contains("LIST_INTERACTIVE_OK"), page1);
        assertTrue(page1.contains("rows=1"), page1);
        assertTrue(page1.contains("multipage=true prev=false next=true"), page1);

        Matcher m = PAGE_FRACTION.matcher(page1);
        assertTrue(m.find(), "Expected page=1/<total> in: " + page1);
        int totalPages = Integer.parseInt(m.group(2));
        assertTrue(totalPages >= 3, "Expected at least 3 pages, got " + totalPages);

        String page2 = rcon.sendCommand("/foldbackup _test list-interactive 2 1");
        assertTrue(page2.contains("LIST_INTERACTIVE_OK"), page2);
        assertTrue(page2.contains("rows=1"), page2);
        assertTrue(page2.contains("multipage=true prev=true next=true"), page2);

        String lastPage = rcon.sendCommand("/foldbackup _test list-interactive " + totalPages + " 1");
        assertTrue(lastPage.contains("LIST_INTERACTIVE_OK"), lastPage);
        assertTrue(lastPage.contains("rows=1"), lastPage);
        assertTrue(lastPage.contains("multipage=true prev=true next=false"), lastPage);

        rcon.sendCommand("/foldbackup unpin " + s2);
        awaitPinnedState(s2, false);

        String compat = rcon.sendCommand("/foldbackup _test compat");
        assertTrue(compat.contains("COMPAT_PROBE_OK"), compat);
        Matcher dv = DATA_VERSION.matcher(compat);
        assertTrue(dv.find(), "Expected dataVersion=<int> in: " + compat);
        assertTrue(Integer.parseInt(dv.group(1)) > 0, compat);
    }

    private static void awaitPinnedState(String snapshotId, boolean expectedPinned) throws Exception {
        String expectedLine = expectedPinned ? "Pinned: Yes" : "Pinned: No";
        long deadline = System.currentTimeMillis() + 10_000L;
        String info = "";
        while (System.currentTimeMillis() < deadline) {
            info = rcon.sendCommand("/foldbackup info " + snapshotId);
            if (info.replaceAll("§.", "").contains(expectedLine)) {
                return;
            }
            Thread.sleep(250);
        }
        fail("Timed out waiting for '" + expectedLine + "' on " + snapshotId + ": " + info);
    }
}

