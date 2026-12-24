package com.lhawk.antixray;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public class Config {

    private final AntiXray plugin;
    private final Map<UUID, Boolean> protectedWorlds = new ConcurrentHashMap<UUID, Boolean>();
    private volatile Set<String> worlds = Collections.emptySet();
    private volatile Set<String> hiddenBlocks = Collections.emptySet();
    private volatile Map<String, String> hiddenReplacements = Collections.emptyMap();
    private volatile int proximityDistance;
    private volatile Sight.Liquids liquids = new Sight.Liquids(6, 24, 1, 5);
    private volatile int longRangeDistance;
    private volatile Set<String> longRangeBlocks = Collections.emptySet();
    private volatile boolean hideBlockEntities;
    private volatile boolean hideSeedHash;
    private volatile boolean randomizeLootSeeds;
    private volatile boolean smartReplacement;
    private volatile boolean debug;
    private volatile Detection detection = new Detection();
    private volatile Shuffle shuffle = new Shuffle();
    private volatile Structures structures = new Structures();

    public Config(AntiXray plugin) {
        this.plugin = plugin;
        load();
    }

    public void load() {
        plugin.saveDefaultConfig();
        plugin.reloadConfig();
        FileConfiguration c = plugin.getConfig();

        Set<String> newWorlds = new HashSet<String>();
        for (String w : c.getStringList("worlds")) {
            newWorlds.add(w.toLowerCase(Locale.ROOT));
        }
        this.worlds = Collections.unmodifiableSet(newWorlds);
        this.protectedWorlds.clear();

        Set<String> newHiddenBlocks = new HashSet<String>();
        Map<String, String> newReplacements = new HashMap<String, String>();
        for (String entry : c.getStringList("hidden-blocks")) {
            int separator = entry.indexOf('=');
            String replacement = separator >= 0 ? normalize(entry.substring(separator + 1)) : null;
            for (String block : expand(separator >= 0 ? entry.substring(0, separator) : entry)) {
                newHiddenBlocks.add(block);
                if (replacement != null) newReplacements.put(block, replacement);
            }
        }
        this.hiddenBlocks = Collections.unmodifiableSet(newHiddenBlocks);
        this.hiddenReplacements = Collections.unmodifiableMap(newReplacements);

        this.proximityDistance = Math.max(0, Math.min(64, c.getInt("proximity-distance", 16)));
        this.liquids = new Sight.Liquids(
            Math.max(0, c.getDouble("liquid-sight.water", 6)),
            Math.max(0, c.getDouble("liquid-sight.long-range-water", 24)),
            Math.max(0, c.getDouble("liquid-sight.inside-lava", 1)),
            Math.max(0, c.getDouble("liquid-sight.inside-lava-fire-resistance", 5)));
        this.longRangeDistance = Math.max(0, Math.min(96, c.getInt("long-range-distance", 48)));
        this.longRangeBlocks = blockSet(c.getStringList("long-range-blocks"));
        this.hideBlockEntities = c.getBoolean("hide-block-entities", true);
        this.hideSeedHash = c.getBoolean("hide-seed-hash", true);
        this.randomizeLootSeeds = c.getBoolean("randomize-loot-seeds", true);
        this.smartReplacement = c.getBoolean("smart-replacement", true);
        this.debug = c.getBoolean("debug", false);
        this.detection = loadDetection(c.getConfigurationSection("detection"));
        this.shuffle = loadShuffle(c.getConfigurationSection("ore-shuffle"));
        // Configs written by older versions have no "structures" section: the one inside the jar applies then.
        ConfigurationSection section = c.isSet("structures") || c.getDefaults() == null
            ? c.getConfigurationSection("structures") : c.getDefaults().getConfigurationSection("structures");
        this.structures = loadStructures(section);
    }

    private static Structures loadStructures(ConfigurationSection s) {
        Structures result = new Structures();
        if (s == null) return result;
        result.enabled = s.getBoolean("enabled", true);
        ConfigurationSection rules = s.getConfigurationSection("rules");
        if (rules != null) {
            for (String key : rules.getKeys(false)) {
                ConfigurationSection r = rules.getConfigurationSection(key);
                if (r == null) continue;
                StructureRule rule = loadRule(r);
                List<String> names = r.getStringList("match");
                if (names.isEmpty()) names = Collections.singletonList(key);
                for (String name : names) result.rules.put(normalize(name), rule);
            }
        }
        ConfigurationSection dungeon = s.getConfigurationSection("dungeon");
        if (dungeon != null && dungeon.getBoolean("enabled", true)) {
            result.dungeon = loadRule(dungeon);
            result.dungeonRadius = Math.max(3, Math.min(8, dungeon.getInt("radius", 5)));
        }
        return result;
    }

    private static StructureRule loadRule(ConfigurationSection s) {
        return new StructureRule(blockSet(s.getStringList("blocks")), Math.max(8, Math.min(96, s.getInt("distance", 16))),
            s.getBoolean("water", false), s.getBoolean("fill-air", false), s.getBoolean("underground-only", true));
    }

    public void reload() {
        load();
        if (plugin.getCompatibility() != null) {
            plugin.getCompatibility().reload();
        }
        if (plugin.getMiningMonitor() != null) {
            plugin.getMiningMonitor().reload();
        }
        if (plugin.getOreShuffler() != null) {
            plugin.getOreShuffler().invalidateView();
            plugin.getOreShuffler().queueLoaded();
        }
        ChunkResender resender = plugin.getChunkResender();
        if (plugin.getTerrain() != null && !Scheduling.isFolia()) {
            // One resend, after the chunks are read again with the new rules.
            plugin.getTerrain().indexLoaded(resender == null ? null : resender::resendAroundPlayers);
        } else if (resender != null) {
            resender.resendAroundPlayers();
        }
    }

    /** Expands "*_SHULKER_BOX" style entries to every matching block name. */
    static List<String> expand(String raw) {
        String name = normalize(raw);
        if (name.indexOf('*') < 0) return Collections.singletonList(name);
        Pattern pattern = Pattern.compile(Pattern.quote(name).replace("*", "\\E.*\\Q"));
        List<String> result = new ArrayList<String>();
        for (Material material : Material.values()) {
            String candidate = material.name().toLowerCase(Locale.ROOT);
            if (candidate.startsWith("legacy_")) continue;
            try {
                if (!material.isBlock()) continue;
            } catch (Throwable ignored) {
            }
            if (pattern.matcher(candidate).matches()) result.add(candidate);
        }
        return result;
    }

    private static Set<String> blockSet(List<String> names) {
        Set<String> set = new HashSet<String>();
        for (String name : names) {
            set.addAll(expand(name));
        }
        return Collections.unmodifiableSet(set);
    }

    private Detection loadDetection(ConfigurationSection s) {
        Detection d = new Detection();
        if (s == null) return d;
        d.enabled = s.getBoolean("enabled", true);
        d.windowMillis = Math.max(1, s.getInt("window-minutes", 20)) * 60_000L;
        d.veinRadius = Math.max(1, Math.min(8, s.getInt("vein-radius", 4)));
        d.cooldownMillis = Math.max(0, s.getInt("alert-cooldown-minutes", 5)) * 60_000L;
        d.fillerMaxY = s.getInt("filler-max-y", 320);
        d.fillerBlocks = blockSet(s.getStringList("filler-blocks"));
        d.logToFile = s.getBoolean("log-to-file", true);
        d.alertConsole = s.getBoolean("alert-console", true);

        List<OreGroup> groups = new ArrayList<OreGroup>();
        ConfigurationSection ores = s.getConfigurationSection("ores");
        if (ores != null) {
            for (String key : ores.getKeys(false)) {
                ConfigurationSection o = ores.getConfigurationSection(key);
                if (o == null) continue;
                OreGroup g = new OreGroup();
                g.id = key;
                g.name = o.getString("name", key);
                g.blocks = blockSet(o.getStringList("blocks"));
                g.minVeins = Math.max(1, o.getInt("min-veins", 3));
                g.maxRatio = Math.max(1.0, o.getDouble("max-ratio", 40.0));
                if (!g.blocks.isEmpty()) groups.add(g);
            }
        }
        d.groups = Collections.unmodifiableList(groups);
        return d;
    }

    private Shuffle loadShuffle(ConfigurationSection s) {
        Shuffle sh = new Shuffle();
        if (s == null) return sh;
        sh.enabled = s.getBoolean("enabled", false);
        Set<String> w = new HashSet<String>();
        for (String name : s.getStringList("worlds")) w.add(name.toLowerCase(Locale.ROOT));
        sh.worlds = Collections.unmodifiableSet(w);
        sh.maxYShift = Math.max(0, Math.min(16, s.getInt("max-y-shift", 6)));
        sh.journal = s.getBoolean("journal", false);
        // -1 = in every chunk (only veins a player is close to or currently sees are left alone).
        long exposedSeconds = s.getLong("exposed-max-inhabited-seconds", 0L);
        sh.exposedMaxInhabitedTicks = exposedSeconds < 0 ? -1L : exposedSeconds * 20L;
        sh.surfaceMaxInhabitedTicks = Math.max(0L, s.getLong("surface-max-inhabited-seconds", 30L)) * 20L;
        sh.ores = Collections.unmodifiableSet(OreShuffler.materials(s.getStringList("ores")));
        sh.fillers = Collections.unmodifiableSet(OreShuffler.materials(s.getStringList("rock")));
        List<String> natural = s.getStringList("natural");
        if (natural.isEmpty()) {
            // Full natural blocks a vein may touch and still count as untouched by players (caves, lush caves,
            // deep dark, geodes, deserts, badlands, mountains, the nether).
            natural = java.util.Arrays.asList("BEDROCK", "GRAVEL", "DIRT", "COARSE_DIRT", "ROOTED_DIRT", "MUD", "CLAY",
                "CALCITE", "SMOOTH_BASALT", "DRIPSTONE_BLOCK", "MAGMA_BLOCK", "OBSIDIAN", "MOSS_BLOCK", "SCULK",
                "SCULK_CATALYST", "AMETHYST_BLOCK", "BUDDING_AMETHYST", "SAND", "RED_SAND", "SANDSTONE", "RED_SANDSTONE",
                "TERRACOTTA", "*_TERRACOTTA", "GRASS_BLOCK", "PODZOL", "MYCELIUM", "SNOW_BLOCK", "ICE", "PACKED_ICE",
                "BLUE_ICE", "INFESTED_*", "BONE_BLOCK", "SOUL_SAND", "SOUL_SOIL", "NETHER_WART_BLOCK",
                "WARPED_WART_BLOCK", "CRIMSON_NYLIUM", "WARPED_NYLIUM", "SHROOMLIGHT", "GLOWSTONE", "*_ORE",
                "ANCIENT_DEBRIS");
        }
        sh.natural = Collections.unmodifiableSet(OreShuffler.materials(natural));
        // Natural blocks players also build with: they only count as natural in chunks nobody has stayed near.
        List<String> surface = s.getStringList("natural-surface");
        if (surface.isEmpty()) {
            surface = java.util.Arrays.asList("SAND", "RED_SAND", "SANDSTONE", "RED_SANDSTONE", "TERRACOTTA", "*_TERRACOTTA",
                "OBSIDIAN", "GLOWSTONE", "SHROOMLIGHT", "ICE", "PACKED_ICE", "BLUE_ICE", "SNOW_BLOCK", "BONE_BLOCK",
                "GRASS_BLOCK", "PODZOL", "MYCELIUM", "MUD", "NETHER_WART_BLOCK", "WARPED_WART_BLOCK", "MOSS_BLOCK",
                "AMETHYST_BLOCK");
        }
        sh.naturalSurface = Collections.unmodifiableSet(OreShuffler.materials(surface));
        return sh;
    }

    static String normalize(String blockName) {
        String name = blockName.trim().toLowerCase(Locale.ROOT);
        return name.startsWith("minecraft:") ? name.substring(10) : name;
    }

    public boolean isWorldProtected(World world) {
        if (world == null) return true;
        Boolean cached = protectedWorlds.get(world.getUID());
        if (cached != null) return cached;

        Set<String> worlds = this.worlds;
        String key = getWorldKey(world);
        boolean result = worlds.isEmpty() || worlds.contains("*")
            || worlds.contains(world.getName().toLowerCase(Locale.ROOT))
            || (key != null && (worlds.contains(key) || worlds.contains(key.substring(key.indexOf(':') + 1))));
        protectedWorlds.put(world.getUID(), result);
        return result;
    }

    static String getWorldKey(World world) {
        try {
            return world.getKey().toString().toLowerCase(Locale.ROOT);
        } catch (Throwable t) {
            return null;
        }
    }

    static String describeWorld(World world) {
        String key = getWorldKey(world);
        return key == null || key.equalsIgnoreCase(world.getName()) ? world.getName() : world.getName() + " (" + key + ")";
    }

    public String message(String key) {
        String value = plugin.getConfig().getString("messages." + key);
        return value != null ? value : "";
    }

    public List<String> messageList(String key) {
        return plugin.getConfig().getStringList("messages." + key);
    }

    public Set<String> getWorlds() { return worlds; }
    public Set<String> getHiddenBlocks() { return hiddenBlocks; }
    public Map<String, String> getHiddenReplacements() { return hiddenReplacements; }
    public int getProximityDistance() { return proximityDistance; }
    Sight.Liquids getLiquids() { return liquids; }
    public int getLongRangeDistance() { return proximityDistance > 0 ? Math.max(proximityDistance, longRangeDistance) : 0; }
    public Set<String> getLongRangeBlocks() { return longRangeBlocks; }
    /** Largest distance at which any hidden block can be revealed. */
    public int getMaxRevealDistance() { return getLongRangeDistance(); }
    public boolean isHideBlockEntities() { return hideBlockEntities; }
    public boolean isHideSeedHash() { return hideSeedHash; }
    public boolean isRandomizeLootSeeds() { return randomizeLootSeeds; }
    public boolean isSmartReplacement() { return smartReplacement; }
    public boolean isDebug() { return debug; }
    public Detection getDetection() { return detection; }
    public Shuffle getShuffle() { return shuffle; }
    Structures getStructures() { return structures; }

    /** Which blocks of a kind of structure are covered until a player comes near. */
    static final class StructureRule {
        final Set<String> blocks;
        final int distance;
        /** Cover with water instead of rock (structures at the bottom of the sea). */
        final boolean water;
        /** Also fill the underground air of the structure, so its corridors and rooms have no shape. */
        final boolean fillAir;
        /** Leave alone what is not well below the ground (structures that can be seen from the surface). */
        final boolean undergroundOnly;
        /** Per block state id: whether it is one of {@link #blocks}. */
        final Map<Integer, Boolean> cache = new ConcurrentHashMap<Integer, Boolean>();

        StructureRule(Set<String> blocks, int distance, boolean water, boolean fillAir, boolean undergroundOnly) {
            this.blocks = blocks;
            this.distance = distance;
            this.water = water;
            this.fillAir = fillAir;
            this.undergroundOnly = undergroundOnly;
        }
    }

    static final class Structures {
        boolean enabled;
        final Map<String, StructureRule> rules = new HashMap<String, StructureRule>();
        /** Monster rooms are not structures for the game; they are found by their spawner. Null = off. */
        StructureRule dungeon;
        int dungeonRadius = 5;

        StructureRule ruleFor(String structureKey) {
            return rules.get(normalize(structureKey));
        }
    }

    static final class Detection {
        boolean enabled;
        long windowMillis = 20 * 60_000L;
        int veinRadius = 4;
        long cooldownMillis = 5 * 60_000L;
        int fillerMaxY = 320;
        boolean logToFile = true;
        boolean alertConsole = true;
        Set<String> fillerBlocks = Collections.emptySet();
        List<OreGroup> groups = Collections.emptyList();
    }

    static final class Shuffle {
        boolean enabled;
        Set<String> worlds = Collections.emptySet();
        int maxYShift = 6;
        /** Write every moved block to plugins/AntiXray/shuffle/<world>.log (about 20 KB per chunk). */
        boolean journal;
        /** Exposed veins are moved only in chunks inhabited for less than this (ticks); 0 = never. */
        long exposedMaxInhabitedTicks;
        /** Natural blocks players also build with count as natural only in chunks inhabited for less than this. */
        long surfaceMaxInhabitedTicks = 600L;
        Set<Material> ores = Collections.emptySet();
        Set<Material> fillers = Collections.emptySet();
        /** Natural blocks an enclosed vein may touch besides rock (bedrock, gravel, other ores...). Never targets. */
        Set<Material> natural = Collections.emptySet();
        /** Subset of natural that players also build with (sandstone, terracotta, obsidian, glowstone, ice...). */
        Set<Material> naturalSurface = Collections.emptySet();

        boolean isWorld(World world) {
            if (world == null) return false;
            String key = getWorldKey(world);
            return worlds.contains(world.getName().toLowerCase(Locale.ROOT))
                || (key != null && (worlds.contains(key) || worlds.contains(key.substring(key.indexOf(':') + 1))));
        }
    }

    static final class OreGroup {
        String id;
        String name;
        Set<String> blocks = Collections.emptySet();
        int minVeins;
        double maxRatio;
    }
}
