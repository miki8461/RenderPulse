package com.renderpulse.mixin;

import com.renderpulse.platform.RenderPulsePlatform;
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
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Hooks Embeddium/Sodium's RenderSectionManager:
 * 1) Coalesces rapid non-urgent chunk rebuilds with heavy-frame-aware staggered flush.
 * 2) Skips duplicate Shadow-Pass uploadChunks() bursts (allowing worker builds via updateChunks).
 * 3) Applies a true byte-budgeted GPU upload pacer (count + KB) during uploadChunks() so
 *    sudden industrial chunk loads never stall 1% Low FPS.
 */
@Pseudo
@Mixin(targets = "me.jellysquid.mods.sodium.client.render.chunk.RenderSectionManager", remap = false)
public abstract class EmbeddiumChunkMixin {

    @Shadow
    public abstract void scheduleRebuild(int x, int y, int z, boolean important);

    @Unique
    private static volatile boolean renderpulse$buildResultsChecked = false;

    @Unique
    private static volatile MethodHandle renderpulse$buildResultsGetter = null;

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

    @Unique
    private boolean renderpulse$inUploadChunks = false;

    @Unique
    private long renderpulse$uploadStartNs = 0L;

    @Unique
    private int renderpulse$lastBatchBytes = 0;

    @Unique
    private static volatile boolean renderpulse$handlesInit = false;

    @Unique
    private static volatile boolean renderpulse$pacingFailed = false;

    @Unique
    private static volatile Class<?> renderpulse$buildOutputCls = null;

    @Unique
    private static volatile MethodHandle renderpulse$unwrapHandle = null;

    @Unique
    private static volatile MethodHandle renderpulse$meshesGetter = null;

    @Unique
    private static volatile MethodHandle renderpulse$vertexDataGetter = null;

    @Unique
    private static volatile MethodHandle renderpulse$indexDataGetter = null;

    @Unique
    private static volatile MethodHandle renderpulse$bufferLenGetter = null;

    @Inject(method = "uploadChunks()V", at = @At("HEAD"), cancellable = true, require = 0)
    private void renderpulse$onUploadChunksHead(CallbackInfo ci) {
        if (RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.enableChunkUploadPacing
                && OculusCompat.isRenderingShadows()) {
            // Defer chunk GPU uploads from shadow pass to main pass 2ms later (prevents double burst)
            ci.cancel();
            return;
        }
        renderpulse$inUploadChunks = true;
        renderpulse$lastBatchBytes = 0;
        renderpulse$uploadStartNs = System.nanoTime();
    }

    @Inject(method = "uploadChunks()V", at = @At("RETURN"), require = 0)
    private void renderpulse$onUploadChunksReturn(CallbackInfo ci) {
        renderpulse$inUploadChunks = false;
        double elapsedMs = (System.nanoTime() - renderpulse$uploadStartNs) / 1_000_000.0;
        FrameBudgetTracker.recordChunkUpload(renderpulse$lastBatchBytes, elapsedMs);
    }

