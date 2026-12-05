package com.lhawk.antixray;

import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.loot.Lootable;
import org.bukkit.persistence.PersistentDataType;

import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * Seed tools (VeinSim and others) predict the loot of every unopened structure chest, barrel, suspicious block and
 * chest minecart from the world seed. Their loot seed is replaced by a secure random one, once per chunk (marked in
 * the chunk's persistent data); minecarts are done every time they load. The loot table stays the same.
 */
final class LootSeeder implements Listener {

    private static final int PER_TICK = 16;

    private final AntiXray plugin;
    private final NamespacedKey key;
    private final SecureRandom secure = new SecureRandom();
    private final AtomicLong reseeded = new AtomicLong();
    private volatile boolean errorLogged;

    LootSeeder(AntiXray plugin) {
        this.plugin = plugin;
        this.key = new NamespacedKey(plugin, "loot_seeded");
    }

    long getReseeded() { return reseeded.get(); }

    /** Chunks loaded while the plugin was off (reload), a few per tick so a reload does not cause a lag spike. */
    void processLoaded() {
        if (!plugin.getConfiguration().isRandomizeLootSeeds()) return;
        java.util.concurrent.ConcurrentLinkedQueue<Chunk> pending = new java.util.concurrent.ConcurrentLinkedQueue<Chunk>();
        for (org.bukkit.World world : plugin.getServer().getWorlds()) {
            if (!plugin.getConfiguration().isWorldProtected(world)) continue;
            java.util.Collections.addAll(pending, world.getLoadedChunks());
        }
        if (pending.isEmpty()) return;
        Scheduling.repeat(plugin, () -> {
            for (int i = 0; i < PER_TICK; i++) {
                Chunk chunk = pending.poll();
                if (chunk == null) return;
                org.bukkit.World world = chunk.getWorld();
                Scheduling.runAtChunk(plugin, world, chunk.getX(), chunk.getZ(), () -> {
                    if (world.isChunkLoaded(chunk.getX(), chunk.getZ())) process(chunk);
                });
            }
        }, 1L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!plugin.getConfiguration().isRandomizeLootSeeds()) return;
        if (!plugin.getConfiguration().isWorldProtected(event.getWorld())) return;
        process(event.getChunk());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (!plugin.getConfiguration().isRandomizeLootSeeds()) return;
        if (!plugin.getConfiguration().isWorldProtected(event.getWorld())) return;
        try {
            for (Entity entity : event.getEntities()) {
                // Containers only (chest/hopper minecarts, chest boats): mobs are Lootable too, for their drops.
                if (entity instanceof Lootable && !(entity instanceof org.bukkit.entity.LivingEntity)) {
                    Lootable lootable = (Lootable) entity;
                    if (lootable.getLootTable() != null) {
                        lootable.setSeed(secure.nextLong());
                        reseeded.incrementAndGet();
                    }
                }
            }
        } catch (Throwable t) {
            logError(t);
        }
    }

    private void process(Chunk chunk) {
        try {
            Byte mark = chunk.getPersistentDataContainer().get(key, PersistentDataType.BYTE);
            if (mark != null) return;
            for (BlockState state : chunk.getTileEntities()) {
                if (!(state instanceof Lootable)) continue;
                Lootable lootable = (Lootable) state;
                if (lootable.getLootTable() == null) continue; // opened already: nothing left to predict
                lootable.setSeed(secure.nextLong());
                state.update(true, false);
                reseeded.incrementAndGet();
            }
            chunk.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
        } catch (Throwable t) {
            logError(t);
        }
    }

    private void logError(Throwable t) {
        if (errorLogged) return;
        errorLogged = true;
        plugin.getLogger().log(Level.WARNING, "Could not randomise loot seeds", t);
    }
}
