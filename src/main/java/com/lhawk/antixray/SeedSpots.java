package com.lhawk.antixray;

import org.bukkit.World;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.zip.GZIPInputStream;

/**
 * Where the world seed puts the ores of chunks generated before the server randomised its feature seeds: read from
 * {@code seed-spots/<world>.bin}, extracted from a copy of the region files taken before the first shuffle. Ore Sim
 * and similar tools point at exactly these cells, so the shuffler never moves an ore into one and takes away any
 * ore it finds in one. The files are an x-ray map of the original world: never publish them.
 * <p>
 * Format (gzip): "AXSS", int version (1), int chunks, then per chunk int cx, int cz, int n and n cells packed as
 * {@code y << 8 | z << 4 | x} (world y, local x/z).
 */
final class SeedSpots {

    private static final int[] NONE = new int[0];

    private final AntiXray plugin;
    private final Map<String, Map<Long, int[]>> worlds = new ConcurrentHashMap<String, Map<Long, int[]>>();
    private volatile int chunkCount;

    SeedSpots(AntiXray plugin) {
        this.plugin = plugin;
    }

    int getChunkCount() { return chunkCount; }

    boolean isEmpty() { return chunkCount == 0; }

    /** Loads every {@code seed-spots/*.bin} on a background thread (tens of MB): until then nothing is known. */
    void loadAsync() {
        File dir = new File(plugin.getDataFolder(), "seed-spots");
        dir.mkdirs();
        File[] files = dir.listFiles((d, n) -> n.endsWith(".bin"));
        if (files == null || files.length == 0) return;
        Thread thread = new Thread(() -> {
            for (File file : files) {
                String world = file.getName().substring(0, file.getName().length() - 4);
                try {
                    Map<Long, int[]> map = read(file);
                    worlds.put(world, map);
                    chunkCount += map.size();
                    plugin.getLogger().info("Seed spots: " + map.size() + " chunks of " + world);
                } catch (Throwable t) {
                    plugin.getLogger().log(Level.WARNING, "Could not read " + file, t);
                }
            }
            // Chunks loaded meanwhile were checked without the spots: check them again.
            if (chunkCount > 0 && !Scheduling.isFolia() && plugin.isEnabled()) {
                try {
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        if (plugin.getOreShuffler() != null) plugin.getOreShuffler().queueLoaded();
                    });
                } catch (Throwable ignored) {
                }
            }
        }, "AntiXray-SeedSpots");
        thread.setDaemon(true);
        thread.start();
    }

    static Map<Long, int[]> read(File file) throws java.io.IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(new FileInputStream(file), 1 << 16)))) {
            byte[] magic = new byte[4];
            in.readFully(magic);
            if (magic[0] != 'A' || magic[1] != 'X' || magic[2] != 'S' || magic[3] != 'S') throw new java.io.IOException("not a seed spots file");
            int version = in.readInt();
            if (version != 1) throw new java.io.IOException("unknown version " + version);
            int chunks = in.readInt();
            Map<Long, int[]> map = new java.util.HashMap<Long, int[]>(chunks * 2);
            for (int i = 0; i < chunks; i++) {
                int cx = in.readInt(), cz = in.readInt(), n = in.readInt();
                int[] cells = new int[n];
                for (int k = 0; k < n; k++) cells[k] = in.readInt();
                map.put(key(cx, cz), cells);
            }
            return map;
        }
    }

    static long key(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    /** The seed spots of a chunk (world y, local x/z packed), empty when unknown. */
    int[] get(World world, int cx, int cz) {
        Map<Long, int[]> map = worlds.get(world.getName());
        if (map == null) return NONE;
        int[] cells = map.get(key(cx, cz));
        return cells == null ? NONE : cells;
    }

    static int x(int cell) { return cell & 15; }

    static int z(int cell) { return (cell >> 4) & 15; }

    static int y(int cell) { return cell >> 8; }
}
