package io.github.truscdo.foldbackup.mod.config;

import io.github.truscdo.foldbackup.core.backup.BackupFilter;
import io.github.truscdo.foldbackup.core.backup.RetentionPolicy;
import io.github.truscdo.foldbackup.core.backup.ThinningMode;
import io.github.truscdo.foldbackup.core.backup.ThinningPolicy;
import io.github.truscdo.foldbackup.mod.i18n.FoldBackupLanguages;
import net.neoforged.fml.ModContainer;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.nio.file.Path;
import java.util.List;

/**
 * FoldBackup 的 NeoForge 配置。
 * <p>
 * 使用 NeoForge 的配置系统（TOML）。
 */
public class FoldBackupConfig {

        // --- 通用 ---
        private final ModConfigSpec.BooleanValue enabled;
        private final ModConfigSpec.ConfigValue<String> backupPath;
        private final ModConfigSpec.IntValue compressionLevel;
        private final ModConfigSpec.ConfigValue<List<? extends String>> excludePatterns;

        // --- 调度 ---
        private final ModConfigSpec.IntValue intervalMinutes;
        private final ModConfigSpec.IntValue minIntervalMinutes;
        private final ModConfigSpec.IntValue savePauseStallSeconds;
        private final ModConfigSpec.BooleanValue backupOnStart;
        private final ModConfigSpec.BooleanValue backupOnStop;

        // --- Region processing ---
        private final ModConfigSpec.IntValue regionThreads;
        private final ModConfigSpec.IntValue regionMemoryLimitMB;

        // --- 日志 ---
        private final ModConfigSpec.IntValue progressLogIntervalSeconds;

        // --- 保留策略 ---
        private final ModConfigSpec.BooleanValue retentionEnabled;
        private final ModConfigSpec.IntValue maxSizeGB;
        private final ModConfigSpec.IntValue minFreeSpaceGB;
        private final ModConfigSpec.IntValue maxAgeDays;
        private final ModConfigSpec.EnumValue<ThinningMode> thinningMode;
        private final ModConfigSpec.IntValue keepRecentSnapshots;
        private final ModConfigSpec.DoubleValue powerR0;
        private final ModConfigSpec.DoubleValue powerD0;
        private final ModConfigSpec.DoubleValue powerP;
        private final ModConfigSpec.DoubleValue powerQ;
        private final ModConfigSpec.IntValue powerMaxGapDays;
        private final ModConfigSpec.IntValue gfsHourly;
        private final ModConfigSpec.IntValue gfsDaily;
        private final ModConfigSpec.IntValue gfsWeekly;
        private final ModConfigSpec.IntValue gfsMonthly;

        // --- Localization ---
        private final ModConfigSpec.ConfigValue<String> defaultLanguage;
        private final ModConfigSpec.BooleanValue autoDetectPlayerLanguage;

        private final ModConfigSpec spec;

        /**
         * 构建配置并向 NeoForge 注册（固定配置文件名为 {@code foldbackup-server.toml}）。
         */
        public FoldBackupConfig(ModContainer container) {
                this();
                ConfigCompat.registerConfig(container, spec);
        }

