package io.github.truscdo.foldbackup.mod.command;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** 跨 MC 版本的命令权限、单机主机判定与聊天事件适配器（1.21.1 基线实现）。 */
final class CommandCompat {
    private CommandCompat() {}

    static boolean hasGamemasterPermission(CommandSourceStack source) {
        return source.hasPermission(CommandPermissions.PERMISSION_LEVEL);
    }

    static boolean isSingleplayerOwner(MinecraftServer server, ServerPlayer player) {
        return server.isSingleplayerOwner(player.getGameProfile());
    }

    static ClickEvent runCommandClick(String command) {
        return new ClickEvent(ClickEvent.Action.RUN_COMMAND, command);
    }

    static String runCommandValue(ClickEvent event) {
        return event != null && event.getAction() == ClickEvent.Action.RUN_COMMAND ? event.getValue() : null;
    }

    static HoverEvent showTextHover(Component text) {
        return new HoverEvent(HoverEvent.Action.SHOW_TEXT, text);
    }
}
