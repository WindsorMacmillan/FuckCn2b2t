package com.windsor.fuckCn2b2t;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.*;
import com.github.retrooper.packetevents.netty.buffer.ByteBufHelper;
import com.github.retrooper.packetevents.protocol.nbt.*;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.protocol.world.blockentity.BlockEntityType;
import com.github.retrooper.packetevents.protocol.world.blockentity.BlockEntityTypes;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.util.adventure.AdventureNBTSerializer;
import com.github.retrooper.packetevents.wrapper.play.server.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** 网络线程只访问 UUID、坐标、已复制的 NBT；不读取 Bukkit 玩家/方块状态。 */
final class PacketPersonalSignService implements PersonalSignService, Listener {
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final PacketListenerAbstract packets;
    private volatile boolean closed;

    PacketPersonalSignService(Plugin plugin) {
        String version = Bukkit.getPluginManager().getPlugin("packetevents").getPluginMeta().getVersion();
        if (!version.startsWith("2.14.")) throw new IllegalStateException("需要 PacketEvents 2.14.0，当前 " + version);
        packets = new PacketListenerAbstract(PacketListenerPriority.HIGHEST) {
            @Override public void onPacketSend(PacketSendEvent event) { outgoing(event); }
        };
        PacketEvents.getAPI().getEventManager().registerListener(packets);
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    @Override public void edit(SignChangeEvent event) {
        if (closed || !(event.getBlock().getState() instanceof Sign sign)) return;
        User user = PacketEvents.getAPI().getPlayerManager().getUser(event.getPlayer());
        if (user == null) return;
        UUID world = event.getBlock().getWorld().getUID();
        Session session = sessions.compute(event.getPlayer().getUniqueId(), (id, old) ->
                old != null && old.world.equals(world) && old.user == user ? old : new Session(id, world, user));
        Vector3i pos = new Vector3i(event.getBlock().getX(), event.getBlock().getY(), event.getBlock().getZ());
        long chunk = chunk(pos.getX() >> 4, pos.getZ() >> 4);
        // 有界内存：每位编辑者最多缓存 256 块牌，逐出时恢复该牌的真实显示。
        if (session.size() >= 256 && session.find(pos) == null) session.evict();
        ClientVersion version = PacketEvents.getAPI().getServerManager().getVersion().toClientVersion();
        NBTCompound real = signData(sign, version);
        Entry old = session.find(pos);
        Map<Side, NBTList<?>> faces = new EnumMap<>(Side.class);
        if (old != null) faces.putAll(old.faces);
        faces.put(event.getSide(), lines(event.lines(), version));
        Entry entry = new Entry(pos, sign.getType().name().contains("HANGING") ? BlockEntityTypes.HANGING_SIGN : BlockEntityTypes.SIGN,
                real, Map.copyOf(faces));
        session.chunks.computeIfAbsent(chunk, ignored -> new ConcurrentHashMap<>()).put(pos, entry);
        send(session, entry, true);
    }

    private void outgoing(PacketSendEvent event) {
        if (closed || event.isCancelled()) return;
        var type = event.getPacketType();
        // 服务器列表查询和登录阶段也会发包，此时 User 存在但 UUID 可能为空。
        // 只处理告示牌相关的游戏数据包，无关包不查询身份、不访问缓存、不解码。
        if (type != PacketType.Play.Server.RESPAWN && type != PacketType.Play.Server.BLOCK_ENTITY_DATA
                && type != PacketType.Play.Server.CHUNK_DATA && type != PacketType.Play.Server.BLOCK_CHANGE
                && type != PacketType.Play.Server.MULTI_BLOCK_CHANGE) return;
        User user = event.getUser();
        if (user == null) return;
        UUID owner = user.getUUID();
        if (owner == null) return;
        Session session = sessions.get(owner);
        if (session == null || session.user != user) return;
        if (type == PacketType.Play.Server.RESPAWN) { sessions.remove(owner, session); return; }
        if (session.chunks.isEmpty()) return;
        if (type == PacketType.Play.Server.BLOCK_ENTITY_DATA) {
            var packet = new WrapperPlayServerBlockEntityData(event);
            Entry entry = session.find(packet.getPosition());
            if (entry == null) return;
            if (!packet.getBlockEntityType().equals(entry.type)) { session.remove(entry.pos); return; }
            entry.real = packet.getNBT().copy();
            packet.setNBT(overlay(entry.real, entry.faces));
            event.markForReEncode(true);
        } else if (type == PacketType.Play.Server.CHUNK_DATA) {
            // 目标版本的 chunk 包首先是两个 int 坐标；未命中缓存只窥读 8 字节。
            Object buffer = event.getByteBuf();
            int index = ByteBufHelper.readerIndex(buffer);
            int x, z;
            try { x = ByteBufHelper.readInt(buffer); z = ByteBufHelper.readInt(buffer); }
            finally { ByteBufHelper.readerIndex(buffer, index); }
            long key = chunk(x, z);
            if (!session.chunks.containsKey(key)) return;
            // 只有含私人告示牌的区块才解析方块实体，刷新离开视距期间改变的真实原文。
            var column = new WrapperPlayServerChunkData(event).getColumn();
            Set<Vector3i> present = new HashSet<>();
            for (var tile : column.getTileEntities()) {
                Vector3i pos = new Vector3i((x << 4) + tile.getX(), tile.getY(), (z << 4) + tile.getZ());
                Entry entry = session.find(pos);
                if (entry != null && tile.getType() == entry.type.getId(user.getPacketVersion())) {
                    entry.real = tile.getNBT().copy();
                    present.add(pos);
                }
            }
            var cached = session.chunks.get(key);
            if (cached != null) cached.keySet().removeIf(pos -> !present.contains(pos));
            resendAfter(event, session, key);
        } else if (type == PacketType.Play.Server.BLOCK_CHANGE) {
            var packet = new WrapperPlayServerBlockChange(event);
            Entry entry = session.find(packet.getBlockPosition());
            if (entry == null) return;
            if (!packet.getBlockState().getType().getName().endsWith("sign")) session.remove(entry.pos);
            else event.getTasksAfterSend().add(() -> { if (active(session, entry)) send(session, entry, true); });
        } else if (type == PacketType.Play.Server.MULTI_BLOCK_CHANGE) {
            var packet = new WrapperPlayServerMultiBlockChange(event);
            for (var block : packet.getBlocks()) {
                Vector3i pos = new Vector3i(block.getX(), block.getY(), block.getZ());
                if (session.find(pos) != null && !block.getBlockState(user.getPacketVersion()).getType().getName().endsWith("sign"))
                    session.remove(pos);
            }
            resendAfter(event, session, chunk(packet.getChunkPosition().getX(), packet.getChunkPosition().getZ()));
        }
        // 客户端 UNLOAD_CHUNK 不删除缓存；只以 Bukkit 的服务端卸载事件为准。
    }

    @Override public void forget(SignChangeEvent event) {
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session != null && session.world.equals(event.getBlock().getWorld().getUID()))
            session.remove(new Vector3i(event.getBlock().getX(), event.getBlock().getY(), event.getBlock().getZ()));
    }

