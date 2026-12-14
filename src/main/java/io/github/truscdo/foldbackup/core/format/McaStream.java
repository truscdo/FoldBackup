package io.github.truscdo.foldbackup.core.format;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipException;

/** Streaming equivalent of the original Anvil reader, including truncated-sector handling. */
public final class McaStream {
    private static final int IO_BUFFER_BYTES = 65536;

    private McaStream() {}
    public static RegionStream.Source source(Path path) { return consumer -> read(path, consumer, null); }
    public static RegionStream.Source source(Path path, Consumer<Path> externalMccObserver) {
        return consumer -> read(path, consumer, externalMccObserver);
    }
    public static void read(Path path, RegionStream.Consumer consumer) throws IOException {
        read(path, consumer, null);
    }
    public static void read(Path path, RegionStream.Consumer consumer, Consumer<Path> externalMccObserver)
            throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size == 0) return;
            if (size < AnvilFormat.ANVIL_HEADER_BYTES) throw new IOException("Truncated Anvil header: " + path);
            ByteBuffer header = ByteBuffer.wrap(StreamIo.read(channel, AnvilFormat.ANVIL_HEADER_BYTES));
            int[] coords = AnvilFormat.parseRegionCoords(path.getFileName().toString());
            ReadScratch scratch = new ReadScratch();
            try {
                for (int index = 0; index < 1024; index++) {
                    StreamIo.checkCancelled();
                    consumer.begin(index, header.getInt(AnvilFormat.ANVIL_SECTOR + index * 4));
                    int location = header.getInt(index * 4);
                    int start = location >>> 8, sectors = location & 255;
                    consumer.present(start > 0 && sectors > 0);
                    long position = start * (long) AnvilFormat.ANVIL_SECTOR;
                    long available = Math.min(size, (start + (long) sectors) * AnvilFormat.ANVIL_SECTOR) - position;
                    if (start > 0 && sectors > 0 && available >= 5) {
                        readRecord(channel, path, coords, index, position, (int) available, scratch,
                                consumer::data, externalMccObserver);
                    }
                    consumer.end();
                }
            } finally {
                scratch.close();
            }
        }
    }

    /** Reads and decompresses a single chunk slot from an {@code .mca} file without touching other slots. */
    public static byte[] readSlot(Path path, int targetIndex) throws IOException {
        if (targetIndex < 0 || targetIndex >= 1024) {
            throw new IllegalArgumentException("Invalid MCA slot index: " + targetIndex);
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size == 0) return null;
            if (size < AnvilFormat.ANVIL_HEADER_BYTES) throw new IOException("Truncated Anvil header: " + path);
            channel.position((long) targetIndex * 4);
            int location = ByteBuffer.wrap(StreamIo.read(channel, 4)).getInt();
            int start = location >>> 8, sectors = location & 255;
            if (start <= 0 || sectors <= 0) return null;
            long position = start * (long) AnvilFormat.ANVIL_SECTOR;
            long available = Math.min(size, (start + (long) sectors) * AnvilFormat.ANVIL_SECTOR) - position;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (available >= 5) {
                int[] coords = AnvilFormat.parseRegionCoords(path.getFileName().toString());
                ReadScratch scratch = new ReadScratch();
                try {
                    readRecord(channel, path, coords, targetIndex, position, (int) available, scratch,
                            out::write, null);
                } finally {
                    scratch.close();
                }
            }
            return out.toByteArray();
        }
    }

    @FunctionalInterface
    private interface ChunkDataSink {
        void accept(byte[] buffer, int offset, int length) throws IOException;
    }

    private static final class ReadScratch {
        final Inflater inflater = new Inflater();
        byte[] compressed = new byte[IO_BUFFER_BYTES];
        final byte[] out = new byte[IO_BUFFER_BYTES];

        byte[] ensureCompressedCapacity(int required) {
            if (compressed.length < required) {
                compressed = new byte[required];
            }
            return compressed;
        }

        void close() {
            inflater.end();
        }
    }

    private static void readRecord(FileChannel channel, Path path, int[] coords, int index,
            long position, int available, ReadScratch scratch, ChunkDataSink sink,
            Consumer<Path> externalMccObserver) throws IOException {
        channel.position(position);
        byte[] record = scratch.ensureCompressedCapacity(available);
        StreamIo.readFully(channel, record, 0, available);
        int recordLength = ((record[0] & 0xff) << 24)
                | ((record[1] & 0xff) << 16)
                | ((record[2] & 0xff) << 8)
                | (record[3] & 0xff);
        int type = record[4] & 0xff;
        if (recordLength < 1) throw new IOException("Invalid Anvil record length at " + index);
        int length = (int) Math.min(recordLength - 1L, available - 5L);

        if (type == AnvilFormat.COMPRESSION_TYPE_ZLIB) {
            scratch.inflater.reset();
            scratch.inflater.setInput(record, 5, length);
            inflateFromMemory(scratch.inflater, scratch.out, sink);
        } else if (type == AnvilFormat.EXTERNAL_FILE_COMPRESSION_TYPE) {
            String fileName = AnvilFormat.externalChunkFileName(coords[0], coords[1], index);
            Path externalPath = path.getParent().resolve(fileName);
            try (InputStream external = Files.newInputStream(externalPath)) {
                if (externalMccObserver != null) {
                    externalMccObserver.accept(externalPath);
                }
                inflateFromStream(scratch.inflater, external, scratch.compressed, scratch.out, sink, externalPath);
            }
        } else {
            throw new IOException("Unimplemented compression type " + type + " at chunk " + index);
        }
    }

    private static void inflateFromMemory(Inflater inflater, byte[] out, ChunkDataSink sink) throws IOException {
        while (!inflater.finished()) {
            StreamIo.checkCancelled();
            int n = inflateStep(inflater, out);
            if (n > 0) {
                sink.accept(out, 0, n);
            } else if (inflater.finished()) {
                break;
            } else if (inflater.needsInput() || inflater.needsDictionary()) {
                throw new EOFException("Unexpected end of ZLIB input stream");
            }
        }
    }

    private static void inflateFromStream(Inflater inflater, InputStream input, byte[] inBuf, byte[] out,
            ChunkDataSink sink, Path sourcePath) throws IOException {
        inflater.reset();
        while (!inflater.finished()) {
            StreamIo.checkCancelled();
            if (inflater.needsInput()) {
                int read = IoBudget.call(() -> input.read(inBuf));
                if (read < 0) {
                    throw new EOFException("Unexpected end of ZLIB input stream: " + sourcePath);
                }
                if (read == 0) {
                    continue;
                }
                inflater.setInput(inBuf, 0, read);
            }
            int n = inflateStep(inflater, out);
            if (n > 0) {
                sink.accept(out, 0, n);
            } else if (inflater.finished()) {
                break;
            } else if (inflater.needsDictionary()) {
                throw new EOFException("Unexpected ZLIB preset dictionary: " + sourcePath);
            }
        }
    }

    private static int inflateStep(Inflater inflater, byte[] out) throws IOException {
        try {
            return inflater.inflate(out);
        } catch (DataFormatException e) {
            ZipException ze = new ZipException(e.getMessage() != null ? e.getMessage() : "Invalid ZLIB data format");
            ze.initCause(e);
            throw ze;
        }
    }
}
