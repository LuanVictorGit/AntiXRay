# AntiXray

High-performance, packet-level Anti-Xray and entity occlusion protection for Spigot, Paper, and Folia servers.

AntiXray rewrites chunk and block packets on network threads before they are transmitted to clients, replacing hidden ores, dungeons, and valuable blocks with surrounding terrain blocks (stone, deepslate, netherrack, end stone) without altering world storage or placing fake blocks. In addition, an adaptive line-of-sight raycaster dynamically reveals exposed ores as players gain actual visual line of sight and conceals entities (players, mobs, minecarts) located behind solid walls from ESP and freecam cheats.

---

## 1. Project Overview & Current Status

- **Plugin Name:** AntiXray
- **Current Version:** `1.4.2`
- **Author:** `lHawk_`
- **Contact Discord:** https://minebuilders.com.br/discord
- **Status:** Production-Ready (Verified on Minecraft 26.3, Paper & Folia)

---

## 2. Platform & Version Compatibility

- **Supported Minecraft Versions:** Minecraft 1.16.5 through 26.3+
- **Supported Server Platforms:**
  - **Paper:** Fully supported (Native chunk rewriting & Paper entity tracking)
  - **Spigot:** Fully supported (Block/Chunk packet manipulation & sight calculation)
  - **Folia:** Fully supported (`folia-supported: true`, region-aware entity scheduling & concurrent chunk locks)
- **Required Java Version:** **Java 21 LTS** (Aligned with modern Spigot/Paper 26.3 runtime)

---

## 3. Dependencies & Installation

### Required Dependencies
- **PacketEvents** (Version 2.14.0 or newer): Required for packet interception, chunk palette re-encoding, and cross-version block state translation.

### Installation
1. Install PacketEvents in the server's `plugins/` directory.
2. Place `AntiXray-1.0.9.jar` into `plugins/`.
3. Start the server to generate `plugins/AntiXray/config.yml`.
4. Configure protected worlds in `config.yml` and execute `/antixray reload`.

---

## 4. Build System & Commands

The project uses Apache Maven configured with Java 21 release targeting:

```bash
# Clean, compile, execute unit tests and package release JAR
mvn clean package

# Run test suite
mvn test
```

Compiled artifact: `target/AntiXray-1.0.9.jar`

---

## 5. Project Architecture & Source Structure

```
src/main/java/com/lhawk/antixray/
├── AntiXray.java          # JavaPlugin entrypoint, listener registration, lifecycle
├── BlockManager.java      # High-concurrency O(1) chunk ore tracking and proximity revelation
├── ChunkManager.java      # PacketEvents chunk & bulk column parser, border occlusion cache
├── Command.java           # Command executor and tab completer (/antixray status & reload)
├── Compatibility.java     # Fast bit-packed block state classifier & material replacement mapper
├── Config.java            # Thread-safe configuration manager and world filter
├── LootSeeder.java       # Secure random loot seeds for unopened structure containers
├── Disguise.java         # Chunk-identical disguise for single block updates
├── EntityHider.java       # Adaptive motion-cached entity occlusion hider (Paper/Folia 1.21+)
├── MiningMonitor.java     # X-ray detector (hidden veins vs. filler blocks mined)
├── OreShuffler.java       # Optional anti "Ore Sim": moves enclosed veins once per chunk
├── PacketHandler.java     # PacketEvents send listener for chunk data & block change packets
└── Sight.java             # 3D DDA voxel grid raycaster with local occlusion caching
```

---

## 6. Implemented Features

