package com.renderpulse.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Conditionally activates Sodium 0.6, Iris Shadow Pass, and Xaero Minimap optional mixins (MC 1.21.1)
 * while yielding cleanly to external HUD caches, particle renderers, or VulkanMod.
 */
public class RenderPulseMixinPlugin implements IMixinConfigPlugin {

    private boolean sodiumPresent;
    private boolean sodiumChunkRendererPresent;
    private boolean irisShadowPresent;
    private boolean xaeroMinimapPresent;
    private boolean externalHudCachePresent;
    private boolean externalParticleRendererPresent;
    private boolean externalParticleManagerPresent;
    private boolean vulkanModPresent;

    @Override
    public void onLoad(String mixinPackage) {
        ClassLoader cl = getClass().getClassLoader();
        sodiumPresent = cl.getResource("net/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager.class") != null;
        sodiumChunkRendererPresent = cl.getResource("net/caffeinemc/mods/sodium/client/render/chunk/DefaultChunkRenderer.class") != null;
        irisShadowPresent = cl.getResource("net/irisshaders/iris/shadows/ShadowRenderer.class") != null;
        xaeroMinimapPresent = cl.getResource("xaero/common/events/ClientEvents.class") != null;
        externalHudCachePresent = cl.getResource("me/decce/gnetum/Gnetum.class") != null
                || cl.getResource("gnetum.mixins.json") != null
                || cl.getResource("gnetum.neoforge.mixins.json") != null
                || cl.getResource("gnetum.fabric.mixins.json") != null
                || cl.getResource("dev/tr7zw/exordium/ExordiumMod.class") != null
                || cl.getResource("dev/tr7zw/exordium/Exordium.class") != null
                || cl.getResource("exordium.mixins.json") != null
                || cl.getResource("exordium.fabric.mixins.json") != null;
        externalParticleRendererPresent = cl.getResource("com/moepus/flerovium/MixinPlugin.class") != null
                || cl.getResource("flerovium.mixins.json") != null;
        externalParticleManagerPresent = cl.getResource("team/teampotato/ruok/RuOKMod.class") != null
                || cl.getResource("team/teampotato/ruok/mixin/RuOKMixinPlugin.class") != null
                || cl.getResource("ruok.mixins.json") != null
                || cl.getResource("RuOK.mixins.json") != null
                || cl.getResource("RuOK.common.mixins.json") != null;
        vulkanModPresent = cl.getResource("net/vulkanmod/VulkanMod.class") != null
                || cl.getResource("vulkanmod.mixins.json") != null;
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (vulkanModPresent && isGlDependentMixin(mixinClassName)) {
            return false;
        }
        if (externalHudCachePresent && (
                mixinClassName.endsWith("ForgeGuiCacheMixin")
                        || mixinClassName.endsWith("ForgeGuiCacheTailMixin")
                        || mixinClassName.endsWith("GuiCacheMixin")
                        || mixinClassName.endsWith("GuiCacheTailMixin")
                        || mixinClassName.endsWith("GlStateManagerBlendMixin")
                        || mixinClassName.endsWith("XaeroWaypointsPassthroughMixin")
        )) {
            return false;
        }
        if (externalParticleManagerPresent && (
                mixinClassName.endsWith("ParticleEngineMixin")
                        || mixinClassName.endsWith("SingleQuadParticleMixin")
                        || mixinClassName.endsWith("ForgeParticleRenderMixin")
                        || mixinClassName.endsWith("NeoForgeParticleRenderMixin")
                        || mixinClassName.endsWith("ParticleAccessor")
        )) {
            return false;
        }
        if (externalParticleRendererPresent && (
                mixinClassName.endsWith("SingleQuadParticleMixin")
                        || mixinClassName.endsWith("ForgeParticleRenderMixin")
                        || mixinClassName.endsWith("NeoForgeParticleRenderMixin")
                        || mixinClassName.endsWith("ParticleAccessor")
        )) {
            return false;
        }
        if (mixinClassName.endsWith("SodiumChunkMixin")) {
            return sodiumPresent;
        }
        if (mixinClassName.endsWith("SodiumHiZMixin")) {
            return sodiumChunkRendererPresent;
        }
        if (mixinClassName.endsWith("OculusShadowRendererMixin")) {
            return irisShadowPresent;
        }
        if (mixinClassName.endsWith("XaeroWaypointsPassthroughMixin")) {
            return xaeroMinimapPresent;
        }
        return true;
    }

    private static boolean isGlDependentMixin(String mixinClassName) {
        return mixinClassName.endsWith("GameRendererUpscaleMixin")
                || mixinClassName.endsWith("GameRendererUpscaleTailMixin")
                || mixinClassName.endsWith("GameRendererSkyGuardMixin")
                || mixinClassName.endsWith("MinecraftGetTargetMixin")
                || mixinClassName.endsWith("RenderTargetViewportMixin")
                || mixinClassName.endsWith("VertexBufferUpscaleMixin")
                || mixinClassName.endsWith("GlStateManagerBlendMixin")
                || mixinClassName.endsWith("ForgeGuiCacheMixin")
                || mixinClassName.endsWith("ForgeGuiCacheTailMixin")
                || mixinClassName.endsWith("GuiCacheMixin")
                || mixinClassName.endsWith("GuiCacheTailMixin")
                || mixinClassName.endsWith("XaeroWaypointsPassthroughMixin")
                || mixinClassName.endsWith("SingleQuadParticleMixin")
                || mixinClassName.endsWith("ForgeParticleRenderMixin")
                || mixinClassName.endsWith("NeoForgeParticleRenderMixin")
                || mixinClassName.endsWith("ParticleAccessor")
                || mixinClassName.endsWith("EmbeddiumHiZMixin")
                || mixinClassName.endsWith("SodiumHiZMixin")
                || mixinClassName.endsWith("OculusShadowRendererMixin")
                || mixinClassName.endsWith("OculusLegacyShadowRendererMixin")
                || mixinClassName.endsWith("FabricLevelStageMixin");
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
