package com.renderpulse.client.upscale;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import com.renderpulse.client.ImmersivePortalsCompat;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.platform.RenderPulsePlatform;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import java.nio.ByteBuffer;

/**
 * 3D-only Offscreen AMD FSR 1.0 (EASU + RCAS) Upscaler for MC 1.21.11 (OpenGL 3.3 Core).
 * Renders the 3D world into a scaled TextureTarget while keeping Window dimensions,
 * GuiRenderer, fonts, hotbar, and mod overlays (MiniHUD/Litematica) at 100% native resolution.
 */
public final class WorldUpscaler {

    private static TextureTarget scaledTarget = null;
    private static int scaledW = 0;
    private static int scaledH = 0;
    private static int nativeW = 0;
    private static int nativeH = 0;

    private static int easuProg = 0;
    private static int rcasProg = 0;
    private static int dummyVao = 0;
    private static int easuFbo = 0;
    private static int easuTex = 0;
    private static int easuW = 0;
    private static int easuH = 0;

    private static int mainColorFbo = 0;
    private static int mainColorFboTex = 0;
    private static int mainDepthFbo = 0;
    private static int mainDepthFboTex = 0;
    private static int scaledDepthFbo = 0;
    private static int scaledDepthFboTex = 0;

    private static int uEasuSrcTex = -1, uEasuSrcSize = -1, uEasuDstSize = -1;
    private static int uRcasSrcTex = -1, uRcasTexSize = -1, uRcasSharpness = -1;

    private static boolean shadersReady = false;
    private static boolean unsupported = false;
    private static boolean overrideMainTarget = false;
    private static boolean activeThisFrame = false;
    private static boolean loggedActive = false;
    private static boolean loggedExternalYield = false;
    private static RenderTarget savedRealMainTarget = null;

    private WorldUpscaler() {}

    public static boolean isOverridingMainTarget() {
        return overrideMainTarget && scaledTarget != null;
    }

    public static RenderTarget getScaledTarget() {
        return scaledTarget;
    }

    public static boolean isActive() {
        return activeThisFrame
                && !unsupported
                && RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.upscaleMode != RenderPulseConfigData.UpscaleMode.OFF;
    }

    public static int getRenderWidth() { return scaledW; }
    public static int getRenderHeight() { return scaledH; }
    public static int getNativeWidth() { return nativeW; }
    public static int getNativeHeight() { return nativeH; }
    public static int getScalePercent() { return Math.round(RenderPulseConfigData.upscaleMode.getScale() * 100.0f); }
    public static int getSharpnessPercent() { return Math.round((float) RenderPulseConfigData.upscaleSharpness * 100.0f); }

    public static void beginWorldRender() {
        activeThisFrame = false;
        overrideMainTarget = false;
        savedRealMainTarget = null;

        if (unsupported
                || !RenderPulseConfigData.masterEnabled
                || RenderPulseConfigData.upscaleMode == RenderPulseConfigData.UpscaleMode.OFF) {
            if (scaledTarget != null) {
                destroyScaledOnly();
            }
            return;
        }
        if (RenderPulsePlatform.isVulkanModPresent()
                || RenderPulsePlatform.isVivecraftPresent()
                || OculusCompat.isShaderPackInUse()
                || ImmersivePortalsCompat.isRenderingPortal()) {
            return;
        }
        String extUpscaler = RenderPulsePlatform.getExternalUpscalerMod();
        if (extUpscaler != null) {
            if (!loggedExternalYield) {
                loggedExternalYield = true;
                RenderPulsePlatform.LOGGER.info("Detected external upscaler '{}'; yielding RenderPulse 3D FSR 1.0.", extUpscaler);
            }
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return;
        }
        RenderTarget realMain = mc.getMainRenderTarget();
        if (realMain == null || realMain.width < 64 || realMain.height < 64) {
            return;
        }
        if (!(realMain.getColorTexture() instanceof GlTexture mainColorGl) || mainColorGl.isClosed()) {
            return;
        }
        if (!(realMain.getDepthTexture() instanceof GlTexture mainDepthGl) || mainDepthGl.isClosed()) {
            return;
        }

        int curNativeW = realMain.width;
        int curNativeH = realMain.height;
        float scale = RenderPulseConfigData.upscaleMode.getScale();
        int desiredW = Math.max(64, ((int) Math.round(curNativeW * scale)) & ~7);
        int desiredH = Math.max(64, ((int) Math.round(curNativeH * scale)) & ~7);
        if (desiredW >= curNativeW || desiredH >= curNativeH) {
            return;
        }

        if (!ensureShaders()) {
            return;
        }
        if (!ensureScaledTarget(desiredW, desiredH) || !ensureEasuTarget(curNativeW, curNativeH)) {
            return;
        }

        nativeW = curNativeW;
        nativeH = curNativeH;
        savedRealMainTarget = realMain;
        overrideMainTarget = true;
        activeThisFrame = true;

        if (!loggedActive) {
            loggedActive = true;
            RenderPulsePlatform.LOGGER.info(
                    "3D-only AMD FSR 1.0 active on MC 1.21.11 ({}x{} -> {}x{}, UI stays native).",
                    scaledW, scaledH, nativeW, nativeH
            );
        }
    }

