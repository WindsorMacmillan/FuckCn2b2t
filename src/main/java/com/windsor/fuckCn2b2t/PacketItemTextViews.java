package com.windsor.fuckCn2b2t;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.component.builtin.item.BundleContents;
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemContainerContents;
import com.github.retrooper.packetevents.protocol.component.builtin.item.WritableBookContent;
import com.github.retrooper.packetevents.protocol.component.builtin.item.WrittenBookContent;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.util.Filterable;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetCursorItem;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetPlayerInventory;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetSlot;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWindowItems;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class PacketItemTextViews implements Runnable {
    private final PrivateItemText text;
    private final Runnable unregister;
    private volatile boolean closed;

    PacketItemTextViews(PrivateItemText text) {
        this.text = text;
        var manager = PacketEvents.getAPI().getEventManager();
        var listener = new PacketListenerAbstract(PacketListenerPriority.HIGHEST) {
            @Override public void onPacketSend(PacketSendEvent event) { outgoing(event); }
        };
        manager.registerListener(listener);
        unregister = () -> manager.unregisterListener(listener);
    }

    private void outgoing(PacketSendEvent event) {
        if (closed || event.isCancelled()) return;
        var type = event.getPacketType();
        if (type != PacketType.Play.Server.WINDOW_ITEMS && type != PacketType.Play.Server.SET_SLOT
                && type != PacketType.Play.Server.SET_CURSOR_ITEM && type != PacketType.Play.Server.SET_PLAYER_INVENTORY) return;
        var user = event.getUser();
        if (user == null) return;
        var entries = text.view(user.getUUID());
        if (entries == null) return;
        int[] budget = {4096};
        if (type == PacketType.Play.Server.WINDOW_ITEMS) {
            var packet = new WrapperPlayServerWindowItems(event);
            var items = packet.getItems();
            var displayed = projectAll(items, entries, 0, budget);
            var cursor = packet.getCarriedItem().orElse(null);
            var displayedCursor = project(cursor, entries, 0, budget);
            if (displayed == items && displayedCursor == cursor) return;
            if (displayed != items) packet.setItems(displayed);
            if (displayedCursor != cursor) packet.setCarriedItem(displayedCursor);
        } else if (type == PacketType.Play.Server.SET_SLOT) {
            var packet = new WrapperPlayServerSetSlot(event);
            var item = project(packet.getItem(), entries, 0, budget);
            if (item == packet.getItem()) return;
            packet.setItem(item);
        } else if (type == PacketType.Play.Server.SET_CURSOR_ITEM) {
            var packet = new WrapperPlayServerSetCursorItem(event);
            var item = project(packet.getStack(), entries, 0, budget);
            if (item == packet.getStack()) return;
            packet.setStack(item);
        } else {
            var packet = new WrapperPlayServerSetPlayerInventory(event);
            var item = project(packet.getStack(), entries, 0, budget);
            if (item == packet.getStack()) return;
            packet.setStack(item);
        }
        event.markForReEncode(true);
    }

    static ItemStack project(ItemStack item, Map<String, PrivateItemText.Text> entries, int depth, int[] budget) {
        if (item == null || item.isEmpty() || depth > 24 || --budget[0] < 0 || !item.hasComponentPatches()) return item;
        ItemStack result = item;
        var pdc = item.getComponent(ComponentTypes.CUSTOM_DATA).map(data -> data.getCompoundTagOrNull("PublicBukkitValues")).orElse(null);
        if (pdc != null) {
            String nameId = pdc.getStringTagValueOrNull(PrivateItemText.NAME_ID.toString());
            if (nameId != null && entries.get(nameId) instanceof PrivateItemText.Name name) {
                result = item.copy();
                result.setComponent(ComponentTypes.CUSTOM_NAME, name.content());
            }
            String bookId = pdc.getStringTagValueOrNull(PrivateItemText.BOOK_ID.toString());
            var book = bookId == null ? null : entries.get(bookId);
            if (book instanceof PrivateItemText.Draft draft && item.getType().equals(ItemTypes.WRITABLE_BOOK)) {
                if (result == item) result = item.copy();
                result.setComponent(ComponentTypes.WRITABLE_BOOK_CONTENT,
                        new WritableBookContent(draft.pages().stream().map(Filterable::new).toList()));
            } else if (book instanceof PrivateItemText.Signed signed && item.getType().equals(ItemTypes.WRITTEN_BOOK)) {
                if (result == item) result = item.copy();
                int generation = item.getComponent(ComponentTypes.WRITTEN_BOOK_CONTENT)
                        .map(WrittenBookContent::getGeneration).orElse(signed.generation());
                result.setComponent(ComponentTypes.WRITTEN_BOOK_CONTENT, new WrittenBookContent(
                        new Filterable<>(signed.title()), signed.author(), generation,
                        signed.pages().stream().map(Filterable::new).toList(), true));
            }
        }
        var bundle = item.getComponent(ComponentTypes.BUNDLE_CONTENTS).orElse(null);
        if (bundle != null) {
            var children = projectAll(bundle.getItems(), entries, depth + 1, budget);
            if (children != bundle.getItems()) {
                if (result == item) result = item.copy();
                result.setComponent(ComponentTypes.BUNDLE_CONTENTS, new BundleContents(children));
            }
        }
        var container = item.getComponent(ComponentTypes.CONTAINER).orElse(null);
        if (container != null) {
            var children = projectAll(container.getItems(), entries, depth + 1, budget);
            if (children != container.getItems()) {
                if (result == item) result = item.copy();
                result.setComponent(ComponentTypes.CONTAINER, new ItemContainerContents(children));
            }
        }
        return result;
    }

    private static List<ItemStack> projectAll(List<ItemStack> items, Map<String, PrivateItemText.Text> entries, int depth, int[] budget) {
        List<ItemStack> result = null;
        for (int slot = 0; slot < items.size() && budget[0] > 0; slot++) {
            ItemStack item = items.get(slot);
            ItemStack displayed = project(item, entries, depth, budget);
            if (displayed == item) continue;
            if (result == null) result = new ArrayList<>(items);
            result.set(slot, displayed);
        }
        return result == null ? items : result;
    }

    @Override public void run() {
        closed = true;
        unregister.run();
    }
}
