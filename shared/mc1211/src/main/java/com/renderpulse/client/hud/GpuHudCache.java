package com.renderpulse.client.hud;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.renderpulse.platform.RenderPulsePlatform;
import com.renderpulse.client.FrameBudgetTracker;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.gl.GlStateSnapshot;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.mixin.BossOverlayAccessor;
import com.renderpulse.mixin.ChatComponentAccessor;
import com.renderpulse.mixin.GuiHudAccessor;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.BossEvent;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * GPU Offscreen HUD FBO Compositor:
 * Renders the 2D HUD (JourneyMap minimap, YSM paperdoll, ColorfulHearts, hotbar,
 * Shield HUD, RenderPulse HUD) into a dedicated transparent RGBA FBO at configurable
 * cadence (e.g. 20-30 Hz) or immediately whenever player/crosshair/profiler state changes.
 * On intermediate frames, all Java ForgeGui draw calls are skipped and the cached HUD texture
 * is composited via a single fullscreen GPU triangle (<0.03 ms), compatible with Oculus shaders.
 */
public final class GpuHudCache {

    private static final String FULLSCREEN_VERT = """
            #version 330 core
            out vec2 vUv;
            void main() {
                float x = (gl_VertexID == 1) ? 3.0 : -1.0;
                float y = (gl_VertexID == 2) ? 3.0 : -1.0;
                vUv = vec2(x, y) * 0.5 + 0.5;
                gl_Position = vec4(x, y, 0.0, 1.0);
            }
            """;

    private static final String COMPOSITE_FRAG = """
            #version 330 core
            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D uHudTex;

            void main() {
                vec4 c = texture(uHudTex, vUv);
                float maxRgb = max(c.r, max(c.g, c.b));
                if (c.a <= 0.001 && maxRgb <= 0.001) discard;
                float outA = (c.a <= 0.01 && maxRgb > 0.02) ? 1.0 : c.a;
                fragColor = vec4(c.rgb, outA);
            }
            """;

    private static TextureTarget hudTarget = null;
    private static int compositeProgram = 0;
    private static int emptyVao = 0;
    private static int uHudTexLoc = -1;
    private static boolean initFailed = false;

    private static boolean capturingHud = false;
    private static RenderTarget prevTarget = null;
    private static boolean cacheValid = false;
    private static long lastRefreshNs = 0L;
    // Render-thread scratch only. Keep the saved state in locals across the draw.
    private static final int[] GL_QUERY = new int[4];
    private static int lastFingerprint = 0;
    private static WeakReference<ClientLevel> fingerprintLevel;
    private static final long CONTENT_SAMPLE_NS = 100_000_000L;
    private static final ItemFingerprint[] HOTBAR = new ItemFingerprint[9];
    private static final ItemFingerprint OFFHAND = new ItemFingerprint();
    static {
        java.util.Arrays.setAll(HOTBAR, i -> new ItemFingerprint());
    }

    private static final int CHAT_SAMPLE_LINES = 24;

    private static long captureStartNs = 0L;
    private static boolean measuringPassthrough = false;
    private static double emaCaptureMs = 1.5;
    private static int completedCaptures = 0;
    private static boolean lightweightPassthrough = false;
    public interface YsmLiveHook {
        void render(Minecraft mc, GuiGraphics gg, float partialTick);
    }

    private static YsmLiveHook ysmLiveHook = null;
    private static int lastSelectedSlot = -1;
    private static Object xaeroClientEvents = null;
    private static MethodHandle xaeroPreHandle = null;
    private static boolean xaeroUsesDeltaTracker = false;
    private static boolean xaeroPassthroughFailed = false;
    private static boolean renderingXaeroWaypointsLive = false;
    private static boolean crosshairDeferred = false;
    private static boolean renderingCrosshairLive = false;
    private static boolean vignetteDeferred = false;
    private static boolean renderingVignetteLive = false;

    private static long statWindowStartNs = System.nanoTime();
    private static int totalFrames = 0;
    private static int skippedFrames = 0;
    private static volatile int snapSkipPercent = 0;

    private GpuHudCache() {}

