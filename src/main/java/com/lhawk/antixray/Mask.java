package com.lhawk.antixray;

import com.github.retrooper.packetevents.protocol.world.chunk.BaseChunk;
import com.github.retrooper.packetevents.protocol.world.chunk.LightData;
import com.github.retrooper.packetevents.protocol.world.chunk.impl.v_1_18.Chunk_v1_18;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.DataPalette;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.PaletteType;
import com.github.retrooper.packetevents.protocol.world.chunk.palette.SingletonPalette;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * Per player: which parts of the chunks were sent covered (structure blocks, and the deep part of the world for
 * the anti-freecam mask) and sends them for real when the player gets close.
 */
final class Mask implements Listener {

    static final int NONE = Integer.MIN_VALUE;
    private static final int CHUNKS_PER_RUN = 4;
    /** Masked chunks sent again per run, for everyone together, after the mask is turned off. */
    private static final int FLUSH_PER_RUN = 32;
    /** Above this many blocks, sending the chunk again is cheaper than one block change for each. */
    private static final int BLOCKS_PER_REVEAL = 500;
    /** Height of the eyes above the feet: covering and revealing measure from the same point. */
    private static final double EYE = 1.62;

    /** Structure blocks of one chunk a player got as filler, with the boxes that reveal them. */
    private static final class Covered {
        final List<TerrainIndex.Area> areas;
        final List<long[]> positions;

        Covered(List<TerrainIndex.Area> areas, List<long[]> positions) {
            this.areas = areas;
            this.positions = positions;
        }
    }

    private static final class State {
        volatile UUID world;
        volatile double x, y, z;
        volatile boolean masked;
        double lastY;
        final Map<Long, Integer> depth = new ConcurrentHashMap<Long, Integer>();
        /** Chunks the client already has for real: covering them again would hide nothing. */
        final Set<Long> real = ConcurrentHashMap.newKeySet();
        final Map<Long, Covered> structures = new ConcurrentHashMap<Long, Covered>();

        void clear() {
            depth.clear();
            real.clear();
            structures.clear();
        }
    }

    private final AntiXray plugin;
    private final ChunkSender sender;
    private final Map<UUID, State> players = new ConcurrentHashMap<UUID, State>();
    private final AtomicLong revealed = new AtomicLong();
    private final AtomicLong covered = new AtomicLong();
    /** Set while the plugin is being disabled: from then on everything is sent as it is. */
    private volatile boolean off;
    /** Set after an error while covering: from then on nothing new is covered. */
    private volatile boolean failed;
    /** Masked chunks still to be sent for real, as {player id, chunk key}. Main thread only. */
    private final ArrayDeque<Object[]> flush = new ArrayDeque<Object[]>();

    Mask(AntiXray plugin) {
        this.plugin = plugin;
        this.sender = new ChunkSender(plugin);
    }

    void trackOnline() {
        for (Player player : plugin.getServer().getOnlinePlayers()) moved(player, player.getLocation());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        moved(event.getPlayer(), event.getPlayer().getLocation());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        // A teleport is not a fall: without this the next run would reveal far ahead of the new place.
        if (event.getTo() != null) moved(event.getPlayer(), event.getTo()).lastY = event.getTo().getY();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        State state = moved(event.getPlayer(), event.getRespawnLocation());
        // The client starts over and the server sends no unload packets for what it had.
        state.clear();
        state.lastY = event.getRespawnLocation().getY();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        players.remove(event.getPlayer().getUniqueId());
    }

    /** Remembers where the player is, for the network threads. */
    private State moved(Player player, Location to) {
        State state = players.computeIfAbsent(player.getUniqueId(), id -> new State());
        World world = to.getWorld() != null ? to.getWorld() : player.getWorld();
        if (!world.getUID().equals(state.world)) {
            state.clear();
            state.world = world.getUID();
            state.lastY = to.getY();
        }
        state.x = to.getX();
        state.y = to.getY();
        state.z = to.getZ();
        Freecam freecam = plugin.getFreecam();
        boolean bedrock = player.getUniqueId().getMostSignificantBits() == 0L;
        state.masked = sender.available() && freecam.isWorld(world) && (!bedrock || freecam.isBedrock())
            && !player.hasPermission(Freecam.BYPASS_PERMISSION);
        return state;
    }

