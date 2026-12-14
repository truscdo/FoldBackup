package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.HashUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotStoreConcurrencyTest {
    @TempDir Path root;

    private static SnapshotManifest snapshot(int n) {
        return new SnapshotManifest("S-20260907_1200%02d".formatted(n), n, "world");
    }

    private static String hexFor(String key) {
        return HashUtil.xxHash128Hex(key.getBytes(StandardCharsets.UTF_8));
    }

    private static String regionPath(String hash) {
        return "blobs/" + hash.substring(0, 2) + "/" + hash + ".lrh";
    }

    private static String filePath(String hash) {
        return "blobs/" + hash.substring(0, 2) + "/" + hash + ".zst";
    }

    @Test
    void queriesAndInputManifestsCannotModifyCommittedState() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        String rHash = hexFor("r");
        String fHash = hexFor("f");
        String rPath = regionPath(rHash);
        String fPath = filePath(fHash);
        SnapshotManifest input = snapshot(0);
        input.getExtraTags().add("original");
        input.addRegion(new RegionEntry("region/r.0.0.mca", rHash, rPath, 1, 2));
        input.addExtraFile(new FileEntry("f", fHash, fPath, 3, 4));
        store.saveSnapshot(input);
        MetadataIndex view = store.getIndex();
        List<SnapshotHeader> list = view.getSnapshotHeaders();
        input.setWorldName("changed");
        input.getRegions().getFirst().setBlobPath("changed");
        SnapshotManifest query = store.loadSnapshot(snapshot(0).getEpochSeconds());
        query.getExtraTags().clear();
        query.getRegions().getFirst().setBlobPath("changed");
        query.getExtraFiles().getFirst().setBlobPath("changed");
        query.getSummary().setNewBlobBytes(123);
        assertThrows(UnsupportedOperationException.class, () -> list.clear());
        assertThrows(UnsupportedOperationException.class, () -> list.getFirst().extraTags().clear());
        SnapshotManifest intact = store.loadSnapshot(input.getEpochSeconds());
        assertEquals("world", intact.getWorldName());
        assertEquals(List.of("original"), intact.getExtraTags());
        assertEquals(rPath, intact.getRegions().getFirst().getBlobPath());
        assertEquals(fPath, intact.getExtraFiles().getFirst().getBlobPath());
        assertEquals(0, intact.getSummary().getNewBlobBytes());
        store.deleteSnapshot(input.getEpochSeconds());
        assertEquals(1, view.snapshotCount());
        assertEquals(1, list.size());
        assertEquals(0, store.getIndex().snapshotCount());
    }

    @Test
    void staleInstancesReloadBeforeSavingDeletingAndGc() throws Exception {
        SnapshotStore first = new SnapshotStore(root);
        SnapshotStore stale = new SnapshotStore(root);
        first.saveSnapshot(snapshot(0));
        stale.saveSnapshot(snapshot(1));
        assertEquals(2, new SnapshotStore(root).listSnapshots().size());
        String liveHash = hexFor("live");
        String liveRel = filePath(liveHash);
        Path liveFile = root.resolve(liveRel);
        Files.createDirectories(liveFile.getParent());
        Files.writeString(liveFile, "live");
        SnapshotManifest live = snapshot(2);
        live.addExtraFile(new FileEntry("f", liveHash, liveRel, 4, 4));
        stale.saveSnapshot(live);
        first.collectGarbage();
        assertTrue(Files.exists(liveFile));
        first.deleteSnapshot(snapshot(0).getEpochSeconds());
        assertEquals(List.of(live.getSnapshotId(), snapshot(1).getSnapshotId()),
                new SnapshotStore(root).listSnapshots());
    }

    @Test
    void concurrentWritersAndReadersSeeCompleteViews() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(5)) {
            List<Future<?>> tasks = new ArrayList<>();
            for (int writer = 0; writer < 4; writer++) {
                int offset = writer * 10;
                tasks.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 10; i++) {
                        SnapshotManifest manifest = snapshot(offset + i);
                        String h = hexFor("hash-" + (offset + i));
                        manifest.addExtraFile(new FileEntry("file", h, filePath(h), 1, 1));
                        store.saveSnapshot(manifest);
                        if (i % 2 == 0) store.deleteSnapshot(snapshot(offset + i).getEpochSeconds());
                    }
                    return null;
                }));
            }
            tasks.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < 1000; i++) {
                    MetadataIndex view = store.getIndex();
                    List<SnapshotHeader> headers = view.getSnapshotHeaders();
                    assertEquals(headers.size(), view.snapshotCount());
                    for (SnapshotHeader h : headers) {
                        assertEquals(h, view.findHeader(h.epochSeconds()));
                        assertEquals(1, h.summary().extraFilesTotal());
                    }
                }
                return null;
            }));
            start.countDown();
            for (Future<?> task : tasks) task.get(20, TimeUnit.SECONDS);
        }
        assertEquals(20, store.listSnapshots().size());
        assertEquals(store.listSnapshots(), new SnapshotStore(root).listSnapshots());
    }

    @Test
    void sessionProtectsUncommittedBlobsFromOtherStoreGcAndReleasesOnFailure() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        SnapshotStore other = new SnapshotStore(root);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Integer> gc;
            try (SnapshotStore.WriteSession ignored = store.beginWrite()) {
                store.ensureInitialized();
                String h0 = hexFor("pending");
                String p0 = filePath(h0);
                Path pendingFile = root.resolve(p0);
                Files.createDirectories(pendingFile.getParent());
                Files.writeString(pendingFile, "pending");
                CountDownLatch started = new CountDownLatch(1);
                gc = pool.submit(() -> { started.countDown(); return other.collectGarbage(); });
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> gc.get(200, TimeUnit.MILLISECONDS));
                SnapshotManifest manifest = snapshot(0);
                manifest.addExtraFile(new FileEntry("f", h0, p0, 7, 7));
                store.saveSnapshot(manifest);
            }
            assertEquals(0, gc.get(5, TimeUnit.SECONDS));
            assertTrue(Files.exists(root.resolve(filePath(hexFor("pending")))));
            assertThrows(java.io.IOException.class, () -> store.saveSnapshot(snapshot(0)));
            pool.submit(() -> { other.saveSnapshot(snapshot(1)); return null; }).get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void separateProcessReloadsStaleIndexAndBlocksOtherWriters() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        Process child = startWriter();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            BufferedReader output = new BufferedReader(new InputStreamReader(child.getInputStream()));
            assertEquals("READY", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));
            store.saveSnapshot(snapshot(0));
            child.getOutputStream().write(1);
            child.getOutputStream().flush();
            assertEquals("LOCKED", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));
            Future<?> write = pool.submit(() -> { store.saveSnapshot(snapshot(2)); return null; });
            try {
                assertThrows(TimeoutException.class, () -> write.get(200, TimeUnit.MILLISECONDS));
            } finally {
                child.getOutputStream().write(1);
                child.getOutputStream().flush();
            }
            write.get(10, TimeUnit.SECONDS);
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
            assertEquals(3, new SnapshotStore(root).listSnapshots().size());
        } finally {
            child.destroyForcibly();
            child.waitFor(10, TimeUnit.SECONDS);
            pool.shutdownNow();
        }
    }

    @Test
    void terminatedProcessReleasesDirectoryLock() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        Process child = startWriter();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            try {
                BufferedReader output = new BufferedReader(new InputStreamReader(child.getInputStream()));
                assertEquals("READY", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));
                child.getOutputStream().write(1);
                child.getOutputStream().flush();
                assertEquals("LOCKED", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));
                child.destroyForcibly();
                assertTrue(child.waitFor(10, TimeUnit.SECONDS));
                pool.submit(() -> { store.saveSnapshot(snapshot(0)); return null; }).get(10, TimeUnit.SECONDS);
                assertEquals(List.of(snapshot(0).getSnapshotId()), new SnapshotStore(root).listSnapshots());
            } finally {
                child.destroyForcibly();
            }
        }
    }

    @Test
    void startupCleanupWaitsForBlobWriter() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Integer> cleanup;
            try (SnapshotStore.WriteSession ignored = store.beginWrite()) {
                Path pending = root.resolve("pending.wip");
                Files.writeString(pending, "pending");
                CountDownLatch started = new CountDownLatch(1);
                cleanup = pool.submit(() -> {
                    started.countDown();
                    return new BlobMaintenance(root).cleanupWipFiles();
                });
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> cleanup.get(200, TimeUnit.MILLISECONDS));
                assertTrue(Files.exists(pending));
                Files.delete(pending);
            }
            assertEquals(0, cleanup.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void differentStoresCannotNestAndOverwriteOuterTransaction() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        SnapshotStore other = new SnapshotStore(root);
        try (SnapshotStore.WriteSession ignored = store.beginWrite()) {
            assertThrows(java.io.IOException.class, () -> other.saveSnapshot(snapshot(1)));
            store.saveSnapshot(snapshot(0));
        }
        other.saveSnapshot(snapshot(1));
        assertEquals(2, new SnapshotStore(root).listSnapshots().size());
    }

    @Test
    void concurrentHistoricalColdReadsAndWritesSucceedWithoutConflict() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        for (int i = 1; i <= 3; i++) {
            SnapshotManifest m = snapshot(i);
            String h = hexFor("hist-" + i);
            m.addExtraFile(new FileEntry("data/hist-" + i + ".dat", h, filePath(h), 128L * i, 256L * i,
                    new SourceMetadata(List.of(new SourceMetadata.SourceFile(
                            "data/hist-" + i + ".dat", 256L * i, 10_000L + i, "fk-" + i)))));
            store.saveSnapshot(m);
        }
        SnapshotStore externalReader = new SnapshotStore(root);

        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> tasks = new ArrayList<>();
            tasks.add(pool.submit(() -> {
                start.await();
                for (int i = 10; i < 40; i++) {
                    SnapshotManifest m = snapshot(i);
                    String h = hexFor("dyn-" + i);
                    m.addExtraFile(new FileEntry("data/dyn.dat", h, filePath(h), 64, 128,
                            new SourceMetadata(List.of(new SourceMetadata.SourceFile(
                                    "data/dyn.dat", 128, 20_000L + i, "fk-dyn")))));
                    store.saveSnapshot(m);
                    store.setPinned(1L, i % 2 == 0);
                    if (i >= 12) {
                        store.deleteSnapshot(i - 2L);
                    }
                }
                return null;
            }));
            for (int r = 0; r < 3; r++) {
                SnapshotStore readerStore = (r == 2) ? externalReader : store;
                tasks.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 120; i++) {
                        long targetEpoch = (i % 2 == 0) ? 1L : 2L;
                        SnapshotManifest loaded = readerStore.loadSnapshot(targetEpoch);
                        assertNotNull(loaded);
                        SourceMetadata src = loaded.getExtraFiles().getFirst().getSourceMetadata();
                        assertEquals(1, src.files().size());
                        assertEquals(10_000L + targetEpoch, src.files().getFirst().modifiedMillis());
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> task : tasks) {
                task.get(30, TimeUnit.SECONDS);
            }
        }
        assertDoesNotThrow(store::verifyIndex);
    }

    @Test
    void historicalReadInsideWriteSessionDoesNotDeadlockOrOverlapLock() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        for (int i = 1; i <= 2; i++) {
            SnapshotManifest m = snapshot(i);
            String h = hexFor("in-session-" + i);
            m.addExtraFile(new FileEntry("level.dat", h, filePath(h), 32, 64,
                    new SourceMetadata(List.of(new SourceMetadata.SourceFile("level.dat", 64, 500L + i, "fk")))));
            store.saveSnapshot(m);
        }

        try (SnapshotStore.WriteSession ignored = store.beginWrite()) {
            SnapshotManifest historical = store.loadSnapshot(1L);
            assertNotNull(historical);
            assertEquals(501L, historical.getExtraFiles().getFirst().getSourceMetadata().files().getFirst().modifiedMillis());
        }
    }

    @Test
    void crossProcessHistoricalColdReadWaitsAndTimesOutOnExternalWriter() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        SnapshotManifest s10 = snapshot(10);
        String h10 = hexFor("xp-hist-10");
        s10.addExtraFile(new FileEntry("data/hist-10.dat", h10, filePath(h10), 128, 256,
                new SourceMetadata(List.of(new SourceMetadata.SourceFile(
                        "data/hist-10.dat", 256, 10_010L, "fk-10")))));
        store.saveSnapshot(s10);
        SnapshotManifest s20 = snapshot(20);
        String h20 = hexFor("xp-latest-20");
        s20.addExtraFile(new FileEntry("data/latest-20.dat", h20, filePath(h20), 64, 128,
                new SourceMetadata(List.of(new SourceMetadata.SourceFile(
                        "data/latest-20.dat", 128, 10_020L, "fk-20")))));
        store.saveSnapshot(s20);

        SnapshotStore shortTimeoutStore = new SnapshotStore(
                root, new IndexStore(root.resolve("index.db")), new BlobMaintenance(root), 200L);
        SnapshotStore waitingStore = new SnapshotStore(root);

        Process child = startWriter();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            BufferedReader output = new BufferedReader(new InputStreamReader(child.getInputStream()));
            assertEquals("READY", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));
            child.getOutputStream().write(1);
            child.getOutputStream().flush();
            assertEquals("LOCKED", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));

            // 1. 跨进程写锁持有期间，首次读冷帧进入轮询并超时
            long start = System.nanoTime();
            assertThrows(RepositoryBusyException.class, () -> shortTimeoutStore.loadSnapshot(10L));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMillis >= 150L, "Cross-process cold read must wait for timeout, waited " + elapsedMillis + "ms");

            // 2. 最新快照走热缓存无锁直读，不受外部写锁阻塞
            SnapshotManifest latest = shortTimeoutStore.loadSnapshot(20L);
            assertNotNull(latest);
            assertEquals(10_020L, latest.getExtraFiles().getFirst().getSourceMetadata().files().getFirst().modifiedMillis());

            // 3. 长超时读阻塞在跨进程文件锁轮询期间，后续短超时读在 monitor 等待队列上超时而不互相破坏状态
            Future<SnapshotManifest> waitingRead = pool.submit(() -> waitingStore.loadSnapshot(10L));
            try {
                assertThrows(TimeoutException.class, () -> waitingRead.get(150, TimeUnit.MILLISECONDS));
                assertThrows(RepositoryBusyException.class, () -> shortTimeoutStore.loadSnapshot(10L));
            } finally {
                child.getOutputStream().write(1);
                child.getOutputStream().flush();
            }

            // 4. 外部进程提交新快照并释放写锁后，阻塞读恢复并自动重载一致视图读出历史冷帧
            SnapshotManifest loaded = waitingRead.get(10, TimeUnit.SECONDS);
            assertNotNull(loaded);
            assertEquals(10_010L, loaded.getExtraFiles().getFirst().getSourceMetadata().files().getFirst().modifiedMillis());
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
            assertEquals(3, new SnapshotStore(root).listSnapshots().size());
        } finally {
            child.destroyForcibly();
            child.waitFor(10, TimeUnit.SECONDS);
            pool.shutdownNow();
        }
    }

    @Test
    void crossProcessSharedReadLocksAllowConcurrentReadersAndBlockExternalWriters() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        SnapshotManifest s10 = snapshot(10);
        String h10 = hexFor("xp-read-10");
        s10.addExtraFile(new FileEntry("data/read-10.dat", h10, filePath(h10), 128, 256,
                new SourceMetadata(List.of(new SourceMetadata.SourceFile(
                        "data/read-10.dat", 256, 10_010L, "fk-10")))));
        store.saveSnapshot(s10);
        store.saveSnapshot(snapshot(20));

        SnapshotStore shortTimeoutWriter = new SnapshotStore(
                root, new IndexStore(root.resolve("index.db")), new BlobMaintenance(root), 200L);
        SnapshotStore waitingWriter = new SnapshotStore(root);

        Process child = startReader("hold-lock");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            BufferedReader output = new BufferedReader(new InputStreamReader(child.getInputStream()));
            assertEquals("READY", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));
            child.getOutputStream().write(1);
            child.getOutputStream().flush();
            assertEquals("LOCKED", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));

            // 外部进程持有共享读锁期间，本进程冷帧共享读必须并发成功
            SnapshotManifest concurrentRead = waitingWriter.loadSnapshot(10L);
            assertNotNull(concurrentRead);
            assertEquals(10_010L, concurrentRead.getExtraFiles().getFirst().getSourceMetadata().files().getFirst().modifiedMillis());

            // 外部进程持有共享读锁期间，本进程写锁必须等待超时失败
            long start = System.nanoTime();
            assertThrows(RepositoryBusyException.class, shortTimeoutWriter::beginWrite);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMillis >= 150L, "Writer must wait for shared read lock timeout, waited " + elapsedMillis + "ms");

            // 排队的写会话等待外部读锁释放后完成提交
            Future<?> queuedWrite = pool.submit(() -> {
                waitingWriter.saveSnapshot(snapshot(30));
                return null;
            });
            try {
                assertThrows(TimeoutException.class, () -> queuedWrite.get(150, TimeUnit.MILLISECONDS));
            } finally {
                child.getOutputStream().write(1);
                child.getOutputStream().flush();
            }
            queuedWrite.get(10, TimeUnit.SECONDS);
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
            assertEquals(3, new SnapshotStore(root).listSnapshots().size());
        } finally {
            child.destroyForcibly();
            child.waitFor(10, TimeUnit.SECONDS);
            pool.shutdownNow();
        }
    }

    @Test
    void terminatedReaderProcessReleasesSharedReadLock() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        store.saveSnapshot(snapshot(10));
        store.saveSnapshot(snapshot(20));

        SnapshotStore shortTimeoutWriter = new SnapshotStore(
                root, new IndexStore(root.resolve("index.db")), new BlobMaintenance(root), 200L);
        Process child = startReader("hold-lock");
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            try {
                BufferedReader output = new BufferedReader(new InputStreamReader(child.getInputStream()));
                assertEquals("READY", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));
                child.getOutputStream().write(1);
                child.getOutputStream().flush();
                assertEquals("LOCKED", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));
                assertThrows(RepositoryBusyException.class, shortTimeoutWriter::beginWrite);

                child.destroyForcibly();
                assertTrue(child.waitFor(10, TimeUnit.SECONDS));
                pool.submit(() -> {
                    store.saveSnapshot(snapshot(30));
                    return null;
                }).get(10, TimeUnit.SECONDS);
                assertEquals(3, new SnapshotStore(root).listSnapshots().size());
            } finally {
                child.destroyForcibly();
            }
        }
    }

    @Test
    void crossProcessConcurrentColdReadsAndWritesSucceedWithoutConflict() throws Exception {
        SnapshotStore store = new SnapshotStore(root);
        for (int i = 10; i <= 30; i += 10) {
            SnapshotManifest m = snapshot(i);
            String h = hexFor("xp-loop-" + i);
            m.addExtraFile(new FileEntry("data/loop-" + i + ".dat", h, filePath(h), 128L + i, 256L + i,
                    new SourceMetadata(List.of(new SourceMetadata.SourceFile(
                            "data/loop-" + i + ".dat", 256L + i, 10_000L + i, "fk-" + i)))));
            store.saveSnapshot(m);
        }

        Process child = startReader("read-loop", "80", "10", "20", "10000");
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            try {
                BufferedReader output = new BufferedReader(new InputStreamReader(child.getInputStream()));
                assertEquals("READY", pool.submit(output::readLine).get(10, TimeUnit.SECONDS));
                child.getOutputStream().write(1);
                child.getOutputStream().flush();

                for (int i = 40; i < 65; i++) {
                    SnapshotManifest m = snapshot(i);
                    String h = hexFor("xp-dyn-" + i);
                    m.addExtraFile(new FileEntry("data/dyn.dat", h, filePath(h), 64, 128,
                            new SourceMetadata(List.of(new SourceMetadata.SourceFile(
                                    "data/dyn.dat", 128, 20_000L + i, "fk-dyn")))));
                    store.saveSnapshot(m);
                    store.setPinned(10L, i % 2 == 0);
                    if (i >= 42) {
                        store.deleteSnapshot(i - 2L);
                    }
                }
                assertTrue(child.waitFor(30, TimeUnit.SECONDS));
                assertEquals(0, child.exitValue());
            } finally {
                child.destroyForcibly();
                child.waitFor(10, TimeUnit.SECONDS);
            }
        }
        assertDoesNotThrow(store::verifyIndex);
    }

    private Process startWriter() throws Exception {
        String classpath = System.getProperty("foldbackup.testClasspath");
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, SnapshotWriterProcess.class.getName(), root.toString(), snapshot(1).getSnapshotId())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private Process startReader(String... readerArgs) throws Exception {
        String classpath = System.getProperty("foldbackup.testClasspath");
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(SnapshotReaderProcess.class.getName());
        cmd.add(readerArgs[0]);
        cmd.add(root.toString());
        for (int i = 1; i < readerArgs.length; i++) {
            cmd.add(readerArgs[i]);
        }
        return new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }
}
