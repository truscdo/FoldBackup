package io.github.truscdo.foldbackup.mod.backup;

import io.github.truscdo.foldbackup.core.LogUtil;
import io.github.truscdo.foldbackup.mod.config.FoldBackupConfig;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

/**
 * 在线时间累加器和备份触发调度器。
 * <p>
 * 每 10 秒执行一次。仅当至少有一名玩家在线时计算时间。
 * 将 {@code accruedMs} 和 {@code lastBackupMs} 持久化到
 * {@code timer-state.properties}，
 * 以便服务器重启不会重置累积的在线游戏时间。
 */
public class BackupScheduler {

    private static final LogUtil LOG = LogUtil.getLogger(BackupScheduler.class);
    private static final long TICK_INTERVAL = 200; // 每 200 tick 检查一次
    private static final long TICK_INTERVAL_MS = 10_000; // 200 tick × 50 毫秒

    private final IntSupplier intervalMinutes;
    private final IntSupplier minIntervalMinutes;
    private Path timerStatePath;

    /** 上一次计时基准的系统时间毫秒；{@code 0} 表示还没有任何记录（全新安装或状态丢失）。 */
    private long lastBackupTime = 0;
    private long accumulatedOnlineMillis = 0;
    private long tickCounter = 0;
    private final AtomicBoolean minIntervalDeferralLogged = new AtomicBoolean();

    public BackupScheduler(FoldBackupConfig config) {
        this(config == null ? () -> 0 : config::getIntervalMinutes,
                config == null ? () -> 0 : config::getMinIntervalMinutes);
    }

    BackupScheduler(IntSupplier intervalMinutes, IntSupplier minIntervalMinutes) {
        this.intervalMinutes = intervalMinutes;
        this.minIntervalMinutes = minIntervalMinutes;
    }

    // --- 初始化 ---

    /**
     * 设置快照仓库路径并恢复任何持久化的计时器状态。
     * 必须在后端初始化期间调用一次。
     */
    public void init(Path backupRoot) {
        this.timerStatePath = backupRoot.resolve("timer-state.properties");
        loadState();
    }

    // --- tick 更新 ---

    /**
     * 推进 tick 计数器并累积在线时间。
     * 在每次服务器 tick 更新事件中调用此方法。
     *
     * @param hasPlayers 当至少有一名玩家在线时为 {@code true}
     * @return 当累积了足够的在线时间以触发备份时返回 {@code true}
     */
    public boolean shouldTrigger(boolean hasPlayers) {
        tickCounter++;
        if (tickCounter % TICK_INTERVAL != 0)
            return false;

        // 仅当有玩家在线时才累积
        if (hasPlayers) {
            accumulatedOnlineMillis += TICK_INTERVAL_MS;
        }

        return accumulatedOnlineMillis >= intervalMinutes.getAsInt() * 60000L;
    }

    /** 是否已过最小现实时间间隔（{@code minIntervalMinutes}）。 */
    public boolean isMinIntervalElapsed(long nowMillis) {
        return nowMillis - lastBackupTime >= minIntervalMinutes.getAsInt() * 60000L;
    }

    int getIntervalMinutes() {
        return intervalMinutes.getAsInt();
    }

    int getMinIntervalMinutes() {
        return minIntervalMinutes.getAsInt();
    }

    /**
     * 读取并重置“因最小间隔尚未到达而推迟”的单次通知标志。
     * <p>
     * 在一轮等待期内仅第一次返回 {@code true}，直到备份完成或中止重置计时器为止。
     */
    public boolean consumeMinIntervalDeferralNotice() {
        return minIntervalDeferralLogged.compareAndSet(false, true);
    }

    /**
     * 在成功备份后重置计时器并持久化重置后的状态。
     */
    public void markBackupComplete() {
        lastBackupTime = System.currentTimeMillis();
        accumulatedOnlineMillis = 0;
        minIntervalDeferralLogged.set(false);
        saveState();
    }

    /**
     * 把一次被中止的尝试计入计时，避免刚失败就再次触发。
     * <p>
     * 中止后累积时间清零：下一次计划备份需要重新攒满 {@code intervalMinutes}，
     * 而不是在最小间隔一到就立刻重试，从而给管理员留出排查时间。
     */
    public void markAttemptFailed() {
        lastBackupTime = System.currentTimeMillis();
        accumulatedOnlineMillis = 0;
        minIntervalDeferralLogged.set(false);
        saveState();
        LOG.warn("Backup attempt aborted; the next scheduled backup waits for a full interval");
    }

    // --- 查询 ---

    /** 上次成功备份的系统时间戳（毫秒）；{@code 0} 表示没有任何记录。 */
    public long getLastBackupTime() {
        return lastBackupTime;
    }

    /** 累积的在线时间（整分钟，用于日志/状态显示）。 */
    public long getAccumulatedOnlineMinutes() {
        return accumulatedOnlineMillis / 60000;
    }

    // --- 持久化 ---

    /**
     * 将当前计时器状态持久化到磁盘。
     * 在每次成功备份和服务器关闭时调用。
     */
    public void saveState() {
        if (timerStatePath == null)
            return;
        try {
            Properties props = new Properties();
            props.setProperty("accruedMs", Long.toString(accumulatedOnlineMillis));
            props.setProperty("lastBackupMs", Long.toString(lastBackupTime));
            try (OutputStream out = Files.newOutputStream(timerStatePath)) {
                props.store(out, "foldbackup timer state");
            }
        } catch (IOException e) {
            LOG.warn("Failed to save timer state", e);
        }
    }

    /**
     * 恢复先前持久化的计时器状态。
     * 如果文件不存在或损坏，则保持初始的无记录状态（{@code lastBackupTime == 0}）。
     */
    private void loadState() {
        if (timerStatePath == null || !Files.exists(timerStatePath))
            return;
        try (InputStream in = Files.newInputStream(timerStatePath)) {
            Properties props = new Properties();
            props.load(in);
            accumulatedOnlineMillis = Long.parseLong(props.getProperty("accruedMs", "0"));
            lastBackupTime = Long.parseLong(props.getProperty("lastBackupMs", "0"));
            LOG.info("Restored timer state: {} min online accrued, last backup {}",
                    accumulatedOnlineMillis / 60000, lastBackupTime);
        } catch (IOException | NumberFormatException e) {
            LOG.warn("Failed to load timer state, starting fresh", e);
        }
    }
}
