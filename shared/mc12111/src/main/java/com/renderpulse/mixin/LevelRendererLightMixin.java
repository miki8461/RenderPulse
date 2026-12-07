package com.renderpulse.mixin;

import com.renderpulse.client.LightColorCache;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Non-recursive per-tick render-thread cache for LevelRenderer.getLightColor(level, pos) on MC 1.21.11.
 */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererLightMixin {

    @Inject(
            method = "getLightColor(Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)I",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private static void renderpulse$onGetLightColorHead(
            BlockAndTintGetter level,
            BlockPos pos,
            CallbackInfoReturnable<Integer> cir
    ) {
        int cached = LightColorCache.getCached(level, pos);
        if (cached != Integer.MIN_VALUE) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(
            method = "getLightColor(Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)I",
            at = @At("RETURN"),
            require = 0
    )
    private static void renderpulse$onGetLightColorReturn(
            BlockAndTintGetter level,
            BlockPos pos,
            CallbackInfoReturnable<Integer> cir
    ) {
        LightColorCache.store(level, pos, cir.getReturnValueI());
    }
}
