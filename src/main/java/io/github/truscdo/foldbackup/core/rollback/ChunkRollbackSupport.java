package io.github.truscdo.foldbackup.core.rollback;

import io.github.truscdo.foldbackup.core.WorldPaths;
import io.github.truscdo.foldbackup.core.format.ChunkCoordinates;
import io.github.truscdo.foldbackup.core.store.BlobStore;
import io.github.truscdo.foldbackup.core.store.MetadataIndex;
import io.github.truscdo.foldbackup.core.store.RegionEntry;
import io.github.truscdo.foldbackup.core.store.SnapshotHeader;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import io.github.truscdo.foldbackup.core.format.LrhFormat;
import io.github.truscdo.foldbackup.core.format.ChunkData;
import io.github.truscdo.foldbackup.core.format.McaStream;
import io.github.truscdo.foldbackup.core.format.RegionStream;
import java.io.ByteArrayOutputStream;
import io.github.truscdo.foldbackup.core.format.EntityRegionCodec;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Shared utility methods for chunk rollback — used by both
 * {@link ChunkRollbackCoordinator} (file-based) and
 * {@link io.github.truscdo.foldbackup.mod.rollback.InMemoryChunkRollbackHandler} (in-memory).
 * <p>
 * No Minecraft dependencies, pure JUnit-testable.
 */
public class ChunkRollbackSupport {

    public enum EntitySnapshotState { REGION_MISSING, CHUNK_MISSING, PRESENT }

    public record ResolvedEntitySnapshot(EntitySnapshotState state,
            EntityRegionCodec.EntityChunkSnapshot snapshot) {}

    public record EntityCountPreview(
            @Nullable Long snapshotCount,
            int snapshotSkippedTrees,
            @Nullable EntitySnapshotState snapshotState,
            boolean snapshotUnrecoverable,
            @Nullable String snapshotError,
            @Nullable Long currentCount,
            @Nullable String currentError) {}

    /**
     * Reads recoverable non-player entity counts for the target chunk from the snapshot
     * and the local dimension's {@code entities/} region file without scanning other files.
     */
    public static EntityCountPreview previewEntities(ResolvedSnapshot resolved, BlobStore blobs,
            Path dimensionDir, int chunkX, int chunkZ, String dimensionSubPath) {
        return previewEntitiesByLookup(
                regionFilename -> resolved.findRegionEntry(regionFilename),
                blobs, dimensionDir, chunkX, chunkZ, dimensionSubPath);
    }

    /**
     * Reads recoverable non-player entity counts for the target chunk from the snapshot
     * and the local dimension's {@code entities/} region file without scanning other files.
     */
    public static EntityCountPreview previewEntities(SnapshotManifest manifest, BlobStore blobs,
            Path dimensionDir, int chunkX, int chunkZ, String dimensionSubPath) {
        return previewEntitiesByLookup(
                regionFilename -> findRegionEntry(manifest, regionFilename),
                blobs, dimensionDir, chunkX, chunkZ, dimensionSubPath);
    }

    private static EntityCountPreview previewEntitiesByLookup(
            java.util.function.Function<String, RegionEntry> regionLookup, BlobStore blobs,
            Path dimensionDir, int chunkX, int chunkZ, String dimensionSubPath) {
        int regionX = ChunkCoordinates.chunkToRegion(chunkX);
        int regionZ = ChunkCoordinates.chunkToRegion(chunkZ);
        Long snapshotCount = null;
        int snapshotSkippedTrees = 0;
        EntitySnapshotState snapshotState = null;
        boolean snapshotUnrecoverable = false;
        String snapshotError = null;
        try {
            ColumnData column = readColumn(regionLookup, blobs,
                    entityRegionFilename(dimensionSubPath, regionX, regionZ), chunkX, chunkZ);
            if (!column.regionPresent()) {
                snapshotState = EntitySnapshotState.REGION_MISSING;
                snapshotCount = 0L;
            } else if (column.chunk() == null) {
                snapshotState = EntitySnapshotState.CHUNK_MISSING;
                snapshotCount = 0L;
            } else {
                snapshotState = EntitySnapshotState.PRESENT;
                EntityRegionCodec.Recovery recovery = EntityRegionCodec.recover(
                        column.chunk().getRawChunk(), chunkX, chunkZ);
                if (recovery.preserveAll()) {
                    snapshotUnrecoverable = true;
                    snapshotError = "Entity identity could not be determined; " + recovery.issues();
                } else {
                    snapshotSkippedTrees = recovery.skippedTrees();
                    snapshotCount = recovery.snapshot().entities().stream()
                            .mapToLong(tree -> EntityRegionCodec.treeUuids(tree).size())
                            .sum();
                }
            }
        } catch (IOException | RuntimeException e) {
            snapshotUnrecoverable = true;
            snapshotError = describeError(e);
        }

        Long currentCount = null;
        String currentError = null;
        Path entityFile = dimensionDir.toAbsolutePath().normalize()
                .resolve("entities")
                .resolve("r." + regionX + "." + regionZ + ".mca");
        try {
            if (!Files.exists(entityFile) || Files.size(entityFile) == 0) {
                currentCount = 0L;
            } else {
                byte[] raw = McaStream.readSlot(entityFile, ChunkCoordinates.slotIndex(chunkX, chunkZ));
                if (raw == null) {
                    currentCount = 0L;
                } else {
                    var current = EntityRegionCodec.read(raw, chunkX, chunkZ);
                    currentCount = current.entities().stream()
                            .mapToLong(tree -> EntityRegionCodec.treeUuids(tree).size())
                            .sum();
                }
            }
        } catch (IOException | RuntimeException e) {
            currentError = describeError(e);
        }

        return new EntityCountPreview(snapshotCount, snapshotSkippedTrees, snapshotState,
                snapshotUnrecoverable, snapshotError, currentCount, currentError);
    }

