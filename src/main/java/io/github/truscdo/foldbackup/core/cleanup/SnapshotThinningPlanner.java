package io.github.truscdo.foldbackup.core.cleanup;

import io.github.truscdo.foldbackup.core.backup.ThinningMode;
import io.github.truscdo.foldbackup.core.backup.ThinningPolicy;
import io.github.truscdo.foldbackup.core.store.MetadataIndex;
import io.github.truscdo.foldbackup.core.store.SnapshotHeader;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.function.Function;

/**
 * 阶段 1 快照主动抽稀规划器，支持 {@link ThinningMode#OFF}、{@link ThinningMode#POWER} 与 {@link ThinningMode#GFS}。
 * <p>
 * 保护规则：
 * <ul>
 *   <li>所有带 {@code PIN}（{@code pinned}）标记的快照豁免抽稀；</li>
 *   <li>刚提交的新快照（若指定 {@code protectedNewEpoch}）豁免抽稀；</li>
 *   <li>最新 {@code max(1, keepRecentSnapshots)} 条快照豁免抽稀；</li>
 *   <li>{@code POWER} 模式下额外保护最旧 1 条历史锚点快照。</li>
 * </ul>
 */
public final class SnapshotThinningPlanner {

    /** 离散两跳跨度校准系数 κ：修正 t_next - t_prev 横跨左右两段间距导致的实测留存偏多问题。 */
    static final double POWER_SPAN_CALIBRATION = 1.45;

    private SnapshotThinningPlanner() {}

    /** 用于抽稀规划的轻量不可变快照条目。 */
    public record SnapshotEntry(long epochSeconds, String snapshotId, boolean pinned) {}

    public static List<Long> selectEvictions(
            MetadataIndex index, ThinningPolicy policy, Long protectedNewEpoch, ZoneId zoneId) {
        Objects.requireNonNull(index, "index");
        List<SnapshotHeader> headers = index.getSnapshotHeaders();
        List<SnapshotEntry> entries = new ArrayList<>(headers.size());
        for (SnapshotHeader h : headers) {
            entries.add(new SnapshotEntry(h.epochSeconds(), h.snapshotId(), h.pinned()));
        }
        return selectEvictions(entries, policy, protectedNewEpoch, zoneId);
    }

    public static List<Long> selectEvictionsFromManifests(
            List<SnapshotManifest> snapshots, ThinningPolicy policy, Long protectedNewEpoch, ZoneId zoneId) {
        Objects.requireNonNull(snapshots, "snapshots");
        List<SnapshotEntry> entries = new ArrayList<>(snapshots.size());
        for (SnapshotManifest m : snapshots) {
            entries.add(new SnapshotEntry(m.getEpochSeconds(), m.getSnapshotId(), m.isPinned()));
        }
        return selectEvictions(entries, policy, protectedNewEpoch, zoneId);
    }

    /**
     * 按主动抽稀策略计算阶段 1 待淘汰快照的 {@code epochSeconds} 列表（按从旧到新排序）。
     */
    public static List<Long> selectEvictions(
            Collection<SnapshotEntry> entries, ThinningPolicy policy, Long protectedNewEpoch, ZoneId zoneId) {
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(zoneId, "zoneId");
        if (!policy.isActive() || entries.isEmpty()) {
            return List.of();
        }

        SnapshotEntry[] sorted = entries.toArray(new SnapshotEntry[0]);
        Arrays.sort(sorted, Comparator.comparingLong(SnapshotEntry::epochSeconds));
        for (int i = 1; i < sorted.length; i++) {
            if (sorted[i - 1].epochSeconds() == sorted[i].epochSeconds()) {
                throw new IllegalArgumentException("Duplicate snapshot epoch: " + sorted[i].epochSeconds());
            }
        }

        int n = sorted.length;
        boolean[] protectedFlags = new boolean[n];
        int keepRecent = Math.max(1, policy.getKeepRecentSnapshots());
        int recentStart = Math.max(0, n - keepRecent);
        for (int i = 0; i < n; i++) {
            protectedFlags[i] = i >= recentStart
                    || sorted[i].pinned()
                    || (protectedNewEpoch != null && sorted[i].epochSeconds() == protectedNewEpoch);
        }

        return switch (policy.getMode()) {
            case OFF -> List.of();
            case POWER -> selectPowerEvictions(sorted, protectedFlags, policy);
            case GFS -> selectGfsEvictions(sorted, protectedFlags, policy, zoneId);
        };
    }