    /** Highest masked Y of the chunk for this player, or {@link #NONE}. Called from the network threads. */
    int maskTop(Player player, World world, int chunkX, int chunkZ) {
        State state = players.get(player.getUniqueId());
        if (off || failed || state == null || !state.masked || !world.getUID().equals(state.world)
            || !plugin.getFreecam().isWorld(world)) {
            return NONE;
        }
        long key = ChunkManager.chunkKey(chunkX, chunkZ);
        if (state.real.contains(key)) return NONE;
        Integer ground = plugin.getTerrain().lowestGround(world, chunkX, chunkZ);
        if (ground == null) return NONE;
        int top = sectionTop(ground, plugin.getFreecam().getHideDepth());
        if (top < world.getMinHeight()) return NONE;
        if (mustReveal(state.x, state.y, state.z, chunkX, chunkZ, top, plugin.getFreecam().getRevealHeight(),
            plugin.getFreecam().getRevealChunks())) {
            state.real.add(key);
            return NONE;
        }
        return top;
    }

    /** Last block of the highest whole section that is at least {@code depth} blocks below the ground. */
    static int sectionTop(int ground, int depth) {
        return (((ground - depth + 1) >> 4) << 4) - 1;
    }

    static boolean mustReveal(double x, double y, double z, int chunkX, int chunkZ, int top, double height, int radius) {
        int distance = Math.max(Math.abs(((int) Math.floor(x) >> 4) - chunkX), Math.abs(((int) Math.floor(z) >> 4) - chunkZ));
        return distance <= radius && y - top < height;
    }

    /**
     * Covers the chunk: whole sections below {@code top} become rock, structure blocks the player is not close to
     * become filler. Runs after everything else has read the real blocks. Returns true when something changed.
     */
    boolean cover(Player player, World world, int chunkX, int chunkZ, BaseChunk[] sections, int top) {
        State state = players.get(player.getUniqueId());
        if (state == null || !world.getUID().equals(state.world)) return false;
        long key = ChunkManager.chunkKey(chunkX, chunkZ);
        if (off || failed) {
            // The chunk goes out as it is: nothing about it may stay marked as covered.
            state.depth.remove(key);
            state.structures.remove(key);
            return false;
        }
        boolean modified = false;
        int minSection = world.getMinHeight() >> 4;
        Compatibility compat = plugin.getCompatibility();

        if (top == NONE) {
            state.depth.remove(key);
        } else {
            // Recorded before the first section is swapped: whatever happens next, it is revealed later.
            state.depth.put(key, top);
            for (int s = 0; s < sections.length; s++) {
                int baseY = (minSection + s) << 4;
                if (baseY + 15 > top || !(sections[s] instanceof Chunk_v1_18)) continue;
                Chunk_v1_18 real = (Chunk_v1_18) sections[s];
                int rock = compat.getReplacementId(0, baseY + 8, world.getEnvironment());
                sections[s] = new Chunk_v1_18(compat.clientVersion(), 4096, 0,
                    new DataPalette(new SingletonPalette(rock), null, PaletteType.CHUNK), real.getBiomeData());
                modified = true;
            }
        }

        Integer ground = plugin.getTerrain().lowestGround(world, chunkX, chunkZ);
        // Four blocks under the lowest ground around: nothing there can be seen from the surface.
        int underground = ground == null ? Integer.MIN_VALUE : ground - 4;
        // Per column too: a ravine or a cave mouth shows what is far below the ground around it.
        short[] heights = plugin.getTerrain().columns(world, chunkX, chunkZ);
        List<TerrainIndex.Area> used = new ArrayList<TerrainIndex.Area>();
        List<List<Long>> positions = new ArrayList<List<Long>>();
        try {
            for (TerrainIndex.Area area : plugin.getTerrain().areas(world, chunkX, chunkZ)) {
                if (area.distance(state.x, state.y + EYE, state.z) <= area.rule.distance) continue;
                int fromY = Math.max(area.minY, world.getMinHeight());
                if (top != NONE) fromY = Math.max(fromY, top + 1);
                int toY = Math.min(area.maxY, world.getMaxHeight() - 1);
                if (area.rule.undergroundOnly) toY = Math.min(toY, underground);
                List<Long> found = new ArrayList<Long>();
                used.add(area);
                positions.add(found);
                for (int y = fromY; y <= toY; y++) {
                    int s = (y >> 4) - minSection;
                    if (s < 0 || s >= sections.length || sections[s] == null || sections[s].isEmpty()) continue;
                    for (int x = Math.max(area.minX, chunkX << 4); x <= Math.min(area.maxX, (chunkX << 4) + 15); x++) {
                        for (int z = Math.max(area.minZ, chunkZ << 4); z <= Math.min(area.maxZ, (chunkZ << 4) + 15); z++) {
                            if (area.rule.undergroundOnly && heights != null
                                && y > heights[(x & 15) * 16 + (z & 15)] - 4) {
                                continue;
                            }
                            int id = sections[s].getBlockId(x & 15, y & 15, z & 15);
                            if (!compat.matches(area.rule, id)
                                && !(area.rule.fillAir && y <= underground && compat.isAir(id))) {
                                continue;
                            }
                            sections[s].set(x & 15, y & 15, z & 15,
                                compat.fillerId(area.rule.water, y, world.getEnvironment()));
                            found.add(BlockManager.pack(x, y, z));
                        }
                    }
                }
                if (!found.isEmpty()) modified = true;
            }
        } finally {
            // Recorded even after an error halfway: what was replaced has to be shown again later.
            record(state, key, used, positions);
        }
        return modified;
    }

