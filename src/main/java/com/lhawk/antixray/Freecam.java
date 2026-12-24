package com.lhawk.antixray;

import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Settings of the anti-freecam mask. Freecam cannot be detected, so the data is withheld instead: while a player
 * is above ground, everything far below the ground is sent as plain rock. Off until something turns it on
 * through {@link #apply}; the object is public so scripts and other plugins can control it.
 */
public final class Freecam {

    /** Permission that keeps a player's view unmasked. */
    public static final String BYPASS_PERMISSION = "antixray.freecam.bypass";

    private final AntiXray plugin;
    private volatile boolean enabled;
    private volatile Set<String> worlds = Collections.emptySet();
    private volatile int hideDepth = 24;
    private volatile int revealHeight = 16;
    private volatile int revealChunks = 4;
    private volatile boolean bedrock;

    Freecam(AntiXray plugin) {
        this.plugin = plugin;
    }

    /**
     * Applies the settings; calling it again with the same values does nothing. Main thread only.
     *
     * @param enabled      whether the mask is on
     * @param worldNames   worlds to protect, separated by commas
     * @param hideDepth    how far below the lowest ground around a chunk the mask starts (at least 16)
     * @param revealHeight the real chunk is sent once the player's feet are this close above the mask
     * @param revealChunks radius, in chunks, that is revealed around a player who goes down
     * @param bedrock      whether Bedrock players are masked too
     */
    public void apply(boolean enabled, String worldNames, int hideDepth, int revealHeight, int revealChunks,
                      boolean bedrock) {
        Set<String> names = new HashSet<String>();
        for (String name : worldNames.split(",")) {
            if (!name.trim().isEmpty()) names.add(name.trim().toLowerCase(Locale.ROOT));
        }
        int depth = Math.max(16, Math.min(128, hideDepth));
        int height = Math.max(8, Math.min(depth, revealHeight));
        int radius = Math.max(1, Math.min(8, revealChunks));
        if (enabled == this.enabled && names.equals(worlds) && depth == this.hideDepth && height == this.revealHeight
            && radius == this.revealChunks && bedrock == this.bedrock) {
            return;
        }
        this.enabled = false;
        this.worlds = Collections.unmodifiableSet(names);
        this.hideDepth = depth;
        this.revealHeight = height;
        this.revealChunks = radius;
        this.bedrock = bedrock;
        this.enabled = enabled;
        plugin.getMask().forgetRevealed();
        // Both ways go a few chunks per tick: hundreds of chunks per player at once would stall the server.
        if (!enabled) {
            plugin.getMask().queueMasked();
        } else if (plugin.getChunkResender() != null) {
            plugin.getChunkResender().resendAroundPlayers();
        }
        save();
        plugin.getLogger().info("Freecam mask " + (enabled
            ? "on in " + names + " (depth " + depth + ", reveal " + height + ", radius " + radius + ")" : "off"));
    }

    /** Puts back the last applied settings at start, so a plugin update leaves no moment without the mask. */
    void restore() {
        File file = file();
        if (!file.isFile()) return;
        YamlConfiguration saved = YamlConfiguration.loadConfiguration(file);
        this.worlds = Collections.unmodifiableSet(new HashSet<String>(saved.getStringList("worlds")));
        this.hideDepth = saved.getInt("hide-depth", 24);
        this.revealHeight = saved.getInt("reveal-height", 16);
        this.revealChunks = saved.getInt("reveal-radius-chunks", 4);
        this.bedrock = saved.getBoolean("bedrock", false);
        this.enabled = saved.getBoolean("enabled", false);
    }

    private void save() {
        YamlConfiguration saved = new YamlConfiguration();
        saved.set("enabled", enabled);
        saved.set("worlds", new ArrayList<String>(worlds));
        saved.set("hide-depth", hideDepth);
        saved.set("reveal-height", revealHeight);
        saved.set("reveal-radius-chunks", revealChunks);
        saved.set("bedrock", bedrock);
        try {
            saved.save(file());
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save the freecam settings: " + e.getMessage());
        }
    }

    private File file() {
        return new File(plugin.getDataFolder(), "freecam.yml");
    }

    public boolean isEnabled() { return enabled; }

    public int getHideDepth() { return hideDepth; }

    public int getRevealHeight() { return revealHeight; }

    public int getRevealChunks() { return revealChunks; }

    public boolean isBedrock() { return bedrock; }

    /** Chunks currently sent to players with the deep part masked. */
    public int getMaskedChunks() { return plugin.getMask().maskedChunks(); }

    /** Chunks sent again because a player went down. */
    public long getRevealedChunks() { return plugin.getMask().revealedChunks(); }

    boolean isWorld(World world) {
        if (!enabled || world == null) return false;
        Set<String> names = worlds;
        String key = Config.getWorldKey(world);
        return names.contains(world.getName().toLowerCase(Locale.ROOT))
            || (key != null && (names.contains(key) || names.contains(key.substring(key.indexOf(':') + 1))));
    }
}