    private void resendAfter(PacketSendEvent event, Session session, long key) {
        var entries = session.chunks.get(key);
        if (entries == null) return;
        event.getTasksAfterSend().add(() -> {
            if (closed || sessions.get(session.owner) != session) return;
            var current = session.chunks.get(key);
            if (current != null) current.values().forEach(entry -> send(session, entry, true));
        });
    }
    private boolean active(Session session, Entry entry) {
        return !closed && sessions.get(session.owner) == session && session.find(entry.pos) == entry;
    }
    private static void send(Session session, Entry entry, boolean fake) {
        session.user.sendPacketSilently(new WrapperPlayServerBlockEntityData(entry.pos, entry.type,
                fake ? overlay(entry.real, entry.faces) : entry.real.copy()));
    }

    static NBTCompound overlay(NBTCompound real, Map<Side, ? extends NBTList<?>> faces) {
        NBTCompound output = real.copy();
        faces.forEach((side, lines) -> {
            String key = side == Side.FRONT ? "front_text" : "back_text";
            NBTCompound face = output.getCompoundTagOrNull(key);
            if (face == null) { face = new NBTCompound(); output.setTag(key, face); }
            face.setTag("messages", lines.copy());
            face.setTag("filtered_messages", lines.copy());
        });
        return output;
    }

