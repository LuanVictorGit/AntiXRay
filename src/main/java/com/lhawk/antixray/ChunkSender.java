package com.lhawk.antixray;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.logging.Level;

/** Sends one chunk again to one player (the API only offers to resend it to everyone). Paper 26+. */
final class ChunkSender {

    /** Failures after which the direct way is given up for good. */
    private static final int GIVE_UP_AFTER = 5;

    private final AntiXray plugin;
    private Method worldHandle;
    private Method playerHandle;
    private Method chunkSource;
    private Method chunkNow;
    private Method refresh;
    private Method chunkSent;
    private volatile boolean broken;
    private int failures;

    ChunkSender(AntiXray plugin) {
        this.plugin = plugin;
        try {
            ClassLoader server = Bukkit.getServer().getClass().getClassLoader();
            worldHandle = Class.forName("org.bukkit.craftbukkit.CraftWorld", false, server).getMethod("getHandle");
            playerHandle = Class.forName("org.bukkit.craftbukkit.entity.CraftPlayer", false, server).getMethod("getHandle");
            chunkSource = Class.forName("net.minecraft.server.level.ServerLevel", false, server).getMethod("getChunkSource");
            chunkNow = chunkSource.getReturnType().getMethod("getChunkNow", int.class, int.class);
            refresh = Class.forName("io.papermc.paper.FeatureHooks", false, server).getMethod("sendChunkRefreshPackets",
                java.util.List.class, Class.forName("net.minecraft.world.level.chunk.LevelChunk", false, server));
            chunkSent = Player.class.getMethod("isChunkSent", long.class);
        } catch (Throwable t) {
            broken = true;
        }
    }

    /** False on servers without the direct way: nothing may be covered there. */
    boolean available() {
        return !broken;
    }

    /** Main thread only. */
    void send(Player player, World world, int chunkX, int chunkZ) {
        if (!broken) {
            try {
                long key = (chunkX & 0xFFFFFFFFL) | ((long) chunkZ << 32);
                // A chunk still on its way to the client goes through the packet filter when it is sent.
                if (!(Boolean) chunkSent.invoke(player, key)) return;
                Object chunk = chunkNow.invoke(chunkSource.invoke(worldHandle.invoke(world)), chunkX, chunkZ);
                if (chunk != null) {
                    refresh.invoke(null, Collections.singletonList(playerHandle.invoke(player)), chunk);
                }
                return;
            } catch (Throwable t) {
                if (++failures == 1 || failures == GIVE_UP_AFTER) {
                    plugin.getLogger().log(Level.WARNING, "Could not send a chunk again to one player; sending it to"
                        + " everyone instead" + (failures >= GIVE_UP_AFTER ? " (no more chunks will be covered)" : ""), t);
                }
                if (failures >= GIVE_UP_AFTER) broken = true;
            }
        }
        // Never leave a player with a covered chunk: the public way sends it to everyone who has it.
        try {
            if (world.isChunkLoaded(chunkX, chunkZ)) world.refreshChunk(chunkX, chunkZ);
        } catch (Throwable ignored) {
        }
    }
}