        /**
         * 仅构建配置规范而不注册（供单元测试对"写文件 → 读文件 → 校验"往返行为作断言或子类覆写）。
         */
        protected FoldBackupConfig() {
                ModConfigSpec.Builder builder = new ModConfigSpec.Builder();

                // General
                builder.comment("General settings").push("general");
                enabled = builder
                                .comment("Enable automatic backups (scheduled, on start, and on stop). "
                                                + "Manual /foldbackup backup commands still work when disabled.")
                                .define("enabled", true);
                backupPath = builder
                                .comment("Backup root (relative to game dir, or absolute). "
                                                + "A dedicated server uses it as the repository; singleplayer "
                                                + "creates one repository per world folder under it.")
                                .define("backupPath", "./foldbackups");
                compressionLevel = builder
                                .comment("Zstd compression level (1-22). 3=fast, 6=balanced, 10+=better but slower")
                                .defineInRange("compressionLevel", 6, 1, 22);
                // 必须用 defineListAllowEmpty：普通 define(key, List.of(...)) 的校验器是
                // defaultValue.getClass().isAssignableFrom(读入值的类)，而 List.of 返回
                // java.util.ImmutableCollections$ListN、TOML 数组解析为 java.util.ArrayList，
                // 于是每次加载/热重载都被判为 "Incorrect key ... was corrected"，配置被反复纠正重写。
                excludePatterns = builder
                                .comment("Backup exclusion rules: glob patterns matched against paths relative "
                                                + "to the world directory (using '/' separators, without a leading '/'; "
                                                + "absolute paths are not supported). A matching file is skipped; "
                                                + "a matching directory and its entire subtree are skipped (a trailing "
                                                + "'/' matches directories only, e.g. backups/). Supports "
                                                + "*, **, ?, [...], and {...} (e.g. **/session.lock, data/foo.dat). "
                                                + "Zero-byte files are always skipped before filtering. "
                                                + "An empty list disables exclusion entirely; entries that are not "
                                                + "non-blank strings are discarded on load.")
                                .defineListAllowEmpty(
                                                "excludePatterns",
                                                List.of("**/session.lock", "**/backups", "**/.backups", "**/*.wip",
                                                                "**/DistantHorizons.sqlite"),
                                                () -> "**/session.lock",
                                                o -> o instanceof String s && !s.isBlank());
                builder.pop();

                // Scheduling
                builder.comment("Backup scheduling").push("scheduling");
                intervalMinutes = builder
                                .comment("Backup interval (minutes of player online time)")
                                .defineInRange("intervalMinutes", 30, 1, 10080);
                minIntervalMinutes = builder
                                .comment("Minimum wall-clock interval between backups (minutes)")
                                .defineInRange("minIntervalMinutes", 10, 0, 10080);
                savePauseStallSeconds = builder
                                .comment("Abort a running backup and restore world auto-saving when the world scan "
                                                + "makes no progress for this many seconds. The pause only covers the "
                                                + "world scan; committing the snapshot happens after saving resumes. "
                                                + "0 disables the check.")
                                .defineInRange("savePauseStallSeconds", 300, 0, 86400);
                backupOnStart = builder
                                .comment("Run a backup when the server starts")
                                .define("backupOnStart", false);
                backupOnStop = builder
                                .comment("Run a backup when the server stops")
                                .define("backupOnStop", false);
                builder.pop();

                // Region processing
                builder.comment("Online backup region processing").push("performance");
                regionThreads = builder
                                .comment("Shared workers for streaming regions and files (0 = auto; about half of visible CPUs)")
                                .defineInRange("regionThreads", 0, 0, 256);
                regionMemoryLimitMB = builder
                                .comment("Streaming task memory budget in MB, including estimated native compression state (0 = auto)")
                                .defineInRange("regionMemoryLimitMB", 0, 0, 1024 * 1024);
                builder.pop();

                // Logging
                builder.comment("Progress logging settings").push("logging");
                progressLogIntervalSeconds = builder
                                .comment("Seconds between progress log messages (1=most verbose, 300=least)")
                                .defineInRange("progressLogIntervalSeconds", 3, 1, 300);
                builder.pop();

                // Retention
                builder.comment("Retention policy for automatic snapshot cleanup").push("retention");
                retentionEnabled = builder
                                .comment("Enable automatic cleanup (including active thinning and hard limits). "
                                                + "May delete all history, including manual backups.")
                                .define("enabled", true);
                maxSizeGB = builder
                                .comment("Repository capacity after cleanup, in GiB (1 GiB = 1024^3 bytes; 0 = unlimited)")
                                .defineInRange("maxSizeGB", 50, 0, 10000);
                minFreeSpaceGB = builder
                                .comment("Minimum filesystem free space target in GiB (1024^3 bytes; 0 = disabled). "
                                                + "This does not reserve space for the next backup.")
                                .defineInRange("minFreeSpaceGB", 5, 0, 10000);
                maxAgeDays = builder
                                .comment("Maximum age in days of 86400 seconds (0 = unlimited). "
                                                + "Capacity limits may delete younger snapshots. All hard limits zero disables age/capacity fallback deletion.")
                                .defineInRange("maxAgeDays", 0, 0, 36500);

                builder.comment("Active snapshot thinning executed on every snapshot commit").push("thinning");
                thinningMode = builder
                                .comment("Active thinning mode: OFF (hard-limit fallback only), "
                                                + "POWER (smooth-plateau power-law min-gap eviction), or GFS (fixed-period bucketing)")
                                .defineEnum("mode", ThinningMode.OFF);
                keepRecentSnapshots = builder
                                .comment("Shared by POWER and GFS: protect the newest N snapshots from Phase 1 active thinning "
                                                + "(0 = only exempt the newly committed latest snapshot)")
                                .defineInRange("keepRecentSnapshots", ThinningPolicy.DEFAULT_KEEP_RECENT_SNAPSHOTS, 0, 100000);

                builder.comment("Smooth-plateau power-law min-gap eviction settings (used when thinning.mode = POWER)")
                                .push("power");
                powerR0 = builder
                                .comment("Near-term plateau target density in snapshots/day (0.0 = auto: 1440 / scheduling.intervalMinutes)")
                                .defineInRange("r0", ThinningPolicy.DEFAULT_POWER_R0, 0.0, ThinningPolicy.MAX_POWER_R0);
                powerD0 = builder
                                .comment("Plateau knee age in days (0.01-365.0; keeps snapshots near-intact within ~d0 days before decaying)")
                                .defineInRange("d0", ThinningPolicy.DEFAULT_POWER_D0,
                                                ThinningPolicy.MIN_POWER_D0, ThinningPolicy.MAX_POWER_D0);
                powerP = builder
                                .comment("Far-term power-law decay exponent p (1.05-3.00; recommended 1.25/1.35/1.5/1.65)")
                                .defineInRange("p", ThinningPolicy.DEFAULT_POWER_P,
                                                ThinningPolicy.MIN_POWER_P, ThinningPolicy.MAX_POWER_P);
                powerQ = builder
                                .comment("Knee transition sharpness q (1.0-12.0; recommended 2.0/3.0/4.0/6.0)")
                                .defineInRange("q", ThinningPolicy.DEFAULT_POWER_Q,
                                                ThinningPolicy.MIN_POWER_Q, ThinningPolicy.MAX_POWER_Q);
                powerMaxGapDays = builder
                                .comment("Maximum allowed gap cap for old snapshots in days (0 = uncapped)")
                                .defineInRange("maxGapDays", (int) ThinningPolicy.DEFAULT_POWER_MAX_GAP_DAYS, 0, 36500);
                builder.pop();

                builder.comment("Fixed-period bucketing settings (used when thinning.mode = GFS)").push("gfs");
                gfsHourly = builder
                                .comment("Number of non-empty natural-hour buckets to retain (0 = disable tier)")
                                .defineInRange("hourly", ThinningPolicy.DEFAULT_GFS_HOURLY, 0, 10000);
                gfsDaily = builder
                                .comment("Number of non-empty natural-day buckets to retain (0 = disable tier)")
                                .defineInRange("daily", ThinningPolicy.DEFAULT_GFS_DAILY, 0, 10000);
                gfsWeekly = builder
                                .comment("Number of non-empty natural-week (Monday-start) buckets to retain (0 = disable tier)")
                                .defineInRange("weekly", ThinningPolicy.DEFAULT_GFS_WEEKLY, 0, 10000);
                gfsMonthly = builder
                                .comment("Number of non-empty natural-month buckets to retain (0 = disable tier)")
                                .defineInRange("monthly", ThinningPolicy.DEFAULT_GFS_MONTHLY, 0, 10000);
                builder.pop();

                builder.pop();
                builder.pop();

                // Localization
                builder.comment("Localization settings").push("localization");
                defaultLanguage = builder
                                .comment("Default language used when player language detection is disabled or unsupported.")
                                .define("defaultLanguage", "en_us", FoldBackupLanguages::isSupportedLanguage);
                autoDetectPlayerLanguage = builder
                                .comment("Use each player's reported language when it is supported.")
                                .define("autoDetectPlayerLanguage", true);
                builder.pop();

                spec = builder.build();
        }

