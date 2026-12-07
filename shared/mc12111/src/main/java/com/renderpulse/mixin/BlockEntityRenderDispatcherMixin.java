package com.renderpulse.mixin;

import com.renderpulse.client.BerCullingHelper;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.RenderPassContext;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks MC 1.21.11 BlockEntityRenderDispatcher.tryExtractRenderState to apply
 * smart BER LOD/shadow culling, GPU Hi-Z 2.0 wall-occlusion culling, and live profiling
 * before any BlockEntityRenderState allocation occurs.
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityRenderDispatcherMixin {

    @Shadow
    public abstract <E extends BlockEntity, S extends BlockEntityRenderState> BlockEntityRenderer<E, S> getRenderer(E blockEntity);

    @Unique
    private long renderpulse$berStartNs = 0L;

    @Unique
    private boolean renderpulse$berTimingActive = false;

    @Inject(method = "tryExtractRenderState", at = @At("HEAD"), cancellable = true)
    private <E extends BlockEntity, S extends BlockEntityRenderState> void renderpulse$onTryExtractHead(
            E blockEntity,
            float partialTick,
            ModelFeatureRenderer.CrumblingOverlay crumblingOverlay,
            CallbackInfoReturnable<S> cir
    ) {
        renderpulse$berTimingActive = false;
        if (blockEntity == null || RenderPassContext.isNestedOrPortalPass()) {
            return;
        }
        BlockEntityRenderer<E, S> renderer = this.getRenderer(blockEntity);
        if (renderer == null) {
            return;
        }

        boolean shadowPass = OculusCompat.isRenderingShadows();
        Minecraft mc = Minecraft.getInstance();
        Camera cam = mc.gameRenderer.getMainCamera();

        BerCullingHelper.Decision decision = BerCullingHelper.evaluate(blockEntity, renderer, cam);
        if (decision == BerCullingHelper.Decision.CULL) {
            if (!shadowPass) {
                RenderPulseProfiler.recordBerCulled();
            }
            cir.setReturnValue(null);
            return;
        }

        // GPU Hi-Z 2.0 occlusion culling for main-world BERs behind walls (yields duplicate checks when EntityCulling is installed)
        if (!shadowPass
                && HiZOcclusionCuller.isEntityBerHiZActive()
                && !BerCullingHelper.isNonMainWorldBlockEntity(blockEntity)
                && !BerCullingHelper.isNeverCull(blockEntity)
                && !renderer.shouldRenderOffScreen()) {
            AABB aabb = BerCullingHelper.getRenderBoundingBox(renderer, blockEntity);
            if (aabb != null && !BerCullingHelper.isInfiniteOrOversizedAabb(aabb)) {
                if (HiZOcclusionCuller.testAndSubmitBer(blockEntity.getBlockPos().asLong(), aabb)) {
                    RenderPulseProfiler.recordBerCulled();
                    cir.setReturnValue(null);
                    return;
                }
            }
        }

        if (!shadowPass && RenderPulseProfiler.isProfilingActive()) {
            renderpulse$berStartNs = System.nanoTime();
            renderpulse$berTimingActive = true;
        }
    }

    @Inject(method = "tryExtractRenderState", at = @At("RETURN"))
    private <E extends BlockEntity, S extends BlockEntityRenderState> void renderpulse$onTryExtractReturn(
            E blockEntity,
            float partialTick,
            ModelFeatureRenderer.CrumblingOverlay crumblingOverlay,
            CallbackInfoReturnable<S> cir
    ) {
        if (renderpulse$berTimingActive && blockEntity != null) {
            renderpulse$berTimingActive = false;
            if (cir.getReturnValue() != null) {
                RenderPulseProfiler.recordBerRendered(blockEntity.getType(), System.nanoTime() - renderpulse$berStartNs);
            }
        }
    }
}
