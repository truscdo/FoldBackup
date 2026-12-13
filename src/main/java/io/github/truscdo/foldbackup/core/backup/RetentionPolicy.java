package io.github.truscdo.foldbackup.core.backup;

import io.github.truscdo.foldbackup.core.cleanup.SnapshotCleanupPlanner;
import io.github.truscdo.foldbackup.core.store.MetadataIndex;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;

/**
 * 自动清理配置：阶段 1 主动抽稀（{@link ThinningPolicy}）与阶段 2 硬边界兜底（年龄/容量/剩余空间）。
 * 带有 {@link SnapshotManifest#PINNED_TAG} 标记的受保护快照豁免全部自动清理；
 * 普通标签不提供豁免。
 */
public final class RetentionPolicy {
    private boolean enabled = true;
    private long maxSizeBytes;
    private long minFreeSpaceBytes;
    private long maxAgeDays;
    private ThinningPolicy thinningPolicy = new ThinningPolicy();

    public RetentionPolicy setEnabled(boolean value) { enabled = value; return this; }
    public RetentionPolicy setMaxSizeBytes(long value) {
        maxSizeBytes = nonnegative(value); return this;
    }
    public RetentionPolicy setMinFreeSpaceBytes(long value) {
        minFreeSpaceBytes = nonnegative(value); return this;
    }
    public RetentionPolicy setMaxAgeDays(long value) {
        Math.multiplyExact(nonnegative(value), 86400L);
        maxAgeDays = value; return this;
    }
    public RetentionPolicy setThinningPolicy(ThinningPolicy value) {
        thinningPolicy = Objects.requireNonNull(value, "Thinning policy must not be null");
        return this;
    }
    public boolean isEnabled() { return enabled; }
    public long getMaxSizeBytes() { return maxSizeBytes; }
    public long getMinFreeSpaceBytes() { return minFreeSpaceBytes; }
    public long getMaxAgeDays() { return maxAgeDays; }
    public ThinningPolicy getThinningPolicy() { return thinningPolicy; }
    public boolean hasLimits() { return maxSizeBytes > 0 || minFreeSpaceBytes > 0 || maxAgeDays > 0; }
    public boolean isThinningActive() { return enabled && thinningPolicy.isActive(); }
    public boolean hasActiveRules() { return enabled && (hasLimits() || thinningPolicy.isActive()); }
    public long capacityDeficit(long bytes) { return maxSizeBytes == 0 ? 0 : Math.max(0, bytes - maxSizeBytes); }
    public long freeSpaceDeficit(long bytes) { return minFreeSpaceBytes == 0 ? 0 : Math.max(0, minFreeSpaceBytes - bytes); }

    public SnapshotCleanupPlanner.Plan plan(MetadataIndex index,
                                           long bytes, long freeBytes, long nowSeconds) {
        return plan(index, bytes, freeBytes, nowSeconds, null, ZoneId.systemDefault());
    }

    public SnapshotCleanupPlanner.Plan plan(MetadataIndex index,
                                           long bytes, long freeBytes, long nowSeconds,
                                           Long protectedNewEpoch, ZoneId zoneId) {
        return SnapshotCleanupPlanner.plan(index, bytes,
                enabled ? capacityDeficit(bytes) : 0,
                enabled ? freeSpaceDeficit(freeBytes) : 0,
                nowSeconds,
                enabled ? maxAgeDays : 0,
                enabled ? thinningPolicy : null,
                protectedNewEpoch,
                zoneId);
    }

    public SnapshotCleanupPlanner.Plan plan(List<SnapshotManifest> snapshots,
                                           long bytes, long freeBytes, long nowSeconds) {
        return plan(snapshots, bytes, freeBytes, nowSeconds, null, ZoneId.systemDefault());
    }

    public SnapshotCleanupPlanner.Plan plan(List<SnapshotManifest> snapshots,
                                           long bytes, long freeBytes, long nowSeconds,
                                           Long protectedNewEpoch, ZoneId zoneId) {
        return SnapshotCleanupPlanner.plan(snapshots, bytes,
                enabled ? capacityDeficit(bytes) : 0,
                enabled ? freeSpaceDeficit(freeBytes) : 0,
                nowSeconds,
                enabled ? maxAgeDays : 0,
                enabled ? thinningPolicy : null,
                protectedNewEpoch,
                zoneId);
    }

    private static long nonnegative(long value) {
        if (value < 0) throw new IllegalArgumentException("Retention limits must be nonnegative");
        return value;
    }
}
