package com.windsor.fuckCn2b2t;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static com.windsor.fuckCn2b2t.ControlledItemPolicy.*;

final class InventoryTransferListener implements Listener {
    private static final boolean BUNDLE_ACTIONS = ServerCompatibility.hasField(InventoryAction.class, "PICKUP_FROM_BUNDLE");
    private final ControlledItemPolicy policy;
    private final InterceptionAudit audit;
    private final EntityTaskScope tasks;
    private final MenuOperations menu;
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();
    private final Set<UUID> checking = ConcurrentHashMap.newKeySet();

    InventoryTransferListener(ControlledItemPolicy policy, InterceptionAudit audit, EntityTaskScope tasks, MenuOperations menu) {
        this.policy = policy; this.audit = audit; this.tasks = tasks; this.menu = menu;
    }

    static boolean external(InventoryView view, int rawSlot) {
        return rawSlot >= 0 && rawSlot < view.getTopInventory().getSize()
                && view.getType() != InventoryType.CRAFTING && view.getType() != InventoryType.CREATIVE
                && !view.getTopInventory().equals(view.getBottomInventory());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void click(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (checking.contains(player.getUniqueId())) return;
        if (pending.contains(player.getUniqueId())) { event.setCancelled(true); return; }
        InventoryView view = event.getView();
        boolean outside = external(view, event.getRawSlot());
        var action = normalizeAction(event.getAction());
        var bundle = bundleAction(action, event);
        try {
            // 打开容器后也可能有新物品进入，不能只依赖打开时扫描或玩家槽位变化。
            // 原版在事件返回后才重新读取槽位执行 clicked；清理源槽位后可正常完成取回。
            if (action == InventoryAction.COLLECT_TO_CURSOR && external(view, 0)) {
                for (int raw = 0; raw < view.getTopInventory().getSize(); raw++) cleanIncoming(player, view, raw);
            } else if (outside && (bundle.slotSource() || takesFromSlot(action))) {
                cleanIncoming(player, view, event.getRawSlot());
            }
        } catch (IllegalArgumentException exception) {
            event.setCancelled(true);
            audit.record(player, "取回拒绝", exception.getMessage());
            return;
        }
        // -2 表示当前鼠标光标；-3 表示没有向外转出的源。
        int source = -3;
        boolean playerSlot = false;
        if (bundle != BundleAction.NONE) source = bundle.slotSource() ? event.getRawSlot() : -2;
        else switch (action) {
            case PLACE_ALL, PLACE_SOME, PLACE_ONE, SWAP_WITH_CURSOR -> { if (outside) source = -2; }
            case MOVE_TO_OTHER_INVENTORY -> {
                if (!outside && external(view, 0)) source = event.getRawSlot();
            }
            case HOTBAR_SWAP -> {
                if (outside) {
                    source = event.getClick() == ClickType.SWAP_OFFHAND ? 40 : event.getHotbarButton();
                    playerSlot = true;
                }
            }
            default -> { }
        }
        if (source == -3) return;
        ItemStack sourceItem = source == -2 ? view.getCursor() : playerSlot
                ? player.getInventory().getItem(source) : view.getItem(source);
        Result result;
        try { result = bundle.extraction()
                ? policy.received(sourceItem, player.getUniqueId()) : policy.outgoing(sourceItem); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); audit.record(player, "转移拒绝", exception.getMessage()); return; }
        if (!result.changed()) return;
        ItemStack original = copy(sourceItem);
        event.setCancelled(true);
        if (menu == null) { audit.record(player, "转移拒绝", "服务端库存桥不可用，标记物品保留在原处"); return; }
        Snapshot before = new Snapshot(player, view, view.getCursor());
        int origin = source;
        boolean inventorySlot = playerSlot;
        var click = event.getClick();
        int raw = event.getRawSlot(), hotbar = event.getHotbarButton();
        pending.add(player.getUniqueId());
        tasks.run(player, () -> {
            try {
                if (!before.matches(player)) return;
                // 首次取消会使排在本监听器之后的 ignoreCancelled 保护监听器跳过。
                // 提交前以原始物品重发同一事件；本监听器旁路，其他插件仍可拒绝或接管。
                if (!approved(player, event) || !before.matches(player)) return;
                putSource(player, view, origin, inventorySlot, result.item());
                menu.click(player, view, raw, click, hotbar);
                // 只恢复原始源的余量。转出的副本在原版事务运行前已清理。
                ItemStack rest = getSource(player, view, origin, inventorySlot);
                int retained = 0;
                boolean swappedTarget = (action == InventoryAction.SWAP_WITH_CURSOR || action == InventoryAction.HOTBAR_SWAP)
                        && raw >= 0 && !empty(before.slots[raw]) && Objects.equals(rest, before.slots[raw]);
                if (!swappedTarget && !empty(rest) && rest.isSimilar(result.item())) {
                    retained = rest.getAmount();
                    putSource(player, view, origin, inventorySlot, policy.restoreText(rest, original));
                }
                if (action == InventoryAction.MOVE_TO_OTHER_INVENTORY && before.topUnchanged(view)) {
                    // 炉子等界面可能把不适用的物品在快捷栏与背包间移动。
                    // 没有外部转移时恢复个人内容，绝不把清理状态留在内部移动中。
                    before.restorePersonalText(player, policy, result.item(), original, view.convertSlot(origin));
                    retained = original.getAmount();
                }
                if (retained < original.getAmount()) audit.record(player, "物品转出",
                        (original.getAmount() - retained) + " 个，" + result.summary());
            } catch (ReflectiveOperationException | RuntimeException exception) {
                // 不在异常后覆盖整个快照：原版可能已扣除物品，盲目回滚会复制物品。
                audit.record(player, "库存事务异常", exception.toString());
            } finally {
                pending.remove(player.getUniqueId());
                player.updateInventory();
            }
        }, () -> pending.remove(player.getUniqueId()));
    }

