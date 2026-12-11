package com.windsor.fuckCn2b2t;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

final class SignInterceptionListener implements Listener, AutoCloseable {
    private final Plugin plugin;
    private final ViolationManager violations;
    private final PluginConfig config;
    private final InterceptionAudit audit;
    private PersonalSignService service;

    SignInterceptionListener(Plugin plugin, ViolationManager violations, PluginConfig config, InterceptionAudit audit) {
        this.plugin = plugin; this.violations = violations; this.config = config; this.audit = audit;
        enablePackets();
    }

    private void enablePackets() {
        if (service != null || !Bukkit.getPluginManager().isPluginEnabled("packetevents")) return;
        try {
            // 隔离可选依赖的类加载：缺少 PacketEvents 时仍可正常启用插件。
            service = (PersonalSignService) Class.forName("com.windsor.fuckCn2b2t.PacketPersonalSignService")
                    .getDeclaredConstructor(Plugin.class).newInstance(plugin);
            plugin.getLogger().info("已启用 PacketEvents 个人告示牌（仅内存缓存）");
        } catch (ReflectiveOperationException | LinkageError exception) {
            plugin.getLogger().warning("个人告示牌初始化失败，降级为取消真实编辑: " + exception);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void edit(SignChangeEvent event) {
        if (!config.isInterceptSign() || !violations.isMuted(event.getPlayer().getUniqueId())) return;
        event.setCancelled(true);
        if (service != null) {
            try { service.edit(event); }
            catch (RuntimeException exception) { plugin.getLogger().warning("个人告示牌发送失败，保留真实原文: " + exception); }
        }
        String content = event.lines().stream().map(PlainTextComponentSerializer.plainText()::serialize)
                .reduce((a, b) -> a + " | " + b).orElse("");
        audit.record(event.getPlayer(), "告示牌拦截", content);
    }

    @EventHandler public void enabled(PluginEnableEvent event) {
        if (event.getPlugin().getName().equalsIgnoreCase("packetevents")) enablePackets();
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void normalEdit(SignChangeEvent event) { if (service != null) service.forget(event); }
    @EventHandler public void disabled(PluginDisableEvent event) {
        if (event.getPlugin().getName().equalsIgnoreCase("packetevents")) close();
    }
    @Override public void close() {
        if (service != null) { try { service.close(); } finally { service = null; } }
    }
}
