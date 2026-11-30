package io.github.truscdo.foldbackup.mod.config;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.IConfigSpec;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforgespi.language.IModInfo;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** 验证各 MC 版本下配置模式（1.21.1 ~ 26.2 为 COMMON，26.3+ 为 LOCAL）及固定文件名。 */
class ConfigCompatTest {

    @Test
    void registersLocalNonSyncedTypeWithFixedServerFileName() {
        RecordingModContainer container = new RecordingModContainer();

        FoldBackupConfig config = new FoldBackupConfig(container);

        String expectedType = Arrays.stream(ModConfig.Type.values())
                .anyMatch(t -> "LOCAL".equals(t.name()))
                ? "LOCAL"
                : "COMMON";
        assertEquals(expectedType, container.type.name());
        assertEquals("foldbackup-server.toml", container.fileName);
        assertSame(config.getSpec(), container.spec);
    }

    private static final class RecordingModContainer extends ModContainer {
        private ModConfig.Type type;
        private IConfigSpec spec;
        private String fileName;

        private RecordingModContainer() {
            super(stubModInfo());
        }

        @Override
        public void registerConfig(ModConfig.Type type, IConfigSpec configSpec) {
            throw new AssertionError("Should explicitly specify foldbackup-server.toml");
        }

        @Override
        public void registerConfig(ModConfig.Type type, IConfigSpec configSpec, String fileName) {
            this.type = type;
            this.spec = configSpec;
            this.fileName = fileName;
        }

        @Override
        public IEventBus getEventBus() {
            return null;
        }

        private static IModInfo stubModInfo() {
            return (IModInfo) Proxy.newProxyInstance(
                    IModInfo.class.getClassLoader(),
                    new Class<?>[] { IModInfo.class },
                    (proxy, method, args) -> "getModId".equals(method.getName()) ? "foldbackup" : null);
        }
    }
}
