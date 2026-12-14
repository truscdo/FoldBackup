package io.github.truscdo.foldbackup.core.cleanup;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class WriteSpaceBudgetTest {
    @Test
    void reservesTemporaryWriteAndIndexSpaceAndFailureIsSticky() throws Exception {
        AtomicLong free = new AtomicLong(WriteSpaceBudget.SAFETY_BYTES + 10000);
        var budget = new WriteSpaceBudget(free::get, 1000, 0);
        budget.beforeWrite(100);
        free.set(WriteSpaceBudget.SAFETY_BYTES);
        IOException error = assertThrows(IOException.class, () -> budget.beforeWrite(100));
        free.set(Long.MAX_VALUE);
        assertSame(error, assertThrows(IOException.class, budget::check));
    }

    @Test
    void singleBlobLargerThanBudgetFailsBeforeWriting() {
        var budget = new WriteSpaceBudget(() -> Long.MAX_VALUE, 0, 100);
        assertThrows(IOException.class, () -> budget.beforeWrite(101));
    }

    @Test
    void writeFailureCannotBeSwallowedByScan() {
        var budget = new WriteSpaceBudget(() -> Long.MAX_VALUE, 0, 0);
        IOException error = new IOException("disk write failed");
        budget.fail(error);
        assertSame(error, assertThrows(IOException.class, budget::check));
    }

    @Test
    void failedFreeSpaceQueryAndOverflowAreErrors() {
        var failed = new WriteSpaceBudget(() -> {
            throw new IOException("probe failed");
        }, 0, 0);
        assertThrows(IOException.class, failed::check);
        var overflow = new WriteSpaceBudget(() -> Long.MAX_VALUE, 0, 0);
        assertThrows(IOException.class, () -> overflow.beforeWrite(Long.MAX_VALUE));
    }

    @Test
    void beforeBlockThrottlesHighHeadroomProbesAndDetectsLowHeadroomImmediately() throws Exception {
        AtomicLong free = new AtomicLong(128L * 1024 * 1024);
        java.util.concurrent.atomic.AtomicInteger probes = new java.util.concurrent.atomic.AtomicInteger();
        var budget = new WriteSpaceBudget(() -> {
            probes.incrementAndGet();
            return free.get();
        }, 0, 0);

        budget.beginBlob();
        assertEquals(1, probes.get());
        for (int i = 1; i <= 16; i++) {
            budget.beforeBlock(i * 65536L, 65536L);
        }
        assertEquals(1, probes.get(), "high-headroom small blocks must stay within cached window");
        budget.checkCommitSpace();
        assertEquals(1, probes.get());

        // 达到 4 MiB 累计阈值时立即刷新探测
        budget.beforeBlock(4L * 1024 * 1024, 4L * 1024 * 1024);
        assertEquals(2, probes.get());

        // 切换到低余量（< 16 MiB）：每次 write 均立即重探真实可用空间
        AtomicLong tightFree = new AtomicLong(WriteSpaceBudget.SAFETY_BYTES + 8192);
        java.util.concurrent.atomic.AtomicInteger tightProbes = new java.util.concurrent.atomic.AtomicInteger();
        var tight = new WriteSpaceBudget(() -> {
            tightProbes.incrementAndGet();
            return tightFree.get();
        }, 0, 0);
        tight.beginBlob();
        assertEquals(1, tightProbes.get());
        tightFree.set(WriteSpaceBudget.SAFETY_BYTES + 4096);
        assertThrows(IOException.class, () -> tight.beforeBlock(1024, 1024));
        assertEquals(2, tightProbes.get());
        assertThrows(IOException.class, tight::checkFailed);
    }

    @Test
    void timeIntervalElapsedTriggersFreshSpaceProbeEvenBelowByteThreshold() throws Exception {
        AtomicLong free = new AtomicLong(128L * 1024 * 1024);
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        java.util.concurrent.atomic.AtomicInteger probes = new java.util.concurrent.atomic.AtomicInteger();
        var budget = new WriteSpaceBudget(() -> {
            probes.incrementAndGet();
            return free.get();
        }, 0, 0, clock::get);

        budget.beginBlob();
        assertEquals(1, probes.get());

        // 未到 200ms 且未超 4 MiB：保持缓存不重探
        clock.addAndGet(WriteSpaceBudget.PROBE_INTERVAL_NANOS - 1);
        budget.beforeBlock(4096, 4096);
        assertEquals(1, probes.get());

        // 达到 200ms 阈值：即使仅写 1 字节也重探，并立即感知外部可用空间跌破安全线
        clock.addAndGet(1);
        free.set(WriteSpaceBudget.SAFETY_BYTES);
        assertThrows(IOException.class, () -> budget.beforeBlock(4097, 1));
        assertEquals(2, probes.get());
    }
}
