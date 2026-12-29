package com.renderpulse.client;

import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.platform.RenderPulsePlatform;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.entity.BlockEntityType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight render-thread profiler that tracks BER & Entity timings, culled counts,
 * coalesced chunk rebuilds, and thinned particles without allocating per call.
 */
public final class RenderPulseProfiler {

    public record BerStatEntry(String id, double avgMs, int count) {}

    public record EntityStatEntry(String id, double avgMs, int count) {}

    private static final IdentityHashMap<BlockEntityType<?>, long[]> CURRENT_BER_TIMINGS = new IdentityHashMap<>();
    private static final IdentityHashMap<BlockEntityType<?>, String> TYPE_ID_CACHE = new IdentityHashMap<>();
    private static final IdentityHashMap<EntityType<?>, long[]> CURRENT_ENTITY_TIMINGS = new IdentityHashMap<>();
    private static final IdentityHashMap<EntityType<?>, String> ENTITY_TYPE_ID_CACHE = new IdentityHashMap<>();

    // Both maps are render-thread confined and cleared together. Reuse counters, not type keys.
    private static long[][] timingBuckets = new long[64][2];
    private static int usedBuckets;
    private static volatile Runnable frameEndHook = () -> {};
    private static boolean hookFailureLogged;

    private static long windowStartNs = System.nanoTime();
    private static int framesInWindow = 0;

    private static int curBerRendered = 0;
    private static int curBerCulled = 0;
    private static int curEntitiesRendered = 0;
    private static int curEntitiesCulled = 0;
    private static int curDenseEntitiesThinned = 0;
    private static int curEntityShadowsSkipped = 0;
    private static int curChunksCoalesced = 0;
    private static int curChunksPaced = 0;
    private static int curParticlesThinned = 0;
    private static long curBerTotalNs = 0;
    private static long curEntityTotalNs = 0;

    // Published snapshot (updated every ~500ms)
    private static volatile double snapBerTotalMsPerFrame = 0.0;
    private static volatile int snapBerRenderedPerFrame = 0;
    private static volatile int snapBerCulledPerFrame = 0;
    private static volatile double snapEntityTotalMsPerFrame = 0.0;
    private static volatile int snapEntitiesRenderedPerFrame = 0;
    private static volatile int snapEntitiesCulledPerFrame = 0;
    private static volatile int snapDenseEntitiesThinnedPerFrame = 0;
    private static volatile int snapEntityShadowsSkippedPerFrame = 0;
    private static volatile int snapChunksCoalescedPerSec = 0;
    private static volatile int snapChunksPacedPerSec = 0;
    private static volatile int snapParticlesThinnedPerSec = 0;
    private static volatile List<BerStatEntry> snapTopBers = List.of();
    private static volatile List<EntityStatEntry> snapTopEntities = List.of();
    private static volatile int snapshotVersion = 0;

    private static final long[] ENT_START_NS = new long[16];
    private static int entDepth = 0;
    private static volatile boolean benchmarkRunning = false;
    private static final AtomicLong DIAG_SAMPLING_UNTIL_NS = new AtomicLong();

    private RenderPulseProfiler() {}

    public static void setBenchmarkRunning(boolean running) {
        benchmarkRunning = running;
    }

    public static void triggerDiagSampling(long durationMs) {
        DIAG_SAMPLING_UNTIL_NS.set(System.nanoTime() + durationMs * 1_000_000L);
    }

    public static boolean isProfilingActive() {
        if (RenderPulseConfigData.showProfilerHud || benchmarkRunning) return true;
        long until = DIAG_SAMPLING_UNTIL_NS.get();
        if (until == 0L) return false;
        if (System.nanoTime() - until < 0L) return true;
        // Restore the no-clock fast path without clearing a concurrent diagnostic request.
        DIAG_SAMPLING_UNTIL_NS.compareAndSet(until, 0L);
        return false;
    }

    public static void setFrameEndHook(Runnable hook) {
        frameEndHook = hook != null ? hook : () -> {};
    }

    public static void resetEntityTimingDepth() {
        entDepth = 0;
    }

    public static void beginEntityTiming() {
        if (entDepth < ENT_START_NS.length) {
            ENT_START_NS[entDepth] = System.nanoTime();
        }
        entDepth++;
    }