        // --- 获取器 ---

        public boolean isEnabled() {
                return enabled.get();
        }

        /** 全局备份目录：所有游戏存档的备份上级目录。 */
        public Path getBackupRoot() {
                return Path.of(backupPath.get());
        }

        public int getCompressionLevel() {
                return compressionLevel.get();
        }

        /** 当前排除规则（不可变副本；空列表表示不过滤任何内容）。 */
        public List<String> getExcludePatterns() {
                return List.copyOf(excludePatterns.get());
        }

        /**
         * 从当前配置值构建备份目标过滤规则。
         */
        public BackupFilter buildBackupFilter() {
                return new BackupFilter(getExcludePatterns());
        }

        public int getIntervalMinutes() {
                return intervalMinutes.get();
        }

        public int getMinIntervalMinutes() {
                return minIntervalMinutes.get();
        }

        /** 世界扫描无进展多少秒后中止备份并恢复保存；0 表示不检查。 */
        public int getSavePauseStallSeconds() {
                return savePauseStallSeconds.get();
        }

        public boolean isBackupOnStart() {
                return backupOnStart.get();
        }

        public boolean isBackupOnStop() {
                return backupOnStop.get();
        }

        public int getRegionThreads() {
                return regionThreads.get();
        }

        public int getRegionMemoryLimitMB() {
                return regionMemoryLimitMB.get();
        }

