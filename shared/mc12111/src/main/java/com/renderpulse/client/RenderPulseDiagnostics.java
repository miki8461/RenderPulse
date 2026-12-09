package com.renderpulse.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.client.particle.GpuParticleRenderer;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.platform.RenderPulsePlatform;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Full-system live diagnostic command (/renderpulse diag) for MC 1.21.11.
 */
public final class RenderPulseDiagnostics {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static volatile String displayVersion = RenderPulsePlatform.VERSION;

    public static void setDisplayVersion(String version) {
        if (version != null && !version.isEmpty()) {
            displayVersion = version;
        }
    }

    private RenderPulseDiagnostics() {}

    public static void runAndReport(Consumer<Component> source) {
        Minecraft mc = Minecraft.getInstance();
        boolean profilingWasActive = RenderPulseProfiler.isProfilingActive();
        RenderPulseProfiler.triggerDiagSampling(10_000L);
        boolean master = RenderPulseConfigData.masterEnabled;
        String preset = RenderPulseConfigData.activePreset.name();
        boolean shader = OculusCompat.isShaderPackInUse();
        int fps = mc.getFps();

        double berMs = RenderPulseProfiler.getBerTotalMsPerFrame();
        int berDrawn = RenderPulseProfiler.getBerRenderedPerFrame();
        int berCulled = RenderPulseProfiler.getBerCulledPerFrame();
        double entMs = RenderPulseProfiler.getEntityTotalMsPerFrame();
        int entDrawn = RenderPulseProfiler.getEntitiesRenderedPerFrame();
        int entCulled = RenderPulseProfiler.getEntitiesCulledPerFrame();
        int entDenseThinned = RenderPulseProfiler.getDenseEntitiesThinnedPerFrame();
        List<RenderPulseProfiler.BerStatEntry> topLive = RenderPulseProfiler.getTopBers();
        List<RenderPulseProfiler.EntityStatEntry> topEntities = RenderPulseProfiler.getTopEntities();

        int hizTested = HiZOcclusionCuller.getLastTestedCount();
        int hizCulled = HiZOcclusionCuller.getLastCulledCount();
        double hizPct = hizTested > 0 ? (hizCulled * 100.0 / hizTested) : 0.0;
        int chkHizTested = HiZOcclusionCuller.getLastChunkTestedCount();
        int chkHizCulled = HiZOcclusionCuller.getLastChunkCulledCount();
        double chkHizPct = chkHizTested > 0 ? (chkHizCulled * 100.0 / chkHizTested) : 0.0;

        int chunksCoalesced = RenderPulseProfiler.getChunksCoalescedPerSec();
        int chunksPaced = RenderPulseProfiler.getChunksPacedPerSec();
        int particlesThinned = RenderPulseProfiler.getParticlesThinnedPerSec();
        List<String> detectedMods = collectDetectedMods();

        String verdict = computeVerdict(master, profilingWasActive, hizTested, hizCulled, berDrawn, entDenseThinned);

        String savedName = saveJsonReport(
                mc, master, preset, shader, fps, detectedMods,
                berMs, berDrawn, berCulled, entMs, entDrawn, entCulled, entDenseThinned,
                topLive, topEntities, hizTested, hizCulled, hizPct,
                chkHizTested, chkHizCulled, chkHizPct,
                chunksCoalesced, chunksPaced, particlesThinned, verdict
        );

        send(source, "§b================ [RenderPulse 1.21.11 全面体检] ================");
        send(source, String.format(Locale.ROOT,
                "§f状态: %s §7(%s) | §fFPS: §a%d §7| 光影: %s | 坐标: §f%s",
                master ? "§aACTIVE" : "§cOFF", preset, fps,
                shader ? "§eON" : "§aOFF", formatPos(mc)));
        send(source, "§e[已联动/兼容模组] §f" + (detectedMods.isEmpty() ? "纯原版 Fabric" : String.join(", ", detectedMods)));

        String hizState = !RenderPulseConfigData.enableGpuHiZOcclusion ? "§cOFF"
                : (HiZOcclusionCuller.isYieldedForShaderDistortion() ? ("§eYIELD(" + HiZOcclusionCuller.getShaderDistortionYieldReason() + ")")
                : (HiZOcclusionCuller.isUnsupportedOrFailed() ? "§cUNSUPPORTED"
                : (HiZOcclusionCuller.isHardwareSupported() ? "§a512x512" : "§eINIT")));
        String ecNote = HiZOcclusionCuller.isExternalEntityCullingPresent() ? " §b[EntityCulling分工:专注地形Hi-Z]" : "";
        send(source, String.format(Locale.ROOT,
                "§e[Hi-Z 2.0 遮挡] %s%s §7| 机器/实体: §a%d§7/§f%d §7(§a%.1f%%§7) | 区块段: §a%d§7/§f%d §7(§a%.1f%%§7)",
                hizState, ecNote, hizCulled, hizTested, hizPct, chkHizCulled, chkHizTested, chkHizPct));

        send(source, String.format(Locale.ROOT,
                "§e[BER & 实体] §7BER: §f%d§7/§a-%d §7(§e%.2fms§7) | 实体: §f%d§7/§a-%d §7(§e%.2fms§7, 密集去重 §b%d§7)",
                berDrawn, berCulled, berMs, entDrawn, entCulled, entMs, entDenseThinned));
        String extPartMod = RenderPulsePlatform.getExternalParticleRendererMod();
        String partDiag = extPartMod != null
                ? ("§eYIELD(" + extPartMod + ")")
                : String.format(Locale.ROOT, "§b%d§7/§a%d draws §7(限流 %d/s)",
                        GpuParticleRenderer.getLastParticlesCount(), GpuParticleRenderer.getLastDrawCount(), particlesThinned);
        send(source, String.format(Locale.ROOT,
                "§e[GPU粒子 & 区块] §7GPU粒子: %s §7| 区块防抖/节流: §a%d/%d /s",
                partDiag, chunksCoalesced, chunksPaced));
        send(source, (master && WorldUpscaler.isActive())
                ? String.format(Locale.ROOT,
                        "§e[3D FSR1 超分] §a%s (%d%%) §7| 3D内部: §b%dx%d §7-> 原生UI: §a%dx%d §7| 锐化: §f%d%%",
                        RenderPulseConfigData.upscaleMode.name(),
                        WorldUpscaler.getScalePercent(),
                        WorldUpscaler.getRenderWidth(), WorldUpscaler.getRenderHeight(),
                        WorldUpscaler.getNativeWidth(), WorldUpscaler.getNativeHeight(),
                        WorldUpscaler.getSharpnessPercent())
                : "§e[3D FSR1 超分] §8OFF (默认关闭；可在 F6 或 /renderpulse upscale 85|75|67 开启)");

        if (!topLive.isEmpty()) {
            StringBuilder sb = new StringBuilder("§e[BER 提取耗时 Top3] ");
            int n = Math.min(3, topLive.size());
            for (int i = 0; i < n; i++) {
                RenderPulseProfiler.BerStatEntry e = topLive.get(i);
                if (i > 0) sb.append(" §7| ");
                sb.append(String.format(Locale.ROOT, "§f%s §7(%dx, §e%.2fms§7)", shortId(e.id()), e.count(), e.avgMs()));
            }
            send(source, sb.toString());
        }
        if (!topEntities.isEmpty()) {
            StringBuilder sb = new StringBuilder("§e[实体提取耗时 Top3] ");
            int n = Math.min(3, topEntities.size());
            for (int i = 0; i < n; i++) {
                RenderPulseProfiler.EntityStatEntry e = topEntities.get(i);
                if (i > 0) sb.append(" §7| ");
                sb.append(String.format(Locale.ROOT, "§f%s §7(%dx, §e%.2fms§7)", shortId(e.id()), e.count(), e.avgMs()));
            }
            send(source, sb.toString());
        }

        send(source, "§6[诊断结论] §f" + verdict);
        if (savedName != null) {
            send(source, "§7JSON 体检报告已保存至: §frenderpulse-benchmarks/" + savedName);
        }
        send(source, "§b===============================================================");
    }

