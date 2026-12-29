package com.renderpulse.config;

import com.renderpulse.config.RenderPulseConfigData.PresetMode;
import com.renderpulse.config.RenderPulseConfigData.ProxyLodMode;
import com.renderpulse.config.RenderPulseConfigData.UpscaleMode;
import net.minecraftforge.common.ForgeConfigSpec;
import org.apache.commons.lang3.tuple.Pair;

import java.util.List;

/**
 * Forge 1.21.1 ForgeConfigSpec wrapper backed by RenderPulseConfigData.
 */
public final class ForgeConfigBridge {

    public static final ForgeConfigSpec CLIENT_SPEC;
    public static final Client CLIENT;

    static {
        Pair<Client, ForgeConfigSpec> pair = new ForgeConfigSpec.Builder().configure(Client::new);
        CLIENT = pair.getLeft();
        CLIENT_SPEC = pair.getRight();
    }

    private ForgeConfigBridge() {}

    public static final class Client {
        public final ForgeConfigSpec.BooleanValue masterEnabled;
        public final ForgeConfigSpec.EnumValue<PresetMode> activePreset;
        public final ForgeConfigSpec.BooleanValue showProfilerHud;

        public final ForgeConfigSpec.BooleanValue enableBerLodCulling;
        public final ForgeConfigSpec.DoubleValue nearFullDetailDistance;
        public final ForgeConfigSpec.DoubleValue pipeBerMaxDistance;
        public final ForgeConfigSpec.DoubleValue detailBerMaxDistance;
        public final ForgeConfigSpec.DoubleValue defaultBerMaxDistance;
        public final ForgeConfigSpec.DoubleValue globalBerMaxDistance;
        public final ForgeConfigSpec.DoubleValue minScreenSizePixels;
        public final ForgeConfigSpec.BooleanValue enableGlobalBerFrustumCulling;
        public final ForgeConfigSpec.BooleanValue enableBerMeshCache;
        public final ForgeConfigSpec.BooleanValue enableGpuInstancing;
        public final ForgeConfigSpec.BooleanValue enableGpuHudCache;
        public final ForgeConfigSpec.IntValue hudCacheRefreshHz;
        public final ForgeConfigSpec.BooleanValue enableGpuParticles;
        public final ForgeConfigSpec.BooleanValue enableGpuHiZOcclusion;
        public final ForgeConfigSpec.BooleanValue enableChunkHiZOcclusion;
        public final ForgeConfigSpec.BooleanValue enableLightColorCache;
        public final ForgeConfigSpec.BooleanValue enableShadowPassCulling;
        public final ForgeConfigSpec.BooleanValue enableShadowBerMeshCache;
        public final ForgeConfigSpec.ConfigValue<List<? extends String>> detailBerPrefixes;
        public final ForgeConfigSpec.ConfigValue<List<? extends String>> neverCullIds;
        public final ForgeConfigSpec.BooleanValue keepNoModelBers;
        public final ForgeConfigSpec.EnumValue<ProxyLodMode> proxyLodMode;
        public final ForgeConfigSpec.ConfigValue<List<? extends String>> proxyBoxPrefixes;

        public final ForgeConfigSpec.BooleanValue enableChunkRebuildCoalescing;
        public final ForgeConfigSpec.IntValue chunkCoalesceWindowMs;
        public final ForgeConfigSpec.BooleanValue enableChunkUploadPacing;
        public final ForgeConfigSpec.IntValue maxChunkUploadsPerFrame;
        public final ForgeConfigSpec.IntValue maxChunkUploadKBPerFrame;

        public final ForgeConfigSpec.BooleanValue enableParticleThinning;
        public final ForgeConfigSpec.DoubleValue particleFullDistance;
        public final ForgeConfigSpec.DoubleValue particleMaxDistance;
        public final ForgeConfigSpec.IntValue particleMaxPerCell;

