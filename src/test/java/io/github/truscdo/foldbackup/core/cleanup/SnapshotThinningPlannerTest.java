package io.github.truscdo.foldbackup.core.cleanup;

import io.github.truscdo.foldbackup.core.backup.ThinningMode;
import io.github.truscdo.foldbackup.core.backup.ThinningPolicy;
import io.github.truscdo.foldbackup.core.cleanup.SnapshotThinningPlanner.SnapshotEntry;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotThinningPlannerTest {

    private static SnapshotEntry entry(long epoch, String id, boolean pinned) {
        return new SnapshotEntry(epoch, id, pinned);
    }

    @Test
    void offModeNeverEvictsAnySnapshots() {
        var entries = List.of(
                entry(100, "S1", false),
                entry(200, "S2", false),
                entry(300, "S3", false),
                entry(400, "S4", false));
        var policy = new ThinningPolicy().setMode(ThinningMode.OFF).setKeepRecentSnapshots(0);
        assertTrue(SnapshotThinningPlanner.selectEvictions(entries, policy, 400L, ZoneOffset.UTC).isEmpty());
    }

    @Test
    void policyRejectsOutOfRangeOrOverflowingParameters() {
        assertThrows(NullPointerException.class, () -> new ThinningPolicy().setMode(null));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setKeepRecentSnapshots(-1));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerAutoIntervalMinutes(0));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerAutoIntervalMinutes(10081));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerR0(-1.0));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerR0(0.05));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerR0(1440.1));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerR0(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerD0(0.0));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerD0(-0.5));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerD0(0.005));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerD0(365.1));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerD0(Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerP(1.04));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerP(3.01));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerP(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerQ(0.9));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerQ(12.1));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerQ(Double.NEGATIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setPowerMaxGapDays(-1));
        assertThrows(ArithmeticException.class, () -> new ThinningPolicy().setPowerMaxGapDays(Long.MAX_VALUE));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setGfsHourly(-1));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setGfsDaily(-1));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setGfsWeekly(-1));
        assertThrows(IllegalArgumentException.class, () -> new ThinningPolicy().setGfsMonthly(-1));

        var policy = new ThinningPolicy()
                .setMode(ThinningMode.POWER)
                .setPowerAutoIntervalMinutes(20)
                .setPowerR0(-0.0)
                .setPowerD0(3.5)
                .setPowerP(1.35)
                .setPowerQ(6.0)
                .setPowerMaxGapDays(365);
        assertEquals(0.0, policy.getPowerR0());
        assertEquals(72.0, policy.resolvePowerR0(), 1e-9);
        assertEquals(3.5, policy.getPowerD0(), 1e-9);
        assertEquals(3.5 * 86400.0, policy.getPowerPlateauSeconds(), 1e-6);
        var copied = policy.copy();
        assertEquals(20, copied.getPowerAutoIntervalMinutes());
        assertEquals(3.5, copied.getPowerD0(), 1e-9);
        assertEquals(1.35, copied.getPowerP(), 1e-9);
        assertEquals(6.0, copied.getPowerQ(), 1e-9);
        assertEquals(365L, copied.getPowerMaxGapDays());
        var defaults = new ThinningPolicy();
        assertEquals(64, defaults.getKeepRecentSnapshots());
        assertEquals(30L, defaults.getPowerMaxGapDays());
        assertEquals(ThinningPolicy.DEFAULT_POWER_D0, defaults.getPowerD0(), 1e-9);
        assertEquals(72, defaults.getGfsHourly());
        assertEquals(14, defaults.getGfsDaily());
        assertEquals(8, defaults.getGfsWeekly());
        assertEquals(12, defaults.getGfsMonthly());
    }

    @Test
    void powerModePreservesNormalCadenceInsidePlateauAndMergesBurstDuplicates() {
        // 20-minute cadence over 36 hours (109 snapshots): entirely inside d0 = 1.90 days (45.6h).
        long step = 20 * 60L;
        List<SnapshotEntry> normalCadence = new ArrayList<>();
        for (int i = 0; i <= 108; i++) {
            normalCadence.add(entry(i * step, "S" + i, false));
        }
        var policy = new ThinningPolicy()
                .setMode(ThinningMode.POWER)
                .setKeepRecentSnapshots(1)
                .setPowerAutoIntervalMinutes(20);

        assertTrue(SnapshotThinningPlanner.selectEvictions(normalCadence, policy, 108 * step, ZoneOffset.UTC).isEmpty());

        // Insert 1-minute burst snapshots around t = 12h (between S36 and S37); only the burst points may be thinned.
        List<SnapshotEntry> withBursts = new ArrayList<>(normalCadence);
        long t12h = 36 * step;
        withBursts.add(entry(t12h + 60L, "B1", false));
        withBursts.add(entry(t12h + 120L, "B2", false));
        withBursts.add(entry(t12h + 180L, "B3", false));

        List<Long> evicted = SnapshotThinningPlanner.selectEvictions(withBursts, policy, 108 * step, ZoneOffset.UTC);
        assertEquals(List.of(t12h + 60L, t12h + 120L, t12h + 180L), evicted);
    }

    @Test
    void powerModeProtectsAnchorRecentPinnedNewAndRespectsSpanBoundary() {
        long day = 86400L;
        // Mid snapshot at age = 10d with r0 = 72, default d0 = 2.0, p = 1.5, q = 4.0:
        // allowedGap = 1.45 * 1200 * (1 + (10/2.0)^4)^(1.5/4) ≈ 19450.2s
        double expectedAllowed = 1.45 * 1200.0 * Math.pow(1.0 + Math.pow(10.0 / 2.0, 4.0), 1.5 / 4.0);
        long justUnder = (long) Math.floor(expectedAllowed);
        long justOver = justUnder + 2L;

        long tNow = 20 * day;
        long tMid = tNow - 10 * day;
        var policy = new ThinningPolicy()
                .setMode(ThinningMode.POWER)
                .setKeepRecentSnapshots(1)
                .setPowerAutoIntervalMinutes(20);

        var evictBoundary = List.of(
                entry(0L, "ANCHOR", false),
                entry(tMid - justUnder / 2, "PREV", true),
                entry(tMid, "MID", false),
                entry(tMid + (justUnder - justUnder / 2), "NEXT", true),
                entry(tNow, "NEW", false));
        assertEquals(List.of(tMid),
                SnapshotThinningPlanner.selectEvictions(evictBoundary, policy, tNow, ZoneOffset.UTC));

        var keepBoundary = List.of(
                entry(0L, "ANCHOR", false),
                entry(tMid - justOver / 2, "PREV", true),
                entry(tMid, "MID", false),
                entry(tMid + (justOver - justOver / 2), "NEXT", true),
                entry(tNow, "NEW", false));
        assertTrue(SnapshotThinningPlanner.selectEvictions(keepBoundary, policy, tNow, ZoneOffset.UTC).isEmpty());

        // Clock rollback: protectedNewEpoch is exempt even with keepRecentSnapshots = 0 and close neighbors.
        var rollbackEntries = List.of(
                entry(0L, "ANCHOR", false),
                entry(100L, "BACKDATED_NEW", false),
                entry(200L, "MID", false),
                entry(1000L, "LATEST", false));
        var zeroRecent = policy.copy().setKeepRecentSnapshots(0);
        List<Long> rollbackEvicted = SnapshotThinningPlanner.selectEvictions(
                rollbackEntries, zeroRecent, 100L, ZoneOffset.UTC);
        assertFalse(rollbackEvicted.contains(100L));
        assertTrue(rollbackEvicted.contains(200L));
        assertTrue(SnapshotThinningPlanner.selectEvictions(
                rollbackEntries, zeroRecent, 1000L, ZoneOffset.UTC).contains(100L));
    }

    @Test
    void powerModeScalesRetentionWithIntervalAndOrthogonalD0() {
        long day = 86400L;
        long horizon = 180L * day;
        long windowStart = horizon - 150L * day;
        long windowEnd = horizon - 15L * day;

        List<SnapshotEntry> entries20m = new ArrayList<>();
        for (long t = 0L; t <= horizon; t += 20 * 60L) {
            entries20m.add(entry(t, "S" + t, false));
        }

        // With fixed d0 = 2.0 and uncapped maxGapDays, lowering r0 directly scales down BOTH near-term and far-term retention.
        int countR72 = countInWindow(entries20m, new ThinningPolicy()
                .setMode(ThinningMode.POWER)
                .setKeepRecentSnapshots(1)
                .setPowerMaxGapDays(0)
                .setPowerAutoIntervalMinutes(20), horizon, windowStart, windowEnd);
        int countR24 = countInWindow(entries20m, new ThinningPolicy()
                .setMode(ThinningMode.POWER)
                .setKeepRecentSnapshots(1)
                .setPowerMaxGapDays(0)
                .setPowerR0(24.0), horizon, windowStart, windowEnd);
        int countR12 = countInWindow(entries20m, new ThinningPolicy()
                .setMode(ThinningMode.POWER)
                .setKeepRecentSnapshots(1)
                .setPowerMaxGapDays(0)
                .setPowerR0(12.0), horizon, windowStart, windowEnd);

        // Expect roughly 3:1 ratio between r0=72 and r0=24, and ~2:1 ratio between r0=24 and r0=12.
        assertTrue(countR72 >= 65 && countR72 <= 78, "Expected ~72 for r0=72, d0=2.0, got " + countR72);
        assertTrue(countR24 >= 20 && countR24 <= 28, "Expected ~24 for r0=24, d0=2.0, got " + countR24);
        assertTrue(countR12 >= 9 && countR12 <= 15, "Expected ~12 for r0=12, d0=2.0, got " + countR12);
    }

    private static int countInWindow(
            List<SnapshotEntry> entries, ThinningPolicy policy, long horizon, long windowStart, long windowEnd) {
        var evictedSet = new HashSet<>(
                SnapshotThinningPlanner.selectEvictions(entries, policy, horizon, ZoneOffset.UTC));
        int count = 0;
        for (SnapshotEntry e : entries) {
            if (!evictedSet.contains(e.epochSeconds())
                    && e.epochSeconds() >= windowStart && e.epochSeconds() <= windowEnd) {
                count++;
            }
        }
        return count;
    }

    @Test
    void powerModeRespectsExplicitR0D0AndMaxGapDaysCapAndExtremeAgeStability() {
        long day = 86400L;
        long horizon = 365L * day;
        // Daily snapshots over 365 days with 30-day maxGapDays cap -> consecutive surviving gap must stay <= 30 days.
        List<SnapshotEntry> dailyEntries = new ArrayList<>();
        for (int d = 0; d <= 365; d++) {
            dailyEntries.add(entry(d * day, "D" + d, false));
        }
        var cappedPolicy = new ThinningPolicy()
                .setMode(ThinningMode.POWER)
                .setKeepRecentSnapshots(1)
                .setPowerAutoIntervalMinutes(20)
                .setPowerMaxGapDays(30);
        var cappedEvicted = new HashSet<>(
                SnapshotThinningPlanner.selectEvictions(dailyEntries, cappedPolicy, horizon, ZoneOffset.UTC));
        List<Long> cappedSurvivors = dailyEntries.stream()
                .map(SnapshotEntry::epochSeconds)
                .filter(t -> !cappedEvicted.contains(t))
                .sorted()
                .toList();
        for (int i = 1; i < cappedSurvivors.size(); i++) {
            assertTrue(cappedSurvivors.get(i) - cappedSurvivors.get(i - 1) <= 30L * day,
                    "Surviving gap exceeded maxGapDays=30");
        }

        // Explicit r0 = 24.0 (hourly target) thins 20-minute snapshots even within the plateau.
        long step20m = 20 * 60L;
        List<SnapshotEntry> densePlateau = new ArrayList<>();
        for (int i = 0; i <= 72; i++) {
            densePlateau.add(entry(i * step20m, "P" + i, false));
        }
        var hourlyPlateauPolicy = new ThinningPolicy()
                .setMode(ThinningMode.POWER)
                .setKeepRecentSnapshots(1)
                .setPowerR0(24.0)
                .setPowerD0(7.0);
        List<Long> plateauEvicted = SnapshotThinningPlanner.selectEvictions(
                densePlateau, hourlyPlateauPolicy, 72 * step20m, ZoneOffset.UTC);
        assertFalse(plateauEvicted.isEmpty());
        // With r0=24 (allowedGap = 1.45 * 60m = 87m) on a 20m grid, adjacent survivors settle at 80m spacing (19/day).
        List<Long> plateauSurvivors = densePlateau.stream()
                .map(SnapshotEntry::epochSeconds)
                .filter(t -> !plateauEvicted.contains(t))
                .sorted()
                .toList();
        assertEquals(19, plateauSurvivors.size());
        for (int i = 1; i < plateauSurvivors.size(); i++) {
            assertTrue(plateauSurvivors.get(i) - plateauSurvivors.get(i - 1) <= 80 * 60L);
        }

        // Extreme 50-year span (> 1.5e9 seconds) with high q = 12.0: must not produce NaN/overflow or drop anchor/PIN.
        long fiftyYears = 50L * 365L * day;
        var extremeEntries = List.of(
                entry(0L, "ANCHOR", false),
                entry(1_000_000L, "OLD_PIN", true),
                entry(1_000_600L, "OLD_CROWDED", false),
                entry(25L * 365L * day, "MID_OLD", false),
                entry(fiftyYears, "NOW", false));
        var extremePolicy = new ThinningPolicy()
                .setMode(ThinningMode.POWER)
                .setKeepRecentSnapshots(1)
                .setPowerMaxGapDays(0)
                .setPowerQ(12.0);
        List<Long> extremeEvicted = SnapshotThinningPlanner.selectEvictions(
                extremeEntries, extremePolicy, fiftyYears, ZoneOffset.UTC);
        assertFalse(extremeEvicted.contains(0L));
        assertFalse(extremeEvicted.contains(1_000_000L));
        assertFalse(extremeEvicted.contains(fiftyYears));
    }

    @Test
    void gfsModeCountsNonEmptyBucketsAndSatisfiesBucketWhenProtectedSnapshotPresent() {
        ZoneId utc = ZoneOffset.UTC;
        // 2026-09-07 is a Monday!
        long mon10 = ZonedDateTime.of(2026, 9, 7, 10, 0, 0, 0, utc).toEpochSecond();
        long mon10Later = ZonedDateTime.of(2026, 9, 7, 10, 30, 0, 0, utc).toEpochSecond();
        long mon09Old = ZonedDateTime.of(2026, 9, 7, 9, 0, 0, 0, utc).toEpochSecond();
        long mon09Pin = ZonedDateTime.of(2026, 9, 7, 9, 15, 0, 0, utc).toEpochSecond();
        long mon09Newest = ZonedDateTime.of(2026, 9, 7, 9, 45, 0, 0, utc).toEpochSecond();
        long sun23 = ZonedDateTime.of(2026, 9, 6, 23, 0, 0, 0, utc).toEpochSecond(); // previous week (Sunday)
        long aug15 = ZonedDateTime.of(2026, 8, 15, 12, 0, 0, 0, utc).toEpochSecond(); // previous month + skipped days
        long aug14 = ZonedDateTime.of(2026, 8, 14, 12, 0, 0, 0, utc).toEpochSecond();

        var entries = List.of(
                entry(aug14, "AUG14", false),
                entry(aug15, "AUG15", false),
                entry(sun23, "SUN23", false),
                entry(mon09Old, "MON09_OLD", false),
                entry(mon09Pin, "MON09_PIN", true),
                entry(mon09Newest, "MON09_NEWEST", false),
                entry(mon10, "MON10", false),
                entry(mon10Later, "MON10_LATER", false));

        var policy = new ThinningPolicy()
                .setMode(ThinningMode.GFS)
                .setKeepRecentSnapshots(1) // protects MON10_LATER (in mon10 bucket)
                .setGfsHourly(2)           // non-empty hours: mon10 (satisfied by MON10_LATER), mon09 (satisfied by MON09_PIN)
                .setGfsDaily(3)            // non-empty days: 2026-09-07 (satisfied), 2026-09-06 (SUN23), 2026-08-15 (AUG15)
                .setGfsWeekly(0)
                .setGfsMonthly(0);

        List<Long> evicted = SnapshotThinningPlanner.selectEvictions(entries, policy, mon10Later, utc);
        // Kept: MON10_LATER (recent), MON09_PIN (PIN, satisfies mon09 hour bucket -> MON09_NEWEST & MON09_OLD evicted!),
        // SUN23 (daily #2), AUG15 (daily #3). Evicted: AUG14, MON09_OLD, MON09_NEWEST, MON10.
        assertEquals(List.of(aug14, mon09Old, mon09Newest, mon10), evicted);
    }

    @Test
    void gfsModeRespectsMondayWeekBoundaryLocalTimezoneAndAllZeroFallback() {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai"); // UTC+8
        // 2026-09-07 01:00+08:00 is Monday in Shanghai (even though it's Sunday 17:00 UTC!).
        long monLocal = ZonedDateTime.of(2026, 9, 7, 1, 0, 0, 0, shanghai).toEpochSecond();
        // 2026-09-06 23:00+08:00 is Sunday (previous week in Shanghai).
        long sunLocalEarly = ZonedDateTime.of(2026, 9, 6, 10, 0, 0, 0, shanghai).toEpochSecond();
        long sunLocalLate = ZonedDateTime.of(2026, 9, 6, 23, 0, 0, 0, shanghai).toEpochSecond();
        // 2026-08-30 is two weeks earlier.
        long prevWeek = ZonedDateTime.of(2026, 8, 30, 12, 0, 0, 0, shanghai).toEpochSecond();

        var entries = List.of(
                entry(prevWeek, "W0", false),
                entry(sunLocalEarly, "W1_OLD", false),
                entry(sunLocalLate, "W1_NEW", false),
                entry(monLocal, "W2", false));

        var weeklyPolicy = new ThinningPolicy()
                .setMode(ThinningMode.GFS)
                .setKeepRecentSnapshots(1) // W2
                .setGfsHourly(0)
                .setGfsDaily(0)
                .setGfsWeekly(2) // Week of Sep 7 (satisfied by W2), Week of Aug 31 (keeps W1_NEW)
                .setGfsMonthly(0);

        assertEquals(List.of(prevWeek, sunLocalEarly),
                SnapshotThinningPlanner.selectEvictions(entries, weeklyPolicy, monLocal, shanghai));

        // All GFS buckets zero -> keeps only max(1, keepRecentSnapshots) + PIN + protectedNewEpoch
        var zeroBuckets = weeklyPolicy.copy().setGfsWeekly(0);
        assertEquals(List.of(prevWeek, sunLocalEarly, sunLocalLate),
                SnapshotThinningPlanner.selectEvictions(entries, zeroBuckets, monLocal, shanghai));
    }

    @Test
    void gfsModeHandlesDstFallBackDistinctHoursAndDuplicateEpochRejection() {
        ZoneId ny = ZoneId.of("America/New_York");
        // 2026-11-01 fall-back: 01:30 EDT (-04:00) vs 01:30 EST (-05:00) are two distinct 1-hour buckets.
        long edt0130 = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ny).withEarlierOffsetAtOverlap().toEpochSecond();
        long est0130 = ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 0, ny).withLaterOffsetAtOverlap().toEpochSecond();
        assertTrue(est0130 > edt0130);

        var entries = List.of(entry(edt0130, "EDT", false), entry(est0130, "EST", false));
        var policy = new ThinningPolicy()
                .setMode(ThinningMode.GFS)
                .setKeepRecentSnapshots(1)
                .setGfsHourly(2)
                .setGfsDaily(0)
                .setGfsWeekly(0)
                .setGfsMonthly(0);
        assertTrue(SnapshotThinningPlanner.selectEvictions(entries, policy, est0130, ny).isEmpty());

        var dupes = List.of(entry(100L, "A", false), entry(100L, "B", false));
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotThinningPlanner.selectEvictions(dupes, policy, null, ZoneOffset.UTC));
    }
}
