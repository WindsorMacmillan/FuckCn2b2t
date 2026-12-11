package com.windsor.fuckCn2b2t;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** 一次性实体任务也必须在完成、实体退休及热卸载时释放引用。 */
final class EntityTaskScope implements AutoCloseable {
    private final Plugin plugin;
    private final Set<Entry> pending = new HashSet<>();
    private boolean closed;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);

    EntityTaskScope(Plugin plugin) { this.plugin = plugin; }

    void run(Player player, Runnable action) { run(player, action, () -> {}); }

    synchronized void run(Player player, Runnable action, Runnable abandoned) {
        if (closed) { abandoned.run(); return; }
        Entry entry = new Entry(abandoned);
        pending.add(entry);
        try {
            entry.task = player.getScheduler().run(plugin, ignored -> {
                lifecycle.readLock().lock();
                try {
                    synchronized (this) { if (closed) return; }
                    action.run();
                } finally { lifecycle.readLock().unlock(); release(entry); }
            }, () -> abandon(entry));
            if (entry.task == null) abandon(entry);
        } catch (RuntimeException exception) {
            abandon(entry);
            if (!closed && plugin.isEnabled()) throw exception;
        }
    }

    private synchronized void release(Entry entry) { pending.remove(entry); }
    private synchronized void abandon(Entry entry) { if (pending.remove(entry)) entry.abandoned.run(); }

    @Override public void close() {
        // 极少数插件会在交互回调中卸载本插件；避免当前任务升级读锁而死锁。
        if (lifecycle.getReadHoldCount() > 0) { cancelPending(); return; }
        lifecycle.writeLock().lock();
        try {
            cancelPending();
        } finally { lifecycle.writeLock().unlock(); }
    }

    private synchronized void cancelPending() {
        closed = true;
        for (Entry entry : Set.copyOf(pending)) {
            if (entry.task != null) entry.task.cancel();
            abandon(entry);
        }
    }

    private static final class Entry {
        ScheduledTask task;
        final Runnable abandoned;
        Entry(Runnable abandoned) { this.abandoned = abandoned; }
    }
}
