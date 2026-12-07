package com.renderpulse.client;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.config.RenderPulseConfigData.PresetMode;
import com.renderpulse.config.RenderPulseConfigData.UpscaleMode;
import com.renderpulse.platform.RenderPulsePlatform;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.Locale;

/**
 * Client-side /renderpulse commands for Fabric 1.21.11.
 */
public final class RenderPulseFabricCommands {

    private RenderPulseFabricCommands() {}

    public static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(ClientCommandManager.literal("renderpulse")
                .executes(ctx -> {
                    Minecraft.getInstance().execute(() -> Minecraft.getInstance().setScreen(new RenderPulseScreen(null)));
                    return 1;
                })
                .then(ClientCommandManager.literal("gui")
                        .executes(ctx -> {
                            Minecraft.getInstance().execute(() -> Minecraft.getInstance().setScreen(new RenderPulseScreen(null)));
                            return 1;
                        }))
                .then(ClientCommandManager.literal("hud")
                        .executes(ctx -> {
                            boolean next = !RenderPulseConfigData.showProfilerHud;
                            RenderPulseConfigData.showProfilerHud = next;
                            RenderPulsePlatform.saveConfig();
                            ctx.getSource().sendFeedback(Component.literal(
                                    "§b[RenderPulse] §fProfiler HUD is now " + (next ? "§aON" : "§cOFF")));
                            return 1;
                        }))
                .then(ClientCommandManager.literal("preset")
                        .then(ClientCommandManager.literal("balanced")
                                .executes(ctx -> applyPreset(ctx.getSource(), PresetMode.BALANCED,
                                        "§aBALANCED (Visual-Lossless near player)")))
                        .then(ClientCommandManager.literal("ultra")
                                .executes(ctx -> applyPreset(ctx.getSource(), PresetMode.ULTRA,
                                        "§eULTRA (Aggressive FPS boost)")))
                        .then(ClientCommandManager.literal("off")
                                .executes(ctx -> applyPreset(ctx.getSource(), PresetMode.OFF,
                                        "§cOFF (Vanilla baseline for A/B comparison)"))))
                .then(ClientCommandManager.literal("upscale")
                        .then(ClientCommandManager.literal("off")
                                .executes(ctx -> applyUpscale(ctx.getSource(), UpscaleMode.OFF)))
                        .then(ClientCommandManager.literal("85")
                                .executes(ctx -> applyUpscale(ctx.getSource(), UpscaleMode.QUALITY_85)))
                        .then(ClientCommandManager.literal("75")
                                .executes(ctx -> applyUpscale(ctx.getSource(), UpscaleMode.BALANCED_75)))
                        .then(ClientCommandManager.literal("67")
                                .executes(ctx -> applyUpscale(ctx.getSource(), UpscaleMode.PERFORMANCE_67))))
                .then(ClientCommandManager.literal("bench")
                        .executes(ctx -> {
                            RenderPulseBenchmark.start(6);
                            return 1;
                        })
                        .then(ClientCommandManager.argument("seconds", IntegerArgumentType.integer(3, 30))
                                .executes(ctx -> {
                                    RenderPulseBenchmark.start(IntegerArgumentType.getInteger(ctx, "seconds"));
                                    return 1;
                                })))
                .then(ClientCommandManager.literal("diag")
                        .executes(ctx -> {
                            RenderPulseDiagnostics.runAndReport(ctx.getSource()::sendFeedback);
                            return 1;
                        }))
                .then(ClientCommandManager.literal("status")
                        .executes(ctx -> {
                            boolean active = RenderPulseConfigData.masterEnabled;
                            ctx.getSource().sendFeedback(Component.literal(String.format(Locale.ROOT,
                                    "§b[RenderPulse 1.21.11] §fState: %s §7| Hi-Z: §a%d/%d §7+Chk:§a%d/%d §7| BER: §f%d/-%d §7| Ent: §f%d/-%d",
                                    active ? "§aACTIVE" : "§cOFF",
                                    HiZOcclusionCuller.getLastCulledCount(),
                                    HiZOcclusionCuller.getLastTestedCount(),
                                    HiZOcclusionCuller.getLastChunkCulledCount(),
                                    HiZOcclusionCuller.getLastChunkTestedCount(),
                                    RenderPulseProfiler.getBerRenderedPerFrame(),
                                    RenderPulseProfiler.getBerCulledPerFrame(),
                                    RenderPulseProfiler.getEntitiesRenderedPerFrame(),
                                    RenderPulseProfiler.getEntitiesCulledPerFrame())));
                            return 1;
                        }))
        );
    }

    private static int applyPreset(FabricClientCommandSource source, PresetMode mode, String label) {
        RenderPulseConfigData.applyPreset(mode);
        BerCullingHelper.invalidateCache();
        HiZOcclusionCuller.invalidateDepthCache();
        source.sendFeedback(Component.literal("§b[RenderPulse] §fPreset switched to " + label));
        return 1;
    }

    private static int applyUpscale(FabricClientCommandSource source, UpscaleMode mode) {
        RenderPulseConfigData.upscaleMode = mode;
        HiZOcclusionCuller.invalidateDepthCache();
        RenderPulsePlatform.saveConfig();
        source.sendFeedback(Component.literal("§b[RenderPulse] §f3D FSR 1.0 Upscaler: §d" + mode.name()));
        return 1;
    }
}
