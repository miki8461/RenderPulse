package com.renderpulse;

import com.renderpulse.client.BerCullingHelper;
import com.renderpulse.client.LightColorCache;
import com.renderpulse.client.RenderPulseBenchmark;
import com.renderpulse.client.RenderPulseDiagnostics;
import com.renderpulse.client.RenderPulseFabricCommands;
import com.renderpulse.client.RenderPulseHud;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.client.particle.GpuParticleRenderer;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.RenderPulseConfigJson;
import com.renderpulse.platform.RenderPulsePlatform;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

import java.util.List;

/**
 * Fabric 1.21.11 client entrypoint wiring RenderPulse v3.1 pipelines to Fabric API 0.141+ events.
 */
public class RenderPulseFabricMod implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        RenderPulsePlatform.init(
                "Fabric",
                "1.21.11",
                FabricLoader.getInstance().getGameDir(),
                id -> FabricLoader.getInstance().isModLoaded(id),
                RenderPulseConfigJson::save
        );
        RenderPulseConfigJson.load();

        KeyBindingHelper.registerKeyBinding(RenderPulseHud.TOGGLE_HUD_KEY);
        KeyBindingHelper.registerKeyBinding(RenderPulseHud.OPEN_GUI_KEY);

        ClientTickEvents.START_CLIENT_TICK.register(mc -> RenderPulseHud.onClientTickStart());
        ClientTickEvents.END_CLIENT_TICK.register(mc -> RenderPulseHud.onClientTickEnd());

        HudElementRegistry.addLast(
                Identifier.fromNamespaceAndPath(RenderPulsePlatform.MOD_ID, "profiler_hud"),
                (gg, deltaTracker) -> RenderPulseHud.renderProfilerOverlay(gg)
        );

        WorldRenderEvents.BEFORE_TRANSLUCENT.register(ctx -> HiZOcclusionCuller.onAfterOpaqueAndEntities());
        WorldRenderEvents.END_MAIN.register(ctx -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gameRenderer != null) {
                GpuParticleRenderer.flushParticlePass(mc.gameRenderer.getMainCamera());
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                RenderPulseFabricCommands.register(dispatcher));

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            RenderPulseBenchmark.onLoggingOut();
            BerCullingHelper.invalidateCache();
            HiZOcclusionCuller.onLoggingOut();
            GpuParticleRenderer.onLoggingOut();
            WorldUpscaler.onLoggingOut();
            LightColorCache.clear();
        });

        String modVer = FabricLoader.getInstance()
                .getModContainer(RenderPulsePlatform.MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse(RenderPulsePlatform.VERSION);
        RenderPulseDiagnostics.setDisplayVersion(modVer);
        List<String> mods = RenderPulseDiagnostics.collectDetectedMods();
        RenderPulsePlatform.LOGGER.info(
                "RenderPulse v{} (Fabric 1.21.11) initialized. Detected companion mods: {}",
                modVer,
                mods.isEmpty() ? "none (vanilla Fabric)" : String.join(", ", mods)
        );
    }
}
