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
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.ShaderInstance;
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
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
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
    private static int lastFingerprint = 0;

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

    public static void invalidate() {
        cacheValid = false;
    }

    public static void ensureEnded() {
        if (!capturingHud && !measuringPassthrough && prevTarget == null) {
            return;
        }
        RenderTarget dst = prevTarget;
        capturingHud = false;
        measuringPassthrough = false;
        prevTarget = null;
        cacheValid = false;
        if (dst != null) {
            dst.bindWrite(true);
        }
    }

    public static void onLoggingOut() {
        RenderSystem.recordRenderCall(GpuHudCache::destroyResources);
    }

    public static void destroyResources() {
        capturingHud = false;
        measuringPassthrough = false;
        prevTarget = null;
        cacheValid = false;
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
        capturingHud = false;
        measuringPassthrough = false;
        Minecraft mc = Minecraft.getInstance();
        if (!isActive(mc)) {
            cacheValid = false;
            return false;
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
        if (hudTarget == null || hudTarget.width != outTarget.width || hudTarget.height != outTarget.height) {
            if (hudTarget != null) {
                hudTarget.destroyBuffers();
            }
            hudTarget = new TextureTarget(outTarget.width, outTarget.height, true, Minecraft.ON_OSX);
            if (outStencil) {
                WorldUpscaler.enableStencilSafe(hudTarget);
            }
            cacheValid = false;
        } else if (outStencil && !WorldUpscaler.isStencilEnabledSafe(hudTarget)) {
            WorldUpscaler.enableStencilSafe(hudTarget);
            cacheValid = false;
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

        int fp = computeFingerprint(mc);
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
            renderXaeroWaypointsLive(outTarget, gg, deltaTracker);
            renderVignetteLive(mc, outTarget, gg);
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
        return false;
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
        gg.flush();
        double ms = (System.nanoTime() - captureStartNs) / 1_000_000.0;
        emaCaptureMs = (completedCaptures == 0) ? ms : (emaCaptureMs * 0.8 + ms * 0.2);
        completedCaptures++;
        if (completedCaptures >= 8 && emaCaptureMs < 0.70) {
            lightweightPassthrough = true;
        }

        capturingHud = false;
        cacheValid = hudTarget != null;

        RenderTarget dst = prevTarget;
        prevTarget = null;
        if (dst != null) {
            if (cacheValid) {
                Minecraft mc = Minecraft.getInstance();
                renderXaeroWaypointsLive(dst, gg, deltaTracker);
                renderVignetteLive(mc, dst, gg);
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
        if (!vignetteDeferred || mc == null || mc.gui == null || dst == null || mc.level == null) {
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
        boolean disableSrgb = GL11.glIsEnabled(GL30.GL_FRAMEBUFFER_SRGB);
        boolean prevStencilTest = GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
        GlStateSnapshot saved = GlStateSnapshot.capture();
        int prevActiveTex = GlStateManager._getInteger(GL13.GL_ACTIVE_TEXTURE);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GlStateManager._getInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        try {
            BufferUploader.reset();
            ShaderInstance prevShader = RenderSystem.getShader();
            if (prevShader != null) {
                prevShader.clear();
            }
            dst.bindWrite(true);

            if (disableSrgb) {
                GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            }
            if (prevStencilTest) {
                GL11.glDisable(GL11.GL_STENCIL_TEST);
            }
            RenderSystem.disableScissor();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.disableDepthTest();
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            RenderSystem.enableBlend();
            RenderSystem.blendEquation(GL14.GL_FUNC_ADD);
            RenderSystem.blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ZERO, GL11.GL_ONE);

            GL33.glBindSampler(0, 0);
            GlStateManager._glBindVertexArray(emptyVao);
            GlStateManager._glUseProgram(compositeProgram);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(hudTarget.getColorTextureId());
            GL20.glUniform1i(uHudTexLoc, 0);

            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("GPU HUD Cache composite failed; disabling.", t);
            initFailed = true;
            cacheValid = false;
        } finally {
            if (disableSrgb) {
                GL11.glEnable(GL30.GL_FRAMEBUFFER_SRGB);
            }
            if (prevStencilTest) {
                GL11.glEnable(GL11.GL_STENCIL_TEST);
            }
            GL33.glBindSampler(0, prevSampler0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(prevTex0);
            GlStateManager._activeTexture(prevActiveTex);
            BufferUploader.reset();
            saved.restore();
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

    private static int computeFingerprint(Minecraft mc) {
        LocalPlayer p = mc.player;
        if (p == null) return 0;

        int h = 17;
        h = 31 * h + p.getInventory().selected;
        h = 31 * h + Float.floatToRawIntBits(p.getHealth());
        h = 31 * h + Float.floatToRawIntBits(p.getAbsorptionAmount());
        h = 31 * h + p.getArmorValue();
        h = 31 * h + p.getFoodData().getFoodLevel();
        h = 31 * h + Float.floatToRawIntBits(p.getFoodData().getSaturationLevel());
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
        h = 31 * h + itemHash(p.getMainHandItem());
        h = 31 * h + itemHash(p.getOffhandItem());
        h = 31 * h + hitResultHash(mc.hitResult);
        h = 31 * h + RenderPulseProfiler.getSnapshotVersion();
        h = 31 * h + mc.options.getCameraType().ordinal();
        h = 31 * h + (mc.options.keyPlayerList.isDown() ? 1 : 0);
        if (mc.gui != null) {
            GuiHudAccessor gha = (GuiHudAccessor) mc.gui;
            h = 31 * h + gha.renderpulse$getOverlayMessageTime();
            h = 31 * h + gha.renderpulse$getTitleTime();
            h = 31 * h + gha.renderpulse$getToolHighlightTimer();
            if (mc.gui.getBossOverlay() != null) {
                Map<?, ?> bosses = ((BossOverlayAccessor) mc.gui.getBossOverlay()).renderpulse$getEvents();
                if (bosses != null && !bosses.isEmpty()) {
                    h = 31 * h + bosses.size();
                    for (Object ev : bosses.values()) {
                        if (ev instanceof BossEvent be) {
                            h = 31 * h + Float.floatToRawIntBits(be.getProgress());
                        }
                    }
                }
            }
            if (mc.gui.getChat() != null) {
                List<?> lines = ((ChatComponentAccessor) mc.gui.getChat()).renderpulse$getTrimmedMessages();
                int size = lines != null ? lines.size() : 0;
                h = 31 * h + size;
                if (size > 0) {
                    h = 31 * h + System.identityHashCode(lines.get(0));
                }
            }
        }
        return h;
    }

    private static int itemHash(ItemStack stack) {
        if (stack.isEmpty()) return 0;
        int h = System.identityHashCode(stack.getItem());
        h = 31 * h + stack.getCount();
        h = 31 * h + stack.getDamageValue();
        h = 31 * h + stack.getComponentsPatch().hashCode();
        return h;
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
