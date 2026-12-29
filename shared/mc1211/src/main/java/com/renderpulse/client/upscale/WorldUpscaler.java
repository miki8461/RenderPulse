package com.renderpulse.client.upscale;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.renderpulse.platform.RenderPulsePlatform;
import com.renderpulse.client.ImmersivePortalsCompat;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.config.RenderPulseConfigData;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

/**
 * 3D-Only Offscreen AMD FSR 1.0 (EASU + RCAS) World Upscaler.
 *
 * Strictly isolates scaling to a dedicated offscreen TextureTarget during GameRenderer.renderLevel()
 * so Minecraft's Window framebufferWidth/Height and guiScaledWidth/Height are NEVER mutated.
 * 2D HUD, menus, minimaps, and fonts always render at 100% native resolution without UI shrinking.
 */
public final class WorldUpscaler {

    private static TextureTarget worldTarget = null;
    private static TextureTarget easuTarget = null;

    private static int easuProgram = 0;
    private static int rcasProgram = 0;
    private static int emptyVao = 0;

    private static int uEasuSrcTex = -1;
    private static int uEasuSrcSize = -1;
    private static int uEasuDstSize = -1;

    private static int uRcasSrcTex = -1;
    private static int uRcasTexSize = -1;
    private static int uRcasSharpness = -1;

    private static boolean initFailed = false;
    private static RenderTarget activeWorldTarget = null;
    private static RenderTarget savedNativeTarget = null;
    private static boolean lastActiveThisFrame = false;
    private static boolean offscreenTargetBound = false;
    private static int offscreenFboId = -1;

    private static int lastRenderW = 0;
    private static int lastRenderH = 0;
    private static int lastNativeW = 0;
    private static int lastNativeH = 0;
    private static int lastScalePercent = 100;
    private static int lastSharpnessPercent = 50;
    private static int lastWorldDepthVersion = Integer.MIN_VALUE;
    private static boolean irisChecked = false;
    private static MethodHandle irisDepthVersionGetter = null;
    private static boolean stencilChecked = false;
    private static MethodHandle isStencilEnabledHandle = null;
    private static MethodHandle enableStencilHandle = null;

    private WorldUpscaler() {}

    public static RenderTarget getActiveWorldTarget() {
        return activeWorldTarget;
    }

    public static boolean isOffscreenFlagRaw() {
        return offscreenTargetBound;
    }

    public static void setOffscreenTargetBound(boolean bound, int fboId) {
        offscreenTargetBound = bound;
        offscreenFboId = bound ? fboId : -1;
    }

    public static boolean isOffscreenTargetBound() {
        if (activeWorldTarget == null || !offscreenTargetBound) {
            return false;
        }
        int drawFbo = GlStateManager._getInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (drawFbo != offscreenFboId) {
            offscreenTargetBound = false;
            offscreenFboId = -1;
            return false;
        }
        return true;
    }

    public static boolean isMainWorldDrawActive() {
        return activeWorldTarget != null && !isOffscreenTargetBound() && !OculusCompat.isRenderingShadows();
    }

    public static boolean isActive() {
        return lastActiveThisFrame;
    }

    public static int getRenderWidth() {
        return lastRenderW;
    }

    public static int getRenderHeight() {
        return lastRenderH;
    }

    public static int getNativeWidth() {
        return lastNativeW;
    }

    public static int getNativeHeight() {
        return lastNativeH;
    }

    public static int getScalePercent() {
        return lastScalePercent;
    }

    public static int getSharpnessPercent() {
        return lastSharpnessPercent;
    }

    private static boolean loggedExternalUpscalerYield = false;
    private static int renderLevelDepth = 0;

