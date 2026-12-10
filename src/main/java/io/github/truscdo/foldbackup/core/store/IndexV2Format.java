package io.github.truscdo.foldbackup.core.store;

import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;
import io.github.truscdo.foldbackup.core.StreamingHash;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * {@code index.db} v2 二进制封包格式、70 字节文件头、流式校验和封装及通用有序字典/差量序列编解码器。
 */
final class IndexV2Format {

    static final byte[] MAGIC = {'M', 'C', 'B', 'I'};
    static final int PREFIX_SIZE = 5;
    static final int VERSION_V1 = 1;
    static final int VERSION_V2 = 2;

    static final int HEADER_SIZE = 70;
    static final int CHECKSUM_SIZE = 8;
    static final int ENVELOPE_OVERHEAD = HEADER_SIZE + CHECKSUM_SIZE * 2; // 86 B

    static final int FLAG_HOT_ZSTD = 1 << 0;
    static final int FLAG_COLD_ZSTD = 1 << 1;
    static final int VALID_FLAGS_MASK = FLAG_HOT_ZSTD | FLAG_COLD_ZSTD;

    static final int ZSTD_LEVEL = 3;

    /** 热帧空载荷最小字节数：pathCount(4) + blobCount(4) + mappingCount(4) + snapshotCount(4)。 */
    static final long HOT_MIN_UNCOMPRESSED = 16L;
    /** 冷帧空载荷最小字节数：auxPathCount(4) + fileKeyCount(4) + sourceMetaCount(4) + histSnapCount(4) + overrideCount(4)。 */
    static final long COLD_MIN_UNCOMPRESSED = 20L;

    /** 动态数组安全初始容量上限（防止未校验计数导致预分配 OOM）。 */
    static final int SAFE_INITIAL_CAP = 4096;

    static final int SEQ_MODE_FULL = 0;
    static final int SEQ_MODE_DELTA = 1;
    static final int DELTA_OP_COPY = 0;
    static final int DELTA_OP_LITERAL = 1;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private IndexV2Format() {}

    /** 已校验的 70 字节明文头信息及三元组标识。 */
    record HeaderInfo(
            byte[] rawHeader,
            int flags,
            long generation,
            long fileIdHi,
            long fileIdLo,
            long hotUncompressedLen,
            long hotCompressedLen,
            long coldUncompressedLen,
            long coldCompressedLen,
            long fileSize
    ) {
        boolean sameIdentity(HeaderInfo other) {
            return other != null
                    && generation == other.generation
                    && fileIdHi == other.fileIdHi
                    && fileIdLo == other.fileIdLo
                    && fileSize == other.fileSize;
        }

        boolean hotCompressed() {
            return (flags & FLAG_HOT_ZSTD) != 0;
        }

        boolean coldCompressed() {
            return (flags & FLAG_COLD_ZSTD) != 0;
        }

        long hotFrameOffset() {
            return HEADER_SIZE;
        }

        long coldFrameOffset() {
            return Math.addExact(Math.addExact((long) HEADER_SIZE, hotCompressedLen), CHECKSUM_SIZE);
        }
    }

    /** 帧编码结果。 */
    record EncodedFrame(byte[] payload, long uncompressedLen, boolean compressed) {}

    // ──────────────────────────────────────────────
    // 文件头编解码与校验
    // ──────────────────────────────────────────────