    static String describeError(Throwable e) {
        String message = e.getMessage();
        return (message == null || message.isBlank()) ? e.getClass().getSimpleName() : message;
    }

    public static String entityRegionFilename(String dimensionSubPath, int regionX, int regionZ) {
        return dimensionSubPath + "entities/r." + regionX + "." + regionZ + ".mca";
    }

    public static String poiRegionFilename(String dimensionSubPath, int regionX, int regionZ) {
        return dimensionSubPath + "poi/r." + regionX + "." + regionZ + ".mca";
    }

    private record ColumnData(boolean regionPresent, @Nullable ChunkData chunk) {}

    private static ColumnData readColumn(
            java.util.function.Function<String, RegionEntry> regionLookup, BlobStore blobs,
            String regionFilename, int chunkX, int chunkZ) throws IOException {
        RegionEntry entry = regionLookup.apply(regionFilename);
        if (entry == null) return new ColumnData(false, null);
        return new ColumnData(true, readChunk(blobs, entry, chunkX, chunkZ));
    }

    /**
     * Reads the POI column recorded in the snapshot. Returns {@code null} when the
     * snapshot has no POI region file or no column for this chunk; callers turn that
     * into an empty column, or skip the POI unit when the target has no file either.
     * Absence is not an error on this path.
     */
    @Nullable
    public static ChunkData resolvePoiChunk(ResolvedSnapshot resolved, BlobStore blobs,
            int chunkX, int chunkZ, String dimensionSubPath) throws IOException {
        return readColumn(resolved::findRegionEntry, blobs,
                poiRegionFilename(dimensionSubPath,
                        ChunkCoordinates.chunkToRegion(chunkX), ChunkCoordinates.chunkToRegion(chunkZ)),
                chunkX, chunkZ).chunk();
    }

    /**
     * Reads the POI column recorded in the snapshot. Returns {@code null} when the
     * snapshot has no POI region file or no column for this chunk; callers turn that
     * into an empty column, or skip the POI unit when the target has no file either.
     * Absence is not an error on this path.
     */
    @Nullable
    public static ChunkData resolvePoiChunk(SnapshotManifest manifest, BlobStore blobs,
            int chunkX, int chunkZ, String dimensionSubPath) throws IOException {
        return readColumn(name -> findRegionEntry(manifest, name), blobs,
                poiRegionFilename(dimensionSubPath,
                        ChunkCoordinates.chunkToRegion(chunkX), ChunkCoordinates.chunkToRegion(chunkZ)),
                chunkX, chunkZ).chunk();
    }

    /** Uses the already resolved snapshot view, so latest cannot change between the two reads. */
    public static ResolvedEntitySnapshot resolveEntities(ResolvedSnapshot resolved, BlobStore blobs,
            int chunkX, int chunkZ, String dimensionSubPath) throws IOException {
        return resolveEntitiesByLookup(resolved::findRegionEntry, blobs, chunkX, chunkZ, dimensionSubPath);
    }

    /** Uses the already resolved manifest, so latest cannot change between the two reads. */
    public static ResolvedEntitySnapshot resolveEntities(SnapshotManifest manifest, BlobStore blobs,
            int chunkX, int chunkZ, String dimensionSubPath) throws IOException {
        return resolveEntitiesByLookup(name -> findRegionEntry(manifest, name), blobs, chunkX, chunkZ, dimensionSubPath);
    }

