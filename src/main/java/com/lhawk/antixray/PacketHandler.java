package com.lhawk.antixray;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPickItemFromBlock;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.world.blockentity.BlockEntityType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockAction;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEffect;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChunkDataBulk;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerJoinGame;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerRespawn;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerMultiBlockChange.EncodedBlock;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUnloadChunk;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateLight;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.logging.Level;

public class PacketHandler extends PacketListenerAbstract {

    private static final int SPAWNER_PARTICLES = 2004;
    private static final int TRIAL_SPAWNER_SPAWN = 3011;
    private static final int TRIAL_SPAWNER_DETECT_PLAYER = 3013;
    private static final int TRIAL_SPAWNER_EJECT_ITEM = 3014;
    private static final int TRIAL_SPAWNER_BECOME_OMINOUS = 3020;

    private final AntiXray plugin;
    private volatile boolean errorLogged;

    public PacketHandler(AntiXray plugin) {
        super(PacketListenerPriority.NORMAL);
        this.plugin = plugin;
    }

    /**
     * Since 1.21.4 "pick block" (middle click) is resolved by the server, which reads the real block: holding the
     * ore in the inventory and middle-clicking disguised stone within reach (even through walls) would select it.
     * The request is held, checked on the main/region thread and only passed on when it does not target a hidden
     * block the player cannot see.
     */
    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() != PacketType.Play.Client.PICK_ITEM_FROM_BLOCK) return;
        try {
            Object platform = event.getPlayer();
            if (!(platform instanceof Player)) return;
            Player player = (Player) platform;
            if (!plugin.getConfiguration().isWorldProtected(player.getWorld())) return;
            WrapperPlayClientPickItemFromBlock wrapper = new WrapperPlayClientPickItemFromBlock(event);
            Vector3i pos = wrapper.getBlockPos();
            boolean includeData = wrapper.isIncludeData();
            event.setCancelled(true);
            Scheduling.run(plugin, player, () -> {
                World world = player.getWorld();
                if (!player.isOnline() || !world.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return;
                Material type = world.getBlockAt(pos.getX(), pos.getY(), pos.getZ()).getType();
                if (plugin.getCompatibility().isOre(type)
                    && !plugin.getBlockManager().isRevealed(player, pos.getX(), pos.getY(), pos.getZ())) {
                    return;
                }
                PacketEvents.getAPI().getPlayerManager().receivePacketSilently(player,
                    new WrapperPlayClientPickItemFromBlock(pos, includeData));
            });
        } catch (Throwable t) {
            if (!errorLogged) {
                errorLogged = true;
                plugin.getLogger().log(Level.WARNING, "Could not check a pick block request", t);
            }
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.JOIN_GAME || type == PacketType.Play.Server.RESPAWN) {
            if (plugin.getConfiguration().isHideSeedHash()) maskSeedHash(event, type);
            return;
        }
        boolean chunk = type == PacketType.Play.Server.CHUNK_DATA || type == PacketType.Play.Server.MAP_CHUNK_BULK;
        boolean leak = type == PacketType.Play.Server.BLOCK_ENTITY_DATA
            || type == PacketType.Play.Server.BLOCK_ACTION
            || type == PacketType.Play.Server.EFFECT;
        if (!chunk && !leak
            && type != PacketType.Play.Server.BLOCK_CHANGE
            && type != PacketType.Play.Server.MULTI_BLOCK_CHANGE
            && type != PacketType.Play.Server.UNLOAD_CHUNK
            && type != PacketType.Play.Server.UPDATE_LIGHT) {
            return;
        }

        try {
            Player player = findPlayer(event);
            if (player == null) return;

            if (type == PacketType.Play.Server.UNLOAD_CHUNK) {
                WrapperPlayServerUnloadChunk wrapper = new WrapperPlayServerUnloadChunk(event);
                plugin.getBlockManager().forgetChunk(player, wrapper.getChunkX(), wrapper.getChunkZ());
                plugin.getMask().forget(player, wrapper.getChunkX(), wrapper.getChunkZ());
                return;
            }

            World world = player.getWorld();
            if (!plugin.getConfiguration().isWorldProtected(world)) return;

            if (type == PacketType.Play.Server.UPDATE_LIGHT) {
                if (!plugin.getMask().hasMasked(player)) return;
                WrapperPlayServerUpdateLight wrapper = new WrapperPlayServerUpdateLight(event);
                int top = plugin.getMask().maskedTop(player, wrapper.getX(), wrapper.getZ());
                if (top != Mask.NONE && Mask.blankLight(wrapper.getLightData(), top, world.getMinHeight() >> 4)) {
                    event.markForReEncode(true);
                }
                return;
            }

            if (leak) {
                if (pointsIntoMask(player, event, type)
                    || (plugin.getConfiguration().isHideBlockEntities() && leaksHiddenBlock(player, event, type))) {
                    event.setCancelled(true);
                }
                return;
            }

            if (type == PacketType.Play.Server.CHUNK_DATA) {
                if (plugin.getChunkManager().processChunk(player, new WrapperPlayServerChunkData(event))) {
                    event.markForReEncode(true);
                }
            } else if (type == PacketType.Play.Server.MAP_CHUNK_BULK) {
                if (plugin.getChunkManager().processChunkBulk(player, new WrapperPlayServerChunkDataBulk(event))) {
                    event.markForReEncode(true);
                }
            } else if (type == PacketType.Play.Server.BLOCK_CHANGE) {
                WrapperPlayServerBlockChange wrapper = new WrapperPlayServerBlockChange(event);
                Vector3i pos = wrapper.getBlockPosition();
                int action = blockUpdate(player, world, wrapper.getBlockId(), pos.getX(), pos.getY(), pos.getZ());
                if (action == DROP) {
                    event.setCancelled(true);
                } else if (action != KEEP) {
                    wrapper.setBlockID(action);
                    event.markForReEncode(true);
                }
            } else {
                WrapperPlayServerMultiBlockChange wrapper = new WrapperPlayServerMultiBlockChange(event);
                EncodedBlock[] blocks = wrapper.getBlocks();
                if (blocks == null) return;
                boolean modified = false;
                java.util.List<EncodedBlock> kept = null;
                for (int i = 0; i < blocks.length; i++) {
                    EncodedBlock b = blocks[i];
                    int action = blockUpdate(player, world, b.getBlockId(), b.getX(), b.getY(), b.getZ());
                    if (action == DROP) {
                        if (kept == null) {
                            kept = new java.util.ArrayList<EncodedBlock>(blocks.length);
                            for (int j = 0; j < i; j++) kept.add(blocks[j]);
                        }
                        modified = true;
                        continue;
                    }
                    if (action != KEEP) {
                        b.setBlockId(action);
                        modified = true;
                    }
                    if (kept != null) kept.add(b);
                }
                if (kept != null) {
                    if (kept.isEmpty()) {
                        event.setCancelled(true);
                        return;
                    }
                    wrapper.setBlocks(kept.toArray(new EncodedBlock[0]));
                }
                if (modified) {
                    event.markForReEncode(true);
                }
            }
        } catch (Throwable t) {
            if (!errorLogged) {
                errorLogged = true;
                plugin.getLogger().log(Level.WARNING, "Could not process packet " + type.getName(), t);
            }
        }
    }

    /**
     * The login and respawn packets carry the first 8 bytes of SHA-256(world seed). Seed crackers (SeedCrackerX,
     * VeinSim...) use it to turn the 48 bits they get from structures into the full 64-bit seed, which then feeds
     * every seed based ore/structure finder. The client only uses it to blend biome colours, so it gets a value
     * that is stable per world but has nothing to do with the seed: SHA-256 of a secret (plugins/AntiXray/seed-mask)
     * and the world's name, so even someone who knew the real hash learns nothing from it.
     */
    private void maskSeedHash(PacketSendEvent event, PacketTypeCommon type) {
        try {
            if (type == PacketType.Play.Server.JOIN_GAME) {
                WrapperPlayServerJoinGame wrapper = new WrapperPlayServerJoinGame(event);
                wrapper.setHashedSeed(plugin.fakeSeedHash(wrapper.getWorldName()));
            } else {
                WrapperPlayServerRespawn wrapper = new WrapperPlayServerRespawn(event);
                wrapper.setHashedSeed(plugin.fakeSeedHash(wrapper.getWorldName().orElse("")));
            }
            event.markForReEncode(true);
        } catch (Throwable t) {
            if (!errorLogged) {
                errorLogged = true;
                plugin.getLogger().log(Level.WARNING, "Could not mask the seed hash in " + type.getName(), t);
            }
        }
    }

    private static Player findPlayer(PacketSendEvent event) {
        Object platformPlayer = event.getPlayer();
        if (platformPlayer instanceof Player) return (Player) platformPlayer;

        User user = event.getUser();
        if (user == null) return null;
        Player player = user.getUUID() != null ? Bukkit.getPlayer(user.getUUID()) : null;
        if (player == null && user.getName() != null) {
            player = Bukkit.getPlayerExact(user.getName());
        }
        return player;
    }

    /**
     * Packets that point at a hidden block even though the block itself was disguised: block entity data
     * (spawner mob, chest), block actions (chest lid, spawner spawn delay) and spawner particle effects.
     * They are dropped until the player can actually see that block.
     */
    private boolean leaksHiddenBlock(Player player, PacketSendEvent event, PacketTypeCommon type) {
        Compatibility compat = plugin.getCompatibility();
        Vector3i pos;
        String name;
        if (type == PacketType.Play.Server.BLOCK_ENTITY_DATA) {
            WrapperPlayServerBlockEntityData wrapper = new WrapperPlayServerBlockEntityData(event);
            pos = wrapper.getPosition();
            name = blockEntityName(wrapper);
        } else if (type == PacketType.Play.Server.BLOCK_ACTION) {
            WrapperPlayServerBlockAction wrapper = new WrapperPlayServerBlockAction(event);
            pos = wrapper.getBlockPosition();
            StateType state = wrapper.getStateType();
            name = state != null ? state.getName() : null;
        } else {
            WrapperPlayServerEffect wrapper = new WrapperPlayServerEffect(event);
            int effect = wrapper.getType();
            if (effect == SPAWNER_PARTICLES) {
                name = "spawner";
            } else if (effect == TRIAL_SPAWNER_DETECT_PLAYER || effect == TRIAL_SPAWNER_SPAWN
                || effect == TRIAL_SPAWNER_EJECT_ITEM || effect == TRIAL_SPAWNER_BECOME_OMINOUS) {
                name = "trial_spawner";
            } else {
                return false;
            }
            pos = wrapper.getPosition();
        }
        if (pos == null || name == null || !compat.isHiddenName(name)) return false;
        return !plugin.getBlockManager().isRevealed(player, pos.getX(), pos.getY(), pos.getZ());
    }

    /** Block entity data, block actions and spawner particles that point into the freecam mask. */
    private boolean pointsIntoMask(Player player, PacketSendEvent event, PacketTypeCommon type) {
        Vector3i pos;
        if (type == PacketType.Play.Server.BLOCK_ENTITY_DATA) {
            pos = new WrapperPlayServerBlockEntityData(event).getPosition();
        } else if (type == PacketType.Play.Server.BLOCK_ACTION) {
            pos = new WrapperPlayServerBlockAction(event).getBlockPosition();
        } else {
            pos = new WrapperPlayServerEffect(event).getPosition();
        }
        return pos != null && plugin.getMask().isMasked(player, pos.getX(), pos.getY(), pos.getZ());
    }

    private static String blockEntityName(WrapperPlayServerBlockEntityData wrapper) {
        try {
            BlockEntityType type = wrapper.getBlockEntityType();
            if (type != null) return type.getName().getKey();
        } catch (Throwable ignored) {
        }
        try {
            return wrapper.getAsTileType().name();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final int KEEP = -1;
    private static final int DROP = -2;

    /**
     * Decides what a client gets for one block update: KEEP (send as it is), DROP (send nothing) or the state id
     * to send instead.
     *  - Updates made by the ore shuffler are dropped unless the player can see that block: they would tell a
     *    client which hidden blocks just became ores.
     *  - A hidden ore is sent as the block the chunk packet showed there (ChunkManager's cache), in the same
     *    packet, so a probe sees neither a different block nor a delay.
     */
    private int blockUpdate(Player player, World world, int blockId, int x, int y, int z) {
        // Nothing that changes under the freecam mask is sent; the whole chunk is sent when the player gets there.
        if (plugin.getMask().isMasked(player, x, y, z)) return DROP;
        Compatibility compat = plugin.getCompatibility();
        OreShuffler shuffler = plugin.getOreShuffler();
        boolean ore = compat.isOre(blockId);
        if (shuffler != null && shuffler.isMuted(world, x, y, z, blockId)) {
            if (ore) {
                trackHidden(player, blockId, x, y, z);
                return DROP;
            }
            if (!plugin.getBlockManager().isRevealed(player, x, y, z)) return DROP;
        }
        if (shouldHide(player, blockId, x, y, z)) {
            trackHidden(player, blockId, x, y, z);
            if (!plugin.getConfiguration().isSmartReplacement() || compat.hasExplicitReplacement(blockId)) {
                return compat.getReplacementId(blockId, y, world.getEnvironment());
            }
            // Same packet, same block the chunk showed: no delay a probing client could time.
            int cached = plugin.getChunkManager().cachedDisguise(world, blockId, x, y, z);
            return cached >= 0 ? cached : compat.getReplacementId(blockId, y, world.getEnvironment());
        }
        if (!compat.isOccluding(blockId)) {
            plugin.getBlockManager().queueExposure(player, x, y, z);
        }
        return KEEP;
    }

    private void trackHidden(Player player, int blockId, int x, int y, int z) {
        if (plugin.getConfiguration().getProximityDistance() > 0) {
            plugin.getBlockManager().addHiddenOre(player, x, y, z, plugin.getCompatibility().isLongRange(blockId));
        }
    }

    private boolean shouldHide(Player player, int blockId, int x, int y, int z) {
        if (!plugin.getCompatibility().isOre(blockId)) {
            plugin.getBlockManager().unmarkRevealed(player.getUniqueId(), x, y, z);
            return false;
        }
        return !plugin.getBlockManager().isRevealed(player, x, y, z);
    }

}