    public static void endWorldRender() {
        if (!overrideMainTarget) {
            return;
        }
        overrideMainTarget = false;
        RenderTarget realMain = savedRealMainTarget;
        savedRealMainTarget = null;
        if (!activeThisFrame || scaledTarget == null || realMain == null) {
            return;
        }

        int srcColorTex = extractGlId(scaledTarget.getColorTexture());
        int srcDepthTex = extractGlId(scaledTarget.getDepthTexture());
        int dstColorTex = extractGlId(realMain.getColorTexture());
        int dstDepthTex = extractGlId(realMain.getDepthTexture());
        if (srcColorTex <= 0 || dstColorTex <= 0) {
            return;
        }

        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        int[] prevViewport = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);

        try {
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glColorMask(true, true, true, true);
            GL11.glDepthMask(false);
            GL33.glBindSampler(0, 0);
            GL30.glBindVertexArray(dummyVao);

            // Pass 1: EASU (scaledColor -> easuTex at native resolution)
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, easuFbo);
            GL11.glViewport(0, 0, nativeW, nativeH);
            GL20.glUseProgram(easuProg);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcColorTex);
            GL20.glUniform1i(uEasuSrcTex, 0);
            GL20.glUniform2f(uEasuSrcSize, (float) scaledW, (float) scaledH);
            GL20.glUniform2f(uEasuDstSize, (float) nativeW, (float) nativeH);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

            // Pass 2: RCAS (easuTex -> mainTarget color texture at native resolution)
            int dstFbo = getOrBindMainColorFbo(dstColorTex);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, dstFbo);
            GL11.glViewport(0, 0, nativeW, nativeH);
            GL20.glUseProgram(rcasProg);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, easuTex);
            GL20.glUniform1i(uRcasSrcTex, 0);
            GL20.glUniform2i(uRcasTexSize, nativeW, nativeH);
            GL20.glUniform1f(uRcasSharpness, (float) RenderPulseConfigData.upscaleSharpness);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

            // Pass 3: Depth blit (scaledDepth -> mainDepth, GL_NEAREST)
            if (srcDepthTex > 0 && dstDepthTex > 0) {
                int sDepthFbo = getOrBindScaledDepthFbo(srcDepthTex);
                int dDepthFbo = getOrBindMainDepthFbo(dstDepthTex);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, sDepthFbo);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, dDepthFbo);
                GL30.glBlitFramebuffer(
                        0, 0, scaledW, scaledH,
                        0, 0, nativeW, nativeH,
                        GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST
                );
            }
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("3D FSR 1.0 upscale pass failed; disabling upscaler.", t);
            unsupported = true;
            activeThisFrame = false;
        } finally {
            GL11.glDepthMask(true);
            if (prevBlend) GL11.glEnable(GL11.GL_BLEND); else GL11.glDisable(GL11.GL_BLEND);
            if (prevDepth) GL11.glEnable(GL11.GL_DEPTH_TEST); else GL11.glDisable(GL11.GL_DEPTH_TEST);
            if (prevCull) GL11.glEnable(GL11.GL_CULL_FACE); else GL11.glDisable(GL11.GL_CULL_FACE);
            if (prevScissor) GL11.glEnable(GL11.GL_SCISSOR_TEST); else GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL33.glBindSampler(0, prevSampler0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);
            GL30.glBindVertexArray(prevVao);
            GL20.glUseProgram(prevProg);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL11.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
        }
    }

    private static int extractGlId(GpuTexture tex) {
        if (tex instanceof GlTexture gl && !gl.isClosed()) {
            return gl.glId();
        }
        return 0;
    }

    private static int getOrBindMainColorFbo(int colorTexId) {
        if (mainColorFbo == 0) {
            mainColorFbo = GL30.glGenFramebuffers();
            mainColorFboTex = 0;
        }
        if (mainColorFboTex != colorTexId) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, mainColorFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorTexId, 0);
            mainColorFboTex = colorTexId;
        }
        return mainColorFbo;
    }

    private static int getOrBindMainDepthFbo(int depthTexId) {
        if (mainDepthFbo == 0) {
            mainDepthFbo = GL30.glGenFramebuffers();
            mainDepthFboTex = 0;
        }
        if (mainDepthFboTex != depthTexId) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, mainDepthFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depthTexId, 0);
            GL11.glDrawBuffer(GL11.GL_NONE);
            GL11.glReadBuffer(GL11.GL_NONE);
            mainDepthFboTex = depthTexId;
        }
        return mainDepthFbo;
    }

    private static int getOrBindScaledDepthFbo(int depthTexId) {
        if (scaledDepthFbo == 0) {
            scaledDepthFbo = GL30.glGenFramebuffers();
            scaledDepthFboTex = 0;
        }
        if (scaledDepthFboTex != depthTexId) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, scaledDepthFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depthTexId, 0);
            GL11.glDrawBuffer(GL11.GL_NONE);
            GL11.glReadBuffer(GL11.GL_NONE);
            scaledDepthFboTex = depthTexId;
        }
        return scaledDepthFbo;
    }

    private static boolean ensureScaledTarget(int w, int h) {
        if (scaledTarget != null && scaledW == w && scaledH == h) {
            return true;
        }
        try {
            if (scaledTarget != null) {
                scaledTarget.destroyBuffers();
            }
            scaledTarget = new TextureTarget("renderpulse_fsr1_3d", w, h, true);
            scaledW = w;
            scaledH = h;
            scaledDepthFboTex = 0;
            HiZOcclusionCuller.invalidateDepthCache();
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Failed to create scaled 3D TextureTarget ({}x{}).", w, h, t);
            unsupported = true;
            return false;
        }
    }

    private static boolean ensureEasuTarget(int w, int h) {
        if (easuFbo != 0 && easuTex != 0 && easuW == w && easuH == h) {
            return true;
        }
        int prevFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            if (easuTex != 0) { GL11.glDeleteTextures(easuTex); easuTex = 0; }
            if (easuFbo == 0) { easuFbo = GL30.glGenFramebuffers(); }
            easuTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, easuTex);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, easuFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, easuTex, 0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("EASU FBO incomplete: " + status);
            }
            easuW = w;
            easuH = h;
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Failed to create FSR 1.0 EASU target.", t);
            unsupported = true;
            return false;
        } finally {
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            GL13.glActiveTexture(prevActiveTex);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
        }
    }

    private static boolean ensureShaders() {
        if (shadersReady) return true;
        try {
            easuProg = WorldUpscalerShaders.compileProgram(WorldUpscalerShaders.FULLSCREEN_VERT, WorldUpscalerShaders.EASU_FRAG);
            rcasProg = WorldUpscalerShaders.compileProgram(WorldUpscalerShaders.FULLSCREEN_VERT, WorldUpscalerShaders.RCAS_FRAG);
            uEasuSrcTex = GL20.glGetUniformLocation(easuProg, "uSrcTex");
            uEasuSrcSize = GL20.glGetUniformLocation(easuProg, "uSrcSize");
            uEasuDstSize = GL20.glGetUniformLocation(easuProg, "uDstSize");
            uRcasSrcTex = GL20.glGetUniformLocation(rcasProg, "uSrcTex");
            uRcasTexSize = GL20.glGetUniformLocation(rcasProg, "uTexSize");
            uRcasSharpness = GL20.glGetUniformLocation(rcasProg, "uSharpness");
            dummyVao = GL30.glGenVertexArrays();
            shadersReady = true;
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Failed to compile 3D FSR 1.0 shaders; disabling upscaler.", t);
            unsupported = true;
            return false;
        }
    }

    private static void destroyScaledOnly() {
        if (scaledTarget != null) {
            scaledTarget.destroyBuffers();
            scaledTarget = null;
        }
        scaledW = 0;
        scaledH = 0;
        scaledDepthFboTex = 0;
        loggedActive = false;
    }

    public static void onLoggingOut() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.execute(WorldUpscaler::destroyResources);
        }
    }

    public static void destroyResources() {
        overrideMainTarget = false;
        activeThisFrame = false;
        savedRealMainTarget = null;
        destroyScaledOnly();
        if (easuTex != 0) { GL11.glDeleteTextures(easuTex); easuTex = 0; }
        if (easuFbo != 0) { GL30.glDeleteFramebuffers(easuFbo); easuFbo = 0; }
        if (mainColorFbo != 0) { GL30.glDeleteFramebuffers(mainColorFbo); mainColorFbo = 0; }
        if (mainDepthFbo != 0) { GL30.glDeleteFramebuffers(mainDepthFbo); mainDepthFbo = 0; }
        if (scaledDepthFbo != 0) { GL30.glDeleteFramebuffers(scaledDepthFbo); scaledDepthFbo = 0; }
        if (dummyVao != 0) { GL30.glDeleteVertexArrays(dummyVao); dummyVao = 0; }
        if (easuProg != 0) { GL20.glDeleteProgram(easuProg); easuProg = 0; }
        if (rcasProg != 0) { GL20.glDeleteProgram(rcasProg); rcasProg = 0; }
        mainColorFboTex = 0;
        mainDepthFboTex = 0;
        scaledDepthFboTex = 0;
        easuW = 0;
        easuH = 0;
        nativeW = 0;
        nativeH = 0;
        shadersReady = false;
    }
}
