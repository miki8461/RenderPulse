package com.renderpulse.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.renderpulse.config.RenderPulseConfigData.PresetMode;
import com.renderpulse.config.RenderPulseConfigData.ProxyLodMode;
import com.renderpulse.config.RenderPulseConfigData.UpscaleMode;
import com.renderpulse.platform.RenderPulsePlatform;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Pure-Gson JSON config persistence used by Fabric targets (config/renderpulse-client.json).
 */
public final class RenderPulseConfigJson {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int MAX_RULES = 2048;
    private static final int MAX_RULE_LENGTH = 256;
    // Bound input before Gson materializes lists. Allow even fully escaped rules on disk.
    private static final long MAX_FILE_BYTES = 12L * 1024 * 1024;
    private static Path protectedFile;

    private RenderPulseConfigJson() {}

    public static synchronized void load() {
        Path file = getConfigPath();
        try {
            if (Files.notExists(file)) {
                protectedFile = null;
                save();
                return;
            }
            if (Files.size(file) > MAX_FILE_BYTES) {
                protectedFile = file;
                RenderPulsePlatform.LOGGER.warn("Config {} exceeds {} bytes; not loading or overwriting it", file, MAX_FILE_BYTES);
                return;
            }
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            Snapshot snap = GSON.fromJson(raw, Snapshot.class);
            if (snap == null) throw new JsonParseException("Empty or null config");
            snap.applyToData();
            protectedFile = null;
        } catch (JsonParseException | CharacterCodingException | NumberFormatException invalid) {
            recoverInvalidConfig(file, invalid);
        } catch (IOException | RuntimeException failure) {
            protectedFile = file;
            RenderPulsePlatform.LOGGER.warn("Failed to read {}; leaving it untouched", file, failure);
        }
    }

    private static void recoverInvalidConfig(Path file, Exception cause) {
        protectedFile = file;
        try {
            Path backup = file.resolveSibling(file.getFileName() + ".broken-" + UUID.randomUUID() + ".bak");
            Files.copy(file, backup); // No REPLACE_EXISTING: never overwrite a previous backup.
            protectedFile = null;
            RenderPulsePlatform.LOGGER.warn("Invalid config {}; backed up to {} and restoring defaults", file, backup, cause);
        } catch (IOException | RuntimeException failure) {
            RenderPulsePlatform.LOGGER.warn("Could not back up {}; keeping the original file", file, failure);
        }
        new Snapshot().applyToData();
        if (protectedFile == null) save();
    }

