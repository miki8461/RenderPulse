package com.renderpulse.platform;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.function.Predicate;

/**
 * Lightweight loader-agnostic platform bridge shared across Forge, NeoForge, and Fabric targets.
 */
public final class RenderPulsePlatform {

    public static final String MOD_ID = "renderpulse";
    public static final String VERSION = "3.1.5";
    public static final Logger LOGGER = LogUtils.getLogger();

    // Publish a new generation on init so a lookup already in flight cannot repopulate a reset cache.
    private static volatile State state = new State("unknown", "unknown", Path.of("."), id -> false, () -> {});

    private static final class State {
        final String loaderName;
        final String mcVersion;
        final Path gameDir;
        final Predicate<String> modLoadedCheck;
        final Runnable saveConfigHook;
        final ModProbe hud = new ModProbe("gnetum", "exordium");
        final ModProbe upscaler = new ModProbe("ggtu", "resolutioncontrol", "resolutioncontrolplus", "rescontrol");
        final ModProbe particles = new ModProbe("flerovium", "ruokmod", "ruok");
        final ModProbe physics = new ModProbe("aeronautics", "create_aeronautics", "aeronautics_bundled",
                "simulated", "sable", "offroad", "landlord");
        final ModProbe vulkan = new ModProbe("vulkanmod");
        final ModProbe vivecraft = new ModProbe("vivecraft");
        final ModProbe portals = new ModProbe("imm_ptl_core", "immersive_portals");

        State(String loader, String mcVer, Path dir, Predicate<String> modCheck, Runnable saveHook) {
            loaderName = loader;
            mcVersion = mcVer;
            gameDir = dir;
            modLoadedCheck = modCheck;
            saveConfigHook = saveHook;
        }

        boolean isModLoaded(String modId) {
            try {
                return modLoadedCheck.test(modId);
            } catch (Throwable t) {
                return false;
            }
        }

        private final class ModProbe {
            private final String[] candidates;
            // A single publication represents both the checked flag and the result. Empty means absent.
            private volatile String result;

            ModProbe(String... candidates) {
                this.candidates = candidates;
            }

            String get() {
                String found = result;
                if (found == null) {
                    found = "";
                    for (String id : candidates) {
                        if (isModLoaded(id)) {
                            found = id;
                            break;
                        }
                    }
                    result = found;
                }
                return found.isEmpty() ? null : found;
            }
        }
    }

    private RenderPulsePlatform() {}

    public static synchronized void init(
            String loader,
            String mcVer,
            Path dir,
            Predicate<String> modCheck,
            Runnable saveHook
    ) {
        State previous = state;
        state = new State(loader != null ? loader : previous.loaderName,
                mcVer != null ? mcVer : previous.mcVersion,
                dir != null ? dir : previous.gameDir,
                modCheck != null ? modCheck : previous.modLoadedCheck,
                saveHook != null ? saveHook : previous.saveConfigHook);
    }

    public static String getLoaderName() {
        return state.loaderName;
    }

    public static String getMcVersion() {
        return state.mcVersion;
    }

    public static Path getGameDir() {
        return state.gameDir;
    }

    public static boolean isModLoaded(String modId) {
        return state.isModLoaded(modId);
    }

    /**
     * Detects external multi-frame HUD FBO caching mods (e.g. Gnetum, Exordium) so RenderPulse
     * yields its own offscreen GPU HUD Cache automatically instead of fighting over Gui.render.
     */
    public static String getExternalHudCacheMod() {
        return state.hud.get();
    }

    /**
     * Detects external temporal upscaling / resolution-scaling mods (e.g. GGTU, ResolutionControl)
     * so RenderPulse yields its own 3D FSR 1.0 upscaler automatically instead of fighting over the main FBO.
     */
    public static String getExternalUpscalerMod() {
        return state.upscaler.get();
    }

    /**
     * Detects VulkanMod, which replaces Minecraft's OpenGL backend with Vulkan.
     * All OpenGL-direct RenderPulse passes must stay disabled under VulkanMod.
     */
    public static boolean isVulkanModPresent() {
        return state.vulkan.get() != null;
    }

    /**
     * Detects Vivecraft VR, which runs multi-eye stereo renderLevel passes and custom FBO swaps.
     */
    public static boolean isVivecraftPresent() {
        return state.vivecraft.get() != null;
    }

    /**
     * Detects Immersive Portals, which executes recursive nested renderLevel passes for portal views.
     */
    public static boolean isImmersivePortalsPresent() {
        return state.portals.get() != null;
    }

    /**
     * Detects external particle rendering/management optimizers (e.g. Flerovium, RuOK) that rewrite
     * SingleQuadParticle rendering or ParticleEngine tick/add pipelines so RenderPulse yields its
     * particle mixins cleanly while keeping BER VBO Cache, Shadow Reuse, Hi-Z, and FSR active.
     */
    public static String getExternalParticleRendererMod() {
        return state.particles.get();
    }

    /**
     * Detects local-origin physics subworld mods (e.g. Create: Aeronautics / Simulated) whose
     * sublevel chunks can share (0,0,0) coordinates with the main overworld.
     */
    public static String getPhysicsSubworldMod() {
        return state.physics.get();
    }

    public static void saveConfig() {
        try {
            state.saveConfigHook.run();
        } catch (Throwable t) {
            LOGGER.warn("Failed to persist RenderPulse config: {}", t.getMessage());
        }
    }
}
