package io.github.truscdo.foldbackup.mod.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import io.github.truscdo.foldbackup.core.BackupExporter;
import io.github.truscdo.foldbackup.core.PageSlice;
import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import io.github.truscdo.foldbackup.mod.ChunkPosUtil;
import io.github.truscdo.foldbackup.mod.FoldBackupMod;
import io.github.truscdo.foldbackup.mod.NbtRead;
import io.github.truscdo.foldbackup.mod.preview.PreviewIntegrationProbe;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.List;
import java.util.UUID;

/**
 * 仅在 {@code -Dfoldbackup.testMode=true} 下注册的集成测试探针命令，
 * 用于在真实多版本服务端中验证依赖服务端/玩家上下文的 {@code Preview}、交互式列表和底层兼容工具。
 */
final class IntegrationTestProbeCommand {

    private IntegrationTestProbeCommand() {}

    static void register(CommandDispatcher<CommandSourceStack> dispatcher, FoldBackupMod mod) {
        dispatcher.register(Commands.literal("foldbackup")
                .requires(CommandPermissions::canManageBackups)
                .then(Commands.literal("_test")
                        .then(Commands.literal("preview")
                                .then(Commands.argument("snapshotId", StringArgumentType.word())
                                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                                .then(Commands.argument("z", IntegerArgumentType.integer())
                                                        .then(Commands.argument("probeY", IntegerArgumentType.integer())
                                                                .executes(ctx -> runPreviewProbe(ctx, mod)))))))
                        .then(Commands.literal("list-interactive")
                                .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                        .then(Commands.argument("pageSize", IntegerArgumentType.integer(1))
                                                .executes(ctx -> runListInteractiveProbe(ctx, mod)))))
                        .then(Commands.literal("compat")
                                .executes(IntegrationTestProbeCommand::runCompatProbe))
                        .then(Commands.literal("reload-index")
                                .executes(ctx -> runReloadIndexProbe(ctx, mod)))
                        .then(Commands.literal("chunk-ready")
                                .then(Commands.argument("x", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(IntegrationTestProbeCommand::runChunkReadyProbe))))));
    }

    /**
     * 仅限串行集成测试探针调用：直接读取快照而不经过 {@code mod.readPreviewAsync} 仓库锁。
     */
    private static int runPreviewProbe(CommandContext<CommandSourceStack> ctx, FoldBackupMod mod) {
        CommandSourceStack source = ctx.getSource();
        BackendGuard.RollbackHandles backend = BackendGuard.requireRollbackHandles(source, mod);
        if (backend == null) {
            return 0;
        }
        String snapshotId = StringArgumentType.getString(ctx, "snapshotId");
        Long epochSeconds = BackendGuard.resolveEpoch(source, mod, backend.store(), snapshotId);
        if (epochSeconds == null) {
            return 0;
        }
        int x = IntegerArgumentType.getInteger(ctx, "x");
        int z = IntegerArgumentType.getInteger(ctx, "z");
        int probeY = IntegerArgumentType.getInteger(ctx, "probeY");
        try {
            String summary = PreviewIntegrationProbe.run(
                    source.getLevel(), backend.store(), backend.blobs(), epochSeconds, x, z, probeY);
            source.sendSuccess(() -> Component.literal(summary), false);
            return Command.SINGLE_SUCCESS;
        } catch (Exception e) {
            FoldBackupMod.LOG.error("Preview integration probe failed", e);
            source.sendFailure(Component.literal("PREVIEW_PROBE_FAILED: " + e.getMessage()));
            return 0;
        }
    }

    private static int runListInteractiveProbe(CommandContext<CommandSourceStack> ctx, FoldBackupMod mod) {
        CommandSourceStack source = ctx.getSource();
        SnapshotStore store = BackendGuard.requireSnapshotStore(source, mod);
        if (store == null) {
            return 0;
        }
        int page = IntegerArgumentType.getInteger(ctx, "page");
        int pageSize = IntegerArgumentType.getInteger(ctx, "pageSize");
        try {
            BackupExporter.SnapshotListView view = new BackupExporter(store).listSnapshotsWithSummary();
            PageSlice<BackupExporter.SnapshotInfo> slice = PageSlice.of(view.snapshots(), page, pageSize);

            List<Component> enLines = SnapshotListFormatter.formatPage(view, slice, "en_us", true);
            List<Component> zhLines = SnapshotListFormatter.formatPage(view, slice, "zh_cn", true);
            verifyFormattedPage(enLines, slice);
            verifyFormattedPage(zhLines, slice);

            String result = "LIST_INTERACTIVE_OK page=" + slice.page() + "/" + slice.totalPages()
                    + " rows=" + slice.items().size()
                    + " multipage=" + slice.isMultiPage()
                    + " prev=" + slice.hasPrevious()
                    + " next=" + slice.hasNext();
            source.sendSuccess(() -> Component.literal(result), false);
            return Command.SINGLE_SUCCESS;
        } catch (Exception e) {
            FoldBackupMod.LOG.error("List interactive probe failed", e);
            source.sendFailure(Component.literal("LIST_INTERACTIVE_FAILED: " + e.getMessage()));
            return 0;
        }
    }

    private static void verifyFormattedPage(List<Component> lines, PageSlice<BackupExporter.SnapshotInfo> slice) {
        int expectedLines = 4 + slice.items().size() + (slice.isMultiPage() ? 1 : 0);
        check(lines.size() == expectedLines, "Expected " + expectedLines + " lines, got " + lines.size());

        List<BackupExporter.SnapshotInfo> items = slice.items();
        for (int i = 0; i < items.size(); i++) {
            BackupExporter.SnapshotInfo snapshot = items.get(i);
            Component row = lines.get(4 + i);
            ClickEvent click = row.getStyle().getClickEvent();
            HoverEvent hover = row.getStyle().getHoverEvent();
            String expectedCommand = "/foldbackup info " + snapshot.id;
            check(expectedCommand.equals(CommandCompat.runCommandValue(click)),
                    "Row click event missing expected info command for " + snapshot.id + ": " + click);
            check(hover != null, "Row hover event missing for " + snapshot.id);
        }

        if (slice.isMultiPage()) {
            List<Component> buttons = lines.getLast().getSiblings().stream()
                    .filter(c -> c.getString().startsWith("["))
                    .toList();
            check(buttons.size() == 4, "Expected 4 navigation buttons, got " + buttons.size());
            verifyNavButton(buttons.get(0), slice.hasPrevious(), "/foldbackup list 1");
            verifyNavButton(buttons.get(1), slice.hasPrevious(), "/foldbackup list " + (slice.page() - 1));
            verifyNavButton(buttons.get(2), slice.hasNext(), "/foldbackup list " + (slice.page() + 1));
            verifyNavButton(buttons.get(3), slice.hasNext(), "/foldbackup list " + slice.totalPages());
        }
    }

    private static void verifyNavButton(Component button, boolean enabled, String expectedCommand) {
        ClickEvent click = button.getStyle().getClickEvent();
        HoverEvent hover = button.getStyle().getHoverEvent();
        if (enabled) {
            check(expectedCommand.equals(CommandCompat.runCommandValue(click)),
                    "Enabled nav button missing command '" + expectedCommand + "': " + click);
            check(hover != null, "Enabled nav button missing hover event: " + button.getString());
        } else {
            check(click == null && hover == null,
                    "Disabled nav button must not have click/hover events: " + button.getString());
        }
    }

    private static int runCompatProbe(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        try {
            int currentVersion = NbtRead.currentDataVersion();
            check(currentVersion > 0, "Expected positive DataVersion, got " + currentVersion);

            CompoundTag tag = new CompoundTag();
            tag.putInt("DataVersion", currentVersion);
            tag.putByte("Y", (byte) -4);
            tag.putString("id", "minecraft:chest");
            tag.putString("str", "hello");
            tag.putLong("notInt", 42L);
            CompoundTag nested = new CompoundTag();
            nested.putInt("k", 7);
            tag.put("nested", nested);
            tag.put("longs", new LongArrayTag(new long[] {1L, 2L}));

            UUID uuid = UUID.fromString("12345678-9abc-def0-1234-56789abcdef0");
            tag.put("UUID", new IntArrayTag(new int[] {
                    (int) (uuid.getMostSignificantBits() >> 32),
                    (int) uuid.getMostSignificantBits(),
                    (int) (uuid.getLeastSignificantBits() >> 32),
                    (int) uuid.getLeastSignificantBits()
            }));
            tag.put("badUuid", new IntArrayTag(new int[] {1, 2}));

            ListTag items = new ListTag();
            CompoundTag c1 = new CompoundTag();
            c1.putString("k", "v1");
            CompoundTag c2 = new CompoundTag();
            c2.putString("k", "v2");
            items.add(c1);
            items.add(c2);
            tag.put("items", items);

            check(NbtRead.dataVersion(tag) == currentVersion, "dataVersion mismatch");
            check(NbtRead.dataVersion(new CompoundTag()) == -1, "empty dataVersion must be -1");
            check(NbtRead.hasInt(tag, "DataVersion") && !NbtRead.hasInt(tag, "notInt"), "hasInt failed");
            check(NbtRead.hasByte(tag, "Y") && !NbtRead.hasByte(tag, "DataVersion"), "hasByte failed");
            check(NbtRead.getInt(tag, "DataVersion") == currentVersion && NbtRead.getInt(tag, "missing") == 0,
                    "getInt failed");
            check(NbtRead.getByte(tag, "Y") == (byte) -4 && NbtRead.getByte(tag, "missing") == 0, "getByte failed");
            check("minecraft:chest".equals(NbtRead.getString(tag, "id")) && NbtRead.getString(tag, "missing").isEmpty(),
                    "getString failed");
            check("hello".equals(NbtRead.asString(tag.get("str"))), "asString(string) failed");
            check(NbtRead.asString(tag.get("DataVersion")).isEmpty(), "asString(int) must be empty");
            check(NbtRead.getCompoundOrNull(tag, "nested") != null
                    && NbtRead.getCompoundOrNull(tag, "id") == null, "getCompoundOrNull failed");
            long[] longs = NbtRead.getLongArrayOrNull(tag, "longs");
            check(longs != null && longs.length == 2 && longs[0] == 1L && longs[1] == 2L
                    && NbtRead.getLongArrayOrNull(tag, "id") == null, "getLongArrayOrNull failed");
            check(uuid.equals(NbtRead.getUuidOrNull(tag, "UUID"))
                    && NbtRead.getUuidOrNull(tag, "badUuid") == null
                    && NbtRead.getUuidOrNull(tag, "missing") == null, "getUuidOrNull failed");
            check(NbtRead.getCompoundList(tag, "items").size() == 2
                    && NbtRead.getCompoundList(tag, "missing").isEmpty(), "getCompoundList failed");

            int[][] cases = {{0, 0}, {1, -1}, {-1, 1}, {-32768, 32767}, {1875000, -1875000}};
            for (int[] c : cases) {
                ChunkPos pos = new ChunkPos(c[0], c[1]);
                check(ChunkPosUtil.x(pos) == c[0] && ChunkPosUtil.z(pos) == c[1], "ChunkPosUtil x/z mismatch");
                check(ChunkPosUtil.pack(pos) == ChunkPosUtil.pack(c[0], c[1]), "ChunkPosUtil pack mismatch");
            }

            source.sendSuccess(() -> Component.literal("COMPAT_PROBE_OK dataVersion=" + currentVersion), false);
            return Command.SINGLE_SUCCESS;
        } catch (Exception e) {
            FoldBackupMod.LOG.error("Compat probe failed", e);
            source.sendFailure(Component.literal("COMPAT_PROBE_FAILED: " + e.getMessage()));
            return 0;
        }
    }

    private static int runReloadIndexProbe(CommandContext<CommandSourceStack> ctx, FoldBackupMod mod) {
        CommandSourceStack source = ctx.getSource();
        SnapshotStore store = BackendGuard.requireSnapshotStore(source, mod);
        if (store == null) {
            return 0;
        }
        try (var ignored = store.beginWrite()) {
            source.sendSuccess(() -> Component.literal("INDEX_RELOADED"), false);
            return Command.SINGLE_SUCCESS;
        } catch (Exception e) {
            FoldBackupMod.LOG.error("Reload index probe failed", e);
            source.sendFailure(Component.literal("INDEX_RELOAD_FAILED: " + e.getMessage()));
            return 0;
        }
    }

    private static int runChunkReadyProbe(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        ServerLevel level = source.getLevel();
        int x = IntegerArgumentType.getInteger(ctx, "x");
        int z = IntegerArgumentType.getInteger(ctx, "z");
        boolean chunkLoaded = level.getChunkSource().getChunkNow(x, z) != null;
        boolean entitiesLoaded = level.areEntitiesLoaded(ChunkPosUtil.pack(x, z));
        if (chunkLoaded && entitiesLoaded) {
            source.sendSuccess(() -> Component.literal("CHUNK_READY"), false);
            return Command.SINGLE_SUCCESS;
        }
        source.sendFailure(Component.literal(
                "CHUNK_NOT_READY chunk=" + chunkLoaded + " entities=" + entitiesLoaded));
        return 0;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}

