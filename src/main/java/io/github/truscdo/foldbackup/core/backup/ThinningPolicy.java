package io.github.truscdo.foldbackup.core.backup;

import java.util.Objects;

/**
 * 阶段 1 快照主动抽稀配置。
 * <p>
 * 支持 {@link ThinningMode#OFF}、{@link ThinningMode#POWER} 与 {@link ThinningMode#GFS}。
 * 默认模式为 {@link ThinningMode#OFF}，与历史默认行为保持一致。
 */
public final class ThinningPolicy {
    public static final int DEFAULT_KEEP_RECENT_SNAPSHOTS = 64;

    public static final int DEFAULT_POWER_AUTO_INTERVAL_MINUTES = 30;
    public static final int MIN_POWER_AUTO_INTERVAL_MINUTES = 1;
    public static final int MAX_POWER_AUTO_INTERVAL_MINUTES = 10080;

    public static final double DEFAULT_POWER_R0 = 0.0;
    public static final double MIN_POWER_R0 = 0.1;
    public static final double MAX_POWER_R0 = 1440.0;

    public static final double DEFAULT_POWER_D0 = 2.0;
    public static final double MIN_POWER_D0 = 0.01;
    public static final double MAX_POWER_D0 = 365.0;

    public static final double DEFAULT_POWER_P = 1.5;
    public static final double MIN_POWER_P = 1.05;
    public static final double MAX_POWER_P = 3.0;

    public static final double DEFAULT_POWER_Q = 4.0;
    public static final double MIN_POWER_Q = 1.0;
    public static final double MAX_POWER_Q = 12.0;

    public static final long DEFAULT_POWER_MAX_GAP_DAYS = 30L;

    public static final int DEFAULT_GFS_HOURLY = 72;
    public static final int DEFAULT_GFS_DAILY = 14;
    public static final int DEFAULT_GFS_WEEKLY = 8;
    public static final int DEFAULT_GFS_MONTHLY = 12;

    private ThinningMode mode = ThinningMode.OFF;
    private int keepRecentSnapshots = DEFAULT_KEEP_RECENT_SNAPSHOTS;
    private int powerAutoIntervalMinutes = DEFAULT_POWER_AUTO_INTERVAL_MINUTES;
    private double powerR0 = DEFAULT_POWER_R0;
    private double powerD0 = DEFAULT_POWER_D0;
    private double powerP = DEFAULT_POWER_P;
    private double powerQ = DEFAULT_POWER_Q;
    private long powerMaxGapDays = DEFAULT_POWER_MAX_GAP_DAYS;
    private int gfsHourly = DEFAULT_GFS_HOURLY;
    private int gfsDaily = DEFAULT_GFS_DAILY;
    private int gfsWeekly = DEFAULT_GFS_WEEKLY;
    private int gfsMonthly = DEFAULT_GFS_MONTHLY;

    public ThinningPolicy copy() {
        return new ThinningPolicy()
                .setMode(mode)
                .setKeepRecentSnapshots(keepRecentSnapshots)
                .setPowerAutoIntervalMinutes(powerAutoIntervalMinutes)
                .setPowerR0(powerR0)
                .setPowerD0(powerD0)
                .setPowerP(powerP)
                .setPowerQ(powerQ)
                .setPowerMaxGapDays(powerMaxGapDays)
                .setGfsHourly(gfsHourly)
                .setGfsDaily(gfsDaily)
                .setGfsWeekly(gfsWeekly)
                .setGfsMonthly(gfsMonthly);
    }

    public ThinningPolicy setMode(ThinningMode value) {
        mode = Objects.requireNonNull(value, "Thinning mode must not be null");
        return this;
    }

    public ThinningPolicy setKeepRecentSnapshots(int value) {
        keepRecentSnapshots = nonnegative(value, "keepRecentSnapshots");
        return this;
    }

    /** 设置当 {@code powerR0 == 0} 时用于自动换算平台目标密度的基准备份间隔（分钟）。 */
    public ThinningPolicy setPowerAutoIntervalMinutes(int value) {
        if (value < MIN_POWER_AUTO_INTERVAL_MINUTES || value > MAX_POWER_AUTO_INTERVAL_MINUTES) {
            throw new IllegalArgumentException(
                    "powerAutoIntervalMinutes must be in [" + MIN_POWER_AUTO_INTERVAL_MINUTES
                            + ", " + MAX_POWER_AUTO_INTERVAL_MINUTES + "]: " + value);
        }
        powerAutoIntervalMinutes = value;
        return this;
    }

