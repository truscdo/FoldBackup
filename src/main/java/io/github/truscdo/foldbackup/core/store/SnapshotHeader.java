package io.github.truscdo.foldbackup.core.store;

import java.util.List;
import java.util.Objects;

/**
 * 不可变快照头视图，常驻热核索引供列表、补全、保留策略与信息查询零拷贝直读。
 */
public record SnapshotHeader(
        String snapshotId,
        long epochSeconds,
        String worldName,
        String minecraftVersion,
        boolean pinned,
        List<String> extraTags,
        Summary summary
) {
    /** 不可变快照统计摘要。 */
    public record Summary(
            int regionsTotal,
            int regionsChanged,
            int extraFilesTotal,
            int extraFilesChanged,
            long totalCompressedBytes,
            long totalUncompressedBytes,
            long newBlobBytes
    ) {
        public static final Summary EMPTY = new Summary(0, 0, 0, 0, 0L, 0L, 0L);

        public Summary {
            if (regionsTotal < 0 || regionsChanged < 0 || extraFilesTotal < 0 || extraFilesChanged < 0
                    || totalCompressedBytes < 0 || totalUncompressedBytes < 0 || newBlobBytes < 0) {
                throw new IllegalArgumentException("Snapshot summary must not contain negative counts or sizes");
            }
        }

        public static Summary from(SnapshotManifest.Summary s) {
            if (s == null) return EMPTY;
            return new Summary(
                    s.getRegionsTotal(),
                    s.getRegionsChanged(),
                    s.getExtraFilesTotal(),
                    s.getExtraFilesChanged(),
                    s.getTotalCompressedBytes(),
                    s.getTotalUncompressedBytes(),
                    s.getNewBlobBytes()
            );
        }

        public SnapshotManifest.Summary toMutableSummary() {
            SnapshotManifest.Summary s = new SnapshotManifest.Summary();
            s.setRegionsTotal(regionsTotal);
            s.setRegionsChanged(regionsChanged);
            s.setExtraFilesTotal(extraFilesTotal);
            s.setExtraFilesChanged(extraFilesChanged);
            s.setTotalCompressedBytes(totalCompressedBytes);
            s.setTotalUncompressedBytes(totalUncompressedBytes);
            s.setNewBlobBytes(newBlobBytes);
            return s;
        }
    }

    public SnapshotHeader {
        if (!SnapshotStore.isValidSnapshotId(snapshotId)) {
            throw new IllegalArgumentException("Invalid snapshotId: " + snapshotId);
        }
        worldName = worldName == null ? "" : worldName;
        minecraftVersion = (minecraftVersion == null || minecraftVersion.isEmpty()) ? null : minecraftVersion;
        if (extraTags == null) {
            extraTags = List.of();
        } else {
            if (extraTags.size() > 65535) {
                throw new IllegalArgumentException("extraTags exceeds 65535");
            }
            for (String tag : extraTags) {
                if (tag == null) throw new IllegalArgumentException("Snapshot tag must not be null");
                if (SnapshotManifest.PINNED_TAG.equals(tag)) {
                    throw new IllegalArgumentException("extraTags must not contain reserved pinned tag");
                }
            }
            extraTags = List.copyOf(extraTags);
        }
        summary = Objects.requireNonNull(summary, "summary");
    }

    public static SnapshotHeader fromManifest(SnapshotManifest manifest) {
        Objects.requireNonNull(manifest, "manifest");
        return new SnapshotHeader(
                manifest.getSnapshotId(),
                manifest.getEpochSeconds(),
                manifest.getWorldName(),
                manifest.getMinecraftVersion(),
                manifest.isPinned(),
                manifest.getExtraTags(),
                Summary.from(manifest.getSummary())
        );
    }

    public SnapshotHeader withPinned(boolean newPinned) {
        if (this.pinned == newPinned) return this;
        return new SnapshotHeader(snapshotId, epochSeconds, worldName, minecraftVersion, newPinned, extraTags, summary);
    }

    /** 构造仅包含头部与摘要的轻量 {@link SnapshotManifest}（不含条目）。 */
    public SnapshotManifest toHeaderOnlyManifest() {
        SnapshotManifest manifest = new SnapshotManifest(snapshotId, epochSeconds, worldName);
        manifest.setMinecraftVersion(minecraftVersion);
        manifest.setWorldVersion(0L);
        manifest.setPinned(pinned);
        manifest.setExtraTags(extraTags);
        manifest.setSummary(summary.toMutableSummary());
        return manifest;
    }
}
