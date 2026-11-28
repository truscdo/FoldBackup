package io.github.truscdo.foldbackup.it;

import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 集成测试基类，用于需要运行 NeoForge 服务器的测试。
 *
 * <p>
 * 服务器由 {@link SharedServerExtension} 在测试套件生命周期内托管，
 * 所有服务端测试类共享同一长生命周期进程并在全部结束后统一关闭与归档日志。
 */
@ExtendWith(SharedServerExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class IntegrationTestBase {

    protected static RconClient rcon;
    protected static WorldEditor world;
    protected static Path worldDir;
    protected static Path runDir;
    protected static Path projectDir;
    protected static ServerProcessManager serverManager;
    private static SharedServerExtension.SharedServerHandle sharedHandle;

    static void bindSharedHandle(SharedServerExtension.SharedServerHandle handle) {
        sharedHandle = handle;
        syncFieldsFromHandle(handle);
    }

    private static void syncFieldsFromHandle(SharedServerExtension.SharedServerHandle handle) {
        projectDir = handle.projectDir();
        runDir = handle.runDir();
        worldDir = handle.worldDir();
        serverManager = handle.serverManager();
        rcon = handle.rcon();
        world = handle.world();
    }

    protected void stopServerForOfflineWork() throws Exception {
        sharedHandle.stopForOfflineWork();
        syncFieldsFromHandle(sharedHandle);
    }

    protected void restartServerAfterOfflineWork() throws Exception {
        sharedHandle.startExisting();
        syncFieldsFromHandle(sharedHandle);
    }

    /**
     * 通过 RCON 执行备份并等待完成。
     *
     * @return 从列表输出中解析的快照 ID
     */
    protected String doBackup() throws IOException, InterruptedException {
        // 快照 ID 精度为秒；若仍在同一秒内，循环等待跨过当前秒边界，避免早醒或无条件满等 1.1s。
        long lastEpoch = sharedHandle.lastBackupEpochSecond();
        if (lastEpoch > 0) {
            while (Instant.now().getEpochSecond() <= lastEpoch) {
                long delay = (lastEpoch + 1L) * 1000L + 20L - System.currentTimeMillis();
                Thread.sleep(Math.max(10L, Math.min(delay, 200L)));
            }
        }
        String previousTask = taskToken(rcon.sendCommand("/foldbackup status"));
        // 1. 触发备份
        String response = rcon.sendCommand("/foldbackup backup --force");
        System.out.println("  Backup trigger: " + response);
        if (!response.contains("Starting backup") && !response.contains("Starting a forced backup")) {
            throw new IOException("Backup rejected: " + response);
        }

        // 2. 等待备份完成（状态回到 Idle 且任务 token 已更新）
        long deadline = System.currentTimeMillis() + TestConfig.BACKUP_TIMEOUT_SEC * 1000L;
        boolean started = false;
        boolean completed = false;
        while (System.currentTimeMillis() < deadline) {
            String status = rcon.sendCommand("/foldbackup status");
            if (!taskToken(status).equals(previousTask) && status.contains("Idle")) {
                if (!status.toLowerCase(Locale.ROOT).contains("completed")) {
                    throw new IOException("Backup failed: " + status);
                }
                completed = true;
                break;
            }
            if (!status.contains("Idle") && !started) {
                started = true;
                System.out.println("  Backup started: " + status);
            }
            Thread.sleep(50);
        }
        if (!completed) {
            throw new IOException("Backup did not complete within timeout");
        }
        sharedHandle.updateLastBackupEpochSecond(Instant.now().getEpochSecond());
        System.out.println("  Backup completed.");

        // 3. 获取快照 ID
        String list = rcon.sendCommand("/foldbackup list");
        System.out.println("  Snapshots:\n" + list);
        var matcher = SnapshotStore.SNAPSHOT_ID_PATTERN.matcher(list);
        if (matcher.find()) {
            String id = matcher.group();
            System.out.println("  Found snapshot: " + id);
            return id;
        }
        throw new RuntimeException("Could not parse snapshot ID from:\n" + list);
    }

    private static String taskToken(String status) {
        var matcher = java.util.regex.Pattern.compile("bak-\\d+").matcher(status);
        return matcher.find() ? matcher.group() : "";
    }

    protected void forceLoadChunk(String dimension, int chunkX, int chunkZ) throws IOException, InterruptedException {
        forceLoadChunks(dimension, chunkX, chunkZ, chunkX, chunkZ);
    }

    protected void forceLoadChunks(
            String dimension, int fromChunkX, int fromChunkZ, int toChunkX, int toChunkZ)
            throws IOException, InterruptedException {
        int minChunkX = Math.min(fromChunkX, toChunkX);
        int maxChunkX = Math.max(fromChunkX, toChunkX);
        int minChunkZ = Math.min(fromChunkZ, toChunkZ);
        int maxChunkZ = Math.max(fromChunkZ, toChunkZ);
        rcon.sendCommand("execute in " + dimension + " run forceload add "
                + (minChunkX << 4) + " " + (minChunkZ << 4) + " "
                + ((maxChunkX << 4) + 15) + " " + ((maxChunkZ << 4) + 15));
        long deadline = System.currentTimeMillis() + 15_000L;
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                awaitChunkReady(dimension, cx, cz, deadline);
            }
        }
    }

    private void awaitChunkReady(String dimension, int chunkX, int chunkZ, long deadline)
            throws IOException, InterruptedException {
        String last = "";
        while (true) {
            last = rcon.sendCommand("execute in " + dimension + " run foldbackup _test chunk-ready "
                    + chunkX + " " + chunkZ);
            if (last.contains("CHUNK_READY")) {
                return;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new IOException("Timed out waiting for chunk [" + chunkX + ", " + chunkZ
                        + "] in " + dimension + ": " + last);
            }
            Thread.sleep(50);
        }
    }

    protected void clearEntitiesInBox(
            String dimension, int x, int y, int z, int dx, int dy, int dz)
            throws IOException, InterruptedException {
        String selector = "@e[distance=0..,type=!minecraft:player,x=" + x + ",y=" + y + ",z=" + z
                + ",dx=" + dx + ",dy=" + dy + ",dz=" + dz + "]";
        String killed = rcon.sendCommand("execute in " + dimension + " run kill " + selector);
        if (killed.toLowerCase(Locale.ROOT).contains("no entity")) {
            return;
        }
        long deadline = System.currentTimeMillis() + 3_000L;
        String lastCheck = "";
        while (System.currentTimeMillis() < deadline) {
            lastCheck = rcon.sendCommand("execute in " + dimension + " run execute if entity " + selector);
            if (!lastCheck.toLowerCase(Locale.ROOT).contains("passed")) {
                return;
            }
            Thread.sleep(50);
        }
        throw new IOException("Timed out waiting for entities to clear in " + dimension
                + " selector=" + selector + ": " + lastCheck);
    }

    protected Path overworldDir() {
        return TestConfig.getOverworldDir(worldDir);
    }

    protected String overworldSubPath() {
        return TestConfig.getOverworldSubPath();
    }

    protected static String customNameNbt(String text) {
        return TestConfig.usesSnbtTextComponents()
                ? "CustomName:\"" + text + "\""
                : "CustomName:'{\"text\":\"" + text + "\"}'";
    }

    protected void assertBlock(BlockPos pos, String blockId, String message) throws IOException {
        String check = world.checkBlock(pos, blockId);
        assertTrue(check.toLowerCase(Locale.ROOT).contains("passed"),
                message + " (pos=" + pos + ", expected=" + blockId + ", got='" + check + "')");
    }

    protected void assertBlockInDimension(String dimension, BlockPos pos, String blockId, String message)
            throws IOException {
        String check = rcon.sendCommand("execute in " + dimension + " run execute if block "
                + pos.x() + " " + pos.y() + " " + pos.z() + " " + blockId);
        assertTrue(check.toLowerCase(Locale.ROOT).contains("passed"),
                message + " (dim=" + dimension + ", pos=" + pos + ", expected=" + blockId + ", got='" + check + "')");
    }
}