1. **Non-Destructive Packet Obfuscation:** Replaces enclosed and unrevealed ores in outgoing chunk packets without placing fake ores or modifying world saves (only the optional ore shuffler below touches the world).
2. **Dynamic Line-of-Sight Proximity:** Exposed ores in caves remain masked by default and become visible only when within configurable proximity distance and having clear line-of-sight.
3. **Instant Interactive Reveal:** Automatically re-evaluates and reveals neighboring blocks upon block break, placement, piston movements, or explosions.
4. **Adaptive Entity Occlusion:** Automatically masks players, mobs, and minecarts hidden behind solid walls using a motion-cached 3D DDA raycaster.
5. **High-Concurrency O(1) Memory Model:** Replaces legacy array copies with concurrent key sets per chunk, eliminating data races between Netty packet threads and main/region threads.
6. **Block Entity Stripping (anti Storage-ESP):** Hidden chests, spawners and vaults are removed from the chunk packet's block entity list, and the packets that point at them (block entity data, chest lid / spawner block actions, spawner particles) are dropped until the player can see them.
7. **Anti "AntiAntiXray" / pick-block probes:** Block updates the server sends after dig or interaction probes are disguised too, and server-side pick block (1.21.4+) cannot select a hidden ore through a wall.
8. **Smart Disguise:** Each ore is disguised as the natural block next to it (tuff, granite, deepslate, netherrack...), so no lone stone block gives it away.
9. **X-Ray Detection:** Tracks how players mine; veins reached only through the player's own tunnel ("hidden veins") with too few filler blocks per vein trigger a staff alert (`antixray.notify`), console line and `alerts.log`. Catches texture packs, x-ray hacks and seed based ore finders.
10. **Long-Range Structures:** Chests, spawners, rails... are shown in line of sight from up to `long-range-distance` (48) blocks, ores from `proximity-distance` (16).
11. **Always in sync:** Line of sight is re-checked every 5 ticks (teleports, standing still), player data is kept per world, and chunks are re-sent to online players when the plugin is enabled or reloaded.
12. **Ore Shuffler (anti "Ore Sim", opt-in):** Seed based ore finders predict every ore of chunks generated with the default feature seeds. With `ore-shuffle.enabled`, each chunk is processed once (marked in its persistent data): veins completely enclosed in natural rock are moved as a whole to another enclosed spot of the same chunk, a few blocks up or down (deepslate/stone variant follows the new rock). Exposed veins and veins touching builds are never moved; veins on a chunk border wait until the neighbour chunk is loaded. Analysis runs on a worker thread, changes are applied on the chunk's thread after re-checking every block. Back up your region files first. Combine with Paper's `feature-seeds.generate-random-seeds-for-all: true` for new chunks. With `exposed-max-inhabited-seconds`, exposed veins (cave walls, water, lava) of chunks where players spent less than that time are moved too, to another exposed spot (or into the rock when there is none), skipping veins with a player within 48 blocks.
13. **Seed protection (anti SeedCrackerX / VeinSim):** `hide-seed-hash` replaces the seed hash of the login and respawn packets (SHA-256 of the seed, which crackers use to turn the 48 bits they get from structures into the full seed) with a value that is stable per world but unrelated to the seed. `randomize-loot-seeds` gives every unopened structure chest, barrel, suspicious block and chest minecart a secure random loot seed, so loot cannot be predicted from the seed. Together with the ore shuffler, knowing the seed no longer tells where the ores are.

---

## 7. Commands & Permissions

| Command | Permission | Default | Description |
| :--- | :--- | :--- | :--- |
| `/antixray` | `antixray.admin` | `op` | Displays plugin version and command help. |
| `/antixray status` | `antixray.admin` | `op` | Shows processed chunks, hidden blocks, hidden entities, and active tracked players. |
| `/antixray reload` | `antixray.admin` | `op` | Reloads `config.yml`, updates block tables and re-sends chunks to online players. |
| `/antixray check <player>` | `antixray.notify` | `op` | Mining analysis of a player in the detection window (veins, hidden veins, blocks per vein). |
| `/antixray alerts` | `antixray.notify` | `op` | Toggles x-ray alerts for yourself. |
| - | `antixray.exempt` | `false` | Never triggers x-ray alerts. |

