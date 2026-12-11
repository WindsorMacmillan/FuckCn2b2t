package com.windsor.fuckCn2b2t;

import io.papermc.paper.event.player.PlayerInsertLecternBookEvent;
import io.papermc.paper.event.player.PlayerItemFrameChangeEvent;
import io.papermc.paper.event.player.PlayerNameEntityEvent;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Shelf;
import org.bukkit.block.data.type.ChiseledBookshelf;
import org.bukkit.block.data.SideChaining.ChainPart;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import io.papermc.paper.event.block.BlockPreDispenseEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;

import java.util.*;

import static com.windsor.fuckCn2b2t.ControlledItemPolicy.*;

final class WorldTransferListener implements Listener {
    private final ControlledItemPolicy policy;
    private final InterceptionAudit audit;
    WorldTransferListener(ControlledItemPolicy policy, InterceptionAudit audit) { this.policy = policy; this.audit = audit; }

    private ItemStack clean(ItemStack item, Player player, String action) {
        var result = policy.outgoing(item);
        if (result.changed()) audit.record(player, action, result.summary());
        return result.item();
    }

    private void cleanEntity(org.bukkit.entity.Item entity, Player player, String action) {
        Result result = policy.outgoing(entity.getItemStack());
        if (!result.changed()) return;
        entity.setItemStack(result.item());
        audit.record(player, action, result.summary());
    }

