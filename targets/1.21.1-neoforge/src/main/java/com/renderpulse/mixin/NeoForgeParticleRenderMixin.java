package com.renderpulse.mixin;

import com.renderpulse.client.particle.GpuParticleRenderer;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Predicate;

/**
 * Hooks NeoForge 1.21.1's 5-arg ParticleEngine.render(..., Frustum, Predicate) overload cleanly.
 */
@Mixin(ParticleEngine.class)
public abstract class NeoForgeParticleRenderMixin {

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;Ljava/util/function/Predicate;)V",
            at = @At("HEAD"),
            remap = false,
            require = 0
    )
    private void renderpulse$onRenderParticlesNeoHead(
            LightTexture lightTexture,
            Camera camera,
            float partialTick,
            Frustum clippingHelper,
            Predicate<ParticleRenderType> renderTypePredicate,
            CallbackInfo ci
    ) {
        GpuParticleRenderer.beginParticlePass();
    }

    @Inject(
            method = "render(Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;Ljava/util/function/Predicate;)V",
            at = @At("RETURN"),
            remap = false,
            require = 0
    )
    private void renderpulse$onRenderParticlesNeoReturn(
            LightTexture lightTexture,
            Camera camera,
            float partialTick,
            Frustum clippingHelper,
            Predicate<ParticleRenderType> renderTypePredicate,
            CallbackInfo ci
    ) {
        GpuParticleRenderer.flushParticlePass(camera);
    }
}
