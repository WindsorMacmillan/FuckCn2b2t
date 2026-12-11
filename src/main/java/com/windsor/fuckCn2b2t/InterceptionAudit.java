package com.windsor.fuckCn2b2t;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

final class InterceptionAudit {
    private final PluginConfig config;
    private final EntityTaskScope tasks;

    InterceptionAudit(PluginConfig config, EntityTaskScope tasks) {
        this.config = config;
        this.tasks = tasks;
    }

    void record(Player player, String action, String detail) {
        record(player == null ? "自动转移" : player.getName(), action, detail);
    }

    void record(String actor, String action, String detail) {
        // 限制单条长度并去掉控制字符，避免书本正文刷屏或伪造多行日志。
        String text = ("[聊天管制-" + action + "] " + actor + ": " + detail)
                .replaceAll("[\\p{Cntrl}§]", " ");
        if (text.length() > 1200) text = text.substring(0, 1200) + "…";
        Bukkit.getLogger().info(text);
        if (!config.isNotifyOp() || tasks == null) return;
        Component message = Component.text(text.length() > 400 ? text.substring(0, 400) + "…" : text);
        for (Player online : Bukkit.getOnlinePlayers()) {
            tasks.run(online, () -> { if (online.isOp()) online.sendMessage(message); });
        }
    }
}
