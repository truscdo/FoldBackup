package io.github.truscdo.foldbackup.mod;

import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 跨 MC 版本的 NBT 读取与 DataVersion 辅助类。
 * <p>
 * 仅依赖 {@code 1.21.1 ~ 26.3+} 签名完全一致的 {@link CompoundTag#get(String)}、
 * {@link NbtOps#INSTANCE}、{@link NbtUtils} 与基础 Tag 类型，避免高版本 NBT
 * {@code Optional} 返回值改版和 {@code SharedConstants}/{@code WorldVersion} record 化带来的兼容分支。
 */
public final class NbtRead {

    private static volatile int cachedDataVersion = Integer.MIN_VALUE;

    private NbtRead() {}

    /**
     * 延迟获取当前运行时的 Minecraft 数据版本，避免类加载早于 {@code SharedConstants.tryDetectVersion()}。
     */
    public static int currentDataVersion() {
        int cached = cachedDataVersion;
        if (cached != Integer.MIN_VALUE) {
            return cached;
        }
        int detected = NbtUtils.getDataVersion(NbtUtils.addCurrentDataVersion(new CompoundTag()), -1);
        if (detected > 0) {
            cachedDataVersion = detected;
        }
        return detected;
    }

    public static int dataVersion(CompoundTag tag) {
        return NbtUtils.getDataVersion(tag, -1);
    }

    public static boolean hasInt(CompoundTag tag, String key) {
        return tag.get(key) instanceof IntTag;
    }

    public static boolean hasByte(CompoundTag tag, String key) {
        return tag.get(key) instanceof ByteTag;
    }

    public static int getInt(CompoundTag tag, String key) {
        Tag value = tag.get(key);
        if (value == null) {
            return 0;
        }
        return NbtOps.INSTANCE.getNumberValue(value).result().map(Number::intValue).orElse(0);
    }

    public static byte getByte(CompoundTag tag, String key) {
        Tag value = tag.get(key);
        if (value == null) {
            return 0;
        }
        return NbtOps.INSTANCE.getNumberValue(value).result().map(Number::byteValue).orElse((byte) 0);
    }

    public static String getString(CompoundTag tag, String key) {
        Tag value = tag.get(key);
        return value == null ? "" : asString(value);
    }

    public static String asString(Tag tag) {
        return NbtOps.INSTANCE.getStringValue(tag).result().orElse("");
    }

    public static CompoundTag getCompoundOrNull(CompoundTag tag, String key) {
        return tag.get(key) instanceof CompoundTag compound ? compound : null;
    }

    public static List<CompoundTag> getCompoundList(CompoundTag tag, String key) {
        if (!(tag.get(key) instanceof ListTag list) || list.isEmpty()) {
            return List.of();
        }
        List<CompoundTag> result = new ArrayList<>(list.size());
        for (Tag element : list) {
            if (element instanceof CompoundTag compound) {
                result.add(compound);
            }
        }
        return result;
    }

    public static long[] getLongArrayOrNull(CompoundTag tag, String key) {
        return tag.get(key) instanceof LongArrayTag array ? array.getAsLongArray() : null;
    }

    public static UUID getUuidOrNull(CompoundTag tag, String key) {
        if (!(tag.get(key) instanceof IntArrayTag array)) {
            return null;
        }
        int[] parts = array.getAsIntArray();
        if (parts.length != 4) {
            return null;
        }
        long most = ((long) parts[0] << 32) | Integer.toUnsignedLong(parts[1]);
        long least = ((long) parts[2] << 32) | Integer.toUnsignedLong(parts[3]);
        return new UUID(most, least);
    }

    public static Map<String, String> getStringMap(CompoundTag tag) {
        var streamResult = NbtOps.INSTANCE.getMapValues(tag).result();
        if (streamResult.isEmpty()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        try (var stream = streamResult.get()) {
            stream.forEach(pair -> {
                String k = asString(pair.getFirst());
                String v = asString(pair.getSecond());
                map.put(k, v);
            });
        }
        return map;
    }
}