    public static void endEntityTiming(EntityType<?> type) {
        if (entDepth > 0) {
            entDepth--;
            if (entDepth < ENT_START_NS.length) {
                long elapsedNs = System.nanoTime() - ENT_START_NS[entDepth];
                recordEntityRendered(type, elapsedNs, entDepth == 0);
            }
        }
    }

    private static long[] acquireBucket() {
        if (usedBuckets == timingBuckets.length) {
            timingBuckets = Arrays.copyOf(timingBuckets, usedBuckets * 2);
            for (int i = usedBuckets; i < timingBuckets.length; i++) timingBuckets[i] = new long[2];
        }
        long[] bucket = timingBuckets[usedBuckets++];
        bucket[0] = bucket[1] = 0L;
        return bucket;
    }

    public static void recordBerRendered(BlockEntityType<?> type, long elapsedNs) {
        if (!isProfilingActive()) return;
        curBerRendered++;
        curBerTotalNs += elapsedNs;
        long[] bucket = CURRENT_BER_TIMINGS.get(type);
        if (bucket == null) {
            bucket = acquireBucket();
            CURRENT_BER_TIMINGS.put(type, bucket);
        }
        bucket[0] += elapsedNs;
        bucket[1] += 1;
    }

    public static void recordBerCulled() {
        curBerCulled++;
    }

    public static void recordEntityCulled() {
        curEntitiesCulled++;
    }

    public static void recordEntityRendered(EntityType<?> type, long elapsedNs, boolean topLevel) {
        if (!isProfilingActive()) return;
        curEntitiesRendered++;
        if (topLevel) {
            curEntityTotalNs += elapsedNs;
        }
        long[] bucket = CURRENT_ENTITY_TIMINGS.get(type);
        if (bucket == null) {
            bucket = acquireBucket();
            CURRENT_ENTITY_TIMINGS.put(type, bucket);
        }
        bucket[0] += elapsedNs;
        bucket[1] += 1;
    }

    public static void recordDenseEntityThinned() {
        curDenseEntitiesThinned++;
    }

    public static void recordEntityShadowSkipped() {
        curEntityShadowsSkipped++;
    }

    public static void recordChunkCoalesced() {
        curChunksCoalesced++;
    }

    public static void recordChunkUploadPaced(int deferredCount) {
        if (deferredCount > 0) {
            curChunksPaced += deferredCount;
        }
    }

    public static void recordParticleThinned() {
        curParticlesThinned++;
    }

    public static void onFrameEnd() {
        try {
            frameEndHook.run();
            hookFailureLogged = false;
        } catch (Exception | LinkageError | AssertionError failure) {
            if (!hookFailureLogged) {
                hookFailureLogged = true;
                RenderPulsePlatform.LOGGER.warn("Profiler frame-end hook failed; continuing sampling", failure);
            }
        } finally {
            resetEntityTimingDepth();
            finishFrame();
        }
    }

    private static void finishFrame() {
        framesInWindow++;
        long now = System.nanoTime();
        long elapsedNs = now - windowStartNs;
        if (elapsedNs < 500_000_000L) {
            return;
        }

        double frames = Math.max(1, framesInWindow);
        double seconds = elapsedNs / 1_000_000_000.0;

        snapBerTotalMsPerFrame = (curBerTotalNs / 1_000_000.0) / frames;
        snapBerRenderedPerFrame = (int) Math.round(curBerRendered / frames);
        snapBerCulledPerFrame = (int) Math.round(curBerCulled / frames);
        snapEntityTotalMsPerFrame = (curEntityTotalNs / 1_000_000.0) / frames;
        snapEntitiesRenderedPerFrame = (int) Math.round(curEntitiesRendered / frames);
        snapEntitiesCulledPerFrame = (int) Math.round(curEntitiesCulled / frames);
        snapDenseEntitiesThinnedPerFrame = (int) Math.round(curDenseEntitiesThinned / frames);
        snapEntityShadowsSkippedPerFrame = (int) Math.round(curEntityShadowsSkipped / frames);
        snapChunksCoalescedPerSec = (int) Math.round(curChunksCoalesced / seconds);
        snapChunksPacedPerSec = (int) Math.round(curChunksPaced / seconds);
        snapParticlesThinnedPerSec = (int) Math.round(curParticlesThinned / seconds);

        snapTopBers = topBers(frames);
        snapTopEntities = topEntities(frames);
        snapshotVersion++;

        CURRENT_BER_TIMINGS.clear();
        CURRENT_ENTITY_TIMINGS.clear();
        usedBuckets = 0;
        curBerRendered = 0;
        curBerCulled = 0;
        curEntitiesRendered = 0;
        curEntitiesCulled = 0;
        curDenseEntitiesThinned = 0;
        curEntityShadowsSkipped = 0;
        curChunksCoalesced = 0;
        curChunksPaced = 0;
        curParticlesThinned = 0;
        curBerTotalNs = 0;
        curEntityTotalNs = 0;
        framesInWindow = 0;
        windowStartNs = now;
    }