    public static List<String> collectDetectedMods() {
        String[] known = {
                "sodium", "iris", "lithium", "litematica", "malilib", "minihud",
                "tweakeroo", "carpet", "immediatelyfast", "entityculling",
                "betterblockentities", "enhancedblockentities", "moreculling",
                "ferritecore", "c2me", "scalablelux", "flerovium", "vulkanmod",
                "xaerominimap", "modernui"
        };
        List<String> out = new ArrayList<>();
        for (String id : known) {
            if (RenderPulsePlatform.isModLoaded(id)) {
                out.add(id);
            }
        }
        return out;
    }

    private static String computeVerdict(
            boolean master, boolean profilingWasActive,
            int hizTested, int hizCulled, int berDrawn, int entDenseThinned
    ) {
        if (!master) {
            return "总开关已关闭（原版对照模式），执行 /renderpulse preset balanced 可重新开启。";
        }
        if (!profilingWasActive) {
            return "采样器已唤醒 10 秒采样窗口，1~8 秒内再执行一次 /renderpulse diag 可查看精确耗时。";
        }
        if (hizTested > 30 && hizCulled == 0 && !HiZOcclusionCuller.isAllowingOcclusionThisFrame()) {
            return "刚转动视角触发了防闪保护，Hi-Z 本帧暂停剔除；站定半秒再测即可看到真实剔除率。";
        }
        if (entDenseThinned > 0) {
            return String.format(Locale.ROOT, "已生效：当前每帧自动去重 %d 个同格重叠掉落物/堆叠生物（零 TPS 副作用）。", entDenseThinned);
        }
        if (berDrawn == 0 && hizTested == 0) {
            return "当前视野内动态方块实体与实体较少，各管线处于低开销待命状态。";
        }
        return "RenderPulse 1.21.11 核心管线运行正常；可执行 /renderpulse bench 6 原地 A/B 跑分。";
    }

