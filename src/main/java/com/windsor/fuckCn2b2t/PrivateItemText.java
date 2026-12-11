package com.windsor.fuckCn2b2t;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

final class PrivateItemText implements AutoCloseable {
    static final NamespacedKey NAME_ID = NamespacedKey.fromString("fuckcn2b2t:private_name_id");
    static final NamespacedKey BOOK_ID = NamespacedKey.fromString("fuckcn2b2t:private_book_id");
    private static final int MAX_ENTRIES = 8192;
    private static final int MAX_WEIGHT = 16 * 1024 * 1024;
    private final ConcurrentMap<UUID, ConcurrentMap<String, Text>> viewers = new ConcurrentHashMap<>();
    private final LinkedHashMap<Key, Integer> weights = new LinkedHashMap<>();
    private int weight;
    private boolean closed;

    Map<String, Text> view(UUID owner) { return owner == null ? null : viewers.get(owner); }

    Name name(UUID owner, ItemMeta meta) {
        var entries = view(owner);
        String id = id(meta, NAME_ID);
        return entries != null && id != null && entries.get(id) instanceof Name name ? name : null;
    }

    void hideName(ItemMeta meta, UUID owner) {
        Component content = ServerCompatibility.customName(meta);
        if (content == null) return;
        var name = new Name(content);
        if (!name.equals(name(owner, meta))) {
            String id = UUID.randomUUID().toString();
            put(owner, id, name, GsonComponentSerializer.gson().serialize(content).length());
            meta.getPersistentDataContainer().set(NAME_ID, PersistentDataType.STRING, id);
        }
        ServerCompatibility.customName(meta, null);
    }

    void hideBook(BookMeta meta, UUID owner, boolean signed) {
        String id = signed ? id(meta, BOOK_ID) : null;
        if (id == null) id = UUID.randomUUID().toString();
        if (signed) {
            String title = Objects.requireNonNullElse(meta.getTitle(), "");
            String author = Objects.requireNonNullElse(meta.getAuthor(), "");
            var generation = meta.getGeneration();
            List<Component> pages = List.copyOf(meta.pages());
            long size = (long) title.length() + author.length();
            for (Component page : pages) size += 16L + GsonComponentSerializer.gson().serialize(page).length();
            put(owner, id, new Signed(title, author, generation == null ? 0 : generation.ordinal(), pages), size);
        } else {
            var serializer = PlainTextComponentSerializer.plainText();
            List<String> pages = meta.pages().stream().map(serializer::serialize).toList();
            long size = pages.stream().mapToLong(page -> 16L + page.length()).sum();
            put(owner, id, new Draft(pages), size);
        }
        meta.getPersistentDataContainer().set(BOOK_ID, PersistentDataType.STRING, id);
        ControlledItemPolicy.blankBook(meta);
    }

    static String id(ItemMeta meta, NamespacedKey key) { return meta.getPersistentDataContainer().get(key, PersistentDataType.STRING); }

    private synchronized void put(UUID owner, String id, Text text, long textWeight) {
        if (closed) return;
        Key key = new Key(owner, id);
        Integer previous = weights.remove(key);
        if (previous != null) weight -= previous;
        long entryWeight = 256 + 2 * textWeight;
        if (entryWeight > MAX_WEIGHT) { remove(key); return; }
        viewers.computeIfAbsent(owner, ignored -> new ConcurrentHashMap<>()).put(id, text);
        weights.put(key, (int) entryWeight);
        weight += (int) entryWeight;
        while (weights.size() > MAX_ENTRIES || weight > MAX_WEIGHT) {
            var oldest = weights.pollFirstEntry();
            weight -= oldest.getValue();
            remove(oldest.getKey());
        }
    }

    private void remove(Key key) {
        viewers.computeIfPresent(key.owner, (owner, entries) -> {
            entries.remove(key.id);
            return entries.isEmpty() ? null : entries;
        });
    }

    @Override public synchronized void close() {
        closed = true;
        viewers.values().forEach(Map::clear);
        viewers.clear();
        weights.clear();
        weight = 0;
    }

    private record Key(UUID owner, String id) {}
    sealed interface Text permits Name, Draft, Signed {}
    record Name(Component content) implements Text {}
    record Draft(List<String> pages) implements Text {}
    record Signed(String title, String author, int generation, List<Component> pages) implements Text {}
}
