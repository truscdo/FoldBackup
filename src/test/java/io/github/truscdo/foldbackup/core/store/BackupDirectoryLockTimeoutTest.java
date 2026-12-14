package io.github.truscdo.foldbackup.core.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 仓库写锁的等待上限：另一个线程持锁时必须失败，而不是无限阻塞。 */
class BackupDirectoryLockTimeoutTest {

    @TempDir
    Path tempDir;

    @Test
    void contendedWriterFailsWithinTheTimeout() throws Exception {
        SnapshotStore holder = new SnapshotStore(tempDir, new IndexStore(tempDir.resolve("index.db")),
                new BlobMaintenance(tempDir), 5_000L);
        SnapshotStore waiter = new SnapshotStore(tempDir, new IndexStore(tempDir.resolve("index.db")),
                new BlobMaintenance(tempDir), 200L);

        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holding = new Thread(() -> {
            try (SnapshotStore.WriteSession ignored = holder.beginWrite()) {
                acquired.countDown();
                release.await();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "lock-holder");
        holding.start();
        assertTrue(acquired.await(5, TimeUnit.SECONDS), "The first writer must acquire the lock");
        try {
            long start = System.nanoTime();
            // 必须区分为“仓库被占用（可重试）”，而不是笼统的 IO 失败。
            assertThrows(RepositoryBusyException.class, waiter::beginWrite);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMillis >= 150L, "The writer must have waited for the timeout, waited " + elapsedMillis + "ms");
        } finally {
            release.countDown();
            holding.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(holding.isAlive());
        }
        // 锁释放后可以再次获取。
        try (SnapshotStore.WriteSession ignored = waiter.beginWrite()) {
            // no-op
        }
    }

    @Test
    void multipleReadersCanHoldReadLockConcurrently() throws Exception {
        BackupDirectoryLock lock = BackupDirectoryLock.forRoot(tempDir);
        CountDownLatch readersAcquired = new CountDownLatch(2);
        CountDownLatch releaseReaders = new CountDownLatch(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var r1 = pool.submit(() -> {
                lock.lockRead(1_000L);
                try {
                    readersAcquired.countDown();
                    assertTrue(releaseReaders.await(5, TimeUnit.SECONDS));
                } finally {
                    lock.unlockRead();
                }
                return null;
            });
            var r2 = pool.submit(() -> {
                lock.lockRead(1_000L);
                try {
                    readersAcquired.countDown();
                    assertTrue(releaseReaders.await(5, TimeUnit.SECONDS));
                } finally {
                    lock.unlockRead();
                }
                return null;
            });

            assertTrue(readersAcquired.await(5, TimeUnit.SECONDS), "Both readers must acquire read lock concurrently");
            // 读锁持有期间写锁必须超时失败
            assertThrows(RepositoryBusyException.class, () -> lock.lock(this, 100L));
            releaseReaders.countDown();
            r1.get(5, TimeUnit.SECONDS);
            r2.get(5, TimeUnit.SECONDS);
        }

        // 所有读锁释放后写锁可立即获取并释放
        lock.lock(this, 1_000L);
        lock.unlock();
    }

    @Test
    void readLockAndWriteLockBlockEachOtherUntilTimeout() throws Exception {
        BackupDirectoryLock lock = BackupDirectoryLock.forRoot(tempDir);
        CountDownLatch writerAcquired = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            try {
                lock.lock(this, 5_000L);
                try {
                    writerAcquired.countDown();
                    assertTrue(releaseWriter.await(5, TimeUnit.SECONDS));
                } finally {
                    lock.unlock();
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "write-holder");
        writer.start();
        assertTrue(writerAcquired.await(5, TimeUnit.SECONDS));
        try {
            long start = System.nanoTime();
            assertThrows(RepositoryBusyException.class, () -> lock.lockRead(200L));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMillis >= 150L, "Reader must wait for timeout, waited " + elapsedMillis + "ms");
        } finally {
            releaseWriter.countDown();
            writer.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(writer.isAlive());
        }

        lock.lockRead(1_000L);
        try {
            long start = System.nanoTime();
            assertThrows(RepositoryBusyException.class, () -> lock.lock(new Object(), 200L));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMillis >= 150L, "Writer must wait for timeout, waited " + elapsedMillis + "ms");
        } finally {
            lock.unlockRead();
        }

        lock.lock(this, 1_000L);
        lock.unlock();
    }

    @Test
    void reentrantReadLockKeepsLockUntilOutermostUnlock() throws Exception {
        BackupDirectoryLock lock = BackupDirectoryLock.forRoot(tempDir);
        lock.lockRead(1_000L);
        try {
            lock.lockRead(1_000L);
            try {
                assertThrows(RepositoryBusyException.class, () -> lock.lock(this, 80L));
            } finally {
                lock.unlockRead();
            }
            // 内层释放后仍持有外层共享读锁，写锁必须继续等待超时
            assertThrows(RepositoryBusyException.class, () -> lock.lock(this, 80L));
        } finally {
            lock.unlockRead();
        }

        lock.lock(this, 1_000L);
        lock.unlock();
    }

    @Test
    void zeroTimeoutReadAndWriteFailImmediatelyWhenContended() throws Exception {
        BackupDirectoryLock lock = BackupDirectoryLock.forRoot(tempDir);
        CountDownLatch writerAcquired = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            try {
                lock.lock(this, 5_000L);
                try {
                    writerAcquired.countDown();
                    assertTrue(releaseWriter.await(5, TimeUnit.SECONDS));
                } finally {
                    lock.unlock();
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "zero-timeout-write-holder");
        writer.start();
        assertTrue(writerAcquired.await(5, TimeUnit.SECONDS));
        try {
            assertThrows(RepositoryBusyException.class, () -> lock.lockRead(0L));
        } finally {
            releaseWriter.countDown();
            writer.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(writer.isAlive());
        }

        lock.lockRead(1_000L);
        try {
            assertThrows(RepositoryBusyException.class, () -> lock.lock(new Object(), 0L));
        } finally {
            lock.unlockRead();
        }
    }

    @Test
    void unlockReadFromNonHolderThreadDoesNotReleaseExistingReadLock() throws Exception {
        BackupDirectoryLock lock = BackupDirectoryLock.forRoot(tempDir);
        lock.lockRead(1_000L);
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            pool.submit(() -> {
                assertThrows(IllegalMonitorStateException.class, lock::unlockRead);
                assertThrows(RepositoryBusyException.class, () -> lock.lock(this, 80L));
                return null;
            }).get(5, TimeUnit.SECONDS);
        } finally {
            lock.unlockRead();
        }

        lock.lock(this, 1_000L);
        lock.unlock();
    }
}
