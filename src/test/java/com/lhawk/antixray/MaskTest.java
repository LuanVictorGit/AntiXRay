package com.lhawk.antixray;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.BitSet;

class MaskTest {

    @Test
    void theMaskCoversWholeSectionsWellBelowTheGround() {
        // Ground at 64, 24 blocks of margin: the last covered block is the top of the section ending at 31.
        assertEquals(31, Mask.sectionTop(64, 24));
        assertEquals(15, Mask.sectionTop(49, 24));
        assertEquals(-17, Mask.sectionTop(8, 24));
        assertEquals(15, Mask.sectionTop(54, 24));
    }

    @Test
    void onlyPlayersNearAndLowEnoughSeeTheRealChunk() {
        assertTrue(Mask.mustReveal(8, 40, 8, 0, 0, 31, 16, 4));
        assertFalse(Mask.mustReveal(8, 64, 8, 0, 0, 31, 16, 4));
        assertTrue(Mask.mustReveal(8, -30, 8, 4, 0, 31, 16, 4));
        assertFalse(Mask.mustReveal(8, -30, 8, 5, 0, 31, 16, 4));
    }

    @Test
    void lightIsZeroedOnlyInCoveredSections() {
        BitSet mask = new BitSet();
        mask.set(1);
        mask.set(3);
        mask.set(12);
        byte[][] arrays = new byte[3][];
        for (int i = 0; i < arrays.length; i++) {
            arrays[i] = new byte[2048];
            Arrays.fill(arrays[i], (byte) 0x77);
        }
        // World from -64: bit 1 is the section at -64, bit 3 at -32, bit 12 at 112.
        assertTrue(Mask.blank(mask, arrays, -17, -4));
        assertArrayEquals(new byte[2048], arrays[0]);
        assertArrayEquals(new byte[2048], arrays[1]);
        assertEquals((byte) 0x77, arrays[2][0]);
    }

    @Test
    void oneCaveMouthDoesNotLowerTheGroundOfAChunk() {
        int[] heights = new int[256];
        Arrays.fill(heights, 70);
        for (int i = 0; i < 40; i++) heights[i] = -40;
        assertEquals(70, TerrainIndex.ground(heights));
    }

    @Test
    void aChunkThatIsMostlyOpenPitCountsAsDeep() {
        int[] heights = new int[256];
        Arrays.fill(heights, 70);
        for (int i = 0; i < 100; i++) heights[i] = -40;
        assertEquals(-40, TerrainIndex.ground(heights));
    }
}