    static HeaderInfo parseHeader(byte[] header70, long fileSize) throws IOException {
        if (header70.length != HEADER_SIZE) {
            throw new IOException("Invalid v2 header length: " + header70.length);
        }
        if (header70[0] != 'M' || header70[1] != 'C' || header70[2] != 'B' || header70[3] != 'I') {
            throw new IOException("Invalid index.db magic");
        }
        int version = header70[4] & 0xff;
        if (version != VERSION_V2) {
            throw new IOException("Unsupported v2 header version: " + version);
        }
        int flags = header70[5] & 0xff;
        if ((flags & ~VALID_FLAGS_MASK) != 0) {
            throw new IOException("Invalid v2 header flags: 0x" + Integer.toHexString(flags));
        }

        ByteBuffer buf = ByteBuffer.wrap(header70).order(ByteOrder.BIG_ENDIAN);
        buf.position(6);
        long generation = buf.getLong();
        long fileIdHi = buf.getLong();
        long fileIdLo = buf.getLong();
        long hotUncompressedLen = buf.getLong();
        long hotCompressedLen = buf.getLong();
        long coldUncompressedLen = buf.getLong();
        long coldCompressedLen = buf.getLong();
        long storedChecksum = buf.getLong();

        long computedChecksum = xxh3_64(header70, 0, 62);
        if (storedChecksum != computedChecksum) {
            throw new IOException("Corrupt index.db v2 header: checksum mismatch");
        }
        if (generation < 1) {
            throw new IOException("Invalid v2 header generation: " + generation);
        }
        if (hotUncompressedLen < HOT_MIN_UNCOMPRESSED || coldUncompressedLen < COLD_MIN_UNCOMPRESSED) {
            throw new IOException("Invalid v2 frame uncompressed length below minimum");
        }
        boolean hotComp = (flags & FLAG_HOT_ZSTD) != 0;
        boolean coldComp = (flags & FLAG_COLD_ZSTD) != 0;
        if (hotComp ? hotCompressedLen < 1 : hotCompressedLen != hotUncompressedLen) {
            throw new IOException("Invalid v2 hot frame length: compressed=" + hotCompressedLen
                    + ", uncompressed=" + hotUncompressedLen);
        }
        if (coldComp ? coldCompressedLen < 1 : coldCompressedLen != coldUncompressedLen) {
            throw new IOException("Invalid v2 cold frame length: compressed=" + coldCompressedLen
                    + ", uncompressed=" + coldUncompressedLen);
        }
        long expectedFileSize;
        try {
            expectedFileSize = Math.addExact(Math.addExact(hotCompressedLen, coldCompressedLen), ENVELOPE_OVERHEAD);
        } catch (ArithmeticException e) {
            throw new IOException("Invalid v2 header frame lengths overflow", e);
        }
        if (expectedFileSize != fileSize) {
            throw new IOException("Corrupt index.db v2 size mismatch: expected "
                    + expectedFileSize + " bytes, got " + fileSize);
        }
        return new HeaderInfo(header70.clone(), flags, generation, fileIdHi, fileIdLo,
                hotUncompressedLen, hotCompressedLen, coldUncompressedLen, coldCompressedLen, fileSize);
    }

    static HeaderInfo buildHeader(long generation, boolean hotCompressed, long hotUncompressedLen, long hotCompressedLen,
                                  boolean coldCompressed, long coldUncompressedLen, long coldCompressedLen)
            throws IOException {
        if (generation < 1) {
            throw new IOException("Invalid generation: " + generation);
        }
        int flags = (hotCompressed ? FLAG_HOT_ZSTD : 0) | (coldCompressed ? FLAG_COLD_ZSTD : 0);
        long fileIdHi = RANDOM.nextLong();
        long fileIdLo = RANDOM.nextLong();
        long fileSize;
        try {
            fileSize = Math.addExact(Math.addExact(hotCompressedLen, coldCompressedLen), ENVELOPE_OVERHEAD);
        } catch (ArithmeticException e) {
            throw new IOException("Index file size overflow", e);
        }

        byte[] raw = new byte[HEADER_SIZE];
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
        buf.put(MAGIC);
        buf.put((byte) VERSION_V2);
        buf.put((byte) flags);
        buf.putLong(generation);
        buf.putLong(fileIdHi);
        buf.putLong(fileIdLo);
        buf.putLong(hotUncompressedLen);
        buf.putLong(hotCompressedLen);
        buf.putLong(coldUncompressedLen);
        buf.putLong(coldCompressedLen);
        long checksum = xxh3_64(raw, 0, 62);
        buf.putLong(checksum);

        return new HeaderInfo(raw, flags, generation, fileIdHi, fileIdLo,
                hotUncompressedLen, hotCompressedLen, coldUncompressedLen, coldCompressedLen, fileSize);
    }