    private static NBTCompound signData(Sign sign, ClientVersion version) {
        NBTCompound data = new NBTCompound();
        data.setTag("front_text", sideData(sign.getSide(Side.FRONT), version));
        data.setTag("back_text", sideData(sign.getSide(Side.BACK), version));
        data.setTag("is_waxed", new NBTByte((byte) (sign.isWaxed() ? 1 : 0)));
        return data;
    }
    private static NBTCompound sideData(SignSide side, ClientVersion version) {
        NBTCompound data = new NBTCompound();
        data.setTag("messages", lines(side.lines(), version));
        data.setTag("color", new NBTString(side.getColor().name().toLowerCase(Locale.ROOT)));
        data.setTag("has_glowing_text", new NBTByte((byte) (side.isGlowingText() ? 1 : 0)));
        return data;
    }
    static NBTList<?> lines(List<Component> lines, ClientVersion version) {
        if (version.isOlderThan(ClientVersion.V_1_21_5)) {
            var output = NBTList.createStringList();
            var serializer = GsonComponentSerializer.gson();
            for (Component line : lines) output.addTag(new NBTString(serializer.serialize(line)));
            return output;
        }
        var output = NBTList.createCompoundList();
        var serializer = new AdventureNBTSerializer(version, false);
        var context = PacketWrapper.createDummyWrapper(version);
        for (Component line : lines) {
            NBT tag = serializer.serialize(line, context);
            if (tag instanceof NBTCompound compound) output.addTag(compound);
            else {
                NBTCompound compound = new NBTCompound();
                compound.setTag("text", new NBTString(PlainTextComponentSerializer.plainText().serialize(line)));
                output.addTag(compound);
            }
        }
        return output;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void unload(ChunkUnloadEvent event) {
        long key = chunk(event.getChunk().getX(), event.getChunk().getZ());
        sessions.values().forEach(s -> { if (s.world.equals(event.getWorld().getUID())) s.chunks.remove(key); });
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void worldUnload(WorldUnloadEvent event) { sessions.values().removeIf(s -> s.world.equals(event.getWorld().getUID())); }
    @EventHandler public void quit(PlayerQuitEvent event) { sessions.remove(event.getPlayer().getUniqueId()); }
    @EventHandler public void world(PlayerChangedWorldEvent event) { sessions.remove(event.getPlayer().getUniqueId()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) { invalidate(event.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placeBlock(BlockPlaceEvent event) { invalidate(event.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void explode(BlockExplodeEvent event) { event.blockList().forEach(this::invalidate); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void explode(EntityExplodeEvent event) { event.blockList().forEach(this::invalidate); }
    private void invalidate(org.bukkit.block.Block block) {
        Vector3i pos = new Vector3i(block.getX(), block.getY(), block.getZ());
        sessions.values().forEach(s -> { if (s.world.equals(block.getWorld().getUID())) s.remove(pos); });
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        PacketEvents.getAPI().getEventManager().unregisterListener(packets);
        HandlerList.unregisterAll(this);
        // 已缓存真实 NBT，可直接发包恢复，无需在卸载后安排 Bukkit 任务或跨区读世界。
        try {
            sessions.values().forEach(s -> s.chunks.values().forEach(c -> c.values().forEach(e -> {
                try { send(s, e, false); } catch (RuntimeException ignored) { /* 玩家通道或依赖已关闭 */ }
            })));
        } finally { sessions.clear(); }
    }
    static long chunk(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }
    private static final class Session {
        // 回调使用 Bukkit 编辑事件提供的稳定 UUID，不再从连接的可变 Profile 中读取键。
        final UUID owner;
        final UUID world;
        final User user;
        final Map<Long, Map<Vector3i, Entry>> chunks = new ConcurrentHashMap<>();
        Session(UUID owner, UUID world, User user) { this.owner = owner; this.world = world; this.user = user; }
        Entry find(Vector3i pos) { var c = chunks.get(chunk(pos.getX() >> 4, pos.getZ() >> 4)); return c == null ? null : c.get(pos); }
        void remove(Vector3i pos) { chunks.computeIfPresent(chunk(pos.getX() >> 4, pos.getZ() >> 4), (k, c) -> { c.remove(pos); return c.isEmpty() ? null : c; }); }
        int size() { return chunks.values().stream().mapToInt(Map::size).sum(); }
        void evict() {
            Entry oldest = chunks.values().stream().flatMap(c -> c.values().stream()).min(Comparator.comparingLong(e -> e.created)).orElse(null);
            if (oldest != null) { remove(oldest.pos); send(this, oldest, false); }
        }
    }
    private static final class Entry {
        final Vector3i pos;
        final BlockEntityType type;
        final Map<Side, NBTList<?>> faces;
        final long created = System.nanoTime();
        volatile NBTCompound real;
        Entry(Vector3i pos, BlockEntityType type, NBTCompound real, Map<Side, NBTList<?>> faces) {
            this.pos = pos; this.type = type; this.real = real; this.faces = faces;
        }
    }
}
