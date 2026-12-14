package io.github.truscdo.foldbackup.core.backup;

import io.github.truscdo.foldbackup.core.Rethrow;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.*;

/** Completion-ordered collection with a bounded in-flight window; only the caller collects results. */
final class BoundedWork<T> implements AutoCloseable {
    @FunctionalInterface interface Collector<T> { void accept(T value) throws IOException; }
    private final ExecutorService executor;
    private final CompletionService<T> completion;
    private final Set<Future<T>> pending = new HashSet<>();
    private final int capacity;
    private final Collector<T> collector;
    BoundedWork(int workers, Collector<T> collector) {
        this(BackupResourceBudget.quotaOf(workers, Integer.MAX_VALUE), collector);
    }

    BoundedWork(BackupResourceBudget.RegionQuota quota, Collector<T> collector) {
        executor = Executors.newFixedThreadPool(quota.workers());
        completion = new ExecutorCompletionService<>(executor);
        capacity = quota.inFlightWindow();
        this.collector = collector;
    }
    void submit(Callable<T> task) throws IOException {
        if (pending.size() >= capacity) collect();
        pending.add(completion.submit(task));
    }
    void finish() throws IOException { while (!pending.isEmpty()) collect(); }
    private void collect() throws IOException {
        Future<T> completed;
        try {
            completed = completion.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Scan interrupted", e);
        }
        pending.remove(completed);
        collector.accept(Rethrow.awaitIo(completed, "Scan interrupted", "Scan failed"));
    }
    public void close() {
        for (var future : pending) future.cancel(true);
        executor.shutdownNow();
        // Repository lock must outlive all writers.
        boolean interrupted = Thread.interrupted();
        while (!executor.isTerminated()) {
            try { executor.awaitTermination(1, TimeUnit.SECONDS); }
            catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
