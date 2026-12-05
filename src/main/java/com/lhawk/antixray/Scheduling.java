package com.lhawk.antixray;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.function.Consumer;

/** Runs tasks on the right thread: the main thread on Spigot/Paper, the owning region on Folia. */
final class Scheduling {

    private static volatile boolean initialised;
    private static boolean folia;
    private static Method getScheduler;
    private static Method entityRun;

    private Scheduling() {
    }

    static boolean isFolia() {
        init();
        return folia;
    }

    /** Runs a task on the thread that owns the entity (next tick on Spigot/Paper). */
    static void run(Plugin plugin, Entity entity, Runnable task) {
        init();
        if (folia) {
            try {
                Consumer<Object> consumer = scheduled -> task.run();
                entityRun.invoke(getScheduler.invoke(entity), plugin, consumer, null);
                return;
            } catch (Throwable ignored) {
            }
        }
        Bukkit.getScheduler().runTask(plugin, task);
    }

    /** Repeats a task on the global thread (main thread on Spigot/Paper, global region on Folia). */
    static void repeat(Plugin plugin, Runnable task, long periodTicks) {
        init();
        if (folia) {
            try {
                Object scheduler = Bukkit.class.getMethod("getGlobalRegionScheduler").invoke(null);
                Method m = scheduler.getClass().getMethod("runAtFixedRate", Plugin.class, Consumer.class, long.class, long.class);
                m.setAccessible(true);
                Consumer<Object> consumer = scheduled -> task.run();
                m.invoke(scheduler, plugin, consumer, periodTicks, periodTicks);
                return;
            } catch (Throwable ignored) {
            }
        }
        Bukkit.getScheduler().runTaskTimer(plugin, task, periodTicks, periodTicks);
    }

    /** Runs a task on the thread that owns a chunk (now, when already on the main thread of Spigot/Paper). */
    static void runAtChunk(Plugin plugin, World world, int chunkX, int chunkZ, Runnable task) {
        init();
        if (folia) {
            try {
                Object scheduler = Bukkit.class.getMethod("getRegionScheduler").invoke(null);
                Method m = scheduler.getClass().getMethod("execute", Plugin.class, World.class, int.class, int.class, Runnable.class);
                m.setAccessible(true);
                m.invoke(scheduler, plugin, world, chunkX, chunkZ, task);
                return;
            } catch (Throwable ignored) {
                return;
            }
        }
        task.run();
    }

    private static synchronized void init() {
        if (initialised) return;
        initialised = true;
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            getScheduler = Entity.class.getMethod("getScheduler");
            entityRun = Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler")
                .getMethod("run", Plugin.class, Consumer.class, Runnable.class);
            folia = true;
        } catch (Throwable ignored) {
            folia = false;
        }
    }
}
