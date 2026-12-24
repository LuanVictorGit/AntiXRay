package com.lhawk.antixray;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An ore at (0,0,0) in solid rock, with a shaft above it filled with air, water or lava. */
class SightTest {

    private final Map<Long, Byte> open = new HashMap<Long, Byte>();

    private Sight sight() {
        return new Sight((x, y, z) -> open.getOrDefault(BlockManager.pack(x, y, z), Sight.SOLID),
            new Sight.Liquids(6, 24, 1, 5));
    }

    /** Fills the shaft above the ore from y=1 to the given height and returns the eye height above it. */
    private double shaft(int height, byte kind) {
        for (int y = 1; y <= height; y++) set(0, y, 0, kind);
        set(0, height + 1, 0, Sight.OPEN);
        set(0, height + 2, 0, Sight.OPEN);
        return height + 2.5;
    }

    private void set(int x, int y, int z, byte kind) {
        open.put(BlockManager.pack(x, y, z), kind);
    }

    private int look(double eyeY, boolean longRange) {
        return sight().visibility(0.5, eyeY, 0.5, 0, 0, 0, longRange);
    }

    @Test
    void oreAtTheBottomOfAnEmptyShaftIsSeen() {
        assertEquals(Sight.VISIBLE, look(shaft(8, Sight.OPEN), false));
    }

    @Test
    void lavaHidesTheOreUnderIt() {
        assertEquals(Sight.NOT_VISIBLE, look(shaft(1, Sight.LAVA), false));
        assertEquals(Sight.NOT_VISIBLE, look(shaft(1, Sight.LAVA), true));
    }

    @Test
    void anOreThatOnlyTouchesLavaStaysTracked() {
        set(1, 0, 0, Sight.LAVA);
        assertEquals(Sight.NOT_VISIBLE, look(5.5, false));
    }

    @Test
    void aThinLavaLayerCoversTheOreUnderIt() {
        assertEquals(Sight.NOT_VISIBLE, look(shaft(1, Sight.SHALLOW_LAVA), false));
    }

    @Test
    void aThinLavaLayerBesideTheOreDoesNotHideItFromThatSide() {
        set(1, 0, 0, Sight.SHALLOW_LAVA);
        set(2, 0, 0, Sight.OPEN);
        assertEquals(Sight.VISIBLE, sight().visibility(2.5, 0.5, 0.5, 0, 0, 0, false));
    }

    @Test
    void shallowWaterDoesNotHide() {
        assertEquals(Sight.VISIBLE, look(shaft(5, Sight.WATER), false));
    }

    @Test
    void deepWaterHidesOresButNotYetChests() {
        double eye = shaft(8, Sight.WATER);
        assertEquals(Sight.NOT_VISIBLE, look(eye, false));
        assertEquals(Sight.VISIBLE, look(eye, true));
    }

    @Test
    void veryDeepWaterHidesChestsToo() {
        assertEquals(Sight.NOT_VISIBLE, look(shaft(26, Sight.WATER), true));
    }

    @Test
    void insideLavaOnlyTheNearestBlockIsSeen() {
        for (int y = 1; y <= 4; y++) set(0, y, 0, Sight.LAVA);
        assertEquals(Sight.VISIBLE, look(1.5, false));
        assertEquals(Sight.NOT_VISIBLE, look(3.5, false));
    }

    @Test
    void fireResistanceSeesFartherInsideLava() {
        for (int y = 1; y <= 4; y++) set(0, y, 0, Sight.LAVA);
        Sight sight = sight();
        sight.setFireResistant(true);
        assertEquals(Sight.VISIBLE, sight.visibility(0.5, 3.5, 0.5, 0, 0, 0, false));
    }

    @Test
    void entitiesAreNotHiddenByLiquids() {
        double eye = shaft(10, Sight.LAVA);
        assertTrue(sight().canSee(0.5, eye, 0.5, 0.5, 1.5, 0.5));
        shaft(10, Sight.WATER);
        assertTrue(sight().canSee(0.5, eye, 0.5, 0.5, 1.5, 0.5));
    }

    @Test
    void solidRockStillHidesEntities() {
        set(0, 5, 0, Sight.OPEN);
        set(0, 1, 0, Sight.OPEN);
        assertFalse(sight().canSee(0.5, 5.5, 0.5, 0.5, 1.5, 0.5));
    }
}