    private void record(State state, long key, List<TerrainIndex.Area> areas, List<List<Long>> positions) {
        List<TerrainIndex.Area> used = new ArrayList<TerrainIndex.Area>();
        List<long[]> packed = new ArrayList<long[]>();
        for (int i = 0; i < areas.size(); i++) {
            List<Long> found = positions.get(i);
            if (found.isEmpty()) continue;
            long[] blocks = new long[found.size()];
            for (int j = 0; j < blocks.length; j++) blocks[j] = found.get(j);
            used.add(areas.get(i));
            packed.add(blocks);
        }
        if (used.isEmpty()) {
            state.structures.remove(key);
        } else {
            state.structures.put(key, new Covered(used, packed));
            covered.incrementAndGet();
        }
    }

    /** Zeroes the light of the covered sections, which would otherwise draw the caves in them. */
    static boolean blankLight(LightData light, int top, int minSection) {
        if (light == null) return false;
        boolean block = blank(light.getBlockLightMask(), light.getBlockLightArray(), top, minSection);
        boolean sky = blank(light.getSkyLightMask(), light.getSkyLightArray(), top, minSection);
        return block || sky;
    }

    /** Light arrays follow the set bits of the mask; bit 0 is the section below the world. */
    static boolean blank(BitSet mask, byte[][] arrays, int top, int minSection) {
        if (mask == null || arrays == null) return false;
        boolean changed = false;
        int index = 0;
        for (int bit = mask.nextSetBit(0); bit >= 0 && index < arrays.length; bit = mask.nextSetBit(bit + 1), index++) {
            if (((minSection - 1 + bit) << 4) + 15 > top) break;
            arrays[index] = new byte[2048];
            changed = true;
        }
        return changed;
    }

    /** Highest Y this player has as rock in the chunk, or {@link #NONE}. */
    int maskedTop(Player player, int chunkX, int chunkZ) {
        State state = players.get(player.getUniqueId());
        if (state == null || state.depth.isEmpty() || !player.getWorld().getUID().equals(state.world)) return NONE;
        Integer top = state.depth.get(ChunkManager.chunkKey(chunkX, chunkZ));
        return top == null ? NONE : top;
    }

    /** True when this block is inside the deep part the player got as rock: nothing about it may be sent. */
    boolean isMasked(Player player, int x, int y, int z) {
        int top = maskedTop(player, x >> 4, z >> 4);
        return top != NONE && y <= top;
    }

    void forget(Player player, int chunkX, int chunkZ) {
        State state = players.get(player.getUniqueId());
        if (state == null) return;
        long key = ChunkManager.chunkKey(chunkX, chunkZ);
        state.depth.remove(key);
        state.real.remove(key);
        state.structures.remove(key);
    }