    private static String saveJsonReport(
            Minecraft mc, boolean master, String preset, boolean shader, int fps, List<String> detectedMods,
            double berMs, int berDrawn, int berCulled, double entMs, int entDrawn, int entCulled, int entDenseThinned,
            List<RenderPulseProfiler.BerStatEntry> topLive, List<RenderPulseProfiler.EntityStatEntry> topEntities,
            int hizTested, int hizCulled, double hizPct, int chkHizTested, int chkHizCulled, double chkHizPct,
            int chunksCoalesced, int chunksPaced, int particlesThinned, String verdict
    ) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("timestamp", LocalDateTime.now().toString());
        root.put("version", displayVersion);
        root.put("loader", RenderPulsePlatform.getLoaderName() + " " + RenderPulsePlatform.getMcVersion());
        root.put("master_enabled", master);
        root.put("preset", preset);
        root.put("fps", fps);
        root.put("shader_pack_active", shader);
        root.put("detected_mods", detectedMods);
        if (mc.player != null) {
            root.put("dimension", mc.player.level().dimension().identifier().toString());
            root.put("player_pos", List.of(
                    round2(mc.player.getX()), round2(mc.player.getY()), round2(mc.player.getZ())));
        }

        Map<String, Object> hiz = new LinkedHashMap<>();
        hiz.put("hardware_supported", HiZOcclusionCuller.isHardwareSupported());
        hiz.put("allowing_occlusion_this_frame", HiZOcclusionCuller.isAllowingOcclusionThisFrame());
        hiz.put("has_harvested", HiZOcclusionCuller.hasHarvested());
        hiz.put("last_harvested_count", HiZOcclusionCuller.getLastHarvestedCount());
        hiz.put("last_harvested_zero_count", HiZOcclusionCuller.getLastHarvestedZeroCount());
        hiz.put("first_build_gl_err", HiZOcclusionCuller.getFirstBuildGlErr());
        hiz.put("first_dispatch_gl_err", HiZOcclusionCuller.getFirstDispatchGlErr());
        float[] mips = HiZOcclusionCuller.sampleTopMipsForDiag();
        hiz.put("mip9_max_depth", round2(mips[0] * 100.0) / 100.0);
        hiz.put("mip8_quadrants", List.of(mips[1], mips[2], mips[3], mips[4]));
        hiz.put("culled_per_frame", hizCulled);
        hiz.put("tested_per_frame", hizTested);
        hiz.put("cull_percent", round2(hizPct));
        hiz.put("chunk_sections_culled", chkHizCulled);
        hiz.put("chunk_sections_tested", chkHizTested);
        hiz.put("chunk_cull_percent", round2(chkHizPct));
        root.put("hiz_2_0", hiz);

        Map<String, Object> sub = new LinkedHashMap<>();
        sub.put("ber_drawn", berDrawn);
        sub.put("ber_culled", berCulled);
        sub.put("ber_ms", round2(berMs));
        sub.put("entities_drawn", entDrawn);
        sub.put("entities_culled", entCulled);
        sub.put("entities_dense_thinned", entDenseThinned);
        sub.put("entity_ms", round2(entMs));
        sub.put("chunks_coalesced_per_sec", chunksCoalesced);
        sub.put("chunks_paced_per_sec", chunksPaced);
        sub.put("gpu_particles_count", GpuParticleRenderer.getLastParticlesCount());
        sub.put("gpu_particles_draws", GpuParticleRenderer.getLastDrawCount());
        sub.put("gpu_particles_persistent_ring", GpuParticleRenderer.isPersistentActive());
        sub.put("upscale_mode", RenderPulseConfigData.upscaleMode.name());
        sub.put("upscale_active", master && WorldUpscaler.isActive());
        sub.put("upscale_render_res", WorldUpscaler.isActive() ? (WorldUpscaler.getRenderWidth() + "x" + WorldUpscaler.getRenderHeight()) : "native");
        sub.put("upscale_native_res", WorldUpscaler.getNativeWidth() > 0 ? (WorldUpscaler.getNativeWidth() + "x" + WorldUpscaler.getNativeHeight()) : "unknown");
        sub.put("particles_thinned_per_sec", particlesThinned);
        sub.put("top_bers", topLive);
        sub.put("top_entities", topEntities);
        root.put("subsystems", sub);
        root.put("verdict", verdict);

        try {
            Path dir = RenderPulsePlatform.getGameDir().resolve("renderpulse-benchmarks");
            Files.createDirectories(dir);
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            Path out = dir.resolve("diag_" + stamp + ".json");
            Files.writeString(out, GSON.toJson(root), StandardCharsets.UTF_8);
            return out.getFileName().toString();
        } catch (IOException e) {
            RenderPulsePlatform.LOGGER.error("Failed to save RenderPulse diagnostic report", e);
            return null;
        }
    }

    private static String shortId(String id) {
        if (id == null) return "unknown";
        return id.length() > 34 ? "..." + id.substring(id.length() - 31) : id;
    }

    private static String formatPos(Minecraft mc) {
        if (mc.player == null) return "N/A";
        return String.format(Locale.ROOT, "%.0f, %.0f, %.0f",
                mc.player.getX(), mc.player.getY(), mc.player.getZ());
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static void send(Consumer<Component> source, String msg) {
        source.accept(Component.literal(msg));
    }
}