---

## 8. Configuration (`config.yml`)

```yaml
# Worlds where AntiXray is active (world name or key, "*" for all worlds).
worlds:
  - world
  - world_nether
  - world_the_end

# Blocks hidden from players until they can actually see them.
# Use BLOCK=REPLACEMENT to choose what is shown instead.
hidden-blocks:
  - COAL_ORE
  - DEEPSLATE_COAL_ORE
  - IRON_ORE
  - DEEPSLATE_IRON_ORE
  - COPPER_ORE
  - DEEPSLATE_COPPER_ORE
  - GOLD_ORE
  - DEEPSLATE_GOLD_ORE
  - REDSTONE_ORE
  - DEEPSLATE_REDSTONE_ORE
  - LAPIS_ORE
  - DEEPSLATE_LAPIS_ORE
  - DIAMOND_ORE
  - DEEPSLATE_DIAMOND_ORE
  - EMERALD_ORE
  - DEEPSLATE_EMERALD_ORE
  - NETHER_GOLD_ORE
  - NETHER_QUARTZ_ORE
  - ANCIENT_DEBRIS
  - RAW_IRON_BLOCK
  - RAW_COPPER_BLOCK
  - RAW_GOLD_BLOCK
  - IRON_BLOCK
  - GOLD_BLOCK
  - DIAMOND_BLOCK
  - EMERALD_BLOCK
  - LAPIS_BLOCK
  - REDSTONE_BLOCK
  - NETHERITE_BLOCK
  - INFESTED_STONE=STONE
  - INFESTED_COBBLESTONE=COBBLESTONE
  - INFESTED_STONE_BRICKS=STONE_BRICKS
  - INFESTED_MOSSY_STONE_BRICKS=MOSSY_STONE_BRICKS
  - INFESTED_CRACKED_STONE_BRICKS=CRACKED_STONE_BRICKS
  - INFESTED_CHISELED_STONE_BRICKS=CHISELED_STONE_BRICKS
  - INFESTED_DEEPSLATE=DEEPSLATE
  - MOSSY_COBBLESTONE
  - SPAWNER=AIR
  - TRIAL_SPAWNER=AIR
  - VAULT=AIR
  - CHEST=AIR
  - TRAPPED_CHEST=AIR
  - RAIL=AIR
  - POWERED_RAIL=AIR
  - DETECTOR_RAIL=AIR
  - ACTIVATOR_RAIL=AIR
  - COBWEB=AIR

# Maximum distance (in blocks, up to 64) at which exposed hidden blocks are shown while in line of sight.
proximity-distance: 16
```

---

## 9. Performance & Concurrency Benchmarks

### 9.1. BlockManager O(1) Transition
- **Legacy Approach:** An unsorted `long[]` array was linearly searched and expanded with `Arrays.copyOf(..., length + 1)` under a coarse `synchronized(data)` monitor. Inserting 2,000 blocks into a chunk incurred $O(n^2)$ complexity (~2,000,000 element comparisons and array allocations).
- **Optimized Approach:** Replaced with concurrent chunk sets (`ConcurrentHashMap.newKeySet()`) and atomic chunk replacement in `PlayerData`. Lookups and insertions run in average $O(1)$ time with zero monitor lock contention.
- **Benchmark Outcome:** 2,000 block additions reduced from quadratic overhead to < 2ms without thread blocking.

### 9.2. EntityHider Adaptive Motion Caching
- **Legacy Approach:** Executed 9 full 3D DDA raycasts (center + 8 bounding box corners) per tracked entity every 2 ticks (10Hz), even if neither player nor entity had moved. For 50 entities, this incurred 450 raycasts per 100ms (2,250 raycasts/second per player).
- **Optimized Approach:**
  - Implemented spatial motion threshold caching (`0.15` block delta). Stationary entities skip raycasts for 6–10 checks (0.6–1.0s).
  - Reordered raycast hierarchy (Center -> Head -> Feet -> Corners) with immediate early-exit upon the first clear ray. Over 80% of visible entities return on raycast #1.
  - Hoisted player eye location retrieval out of the entity iteration loop.
