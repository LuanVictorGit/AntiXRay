package com.lhawk.antixray;

import com.github.retrooper.packetevents.PacketEvents;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class Command implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS = Arrays.asList("reload", "status", "check", "alerts");

    private final AntiXray plugin;

    public Command(AntiXray plugin) {
        this.plugin = plugin;
    }

    private String msg(String key, String... pairs) {
        Config config = plugin.getConfiguration();
        String[] all = new String[pairs.length + 2];
        all[0] = "prefix";
        all[1] = config.message("prefix");
        System.arraycopy(pairs, 0, all, 2, pairs.length);
        return Text.format(config.message(key), all);
    }

    @Override
    public boolean onCommand(CommandSender sender, org.bukkit.command.Command cmd, String label, String[] args) {
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        boolean admin = sender.hasPermission("antixray.admin");
        boolean notify = sender.hasPermission(MiningMonitor.NOTIFY_PERMISSION);

        if (sub.equals("alerts") && (admin || notify)) {
            if (!(sender instanceof Player)) {
                Text.send(sender, msg("players-only"));
                return true;
            }
            boolean on = plugin.getMiningMonitor().toggleAlerts(((Player) sender).getUniqueId());
            Text.send(sender, msg(on ? "alerts-on" : "alerts-off"));
            return true;
        }

        if (sub.equals("check") && (admin || notify)) {
            if (args.length < 2) {
                Text.send(sender, msg("check.usage", "label", label));
                return true;
            }
            OfflinePlayer target = findPlayer(args[1]);
            if (target == null) {
                Text.send(sender, msg("player-not-found", "player", args[1]));
                return true;
            }
            plugin.getMiningMonitor().sendReport(sender, target.getUniqueId(),
                target.getName() != null ? target.getName() : args[1]);
            return true;
        }

        if (!admin) {
            Text.send(sender, msg("no-permission"));
            return true;
        }

        if (sub.isEmpty()) {
            Text.send(sender, msg("help.header", "version", plugin.getDescription().getVersion()));
            for (String line : plugin.getConfiguration().messageList("help.lines")) {
                Text.send(sender, Text.format(line, "label", label));
            }
            return true;
        }

        if (sub.equals("reload")) {
            plugin.getConfiguration().reload();
            Text.send(sender, msg("reloaded"));
            return true;
        }

        if (sub.equals("status")) {
            sendStatus(sender);
            return true;
        }

        Text.send(sender, msg("unknown-subcommand", "label", label));
        return true;
    }

    @SuppressWarnings("deprecation")
    private static OfflinePlayer findPlayer(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online;
        for (OfflinePlayer offline : Bukkit.getOfflinePlayers()) {
            if (offline.getName() != null && offline.getName().equalsIgnoreCase(name)) return offline;
        }
        return null;
    }

    private void sendStatus(CommandSender sender) {
        String version = "?";
        try {
            version = PacketEvents.getAPI().getServerManager().getVersion().getReleaseName();
        } catch (Throwable ignored) {
        }

        List<String> worlds = new ArrayList<String>();
        for (World world : plugin.getServer().getWorlds()) {
            if (plugin.getConfiguration().isWorldProtected(world)) worlds.add(world.getName());
        }

        ChunkManager chunks = plugin.getChunkManager();
        EntityHider entityHider = plugin.getEntityHider();
        Config.Detection d = plugin.getConfiguration().getDetection();
        Text.send(sender, msg("status.header", "version", plugin.getDescription().getVersion()));
        Text.send(sender, msg("status.server", "server", version));
        Text.send(sender, msg("status.worlds", "worlds", worlds.isEmpty() ? "-" : String.join(", ", worlds)));
        Text.send(sender, msg("status.chunks", "processed", String.valueOf(chunks.getChunksProcessed()),
            "modified", String.valueOf(chunks.getChunksModified())));
        Text.send(sender, msg("status.blocks", "blocks", String.valueOf(chunks.getBlocksHidden())));
        Text.send(sender, msg("status.entities", "entities",
            entityHider != null ? String.valueOf(entityHider.getHiddenCount()) : "-"));
        Text.send(sender, msg("status.players", "players", String.valueOf(plugin.getBlockManager().getCachedPlayerCount())));
        Text.send(sender, msg("status.cost",
            "chunk", String.format(Locale.ROOT, "%.3f", chunks.getAverageChunkMillis()),
            "sight", String.format(Locale.ROOT, "%.2f", plugin.getBlockManager().getSightMillisPerSecond())));
        OreShuffler shuffler = plugin.getOreShuffler();
        if (shuffler != null && plugin.getConfiguration().getShuffle().enabled) {
            Text.send(sender, msg("status.shuffle", "chunks", String.valueOf(shuffler.getChunksDone()),
                "veins", String.valueOf(shuffler.getVeinsMoved()), "exposed", String.valueOf(shuffler.getExposedMoved()),
                "unplaced", String.valueOf(shuffler.getUnplacedVeins()), "queued", String.valueOf(shuffler.getQueued()),
                "main", String.format(Locale.ROOT, "%.2f", shuffler.getMainMillisPerSecond())));
        }
        SeedSpots spots = plugin.getSeedSpots();
        if (shuffler != null && spots != null && !spots.isEmpty() && plugin.getConfiguration().getShuffle().enabled) {
            Text.send(sender, msg("status.seed-spots", "chunks", String.valueOf(spots.getChunkCount()),
                "moved", String.valueOf(shuffler.getSeedVeinsMoved()), "removed", String.valueOf(shuffler.getSeedVeinsRemoved())));
        }
        LootSeeder loot = plugin.getLootSeeder();
        if (loot != null && plugin.getConfiguration().isRandomizeLootSeeds()) {
            Text.send(sender, msg("status.loot", "count", String.valueOf(loot.getReseeded())));
        }
        Freecam freecam = plugin.getFreecam();
        Text.send(sender, msg("status.structures", "chunks", String.valueOf(plugin.getMask().coveredChunks()),
            "index", String.format(Locale.ROOT, "%.0f", plugin.getTerrain().structureMillis())));
        Text.send(sender, msg(freecam.isEnabled() ? "status.freecam-on" : "status.freecam-off",
            "masked", String.valueOf(freecam.getMaskedChunks()), "revealed", String.valueOf(freecam.getRevealedChunks())));
        Text.send(sender, msg("status.seed-hash", "state",
            plugin.getConfiguration().message(plugin.getConfiguration().isHideSeedHash() ? "status.on" : "status.off")));
        Text.send(sender, msg(d.enabled ? "status.detection-on" : "status.detection-off",
            "alerts", String.valueOf(plugin.getMiningMonitor().getAlertsSent())));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, org.bukkit.command.Command cmd, String alias, String[] args) {
        boolean admin = sender.hasPermission("antixray.admin");
        boolean notify = sender.hasPermission(MiningMonitor.NOTIFY_PERMISSION);
        if (!admin && !notify) return Collections.emptyList();
        List<String> result = new ArrayList<String>();
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            for (String sub : SUBCOMMANDS) {
                if (!admin && !sub.equals("check") && !sub.equals("alerts")) continue;
                if (sub.startsWith(prefix)) result.add(sub);
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("check")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) result.add(player.getName());
            }
        }
        return result;
    }
}
