package io.github.truscdo.foldbackup.core.format;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Anvil (.mca / .mcc) constants and canonical coordinate filename utilities.
 */
public final class AnvilFormat {

    public static final int ANVIL_SECTOR = 4096;
    /** 8 KiB Anvil header: 1024 location entries + 1024 timestamp entries. */
    public static final int ANVIL_HEADER_BYTES = ANVIL_SECTOR * 2;
    public static final int COMPRESSION_TYPE_ZLIB = 2;
    public static final int EXTERNAL_FILE_COMPRESSION_TYPE = 128 + 2; // 0x82

    /** 合法 32 位区块坐标映射后的有效 Region 坐标闭区间 [-67_108_864, 67_108_863]，保证 region * 32 + slot 不溢出。 */
    public static final int MIN_REGION_COORD = Integer.MIN_VALUE >> 5;
    public static final int MAX_REGION_COORD = Integer.MAX_VALUE >> 5;

    /** 仅接受规范十进制整数（拒绝前导零、-0、+1 等非规范写法），防止 r.00.0.mca 与 r.0.0.mca 碰撞。 */
    private static final Pattern CANONICAL_INT_PATTERN = Pattern.compile("^(?:0|-?[1-9]\\d*)$");
    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(0|-?[1-9]\\d*)\\.(0|-?[1-9]\\d*)\\.mca$");
    private static final Pattern CHUNK_FILE_PATTERN = Pattern.compile("^c\\.(0|-?[1-9]\\d*)\\.(0|-?[1-9]\\d*)\\.mcc$");

    private AnvilFormat() {
    }

    /** 经边界校验的 Region 坐标值对象。 */
    public record RegionCoords(int x, int z) {
        public RegionCoords {
            if (!isValidRegionCoord(x) || !isValidRegionCoord(z)) {
                throw new IllegalArgumentException("Region coordinates out of range: (" + x + ", " + z + ")");
            }
        }

        public long packedKey() {
            return packRegionKey(x, z);
        }

        public String fileName() {
            return regionFileName(x, z);
        }
    }

    /** 经规范解析的 Chunk 坐标值对象；映射到 Region 时必然落在有效 Region 坐标区间内。 */
    public record ChunkCoords(int x, int z) {
        public RegionCoords region() {
            return new RegionCoords(Math.floorDiv(x, 32), Math.floorDiv(z, 32));
        }
    }

    public static boolean isValidRegionCoord(int coord) {
        return coord >= MIN_REGION_COORD && coord <= MAX_REGION_COORD;
    }

    /** 将 (regionX, regionZ) 无碰撞打包为 long 键。 */
    public static long packRegionKey(int regionX, int regionZ) {
        return (((long) regionX) << 32) | (regionZ & 0xffffffffL);
    }

    public static String regionFileName(int regionX, int regionZ) {
        return "r." + regionX + "." + regionZ + ".mca";
    }

    /**
     * 宽容解析 {@code r.<x>.<z>.mca} 文件名：格式不符、非规范数字、{@code int} 溢出或超出 Region 合法区间均返回 {@code null}。
     * 适用于不可信文件系统枚举场景（如世界扫描、恢复删除分类、实体目录扫描）。
     */
    public static RegionCoords tryParseRegionFileName(String fileName) {
        if (fileName == null || !fileName.startsWith("r.") || !fileName.endsWith(".mca")) {
            return null;
        }
        Matcher matcher = REGION_FILE_PATTERN.matcher(fileName);
        if (!matcher.matches()) {
            return null;
        }
        try {
            int rx = Integer.parseInt(matcher.group(1));
            int rz = Integer.parseInt(matcher.group(2));
            return isValidRegionCoord(rx) && isValidRegionCoord(rz) ? new RegionCoords(rx, rz) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 严格解析 {@code r.<x>.<z>.mca} 文件名，非法或越界时统一抛出 {@link IOException}。
     * 适用于清单、归档元数据等应视为可信数据的反序列化与校验入口。
     */
    public static RegionCoords requireRegionFileName(String fileName) throws IOException {
        RegionCoords coords = tryParseRegionFileName(fileName);
        if (coords == null) {
            throw new IOException("Invalid region filename or coordinates: " + fileName);
        }
        return coords;
    }

    /**
     * 宽容解析 {@code c.<x>.<z>.mcc} 文件名：格式不符、非规范数字或 {@code int} 溢出均返回 {@code null}。
     */
    public static ChunkCoords tryParseChunkFileName(String fileName) {
        if (fileName == null || !fileName.startsWith("c.") || !fileName.endsWith(".mcc")) {
            return null;
        }
        Matcher matcher = CHUNK_FILE_PATTERN.matcher(fileName);
        if (!matcher.matches()) {
            return null;
        }
        try {
            return new ChunkCoords(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * 从文件名（如 "r.0.0.mca"、"r.-1.3.mca" 或测试夹具 "r.0.0.lrh"）解析区域坐标。
     * 仅接受规范整数且要求坐标位于有效 Region 区间内。
     */
    public static int[] parseRegionCoords(String filename) {
        if (filename == null) {
            throw new IllegalArgumentException("Filename must not be null");
        }
        // 去掉扩展名（兼容 .mca 与测试夹具 .lrh）
        int dot = filename.lastIndexOf('.');
        String stem = (dot >= 0) ? filename.substring(0, dot) : filename;
        String[] parts = stem.split("\\.", -1);
        if (parts.length == 3 && parts[0].equals("r")
                && CANONICAL_INT_PATTERN.matcher(parts[1]).matches()
                && CANONICAL_INT_PATTERN.matcher(parts[2]).matches()) {
            int rx = Integer.parseInt(parts[1]);
            int rz = Integer.parseInt(parts[2]);
            if (!isValidRegionCoord(rx) || !isValidRegionCoord(rz)) {
                throw new IllegalArgumentException("Region coordinates out of range: " + filename);
            }
            return new int[] { rx, rz };
        }
        throw new IllegalArgumentException("Filename does not match r.x.z.mca pattern: " + filename);
    }

    /** Returns the external chunk file name for a region slot in grid order. */
    public static String externalChunkFileName(int regionX, int regionZ, int slot) {
        int chunkX = ChunkCoordinates.chunkXExact(regionX, slot);
        int chunkZ = ChunkCoordinates.chunkZExact(regionZ, slot);
        return "c." + chunkX + "." + chunkZ + ".mcc";
    }
}
