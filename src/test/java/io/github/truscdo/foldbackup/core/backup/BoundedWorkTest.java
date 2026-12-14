package io.github.truscdo.foldbackup.core.backup;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class BoundedWorkTest {
    @Test void fullWindowBackpressuresProducerAndCloseInterruptsWorkers() throws Exception {
        CountDownLatch entered=new CountDownLatch(1), release=new CountDownLatch(1), attemptingThird=new CountDownLatch(1);
        AtomicBoolean submittedThird=new AtomicBoolean(); AtomicInteger collected=new AtomicInteger();
        try(var producer=Executors.newSingleThreadExecutor()) {
            Future<?> task=producer.submit(()-> {
                try(var work=new BoundedWork<Integer>(1, value->collected.incrementAndGet())) {
                    work.submit(()->{ entered.countDown(); release.await(); return 1; });
                    work.submit(()->2); attemptingThird.countDown(); work.submit(()->3); submittedThird.set(true); work.finish();
                } catch(IOException e) { throw new RuntimeException(e); }
            });
            assertTrue(entered.await(5,TimeUnit.SECONDS)); assertTrue(attemptingThird.await(5,TimeUnit.SECONDS));
            assertFalse(submittedThird.get()); release.countDown(); task.get(5,TimeUnit.SECONDS); assertEquals(3,collected.get());
        } finally { release.countDown(); }
        CountDownLatch worker=new CountDownLatch(1), interrupted=new CountDownLatch(1);
        try(var work=new BoundedWork<Integer>(1,value->{})) {
            work.submit(()->{ worker.countDown(); try { new CountDownLatch(1).await(); } catch(InterruptedException e) { interrupted.countDown(); throw e; } return 0; });
            assertTrue(worker.await(5,TimeUnit.SECONDS));
        }
        assertEquals(0,interrupted.getCount());
    }

    @Test void propagatesIoRuntimeAndErrorCausesDirectly() {
        IOException io = new IOException("disk failure");
        try (var work = new BoundedWork<Integer>(1, value -> {})) {
            assertSame(io, assertThrows(IOException.class, () -> {
                work.submit(() -> { throw io; });
                work.finish();
            }));
        }

        IllegalStateException runtime = new IllegalStateException("bug");
        try (var work = new BoundedWork<Integer>(1, value -> {})) {
            assertSame(runtime, assertThrows(IllegalStateException.class, () -> {
                work.submit(() -> { throw runtime; });
                work.finish();
            }));
        }

        AssertionError error = new AssertionError("oom-like error");
        try (var work = new BoundedWork<Integer>(1, value -> {})) {
            assertSame(error, assertThrows(AssertionError.class, () -> {
                work.submit(() -> { throw error; });
                work.finish();
            }));
        }
    }

    @Test void slowHeadTaskDoesNotStallSubsequentTasksOnOtherWorkers() throws Exception {
        CountDownLatch headEntered = new CountDownLatch(1);
        CountDownLatch releaseHead = new CountDownLatch(1);
        AtomicInteger collectedFast = new AtomicInteger();
        CountDownLatch fastCollected = new CountDownLatch(5);

        try (var producer = Executors.newSingleThreadExecutor()) {
            Future<?> run = producer.submit(() -> {
                try (var work = new BoundedWork<Integer>(BackupResourceBudget.quotaOf(2, 100), value -> {
                    if (value != 0) {
                        collectedFast.incrementAndGet();
                        fastCollected.countDown();
                    }
                })) {
                    work.submit(() -> {
                        headEntered.countDown();
                        releaseHead.await();
                        return 0;
                    });
                    assertTrue(headEntered.await(5, TimeUnit.SECONDS));
                    for (int i = 1; i <= 5; i++) {
                        int id = i;
                        work.submit(() -> id);
                    }
                    work.finish();
                } catch (IOException | InterruptedException e) {
                    throw new RuntimeException(e);
                }
            });

            // 窗口容量为 4，若存在队头阻塞，第 5、6 个任务永远无法在 head 释放前提交和完成
            assertTrue(fastCollected.await(5, TimeUnit.SECONDS),
                    "other worker must keep draining tasks while head task is blocked");
            assertEquals(5, collectedFast.get());
            releaseHead.countDown();
            run.get(5, TimeUnit.SECONDS);
        } finally {
            releaseHead.countDown();
        }
    }

    @Test void fastTaskFailurePropagatesImmediatelyWithoutWaitingForBlockedHead() throws Exception {
        CountDownLatch headEntered = new CountDownLatch(1);
        CountDownLatch headInterrupted = new CountDownLatch(1);
        IOException boom = new IOException("fast-task-boom");

        try (var work = new BoundedWork<Integer>(BackupResourceBudget.quotaOf(2, 100), value -> {})) {
            work.submit(() -> {
                headEntered.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    headInterrupted.countDown();
                    throw e;
                }
                return 0;
            });
            assertTrue(headEntered.await(5, TimeUnit.SECONDS));
            work.submit(() -> {
                throw boom;
            });
            assertSame(boom, assertThrows(IOException.class, work::finish));
        }
        assertEquals(0, headInterrupted.getCount(), "closing BoundedWork after fast failure must interrupt blocked head");
    }
}
