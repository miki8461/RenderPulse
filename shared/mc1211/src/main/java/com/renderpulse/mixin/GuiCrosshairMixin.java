package com.renderpulse.mixin;

import com.renderpulse.client.hud.GpuHudCache;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Defers vanilla crosshair rendering during offscreen HUD FBO capture so it composites
 * live directly against the 3D scene (preserving ONE_MINUS_DST_COLOR inversion and preventing
 * opaque-black background boxes on resource packs like CozyUI).
 */
@Mixin(value = Gui.class, priority = 2000)
public abstract class GuiCrosshairMixin {

    @Inject(method = "renderCrosshair", at = @At("HEAD"), cancellable = true)
    private void renderpulse$onRenderCrosshairHead(GuiGraphics guiGraphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        if (GpuHudCache.isCapturing() && !GpuHudCache.isRenderingCrosshairLive()) {
            GpuHudCache.markCrosshairDeferred();
            ci.cancel();
        }
    }
}