    private void cleanBeforePickup(Cancellable event, org.bukkit.entity.Item entity, Player player, int omittedCount) {
        Result result = policy.outgoing(entity.getItemStack());
        if (!result.changed()) return;
        // 原版可能仍持有事件前的 ItemStack 引用，并已把玩家可拾取数量临时写入其中。
        // 取消本次拾取、恢复完整数量后替换实体；下次原版重试从空白物品重新计算容量。
        // 不能直接替换后继续本次拾取：玩家可能丢失余量，生物可能继续使用旧正文。
        long count = (long) result.item().getAmount() + omittedCount;
        if (count <= 0 || count > Integer.MAX_VALUE) throw new IllegalArgumentException("掉落物数量异常");
        event.setCancelled(true);
        result.item().setAmount((int) count);
        entity.setItemStack(result.item());
        audit.record(player, "拾取前清理", result.summary());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        try { cleanEntity(event.getItemDrop(), event.getPlayer(), "丢出物品"); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void spawn(ItemSpawnEvent event) {
        try { cleanEntity(event.getEntity(), null, "掉落物清理"); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void death(PlayerDeathEvent event) {
        ListIterator<ItemStack> iterator = event.getDrops().listIterator();
        while (iterator.hasNext()) {
            ItemStack item = iterator.next();
            try { iterator.set(clean(item, event.getEntity(), "死亡掉落")); }
            catch (IllegalArgumentException exception) {
                iterator.remove();
                if (!event.getKeepInventory()) event.getItemsToKeep().add(item);
                audit.record(event.getEntity(), "死亡转移拒绝", "超限嵌套物品保留在个人物品栏");
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(InventoryMoveItemEvent event) {
        try {
            ItemStack moving = event.getItem();
            Result result = policy.outgoing(moving);
            if (!result.changed()) return;
            // Lophine 26.3 的漏斗/投掷器都传入可变 CraftItemStack 镜像。
            // 必须保留同一对象和数量：setItem 会触发原版的替换物品语义，导致源不扣除。
            moving.setItemMeta(result.item().getItemMeta());
            audit.record((Player) null, "自动容器转移", result.summary());
        } catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void dispense(BlockPreDispenseEvent event) {
        try {
            ItemStack moving = event.getItemStack();
            Result result = policy.outgoing(moving);
            if (!result.changed()) return;
            moving.setItemMeta(result.item().getItemMeta());
            audit.record((Player) null, "发射器转移", result.summary());
        } catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void attemptPickup(PlayerAttemptPickupItemEvent event) {
        // 此时实体仍保存完整堆叠，且其他插件还没有在拾取事件中取得正文副本。
        try { cleanBeforePickup(event, event.getItem(), event.getPlayer(), 0); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        Player player = event.getEntity() instanceof Player p ? p : null;
        // 玩家事件中的数量已缩为 canHold；生物事件仍是完整数量，不能再加 remaining。
        try { cleanBeforePickup(event, event.getItem(), player, player == null ? 0 : event.getRemaining()); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void launch(ProjectileLaunchEvent event) {
        if (!(event.getEntity() instanceof org.bukkit.entity.AbstractArrow arrow)) return;
        try {
            var result = policy.outgoing(arrow.getItemStack());
            if (result.changed()) {
                arrow.setItemStack(result.item());
                Player actor = arrow.getShooter() instanceof Player player && Bukkit.isOwnedByCurrentRegion(player) ? player : null;
                audit.record(actor, "投射物转出", result.summary());
            }
            // 发射武器副本也可能出现在死亡消息的悬浮组件中；不更改玩家手里的武器。
            var weapon = policy.outgoing(arrow.getWeapon());
            if (weapon.changed()) arrow.setWeapon(weapon.item());
        } catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void arrowPickup(PlayerPickupArrowEvent event) {
        try { cleanEntity(event.getItem(), event.getPlayer(), "投射物拾取"); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void hopperPickup(InventoryPickupItemEvent event) {
        try { cleanEntity(event.getItem(), null, "漏斗拾取清理"); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void frame(PlayerItemFrameChangeEvent event) {
        try { event.setItemStack(clean(event.getItemStack(), event.getPlayer(), "展示框转移")); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void takeLectern(PlayerTakeLecternBookEvent event) {
        if (!Bukkit.isOwnedByCurrentRegion(event.getLectern().getLocation())) { event.setCancelled(true); return; }
        try { cleanSlot(event.getLectern().getInventory(), 0, event.getPlayer(), "讲台取书清理"); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }

    private void cleanSlot(Inventory inventory, int slot, Player player, String action) {
        Result result = policy.outgoing(inventory.getItem(slot));
        if (!result.changed()) return;
        inventory.setItem(slot, result.item());
        audit.record(player, action, result.summary());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void armorStand(PlayerArmorStandManipulateEvent event) {
        if (!Bukkit.isOwnedByCurrentRegion(event.getRightClicked())) { event.setCancelled(true); return; }
        Player player = event.getPlayer();
        try {
            ItemStack target = event.getArmorStandItem();
            Result incoming = policy.outgoing(target);
            if (incoming.changed()) {
                // Lophine 的事件参数是原版已持有的可变镜像；就地修改才能保证本次
                // swapItem 使用空白内容。仅替换盔甲架装备会留下事件前的旧引用。
                target.setItemMeta(incoming.item().getItemMeta());
                audit.record(player, "盔甲架取回清理", incoming.summary());
            }
            ItemStack original = event.getPlayerItem();
            Result result = policy.outgoing(original);
            if (!result.changed()) return; // 空手取回仍先完成上面的接收检查。
            event.setCancelled(true);
            if (original.getAmount() > 1 && !empty(target)) return; // 原版不允许此交换
            ItemStack placed = result.item().clone(); placed.setAmount(1);
            if (player.getGameMode() == GameMode.CREATIVE && empty(target)) {
                event.getRightClicked().getEquipment().setItem(event.getSlot(), placed);
            } else if (original.getAmount() <= 1) {
                event.getRightClicked().getEquipment().setItem(event.getSlot(), placed);
                player.getInventory().setItem(event.getHand(), target);
            } else {
                event.getRightClicked().getEquipment().setItem(event.getSlot(), placed);
                consume(player, event.getHand(), original, 1);
            }
            audit.record(player, "盔甲架装备", result.summary());
        } catch (IllegalArgumentException exception) { event.setCancelled(true); }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void nameEntity(PlayerNameEntityEvent event) {
        Player player = event.getPlayer();
        for (EquipmentSlot hand : List.of(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND)) {
            ItemStack item = player.getInventory().getItem(hand);
            if (item.getType() != Material.NAME_TAG || !item.getPersistentDataContainer().has(NAME, PersistentDataType.BYTE)) continue;
            if (!Objects.equals(ServerCompatibility.customName(item.getItemMeta()), event.getName())) continue;
            Result result = policy.outgoing(item);
            if (!result.changed()) return;
            event.setCancelled(true); // 不将文字传给实体，也不清除实体原有合法名称
            consume(player, hand, item, 1);
            audit.record(player, "命名牌转移", result.summary());
            return;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        Result result;
        try { result = policy.outgoing(event.getItemInHand()); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); return; }
        if (!result.changed()) return;
        BlockState state = event.getBlockPlaced().getState();
        // BlockPlaceEvent 在 BlockItem 已应用物品组件之后触发；修改方块，保留手中余量。
        if (state instanceof Nameable named && event.getItemInHand().getPersistentDataContainer().has(NAME, PersistentDataType.BYTE)) {
            named.customName(null);
        }
        Inventory snapshot = snapshotInventory(state);
        if (snapshot != null) {
            for (int i = 0; i < snapshot.getSize(); i++) snapshot.setItem(i, clean(snapshot.getItem(i), event.getPlayer(), "放置储物方块"));
        }
        state.update(true, false);
        audit.record(event.getPlayer(), "放置物品", result.summary());
    }

    private static Inventory snapshotInventory(BlockState state) {
        if (state instanceof Container container) return container.getSnapshotInventory();
        if (ServerCompatibility.TILE_STATE_INVENTORY) return ModernTileInventory.snapshot(state);
        return switch (state) {
            case Lectern lectern -> lectern.getSnapshotInventory();
            case DecoratedPot pot -> pot.getSnapshotInventory();
            case org.bukkit.block.ChiseledBookshelf shelf -> shelf.getSnapshotInventory();
            default -> null;
        };
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void entityPlace(EntityPlaceEvent event) {
        Player player = event.getPlayer();
        if (player == null || event.getHand() == null) return;
        ItemStack item = player.getInventory().getItem(event.getHand());
        Result result = policy.outgoing(item);
        if (!result.changed()) return;
        event.getEntity().customName(null);
        if (event.getEntity() instanceof InventoryHolder holder) {
            Inventory inv = holder.getInventory();
            for (int i = 0; i < inv.getSize(); i++) inv.setItem(i, clean(inv.getItem(i), player, "实体容器"));
        }
        audit.record(player, "放置实体", result.summary());
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void interact(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null || event.getHand() == null
                || event.useInteractedBlock() == Event.Result.DENY) return;
        Block block = event.getClickedBlock();
        if (!Bukkit.isOwnedByCurrentRegion(block.getLocation())) return;
        try {
            // 讲台需要在阅读前清理，而不只是按“取书”时；InventoryOpenEvent 另有兜底。
            if (block.getType() == Material.LECTERN) {
                cleanSlot(((Lectern) block.getState()).getInventory(), 0, event.getPlayer(), "讲台阅读清理");
                return;
            }
            // 原版允许双手空着时潜行交互；仅在持物潜行时跳过方块的放入/交换逻辑。
            var inventory = event.getPlayer().getInventory();
            if (event.getPlayer().isSneaking() && (!empty(inventory.getItemInMainHand()) || !empty(inventory.getItemInOffHand()))) return;
            BlockData data = block.getBlockData();
            if (ServerCompatibility.SHELF && ShelfInteraction.handle(this, event, data)) return;
            if (data instanceof ChiseledBookshelf shelf) bookshelf(event, shelf);
            else if (block.getType() == Material.DECORATED_POT) pot(event);
        } catch (IllegalArgumentException exception) {
            event.setUseInteractedBlock(Event.Result.DENY);
            event.setUseItemInHand(Event.Result.DENY);
            audit.record(event.getPlayer(), "转移拒绝", exception.getMessage());
        }
    }

    private void shelf(PlayerInteractEvent event, BlockData blockData) {
        Shelf data = (Shelf) blockData;
        if (event.getHand() != EquipmentSlot.HAND || event.getBlockFace() != data.getFacing()) return;
        Block block = event.getClickedBlock();
        List<Block> chain = new ArrayList<>(); chain.add(block);
        if (data.isPowered()) {
            BlockFace left = clockwise(data.getFacing());
            ShelfInteraction.extend(chain, block, left, data.getFacing(), ChainPart.LEFT, true);
            ShelfInteraction.extend(chain, block, left.getOppositeFace(), data.getFacing(), ChainPart.RIGHT, false);
        }
        if (chain.size() > 3) throw new IllegalArgumentException("展示架连接状态异常");
        List<Exchange> exchanges = new ArrayList<>();
        for (int part = 0; part < chain.size(); part++) {
            var shelf = (org.bukkit.block.Shelf) chain.get(part).getState();
            for (int slot = 0; slot < 3; slot++) {
                int own = data.isPowered() ? 9 - (chain.size() - part) * 3 + slot : event.getPlayer().getInventory().getHeldItemSlot();
                if (!data.isPowered() && slot != hitSlot(event, data.getFacing(), 1)) continue;
                exchanges.add(new Exchange(shelf.getInventory(), slot, own));
            }
        }
        boolean changed = false;
        for (Exchange exchange : exchanges) {
            changed |= policy.outgoing(event.getPlayer().getInventory().getItem(exchange.own)).changed();
            changed |= policy.outgoing(exchange.inventory.getItem(exchange.slot)).changed();
        }
        if (!changed) return;
        deny(event);
        Player player = event.getPlayer();
        for (Exchange exchange : exchanges) {
            ItemStack own = copy(player.getInventory().getItem(exchange.own));
            ItemStack target = copy(exchange.inventory.getItem(exchange.slot));
            ItemStack cleanOwn = clean(own, player, "展示架放入");
            exchange.inventory.setItem(exchange.slot, cleanOwn);
            if (!(player.getGameMode() == GameMode.CREATIVE && !data.isPowered() && empty(target)))
                player.getInventory().setItem(exchange.own, clean(target, player, "展示架取回"));
        }
        player.updateInventory();
    }

    private static BlockFace clockwise(BlockFace face) {
        return switch (face) { case NORTH -> BlockFace.EAST; case EAST -> BlockFace.SOUTH; case SOUTH -> BlockFace.WEST; default -> BlockFace.NORTH; };
    }
    private static int hitSlot(PlayerInteractEvent event, BlockFace face, int rows) {
        if (event.getInteractionPoint() == null) return -1;
        var p = event.getInteractionPoint().toVector().subtract(event.getClickedBlock().getLocation().toVector());
        double column = switch (face) { case NORTH -> 1 - p.getX(); case SOUTH -> p.getX(); case WEST -> p.getZ(); default -> 1 - p.getZ(); };
        return Math.clamp((int) ((1 - p.getY()) * rows), 0, rows - 1) * 3 + Math.clamp((int) (column * 3), 0, 2);
    }

    private void bookshelf(PlayerInteractEvent event, ChiseledBookshelf data) {
        if (event.getBlockFace() != data.getFacing()) return;
        int slot = hitSlot(event, data.getFacing(), 2);
        if (slot < 0) return;
        if (data.isSlotOccupied(slot)) {
            // 原版随后才从方块实体取书；先改实际库存，保留其入背包/满包掉落处理。
            var state = (org.bukkit.block.ChiseledBookshelf) event.getClickedBlock().getState();
            cleanSlot(state.getInventory(), slot, event.getPlayer(), "雕纹书架取回清理");
            return;
        }
        ItemStack item = event.getPlayer().getInventory().getItem(event.getHand());
        if (empty(item) || !Tag.ITEMS_BOOKSHELF_BOOKS.isTagged(item.getType())) return;
        Result result = policy.outgoing(item);
        if (!result.changed()) return;
        deny(event);
        var state = (org.bukkit.block.ChiseledBookshelf) event.getClickedBlock().getState();
        ItemStack placed = result.item().clone(); placed.setAmount(1);
        state.getSnapshotInventory().setItem(slot, placed);
        state.setLastInteractedSlot(slot);
        data.setSlotOccupied(slot, true);
        state.setBlockData(data);
        state.update(true, true);
        consume(event.getPlayer(), event.getHand(), item, 1);
        audit.record(event.getPlayer(), "雕纹书架放入", result.summary());
    }

    private void pot(PlayerInteractEvent event) {
        ItemStack item = event.getPlayer().getInventory().getItem(event.getHand());
        Result result = policy.outgoing(item);
        if (!result.changed()) return;
        var state = (DecoratedPot) event.getClickedBlock().getState();
        ItemStack target = state.getInventory().getItem(0);
        if (!empty(target) && (!target.isSimilar(result.item()) || target.getAmount() >= target.getMaxStackSize())) return;
        deny(event);
        ItemStack placed = result.item().clone(); placed.setAmount(empty(target) ? 1 : target.getAmount() + 1);
        state.getInventory().setItem(0, placed);
        if (ServerCompatibility.POT_WOBBLE) PotWobble.play(state);
        consume(event.getPlayer(), event.getHand(), item, 1);
        audit.record(event.getPlayer(), "饰纹陶罐放入", result.summary());
    }
    private static void deny(PlayerInteractEvent event) { event.setUseInteractedBlock(Event.Result.DENY); event.setUseItemInHand(Event.Result.DENY); }
    private static void consume(Player player, EquipmentSlot hand, ItemStack item, int count) {
        if (player.getGameMode() == GameMode.CREATIVE) return;
        ItemStack remaining = item.clone(); remaining.setAmount(item.getAmount() - count);
        player.getInventory().setItem(hand, remaining);
    }
    private record Exchange(Inventory inventory, int slot, int own) {}

    private static final class ModernTileInventory {
        static Inventory snapshot(BlockState state) {
            return state instanceof io.papermc.paper.block.TileStateInventoryHolder holder ? holder.getSnapshotInventory() : null;
        }
    }

    private static final class PotWobble {
        static void play(DecoratedPot pot) { pot.startWobble(DecoratedPot.WobbleStyle.POSITIVE); }
    }

    static final class LecternInsertion implements Listener {
        private final WorldTransferListener world;

        LecternInsertion(WorldTransferListener world) { this.world = world; }

        @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
        public void lectern(PlayerInsertLecternBookEvent event) {
            try { event.setBook(world.clean(event.getBook(), event.getPlayer(), "放入讲台")); }
            catch (IllegalArgumentException exception) { event.setCancelled(true); }
        }
    }

    private static final class ShelfInteraction {
        static boolean handle(WorldTransferListener world, PlayerInteractEvent event, BlockData data) {
            if (!(data instanceof Shelf)) return false;
            world.shelf(event, data);
            return true;
        }

        static void extend(List<Block> chain, Block origin, BlockFace direction, BlockFace facing, ChainPart end, boolean prepend) {
            for (int step = 1; step < 3; step++) {
                Block next = origin.getRelative(direction, step);
                if (!Bukkit.isOwnedByCurrentRegion(next.getLocation())) throw new IllegalArgumentException("展示架跨越非当前区域");
                if (!(next.getBlockData() instanceof Shelf data) || !data.isPowered() || data.getFacing() != facing) break;
                ChainPart part = data.getSideChain();
                if (part == ChainPart.CENTER || part == end) { if (prepend) chain.addFirst(next); else chain.addLast(next); }
                if (part != ChainPart.CENTER) break;
            }
        }
    }
}