    private static List<BerStatEntry> topBers(double frames) {
        if (CURRENT_BER_TIMINGS.isEmpty()) return List.of();
        List<BerStatEntry> top = new ArrayList<>(CURRENT_BER_TIMINGS.size());
        for (Map.Entry<BlockEntityType<?>, long[]> entry : CURRENT_BER_TIMINGS.entrySet()) {
            long[] v = entry.getValue();
            if (v[1] <= 0) continue;
            String id = getTypeId(entry.getKey());
            double msPerFrame = (v[0] / 1_000_000.0) / frames;
            int countPerFrame = (int) Math.round(v[1] / frames);
            top.add(new BerStatEntry(id, msPerFrame, countPerFrame));
        }
        top.sort(Comparator.comparingDouble(BerStatEntry::avgMs).reversed());
        if (top.size() > 6) {
            top = new ArrayList<>(top.subList(0, 6));
        }
        return List.copyOf(top);
    }

    private static List<EntityStatEntry> topEntities(double frames) {
        if (CURRENT_ENTITY_TIMINGS.isEmpty()) return List.of();
        List<EntityStatEntry> topEnt = new ArrayList<>(CURRENT_ENTITY_TIMINGS.size());
        for (Map.Entry<EntityType<?>, long[]> entry : CURRENT_ENTITY_TIMINGS.entrySet()) {
            long[] v = entry.getValue();
            if (v[1] <= 0) continue;
            String id = getEntityTypeId(entry.getKey());
            double msPerFrame = (v[0] / 1_000_000.0) / frames;
            int countPerFrame = (int) Math.round(v[1] / frames);
            topEnt.add(new EntityStatEntry(id, msPerFrame, countPerFrame));
        }
        topEnt.sort(Comparator.comparingDouble(EntityStatEntry::avgMs).reversed());
        if (topEnt.size() > 5) {
            topEnt = new ArrayList<>(topEnt.subList(0, 5));
        }
        return List.copyOf(topEnt);
    }

    public static String getTypeId(BlockEntityType<?> type) {
        String cached = TYPE_ID_CACHE.get(type);
        if (cached != null) return cached;
        Object key = BlockEntityType.getKey(type);
        String str = key != null ? key.toString() : "unknown";
        TYPE_ID_CACHE.put(type, str);
        return str;
    }

    public static String getEntityTypeId(EntityType<?> type) {
        String cached = ENTITY_TYPE_ID_CACHE.get(type);
        if (cached != null) return cached;
        Object key = EntityType.getKey(type);
        String str = key != null ? key.toString() : "unknown";
        ENTITY_TYPE_ID_CACHE.put(type, str);
        return str;
    }

    public static double getBerTotalMsPerFrame() { return snapBerTotalMsPerFrame; }
    public static int getBerRenderedPerFrame() { return snapBerRenderedPerFrame; }
    public static int getBerCulledPerFrame() { return snapBerCulledPerFrame; }
    public static double getEntityTotalMsPerFrame() { return snapEntityTotalMsPerFrame; }
    public static int getEntitiesRenderedPerFrame() { return snapEntitiesRenderedPerFrame; }
    public static int getEntitiesCulledPerFrame() { return snapEntitiesCulledPerFrame; }
    public static int getDenseEntitiesThinnedPerFrame() { return snapDenseEntitiesThinnedPerFrame; }
    public static int getEntityShadowsSkippedPerFrame() { return snapEntityShadowsSkippedPerFrame; }
    public static int getChunksCoalescedPerSec() { return snapChunksCoalescedPerSec; }
    public static int getChunksPacedPerSec() { return snapChunksPacedPerSec; }
    public static int getParticlesThinnedPerSec() { return snapParticlesThinnedPerSec; }
    public static List<BerStatEntry> getTopBers() { return snapTopBers; }
    public static List<EntityStatEntry> getTopEntities() { return snapTopEntities; }
    public static int getSnapshotVersion() { return snapshotVersion; }
}
