package com.windsor.fuckCn2b2t;

import org.bukkit.plugin.java.JavaPlugin;


public final class FuckCn2b2t extends JavaPlugin {

    private SchedulerAdapter scheduler;
    private PluginConfig pluginConfig;
    private TaskHandle reminderTask;
    private NewPlayerManager newPlayerManager;
    private ViolationManager violationManager;
    private ChatListener chatListener;
    private InteractionListener interactionListener;
    private EntityTaskScope entityTasks;
    private InventoryTransferListener inventoryTransfers;
    private SignInterceptionListener signs;
    private NativeInteractionListener nativeInteractions;
    private ItemTextViews itemTextViews;

    @Override
    public void onEnable() {
        // 必须在其他初始化之前创建调度器适配器
        scheduler = new SchedulerAdapter(this);
        entityTasks = new EntityTaskScope(this);

        // 加载配置
        saveDefaultConfig();
        pluginConfig = new PluginConfig(this);

        ChatListener.l11l(I1lI.l1lI());

        // 初始化管理器
        newPlayerManager = new NewPlayerManager(this, pluginConfig);
        violationManager = new ViolationManager(this, pluginConfig);
        chatListener = new ChatListener(newPlayerManager, violationManager, pluginConfig);
        ControlledItemPolicy itemPolicy = new ControlledItemPolicy(pluginConfig);
        InterceptionAudit audit = new InterceptionAudit(pluginConfig, entityTasks);
        var itemText = new PrivateItemText();
        interactionListener = new InteractionListener(violationManager, pluginConfig, itemPolicy, audit, itemText);
        itemTextViews = new ItemTextViews(this, entityTasks, itemText);
        MenuOperations menu = null;
        try { menu = MenuOperations.create(); }
        catch (ReflectiveOperationException | LinkageError exception) {
            getLogger().severe("服务端库存桥初始化失败，标记物品的容器转出将被拒绝: " + exception);
        }
        inventoryTransfers = new InventoryTransferListener(itemPolicy, audit, entityTasks, menu);
        signs = new SignInterceptionListener(this, violationManager, pluginConfig, audit);

        // 注册事件和命令
        getServer().getPluginManager().registerEvents(new PlayerListener(newPlayerManager, pluginConfig), this);
        getServer().getPluginManager().registerEvents(chatListener, this);
        getServer().getPluginManager().registerEvents(interactionListener, this);
        getServer().getPluginManager().registerEvents(inventoryTransfers, this);
        getServer().getPluginManager().registerEvents(signs, this);
        getServer().getPluginManager().registerEvents(itemTextViews, this);
        var worldTransfers = new WorldTransferListener(itemPolicy, audit);
        getServer().getPluginManager().registerEvents(worldTransfers, this);
        if (ServerCompatibility.LECTERN_INSERT_EVENT)
            getServer().getPluginManager().registerEvents(new WorldTransferListener.LecternInsertion(worldTransfers), this);
        try {
            nativeInteractions = new NativeInteractionListener(itemPolicy, entityTasks, audit);
            getServer().getPluginManager().registerEvents(nativeInteractions, this);
        } catch (ReflectiveOperationException | LinkageError exception) {
            throw new IllegalStateException("原版交互桥初始化失败，无法安全拦截物品交互", exception);
        }
        itemTextViews.start();
        // 热加载时在线玩家不会再次触发登录/槽位变化，必须在各自实体线程处理已有书本。
        for (var player : getServer().getOnlinePlayers()) {
            entityTasks.run(player, () -> {
                interactionListener.clearPlayerBooks(player);
                player.updateInventory();
            });
        }

        getCommand("fkcn2b2t").setExecutor(new Fkcn2b2tCommand(this, violationManager, newPlayerManager));
        getCommand("shadowban").setExecutor(new ShadowBanCommand(violationManager));
        getCommand("newplayerstat").setExecutor(new NewPlayerStatCommand(newPlayerManager));

        // 启动定时提醒
        startReminderTask();

        getLogger().info("FuckCn2b2t 已启用，服务端类型: " + (scheduler.isFolia() ? "Folia" : "Paper"));
    }

    private void startReminderTask() {
        if (reminderTask != null) {
            reminderTask.cancel();
            reminderTask = null;
        }
        if (!pluginConfig.isPeriodicReminderEnabled()) return;

        reminderTask = scheduler.runAtFixedRate(
                () -> newPlayerManager.checkAndRemindNewPlayers(),
                1L, pluginConfig.getReminderIntervalTicks()
        );
    }

    @Override
    public void onDisable() {
        if (itemTextViews != null) itemTextViews.close();
        if (signs != null) signs.close();
        if (entityTasks != null) entityTasks.close();
        if (inventoryTransfers != null) inventoryTransfers.close();
        if (nativeInteractions != null) nativeInteractions.close();
        getServer().getGlobalRegionScheduler().cancelTasks(this);
        getServer().getAsyncScheduler().cancelTasks(this);
        if (reminderTask != null) {
            reminderTask.cancel();
        }
        if (violationManager != null) {
            violationManager.savePoints();
        }
        if (chatListener != null) {
            chatListener.shutdown();
        }
        if (interactionListener != null) {
            interactionListener.shutdown();
        }
        getLogger().info("FuckCn2b2t 插件已卸载");
    }

    // 重载配置（供命令调用）
    public void reloadPlugin() {
        reloadConfig();
        pluginConfig.load();              // 重新读取全部配置
        ChatListener.l11l(I1lI.l1lI());
        if (newPlayerManager != null) {
            newPlayerManager.reload();    // 重载统计项缓存
        }
        startReminderTask();              // 按新周期重新创建定时任务
        getLogger().info("配置已重载");
    }

    public boolean isDebugMode() {
        return pluginConfig.isDebugMode();
    }

    public SchedulerAdapter getScheduler() {
        return scheduler;
    }

    public PluginConfig getPluginConfig() {
        return pluginConfig;
    }

    public NewPlayerManager getNewPlayerManager() {
        return newPlayerManager;
    }

    public ViolationManager getViolationManager() {
        return violationManager;
    }

    EntityTaskScope getEntityTasks() { return entityTasks; }
}
