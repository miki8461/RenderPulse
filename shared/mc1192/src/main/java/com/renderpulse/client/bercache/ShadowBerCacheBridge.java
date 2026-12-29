package com.renderpulse.client.bercache;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Matrix4f;
import com.renderpulse.platform.RenderPulsePlatform;
import com.renderpulse.config.RenderPulseConfigData;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.level.block.entity.BlockEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reuses main-pass compiled static BER GPU VBO sections inside Oculus/Iris Shadow Pass,
 * eliminating duplicate Java BER overhead while keeping accurate machine/pipe shadows.
 */
public final class ShadowBerCacheBridge {

    private static final List<CachedBerSection> SHADOW_ACTIVE_SECTIONS = new ArrayList<>();
    private static final BerBuckets<RenderType, CachedBerSection> SHADOW_BUCKETS = new BerBuckets<>();
    private static final PoseStack SHADOW_POSE = new PoseStack();

    private static long shadowFrame = 0L;
    private static boolean shadowPassActive = false;
    private static boolean shadowCamValid = false;
    private static boolean drawHookVerified = false;
    private static boolean shadowOnlyLight = false;
    private static boolean shadowDisabledOnError = false;
    private static double shadowCamX = 0.0;
    private static double shadowCamY = 0.0;
    private static double shadowCamZ = 0.0;

    private static int frameShadowHits = 0;
    private static int frameShadowOpaqueDraws = 0;
    private static int frameShadowTransDraws = 0;

    private static volatile boolean lastShadowPassActive = false;
    private static volatile double lastShadowTotalMs = 0.0;
    private static volatile double lastShadowBerMs = 0.0;
    private static volatile int lastShadowCachedHits = 0;
    private static volatile int lastShadowDrawCalls = 0;
    private static volatile int lastShadowSectionsDrawn = 0;
    private static volatile int lastShadowRenderedBers = 0;
    private static volatile int lastShadowRenderedEntities = 0;

    private ShadowBerCacheBridge() {}

    public static boolean isEnabled() {
        return !shadowDisabledOnError
                && BerMeshCacheManager.isActive()
                && RenderPulseConfigData.enableShadowBerMeshCache;
    }

    public static void resetShadowPassActive() {
        shadowPassActive = false;
        shadowCamValid = false;
    }

    public static void onShadowPassStart() {
        shadowFrame++;
        shadowPassActive = true;
        shadowCamValid = false;
        shadowOnlyLight = false;
        frameShadowHits = 0;
        frameShadowOpaqueDraws = 0;
        frameShadowTransDraws = 0;
        SHADOW_ACTIVE_SECTIONS.clear();
    }

    public static void beginShadowBlockEntities(double camX, double camY, double camZ, boolean onlyLight) {
        shadowOnlyLight = onlyLight;
        if (!onlyLight) {
            shadowCamX = camX;
            shadowCamY = camY;
            shadowCamZ = camZ;
            shadowCamValid = true;
        }
    }

    public static boolean tryHandleShadowCached(BlockEntity be, float partialTick) {
        if (!shadowPassActive || !shadowCamValid || !drawHookVerified || shadowOnlyLight || !isEnabled()) {
            return false;
        }
        CachedBerSection sec = BerMeshCacheManager.lookupStaticSectionForShadow(be, partialTick);
        if (sec == null) {
            return false;
        }
        if (sec.lastShadowActiveFrame != shadowFrame) {
            sec.lastShadowActiveFrame = shadowFrame;
            SHADOW_ACTIVE_SECTIONS.add(sec);
        }
        frameShadowHits++;
        return true;
    }

    public static void drawShadowCached(Matrix4f shadowModelView, Matrix4f shadowProjection, boolean transparentPass) {
        if (!shadowPassActive || !shadowCamValid || !isEnabled()
                || shadowModelView == null || shadowProjection == null) {
            return;
        }
        // The first pass after invalidation must render vanilla until the opaque hook fires.
        if (!transparentPass) drawHookVerified = true;
        if (SHADOW_ACTIVE_SECTIONS.isEmpty()) return;

        try (var scratch = SHADOW_BUCKETS.acquire()) {
            drawBuckets(shadowModelView, shadowProjection, transparentPass, scratch);
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Shadow Pass BER VBO Cache draw failed; disabling shadow cache.", t);
            shadowDisabledOnError = true;
            SHADOW_ACTIVE_SECTIONS.clear();
        }
    }

