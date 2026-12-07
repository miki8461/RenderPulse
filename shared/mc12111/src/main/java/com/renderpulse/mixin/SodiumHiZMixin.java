package com.renderpulse.mixin;

import com.renderpulse.client.hiz.HiZOcclusionCuller;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Extends Hi-Z 2.0 GPU occlusion culling to 16x16x16 Sodium 0.8 terrain RenderSections
 * inside DefaultChunkRenderer.getVisibleFaces on MC 1.21.11.
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer", remap = false)
public abstract class SodiumHiZMixin {

    @Inject(method = "getVisibleFaces(IIIIII)I", at = @At("HEAD"), cancellable = true, require = 0)
    private static void renderpulse$onGetVisibleFaces(
            int originX, int originY, int originZ,
            int chunkX, int chunkY, int chunkZ,
            CallbackInfoReturnable<Integer> cir
    ) {
        if (HiZOcclusionCuller.isChunkHiZActive()
                && HiZOcclusionCuller.testAndSubmitChunkSection(chunkX, chunkY, chunkZ)) {
            cir.setReturnValue(0);
        }
    }
}
