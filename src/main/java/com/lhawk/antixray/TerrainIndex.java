package com.lhawk.antixray;

import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.generator.structure.GeneratedStructure;
import org.bukkit.generator.structure.StructurePiece;
import org.bukkit.util.BoundingBox;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.logging.Level;

/**
 * What the network threads need to know about loaded chunks, gathered on the main thread when they load: the
 * boxes of structures to hide (mineshafts, monuments, dungeons) and the height of the ground.
 */
final class TerrainIndex implements Listener {

    /** A box of blocks (inclusive) covered by one structure rule. */
    static final class Area {
        final int minX, minY, minZ, maxX, maxY, maxZ;
        final Config.StructureRule rule;

        Area(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, Config.StructureRule rule) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.rule = rule;
        }

        boolean touches(int chunkX, int chunkZ) {
            int x = chunkX << 4;
            int z = chunkZ << 4;
            return maxX >= x && minX <= x + 15 && maxZ >= z && minZ <= z + 15;
        }

        /** Distance from a point to the box, 0 inside it. */
        double distance(double x, double y, double z) {
            double dx = Math.max(0, Math.max(minX - x, x - maxX - 1));
            double dy = Math.max(0, Math.max(minY - y, y - maxY - 1));
            double dz = Math.max(0, Math.max(minZ - z, z - maxZ - 1));
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
    }

    private static final class WorldIndex {
        final Map<Long, List<Area>> structures = new ConcurrentHashMap<Long, List<Area>>();
        /** Keyed by the chunk of the spawner; a room can reach into the neighbour chunks. */
        final Map<Long, List<Area>> dungeons = new ConcurrentHashMap<Long, List<Area>>();
        final Map<Long, Integer> floors = new ConcurrentHashMap<Long, Integer>();
        /** Ground height of each column, x * 16 + z. */
        final Map<Long, short[]> columns = new ConcurrentHashMap<Long, short[]>();
    }

    private final AntiXray plugin;
    private final Map<UUID, WorldIndex> worlds = new ConcurrentHashMap<UUID, WorldIndex>();
    private volatile boolean errorLogged;
    /** Chunks whose structures are still to be read. Main thread only. */
    private final ArrayDeque<Chunk> pending = new ArrayDeque<Chunk>();
    private long structureNanos;
    /** Runs once the chunks that were already loaded at start have been read. */
    private Runnable afterBacklog;
    private int slowChunks;
    private final Method filtered = filteredTileEntities();

    TerrainIndex(AntiXray plugin) {
        this.plugin = plugin;
    }

    /**
     * Reads every loaded chunk again. What is already known stays until it is replaced: forgetting it first would
     * send chunks uncovered in the meantime.
     */
    void indexLoaded() {
        pending.clear();
        for (World world : plugin.getServer().getWorlds()) {
            if (!plugin.getConfiguration().isWorldProtected(world)) continue;
            for (Chunk chunk : world.getLoadedChunks()) index(chunk);
        }
    }

    /** At start: reads the loaded chunks faster and then runs {@code after}, which sends them to players again. */
    void indexLoaded(Runnable after) {
        indexLoaded();
        afterBacklog = after;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (plugin.getConfiguration().isWorldProtected(event.getWorld())) index(event.getChunk());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        WorldIndex index = worlds.get(event.getWorld().getUID());
        if (index == null) return;
        long key = ChunkManager.chunkKey(event.getChunk().getX(), event.getChunk().getZ());
        index.structures.remove(key);
        index.dungeons.remove(key);
        index.floors.remove(key);
        index.columns.remove(key);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        worlds.remove(event.getWorld().getUID());
    }

    private void index(Chunk chunk) {
        // Read on the next tick: during the load event the world does not answer for this chunk yet (heights come
        // back empty), and reading structures may load another chunk, which must not happen inside the event.
        pending.add(chunk);
    }