    private static void drawBuckets(Matrix4f shadowModelView, Matrix4f shadowProjection, boolean transparentPass,
                                    BerBuckets<RenderType, CachedBerSection> scratch) {
        Map<RenderType, List<CachedBerSection>> buckets = scratch.groups();
        for (int i = 0; i < SHADOW_ACTIVE_SECTIONS.size(); i++) {
            CachedBerSection sec = SHADOW_ACTIVE_SECTIONS.get(i);
            for (RenderType rt : sec.getCompiledVbos().keySet()) {
                if (BerCaptureSource.isTransparentRenderType(rt) == transparentPass) {
                    scratch.add(rt, sec);
                }
            }
        }
        if (buckets.isEmpty()) {
            return;
        }

        PoseStack pose = scratch == SHADOW_BUCKETS ? SHADOW_POSE : new PoseStack();
        Matrix4f mv = pose.last().pose();
        int drawCalls = 0;
        try (BerGlState state = BerMeshCacheManager.saveGlState(true)) {
            BufferUploader.reset();
            for (Map.Entry<RenderType, List<CachedBerSection>> e : buckets.entrySet()) {
                RenderType rt = e.getKey();
                List<CachedBerSection> list = e.getValue();
                try {
                    rt.setupRenderState();
                    restoreShadowFboAndViewport(state.drawFbo, state.readFbo, state.viewport);
                    // Respect global shadow cull disable without forcing culling onto NO_CULL types.
                    if (!state.cull) RenderSystem.disableCull();
                    ShaderInstance shader = RenderSystem.getShader();
                    if (shader != null) {
                        for (int i = 0; i < list.size(); i++) {
                            CachedBerSection sec = list.get(i);
                            VertexBuffer vbo = sec.getCompiledVbos().get(rt);
                            if (vbo == null || vbo.isInvalid()) {
                                continue;
                            }
                            mv.load(shadowModelView);
                            pose.translate(
                                    (float) (sec.originX - shadowCamX),
                                    (float) (sec.originY - shadowCamY),
                                    (float) (sec.originZ - shadowCamZ)
                            );
                            vbo.bind();
                            try {
                                vbo.drawWithShader(mv, shadowProjection, shader);
                            } finally {
                                VertexBuffer.unbind();
                            }
                            drawCalls++;
                        }
                    }
                } finally {
                    rt.clearRenderState();
                    restoreShadowFboAndViewport(state.drawFbo, state.readFbo, state.viewport);
                    if (state.cull) {
                        RenderSystem.enableCull();
                    } else {
                        RenderSystem.disableCull();
                    }
                }
            }
            if (transparentPass) {
                frameShadowTransDraws += drawCalls;
            } else {
                frameShadowOpaqueDraws += drawCalls;
            }
        }
    }

    private static void restoreShadowFboAndViewport(int prevDrawFbo, int prevReadFbo, int[] prevVp) {
        int curDraw = com.mojang.blaze3d.platform.GlStateManager._getInteger(org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int curRead = com.mojang.blaze3d.platform.GlStateManager._getInteger(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER_BINDING);
        if (curDraw != prevDrawFbo || curRead != prevReadFbo) {
            if (prevDrawFbo == prevReadFbo) {
                com.mojang.blaze3d.platform.GlStateManager._glBindFramebuffer(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, prevDrawFbo);
            } else {
                com.mojang.blaze3d.platform.GlStateManager._glBindFramebuffer(org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                com.mojang.blaze3d.platform.GlStateManager._glBindFramebuffer(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            }
        }
        if (prevVp[2] > 0 && prevVp[3] > 0) {
            com.mojang.blaze3d.platform.GlStateManager._viewport(prevVp[0], prevVp[1], prevVp[2], prevVp[3]);
            org.lwjgl.opengl.GL11.glViewport(prevVp[0], prevVp[1], prevVp[2], prevVp[3]);
        }
    }

    public static void onShadowPassEnd(double totalMs, double berMs, int renderedBers, int renderedEntities) {
        shadowPassActive = false;
        lastShadowTotalMs = (lastShadowTotalMs <= 0.0) ? totalMs : (0.85 * lastShadowTotalMs + 0.15 * totalMs);
        lastShadowBerMs = (lastShadowBerMs <= 0.0) ? berMs : (0.85 * lastShadowBerMs + 0.15 * berMs);
        lastShadowPassActive = true;
        lastShadowCachedHits = frameShadowHits;
        lastShadowDrawCalls = frameShadowOpaqueDraws + frameShadowTransDraws;
        lastShadowSectionsDrawn = SHADOW_ACTIVE_SECTIONS.size();
        lastShadowRenderedBers = Math.max(0, renderedBers - frameShadowHits);
        lastShadowRenderedEntities = renderedEntities;
        SHADOW_ACTIVE_SECTIONS.clear();
    }

    public static void clearTelemetryWhenNoShaders() {
        SHADOW_ACTIVE_SECTIONS.clear();
        resetShadowPassActive();
        shadowOnlyLight = false;
        drawHookVerified = false;
        lastShadowPassActive = false;
        lastShadowTotalMs = 0.0;
        lastShadowBerMs = 0.0;
        lastShadowCachedHits = 0;
        lastShadowDrawCalls = 0;
        lastShadowSectionsDrawn = 0;
        lastShadowRenderedBers = 0;
        lastShadowRenderedEntities = 0;
    }

    public static void resetOnInvalidate() {
        clearTelemetryWhenNoShaders();
        frameShadowHits = 0;
        frameShadowOpaqueDraws = 0;
        frameShadowTransDraws = 0;
    }

    public static void resetErrorFlag() {
        drawHookVerified = false;
        shadowDisabledOnError = false;
    }

    public static boolean isLastShadowPassActive() { return lastShadowPassActive; }
    public static boolean isShadowDisabledOnError() { return shadowDisabledOnError; }
    public static double getLastShadowTotalMs() { return lastShadowTotalMs; }
    public static double getLastShadowBerMs() { return lastShadowBerMs; }
    public static int getLastShadowCachedHits() { return lastShadowCachedHits; }
    public static int getLastShadowDrawCalls() { return lastShadowDrawCalls; }
    public static int getLastShadowSectionsDrawn() { return lastShadowSectionsDrawn; }
    public static int getLastShadowRenderedBers() { return lastShadowRenderedBers; }
    public static int getLastShadowRenderedEntities() { return lastShadowRenderedEntities; }
}
