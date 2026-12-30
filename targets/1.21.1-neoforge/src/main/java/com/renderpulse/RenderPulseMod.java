package com.renderpulse;

import com.mojang.blaze3d.systems.RenderSystem;
import com.renderpulse.client.BerCullingHelper;
import com.renderpulse.client.LightColorCache;
import com.renderpulse.client.RenderPulseBenchmark;
import com.renderpulse.client.RenderPulseCommands;
import com.renderpulse.client.RenderPulseHud;
import com.renderpulse.client.RenderPulseScreen;
import com.renderpulse.client.bercache.BerMeshCacheManager;
import com.renderpulse.client.gl.GlStateSnapshot;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.client.hud.GpuHudCache;
import com.renderpulse.client.instancing.InstancedBerRenderer;
import com.renderpulse.client.particle.GpuParticleRenderer;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.NeoForgeConfigBridge;
import com.renderpulse.platform.RenderPulsePlatform;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.LayeredDraw;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.opengl.GL11;

/**
 * Thin NeoForge 1.21.1 client entrypoint wiring RenderPulse v3.0 shared systems to NeoForge events.
 */
@Mod(value = RenderPulsePlatform.MOD_ID, dist = Dist.CLIENT)
public class RenderPulseMod {

    private static LayeredDraw.Layer ysmExtraPlayerLayer = null;

    public RenderPulseMod(IEventBus modBus, ModContainer container) {
        RenderPulsePlatform.init(
                "NeoForge",
                "1.21.1",
                FMLPaths.GAMEDIR.get(),
                id -> ModList.get().isLoaded(id),
                NeoForgeConfigBridge::saveToSpec
        );

        container.registerConfig(ModConfig.Type.CLIENT, NeoForgeConfigBridge.CLIENT_SPEC);
        container.registerExtensionPoint(
                IConfigScreenFactory.class,
                (modContainer, parent) -> new RenderPulseScreen(parent)
        );

        modBus.addListener((ModConfigEvent.Loading e) -> {
            if (e.getConfig().getSpec() == NeoForgeConfigBridge.CLIENT_SPEC) {
                NeoForgeConfigBridge.syncFromSpec();
            }
        });
        modBus.addListener((ModConfigEvent.Reloading e) -> {
            if (e.getConfig().getSpec() == NeoForgeConfigBridge.CLIENT_SPEC) {
                RenderSystem.recordRenderCall(() -> {
                    NeoForgeConfigBridge.syncFromSpec();
                    BerCullingHelper.invalidateCache();
                    BerMeshCacheManager.invalidateAll();
                    HiZOcclusionCuller.invalidateDepthCache();
                    GpuHudCache.invalidate();
                });
            }
        });
        modBus.addListener((RegisterKeyMappingsEvent e) -> {
            e.register(RenderPulseHud.TOGGLE_HUD_KEY);
            e.register(RenderPulseHud.OPEN_GUI_KEY);
        });
        modBus.addListener((RegisterClientReloadListenersEvent e) -> {
            e.registerReloadListener((ResourceManagerReloadListener) rm -> BerMeshCacheManager.onResourceReload());
            e.registerReloadListener((ResourceManagerReloadListener) rm -> InstancedBerRenderer.onResourceReload());
            e.registerReloadListener((ResourceManagerReloadListener) rm -> GpuHudCache.onResourceReload());
        });

        GpuHudCache.setYsmLiveHook((mc, gg, partialTick) -> {
            LayeredDraw.Layer layer = ysmExtraPlayerLayer;
            if (layer == null) {
                return;
            }
            DeltaTracker tracker = mc.getTimer();
            // Restore exactly (scissor/colorMask/clearDepth/shader included)
            // instead of forcing assumed defaults on exit.
            GlStateSnapshot saved = GlStateSnapshot.capture();
            try {
                mc.getMainRenderTarget().bindWrite(true);
                ShaderInstance activeShader = RenderSystem.getShader();
                if (activeShader != null) {
                    activeShader.clear();
                }
                RenderSystem.disableScissor();
                RenderSystem.colorMask(true, true, true, true);
                RenderSystem.depthMask(true);
                RenderSystem.depthFunc(GL11.GL_LEQUAL);
                RenderSystem.clearDepth(1.0);
                RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
                RenderSystem.enableBlend();
                RenderSystem.defaultBlendFunc();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                layer.render(gg, tracker);
                gg.flush();
            } finally {
                saved.restore();
            }
        });

        IEventBus bus = NeoForge.EVENT_BUS;
        bus.addListener((ClientTickEvent.Pre e) -> RenderPulseHud.onClientTickStart());
        bus.addListener((ClientTickEvent.Post e) -> RenderPulseHud.onClientTickEnd());

        bus.addListener(EventPriority.HIGHEST, (RenderGuiLayerEvent.Pre e) -> {
            if (!GpuHudCache.isCapturing()) return;
            ResourceLocation name = e.getName();
            if ("yes_steve_model".equals(name.getNamespace())
                    && "ysm_extra_player".equals(name.getPath())) {
                if (GpuHudCache.hasYsmLiveHook()) {
                    ysmExtraPlayerLayer = e.getLayer();
                    e.setCanceled(true);
                }
            }
        });

        bus.addListener((RenderGuiEvent.Post e) -> RenderPulseHud.renderProfilerOverlay(e.getGuiGraphics()));
        bus.addListener((RegisterClientCommandsEvent e) -> RenderPulseCommands.register(e.getDispatcher()));

        bus.addListener(EventPriority.HIGH, (RenderLevelStageEvent e) -> {
            if (e.getStage() == RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES
                    && !com.renderpulse.client.RenderPassContext.isNestedOrPortalPass()) {
                BerMeshCacheManager.onRenderLevelStageOpaque(
                        e.getCamera(), e.getModelViewMatrix(), e.getProjectionMatrix());
            }
        });
        bus.addListener(EventPriority.NORMAL, (RenderLevelStageEvent e) -> {
            if (e.getStage() == RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES
                    && !com.renderpulse.client.RenderPassContext.isNestedOrPortalPass()) {
                InstancedBerRenderer.onRenderLevelStage(
                        e.getModelViewMatrix(), e.getProjectionMatrix());
            }
        });
        bus.addListener(EventPriority.LOW, (RenderLevelStageEvent e) -> {
            if (e.getStage() == RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES
                    && !com.renderpulse.client.RenderPassContext.isNestedOrPortalPass()) {
                HiZOcclusionCuller.onAfterBlockEntitiesStage();
            }
        });
        bus.addListener((RenderLevelStageEvent e) -> {
            if (e.getStage() == RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS
                    && !com.renderpulse.client.RenderPassContext.isNestedOrPortalPass()) {
                BerMeshCacheManager.onRenderLevelStageTranslucent(
                        e.getCamera(), e.getModelViewMatrix(), e.getProjectionMatrix());
            }
        });

        bus.addListener((ClientPlayerNetworkEvent.LoggingOut e) -> {
            ysmExtraPlayerLayer = null;
            RenderPulseBenchmark.onLoggingOut();
            BerMeshCacheManager.onLoggingOut();
            InstancedBerRenderer.onLoggingOut();
            HiZOcclusionCuller.onLoggingOut();
            GpuHudCache.onLoggingOut();
            GpuParticleRenderer.onLoggingOut();
            LightColorCache.clear();
            WorldUpscaler.onLoggingOut();
        });

        RenderPulsePlatform.LOGGER.info("RenderPulse v{} (NeoForge 1.21.1) initialized.", RenderPulsePlatform.VERSION);
    }
}
