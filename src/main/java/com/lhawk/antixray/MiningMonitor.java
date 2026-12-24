package com.lhawk.antixray;

import org.bukkit.Material;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * Catches x-ray users (texture packs, x-ray/ESP hacks, seed based ore finders) by how they mine.
 *
 * A vein counts as "hidden" when the player reached it only through their own tunnel: none of its open sides
 * touched a cave, water, lava or an explosion crater. Honest miners need many blocks of stone per hidden vein;
 * someone who knows where the ores are digs almost straight to them. When the hidden veins of a group reach
 * {@code min-veins} inside the time window with no more than {@code max-ratio} filler blocks mined per vein,
 * the staff is alerted.
 */
final class MiningMonitor implements Listener {

    static final String NOTIFY_PERMISSION = "antixray.notify";
    static final String EXEMPT_PERMISSION = "antixray.exempt";
    private static final int MAX_DUG = 4096;
    private static final int MAX_ORES = 512;
    private static final long CLEANUP_INTERVAL = 5 * 60_000L;

    private final AntiXray plugin;
    private final Map<UUID, Miner> miners = new ConcurrentHashMap<UUID, Miner>();
    private final Set<UUID> muted = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastCleanup = new AtomicLong();
    private final AtomicLong alertsSent = new AtomicLong();
    private volatile boolean errorLogged;

    MiningMonitor(AntiXray plugin) {
        this.plugin = plugin;
    }

    void reload() {
        miners.clear();
    }

    long getAlertsSent() {
        return alertsSent.get();
    }

    boolean toggleAlerts(UUID uuid) {
        if (muted.remove(uuid)) return true;
        muted.add(uuid);
        return false;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Config.Detection d = plugin.getConfiguration().getDetection();
        if (!d.enabled) return;
        Player player = event.getPlayer();
        if (player.getGameMode() != GameMode.SURVIVAL) return;
        Block block = event.getBlock();
        World world = block.getWorld();
        if (!plugin.getConfiguration().isWorldProtected(world)) return;

        try {
            handleBreak(player, block, world, d);
        } catch (Throwable t) {
            if (!errorLogged) {
                errorLogged = true;
                plugin.getLogger().log(Level.WARNING, "Could not analyse mining of " + player.getName(), t);
            }
        }
    }

    private void handleBreak(Player player, Block block, World world, Config.Detection d) {
        String name = Config.normalize(block.getType().name());
        Config.OreGroup group = null;
        for (Config.OreGroup g : d.groups) {
            if (g.blocks.contains(name)) {
                group = g;
                break;
            }
        }
        boolean filler = group == null && d.fillerBlocks.contains(name)
            && block.getY() <= d.fillerMaxY;
        if (group == null && !filler) {
            remember(player, block);
            return;
        }

        long now = System.currentTimeMillis();
        cleanup(now, d.windowMillis);
        Miner miner = miner(player.getUniqueId());
        Alert alert = null;
        synchronized (miner) {
            miner.lastActivity = now;
            long pos = BlockManager.pack(block.getX(), block.getY(), block.getZ());
            if (filler) {
                miner.dug.add(pos);
                trimDug(miner);
                miner.addFiller(now);
                return;
            }

            GroupData data = miner.group(group.id);
            data.prune(now - d.windowMillis);
            boolean sameVein = data.isNearKnownOre(block.getX(), block.getY(), block.getZ(), d.veinRadius);
            data.addOre(now, block.getX(), block.getY(), block.getZ());
            if (!sameVein) {
                boolean hidden = !isNaturallyExposed(block, miner, player.getEyeLocation().getBlock().getType() == Material.LAVA);
                data.veins.addLast(new long[] {now, hidden ? 1 : 0});
            }
            miner.dug.add(pos);
            trimDug(miner);

            int hiddenVeins = data.hiddenVeins();
            int fillerBlocks = miner.fillerSince(now - d.windowMillis);
            double ratio = hiddenVeins == 0 ? Double.POSITIVE_INFINITY : (double) fillerBlocks / hiddenVeins;
            if (!sameVein && hiddenVeins >= group.minVeins && ratio <= group.maxRatio
                && now - data.lastAlert >= d.cooldownMillis) {
                data.lastAlert = now;
                alert = new Alert(player.getName(), group, hiddenVeins, fillerBlocks, ratio,
                    world.getName(), block.getX(), block.getY(), block.getZ(), d.windowMillis);
            }
        }
        if (alert != null && !player.hasPermission(EXEMPT_PERMISSION)) {
            send(alert, d);
        }
    }