        public final ForgeConfigSpec.BooleanValue enableEntityLodCulling;
        public final ForgeConfigSpec.BooleanValue enableDenseEntityOptimization;
        public final ForgeConfigSpec.IntValue maxDropsPerCell;
        public final ForgeConfigSpec.IntValue maxMobsPerCell;
        public final ForgeConfigSpec.DoubleValue entityNearFullDistance;
        public final ForgeConfigSpec.DoubleValue itemEntityMaxDistance;
        public final ForgeConfigSpec.DoubleValue defaultEntityMaxDistance;

        public final ForgeConfigSpec.EnumValue<UpscaleMode> upscaleMode;
        public final ForgeConfigSpec.DoubleValue upscaleSharpness;

        Client(ForgeConfigSpec.Builder builder) {
            builder.comment("RenderPulse Client Configuration (100% Visual-Only, Zero TPS/Machine Speed Impact)")
                    .push("general");
            masterEnabled = builder.define("masterEnabled", true);
            activePreset = builder.defineEnum("activePreset", PresetMode.BALANCED);
            showProfilerHud = builder.define("showProfilerHud", false);

            builder.pop().push("block_entity_culling");
            enableBerLodCulling = builder.define("enableBerLodCulling", true);
            nearFullDetailDistance = builder.defineInRange("nearFullDetailDistance", 24.0, 4.0, 128.0);
            pipeBerMaxDistance = builder.defineInRange("pipeBerMaxDistance", 14.0, 4.0, 48.0);
            detailBerMaxDistance = builder.defineInRange("detailBerMaxDistance", 32.0, 8.0, 128.0);
            defaultBerMaxDistance = builder.defineInRange("defaultBerMaxDistance", 48.0, 12.0, 160.0);
            globalBerMaxDistance = builder.defineInRange("globalBerMaxDistance", 96.0, 24.0, 256.0);
            minScreenSizePixels = builder.defineInRange("minScreenSizePixels", 6.0, 0.0, 64.0);
            enableGlobalBerFrustumCulling = builder.define("enableGlobalBerFrustumCulling", true);
            enableBerMeshCache = builder.define("enableBerMeshCache", true);
            enableGpuInstancing = builder.define("enableGpuInstancing", true);
            enableGpuHudCache = builder.define("enableGpuHudCache", true);
            hudCacheRefreshHz = builder.defineInRange("hudCacheRefreshHz", 30, 10, 60);
            enableGpuParticles = builder.define("enableGpuParticles", true);
            enableGpuHiZOcclusion = builder.define("enableGpuHiZOcclusion", true);
            enableChunkHiZOcclusion = builder.define("enableChunkHiZOcclusion", true);
            enableLightColorCache = builder.define("enableLightColorCache", true);
            enableShadowPassCulling = builder.define("enableShadowPassCulling", true);
            enableShadowBerMeshCache = builder.define("enableShadowBerMeshCache", true);
            detailBerPrefixes = builder.defineListAllowEmpty(
                    List.of("detailBerPrefixes"),
                    () -> RenderPulseConfigData.DEFAULT_DETAIL_BER_PREFIXES,
                    o -> o instanceof String);
            neverCullIds = builder.defineListAllowEmpty(
                    List.of("neverCullIds"),
                    () -> RenderPulseConfigData.DEFAULT_NEVER_CULL_IDS,
                    o -> o instanceof String);
            keepNoModelBers = builder.define("keepNoModelBers", true);
            proxyLodMode = builder.defineEnum("proxyLodMode", ProxyLodMode.OFF);
            proxyBoxPrefixes = builder.defineListAllowEmpty(
                    List.of("proxyBoxPrefixes"),
                    () -> RenderPulseConfigData.DEFAULT_PROXY_BOX_PREFIXES,
                    o -> o instanceof String);

            builder.pop().push("chunk_coalescing");
            enableChunkRebuildCoalescing = builder.define("enableChunkRebuildCoalescing", true);
            chunkCoalesceWindowMs = builder.defineInRange("chunkCoalesceWindowMs", 80, 0, 500);
            enableChunkUploadPacing = builder.define("enableChunkUploadPacing", true);
            maxChunkUploadsPerFrame = builder.defineInRange("maxChunkUploadsPerFrame", 16, 2, 64);
            maxChunkUploadKBPerFrame = builder.defineInRange("maxChunkUploadKBPerFrame", 1536, 256, 8192);

            builder.pop().push("particle_thinning");
            enableParticleThinning = builder.define("enableParticleThinning", true);
            particleFullDistance = builder.defineInRange("particleFullDistance", 20.0, 4.0, 96.0);
            particleMaxDistance = builder.defineInRange("particleMaxDistance", 56.0, 16.0, 160.0);
            particleMaxPerCell = builder.defineInRange("particleMaxPerCell", 4, 1, 32);

            builder.pop().push("entity_culling");
            enableEntityLodCulling = builder.define("enableEntityLodCulling", true);
            enableDenseEntityOptimization = builder.define("enableDenseEntityOptimization", true);
            maxDropsPerCell = builder.defineInRange("maxDropsPerCell", 3, 1, 16);
            maxMobsPerCell = builder.defineInRange("maxMobsPerCell", 10, 2, 64);
            entityNearFullDistance = builder.defineInRange("entityNearFullDistance", 20.0, 4.0, 96.0);
            itemEntityMaxDistance = builder.defineInRange("itemEntityMaxDistance", 28.0, 8.0, 96.0);
            defaultEntityMaxDistance = builder.defineInRange("defaultEntityMaxDistance", 64.0, 16.0, 160.0);

            builder.pop().push("upscaler");
            upscaleMode = builder.defineEnum("upscaleMode", UpscaleMode.OFF);
            upscaleSharpness = builder.defineInRange("upscaleSharpness", 0.50, 0.0, 1.0);
            builder.pop();
        }
    }

