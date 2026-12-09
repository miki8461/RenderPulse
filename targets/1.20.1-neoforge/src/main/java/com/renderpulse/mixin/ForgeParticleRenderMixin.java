package com.renderpulse.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.renderpulse.client.particle.GpuParticleRenderer;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks Forge 1.20.1's 6-arg ParticleEngine.render(..., Frustum) overload cleanly.
 */
@Mixin(ParticleEngine.class)
public abstract class ForgeParticleRenderMixin {

    @Inject(
            method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V",
            at = @At("HEAD"),
            remap = false,
            require = 0
    )
    private void renderpulse$onRenderParticlesForgeHead(
            PoseStack poseStack,
            MultiBufferSource.BufferSource bufferSource,
            LightTexture lightTexture,
            Camera camera,
            float partialTick,
            Frustum clippingHelper,
            CallbackInfo ci
    ) {
        GpuParticleRenderer.beginParticlePass();
    }

    @Inject(
            method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;)V",
            at = @At("RETURN"),
            remap = false,
            require = 0
    )
    private void renderpulse$onRenderParticlesForgeReturn(
            PoseStack poseStack,
            MultiBufferSource.BufferSource bufferSource,
            LightTexture lightTexture,
            Camera camera,
            float partialTick,
            Frustum clippingHelper,
            CallbackInfo ci
    ) {
        GpuParticleRenderer.flushParticlePass(poseStack, camera);
    }
}
