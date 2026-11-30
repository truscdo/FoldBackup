package io.github.truscdo.foldbackup.mod;

import io.github.truscdo.foldbackup.core.LogUtil;
import io.github.truscdo.foldbackup.mod.backup.BackupExecutor;
import io.github.truscdo.foldbackup.mod.config.FoldBackupConfig;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;

/**
 * 处理 Minecraft 服务器生命周期事件以进行备份管理。
 * <p>
 * 在 {@link ServerStartedEvent} 上：捕获服务器引用并初始化备份后端
 * （数据块存储、快照管理器、调度器、执行器）。
 * 若 {@code general.enabled} 为 {@code true} 且配置了启动备份，则一并运行。
 * <p>
 * 在 {@link ServerStoppingEvent} 上：持久化调度器状态，若 {@code general.enabled} 为 {@code true}
 * 且配置了关闭备份则运行，然后关闭备份执行器线程池。
 */
public class ServerLifecycleHandler {

    private static final LogUtil LOG = LogUtil.getLogger(ServerLifecycleHandler.class);

    private final FoldBackupMod mod;

    public ServerLifecycleHandler(FoldBackupMod mod) {
        this.mod = mod;
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        mod.setServer(server);
        mod.initializeBackend(server.getWorldPath(LevelResource.ROOT));
        runStartupBackup(mod.getConfig(), mod.getExecutor());
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        WorldRuntime runtime = mod.runtime();
        if (runtime == null) {
            mod.getProgressNotifier().clear();
            return;
        }
        // 世界可能已切换：旧世界的停止事件不得关停新世界的运行时。
        if (runtime.server() != event.getServer()) {
            return;
        }
        // 兜底：仍在进行的异步备份必须先中止并恢复保存，否则关停备份会撞上它的运行位。
        if (runtime.executor() != null) {
            runtime.executor().cancelForShutdown();
        }
        if (runtime.scheduler() != null) {
            runtime.scheduler().saveState();
        }
        runShutdownBackup(mod.getConfig(), runtime.executor());
        mod.shutdownBackend(runtime);
        mod.getProgressNotifier().clear();
    }

    /** 自动备份未启用时输出提示日志并跳过启动备份。 */
    static void runStartupBackup(FoldBackupConfig config, BackupExecutor executor) {
        if (!config.isEnabled()) {
            LOG.info("Automatic backups are disabled by configuration (general.enabled = false)");
            return;
        }
        if (config.isBackupOnStart() && executor != null) {
            executor.triggerBackup(false);
        }
    }

    /** 仅在自动备份与关闭备份同时启用时同步执行停服备份。 */
    static void runShutdownBackup(FoldBackupConfig config, BackupExecutor executor) {
        if (!config.isEnabled() || !config.isBackupOnStop() || executor == null) {
            return;
        }
        try {
            executor.triggerBackupBlocking(false);
        } catch (Exception e) {
            LOG.error("Failed to run shutdown backup", e);
        }
    }
}
