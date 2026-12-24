package com.lhawk.antixray;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Waterlogged;

import java.util.HashMap;
import java.util.Map;

final class Sight {

    static final int ENCLOSED = 0;
    static final int NOT_VISIBLE = 1;
    static final int VISIBLE = 2;

    /** What a block does to a line of sight. */
    static final byte OPEN = 0;
    static final byte WATER = 1;
    static final byte LAVA = 2;
    static final byte SOLID = 3;
    /** A thin flowing layer of lava: the view goes over it, but it covers the block right under it. */
    static final byte SHALLOW_LAVA = 4;

    static final int[][] OFFSETS = {
        {1, 0, 0}, {-1, 0, 0},
        {0, 1, 0}, {0, -1, 0},
        {0, 0, 1}, {0, 0, -1}
    };

    private static final double[][] FACE_POINTS = {{0, 0}, {-0.45, -0.45}, {-0.45, 0.45}, {0.45, -0.45}, {0.45, 0.45}};
    private static final double UNLIMITED = Double.POSITIVE_INFINITY;

    /** Where the blocks come from: the world, or a map in the tests. */
    interface Blocks {
        byte kind(int x, int y, int z);
    }

    private final Blocks blocks;
    private final Liquids liquids;
    private final Map<Long, Byte> kinds = new HashMap<Long, Byte>();
    private boolean fireResistant;

    Sight(World world, Compatibility compatibility, Liquids liquids) {
        this((x, y, z) -> read(world, compatibility, x, y, z), liquids);
    }

    Sight(Blocks blocks, Liquids liquids) {
        this.blocks = blocks;
        this.liquids = liquids;
    }

    /** Fire resistance lets a player who is inside lava see a little farther. Set before {@link #visibility}. */
    void setFireResistant(boolean fireResistant) {
        this.fireResistant = fireResistant;
    }

    void setAir(Block block) {
        kinds.put(BlockManager.pack(block.getX(), block.getY(), block.getZ()), OPEN);
    }

    /**
     * Whether the player can see the block. Lava hides it (unless the eye is in that lava, and then only very
     * close) and water only lets the eye through a few blocks: more for long-range blocks such as chests.
     */
    int visibility(double eyeX, double eyeY, double eyeZ, int x, int y, int z, boolean longRange) {
        double water = longRange ? liquids.longRangeWater : liquids.water;
        double lava = 0;
        if (kind((int) Math.floor(eyeX), (int) Math.floor(eyeY), (int) Math.floor(eyeZ)) == LAVA) {
            lava = fireResistant ? liquids.insideLavaFireResistant : liquids.insideLava;
        }
        int result = ENCLOSED;
        for (int[] off : OFFSETS) {
            int nx = x + off[0];
            int ny = y + off[1];
            int nz = z + off[2];
            byte side = kind(nx, ny, nz);
            if (side == SOLID) continue;
            result = NOT_VISIBLE;
            if (side == SHALLOW_LAVA && off[1] == 1) continue;
            if ((eyeX - x - 0.5) * off[0] + (eyeY - y - 0.5) * off[1] + (eyeZ - z - 0.5) * off[2] <= 0.5) continue;

            double cx = nx + 0.5 - off[0] * 0.49;
            double cy = ny + 0.5 - off[1] * 0.49;
            double cz = nz + 0.5 - off[2] * 0.49;
            for (double[] p : FACE_POINTS) {
                double tx = off[0] == 0 ? cx + p[0] : cx;
                double ty = off[1] == 0 ? cy + p[off[0] == 0 ? 1 : 0] : cy;
                double tz = off[2] == 0 ? cz + p[1] : cz;
                if (rayClear(eyeX, eyeY, eyeZ, tx, ty, tz, nx, ny, nz, water, lava)) return VISIBLE;
            }
        }
        return result;
    }

