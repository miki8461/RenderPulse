package com.renderpulse.mixin;

import com.mojang.blaze3d.platform.GlStateManager;
import com.renderpulse.client.hud.GpuHudCache;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures offscreen HUD FBO capture uses proper Porter-Duff premultiplied alpha
 * accumulation so transparent regions stay transparent instead of stamping alpha=1.0.
 */
@Mixin(GlStateManager.class)
public abstract class GlStateManagerBlendMixin {

    @Unique
    private static boolean renderpulse$adjusting = false;

    @Inject(method = "_blendFuncSeparate", at = @At("HEAD"), cancellable = true, remap = false)
    private static void renderpulse$onBlendFuncSeparate(
            int srcRgb, int dstRgb, int srcAlpha, int dstAlpha, CallbackInfo ci
    ) {
        if (renderpulse$adjusting || !GpuHudCache.isCapturing()) {
            return;
        }
        int newSrcA = srcAlpha;
        int newDstA = dstAlpha;
        if (srcRgb == GL11.GL_SRC_ALPHA && dstRgb == GL11.GL_ONE_MINUS_SRC_ALPHA) {
            newSrcA = GL11.GL_ONE;
            newDstA = GL11.GL_ONE_MINUS_SRC_ALPHA;
        } else if ((srcRgb == GL11.GL_ZERO
                || srcRgb == GL11.GL_ONE_MINUS_DST_COLOR
                || dstRgb == GL11.GL_ONE_MINUS_SRC_COLOR)
                && srcAlpha == GL11.GL_ONE && dstAlpha == GL11.GL_ZERO) {
            newSrcA = GL11.GL_ZERO;
            newDstA = GL11.GL_ONE;
        }
        if (newSrcA != srcAlpha || newDstA != dstAlpha) {
            renderpulse$adjusting = true;
            try {
                GlStateManager._blendFuncSeparate(srcRgb, dstRgb, newSrcA, newDstA);
            } finally {
                renderpulse$adjusting = false;
            }
            ci.cancel();
        }
    }

    @Inject(method = "_blendFunc", at = @At("HEAD"), cancellable = true, remap = false)
    private static void renderpulse$onBlendFunc(int srcFactor, int dstFactor, CallbackInfo ci) {
        if (renderpulse$adjusting || !GpuHudCache.isCapturing()) {
            return;
        }
        if (srcFactor == GL11.GL_SRC_ALPHA && dstFactor == GL11.GL_ONE_MINUS_SRC_ALPHA) {
            renderpulse$adjusting = true;
            try {
                GlStateManager._blendFuncSeparate(srcFactor, dstFactor, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            } finally {
                renderpulse$adjusting = false;
            }
            ci.cancel();
        }
    }
}