    // ──────────────────────────────────────────────
    // POWER（平滑平台 + 幂律衰减 Min-Gap Eviction）
    // ──────────────────────────────────────────────

    private record PowerCandidate(int idx, int version, double ratio, long epochSeconds) {}

    private record PowerParams(
            double baseIntervalSeconds, double plateauSeconds,
            double decayPower, double sharpnessQ, long maxGapSeconds) {}

    private static List<Long> selectPowerEvictions(
            SnapshotEntry[] sorted, boolean[] protectedFlags, ThinningPolicy policy) {
        int n = sorted.length;
        if (n <= 2) {
            return List.of();
        }
        // POWER 额外保护最旧 1 条历史锚点快照
        protectedFlags[0] = true;

        long tNow = sorted[n - 1].epochSeconds();
        PowerParams params = new PowerParams(
                policy.getPowerBaseIntervalSeconds(),
                policy.getPowerPlateauSeconds(),
                policy.getPowerP(),
                policy.getPowerQ(),
                policy.getPowerMaxGapSeconds());

        boolean[] alive = new boolean[n];
        Arrays.fill(alive, true);
        int[] prev = new int[n];
        int[] next = new int[n];
        int[] version = new int[n];
        for (int i = 0; i < n; i++) {
            prev[i] = i - 1;
            next[i] = (i + 1 < n) ? i + 1 : -1;
        }

        PriorityQueue<PowerCandidate> queue = new PriorityQueue<>(
                Comparator.comparingDouble(PowerCandidate::ratio)
                        .thenComparingLong(PowerCandidate::epochSeconds));

        for (int i = 0; i < n; i++) {
            if (!protectedFlags[i]) {
                double ratio = evaluatePowerRatio(i, tNow, sorted, prev, next, params);
                if (!Double.isNaN(ratio)) {
                    queue.add(new PowerCandidate(i, version[i], ratio, sorted[i].epochSeconds()));
                }
            }
        }

        while (!queue.isEmpty()) {
            PowerCandidate candidate = queue.poll();
            int i = candidate.idx();
            if (!alive[i] || candidate.version() != version[i]) {
                continue;
            }
            alive[i] = false;
            int p = prev[i];
            int q = next[i];
            if (p >= 0) next[p] = q;
            if (q >= 0) prev[q] = p;

            refreshPowerNeighbor(p, tNow, sorted, protectedFlags, alive, prev, next, version, params, queue);
            refreshPowerNeighbor(q, tNow, sorted, protectedFlags, alive, prev, next, version, params, queue);
        }

        List<Long> evictions = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (!alive[i]) {
                evictions.add(sorted[i].epochSeconds());
            }
        }
        return evictions;
    }

    private static void refreshPowerNeighbor(
            int idx, long tNow, SnapshotEntry[] sorted, boolean[] protectedFlags, boolean[] alive,
            int[] prev, int[] next, int[] version, PowerParams params,
            PriorityQueue<PowerCandidate> queue) {
        if (idx < 0 || !alive[idx] || protectedFlags[idx]) {
            return;
        }
        version[idx]++;
        double ratio = evaluatePowerRatio(idx, tNow, sorted, prev, next, params);
        if (!Double.isNaN(ratio)) {
            queue.add(new PowerCandidate(idx, version[idx], ratio, sorted[idx].epochSeconds()));
        }
    }

    /**
     * 基于平滑平台 + 幂律衰减公式计算节点拥挤度比值:
     * {@code G(a) = kappa * (86400 / R0) * (1 + (a / D0)^q)^(p / q)}。
     * <p>
     * 使用分段 {@code log1p/exp} 防止大跨度 {@code age} 或较大 {@code q} 时出现幂运算溢出；
     * 若 {@code allowedGap <= 0} 或 {@code ratio > 1.0} 则返回 {@code Double.NaN}（不可淘汰）。
     */
    private static double evaluatePowerRatio(
            int idx, long tNow, SnapshotEntry[] sorted, int[] prev, int[] next, PowerParams params) {
        int pIdx = prev[idx];
        int qIdx = next[idx];
        if (pIdx < 0 || qIdx < 0) {
            return Double.NaN;
        }
        if (sorted[idx].epochSeconds() >= tNow) {
            return Double.NaN;
        }
        double ageSeconds = (double) tNow - (double) sorted[idx].epochSeconds();

        double x = ageSeconds / params.plateauSeconds();
        double factor;
        if (x <= 1.0) {
            factor = Math.exp((params.decayPower() / params.sharpnessQ())
                    * Math.log1p(Math.pow(x, params.sharpnessQ())));
        } else {
            factor = Math.pow(x, params.decayPower())
                    * Math.exp((params.decayPower() / params.sharpnessQ())
                    * Math.log1p(Math.pow(x, -params.sharpnessQ())));
        }

        double allowedGapSeconds = POWER_SPAN_CALIBRATION * params.baseIntervalSeconds() * factor;
        if (params.maxGapSeconds() > 0L) {
            allowedGapSeconds = Math.min(allowedGapSeconds, (double) params.maxGapSeconds());
        }
        if (!(allowedGapSeconds > 0.0) || Double.isNaN(allowedGapSeconds)) {
            return Double.NaN;
        }

        double spanSeconds = (double) sorted[qIdx].epochSeconds() - (double) sorted[pIdx].epochSeconds();
        if (spanSeconds > allowedGapSeconds) {
            return Double.NaN;
        }
        double ratio = spanSeconds / allowedGapSeconds;
        return Math.min(1.0, ratio);
    }

    // ──────────────────────────────────────────────
    // GFS（固定周期非空桶计数）
    // ──────────────────────────────────────────────

    private static final class BucketState {
        final int newestIdx;
        boolean hasProtected;

        BucketState(int newestIdx, boolean hasProtected) {
            this.newestIdx = newestIdx;
            this.hasProtected = hasProtected;
        }
    }

    private static List<Long> selectGfsEvictions(
            SnapshotEntry[] sorted, boolean[] protectedFlags, ThinningPolicy policy, ZoneId zoneId) {
        int n = sorted.length;
        boolean[] keep = protectedFlags.clone();
        ZonedDateTime[] times = new ZonedDateTime[n];
        for (int i = 0; i < n; i++) {
            times[i] = Instant.ofEpochSecond(sorted[i].epochSeconds()).atZone(zoneId);
        }

        applyGfsBucketTier(policy.getGfsHourly(), keep, protectedFlags, times,
                zdt -> zdt.truncatedTo(ChronoUnit.HOURS));
        applyGfsBucketTier(policy.getGfsDaily(), keep, protectedFlags, times,
                ZonedDateTime::toLocalDate);
        applyGfsBucketTier(policy.getGfsWeekly(), keep, protectedFlags, times,
                zdt -> zdt.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)));
        applyGfsBucketTier(policy.getGfsMonthly(), keep, protectedFlags, times,
                YearMonth::from);

        List<Long> evictions = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (!keep[i]) {
                evictions.add(sorted[i].epochSeconds());
            }
        }
        return evictions;
    }

    private static void applyGfsBucketTier(
            int quota, boolean[] keep, boolean[] protectedFlags,
            ZonedDateTime[] times, Function<ZonedDateTime, Object> bucketKeyFn) {
        if (quota <= 0) {
            return;
        }
        Map<Object, BucketState> buckets = new LinkedHashMap<>();
        for (int i = times.length - 1; i >= 0; i--) {
            Object key = bucketKeyFn.apply(times[i]);
            BucketState state = buckets.get(key);
            if (state == null) {
                if (buckets.size() >= quota) {
                    continue;
                }
                buckets.put(key, new BucketState(i, protectedFlags[i]));
            } else if (protectedFlags[i]) {
                state.hasProtected = true;
            }
        }
        for (BucketState state : buckets.values()) {
            if (!state.hasProtected) {
                keep[state.newestIdx] = true;
            }
        }
    }
}
