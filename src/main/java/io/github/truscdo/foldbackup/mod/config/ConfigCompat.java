package io.github.truscdo.foldbackup.mod.config;

import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.ModConfigSpec;

/** 跨 MC 版本的模组配置注册适配器（1.21.1 ~ 26.2 实现）。 */
final class ConfigCompat {
    private ConfigCompat() {}

    static void registerConfig(ModContainer container, ModConfigSpec spec) {
        container.registerConfig(ModConfig.Type.COMMON, spec, "foldbackup-server.toml");
    }
}
