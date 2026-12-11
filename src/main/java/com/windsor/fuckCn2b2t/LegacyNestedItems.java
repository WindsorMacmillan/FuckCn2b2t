package com.windsor.fuckCn2b2t;

import org.bukkit.inventory.ItemStack;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static com.windsor.fuckCn2b2t.ControlledItemPolicy.Additional;

final class LegacyNestedItems implements ControlledItemPolicy.NestedItems {
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.publicLookup();
    private final MethodHandle unwrap, mirror, copy, get, set;
    private final Component container, bundle, projectiles;

    LegacyNestedItems() throws ReflectiveOperationException {
        Class<?> craft = Class.forName("org.bukkit.craftbukkit.inventory.CraftItemStack");
        Class<?> stack = Class.forName("net.minecraft.world.item.ItemStack");
        Class<?> dataType = Class.forName("net.minecraft.core.component.DataComponentType");
        Class<?> fields = Class.forName("net.minecraft.core.component.DataComponents");
        unwrap = LOOKUP.unreflect(craft.getMethod("unwrap", ItemStack.class)).asType(MethodType.methodType(Object.class, ItemStack.class));
        mirror = LOOKUP.unreflect(craft.getMethod("asCraftMirror", stack)).asType(MethodType.methodType(ItemStack.class, Object.class));
        copy = LOOKUP.unreflect(craft.getMethod("asNMSCopy", ItemStack.class)).asType(MethodType.methodType(Object.class, ItemStack.class));
        get = LOOKUP.unreflect(stack.getMethod("get", dataType)).asType(MethodType.methodType(Object.class, Object.class, Object.class));
        set = LOOKUP.unreflect(stack.getMethod("set", dataType, Object.class)).asType(MethodType.methodType(void.class, Object.class, Object.class, Object.class));
        container = component(fields, "CONTAINER", "ItemContainerContents", "stream", "fromItems");
        bundle = component(fields, "BUNDLE_CONTENTS", "BundleContents", "itemCopyStream", null);
        projectiles = component(fields, "CHARGED_PROJECTILES", "ChargedProjectiles", "getItems", "of");
    }

    private static Component component(Class<?> fields, String key, String typeName, String reader, String factory)
            throws ReflectiveOperationException {
        Class<?> type = Class.forName("net.minecraft.world.item.component." + typeName);
        MethodHandle create = factory == null ? LOOKUP.unreflectConstructor(type.getConstructor(List.class))
                : LOOKUP.unreflect(type.getMethod(factory, List.class));
        return new Component(fields.getField(key).get(null),
                LOOKUP.unreflect(type.getMethod(reader)).asType(MethodType.methodType(Object.class, Object.class)),
                create.asType(MethodType.methodType(Object.class, List.class)));
    }

    @Override public boolean mayContainItems(ItemStack item) {
        try {
            Object stack = unwrap.invokeExact(item);
            return get.invokeExact(stack, container.key) != null || get.invokeExact(stack, bundle.key) != null
                    || get.invokeExact(stack, projectiles.key) != null;
        } catch (Throwable exception) { throw failure(exception); }
    }

    @Override public List<ItemStack> container(ItemStack item) { return read(item, container); }
    @Override public List<ItemStack> bundle(ItemStack item) { return read(item, bundle); }
    @Override public void container(ItemStack item, List<ItemStack> contents) { write(item, container, contents); }
    @Override public void bundle(ItemStack item, List<ItemStack> contents) { write(item, bundle, contents); }

    @Override public List<ItemStack> additional(ItemStack item, Additional kind) {
        return kind == Additional.PROJECTILES ? read(item, projectiles) : null;
    }

    @Override public void additional(ItemStack item, Additional kind, List<ItemStack> contents) {
        if (kind != Additional.PROJECTILES) throw new IllegalArgumentException("旧版服务端不含此类物品组件");
        write(item, projectiles, contents);
    }

    private List<ItemStack> read(ItemStack item, Component component) {
        try {
            Object stack = unwrap.invokeExact(item);
            Object value = get.invokeExact(stack, component.key);
            if (value == null) return null;
            Object raw = component.read.invokeExact(value);
            List<?> items = raw instanceof Stream<?> stream ? stream.toList() : (List<?>) raw;
            var output = new ArrayList<ItemStack>(items.size());
            for (Object child : items) output.add((ItemStack) mirror.invokeExact(child));
            return output;
        } catch (Throwable exception) { throw failure(exception); }
    }

    private void write(ItemStack item, Component component, List<ItemStack> contents) {
        try {
            var items = new ArrayList<Object>(contents.size());
            for (ItemStack child : contents) items.add(copy.invokeExact(child));
            Object stack = unwrap.invokeExact(item);
            Object value = component.create.invokeExact((List<?>) items);
            set.invokeExact(stack, component.key, value);
        } catch (Throwable exception) { throw failure(exception); }
    }

    private static IllegalArgumentException failure(Throwable exception) {
        if (exception instanceof Error error && !(error instanceof LinkageError)) throw error;
        return new IllegalArgumentException("旧版嵌套物品组件检查失败", exception);
    }

    private record Component(Object key, MethodHandle read, MethodHandle create) {}
}
