package com.renderpulse.mixin;

import com.renderpulse.client.FrameBudgetTracker;
import com.renderpulse.client.ModCompatRules;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.SableCompat;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.config.RenderPulseConfigData;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Hooks Embeddium/Sodium RenderSectionManager on MC 1.19.2:
 * 1) Coalesces sustained distant non-urgent chunk rebuild bursts while keeping player-nearby
 *    sections (Building Wands / Building Gadgets / manual edits) 100% immediate and invalidating
 *    ClonedChunkSectionCache before any deferred cancel.
 * 2) Skips duplicate Shadow-Pass performPendingUploads() bursts (Oculus shaders).
 */
@Pseudo
@Mixin(targets = "me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager", remap = false)
public abstract class EmbeddiumChunkMixin {

    @Shadow
    public abstract void scheduleRebuild(int x, int y, int z, boolean important);

    @Unique
    private static volatile boolean renderpulse$sectionCacheChecked = false;

    @Unique
    private static volatile MethodHandle renderpulse$sectionCacheGetter = null;

    @Unique
    private static volatile MethodHandle renderpulse$sectionCacheInvalidate = null;

    @Unique
    private final Long2LongOpenHashMap renderpulse$lastRebuildMs = new Long2LongOpenHashMap();

    @Unique
    private final Long2IntOpenHashMap renderpulse$burstCount = new Long2IntOpenHashMap();

    @Unique
    private final LongOpenHashSet renderpulse$deferred = new LongOpenHashSet();

    @Unique
    private boolean renderpulse$flushing = false;

    @Unique
    private boolean renderpulse$flushHookActive = false;

