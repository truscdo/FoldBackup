package io.github.truscdo.foldbackup.core.cleanup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongSupplier;

/** 写入期间只监测，不运行 GC。失败状态一旦触发即保持不变，扫描器不能吞掉写入失败后提交快照。 */
public final class WriteSpaceBudget {
    public static final long SAFETY_BYTES = 1024L * 1024;
    static final long PROBE_INTERVAL_BYTES = 4L * 1024 * 1024;
    static final long PROBE_INTERVAL_NANOS = 200_000_000L;
    static final long LOW_HEADROOM_MARGIN_BYTES = 16L * 1024 * 1024;

    @FunctionalInterface public interface SpaceProbe { long usableBytes() throws IOException; }

    private final SpaceProbe space;
    private final long maxBlobBytes;
    private final LongSupplier nanoClock;
    private long reserveBytes;
    private volatile IOException failure;
    private long cachedUsableBytes = -1L;
    private long lastProbeNanos;
    private long bytesSinceLastProbe;

    public WriteSpaceBudget(Path root, long indexBytes, long maxBlobBytes) {
        this(() -> Files.getFileStore(root).getUsableSpace(), indexBytes, maxBlobBytes, System::nanoTime);
    }

    public WriteSpaceBudget(SpaceProbe space, long indexBytes, long maxBlobBytes) {
        this(space, indexBytes, maxBlobBytes, System::nanoTime);
    }

    WriteSpaceBudget(SpaceProbe space, long indexBytes, long maxBlobBytes, LongSupplier nanoClock) {
        if (indexBytes < 0 || maxBlobBytes < 0) throw new IllegalArgumentException("Negative write budget");
        this.space = space;
        this.reserveBytes = Math.addExact(SAFETY_BYTES, indexBytes);
        this.maxBlobBytes = maxBlobBytes;
        this.nanoClock = nanoClock;
    }

    /** Lock-free check for whether any writer has already recorded a sticky failure. */
    public void checkFailed() throws IOException {
        IOException error = failure;
        if (error != null) throw error;
    }

    public synchronized void beforeWrite(long bytes) throws IOException {
        checkFailed();
        try {
            if (bytes < 0 || (maxBlobBytes > 0 && bytes > maxBlobBytes))
                throw new IOException("Single blob cannot fit repository capacity budget: " + bytes);
            // New entries grow the pending index; exact serialized size is checked again at commit.
            reserveBytes = Math.addExact(reserveBytes, 4096);
            long required = Math.addExact(bytes, reserveBytes);
            if (probeUsableBytes() < required)
                throw new IOException("Insufficient write space; requires " + required + " bytes including index reserve");
        } catch (IOException | ArithmeticException e) {
            fail(e instanceof IOException io ? io : new IOException("Write budget overflow", e));
            checkFailed();
        }
    }

    public synchronized void check() throws IOException {
        checkFailed();
        try {
            if (probeUsableBytes() < reserveBytes)
                throw new IOException("Insufficient remaining space for index commit: " + reserveBytes);
        } catch (IOException e) {
            fail(e);
            throw e;
        }
    }

    /** One reservation per output, independent of the number of buffer writes. */
    public synchronized void beginBlob() throws IOException {
        checkFailed();
        try {
            reserveBytes = Math.addExact(reserveBytes, 4096);
            checkThrottledSpace(0L,
                    "Insufficient write space; requires " + reserveBytes + " bytes including index reserve");
        } catch (IOException | ArithmeticException e) {
            fail(e instanceof IOException io ? io : new IOException("Write budget overflow", e));
            checkFailed();
        }
    }

    public synchronized void beforeBlock(long totalBytes, long growth) throws IOException {
        checkFailed();
        try {
            if (totalBytes < 0 || growth < 0 || (maxBlobBytes > 0 && totalBytes > maxBlobBytes))
                throw new IOException("Single blob cannot fit repository capacity budget: " + totalBytes);
            checkThrottledSpace(growth, "Insufficient write space for next block");
        } catch (IOException | ArithmeticException e) {
            fail(e instanceof IOException io ? io : new IOException("Write budget overflow", e));
            checkFailed();
        }
    }

    /** Verifies failure state and throttled space budget before committing a written blob. */
    public synchronized void checkCommitSpace() throws IOException {
        checkFailed();
        try {
            checkThrottledSpace(0L, "Insufficient remaining space for index commit: " + reserveBytes);
        } catch (IOException | ArithmeticException e) {
            fail(e instanceof IOException io ? io : new IOException("Write budget overflow", e));
            checkFailed();
        }
    }

    private void checkThrottledSpace(long growth, String insufficientMessage) throws IOException {
        long required = Math.addExact(reserveBytes, growth);
        long now = nanoClock.getAsLong();
        boolean shouldProbe = cachedUsableBytes < 0
                || growth >= PROBE_INTERVAL_BYTES
                || bytesSinceLastProbe >= PROBE_INTERVAL_BYTES
                || (now - lastProbeNanos) >= PROBE_INTERVAL_NANOS
                || cachedUsableBytes < required
                || (cachedUsableBytes - required) < LOW_HEADROOM_MARGIN_BYTES;
        long usable;
        if (shouldProbe) {
            usable = probeUsableBytes(now);
        } else {
            cachedUsableBytes = Math.max(0L, cachedUsableBytes - growth);
            bytesSinceLastProbe += growth;
            usable = cachedUsableBytes;
        }
        if (usable < required) {
            throw new IOException(insufficientMessage);
        }
    }

    private long probeUsableBytes() throws IOException {
        return probeUsableBytes(nanoClock.getAsLong());
    }

    private long probeUsableBytes(long now) throws IOException {
        long usable = space.usableBytes();
        cachedUsableBytes = usable;
        lastProbeNanos = now;
        bytesSinceLastProbe = 0L;
        return usable;
    }

    public synchronized void fail(IOException error) { if (failure == null) failure = error; }
}