    private static boolean takesFromSlot(InventoryAction action) {
        return switch (action) {
            case PICKUP_ALL, PICKUP_SOME, PICKUP_HALF, PICKUP_ONE, MOVE_TO_OTHER_INVENTORY,
                    SWAP_WITH_CURSOR, HOTBAR_SWAP, CLONE_STACK,
                    DROP_ALL_SLOT, DROP_ONE_SLOT -> true;
            default -> false;
        };
    }

    private static InventoryAction normalizeAction(InventoryAction action) {
        return action.name().equals("HOTBAR_MOVE_AND_READD") ? InventoryAction.HOTBAR_SWAP : action;
    }

    private static BundleAction bundleAction(InventoryAction action, InventoryClickEvent event) {
        return switch (action.name()) {
            case "PLACE_FROM_BUNDLE" -> BundleAction.TAKE_FROM_CURSOR;
            case "PICKUP_FROM_BUNDLE" -> BundleAction.TAKE_FROM_SLOT;
            case "PLACE_ALL_INTO_BUNDLE", "PLACE_SOME_INTO_BUNDLE" -> BundleAction.INSERT_FROM_CURSOR;
            case "PICKUP_ALL_INTO_BUNDLE", "PICKUP_SOME_INTO_BUNDLE" -> BundleAction.INSERT_FROM_SLOT;
            default -> BUNDLE_ACTIONS ? BundleAction.NONE : legacyBundleAction(event);
        };
    }

    static BundleAction legacyBundleAction(InventoryClickEvent event) {
        if (event.getRawSlot() < 0 || event.getClick() != ClickType.RIGHT) return BundleAction.NONE;
        ItemStack cursor = event.getCursor(), slot = event.getCurrentItem();
        if (isBundle(cursor)) return empty(slot) ? BundleAction.TAKE_FROM_CURSOR : BundleAction.INSERT_FROM_SLOT;
        if (isBundle(slot)) return empty(cursor) ? BundleAction.TAKE_FROM_SLOT : BundleAction.INSERT_FROM_CURSOR;
        return BundleAction.NONE;
    }

    private static boolean isBundle(ItemStack item) {
        return !empty(item) && (item.getType() == Material.BUNDLE || item.getType().name().endsWith("_BUNDLE"));
    }

    enum BundleAction {
        NONE, TAKE_FROM_CURSOR, TAKE_FROM_SLOT, INSERT_FROM_CURSOR, INSERT_FROM_SLOT;

        boolean slotSource() { return this == TAKE_FROM_SLOT || this == INSERT_FROM_SLOT; }
        boolean extraction() { return this == TAKE_FROM_CURSOR || this == TAKE_FROM_SLOT; }
    }

    private void cleanIncoming(Player player, InventoryView view, int raw) {
        var location = view.getTopInventory().getLocation();
        if (location != null && !Bukkit.isOwnedByCurrentRegion(location)) throw new IllegalArgumentException("容器不属于当前区域");
        ItemStack item = view.getItem(raw);
        Result result = view.getType() == InventoryType.ANVIL && raw == 2
                ? policy.anvilResult(item, player.getUniqueId()) : policy.outgoing(item);
        if (!result.changed()) return;
        view.setItem(raw, result.item());
        audit.record(player, "容器取回清理", "槽位=" + raw + " " + result.summary());
    }