    /**
     * Reads the ground height and the structures of the chunks loaded since the last tick, up to the given time.
     * A chunk that had already been sent to a player is sent again, covered.
     */
    void drain(long budgetNanos) {
        if (pending.isEmpty()) {
            finishBacklog();
            return;
        }
        long start = System.nanoTime();
        Config.Structures config = plugin.getConfiguration().getStructures();
        boolean backlog = afterBacklog != null;
        while (!pending.isEmpty() && System.nanoTime() - start < budgetNanos) {
            Chunk loaded = pending.poll();
            long chunkStart = System.nanoTime();
            try {
                World world = loaded.getWorld();
                int chunkX = loaded.getX();
                int chunkZ = loaded.getZ();
                if (!world.isChunkLoaded(chunkX, chunkZ)) continue;
                WorldIndex index = worlds.computeIfAbsent(world.getUID(), id -> new WorldIndex());
                long key = ChunkManager.chunkKey(chunkX, chunkZ);
                short[] heights = heights(world, chunkX, chunkZ);
                index.columns.put(key, heights);
                int[] sorted = new int[heights.length];
                for (int i = 0; i < heights.length; i++) sorted[i] = heights[i];
                index.floors.put(key, ground(sorted));
                List<Area> structures = Collections.emptyList();
                List<Area> dungeons = Collections.emptyList();
                if (config.enabled) {
                    Chunk chunk = world.getChunkAt(chunkX, chunkZ);
                    structures = structures(chunk, config);
                    dungeons = dungeons(chunk, config);
                }
                if (structures.isEmpty()) index.structures.remove(key);
                else index.structures.put(key, structures);
                if (dungeons.isEmpty()) index.dungeons.remove(key);
                else index.dungeons.put(key, dungeons);
                // At start everything around players is sent again afterwards, once.
                if (!backlog) resendCovered(world, chunkX, chunkZ, structures, dungeons);
            } catch (Throwable t) {
                report(t);
            }
            long took = System.nanoTime() - chunkStart;
            if (took > 25_000_000L && ++slowChunks <= 5) {
                plugin.getLogger().info("Reading one chunk for hiding took " + took / 1_000_000 + " ms");
            }
        }
        structureNanos += System.nanoTime() - start;
        if (pending.isEmpty()) finishBacklog();
    }

    private void finishBacklog() {
        Runnable after = afterBacklog;
        if (after == null) return;
        afterBacklog = null;
        after.run();
    }

