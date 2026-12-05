package com.lhawk.antixray;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MiningMonitorTest {

    @Test
    void oresCloseTogetherAreOneVein() {
        MiningMonitor.GroupData data = new MiningMonitor.GroupData();
        data.addOre(0, 10, -58, 10);
        assertTrue(data.isNearKnownOre(12, -57, 11, 4));
        assertFalse(data.isNearKnownOre(20, -58, 10, 4));
    }

    @Test
    void onlyHiddenVeinsCount() {
        MiningMonitor.GroupData data = new MiningMonitor.GroupData();
        data.veins.addLast(new long[] {0, 1});
        data.veins.addLast(new long[] {0, 0});
        data.veins.addLast(new long[] {0, 1});
        assertEquals(2, data.hiddenVeins());
    }

    @Test
    void oldVeinsLeaveTheWindow() {
        MiningMonitor.GroupData data = new MiningMonitor.GroupData();
        data.veins.addLast(new long[] {1_000, 1});
        data.addOre(1_000, 0, 0, 0);
        data.veins.addLast(new long[] {90_000, 1});
        data.prune(50_000);
        assertEquals(1, data.hiddenVeins());
        assertFalse(data.isNearKnownOre(0, 0, 0, 2));
    }

    @Test
    void fillerIsCountedPerMinuteInsideTheWindow() {
        MiningMonitor.Miner miner = new MiningMonitor.Miner();
        for (int i = 0; i < 30; i++) miner.addFiller(60_000L);
        for (int i = 0; i < 12; i++) miner.addFiller(10 * 60_000L);
        assertEquals(42, miner.fillerSince(0));
        assertEquals(12, miner.fillerSince(5 * 60_000L));
    }

    @Test
    void ratioIsFormatted() {
        assertEquals("12.5", MiningMonitor.formatRatio(12.5));
        assertEquals("-", MiningMonitor.formatRatio(Double.POSITIVE_INFINITY));
    }

    @Test
    void miniMessageFallsBackToLegacyCodes() {
        assertEquals("§cErro §lforte", Text.legacy("<red>Erro </red><bold>forte</bold>"));
        assertEquals("§x§0§0§9§C§3§BLibert", Text.legacy("<gradient:#009C3B:#FFDF00>Libert</gradient>"));
        assertEquals("a b", Text.plain("<click:run_command:'/tp x'>a</click> <hover:show_text:'x'>b</hover>"));
        assertEquals("oi Fulano", Text.format("oi {player}", "player", "Fulano"));
        assertEquals("Suspeita: Fulano achou", Text.plain("<red>Suspeita:</red> <hover:show_text:'<gray>Clique para ir</gray>'><click:run_command:'/staff ir Fulano'><yellow><bold>Fulano</bold></yellow></click></hover> achou"));
    }
}
