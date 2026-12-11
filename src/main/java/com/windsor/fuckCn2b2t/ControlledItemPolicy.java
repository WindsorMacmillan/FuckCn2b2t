package com.windsor.fuckCn2b2t;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.BundleContents;
import io.papermc.paper.datacomponent.item.ItemContainerContents;
import io.papermc.paper.datacomponent.item.ChargedProjectiles;
import io.papermc.paper.datacomponent.item.UseRemainder;
import io.papermc.paper.datacomponent.item.SulfurCubeContent;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** PDC 随物品保存；是否清理只看标记，不能以当前禁言名单过滤。 */
final class ControlledItemPolicy {
    static final NamespacedKey BOOK = NamespacedKey.fromString("fuckcn2b2t:censored_book");
    static final NamespacedKey BOOK_OWNER = NamespacedKey.fromString("fuckcn2b2t:censored_book_owner");
    static final NamespacedKey NAME = NamespacedKey.fromString("fuckcn2b2t:censored_name");
    static final NamespacedKey NAME_OWNER = NamespacedKey.fromString("fuckcn2b2t:censored_name_owner");
    private final PluginConfig config;
    private final NestedItems nestedItems;
    enum Additional { PROJECTILES, USE_REMAINDER, SULFUR_CONTENT }
    private static final Additional[] ADDITIONAL = Additional.values();

    ControlledItemPolicy(PluginConfig config) { this(config, nestedItemsForServer()); }
    ControlledItemPolicy(PluginConfig config, NestedItems nestedItems) { this.config = config; this.nestedItems = nestedItems; }

    static boolean empty(ItemStack item) { return item == null || item.isEmpty(); }
    static ItemStack copy(ItemStack item) { return empty(item) ? null : item.clone(); }

    void markName(ItemMeta meta, UUID owner) { mark(meta.getPersistentDataContainer(), NAME, NAME_OWNER, owner); }
    void markBook(BookMeta meta, UUID owner) { mark(meta.getPersistentDataContainer(), BOOK, BOOK_OWNER, owner); }

    void forgetName(ItemMeta meta) {
        var data = meta.getPersistentDataContainer();
        data.remove(NAME);
        data.remove(NAME_OWNER);
        data.remove(PrivateItemText.NAME_ID);
    }

    private void mark(PersistentDataContainer data, NamespacedKey key, NamespacedKey ownerKey, UUID owner) {
        data.set(key, PersistentDataType.BYTE, (byte) 1);
        data.set(ownerKey, PersistentDataType.STRING, owner.toString());
    }

    boolean foreignBook(BookMeta meta, UUID player) {
        var data = meta.getPersistentDataContainer();
        return data.has(BOOK, PersistentDataType.BYTE)
                && !player.toString().equals(data.get(BOOK_OWNER, PersistentDataType.STRING));
    }

    void inheritBook(BookMeta previous, BookMeta submitted) {
        var data = previous.getPersistentDataContainer();
        if (!data.has(BOOK, PersistentDataType.BYTE)) return;
        submitted.getPersistentDataContainer().set(BOOK, PersistentDataType.BYTE, (byte) 1);
        String owner = data.get(BOOK_OWNER, PersistentDataType.STRING);
        if (owner == null) submitted.getPersistentDataContainer().remove(BOOK_OWNER);
        else submitted.getPersistentDataContainer().set(BOOK_OWNER, PersistentDataType.STRING, owner);
        String id = data.get(PrivateItemText.BOOK_ID, PersistentDataType.STRING);
        if (id == null) submitted.getPersistentDataContainer().remove(PrivateItemText.BOOK_ID);
        else submitted.getPersistentDataContainer().set(PrivateItemText.BOOK_ID, PersistentDataType.STRING, id);
    }

    static void blankBook(BookMeta meta) {
        ServerCompatibility.bookPages(meta, List.of());
        meta.title(null);
        meta.author(null);
    }

    private static boolean hasBookContent(BookMeta meta) {
        if (meta.getPageCount() > 0) return true;
        // Lophine / Paper 把成书的 null 标题和作者写成空字符串，再读时 hasTitle/hasAuthor
        // 仍为 true。检查实际字符串，避免空书（包括容器内的空书）反复写回并通知管理员。
        String title = meta.getTitle(), author = meta.getAuthor();
        return (title != null && !title.isEmpty()) || (author != null && !author.isEmpty());
    }

    Result outgoing(ItemStack item) { return inspect(item, null, null); }
    Result received(ItemStack item, UUID player) {
        String owner = player.toString();
        return inspect(item, owner, owner);
    }

