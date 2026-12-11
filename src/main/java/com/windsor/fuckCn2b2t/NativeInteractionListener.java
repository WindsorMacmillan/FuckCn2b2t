package com.windsor.fuckCn2b2t;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.*;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;

import java.lang.reflect.*;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.windsor.fuckCn2b2t.ControlledItemPolicy.*;

/** 没有独立放入事件的实体喂物/装备和营火、唱片机，复用原版交互处理。 */
final class NativeInteractionListener implements Listener {
    private final ControlledItemPolicy policy;
    private final EntityTaskScope tasks;
    private final InterceptionAudit audit;
    private final Set<UUID> replaying = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();
    private final Set<UUID> legacyPendingAt = ConcurrentHashMap.newKeySet();
    private final Method entityHandle, playerHandle, interact, legacyInteractAt, itemInHand, level, useBlock;
    private final Field gameMode;
    private final Class<? extends Enum> handClass, directionClass;
    private final Constructor<?> vec, blockPos, hit;

    @SuppressWarnings("unchecked")
    NativeInteractionListener(ControlledItemPolicy policy, EntityTaskScope tasks, InterceptionAudit audit) throws ReflectiveOperationException {
        this.policy = policy; this.tasks = tasks; this.audit = audit;
        Class<?> nmsPlayer = Class.forName("net.minecraft.server.level.ServerPlayer");
        Class<?> nmsEntity = Class.forName("net.minecraft.world.entity.Entity");
        Class<?> vector = Class.forName("net.minecraft.world.phys.Vec3");
        Class<?> pos = Class.forName("net.minecraft.core.BlockPos");
        Class<?> blockHit = Class.forName("net.minecraft.world.phys.BlockHitResult");
        Class<?> nmsLevel = Class.forName("net.minecraft.world.level.Level");
        handClass = (Class<? extends Enum>) Class.forName("net.minecraft.world.InteractionHand");
        directionClass = (Class<? extends Enum>) Class.forName("net.minecraft.core.Direction");
        entityHandle = Class.forName("org.bukkit.craftbukkit.entity.CraftEntity").getMethod("getHandle");
        playerHandle = Class.forName("org.bukkit.craftbukkit.entity.CraftPlayer").getMethod("getHandle");
        Method interaction;
        try { interaction = nmsPlayer.getMethod("interactOn", nmsEntity, handClass, vector); }
        catch (NoSuchMethodException ignored) { interaction = nmsPlayer.getMethod("interactOn", nmsEntity, handClass); }
        interact = interaction;
        legacyInteractAt = interact.getParameterCount() == 3 ? null : nmsEntity.getMethod("interactAt",
                Class.forName("net.minecraft.world.entity.player.Player"), vector, handClass);
        itemInHand = nmsPlayer.getMethod("getItemInHand", handClass);
        level = nmsPlayer.getMethod("level");
        gameMode = nmsPlayer.getField("gameMode");
        useBlock = gameMode.getType().getMethod("useItemOn", nmsPlayer, nmsLevel,
                Class.forName("net.minecraft.world.item.ItemStack"), handClass, blockHit);
        vec = vector.getConstructor(double.class, double.class, double.class);
        blockPos = pos.getConstructor(int.class, int.class, int.class);
        hit = blockHit.getConstructor(vector, directionClass, pos, boolean.class);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void entityAt(PlayerInteractAtEntityEvent event) {
        entityInteraction(event, event.getClickedPosition().clone());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void entity(PlayerInteractEntityEvent event) {
        if (!(event instanceof PlayerInteractAtEntityEvent)) entityInteraction(event, null);
    }

    private void entityInteraction(PlayerInteractEntityEvent event, Vector position) {
        Player player = event.getPlayer();
        Entity target = event.getRightClicked();
        if (target instanceof ItemFrame || target instanceof ArmorStand || target instanceof Player
                || replaying.contains(player.getUniqueId())) return;
        if (player.getInventory().getItem(event.getHand()).getType() == Material.NAME_TAG) return;
        ItemStack original = copy(player.getInventory().getItem(event.getHand()));
        Result result;
        try { result = policy.outgoing(original); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); return; }
        if (!result.changed()) return;
        event.setCancelled(true);
        Set<UUID> queue = legacyInteractAt != null && position != null ? legacyPendingAt : pending;
        if (!queue.add(player.getUniqueId())) return;
        EquipmentSlot hand = event.getHand();
        tasks.run(player, () -> {
            try {
                if (!Bukkit.isOwnedByCurrentRegion(player) || !Bukkit.isOwnedByCurrentRegion(target) || !target.isValid()
                        || !player.getWorld().equals(target.getWorld()) || player.getLocation().distanceSquared(target.getLocation()) > 64
                        || !Objects.equals(original, copy(player.getInventory().getItem(hand)))) return;
                replaying.add(player.getUniqueId());
                try { event.setCancelled(false); Bukkit.getPluginManager().callEvent(event); }
                finally { replaying.remove(player.getUniqueId()); }
                if (event.isCancelled() || !Bukkit.isOwnedByCurrentRegion(player) || !Bukkit.isOwnedByCurrentRegion(target)
                        || !target.isValid() || !player.getWorld().equals(target.getWorld())
                        || player.getLocation().distanceSquared(target.getLocation()) > 64
                        || !Objects.equals(original, copy(player.getInventory().getItem(hand)))) return;
                execute(player, hand, original, result, () -> {
                    Object handle = playerHandle.invoke(player), targetHandle = entityHandle.invoke(target), nmsHand = hand(hand);
                    if (legacyInteractAt == null) return interact.invoke(handle, targetHandle, nmsHand, position == null ? null : vector(position));
                    return position == null ? interact.invoke(handle, targetHandle, nmsHand)
                            : legacyInteractAt.invoke(targetHandle, handle, vector(position), nmsHand);
                });
            } catch (ReflectiveOperationException | RuntimeException exception) { audit.record(player, "实体转移异常", exception.toString()); }
            finally { queue.remove(player.getUniqueId()); }
        }, () -> queue.remove(player.getUniqueId()));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void block(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (replaying.contains(player.getUniqueId()) || event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() == null
                || event.useInteractedBlock() == Event.Result.DENY || event.getClickedBlock() == null || player.isSneaking()) return;
        Material type = event.getClickedBlock().getType();
        boolean legacyLectern = !ServerCompatibility.LECTERN_INSERT_EVENT && type == Material.LECTERN;
        if (!legacyLectern && type != Material.JUKEBOX && type != Material.CAMPFIRE && type != Material.SOUL_CAMPFIRE) return;
        ItemStack original = copy(player.getInventory().getItem(event.getHand()));
        if (legacyLectern && (empty(original) || original.getType() != Material.WRITABLE_BOOK && original.getType() != Material.WRITTEN_BOOK
                || ((org.bukkit.block.data.type.Lectern) event.getClickedBlock().getBlockData()).hasBook())) return;
        Result result;
        try { result = policy.outgoing(original); }
        catch (IllegalArgumentException exception) { event.setCancelled(true); return; }
        if (!result.changed()) return;
        event.setCancelled(true);
        if (!pending.add(player.getUniqueId())) return;
        var block = event.getClickedBlock();
        var data = block.getBlockData();
        var face = event.getBlockFace();
        var location = block.getLocation();
        Vector point = event.getInteractionPoint() == null ? location.toVector().add(new Vector(.5, .5, .5))
                : event.getInteractionPoint().toVector();
        EquipmentSlot hand = event.getHand();
        tasks.run(player, () -> {
            try {
                if (!Bukkit.isOwnedByCurrentRegion(player) || !Bukkit.isOwnedByCurrentRegion(location)
                        || !player.getWorld().equals(location.getWorld()) || player.getLocation().distanceSquared(location) > 64
                        || !block.getBlockData().equals(data) || !Objects.equals(original, copy(player.getInventory().getItem(hand)))) return;
                execute(player, hand, original, result, () -> {
                    Object handle = playerHandle.invoke(player), nmsHand = hand(hand);
                    return useBlock.invoke(gameMode.get(handle), handle, level.invoke(handle), itemInHand.invoke(handle, nmsHand), nmsHand,
                            hit.newInstance(vector(point), direction(face.name()), blockPos.newInstance(block.getX(), block.getY(), block.getZ()), false));
                });
            } catch (ReflectiveOperationException | RuntimeException exception) { audit.record(player, "方块转移异常", exception.toString()); }
            finally { pending.remove(player.getUniqueId()); }
        }, () -> pending.remove(player.getUniqueId()));
    }

    private void execute(Player player, EquipmentSlot hand, ItemStack original, Result cleaned, Operation action) throws ReflectiveOperationException {
        player.getInventory().setItem(hand, cleaned.item());
        replaying.add(player.getUniqueId());
        try { action.run(); }
        finally {
            replaying.remove(player.getUniqueId());
            ItemStack remaining = player.getInventory().getItem(hand);
            int count = 0;
            if (!empty(remaining) && remaining.isSimilar(cleaned.item())) {
                count = remaining.getAmount();
                player.getInventory().setItem(hand, policy.restoreText(remaining, original));
            }
            // 创造模式可能不扣物品，依然记录实际清理后尝试交付的内容。
            if (count < original.getAmount() || player.getGameMode() == org.bukkit.GameMode.CREATIVE)
                audit.record(player, "原版交互转移", cleaned.summary());
            player.updateInventory();
        }
    }
    @SuppressWarnings("unchecked") private Object hand(EquipmentSlot hand) { return Enum.valueOf(handClass, hand == EquipmentSlot.HAND ? "MAIN_HAND" : "OFF_HAND"); }
    @SuppressWarnings("unchecked") private Object direction(String name) { return Enum.valueOf(directionClass, name); }
    private Object vector(Vector vector) throws ReflectiveOperationException { return vec.newInstance(vector.getX(), vector.getY(), vector.getZ()); }
    private interface Operation { Object run() throws ReflectiveOperationException; }
    @EventHandler public void quit(PlayerQuitEvent event) {
        UUID player = event.getPlayer().getUniqueId();
        pending.remove(player);
        legacyPendingAt.remove(player);
        replaying.remove(player);
    }
    void close() { pending.clear(); legacyPendingAt.clear(); replaying.clear(); }
}
