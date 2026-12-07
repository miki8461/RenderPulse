package com.renderpulse.mixin;

import com.renderpulse.client.upscale.WorldUpscaler;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Starts 3D-only offscreen AMD FSR 1.0 rendering before GameRenderer.renderLevel (MC 1.21.11).
 */
@Mixin(value = GameRenderer.class, priority = 500)
public abstract class GameRendererUpscaleMixin {

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void renderpulse$onRenderLevelHead(DeltaTracker deltaTracker, CallbackInfo ci) {
        WorldUpscaler.beginWorldRender();
    }
}