    public static int getSkipPercent() {
        return snapSkipPercent;
    }

    public static double getAvgCaptureMs() {
        return emaCaptureMs;
    }

    public static boolean isLightweightPassthrough() {
        return lightweightPassthrough;
    }

    public static boolean isCapturing() {
        return capturingHud;
    }

    public static boolean isRenderingXaeroWaypointsLive() {
        return renderingXaeroWaypointsLive;
    }

    public static boolean isRenderingCrosshairLive() {
        return renderingCrosshairLive;
    }

    public static void markCrosshairDeferred() {
        crosshairDeferred = true;
    }

    public static boolean isRenderingVignetteLive() {
        return renderingVignetteLive;
    }

    public static void markVignetteDeferred() {
        vignetteDeferred = true;
    }

    public static boolean registerXaeroWaypointsHost(Object clientEvents) {
        if (clientEvents == null || xaeroPassthroughFailed) {
            return false;
        }
        if (xaeroClientEvents == clientEvents && xaeroPreHandle != null) {
            return true;
        }
        try {
            Method m = null;
            boolean usesDelta = false;
            try {
                m = clientEvents.getClass().getMethod("handleRenderGameOverlayEventPre", GuiGraphics.class, DeltaTracker.class);
                usesDelta = true;
            } catch (NoSuchMethodException ignored) {
                m = clientEvents.getClass().getMethod("handleRenderGameOverlayEventPre", GuiGraphics.class, float.class);
                usesDelta = false;
            }
            m.setAccessible(true);
            xaeroPreHandle = MethodHandles.publicLookup().unreflect(m);
            xaeroClientEvents = clientEvents;
            xaeroUsesDeltaTracker = usesDelta;
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.warn("Failed to bind Xaero live waypoints passthrough: {}", t.toString());
            xaeroPassthroughFailed = true;
            xaeroClientEvents = null;
            xaeroPreHandle = null;
            xaeroUsesDeltaTracker = false;
            return false;
        }
    }

    public static RenderTarget getActiveHudCaptureTarget() {
        return capturingHud ? hudTarget : null;
    }

    public static void setYsmLiveHook(YsmLiveHook hook) {
        ysmLiveHook = hook;
    }

    public static boolean hasYsmLiveHook() {
        return ysmLiveHook != null;
    }

    /** Reload listeners may run off-thread; the HUD and its fingerprints belong to the render thread. */
    public static void onResourceReload() {
        if (RenderSystem.isOnRenderThread()) {
            invalidate();
        } else {
            RenderSystem.recordRenderCall(GpuHudCache::invalidate);
        }
    }

    public static void invalidate() {
        cacheValid = false;
        fingerprintLevel = null;
        for (ItemFingerprint slot : HOTBAR) slot.clear();
        OFFHAND.clear();
        lastFingerprint = 0;
    }

    public static void ensureEnded() {
        if (!capturingHud && !measuringPassthrough && prevTarget == null) {
            return;
        }
        RenderTarget dst = prevTarget;
        boolean wasCapturing = capturingHud;
        capturingHud = false;
        measuringPassthrough = false;
        prevTarget = null;
        cacheValid = false;
        try {
            if (dst != null) dst.bindWrite(true);
        } finally {
            if (wasCapturing) {
                // Leave capture mode first so the blend mixin won't rewrite vanilla HUD defaults.
                RenderSystem.blendEquation(GL14.GL_FUNC_ADD);
                RenderSystem.defaultBlendFunc();
            }
        }
    }

    public static void onLoggingOut() {
        RenderSystem.recordRenderCall(GpuHudCache::destroyResources);
    }

    public static void destroyResources() {
        invalidate();
        ensureEnded();
        emaCaptureMs = 1.5;
        completedCaptures = 0;
        lightweightPassthrough = false;
        lastSelectedSlot = -1;
        xaeroClientEvents = null;
        xaeroPreHandle = null;
        xaeroPassthroughFailed = false;
        renderingXaeroWaypointsLive = false;
        crosshairDeferred = false;
        renderingCrosshairLive = false;
        vignetteDeferred = false;
        renderingVignetteLive = false;
        if (hudTarget != null) {
            hudTarget.destroyBuffers();
            hudTarget = null;
        }
        if (emptyVao != 0) {
            GL30.glDeleteVertexArrays(emptyVao);
            emptyVao = 0;
        }
        if (compositeProgram != 0) {
            GL20.glDeleteProgram(compositeProgram);
            compositeProgram = 0;
        }
        snapSkipPercent = 0;
    }

