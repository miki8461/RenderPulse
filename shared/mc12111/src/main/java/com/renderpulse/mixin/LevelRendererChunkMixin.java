package com.renderpulse.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.renderpulse.client.BerCullingHelper;
import com.renderpulse.client.DenseEntityOptimizer;
import com.renderpulse.client.FrameBudgetTracker;
import com.renderpulse.client.ModCompatRules;
import com.renderpulse.client.RenderPassContext;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.SableCompat;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.client.particle.GpuParticleRenderer;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Feeds live Frustum and view/projection matrices to BER & Hi-Z 2.0 cullers,
 * resets per-frame entity/profiler state, and coalesces non-urgent vanilla chunk rebuilds
 * when Sodium is absent (MC 1.21.11).
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererChunkMixin {

    @Shadow
    public abstract void setSectionDirty(int x, int y, int z, boolean important);

    @Unique
    private final Long2LongOpenHashMap renderpulse$lastSectionDirtyMs = new Long2LongOpenHashMap();

    @Unique
    private final Long2IntOpenHashMap renderpulse$sectionBurstCount = new Long2IntOpenHashMap();

    @Unique
    private final LongOpenHashSet renderpulse$deferredSections = new LongOpenHashSet();

    @Unique
    private boolean renderpulse$flushingDeferred = false;

    @Inject(method = "prepareCullFrustum", at = @At("RETURN"))
    private void renderpulse$onPrepareCullFrustum(
            Matrix4f frustumMatrix, Matrix4f projectionMatrix, Vec3 cameraPos,
            CallbackInfoReturnable<Frustum> cir
    ) {
        if (!RenderPassContext.isNestedOrPortalPass()) {
            BerCullingHelper.setCurrentFrustum(cir.getReturnValue());
        }
    }

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void renderpulse$onRenderLevelHead(
            GraphicsResourceAllocator resourceAllocator,
            DeltaTracker deltaTracker,
            boolean renderBlockOutline,
            Camera camera,
            Matrix4f modelViewMatrix,
            Matrix4f projectionMatrix,
            Matrix4f cullingProjectionMatrix,
            GpuBufferSlice fogBuffer,
            Vector4f fogColor,
            boolean renderSky,
            CallbackInfo ci
    ) {
        if (!RenderPassContext.enterLevelRender()) {
            return;
        }
        BerCullingHelper.onFrameStart(Minecraft.getInstance());
        DenseEntityOptimizer.onFrameStart();
        RenderPulseProfiler.resetEntityTimingDepth();
        HiZOcclusionCuller.beginFrame(camera, modelViewMatrix, projectionMatrix);
        GpuParticleRenderer.onLevelRenderStart(modelViewMatrix, projectionMatrix);

        if (!renderpulse$deferredSections.isEmpty()) {
            if (!FrameBudgetTracker.isCachedMasterEnabled()) {
                renderpulse$flushingDeferred = true;
                try {
                    LongIterator it = renderpulse$deferredSections.iterator();
                    while (it.hasNext()) {
                        long key = it.nextLong();
                        it.remove();
                        this.setSectionDirty(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), false);
                    }
                } finally {
                    renderpulse$flushingDeferred = false;
                }
            } else {
                long nowMs = FrameBudgetTracker.getFrameNowMs();
                long windowMs = FrameBudgetTracker.getCachedCoalesceWindowMs();
                boolean tickFrame = FrameBudgetTracker.hadClientTickThisFrame();
                long thresholdMs = tickFrame ? Math.max(windowMs * 3L, 250L) : windowMs;
                int qSize = renderpulse$deferredSections.size();
                int budget = (qSize > 32) ? Math.max(4, qSize / 4) : (tickFrame ? 2 : 4);
                renderpulse$flushingDeferred = true;
                try {
                    LongIterator it = renderpulse$deferredSections.iterator();
                    while (it.hasNext() && budget > 0) {
                        long key = it.nextLong();
                        long lastMs = renderpulse$lastSectionDirtyMs.get(key);
                        if (nowMs - lastMs >= thresholdMs) {
                            it.remove();
                            renderpulse$lastSectionDirtyMs.put(key, nowMs);
                            this.setSectionDirty(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), false);
                            budget--;
                        }
                    }
                } finally {
                    renderpulse$flushingDeferred = false;
                }
            }
        }
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void renderpulse$onRenderLevelReturn(
            GraphicsResourceAllocator resourceAllocator,
            DeltaTracker deltaTracker,
            boolean renderBlockOutline,
            Camera camera,
            Matrix4f modelViewMatrix,
            Matrix4f projectionMatrix,
            Matrix4f cullingProjectionMatrix,
            GpuBufferSlice fogBuffer,
            Vector4f fogColor,
            boolean renderSky,
            CallbackInfo ci
    ) {
        if (RenderPassContext.exitLevelRender()) {
            RenderPulseProfiler.onFrameEnd();
        }
    }

    @Inject(method = "allChanged", at = @At("HEAD"))
    private void renderpulse$onAllChanged(CallbackInfo ci) {
        renderpulse$deferredSections.clear();
        renderpulse$lastSectionDirtyMs.clear();
        renderpulse$sectionBurstCount.clear();
        HiZOcclusionCuller.invalidateDepthCache();
    }

    @Inject(method = "setLevel", at = @At("HEAD"))
    private void renderpulse$onSetLevel(ClientLevel level, CallbackInfo ci) {
        renderpulse$deferredSections.clear();
        renderpulse$lastSectionDirtyMs.clear();
        renderpulse$sectionBurstCount.clear();
        HiZOcclusionCuller.invalidateDepthCache();
    }

    @Inject(method = "setSectionDirty(IIIZ)V", at = @At("HEAD"), cancellable = true)
    private void renderpulse$onSetSectionDirty(int x, int y, int z, boolean important, CallbackInfo ci) {
        if (important || renderpulse$flushingDeferred || FrameBudgetTracker.isEmbeddiumPresent()) {
            return;
        }
        if (!FrameBudgetTracker.isCachedMasterEnabled()
                || !FrameBudgetTracker.isCachedCoalesceEnabled()) {
            return;
        }
        if (ModCompatRules.isShipyardChunkCoords(x, z)
                || SableCompat.isInPlotGrid(Minecraft.getInstance().level, x, z)) {
            return;
        }
        int windowMs = FrameBudgetTracker.getCachedCoalesceWindowMs();
        if (windowMs <= 0) {
            return;
        }

        long key = SectionPos.asLong(x, y, z);
        long nowMs = FrameBudgetTracker.getFrameNowMs();
        long lastMs = renderpulse$lastSectionDirtyMs.get(key);
        if (lastMs != 0L && (nowMs - lastMs) < 250L) {
            int hits = renderpulse$sectionBurstCount.get(key) + 1;
            renderpulse$sectionBurstCount.put(key, hits);
            // Only coalesce repeating redstone/piston/farm bursts (>= 3 hits in 250ms), never initial chunk arrival
            if (hits >= 3 && (nowMs - lastMs) < windowMs) {
                renderpulse$deferredSections.add(key);
                RenderPulseProfiler.recordChunkCoalesced();
                ci.cancel();
                return;
            }
        } else {
            renderpulse$sectionBurstCount.put(key, 1);
        }

        renderpulse$lastSectionDirtyMs.put(key, nowMs);
        if (renderpulse$lastSectionDirtyMs.size() > 4096) {
            renderpulse$lastSectionDirtyMs.clear();
            renderpulse$sectionBurstCount.clear();
        }
    }
}
