package com.lhawk.antixray;

import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import org.bukkit.World;
import org.bukkit.block.Block;

/**
 * The block a hidden ore is shown as when it is sent on its own (block updates, re-hiding), computed from the
 * real world exactly like {@link ChunkManager} does for chunk packets: the first natural block next to it, in the
 * same order and within the same 16x16x16 section, where ores met earlier in the packet's scan order count as
 * their own disguise. A block update therefore never shows a different block than the chunk did, so a probing
 * client cannot spot ores by comparing the two. Must run on the block's thread (reads the world).
 */
final class Disguise {

    private static final int MAX_DEPTH = 16;

    private Disguise() {
    }

    static int stateId(Block block) {
        return SpigotConversionUtil.fromBukkitBlockData(block.getBlockData()).getGlobalId();
    }

    static int of(AntiXray plugin, Block block) {
        return of(plugin, block, stateId(block), 0);
    }

    private static int of(AntiXray plugin, Block block, int id, int depth) {
        Compatibility compat = plugin.getCompatibility();
        World world = block.getWorld();
        int fallback = compat.getReplacementId(id, block.getY(), world.getEnvironment());
        if (!plugin.getConfiguration().isSmartReplacement() || compat.hasExplicitReplacement(id)) return fallback;
        int lx = block.getX() & 15, ly = block.getY() & 15, lz = block.getZ() & 15;
        // Same order as ChunkManager.surroundingFiller; "earlier" = already replaced when the chunk scan reached us
        // (the scan goes y, then z, then x upwards).
        int r;
        if (ly > 0 && (r = neighbour(plugin, block, 0, -1, 0, true, depth)) >= 0) return r;
        if (ly < 15 && (r = neighbour(plugin, block, 0, 1, 0, false, depth)) >= 0) return r;
        if (lx > 0 && (r = neighbour(plugin, block, -1, 0, 0, true, depth)) >= 0) return r;
        if (lx < 15 && (r = neighbour(plugin, block, 1, 0, 0, false, depth)) >= 0) return r;
        if (lz > 0 && (r = neighbour(plugin, block, 0, 0, -1, true, depth)) >= 0) return r;
        if (lz < 15 && (r = neighbour(plugin, block, 0, 0, 1, false, depth)) >= 0) return r;
        return fallback;
    }

    private static int neighbour(AntiXray plugin, Block block, int dx, int dy, int dz, boolean earlier, int depth) {
        Compatibility compat = plugin.getCompatibility();
        Block n = block.getRelative(dx, dy, dz);
        int id = stateId(n);
        if (compat.isFiller(id)) return id;
        if (earlier && depth < MAX_DEPTH && compat.isOre(id)) {
            int disguised = of(plugin, n, id, depth + 1);
            if (compat.isFiller(disguised)) return disguised;
        }
        return -1;
    }
}
