package com.lhawk.antixray;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OreShufflerTest {

    private static final int H = 32;

    private static Config.Shuffle settings() {
        Config.Shuffle s = new Config.Shuffle();
        s.enabled = true;
        s.maxYShift = 6;
        s.ores = EnumSet.of(Material.DIAMOND_ORE, Material.DEEPSLATE_DIAMOND_ORE, Material.GOLD_ORE);
        s.fillers = EnumSet.of(Material.STONE, Material.DEEPSLATE, Material.TUFF);
        s.natural = EnumSet.of(Material.BEDROCK, Material.GRAVEL, Material.COAL_ORE);
        return s;
    }

    private static Material[] rock(Material filler) {
        Material[] grid = new Material[16 * 16 * H];
        Arrays.fill(grid, filler);
        return grid;
    }

    private static int count(Material[] grid, Material m) {
        int n = 0;
        for (Material g : grid) if (g == m) n++;
        return n;
    }

    @Test
    void enclosedVeinIsMovedWholeToAnEnclosedSpot() {
        Material[] grid = rock(Material.STONE);
        int[][] vein = {{7, 10, 7}, {8, 10, 7}, {8, 11, 7}};
        for (int[] c : vein) grid[OreShuffler.index(c[0], c[1], c[2])] = Material.DIAMOND_ORE;
        List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(42), settings());
        assertEquals(1, moves.size());
        assertEquals(3, count(grid, Material.DIAMOND_ORE));
        for (int[] c : vein) assertEquals(Material.STONE, grid[OreShuffler.index(c[0], c[1], c[2])]);
        // Every new ore block only touches rock or its own vein.
        for (int i = 0; i < grid.length; i++) {
            if (grid[i] != Material.DIAMOND_ORE) continue;
            int x = i & 15, z = (i >> 4) & 15, y = i >> 8;
            for (int[] off : Sight.OFFSETS) {
                Material n = grid[OreShuffler.index(x + off[0], y + off[1], z + off[2])];
                assertTrue(n == Material.STONE || n == Material.DIAMOND_ORE);
            }
        }
    }

    @Test
    void exposedBorderOrBuiltAroundVeinsStay() {
        Material[] grid = rock(Material.STONE);
        grid[OreShuffler.index(5, 10, 5)] = Material.DIAMOND_ORE;
        grid[OreShuffler.index(5, 11, 5)] = Material.AIR;            // cave above: exposed
        grid[OreShuffler.index(3, 12, 9)] = Material.GOLD_ORE;        // next to air
        grid[OreShuffler.index(3, 13, 9)] = Material.CAVE_AIR;
        grid[OreShuffler.index(10, 14, 10)] = Material.DIAMOND_ORE;
        grid[OreShuffler.index(11, 14, 10)] = Material.OAK_PLANKS;    // next to a build
        List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(7), settings());
        assertTrue(moves.isEmpty());
        assertEquals(Material.DIAMOND_ORE, grid[OreShuffler.index(5, 10, 5)]);
        assertEquals(Material.GOLD_ORE, grid[OreShuffler.index(3, 12, 9)]);
        assertEquals(Material.DIAMOND_ORE, grid[OreShuffler.index(10, 14, 10)]);
    }

    @Test
    void veinOnBedrockOrChunkBorderIsPlannedWithOutsideChecks() {
        Material[] grid = rock(Material.DEEPSLATE);
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) grid[OreShuffler.index(x, 1, z)] = Material.BEDROCK;
        grid[OreShuffler.index(6, 2, 6)] = Material.DEEPSLATE_DIAMOND_ORE;   // sits on bedrock
        grid[OreShuffler.index(0, 12, 9)] = Material.DEEPSLATE_DIAMOND_ORE;  // chunk border
        List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(11), settings());
        assertEquals(2, moves.size());
        int withOutside = 0;
        for (OreShuffler.Move m : moves) if (!m.outside.isEmpty()) withOutside++;
        assertEquals(1, withOutside);
        assertEquals(2, count(grid, Material.DEEPSLATE_DIAMOND_ORE));
    }

    @Test
    void oreTakesTheVariantOfItsNewRock() {
        assertEquals(Material.DEEPSLATE_DIAMOND_ORE, OreShuffler.variantFor(Material.DIAMOND_ORE, Material.DEEPSLATE));
        assertEquals(Material.DIAMOND_ORE, OreShuffler.variantFor(Material.DEEPSLATE_DIAMOND_ORE, Material.STONE));
        assertEquals(Material.ANCIENT_DEBRIS, OreShuffler.variantFor(Material.ANCIENT_DEBRIS, Material.NETHERRACK));
        Material[] grid = rock(Material.DEEPSLATE);
        grid[OreShuffler.index(8, 12, 8)] = Material.DIAMOND_ORE;
        OreShuffler.plan(grid, H, -64, new SplittableRandom(3), settings());
        assertEquals(1, count(grid, Material.DEEPSLATE_DIAMOND_ORE));
        assertEquals(0, count(grid, Material.DIAMOND_ORE));
    }

    @Test
    void positionsAreUnpredictable() {
        Material[] a = rock(Material.STONE);
        Material[] b = rock(Material.STONE);
        a[OreShuffler.index(8, 12, 8)] = Material.DIAMOND_ORE;
        b[OreShuffler.index(8, 12, 8)] = Material.DIAMOND_ORE;
        OreShuffler.plan(a, H, -64, new SplittableRandom(1), settings());
        OreShuffler.plan(b, H, -64, new SplittableRandom(2), settings());
        assertFalse(Arrays.equals(a, b));
    }

    /** A cave (air) tunnel along x at y 10..11, z 7..8 through the whole chunk. */
    private static Material[] withCave() {
        Material[] grid = rock(Material.STONE);
        for (int x = 0; x < 16; x++) for (int y = 10; y <= 11; y++) for (int z = 7; z <= 8; z++)
            grid[OreShuffler.index(x, y, z)] = Material.CAVE_AIR;
        return grid;
    }

    @Test
    void exposedVeinStaysWithoutExposedPass() {
        Material[] grid = withCave();
        grid[OreShuffler.index(5, 9, 7)] = Material.DIAMOND_ORE; // floor of the cave
        List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(5), settings(), false, true, false);
        assertTrue(moves.isEmpty());
        assertEquals(Material.DIAMOND_ORE, grid[OreShuffler.index(5, 9, 7)]);
    }

    @Test
    void exposedVeinMovesToAnotherCaveWall() {
        for (long seed = 1; seed <= 20; seed++) {
            Material[] grid = withCave();
            grid[OreShuffler.index(5, 9, 7)] = Material.DIAMOND_ORE;
            grid[OreShuffler.index(5, 8, 7)] = Material.DIAMOND_ORE;
            List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(seed), settings(), false, false, true);
            assertEquals(1, moves.size(), "seed " + seed);
            assertTrue(moves.get(0).exposed);
            assertEquals(Material.STONE, grid[OreShuffler.index(5, 9, 7)]);
            assertEquals(Material.STONE, grid[OreShuffler.index(5, 8, 7)]);
            assertEquals(2, count(grid, Material.DIAMOND_ORE));
            // Still a cave ore: touches the cave, and nothing but rock, cave or its own vein.
            int open = 0;
            for (int i = 0; i < grid.length; i++) {
                if (grid[i] != Material.DIAMOND_ORE) continue;
                int x = i & 15, z = (i >> 4) & 15, y = i >> 8;
                for (int[] off : Sight.OFFSETS) {
                    Material n = grid[OreShuffler.index(x + off[0], y + off[1], z + off[2])];
                    if (n == Material.CAVE_AIR) open++;
                    else assertTrue(n == Material.STONE || n == Material.DIAMOND_ORE);
                }
            }
            assertTrue(open > 0);
        }
    }

    @Test
    void exposedVeinNextToABuildStays() {
        Material[] grid = withCave();
        grid[OreShuffler.index(5, 9, 7)] = Material.DIAMOND_ORE;
        grid[OreShuffler.index(4, 9, 7)] = Material.TORCH; // someone was here
        List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(9), settings(), false, true, true);
        assertTrue(moves.isEmpty());
    }

    @Test
    void exposedVeinWithoutAFreeCaveWallGoesIntoTheRock() {
        Material[] grid = rock(Material.STONE);
        grid[OreShuffler.index(7, 12, 7)] = Material.DIAMOND_ORE;
        grid[OreShuffler.index(7, 13, 7)] = Material.CAVE_AIR; // a single air pocket: its only wall is the ore
        List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(4), settings(), false, true, true);
        assertEquals(1, moves.size());
        assertTrue(moves.get(0).exposed);
        assertEquals(Material.STONE, grid[OreShuffler.index(7, 12, 7)]);
        assertEquals(1, count(grid, Material.DIAMOND_ORE));
    }

    @Test
    void clientsSeeNoDifferenceBeforeAndAfterTheShuffle() {
        int moved = 0;
        for (long seed = 1; seed <= 30; seed++) {
            SplittableRandom r = new SplittableRandom(seed * 7919);
            Material[] grid = rock(Material.STONE);
            // Mixed rock: blobs of tuff, granite and deepslate, a few caves and many small veins.
            Material[] rocks = {Material.TUFF, Material.GRANITE, Material.DEEPSLATE};
            for (int b = 0; b < 40; b++) {
                int cx = r.nextInt(16), cy = r.nextInt(H), cz = r.nextInt(16), rad = 1 + r.nextInt(3);
                Material m = rocks[r.nextInt(rocks.length)];
                for (int y = Math.max(0, cy - rad); y <= Math.min(H - 1, cy + rad); y++)
                    for (int z = Math.max(0, cz - rad); z <= Math.min(15, cz + rad); z++)
                        for (int x = Math.max(0, cx - rad); x <= Math.min(15, cx + rad); x++)
                            grid[OreShuffler.index(x, y, z)] = m;
            }
            for (int c = 0; c < 3; c++) {
                int cy = 2 + r.nextInt(H - 4), cz = 1 + r.nextInt(14);
                for (int x = 0; x < 16; x++) grid[OreShuffler.index(x, cy, cz)] = Material.CAVE_AIR;
            }
            for (int v = 0; v < 25; v++) {
                int x = 1 + r.nextInt(14), y = 1 + r.nextInt(H - 2), z = 1 + r.nextInt(14);
                if (grid[OreShuffler.index(x, y, z)] == Material.CAVE_AIR) continue;
                grid[OreShuffler.index(x, y, z)] = r.nextBoolean() ? Material.DIAMOND_ORE : Material.GOLD_ORE;
                if (r.nextBoolean() && grid[OreShuffler.index(x, y + 1, z)] != Material.CAVE_AIR)
                    grid[OreShuffler.index(x, y + 1, z)] = grid[OreShuffler.index(x, y, z)];
            }
            Config.Shuffle s = settings();
            s.fillers = EnumSet.of(Material.STONE, Material.DEEPSLATE, Material.TUFF, Material.GRANITE);
            OreShuffler.View before = OreShuffler.View.simple(s);
            before.start(grid, -64);
            Material[] shown = new Material[grid.length];
            for (int i = 0; i < grid.length; i++) shown[i] = before.seen(grid, i);
            OreShuffler.View view = OreShuffler.View.simple(s);
            List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(seed), s, false, true, true, view);
            moved += moves.size();
            OreShuffler.View after = OreShuffler.View.simple(s);
            after.start(grid, -64);
            for (int i = 0; i < grid.length; i++) {
                assertEquals(shown[i], after.seen(grid, i), "seed " + seed + " block " + i);
            }
        }
        assertTrue(moved > 50, "veins moved: " + moved);
    }

    @Test
    void veinsTouchingCaveBlocksAreMovedToo() {
        Config.Shuffle s = settings();
        s.natural = EnumSet.of(Material.BEDROCK, Material.MOSS_BLOCK, Material.SCULK);
        Material[] grid = rock(Material.DEEPSLATE);
        grid[OreShuffler.index(6, 10, 6)] = Material.DEEPSLATE_DIAMOND_ORE;
        grid[OreShuffler.index(6, 9, 6)] = Material.SCULK;          // deep dark floor under it: still enclosed
        grid[OreShuffler.index(9, 12, 9)] = Material.DEEPSLATE_DIAMOND_ORE;
        grid[OreShuffler.index(9, 13, 9)] = Material.MOSS_BLOCK;     // lush cave
        List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(13), s);
        assertEquals(2, moves.size());
        assertEquals(Material.DEEPSLATE, grid[OreShuffler.index(6, 10, 6)]);
        assertEquals(Material.DEEPSLATE, grid[OreShuffler.index(9, 12, 9)]);
    }

    @Test
    void oreBehindSculkVeinCountsAsExposed() {
        Material[] grid = rock(Material.DEEPSLATE);
        grid[OreShuffler.index(6, 10, 6)] = Material.DEEPSLATE_DIAMOND_ORE;
        grid[OreShuffler.index(6, 11, 6)] = Material.SCULK_VEIN;     // see-through: the ore is visible
        assertTrue(OreShuffler.plan(grid, H, -64, new SplittableRandom(3), settings(), false, true, false).isEmpty());
        assertEquals(1, OreShuffler.plan(grid, H, -64, new SplittableRandom(3), settings(), false, false, true).size());
    }

    @Test
    void oreInASandstoneWallOfAFrequentedChunkStays() {
        Config.Shuffle s = settings();
        s.natural = EnumSet.of(Material.BEDROCK, Material.SANDSTONE);
        s.naturalSurface = EnumSet.of(Material.SANDSTONE);
        Material[] grid = rock(Material.STONE);
        grid[OreShuffler.index(7, 12, 7)] = Material.DIAMOND_ORE;
        grid[OreShuffler.index(7, 13, 7)] = Material.SANDSTONE;
        OreShuffler.View frequented = OreShuffler.View.simple(s);
        frequented.allowSurface = false;
        assertTrue(OreShuffler.plan(grid, H, -64, new SplittableRandom(5), s, false, true, true, frequented).isEmpty());
        OreShuffler.View untouched = OreShuffler.View.simple(s);
        assertEquals(1, OreShuffler.plan(grid, H, -64, new SplittableRandom(5), s, false, true, true, untouched).size());
    }

    @Test
    void noOreEndsUpWhereAnOreWasBefore() {
        for (long seed = 1; seed <= 20; seed++) {
            SplittableRandom r = new SplittableRandom(seed);
            Material[] grid = rock(Material.STONE);
            for (int v = 0; v < 40; v++) {
                grid[OreShuffler.index(1 + r.nextInt(14), 1 + r.nextInt(H - 2), 1 + r.nextInt(14))] = Material.DIAMOND_ORE;
            }
            Material[] before = grid.clone();
            int moved = OreShuffler.plan(grid, H, -64, new SplittableRandom(seed), settings()).size();
            assertTrue(moved > 0);
            for (int i = 0; i < grid.length; i++) {
                if (before[i] == Material.DIAMOND_ORE) assertEquals(Material.STONE, grid[i], "seed " + seed + " block " + i);
            }
        }
    }

    private static int[] spots(java.util.List<Integer> cells, int minY) {
        int[] out = new int[cells.size()];
        for (int k = 0; k < out.length; k++) {
            int c = cells.get(k);
            out[k] = (((c >> 8) + minY) << 8) | (c & 255);
        }
        return out;
    }

    @Test
    void oresOnSeedSpotsMoveAndNothingLandsOnOne() {
        for (long seed = 1; seed <= 20; seed++) {
            SplittableRandom r = new SplittableRandom(seed);
            Material[] grid = rock(Material.STONE);
            java.util.List<Integer> seedCells = new java.util.ArrayList<Integer>();
            // Vacated seed spots (rock now) and a few ores still on their seed spot.
            for (int k = 0; k < 300; k++) seedCells.add(OreShuffler.index(1 + r.nextInt(14), 1 + r.nextInt(H - 2), 1 + r.nextInt(14)));
            java.util.List<Integer> onSpot = new java.util.ArrayList<Integer>();
            for (int k = 0; k < 5; k++) {
                int c = seedCells.get(k);
                grid[c] = Material.DIAMOND_ORE;
                onSpot.add(c);
            }
            java.util.List<Integer> elsewhere = new java.util.ArrayList<Integer>();
            for (int k = 0; k < 20; k++) {
                int c = OreShuffler.index(1 + r.nextInt(14), 1 + r.nextInt(H - 2), 1 + r.nextInt(14));
                if (seedCells.contains(c) || grid[c] != Material.STONE) continue;
                grid[c] = Material.GOLD_ORE;
                elsewhere.add(c);
            }
            Config.Shuffle s = settings();
            OreShuffler.View view = OreShuffler.View.simple(s);
            view.seedSpots(spots(seedCells, -64), -64, H, true);
            OreShuffler.plan(grid, H, -64, new SplittableRandom(seed), s, false, true, true, view);
            for (int c : seedCells) assertFalse(s.ores.contains(grid[c]), "seed " + seed + " cell " + c);
            // Only the veins on a seed spot were planned (gold that is not on one stays).
            for (int c : elsewhere) {
                boolean touches = false;
                for (int[] off : Sight.OFFSETS) {
                    int x = (c & 15) + off[0], y = (c >> 8) + off[1], z = ((c >> 4) & 15) + off[2];
                    if (onSpot.contains(OreShuffler.index(x, y, z))) touches = true;
                }
                if (!touches) assertEquals(Material.GOLD_ORE, grid[c]);
            }
        }
    }

    @Test
    void oreOnASeedSpotWithNoRoomIsTurnedIntoRock() {
        Material[] grid = rock(Material.STONE);
        int c = OreShuffler.index(7, 10, 7);
        grid[c] = Material.DIAMOND_ORE;
        java.util.List<Integer> all = new java.util.ArrayList<Integer>();
        for (int i = 0; i < grid.length; i++) all.add(i); // every cell is a seed spot: nowhere to go
        Config.Shuffle s = settings();
        OreShuffler.View view = OreShuffler.View.simple(s);
        view.seedSpots(spots(all, -64), -64, H, true);
        List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(3), s, false, true, true, view);
        assertEquals(1, moves.size());
        assertTrue(moves.get(0).removed);
        assertEquals(Material.STONE, grid[c]);
        assertEquals(0, count(grid, Material.DIAMOND_ORE));
    }

    @Test
    void oreOnASeedSpotInsideBedrockOrClayIsTakenAway() {
        Config.Shuffle s = settings();
        s.natural = EnumSet.of(Material.BEDROCK, Material.CLAY);
        for (Material around : new Material[] {Material.BEDROCK, Material.CLAY}) {
            Material[] grid = rock(Material.DEEPSLATE);
            int c = OreShuffler.index(7, 1, 7);
            for (int[] off : Sight.OFFSETS) grid[OreShuffler.index(7 + off[0], 1 + off[1], 7 + off[2])] = around;
            grid[c] = Material.DEEPSLATE_DIAMOND_ORE;
            OreShuffler.View view = OreShuffler.View.simple(s);
            view.seedSpots(spots(java.util.Collections.singletonList(c), -64), -64, H, true);
            List<OreShuffler.Move> moves = OreShuffler.plan(grid, H, -64, new SplittableRandom(9), s, false, true, true, view);
            assertEquals(1, moves.size(), around.name());
            assertFalse(s.ores.contains(grid[c]), around.name());
        }
    }

    @Test
    void oreAPlayerPlacedIsNeverMoved() {
        Config.Shuffle s = settings();
        Material[] grid = rock(Material.STONE);
        int c = OreShuffler.index(7, 10, 7);
        grid[c] = Material.DIAMOND_ORE;
        OreShuffler.View view = OreShuffler.View.simple(s);
        int[] cell = spots(java.util.Collections.singletonList(c), -64);
        view.seedSpots(cell, -64, H, false); // even on a seed spot
        view.placed(cell, -64, H);
        assertEquals(0, OreShuffler.plan(grid, H, -64, new SplittableRandom(4), s, false, true, true, view).size());
        assertEquals(Material.DIAMOND_ORE, grid[c]);
    }
}