    /** Every few ticks on the main thread: follows the players and reveals what they reached. */
    void tick() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (!plugin.getConfiguration().isWorldProtected(player.getWorld())) continue;
            State state = moved(player, player.getLocation());
            double fall = Math.max(0, state.lastY - state.y) / 2.0;
            state.lastY = state.y;
            revealStructures(player, state);
            revealDepth(player, state, fall);
        }
        flushMasked();
    }

    /** Sends a few of the chunks still masked after the mask was turned off. */
    private void flushMasked() {
        for (int i = 0; i < FLUSH_PER_RUN && !flush.isEmpty(); i++) {
            Object[] entry = flush.poll();
            Player player = plugin.getServer().getPlayer((UUID) entry[0]);
            if (player == null) continue;
            State state = players.get(player.getUniqueId());
            long key = (Long) entry[1];
            if (state == null || !player.getWorld().getUID().equals(state.world) || state.depth.remove(key) == null) {
                continue;
            }
            sender.send(player, player.getWorld(), (int) (key >> 32), (int) key);
        }
    }

    /** Queues every masked chunk to be sent for real, the nearest first. */
    void queueMasked() {
        flush.clear();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            State state = players.get(player.getUniqueId());
            if (state == null) continue;
            List<Long> keys = new ArrayList<Long>(state.depth.keySet());
            sortByDistance(keys, state);
            for (Long key : keys) flush.add(new Object[] {player.getUniqueId(), key});
        }
    }

    private static void sortByDistance(List<Long> keys, State state) {
        int ownX = (int) Math.floor(state.x) >> 4;
        int ownZ = (int) Math.floor(state.z) >> 4;
        keys.sort(Comparator.comparingInt(key ->
            Math.max(Math.abs((int) (key >> 32) - ownX), Math.abs((int) key.longValue() - ownZ))));
    }

    private void revealStructures(Player player, State state) {
        if (state.structures.isEmpty()) return;
        double eyeY = state.y + EYE;
        World world = player.getWorld();
        Iterator<Map.Entry<Long, Covered>> it = state.structures.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, Covered> entry = it.next();
            long key = entry.getKey();
            Covered covered = entry.getValue();
            for (int i = covered.areas.size() - 1; i >= 0; i--) {
                TerrainIndex.Area area = covered.areas.get(i);
                if (area.distance(state.x, eyeY, state.z) > area.rule.distance) continue;
                if (covered.positions.get(i).length > BLOCKS_PER_REVEAL) {
                    // Covering runs again for the whole chunk and leaves out what is now close.
                    state.structures.remove(key, covered);
                    sender.send(player, world, (int) (key >> 32), (int) key);
                    break;
                }
                List<BlockState> blocks = new ArrayList<BlockState>();
                for (long pos : covered.positions.get(i)) {
                    int x = BlockManager.unpackX(pos);
                    int z = BlockManager.unpackZ(pos);
                    if (world.isChunkLoaded(x >> 4, z >> 4)) {
                        blocks.add(world.getBlockAt(x, BlockManager.unpackY(pos), z).getState());
                    }
                }
                covered.areas.remove(i);
                covered.positions.remove(i);
                if (!blocks.isEmpty()) player.sendBlockChanges(blocks);
            }
            // Only if a network thread has not covered the chunk again meanwhile.
            if (covered.areas.isEmpty()) state.structures.remove(key, covered);
        }
    }

    private void revealDepth(Player player, State state, double fall) {
        if (state.depth.isEmpty()) return;
        Freecam freecam = plugin.getFreecam();
        // A player falling into a hole needs the deep part earlier: about twelve ticks of fall ahead. Falling over
        // solid ground (from a tower or with an elytra) reveals nothing early.
        Integer ground = plugin.getTerrain().lowestGround(player.getWorld(), (int) Math.floor(state.x) >> 4,
            (int) Math.floor(state.z) >> 4);
        boolean below = ground == null || state.y < ground + 4;
        double height = freecam.getRevealHeight() + (below ? 12 * fall : 0);
        List<Long> due = new ArrayList<Long>();
        for (Map.Entry<Long, Integer> entry : state.depth.entrySet()) {
            long key = entry.getKey();
            if (mustReveal(state.x, state.y, state.z, (int) (key >> 32), (int) key, entry.getValue(), height,
                freecam.getRevealChunks())) {
                due.add(key);
            }
        }
        if (due.isEmpty()) return;
        sortByDistance(due, state);
        int budget = fall > 0.5 ? 9 : CHUNKS_PER_RUN;
        for (int i = 0; i < Math.min(budget, due.size()); i++) {
            reveal(player, state, due.get(i));
        }
    }

    private void reveal(Player player, State state, long key) {
        state.depth.remove(key);
        state.real.add(key);
        revealed.incrementAndGet();
        sender.send(player, player.getWorld(), (int) (key >> 32), (int) key);
    }

    /** An error while covering: stop covering, so packets keep going out with the ores disguised. */
    void fail(Throwable t) {
        if (failed) return;
        failed = true;
        plugin.getLogger().log(Level.WARNING, "Could not cover a chunk; structure hiding and the freecam mask are now off", t);
    }

    boolean hasMasked(Player player) {
        State state = players.get(player.getUniqueId());
        return state != null && !state.depth.isEmpty();
    }

    /** Sends one chunk again to everyone who has it (something in it has to be covered now). */
    void resend(World world, int chunkX, int chunkZ) {
        for (Player player : world.getPlayers()) sender.send(player, world, chunkX, chunkZ);
    }

    /**
     * The plugin is being disabled. Nothing is sent: the packet filter is about to be removed, so whatever went
     * out now could reach the client raw. What is covered is far from the player, and the next start sends the
     * chunks around players again. To remove the plugin for good, turn the mask off first.
     */
    void shutdown() {
        off = true;
        flush.clear();
        for (State state : players.values()) state.clear();
    }

    long coveredChunks() {
        return covered.get();
    }

    /** Lets chunks that will be resent be masked again after the settings changed. */
    void forgetRevealed() {
        flush.clear();
        for (State state : players.values()) state.real.clear();
        trackOnline();
    }

    int maskedChunks() {
        int total = 0;
        for (State state : players.values()) total += state.depth.size();
        return total;
    }

    long revealedChunks() {
        return revealed.get();
    }
}