    public static synchronized void save() {
        Path file = getConfigPath();
        if (file.equals(protectedFile)) {
            RenderPulsePlatform.LOGGER.warn("Skipping save of unreadable or unbacked config {} until reload", file);
            return;
        }
        Path temp = null;
        try {
            Files.createDirectories(file.getParent());
            String json = GSON.toJson(Snapshot.fromData());
            temp = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".tmp");
            Files.writeString(temp, json, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException | FileAlreadyExistsException unsupported) {
                // Some providers cannot atomically replace an existing destination.
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } catch (IOException | RuntimeException failure) {
            RenderPulsePlatform.LOGGER.warn("Failed to save {}", file, failure);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException | RuntimeException failure) {
                    RenderPulsePlatform.LOGGER.warn("Could not remove config temp file {}", temp, failure);
                }
            }
        }
    }

    private static Path getConfigPath() {
        return RenderPulsePlatform.getGameDir().resolve("config").resolve("renderpulse-client.json");
    }

    private static final class Snapshot {
        boolean masterEnabled = true;
        PresetMode activePreset = PresetMode.BALANCED;
        boolean showProfilerHud = false;

        boolean enableBerLodCulling = true;
        double nearFullDetailDistance = 24.0;
        double pipeBerMaxDistance = 14.0;
        double detailBerMaxDistance = 32.0;
        double defaultBerMaxDistance = 48.0;
        double globalBerMaxDistance = 96.0;
        double minScreenSizePixels = 6.0;
        boolean enableGlobalBerFrustumCulling = true;
        boolean enableBerMeshCache = true;
        boolean enableGpuInstancing = true;
        boolean enableGpuHudCache = true;
        int hudCacheRefreshHz = 30;
        boolean enableGpuParticles = true;
        boolean enableGpuHiZOcclusion = true;
        boolean enableChunkHiZOcclusion = true;
        boolean enableLightColorCache = true;
        boolean enableShadowPassCulling = true;
        boolean enableShadowBerMeshCache = true;
        List<String> detailBerPrefixes = RenderPulseConfigData.DEFAULT_DETAIL_BER_PREFIXES;
        List<String> neverCullIds = RenderPulseConfigData.DEFAULT_NEVER_CULL_IDS;
        boolean keepNoModelBers = true;
        ProxyLodMode proxyLodMode = ProxyLodMode.OFF;
        List<String> proxyBoxPrefixes = RenderPulseConfigData.DEFAULT_PROXY_BOX_PREFIXES;

        boolean enableChunkRebuildCoalescing = true;
        int chunkCoalesceWindowMs = 80;
        boolean enableChunkUploadPacing = true;
        int maxChunkUploadsPerFrame = 16;
        int maxChunkUploadKBPerFrame = 1536;

        boolean enableParticleThinning = true;
        double particleFullDistance = 20.0;
        double particleMaxDistance = 56.0;
        int particleMaxPerCell = 4;

        boolean enableEntityLodCulling = true;
        boolean enableDenseEntityOptimization = true;
        int maxDropsPerCell = 3;
        int maxMobsPerCell = 10;
        double entityNearFullDistance = 20.0;
        double itemEntityMaxDistance = 28.0;
        double defaultEntityMaxDistance = 64.0;

        UpscaleMode upscaleMode = UpscaleMode.OFF;
        double upscaleSharpness = 0.50;

        static Snapshot fromData() {
            Snapshot s = new Snapshot();
            s.masterEnabled = RenderPulseConfigData.masterEnabled;
            s.activePreset = RenderPulseConfigData.activePreset;
            s.showProfilerHud = RenderPulseConfigData.showProfilerHud;
            s.enableBerLodCulling = RenderPulseConfigData.enableBerLodCulling;
            s.nearFullDetailDistance = RenderPulseConfigData.nearFullDetailDistance;
            s.pipeBerMaxDistance = RenderPulseConfigData.pipeBerMaxDistance;
            s.detailBerMaxDistance = RenderPulseConfigData.detailBerMaxDistance;
            s.defaultBerMaxDistance = RenderPulseConfigData.defaultBerMaxDistance;
            s.globalBerMaxDistance = RenderPulseConfigData.globalBerMaxDistance;
            s.minScreenSizePixels = RenderPulseConfigData.minScreenSizePixels;
            s.enableGlobalBerFrustumCulling = RenderPulseConfigData.enableGlobalBerFrustumCulling;
            s.enableBerMeshCache = RenderPulseConfigData.enableBerMeshCache;
            s.enableGpuInstancing = RenderPulseConfigData.enableGpuInstancing;
            s.enableGpuHudCache = RenderPulseConfigData.enableGpuHudCache;
            s.hudCacheRefreshHz = RenderPulseConfigData.hudCacheRefreshHz;
            s.enableGpuParticles = RenderPulseConfigData.enableGpuParticles;
            s.enableGpuHiZOcclusion = RenderPulseConfigData.enableGpuHiZOcclusion;
            s.enableChunkHiZOcclusion = RenderPulseConfigData.enableChunkHiZOcclusion;
            s.enableLightColorCache = RenderPulseConfigData.enableLightColorCache;
            s.enableShadowPassCulling = RenderPulseConfigData.enableShadowPassCulling;
            s.enableShadowBerMeshCache = RenderPulseConfigData.enableShadowBerMeshCache;
            s.detailBerPrefixes = safeCopyList("detailBerPrefixes", RenderPulseConfigData.detailBerPrefixes, s.detailBerPrefixes);
            s.neverCullIds = safeCopyList("neverCullIds", RenderPulseConfigData.neverCullIds, s.neverCullIds);
            s.keepNoModelBers = RenderPulseConfigData.keepNoModelBers;
            s.proxyLodMode = RenderPulseConfigData.proxyLodMode;
            s.proxyBoxPrefixes = safeCopyList("proxyBoxPrefixes", RenderPulseConfigData.proxyBoxPrefixes, s.proxyBoxPrefixes);
            s.enableChunkRebuildCoalescing = RenderPulseConfigData.enableChunkRebuildCoalescing;
            s.chunkCoalesceWindowMs = RenderPulseConfigData.chunkCoalesceWindowMs;
            s.enableChunkUploadPacing = RenderPulseConfigData.enableChunkUploadPacing;
            s.maxChunkUploadsPerFrame = RenderPulseConfigData.maxChunkUploadsPerFrame;
            s.maxChunkUploadKBPerFrame = RenderPulseConfigData.maxChunkUploadKBPerFrame;
            s.enableParticleThinning = RenderPulseConfigData.enableParticleThinning;
            s.particleFullDistance = RenderPulseConfigData.particleFullDistance;
            s.particleMaxDistance = RenderPulseConfigData.particleMaxDistance;
            s.particleMaxPerCell = RenderPulseConfigData.particleMaxPerCell;
            s.enableEntityLodCulling = RenderPulseConfigData.enableEntityLodCulling;
            s.enableDenseEntityOptimization = RenderPulseConfigData.enableDenseEntityOptimization;
            s.maxDropsPerCell = RenderPulseConfigData.maxDropsPerCell;
            s.maxMobsPerCell = RenderPulseConfigData.maxMobsPerCell;
            s.entityNearFullDistance = RenderPulseConfigData.entityNearFullDistance;
            s.itemEntityMaxDistance = RenderPulseConfigData.itemEntityMaxDistance;
            s.defaultEntityMaxDistance = RenderPulseConfigData.defaultEntityMaxDistance;
            s.upscaleMode = RenderPulseConfigData.upscaleMode;
            s.upscaleSharpness = RenderPulseConfigData.upscaleSharpness;
            return s;
        }

        void applyToData() {
            PresetMode resolvedPreset = activePreset != null ? activePreset : PresetMode.BALANCED;
            boolean resolvedMaster = masterEnabled;
            if (!resolvedMaster) {
                resolvedPreset = PresetMode.OFF;
            } else if (resolvedPreset == PresetMode.OFF) {
                resolvedMaster = false;
            }
            RenderPulseConfigData.masterEnabled = resolvedMaster;
            RenderPulseConfigData.activePreset = resolvedPreset;
            RenderPulseConfigData.showProfilerHud = showProfilerHud;
            RenderPulseConfigData.enableBerLodCulling = enableBerLodCulling;
            RenderPulseConfigData.nearFullDetailDistance = clamp(nearFullDetailDistance, 4.0, 128.0);
            RenderPulseConfigData.pipeBerMaxDistance = clamp(pipeBerMaxDistance, 4.0, 48.0);
            RenderPulseConfigData.detailBerMaxDistance = clamp(detailBerMaxDistance, 8.0, 128.0);
            RenderPulseConfigData.defaultBerMaxDistance = clamp(defaultBerMaxDistance, 12.0, 160.0);
            RenderPulseConfigData.globalBerMaxDistance = clamp(globalBerMaxDistance, 24.0, 256.0);
            RenderPulseConfigData.minScreenSizePixels = clamp(minScreenSizePixels, 0.0, 64.0);
            RenderPulseConfigData.enableGlobalBerFrustumCulling = enableGlobalBerFrustumCulling;
            RenderPulseConfigData.enableBerMeshCache = enableBerMeshCache;
            RenderPulseConfigData.enableGpuInstancing = enableGpuInstancing;
            RenderPulseConfigData.enableGpuHudCache = enableGpuHudCache;
            RenderPulseConfigData.hudCacheRefreshHz = clampInt(hudCacheRefreshHz, 10, 60);
            RenderPulseConfigData.enableGpuParticles = enableGpuParticles;
            RenderPulseConfigData.enableGpuHiZOcclusion = enableGpuHiZOcclusion;
            RenderPulseConfigData.enableChunkHiZOcclusion = enableChunkHiZOcclusion;
            RenderPulseConfigData.enableLightColorCache = enableLightColorCache;
            RenderPulseConfigData.enableShadowPassCulling = enableShadowPassCulling;
            RenderPulseConfigData.enableShadowBerMeshCache = enableShadowBerMeshCache;
            RenderPulseConfigData.detailBerPrefixes = safeCopyList("detailBerPrefixes", detailBerPrefixes, RenderPulseConfigData.DEFAULT_DETAIL_BER_PREFIXES);
            RenderPulseConfigData.neverCullIds = safeCopyList("neverCullIds", neverCullIds, RenderPulseConfigData.DEFAULT_NEVER_CULL_IDS);
            RenderPulseConfigData.keepNoModelBers = keepNoModelBers;
            RenderPulseConfigData.proxyLodMode = proxyLodMode != null ? proxyLodMode : ProxyLodMode.OFF;
            RenderPulseConfigData.proxyBoxPrefixes = safeCopyList("proxyBoxPrefixes", proxyBoxPrefixes, RenderPulseConfigData.DEFAULT_PROXY_BOX_PREFIXES);
            RenderPulseConfigData.enableChunkRebuildCoalescing = enableChunkRebuildCoalescing;
            RenderPulseConfigData.chunkCoalesceWindowMs = clampInt(chunkCoalesceWindowMs, 0, 500);
            RenderPulseConfigData.enableChunkUploadPacing = enableChunkUploadPacing;
            RenderPulseConfigData.maxChunkUploadsPerFrame = clampInt(maxChunkUploadsPerFrame, 2, 64);
            RenderPulseConfigData.maxChunkUploadKBPerFrame = clampInt(maxChunkUploadKBPerFrame, 256, 8192);
            RenderPulseConfigData.enableParticleThinning = enableParticleThinning;
            RenderPulseConfigData.particleFullDistance = clamp(particleFullDistance, 4.0, 96.0);
            RenderPulseConfigData.particleMaxDistance = clamp(particleMaxDistance, 16.0, 160.0);
            RenderPulseConfigData.particleMaxPerCell = clampInt(particleMaxPerCell, 1, 32);
            RenderPulseConfigData.enableEntityLodCulling = enableEntityLodCulling;
            RenderPulseConfigData.enableDenseEntityOptimization = enableDenseEntityOptimization;
            RenderPulseConfigData.maxDropsPerCell = clampInt(maxDropsPerCell, 1, 16);
            RenderPulseConfigData.maxMobsPerCell = clampInt(maxMobsPerCell, 2, 64);
            RenderPulseConfigData.entityNearFullDistance = clamp(entityNearFullDistance, 4.0, 96.0);
            RenderPulseConfigData.itemEntityMaxDistance = clamp(itemEntityMaxDistance, 8.0, 96.0);
            RenderPulseConfigData.defaultEntityMaxDistance = clamp(defaultEntityMaxDistance, 16.0, 160.0);
            RenderPulseConfigData.upscaleMode = upscaleMode != null ? upscaleMode : UpscaleMode.OFF;
            RenderPulseConfigData.upscaleSharpness = clamp(upscaleSharpness, 0.0, 1.0);
        }

        private static List<String> safeCopyList(String name, List<String> src, List<String> defaults) {
            if (src == null) return defaults;
            List<String> result = new ArrayList<>(Math.min(src.size(), MAX_RULES));
            boolean truncated = src.size() > MAX_RULES;
            int count = 0;
            for (String rule : src) {
                if (count++ == MAX_RULES) break;
                if (rule == null) continue;
                if (rule.length() > MAX_RULE_LENGTH) {
                    int end = MAX_RULE_LENGTH;
                    if (Character.isHighSurrogate(rule.charAt(end - 1))) end--;
                    rule = rule.substring(0, end);
                    truncated = true;
                }
                result.add(rule);
            }
            if (truncated) {
                RenderPulsePlatform.LOGGER.warn("Truncated {} to at most {} entries and {} characters per entry",
                        name, MAX_RULES, MAX_RULE_LENGTH);
            }
            return List.copyOf(result);
        }

        private static double clamp(double v, double lo, double hi) {
            return Double.isFinite(v) ? Math.max(lo, Math.min(hi, v)) : lo;
        }

        private static int clampInt(int v, int lo, int hi) {
            return Math.max(lo, Math.min(hi, v));
        }
    }
}
