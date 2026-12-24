package com.lhawk.antixray;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import org.bukkit.Material;
import org.bukkit.World;

import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class Compatibility {

    private static final int POPULATED = 1;
    private static final int ORE = 2;
    private static final int OCCLUDING = 4;
    private static final int FILLER = 8;
    private static final int LONG_RANGE = 16;
    private static final int REPLACEMENT_SHIFT = 8;

    /** Natural blocks an ore can be disguised as, so it blends with whatever surrounds it. */
    private static final java.util.Set<String> FILLERS = new java.util.HashSet<String>(java.util.Arrays.asList(
        "stone", "deepslate", "tuff", "granite", "diorite", "andesite", "calcite", "netherrack",
        "basalt", "smooth_basalt", "blackstone", "end_stone", "dripstone_block"));

    /**
     * Full opaque blocks that Bukkit's isOccluding() reports as see-through, because it is based on "conducts
     * redstone": TNT, observers, pistons, light blocks... Without this, rays (and so x-ray) would pass through them.
     */
    private static final java.util.Set<String> OPAQUE_NON_CONDUCTORS = new java.util.HashSet<String>(java.util.Arrays.asList(
        "tnt", "observer", "piston", "sticky_piston", "glowstone", "sea_lantern", "redstone_lamp", "redstone_block",
        "shroomlight", "ochre_froglight", "verdant_froglight", "pearlescent_froglight", "jack_o_lantern",
        "carved_pumpkin", "pumpkin", "melon", "target", "magma_block", "soul_sand", "soul_soil", "mud", "packed_mud",
        "honeycomb_block", "beehive", "bee_nest", "crafter", "sculk_catalyst", "respawn_anchor", "lodestone",
        "dried_kelp_block", "hay_block", "bone_block", "crying_obsidian", "reinforced_deepslate", "barrel",
        "budding_amethyst", "amethyst_block", "copper_bulb", "exposed_copper_bulb", "weathered_copper_bulb",
        "oxidized_copper_bulb", "waxed_copper_bulb", "waxed_exposed_copper_bulb", "waxed_weathered_copper_bulb",
        "waxed_oxidized_copper_bulb"));

    private final AntiXray plugin;
    private final ClientVersion serverVersion;

    private volatile int[] info = new int[65536];
    private volatile int[] materialInfo = new int[Material.values().length];
    private volatile Map<String, Integer> explicitReplacements = Collections.emptyMap();

    private volatile int normalId;
    private volatile int deepslateId;
    private volatile int netherId;
    private volatile int endId;
    private volatile int waterId;

    public Compatibility(AntiXray plugin) {
        this.plugin = plugin;
        this.serverVersion = PacketEvents.getAPI().getServerManager().getVersion().toClientVersion();
        reload();
    }

    public void reload() {
        int stone = StateTypes.STONE.createBlockState(serverVersion).getGlobalId();
        this.normalId = stone;
        this.deepslateId = stateId(StateTypes.DEEPSLATE, stone);
        this.netherId = stateId(StateTypes.NETHERRACK, stone);
        this.endId = stateId(StateTypes.END_STONE, stone);
        this.waterId = stateId(StateTypes.WATER, stone);

        Map<String, Integer> explicit = new HashMap<String, Integer>();
        for (Map.Entry<String, String> e : plugin.getConfiguration().getHiddenReplacements().entrySet()) {
            int id = explicitStateId(e.getValue());
            if (id >= 0) {
                explicit.put(e.getKey(), id);
            } else {
                plugin.getLogger().warning("Unknown replacement for " + e.getKey() + ": " + e.getValue() + ", using stone instead");
            }
        }
        this.explicitReplacements = Collections.unmodifiableMap(explicit);
        this.info = new int[65536];
        this.materialInfo = new int[Material.values().length];
    }

    private int explicitStateId(String name) {
        try {
            StateType type = StateTypes.getByName(name.trim().toLowerCase(Locale.ROOT));
            if (type == null) return -1;
            if (type.isAir()) return type == StateTypes.AIR ? 0 : type.createBlockState(serverVersion).getGlobalId();
            int id = type.createBlockState(serverVersion).getGlobalId();
            return id > 0 ? id : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private int stateId(StateType type, int fallback) {
        try {
            int id = type.createBlockState(serverVersion).getGlobalId();
            return id > 0 ? id : fallback;
        } catch (Throwable t) {
            return fallback;
        }
    }

    /** Names of the natural blocks used as disguises (shared with the ore shuffler's view of the chunk). */
    static java.util.Set<String> fillerNames() {
        return java.util.Collections.unmodifiableSet(FILLERS);
    }

    public int getReplacementId(int stateId, int y, World.Environment env) {
        int explicit = (getInfo(stateId) >>> REPLACEMENT_SHIFT) - 1;
        return explicit >= 0 ? explicit : getReplacementId(y, env);
    }

    public int getReplacementId(Material material, int y, World.Environment env) {
        Integer explicit = material == null ? null : explicitReplacements.get(Config.normalize(material.name()));
        return explicit != null ? explicit : getReplacementId(y, env);
    }

    private int getReplacementId(int y, World.Environment env) {
        if (env == World.Environment.NETHER) return netherId;
        if (env == World.Environment.THE_END) return endId;
        return y <= 0 ? deepslateId : normalId;
    }

    /** What covers a structure block: still water at the bottom of the sea, rock everywhere else. */
    int fillerId(boolean water, int y, World.Environment env) {
        return water ? waterId : getReplacementId(y, env);
    }

    ClientVersion clientVersion() {
        return serverVersion;
    }

    boolean isAir(int stateId) {
        if (stateId <= 0) return true;
        String name = name(stateId);
        return name.equals("air") || name.equals("cave_air");
    }

    boolean matches(Config.StructureRule rule, int stateId) {
        if (stateId <= 0) return false;
        Boolean known = rule.cache.get(stateId);
        if (known == null) {
            known = rule.blocks.contains(name(stateId));
            rule.cache.put(stateId, known);
        }
        return known;
    }

    private String name(int stateId) {
        try {
            return Config.normalize(WrappedBlockState.getByGlobalId(serverVersion, stateId, false).getType().getName());
        } catch (Throwable t) {
            return "";
        }
    }

    public boolean isOre(int stateId) {
        return (getInfo(stateId) & ORE) != 0;
    }

    public boolean isOccluding(int stateId) {
        return (getInfo(stateId) & OCCLUDING) != 0;
    }

    public boolean isOre(Material material) {
        return (getInfo(material) & ORE) != 0;
    }

    public boolean isOccluding(Material material) {
        return (getInfo(material) & OCCLUDING) != 0;
    }

    public boolean hasExplicitReplacement(int stateId) {
        return (getInfo(stateId) >>> REPLACEMENT_SHIFT) != 0;
    }

    /** True when a block with this name is hidden (block entity names such as mob_spawner are mapped to the block). */
    public boolean isHiddenName(String name) {
        String n = Config.normalize(name);
        if (n.equals("mob_spawner")) n = "spawner";
        return plugin.getConfiguration().getHiddenBlocks().contains(n);
    }

    public boolean isLongRange(int stateId) {
        return (getInfo(stateId) & LONG_RANGE) != 0;
    }

    public boolean isLongRange(Material material) {
        return (getInfo(material) & LONG_RANGE) != 0;
    }

    public boolean isFiller(int stateId) {
        return (getInfo(stateId) & FILLER) != 0;
    }

    private int getInfo(int stateId) {
        if (stateId <= 0) return 0;
        int[] table = this.info;
        if (stateId >= table.length) return computeInfo(stateId);
        int value = table[stateId];
        if (value == 0) {
            value = computeInfo(stateId);
            table[stateId] = value;
        }
        return value;
    }

    private int computeInfo(int stateId) {
        int value = POPULATED;
        try {
            StateType type = WrappedBlockState.getByGlobalId(serverVersion, stateId, false).getType();
            if (type == null || type.isAir()) return value;
            String name = Config.normalize(type.getName());
            if (plugin.getConfiguration().getHiddenBlocks().contains(name)) {
                value |= ORE;
                Integer explicit = explicitReplacements.get(name);
                if (explicit != null) value |= (explicit + 1) << REPLACEMENT_SHIFT;
            }
            Material material = Material.matchMaterial(name);
            boolean occluding = material != null ? isOccludingMaterial(material) : type.isSolid() && type.isBlocking();
            if (occluding) value |= OCCLUDING;
            if (FILLERS.contains(name)) value |= FILLER;
            if (plugin.getConfiguration().getLongRangeBlocks().contains(name)) value |= LONG_RANGE;
        } catch (Throwable ignored) {
        }
        return value;
    }

    private int getInfo(Material material) {
        if (material == null) return 0;
        int[] table = this.materialInfo;
        int index = material.ordinal();
        if (index >= table.length) return computeInfo(material);
        int value = table[index];
        if (value == 0) {
            value = computeInfo(material);
            table[index] = value;
        }
        return value;
    }

    private int computeInfo(Material material) {
        String name = Config.normalize(material.name());
        int value = POPULATED;
        if (plugin.getConfiguration().getHiddenBlocks().contains(name)) value |= ORE;
        if (isOccludingMaterial(material)) value |= OCCLUDING;
        if (FILLERS.contains(name)) value |= FILLER;
        if (plugin.getConfiguration().getLongRangeBlocks().contains(name)) value |= LONG_RANGE;
        return value;
    }

    /**
     * Uses the game's own "blocks vision" flag. Blocks with a block entity (chests, spawners...) and every
     * transparent or partial block let light and sight through, so an ore next to them counts as exposed.
     */
    private static boolean isOccludingMaterial(Material material) {
        try {
            if (!material.isBlock()) return false;
            if (OPAQUE_NON_CONDUCTORS.contains(Config.normalize(material.name()))) return true;
            return material.isOccluding();
        } catch (Throwable t) {
            return material.isSolid();
        }
    }
}
