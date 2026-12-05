package com.lhawk.antixray;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

public class BlockManager implements Listener {

    private static final long CHECK_INTERVAL_MS = 250;
    private static final int HIDE_MARGIN = 16;
    private static final int MAX_PENDING = 8192;

    private final AntiXray plugin;
    private final Map<UUID, PlayerData> players = new ConcurrentHashMap<UUID, PlayerData>();
    private volatile boolean errorLogged;
    private final java.util.concurrent.atomic.AtomicLong sightNanos = new java.util.concurrent.atomic.AtomicLong();
    private final long startedAt = System.nanoTime();

    public BlockManager(AntiXray plugin) {
        this.plugin = plugin;
    }

    public static long pack(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) (y + 2048) & 0xFFFL) << 26) | ((long) z & 0x3FFFFFFL);
    }

    static int unpackX(long pos) { return (int) (pos >> 38); }
    static int unpackY(long pos) { return (int) ((pos >> 26) & 0xFFFL) - 2048; }
    static int unpackZ(long pos) { return (int) (pos << 38 >> 38); }

    private PlayerData getData(UUID uuid) {
        PlayerData data = players.get(uuid);
        if (data == null) {
            data = new PlayerData();
            PlayerData existing = players.putIfAbsent(uuid, data);
            if (existing != null) data = existing;
        }
        return data;
    }

    /**
     * Data of the player for the world they are in now. Chunks of a new world can arrive before the world change
     * event, so the data is reset here, when the world differs, instead of in that event.
     */
    private PlayerData dataFor(Player player) {
        PlayerData data = getData(player.getUniqueId());
        UUID world = player.getWorld().getUID();
        if (!world.equals(data.worldId)) {
            synchronized (data) {
                if (!world.equals(data.worldId)) {
                    data.chunks.clear();
                    data.worldId = world;
                    data.version.incrementAndGet();
                }
            }
        }
        return data;
    }

    public boolean isRevealed(Player player, int x, int y, int z) {
        if (player == null) return false;
        PlayerData data = players.get(player.getUniqueId());
        if (data == null) return false;
        if (data.worldId != null && !data.worldId.equals(player.getWorld().getUID())) return false;
        ChunkOres chunk = data.chunks.get(ChunkManager.chunkKey(x >> 4, z >> 4));
        return chunk != null && chunk.revealed.contains(pack(x, y, z));
    }

    public void markRevealed(UUID uuid, int x, int y, int z) {
        PlayerData data = getData(uuid);
        long key = ChunkManager.chunkKey(x >> 4, z >> 4);
        ChunkOres chunk = data.chunks.computeIfAbsent(key, k -> new ChunkOres());
        chunk.revealed.add(pack(x, y, z));
    }

    public void unmarkRevealed(UUID uuid, int x, int y, int z) {
        PlayerData data = players.get(uuid);
        if (data == null) return;
        ChunkOres chunk = data.chunks.get(ChunkManager.chunkKey(x >> 4, z >> 4));
        if (chunk != null) {
            chunk.revealed.remove(pack(x, y, z));
        }
    }

    public void setHiddenOres(Player player, int chunkX, int chunkZ, List<Long> positions, List<Long> far) {
        long key = ChunkManager.chunkKey(chunkX, chunkZ);
        if (positions == null || positions.isEmpty()) {
            dataFor(player).chunks.remove(key);
            return;
        }
        PlayerData data = dataFor(player);
        ChunkOres chunk = new ChunkOres();
        chunk.hidden.addAll(positions);
        if (far != null) chunk.far.addAll(far);
        data.chunks.put(key, chunk);
        data.version.incrementAndGet();
    }

    public void addHiddenOre(Player player, int x, int y, int z, boolean far) {
        PlayerData data = dataFor(player);
        long key = ChunkManager.chunkKey(x >> 4, z >> 4);
        long pos = pack(x, y, z);
        ChunkOres chunk = data.chunks.computeIfAbsent(key, k -> new ChunkOres());
        if (far) chunk.far.add(pos);
        if (chunk.hidden.add(pos)) {
            data.version.incrementAndGet();
        }
    }

    public void forgetChunk(Player player, int chunkX, int chunkZ) {
        PlayerData data = players.get(player.getUniqueId());
        if (data != null) {
            data.chunks.remove(ChunkManager.chunkKey(chunkX, chunkZ));
        }
    }

    public void clearPlayerCache(UUID uuid) {
        players.remove(uuid);
    }

    public int getCachedPlayerCount() {
        return players.size();
    }

    public void revealAround(Player miner, Block center) {
        Sight sight = new Sight(center.getWorld(), plugin.getCompatibility());
        sight.setAir(center);
        for (int[] off : Sight.OFFSETS) {
            Block adj = center.getRelative(off[0], off[1], off[2]);
            if (plugin.getCompatibility().isOre(adj.getType())) {
                revealToPlayer(miner, adj);
                revealToViewers(adj, sight);
            }
        }
    }

    private void revealToViewers(Block block, Sight sight) {
        Config config = plugin.getConfiguration();
        boolean far = plugin.getCompatibility().isLongRange(block.getType());
        int distance = far ? config.getLongRangeDistance() : config.getProximityDistance();
        double range = distance + HIDE_MARGIN;
        Location loc = block.getLocation();
        for (Entity entity : block.getWorld().getNearbyEntities(loc, range, range, range)) {
            if (!(entity instanceof Player)) continue;
            Player player = (Player) entity;
            double distanceSq = player.getLocation().distanceSquared(loc);
            if (distanceSq > range * range) continue;
            if (distance <= 0) {
                revealToPlayer(player, block);
                continue;
            }
            addHiddenOre(player, block.getX(), block.getY(), block.getZ(), far);
            Location eye = player.getEyeLocation();
            if (plugin.getConfiguration().isDebug()) {
                debug("revealToViewers " + block.getType() + " " + block.getLocation().toVector() + " to " + player.getName()
                    + " eye=" + eye.toVector() + " visibility=" + sight.visibility(eye.getX(), eye.getY(), eye.getZ(), block.getX(), block.getY(), block.getZ()));
            }
            if (distanceSq <= distance * distance
                && sight.visibility(eye.getX(), eye.getY(), eye.getZ(), block.getX(), block.getY(), block.getZ()) == Sight.VISIBLE) {
                revealToPlayer(player, block);
            }
        }
    }

    /** Returns false when this run skipped the long-range blocks (so another run is still owed). */
    private boolean updateVisibility(Player player, Location loc, PlayerData data) {
        int distance = plugin.getConfiguration().getProximityDistance();
        int farDistance = plugin.getConfiguration().getLongRangeDistance();
        World world = loc.getWorld();
        if (distance <= 0 || world == null) return true;

        Sight sight = new Sight(world, plugin.getCompatibility());
        double eyeX = loc.getX();
        double eyeY = loc.getY() + player.getEyeHeight();
        double eyeZ = loc.getZ();
        int px = loc.getBlockX();
        int py = loc.getBlockY();
        int pz = loc.getBlockZ();
        int range = farDistance;
        int showSq = distance * distance;
        int farSq = farDistance * farDistance;
        // Far (long-range) blocks are checked every other run: they are few, but their rays are long.
        boolean checkFar = farDistance <= distance || (++data.sightRuns & 1) == 0;

        for (int cx = (px - range) >> 4; cx <= (px + range) >> 4; cx++) {
            for (int cz = (pz - range) >> 4; cz <= (pz + range) >> 4; cz++) {
                long key = ChunkManager.chunkKey(cx, cz);
                ChunkOres chunk = data.chunks.get(key);
                if (chunk == null || chunk.hidden.isEmpty() || !world.isChunkLoaded(cx, cz)) continue;

                for (Long posObj : chunk.hidden) {
                    long pos = posObj;
                    int x = unpackX(pos);
                    int y = unpackY(pos);
                    int z = unpackZ(pos);
                    int dx = x - px;
                    int dy = y - py;
                    int dz = z - pz;
                    // Already shown: the player has seen it, re-checking the line of sight every step only costs CPU.
                    if (chunk.revealed.contains(pos)) continue;
                    int distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > showSq && (!checkFar || distSq > farSq || !chunk.far.contains(pos))) continue;

                    Block block = world.getBlockAt(x, y, z);
                    if (!plugin.getCompatibility().isOre(block.getType())) {
                        chunk.hidden.remove(pos);
                        chunk.far.remove(pos);
                        continue;
                    }
                    int visibility = sight.visibility(eyeX, eyeY, eyeZ, x, y, z);
                    if (visibility == Sight.VISIBLE) {
                        revealToPlayer(player, block);
                    } else if (visibility == Sight.ENCLOSED) {
                        chunk.hidden.remove(pos);
                        chunk.far.remove(pos);
                    }
                }
                if (chunk.hidden.isEmpty()) {
                    data.chunks.remove(key, chunk);
                }
            }
        }
        return checkFar;
    }

    private void revealToPlayer(Player player, Block block) {
        if (isRevealed(player, block.getX(), block.getY(), block.getZ())) return;
        dataFor(player);
        markRevealed(player.getUniqueId(), block.getX(), block.getY(), block.getZ());
        sendBlockUpdate(player, block);
    }

    private void hideFromPlayer(Player player, Block block) {
        unmarkRevealed(player.getUniqueId(), block.getX(), block.getY(), block.getZ());
        sendReplacementBlock(player, block);
    }

    private void sendBlockUpdate(Player player, Block block) {
        boolean sent = false;
        try {
            player.sendBlockChange(block.getLocation(), block.getBlockData());
            sent = true;
        } catch (Throwable ignored) {
        }
        if (!sent) {
            try {
                player.sendBlockChange(block.getLocation(), block.getType(), block.getData());
            } catch (Throwable ignored) {
            }
        }
        // The chunk packet had the block entity removed (chests, spawners): send its data now that it is visible.
        try {
            BlockState state = block.getState();
            if (state instanceof TileState) {
                player.sendBlockUpdate(block.getLocation(), (TileState) state);
            }
        } catch (Throwable ignored) {
        }
    }

    private void sendReplacementBlock(Player player, Block block) {
        int replacement;
        try {
            replacement = Disguise.of(plugin, block);
        } catch (Throwable t) {
            replacement = plugin.getCompatibility().getReplacementId(block.getType(), block.getY(), block.getWorld().getEnvironment());
        }
        WrapperPlayServerBlockChange packet = new WrapperPlayServerBlockChange(
            new Vector3i(block.getX(), block.getY(), block.getZ()),
            replacement
        );
        PacketEvents.getAPI().getPlayerManager().sendPacket(player, packet);
    }

    /**
     * A block update for a hidden ore was held back: send the same disguise the chunk packet used (computed here,
     * on the block's thread), unless the block is no longer an ore (a newer update follows) or was revealed meanwhile.
     */
    public void sendDisguiseLater(Player player, int x, int y, int z) {
        World world = player.getWorld();
        Scheduling.runAtChunk(plugin, world, x >> 4, z >> 4, () -> {
            try {
                if (!player.isOnline() || player.getWorld() != world || !world.isChunkLoaded(x >> 4, z >> 4)) return;
                Block block = world.getBlockAt(x, y, z);
                if (!plugin.getCompatibility().isOre(block.getType()) || isRevealed(player, x, y, z)) return;
                WrapperPlayServerBlockChange packet = new WrapperPlayServerBlockChange(new Vector3i(x, y, z), Disguise.of(plugin, block));
                PacketEvents.getAPI().getPlayerManager().sendPacketSilently(player, packet);
            } catch (Throwable ignored) {
            }
        });
    }

    private boolean isEnclosed(Block block) {
        for (int[] off : Sight.OFFSETS) {
            if (!plugin.getCompatibility().isOccluding(block.getRelative(off[0], off[1], off[2]).getType())) {
                return false;
            }
        }
        return true;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (event.getTo() == null) return;
        check(event.getPlayer(), event.getTo(), false);
    }

    /**
     * Runs every few ticks for each player, so blocks are revealed as soon as they come into sight even when
     * the player stands still (after joining, teleporting or receiving new chunks), not only when they walk.
     */
    void tick(Player player) {
        PlayerData data = players.get(player.getUniqueId());
        if (data == null) return;
        if (!data.pending.isEmpty()) drainExposures(player, data);
        if (data.chunks.isEmpty()) return;
        // Covers teleports (/home, /warp...) and new chunks: check() returns at once when nothing changed.
        check(player, player.getLocation(), true);
    }

    /**
     * Any block the server sends as open (air, water, a slab...) may expose a hidden block next to it, whatever
     * changed it: /setblock, WorldEdit, lit TNT, fluids, other plugins. Called from the packet thread; the
     * neighbours are looked at on the next tick. Positions are de-duplicated, so redstone spam costs nothing.
     */
    public void queueExposure(Player player, int x, int y, int z) {
        PlayerData data = players.get(player.getUniqueId());
        if (data == null || data.pending.size() >= MAX_PENDING) return;
        data.pending.add(pack(x, y, z));
    }

    private void drainExposures(Player player, PlayerData data) {
        if (plugin.getConfiguration().getProximityDistance() <= 0) {
            data.pending.clear();
            return;
        }
        World world = player.getWorld();
        Compatibility compat = plugin.getCompatibility();
        boolean any = false;
        java.util.Iterator<Long> it = data.pending.iterator();
        while (it.hasNext()) {
            long pos = it.next();
            it.remove();
            int x = unpackX(pos);
            int y = unpackY(pos);
            int z = unpackZ(pos);
            for (int[] off : Sight.OFFSETS) {
                int nx = x + off[0];
                int ny = y + off[1];
                int nz = z + off[2];
                if (!world.isChunkLoaded(nx >> 4, nz >> 4)) continue;
                Material type = world.getBlockAt(nx, ny, nz).getType();
                if (!compat.isOre(type) || isRevealed(player, nx, ny, nz)) continue;
                addHiddenOre(player, nx, ny, nz, compat.isLongRange(type));
                any = true;
            }
        }
        // Even an ore already tracked may have just come into sight (a wall in front of it was removed).
        if (any || !data.chunks.isEmpty()) data.lastCheckVersion = -1;
    }

    private void check(Player player, Location to, boolean force) {
        PlayerData data = players.get(player.getUniqueId());
        if (data == null || data.chunks.isEmpty()) return;

        long now = System.currentTimeMillis();
        if (!force && now - data.lastProximityCheck < CHECK_INTERVAL_MS) return;
        int version = data.version.get();
        if (version == data.lastCheckVersion && to.getWorld() == data.lastCheckWorld
            && Math.abs(to.getX() - data.lastCheckX) < 0.3 && Math.abs(to.getY() - data.lastCheckY) < 0.3
            && Math.abs(to.getZ() - data.lastCheckZ) < 0.3) {
            return;
        }
        data.lastProximityCheck = now;
        data.lastCheckVersion = version;
        data.lastCheckWorld = to.getWorld();
        data.lastCheckX = to.getX();
        data.lastCheckY = to.getY();
        data.lastCheckZ = to.getZ();

        long start = System.nanoTime();
        try {
            if (!updateVisibility(player, to, data)) {
                // Long-range blocks were skipped this time: make the next tick run again even if nothing moves.
                data.lastCheckVersion = -1;
            }
        } catch (Throwable t) {
            if (!errorLogged) {
                errorLogged = true;
                plugin.getLogger().log(Level.WARNING, "Could not update hidden blocks for " + player.getName(), t);
            }
        } finally {
            sightNanos.addAndGet(System.nanoTime() - start);
        }
    }

    /** Line of sight work on the main/region threads, in milliseconds per second since the plugin started. */
    public double getSightMillisPerSecond() {
        double seconds = (System.nanoTime() - startedAt) / 1_000_000_000.0;
        return seconds <= 0 ? 0 : sightNanos.get() / 1_000_000.0 / seconds;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        if (!plugin.getConfiguration().isWorldProtected(block.getWorld())) return;
        revealAround(event.getPlayer(), block);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Block placed = event.getBlock();
        if (!plugin.getConfiguration().isWorldProtected(placed.getWorld())) return;
        Player player = event.getPlayer();

        if (plugin.getCompatibility().isOre(placed.getType())) {
            revealToPlayer(player, placed);
            revealToViewers(placed, new Sight(placed.getWorld(), plugin.getCompatibility()));
            return;
        }

        if (!plugin.getCompatibility().isOccluding(placed.getType())) return;
        for (int[] off : Sight.OFFSETS) {
            Block adj = placed.getRelative(off[0], off[1], off[2]);
            if (plugin.getCompatibility().isOre(adj.getType()) && isEnclosed(adj)) {
                hideFromPlayer(player, adj);
            }
        }
    }

    /** Falling sand/gravel leaving, endermen taking blocks, ravagers, silverfish... */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) {
        Material to;
        try {
            to = event.getBlockData().getMaterial();
        } catch (Throwable t) {
            to = event.getTo();
        }
        if (!plugin.getCompatibility().isOccluding(to)) {
            revealNeighbors(Collections.singletonList(event.getBlock()), true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        revealNeighbors(Collections.singletonList(event.getBlock()), true);
    }

    /** Ice melting, snow fading, coral dying, frosted ice... */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent event) {
        if (!plugin.getCompatibility().isOccluding(event.getNewState().getType())) {
            revealNeighbors(Collections.singletonList(event.getBlock()), true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        revealNeighbors(event.blockList(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        revealNeighbors(event.blockList(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        revealNeighbors(event.getBlocks(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        revealNeighbors(event.getBlocks(), false);
    }

    private void debug(String message) {
        if (plugin.getConfiguration().isDebug()) plugin.getLogger().info("[debug] " + message);
    }

    private void revealNeighbors(List<Block> blocks, boolean removed) {
        if (blocks.isEmpty()) return;
        if (plugin.getConfiguration().isDebug()) {
            debug("revealNeighbors " + blocks.size() + " first=" + blocks.get(0).getLocation().toVector() + " removed=" + removed);
        }
        World world = blocks.get(0).getWorld();
        if (!plugin.getConfiguration().isWorldProtected(world)) return;

        Sight sight = new Sight(world, plugin.getCompatibility());
        if (removed) {
            for (Block b : blocks) {
                sight.setAir(b);
            }
        }
        Set<Block> checked = new HashSet<Block>();
        for (Block b : blocks) {
            for (int[] off : Sight.OFFSETS) {
                Block adj = b.getRelative(off[0], off[1], off[2]);
                if (checked.add(adj) && plugin.getCompatibility().isOre(adj.getType())) {
                    revealToViewers(adj, sight);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        plugin.ensurePacketListener();
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        clearPlayerCache(event.getPlayer().getUniqueId());
    }

    private static class ChunkOres {
        final Set<Long> hidden = ConcurrentHashMap.newKeySet();
        final Set<Long> far = ConcurrentHashMap.newKeySet();
        final Set<Long> revealed = ConcurrentHashMap.newKeySet();
    }

    private static class PlayerData {
        final ConcurrentMap<Long, ChunkOres> chunks = new ConcurrentHashMap<Long, ChunkOres>();
        final AtomicInteger version = new AtomicInteger();
        volatile UUID worldId;
        int sightRuns;
        final Set<Long> pending = ConcurrentHashMap.newKeySet();
        volatile long lastProximityCheck;
        volatile int lastCheckVersion = -1;
        World lastCheckWorld;
        double lastCheckX, lastCheckY, lastCheckZ;
    }
}
