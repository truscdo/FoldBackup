package io.github.truscdo.foldbackup.core.store;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * JVM 内读写隔离与跨进程排他写 / 共享读锁。锁文件不能删除，否则可能锁住不同 inode。
 * <p>
 * 等待有上限：等待超时抛出 {@link RepositoryBusyException}，调用方据此失败本次操作，
 * 而不是无限期阻塞；被中断或嵌套不同仓库实例则是普通 {@link IOException}。
 * 备份期间世界保存已经暂停，在锁上无限等待会把保存关闭时间一起拖长。
 * <p>
 * 读写并发语义：
 * <ul>
 *   <li>写锁（{@link #lock}/{@link #unlock}）：同 JVM 互斥写读且跨进程排他，支持同写实例重入。</li>
 *   <li>共享读锁（{@link #lockRead}/{@link #unlockRead}）：供按需读取历史冷帧使用；同 JVM 多读并发，
 *       跨进程共享锁通过引用计数复用单个文件锁，仅与写提交互斥，避免 Windows 原子替换冲突。</li>
 * </ul>
 */
final class BackupDirectoryLock {
    private static final ConcurrentHashMap<Path, BackupDirectoryLock> LOCKS = new ConcurrentHashMap<>();
    /** 默认锁等待上限：超过这个时间按“仓库被占用”处理。 */
    static final long DEFAULT_TIMEOUT_MILLIS = 60_000L;
    private static final long POLL_MILLIS = 50L;

    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final Object sharedReadMonitor = new Object();
    private final Path path;

    private FileChannel writeChannel;
    private FileLock writeFileLock;
    private Object writeOwner;

    private int sharedReadCount;
    private boolean acquiringSharedRead;
    private FileChannel sharedReadChannel;
    private FileLock sharedReadFileLock;

    private BackupDirectoryLock(Path root) {
        path = root.resolve(RepositoryLayout.INDEX_LOCK_FILE);
    }

    static BackupDirectoryLock forRoot(Path root) throws IOException {
        Files.createDirectories(root);
        return LOCKS.computeIfAbsent(root.toRealPath(), BackupDirectoryLock::new);
    }

    /**
     * 获取仓库排他写锁，最多等待 {@code timeoutMillis}。
     *
     * @param timeoutMillis 等待上限；非正数表示只尝试一次
     * @throws RepositoryBusyException 等待超时，仓库正被另一方占用（可重试）
     * @throws IOException             被中断，或已有其它仓库实例嵌套持锁
     */
    void lock(Object requestedOwner, long timeoutMillis) throws IOException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        acquireWriteLock(timeoutMillis);
        if (rwLock.getWriteHoldCount() > 1) {
            if (writeOwner != requestedOwner) {
                rwLock.writeLock().unlock();
                throw new IOException("Cannot nest different stores for backup directory: " + path.getParent());
            }
            return;
        }
        try {
            writeChannel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            writeFileLock = acquireExclusiveFileLock(writeChannel, deadlineNanos);
            writeOwner = requestedOwner;
        } catch (IOException | RuntimeException e) {
            closeQuietly(writeChannel, e);
            writeChannel = null;
            rwLock.writeLock().unlock();
            throw e;
        }
    }

    void unlock() throws IOException {
        try {
            if (rwLock.getWriteHoldCount() == 1) {
                FileLock lockToRelease = writeFileLock;
                FileChannel channelToClose = writeChannel;
                writeFileLock = null;
                writeChannel = null;
                writeOwner = null;
                try {
                    if (lockToRelease != null) {
                        lockToRelease.release();
                    }
                } finally {
                    if (channelToClose != null) {
                        channelToClose.close();
                    }
                }
            }
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    /**
     * 获取仓库共享读锁，最多等待 {@code timeoutMillis}。
     * <p>
     * 若当前线程已持有写锁（如 {@code WriteSession} 内部调用历史快照读取），
     * 仅降级获取 JVM 读锁而不额外申请跨进程共享文件锁，避免触发 {@link OverlappingFileLockException}。
     */
    void lockRead(long timeoutMillis) throws IOException {
        if (rwLock.isWriteLockedByCurrentThread()) {
            rwLock.readLock().lock();
            return;
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        acquireReadLock(timeoutMillis);
        try {
            acquireSharedFileLock(deadlineNanos);
        } catch (IOException | RuntimeException e) {
            rwLock.readLock().unlock();
            throw e;
        }
    }

    void unlockRead() throws IOException {
        if (rwLock.getReadHoldCount() <= 0) {
            throw new IllegalMonitorStateException("Read lock is not held by current thread");
        }
        if (rwLock.isWriteLockedByCurrentThread()) {
            rwLock.readLock().unlock();
            return;
        }
        try {
            synchronized (sharedReadMonitor) {
                if (sharedReadCount <= 0) {
                    throw new IllegalStateException("Read lock is not held");
                }
                if (--sharedReadCount == 0) {
                    FileLock lockToRelease = sharedReadFileLock;
                    FileChannel channelToClose = sharedReadChannel;
                    sharedReadFileLock = null;
                    sharedReadChannel = null;
                    try {
                        if (lockToRelease != null) {
                            lockToRelease.release();
                        }
                    } finally {
                        try {
                            if (channelToClose != null) {
                                channelToClose.close();
                            }
                        } finally {
                            sharedReadMonitor.notifyAll();
                        }
                    }
                }
            }
        } finally {
            rwLock.readLock().unlock();
        }
    }

    private void acquireWriteLock(long timeoutMillis) throws IOException {
        try {
            if (!rwLock.writeLock().tryLock(Math.max(0L, timeoutMillis), TimeUnit.MILLISECONDS)) {
                throw new RepositoryBusyException("Timed out after " + timeoutMillis
                        + " ms waiting for the backup directory lock: " + path.getParent());
            }
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
    }

    private void acquireReadLock(long timeoutMillis) throws IOException {
        try {
            if (!rwLock.readLock().tryLock(Math.max(0L, timeoutMillis), TimeUnit.MILLISECONDS)) {
                throw new RepositoryBusyException("Timed out after " + timeoutMillis
                        + " ms waiting for the backup directory read lock: " + path.getParent());
            }
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
    }

    /** 跨进程排他锁无法设超时，用 tryLock 轮询实现一个有界的等待。 */
    private FileLock acquireExclusiveFileLock(FileChannel channel, long deadlineNanos) throws IOException {
        while (true) {
            FileLock acquired = null;
            try {
                acquired = channel.tryLock(0L, Long.MAX_VALUE, false);
            } catch (OverlappingFileLockException e) {
                // 同一 JVM 的其它通道持有该文件的锁；按“被占用”继续等待。
            }
            if (acquired != null) {
                return acquired;
            }
            long remNanos = deadlineNanos - System.nanoTime();
            if (remNanos <= 0L) {
                throw new RepositoryBusyException(
                        "Backup directory is locked by another process: " + path.getParent());
            }
            try {
                Thread.sleep(Math.min(POLL_MILLIS, remainingMillis(remNanos)));
            } catch (InterruptedException e) {
                throw interrupted(e);
            }
        }
    }

    /** 获取或复用当前 JVM 唯一的跨进程共享读文件锁（引用计数）。 */
    private void acquireSharedFileLock(long deadlineNanos) throws IOException {
        while (true) {
            synchronized (sharedReadMonitor) {
                if (sharedReadCount > 0) {
                    sharedReadCount++;
                    return;
                }
                if (!acquiringSharedRead) {
                    acquiringSharedRead = true;
                    break;
                }
                long remNanos = deadlineNanos - System.nanoTime();
                if (remNanos <= 0L) {
                    throw new RepositoryBusyException(
                            "Backup directory is locked by another process: " + path.getParent());
                }
                try {
                    sharedReadMonitor.wait(Math.min(POLL_MILLIS, remainingMillis(remNanos)));
                } catch (InterruptedException e) {
                    throw interrupted(e);
                }
            }
        }

        while (true) {
            FileChannel ch = null;
            try {
                ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
                FileLock acquired = null;
                try {
                    acquired = ch.tryLock(0L, Long.MAX_VALUE, true);
                } catch (OverlappingFileLockException e) {
                    // 另一通道正在持有排他锁；按被占用继续轮询等待。
                }
                if (acquired != null) {
                    synchronized (sharedReadMonitor) {
                        sharedReadChannel = ch;
                        sharedReadFileLock = acquired;
                        sharedReadCount = 1;
                        acquiringSharedRead = false;
                        sharedReadMonitor.notifyAll();
                    }
                    return;
                }
                closeQuietly(ch, null);
                ch = null;
            } catch (IOException | RuntimeException e) {
                closeQuietly(ch, e);
                synchronized (sharedReadMonitor) {
                    acquiringSharedRead = false;
                    sharedReadMonitor.notifyAll();
                }
                throw e;
            }

            long remNanos = deadlineNanos - System.nanoTime();
            if (remNanos <= 0L) {
                synchronized (sharedReadMonitor) {
                    acquiringSharedRead = false;
                    sharedReadMonitor.notifyAll();
                }
                throw new RepositoryBusyException(
                        "Backup directory is locked by another process: " + path.getParent());
            }
            try {
                Thread.sleep(Math.min(POLL_MILLIS, remainingMillis(remNanos)));
            } catch (InterruptedException e) {
                synchronized (sharedReadMonitor) {
                    acquiringSharedRead = false;
                    sharedReadMonitor.notifyAll();
                }
                throw interrupted(e);
            }
        }
    }

    private static long remainingMillis(long remainingNanos) {
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }

    private static void closeQuietly(FileChannel ch, Throwable primary) {
        if (ch == null) return;
        try {
            ch.close();
        } catch (IOException closeError) {
            if (primary != null) {
                primary.addSuppressed(closeError);
            }
        }
    }

    /** 等待锁时被中断：恢复中断标志，把中断转成调用方能处理的失败。 */
    private IOException interrupted(InterruptedException cause) {
        Thread.currentThread().interrupt();
        return new IOException("Interrupted while waiting for the backup directory lock: "
                + path.getParent(), cause);
    }
}
