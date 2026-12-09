package com.renderpulse.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.renderpulse.client.BerCullingHelper;
import com.renderpulse.client.ProxyCubeRenderer;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.bercache.BerMeshCacheManager;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.client.instancing.InstancedBerRenderer;
import com.renderpulse.config.RenderPulseConfigData;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts BlockEntityRenderer execution to apply distance/screen-size LOD culling
 * and gather per-type timing telemetry when the HUD profiler is active.
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityRenderDispatcherMixin {

    @Shadow
    public Camera camera;

    @Unique
    private static final ThreadLocal<Long> renderpulse$startNs = new ThreadLocal<>();

    @Unique
    private static final ThreadLocal<PoseStack> renderpulse$pushedFadePose = new ThreadLocal<>();

    @Unique
    private static final ThreadLocal<AABB[]> renderpulse$evalBounds = ThreadLocal.withInitial(() -> new AABB[1]);

    @Inject(
            method = "setupAndRender",
            at = @At("HEAD"),
            cancellable = true
    )
    private static <T extends BlockEntity> void renderpulse$onSetupAndRenderHead(
            BlockEntityRenderer<T> renderer,
            T blockEntity,
            float partialTick,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            CallbackInfo ci
    ) {
        if (BerCullingHelper.isNonMainWorldBlockEntity(blockEntity)
                || com.renderpulse.client.RenderPassContext.isNestedOrPortalPass()) {
            return;
        }
        Camera cam = net.minecraft.client.Minecraft.getInstance().gameRenderer.getMainCamera();
        AABB[] evalBounds = renderpulse$evalBounds.get();
        BerCullingHelper.Decision decision = BerCullingHelper.evaluateMainWorld(blockEntity, renderer, cam, evalBounds);
        AABB cachedAabb = evalBounds[0];
        evalBounds[0] = null;
        if (decision == BerCullingHelper.Decision.CULL) {
            RenderPulseProfiler.recordBerCulled();
            ci.cancel();
            return;
        }
        if (decision == BerCullingHelper.Decision.RENDER_PROXY) {
            ProxyCubeRenderer.renderProxy(blockEntity, poseStack, bufferSource,
                    RenderPulseProfiler.getTypeId(blockEntity.getType()));
            RenderPulseProfiler.recordBerCulled();
            ci.cancel();
            return;
        }
        if (HiZOcclusionCuller.isActive() && !BerCullingHelper.isNeverCull(blockEntity)) {
            boolean accurateBounds = BerCullingHelper.hasAccurateRenderBounds();
            boolean skipHiZ = renderer.shouldRenderOffScreen(blockEntity)
                    || (!accurateBounds && com.renderpulse.client.ModCompatRules.isDynamicEcosystemBer(
                    RenderPulseProfiler.getTypeId(blockEntity.getType()), renderer.getClass()));
            if (!skipHiZ) {
                AABB aabb = cachedAabb != null ? cachedAabb : BerCullingHelper.getRenderBoundingBox(renderer, blockEntity);
                if (!BerCullingHelper.isInfiniteOrOversizedAabb(aabb)) {
                    if (HiZOcclusionCuller.testAndSubmitBer(blockEntity.getBlockPos().asLong(), aabb)) {
                        RenderPulseProfiler.recordBerCulled();
                        ci.cancel();
                        return;
                    }
                }
            }
        }
        if (BerMeshCacheManager.tryHandleCached(blockEntity, renderer, partialTick, true)) {
            ci.cancel();
            return;
        }
        if (renderpulse$pushedFadePose.get() != null && renderpulse$pushedFadePose.get() != poseStack) {
            renderpulse$pushedFadePose.remove();
        }
        float fadeScale = BerCullingHelper.getSmoothFadeScale(blockEntity, renderer, cam, true);
        if (fadeScale < 0.999f && renderpulse$pushedFadePose.get() == null) {
            poseStack.pushPose();
            poseStack.translate(0.5, 0.5, 0.5);
            poseStack.scale(fadeScale, fadeScale, fadeScale);
            poseStack.translate(-0.5, -0.5, -0.5);
            renderpulse$pushedFadePose.set(poseStack);
        } else if (fadeScale >= 0.999f && InstancedBerRenderer.trySubmitInstanced(blockEntity, renderer, partialTick, cam, true)) {
            ci.cancel();
            return;
        }
        if (RenderPulseProfiler.isProfilingActive()) {
            renderpulse$startNs.set(System.nanoTime());
        }
    }

    @Inject(
            method = "setupAndRender",
            at = @At("RETURN")
    )
    private static <T extends BlockEntity> void renderpulse$onSetupAndRenderReturn(
            BlockEntityRenderer<T> renderer,
            T blockEntity,
            float partialTick,
            PoseStack poseStack,
            MultiBufferSource bufferSource,
            CallbackInfo ci
    ) {
        if (renderpulse$pushedFadePose.get() == poseStack) {
            renderpulse$pushedFadePose.remove();
            poseStack.popPose();
        }
        Long start = renderpulse$startNs.get();
        if (start != null) {
            renderpulse$startNs.remove();
            RenderPulseProfiler.recordBerRendered(blockEntity.getType(), System.nanoTime() - start);
        }
    }
}
