package com.renderpulse;

import com.mojang.blaze3d.systems.RenderSystem;
import com.renderpulse.client.LightColorCache;
import com.renderpulse.client.RenderPulseBenchmark;
import com.renderpulse.client.RenderPulseFabricCommands;
import com.renderpulse.client.RenderPulseHud;
import com.renderpulse.client.bercache.BerMeshCacheManager;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.client.hud.GpuHudCache;
import com.renderpulse.client.instancing.InstancedBerRenderer;
import com.renderpulse.client.particle.GpuParticleRenderer;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.RenderPulseConfigJson;
import com.renderpulse.platform.RenderPulsePlatform;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * Thin Fabric 1.21.1 client entrypoint wiring RenderPulse v3.0 shared systems to Fabric API events.
 */
public class RenderPulseFabricMod implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        RenderPulsePlatform.init(
                "Fabric",
                "1.21.1",
                FabricLoader.getInstance().getGameDir(),
                id -> FabricLoader.getInstance().isModLoaded(id),
                RenderPulseConfigJson::save
        );
        RenderPulseConfigJson.load();

        KeyBindingHelper.registerKeyBinding(RenderPulseHud.TOGGLE_HUD_KEY);
        KeyBindingHelper.registerKeyBinding(RenderPulseHud.OPEN_GUI_KEY);

        ClientTickEvents.START_CLIENT_TICK.register(mc -> RenderPulseHud.onClientTickStart());
        ClientTickEvents.END_CLIENT_TICK.register(mc -> RenderPulseHud.onClientTickEnd());
        HudRenderCallback.EVENT.register((gg, deltaTracker) -> RenderPulseHud.renderProfilerOverlay(gg));
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                RenderPulseFabricCommands.register(dispatcher));

        ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(
                new SimpleSynchronousResourceReloadListener() {
                    @Override
                    public ResourceLocation getFabricId() {
                        return ResourceLocation.fromNamespaceAndPath(RenderPulsePlatform.MOD_ID, "cache_reload");
                    }

                    @Override
                    public void onResourceManagerReload(ResourceManager resourceManager) {
                        RenderSystem.recordRenderCall(() -> {
                            GpuHudCache.invalidate();
                            BerMeshCacheManager.onResourceReload();
                            InstancedBerRenderer.onResourceReload();
                        });
                    }
                }
        );

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            RenderPulseBenchmark.onLoggingOut();
            BerMeshCacheManager.onLoggingOut();
            InstancedBerRenderer.onLoggingOut();
            HiZOcclusionCuller.onLoggingOut();
            GpuHudCache.onLoggingOut();
            GpuParticleRenderer.onLoggingOut();
            LightColorCache.clear();
            WorldUpscaler.onLoggingOut();
        });

        RenderPulsePlatform.LOGGER.info("RenderPulse v{} (Fabric 1.21.1) initialized.", RenderPulsePlatform.VERSION);
    }
}
