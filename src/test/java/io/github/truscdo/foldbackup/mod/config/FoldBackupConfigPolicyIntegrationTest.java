package io.github.truscdo.foldbackup.mod.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.io.WritingMode;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.electronwill.nightconfig.toml.TomlWriter;
import io.github.truscdo.foldbackup.core.HashUtil;
import io.github.truscdo.foldbackup.core.backup.BackupContext;
import io.github.truscdo.foldbackup.core.backup.BackupCoordinator;
import io.github.truscdo.foldbackup.core.backup.RegionProcessor;
import io.github.truscdo.foldbackup.core.backup.RetentionPolicy;
import io.github.truscdo.foldbackup.core.backup.ThinningMode;
import io.github.truscdo.foldbackup.core.backup.ThinningPolicy;
import io.github.truscdo.foldbackup.core.store.BlobStore;
import io.github.truscdo.foldbackup.core.store.FileEntry;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import io.github.truscdo.foldbackup.core.task.TaskRegistry;
import io.github.truscdo.foldbackup.core.task.TaskType;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ConfigTracker;
import net.neoforged.fml.config.IConfigSpec;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforgespi.language.IModInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 {@link FoldBackupConfig} 通过 NeoForge {@link ConfigTracker} / {@link ModConfigSpec}
 * 加载与热重载后，策略对象构建及 {@link BackupCoordinator#withDynamicRetention} 联动的模块集成测试。
 */
class FoldBackupConfigPolicyIntegrationTest {

    private static final long GIB = 1024L * 1024L * 1024L;

    @TempDir
    Path tempDir;

    @Test
    void boundConfigBuildsRetentionAndThinningPoliciesAndRespectsReload() throws IOException {
        Path configDir = Files.createDirectory(tempDir.resolve("config-bind"));
        try (ConfigHarness harness = new ConfigHarness(configDir)) {
            FoldBackupConfig config = harness.config();

            CommentedConfig initial = correctedDefaults(config.getSpec());
            initial.set(List.of("scheduling", "intervalMinutes"), 20);
            initial.set(List.of("retention", "enabled"), true);
            initial.set(List.of("retention", "maxSizeGB"), 12);
            initial.set(List.of("retention", "minFreeSpaceGB"), 3);
            initial.set(List.of("retention", "maxAgeDays"), 90);
            initial.set(List.of("retention", "thinning", "mode"), "GFS");
            initial.set(List.of("retention", "thinning", "keepRecentSnapshots"), 24);
            initial.set(List.of("retention", "thinning", "power", "r0"), 0.0);
            initial.set(List.of("retention", "thinning", "power", "d0"), 2.0);
            initial.set(List.of("retention", "thinning", "power", "p"), 1.5);
            initial.set(List.of("retention", "thinning", "power", "q"), 4.0);
            initial.set(List.of("retention", "thinning", "power", "maxGapDays"), 14);
            initial.set(List.of("retention", "thinning", "gfs", "hourly"), 48);
            initial.set(List.of("retention", "thinning", "gfs", "daily"), 14);
            initial.set(List.of("retention", "thinning", "gfs", "weekly"), 8);
            initial.set(List.of("retention", "thinning", "gfs", "monthly"), 12);
            harness.writeAndLoad(initial);

            ThinningPolicy thinning = config.buildThinningPolicy();
            assertEquals(ThinningMode.GFS, thinning.getMode());
            assertEquals(24, thinning.getKeepRecentSnapshots());
            assertEquals(20, thinning.getPowerAutoIntervalMinutes());
            assertEquals(72.0, thinning.resolvePowerR0(), 1e-9);
            assertEquals(2.0, thinning.getPowerD0(), 1e-9);
            assertEquals(1.5, thinning.getPowerP(), 1e-9);
            assertEquals(4.0, thinning.getPowerQ(), 1e-9);
            assertEquals(14L, thinning.getPowerMaxGapDays());
            assertEquals(48, thinning.getGfsHourly());
            assertEquals(14, thinning.getGfsDaily());
            assertEquals(8, thinning.getGfsWeekly());
            assertEquals(12, thinning.getGfsMonthly());

            RetentionPolicy retention = config.buildRetentionPolicy();
            assertTrue(retention.isEnabled());
            assertEquals(12L * GIB, retention.getMaxSizeBytes());
            assertEquals(3L * GIB, retention.getMinFreeSpaceBytes());
            assertEquals(90L, retention.getMaxAgeDays());
            assertTrue(retention.isThinningActive());
            assertTrue(retention.hasActiveRules());
            assertEquals(ThinningMode.GFS, retention.getThinningPolicy().getMode());
            assertEquals(48, retention.getThinningPolicy().getGfsHourly());

            // 模拟配置热重载：关闭保留总开关并切到 POWER，同时校验 r0 正微值钳制与显式 d0 生效
            CommentedConfig reloaded = correctedDefaults(config.getSpec());
            reloaded.set(List.of("scheduling", "intervalMinutes"), 60);
            reloaded.set(List.of("retention", "enabled"), false);
            reloaded.set(List.of("retention", "thinning", "mode"), "POWER");
            reloaded.set(List.of("retention", "thinning", "keepRecentSnapshots"), 6);
            reloaded.set(List.of("retention", "thinning", "power", "r0"), 0.01);
            reloaded.set(List.of("retention", "thinning", "power", "d0"), 5.0);
            reloaded.set(List.of("retention", "thinning", "power", "p"), 1.65);
            reloaded.set(List.of("retention", "thinning", "power", "q"), 6.0);
            reloaded.set(List.of("retention", "thinning", "power", "maxGapDays"), 365);
            harness.writeAndLoad(reloaded);

            RetentionPolicy disabledRetention = config.buildRetentionPolicy();
            assertFalse(disabledRetention.isEnabled());
            assertFalse(disabledRetention.isThinningActive());
            assertFalse(disabledRetention.hasActiveRules());
            ThinningPolicy reloadedPower = config.buildThinningPolicy();
            assertEquals(ThinningMode.POWER, reloadedPower.getMode());
            assertEquals(6, reloadedPower.getKeepRecentSnapshots());
            assertEquals(60, reloadedPower.getPowerAutoIntervalMinutes());
            assertEquals(ThinningPolicy.MIN_POWER_R0, reloadedPower.getPowerR0(), 1e-9);
            assertEquals(5.0, reloadedPower.getPowerD0(), 1e-9);
            assertEquals(1.65, reloadedPower.getPowerP(), 1e-9);
            assertEquals(6.0, reloadedPower.getPowerQ(), 1e-9);
            assertEquals(365L, reloadedPower.getPowerMaxGapDays());
        }
    }

    @Test
    void coordinatorHotReloadsFromOffToPowerViaBoundModConfig() throws Exception {
        Path configDir = Files.createDirectory(tempDir.resolve("config-power"));
        try (ConfigHarness harness = new ConfigHarness(configDir)) {
            FoldBackupConfig config = harness.config();
            harness.writeAndLoad(zeroHardLimitConfig(config.getSpec(), ThinningMode.OFF));

            Path repoDir = Files.createDirectory(tempDir.resolve("repo-power"));
            Path worldDir = Files.createDirectory(tempDir.resolve("world-power"));
            Files.writeString(worldDir.resolve("level.dat"), "world-v1");

            long day = 86400L;
            long baseEpoch = Instant.now().getEpochSecond() - 30L * day;
            String anchorId = snapshotId(baseEpoch);
            String mid1Id = snapshotId(baseEpoch + 100L);
            String mid2Id = snapshotId(baseEpoch + 200L);
            String bridgeId = snapshotId(baseEpoch + 300L);

            SnapshotStore store = new SnapshotStore(repoDir);
            store.ensureInitialized();
            String anchorBlob = writeBlob(repoDir, "anchor", 1024);
            store.saveSnapshot(snapshot(repoDir, anchorId, baseEpoch, "anchor"));
            String mid1Blob = writeBlob(repoDir, "mid1", 2048);
            store.saveSnapshot(snapshot(repoDir, mid1Id, baseEpoch + 100L, "mid1"));
            String mid2Blob = writeBlob(repoDir, "mid2", 2048);
            store.saveSnapshot(snapshot(repoDir, mid2Id, baseEpoch + 200L, "mid2"));
            String bridgeBlob = writeBlob(repoDir, "bridge", 1024);
            store.saveSnapshot(snapshot(repoDir, bridgeId, baseEpoch + 300L, "bridge"));

            BlobStore blobs = new BlobStore(repoDir, config.getCompressionLevel());
            RegionProcessor processor = new RegionProcessor(store::getIndex, blobs, config.getCompressionLevel());
            BackupCoordinator coordinator = BackupCoordinator.withDynamicRetention(
                    new BackupContext(worldDir, "world", "test"),
                    store, processor, config::buildRetentionPolicy);

            SnapshotManifest first = coordinator.runBackup(new TaskRegistry().startTask(TaskType.BACKUP).setRunning());
            assertEquals(5, store.listSnapshots().size());
            assertTrue(Files.exists(repoDir.resolve(mid1Blob)));
            assertTrue(Files.exists(repoDir.resolve(mid2Blob)));

            // 热重载 TOML 为 POWER 模式（无任何硬边界限制）
            CommentedConfig powerConfig = zeroHardLimitConfig(config.getSpec(), ThinningMode.POWER);
            powerConfig.set(List.of("retention", "thinning", "keepRecentSnapshots"), 2);
            powerConfig.set(List.of("retention", "thinning", "power", "maxGapDays"), 0);
            harness.writeAndLoad(powerConfig);

            awaitNextEpochSecond(first.getEpochSeconds());
            Files.writeString(worldDir.resolve("level.dat"), "world-v2");
            SnapshotManifest second = coordinator.runBackup(new TaskRegistry().startTask(TaskType.BACKUP).setRunning());

            // 30 天处允许跨度约 1.26 天：最新 2 条、锚点与桥接节点保留，中间过密快照被 POWER 抽稀并 GC
            assertEquals(
                    List.of(second.getSnapshotId(), first.getSnapshotId(), bridgeId, anchorId),
                    store.listSnapshots());
            assertTrue(Files.exists(repoDir.resolve(anchorBlob)));
            assertTrue(Files.exists(repoDir.resolve(bridgeBlob)));
            assertFalse(Files.exists(repoDir.resolve(mid1Blob)));
            assertFalse(Files.exists(repoDir.resolve(mid2Blob)));
        }
    }

    @Test
    void coordinatorExecutesGfsThinningFromBoundModConfig() throws Exception {
        Path configDir = Files.createDirectory(tempDir.resolve("config-gfs"));
        try (ConfigHarness harness = new ConfigHarness(configDir)) {
            FoldBackupConfig config = harness.config();
            CommentedConfig gfsConfig = zeroHardLimitConfig(config.getSpec(), ThinningMode.GFS);
            gfsConfig.set(List.of("retention", "thinning", "keepRecentSnapshots"), 1);
            gfsConfig.set(List.of("retention", "thinning", "gfs", "hourly"), 0);
            gfsConfig.set(List.of("retention", "thinning", "gfs", "daily"), 0);
            gfsConfig.set(List.of("retention", "thinning", "gfs", "weekly"), 0);
            gfsConfig.set(List.of("retention", "thinning", "gfs", "monthly"), 2);
            harness.writeAndLoad(gfsConfig);

            Path repoDir = Files.createDirectory(tempDir.resolve("repo-gfs"));
            Path worldDir = Files.createDirectory(tempDir.resolve("world-gfs"));
            Files.writeString(worldDir.resolve("level.dat"), "world-gfs");

            SnapshotStore store = new SnapshotStore(repoDir);
            store.ensureInitialized();
            // 选取月中日期（UTC 10:00），确保全球任意时区均稳定落入 2020-04 与 2020-05 自然月桶
            long aprEpoch = ZonedDateTime.parse("2020-04-15T10:00:00Z").toEpochSecond();
            long mayOldEpoch = ZonedDateTime.parse("2020-05-10T10:00:00Z").toEpochSecond();
            long mayNewEpoch = ZonedDateTime.parse("2020-05-11T10:00:00Z").toEpochSecond();

            String aprBlob = writeBlob(repoDir, "apr", 1024);
            store.saveSnapshot(snapshot(repoDir, "S-20200415_100000", aprEpoch, "apr"));
            String mayOldBlob = writeBlob(repoDir, "may-old", 1024);
            store.saveSnapshot(snapshot(repoDir, "S-20200510_100000", mayOldEpoch, "may-old"));
            String mayNewBlob = writeBlob(repoDir, "may-new", 1024);
            store.saveSnapshot(snapshot(repoDir, "S-20200511_100000", mayNewEpoch, "may-new"));

            BlobStore blobs = new BlobStore(repoDir, config.getCompressionLevel());
            RegionProcessor processor = new RegionProcessor(store::getIndex, blobs, config.getCompressionLevel());
            BackupCoordinator coordinator = BackupCoordinator.withDynamicRetention(
                    new BackupContext(worldDir, "world", "test"),
                    store, processor, config::buildRetentionPolicy);

            SnapshotManifest latest = coordinator.runBackup(new TaskRegistry().startTask(TaskType.BACKUP).setRunning());
            assertEquals(List.of(latest.getSnapshotId(), "S-20200511_100000"), store.listSnapshots());
            assertTrue(Files.exists(repoDir.resolve(mayNewBlob)));
            assertFalse(Files.exists(repoDir.resolve(aprBlob)));
            assertFalse(Files.exists(repoDir.resolve(mayOldBlob)));
        }
    }

    private static final class ConfigHarness implements AutoCloseable {
        private final ConfigTracker tracker = new ConfigTracker();
        private final Path configDir;
        private ModConfig.Type registeredType;
        private String registeredFileName;
        private final FoldBackupConfig config;

        ConfigHarness(Path configDir) {
            this.configDir = configDir;
            this.config = new FoldBackupConfig(new RecordingModContainer());
        }

        FoldBackupConfig config() {
            return config;
        }

        void writeAndLoad(CommentedConfig toWrite) {
            tracker.unloadConfigs(registeredType);
            Path file = configDir.resolve(registeredFileName);
            new TomlWriter().write(toWrite, file.toFile(), WritingMode.REPLACE);
            tracker.loadConfigs(registeredType, configDir);
        }

        @Override
        public void close() {
            if (registeredType != null) {
                tracker.unloadConfigs(registeredType);
            }
        }

        private final class RecordingModContainer extends ModContainer {
            RecordingModContainer() {
                super(stubModInfo());
            }

            @Override
            public void registerConfig(ModConfig.Type type, IConfigSpec configSpec) {
                throw new AssertionError("Should explicitly specify foldbackup-server.toml");
            }

            @Override
            public void registerConfig(ModConfig.Type type, IConfigSpec configSpec, String fileName) {
                registeredType = type;
                registeredFileName = fileName;
                tracker.registerConfig(type, configSpec, this, fileName);
            }

            @Override
            public IEventBus getEventBus() {
                return null;
            }

            private static IModInfo stubModInfo() {
                return (IModInfo) Proxy.newProxyInstance(
                        IModInfo.class.getClassLoader(),
                        new Class<?>[] { IModInfo.class },
                        (proxy, method, args) -> "getModId".equals(method.getName()) ? "foldbackup" : null);
            }
        }
    }

    private static CommentedConfig correctedDefaults(ModConfigSpec spec) {
        CommentedConfig config = TomlFormat.newConfig();
        spec.correct(config);
        return config;
    }

    private static CommentedConfig zeroHardLimitConfig(ModConfigSpec spec, ThinningMode mode) {
        CommentedConfig config = correctedDefaults(spec);
        config.set(List.of("retention", "enabled"), true);
        config.set(List.of("retention", "maxSizeGB"), 0);
        config.set(List.of("retention", "minFreeSpaceGB"), 0);
        config.set(List.of("retention", "maxAgeDays"), 0);
        config.set(List.of("retention", "thinning", "mode"), mode.name());
        return config;
    }

    private static String writeBlob(Path repoDir, String name, int size) throws IOException {
        String hash = HashUtil.xxHash128Hex(name.getBytes(StandardCharsets.UTF_8));
        String relPath = "blobs/" + hash.substring(0, 2) + "/" + hash + ".zst";
        Path file = repoDir.resolve(relPath);
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[size]);
        return relPath;
    }

    private static SnapshotManifest snapshot(Path repoDir, String id, long epochSeconds, String blobName)
            throws IOException {
        String hash = HashUtil.xxHash128Hex(blobName.getBytes(StandardCharsets.UTF_8));
        String relPath = "blobs/" + hash.substring(0, 2) + "/" + hash + ".zst";
        SnapshotManifest manifest = new SnapshotManifest(id, epochSeconds, "world");
        manifest.addExtraFile(new FileEntry("level.dat", hash, relPath, Files.size(repoDir.resolve(relPath)), 1));
        return manifest;
    }

    private static String snapshotId(long epochSeconds) {
        return DateTimeFormatter.ofPattern("'S-'yyyyMMdd_HHmmss")
                .withZone(ZoneOffset.UTC)
                .format(Instant.ofEpochSecond(epochSeconds));
    }

    private static void awaitNextEpochSecond(long previousEpochSecond) throws InterruptedException {
        while (Instant.now().getEpochSecond() <= previousEpochSecond) {
            long delay = (previousEpochSecond + 1L) * 1000L + 20L - System.currentTimeMillis();
            Thread.sleep(Math.max(10L, Math.min(delay, 200L)));
        }
    }
}