    public static void beginWorldPass() {
        if (renderLevelDepth++ > 0) {
            return;
        }
        activeWorldTarget = null;
        savedNativeTarget = null;
        offscreenTargetBound = false;
        offscreenFboId = -1;

        if (initFailed || !RenderPulseConfigData.masterEnabled
                || RenderPulsePlatform.isVulkanModPresent()
                || RenderPulsePlatform.isVivecraftPresent()) {
            deactivateIfNeeded();
            return;
        }

        if (ImmersivePortalsCompat.isRenderingPortal()) {
            return;
        }

        RenderPulseConfigData.UpscaleMode mode = RenderPulseConfigData.upscaleMode;
        if (mode == RenderPulseConfigData.UpscaleMode.OFF) {
            deactivateIfNeeded();
            return;
        }

        String extUpscaler = RenderPulsePlatform.getExternalUpscalerMod();
        if (extUpscaler != null) {
            if (!loggedExternalUpscalerYield) {
                loggedExternalUpscalerYield = true;
                RenderPulsePlatform.LOGGER.info(
                        "Detected external upscaler/frame-gen mod '{}'; automatically yielding RenderPulse 3D FSR to avoid temporal jitter.",
                        extUpscaler
                );
            }
            deactivateIfNeeded();
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            deactivateIfNeeded();
            return;
        }

        // Bypass Fabulous multi-target transparency chain when shaders are off
        if (!OculusCompat.isShaderPackInUse() && mc.options.graphicsMode().get() == GraphicsStatus.FABULOUS) {
            deactivateIfNeeded();
            return;
        }

        RenderTarget mainTarget = mc.getMainRenderTarget();
        if (mainTarget == null || mainTarget.width < 320 || mainTarget.height < 200) {
            lastActiveThisFrame = false;
            return;
        }

        // Preserve custom camera/replay/monitor FBOs (Exposure, ReplayMod, SecurityCraft) without hijacking or destroying buffers
        int curDrawFbo = GlStateManager._getInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (curDrawFbo != mainTarget.frameBufferId
                || mainTarget.width != mc.getWindow().getWidth()
                || mainTarget.height != mc.getWindow().getHeight()) {
            return;
        }

        int nativeW = mainTarget.width;
        int nativeH = mainTarget.height;
        float scale = mode.getScale();
        int scaledW = Math.max(320, Math.round(nativeW * scale) & ~7);
        int scaledH = Math.max(200, Math.round(nativeH * scale) & ~7);
        if (scaledW >= nativeW && scaledH >= nativeH) {
            deactivateIfNeeded();
            return;
        }

        if (!ensureShaders()) {
            mainTarget.bindWrite(true);
            lastActiveThisFrame = false;
            return;
        }

        double sharpness = RenderPulseConfigData.upscaleSharpness;
        boolean useRcas = sharpness > 0.001;

        boolean mainStencil = isStencilEnabledSafe(mainTarget);
        boolean targetChanged = false;
        if (worldTarget == null) {
            worldTarget = new TextureTarget(scaledW, scaledH, true, Minecraft.ON_OSX);
            if (mainStencil) {
                enableStencilSafe(worldTarget);
            }
            targetChanged = true;
        } else if (worldTarget.width != scaledW || worldTarget.height != scaledH) {
            worldTarget.resize(scaledW, scaledH, Minecraft.ON_OSX);
            if (mainStencil && !isStencilEnabledSafe(worldTarget)) {
                enableStencilSafe(worldTarget);
            }
            targetChanged = true;
        } else if (mainStencil && !isStencilEnabledSafe(worldTarget)) {
            enableStencilSafe(worldTarget);
            targetChanged = true;
        }

        int mainVer = getIrisDepthVersion(mainTarget);
        int worldVer = getIrisDepthVersion(worldTarget);
        if (targetChanged || (worldVer >= 0 && worldVer == mainVer)) {
            int guard = 0;
            while (worldVer >= 0 && (worldVer == mainVer || (targetChanged && worldVer == lastWorldDepthVersion)) && guard++ < 4) {
                worldTarget.resize(scaledW, scaledH, Minecraft.ON_OSX);
                if (mainStencil && !isStencilEnabledSafe(worldTarget)) {
                    enableStencilSafe(worldTarget);
                }
                worldVer = getIrisDepthVersion(worldTarget);
                targetChanged = true;
            }
            lastWorldDepthVersion = worldVer;
        }

        if (useRcas) {
            if (easuTarget == null) {
                easuTarget = new TextureTarget(nativeW, nativeH, false, Minecraft.ON_OSX);
            } else if (easuTarget.width != nativeW || easuTarget.height != nativeH) {
                easuTarget.resize(nativeW, nativeH, Minecraft.ON_OSX);
            }
        } else if (easuTarget != null) {
            easuTarget.destroyBuffers();
            easuTarget = null;
        }

        if (targetChanged) {
            HiZOcclusionCuller.invalidateDepthCache();
        }

        lastNativeW = nativeW;
        lastNativeH = nativeH;
        lastRenderW = scaledW;
        lastRenderH = scaledH;
        lastScalePercent = mode.getPercent();
        lastSharpnessPercent = (int) Math.round(sharpness * 100.0);
        lastActiveThisFrame = true;

        savedNativeTarget = mainTarget;
        activeWorldTarget = worldTarget;

        worldTarget.bindWrite(true);
        RenderSystem.disableScissor();
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.depthMask(true);
        RenderSystem.clearColor(0.0f, 0.0f, 0.0f, 1.0f);
        RenderSystem.clearDepth(1.0);
        int clearMask = GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT;
        if (isStencilEnabledSafe(worldTarget)) {
            RenderSystem.clearStencil(0);
            clearMask |= GL11.GL_STENCIL_BUFFER_BIT;
        }
        RenderSystem.clear(clearMask, Minecraft.ON_OSX);
    }

