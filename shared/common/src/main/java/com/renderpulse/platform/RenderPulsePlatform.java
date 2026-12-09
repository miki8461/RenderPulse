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
    public static final String VERSION = "3.1.4";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static String loaderName = "unknown";
    private static String mcVersion = "unknown";
    private static Path gameDir = Path.of(".");
    private static Predicate<String> modLoadedCheck = id -> false;
    private static Runnable saveConfigHook = () -> {};
    private static volatile boolean externalHudCacheChecked = false;
    private static String externalHudCacheMod = null;
    private static volatile boolean externalUpscalerChecked = false;
    private static String externalUpscalerMod = null;
    private static volatile boolean externalParticleRendererChecked = false;
    private static String externalParticleRendererMod = null;
    private static volatile boolean physicsSubworldChecked = false;
    private static String physicsSubworldMod = null;
    private static volatile boolean vulkanModChecked = false;
    private static boolean vulkanModPresent = false;
    private static volatile boolean vivecraftChecked = false;
    private static boolean vivecraftPresent = false;
    private static volatile boolean immersivePortalsChecked = false;
    private static boolean immersivePortalsPresent = false;

    private RenderPulsePlatform() {}

    public static void init(
            String loader,
            String mcVer,
            Path dir,
            Predicate<String> modCheck,
            Runnable saveHook
    ) {
        if (loader != null) loaderName = loader;
        if (mcVer != null) mcVersion = mcVer;
        if (dir != null) gameDir = dir;
        if (modCheck != null) modLoadedCheck = modCheck;
        if (saveHook != null) saveConfigHook = saveHook;
        externalHudCacheChecked = false;
        externalHudCacheMod = null;
        externalUpscalerChecked = false;
        externalUpscalerMod = null;
        externalParticleRendererChecked = false;
        externalParticleRendererMod = null;
        physicsSubworldChecked = false;
        physicsSubworldMod = null;
        vulkanModChecked = false;
        vulkanModPresent = false;
        vivecraftChecked = false;
        vivecraftPresent = false;
        immersivePortalsChecked = false;
        immersivePortalsPresent = false;
    }

    public static String getLoaderName() {
        return loaderName;
    }

    public static String getMcVersion() {
        return mcVersion;
    }

    public static Path getGameDir() {
        return gameDir;
    }

    public static boolean isModLoaded(String modId) {
        try {
            return modLoadedCheck.test(modId);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Detects external multi-frame HUD FBO caching mods (e.g. Gnetum, Exordium) so RenderPulse
     * yields its own offscreen GPU HUD Cache automatically instead of fighting over Gui.render.
     */
    public static String getExternalHudCacheMod() {
        if (!externalHudCacheChecked) {
            if (isModLoaded("gnetum")) {
                externalHudCacheMod = "gnetum";
            } else if (isModLoaded("exordium")) {
                externalHudCacheMod = "exordium";
            } else {
                externalHudCacheMod = null;
            }
            externalHudCacheChecked = true;
        }
        return externalHudCacheMod;
    }

    /**
     * Detects external temporal upscaling / resolution-scaling mods (e.g. GGTU, ResolutionControl)
     * so RenderPulse yields its own 3D FSR 1.0 upscaler automatically instead of fighting over the main FBO.
     */
    public static String getExternalUpscalerMod() {
        if (!externalUpscalerChecked) {
            if (isModLoaded("ggtu")) {
                externalUpscalerMod = "ggtu";
            } else if (isModLoaded("resolutioncontrol")) {
                externalUpscalerMod = "resolutioncontrol";
            } else if (isModLoaded("resolutioncontrolplus")) {
                externalUpscalerMod = "resolutioncontrolplus";
            } else if (isModLoaded("rescontrol")) {
                externalUpscalerMod = "rescontrol";
            } else {
                externalUpscalerMod = null;
            }
            externalUpscalerChecked = true;
        }
        return externalUpscalerMod;
    }

    /**
     * Detects VulkanMod, which replaces Minecraft's OpenGL backend with Vulkan.
     * All OpenGL-direct RenderPulse passes must stay disabled under VulkanMod.
     */
    public static boolean isVulkanModPresent() {
        if (!vulkanModChecked) {
            vulkanModPresent = isModLoaded("vulkanmod");
            vulkanModChecked = true;
        }
        return vulkanModPresent;
    }

    /**
     * Detects Vivecraft VR, which runs multi-eye stereo renderLevel passes and custom FBO swaps.
     */
    public static boolean isVivecraftPresent() {
        if (!vivecraftChecked) {
            vivecraftPresent = isModLoaded("vivecraft");
            vivecraftChecked = true;
        }
        return vivecraftPresent;
    }

    /**
     * Detects Immersive Portals, which executes recursive nested renderLevel passes for portal views.
     */
    public static boolean isImmersivePortalsPresent() {
        if (!immersivePortalsChecked) {
            immersivePortalsPresent = isModLoaded("imm_ptl_core") || isModLoaded("immersive_portals");
            immersivePortalsChecked = true;
        }
        return immersivePortalsPresent;
    }

    /**
     * Detects external particle rendering/management optimizers (e.g. Flerovium, RuOK) that rewrite
     * SingleQuadParticle rendering or ParticleEngine tick/add pipelines so RenderPulse yields its
     * particle mixins cleanly while keeping BER VBO Cache, Shadow Reuse, Hi-Z, and FSR active.
     */
    public static String getExternalParticleRendererMod() {
        if (!externalParticleRendererChecked) {
            if (isModLoaded("flerovium")) {
                externalParticleRendererMod = "flerovium";
            } else if (isModLoaded("ruokmod")) {
                externalParticleRendererMod = "ruokmod";
            } else if (isModLoaded("ruok")) {
                externalParticleRendererMod = "ruok";
            } else {
                externalParticleRendererMod = null;
            }
            externalParticleRendererChecked = true;
        }
        return externalParticleRendererMod;
    }

    /**
     * Detects local-origin physics subworld mods (e.g. Create: Aeronautics / Simulated) whose
     * sublevel chunks can share (0,0,0) coordinates with the main overworld.
     */
    public static String getPhysicsSubworldMod() {
        if (!physicsSubworldChecked) {
            if (isModLoaded("aeronautics")) {
                physicsSubworldMod = "aeronautics";
            } else if (isModLoaded("create_aeronautics")) {
                physicsSubworldMod = "create_aeronautics";
            } else if (isModLoaded("aeronautics_bundled")) {
                physicsSubworldMod = "aeronautics_bundled";
            } else if (isModLoaded("simulated")) {
                physicsSubworldMod = "simulated";
            } else if (isModLoaded("sable")) {
                physicsSubworldMod = "sable";
            } else if (isModLoaded("offroad")) {
                physicsSubworldMod = "offroad";
            } else if (isModLoaded("landlord")) {
                physicsSubworldMod = "landlord";
            } else {
                physicsSubworldMod = null;
            }
            physicsSubworldChecked = true;
        }
        return physicsSubworldMod;
    }

    public static void saveConfig() {
        try {
            saveConfigHook.run();
        } catch (Throwable t) {
            LOGGER.warn("Failed to persist RenderPulse config: {}", t.getMessage());
        }
    }
}
