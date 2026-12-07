package com.renderpulse.mixin;

import com.renderpulse.client.upscale.WorldUpscaler;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Finishes 3D-only AMD FSR 1.0 upscaling at the very tail of GameRenderer.renderLevel
 * before 2D HUD / GuiRenderer executes at 100% native resolution (MC 1.21.11).
 */
@Mixin(value = GameRenderer.class, priority = 2000)
public abstract class GameRendererUpscaleTailMixin {

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void renderpulse$onRenderLevelReturn(DeltaTracker deltaTracker, CallbackInfo ci) {
        WorldUpscaler.endWorldRender();
    }
}
