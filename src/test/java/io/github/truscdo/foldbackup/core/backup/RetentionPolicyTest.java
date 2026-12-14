package io.github.truscdo.foldbackup.core.backup;

import io.github.truscdo.foldbackup.core.cleanup.SnapshotCleanupPlanner;
import io.github.truscdo.foldbackup.core.store.FileEntry;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import org.junit.jupiter.api.Test;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class RetentionPolicyTest {
    private SnapshotManifest snapshot(String id, long time, long size, String path) {
        SnapshotManifest sn = new SnapshotManifest(id, time, "world");
        sn.addExtraFile(new FileEntry(path, "hash", path, size, 999));
        sn.setExtraTags(List.of("manual"));
        return sn;
    }

    @Test void ageUsesNowAndStrictBoundaryEvenWhenSpaceIsSatisfied() {
        long now = 200000;
        var snapshots = List.of(snapshot("old", now - 86401, 10, "A"),
                snapshot("boundary", now - 86400, 10, "B"), snapshot("new", now - 1, 10, "C"));
        var plan = new RetentionPolicy().setMaxAgeDays(1).plan(snapshots, 30, 100, now);
        assertEquals(List.of(now - 86401), plan.snapshotEpochs());
        assertEquals(Set.of(SnapshotCleanupPlanner.Reason.AGE), plan.deletions().getFirst().reasons());
    }

    @Test void disabledAndZeroLimitsNeverDelete() {
        var snapshots = List.of(snapshot("old", 1, 10, "A"));
        assertTrue(new RetentionPolicy().plan(snapshots, 10, 0, 200000).deletions().isEmpty());
        assertTrue(new RetentionPolicy().setEnabled(false).setMaxAgeDays(1)
                .setMaxSizeBytes(1).setMinFreeSpaceBytes(100)
                .plan(snapshots, 10, 0, 200000).deletions().isEmpty());
    }

    @Test void spaceDeficitsUseMaximumAndCanDeleteManualSnapshotsWithinAgeLimit() {
        var snapshots = List.of(snapshot("a", 100, 10, "A"), snapshot("b", 101, 10, "B"),
                snapshot("c", 102, 10, "C"));
        var plan = new RetentionPolicy().setMaxAgeDays(1).setMaxSizeBytes(20).setMinFreeSpaceBytes(15)
                .plan(snapshots, 30, 0, 103);
        assertEquals(List.of(100L, 101L), plan.snapshotEpochs());
        assertEquals(Set.of(SnapshotCleanupPlanner.Reason.CAPACITY, SnapshotCleanupPlanner.Reason.FREE_SPACE),
                plan.deletions().getFirst().reasons());
        assertEquals(Set.of(SnapshotCleanupPlanner.Reason.FREE_SPACE), plan.deletions().get(1).reasons());
        assertTrue(plan.targetSatisfied());
    }

    @Test void completesAgeDeletionsThenContinuesForCapacity() {
        var snapshots = List.of(snapshot("a", 1, 20, "A"), snapshot("b", 2, 20, "A"),
                snapshot("c", 200000, 20, "A"), snapshot("d", 200001, 10, "B"));
        var plan = new RetentionPolicy().setMaxAgeDays(1).setMaxSizeBytes(10)
                .plan(snapshots, 30, 100, 200002);
        assertEquals(List.of(1L, 2L, 200000L), plan.snapshotEpochs());
        assertEquals(List.of(0L, 0L, 20L), plan.deletions().stream()
                .map(SnapshotCleanupPlanner.Deletion::reclaimedBytes).toList());
    }

    @Test void ageContinuesAfterCapacityHasBeenSatisfied() {
        var plan = new RetentionPolicy().setMaxAgeDays(1).setMaxSizeBytes(20)
                .plan(List.of(snapshot("a", 1, 10, "A"), snapshot("b", 2, 10, "B")),
                        20, 100, 200000);
        assertEquals(List.of(1L, 2L), plan.snapshotEpochs());
    }

    @Test void rejectsNegativeAndOverflowingLimits() {
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy().setMaxSizeBytes(-1));
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy().setMinFreeSpaceBytes(-1));
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy().setMaxAgeDays(-1));
        assertThrows(ArithmeticException.class, () -> new RetentionPolicy().setMaxAgeDays(Long.MAX_VALUE));
        assertThrows(ArithmeticException.class, () -> SnapshotCleanupPlanner.plan(
                List.of(snapshot("a", 1, Long.MAX_VALUE, "A"), snapshot("b", 2, 1, "B")),
                Long.MAX_VALUE, 1));
    }

    @Test void pinnedSnapshotsAreExemptFromAgeCapacityAndFreeSpaceCleanup() {
        long now = 200_000;
        var pinnedOld = snapshot("pinned-old", 1, 100, "A");
        pinnedOld.setPinned(true);
        var unpinnedOld = snapshot("unpinned-old", 2, 50, "B");
        var unpinnedNew = snapshot("unpinned-new", now - 10, 50, "C");

        var partialPlan = new RetentionPolicy()
                .setMaxAgeDays(1)
                .setMaxSizeBytes(150)
                .setMinFreeSpaceBytes(100)
                .plan(List.of(pinnedOld, unpinnedOld, unpinnedNew), 200, 50, now);

        assertEquals(List.of(2L), partialPlan.snapshotEpochs());
        assertFalse(partialPlan.snapshotEpochs().contains(1L));
        assertTrue(partialPlan.targetSatisfied());

        var unsatisfiedPlan = new RetentionPolicy()
                .setMaxAgeDays(1)
                .setMaxSizeBytes(50)
                .setMinFreeSpaceBytes(200)
                .plan(List.of(pinnedOld, unpinnedOld, unpinnedNew), 200, 50, now);

        assertEquals(List.of(2L, now - 10), unsatisfiedPlan.snapshotEpochs());
        assertFalse(unsatisfiedPlan.snapshotEpochs().contains(1L));
        assertFalse(unsatisfiedPlan.targetSatisfied());
    }

    @Test void disabledRetentionDisablesActiveThinningToo() {
        var snapshots = List.of(
                snapshot("a", 0L, 10, "A"),
                snapshot("b", 100L, 10, "B"),
                snapshot("c", 200L, 10, "C"),
                snapshot("d", 10000L, 10, "D"));
        var policy = new RetentionPolicy()
                .setEnabled(false)
                .setThinningPolicy(new ThinningPolicy()
                        .setMode(ThinningMode.POWER)
                        .setKeepRecentSnapshots(1)
                        .setPowerMaxGapDays(0));
        assertTrue(policy.plan(snapshots, 40, 100, 10000L, 10000L, ZoneOffset.UTC).deletions().isEmpty());
        assertFalse(policy.hasActiveRules());
    }

    @Test void thinningReclaimedBytesCountTowardCapacityBeforeHardLimits() {
        // S0(anchor, U0=50), S1(middle unique U1=60), S2(middle unique U2=20), S3(recent, U3=30), S4(newest, U4=50)
        // Total = 210, maxSize = 140 => deficit = 70.
        // POWER active thinning evicts S1 and S2 => reclaims 60 + 20 = 80 >= 70 => hard limits delete 0 extra snapshots!
        var s0 = snapshot("S0", 0L, 50, "U0");
        var s1 = snapshot("S1", 100L, 60, "U1");
        var s2 = snapshot("S2", 200L, 20, "U2");
        var s3 = snapshot("S3", 300L, 30, "U3");
        var s4 = snapshot("S4", 10000L, 50, "U4");

        var policy = new RetentionPolicy()
                .setMaxSizeBytes(140)
                .setThinningPolicy(new ThinningPolicy()
                        .setMode(ThinningMode.POWER)
                        .setKeepRecentSnapshots(2)
                        .setPowerMaxGapDays(0));
        var plan = policy.plan(List.of(s0, s1, s2, s3, s4), 210, 1000, 10000L, 10000L, ZoneOffset.UTC);
        assertEquals(List.of(100L, 200L), plan.snapshotEpochs());
        assertEquals(80L, plan.reclaimedBytes());
        assertTrue(plan.targetSatisfied());
        assertEquals(Set.of(SnapshotCleanupPlanner.Reason.THINNING), plan.deletions().getFirst().reasons());

        // Tighter limit (maxSize = 90 => deficit = 120): active thinning frees 80, hard limits continue from anchor S0 (50) -> total 130 >= 120!
        var tighterPlan = policy.setMaxSizeBytes(90)
                .plan(List.of(s0, s1, s2, s3, s4), 210, 1000, 10000L, 10000L, ZoneOffset.UTC);
        assertEquals(List.of(100L, 200L, 0L), tighterPlan.snapshotEpochs());
        assertEquals(Set.of(SnapshotCleanupPlanner.Reason.CAPACITY), tighterPlan.deletions().getLast().reasons());
        assertEquals(130L, tighterPlan.reclaimedBytes());
        assertTrue(tighterPlan.targetSatisfied());
    }
}
