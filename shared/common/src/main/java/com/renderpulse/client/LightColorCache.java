package com.renderpulse.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.renderpulse.config.RenderPulseConfigData;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;

/**
 * Per-tick render-thread spatial cache for LevelRenderer.getLightColor(level, pos).
 * Non-recursive: queried on HEAD and populated on RETURN so other mods' Mixins on
 * getLightColor execute at most once per cache miss.
 */
public final class LightColorCache {

    private static final Long2IntOpenHashMap CACHE = new Long2IntOpenHashMap(4096);
    private static final int MAX_ENTRIES = 16384;
    private static final int TRIM_TARGET = 12288;
    private static Object lastLevel = null;

    static {
        CACHE.defaultReturnValue(Integer.MIN_VALUE);
    }

    private LightColorCache() {}

    public static void clearOnTick() {
        if (RenderSystem.isOnRenderThread() && !CACHE.isEmpty()) {
            CACHE.clear();
        }
    }

    public static void clear() {
        Runnable task = () -> {
            CACHE.clear();
            lastLevel = null;
        };
        if (RenderSystem.isOnRenderThread()) {
            task.run();
        } else {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                mc.execute(task);
            }
        }
    }

    private static boolean isEligible(BlockAndTintGetter level, BlockPos pos) {
        if (!RenderSystem.isOnRenderThread()) {
            return false;
        }
        if (!RenderPulseConfigData.masterEnabled
                || !RenderPulseConfigData.enableLightColorCache) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || level != mc.level) {
            return false;
        }
        if (mc.level != lastLevel) {
            CACHE.clear();
            lastLevel = mc.level;
        }
        if (ModCompatRules.isShipyardBlockCoords(pos.getX(), pos.getZ())) {
            return false;
        }
        if (SableCompat.hasPlotGridCheck()
                && SableCompat.isInPlotGrid(mc.level, pos.getX() >> 4, pos.getZ() >> 4)) {
            return false;
        }
        return true;
    }

    public static int getCached(BlockAndTintGetter level, BlockPos pos) {
        if (!isEligible(level, pos)) {
            return Integer.MIN_VALUE;
        }
        return CACHE.get(pos.asLong());
    }

    public static void store(BlockAndTintGetter level, BlockPos pos, int value) {
        if (value == Integer.MIN_VALUE || !isEligible(level, pos)) {
            return;
        }
        long key = pos.asLong();
        if (CACHE.size() >= MAX_ENTRIES && !CACHE.containsKey(key)) {
            trimForInsert();
        }
        CACHE.put(key, value);
    }

    /**
     * Keep a pathological single-tick burst bounded without dropping the whole
     * cache. Tick/world invalidation still provides the normal strict lifetime;
     * evict arbitrary entries only when a new key would exceed the hard cap.
     */
    private static void trimForInsert() {
        LongIterator it = CACHE.keySet().iterator();
        while (CACHE.size() > TRIM_TARGET && it.hasNext()) {
            it.nextLong();
            it.remove();
        }
    }
}