    @Inject(method = "performPendingUploads()Z", at = @At("HEAD"), cancellable = true, require = 0)
    private void renderpulse$onPerformPendingUploadsHead(CallbackInfoReturnable<Boolean> cir) {
        if (RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.enableChunkUploadPacing
                && OculusCompat.isRenderingShadows()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "destroy()V", at = @At("HEAD"), require = 0)
    private void renderpulse$onDestroyHead(CallbackInfo ci) {
        renderpulse$deferred.clear();
        renderpulse$lastRebuildMs.clear();
        renderpulse$burstCount.clear();
    }

    @Inject(method = "updateChunks()V", at = @At("HEAD"), require = 0)
    private void renderpulse$onUpdateChunksNoArgHead(CallbackInfo ci) {
        renderpulse$flushDeferred();
    }

    @Inject(method = "updateChunks(Z)V", at = @At("HEAD"), require = 0)
    private void renderpulse$onUpdateChunksBoolHead(boolean updateImmediately, CallbackInfo ci) {
        renderpulse$flushDeferred();
    }

    @Unique
    private void renderpulse$flushDeferred() {
        renderpulse$flushHookActive = true;
        if (renderpulse$deferred.isEmpty()) {
            return;
        }
        if (!FrameBudgetTracker.isCachedMasterEnabled() || !FrameBudgetTracker.isCachedCoalesceEnabled()) {
            renderpulse$flushing = true;
            try {
                LongIterator it = renderpulse$deferred.iterator();
                while (it.hasNext()) {
                    long key = it.nextLong();
                    it.remove();
                    renderpulse$burstCount.remove(key);
                    this.scheduleRebuild(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), false);
                }
            } finally {
                renderpulse$flushing = false;
            }
            return;
        }
        long nowMs = FrameBudgetTracker.getFrameNowMs();
        long windowMs = FrameBudgetTracker.getCachedCoalesceWindowMs();
        boolean constrained = FrameBudgetTracker.isHeavyFrame() || FrameBudgetTracker.hadClientTickThisFrame();
        long thresholdMs = constrained ? Math.min(Math.max(windowMs * 2L, 120L), 200L) : windowMs;
        int qSize = renderpulse$deferred.size();
        int budget = (qSize > 16) ? Math.max(4, qSize / 3) : (constrained ? 2 : 4);
        renderpulse$flushing = true;
        try {
            LongIterator it = renderpulse$deferred.iterator();
            while (it.hasNext() && budget > 0) {
                long key = it.nextLong();
                long lastMs = renderpulse$lastRebuildMs.get(key);
                if (nowMs - lastMs >= thresholdMs) {
                    it.remove();
                    renderpulse$burstCount.remove(key);
                    renderpulse$lastRebuildMs.put(key, nowMs);
                    this.scheduleRebuild(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), false);
                    budget--;
                }
            }
        } finally {
            renderpulse$flushing = false;
        }
    }

    @Unique
    private boolean renderpulse$invalidateSectionCacheSafe(int x, int y, int z) {
        if (!renderpulse$sectionCacheChecked) {
            renderpulse$sectionCacheChecked = true;
            try {
                Field f = this.getClass().getDeclaredField("sectionCache");
                f.setAccessible(true);
                MethodHandle getter = MethodHandles.lookup().unreflectGetter(f);
                Method inv = f.getType().getMethod("invalidate", int.class, int.class, int.class);
                inv.setAccessible(true);
                renderpulse$sectionCacheInvalidate = MethodHandles.publicLookup().unreflect(inv);
                renderpulse$sectionCacheGetter = getter;
            } catch (Throwable ignored) {
                renderpulse$sectionCacheGetter = null;
                renderpulse$sectionCacheInvalidate = null;
            }
        }
        MethodHandle getter = renderpulse$sectionCacheGetter;
        MethodHandle inv = renderpulse$sectionCacheInvalidate;
        if (getter == null || inv == null) {
            return false;
        }
        try {
            Object cache = getter.invoke((Object) this);
            if (cache == null) {
                return false;
            }
            inv.invoke(cache, x, y, z);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Unique
    private static boolean renderpulse$isNearPlayer(Minecraft mc, int x, int y, int z) {
        if (mc.player == null) {
            return true;
        }
        BlockPos bp = mc.player.blockPosition();
        int px = bp.getX() >> 4;
        int py = bp.getY() >> 4;
        int pz = bp.getZ() >> 4;
        return Math.max(Math.abs(x - px), Math.max(Math.abs(y - py), Math.abs(z - pz))) <= 3;
    }

    @Inject(method = "scheduleRebuild(IIIZ)V", at = @At("HEAD"), cancellable = true, require = 0)
    private void renderpulse$onScheduleRebuild(int x, int y, int z, boolean important, CallbackInfo ci) {
        FrameBudgetTracker.markEmbeddiumPresent();
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.isSameThread()) {
            return;
        }
        HiZOcclusionCuller.invalidateChunkSection(x, y, z);
        long key = SectionPos.asLong(x, y, z);
        if (important || renderpulse$flushing || !renderpulse$flushHookActive) {
            if (!renderpulse$deferred.isEmpty()) {
                renderpulse$deferred.remove(key);
            }
            return;
        }
        if (!FrameBudgetTracker.isCachedMasterEnabled()
                || !FrameBudgetTracker.isCachedCoalesceEnabled()) {
            return;
        }
        if (renderpulse$isNearPlayer(mc, x, y, z)
                || ModCompatRules.isShipyardChunkCoords(x, z)
                || SableCompat.isInPlotGrid(mc.level, x, z)) {
            if (!renderpulse$deferred.isEmpty()) {
                renderpulse$deferred.remove(key);
            }
            return;
        }
        int windowMs = FrameBudgetTracker.getCachedCoalesceWindowMs();
        if (windowMs <= 0) {
            return;
        }

        long nowMs = FrameBudgetTracker.getFrameNowMs();
        long lastMs = renderpulse$lastRebuildMs.get(key);
        if (lastMs != 0L && (nowMs - lastMs) < 250L) {
            int hits = renderpulse$burstCount.get(key) + 1;
            renderpulse$burstCount.put(key, hits);
            if (hits >= 4 && (nowMs - lastMs) < windowMs
                    && renderpulse$invalidateSectionCacheSafe(x, y, z)) {
                renderpulse$deferred.add(key);
                RenderPulseProfiler.recordChunkCoalesced();
                ci.cancel();
                return;
            }
        } else {
            renderpulse$burstCount.put(key, 1);
        }

        if (!renderpulse$deferred.isEmpty()) {
            renderpulse$deferred.remove(key);
        }
        renderpulse$lastRebuildMs.put(key, nowMs);
        if (renderpulse$lastRebuildMs.size() > 4096) {
            renderpulse$lastRebuildMs.clear();
            renderpulse$burstCount.clear();
        }
    }
}