    // 铁砧刚生成的本人命名结果允许取回；书本及嵌套物品仍属于外部来源。
    Result anvilResult(ItemStack item, UUID player) { return inspect(item, player.toString(), null); }

    private Result inspect(ItemStack item, String nameOwner, String bookOwner) {
        if (empty(item)) return new Result(item, false, "");
        return clean(item, nameOwner, bookOwner, 0, new int[]{4096});
    }

    private Result clean(ItemStack item, String nameOwner, String bookOwner, int depth, int[] remaining) {
        if (empty(item)) return new Result(item, false, "");
        // 不对超限内容默默放行；调用方取消此次转移。正常原版物品远低于这个上限。
        if (depth > 32 || --remaining[0] < 0) throw new IllegalArgumentException("嵌套物品超过检查上限");
        var data = item.getPersistentDataContainer();
        boolean privateName = data.has(PrivateItemText.NAME_ID, PersistentDataType.STRING);
        boolean privateBook = data.has(PrivateItemText.BOOK_ID, PersistentDataType.STRING);
        boolean name = privateName || config.isInterceptAnvil() && data.has(NAME, PersistentDataType.BYTE)
                && (nameOwner == null || !nameOwner.equals(data.get(NAME_OWNER, PersistentDataType.STRING)));
        boolean book = privateBook || config.isInterceptBook() && data.has(BOOK, PersistentDataType.BYTE)
                && (bookOwner == null || !bookOwner.equals(data.get(BOOK_OWNER, PersistentDataType.STRING)));
        // 普通物品只读 PDC 和组件是否存在，不构建 Meta、嵌套列表或日志正文。
        // 不能仅以外层无标记放行，否则收纳袋、潜影盒仍可携带标记书。
        if (!name && !book && !nestedItems.mayContainItems(item)) return new Result(item, false, "");
        ItemStack output = item;
        StringBuilder summary = new StringBuilder();
        if (name || book) {
            ItemMeta meta = item.getItemMeta();
            boolean changed = false;
            if (name && ServerCompatibility.hasCustomName(meta)) {
                summary.append("已移除受控名称 ");
                ServerCompatibility.customName(meta, null);
                changed = true;
            }
            if (book && meta instanceof BookMeta bm && hasBookContent(bm)) {
                summary.append("已移除受控书本内容 ");
                blankBook(bm);
                changed = true;
            }
            if (changed) { output = item.clone(); output.setItemMeta(meta); }
        }
        // 容器内的内容已经离开个人栏位，即使容器本身仍在原作者手中也必须清理。
        var container = nestedItems.container(item);
        if (container != null) {
            var nested = cleanContents(container, depth, remaining);
            if (nested.changed) {
                if (output == item) output = item.clone();
                nestedItems.container(output, nested.items);
                summary.append(nested.summary);
            }
        }
        var bundle = nestedItems.bundle(item);
        if (bundle != null) {
            var nested = cleanContents(bundle, depth, remaining);
            if (nested.changed) {
                if (output == item) output = item.clone();
                nestedItems.bundle(output, nested.items);
                summary.append(nested.summary);
            }
        }
        for (Additional kind : ADDITIONAL) {
            var contents = nestedItems.additional(item, kind);
            if (contents == null) continue;
            var nested = cleanContents(contents, depth, remaining);
            if (nested.changed) {
                if (output == item) output = item.clone();
                nestedItems.additional(output, kind, nested.items);
                summary.append(nested.summary);
            }
        }
        return new Result(output, output != item, summary.toString());
    }

    private Contents cleanContents(List<ItemStack> items, int depth, int[] remaining) {
        List<ItemStack> output = null;
        StringBuilder summary = null;
        for (int i = 0; i < items.size(); i++) {
            Result result = clean(items.get(i), null, null, depth + 1, remaining);
            if (!result.changed) continue;
            if (output == null) { output = new ArrayList<>(items); summary = new StringBuilder(); }
            output.set(i, result.item == null ? ItemStack.empty() : result.item);
            if (summary.length() < 900) summary.append(result.summary);
        }
        return new Contents(output == null ? items : output, output != null, summary == null ? "" : summary.toString());
    }