    private static ResolvedEntitySnapshot resolveEntitiesByLookup(
            java.util.function.Function<String, RegionEntry> regionLookup, BlobStore blobs,
            int chunkX, int chunkZ, String dimensionSubPath) throws IOException {
        ColumnData column = readColumn(regionLookup, blobs,
                entityRegionFilename(dimensionSubPath,
                        ChunkCoordinates.chunkToRegion(chunkX), ChunkCoordinates.chunkToRegion(chunkZ)),
                chunkX, chunkZ);
        if (!column.regionPresent()) return new ResolvedEntitySnapshot(EntitySnapshotState.REGION_MISSING,
                EntityRegionCodec.empty(chunkX, chunkZ));
        if (column.chunk() == null) return new ResolvedEntitySnapshot(EntitySnapshotState.CHUNK_MISSING,
                EntityRegionCodec.empty(chunkX, chunkZ));
        return new ResolvedEntitySnapshot(EntitySnapshotState.PRESENT,
                EntityRegionCodec.read(column.chunk().getRawChunk(), chunkX, chunkZ));
    }

    public static EntityRegionCodec.Recovery recoverEntities(ResolvedSnapshot resolved, BlobStore blobs,
            int x, int z, String dimensionSubPath) throws IOException {
        ColumnData column = readColumn(resolved::findRegionEntry, blobs,
                entityRegionFilename(dimensionSubPath,
                        ChunkCoordinates.chunkToRegion(x), ChunkCoordinates.chunkToRegion(z)),
                x, z);
        return EntityRegionCodec.recover(
                column.chunk() == null ? EntityRegionCodec.empty(x, z).nbt() : column.chunk().getRawChunk(), x, z);
    }

    public static EntityRegionCodec.Recovery recoverEntities(SnapshotManifest manifest, BlobStore blobs,
            int x, int z, String dimensionSubPath) throws IOException {
        ColumnData column = readColumn(name -> findRegionEntry(manifest, name), blobs,
                entityRegionFilename(dimensionSubPath,
                        ChunkCoordinates.chunkToRegion(x), ChunkCoordinates.chunkToRegion(z)),
                x, z);
        return EntityRegionCodec.recover(
                column.chunk() == null ? EntityRegionCodec.empty(x, z).nbt() : column.chunk().getRawChunk(), x, z);
    }

    /**
     * Resolved metadata and the requested chunk only; an absent chunk is null.
     */
    public record ResolvedSnapshot(
            @Nullable MetadataIndex hotIndex,
            @Nullable SnapshotHeader header,
            @Nullable SnapshotManifest manifest,
            RegionEntry regionEntry,
            ChunkData chunk) {

        /** 兼容既有测试构造：直接传入 {@link SnapshotManifest}。 */
        public ResolvedSnapshot(SnapshotManifest manifest, RegionEntry regionEntry, ChunkData chunk) {
            this(null, null, manifest, regionEntry, chunk);
        }

        public String snapshotId() {
            if (header != null) return header.snapshotId();
            if (manifest != null) return manifest.getSnapshotId();
            throw new IllegalStateException("ResolvedSnapshot has neither header nor manifest");
        }

        public long epochSeconds() {
            if (header != null) return header.epochSeconds();
            if (manifest != null) return manifest.getEpochSeconds();
            throw new IllegalStateException("ResolvedSnapshot has neither header nor manifest");
        }

        @Nullable
        public RegionEntry findRegionEntry(String regionFilename) {
            if (hotIndex != null && header != null) {
                return hotIndex.findRegionEntry(header.epochSeconds(), regionFilename);
            }
            if (manifest != null) {
                return ChunkRollbackSupport.findRegionEntry(manifest, regionFilename);
            }
            return null;
        }
    }

    /** Retains only the selected NBT, but consumes the full frame to validate its checksum and hash. */
    private static ChunkData readChunk(BlobStore blobs, RegionEntry entry, int x, int z) throws IOException {
        int target = ChunkCoordinates.slotIndex(x, z);
        var bytes = new ByteArrayOutputStream();
        LrhFormat.read(blobs.getRootDir().resolve(entry.getBlobPath()), new RegionStream.Consumer() {
            boolean selected;
            public void begin(int index, int timestamp) { selected = index == target; }
            public void data(byte[] buffer, int offset, int length) throws IOException {
                if (selected) bytes.write(buffer, offset, length);
            }
            public void end() {}
        });
        return bytes.size() == 0 ? null : new ChunkData(bytes.toByteArray(), x, z);
    }

