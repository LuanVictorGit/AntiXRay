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
}