    @Inject(method = "collectChunkBuildResults()Ljava/util/ArrayList;", at = @At("HEAD"), cancellable = true, require = 0)
    private void renderpulse$onCollectChunkBuildResults(CallbackInfoReturnable<ArrayList<Object>> cir) {
        if (!renderpulse$inUploadChunks || renderpulse$pacingFailed) {
            return;
        }
        if (!RenderPulseConfigData.masterEnabled
                || !RenderPulseConfigData.enableChunkUploadPacing) {
            return;
        }
        if (!renderpulse$buildResultsChecked) {
            renderpulse$buildResultsChecked = true;
            try {
                Field f = this.getClass().getDeclaredField("buildResults");
                f.setAccessible(true);
                renderpulse$buildResultsGetter = MethodHandles.lookup().unreflectGetter(f);
            } catch (Throwable t) {
                renderpulse$pacingFailed = true;
                return;
            }
        }
        MethodHandle brGetter = renderpulse$buildResultsGetter;
        if (brGetter == null) {
            return;
        }
        Object rawQueue;
        try {
            // The receiver MUST be cast to Object here. MethodHandle.invoke is a signature-polymorphic
            // method, so javac bakes the *static* type of the argument into the call-site descriptor:
            // passing bare `this` emits "(Lcom/renderpulse/mixin/EmbeddiumChunkMixin;)Ljava/lang/Object;".
            // Mixin rewrites the owner of the invoke but not the descriptor's parameter type, so the
            // merged target (Embeddium's RenderSectionManager) keeps a constant-pool reference to this
            // mixin class. Mixin registers every standard mixin class as non-loadable ("invalid"), so
            // linking the target on world join fails with:
            //   NoClassDefFoundError: com.renderpulse.mixin.EmbeddiumChunkMixin is invalid
            rawQueue = brGetter.invoke((Object) this);
        } catch (Throwable t) {
            renderpulse$pacingFailed = true;
            return;
        }
        if (!(rawQueue instanceof ConcurrentLinkedDeque<?> queue) || queue.isEmpty()) {
            return;
        }

        int qSize = queue.size();
        if (qSize <= 1) {
            return;
        }

        int maxCount = Math.max(2, RenderPulseConfigData.maxChunkUploadsPerFrame);
        int maxBytes = Math.max(64 * 1024, RenderPulseConfigData.maxChunkUploadKBPerFrame * 1024);
        if (qSize > 96) {
            maxCount = Math.max(maxCount, qSize / 2);
            maxBytes = Integer.MAX_VALUE;
        } else if (qSize > 48) {
            maxCount = Math.max(maxCount, qSize / 4);
            maxBytes = Math.max(maxBytes, 3 * 1024 * 1024);
        } else if (FrameBudgetTracker.hadClientTickThisFrame()) {
            maxCount = Math.max(2, maxCount / 2);
            maxBytes = Math.max(256 * 1024, maxBytes / 2);
        } else if (qSize > 32) {
            maxCount = Math.max(maxCount, qSize / 4);
            maxBytes = Math.max(maxBytes, 3 * 1024 * 1024);
        }

        ArrayList<Object> out = null;
        try {
            if (!renderpulse$handlesInit) {
                Object firstPeek = queue.peek();
                if (firstPeek == null) {
                    return;
                }
                renderpulse$initHandles(firstPeek);
            }

            out = new ArrayList<>(Math.min(qSize, maxCount));
            int accumBytes = 0;

            while (out.size() < maxCount) {
                Object jobRes = queue.poll();
                if (jobRes == null) {
                    break;
                }
                Object built = renderpulse$unwrapHandle.invoke(jobRes);
                if (built != null) {
                    out.add(built);
                    accumBytes += renderpulse$estimateMeshBytesSafe(built);
                    if (accumBytes >= maxBytes) {
                        break;
                    }
                }
            }

            renderpulse$lastBatchBytes = accumBytes;
            int remaining = Math.max(0, qSize - out.size());
            RenderPulseProfiler.recordChunkUploadPaced(remaining);
            cir.setReturnValue(out);
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.warn("Chunk Byte-Budget Pacer fallback to Embeddium default: {}", t.getMessage());
            renderpulse$pacingFailed = true;
            // Never discard already-polled ChunkBuildOutputs, or their off-heap NativeBuffers would leak!
            if (out != null && !out.isEmpty()) {
                cir.setReturnValue(out);
            }
        }
    }

    @Unique
    private static void renderpulse$initHandles(Object sampleJobResult) throws Throwable {
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        ClassLoader cl = sampleJobResult.getClass().getClassLoader();

        Method unwrap = sampleJobResult.getClass().getMethod("unwrap");
        unwrap.setAccessible(true);
        renderpulse$unwrapHandle = lookup.unreflect(unwrap);

        Class<?> outputCls = Class.forName("me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput", false, cl);
        renderpulse$buildOutputCls = outputCls;
        Field meshesField = outputCls.getField("meshes");
        renderpulse$meshesGetter = lookup.unreflectGetter(meshesField);

        Class<?> partsCls = Class.forName("me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionMeshParts", false, cl);
        renderpulse$vertexDataGetter = lookup.unreflect(partsCls.getMethod("getVertexData"));
        try {
            renderpulse$indexDataGetter = lookup.unreflect(partsCls.getMethod("getIndexData"));
        } catch (NoSuchMethodException ignored) {
            renderpulse$indexDataGetter = null;
        }

        Class<?> nbCls = Class.forName("me.jellysquid.mods.sodium.client.util.NativeBuffer", false, cl);
        renderpulse$bufferLenGetter = lookup.unreflect(nbCls.getMethod("getLength"));

        renderpulse$handlesInit = true;
    }

    @Unique
    private static int renderpulse$estimateMeshBytesSafe(Object builtOutput) {
        if (renderpulse$buildOutputCls == null || !renderpulse$buildOutputCls.isInstance(builtOutput)) {
            return 0;
        }
        try {
            Object rawMap = renderpulse$meshesGetter.invoke(builtOutput);
            if (!(rawMap instanceof Map<?, ?> meshes) || meshes.isEmpty()) {
                return 0;
            }
            int total = 0;
            for (Object parts : meshes.values()) {
                if (parts == null) continue;
                Object vbo = renderpulse$vertexDataGetter.invoke(parts);
                if (vbo != null) {
                    total += (int) renderpulse$bufferLenGetter.invoke(vbo);
                }
                if (renderpulse$indexDataGetter != null) {
                    Object ibo = renderpulse$indexDataGetter.invoke(parts);
                    if (ibo != null) {
                        total += (int) renderpulse$bufferLenGetter.invoke(ibo);
                    }
                }
            }
            return total;
        } catch (Throwable ignored) {
            return 0;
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
    private void renderpulse$onUpdateChunksHead(boolean updateImmediately, CallbackInfo ci) {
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