    private static ItemStack getSource(Player player, InventoryView view, int source, boolean inventory) {
        return source == -2 ? view.getCursor() : inventory ? player.getInventory().getItem(source) : view.getItem(source);
    }
    private static void putSource(Player player, InventoryView view, int source, boolean inventory, ItemStack item) {
        if (source == -2) view.setCursor(item);
        else if (inventory) player.getInventory().setItem(source, item);
        else view.setItem(source, item);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (checking.contains(player.getUniqueId())) return;
        if (pending.contains(player.getUniqueId())) { event.setCancelled(true); return; }
        InventoryView view = event.getView();
        if (event.getRawSlots().stream().noneMatch(slot -> external(view, slot))) return;
        Map<Integer, ItemStack> planned = new HashMap<>();
        boolean changed = false;
        StringBuilder details = new StringBuilder();
        try {
            for (var entry : event.getNewItems().entrySet()) {
                var cleaned = external(view, entry.getKey()) ? policy.outgoing(entry.getValue())
                        : new Result(entry.getValue(), false, "");
                planned.put(entry.getKey(), copy(cleaned.item()));
                changed |= cleaned.changed();
                if (cleaned.changed() && details.length() < 900) details.append(cleaned.summary());
            }
        } catch (IllegalArgumentException exception) { event.setCancelled(true); return; }
        if (!changed) return;
        // 原版在取消拖拽后恢复旧光标，因此提交必须等事件返回后再做。
        Snapshot before = new Snapshot(player, view, event.getOldCursor());
        ItemStack cursor = copy(event.getCursor());
        event.setCancelled(true);
        pending.add(player.getUniqueId());
        tasks.run(player, () -> {
            try {
                if (!before.matches(player)) return;
                if (!approved(player, event) || !before.matches(player) || !Objects.equals(cursor, copy(event.getCursor()))) return;
                planned.forEach(view::setItem);
                view.setCursor(cursor);
                audit.record(player, "拖拽转出", details.toString());
            } finally { pending.remove(player.getUniqueId()); player.updateInventory(); }
        }, () -> pending.remove(player.getUniqueId()));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void open(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player) || !external(event.getView(), 0)) return;
        var inventory = event.getInventory();
        var location = inventory.getLocation();
        if (location != null && !Bukkit.isOwnedByCurrentRegion(location)) { event.setCancelled(true); return; }
        for (int i = 0; i < inventory.getSize(); i++) {
            try {
                var result = policy.outgoing(inventory.getItem(i));
                if (result.changed()) { inventory.setItem(i, result.item()); audit.record(player, "外部库存清理", result.summary()); }
            } catch (IllegalArgumentException exception) { event.setCancelled(true); return; }
        }
    }

    @EventHandler public void quit(org.bukkit.event.player.PlayerQuitEvent event) { pending.remove(event.getPlayer().getUniqueId()); }
    void close() { pending.clear(); checking.clear(); }

    private boolean approved(Player player, InventoryInteractEvent event) {
        checking.add(player.getUniqueId());
        try {
            event.setCancelled(false);
            Bukkit.getPluginManager().callEvent(event);
            return !event.isCancelled();
        } finally { checking.remove(player.getUniqueId()); }
    }

    static final class Snapshot {
        private final InventoryView view;
        private final ItemStack[] slots, personal;
        private final ItemStack cursor;
        Snapshot(Player player, InventoryView view, ItemStack cursor) {
            this.view = view; this.cursor = copy(cursor);
            // countSlots 包含底部装备/副手等未出现在容器菜单中的槽位；按它读取 raw slot
            // 会越界。菜单顶部与完整个人库存分别快照，仍覆盖全部可变内容。
            slots = new ItemStack[view.getTopInventory().getSize()];
            for (int i = 0; i < slots.length; i++) slots[i] = copy(view.getItem(i));
            personal = Arrays.stream(player.getInventory().getContents()).map(ControlledItemPolicy::copy).toArray(ItemStack[]::new);
        }
        boolean matches(Player player) {
            if (!Bukkit.isOwnedByCurrentRegion(player) || player.getOpenInventory() != view) return false;
            var location = view.getTopInventory().getLocation();
            if (location != null && !Bukkit.isOwnedByCurrentRegion(location)) return false;
            if (!Objects.equals(cursor, copy(view.getCursor()))) return false;
            for (int i = 0; i < slots.length; i++) if (!Objects.equals(slots[i], copy(view.getItem(i)))) return false;
            return Arrays.equals(personal, Arrays.stream(player.getInventory().getContents()).map(ControlledItemPolicy::copy).toArray(ItemStack[]::new));
        }
        boolean topUnchanged(InventoryView view) {
            for (int i = 0; i < view.getTopInventory().getSize(); i++) if (!Objects.equals(slots[i], copy(view.getItem(i)))) return false;
            return true;
        }
        void restorePersonalText(Player player, ControlledItemPolicy policy, ItemStack clean, ItemStack original, int sourceSlot) {
            // 仅当没有对外转移时撤回这次清理；未变化的槽位不碰。
            for (int i = 0; i < personal.length; i++) {
                ItemStack now = player.getInventory().getItem(i);
                if (!Objects.equals(personal[i], now) && !empty(now) && now.isSimilar(clean)) {
                    if (!empty(personal[i]) && personal[i].isSimilar(clean)) {
                        // 清理后的源可能合并进原本就空白的个人堆叠；拆出新增加的部分，
                        // 不能把无关的原有物品也改成带名称/正文的副本。
                        int gained = now.getAmount() - personal[i].getAmount();
                        if (gained > 0) {
                            player.getInventory().setItem(i, personal[i].clone());
                            ItemStack source = player.getInventory().getItem(sourceSlot);
                            ItemStack restored = original.clone();
                            restored.setAmount(gained + (empty(source) ? 0 : source.getAmount()));
                            player.getInventory().setItem(sourceSlot, restored);
                        }
                    } else player.getInventory().setItem(i, policy.restoreText(now, original));
                }
            }
        }
    }
}
