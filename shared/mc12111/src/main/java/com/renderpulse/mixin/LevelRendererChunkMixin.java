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
import net.minecraft.core.BlockPos;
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
            if (!FrameBudgetTracker.isCachedMasterEnabled() || !FrameBudgetTracker.isCachedCoalesceEnabled()) {
                renderpulse$flushingDeferred = true;
                try {
                    LongIterator it = renderpulse$deferredSections.iterator();
                    while (it.hasNext()) {
                        long key = it.nextLong();
                        it.remove();
                        renderpulse$sectionBurstCount.remove(key);
                        this.setSectionDirty(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key), false);
                    }
                } finally {
                    renderpulse$flushingDeferred = false;
                }
            } else {
                long nowMs = FrameBudgetTracker.getFrameNowMs();
                long windowMs = FrameBudgetTracker.getCachedCoalesceWindowMs();
                boolean tickFrame = FrameBudgetTracker.hadClientTickThisFrame();
                long thresholdMs = tickFrame ? Math.min(Math.max(windowMs * 2L, 120L), 200L) : windowMs;
                int qSize = renderpulse$deferredSections.size();
                int budget = (qSize > 16) ? Math.max(4, qSize / 3) : (tickFrame ? 2 : 4);
                renderpulse$flushingDeferred = true;
                try {
                    LongIterator it = renderpulse$deferredSections.iterator();
                    while (it.hasNext() && budget > 0) {
                        long key = it.nextLong();
                        long lastMs = renderpulse$lastSectionDirtyMs.get(key);
                        if (nowMs - lastMs >= thresholdMs) {
                            it.remove();
                            renderpulse$sectionBurstCount.remove(key);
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

    @Inject(method = "setSectionDirty(IIIZ)V", at = @At("HEAD"), cancellable = true)
    private void renderpulse$onSetSectionDirty(int x, int y, int z, boolean important, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.isSameThread()) {
            return;
        }
        HiZOcclusionCuller.invalidateChunkSection(x, y, z);
        long key = SectionPos.asLong(x, y, z);
        if (important || renderpulse$flushingDeferred || FrameBudgetTracker.isEmbeddiumPresent()) {
            if (!renderpulse$deferredSections.isEmpty()) {
                renderpulse$deferredSections.remove(key);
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
            if (!renderpulse$deferredSections.isEmpty()) {
                renderpulse$deferredSections.remove(key);
            }
            return;
        }
        int windowMs = FrameBudgetTracker.getCachedCoalesceWindowMs();
        if (windowMs <= 0) {
            return;
        }

        long nowMs = FrameBudgetTracker.getFrameNowMs();
        long lastMs = renderpulse$lastSectionDirtyMs.get(key);
        if (lastMs != 0L && (nowMs - lastMs) < 250L) {
            int hits = renderpulse$sectionBurstCount.get(key) + 1;
            renderpulse$sectionBurstCount.put(key, hits);
            // Only coalesce repeating redstone/piston/farm bursts (>= 4 hits in 250ms), never nearby edits or initial load
            if (hits >= 4 && (nowMs - lastMs) < windowMs) {
                renderpulse$deferredSections.add(key);
                RenderPulseProfiler.recordChunkCoalesced();
                ci.cancel();
                return;
            }
        } else {
            renderpulse$sectionBurstCount.put(key, 1);
        }

        if (!renderpulse$deferredSections.isEmpty()) {
            renderpulse$deferredSections.remove(key);
        }
        renderpulse$lastSectionDirtyMs.put(key, nowMs);
        if (renderpulse$lastSectionDirtyMs.size() > 4096) {
            renderpulse$lastSectionDirtyMs.clear();
            renderpulse$sectionBurstCount.clear();
        }
    }
}