    /** 设置近端平台目标密度（份/天）；{@code 0.0} 表示跟随 {@code powerAutoIntervalMinutes} 自动计算。 */
    public ThinningPolicy setPowerR0(double value) {
        powerR0 = requireAutoOrPositiveRange(value, MIN_POWER_R0, MAX_POWER_R0, "powerR0");
        return this;
    }

    /** 设置平台拐点天数。 */
    public ThinningPolicy setPowerD0(double value) {
        powerD0 = requireFiniteInRange(value, MIN_POWER_D0, MAX_POWER_D0, "powerD0");
        return this;
    }

    public ThinningPolicy setPowerP(double value) {
        powerP = requireFiniteInRange(value, MIN_POWER_P, MAX_POWER_P, "powerP");
        return this;
    }

    public ThinningPolicy setPowerQ(double value) {
        powerQ = requireFiniteInRange(value, MIN_POWER_Q, MAX_POWER_Q, "powerQ");
        return this;
    }

    public ThinningPolicy setPowerMaxGapDays(long value) {
        if (value < 0) {
            throw new IllegalArgumentException("powerMaxGapDays must be nonnegative: " + value);
        }
        Math.multiplyExact(value, 86400L);
        powerMaxGapDays = value;
        return this;
    }

    public ThinningPolicy setGfsHourly(int value) {
        gfsHourly = nonnegative(value, "gfsHourly");
        return this;
    }

    public ThinningPolicy setGfsDaily(int value) {
        gfsDaily = nonnegative(value, "gfsDaily");
        return this;
    }

    public ThinningPolicy setGfsWeekly(int value) {
        gfsWeekly = nonnegative(value, "gfsWeekly");
        return this;
    }

    public ThinningPolicy setGfsMonthly(int value) {
        gfsMonthly = nonnegative(value, "gfsMonthly");
        return this;
    }

    public ThinningMode getMode() {
        return mode;
    }

    public int getKeepRecentSnapshots() {
        return keepRecentSnapshots;
    }

    public int getPowerAutoIntervalMinutes() {
        return powerAutoIntervalMinutes;
    }

    public double getPowerR0() {
        return powerR0;
    }

    public double getPowerD0() {
        return powerD0;
    }

    public double getPowerP() {
        return powerP;
    }

    public double getPowerQ() {
        return powerQ;
    }

    public long getPowerMaxGapDays() {
        return powerMaxGapDays;
    }

    /** 解析生效的近端平台目标密度（份/天）。 */
    public double resolvePowerR0() {
        return powerR0 > 0.0 ? powerR0 : 1440.0 / powerAutoIntervalMinutes;
    }

    /** 解析生效的基准备份间隔秒数（{@code 86400 / r0}）。 */
    public double getPowerBaseIntervalSeconds() {
        return powerR0 > 0.0 ? 86400.0 / powerR0 : 60.0 * powerAutoIntervalMinutes;
    }

    /** 解析生效的平台拐点秒数（{@code d0 * 86400}）。 */
    public double getPowerPlateauSeconds() {
        return powerD0 * 86400.0;
    }

    public long getPowerMaxGapSeconds() {
        return Math.multiplyExact(powerMaxGapDays, 86400L);
    }

    public int getGfsHourly() {
        return gfsHourly;
    }

    public int getGfsDaily() {
        return gfsDaily;
    }

    public int getGfsWeekly() {
        return gfsWeekly;
    }

    public int getGfsMonthly() {
        return gfsMonthly;
    }

    public boolean isActive() {
        return mode != ThinningMode.OFF;
    }

    private static int nonnegative(int value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must be nonnegative: " + value);
        }
        return value;
    }

    private static double requireAutoOrPositiveRange(
            double value, double minPositive, double max, String name) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(name + " must be finite: " + value);
        }
        if (value == 0.0) {
            return 0.0;
        }
        if (value < minPositive || value > max) {
            throw new IllegalArgumentException(
                    name + " must be 0 or in [" + minPositive + ", " + max + "]: " + value);
        }
        return value;
    }

    private static double requireFiniteInRange(double value, double min, double max, String name) {
        if (!Double.isFinite(value) || value < min || value > max) {
            throw new IllegalArgumentException(name + " must be in [" + min + ", " + max + "]: " + value);
        }
        return value;
    }
}
