package com.renderpulse.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.renderpulse.client.upscale.WorldUpscaler;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Redirects Minecraft.getMainRenderTarget() to the scaled 3D TextureTarget strictly
 * during 3D world rendering when 3D FSR 1.0 is enabled, leaving Window & HUD native.
 */
@Mixin(Minecraft.class)
public abstract class MinecraftGetTargetMixin {

    @Inject(method = "getMainRenderTarget", at = @At("HEAD"), cancellable = true)
    private void renderpulse$onGetMainRenderTarget(CallbackInfoReturnable<RenderTarget> cir) {
        if (WorldUpscaler.isOverridingMainTarget()) {
            cir.setReturnValue(WorldUpscaler.getScaledTarget());
        }
    }
}
