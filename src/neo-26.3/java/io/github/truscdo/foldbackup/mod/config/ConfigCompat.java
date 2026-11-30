package io.github.truscdo.foldbackup.mod.config;

import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.ModConfigSpec;

/** 跨 MC 版本的模组配置注册适配器（26.3+ 实现）。 */
final class ConfigCompat {
    private ConfigCompat() {}

    static void registerConfig(ModContainer container, ModConfigSpec spec) {
        // 26.3 将原 SERVER 拆分为同步到客户端的 SYNCED 与纯本地 LOCAL；备份配置无需同步，显式沿用原文件名保持兼容。
        container.registerConfig(ModConfig.Type.LOCAL, spec, "foldbackup-server.toml");
    }
}