    public static void endWorldPass() {
        if (renderLevelDepth > 0 && --renderLevelDepth > 0) {
            return;
        }
        RenderTarget src = activeWorldTarget;
        RenderTarget dst = savedNativeTarget;
        activeWorldTarget = null;
        savedNativeTarget = null;
        offscreenTargetBound = false;
        offscreenFboId = -1;

        if (src == null || dst == null) {
            return;
        }

        boolean restoreSrgb = GL11.glIsEnabled(GL30.GL_FRAMEBUFFER_SRGB);
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        // Keep this pass's temporary bindings out of the engine cache, including external high units.
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        try {
            BufferUploader.reset();
            // Do not clear the vanilla shader: that would unbind its other samplers.
            if (restoreSrgb) {
                GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            }
            RenderSystem.disableBlend();
            RenderSystem.disableDepthTest();
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            RenderSystem.disableScissor();
            RenderSystem.colorMask(true, true, true, true);

            GL33.glBindSampler(0, 0);
            int srcTex = src.getColorTextureId();
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);

            GlStateManager._glBindVertexArray(emptyVao);

            float sharpness = (float) RenderPulseConfigData.upscaleSharpness;
            boolean useRcas = sharpness > 0.001f && easuTarget != null;

            if (useRcas) {
                easuTarget.bindWrite(true);
                GlStateManager._glUseProgram(easuProgram);
                GL20.glUniform1i(uEasuSrcTex, 0);
                GL20.glUniform2f(uEasuSrcSize, (float) src.width, (float) src.height);
                GL20.glUniform2f(uEasuDstSize, (float) dst.width, (float) dst.height);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

                dst.bindWrite(true);
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, easuTarget.getColorTextureId());
                GlStateManager._glUseProgram(rcasProgram);
                GL20.glUniform1i(uRcasSrcTex, 0);
                GL20.glUniform2i(uRcasTexSize, dst.width, dst.height);
                GL20.glUniform1f(uRcasSharpness, sharpness);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            } else {
                dst.bindWrite(true);
                GlStateManager._glUseProgram(easuProgram);
                GL20.glUniform1i(uEasuSrcTex, 0);
                GL20.glUniform2f(uEasuSrcSize, (float) src.width, (float) src.height);
                GL20.glUniform2f(uEasuDstSize, (float) dst.width, (float) dst.height);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            }

