package com.windsor.fuckCn2b2t;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.InventoryView;

import java.lang.reflect.Method;

/** 只重放被取消的原版点击，让服务端继续负责炉子、酿造台、交易等槽位规则。 */
interface MenuOperations {
    void click(Player player, InventoryView view, int rawSlot, ClickType click, int hotbar) throws ReflectiveOperationException;

    static MenuOperations lophine() throws ReflectiveOperationException { return new NativeMenu(); }

    final class NativeMenu implements MenuOperations {
        private final Method viewHandle, playerHandle, clicked;
        private final Class<? extends Enum> inputType;

        @SuppressWarnings("unchecked")
        NativeMenu() throws ReflectiveOperationException {
            viewHandle = Class.forName("org.bukkit.craftbukkit.inventory.CraftInventoryView").getMethod("getHandle");
            playerHandle = Class.forName("org.bukkit.craftbukkit.entity.CraftPlayer").getMethod("getHandle");
            inputType = (Class<? extends Enum>) Class.forName("net.minecraft.world.inventory.ContainerInput");
            clicked = Class.forName("net.minecraft.world.inventory.AbstractContainerMenu").getMethod("clicked",
                    int.class, int.class, inputType, Class.forName("net.minecraft.world.entity.player.Player"));
        }

        @Override @SuppressWarnings("unchecked")
        public void click(Player player, InventoryView view, int rawSlot, ClickType click, int hotbar) throws ReflectiveOperationException {
            if (!Bukkit.isOwnedByCurrentRegion(player)) throw new IllegalStateException("玩家已离开当前区域线程");
            String input = switch (click) {
                case SHIFT_LEFT, SHIFT_RIGHT -> "QUICK_MOVE";
                case NUMBER_KEY, SWAP_OFFHAND -> "SWAP";
                case LEFT, RIGHT -> "PICKUP";
                default -> throw new IllegalArgumentException("不支持重放的点击: " + click);
            };
            int button = switch (click) {
                case RIGHT, SHIFT_RIGHT -> 1;
                case NUMBER_KEY -> hotbar;
                case SWAP_OFFHAND -> 40;
                default -> 0;
            };
            clicked.invoke(viewHandle.invoke(view), rawSlot, button, Enum.valueOf(inputType, input), playerHandle.invoke(player));
        }
    }
}