    /** Remembers any other block the player mined, so tunnels through dirt or gravel are not taken as caves. */
    private void remember(Player player, Block block) {
        Miner miner = miners.get(player.getUniqueId());
        if (miner == null) return;
        synchronized (miner) {
            miner.dug.add(BlockManager.pack(block.getX(), block.getY(), block.getZ()));
            trimDug(miner);
        }
    }

    /** True when the ore touches open space the player did not dig: cave air, water, an explosion crater. */
    private boolean isNaturallyExposed(Block ore, Miner miner, boolean eyeInLava) {
        Compatibility compat = plugin.getCompatibility();
        for (int[] off : Sight.OFFSETS) {
            Block side = ore.getRelative(off[0], off[1], off[2]);
            // Lava hides what is behind it: an ore that only touches lava was not in plain sight, unless the
            // miner is swimming in that lava and saw it from close.
            if (compat.isOccluding(side.getType()) || (!eyeInLava && side.getType() == Material.LAVA)) continue;
            if (!miner.dug.contains(BlockManager.pack(side.getX(), side.getY(), side.getZ()))) return true;
        }
        return false;
    }

    private static void trimDug(Miner miner) {
        if (miner.dug.size() <= MAX_DUG) return;
        Iterator<Long> it = miner.dug.iterator();
        while (miner.dug.size() > MAX_DUG && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    private Miner miner(UUID uuid) {
        Miner miner = miners.get(uuid);
        if (miner == null) {
            miner = new Miner();
            Miner existing = miners.putIfAbsent(uuid, miner);
            if (existing != null) miner = existing;
        }
        return miner;
    }

    private void cleanup(long now, long window) {
        long last = lastCleanup.get();
        if (now - last < CLEANUP_INTERVAL || !lastCleanup.compareAndSet(last, now)) return;
        miners.values().removeIf(m -> now - m.lastActivity > window);
    }

    private void send(Alert a, Config.Detection d) {
        alertsSent.incrementAndGet();
        Config config = plugin.getConfiguration();
        String text = Text.format(config.message("alert"),
            "prefix", config.message("prefix"),
            "player", a.player,
            "ore", a.group.name,
            "veins", String.valueOf(a.veins),
            "blocks", String.valueOf(a.filler),
            "ratio", formatRatio(a.ratio),
            "minutes", String.valueOf(a.window / 60_000L),
            "world", a.world,
            "x", String.valueOf(a.x),
            "y", String.valueOf(a.y),
            "z", String.valueOf(a.z));
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission(NOTIFY_PERMISSION) && !muted.contains(staff.getUniqueId())) {
                Text.send(staff, text);
            }
        }
        if (d.alertConsole) {
            plugin.getLogger().warning(Text.plain(text));
        }
        if (d.logToFile) {
            log(a);
        }
    }