    /** Line of sight to a point, used for entities: only solid blocks hide them, as liquids never did. */
    boolean canSee(double eyeX, double eyeY, double eyeZ, double x, double y, double z) {
        return rayClear(eyeX, eyeY, eyeZ, x, y, z, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z),
            UNLIMITED, UNLIMITED);
    }

    private boolean rayClear(double ox, double oy, double oz, double tx, double ty, double tz,
                             int targetX, int targetY, int targetZ, double waterBudget, double lavaBudget) {
        int x = (int) Math.floor(ox);
        int y = (int) Math.floor(oy);
        int z = (int) Math.floor(oz);

        double dx = tx - ox;
        double dy = ty - oy;
        double dz = tz - oz;
        double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (length == 0) return true;
        dx /= length;
        dy /= length;
        dz /= length;
        int stepX = dx > 0 ? 1 : -1;
        int stepY = dy > 0 ? 1 : -1;
        int stepZ = dz > 0 ? 1 : -1;
        double deltaX = dx == 0 ? UNLIMITED : Math.abs(1 / dx);
        double deltaY = dy == 0 ? UNLIMITED : Math.abs(1 / dy);
        double deltaZ = dz == 0 ? UNLIMITED : Math.abs(1 / dz);
        double maxX = dx == 0 ? UNLIMITED : (dx > 0 ? x + 1 - ox : ox - x) * deltaX;
        double maxY = dy == 0 ? UNLIMITED : (dy > 0 ? y + 1 - oy : oy - y) * deltaY;
        double maxZ = dz == 0 ? UNLIMITED : (dz > 0 ? z + 1 - oz : oz - z) * deltaZ;

        double entered = 0;
        double water = 0;
        double lava = 0;
        boolean eyeCell = true;
        while (true) {
            double leaves = Math.min(maxX, Math.min(maxY, maxZ));
            byte kind = kind(x, y, z);
            // The open face of an ore can itself be lava or water, so the target cell is measured too.
            if (kind == LAVA) {
                lava += Math.min(leaves, length) - entered;
                if (lava > lavaBudget) return false;
            } else if (kind == WATER) {
                water += Math.min(leaves, length) - entered;
                if (water > waterBudget) return false;
            }
            if (x == targetX && y == targetY && z == targetZ) return true;
            if (kind == SOLID && !eyeCell) return false;
            if (leaves > length) return true;

            eyeCell = false;
            entered = leaves;
            if (maxX < maxY && maxX < maxZ) {
                x += stepX;
                maxX += deltaX;
            } else if (maxY < maxZ) {
                y += stepY;
                maxY += deltaY;
            } else {
                z += stepZ;
                maxZ += deltaZ;
            }
        }
    }

    private byte kind(int x, int y, int z) {
        long key = BlockManager.pack(x, y, z);
        Byte value = kinds.get(key);
        if (value == null) {
            value = blocks.kind(x, y, z);
            kinds.put(key, value);
        }
        return value;
    }

    private static byte read(World world, Compatibility compatibility, int x, int y, int z) {
        if (!world.isChunkLoaded(x >> 4, z >> 4)) return SOLID;
        Block block = world.getBlockAt(x, y, z);
        Material type = block.getType();
        if (type.isAir()) return OPEN;
        if (compatibility.isOccluding(type)) return SOLID;
        if (type == Material.LAVA) return isDeepLava(block) ? LAVA : SHALLOW_LAVA;
        if (type == Material.WATER || type == Material.BUBBLE_COLUMN || type == Material.KELP
            || type == Material.KELP_PLANT || type == Material.SEAGRASS || type == Material.TALL_SEAGRASS) {
            return WATER;
        }
        BlockData data = block.getBlockData();
        return data instanceof Waterlogged && ((Waterlogged) data).isWaterlogged() ? WATER : OPEN;
    }

    /** Sources, falling lava and lava with more lava on top block the view; a thin flowing layer does not. */
    private static boolean isDeepLava(Block block) {
        BlockData data = block.getBlockData();
        if (data instanceof Levelled) {
            int level = ((Levelled) data).getLevel();
            if (level == 0 || level >= 8) return true;
        }
        return block.getRelative(0, 1, 0).getType() == Material.LAVA;
    }

    /** How far, in blocks of liquid, a line of sight may travel before it stops. */
    static final class Liquids {
        final double water;
        final double longRangeWater;
        final double insideLava;
        final double insideLavaFireResistant;

        Liquids(double water, double longRangeWater, double insideLava, double insideLavaFireResistant) {
            this.water = water;
            this.longRangeWater = longRangeWater;
            this.insideLava = insideLava;
            this.insideLavaFireResistant = insideLavaFireResistant;
        }
    }
}
