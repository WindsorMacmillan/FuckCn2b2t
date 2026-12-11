package com.windsor.fuckCn2b2t;

import net.kyori.adventure.text.Component;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.List;

final class ServerCompatibility {
    static final boolean LECTERN_INSERT_EVENT = hasClass("io.papermc.paper.event.player.PlayerInsertLecternBookEvent");
    static final boolean SHELF = hasClass("org.bukkit.block.data.type.Shelf");
    static final boolean TILE_STATE_INVENTORY = hasClass("io.papermc.paper.block.TileStateInventoryHolder");
    static final boolean POT_WOBBLE = hasClass("org.bukkit.block.DecoratedPot$WobbleStyle");
    private static final boolean CUSTOM_NAME = hasMethod(ItemMeta.class, "customName", Component.class);
    private static final boolean BOOK_PAGES = hasMethod(BookMeta.class, "pages", List.class);

    private ServerCompatibility() {}

    static boolean hasClass(String name) {
        try { Class.forName(name, false, ServerCompatibility.class.getClassLoader()); return true; }
        catch (ClassNotFoundException | LinkageError ignored) { return false; }
    }

    static boolean hasField(Class<?> type, String name) {
        try { type.getField(name); return true; }
        catch (NoSuchFieldException ignored) { return false; }
    }

    private static boolean hasMethod(Class<?> type, String name, Class<?>... parameters) {
        try { return type.getMethod(name, parameters).getDeclaringClass() == type; }
        catch (NoSuchMethodException ignored) { return false; }
    }

    static boolean hasCustomName(ItemMeta meta) { return CUSTOM_NAME ? meta.hasCustomName() : meta.hasDisplayName(); }

    static Component customName(ItemMeta meta) { return CUSTOM_NAME ? meta.customName() : meta.displayName(); }

    static void customName(ItemMeta meta, Component name) {
        if (CUSTOM_NAME) meta.customName(name);
        else meta.displayName(name);
    }

    static void bookPages(BookMeta book, List<Component> pages) {
        if (BOOK_PAGES) book.pages(pages);
        else legacyBookPages(book, pages);
    }

    static void legacyBookPages(BookMeta book, List<Component> pages) {
        book.setPages(List.<String>of());
        if (!pages.isEmpty()) book.addPages(pages.toArray(Component[]::new));
    }
}