- **Raycast Reduction:** Achieves **80% to 92% fewer raycasts** across standard gameplay scenarios while preserving 100% occlusion accuracy.

---

## 10. Development Constraints & Coding Standards

1. **Zero Comments in Source Code:** Source code must remain completely comment-free and JavaDoc-free per project guidelines.
2. **Thread Safety:** PacketEvents handlers execute concurrently on Netty network worker threads. All shared state access across `BlockManager` and `ChunkManager` must use concurrent collections or atomic wrappers.
3. **Folia Safe Scheduling:** Entity checks rely on Paper/Folia entity schedulers (`EntityScheduler.runAtFixedRate`) and region ownership checks (`isOwnedByCurrentRegion`). Never execute cross-region world mutations.
4. **SemVer Compliance:** Version numbers must be bumped across `pom.xml`, `plugin.yml`, and documentation synchronously with changes.

---

## 11. Version History

- **v1.4.2** (Current)
  - Ore blocks players place (silk touch) are recorded in the chunk (`antixray:placed_ores`): a vein with one of them is never moved or removed, and no vein lands on one, so a wall or pile of ores in a build is never taken for a cave vein.
- **v1.4.1**
  - A vein that touches only natural blocks and no plain rock (a pocket of bedrock, clay, gravel) is no longer taken for a build.
- **v1.4.0**
  - **Seed spots:** `plugins/AntiXray/seed-spots/<world>.bin` lists the ore cells of the chunks generated before feature-seeds were randomised, extracted with `tools/SeedSpotsExtract.java` from a copy of the region files taken before the first shuffle (`java tools/SeedSpotsExtract.java <region dir> <world>.bin diamond_ore,deepslate_diamond_ore,...`). No ore is ever moved into one of those cells, and every time a chunk loads, an ore found on one is moved away (or turned into the rock clients were shown when there is no room), even in chunks shuffled before. Loaded in the background (~1 s for 176k chunks); `/antixray status` shows the counts. The file is a map of the original ores: never publish it.
  - Real server, six old regions (coal still on its seed spot proves they are old): 0/1353 diamonds on a seed-predicted spot (was 0.9–2.3% after 1.3.x, the same chance as any rock at that depth).
- **v1.3.8**
  - New chunk marker (`ores_shuffled_3`): one more pass under the 1.3.7 rules.
- **v1.3.7**
  - `exposed-max-inhabited-seconds: -1` moves cave veins in every chunk; a vein an online player currently sees (revealed) or that has a player within 20 blocks is left alone. `surface-max-inhabited-seconds` (30) keeps the sandstone/terracotta rule separate.
  - A vein never lands where an ore was when the pass started, so on a first pass no diamond ends up on a seed-predicted spot by chance. Real server, two old frequented regions shuffled with 1.3.7: 0/210 and 0/249 diamonds at seed-predicted spots.
- **v1.3.6**
  - Natural blocks players also build with (sand, sandstone, terracotta, obsidian, glowstone, ice, grass, moss, amethyst...: `ore-shuffle.natural-surface`) only count as natural in chunks nobody has stayed near, so ore blocks placed in such walls are never moved.
  - A plan made with nobody near is re-planned when a player arrives before it is applied (teleport), so the strict "nothing visible changes" rule always applies to chunks a client may have.
- **v1.3.5**
  - Veins touching moss, sculk, mud, amethyst, sand, terracotta, ice... (lush caves, deep dark, geodes, badlands) are no longer mistaken for builds; see-through cave blocks (sculk veins, glow lichen, dripstone, plants, amethyst buds) count as openings. New chunk marker (`ores_shuffled_2`): every chunk gets one more pass. Real server, two old regions: diamonds at seed-predicted spots 5.9% / 7.6% before, 1.4% / 1.1% after (the rest: cave veins players may have seen, and chance).
