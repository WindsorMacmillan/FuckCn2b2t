package com.windsor.fuckCn2b2t;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandException;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;

import java.io.File;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public class ViolationManager {

    private final FuckCn2b2t plugin;
    private final PluginConfig config;
    private final Map<UUID, Integer> violationPoints = new ConcurrentHashMap<>();
    private final Map<UUID, Long> muteEndTime = new ConcurrentHashMap<>();
    private final File dataFile;
    private org.bukkit.configuration.file.YamlConfiguration dataConfig;

    public ViolationManager(FuckCn2b2t plugin, PluginConfig config) {
        this.plugin = plugin;
        this.config = config;
        dataFile = new File(plugin.getDataFolder(), "violations.yml");
        if (!dataFile.exists()) {
            plugin.saveResource("violations.yml", false);
        }
        dataConfig = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(dataFile);
        loadPoints();
        loadMuteData();
    }

    private void loadPoints() {
        for (String key : dataConfig.getKeys(false)) {
            if (key.equals("mute_data")) continue;
            try {
                UUID uuid = UUID.fromString(key);
                int points = dataConfig.getInt(key);
                violationPoints.put(uuid, points);
            } catch (IllegalArgumentException ignored) {}
        }
        plugin.getLogger().info("已加载 " + violationPoints.size() + " 个玩家的违规积分");
    }

    private void loadMuteData() {
        if (dataConfig.contains("mute_data")) {
            for (String key : dataConfig.getConfigurationSection("mute_data").getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(key);
                    long endTime = dataConfig.getLong("mute_data." + key);
                    if (endTime > System.currentTimeMillis()) {
                        muteEndTime.put(uuid, endTime);
                    }
                } catch (IllegalArgumentException ignored) {}
            }
        }
        plugin.getLogger().info("已加载 " + muteEndTime.size() + " 个玩家的禁言数据");
    }

    public synchronized void savePoints() {
        for (Map.Entry<UUID, Integer> entry : violationPoints.entrySet()) {
            dataConfig.set(entry.getKey().toString(), entry.getValue());
        }
        dataConfig.set("mute_data", null);
        for (Map.Entry<UUID, Long> entry : muteEndTime.entrySet()) {
            if (entry.getValue() > System.currentTimeMillis()) {
                dataConfig.set("mute_data." + entry.getKey().toString(), entry.getValue());
            }
        }
        try {
            dataConfig.save(dataFile);
        } catch (Exception e) {
            plugin.getLogger().warning("保存违规积分/禁言数据失败: " + e.getMessage());
        }
    }

    /** 启动时载入、处罚时更新；事件和网络线程只需一次内存查询，无文件 IO。 */
    public boolean isMuted(UUID uuid) {
        Long end = muteEndTime.get(uuid);
        return end != null && end > System.currentTimeMillis();
    }

    public boolean isMuted(Player player) {
        UUID uuid = player.getUniqueId();
        Long end = muteEndTime.get(uuid);
        if (end == null) return false;
        if (end > System.currentTimeMillis()) {
            return true;
        } else {
            if (muteEndTime.remove(uuid, end)) {
                plugin.getEntityTasks().run(player, () -> checkPointsOnMuteEnd(player));
            }
            return false;
        }
    }

    private void checkPointsOnMuteEnd(Player player) {
        if (isMuted(player.getUniqueId())) return;
        int points = getPoints(player);
        if (points >= config.getBanPoints()) {
            String reason = config.getBanMessage().replace('&', '§');
            player.ban(reason, (java.time.Duration) null, null, true);
        } else if (points >= config.getKickPoints()) {
            String reason = config.getKickMessage().replace('&', '§');
            player.kick(Component.text(reason));
        }
    }

    public void addMuteTime(Player player, long minutes) {
        UUID uuid = player.getUniqueId();
        long duration = Math.multiplyExact(minutes, 60_000L);
        long now = System.currentTimeMillis();
        long newEnd = muteEndTime.compute(uuid, (id, end) -> Math.addExact(Math.max(now, end == null ? now : end), duration));
        Bukkit.getLogger().info("玩家 " + player.getName() + " 隐形禁言时间增加 " + minutes + " 分钟，结束时间: " + newEnd);
        savePoints();
    }

    public void removeMute(Player player) {
        UUID uuid = player.getUniqueId();
        if (muteEndTime.remove(uuid) != null) {
            savePoints();
            plugin.getLogger().info("玩家 " + player.getName() + " 的隐形禁言已被管理员手动解除。");
        }
    }

    /**
     * 增加玩家的违规积分，并返回新的总分
     */
    public void addViolation(Player player, String violationReason, String messageContent) {
        UUID uuid = player.getUniqueId();
        int newPoints = violationPoints.merge(uuid, 1, Integer::sum);

        savePoints();

        // 控制台日志
        Bukkit.getLogger().warning(String.format("玩家 %s 尝试%s（违规次数%d），被隐形拦截：%s",
                player.getName(), violationReason, newPoints, messageContent));

        // OP 通知（根据配置）
        if (config.isNotifyOp()) {
            Component notification = Component.text("玩家 ")
                    .append(Component.text(player.getName()))
                    .append(Component.text(" 尝试" + violationReason + "（违规次数" + newPoints + "），被隐形拦截：" + messageContent));
            for (Player online : Bukkit.getOnlinePlayers()) {
                plugin.getEntityTasks().run(online, () -> { if (online.isOp()) online.sendMessage(notification); });
            }
        }

        // 禁言检查
        if (config.getMuteThresholdPoints() > 0 && newPoints % config.getMuteThresholdPoints() == 0) {
            long muteMinutes = (long) config.getMuteBaseDurationMinutes() * (newPoints / config.getMuteThresholdPoints());
            addMuteTime(player, muteMinutes);
        }

        // 警告消息（达到 points-multiple 倍数时发送）
        if (config.getWarningPointsMultiple() > 0 && newPoints % config.getWarningPointsMultiple() == 0) {
            String warnMsg = config.getWarningMessage().replace('&', '§');
            plugin.getEntityTasks().run(player, () -> player.sendMessage(Component.text(warnMsg)));
        }

        var executeCommand = config.getExecuteCommand();
        if (executeCommand == null || newPoints != executeCommand.points()) {
            scheduleDisconnectPenalty(player, uuid, newPoints);
            return;
        }

        String playerName = player.getName();
        try {
            plugin.getScheduler().runGlobal(() -> {
                if (!plugin.isEnabled()) return;
                try {
                    if (executeCommand.equals(config.getExecuteCommand())) {
                        String command = executeCommand.template().replace("{player}", playerName);
                        if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command)) {
                            plugin.getLogger().warning("玩家 " + playerName + " 的自定义违规命令无法识别");
                        }
                    }
                } catch (CommandException exception) {
                    plugin.getLogger().log(Level.WARNING, "玩家 " + playerName + " 的自定义违规命令执行失败", exception);
                } finally {
                    scheduleDisconnectPenalty(player, uuid, newPoints);
                }
            });
        } catch (IllegalPluginAccessException exception) {
            if (plugin.isEnabled()) throw exception;
        }
    }

    private void scheduleDisconnectPenalty(Player player, UUID uuid, int points) {
        plugin.getEntityTasks().run(player, () -> {
            if (points >= config.getBanPoints()) {
                String reason = config.getBanMessage().replace('&', '§');
                player.ban(reason, (java.time.Duration) null, null, true);
                muteEndTime.remove(uuid);
            } else if (points >= config.getKickPoints()) {
                String reason = config.getKickMessage().replace('&', '§');
                player.kick(Component.text(reason));
                muteEndTime.remove(uuid);
            }
            savePoints();
        });
    }

    public int getPoints(Player player) {
        return violationPoints.getOrDefault(player.getUniqueId(), 0);
    }
}
