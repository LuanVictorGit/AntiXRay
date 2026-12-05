package com.lhawk.antixray;

import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.persistence.PersistentDataType;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * Defeats seed based ore finders ("Ore Sim") in chunks generated with predictable ore positions.
 *
 * Once per chunk, every natural vein that is completely enclosed in natural rock (nobody can have seen it) is
 * moved, as a whole, to another enclosed spot of the same chunk, a few blocks up or down, chosen with a secure
 * random source. Ores touching anything but natural rock (bases, builds) are never touched; veins crossing the
 * chunk border wait until the next chunk is loaded. In chunks nobody has been near (inhabited time below
 * ore-shuffle.exposed-max-inhabited-seconds) exposed veins (cave walls, lava, water) are moved too, to another
 * exposed spot of the same chunk, unless a player is close. The chunk is marked in its persistent data so it is
 * done only once, and every
 * change can be written to a journal (ore-shuffle.journal, plugins/AntiXray/shuffle/&lt;world&gt;.log) for auditing.
 *
 * The chunk is copied on its thread (a snapshot), analysed on a worker thread and the result applied back on the
 * chunk's thread only if those blocks did not change meanwhile.
 */
final class OreShuffler implements Listener {

    private static final int MAX_ATTEMPTS = 120;
    private static final int MIN_DISTANCE_SQ = 16;
    private static final int PER_TICK = 4;
    private static final byte DONE = 1;
    private static final byte BORDER_LEFT = 2;
    /** Enclosed and exposed veins done (DONE = enclosed only). */
    private static final byte FULL = 3;
    private static final int MAX_EXPOSED_ATTEMPTS = 200;
    /** An exposed vein is left alone when a player is this close: he might be looking at it. */
    private static final int EXPOSED_PLAYER_DISTANCE_SQ = 20 * 20;
    /** How long the block updates of a move are kept from clients (they are broadcast at the end of the tick). */
    private static final long MUTE_MILLIS = 5_000L;
    /** Natural openings an exposed vein may touch. */
    static final Set<Material> OPEN = EnumSet.of(Material.AIR, Material.CAVE_AIR, Material.WATER, Material.LAVA);