- **v1.3.4**
  - The "nothing visible changes" rule only applies when a player is within view distance of the chunk (only a client that already had it could compare); otherwise any destination is used, so fewer veins are left without a spot.
- **v1.3.3**
  - A vein moved in a chunk clients already have updates the disguise cache, so a probe on its new place answers the rock the client sees (bot test: 21/25 probes leaked with 1.3.2, 0 with 1.3.3).
  - Disguise cache grows with the players online (no eviction of loaded chunks); the view's hidden block list is rebuilt on `/antixray reload`.
  - `/antixray status` shows veins left without a spot.
- **v1.3.2**
  - Probe hardening: a block update for a hidden ore is answered in the same packet with the exact block the chunk packet showed (ChunkManager keeps, per chunk, the disguises that differ from the default), so probes see neither a different block nor a delay. Bot test: stone and hidden-ore probes answered in the same order and instant, ore shown as the chunk's granite.
  - Ore shuffler leaves no trace in chunk diffs: the old place gets exactly the block clients were shown there, and a move is only taken if every block within 2 still shows the same thing (simulated with the same disguise rule). Bot test: 162 rock changes visible when chunks are re-sent with 1.3.1, 0 with 1.3.2.
  - Shuffler updates are muted only for the exact block state it set, for 2 s (a block broken there meanwhile is sent normally).
  - Before moving, the shuffler re-checks in the world that the vein and its new place are still surrounded by natural blocks.
