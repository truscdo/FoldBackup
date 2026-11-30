package io.github.truscdo.foldbackup.mod;

import io.github.truscdo.foldbackup.core.BackupResult;
import io.github.truscdo.foldbackup.mod.backup.BackupExecutor;
import io.github.truscdo.foldbackup.mod.config.FoldBackupConfig;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ServerLifecycleHandlerTest {

    @Test
    void startupBackupRespectsGeneralEnabled() {
        var executor = new RecordingExecutor();

        ServerLifecycleHandler.runStartupBackup(config(false, true, false), executor);
        assertEquals(0, executor.asyncCalls.get(), "禁用 general.enabled 时不得触发启动备份");

        ServerLifecycleHandler.runStartupBackup(config(true, false, false), executor);
        assertEquals(0, executor.asyncCalls.get(), "未开启 backupOnStart 时不得触发启动备份");

        ServerLifecycleHandler.runStartupBackup(config(true, true, false), executor);
        assertEquals(1, executor.asyncCalls.get(), "general.enabled 与 backupOnStart 均开启时应触发启动备份");
        assertFalse(executor.lastForce);

        assertDoesNotThrow(() -> ServerLifecycleHandler.runStartupBackup(config(true, true, false), null));
    }

    @Test
    void shutdownBackupRespectsGeneralEnabled() {
        var executor = new RecordingExecutor();

        ServerLifecycleHandler.runShutdownBackup(config(false, false, true), executor);
        assertEquals(0, executor.blockingCalls.get(), "禁用 general.enabled 时不得触发停服备份");

        ServerLifecycleHandler.runShutdownBackup(config(true, false, false), executor);
        assertEquals(0, executor.blockingCalls.get(), "未开启 backupOnStop 时不得触发停服备份");

        ServerLifecycleHandler.runShutdownBackup(config(true, false, true), executor);
        assertEquals(1, executor.blockingCalls.get(), "general.enabled 与 backupOnStop 均开启时应触发停服备份");
        assertFalse(executor.lastForce);

        assertDoesNotThrow(() -> ServerLifecycleHandler.runShutdownBackup(config(true, false, true), null));
    }

    @Test
    void shutdownBackupFailureDoesNotPropagate() {
        var executor = new RecordingExecutor() {
            @Override
            public BackupResult triggerBackupBlocking(boolean force) {
                super.triggerBackupBlocking(force);
                throw new IllegalStateException("simulated shutdown backup error");
            }
        };

        assertDoesNotThrow(() -> ServerLifecycleHandler.runShutdownBackup(config(true, false, true), executor));
        assertEquals(1, executor.blockingCalls.get());
    }

    private static FoldBackupConfig config(boolean enabled, boolean backupOnStart, boolean backupOnStop) {
        return new FoldBackupConfig() {
            @Override
            public boolean isEnabled() {
                return enabled;
            }

            @Override
            public boolean isBackupOnStart() {
                return backupOnStart;
            }

            @Override
            public boolean isBackupOnStop() {
                return backupOnStop;
            }
        };
    }

    private static class RecordingExecutor extends BackupExecutor {
        final AtomicInteger asyncCalls = new AtomicInteger();
        final AtomicInteger blockingCalls = new AtomicInteger();
        boolean lastForce = true;

        @Override
        public CompletableFuture<BackupResult> triggerBackup(boolean force) {
            asyncCalls.incrementAndGet();
            lastForce = force;
            return CompletableFuture.completedFuture(BackupResult.SUCCESS);
        }

        @Override
        public BackupResult triggerBackupBlocking(boolean force) {
            blockingCalls.incrementAndGet();
            lastForce = force;
            return BackupResult.SUCCESS;
        }
    }
}
