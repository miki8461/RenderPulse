package com.renderpulse.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.client.particle.GpuParticleRenderer;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.platform.RenderPulsePlatform;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Compact RenderPulse Profiler HUD and F6/F8 keybind handler for MC 1.21.11.
 */
public final class RenderPulseHud {

    public static final KeyMapping.Category KEY_CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath(RenderPulsePlatform.MOD_ID, "main")
    );

    public static final KeyMapping TOGGLE_HUD_KEY = new KeyMapping(
            "key.renderpulse.toggle_hud",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F8,
            KEY_CATEGORY
    );

    public static final KeyMapping OPEN_GUI_KEY = new KeyMapping(
            "key.renderpulse.open_gui",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F6,
            KEY_CATEGORY
    );

    private static int cachedSnapVer = -1;
    private static int cachedFps = -1;
    private static boolean cachedActive = false;
    private static boolean cachedShader = false;
    private static int cachedUpscaleW = 0;
    private static List<String> cachedLines = List.of();
    private static int cachedWidth = 285;
    private static int cachedHeight = 60;

    private RenderPulseHud() {}

    public static void onClientTickStart() {
        FrameBudgetTracker.onClientTickStart();
    }

    public static void onClientTickEnd() {
        FrameBudgetTracker.onClientTickEnd();
        LightColorCache.clearOnTick();
        while (OPEN_GUI_KEY.consumeClick()) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen == null) {
                mc.setScreen(new RenderPulseScreen(null));
            }
        }
        while (TOGGLE_HUD_KEY.consumeClick()) {
            boolean next = !RenderPulseConfigData.showProfilerHud;
            RenderPulseConfigData.showProfilerHud = next;
            RenderPulsePlatform.saveConfig();
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                mc.player.displayClientMessage(
                        Component.literal("§b[RenderPulse] §fProfiler HUD: " + (next ? "§aON" : "§cOFF")),
                        true
                );
            }
        }
    }

    public static void renderProfilerOverlay(GuiGraphics gg) {
        if (!RenderPulseConfigData.showProfilerHud) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui || mc.getDebugOverlay().showDebugScreen()) return;

        boolean active = RenderPulseConfigData.masterEnabled;
        boolean shader = OculusCompat.isShaderPackInUse();
        int fps = mc.getFps();
        int snapVer = RenderPulseProfiler.getSnapshotVersion();
        int upscaleW = WorldUpscaler.isActive() ? WorldUpscaler.getRenderWidth() : 0;

        if (snapVer != cachedSnapVer || fps != cachedFps || active != cachedActive
                || shader != cachedShader || upscaleW != cachedUpscaleW || cachedLines.isEmpty()) {
            rebuildCachedLines(mc, active, shader, fps, snapVer, upscaleW);
        }

        var font = mc.font;
        List<String> lines = cachedLines;
        int x = 8;
        int yStart = 8;

        gg.fill(x - 4, yStart - 4, x + cachedWidth, yStart + cachedHeight, 0x9010141C);
        int y = yStart;
        for (int i = 0; i < lines.size(); i++) {
            gg.drawString(font, lines.get(i), x, y, 0xFFFFFFFF);
            y += 10;
        }
    }

    private static void rebuildCachedLines(Minecraft mc, boolean active, boolean shader, int fps, int snapVer, int upscaleW) {
        cachedSnapVer = snapVer;
        cachedFps = fps;
        cachedActive = active;
        cachedShader = shader;
        cachedUpscaleW = upscaleW;

        double totalMs = RenderPulseProfiler.getBerTotalMsPerFrame();
        int rendered = RenderPulseProfiler.getBerRenderedPerFrame();
        int culled = RenderPulseProfiler.getBerCulledPerFrame();
        double entMs = RenderPulseProfiler.getEntityTotalMsPerFrame();
        int entDrawn = RenderPulseProfiler.getEntitiesRenderedPerFrame();
        int entCulled = RenderPulseProfiler.getEntitiesCulledPerFrame();
        int denseThinned = RenderPulseProfiler.getDenseEntitiesThinnedPerFrame();
        int chunks = RenderPulseProfiler.getChunksCoalescedPerSec();
        int paced = RenderPulseProfiler.getChunksPacedPerSec();
        int particles = RenderPulseProfiler.getParticlesThinnedPerSec();
        List<RenderPulseProfiler.BerStatEntry> top = RenderPulseProfiler.getTopBers();

        List<String> lines = new ArrayList<>(6 + top.size());
        String header = active ? "§bRenderPulse 1.21.11 §a[ACTIVE]" : "§bRenderPulse 1.21.11 §c[BYPASSED]";
        lines.add(header + String.format(Locale.ROOT, " §7| FPS: §f%d%s", fps, shader ? " §e[Shader]" : ""));

        lines.add(String.format(Locale.ROOT,
                "§7BERs: §f%d§7/§a-%d §7(§e%.2fms§7) | Ent: §f%d §7(§e%.2fms§7) / §a-%d §7(§b%d dense§7)",
                rendered, culled, totalMs, entDrawn, entMs, entCulled, denseThinned));

        String hizTag = (!active || !RenderPulseConfigData.enableGpuHiZOcclusion)
                ? "§cOFF"
                : (!HiZOcclusionCuller.isHardwareSupported() && HiZOcclusionCuller.getLastTestedCount() == 0
                ? "§eInit/NA"
                : String.format(Locale.ROOT, "§a%d§7/§f%d §7| Chk:§a%d§7/§f%d",
                        HiZOcclusionCuller.getLastCulledCount(), HiZOcclusionCuller.getLastTestedCount(),
                        HiZOcclusionCuller.getLastChunkCulledCount(), HiZOcclusionCuller.getLastChunkTestedCount()));
        lines.add(String.format(Locale.ROOT,
                "§7Hi-Z 2.0: %s §7| Pacer: §a%d/s", hizTag, paced));

        String ringTag = GpuParticleRenderer.isPersistentActive() ? "§aGL4.4 RingBuf" : "§eSTREAM_DRAW";
        String extPartMod = com.renderpulse.platform.RenderPulsePlatform.getExternalParticleRendererMod();
        String partTag = extPartMod != null ? ("§eYield(" + extPartMod + ")")
                : (shader ? "§8Bypass"
                : String.format(Locale.ROOT, "§b%d§7/§a%d", GpuParticleRenderer.getLastParticlesCount(), GpuParticleRenderer.getLastDrawCount()));
        lines.add(String.format(Locale.ROOT, "§7GPU Part: %s §7(%s) | Thinned: §a-%d/s", partTag, ringTag, particles));

        String fsrTag = (active && WorldUpscaler.isActive())
                ? String.format(Locale.ROOT, "§d%d%% (%dx%d->%dx%d)",
                        WorldUpscaler.getScalePercent(),
                        WorldUpscaler.getRenderWidth(), WorldUpscaler.getRenderHeight(),
                        WorldUpscaler.getNativeWidth(), WorldUpscaler.getNativeHeight())
                : "§8OFF";
        lines.add("§73D FSR1: " + fsrTag + String.format(Locale.ROOT, " §7| Chunks: §a%d/s §7| §f%.0f/%.0f/%.0fm",
                chunks,
                RenderPulseConfigData.nearFullDetailDistance,
                RenderPulseConfigData.detailBerMaxDistance,
                RenderPulseConfigData.globalBerMaxDistance));

        if (!top.isEmpty()) {
            lines.add("§6Top Extract Cost BlockEntities:");
            for (RenderPulseProfiler.BerStatEntry entry : top) {
                String shortId = entry.id();
                if (shortId.length() > 30) {
                    shortId = "..." + shortId.substring(shortId.length() - 27);
                }
                lines.add(String.format(Locale.ROOT,
                        " §7%4dx §f%-30s §e%.2fms", entry.count(), shortId, entry.avgMs()));
            }
        }

        int maxW = 285;
        var font = mc.font;
        for (String line : lines) {
            int w = font.width(line) + 6;
            if (w > maxW) maxW = w;
        }
        cachedLines = List.copyOf(lines);
        cachedWidth = maxW;
        cachedHeight = 6 + lines.size() * 10;
    }
}
