package com.renderpulse.mixin;

import com.renderpulse.client.particle.GpuParticleRenderer;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks Forge 1.21.1's 4-arg ParticleEngine.render(LightTexture, Camera, float, Frustum) overload cleanly.
 */
@Mixin(ParticleEngine.class)
public abstract class ForgeParticleRenderMixin {

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V",
            at = @At("HEAD"),
            remap = false,
            require = 0
    )
    private void renderpulse$onRenderParticlesForgeHead(
            LightTexture lightTexture,
            Camera camera,
            float partialTick,
            Frustum clippingHelper,
            CallbackInfo ci
    ) {
        GpuParticleRenderer.beginParticlePass();
    }

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V",
            at = @At("RETURN"),
            remap = false,
            require = 0
    )
    private void renderpulse$onRenderParticlesForgeReturn(
            LightTexture lightTexture,
            Camera camera,
            float partialTick,
            Frustum clippingHelper,
            CallbackInfo ci
    ) {
        GpuParticleRenderer.flushParticlePass(camera);
    }
}
