package io.github.truscdo.foldbackup.core.store;

import io.github.truscdo.foldbackup.core.format.ZstdStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class StreamingBlobTest {
    @TempDir Path temp;
    @Test void duplicateSessionsCommitOnceAndCleanup() throws Exception {
        BlobStore blobs=new BlobStore(temp,3);
        try (var pool=Executors.newFixedThreadPool(4)) {
            var tasks=new java.util.ArrayList<Future<BlobStore.Commit>>();
            for(int i=0;i<8;i++) tasks.add(pool.submit(() -> {
                try(var session=blobs.newWriteSession()) {
                    var summary=ZstdStream.write(new ByteArrayInputStream(new byte[65536]),session.output(),3);
                    return session.commit(summary.hash(),"zst");
                }
            }));
            int created=0;
            for(var task:tasks) if(task.get().created()) created++;
            assertEquals(1,created);
        }
        try(var files=Files.walk(temp)) { assertTrue(files.noneMatch(p->p.toString().endsWith(".wip"))); }
    }
    @Test void cumulativeSizeLimitIsStickyAndCancelledSessionLeavesNoBlob() throws Exception {
        BlobStore blobs=new BlobStore(temp,3);
        try(var scope=blobs.beginBackupWrites(0,100)) {
            try(var session=blobs.newWriteSession()) {
                session.output().write(new byte[60]);
                assertThrows(IOException.class,()->session.output().write(new byte[60]));
                assertThrows(IOException.class,scope::check);
                assertThrows(IOException.class,()->session.commit("ab1234567890abcd","lrh"));
            }
        }
        try(var files=Files.walk(temp)) { assertEquals(0,files.filter(Files::isRegularFile).count()); }
    }

    @Test void writeScopeTracksPositionRecoversDeletedBucketAndChecksRegularFileSize() throws Exception {
        BlobStore blobs = new BlobStore(temp, 3);
        assertEquals(-1L, blobs.regularFileSize("blobs/aa/missing.zst"));
        Files.createDirectories(temp.resolve("blobs/ab"));
        assertEquals(-1L, blobs.regularFileSize("blobs/ab"));

        String hash1 = "0123456789abcdef0123456789abcdef";
        String hash2 = "ff23456789abcdef0123456789abcdef";
        try (var scope = blobs.beginBackupWrites(0, 0)) {
            try (var s1 = blobs.newWriteSession()) {
                var ch = s1.channel();
                ch.write(java.nio.ByteBuffer.wrap(new byte[100]));
                assertEquals(100L, ch.position());
                assertEquals(100L, ch.size());
                ch.position(20L);
                ch.write(java.nio.ByteBuffer.wrap(new byte[10]));
                assertEquals(30L, ch.position());
                assertEquals(100L, ch.size());
                ch.truncate(50L);
                assertEquals(30L, ch.position());
                assertEquals(50L, ch.size());
                ch.position(0L);
                var readBuf = java.nio.ByteBuffer.allocate(16);
                assertEquals(16, ch.read(readBuf));
                assertEquals(16L, ch.position());
                var c1 = s1.commit(hash1, "zst");
                assertTrue(c1.created());
                assertEquals(50L, c1.size());
                assertEquals(50L, blobs.regularFileSize(c1.path()));
            }
            // 同作用域内写入同一分桶，再删除分桶目录模拟外部移除，验证提交自动恢复重建
            try (var s2 = blobs.newWriteSession()) {
                s2.output().write(new byte[32]);
                var c2 = s2.commit(hash2, "zst");
                assertTrue(c2.created());
            }
            Files.delete(temp.resolve("blobs/ff/" + hash2 + ".zst"));
            Files.delete(temp.resolve("blobs/ff"));
            try (var s3 = blobs.newWriteSession()) {
                s3.output().write(new byte[40]);
                var c3 = s3.commit("ff999999999999999999999999999999", "zst");
                assertTrue(c3.created());
                assertEquals(40L, blobs.regularFileSize(c3.path()));
            }
        }
    }

    @Test void concurrentSessionsInsideSharedWriteScopeHandleMultipleBucketsAndDuplicateContent() throws Exception {
        BlobStore blobs = new BlobStore(temp, 3);
        try (var scope = blobs.beginBackupWrites(0, 0);
             var pool = Executors.newFixedThreadPool(8)) {
            String[] hashes = {
                    "00aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    "0faaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    "80aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    "ffaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            };
            var tasks = new java.util.ArrayList<Future<BlobStore.Commit>>();
            for (int i = 0; i < 24; i++) {
                int idx = i;
                tasks.add(pool.submit(() -> {
                    byte[] data = new byte[4096];
                    java.util.Arrays.fill(data, (byte) (idx % hashes.length));
                    try (var session = blobs.newWriteSession()) {
                        var summary = ZstdStream.write(new ByteArrayInputStream(data), session.output(), 3);
                        return session.commit(hashes[idx % hashes.length], "zst");
                    }
                }));
            }
            int created = 0;
            for (var task : tasks) {
                if (task.get().created()) {
                    created++;
                }
            }
            assertEquals(hashes.length, created);
            scope.check();
        }
        try (var files = Files.walk(temp)) {
            assertTrue(files.noneMatch(p -> p.toString().endsWith(".wip")));
        }
    }
}