    static long xxh3_64(byte[] data, int off, int len) {
        var h = new StreamingHash.Hash64(0L);
        h.update(data, off, len);
        return h.digest();
    }

    static long frameChecksum(byte[] header70, byte[] framePayload) {
        var h = new StreamingHash.Hash64(0L);
        h.update(header70, 0, HEADER_SIZE);
        h.update(framePayload, 0, framePayload.length);
        return h.digest();
    }

    // ──────────────────────────────────────────────
    // 压缩帧封装与受限校验流
    // ──────────────────────────────────────────────

    @FunctionalInterface
    interface FramePayloadWriter {
        void write(DataOutputStream out) throws IOException;
    }

    static EncodedFrame encodeZstdFrame(FramePayloadWriter writer) throws IOException {
        var compressedOut = new ByteArrayOutputStream(8192);
        var counter = new CountingOutputStream(OutputStream.nullOutputStream());
        try (var zstd = new ZstdOutputStream(nonClosing(compressedOut), ZSTD_LEVEL)) {
            zstd.setChecksum(false);
            var tee = new TeeCountingOutputStream(zstd, counter);
            try (var dataOut = new DataOutputStream(tee)) {
                writer.write(dataOut);
                dataOut.flush();
            }
        }
        return new EncodedFrame(compressedOut.toByteArray(), counter.count, true);
    }

    static final class FrameReader implements AutoCloseable {
        private final InputStream rawStream;
        private final BoundedHashingInputStream bounded;
        private final CountingInputStream counting;
        private final StreamingHash.Hash64 hash;
        private final long expectedUncompressed;
        private final String frameName;
        private final SafeDataReader data;
        private boolean closed;

        FrameReader(InputStream rawStream, byte[] header70, long compressedLen,
                    long expectedUncompressed, boolean compressed, String frameName) throws IOException {
            this.rawStream = rawStream;
            this.expectedUncompressed = expectedUncompressed;
            this.frameName = frameName;
            this.hash = new StreamingHash.Hash64(0L);
            this.hash.update(header70, 0, HEADER_SIZE);
            this.bounded = new BoundedHashingInputStream(rawStream, compressedLen, hash, frameName);
            InputStream payload = compressed ? new ZstdInputStream(bounded) : bounded;
            this.counting = new CountingInputStream(payload);
            this.data = new SafeDataReader(counting);
        }

        SafeDataReader data() {
            return data;
        }