    private final AntiXray plugin;
    private final NamespacedKey key;
    private final SecureRandom secure = new SecureRandom();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "AntiXray-OreShuffler");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private final ConcurrentLinkedQueue<long[]> queue = new ConcurrentLinkedQueue<long[]>();
    private final Set<String> queued = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicLong chunksDone = new AtomicLong();
    private final AtomicLong veinsMoved = new AtomicLong();
    private final AtomicLong exposedMoved = new AtomicLong();
    /**
     * Blocks just changed by a move, per world: packed position -> (expiry millis << 1 | 1 when it became an ore).
     * The server would broadcast those changes to every player who has the chunk, telling a client which hidden
     * blocks became ores and which stopped being ores; {@link PacketHandler} drops them instead.
     */
    private final java.util.concurrent.ConcurrentHashMap<java.util.UUID, java.util.concurrent.ConcurrentHashMap<Long, Long>> muted =
        new java.util.concurrent.ConcurrentHashMap<java.util.UUID, java.util.concurrent.ConcurrentHashMap<Long, Long>>();
    private int muteSweep;
    private final AtomicInteger inFlight = new AtomicInteger();
    /** Time spent on the main/region threads (chunk copy + block changes), for /antixray status. */
    private final AtomicLong mainNanos = new AtomicLong();
    private final long startedAt = System.nanoTime();
    /** Chunks waiting for a neighbour: [worldMost, worldLeast, x, z, dueMillis, attempt]. */
    private final ConcurrentLinkedQueue<long[]> retries = new ConcurrentLinkedQueue<long[]>();
    private static final long RETRY_MILLIS = 10_000L;
    private static final int MAX_RETRIES = 6;
    private volatile boolean errorLogged;

    OreShuffler(AntiXray plugin) {
        this.plugin = plugin;
        this.key = new NamespacedKey(plugin, "ores_shuffled");
        Scheduling.repeat(plugin, this::drain, 1L);
    }

    long getChunksDone() { return chunksDone.get(); }
    long getVeinsMoved() { return veinsMoved.get(); }
    long getExposedMoved() { return exposedMoved.get(); }

    /** True when this block update comes from a move (same kind of block: ore or not) and must not reach clients. */
    boolean isMuted(World world, int x, int y, int z, boolean ore) {
        java.util.concurrent.ConcurrentHashMap<Long, Long> map = muted.get(world.getUID());
        if (map == null || map.isEmpty()) return false;
        Long value = map.get(BlockManager.pack(x, y, z));
        if (value == null || (value >>> 1) < System.currentTimeMillis()) return false;
        return ((value & 1L) == 1L) == ore;
    }

    private void mute(World world, int x, int y, int z, boolean ore) {
        muted.computeIfAbsent(world.getUID(), k -> new java.util.concurrent.ConcurrentHashMap<Long, Long>())
            .put(BlockManager.pack(x, y, z), ((System.currentTimeMillis() + MUTE_MILLIS) << 1) | (ore ? 1L : 0L));
    }

    private void sweepMuted() {
        long now = System.currentTimeMillis();
        for (java.util.concurrent.ConcurrentHashMap<Long, Long> map : muted.values()) {
            map.values().removeIf(v -> (v >>> 1) < now);
        }
    }
    int getQueued() { return queue.size() + inFlight.get(); }

    /** Main/region thread work in milliseconds per second since the plugin started. */
    double getMainMillisPerSecond() {
        double seconds = (System.nanoTime() - startedAt) / 1_000_000_000.0;
        return seconds <= 0 ? 0 : mainNanos.get() / 1_000_000.0 / seconds;
    }

    void shutdown() {
        worker.shutdownNow();
    }

    /** Queues the chunks already loaded (plugin enabled or reloaded while the server runs). */
    void queueLoaded() {
        Config.Shuffle s = plugin.getConfiguration().getShuffle();
        if (!s.enabled) return;
        for (World world : plugin.getServer().getWorlds()) {
            if (!s.isWorld(world)) continue;
            for (Chunk chunk : world.getLoadedChunks()) {
                enqueue(world, chunk.getX(), chunk.getZ());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        Config.Shuffle s = plugin.getConfiguration().getShuffle();
        if (!s.enabled || !s.isWorld(event.getWorld())) return;
        enqueue(event.getWorld(), event.getChunk().getX(), event.getChunk().getZ());
    }

    private void enqueue(World world, int x, int z) {
        enqueue(world, x, z, 0);
    }

    private void enqueue(World world, int x, int z, int attempt) {
        String id = world.getUID() + ":" + x + ":" + z;
        if (!queued.add(id)) return;
        queue.add(new long[] {world.getUID().getMostSignificantBits(), world.getUID().getLeastSignificantBits(), x, z, attempt});
    }

    private void drain() {
        if (++muteSweep >= 20) {
            muteSweep = 0;
            sweepMuted();
        }
        long now = System.currentTimeMillis();
        int pending = retries.size();
        for (int i = 0; i < pending; i++) {
            long[] r = retries.poll();
            if (r == null) break;
            if (r[4] > now) {
                retries.add(r);
                continue;
            }
            World world = plugin.getServer().getWorld(new java.util.UUID(r[0], r[1]));
            if (world != null) enqueue(world, (int) r[2], (int) r[3], (int) r[5]);
        }
        for (int i = 0; i < PER_TICK; i++) {
            long[] entry = queue.poll();
            if (entry == null) return;
            World world = plugin.getServer().getWorld(new java.util.UUID(entry[0], entry[1]));
            int cx = (int) entry[2];
            int cz = (int) entry[3];
            int attempt = (int) entry[4];
            if (world == null) continue;
            inFlight.incrementAndGet();
            Scheduling.runAtChunk(plugin, world, cx, cz, () -> snapshot(world, cx, cz, attempt));
        }
    }

    private void snapshot(World world, int cx, int cz, int attempt) {
        long start = System.nanoTime();
        try {
            takeSnapshot(world, cx, cz, attempt);
        } finally {
            mainNanos.addAndGet(System.nanoTime() - start);
        }
    }

    private void takeSnapshot(World world, int cx, int cz, int attempt) {
        try {
            if (!world.isChunkLoaded(cx, cz)) {
                done(world, cx, cz);
                return;
            }
            Chunk chunk = world.getChunkAt(cx, cz);
            Byte mark = chunk.getPersistentDataContainer().get(key, PersistentDataType.BYTE);
            Config.Shuffle settings = plugin.getConfiguration().getShuffle();
            // Exposed veins only where nobody has been near: no one can have seen them yet.
            boolean exposedAllowed = settings.exposedMaxInhabitedTicks > 0
                && chunk.getInhabitedTime() < settings.exposedMaxInhabitedTicks;
            if (mark != null && (mark == FULL || (mark == DONE && !exposedAllowed))) {
                done(world, cx, cz);
                return;
            }
            // Inner veins already moved: only the veins on the chunk border are left.
            boolean borderOnly = mark != null && mark == BORDER_LEFT;
            // Enclosed veins are (re)done too: a vein that found no free spot the first time gets another chance.
            boolean enclosed = true;
            boolean exposed = exposedAllowed;
            byte finalMark = exposedAllowed ? FULL : DONE;
            ChunkSnapshot snap = chunk.getChunkSnapshot(false, false, false);
            int minY = world.getMinHeight();
            int maxY = world.getMaxHeight();
            long seed = secure.nextLong();
            worker.execute(() -> {
                List<Move> moves;
                try {
                    moves = analyse(snap, minY, maxY, seed, settings, borderOnly, enclosed, exposed);
                } catch (Throwable t) {
                    logError(t);
                    moves = null;
                }
                List<Move> result = moves;
                Scheduling.runAtChunk(plugin, world, cx, cz, () -> apply(world, cx, cz, result, attempt, finalMark));
            });
        } catch (Throwable t) {
            logError(t);
            done(world, cx, cz);
        }
    }

    private void done(World world, int cx, int cz) {
        queued.remove(world.getUID() + ":" + cx + ":" + cz);
        inFlight.decrementAndGet();
    }

    private void apply(World world, int cx, int cz, List<Move> moves, int attempt, byte finalMark) {
        long start = System.nanoTime();
        try {
            applyMoves(world, cx, cz, moves, attempt, finalMark);
        } finally {
            mainNanos.addAndGet(System.nanoTime() - start);
        }
    }

    private void applyMoves(World world, int cx, int cz, List<Move> moves, int attempt, byte finalMark) {
        try {
            if (moves == null || !world.isChunkLoaded(cx, cz)) return;
            Chunk chunk = world.getChunkAt(cx, cz);
            Byte mark = chunk.getPersistentDataContainer().get(key, PersistentDataType.BYTE);
            if (mark != null && (mark == FULL || mark == finalMark)) return;
            List<Player> players = world.getPlayers();
            Config.Shuffle shuffle = plugin.getConfiguration().getShuffle();
            int bx = cx << 4;
            int bz = cz << 4;
            StringBuilder journal = plugin.getConfiguration().getShuffle().journal ? new StringBuilder() : null;
            int applied = 0;
            boolean waitingForNeighbours = false;
            boolean skippedNearPlayer = false;
            for (Move move : moves) {
                // Skip a vein whose blocks changed since the snapshot (someone mined or built there).
                boolean intact = true;
                for (Cell c : move.cells) {
                    if (world.getBlockAt(bx + c.x, c.y, bz + c.z).getType() != c.from) {
                        intact = false;
                        break;
                    }
                }
                if (!intact) continue;
                if (move.exposed && playerNear(players, bx + move.x, move.y, bz + move.z)) {
                    skippedNearPlayer = true;
                    continue;
                }
                for (int[] o : move.outside) {
                    int wx = bx + o[0], wz = bz + o[2];
                    if (!world.isChunkLoaded(wx >> 4, wz >> 4)) {
                        intact = false;
                        waitingForNeighbours = true;
                        break;
                    }
                    Material m = world.getBlockAt(wx, o[1], wz).getType();
                    Config.Shuffle s = plugin.getConfiguration().getShuffle();
                    if (!s.fillers.contains(m) && !s.natural.contains(m) && !s.ores.contains(m)
                        && !(move.exposed && OPEN.contains(m))) {
                        intact = false;
                        break;
                    }
                }
                if (!intact) continue;
                for (Cell c : move.cells) {
                    Block block = world.getBlockAt(bx + c.x, c.y, bz + c.z);
                    mute(world, bx + c.x, c.y, bz + c.z, shuffle.ores.contains(c.to));
                    block.setType(c.to, false);
                    if (journal != null) journal.append(bx + c.x).append(' ').append(c.y).append(' ').append(bz + c.z).append(' ')
                        .append(c.from.name()).append(' ').append(c.to.name()).append('\n');
                }
                applied++;
                if (move.exposed) exposedMoved.incrementAndGet();
            }
            // A vein on the border waits for the next chunk to be loaded: leave the chunk unmarked so it is done
            // again later; only its border veins are looked at then, so veins already moved stay where they went.
            if (!waitingForNeighbours) {
                // An exposed vein left because a player was close: only enclosed veins count as done, so the exposed
                // ones are tried again the next time the chunk loads (if nobody stayed near it meanwhile).
                byte newMark = finalMark == FULL && skippedNearPlayer ? DONE : finalMark;
                chunk.getPersistentDataContainer().set(key, PersistentDataType.BYTE, newMark);
                chunksDone.incrementAndGet();
            } else {
                chunk.getPersistentDataContainer().set(key, PersistentDataType.BYTE, BORDER_LEFT);
                if (attempt < MAX_RETRIES) {
                    retries.add(new long[] {world.getUID().getMostSignificantBits(), world.getUID().getLeastSignificantBits(),
                        cx, cz, System.currentTimeMillis() + RETRY_MILLIS, attempt + 1});
                }
            }
            veinsMoved.addAndGet(applied);
            if (journal != null && journal.length() > 0) writeJournal(world, journal.toString());
        } catch (Throwable t) {
            logError(t);
        } finally {
            done(world, cx, cz);
        }
    }

    private static boolean playerNear(List<Player> players, int x, int y, int z) {
        for (Player p : players) {
            org.bukkit.Location l = p.getLocation();
            double dx = l.getX() - x, dy = l.getY() - y, dz = l.getZ() - z;
            if (dx * dx + dy * dy + dz * dz < EXPOSED_PLAYER_DISTANCE_SQ) return true;
        }
        return false;
    }

    private synchronized void writeJournal(World world, String lines) {
        File dir = new File(plugin.getDataFolder(), "shuffle");
        if (!dir.exists() && !dir.mkdirs()) return;
        try (Writer w = new OutputStreamWriter(new FileOutputStream(new File(dir, world.getName() + ".log"), true), StandardCharsets.UTF_8)) {
            w.write(lines);
        } catch (Throwable t) {
            logError(t);
        }
    }

    private void logError(Throwable t) {
        if (errorLogged) return;
        errorLogged = true;
        plugin.getLogger().log(Level.WARNING, "Ore shuffling failed", t);
    }

    // ------------------------------------------------------------------ analysis (worker thread)

    static final class Cell {
        final int x, y, z;
        final Material from, to;

        Cell(int x, int y, int z, Material from, Material to) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.from = from;
            this.to = to;
        }
    }

    static final class Move {
        final List<Cell> cells = new ArrayList<Cell>();
        /** The vein touched a cave, water or lava at its old place. */
        boolean exposed;
        /** One block of the vein's old place (local x/z, world y), for the player distance check. */
        int x, y, z;
        /** Neighbours in the next chunks (local coordinates, may be -1 or 16): checked in the world when applying. */
        final List<int[]> outside = new ArrayList<int[]>();
    }

    /** Reads a chunk snapshot into a local grid and plans the vein moves. Pure function of its inputs. */
    static List<Move> analyse(ChunkSnapshot snap, int minY, int maxY, long seed, Config.Shuffle s, boolean borderOnly,
                              boolean enclosed, boolean exposed) {
        int height = maxY - minY;
        Material[] grid = new Material[16 * 16 * height];
        for (int y = 0; y < height; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    grid[index(x, y, z)] = snap.getBlockType(x, y + minY, z);
                }
            }
        }
        return plan(grid, height, minY, new SplittableRandom(seed), s, borderOnly, enclosed, exposed);
    }

    static int index(int x, int y, int z) {
        return (y << 8) | (z << 4) | x;
    }

    static List<Move> plan(Material[] grid, int height, int minY, SplittableRandom random, Config.Shuffle s) {
        return plan(grid, height, minY, random, s, false);
    }

    static List<Move> plan(Material[] grid, int height, int minY, SplittableRandom random, Config.Shuffle s, boolean borderOnly) {
        return plan(grid, height, minY, random, s, borderOnly, true, false);
    }

    static List<Move> plan(Material[] grid, int height, int minY, SplittableRandom random, Config.Shuffle s,
                           boolean borderOnly, boolean enclosed, boolean exposed) {
        List<Move> moves = new ArrayList<Move>();
        boolean[] visited = new boolean[grid.length];
        for (int i = 0; i < grid.length; i++) {
            if (visited[i] || !s.ores.contains(grid[i])) continue;
            String family = family(grid[i]);
            List<Integer> vein = new ArrayList<Integer>();
            List<int[]> outside = new ArrayList<int[]>();
            ArrayDeque<Integer> stack = new ArrayDeque<Integer>();
            stack.push(i);
            visited[i] = true;
            boolean movable = true;
            while (!stack.isEmpty()) {
                int c = stack.pop();
                vein.add(c);
                int x = c & 15, z = (c >> 4) & 15, y = c >> 8;
                if (y == 0 || y == height - 1) movable = false;
                for (int[] off : Sight.OFFSETS) {
                    int nx = x + off[0], ny = y + off[1], nz = z + off[2];
                    if (ny < 0 || ny >= height) continue;
                    if (nx < 0 || nx > 15 || nz < 0 || nz > 15) {
                        outside.add(new int[] {nx, ny + minY, nz});
                        continue;
                    }
                    int n = index(nx, ny, nz);
                    if (!visited[n] && s.ores.contains(grid[n]) && family(grid[n]).equals(family)) {
                        visited[n] = true;
                        stack.push(n);
                    }
                }
            }
            if (!movable || vein.size() > 64) continue;
            if (borderOnly && outside.isEmpty()) continue;
            Set<Integer> veinSet = new HashSet<Integer>(vein);
            int[] openSides = new int[1];
            Material fillerHere = surroundingFiller(grid, vein, veinSet, s, openSides);
            if (fillerHere == null) continue; // touches a build (or nothing but caves): leave it
            boolean isExposed = openSides[0] > 0;
            if (isExposed ? !exposed : !enclosed) continue;
            Move move = relocate(grid, vein, veinSet, fillerHere, height, minY, random, s, isExposed);
            // No free cave wall for it: better inside the rock than where the seed says.
            if (move == null && isExposed) move = relocate(grid, vein, veinSet, fillerHere, height, minY, random, s, false);
            if (move != null) move.exposed = isExposed; // old place touched a cave: player check and open neighbours
            if (move != null) {
                move.outside.addAll(outside);
                moves.add(move);
                // The vein now sits at its new place: do not pick it up again further on in this scan.
                for (Cell c : move.cells) {
                    if (s.ores.contains(c.to)) visited[index(c.x, c.y - minY, c.z)] = true;
                }
            }
        }
        return moves;
    }

    /**
     * The most common natural rock around the vein, or null when anything around it is neither natural rock nor a
     * natural opening (a build). Sides open to air, water or lava are counted in {@code openSides[0]}.
     */
    private static Material surroundingFiller(Material[] grid, List<Integer> vein, Set<Integer> veinSet, Config.Shuffle s,
                                              int[] openSides) {
        Map<Material, Integer> counts = new EnumMap<Material, Integer>(Material.class);
        for (int c : vein) {
            int x = c & 15, z = (c >> 4) & 15, y = c >> 8;
            for (int[] off : Sight.OFFSETS) {
                int nx = x + off[0], nz = z + off[2];
                if (nx < 0 || nx > 15 || nz < 0 || nz > 15) continue; // checked in the world when applying
                int n = index(nx, y + off[1], nz);
                if (veinSet.contains(n)) continue;
                Material m = grid[n];
                if (s.fillers.contains(m)) {
                    counts.merge(m, 1, Integer::sum);
                } else if (OPEN.contains(m)) {
                    openSides[0]++;
                } else if (!s.natural.contains(m) && !s.ores.contains(m)) {
                    return null;
                }
            }
        }
        Material best = null;
        int bestCount = 0;
        for (Map.Entry<Material, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                best = e.getKey();
                bestCount = e.getValue();
            }
        }
        return best;
    }

    private static Move relocate(Material[] grid, List<Integer> vein, Set<Integer> veinSet, Material fillerHere,
                                 int height, int minY, SplittableRandom random, Config.Shuffle s, boolean exposed) {
        int maxShift = s.maxYShift;
        int attempts = exposed ? MAX_EXPOSED_ATTEMPTS : MAX_ATTEMPTS;
        // An exposed vein must land on a cave/fluid wall: pick an open cell and put a block of the vein next to it.
        int[] anchors = exposed ? openCells(grid, vein, height, maxShift) : null;
        if (exposed && anchors.length == 0) return null;
        for (int attempt = 0; attempt < attempts; attempt++) {
            int dx, dy, dz;
            if (exposed) {
                int anchor = anchors[random.nextInt(anchors.length)];
                int[] side = Sight.OFFSETS[random.nextInt(Sight.OFFSETS.length)];
                int c = vein.get(random.nextInt(vein.size()));
                dx = (anchor & 15) + side[0] - (c & 15);
                dz = ((anchor >> 4) & 15) + side[2] - ((c >> 4) & 15);
                dy = (anchor >> 8) + side[1] - (c >> 8);
                if (dy < -maxShift || dy > maxShift) continue;
            } else {
                dx = random.nextInt(-14, 15);
                dz = random.nextInt(-14, 15);
                dy = random.nextInt(-maxShift, maxShift + 1);
            }
            if (dx * dx + dy * dy + dz * dz < MIN_DISTANCE_SQ) continue;
            List<Integer> targets = new ArrayList<Integer>(vein.size());
            Set<Integer> targetSet = new HashSet<Integer>();
            boolean ok = true;
            for (int c : vein) {
                int x = (c & 15) + dx, z = ((c >> 4) & 15) + dz, y = (c >> 8) + dy;
                if (x < 1 || x > 14 || z < 1 || z > 14 || y < 1 || y > height - 2) {
                    ok = false;
                    break;
                }
                int t = index(x, y, z);
                if (veinSet.contains(t) || !s.fillers.contains(grid[t])) {
                    ok = false;
                    break;
                }
                targets.add(t);
                targetSet.add(t);
            }
            if (!ok) continue;
            // The destination must be just as natural: enclosed in rock, or (exposed vein) on a cave/fluid wall.
            int open = 0;
            for (int t : targets) {
                int x = t & 15, z = (t >> 4) & 15, y = t >> 8;
                for (int[] off : Sight.OFFSETS) {
                    int n = index(x + off[0], y + off[1], z + off[2]);
                    if (targetSet.contains(n)) continue;
                    Material m = grid[n];
                    if (exposed && OPEN.contains(m)) {
                        open++;
                        continue;
                    }
                    if (veinSet.contains(n) || (!s.fillers.contains(m) && !s.natural.contains(m))) {
                        ok = false;
                        break;
                    }
                }
                if (!ok) break;
            }
            if (!ok || (exposed && open == 0)) continue;

            Move move = new Move();
            move.exposed = exposed;
            move.x = vein.get(0) & 15;
            move.y = (vein.get(0) >> 8) + minY;
            move.z = (vein.get(0) >> 4) & 15;
            for (int k = 0; k < vein.size(); k++) {
                int c = vein.get(k);
                int t = targets.get(k);
                Material ore = grid[c];
                Material targetFiller = grid[t];
                Material newOre = variantFor(ore, targetFiller);
                move.cells.add(new Cell(c & 15, (c >> 8) + minY, (c >> 4) & 15, ore, fillerHere));
                move.cells.add(new Cell(t & 15, (t >> 8) + minY, (t >> 4) & 15, targetFiller, newOre));
            }
            // Keep the local grid consistent for the next veins of this chunk.
            for (int k = 0; k < vein.size(); k++) {
                int c = vein.get(k);
                int t = targets.get(k);
                Material ore = grid[c];
                Material targetFiller = grid[t];
                grid[t] = variantFor(ore, targetFiller);
                grid[c] = fillerHere;
            }
            return move;
        }
        return null;
    }

    /** Open cells (air, water, lava) inside the chunk within the vein's height range plus the allowed shift. */
    private static int[] openCells(Material[] grid, List<Integer> vein, int height, int maxShift) {
        int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE;
        for (int c : vein) {
            lo = Math.min(lo, c >> 8);
            hi = Math.max(hi, c >> 8);
        }
        lo = Math.max(1, lo - maxShift - 1);
        hi = Math.min(height - 2, hi + maxShift + 1);
        int[] cells = new int[256 * (hi - lo + 1)];
        int n = 0;
        for (int y = lo; y <= hi; y++) {
            for (int z = 1; z <= 14; z++) {
                for (int x = 1; x <= 14; x++) {
                    int i = index(x, y, z);
                    if (OPEN.contains(grid[i])) cells[n++] = i;
                }
            }
        }
        return java.util.Arrays.copyOf(cells, n);
    }

    private static final Map<String, String> FAMILY_CACHE = new java.util.concurrent.ConcurrentHashMap<String, String>();

    static String family(Material m) {
        String name = m.name();
        String cached = FAMILY_CACHE.get(name);
        if (cached != null) return cached;
        String f = name.startsWith("DEEPSLATE_") ? name.substring(10) : name;
        FAMILY_CACHE.put(name, f);
        return f;
    }

    /** Deepslate variant inside deepslate/tuff, plain variant elsewhere; blocks without variants stay as they are. */
    static Material variantFor(Material ore, Material filler) {
        String fam = family(ore);
        boolean deep = filler == Material.DEEPSLATE || filler == Material.TUFF;
        Material wanted = Material.matchMaterial(deep ? "DEEPSLATE_" + fam : fam);
        return wanted != null ? wanted : ore;
    }

    static Set<Material> materials(List<String> names) {
        Set<Material> set = new HashSet<Material>();
        for (String raw : names) {
            for (String name : Config.expand(raw)) {
                Material m = Material.matchMaterial(name.toUpperCase(Locale.ROOT));
                if (m != null) set.add(m);
            }
        }
        return set;
    }
}
