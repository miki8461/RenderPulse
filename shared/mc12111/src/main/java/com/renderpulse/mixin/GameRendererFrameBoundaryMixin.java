package com.renderpulse.mixin;

import com.renderpulse.client.FrameBudgetTracker;
import com.renderpulse.client.RenderPassContext;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps CPU frame bookkeeping independent from optional OpenGL upscaling hooks (MC 1.21.11).
 * This mixin intentionally has no GL references so VulkanMod can still use the frame budget
 * and nested-render safety paths while yielding the GL-specific mixins.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererFrameBoundaryMixin {

    @Inject(method = "render", at = @At("HEAD"))
    private void renderpulse$onRenderHead(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        FrameBudgetTracker.onFrameStart();
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void renderpulse$onRenderReturn(DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo ci) {
        RenderPassContext.resetLevelRenderDepth();
    }
}
