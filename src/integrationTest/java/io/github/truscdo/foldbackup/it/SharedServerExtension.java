package io.github.truscdo.foldbackup.it;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 套件级共享 NeoForge 服务端扩展：首个服务端测试类启动一次服务器，
 * 后续测试类复用同一进程并在全部测试结束后统一关停与归档日志。
 */
public final class SharedServerExtension implements BeforeAllCallback {

    private static final ExtensionContext.Namespace NAMESPACE =
            ExtensionContext.Namespace.create(SharedServerExtension.class);
    private static final String STORE_KEY = "shared-server";

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        ExtensionContext.Store rootStore = context.getRoot().getStore(NAMESPACE);
        SharedServerHandle handle = rootStore.get(STORE_KEY, SharedServerHandle.class);
        if (handle == null) {
            handle = new SharedServerHandle();
            rootStore.put(STORE_KEY, handle);
            handle.startFresh();
        } else if (!handle.isFreshInitialized()) {
            handle.startFresh();
        } else if (!handle.isRunning()) {
            handle.recoverAndRestart();
        }
        IntegrationTestBase.bindSharedHandle(handle);
    }

    /** 跨测试类共享的服务器与 RCON 连接句柄，退出时由 JUnit 根 Store 自动回收。 */
    public static final class SharedServerHandle implements ExtensionContext.Store.CloseableResource {

        private final Path projectDir = Path.of("").toAbsolutePath();
        private final Path runDir = TestConfig.getServerDir();
        private final Path worldDir = runDir.resolve(TestConfig.WORLD_DIR_NAME);
        private ServerProcessManager serverManager;
        private RconClient rcon;
        private WorldEditor world;
        private long lastBackupEpochSecond;
        private boolean freshInitialized;
        private boolean logsDirty;
        private int archiveSeq;

        public Path projectDir() {
            return projectDir;
        }

        public Path runDir() {
            return runDir;
        }

        public Path worldDir() {
            return worldDir;
        }

        public ServerProcessManager serverManager() {
            return serverManager;
        }

        public RconClient rcon() {
            return rcon;
        }

        public WorldEditor world() {
            return world;
        }

        public long lastBackupEpochSecond() {
            return lastBackupEpochSecond;
        }

        public void updateLastBackupEpochSecond(long epochSecond) {
            this.lastBackupEpochSecond = epochSecond;
        }

        public boolean isFreshInitialized() {
            return freshInitialized;
        }

        public boolean isRunning() {
            return serverManager != null && serverManager.isAlive() && rcon != null;
        }

        void startFresh() throws Exception {
            System.out.println("=== SharedServerExtension Fresh Setup ===");
            System.out.println("  MC version:  " + TestConfig.getMinecraftVersion());
            System.out.println("  project dir: " + projectDir);
            System.out.println("  run dir:     " + runDir);

            if (logsDirty) {
                archiveServerLogsSafe("before-clean");
            }
            ServerProcessManager.prepareFreshRunDirectory(runDir);
            startServerAndConnect();
            freshInitialized = true;
            System.out.println("=== Shared setup complete ===");
        }

        public void stopForOfflineWork() throws Exception {
            Exception failure = null;
            if (rcon != null) {
                try {
                    rcon.close();
                } catch (Exception e) {
                    failure = e;
                } finally {
                    rcon = null;
                    world = null;
                }
            }
            if (serverManager != null) {
                try {
                    serverManager.close();
                } catch (Exception e) {
                    if (failure == null) {
                        failure = e;
                    } else {
                        failure.addSuppressed(e);
                    }
                } finally {
                    serverManager = null;
                }
            }
            if (failure != null) {
                throw failure;
            }
        }

        public void startExisting() throws Exception {
            System.out.println("=== SharedServerExtension Restart ===");
            startServerAndConnect();
            System.out.println("=== Shared restart complete ===");
        }

        void recoverAndRestart() throws Exception {
            System.out.println("=== SharedServerExtension Recover & Restart ===");
            try {
                stopForOfflineWork();
            } finally {
                archiveServerLogsSafe("before-restart");
            }
            startExisting();
        }

        private void startServerAndConnect() throws Exception {
            try {
                serverManager = new ServerProcessManager(runDir, projectDir);
                logsDirty = true;
                serverManager.start();

                rcon = connectWithRetry(TestConfig.RCON_HOST, serverManager.getRconPort(), TestConfig.RCON_PASSWORD);
                System.out.println("  RCON connected (server-port=" + serverManager.getServerPort()
                        + ", rcon.port=" + serverManager.getRconPort() + ").");
                world = new WorldEditor(rcon);
                verifyModLoaded(rcon);
                initializeWorldRules();
            } catch (Exception e) {
                try {
                    stopForOfflineWork();
                } catch (Exception cleanupError) {
                    e.addSuppressed(cleanupError);
                } finally {
                    archiveServerLogsSafe("startup-failed");
                }
                throw e;
            }
        }

        private void initializeWorldRules() throws IOException {
            rcon.sendCommand(TestConfig.usesSnakeCaseGameRules()
                    ? "/gamerule minecraft:spawn_mobs false"
                    : "/gamerule doMobSpawning false");
            rcon.sendCommand(TestConfig.usesSnakeCaseGameRules()
                    ? "/gamerule minecraft:random_tick_speed 0"
                    : "/gamerule randomTickSpeed 0");
            rcon.sendCommand("/weather clear");
        }

        private static RconClient connectWithRetry(String host, int port, String password)
                throws IOException, InterruptedException {
            IOException lastError = null;
            for (int attempt = 1; attempt <= 5; attempt++) {
                RconClient client = new RconClient(host, port, password);
                try {
                    client.connect();
                    return client;
                } catch (IOException e) {
                    lastError = e;
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                    if (attempt < 5) {
                        Thread.sleep(100);
                    }
                }
            }
            throw lastError;
        }

        private static void verifyModLoaded(RconClient rcon) throws IOException {
            String status = rcon.sendCommand("/foldbackup status");
            System.out.println("  Mod status: " + status);
            if (status == null || status.isBlank()
                    || status.contains("Unknown") || status.contains("unknown command")) {
                throw new IllegalStateException(
                        "FoldBackup mod does not appear to be loaded (/foldbackup status returned: '" + status + "')");
            }
        }

        @Override
        public void close() throws Exception {
            System.out.println("=== SharedServerExtension Teardown ===");
            Exception failure = null;
            try {
                stopForOfflineWork();
            } catch (Exception e) {
                failure = e;
            } finally {
                try {
                    archiveServerLogs();
                } catch (Exception e) {
                    if (failure == null) {
                        failure = e;
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
            System.out.println("=== Shared teardown complete ===");
            if (failure != null) {
                throw failure;
            }
        }

        private void archiveServerLogs() throws IOException {
            if (archiveLogsDirectory(runDir.resolve("logs"), buildArtifactsBaseDir().resolve("shared-server"))) {
                logsDirty = false;
            }
        }

        private void archiveServerLogsSafe(String reason) {
            String dirName = "shared-server-" + reason + "-" + (++archiveSeq);
            try {
                Path destination = buildArtifactsBaseDir().resolve(dirName);
                if (archiveLogsDirectory(runDir.resolve("logs"), destination)) {
                    System.out.println("  Archived server logs (" + reason + ") -> " + destination);
                    logsDirty = false;
                }
            } catch (IOException e) {
                System.err.println("[SharedServerExtension] Failed to archive logs (" + reason + "): " + e);
            }
        }

        private static Path buildArtifactsBaseDir() {
            return Path.of(System.getProperty("foldbackup.buildDir", "build"))
                    .resolve("reports/integrationTest")
                    .resolve(TestConfig.getMinecraftVersion())
                    .resolve("artifacts");
        }

        static boolean archiveLogsDirectory(Path logsDir, Path destinationDir) throws IOException {
            if (!Files.isDirectory(logsDir)) {
                return false;
            }
            java.util.List<Path> regularFiles;
            try (var files = Files.list(logsDir)) {
                regularFiles = files.filter(Files::isRegularFile).toList();
            }
            if (regularFiles.isEmpty()) {
                return false;
            }
            Files.createDirectories(destinationDir);
            for (Path file : regularFiles) {
                Files.copy(file, destinationDir.resolve(file.getFileName()),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        }
    }
}
