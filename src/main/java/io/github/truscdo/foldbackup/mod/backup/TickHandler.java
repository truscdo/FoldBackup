package io.github.truscdo.foldbackup.mod.backup;

import io.github.truscdo.foldbackup.core.LogUtil;
import io.github.truscdo.foldbackup.core.logging.ProgressThrottler;
import io.github.truscdo.foldbackup.core.task.TaskStatus;
import io.github.truscdo.foldbackup.mod.FoldBackupMod;
import io.github.truscdo.foldbackup.mod.i18n.BackupStepFormat;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.concurrent.TimeUnit;

/**
 * 处理备份调度和进度日志的服务器 tick 更新事件。
 * <p>
 * 委托给 {@link BackupScheduler#shouldTrigger(boolean)} 决定何时启动计划备份，
 * 并通过 {@link ProgressThrottler} 对任务进度日志消息进行限速与去重，以免刷屏服务器日志。
 * 同时驱动仓库的后台重试。
 */
public class TickHandler {

    private static final LogUtil LOG = LogUtil.getLogger(TickHandler.class);

    private final FoldBackupMod mod;
    private final ProgressThrottler taskLogThrottler =
            new ProgressThrottler(ProgressThrottler.DEFAULT_INTERVAL_NANOS, true);

    public TickHandler(FoldBackupMod mod) {
        this.mod = mod;
    }

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        // 仓库被占用时的后台重试：后端正常时只是一次 volatile 读。
        mod.tickBackendInit();

        // 保存暂停的看门狗：没有进行中的备份时只是一次 volatile 读。
        BackupExecutor executor = mod.getExecutor();
        if (executor != null) {
            executor.checkSavePause();
        }

        BackupScheduler scheduler = mod.getScheduler();
        if (scheduler != null && executor != null) {
            boolean hasPlayers = mod.getServer() != null && mod.getServer().getPlayerCount() > 0;
            tickScheduledBackup(scheduler, executor, mod.getConfig().isEnabled(), hasPlayers,
                    System.currentTimeMillis());
        }

        // 限速的任务进度日志
        logTaskProgress();

        // 推送进度给正在查看备份的玩家
        mod.getProgressNotifier().pushProgress(mod.getTaskRegistry().getCurrentActive(), mod.getConfig());
    }

    /**
     * 推进定时备份调度：自动备份关闭时直接跳过，避免继续累积在线时间；
     * 仅在真正受理启动时记录触发日志，冷却跳过在同一等待周期内仅在首次进入时记录一次，避免重复刷屏。
     */
    static void tickScheduledBackup(BackupScheduler scheduler, BackupExecutor executor,
            boolean autoBackupEnabled, boolean hasPlayers, long nowMillis) {
        if (!autoBackupEnabled)
            return;
        if (!scheduler.shouldTrigger(hasPlayers))
            return;
        if (executor.isBackupRunning())
            return;
        if (!scheduler.isMinIntervalElapsed(nowMillis)) {
            if (scheduler.consumeMinIntervalDeferralNotice()) {
                LOG.info("Scheduled backup deferred — {} min of online time accumulated, waiting for minimum interval of {} min",
                        scheduler.getIntervalMinutes(), scheduler.getMinIntervalMinutes());
            }
            return;
        }
        executor.triggerBackup(false, () -> LOG.info("Scheduled backup triggered ({} min of online time accumulated)",
                scheduler.getIntervalMinutes()));
    }

    /**
     * 检查是否有活动任务，并按配置中设置的间隔记录其当前消息。
     */
    private void logTaskProgress() {
        TaskStatus active = mod.getTaskRegistry().getCurrentActive();
        if (active == null) {
            taskLogThrottler.reset();
            return;
        }

        long intervalNanos = TimeUnit.SECONDS.toNanos(Math.max(1, mod.getConfig().getProgressLogIntervalSeconds()));
        String msg = BackupStepFormat.format(active.stepProgress());
        if (taskLogThrottler.allowMessage(msg, intervalNanos, false)) {
            LOG.info("[{}] {}", active.taskId(), msg);
        }
    }
}
