package com.windsor.fuckCn2b2t;

import org.bukkit.event.block.SignChangeEvent;

interface PersonalSignService extends AutoCloseable {
    void edit(SignChangeEvent event);
    void forget(SignChangeEvent event);
    @Override void close();
}
