package com.lhawk.antixray;

import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;

/**
 * Sends the chunks around online players again, so blocks they already received are hidden (or shown) the way
 * the current configuration says. Used when the plugin is enabled or reloaded while players are online: without
 * it, chunks sent before keep their old state and blocks in plain sight could stay invisible until a relog.
 * Spread over ticks so it never causes a lag spike.
 */
final class ChunkResender {

    private static final int PER_TICK = 24;

    private final AntiXray plugin;
    private final ArrayDeque<Object[]> queue = new ArrayDeque<Object[]>();
    private final Set<String> queued = new HashSet<String>();

    ChunkResender(AntiXray plugin) {
        this.plugin = plugin;
        Scheduling.repeat(plugin, this::drain, 1L);
    }

    synchronized void resendAroundPlayers() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            World world = player.getWorld();
            if (!plugin.getConfiguration().isWorldProtected(world)) continue;
            int radius;
            try {
                radius = Math.min(world.getViewDistance(), 16);
            } catch (Throwable t) {
                radius = Math.min(plugin.getServer().getViewDistance(), 16);
            }
            int cx = player.getLocation().getBlockX() >> 4;
            int cz = player.getLocation().getBlockZ() >> 4;
            for (int r = 0; r <= radius; r++) {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                        String key = world.getUID() + ":" + (cx + dx) + ":" + (cz + dz);
                        if (queued.add(key)) queue.add(new Object[] {world, cx + dx, cz + dz});
                    }
                }
            }
        }
    }

    private synchronized void drain() {
        for (int i = 0; i < PER_TICK && !queue.isEmpty(); i++) {
            Object[] entry = queue.poll();
            World world = (World) entry[0];
            int x = (Integer) entry[1];
            int z = (Integer) entry[2];
            queued.remove(world.getUID() + ":" + x + ":" + z);
            Scheduling.runAtChunk(plugin, world, x, z, () -> {
                try {
                    if (world.isChunkLoaded(x, z)) world.refreshChunk(x, z);
                } catch (Throwable ignored) {
                }
            });
        }
    }
}