    private synchronized void log(Alert a) {
        File file = new File(plugin.getDataFolder(), "alerts.log");
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date())
            + " " + a.player + " " + a.group.id + " veins=" + a.veins + " filler=" + a.filler
            + " ratio=" + formatRatio(a.ratio) + " at " + a.world + " " + a.x + " " + a.y + " " + a.z
            + System.lineSeparator();
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8)) {
            w.write(line);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.FINE, "Could not write alerts.log", t);
        }
    }

    static String formatRatio(double ratio) {
        if (Double.isInfinite(ratio)) return "-";
        return String.format(Locale.ROOT, "%.1f", ratio);
    }

    /** Sends the mining summary of a player to the command sender. */
    void sendReport(CommandSender sender, UUID uuid, String playerName) {
        Config config = plugin.getConfiguration();
        Config.Detection d = config.getDetection();
        long now = System.currentTimeMillis();
        String prefix = config.message("prefix");
        Miner miner = miners.get(uuid);
        Text.send(sender, Text.format(config.message("check.header"), "prefix", prefix, "player", playerName,
            "minutes", String.valueOf(d.windowMillis / 60_000L)));
        if (miner == null) {
            Text.send(sender, Text.format(config.message("check.empty"), "prefix", prefix, "player", playerName));
            return;
        }
        List<String> lines = new ArrayList<String>();
        synchronized (miner) {
            int filler = miner.fillerSince(now - d.windowMillis);
            lines.add(Text.format(config.message("check.filler"), "prefix", prefix, "blocks", String.valueOf(filler)));
            for (Config.OreGroup g : d.groups) {
                GroupData data = miner.groups.get(g.id);
                if (data != null) data.prune(now - d.windowMillis);
                int veins = data == null ? 0 : data.veins.size();
                int hidden = data == null ? 0 : data.hiddenVeins();
                double ratio = hidden == 0 ? Double.POSITIVE_INFINITY : (double) filler / hidden;
                boolean suspect = hidden >= g.minVeins && ratio <= g.maxRatio;
                lines.add(Text.format(config.message(suspect ? "check.line-suspect" : "check.line"),
                    "prefix", prefix, "ore", g.name, "veins", String.valueOf(veins), "hidden", String.valueOf(hidden),
                    "ratio", formatRatio(ratio), "max", formatRatio(g.maxRatio), "min", String.valueOf(g.minVeins)));
            }
        }
        for (String line : lines) {
            Text.send(sender, line);
        }
    }

    private static final class Alert {
        final String player;
        final Config.OreGroup group;
        final int veins;
        final int filler;
        final double ratio;
        final String world;
        final int x, y, z;
        final long window;

        Alert(String player, Config.OreGroup group, int veins, int filler, double ratio,
              String world, int x, int y, int z, long window) {
            this.player = player;
            this.group = group;
            this.veins = veins;
            this.filler = filler;
            this.ratio = ratio;
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.window = window;
        }
    }

    static final class Miner {
        final LinkedHashSet<Long> dug = new LinkedHashSet<Long>();
        final Map<String, GroupData> groups = new HashMap<String, GroupData>();
        /** Filler blocks mined per minute: [minute, count]. */
        final ArrayDeque<long[]> filler = new ArrayDeque<long[]>();
        volatile long lastActivity;

        GroupData group(String id) {
            GroupData data = groups.get(id);
            if (data == null) {
                data = new GroupData();
                groups.put(id, data);
            }
            return data;
        }

        void addFiller(long now) {
            long minute = now / 60_000L;
            long[] last = filler.peekLast();
            if (last != null && last[0] == minute) {
                last[1]++;
            } else {
                filler.addLast(new long[] {minute, 1});
                while (filler.size() > 240) filler.pollFirst();
            }
        }

        int fillerSince(long since) {
            long minute = since / 60_000L;
            while (!filler.isEmpty() && filler.peekFirst()[0] < minute) filler.pollFirst();
            int total = 0;
            for (long[] bucket : filler) total += (int) bucket[1];
            return total;
        }
    }

    static final class GroupData {
        /** [time, hidden 1/0] of each vein found. */
        final ArrayDeque<long[]> veins = new ArrayDeque<long[]>();
        /** [time, x, y, z] of each ore block mined, to join blocks of the same vein. */
        final ArrayDeque<long[]> ores = new ArrayDeque<long[]>();
        long lastAlert;

        void prune(long since) {
            while (!veins.isEmpty() && veins.peekFirst()[0] < since) veins.pollFirst();
            while (!ores.isEmpty() && ores.peekFirst()[0] < since) ores.pollFirst();
        }

        boolean isNearKnownOre(int x, int y, int z, int radius) {
            for (long[] ore : ores) {
                if (Math.abs(ore[1] - x) <= radius && Math.abs(ore[2] - y) <= radius && Math.abs(ore[3] - z) <= radius) {
                    return true;
                }
            }
            return false;
        }

        void addOre(long now, int x, int y, int z) {
            ores.addLast(new long[] {now, x, y, z});
            while (ores.size() > MAX_ORES) ores.pollFirst();
        }

        int hiddenVeins() {
            int count = 0;
            for (long[] vein : veins) {
                if (vein[1] == 1) count++;
            }
            return count;
        }
    }
}