    private void resendCovered(World world, int chunkX, int chunkZ, List<Area> structures, List<Area> dungeons) {
        boolean own = !structures.isEmpty() || plugin.getFreecam().isWorld(world);
        if (own) plugin.getMask().resend(world, chunkX, chunkZ);
        if (dungeons.isEmpty()) return;
        // A room can reach into the neighbour chunks, which may have been sent before the spawner was known.
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0 && own) continue;
                for (Area area : dungeons) {
                    if (area.touches(chunkX + dx, chunkZ + dz)) {
                        plugin.getMask().resend(world, chunkX + dx, chunkZ + dz);
                        break;
                    }
                }
            }
        }
    }

    private void report(Throwable t) {
        if (errorLogged) return;
        errorLogged = true;
        plugin.getLogger().log(Level.WARNING, "Could not index a chunk for hiding", t);
    }

    /** Time spent reading structures since the plugin started, in milliseconds. */
    double structureMillis() {
        return structureNanos / 1_000_000.0;
    }

    /** Ground height of the chunk: the sea floor under water, the surface elsewhere. */
    private static short[] heights(World world, int chunkX, int chunkZ) {
        short[] heights = new short[256];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                heights[x * 16 + z] =
                    (short) world.getHighestBlockYAt((chunkX << 4) + x, (chunkZ << 4) + z, HeightMap.OCEAN_FLOOR);
            }
        }
        return heights;
    }

    /** Ground height of each column of the chunk (x * 16 + z), or null when it is unknown. */
    short[] columns(World world, int chunkX, int chunkZ) {
        WorldIndex index = worlds.get(world.getUID());
        return index == null ? null : index.columns.get(ChunkManager.chunkKey(chunkX, chunkZ));
    }

    /**
     * The height a fifth of the columns are below. Not the lowest one: a single cave mouth or ravine column would
     * then make a whole area count as open down to its bottom, and nothing under it would be hidden.
     */
    static int ground(int[] heights) {
        Arrays.sort(heights);
        return heights[heights.length / 5];
    }

    private List<Area> structures(Chunk chunk, Config.Structures config) {
        List<Area> areas = new ArrayList<Area>();
        for (GeneratedStructure generated : chunk.getStructures()) {
            @SuppressWarnings("deprecation")
            String name = generated.getStructure().getKey().getKey();
            Config.StructureRule rule = config.ruleFor(name);
            if (rule == null) continue;
            for (StructurePiece piece : generated.getPieces()) {
                BoundingBox box = piece.getBoundingBox();
                // A piece also writes just outside its box: floors over gaps, supports under corridors.
                Area area = new Area((int) box.getMinX() - 1, (int) box.getMinY() - 2, (int) box.getMinZ() - 1,
                    (int) box.getMaxX(), (int) box.getMaxY(), (int) box.getMaxZ(), rule);
                if (area.touches(chunk.getX(), chunk.getZ())) areas.add(area);
            }
        }
        return areas;
    }

    /** Dungeons are not structures: they are found by their spawner standing over mossy cobblestone. */
    private List<Area> dungeons(Chunk chunk, Config.Structures config) {
        List<Area> areas = new ArrayList<Area>();
        if (config.dungeon == null) return areas;
        for (BlockState state : spawners(chunk)) {
            if (!(state instanceof CreatureSpawner) || !hasMossyFloor(state.getBlock())) continue;
            int r = config.dungeonRadius;
            areas.add(new Area(state.getX() - r, state.getY() - 2, state.getZ() - r,
                state.getX() + r, state.getY() + 5, state.getZ() + r, config.dungeon));
        }
        return areas;
    }

    /**
     * Block entities that may be spawners. Paper can filter them without copying anything, which matters in a
     * storage base with thousands of containers; other servers only hand out copies of all of them.
     */
    private BlockState[] spawners(Chunk chunk) {
        if (filtered != null) {
            try {
                Predicate<Block> spawner = block -> block.getType() == Material.SPAWNER;
                Collection<?> found = (Collection<?>) filtered.invoke(chunk, spawner, false);
                return found.toArray(new BlockState[0]);
            } catch (Exception e) {
                report(e);
            }
        }
        return chunk.getTileEntities();
    }

    private static Method filteredTileEntities() {
        try {
            return Chunk.class.getMethod("getTileEntities", Predicate.class, boolean.class);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static boolean hasMossyFloor(Block spawner) {
        World world = spawner.getWorld();
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                int x = spawner.getX() + dx;
                int z = spawner.getZ() + dz;
                if (world.isChunkLoaded(x >> 4, z >> 4)
                    && world.getBlockAt(x, spawner.getY() - 1, z).getType() == Material.MOSSY_COBBLESTONE) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Structure boxes that reach into the chunk. */
    List<Area> areas(World world, int chunkX, int chunkZ) {
        List<Area> found = new ArrayList<Area>();
        WorldIndex index = worlds.get(world.getUID());
        if (index == null) return found;
        List<Area> structures = index.structures.get(ChunkManager.chunkKey(chunkX, chunkZ));
        if (structures != null) found.addAll(structures);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                List<Area> dungeons = index.dungeons.get(ChunkManager.chunkKey(chunkX + dx, chunkZ + dz));
                if (dungeons == null) continue;
                for (Area area : dungeons) {
                    if (area.touches(chunkX, chunkZ)) found.add(area);
                }
            }
        }
        return found;
    }

    /** Lowest ground of the chunk and its loaded neighbours, or null when the chunk itself is unknown. */
    Integer lowestGround(World world, int chunkX, int chunkZ) {
        WorldIndex index = worlds.get(world.getUID());
        if (index == null) return null;
        Integer lowest = index.floors.get(ChunkManager.chunkKey(chunkX, chunkZ));
        if (lowest == null) return null;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                Integer other = index.floors.get(ChunkManager.chunkKey(chunkX + dx, chunkZ + dz));
                if (other != null && other < lowest) lowest = other;
            }
        }
        return lowest;
    }
}