- **v1.3.1**
  - Fix (crash): on Spigot/Paper `runAtChunk` ran the task on the calling thread, so the ore shuffler (since 1.2.0) changed blocks from its worker thread; this could crash the server in `ServerChunkCache.broadcastChangedChunks`. Tasks from other threads now go to the main thread.
  - Fix (leak): block updates made by the ore shuffler are no longer broadcast to players who already have the chunk (they told a client which hidden blocks just became ores). Bot test on freshly sent chunks: 15,384 rock/ore updates with 1.3.0, 0 with 1.3.1.
  - Fix (probe leak): a block update for a hidden ore now shows exactly the disguise the chunk packet used (same neighbour rule, computed on the block's thread a tick later) instead of stone/deepslate by height, so probing clients cannot spot ores by comparing both.
  - Seed hash sent to clients is SHA-256(secret, world name): no longer derived from the real hash.
  - Exposed veins are only left alone with a player within 20 blocks (was 48), and such chunks are retried on their next load.
  - Loot seeds: containers only (mobs were counted).
  - Default storage list adds furnaces, blast furnaces, smokers, droppers, dispensers, crafters, hoppers and brewing stands (anti Storage ESP).
- **v1.3.0**
  - Seed hash hidden from clients (`hide-seed-hash`, on by default): login/respawn packets carry hash XOR a secret kept in `seed-mask`.
  - Loot seeds of unopened structure containers and chest minecarts randomised once per chunk (`randomize-loot-seeds`, on by default).
  - Ore shuffler: exposed veins moved too in chunks nobody stayed near (`exposed-max-inhabited-seconds`); exposed veins without a free cave wall go into the rock; up to 120 placement attempts (was 40); chunks shuffled by 1.2.x get one more pass. Real server seed test: diamonds at seed-predicted spots 267/267 → 0/267 (fresh chunks) and 13 → 3 in chunks already shuffled by 1.2.x.
  - `/antixray status` shows exposed veins moved, loot seeds randomised and whether the seed hash is hidden.
- **v1.2.2**
  - `/antixray status` shows the ore shuffler's main thread cost (chunk copy + block changes, ms per second).
- **v1.2.1**
  - Ore shuffle journal is optional (`ore-shuffle.journal`, off by default): it took about 20 KB per chunk.
- **v1.2.0**
  - Ore Shuffler (`ore-shuffle` section, off by default): moves enclosed veins once per chunk so "Ore Sim" style seed predictions miss them in old chunks. Tested with a real server seed: 267/267 diamonds at predicted spots before, only exposed veins left after (13/267, all in veins touching air).
  - `/antixray status` shows shuffled chunks, moved veins and queue.
- **v1.1.7**
  - Universal reveal no longer drops openings far from the player (an ore exposed while nobody was near is tracked for whoever comes later); queue skipped when `proximity-distance` is 0.
- **v1.1.6**
  - Universal reveal: any block the server sends as open (air, fluid, partial block) queues its neighbours for a line of sight check, so ores exposed by /setblock, WorldEdit, lit TNT, fluids or other plugins appear when seen (de-duplicated, capped per player).
  - Fix: full opaque blocks that Bukkit reports as see-through because they do not conduct redstone (TNT, observers, pistons, glowstone, sea lanterns, redstone lamps/blocks, froglights...) now block sight, so x-ray cannot see through them.
- **v1.1.5**
  - Fix: a run that skips long-range blocks forces another run on the next tick, so chests/storage between the ore and long-range distances always appear for a player standing still after a teleport.
  - Debug text only built when `debug` is on; chunk border cache raised to 6144 chunks per world.
- **v1.1.4**
  - Storage blocks hidden by default: barrels, ender chests, shulker boxes and copper chests (block entities stripped).
  - Mineral blocks, mossy cobblestone and storage moved to the long-range list; `long-range-distance` 64; far blocks checked every other run.
  - Ores whose open side faces a chunk not sent yet are tracked as exposed (no more ores in plain sight stuck as stone).
  - Falling sand/gravel, endermen, fire and fading blocks reveal the ores they expose.
  - Detection counts filler at any height by default (`filler-max-y: 320`), avoiding false alerts on mountain emeralds.
  - `debug` option (logs reveal decisions).
- **v1.1.3**
  - `/antixray status` shows the measured cost: ms per chunk (network threads) and line of sight ms per second (main thread).
- **v1.1.2**
  - Line of sight re-checked every 5 ticks, so blocks in plain sight appear after teleports even when standing still.
  - Player data kept per world (chunks of the new world can arrive before the world change event).
  - Chunks re-sent to online players on enable/reload.
  - Long-range reveal for chests, spawners and rails (`long-range-distance`, `long-range-blocks`).
- **v1.1.0**
  - Block entity stripping and leak packet filtering (block entity data, block action, spawner effects).
  - Server-side pick block protection.
  - Smart disguise with the surrounding natural block; palette skip for sections without hidden blocks.
  - X-ray detection with staff alerts, `/antixray check`, `/antixray alerts`, `alerts.log`.
  - Configurable MiniMessage messages, `*` wildcards in `hidden-blocks`, occlusion from the game's own block data.
- **v1.0.9**
  - Upgraded build toolchain to Java 21 LTS release target for full Spigot 26.3 compatibility.
  - Replaced $O(n^2)$ array reallocation in `BlockManager` with thread-safe $O(1)$ chunk concurrent sets.
  - Eliminated data races and coarse monitor locks in `BlockManager` across Netty and server threads.
  - Optimized `EntityHider` with adaptive motion caching, hierarchical raycast early exit, and allocation hoisting, cutting raycast load by >80%.
  - Added JUnit 5 automated test suite covering coordinate packing, concurrent state mutation, and algorithmic benchmarks.
- **v1.0.8**
  - Added entity occlusion behind walls for Paper and Folia 1.21+.
  - Added English configuration explanations.
- **v1.0.7**
  - Added line-of-sight raycasting for exposed ores.
- **v1.0.6**
  - Added structure hiding (spawners, vaults, chests).
- **v1.0.0**
  - Initial multi-version PacketEvents Anti-Xray release.
