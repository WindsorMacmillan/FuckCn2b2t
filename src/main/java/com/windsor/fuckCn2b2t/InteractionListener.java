package com.windsor.fuckCn2b2t;

import io.papermc.paper.event.player.PlayerInventorySlotChangeEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.windsor.fuckCn2b2t.ControlledItemPolicy.*;

public class InteractionListener implements Listener {
    private final ViolationManager violations;
    private final PluginConfig config;
    private final ControlledItemPolicy policy;
    private final InterceptionAudit audit;
    private final PrivateItemText text;
    private final Map<UUID, BookOrigin> openedBooks = new ConcurrentHashMap<>();

    InteractionListener(ViolationManager violations, PluginConfig config, ControlledItemPolicy policy, InterceptionAudit audit) {
        this(violations, config, policy, audit, new PrivateItemText());
    }

    InteractionListener(ViolationManager violations, PluginConfig config, ControlledItemPolicy policy, InterceptionAudit audit, PrivateItemText text) {
        this.violations = violations; this.config = config; this.policy = policy; this.audit = audit; this.text = text;
    }

    public InteractionListener(ViolationManager violations, PluginConfig config) {
        this(violations, config, new ControlledItemPolicy(config), new InterceptionAudit(config, null));
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent event) {
        if (!config.isInterceptPrivateMessage() || !violations.isMuted(event.getPlayer().getUniqueId())) return;
        String text = event.getMessage();
        String command = text.substring(1).split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        int namespace = command.indexOf(':');
        if (namespace >= 0) command = command.substring(namespace + 1);
        if (!config.getPrivateMessageCommands().contains(command)) return;
        event.setCancelled(true);
        audit.record(event.getPlayer(), "私聊拦截", text);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onAnvilPrepare(PrepareAnvilEvent event) {
        if (!(event.getView().getPlayer() instanceof Player player)) return;
        ItemStack result = event.getResult();
        String rename = event.getView().getRenameText();
        if (empty(result) || rename == null || rename.isBlank()) return;
        var owner = player.getUniqueId();
        boolean muted = config.isInterceptAnvil() && violations.isMuted(owner);
        boolean privateName = result.getPersistentDataContainer().has(PrivateItemText.NAME_ID, PersistentDataType.STRING);
        if (!muted && !privateName) return;
        var meta = result.getItemMeta();
        if (!ServerCompatibility.hasCustomName(meta)) return;
        result = result.clone();
        if (muted || owner.toString().equals(meta.getPersistentDataContainer().get(NAME_OWNER, PersistentDataType.STRING))) {
            policy.markName(meta, owner);
            text.hideName(meta, owner);
        } else {
            policy.forgetName(meta);
        }
        result.setItemMeta(meta);
        event.setResult(result);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBookEdit(PlayerEditBookEvent event) {
        BookMeta previous = event.getPreviousBookMeta();
        var owner = event.getPlayer().getUniqueId();
        String id = PrivateItemText.id(previous, PrivateItemText.BOOK_ID);
        boolean privateBook = id != null;
        var origin = openedBooks.remove(owner);
        if (!config.isInterceptBook() && !privateBook && origin == null) return;
        if (origin != null && !Objects.equals(origin.id, id)) {
            event.setCancelled(true);
            return;
        }
        BookMeta submitted = event.getNewBookMeta();
        policy.inheritBook(previous, submitted);
        if (policy.foreignBook(submitted, owner)) {
            if (privateBook) { event.setCancelled(true); return; }
            blankBook(submitted);
        } else if (privateBook || origin != null || violations.isMuted(owner)) {
            policy.markBook(submitted, owner);
            text.hideBook(submitted, owner, event.isSigning());
        }
        event.setNewBookMeta(submitted);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCreativeItem(InventoryCreativeEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || empty(event.getCursor())) return;
        ItemStack item = event.getCursor().clone();
        var owner = player.getUniqueId();
        if (violations.isMuted(owner)) {
            var meta = item.getItemMeta();
            if (config.isInterceptAnvil() && meta.hasCustomName() && PrivateItemText.id(meta, PrivateItemText.NAME_ID) == null) {
                policy.markName(meta, owner);
                text.hideName(meta, owner);
            }
            if (config.isInterceptBook() && meta instanceof BookMeta book && PrivateItemText.id(meta, PrivateItemText.BOOK_ID) == null
                    && !policy.foreignBook(book, owner)) {
                policy.markBook(book, owner);
                text.hideBook(book, owner, item.getType() == org.bukkit.Material.WRITTEN_BOOK);
            }
            item.setItemMeta(meta);
        }
        try {
            var result = event.getRawSlot() < 0 ? policy.outgoing(item) : policy.received(item, player.getUniqueId());
            event.setCursor(result.item());
            if (result.changed()) audit.record(player, "创造模式物品清理", result.summary());
        } catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }

    // 右键空气的方块结果默认 DENY，不能以 ignoreCancelled 跳过允许使用的书本。
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBookOpen(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (event.useItemInHand() == Event.Result.DENY || event.getHand() == null) return;
        Player player = event.getPlayer();
        int slot = event.getHand() == EquipmentSlot.HAND ? player.getInventory().getHeldItemSlot() : 40;
        if (clearSlot(player, slot, "打开清理")) player.updateInventory();
        var held = player.getInventory().getItem(slot);
        if (empty(held) || held.getType() != org.bukkit.Material.WRITABLE_BOOK) return;
        UUID owner = player.getUniqueId();
        String id = held.getPersistentDataContainer().get(PrivateItemText.BOOK_ID, PersistentDataType.STRING);
        if (id != null || config.isInterceptBook() && violations.isMuted(owner)) {
            openedBooks.put(owner, new BookOrigin(id));
        } else openedBooks.remove(owner);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBookSlotChange(PlayerInventorySlotChangeEvent event) {
        if (clearSlot(event.getPlayer(), event.getSlot(), "接收清理")) event.getPlayer().updateInventory();
    }

    @EventHandler public void onBookReaderJoin(PlayerJoinEvent event) { clearPlayerBooks(event.getPlayer()); }
    @EventHandler public void onBookReaderQuit(PlayerQuitEvent event) { openedBooks.remove(event.getPlayer().getUniqueId()); }

    void clearPlayerBooks(Player player) {
        boolean changed = false;
        for (int slot = 0; slot < player.getInventory().getSize(); slot++) changed |= clearSlot(player, slot, "背包检查");
        if (changed) player.updateInventory();
    }

    private boolean clearSlot(Player player, int slot, String action) {
        if (slot < 0 || slot >= player.getInventory().getSize()) return false;
        try {
            var result = policy.received(player.getInventory().getItem(slot), player.getUniqueId());
            if (!result.changed()) return false;
            player.getInventory().setItem(slot, result.item());
            // 外层可能是收纳袋/潜影盒等；标明来源，避免把其中的书本误认为背包顶层物品。
            audit.record(player, action, "槽位=" + slot + " 物品=" + result.item().getType() + " " + result.summary());
            return true;
        } catch (IllegalArgumentException exception) {
            // 超限物品不能被展开或传递，转移监听器会拒绝；这里不删除玩家物品。
            return false;
        }
    }

    public void shutdown() {
        openedBooks.clear();
        text.close();
    }

    private record BookOrigin(String id) {}
}