    /**
     * Load a snapshot and stream its LRH blob, retaining only the requested chunk.
     * <p>
     * The {@code dimensionSubPath} parameter accounts for Minecraft's dimension
     * directory structure within the world save. For the overworld it is
     * {@code ""}; for the Nether {@code "DIM-1/"}; for the End {@code "DIM1/"};
     * for custom datapack dimensions {@code "dimensions/&lt;namespace&gt;/&lt;path&gt;/"}.
     *
     * @param sm               snapshot manager
     * @param bs               blob store
     * @param chunkX           global chunk X coordinate
     * @param chunkZ           global chunk Z coordinate
     * @param epochSeconds     target snapshot epoch, or {@code null} for latest
     * @param dimensionSubPath dimension-relative path prefix
     *                         (e.g. {@code ""} for overworld,
     *                         {@code "DIM-1/"} for Nether)
     * @return resolved snapshot data
     * @throws IOException if the snapshot is missing, the region is not found,
     *                     or I/O fails
     */
    public static ResolvedSnapshot resolveChunk(
            SnapshotStore sm, BlobStore bs,
            int chunkX, int chunkZ,
            @Nullable Long epochSeconds,
            String dimensionSubPath) throws IOException {

        MetadataIndex index = sm.getIndex();
        SnapshotHeader header = epochSeconds != null ? index.findHeader(epochSeconds) : index.latestHeader();
        if (header == null) {
            throw new IOException(epochSeconds != null
                    ? "Snapshot not found at epoch: " + epochSeconds
                    : "No snapshots available");
        }

        int regionX = ChunkCoordinates.chunkToRegion(chunkX), regionZ = ChunkCoordinates.chunkToRegion(chunkZ);
        String regionFilename = dimensionSubPath + "region/r." + regionX + "." + regionZ + ".mca";
        RegionEntry entry = index.findRegionEntry(header.epochSeconds(), regionFilename);
        if (entry == null) {
            throw new IOException("Region r." + regionX + "." + regionZ
                    + ".mca not found in snapshot " + header.snapshotId()
                    + " at path: " + regionFilename);
        }

        return new ResolvedSnapshot(index, header, null, entry, readChunk(bs, entry, chunkX, chunkZ));
    }

    /**
     * Convenience overload for the overworld (dimension sub-path is empty).
     *
     * @see #resolveChunk(SnapshotStore, BlobStore, int, int, Long, String)
     */
    public static ResolvedSnapshot resolveChunk(
            SnapshotStore sm, BlobStore bs,
            int chunkX, int chunkZ,
            @Nullable Long epochSeconds) throws IOException {
        return resolveChunk(sm, bs, chunkX, chunkZ, epochSeconds, "");
    }

    /**
     * Derive the dimension sub-path from a world-level directory name.
     * <p>
     * Maps Minecraft dimension folder names to the path prefix used in
     * snapshot manifest region filenames.
     *
     * @param worldDirName the last component of the world path
     *                     (e.g. {@code "DIM-1"}, {@code "DIM1"})
     * @return the dimension sub-path with trailing slash
     */
    public static String deriveDimensionSubPath(String worldDirName) {
        return WorldPaths.dimensionSubPath(worldDirName);
    }

    public static String deriveDimensionSubPath(Path dimensionDirectory) {
        return WorldPaths.dimensionSubPath(dimensionDirectory);
    }

    /**
     * Resolve the target snapshot by epoch or load the latest.
     *
     * @param sm         snapshot manager
     * @param epochSeconds target epoch, or {@code null} for latest
     * @return the snapshot manifest, or {@code null} if none exist
     */
    @Nullable
    public static SnapshotManifest resolveSnapshot(
            SnapshotStore sm, @Nullable Long epochSeconds) throws IOException {
        if (epochSeconds != null) {
            return sm.loadSnapshot(epochSeconds);
        }
        return sm.loadLatestSnapshot();
    }

    /**
     * Find a region entry by filename within a snapshot manifest.
     *
     * @param manifest the snapshot manifest
     * @param filename region filename (e.g. {@code "region/r.0.0.mca"})
     * @return the matching region entry, or {@code null} if not found
     */
    @Nullable
    public static RegionEntry findRegionEntry(
            SnapshotManifest manifest, String filename) {
        if (manifest.getRegions() == null)
            return null;
        for (RegionEntry entry : manifest.getRegions()) {
            if (entry.getFilename().equals(filename)) {
                return entry;
            }
        }
        return null;
    }

    /**
     * Check whether an {@code .mca} file is currently locked by another process.
     * <p>
     * CLI-only safety check; not used in the mod layer.
     * Uses {@link FileChannel#tryLock()} to detect whether the file is already
     * open exclusively (e.g. by a running Minecraft server).
     *
     * @param regionFile path to the {@code .mca} file
     * @return {@code true} if the file is not locked (or does not exist);
     *         {@code false} if it is locked by another process
     */
    public static boolean tryLockRegionFile(Path regionFile) {
        if (!Files.exists(regionFile)) {
            return true;
        }
        try (var channel = FileChannel.open(regionFile,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            var lock = channel.tryLock();
            if (lock != null) {
                lock.release();
                return true;
            }
            return false;
        } catch (OverlappingFileLockException e) {
            return false;
        } catch (IOException e) {
            return false;
        }
    }
}
