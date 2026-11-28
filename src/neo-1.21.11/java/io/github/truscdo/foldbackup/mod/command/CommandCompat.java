package io.github.truscdo.foldbackup.mod.command;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;

/** 跨 MC 版本的命令权限、单机主机判定与聊天事件适配器（1.21.11 ~ 26.2 实现）。 */
final class CommandCompat {
    private CommandCompat() {}

    static boolean hasGamemasterPermission(CommandSourceStack source) {
        return source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    static boolean isSingleplayerOwner(MinecraftServer server, ServerPlayer player) {
        return server.isSingleplayerOwner(player.nameAndId());
    }

    static ClickEvent runCommandClick(String command) {
        return new ClickEvent.RunCommand(command);
    }

    static String runCommandValue(ClickEvent event) {
        return event instanceof ClickEvent.RunCommand run ? run.command() : null;
    }

    static HoverEvent showTextHover(Component text) {
        return new HoverEvent.ShowText(text);
    }
}
