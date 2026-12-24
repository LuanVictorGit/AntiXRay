package com.lhawk.antixray;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.PacketEventsAPI;
import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;

public class AntiXray extends JavaPlugin {

    private Config config;
    private Compatibility compatibility;
    private BlockManager blockManager;
    private ChunkManager chunkManager;
    private PacketHandler packetHandler;
    private EntityHider entityHider;
    private MiningMonitor miningMonitor;
    private ChunkResender chunkResender;
    private OreShuffler oreShuffler;
    private PacketEventsAPI<?> registeredApi;
    private Freecam freecam;
    private Mask mask;
    private TerrainIndex terrain;

    @Override
    public void onEnable() {
        this.config = new Config(this);
        this.compatibility = new Compatibility(this);
        this.blockManager = new BlockManager(this);
        this.chunkManager = new ChunkManager(this);
        this.packetHandler = new PacketHandler(this);
        this.miningMonitor = new MiningMonitor(this);
        this.freecam = new Freecam(this);
        this.terrain = new TerrainIndex(this);
        this.mask = new Mask(this);
        ensurePacketListener();

        getServer().getPluginManager().registerEvents(blockManager, this);
        getServer().getPluginManager().registerEvents(chunkManager, this);
        getServer().getPluginManager().registerEvents(miningMonitor, this);
        seedSpots = new SeedSpots(this);
        seedSpots.loadAsync();
        oreShuffler = new OreShuffler(this);
        getServer().getPluginManager().registerEvents(oreShuffler, this);
        oreShuffler.queueLoaded();
        lootSeeder = new LootSeeder(this);
        getServer().getPluginManager().registerEvents(lootSeeder, this);
        lootSeeder.processLoaded();

        try {
            entityHider = EntityHider.create(this);
        } catch (Throwable ignored) {
        }
        if (entityHider != null) {
            entityHider.register();
        } else {
            getLogger().info("Entity hiding requires Paper or Folia 1.21+, only blocks will be hidden.");
        }

        PluginCommand command = getCommand("antixray");
        if (command != null) {
            Command executor = new Command(this);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }

        List<String> protectedWorlds = new ArrayList<String>();
        for (World world : getServer().getWorlds()) {
            if (config.isWorldProtected(world)) protectedWorlds.add(Config.describeWorld(world));
        }
        // Re-check what each player can see every 5 ticks, even when they stand still.
        Scheduling.repeat(this, () -> {
            chunkManager.updateCacheLimit(getServer().getOnlinePlayers().size(), getServer().getViewDistance());
            for (org.bukkit.entity.Player player : getServer().getOnlinePlayers()) {
                if (Scheduling.isFolia()) {
                    Scheduling.run(this, player, () -> blockManager.tick(player));
                } else {
                    blockManager.tick(player);
                }
            }
        }, 5L);

        // Players online during a (re)load got their chunks before: send them again with the blocks hidden.
        chunkResender = new ChunkResender(this);

        // Structure hiding and the freecam mask work from the main thread only, so they stay off on Folia.
        if (!Scheduling.isFolia()) {
            getServer().getPluginManager().registerEvents(terrain, this);
            getServer().getPluginManager().registerEvents(mask, this);
            freecam.restore();
            mask.trackOnline();
            // Only after the loaded chunks are read: sent before, they would go out uncovered.
            terrain.indexLoaded(chunkResender::resendAroundPlayers);
            // Runs before the tick sends chunks. The budget is high enough to read everything loaded since the last
            // tick even with many players exploring: a chunk sent before it is read goes out uncovered.
            Scheduling.repeat(this, () -> terrain.drain(20_000_000L), 1L);
            Scheduling.repeat(this, mask::tick, 2L);
        } else {
            chunkResender.resendAroundPlayers();
        }

        if (protectedWorlds.isEmpty()) {
            getLogger().warning("None of the loaded worlds is listed in config.yml, nothing will be hidden.");
        } else {
            getLogger().info("Protecting " + protectedWorlds);
        }
    }