    public static void syncFromSpec() {
        if (!CLIENT_SPEC.isLoaded()) return;
        RenderPulseConfigData.masterEnabled = CLIENT.masterEnabled.get();
        RenderPulseConfigData.activePreset = CLIENT.activePreset.get();
        RenderPulseConfigData.showProfilerHud = CLIENT.showProfilerHud.get();
        RenderPulseConfigData.enableBerLodCulling = CLIENT.enableBerLodCulling.get();
        RenderPulseConfigData.nearFullDetailDistance = CLIENT.nearFullDetailDistance.get();
        RenderPulseConfigData.pipeBerMaxDistance = CLIENT.pipeBerMaxDistance.get();
        RenderPulseConfigData.detailBerMaxDistance = CLIENT.detailBerMaxDistance.get();
        RenderPulseConfigData.defaultBerMaxDistance = CLIENT.defaultBerMaxDistance.get();
        RenderPulseConfigData.globalBerMaxDistance = CLIENT.globalBerMaxDistance.get();
        RenderPulseConfigData.minScreenSizePixels = CLIENT.minScreenSizePixels.get();
        RenderPulseConfigData.enableGlobalBerFrustumCulling = CLIENT.enableGlobalBerFrustumCulling.get();
        RenderPulseConfigData.enableBerMeshCache = CLIENT.enableBerMeshCache.get();
        RenderPulseConfigData.enableGpuInstancing = CLIENT.enableGpuInstancing.get();
        RenderPulseConfigData.enableGpuHudCache = CLIENT.enableGpuHudCache.get();
        RenderPulseConfigData.hudCacheRefreshHz = CLIENT.hudCacheRefreshHz.get();
        RenderPulseConfigData.enableGpuParticles = CLIENT.enableGpuParticles.get();
        RenderPulseConfigData.enableGpuHiZOcclusion = CLIENT.enableGpuHiZOcclusion.get();
        RenderPulseConfigData.enableChunkHiZOcclusion = CLIENT.enableChunkHiZOcclusion.get();
        RenderPulseConfigData.enableLightColorCache = CLIENT.enableLightColorCache.get();
        RenderPulseConfigData.enableShadowPassCulling = CLIENT.enableShadowPassCulling.get();
        RenderPulseConfigData.enableShadowBerMeshCache = CLIENT.enableShadowBerMeshCache.get();
        RenderPulseConfigData.detailBerPrefixes = copyRules(CLIENT.detailBerPrefixes.get(), RenderPulseConfigData.DEFAULT_DETAIL_BER_PREFIXES);
        RenderPulseConfigData.neverCullIds = copyRules(CLIENT.neverCullIds.get(), RenderPulseConfigData.DEFAULT_NEVER_CULL_IDS);
        RenderPulseConfigData.keepNoModelBers = CLIENT.keepNoModelBers.get();
        RenderPulseConfigData.proxyLodMode = CLIENT.proxyLodMode.get();
        RenderPulseConfigData.proxyBoxPrefixes = copyRules(CLIENT.proxyBoxPrefixes.get(), RenderPulseConfigData.DEFAULT_PROXY_BOX_PREFIXES);
        RenderPulseConfigData.enableChunkRebuildCoalescing = CLIENT.enableChunkRebuildCoalescing.get();
        RenderPulseConfigData.chunkCoalesceWindowMs = CLIENT.chunkCoalesceWindowMs.get();
        RenderPulseConfigData.enableChunkUploadPacing = CLIENT.enableChunkUploadPacing.get();
        RenderPulseConfigData.maxChunkUploadsPerFrame = CLIENT.maxChunkUploadsPerFrame.get();
        RenderPulseConfigData.maxChunkUploadKBPerFrame = CLIENT.maxChunkUploadKBPerFrame.get();
        RenderPulseConfigData.enableParticleThinning = CLIENT.enableParticleThinning.get();
        RenderPulseConfigData.particleFullDistance = CLIENT.particleFullDistance.get();
        RenderPulseConfigData.particleMaxDistance = CLIENT.particleMaxDistance.get();
        RenderPulseConfigData.particleMaxPerCell = CLIENT.particleMaxPerCell.get();
        RenderPulseConfigData.enableEntityLodCulling = CLIENT.enableEntityLodCulling.get();
        RenderPulseConfigData.enableDenseEntityOptimization = CLIENT.enableDenseEntityOptimization.get();
        RenderPulseConfigData.maxDropsPerCell = CLIENT.maxDropsPerCell.get();
        RenderPulseConfigData.maxMobsPerCell = CLIENT.maxMobsPerCell.get();
        RenderPulseConfigData.entityNearFullDistance = CLIENT.entityNearFullDistance.get();
        RenderPulseConfigData.itemEntityMaxDistance = CLIENT.itemEntityMaxDistance.get();
        RenderPulseConfigData.defaultEntityMaxDistance = CLIENT.defaultEntityMaxDistance.get();
        RenderPulseConfigData.upscaleMode = CLIENT.upscaleMode.get();
        RenderPulseConfigData.upscaleSharpness = CLIENT.upscaleSharpness.get();
        RenderPulseConfigData.reconcilePresetAndMaster();
    }

