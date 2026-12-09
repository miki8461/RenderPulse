package com.renderpulse.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Conditionally activates Sodium 0.8 optional mixins on MC 1.21.11
 * while yielding cleanly to VulkanMod or external GPU particle renderers (Flerovium).
 */
public class RenderPulseMixinPlugin implements IMixinConfigPlugin {

    private boolean sodiumPresent;
    private boolean sodiumChunkRendererPresent;
    private boolean externalParticleRendererPresent;
    private boolean externalParticleManagerPresent;
    private boolean vulkanModPresent;

    @Override
    public void onLoad(String mixinPackage) {
        ClassLoader cl = getClass().getClassLoader();
        sodiumPresent = cl.getResource("net/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager.class") != null;
        sodiumChunkRendererPresent = cl.getResource("net/caffeinemc/mods/sodium/client/render/chunk/DefaultChunkRenderer.class") != null;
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
        if (externalParticleManagerPresent && (
                mixinClassName.endsWith("ParticleEngineMixin")
                        || mixinClassName.endsWith("SingleQuadParticleMixin")
                        || mixinClassName.endsWith("ParticleAccessor")
        )) {
            return false;
        }
        if (externalParticleRendererPresent && (
                mixinClassName.endsWith("SingleQuadParticleMixin")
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
        return true;
    }

    private static boolean isGlDependentMixin(String mixinClassName) {
        return mixinClassName.endsWith("GameRendererUpscaleMixin")
                || mixinClassName.endsWith("GameRendererUpscaleTailMixin")
                || mixinClassName.endsWith("MinecraftGetTargetMixin")
                || mixinClassName.endsWith("SingleQuadParticleMixin")
                || mixinClassName.endsWith("ParticleAccessor")
                || mixinClassName.endsWith("SodiumHiZMixin");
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
