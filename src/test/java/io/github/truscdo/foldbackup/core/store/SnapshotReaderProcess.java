package io.github.truscdo.foldbackup.core.store;

import java.nio.file.Path;

/** 独立 JVM 并发测试入口：支持持有跨进程共享读锁或在写并发期间循环读取历史冷帧。 */
public final class SnapshotReaderProcess {
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Path root = Path.of(args[1]);
        if ("hold-lock".equals(mode)) {
            BackupDirectoryLock lock = BackupDirectoryLock.forRoot(root);
            System.out.println("READY");
            System.out.flush();
            if (System.in.read() < 0) return;
            lock.lockRead(10_000L);
            try {
                System.out.println("LOCKED");
                System.out.flush();
                System.in.read();
            } finally {
                lock.unlockRead();
            }
            return;
        }
        if ("read-loop".equals(mode)) {
            int iterations = Integer.parseInt(args[2]);
            long epoch1 = Long.parseLong(args[3]);
            long epoch2 = Long.parseLong(args[4]);
            long baseModified = Long.parseLong(args[5]);
            SnapshotStore store = new SnapshotStore(root);
            System.out.println("READY");
            System.out.flush();
            if (System.in.read() < 0) return;
            for (int i = 0; i < iterations; i++) {
                long targetEpoch = (i % 2 == 0) ? epoch1 : epoch2;
                SnapshotManifest loaded = store.loadSnapshot(targetEpoch);
                if (loaded == null) {
                    throw new IllegalStateException("Missing historical snapshot " + targetEpoch + " at iter " + i);
                }
                SourceMetadata src = loaded.getExtraFiles().getFirst().getSourceMetadata();
                if (src.files().size() != 1) {
                    throw new IllegalStateException("Unexpected source files count: " + src.files().size());
                }
                long actualModified = src.files().getFirst().modifiedMillis();
                long expectedModified = baseModified + targetEpoch;
                if (actualModified != expectedModified) {
                    throw new IllegalStateException("Modified mismatch for " + targetEpoch
                            + ": expected " + expectedModified + ", got " + actualModified);
                }
            }
            return;
        }
        throw new IllegalArgumentException("Unknown mode: " + mode);
    }
}
