package com.windsor.fuckCn2b2t;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

final class ItemTextViews implements Listener, AutoCloseable {
    private final Plugin plugin;
    private final EntityTaskScope tasks;
    private final PrivateItemText text;
    private Runnable unregister;
    private boolean closed;

    ItemTextViews(Plugin plugin, EntityTaskScope tasks, PrivateItemText text) {
        this.plugin = plugin;
        this.tasks = tasks;
        this.text = text;
    }

    synchronized void start() {
        if (closed || unregister != null) return;
        var dependency = plugin.getServer().getPluginManager().getPlugin("packetevents");
        if (dependency == null || !dependency.isEnabled()) return;
        try {
            if (!dependency.getPluginMeta().getVersion().startsWith("2.14.")) throw new IllegalStateException("需要 PacketEvents 2.14.x");
            unregister = (Runnable) Class.forName("com.windsor.fuckCn2b2t.PacketItemTextViews")
                    .getDeclaredConstructor(PrivateItemText.class).newInstance(text);
        } catch (ReflectiveOperationException | LinkageError | IllegalStateException exception) {
            plugin.getLogger().warning("物品个人显示不可用；受控物品保持空白: " + exception);
        }
    }

    @EventHandler public void enabled(PluginEnableEvent event) {
        if (!event.getPlugin().getName().equalsIgnoreCase("packetevents")) return;
        start();
        refresh();
    }

    @EventHandler public void disabled(PluginDisableEvent event) {
        if (!event.getPlugin().getName().equalsIgnoreCase("packetevents")) return;
        detach();
        refresh();
    }

    private void refresh() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (text.view(player.getUniqueId()) != null) tasks.run(player, player::updateInventory);
        }
    }

    private synchronized void detach() {
        Runnable current = unregister;
        unregister = null;
        if (current == null) return;
        try { current.run(); }
        catch (RuntimeException | LinkageError exception) {
            plugin.getLogger().warning("无法注销物品个人显示监听: " + exception);
        }
    }

    @Override public synchronized void close() {
        closed = true;
        detach();
    }
}
