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
import org.bukkit.event.block.BlockPlaceEvent;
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
    private static final long MUTE_MILLIS = 2_000L;
    /**
     * Natural openings an exposed vein may touch: air, fluids and the see-through natural blocks that grow in caves
     * (an ore behind them is visible, so it counts as exposed).
     */
    static final Set<Material> OPEN = openBlocks();

    private static Set<Material> openBlocks() {
        Set<Material> set = EnumSet.of(Material.AIR, Material.CAVE_AIR, Material.WATER, Material.LAVA);
        String[] names = {"SCULK_VEIN", "SCULK_SENSOR", "SCULK_SHRIEKER", "GLOW_LICHEN", "POINTED_DRIPSTONE", "MOSS_CARPET",
            "CAVE_VINES", "CAVE_VINES_PLANT", "HANGING_ROOTS", "AZALEA", "FLOWERING_AZALEA", "BIG_DRIPLEAF",
            "BIG_DRIPLEAF_STEM", "SMALL_DRIPLEAF", "SPORE_BLOSSOM", "SMALL_AMETHYST_BUD", "MEDIUM_AMETHYST_BUD",
            "LARGE_AMETHYST_BUD", "AMETHYST_CLUSTER", "SNOW", "POWDER_SNOW", "SHORT_GRASS", "TALL_GRASS", "FERN",
            "LARGE_FERN", "SEAGRASS", "TALL_SEAGRASS", "KELP", "KELP_PLANT", "BUBBLE_COLUMN", "VINE", "WEEPING_VINES",
            "WEEPING_VINES_PLANT", "TWISTING_VINES", "TWISTING_VINES_PLANT", "CRIMSON_ROOTS", "WARPED_ROOTS",
            "NETHER_SPROUTS", "CRIMSON_FUNGUS", "WARPED_FUNGUS", "FIRE", "SOUL_FIRE", "PALE_HANGING_MOSS"};
        for (String n : names) {
            Material m = Material.matchMaterial(n);
            if (m != null) set.add(m);
        }
        return set;
    }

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
    /** Veins that could be moved but found no spot that changes nothing visible (they stay where they were). */
    private final AtomicLong unplacedVeins = new AtomicLong();
    /**
     * Blocks just changed by a move, per world: packed position -> {expiry millis, block state id it was set to}.
     * The server would broadcast those changes to every player who has the chunk, telling a client which hidden
     * blocks became ores and which stopped being ores; {@link PacketHandler} drops them instead.
     */
    private final java.util.concurrent.ConcurrentHashMap<java.util.UUID, java.util.concurrent.ConcurrentHashMap<Long, long[]>> muted =
        new java.util.concurrent.ConcurrentHashMap<java.util.UUID, java.util.concurrent.ConcurrentHashMap<Long, long[]>>();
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
        this.key = new NamespacedKey(plugin, "ores_shuffled_3");
        this.placedKey = new NamespacedKey(plugin, "placed_ores");
        Scheduling.repeat(plugin, this::drain, 1L);
    }

    long getChunksDone() { return chunksDone.get(); }
    long getVeinsMoved() { return veinsMoved.get(); }
    long getExposedMoved() { return exposedMoved.get(); }
    long getUnplacedVeins() { return unplacedVeins.get(); }
    long getSeedVeinsMoved() { return seedVeinsMoved.get(); }
    long getSeedVeinsRemoved() { return seedVeinsRemoved.get(); }

    /** Ore blocks players placed (silk touch), per chunk: never moved, never a destination. */
    private static final int MAX_PLACED = 4096;
    private final NamespacedKey placedKey;
    private final AtomicLong seedVeinsMoved = new AtomicLong();
    private final AtomicLong seedVeinsRemoved = new AtomicLong();

    /**
     * True when this block update is the one a move made (same position, exact same block state, within 2 s) and
     * must not reach clients. Any other change there (someone breaking the block) goes through.
     */
    boolean isMuted(World world, int x, int y, int z, int stateId) {
        java.util.concurrent.ConcurrentHashMap<Long, long[]> map = muted.get(world.getUID());
        if (map == null || map.isEmpty()) return false;
        long[] value = map.get(BlockManager.pack(x, y, z));
        return value != null && value[0] >= System.currentTimeMillis() && value[1] == stateId;
    }

    private static int stateIdOf(Material m) {
        try {
            return io.github.retrooper.packetevents.util.SpigotConversionUtil.fromBukkitBlockData(m.createBlockData()).getGlobalId();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** The configuration was reloaded: the hidden block list used by the view may have changed. */
    void invalidateView() {
        hiddenMaterials = null;
    }

    private void mute(World world, int x, int y, int z, Material to) {
        int stateId = stateIdOf(to);
        if (stateId < 0) return;
        muted.computeIfAbsent(world.getUID(), k -> new java.util.concurrent.ConcurrentHashMap<Long, long[]>())
            .put(BlockManager.pack(x, y, z), new long[] {System.currentTimeMillis() + MUTE_MILLIS, stateId});
    }

    private void sweepMuted() {
        long now = System.currentTimeMillis();
        for (java.util.concurrent.ConcurrentHashMap<Long, long[]> map : muted.values()) {
            map.values().removeIf(v -> v[0] < now);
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

    /** A player placed an ore block: remember it so a build is never taken for a natural vein. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        Config.Shuffle s = plugin.getConfiguration().getShuffle();
        Block block = event.getBlockPlaced();
        if (!s.enabled || !s.isWorld(block.getWorld()) || !s.ores.contains(block.getType())) return;
        try {
            org.bukkit.persistence.PersistentDataContainer pdc = block.getChunk().getPersistentDataContainer();
            int[] old = pdc.get(placedKey, PersistentDataType.INTEGER_ARRAY);
            int cell = (block.getY() << 8) | ((block.getZ() & 15) << 4) | (block.getX() & 15);
            if (old != null) {
                for (int c : old) if (c == cell) return;
            }
            int keep = old == null ? 0 : Math.min(old.length, MAX_PLACED - 1);
            int[] cells = new int[keep + 1];
            if (keep > 0) System.arraycopy(old, old.length - keep, cells, 0, keep);
            cells[keep] = cell;
            pdc.set(placedKey, PersistentDataType.INTEGER_ARRAY, cells);
        } catch (Throwable t) {
            logError(t);
        }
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
            // Exposed veins: in every chunk (-1) or only where players spent little time (no one can have seen them).
            long inhabited = chunk.getInhabitedTime();
            boolean exposedAllowed = settings.exposedMaxInhabitedTicks < 0
                || (settings.exposedMaxInhabitedTicks > 0 && inhabited < settings.exposedMaxInhabitedTicks);
            int minY = world.getMinHeight();
            int maxY = world.getMaxHeight();
            int[] spots = plugin.getSeedSpots() != null ? plugin.getSeedSpots().get(world, cx, cz) : new int[0];
            int[] placed = chunk.getPersistentDataContainer().get(placedKey, PersistentDataType.INTEGER_ARRAY);
            boolean seedPass = false;
            if (mark != null && (mark == FULL || (mark == DONE && !exposedAllowed))) {
                // Already shuffled: only an ore sitting where the seed puts one (left there, or landed there by
                // chance in an earlier pass) needs moving.
                if (!oreOnSeedSpot(chunk, spots, placed, settings, minY, maxY)) {
                    done(world, cx, cz);
                    return;
                }
                seedPass = true;
            }
            // Inner veins already moved: only the veins on the chunk border are left.
            boolean borderOnly = !seedPass && mark != null && mark == BORDER_LEFT;
            // Enclosed veins are (re)done too: a vein that found no free spot the first time gets another chance.
            boolean enclosed = true;
            boolean exposed = exposedAllowed || seedPass;
            byte finalMark = seedPass ? mark : exposedAllowed ? FULL : DONE;
            ChunkSnapshot snap = chunk.getChunkSnapshot(false, false, false);
            View view = productionView(world);
            view.seedSpots(spots, minY, maxY - minY, seedPass);
            view.placed(placed, minY, maxY - minY);
            // Only a client that already has this chunk could compare it before/after the shuffle: when no player
            // is within view distance of it, any destination is fine (every vein gets moved).
            view.strict = anyPlayerHasChunk(world, cx, cz);
            // In a chunk players have stayed in, a vein touching sandstone, terracotta, obsidian... may be a build.
            view.allowSurface = inhabited < settings.surfaceMaxInhabitedTicks;
            boolean strictPlan = view.strict;
            boolean seedOnly = seedPass;
            long seed = secure.nextLong();
            worker.execute(() -> {
                List<Move> moves;
                try {
                    moves = analyse(snap, minY, maxY, seed, settings, borderOnly, enclosed, exposed, view);
                } catch (Throwable t) {
                    logError(t);
                    moves = null;
                }
                unplacedVeins.addAndGet(view.unplaced);
                List<Move> result = moves;
                Scheduling.runAtChunk(plugin, world, cx, cz, () -> apply(world, cx, cz, result, attempt, finalMark, strictPlan, seedOnly));
            });
        } catch (Throwable t) {
            logError(t);
            done(world, cx, cz);
        }
    }

    /** True when one of the shuffled ores sits on one of the chunk's seed spots. */
    private static boolean oreOnSeedSpot(Chunk chunk, int[] spots, int[] placed, Config.Shuffle s, int minY, int maxY) {
        Set<Integer> own = new HashSet<Integer>();
        if (placed != null) for (int c : placed) own.add(c);
        for (int cell : spots) {
            if (own.contains(cell)) continue; // a player put it there
            int y = SeedSpots.y(cell);
            if (y < minY || y >= maxY) continue;
            if (s.ores.contains(chunk.getBlock(SeedSpots.x(cell), y, SeedSpots.z(cell)).getType())) return true;
        }
        return false;
    }

    private boolean anyPlayerHasChunk(World world, int cx, int cz) {
        int range = plugin.getServer().getViewDistance() + 2;
        for (Player p : world.getPlayers()) {
            org.bukkit.Location l = p.getLocation();
            if (Math.abs((l.getBlockX() >> 4) - cx) <= range && Math.abs((l.getBlockZ() >> 4) - cz) <= range) return true;
        }
        return false;
    }

    /** The view rules of this server: same filler list, hidden blocks, replacements and option as ChunkManager. */
    private View productionView(World world) {
        Compatibility compat = plugin.getCompatibility();
        Config config = plugin.getConfiguration();
        Set<Material> hidden = hiddenMaterials;
        if (hidden == null || hiddenFor != compat) {
            Set<Material> set = java.util.EnumSet.noneOf(Material.class);
            for (Material m : Material.values()) {
                if (m.isBlock() && !m.isLegacy() && compat.isOre(m)) set.add(m);
            }
            hidden = set;
            hiddenMaterials = set;
            hiddenFor = compat;
        }
        Map<Material, Material> explicit = new EnumMap<Material, Material>(Material.class);
        for (Map.Entry<String, String> e : config.getHiddenReplacements().entrySet()) {
            Material from = Material.matchMaterial(e.getKey().toUpperCase(Locale.ROOT));
            Material to = Material.matchMaterial(e.getValue().toUpperCase(Locale.ROOT));
            if (from != null && to != null) explicit.put(from, to);
        }
        return new View(fillerMaterials, hidden, explicit, config.isSmartReplacement(), world.getEnvironment());
    }

    private volatile Set<Material> hiddenMaterials;
    private volatile Compatibility hiddenFor;
    private final Set<Material> fillerMaterials = materials(new ArrayList<String>(Compatibility.fillerNames()));

    private void done(World world, int cx, int cz) {
        queued.remove(world.getUID() + ":" + cx + ":" + cz);
        inFlight.decrementAndGet();
    }

    private void apply(World world, int cx, int cz, List<Move> moves, int attempt, byte finalMark, boolean strictPlan,
                       boolean seedPass) {
        long start = System.nanoTime();
        try {
            // A player arrived (teleport) between the copy and now: he may have the chunk already, so the plan must be
            // the strict one (nothing visible changes). Plan again later.
            if (!strictPlan && moves != null && !moves.isEmpty() && world.isChunkLoaded(cx, cz) && anyPlayerHasChunk(world, cx, cz)) {
                retries.add(new long[] {world.getUID().getMostSignificantBits(), world.getUID().getLeastSignificantBits(),
                    cx, cz, System.currentTimeMillis() + 1000L, attempt});
                done(world, cx, cz);
                return;
            }
            applyMoves(world, cx, cz, moves, attempt, finalMark, seedPass);
        } finally {
            mainNanos.addAndGet(System.nanoTime() - start);
        }
    }

    private void applyMoves(World world, int cx, int cz, List<Move> moves, int attempt, byte finalMark, boolean seedPass) {
        try {
            if (moves == null || !world.isChunkLoaded(cx, cz)) return;
            Chunk chunk = world.getChunkAt(cx, cz);
            Byte mark = chunk.getPersistentDataContainer().get(key, PersistentDataType.BYTE);
            // (A seed pass runs on a marked chunk and leaves its mark as it is.)
            if (!seedPass && mark != null && (mark == FULL || mark == finalMark)) return;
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
                // Someone may have dug next to the vein (or its new place) since the snapshot: it must still be
                // enclosed by natural blocks (or natural openings for a cave vein), or it would appear/vanish in
                // front of him.
                if (!stillNatural(world, bx, bz, move, shuffle)) continue;
                if (move.exposed && (playerNear(players, bx + move.x, move.y, bz + move.z)
                    || seenByAnyone(players, bx, bz, move))) {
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
                    mute(world, bx + c.x, c.y, bz + c.z, c.to);
                    if (shuffle.ores.contains(c.to)) {
                        // Clients keep seeing the rock that was there (the update is muted): later block updates
                        // for this ore must show that same rock.
                        int shown = stateIdOf(c.from);
                        if (shown > 0) plugin.getChunkManager().rememberShown(world, bx + c.x, c.y, bz + c.z, shown);
                    }
                    block.setType(c.to, false);
                    if (journal != null) journal.append(bx + c.x).append(' ').append(c.y).append(' ').append(bz + c.z).append(' ')
                        .append(c.from.name()).append(' ').append(c.to.name()).append('\n');
                }
                applied++;
                if (move.exposed) exposedMoved.incrementAndGet();
                if (move.seedSpot) {
                    if (move.removed) seedVeinsRemoved.incrementAndGet();
                    else seedVeinsMoved.incrementAndGet();
                }
            }
            // A vein on the border waits for the next chunk to be loaded: leave the chunk unmarked so it is done
            // again later; only its border veins are looked at then, so veins already moved stay where they went.
            if (seedPass) {
                // The mark stays; an ore still on a seed spot (seen by a player, waiting for a neighbour) is looked
                // at again the next time the chunk loads.
                if (waitingForNeighbours && attempt < MAX_RETRIES) {
                    retries.add(new long[] {world.getUID().getMostSignificantBits(), world.getUID().getLeastSignificantBits(),
                        cx, cz, System.currentTimeMillis() + RETRY_MILLIS, attempt + 1});
                }
            } else if (!waitingForNeighbours) {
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

    private static boolean stillNatural(World world, int bx, int bz, Move move, Config.Shuffle s) {
        Set<Long> own = new HashSet<Long>();
        for (Cell c : move.cells) own.add(BlockManager.pack(bx + c.x, c.y, bz + c.z));
        for (Cell c : move.cells) {
            for (int[] off : Sight.OFFSETS) {
                int lx = c.x + off[0], lz = c.z + off[2];
                if (lx < 0 || lx > 15 || lz < 0 || lz > 15) continue; // checked with move.outside
                int x = bx + lx, y = c.y + off[1], z = bz + lz;
                if (own.contains(BlockManager.pack(x, y, z))) continue;
                Material m = world.getBlockAt(x, y, z).getType();
                if (s.fillers.contains(m) || s.natural.contains(m) || s.ores.contains(m)) continue;
                if (move.exposed && OPEN.contains(m)) continue;
                return false;
            }
        }
        return true;
    }

    /** True when an online player currently has one of the vein's blocks revealed (he can see the ore). */
    private boolean seenByAnyone(List<Player> players, int bx, int bz, Move move) {
        BlockManager blocks = plugin.getBlockManager();
        for (Cell c : move.cells) {
            if (!plugin.getConfiguration().getShuffle().ores.contains(c.from)) continue; // old place only
            for (Player p : players) {
                if (blocks.isRevealed(p, bx + c.x, c.y, bz + c.z)) return true;
            }
        }
        return false;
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
        /** The vein sat on a seed spot. */
        boolean seedSpot;
        /** No free place for it: the vein was turned into the rock clients were shown (seed spots only). */
        boolean removed;
        /** One block of the vein's old place (local x/z, world y), for the player distance check. */
        int x, y, z;
        /** Neighbours in the next chunks (local coordinates, may be -1 or 16): checked in the world when applying. */
        final List<int[]> outside = new ArrayList<int[]>();
    }

    /** Reads a chunk snapshot into a local grid and plans the vein moves. Pure function of its inputs. */
    static List<Move> analyse(ChunkSnapshot snap, int minY, int maxY, long seed, Config.Shuffle s, boolean borderOnly,
                              boolean enclosed, boolean exposed, View view) {
        int height = maxY - minY;
        Material[] grid = new Material[16 * 16 * height];
        for (int y = 0; y < height; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    grid[index(x, y, z)] = snap.getBlockType(x, y + minY, z);
                }
            }
        }
        return plan(grid, height, minY, new SplittableRandom(seed), s, borderOnly, enclosed, exposed, view);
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
        return plan(grid, height, minY, random, s, borderOnly, enclosed, exposed, View.simple(s));
    }

    static List<Move> plan(Material[] grid, int height, int minY, SplittableRandom random, Config.Shuffle s,
                           boolean borderOnly, boolean enclosed, boolean exposed, View view) {
        view.start(grid, minY);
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
            if (view.touchesPlaced(vein)) continue; // placed by a player: a build
            boolean onSpot = view.touchesSeedSpot(vein);
            if (view.seedOnly && !onSpot) continue;
            Set<Integer> veinSet = new HashSet<Integer>(vein);
            int[] openSides = new int[1];
            if (surroundingFiller(grid, vein, veinSet, s, openSides, view.allowSurface) == null) continue; // a build: leave it
            boolean isExposed = openSides[0] > 0;
            if (isExposed ? !exposed : !enclosed) continue;
            Move move = relocate(grid, vein, veinSet, height, minY, random, s, isExposed, view);
            // No free cave wall for it: better inside the rock than where the seed says.
            if (move == null && isExposed) move = relocate(grid, vein, veinSet, height, minY, random, s, false, view);
            // A vein on a seed spot that fits nowhere else is better gone than where the seed says.
            if (move == null && onSpot) move = remove(grid, vein, minY, isExposed, view);
            if (move != null) move.exposed = isExposed; // old place touched a cave: player check and open neighbours
            if (move != null) move.seedSpot = onSpot;
            if (move == null) view.unplaced++;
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
     * The most common natural rock around the vein (stone when it only touches other natural blocks), or null when
     * anything around it is neither natural rock nor a natural opening (a build). Sides open to air, water or lava are counted in {@code openSides[0]}.
     */
    private static Material surroundingFiller(Material[] grid, List<Integer> vein, Set<Integer> veinSet, Config.Shuffle s,
                                              int[] openSides, boolean allowSurface) {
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
                } else if ((!s.natural.contains(m) && !s.ores.contains(m))
                    || (!allowSurface && s.naturalSurface.contains(m))) {
                    return null;
                }
            }
        }
        // Only natural blocks around but no plain rock (a pocket of bedrock, clay, gravel...): natural all the same.
        Material best = counts.isEmpty() ? Material.STONE : null;
        int bestCount = 0;
        for (Map.Entry<Material, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount) {
                best = e.getKey();
                bestCount = e.getValue();
            }
        }
        return best;
    }

    /** The vein becomes what clients were shown there, if that changes nothing they can see. */
    private static Move remove(Material[] grid, List<Integer> vein, int minY, boolean exposed, View view) {
        int n = vein.size();
        Material[] ores = new Material[n];
        Material[] shown = new Material[n];
        for (int k = 0; k < n; k++) {
            ores[k] = grid[vein.get(k)];
            shown[k] = view.seenBefore(vein.get(k));
        }
        for (int k = 0; k < n; k++) grid[vein.get(k)] = shown[k];
        if (!view.unchangedAround(grid, vein, java.util.Collections.<Integer>emptyList(), grid.length >> 8)) {
            for (int k = 0; k < n; k++) grid[vein.get(k)] = ores[k];
            return null;
        }
        Move move = new Move();
        move.exposed = exposed;
        move.removed = true;
        move.x = vein.get(0) & 15;
        move.y = (vein.get(0) >> 8) + minY;
        move.z = (vein.get(0) >> 4) & 15;
        for (int k = 0; k < n; k++) {
            int c = vein.get(k);
            move.cells.add(new Cell(c & 15, (c >> 8) + minY, (c >> 4) & 15, ores[k], shown[k]));
        }
        return move;
    }

    private static Move relocate(Material[] grid, List<Integer> vein, Set<Integer> veinSet,
                                 int height, int minY, SplittableRandom random, Config.Shuffle s, boolean exposed, View view) {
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
                if (veinSet.contains(t) || !s.fillers.contains(grid[t]) || view.wasOre(t, s)) {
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

            // Try it on the grid: the old place gets exactly the block clients were shown there (the ore's
            // disguise), the new place keeps showing its rock. A client that compares the chunk before and after
            // must see no difference anywhere around, so a move that would change what is shown is not taken.
            int n = vein.size();
            Material[] ores = new Material[n];
            Material[] rocks = new Material[n];
            Material[] shown = new Material[n];
            for (int k = 0; k < n; k++) {
                ores[k] = grid[vein.get(k)];
                rocks[k] = grid[targets.get(k)];
                shown[k] = view.seenBefore(vein.get(k));
            }
            for (int k = 0; k < n; k++) grid[targets.get(k)] = variantFor(ores[k], rocks[k]);
            for (int k = 0; k < n; k++) grid[vein.get(k)] = shown[k];
            if (!view.unchangedAround(grid, vein, targets, height)) {
                for (int k = 0; k < n; k++) grid[vein.get(k)] = ores[k];
                for (int k = 0; k < n; k++) grid[targets.get(k)] = rocks[k];
                continue;
            }

            Move move = new Move();
            move.exposed = exposed;
            move.x = vein.get(0) & 15;
            move.y = (vein.get(0) >> 8) + minY;
            move.z = (vein.get(0) >> 4) & 15;
            for (int k = 0; k < n; k++) {
                int c = vein.get(k);
                int t = targets.get(k);
                move.cells.add(new Cell(c & 15, (c >> 8) + minY, (c >> 4) & 15, ores[k], shown[k]));
                move.cells.add(new Cell(t & 15, (t >> 8) + minY, (t >> 4) & 15, rocks[k], grid[t]));
            }
            return move;
        }
        return null;
    }

    /**
     * What clients are shown, computed like {@link ChunkManager} disguises hidden blocks in chunk packets: a hidden
     * block shows its explicit replacement, else the first natural block next to it (below, above, -x, +x, -z, +z,
     * within its 16x16x16 section; a hidden block met earlier in the packet's scan counts as its own disguise),
     * else stone/deepslate/netherrack/end stone. Used to make sure a move changes nothing a client can see.
     */
    static final class View {
        private final Set<Material> fillers;
        private final Set<Material> hidden;
        private final Map<Material, Material> explicit;
        private final boolean smart;
        private final org.bukkit.World.Environment env;
        private Material[] before;
        private Material[] seenBefore;
        private int minY;
        /** Veins of the last plan that found no destination. */
        int unplaced;
        /** A client may already have this chunk: moves must not change anything it can see. */
        boolean strict = true;
        /** Nobody has stayed near this chunk: natural blocks players also build with count as natural. */
        boolean allowSurface = true;
        /** Grid cells where the world seed puts an ore (old chunks): never a destination, and an ore there moves. */
        private boolean[] seedCells;
        /** Only veins on a seed spot are planned (chunk already shuffled). */
        boolean seedOnly;

        void seedSpots(int[] spots, int minY, int height, boolean only) {
            seedOnly = only;
            if (spots == null || spots.length == 0) return;
            seedCells = new boolean[16 * 16 * height];
            for (int cell : spots) {
                int y = SeedSpots.y(cell) - minY;
                if (y >= 0 && y < height) seedCells[index(SeedSpots.x(cell), y, SeedSpots.z(cell))] = true;
            }
        }

        private boolean[] placedCells;

        void placed(int[] cells, int minY, int height) {
            if (cells == null || cells.length == 0) return;
            placedCells = new boolean[16 * 16 * height];
            for (int cell : cells) {
                int y = SeedSpots.y(cell) - minY;
                if (y >= 0 && y < height) placedCells[index(SeedSpots.x(cell), y, SeedSpots.z(cell))] = true;
            }
        }

        boolean touchesPlaced(List<Integer> vein) {
            if (placedCells == null) return false;
            for (int c : vein) if (c < placedCells.length && placedCells[c]) return true;
            return false;
        }

        boolean touchesSeedSpot(List<Integer> vein) {
            if (seedCells == null) return false;
            for (int c : vein) if (c < seedCells.length && seedCells[c]) return true;
            return false;
        }

        View(Set<Material> fillers, Set<Material> hidden, Map<Material, Material> explicit, boolean smart,
             org.bukkit.World.Environment env) {
            this.fillers = fillers;
            this.hidden = hidden;
            this.explicit = explicit;
            this.smart = smart;
            this.env = env;
        }

        /** Tests: the shuffled ores are the hidden blocks, no explicit replacements, overworld. */
        static View simple(Config.Shuffle s) {
            Set<Material> fillers = materials(new ArrayList<String>(Compatibility.fillerNames()));
            return new View(fillers, s.ores, java.util.Collections.<Material, Material>emptyMap(), true,
                org.bukkit.World.Environment.NORMAL);
        }

        void start(Material[] grid, int minY) {
            this.before = grid.clone();
            this.seenBefore = new Material[grid.length];
            this.minY = minY;
        }

        /** An ore was here when the plan started (its seed spot, on a first pass): never a destination. */
        boolean wasOre(int idx, Config.Shuffle s) {
            return (before != null && s.ores.contains(before[idx])) || (seedCells != null && idx < seedCells.length && seedCells[idx])
                || (placedCells != null && idx < placedCells.length && placedCells[idx]);
        }

        Material seenBefore(int idx) {
            Material m = seenBefore[idx];
            if (m == null) {
                m = seen(before, idx);
                seenBefore[idx] = m;
            }
            return m;
        }

        Material seen(Material[] g, int idx) {
            Material m = g[idx];
            return hidden.contains(m) ? disguise(g, idx, 0) : m;
        }

        private Material fallback(int worldY) {
            if (env == org.bukkit.World.Environment.NETHER) return Material.NETHERRACK;
            if (env == org.bukkit.World.Environment.THE_END) return Material.END_STONE;
            return worldY <= 0 ? Material.DEEPSLATE : Material.STONE;
        }

        private Material disguise(Material[] g, int idx, int depth) {
            Material self = g[idx];
            Material ex = explicit.get(self);
            if (ex != null) return ex;
            int x = idx & 15, z = (idx >> 4) & 15, worldY = (idx >> 8) + minY;
            Material fb = fallback(worldY);
            if (!smart) return fb;
            int ly = worldY & 15;
            Material r;
            if (ly > 0 && (r = neighbour(g, idx - 256, true, depth)) != null) return r;
            if (ly < 15 && idx + 256 < g.length && (r = neighbour(g, idx + 256, false, depth)) != null) return r;
            if (x > 0 && (r = neighbour(g, idx - 1, true, depth)) != null) return r;
            if (x < 15 && (r = neighbour(g, idx + 1, false, depth)) != null) return r;
            if (z > 0 && (r = neighbour(g, idx - 16, true, depth)) != null) return r;
            if (z < 15 && (r = neighbour(g, idx + 16, false, depth)) != null) return r;
            return fb;
        }

        private Material neighbour(Material[] g, int n, boolean earlier, int depth) {
            if (n < 0 || n >= g.length) return null;
            Material m = g[n];
            if (fillers.contains(m)) return m;
            if (earlier && depth < 16 && hidden.contains(m)) {
                Material d = disguise(g, n, depth + 1);
                if (fillers.contains(d)) return d;
            }
            return null;
        }

        /** True when every block within 2 of the moved cells still shows what it showed before any move. */
        boolean unchangedAround(Material[] grid, List<Integer> from, List<Integer> to, int height) {
            if (!strict) return true;
            Set<Integer> checked = new HashSet<Integer>();
            for (List<Integer> cells : java.util.Arrays.asList(from, to)) {
                for (int c : cells) {
                    int cx = c & 15, cz = (c >> 4) & 15, cy = c >> 8;
                    for (int dy = -2; dy <= 2; dy++) {
                        int y = cy + dy;
                        if (y < 0 || y >= height) continue;
                        for (int dz = -2; dz <= 2; dz++) {
                            int z = cz + dz;
                            if (z < 0 || z > 15) continue;
                            for (int dx = -2; dx <= 2; dx++) {
                                int x = cx + dx;
                                if (x < 0 || x > 15) continue;
                                int i = index(x, y, z);
                                if (!checked.add(i)) continue;
                                if (seen(grid, i) != seenBefore(i)) return false;
                            }
                        }
                    }
                }
            }
            return true;
        }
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