    private static boolean loggedExternalHudYield = false;
    private static boolean taczChecked = false;
    private static MethodHandle taczHoldGunHandle = null;

    private static boolean isHoldingTaczGun(LocalPlayer player) {
        if (player == null || !RenderPulsePlatform.isModLoaded("tacz")) {
            return false;
        }
        if (!taczChecked) {
            taczChecked = true;
            try {
                Class<?> cls = Class.forName("com.tacz.guns.api.item.IGun");
                Method m = cls.getMethod("mainHandHoldGun", LivingEntity.class);
                taczHoldGunHandle = MethodHandles.publicLookup().unreflect(m);
            } catch (Throwable ignored) {
                taczHoldGunHandle = null;
            }
        }
        MethodHandle h = taczHoldGunHandle;
        if (h == null) return false;
        try {
            return (boolean) h.invoke(player);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isActive(Minecraft mc) {
        if (RenderPulsePlatform.isVulkanModPresent()) {
            return false;
        }
        String externalHudMod = RenderPulsePlatform.getExternalHudCacheMod();
        if (externalHudMod != null) {
            if (!loggedExternalHudYield) {
                loggedExternalHudYield = true;
                RenderPulsePlatform.LOGGER.info(
                        "Detected external HUD caching mod '{}'; automatically yielding GPU HUD Cache to avoid UI flicker.",
                        externalHudMod
                );
            }
            return false;
        }
        return RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.enableGpuHudCache
                && !initFailed
                && mc.level != null
                && mc.player != null
                && !mc.options.hideGui
                && !mc.getDebugOverlay().showDebugScreen()
                && mc.screen == null
                && !mc.player.isScoping()
                && !mc.player.isSleeping()
                && !isHoldingTaczGun(mc.player)
                && mc.player.getTicksFrozen() <= 0
                && mc.player.spinningEffectIntensity <= 0.0f;
    }

    /**
     * @return true if cached HUD was composited onto the output target (caller must cancel Gui.render).
     */
    public static boolean onForgeGuiRenderHead(GuiGraphics gg, DeltaTracker deltaTracker) {
        ensureEnded();
        Minecraft mc = Minecraft.getInstance();
        if (!isActive(mc)) {
            cacheValid = false;
            if (fingerprintLevel != null) invalidate();
            return false;
        }
        if (fingerprintLevel == null || fingerprintLevel.get() != mc.level) {
            invalidate();
            fingerprintLevel = new WeakReference<>(mc.level);
        }

        if (lightweightPassthrough) {
            cacheValid = false;
            measuringPassthrough = true;
            captureStartNs = System.nanoTime();
            recordFrame(false, captureStartNs);
            return false;
        }

        if (!ensureProgram()) {
            cacheValid = false;
            return false;
        }

        // Capture output target BEFORE setting capturingHud=true
        RenderTarget outTarget = mc.getMainRenderTarget();
        if (outTarget == null || outTarget.width <= 0 || outTarget.height <= 0) {
            cacheValid = false;
            return false;
        }

        boolean outStencil = WorldUpscaler.isStencilEnabledSafe(outTarget);
        boolean resize = hudTarget == null || hudTarget.width != outTarget.width || hudTarget.height != outTarget.height;
        if (resize || (outStencil && !WorldUpscaler.isStencilEnabledSafe(hudTarget))) {
            cacheValid = false;
            try {
                if (resize) {
                    if (hudTarget != null) hudTarget.destroyBuffers();
                    hudTarget = null;
                    hudTarget = new TextureTarget(outTarget.width, outTarget.height, true, Minecraft.ON_OSX);
                }
                if (outStencil) WorldUpscaler.enableStencilSafe(hudTarget);
                hudTarget.bindWrite(true);
                hudTarget.checkStatus();
            } catch (Throwable t) {
                initFailed = true;
                TextureTarget failed = hudTarget;
                hudTarget = null;
                try {
                    if (failed != null) failed.destroyBuffers();
                } catch (Throwable cleanup) {
                    t.addSuppressed(cleanup);
                }
                RenderPulsePlatform.LOGGER.error("HUD framebuffer unavailable; using vanilla HUD.", t);
                return false;
            } finally {
                outTarget.bindWrite(true);
            }
        }

        long now = System.nanoTime();
        int hz = Math.max(10, RenderPulseConfigData.hudCacheRefreshHz);
        long intervalNs = 1_000_000_000L / hz;
        long minInteractiveIntervalNs;
        if (emaCaptureMs < 1.5) {
            minInteractiveIntervalNs = 16_000_000L; // ~60 Hz
        } else if (emaCaptureMs < 4.0) {
            minInteractiveIntervalNs = Math.min(intervalNs, 33_000_000L); // ~30 Hz
        } else {
            minInteractiveIntervalNs = Math.max(intervalNs, 45_000_000L); // ~20-22 Hz
        }
        int curSlot = mc.player.getInventory().selected;
        boolean hotbarChanged = (curSlot != lastSelectedSlot);
        if (!hotbarChanged && FrameBudgetTracker.isHeavyFrame()) {
            minInteractiveIntervalNs = Math.max(minInteractiveIntervalNs, 90_000_000L);
        }

        int fp = computeFingerprint(mc, curSlot, now);
        long elapsedNs = now - lastRefreshNs;
        boolean fpChanged = (fp != lastFingerprint);
        boolean withinIdleWindow = elapsedNs < intervalNs
                || (elapsedNs < intervalNs * 3L && FrameBudgetTracker.shouldDeferIdleWork(9.5));
        boolean deferSlowFrame = !fpChanged && !hotbarChanged
                && elapsedNs < intervalNs * 4L
                && (FrameBudgetTracker.hadClientTickThisFrame()
                        || FrameBudgetTracker.getTotalFrameMs() >= 10.5);
        boolean throttleBurst = fpChanged && (elapsedNs < minInteractiveIntervalNs);
        if (cacheValid && (deferSlowFrame || throttleBurst || (!fpChanged && withinIdleWindow))) {
            gg.flush();
            recordFrame(true, now);
            renderVignetteLive(mc, outTarget, gg);
            renderXaeroWaypointsLive(outTarget, gg, deltaTracker);
            compositeOnto(outTarget);
            renderCrosshairLive(mc, outTarget, gg, deltaTracker);
            renderYsmExtraPlayerLive(mc, gg, deltaTracker.getGameTimeDeltaPartialTick(false));
            return true;
        }

        gg.flush();
        recordFrame(false, now);
        prevTarget = outTarget;
        lastFingerprint = fp;
        lastSelectedSlot = curSlot;
        lastRefreshNs = now;
        captureStartNs = now;
        crosshairDeferred = false;
        vignetteDeferred = false;
        capturingHud = true;
        try {
            prepareCaptureTarget();
        } catch (RuntimeException | Error failure) {
            ensureEnded();
            throw failure;
        }
        return false;
    }

    private static void prepareCaptureTarget() {
        hudTarget.bindWrite(true);
        RenderSystem.disableScissor();
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.depthMask(true);
        RenderSystem.clearColor(0.0f, 0.0f, 0.0f, 0.0f);
        RenderSystem.clearDepth(1.0);
        int clearMask = GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT;
        if (WorldUpscaler.isStencilEnabledSafe(hudTarget)) {
            GL11.glStencilMask(0xFF);
            RenderSystem.clearStencil(0);
            clearMask |= GL11.GL_STENCIL_BUFFER_BIT;
        }
        RenderSystem.clear(clearMask, Minecraft.ON_OSX);
        RenderSystem.blendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
    }

    public static void onForgeGuiRenderReturn(GuiGraphics gg, DeltaTracker deltaTracker) {
        if (measuringPassthrough) {
            measuringPassthrough = false;
            double ms = (System.nanoTime() - captureStartNs) / 1_000_000.0;
            emaCaptureMs = emaCaptureMs * 0.85 + ms * 0.15;
            if (emaCaptureMs >= 1.0) {
                lightweightPassthrough = false;
            }
            return;
        }
        if (!capturingHud) return;
        RenderTarget dst = prevTarget;
        cacheValid = false;
        try {
            gg.flush();
        } finally {
            ensureEnded();
        }
        double ms = (System.nanoTime() - captureStartNs) / 1_000_000.0;
        emaCaptureMs = (completedCaptures == 0) ? ms : (emaCaptureMs * 0.8 + ms * 0.2);
        completedCaptures++;
        if (completedCaptures >= 8 && emaCaptureMs < 0.70) {
            lightweightPassthrough = true;
        }

        cacheValid = hudTarget != null;
        if (dst != null) {
            if (cacheValid) {
                Minecraft mc = Minecraft.getInstance();
                renderVignetteLive(mc, dst, gg);
                renderXaeroWaypointsLive(dst, gg, deltaTracker);
                compositeOnto(dst);
                renderCrosshairLive(mc, dst, gg, deltaTracker);
                renderYsmExtraPlayerLive(mc, gg, deltaTracker.getGameTimeDeltaPartialTick(false));
            } else {
                dst.bindWrite(true);
            }
        }
    }

    private static void renderXaeroWaypointsLive(RenderTarget dst, GuiGraphics gg, DeltaTracker deltaTracker) {
        if (xaeroPassthroughFailed || xaeroClientEvents == null || xaeroPreHandle == null) {
            return;
        }
        renderingXaeroWaypointsLive = true;
        GlStateSnapshot saved = GlStateSnapshot.capture();
        try {
            dst.bindWrite(true);
            RenderSystem.disableScissor();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            if (xaeroUsesDeltaTracker) {
                xaeroPreHandle.invoke(xaeroClientEvents, gg, deltaTracker);
            } else {
                xaeroPreHandle.invoke(xaeroClientEvents, gg, deltaTracker.getGameTimeDeltaPartialTick(false));
            }
            gg.flush();
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.warn("Xaero live waypoints passthrough disabled due to error: {}", t.toString());
            xaeroPassthroughFailed = true;
            xaeroClientEvents = null;
            xaeroPreHandle = null;
            xaeroUsesDeltaTracker = false;
        } finally {
            saved.restore();
            renderingXaeroWaypointsLive = false;
        }
    }

    private static void renderCrosshairLive(Minecraft mc, RenderTarget dst, GuiGraphics gg, DeltaTracker deltaTracker) {
        if (!crosshairDeferred || mc == null || mc.gui == null || dst == null) {
            return;
        }
        renderingCrosshairLive = true;
        GlStateSnapshot saved = GlStateSnapshot.capture();
        try {
            dst.bindWrite(true);
            RenderSystem.disableScissor();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.disableDepthTest();
            RenderSystem.depthMask(false);
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            ((GuiHudAccessor) mc.gui).renderpulse$invokeRenderCrosshair(gg, deltaTracker);
            gg.flush();
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.warn("Live crosshair passthrough failed; disabling deferred crosshair: {}", t.toString());
            crosshairDeferred = false;
        } finally {
            saved.restore();
            renderingCrosshairLive = false;
        }
    }

    private static void renderVignetteLive(Minecraft mc, RenderTarget dst, GuiGraphics gg) {
        if (!vignetteDeferred || mc == null || mc.gui == null || dst == null
                || mc.level == null || mc.getCameraEntity() == null) {
            return;
        }
        if (!Minecraft.useFancyGraphics()) {
            return;
        }
        renderingVignetteLive = true;
        GlStateSnapshot saved = GlStateSnapshot.capture();
        try {
            // The vignette multiplies the destination (ZERO, ONE_MINUS_SRC_COLOR), so it has to be
            // drawn against the live scene; drawn into the cleared HUD FBO it would vanish.
            // Runs before Xaero/composite so neither waypoints nor cached HUD get darkened.
            dst.bindWrite(true);
            RenderSystem.disableScissor();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            ((GuiHudAccessor) mc.gui).renderpulse$invokeRenderVignette(gg, mc.getCameraEntity());
            gg.flush();
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.warn("Live vignette passthrough failed; disabling deferred vignette: {}", t.toString());
            vignetteDeferred = false;
        } finally {
            saved.restore();
            renderingVignetteLive = false;
        }
    }

    private static void renderYsmExtraPlayerLive(Minecraft mc, GuiGraphics gg, float partialTick) {
        YsmLiveHook hook = ysmLiveHook;
        if (hook == null || mc == null) {
            return;
        }
        try {
            hook.render(mc, gg, partialTick);
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.warn("YSM live overlay passthrough disabled due to error: {}", t.toString());
            ysmLiveHook = null;
        }
    }

    private static void compositeOnto(RenderTarget dst) {
        if (hudTarget == null) return;
        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        boolean prevSrgb = GL11.glIsEnabled(GL30.GL_FRAMEBUFFER_SRGB);
        boolean prevStencil = GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
        GL11.glGetIntegerv(GL11.GL_COLOR_WRITEMASK, GL_QUERY);
        boolean red = GL_QUERY[0] != 0, green = GL_QUERY[1] != 0;
        boolean blue = GL_QUERY[2] != 0, alpha = GL_QUERY[3] != 0;
        boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int prevDepthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        int prevBlendSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        int prevBlendDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        int prevBlendSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        int prevBlendDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        int prevBlendEqRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
        int prevBlendEqA = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
        int sx = 0, sy = 0, sw = 0, sh = 0;
        if (prevScissor) {
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, GL_QUERY);
            sx = GL_QUERY[0]; sy = GL_QUERY[1]; sw = GL_QUERY[2]; sh = GL_QUERY[3];
        }
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, GL_QUERY);
        int vx = GL_QUERY[0], vy = GL_QUERY[1], vw = GL_QUERY[2], vh = GL_QUERY[3];
        try {
            BufferUploader.reset();
            dst.bindWrite(true);

            GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            GL11.glDisable(GL11.GL_STENCIL_TEST);
            RenderSystem.disableScissor();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.disableDepthTest();
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            RenderSystem.enableBlend();
            RenderSystem.blendEquation(GL14.GL_FUNC_ADD);
            RenderSystem.blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE);

            GlStateManager._glBindVertexArray(emptyVao);
            GlStateManager._glUseProgram(compositeProgram);
            GL20.glUniform1i(uHudTexLoc, 0);
            drawHudTexture(hudTarget.getColorTextureId());
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("GPU HUD Cache composite failed; disabling.", t);
            initFailed = true;
            cacheValid = false;
        } finally {
            if (prevSrgb) GL11.glEnable(GL30.GL_FRAMEBUFFER_SRGB); else GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            if (prevStencil) GL11.glEnable(GL11.GL_STENCIL_TEST); else GL11.glDisable(GL11.GL_STENCIL_TEST);
            BufferUploader.reset();
            GlStateManager._glBindVertexArray(prevVao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
            GlStateManager._glUseProgram(prevProgram);
            RenderSystem.depthMask(prevDepthMask);
            RenderSystem.depthFunc(prevDepthFunc);
            GL20.glBlendEquationSeparate(prevBlendEqRgb, prevBlendEqA);
            RenderSystem.blendFuncSeparate(prevBlendSrcRgb, prevBlendDstRgb, prevBlendSrcA, prevBlendDstA);
            if (prevBlend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
            if (prevDepth) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
            if (prevCull) RenderSystem.enableCull(); else RenderSystem.disableCull();
            if (prevScissor) RenderSystem.enableScissor(sx, sy, sw, sh);
            else RenderSystem.disableScissor();
            RenderSystem.colorMask(red, green, blue, alpha);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            RenderSystem.viewport(vx, vy, vw, vh);
        }
    }

    // A mod may have selected a unit beyond GlStateManager's cache. Keep this scope
    // entirely native so the engine's cached unit and bindings are never changed.
    private static void drawHudTexture(int texture) {
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        if (prevActiveTex != GL13.GL_TEXTURE0) GL13.glActiveTexture(GL13.GL_TEXTURE0);
        try {
            int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            try {
                GL33.glBindSampler(0, 0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            } finally {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
                GL33.glBindSampler(0, prevSampler0);
            }
        } finally {
            if (prevActiveTex != GL13.GL_TEXTURE0) GL13.glActiveTexture(prevActiveTex);
        }
    }

    private static void recordFrame(boolean skipped, long nowNs) {
        totalFrames++;
        if (skipped) {
            skippedFrames++;
        }
        if (nowNs - statWindowStartNs >= 500_000_000L) {
            snapSkipPercent = totalFrames > 0 ? Math.round(skippedFrames * 100.0f / totalFrames) : 0;
            totalFrames = 0;
            skippedFrames = 0;
            statWindowStartNs = nowNs;
        }
    }

    private static int computeFingerprint(Minecraft mc, int selected, long now) {
        LocalPlayer p = mc.player;
        if (p == null) return 0;

        int h = 17;
        h = 31 * h + selected;
        h = 31 * h + Float.floatToRawIntBits(p.getHealth());
        h = 31 * h + Float.floatToRawIntBits(p.getAbsorptionAmount());
        h = 31 * h + p.getArmorValue();
        var food = p.getFoodData();
        h = 31 * h + food.getFoodLevel();
        h = 31 * h + Float.floatToRawIntBits(food.getSaturationLevel());
        h = 31 * h + p.experienceLevel;
        h = 31 * h + Float.floatToRawIntBits(p.experienceProgress);
        h = 31 * h + p.getAirSupply();
        h = 31 * h + p.hurtTime;
        h = 31 * h + (p.isUsingItem() ? 1 : 0);
        h = 31 * h + Math.round(p.getAttackStrengthScale(0.0f) * 20.0f);
        h = 31 * h + Math.round(p.getJumpRidingScale() * 20.0f);
        if (p.getVehicle() instanceof LivingEntity mount) {
            h = 31 * h + Float.floatToRawIntBits(mount.getHealth());
        }
        Collection<MobEffectInstance> effects = p.getActiveEffects();
        h = 31 * h + effects.size();
        for (MobEffectInstance eff : effects) {
            h = 31 * h + System.identityHashCode(eff.getEffect());
            h = 31 * h + (eff.getDuration() >> 4);
            h = 31 * h + eff.getAmplifier();
        }
        var inventory = p.getInventory();
        for (int i = 0; i < HOTBAR.length; i++) {
            ItemStack stack = i == selected ? p.getMainHandItem() : inventory.getItem(i);
            h = 31 * h + HOTBAR[i].hash(stack, now);
        }
        h = 31 * h + OFFHAND.hash(p.getOffhandItem(), now);
        h = 31 * h + hitResultHash(mc.hitResult);
        h = 31 * h + RenderPulseProfiler.getSnapshotVersion();
        h = 31 * h + mc.options.getCameraType().ordinal();
        h = 31 * h + (mc.options.keyPlayerList.isDown() ? 1 : 0);
        if (mc.gui != null) {
            GuiHudAccessor gha = (GuiHudAccessor) mc.gui;
            h = 31 * h + gha.renderpulse$getOverlayMessageTime();
            h = 31 * h + gha.renderpulse$getTitleTime();
            h = 31 * h + gha.renderpulse$getToolHighlightTimer();
            var overlay = mc.gui.getBossOverlay();
            if (overlay != null) {
                Map<?, ?> bosses = ((BossOverlayAccessor) overlay).renderpulse$getEvents();
                if (bosses != null && !bosses.isEmpty()) {
                    h = 31 * h + bosses.size();
                    for (Map.Entry<?, ?> entry : bosses.entrySet()) {
                        h = 31 * h + (entry.getKey() != null ? entry.getKey().hashCode() : 0);
                        Object ev = entry.getValue();
                        if (ev instanceof BossEvent be) {
                            h = 31 * h + Float.floatToRawIntBits(be.getProgress());
                            h = 31 * h + be.getName().hashCode();
                            h = 31 * h + be.getColor().ordinal();
                            h = 31 * h + be.getOverlay().ordinal();
                        }
                    }
                }
            }
            var chat = mc.gui.getChat();
            if (chat != null) {
                List<?> lines = ((ChatComponentAccessor) chat).renderpulse$getTrimmedMessages();
                h = 31 * h + chatFingerprint(lines);
            }
        }
        return h;
    }

    // Sample newest immutable lines each render frame, including replacements and rewraps.
    // Keep no chat references and never walk the entire extended history.
    private static int chatFingerprint(List<?> lines) {
        if (lines == null) return 0;
        int size = lines.size();
        int hash = 31 * System.identityHashCode(lines) + size;
        for (int i = 0, n = Math.min(size, CHAT_SAMPLE_LINES); i < n; i++) {
            hash = 31 * hash + System.identityHashCode(lines.get(i));
        }
        return hash;
    }

    // Only materialize the component patch on change or to catch in-place edits.
    private static final class ItemFingerprint {
        private ItemStack lastStack;
        private int lastBase, content;
        private long sampledAt;

        int hash(ItemStack stack, long now) {
            if (stack.isEmpty()) {
                clear();
                return 0;
            }
            int base = 31 * System.identityHashCode(stack.getItem()) + stack.getCount();
            base = 31 * base + stack.getDamageValue();
            if (stack != lastStack || base != lastBase || now - sampledAt >= CONTENT_SAMPLE_NS) {
                content = stack.getComponentsPatch().hashCode();
                lastStack = stack;
                lastBase = base;
                sampledAt = now;
            }
            return 31 * base + content;
        }

        void clear() {
            lastStack = null;
        }
    }

    private static int hitResultHash(HitResult hit) {
        if (hit == null) return 0;
        HitResult.Type type = hit.getType();
        if (type == HitResult.Type.MISS) return 1;
        if (hit instanceof BlockHitResult bhr) {
            BlockPos bp = bhr.getBlockPos();
            return 31 * (31 * bp.hashCode() + bhr.getDirection().ordinal()) + 2;
        }
        if (hit instanceof EntityHitResult ehr) {
            return 31 * ehr.getEntity().getId() + 3;
        }
        return type.ordinal() + 4;
    }

    private static boolean ensureProgram() {
        if (initFailed) return false;
        if (compositeProgram != 0 && emptyVao != 0) return true;
        int newVao = 0;
        int vs = 0;
        int fs = 0;
        int prog = 0;
        try {
            if (!GL.getCapabilities().OpenGL33) {
                initFailed = true;
                return false;
            }
            newVao = GL30.glGenVertexArrays();
            vs = compileShader(GL20.GL_VERTEX_SHADER, FULLSCREEN_VERT);
            fs = compileShader(GL20.GL_FRAGMENT_SHADER, COMPOSITE_FRAG);
            prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vs);
            GL20.glAttachShader(prog, fs);
            GL20.glLinkProgram(prog);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException(GL20.glGetProgramInfoLog(prog));
            }
            GL20.glDeleteShader(vs);
            vs = 0;
            GL20.glDeleteShader(fs);
            fs = 0;
            emptyVao = newVao;
            compositeProgram = prog;
            uHudTexLoc = GL20.glGetUniformLocation(compositeProgram, "uHudTex");
            return true;
        } catch (Throwable t) {
            if (vs != 0) GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
            if (prog != 0) GL20.glDeleteProgram(prog);
            if (newVao != 0) GL30.glDeleteVertexArrays(newVao);
            RenderPulsePlatform.LOGGER.error("Failed to init GPU HUD Cache shader", t);
            initFailed = true;
            return false;
        }
    }

    private static int compileShader(int type, String src) {
        int sh = GL20.glCreateShader(type);
        GL20.glShaderSource(sh, src);
        GL20.glCompileShader(sh);
        if (GL20.glGetShaderi(sh, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(sh);
            GL20.glDeleteShader(sh);
            throw new IllegalStateException(log);
        }
        return sh;
    }
}