            // Copy scaled world depth back into mainTarget so post-world depth readers stay aligned
            if (src.getDepthTextureId() > 0 && dst.getDepthTextureId() > 0
                    && src.frameBufferId != 0 && dst.frameBufferId != 0) {
                GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, src.frameBufferId);
                GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, dst.frameBufferId);
                GL30.glBlitFramebuffer(
                        0, 0, src.width, src.height,
                        0, 0, dst.width, dst.height,
                        GL11.GL_DEPTH_BUFFER_BIT,
                        GL11.GL_NEAREST
                );
            }
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("WorldUpscaler FSR1 pass failed; disabling.", t);
            initFailed = true;
            lastActiveThisFrame = false;
        } finally {
            if (restoreSrgb) {
                GL11.glEnable(GL30.GL_FRAMEBUFFER_SRGB);
            }
            GL33.glBindSampler(0, prevSampler0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);
            GlStateManager._glBindVertexArray(0);
            GlStateManager._glUseProgram(prevProgram);
            RenderSystem.defaultBlendFunc();
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
            RenderSystem.enableCull();
            BufferUploader.reset();
            dst.bindWrite(true);
        }
    }

    public static void ensureEnded() {
        renderLevelDepth = 0;
        offscreenTargetBound = false;
        offscreenFboId = -1;
        if (activeWorldTarget == null && savedNativeTarget == null) {
            return;
        }
        RenderTarget dst = savedNativeTarget;
        activeWorldTarget = null;
        savedNativeTarget = null;
        if (dst != null) {
            dst.bindWrite(true);
        }
    }

    public static void onLoggingOut() {
        RenderSystem.recordRenderCall(WorldUpscaler::destroyResources);
    }

    private static void deactivateIfNeeded() {
        offscreenTargetBound = false;
        offscreenFboId = -1;
        lastActiveThisFrame = false;
        lastScalePercent = 100;
        lastRenderW = 0;
        lastRenderH = 0;
        if (worldTarget != null || easuTarget != null) {
            destroyTargets();
            HiZOcclusionCuller.invalidateDepthCache();
            Minecraft mc = Minecraft.getInstance();
            RenderTarget main = mc != null ? mc.getMainRenderTarget() : null;
            if (main != null) {
                main.bindWrite(true);
            }
        }
    }

    private static void destroyTargets() {
        activeWorldTarget = null;
        savedNativeTarget = null;
        offscreenTargetBound = false;
        offscreenFboId = -1;
        lastWorldDepthVersion = Integer.MIN_VALUE;
        if (worldTarget != null) {
            worldTarget.destroyBuffers();
            worldTarget = null;
        }
        if (easuTarget != null) {
            easuTarget.destroyBuffers();
            easuTarget = null;
        }
    }

    public static int getIrisDepthVersion(RenderTarget rt) {
        if (rt == null) {
            return -1;
        }
        if (!irisChecked) {
            irisChecked = true;
            for (String clsName : new String[]{
                    "net.irisshaders.iris.targets.Blaze3dRenderTargetExt",
                    "net.coderbot.iris.rendertarget.Blaze3dRenderTargetExt"
            }) {
                try {
                    Class<?> extClass = Class.forName(clsName);
                    Method m = extClass.getMethod("iris$getDepthBufferVersion");
                    irisDepthVersionGetter = MethodHandles.publicLookup().unreflect(m);
                    break;
                } catch (Throwable ignored) {
                    irisDepthVersionGetter = null;
                }
            }
        }
        if (irisDepthVersionGetter == null) {
            return -1;
        }
        try {
            return (int) irisDepthVersionGetter.invoke(rt);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void ensureStencilHandles() {
        if (stencilChecked) {
            return;
        }
        stencilChecked = true;
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        try {
            isStencilEnabledHandle = lookup.unreflect(RenderTarget.class.getMethod("isStencilEnabled"));
        } catch (Throwable ignored) {
            isStencilEnabledHandle = null;
        }
        try {
            enableStencilHandle = lookup.unreflect(RenderTarget.class.getMethod("enableStencil"));
        } catch (Throwable ignored) {
            enableStencilHandle = null;
        }
    }

    public static boolean isStencilEnabledSafe(RenderTarget rt) {
        if (rt == null) {
            return false;
        }
        ensureStencilHandles();
        if (isStencilEnabledHandle == null) {
            return false;
        }
        try {
            return (boolean) isStencilEnabledHandle.invoke(rt);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void enableStencilSafe(RenderTarget rt) {
        if (rt == null) {
            return;
        }
        ensureStencilHandles();
        if (enableStencilHandle == null) {
            return;
        }
        try {
            enableStencilHandle.invoke(rt);
        } catch (Throwable ignored) {
        }
    }

    public static void destroyResources() {
        destroyTargets();
        lastActiveThisFrame = false;
        lastScalePercent = 100;
        lastRenderW = 0;
        lastRenderH = 0;
        lastNativeW = 0;
        lastNativeH = 0;
        if (emptyVao != 0) {
            GL30.glDeleteVertexArrays(emptyVao);
            emptyVao = 0;
        }
        if (easuProgram != 0) {
            GL20.glDeleteProgram(easuProgram);
            easuProgram = 0;
        }
        if (rcasProgram != 0) {
            GL20.glDeleteProgram(rcasProgram);
            rcasProgram = 0;
        }
        HiZOcclusionCuller.invalidateDepthCache();
    }

    private static boolean ensureShaders() {
        if (easuProgram != 0 && rcasProgram != 0 && emptyVao != 0) {
            return true;
        }
        try {
            easuProgram = WorldUpscalerShaders.compileProgram(
                    WorldUpscalerShaders.FULLSCREEN_VERT, WorldUpscalerShaders.EASU_FRAG);
            uEasuSrcTex = GL20.glGetUniformLocation(easuProgram, "uSrcTex");
            uEasuSrcSize = GL20.glGetUniformLocation(easuProgram, "uSrcSize");
            uEasuDstSize = GL20.glGetUniformLocation(easuProgram, "uDstSize");

            rcasProgram = WorldUpscalerShaders.compileProgram(
                    WorldUpscalerShaders.FULLSCREEN_VERT, WorldUpscalerShaders.RCAS_FRAG);
            uRcasSrcTex = GL20.glGetUniformLocation(rcasProgram, "uSrcTex");
            uRcasTexSize = GL20.glGetUniformLocation(rcasProgram, "uTexSize");
            uRcasSharpness = GL20.glGetUniformLocation(rcasProgram, "uSharpness");

            emptyVao = GL30.glGenVertexArrays();
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Failed to compile WorldUpscaler FSR1 shaders; disabling.", t);
            destroyResources();
            initFailed = true;
            return false;
        }
    }
}
