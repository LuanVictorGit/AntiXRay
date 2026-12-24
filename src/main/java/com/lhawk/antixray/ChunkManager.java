package com.lhawk.antixray;

import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.Column;
import com.github.retrooper.packetevents.protocol.world.chunk.HeightmapType;
import com.github.retrooper.packetevents.protocol.world.chunk.TileEntity;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.GlobalPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.Palette;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkDataBulk;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public class ChunkManager implements Listener {

    private static final int MAX_CACHED_CHUNKS = 6144;

    private final AntiXray plugin;
    private final AtomicLong chunksProcessed = new AtomicLong();
    private final AtomicLong chunksModified = new AtomicLong();
    private final AtomicLong blocksHidden = new AtomicLong();
    private final AtomicLong processingNanos = new AtomicLong();
    private final Map<UUID, Map<Long, ChunkBorders>> borderCache = new ConcurrentHashMap<UUID, Map<Long, ChunkBorders>>();

    public ChunkManager(AntiXray plugin) {
        this.plugin = plugin;
    }

    public long getChunksProcessed() { return chunksProcessed.get(); }
    public long getChunksModified() { return chunksModified.get(); }
    public long getBlocksHidden() { return blocksHidden.get(); }
    /** Average time spent rewriting one chunk packet, in milliseconds (network threads). */
    public double getAverageChunkMillis() {
        long chunks = chunksProcessed.get();
        return chunks == 0 ? 0 : processingNanos.get() / 1_000_000.0 / chunks;
    }

    public boolean processChunk(Player player, WrapperPlayServerChunkData wrapper) {
        long start = System.nanoTime();
        try {
            Column column = wrapper.getColumn();
            if (column == null) return false;
            BaseChunk[] sections = column.getChunks();
            World world = player.getWorld();
            // An error in the hiding of structures or the freecam mask must never stop the ores being disguised.
            int maskTop = Mask.NONE;
            try {
                maskTop = plugin.getMask().maskTop(player, world, column.getX(), column.getZ());
            } catch (Throwable t) {
                plugin.getMask().fail(t);
            }
            Column stripped = stripBlockEntities(world, column, sections, maskTop);
            boolean modified = processColumn(player, column.getX(), column.getZ(), sections, maskTop);
            // Last: everything above has to read the real blocks.
            try {
                if (plugin.getMask().cover(player, world, column.getX(), column.getZ(), sections, maskTop)) modified = true;
                if (maskTop != Mask.NONE) {
                    Mask.blankLight(wrapper.getLightData(), maskTop, getMinHeight(world) >> 4);
                    modified = true;
                }
            } catch (Throwable t) {
                plugin.getMask().fail(t);
                modified = true;
            }
            if (stripped != null) {
                // The new column holds a copy of the section list: covered sections were swapped after it was made.
                System.arraycopy(sections, 0, stripped.getChunks(), 0, sections.length);
                wrapper.setColumn(stripped);
                return true;
            }
            return modified;
        } finally {
            processingNanos.addAndGet(System.nanoTime() - start);
        }
    }

    public boolean processChunkBulk(Player player, WrapperPlayServerChunkDataBulk bulk) {
        int[] xs = bulk.getX();
        int[] zs = bulk.getZ();
        BaseChunk[][] columns = bulk.getChunks();
        if (xs == null || zs == null || columns == null) return false;

        boolean modified = false;
        for (int i = 0; i < columns.length; i++) {
            if (processColumn(player, xs[i], zs[i], columns[i], Mask.NONE)) modified = true;
        }
        return modified;
    }

    /**
     * The chunk packet also lists the block entities (chests, spawners, vaults...) with their position and type.
     * Hacked clients read that list directly, so the hidden ones are removed from it. Returns a copy of the column
     * without them, or null when nothing has to be removed. Must run before the blocks are replaced.
     */
    private Column stripBlockEntities(World world, Column column, BaseChunk[] sections, int maskTop) {
        boolean hidden = plugin.getConfiguration().isHideBlockEntities();
        if ((!hidden && maskTop == Mask.NONE) || column.hasBiomeData()) return null;
        TileEntity[] tiles = column.getTileEntities();
        if (tiles == null || tiles.length == 0 || sections == null) return null;

        Compatibility compat = plugin.getCompatibility();
        int minSection = getMinHeight(world) >> 4;
        List<TileEntity> kept = null;
        for (int i = 0; i < tiles.length; i++) {
            TileEntity tile = tiles[i];
            boolean hide = false;
            try {
                int s = (tile.getY() >> 4) - minSection;
                if (maskTop != Mask.NONE && tile.getY() <= maskTop) {
                    hide = true;
                } else if (hidden && s >= 0 && s < sections.length && sections[s] != null) {
                    hide = compat.isOre(sections[s].getBlockId(tile.getX(), tile.getY() & 15, tile.getZ()));
                }
            } catch (Throwable ignored) {
            }
            if (hide) {
                if (kept == null) {
                    kept = new ArrayList<TileEntity>(tiles.length);
                    for (int j = 0; j < i; j++) kept.add(tiles[j]);
                }
            } else if (kept != null) {
                kept.add(tile);
            }
        }
        if (kept == null) return null;

        TileEntity[] remaining = kept.toArray(new TileEntity[0]);
        if (!column.hasHeightMaps()) {
            return new Column(column.getX(), column.getZ(), column.isFullChunk(), sections, remaining);
        }
        Map<HeightmapType, long[]> heightmaps = column.getHeightmaps();
        return new Column(column.getX(), column.getZ(), column.isFullChunk(), sections, remaining, heightmaps);
    }

    private boolean processColumn(Player player, int chunkX, int chunkZ, BaseChunk[] sections, int maskTop) {
        if (sections == null || sections.length == 0) return false;

        World world = player.getWorld();
        World.Environment env = world.getEnvironment();
        int minSection = getMinHeight(world) >> 4;
        Map<Long, ChunkBorders> cache = getBorderCache(world);
        Compatibility compat = plugin.getCompatibility();
        boolean proximity = plugin.getConfiguration().getProximityDistance() > 0;
        boolean smart = plugin.getConfiguration().isSmartReplacement();
        ChunkBorders borders = new ChunkBorders(sections.length);
        List<Long> exposedOres = null;
        List<Long> farOres = null;
        boolean modified = false;
        int[] disguisePos = new int[64];
        int[] disguiseId = new int[64];
        int disguiseCount = 0;

        for (int s = 0; s < sections.length; s++) {
            BaseChunk section = sections[s];
            if (section == null || section.isEmpty()) continue;
            int baseY = (minSection + s) << 4;

            if (!mayContainOre(section, compat)) {
                // No hidden block in this section: only the chunk borders are needed for the neighbours.
                for (int y = 0; y < 16; y++) {
                    for (int i = 0; i < 16; i++) {
                        borders.set(s, 0, y, i, compat.isOccluding(section.getBlockId(0, y, i)));
                        borders.set(s, 15, y, i, compat.isOccluding(section.getBlockId(15, y, i)));
                        borders.set(s, i, y, 0, compat.isOccluding(section.getBlockId(i, y, 0)));
                        borders.set(s, i, y, 15, compat.isOccluding(section.getBlockId(i, y, 15)));
                    }
                }
                continue;
            }

            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int blockId = section.getBlockId(x, y, z);
                        if (x == 0 || x == 15 || z == 0 || z == 15) {
                            borders.set(s, x, y, z, compat.isOccluding(blockId));
                        }

                        if (!compat.isOre(blockId)) continue;

                        int worldX = (chunkX << 4) + x;
                        int worldY = baseY + y;
                        int worldZ = (chunkZ << 4) + z;
                        if (!isEnclosed(cache, sections, s, chunkX, chunkZ, x, y, z)) {
                            if (!proximity) continue;
                            // Under the freecam mask the ore goes as rock and is not tracked: the chunk is
                            // processed again when the player gets down there.
                            if (worldY <= maskTop) {
                                section.set(x, y, z, compat.getReplacementId(blockId, worldY, env));
                                modified = true;
                                continue;
                            }
                            if (exposedOres == null) exposedOres = new ArrayList<Long>();
                            long packed = BlockManager.pack(worldX, worldY, worldZ);
                            exposedOres.add(packed);
                            if (compat.isLongRange(blockId)) {
                                if (farOres == null) farOres = new ArrayList<Long>();
                                farOres.add(packed);
                            }
                        }

                        int replacement = -1;
                        if (smart && !compat.hasExplicitReplacement(blockId)) {
                            replacement = surroundingFiller(section, compat, x, y, z);
                        }
                        int fallback = compat.getReplacementId(blockId, worldY, env);
                        if (replacement < 0) replacement = fallback;
                        if (replacement != fallback) {
                            // Remember the disguise when it is not the default one, so a later block update for
                            // this ore shows exactly the same block (PacketHandler), without waiting a tick.
                            if (disguiseCount == disguisePos.length) {
                                disguisePos = java.util.Arrays.copyOf(disguisePos, disguiseCount * 2);
                                disguiseId = java.util.Arrays.copyOf(disguiseId, disguiseCount * 2);
                            }
                            disguisePos[disguiseCount] = (s << 12) | (y << 8) | (z << 4) | x;
                            disguiseId[disguiseCount++] = replacement;
                        }
                        section.set(x, y, z, replacement);
                        modified = true;
                        blocksHidden.incrementAndGet();
                    }
                }
            }
        }

        borders.setDisguises(java.util.Arrays.copyOf(disguisePos, disguiseCount), java.util.Arrays.copyOf(disguiseId, disguiseCount));
        cache.put(chunkKey(chunkX, chunkZ), borders);
        plugin.getBlockManager().setHiddenOres(player, chunkX, chunkZ, exposedOres, farOres);
        chunksProcessed.incrementAndGet();
        if (modified) chunksModified.incrementAndGet();
        return modified;
    }

    /** False only when the section palette proves that no hidden block is in it. */
    private static boolean mayContainOre(BaseChunk section, Compatibility compat) {
        if (!(section instanceof Chunk_v1_18)) return true;
        try {
            DataPalette data = ((Chunk_v1_18) section).getChunkData();
            if (data == null) return true;
            Palette palette = data.palette;
            if (palette == null || palette instanceof GlobalPalette) return true;
            int size = palette.size();
            if (size <= 0 || size > 1024) return true;
            for (int i = 0; i < size; i++) {
                if (compat.isOre(palette.idToState(i))) return true;
            }
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * Picks the natural block (stone, deepslate, tuff, granite, netherrack...) right next to the ore, so the
     * disguise matches its surroundings instead of standing out as a lone stone block inside tuff or deepslate.
     */
    private static int surroundingFiller(BaseChunk section, Compatibility compat, int x, int y, int z) {
        int id;
        if (y > 0 && compat.isFiller(id = section.getBlockId(x, y - 1, z))) return id;
        if (y < 15 && compat.isFiller(id = section.getBlockId(x, y + 1, z))) return id;
        if (x > 0 && compat.isFiller(id = section.getBlockId(x - 1, y, z))) return id;
        if (x < 15 && compat.isFiller(id = section.getBlockId(x + 1, y, z))) return id;
        if (z > 0 && compat.isFiller(id = section.getBlockId(x, y, z - 1))) return id;
        if (z < 15 && compat.isFiller(id = section.getBlockId(x, y, z + 1))) return id;
        return -1;
    }

    private boolean isEnclosed(Map<Long, ChunkBorders> cache, BaseChunk[] sections, int s, int chunkX, int chunkZ, int x, int y, int z) {
        Compatibility c = plugin.getCompatibility();
        BaseChunk section = sections[s];
        return (x < 15 ? c.isOccluding(section.getBlockId(x + 1, y, z)) : isNeighborOccluding(cache, chunkX + 1, chunkZ, s, 0, y, z))
            && (x > 0 ? c.isOccluding(section.getBlockId(x - 1, y, z)) : isNeighborOccluding(cache, chunkX - 1, chunkZ, s, 15, y, z))
            && (z < 15 ? c.isOccluding(section.getBlockId(x, y, z + 1)) : isNeighborOccluding(cache, chunkX, chunkZ + 1, s, x, y, 0))
            && (z > 0 ? c.isOccluding(section.getBlockId(x, y, z - 1)) : isNeighborOccluding(cache, chunkX, chunkZ - 1, s, x, y, 15))
            && (y < 15 ? c.isOccluding(section.getBlockId(x, y + 1, z)) : isOccluding(sections, s + 1, x, 0, z))
            && (y > 0 ? c.isOccluding(section.getBlockId(x, y - 1, z)) : s == 0 || isOccluding(sections, s - 1, x, 15, z));
    }

    private boolean isOccluding(BaseChunk[] sections, int s, int x, int y, int z) {
        if (s >= sections.length) return false;
        BaseChunk section = sections[s];
        return section != null && !section.isEmpty() && plugin.getCompatibility().isOccluding(section.getBlockId(x, y, z));
    }

    /**
     * A neighbour chunk that was not seen yet counts as open: the ore is then tracked as exposed and the line of
     * sight check (which reads the real world) decides. Counting it as closed would leave an ore in plain sight
     * disguised forever when its only open side faces a chunk sent later.
     */
    private boolean isNeighborOccluding(Map<Long, ChunkBorders> cache, int chunkX, int chunkZ, int s, int x, int y, int z) {
        ChunkBorders borders = cache.get(chunkKey(chunkX, chunkZ));
        return borders != null && borders.isOccluding(s, x, y, z);
    }

    private Map<Long, ChunkBorders> getBorderCache(World world) {
        Map<Long, ChunkBorders> cache = borderCache.get(world.getUID());
        if (cache == null) {
            cache = Collections.synchronizedMap(new LinkedHashMap<Long, ChunkBorders>(512, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, ChunkBorders> eldest) {
                    return size() > cacheLimit;
                }
            });
            Map<Long, ChunkBorders> existing = borderCache.putIfAbsent(world.getUID(), cache);
            if (existing != null) cache = existing;
        }
        return cache;
    }

    private static int getMinHeight(World world) {
        try {
            return world.getMinHeight();
        } catch (Throwable t) {
            return 0;
        }
    }

    static long chunkKey(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        Map<Long, ChunkBorders> cache = borderCache.get(event.getWorld().getUID());
        if (cache != null) {
            cache.remove(chunkKey(event.getChunk().getX(), event.getChunk().getZ()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        borderCache.remove(event.getWorld().getUID());
    }

    /**
     * The block a hidden ore was shown as in the last chunk packet of its chunk (any player), or -1 when that chunk
     * is not cached. Callers fall back to the default replacement (which is what the chunk used when no entry is
     * stored) or, on the main thread, to {@link Disguise}.
     */
    /**
     * Chunks kept per world: at least MAX_CACHED_CHUNKS, and room for every online player's view (a view distance
     * of 8 is 289 chunks), so the chunks players have loaded are never dropped. Updated from the main thread.
     */
    private volatile int cacheLimit = MAX_CACHED_CHUNKS;

    void updateCacheLimit(int onlinePlayers, int viewDistance) {
        int side = 2 * Math.max(2, viewDistance) + 3;
        cacheLimit = Math.max(MAX_CACHED_CHUNKS, onlinePlayers * side * side);
    }

    /**
     * The ore shuffler changed blocks of a chunk clients already have (its updates are not sent): a new ore shows
     * the rock that was there, so remember that as its disguise for later block updates.
     */
    public void rememberShown(World world, int x, int y, int z, int shownStateId) {
        Map<Long, ChunkBorders> cache = borderCache.get(world.getUID());
        if (cache == null) return;
        ChunkBorders borders = cache.get(chunkKey(x >> 4, z >> 4));
        if (borders == null) return;
        int s = (y >> 4) - (getMinHeight(world) >> 4);
        borders.override((s << 12) | ((y & 15) << 8) | ((z & 15) << 4) | (x & 15), shownStateId);
    }

    public int cachedDisguise(World world, int blockId, int x, int y, int z) {
        Map<Long, ChunkBorders> cache = borderCache.get(world.getUID());
        if (cache == null) return -1;
        ChunkBorders borders = cache.get(chunkKey(x >> 4, z >> 4));
        if (borders == null) return -1;
        int s = (y >> 4) - (getMinHeight(world) >> 4);
        int key = (s << 12) | ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        int found = borders.disguise(key);
        return found >= 0 ? found : plugin.getCompatibility().getReplacementId(blockId, y, world.getEnvironment());
    }

    private static class ChunkBorders {
        private int[] disguisePos = new int[0];
        private int[] disguiseId = new int[0];

        /** Blocks changed after the chunk was sent, without the client being told (ore shuffler). */
        private volatile java.util.concurrent.ConcurrentHashMap<Integer, Integer> overrides;

        void setDisguises(int[] pos, int[] id) {
            this.disguisePos = pos;
            this.disguiseId = id;
        }

        void override(int key, int id) {
            java.util.concurrent.ConcurrentHashMap<Integer, Integer> map = overrides;
            if (map == null) {
                synchronized (this) {
                    if (overrides == null) overrides = new java.util.concurrent.ConcurrentHashMap<Integer, Integer>();
                    map = overrides;
                }
            }
            map.put(key, id);
        }

        /** Positions are added in scan order (section, y, z, x), so they are sorted. */
        int disguise(int key) {
            java.util.concurrent.ConcurrentHashMap<Integer, Integer> map = overrides;
            if (map != null) {
                Integer o = map.get(key);
                if (o != null) return o;
            }
            int i = java.util.Arrays.binarySearch(disguisePos, key);
            return i >= 0 ? disguiseId[i] : -1;
        }

        private final long[] west;
        private final long[] east;
        private final long[] north;
        private final long[] south;

        ChunkBorders(int sectionCount) {
            this.west = new long[sectionCount * 4];
            this.east = new long[sectionCount * 4];
            this.north = new long[sectionCount * 4];
            this.south = new long[sectionCount * 4];
        }

        void set(int s, int x, int y, int z, boolean occluding) {
            if (!occluding) return;
            if (x == 0) setBit(west, s, y, z);
            if (x == 15) setBit(east, s, y, z);
            if (z == 0) setBit(north, s, y, x);
            if (z == 15) setBit(south, s, y, x);
        }

        boolean isOccluding(int s, int x, int y, int z) {
            if (s < 0 || s * 4 >= west.length) return true;
            if (x == 0) return getBit(west, s, y, z);
            if (x == 15) return getBit(east, s, y, z);
            if (z == 0) return getBit(north, s, y, x);
            return getBit(south, s, y, x);
        }

        private static void setBit(long[] bits, int s, int y, int i) {
            int bit = (s << 8) | (y << 4) | i;
            bits[bit >> 6] |= 1L << (bit & 63);
        }

        private static boolean getBit(long[] bits, int s, int y, int i) {
            int bit = (s << 8) | (y << 4) | i;
            return (bits[bit >> 6] & (1L << (bit & 63))) != 0;
        }
    }
}