    private static List<String> copyRules(List<?> rules, List<String> defaults) {
        if (rules == null) return defaults; // An explicitly empty list is valid.
        return rules.stream().filter(s -> s instanceof String text && !text.isBlank())
                .map(String.class::cast).distinct().toList();
    }

    public static void saveToSpec() {
        if (!CLIENT_SPEC.isLoaded()) return;
        CLIENT.masterEnabled.set(RenderPulseConfigData.masterEnabled);
        CLIENT.activePreset.set(RenderPulseConfigData.activePreset);
        CLIENT.showProfilerHud.set(RenderPulseConfigData.showProfilerHud);
        CLIENT.enableBerLodCulling.set(RenderPulseConfigData.enableBerLodCulling);
        CLIENT.nearFullDetailDistance.set(RenderPulseConfigData.nearFullDetailDistance);
        CLIENT.pipeBerMaxDistance.set(RenderPulseConfigData.pipeBerMaxDistance);
        CLIENT.detailBerMaxDistance.set(RenderPulseConfigData.detailBerMaxDistance);
        CLIENT.defaultBerMaxDistance.set(RenderPulseConfigData.defaultBerMaxDistance);
        CLIENT.globalBerMaxDistance.set(RenderPulseConfigData.globalBerMaxDistance);
        CLIENT.minScreenSizePixels.set(RenderPulseConfigData.minScreenSizePixels);
        CLIENT.enableGlobalBerFrustumCulling.set(RenderPulseConfigData.enableGlobalBerFrustumCulling);
        CLIENT.enableBerMeshCache.set(RenderPulseConfigData.enableBerMeshCache);
        CLIENT.enableGpuInstancing.set(RenderPulseConfigData.enableGpuInstancing);
        CLIENT.enableGpuHudCache.set(RenderPulseConfigData.enableGpuHudCache);
        CLIENT.hudCacheRefreshHz.set(RenderPulseConfigData.hudCacheRefreshHz);
        CLIENT.enableGpuParticles.set(RenderPulseConfigData.enableGpuParticles);
        CLIENT.enableGpuHiZOcclusion.set(RenderPulseConfigData.enableGpuHiZOcclusion);
        CLIENT.enableChunkHiZOcclusion.set(RenderPulseConfigData.enableChunkHiZOcclusion);
        CLIENT.enableLightColorCache.set(RenderPulseConfigData.enableLightColorCache);
        CLIENT.enableShadowPassCulling.set(RenderPulseConfigData.enableShadowPassCulling);
        CLIENT.enableShadowBerMeshCache.set(RenderPulseConfigData.enableShadowBerMeshCache);
        CLIENT.detailBerPrefixes.set(copyRules(RenderPulseConfigData.detailBerPrefixes, RenderPulseConfigData.DEFAULT_DETAIL_BER_PREFIXES));
        CLIENT.neverCullIds.set(copyRules(RenderPulseConfigData.neverCullIds, RenderPulseConfigData.DEFAULT_NEVER_CULL_IDS));
        CLIENT.keepNoModelBers.set(RenderPulseConfigData.keepNoModelBers);
        CLIENT.proxyLodMode.set(RenderPulseConfigData.proxyLodMode);
        CLIENT.proxyBoxPrefixes.set(copyRules(RenderPulseConfigData.proxyBoxPrefixes, RenderPulseConfigData.DEFAULT_PROXY_BOX_PREFIXES));
        CLIENT.enableChunkRebuildCoalescing.set(RenderPulseConfigData.enableChunkRebuildCoalescing);
        CLIENT.chunkCoalesceWindowMs.set(RenderPulseConfigData.chunkCoalesceWindowMs);
        CLIENT.enableChunkUploadPacing.set(RenderPulseConfigData.enableChunkUploadPacing);
        CLIENT.maxChunkUploadsPerFrame.set(RenderPulseConfigData.maxChunkUploadsPerFrame);
        CLIENT.maxChunkUploadKBPerFrame.set(RenderPulseConfigData.maxChunkUploadKBPerFrame);
        CLIENT.enableParticleThinning.set(RenderPulseConfigData.enableParticleThinning);
        CLIENT.particleFullDistance.set(RenderPulseConfigData.particleFullDistance);
        CLIENT.particleMaxDistance.set(RenderPulseConfigData.particleMaxDistance);
        CLIENT.particleMaxPerCell.set(RenderPulseConfigData.particleMaxPerCell);
        CLIENT.enableEntityLodCulling.set(RenderPulseConfigData.enableEntityLodCulling);
        CLIENT.enableDenseEntityOptimization.set(RenderPulseConfigData.enableDenseEntityOptimization);
        CLIENT.maxDropsPerCell.set(RenderPulseConfigData.maxDropsPerCell);
        CLIENT.maxMobsPerCell.set(RenderPulseConfigData.maxMobsPerCell);
        CLIENT.entityNearFullDistance.set(RenderPulseConfigData.entityNearFullDistance);
        CLIENT.itemEntityMaxDistance.set(RenderPulseConfigData.itemEntityMaxDistance);
        CLIENT.defaultEntityMaxDistance.set(RenderPulseConfigData.defaultEntityMaxDistance);
        CLIENT.upscaleMode.set(RenderPulseConfigData.upscaleMode);
        CLIENT.upscaleSharpness.set(RenderPulseConfigData.upscaleSharpness);
        CLIENT_SPEC.save();
    }
}