    public synchronized void ensurePacketListener() {
        PacketEventsAPI<?> api = PacketEvents.getAPI();
        if (api == null || api == registeredApi) return;
        if (registeredApi != null) {
            try {
                registeredApi.getEventManager().unregisterListener(packetHandler);
            } catch (Throwable ignored) {
            }
        }
        api.getEventManager().registerListener(packetHandler);
        registeredApi = api;
    }

    @Override
    public void onDisable() {
        if (oreShuffler != null) {
            oreShuffler.shutdown();
        }
        if (entityHider != null) {
            entityHider.shutdown();
        }
        if (mask != null) {
            mask.shutdown();
        }
        synchronized (this) {
            if (registeredApi != null) {
                try {
                    registeredApi.getEventManager().unregisterListener(packetHandler);
                } catch (Throwable ignored) {
                }
                registeredApi = null;
            }
        }
    }

    public Config getConfiguration() {
        return config;
    }

    public Compatibility getCompatibility() {
        return compatibility;
    }

    public BlockManager getBlockManager() {
        return blockManager;
    }

    public ChunkManager getChunkManager() {
        return chunkManager;
    }

    private volatile long seedMask;
    private LootSeeder lootSeeder;
    private SeedSpots seedSpots;

    public SeedSpots getSeedSpots() {
        return seedSpots;
    }

    public LootSeeder getLootSeeder() {
        return lootSeeder;
    }

    /** Secret mixed into the seed hash sent to clients; created once and kept in plugins/AntiXray/seed-mask. */
    public long getSeedMask() {
        long mask = seedMask;
        if (mask != 0L) return mask;
        synchronized (this) {
            if (seedMask != 0L) return seedMask;
            java.io.File file = new java.io.File(getDataFolder(), "seed-mask");
            try {
                if (file.isFile()) {
                    mask = Long.parseUnsignedLong(new String(java.nio.file.Files.readAllBytes(file.toPath()),
                        java.nio.charset.StandardCharsets.US_ASCII).trim(), 16);
                }
            } catch (Throwable ignored) {
                mask = 0L;
            }
            if (mask == 0L) {
                java.security.SecureRandom random = new java.security.SecureRandom();
                while (mask == 0L) mask = random.nextLong();
                try {
                    getDataFolder().mkdirs();
                    java.nio.file.Files.write(file.toPath(), Long.toHexString(mask).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                } catch (Throwable t) {
                    getLogger().warning("Could not save " + file + ": " + t);
                }
            }
            seedMask = mask;
            return mask;
        }
    }

    private final java.util.concurrent.ConcurrentHashMap<String, Long> fakeSeedHashes = new java.util.concurrent.ConcurrentHashMap<String, Long>();

    /** Seed hash sent to clients for a world: first 8 bytes of SHA-256(secret, world name). Unrelated to the seed. */
    public long fakeSeedHash(String worldName) {
        String name = worldName == null ? "" : worldName;
        return fakeSeedHashes.computeIfAbsent(name, n -> {
            try {
                java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
                sha.update(java.nio.ByteBuffer.allocate(8).putLong(getSeedMask()).array());
                sha.update(n.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return java.nio.ByteBuffer.wrap(sha.digest()).getLong();
            } catch (Exception e) {
                return getSeedMask() ^ n.hashCode();
            }
        });
    }

    public OreShuffler getOreShuffler() {
        return oreShuffler;
    }

    public ChunkResender getChunkResender() {
        return chunkResender;
    }

    public MiningMonitor getMiningMonitor() {
        return miningMonitor;
    }

    /** Settings of the anti-freecam mask, for other plugins and scripts. */
    public Freecam getFreecam() {
        return freecam;
    }

    Mask getMask() {
        return mask;
    }

    TerrainIndex getTerrain() {
        return terrain;
    }

    public EntityHider getEntityHider() {
        return entityHider;
    }
}