        /** 验证区段读完后无多余解压数据、受限压缩流归零、解压字节数一致且紧随其后的 8B 校验和匹配。 */
        void finishAndVerifyChecksum() throws IOException {
            if (counting.read() != -1) {
                throw new IOException(frameName + ": trailing uncompressed data");
            }
            if (counting.count != expectedUncompressed) {
                throw new IOException(frameName + ": uncompressed size mismatch (expected "
                        + expectedUncompressed + ", got " + counting.count + ")");
            }
            counting.close();
            if (bounded.remaining != 0) {
                throw new IOException(frameName + ": trailing compressed bytes (" + bounded.remaining + " remaining)");
            }
            byte[] checksumBytes = new byte[CHECKSUM_SIZE];
            readFullyRaw(rawStream, checksumBytes, frameName + ".checksum");
            long stored = ByteBuffer.wrap(checksumBytes).order(ByteOrder.BIG_ENDIAN).getLong();
            long computed = hash.digest();
            if (stored != computed) {
                throw new IOException(frameName + ": checksum mismatch");
            }
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                counting.close();
            }
        }
    }

    static void readFullyRaw(InputStream in, byte[] dst, String field) throws IOException {
        readFullyRaw(in, dst, 0, dst.length, field);
    }

    static void readFullyRaw(InputStream in, byte[] dst, int offset, int len, String field) throws IOException {
        int off = offset;
        int end = offset + len;
        while (off < end) {
            int n = in.read(dst, off, end - off);
            if (n < 0) {
                throw new EOFException(field + ": truncated");
            }
            off += n;
        }
    }

    private static OutputStream nonClosing(OutputStream out) {
        return new FilterOutputStream(out) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                out.flush();
            }
        };
    }

    private static final class TeeCountingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private final CountingOutputStream counter;

        TeeCountingOutputStream(OutputStream delegate, CountingOutputStream counter) {
            this.delegate = delegate;
            this.counter = counter;
        }

        @Override
        public void write(int b) throws IOException {
            delegate.write(b);
            counter.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            delegate.write(b, off, len);
            counter.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream out;
        long count;

        CountingOutputStream(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            count = Math.addExact(count, 1L);
            out.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            count = Math.addExact(count, len);
            out.write(b, off, len);
        }
    }

    private static final class BoundedHashingInputStream extends FilterInputStream {
        private long remaining;
        private final StreamingHash.Hash64 hash;
        private final String frameName;

        BoundedHashingInputStream(InputStream in, long limit, StreamingHash.Hash64 hash, String frameName) {
            super(in);
            this.remaining = limit;
            this.hash = hash;
            this.frameName = frameName;
        }

        @Override
        public int read() throws IOException {
            byte[] b = new byte[1];
            return read(b, 0, 1) < 0 ? -1 : (b[0] & 0xff);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (remaining == 0) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n < 0) {
                throw new EOFException(frameName + ": truncated frame");
            }
            hash.update(b, off, n);
            remaining -= n;
            return n;
        }

        @Override
        public void close() {
            // 不关闭底层文件流，确保后续 8 字节帧校验和仍可读取
        }
    }

    private static final class CountingInputStream extends FilterInputStream {
        long count;

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0) {
                count = Math.addExact(count, 1L);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                count = Math.addExact(count, n);
            }
            return n;
        }
    }

    // ──────────────────────────────────────────────
    // 安全读取器 & 字符串编解码
    // ──────────────────────────────────────────────

    static final class SafeDataReader {
        private final InputStream in;

        SafeDataReader(InputStream in) {
            this.in = in;
        }

        int u8(String field) throws IOException {
            int b = in.read();
            if (b < 0) throw new EOFException(field + ": truncated");
            return b;
        }

        int u16(String field) throws IOException {
            byte[] buf = bytes(2, field);
            return ((buf[0] & 0xff) << 8) | (buf[1] & 0xff);
        }

        int i32(String field) throws IOException {
            byte[] buf = bytes(4, field);
            return ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN).getInt();
        }

        long i64(String field) throws IOException {
            byte[] buf = bytes(8, field);
            return ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN).getLong();
        }

        int nonNegativeCount(String field) throws IOException {
            int v = i32(field);
            if (v < 0) throw new IOException(field + ": negative count " + v);
            return v;
        }

        byte[] bytes(int len, String field) throws IOException {
            if (len < 0) throw new IOException(field + ": negative length " + len);
            byte[] out = new byte[len];
            readFullyRaw(in, out, field);
            return out;
        }

        String utf(String field) throws IOException {
            int len = u16(field + ".length");
            return IndexInput.decode(bytes(len, field), field, false);
        }
    }

    static void writeUtf(DataOutputStream out, String value, String field) throws IOException {
        byte[] encoded = EntryMetadata.encode(value, false, field);
        out.writeShort(encoded.length);
        out.write(encoded);
    }

    // ──────────────────────────────────────────────
    // 统一有序字符串字典编解码
    // ──────────────────────────────────────────────

    static void writeOrderedDict(DataOutputStream out, String[] dict, String field) throws IOException {
        out.writeInt(dict.length);
        for (int i = 0; i < dict.length; i++) {
            if (i > 0 && dict[i - 1].compareTo(dict[i]) >= 0) {
                throw new IllegalArgumentException(field + " not strictly ascending at " + i);
            }
            writeUtf(out, dict[i], field + "[" + i + "]");
        }
    }

    static String[] readOrderedDict(SafeDataReader in, String field) throws IOException {
        int count = in.nonNegativeCount(field + ".count");
        if (count == 0) return new String[0];
        String[] buf = new String[Math.min(count, SAFE_INITIAL_CAP)];
        String prev = null;
        for (int i = 0; i < count; i++) {
            String cur = in.utf(field + "[" + i + "]");
            if (prev != null && prev.compareTo(cur) >= 0) {
                throw new IOException(field + ": dictionary not strictly ascending or duplicate at " + i);
            }
            if (i == buf.length) {
                buf = Arrays.copyOf(buf, Math.min(count, growCap(buf.length)));
            }
            buf[i] = cur;
            prev = cur;
        }
        return buf.length == count ? buf : Arrays.copyOf(buf, count);
    }

    static int growCap(int current) {
        int next = current + (current >> 1) + 16;
        return next < 0 ? Integer.MAX_VALUE : next;
    }

    // ──────────────────────────────────────────────
    // 统一全量/差量整型序列编解码
    // ──────────────────────────────────────────────

    /**
     * 写出整型序列。当 {@code forceFull == false} 且提供了对齐参考键时，使用双指针对齐一次决策（不二次试编）：
     * 仅当参考与当前条目拥有相同的对齐键（主路径/类别）且目标值相等时才匹配拷贝。
     */
    static void writeIntSequence(
            DataOutputStream out,
            int[] values,
            int[] alignKeys,
            int[] refValues,
            int[] refAlignKeys,
            boolean forceFull
    ) throws IOException {
        out.writeInt(values.length);
        if (forceFull || refValues == null || values.length == 0) {
            out.writeByte(SEQ_MODE_FULL);
            for (int v : values) {
                out.writeInt(v);
            }
            return;
        }

        // 双指针对齐收集连续拷贝指令与字面量区间
        int[] opTypes = new int[Math.min(values.length, 64)];
        int[] opArg1 = new int[opTypes.length]; // COPY: refStart | LITERAL: litStart
        int[] opArg2 = new int[opTypes.length]; // len
        int opCount = 0;
        int copiedTotal = 0;

        int i = 0;
        int r = 0;
        int litStart = -1;
        while (i < values.length) {
            int curKey = alignKeys[i];
            while (r < refValues.length && refAlignKeys[r] < curKey) {
                r++;
            }
            if (r < refValues.length && refAlignKeys[r] == curKey && refValues[r] == values[i]) {
                if (litStart >= 0) {
                    int litLen = i - litStart;
                    if (opCount == opTypes.length) {
                        int newCap = growCap(opTypes.length);
                        opTypes = Arrays.copyOf(opTypes, newCap);
                        opArg1 = Arrays.copyOf(opArg1, newCap);
                        opArg2 = Arrays.copyOf(opArg2, newCap);
                    }
                    opTypes[opCount] = DELTA_OP_LITERAL;
                    opArg1[opCount] = litStart;
                    opArg2[opCount] = litLen;
                    opCount++;
                    litStart = -1;
                }
                int copyRefStart = r;
                int copyLen = 0;
                while (i < values.length && r < refValues.length
                        && alignKeys[i] == refAlignKeys[r]
                        && values[i] == refValues[r]) {
                    i++;
                    r++;
                    copyLen++;
                }
                if (opCount == opTypes.length) {
                    int newCap = growCap(opTypes.length);
                    opTypes = Arrays.copyOf(opTypes, newCap);
                    opArg1 = Arrays.copyOf(opArg1, newCap);
                    opArg2 = Arrays.copyOf(opArg2, newCap);
                }
                opTypes[opCount] = DELTA_OP_COPY;
                opArg1[opCount] = copyRefStart;
                opArg2[opCount] = copyLen;
                opCount++;
                copiedTotal += copyLen;
            } else {
                if (litStart < 0) litStart = i;
                i++;
            }
        }
        if (litStart >= 0) {
            int litLen = values.length - litStart;
            if (opCount == opTypes.length) {
                int newCap = growCap(opTypes.length);
                opTypes = Arrays.copyOf(opTypes, newCap);
                opArg1 = Arrays.copyOf(opArg1, newCap);
                opArg2 = Arrays.copyOf(opArg2, newCap);
            }
            opTypes[opCount] = DELTA_OP_LITERAL;
            opArg1[opCount] = litStart;
            opArg2[opCount] = litLen;
            opCount++;
        }

        // 单步决策：拷贝覆盖率至少一半且字节开销更省时采用差量，否则回落全量
        if ((long) copiedTotal * 2L < values.length) {
            out.writeByte(SEQ_MODE_FULL);
            for (int v : values) {
                out.writeInt(v);
            }
            return;
        }

        out.writeByte(SEQ_MODE_DELTA);
        out.writeInt(opCount);
        for (int k = 0; k < opCount; k++) {
            out.writeByte(opTypes[k]);
            if (opTypes[k] == DELTA_OP_COPY) {
                out.writeInt(opArg1[k]);
                out.writeInt(opArg2[k]);
            } else {
                out.writeInt(opArg2[k]);
                int start = opArg1[k];
                int end = start + opArg2[k];
                for (int p = start; p < end; p++) {
                    out.writeInt(values[p]);
                }
            }
        }
    }

    static int[] readIntSequence(
            SafeDataReader in,
            int expectedCount, // < 0 表示按流中 count 读取；>= 0 表示严格核对一致
            int[] reference,   // null 表示不允许差量模式（强制全量锚点）
            int maxExclusive,
            String field
    ) throws IOException {
        int count = in.nonNegativeCount(field + ".count");
        if (expectedCount >= 0 && count != expectedCount) {
            throw new IOException(field + ".count: expected " + expectedCount + ", got " + count);
        }
        int mode = in.u8(field + ".mode");
        if (count == 0) {
            if (mode == SEQ_MODE_FULL) {
                return new int[0];
            }
            if (mode == SEQ_MODE_DELTA) {
                if (reference == null) throw new IOException(field + ": delta mode forbidden on anchor");
                int opCount = in.nonNegativeCount(field + ".opCount");
                if (opCount != 0) throw new IOException(field + ": non-zero ops for empty sequence");
                return new int[0];
            }
            throw new IOException(field + ".mode: invalid " + mode);
        }

        if (mode == SEQ_MODE_FULL) {
            int[] out = new int[Math.min(count, SAFE_INITIAL_CAP)];
            for (int i = 0; i < count; i++) {
                int v = in.i32(field + "[" + i + "]");
                if (v < 0 || v >= maxExclusive) {
                    throw new IOException(field + "[" + i + "]: index out of bounds " + v + " (max " + maxExclusive + ")");
                }
                if (i == out.length) {
                    out = Arrays.copyOf(out, Math.min(count, growCap(out.length)));
                }
                out[i] = v;
            }
            return out.length == count ? out : Arrays.copyOf(out, count);
        }

        if (mode == SEQ_MODE_DELTA) {
            if (reference == null) {
                throw new IOException(field + ": delta mode forbidden on full anchor");
            }
            int opCount = in.nonNegativeCount(field + ".opCount");
            if (opCount > count) {
                throw new IOException(field + ".opCount: exceeds count " + count);
            }
            int[] out = new int[Math.min(count, SAFE_INITIAL_CAP)];
            int written = 0;
            int prevRefEnd = 0;
            for (int op = 0; op < opCount; op++) {
                int opType = in.u8(field + ".op[" + op + "].type");
                if (opType == DELTA_OP_COPY) {
                    int refStart = in.i32(field + ".op[" + op + "].refStart");
                    int len = in.i32(field + ".op[" + op + "].len");
                    if (len <= 0 || refStart < prevRefEnd || (long) refStart + len > reference.length) {
                        throw new IOException(field + ".op[" + op + "]: invalid copy range ["
                                + refStart + ", +" + len + ") with prevEnd=" + prevRefEnd + ", refLen=" + reference.length);
                    }
                    if ((long) written + len > count) {
                        throw new IOException(field + ".op[" + op + "]: delta output exceeds declared count " + count);
                    }
                    while (out.length < written + len) {
                        out = Arrays.copyOf(out, Math.min(count, growCap(out.length)));
                    }
                    System.arraycopy(reference, refStart, out, written, len);
                    written += len;
                    prevRefEnd = refStart + len;
                } else if (opType == DELTA_OP_LITERAL) {
                    int len = in.i32(field + ".op[" + op + "].len");
                    if (len <= 0 || (long) written + len > count) {
                        throw new IOException(field + ".op[" + op + "]: invalid literal length " + len);
                    }
                    while (out.length < written + len) {
                        out = Arrays.copyOf(out, Math.min(count, growCap(out.length)));
                    }
                    for (int j = 0; j < len; j++) {
                        int v = in.i32(field + ".op[" + op + "].lit[" + j + "]");
                        if (v < 0 || v >= maxExclusive) {
                            throw new IOException(field + ".op[" + op + "].lit[" + j + "]: out of bounds " + v);
                        }
                        out[written++] = v;
                    }
                } else {
                    throw new IOException(field + ".op[" + op + "].type: invalid " + opType);
                }
            }
            if (written != count) {
                throw new IOException(field + ": delta output length mismatch (expected " + count + ", got " + written + ")");
            }
            return out.length == count ? out : Arrays.copyOf(out, count);
        }

        throw new IOException(field + ".mode: invalid " + mode);
    }

    // ──────────────────────────────────────────────
    // 128 位内容哈希与规范路径派生
    // ──────────────────────────────────────────────

    static boolean isValidLowerHex32(String hex) {
        if (hex == null || hex.length() != 32) return false;
        for (int i = 0; i < 32; i++) {
            if (lowerHexDigit(hex.charAt(i)) < 0) return false;
        }
        return true;
    }

    static long parseHex64Unchecked(String hex, int start) {
        long val = 0L;
        for (int i = start; i < start + 16; i++) {
            val = (val << 4) | lowerHexDigit(hex.charAt(i));
        }
        return val;
    }

    static boolean parseHexHash128(String hex, long[] outHiLo) {
        if (!isValidLowerHex32(hex)) return false;
        outHiLo[0] = parseHex64Unchecked(hex, 0);
        outHiLo[1] = parseHex64Unchecked(hex, 16);
        return true;
    }

    private static int lowerHexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
        return -1;
    }

    static String formatHexHash128(long hi, long lo) {
        char[] chars = new char[32];
        for (int i = 15; i >= 0; i--) {
            chars[i] = HEX_DIGITS[(int) (hi & 0xf)];
            hi >>>= 4;
        }
        for (int i = 31; i >= 16; i--) {
            chars[i] = HEX_DIGITS[(int) (lo & 0xf)];
            lo >>>= 4;
        }
        return new String(chars);
    }

    static String deriveBlobPath(EntryMetadata.Type type, String hex) {
        String ext = type == EntryMetadata.Type.REGION ? "lrh" : "zst";
        return RepositoryLayout.BLOBS_DIR + "/" + hex.substring(0, 2) + "/" + hex + "." + ext;
    }

    static String deriveBlobPath(byte typeOrdinal, long hi, long lo) {
        String hex = formatHexHash128(hi, lo);
        String ext = typeOrdinal == 0 ? "lrh" : "zst";
        return RepositoryLayout.BLOBS_DIR + "/" + hex.substring(0, 2) + "/" + hex + "." + ext;
    }

    static void validateCanonicalBlob(EntryMetadata.Type type, String hex, String blobPath, String field)
            throws IOException {
        long[] pair = new long[2];
        if (!parseHexHash128(hex, pair)) {
            throw new IOException(field + ": invalid 32-char lowercase hex hash: " + hex);
        }
        String expected = deriveBlobPath(type, hex);
        if (!expected.equals(blobPath)) {
            throw new IOException(field + ": non-canonical blob path (expected " + expected + ", got " + blobPath + ")");
        }
    }
}
