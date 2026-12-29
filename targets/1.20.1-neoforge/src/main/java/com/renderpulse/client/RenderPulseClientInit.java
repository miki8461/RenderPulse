package com.renderpulse.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.renderpulse.client.bercache.BerMeshCacheManager;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.client.hud.GpuHudCache;
import com.renderpulse.client.instancing.InstancedBerRenderer;
import com.renderpulse.client.particle.GpuParticleRenderer;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.ForgeConfigBridge;
import com.renderpulse.platform.RenderPulsePlatform;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraftforge.client.ConfigScreenHandler;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.RenderGuiOverlayEvent;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import net.minecraftforge.client.gui.overlay.GuiOverlayManager;
import net.minecraftforge.client.gui.overlay.NamedGuiOverlay;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLPaths;
import org.lwjgl.opengl.GL11;

/**
 * Client-only initialization for NeoForge 1.20.1 (loaded exclusively when Dist.CLIENT).
 */
public final class RenderPulseClientInit {

    private static final ResourceLocation YSM_EXTRA_PLAYER_ID =
            new ResourceLocation("yes_steve_model", "ysm_extra_player");
    private static NamedGuiOverlay ysmExtraPlayerOverlay = null;
    private static boolean ysmFallbackLookedUp = false;

    private RenderPulseClientInit() {}

    public static void init() {
        RenderPulsePlatform.init(
                "NeoForge",
                "1.20.1",
                FMLPaths.GAMEDIR.get(),
                id -> ModList.get().isLoaded(id),
                ForgeConfigBridge::saveToSpec
        );

        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, ForgeConfigBridge.CLIENT_SPEC);
        ModLoadingContext.get().registerExtensionPoint(
                ConfigScreenHandler.ConfigScreenFactory.class,
                () -> new ConfigScreenHandler.ConfigScreenFactory((mc, parent) -> new RenderPulseScreen(parent))
        );

        IEventBus modBus = FMLJavaModLoadingContext.get().getModEventBus();
        modBus.addListener((ModConfigEvent.Loading e) -> {
            if (e.getConfig().getSpec() == ForgeConfigBridge.CLIENT_SPEC) {
                ForgeConfigBridge.syncFromSpec();
            }
        });
        modBus.addListener((ModConfigEvent.Reloading e) -> {
            if (e.getConfig().getSpec() == ForgeConfigBridge.CLIENT_SPEC) {
                RenderSystem.recordRenderCall(() -> {
                    ForgeConfigBridge.syncFromSpec();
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
            NamedGuiOverlay overlay = ysmExtraPlayerOverlay;
            if (overlay == null && !ysmFallbackLookedUp) {
                ysmFallbackLookedUp = true;
                overlay = GuiOverlayManager.findOverlay(YSM_EXTRA_PLAYER_ID);
                if (overlay != null) {
                    ysmExtraPlayerOverlay = overlay;
                }
            }
            if (overlay == null || !(mc.gui instanceof ForgeGui forgeGui)) {
                return;
            }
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
            RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, net.minecraft.client.Minecraft.ON_OSX);
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            int sw = mc.getWindow().getGuiScaledWidth();
            int sh = mc.getWindow().getGuiScaledHeight();
            try {
                forgeGui.setupOverlayRenderState(true, false);
                overlay.overlay().render(forgeGui, gg, partialTick, sw, sh);
                gg.flush();
            } finally {
                RenderSystem.defaultBlendFunc();
                RenderSystem.disableBlend();
                RenderSystem.depthMask(true);
                RenderSystem.depthFunc(GL11.GL_LEQUAL);
                RenderSystem.enableCull();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        });

        IEventBus bus = MinecraftForge.EVENT_BUS;
        bus.addListener((TickEvent.ClientTickEvent e) -> {
            if (e.phase == TickEvent.Phase.START) {
                RenderPulseHud.onClientTickStart();
            } else if (e.phase == TickEvent.Phase.END) {
                RenderPulseHud.onClientTickEnd();
            }
        });
        bus.addListener(EventPriority.HIGHEST, (RenderGuiOverlayEvent.Pre e) -> {
            if (!GpuHudCache.isCapturing()) return;
            if (e.getOverlay() == VanillaGuiOverlay.VIGNETTE.type()) {
                e.setCanceled(true);
            } else if (YSM_EXTRA_PLAYER_ID.equals(e.getOverlay().id())) {
                if (GpuHudCache.hasYsmLiveHook()) {
                    ysmExtraPlayerOverlay = e.getOverlay();
                    e.setCanceled(true);
                }
            }
        });
        bus.addListener((RenderGuiOverlayEvent.Post e) -> {
            if (e.getOverlay() == VanillaGuiOverlay.DEBUG_TEXT.type()) {
                RenderPulseHud.renderProfilerOverlay(e.getGuiGraphics());
            }
        });
        bus.addListener((RegisterClientCommandsEvent e) -> RenderPulseCommands.register(e.getDispatcher()));
        bus.addListener(EventPriority.HIGH, (RenderLevelStageEvent e) -> {
            if (e.getStage() == RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES
                    && !RenderPassContext.isNestedOrPortalPass()) {
                BerMeshCacheManager.onRenderLevelStageOpaque(e.getCamera(), e.getPoseStack(), e.getProjectionMatrix());
            }
        });
        bus.addListener(EventPriority.NORMAL, (RenderLevelStageEvent e) -> {
            if (e.getStage() == RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES
                    && !RenderPassContext.isNestedOrPortalPass()) {
                InstancedBerRenderer.onRenderLevelStage(e.getPoseStack(), e.getProjectionMatrix());
            }
        });
        bus.addListener(EventPriority.LOW, (RenderLevelStageEvent e) -> {
            if (e.getStage() == RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES
                    && !RenderPassContext.isNestedOrPortalPass()) {
                HiZOcclusionCuller.onAfterBlockEntitiesStage();
            }
        });
        bus.addListener((RenderLevelStageEvent e) -> {
            if (e.getStage() == RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS
                    && !RenderPassContext.isNestedOrPortalPass()) {
                BerMeshCacheManager.onRenderLevelStageTranslucent(e.getCamera(), e.getPoseStack(), e.getProjectionMatrix());
            }
        });
        bus.addListener((ClientPlayerNetworkEvent.LoggingOut e) -> {
            ysmExtraPlayerOverlay = null;
            ysmFallbackLookedUp = false;
            RenderPulseBenchmark.onLoggingOut();
            BerMeshCacheManager.onLoggingOut();
            InstancedBerRenderer.onLoggingOut();
            HiZOcclusionCuller.onLoggingOut();
            GpuHudCache.onLoggingOut();
            GpuParticleRenderer.onLoggingOut();
            LightColorCache.clear();
            WorldUpscaler.onLoggingOut();
        });

        RenderPulsePlatform.LOGGER.info("RenderPulse v{} (NeoForge 1.20.1) initialized.", RenderPulsePlatform.VERSION);
    }
}
