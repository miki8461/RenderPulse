package com.renderpulse.mixin;

import com.renderpulse.client.hud.GpuHudCache;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts Gui.render HEAD (priority 50) so all modded HUD layers are captured cleanly
 * into the offscreen HUD FBO and replayed without flicker on intermediate frames (MC 1.21.1).
 */
@Mixin(value = Gui.class, priority = 50)
public abstract class GuiCacheMixin {

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void renderpulse$onGuiRenderHead(GuiGraphics guiGraphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        if (GpuHudCache.onForgeGuiRenderHead(guiGraphics, deltaTracker)) {
            ci.cancel();
        }
    }

    @Inject(method = "renderVignette", at = @At("HEAD"), cancellable = true)
    private void renderpulse$onRenderVignette(GuiGraphics guiGraphics, Entity entity, CallbackInfo ci) {
        if (GpuHudCache.isCapturing() && !GpuHudCache.isRenderingVignetteLive()) {
            GpuHudCache.markVignetteDeferred();
            ci.cancel();
        }
    }
}