        public int getProgressLogIntervalSeconds() {
                return progressLogIntervalSeconds.get();
        }

        public boolean isRetentionEnabled() {
                return retentionEnabled.get();
        }

        public int getMaxSizeGB() {
                return maxSizeGB.get();
        }

        public int getMinFreeSpaceGB() {
                return minFreeSpaceGB.get();
        }

        public int getMaxAgeDays() {
                return maxAgeDays.get();
        }

        public ThinningMode getThinningMode() {
                return thinningMode.get();
        }

        public int getKeepRecentSnapshots() {
                return keepRecentSnapshots.get();
        }

        public double getPowerR0() {
                return powerR0.get();
        }

        public double getPowerD0() {
                return powerD0.get();
        }

        public double getPowerP() {
                return powerP.get();
        }

        public double getPowerQ() {
                return powerQ.get();
        }

        public int getPowerMaxGapDays() {
                return powerMaxGapDays.get();
        }

        public int getGfsHourly() {
                return gfsHourly.get();
        }

        public int getGfsDaily() {
                return gfsDaily.get();
        }

        public int getGfsWeekly() {
                return gfsWeekly.get();
        }

        public int getGfsMonthly() {
                return gfsMonthly.get();
        }

        public String getDefaultLanguage() {
                String language = FoldBackupLanguages.normalizeSupportedLanguage(defaultLanguage.get());
                return language == null ? "en_us" : language;
        }

        public boolean isAutoDetectPlayerLanguage() {
                return autoDetectPlayerLanguage.get();
        }

        public ModConfigSpec getSpec() {
                return spec;
        }

        /**
         * 从当前配置值构建阶段 1 主动抽稀策略。
         */
        public ThinningPolicy buildThinningPolicy() {
                int effectiveInterval = Math.clamp(getIntervalMinutes(),
                                ThinningPolicy.MIN_POWER_AUTO_INTERVAL_MINUTES,
                                ThinningPolicy.MAX_POWER_AUTO_INTERVAL_MINUTES);
                return new ThinningPolicy()
                                .setMode(getThinningMode())
                                .setKeepRecentSnapshots(getKeepRecentSnapshots())
                                .setPowerAutoIntervalMinutes(effectiveInterval)
                                .setPowerR0(clampAutoOrPositiveFloor(getPowerR0(), ThinningPolicy.MIN_POWER_R0))
                                .setPowerD0(getPowerD0())
                                .setPowerP(getPowerP())
                                .setPowerQ(getPowerQ())
                                .setPowerMaxGapDays(getPowerMaxGapDays())
                                .setGfsHourly(getGfsHourly())
                                .setGfsDaily(getGfsDaily())
                                .setGfsWeekly(getGfsWeekly())
                                .setGfsMonthly(getGfsMonthly());
        }

        private static double clampAutoOrPositiveFloor(double value, double minPositive) {
                return value > 0.0 && value < minPositive ? minPositive : value;
        }

        /**
         * 从当前配置值构建 RetentionPolicy。
         */
        public RetentionPolicy buildRetentionPolicy() {
                return new RetentionPolicy()
                                .setEnabled(isRetentionEnabled())
                                .setMaxSizeBytes(getMaxSizeGB() * 1024L * 1024 * 1024)
                                .setMinFreeSpaceBytes(getMinFreeSpaceGB() * 1024L * 1024 * 1024)
                                .setMaxAgeDays(getMaxAgeDays())
                                .setThinningPolicy(buildThinningPolicy());
        }
}
