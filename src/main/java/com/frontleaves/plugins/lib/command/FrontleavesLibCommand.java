package com.frontleaves.plugins.lib.command;

import com.frontleaves.plugins.lib.FrontleavesLib;
import com.frontleaves.plugins.lib.message.Message;
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.NotNull;

import java.util.Collection;
import java.util.List;

/**
 * {@code /frontleaves-lib} 指令处理器，基于 Paper {@link BasicCommand} 接口实现。
 * <p>
 * 支持子命令：
 * <ul>
 *   <li>{@code reload} — 重载 lib 配置并重建所有 gRPC 通道（需 {@code frontleaves.lib.reload} 权限，默认 OP）</li>
 * </ul>
 *
 * @author xiao_lfeng
 * @version 1.0.0
 */
public class FrontleavesLibCommand implements BasicCommand {

    private final JavaPlugin plugin;

    @Contract(pure = true)
    public FrontleavesLibCommand(@NotNull JavaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void execute(@NotNull CommandSourceStack stack, @NotNull String[] args) {
        CommandSender sender = stack.getSender();

        if (args.length == 0) {
            sendUsage(sender);
            return;
        }

        if ("reload".equalsIgnoreCase(args[0])) {
            handleReload(sender);
        } else {
            sendUsage(sender);
        }
    }

    @Override
    public @NotNull Collection<String> suggest(@NotNull CommandSourceStack stack, @NotNull String[] args) {
        if (args.length == 1) {
            return List.of("reload");
        }
        return List.of();
    }

    private void handleReload(@NotNull CommandSender sender) {
        if (!sender.hasPermission("frontleaves.lib.reload")) {
            Message.of(plugin, "前置").console().sendMessage(
                    "<red>玩家 <white>" + sender.getName() + " <red>尝试执行 /frontleaves-lib reload 但缺少权限");
            sendMessage(sender, "<red>你没有权限执行此指令");
            return;
        }

        try {
            FrontleavesLib.getInstance()
                    .orElseThrow(() -> new IllegalStateException("FrontleavesLib 实例不可用"))
                    .reloadAllChannels();
            Message.of(plugin, "前置").console().info("配置已重新加载并重建 gRPC 通道（由 " + sender.getName() + " 触发）");
            sendMessage(sender, "<green>配置已重新加载，所有 gRPC 通道已重建");
        } catch (Exception e) {
            Message.of(plugin, "前置").console().severe("重载配置失败：" + e.getMessage());
            sendMessage(sender, "<red>重载配置失败，请查看控制台日志");
        }
    }

    private void sendUsage(@NotNull CommandSender sender) {
        sendMessage(sender, "<gray>用法：<white>/frontleaves-lib <reload>");
    }

    private void sendMessage(@NotNull CommandSender sender, @NotNull String message) {
        if (sender instanceof Player player) {
            Message.of(plugin, "前置").player(player.getUniqueId()).sendMessage(message);
        } else {
            Message.of(plugin, "前置").console().sendMessage(message);
        }
    }
}