    /** 只恢复直接文字字段；绝不能恢复整个 Meta，避免把已移出的收纳袋内容复制回来。 */
    ItemStack restoreText(ItemStack remaining, ItemStack original) {
        if (empty(remaining)) return remaining;
        ItemStack restored = remaining.clone();
        ItemMeta from = original.getItemMeta(), to = restored.getItemMeta();
        var data = from.getPersistentDataContainer();
        if (data.has(NAME, PersistentDataType.BYTE) && !data.has(PrivateItemText.NAME_ID, PersistentDataType.STRING))
            ServerCompatibility.customName(to, ServerCompatibility.customName(from));
        if (from instanceof BookMeta source && to instanceof BookMeta target
                && data.has(BOOK, PersistentDataType.BYTE) && !data.has(PrivateItemText.BOOK_ID, PersistentDataType.STRING)) {
            ServerCompatibility.bookPages(target, source.pages());
            target.title(source.title());
            target.author(source.author());
        }
        restored.setItemMeta(to);
        return restored;
    }

    record Result(ItemStack item, boolean changed, String summary) {}
    private record Contents(List<ItemStack> items, boolean changed, String summary) {}

    interface NestedItems {
        default boolean mayContainItems(ItemStack item) { return true; }
        List<ItemStack> container(ItemStack item);
        List<ItemStack> bundle(ItemStack item);
        void container(ItemStack item, List<ItemStack> contents);
        void bundle(ItemStack item, List<ItemStack> contents);
        default List<ItemStack> additional(ItemStack item, Additional kind) { return null; }
        default void additional(ItemStack item, Additional kind, List<ItemStack> contents) { throw new UnsupportedOperationException(); }
    }
    private static NestedItems nestedItemsForServer() {
        if (ServerCompatibility.hasClass("io.papermc.paper.datacomponent.DataComponentTypes")) return new PaperNestedItems();
        try { return new LegacyNestedItems(); }
        catch (ReflectiveOperationException | LinkageError exception) {
            throw new IllegalStateException("旧版服务端的嵌套物品桥初始化失败，无法安全检查物品", exception);
        }
    }

    private static final class PaperNestedItems implements NestedItems {
        private final boolean sulfur = ServerCompatibility.hasField(DataComponentTypes.class, "SULFUR_CUBE_CONTENT");

        public boolean mayContainItems(ItemStack item) {
            return item.hasData(DataComponentTypes.CONTAINER) || item.hasData(DataComponentTypes.BUNDLE_CONTENTS)
                    || item.hasData(DataComponentTypes.CHARGED_PROJECTILES) || item.hasData(DataComponentTypes.USE_REMAINDER)
                    || sulfur && item.hasData(DataComponentTypes.SULFUR_CUBE_CONTENT);
        }
        public List<ItemStack> container(ItemStack item) { var data = item.getData(DataComponentTypes.CONTAINER); return data == null ? null : data.contents(); }
        public List<ItemStack> bundle(ItemStack item) { var data = item.getData(DataComponentTypes.BUNDLE_CONTENTS); return data == null ? null : data.contents(); }
        public void container(ItemStack item, List<ItemStack> contents) { item.setData(DataComponentTypes.CONTAINER, ItemContainerContents.containerContents(contents)); }
        public void bundle(ItemStack item, List<ItemStack> contents) { item.setData(DataComponentTypes.BUNDLE_CONTENTS, BundleContents.bundleContents(contents)); }
        public List<ItemStack> additional(ItemStack item, Additional kind) {
            return switch (kind) {
                case PROJECTILES -> { var data = item.getData(DataComponentTypes.CHARGED_PROJECTILES); yield data == null ? null : data.projectiles(); }
                case USE_REMAINDER -> { var data = item.getData(DataComponentTypes.USE_REMAINDER); yield data == null ? null : List.of(data.transformInto()); }
                case SULFUR_CONTENT -> {
                    if (!sulfur) yield null;
                    var data = item.getData(DataComponentTypes.SULFUR_CUBE_CONTENT);
                    yield data == null ? null : List.of(data.absorbedItem());
                }
            };
        }
        public void additional(ItemStack item, Additional kind, List<ItemStack> contents) {
            switch (kind) {
                case PROJECTILES -> item.setData(DataComponentTypes.CHARGED_PROJECTILES, ChargedProjectiles.chargedProjectiles(contents));
                case USE_REMAINDER -> item.setData(DataComponentTypes.USE_REMAINDER, UseRemainder.useRemainder(contents.getFirst()));
                case SULFUR_CONTENT -> item.setData(DataComponentTypes.SULFUR_CUBE_CONTENT, SulfurCubeContent.sulfurCubeContent(contents.getFirst()));
            }
        }
    }
}
