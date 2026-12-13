package io.github.truscdo.foldbackup.core.backup;

/**
 * 每次提交快照时执行的主动抽稀模式。
 */
public enum ThinningMode {
    /** 不主动抽稀，仅执行硬边界（年龄/容量/剩余空间）兜底清理。 */
    OFF,
    /** 平滑平台 + 幂律衰减最小间隔抽稀：近端平台内完整保留，远期按距今年龄平滑幂律降密并动态合并中间快照。 */
    POWER,
    /** 固定周期分桶：按自然小时、自然日、自然周（周一为界）与自然月非空桶配额抽稀。 */
    GFS
}
