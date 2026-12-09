package com.renderpulse.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.renderpulse.platform.RenderPulsePlatform;
import com.renderpulse.client.bercache.BerMeshCacheManager;
import com.renderpulse.client.bercache.ShadowBerCacheBridge;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.client.hud.GpuHudCache;
import com.renderpulse.client.instancing.InstancedBerRenderer;
import com.renderpulse.client.particle.GpuParticleRenderer;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.mixin.MinecraftFpsAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Full-system live diagnostic command (/renderpulse diag).
 * Inspects VBO cache hit ratios, animated/unsupported bypasses, Hi-Z 2.0 occlusion,
 * HUD/Particle/Chunk subsystems, generates an automatic bottleneck verdict, and saves JSON.
 */
public final class RenderPulseDiagnostics {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private RenderPulseDiagnostics() {}

    public static void runAndReport(CommandSourceStack source) {
        runAndReport(msg -> source.sendSuccess(msg, false));
    }

    public static void runAndReport(Consumer<Component> source) {
        Minecraft mc = Minecraft.getInstance();
        boolean profilingWasActive = RenderPulseProfiler.isProfilingActive();
        RenderPulseProfiler.triggerDiagSampling(2000L);
        boolean master = RenderPulseConfigData.masterEnabled;
        String preset = RenderPulseConfigData.activePreset.name();
        boolean shader = OculusCompat.isShaderPackInUse();
        int fps = MinecraftFpsAccessor.renderpulse$getFps();

        double berMs = RenderPulseProfiler.getBerTotalMsPerFrame();
        int berDrawn = RenderPulseProfiler.getBerRenderedPerFrame();
        int berCulled = RenderPulseProfiler.getBerCulledPerFrame();
        double entMs = RenderPulseProfiler.getEntityTotalMsPerFrame();
        int entDrawn = RenderPulseProfiler.getEntitiesRenderedPerFrame();
        int entCulled = RenderPulseProfiler.getEntitiesCulledPerFrame();
        int entDenseThinned = RenderPulseProfiler.getDenseEntitiesThinnedPerFrame();
        int entShadowsSkipped = RenderPulseProfiler.getEntityShadowsSkippedPerFrame();
        List<RenderPulseProfiler.BerStatEntry> topLive = RenderPulseProfiler.getTopBers();
        List<RenderPulseProfiler.EntityStatEntry> topEntities = RenderPulseProfiler.getTopEntities();

        BerMeshCacheManager.DiagSnapshot vbo = BerMeshCacheManager.collectDiagnostics();
        int hizTested = HiZOcclusionCuller.getLastTestedCount();
        int hizCulled = HiZOcclusionCuller.getLastCulledCount();
        double hizPct = hizTested > 0 ? (hizCulled * 100.0 / hizTested) : 0.0;
        int chkHizTested = HiZOcclusionCuller.getLastChunkTestedCount();
        int chkHizCulled = HiZOcclusionCuller.getLastChunkCulledCount();
        double chkHizPct = chkHizTested > 0 ? (chkHizCulled * 100.0 / chkHizTested) : 0.0;
        double batchRatio = vbo.drawCalls() > 0 ? ((double) vbo.cachedHits() / vbo.drawCalls()) : 0.0;

        int hudSkip = RenderPulseConfigData.enableGpuHudCache && master ? GpuHudCache.getSkipPercent() : 0;
        int instCount = InstancedBerRenderer.getLastInstancedCount();
        int instBatches = InstancedBerRenderer.getLastBatchCount();
        int partCount = GpuParticleRenderer.getLastParticlesCount();
        int partDraws = GpuParticleRenderer.getLastDrawCount();
        int chunksCoalesced = RenderPulseProfiler.getChunksCoalescedPerSec();
        int chunksPaced = RenderPulseProfiler.getChunksPacedPerSec();
        int particlesThinned = RenderPulseProfiler.getParticlesThinnedPerSec();

        String verdict = computeVerdict(master, shader, profilingWasActive, berMs, berDrawn, vbo, hizTested, hizCulled, topLive);

        String savedName = saveJsonReport(
                mc, master, preset, shader, fps,
                berMs, berDrawn, berCulled, entMs, entDrawn, entCulled,
                entDenseThinned, entShadowsSkipped, topLive, topEntities,
                vbo, batchRatio, hizTested, hizCulled, hizPct,
                chkHizTested, chkHizCulled, chkHizPct,
                hudSkip, instCount, instBatches, partCount, partDraws,
                chunksCoalesced, chunksPaced, particlesThinned, verdict
        );

        send(source, "§b================ [RenderPulse v3.0 全面体检] ================");
        send(source, String.format(Locale.ROOT,
                "§f状态: %s §7(%s) | §fFPS: §a%d §7| 光影: %s | 坐标: §f%s",
                master ? "§aACTIVE" : "§cOFF", preset, fps,
                shader ? "§eON" : "§aOFF", formatPos(mc)));

        String vboState = vbo.disabledOnError() ? "§cERROR_DISABLED" : (vbo.active() ? "§aON" : "§cOFF");
        send(source, String.format(Locale.ROOT,
                "§e[BER VBO 缓存] %s §7| 命中: §b%d/f §7-> §a%d draws §7(合批 §b%.1fx§7, %d 区块)",
                vboState, vbo.cachedHits(), vbo.drawCalls(), batchRatio, vbo.sectionsDrawn()));
        send(source, String.format(Locale.ROOT,
                "§7  分类统计: 静态已缓存 §b%d §7| 动态绕过 §e%d §7| 不兼容 §c%d §7| 空渲染 §8%d §7| 探测中 §f%d",
                vbo.staticCount(), vbo.animatedCount(), vbo.unsupportedCount(), vbo.emptyCount(), vbo.probingCount()));

        if (!vbo.topStatic().isEmpty()) {
            send(source, "§7  已入缓存主力: §b" + formatTopCounts(vbo.topStatic(), 3));
        }
        if (!vbo.topAnimated().isEmpty()) {
            send(source, "§7  实时动画绕过: §e" + formatTopCounts(vbo.topAnimated(), 3));
        }
        if (!vbo.topUnsupported().isEmpty()) {
            send(source, "§7  特殊通道绕过: §c" + formatTopCounts(vbo.topUnsupported(), 3)
                    + (vbo.rejectReasonCounts().isEmpty() ? "" : " §8(" + formatReasons(vbo.rejectReasonCounts()) + ")"));
        }

        String hizState = !RenderPulseConfigData.enableGpuHiZOcclusion ? "§cOFF"
                : (HiZOcclusionCuller.isYieldedForShaderDistortion() ? ("§eYIELD(" + HiZOcclusionCuller.getShaderDistortionYieldReason() + ")")
                : (HiZOcclusionCuller.isUnsupportedOrFailed() ? "§cUNSUPPORTED"
                : (HiZOcclusionCuller.isHardwareSupported() ? "§a512x512" : "§eINIT")));
        send(source, String.format(Locale.ROOT,
                "§e[Hi-Z 2.0 遮挡] %s §7| 机器/实体: §a%d§7/§f%d §7(§a%.1f%%§7) | 区块段: §a%d§7/§f%d §7(§a%.1f%%§7) | 保护: %s",
                hizState, hizCulled, hizTested, hizPct,
                chkHizCulled, chkHizTested, chkHizPct,
                HiZOcclusionCuller.isAllowingOcclusionThisFrame() ? "§a生效" : "§e暂停"));

        send(source, String.format(Locale.ROOT,
                "§e[其余管线] §7BER直绘: §f%d §7(§e%.2f ms/f§7, 剔除 %d) | 实例化: §b%d/%d",
                berDrawn, berMs, berCulled, instCount, instBatches));
        send(source, String.format(Locale.ROOT,
                "§e[实体管线] §7实绘: §f%d §7(§e%.2f ms/f§7) | 剔除: §a%d §7(密集去重: §b%d§7) | 阴影球跳过: §a%d",
                entDrawn, entMs, entCulled, entDenseThinned, entShadowsSkipped));
        if (shader && ShadowBerCacheBridge.isLastShadowPassActive()) {
            send(source, String.format(Locale.ROOT,
                    "§e[光影 Shadow Pass] %s §7| Shadow总耗时: §e%.2fms §7(BER Java: §e%.2fms§7, %d个) | Shadow VBO: §b%d命中§7->§a%d draws §7(%d区块) | 实体: §f%d",
                    ShadowBerCacheBridge.isShadowDisabledOnError() ? "§cERR_OFF" : (ShadowBerCacheBridge.isEnabled() ? "§aVBO复用" : "§eOFF"),
                    ShadowBerCacheBridge.getLastShadowTotalMs(),
                    ShadowBerCacheBridge.getLastShadowBerMs(),
                    ShadowBerCacheBridge.getLastShadowRenderedBers(),
                    ShadowBerCacheBridge.getLastShadowCachedHits(),
                    ShadowBerCacheBridge.getLastShadowDrawCalls(),
                    ShadowBerCacheBridge.getLastShadowSectionsDrawn(),
                    ShadowBerCacheBridge.getLastShadowRenderedEntities()));
        }
        String extPartMod = RenderPulsePlatform.getExternalParticleRendererMod();
        String partDiag = extPartMod != null
                ? ("§eYIELD(" + extPartMod + ")")
                : String.format(Locale.ROOT, "§b%d/%d §7(限流 %d/s)", partCount, partDraws, particlesThinned);
        send(source, String.format(Locale.ROOT,
                "§7  HUD跳过: §a%d%% §7| GPU粒子: %s §7| 区块防抖/流式: §a%d/%d /s",
                hudSkip, partDiag, chunksCoalesced, chunksPaced));
        send(source, (master && WorldUpscaler.isActive())
                ? String.format(Locale.ROOT,
                        "§e[3D FSR1 超分] §a%s (%d%%) §7| 3D内部: §b%dx%d §7-> 原生UI: §a%dx%d §7| 锐化: §f%d%%",
                        RenderPulseConfigData.upscaleMode.name(),
                        WorldUpscaler.getScalePercent(),
                        WorldUpscaler.getRenderWidth(), WorldUpscaler.getRenderHeight(),
                        WorldUpscaler.getNativeWidth(), WorldUpscaler.getNativeHeight(),
                        WorldUpscaler.getSharpnessPercent())
                : "§e[3D FSR1 超分] §8OFF (默认关闭；2K/4K开光影可在 F6 菜单开启)");

        if (!topLive.isEmpty()) {
            StringBuilder sb = new StringBuilder("§e[实时 Java BER 耗时 Top3] ");
            int n = Math.min(3, topLive.size());
            for (int i = 0; i < n; i++) {
                RenderPulseProfiler.BerStatEntry e = topLive.get(i);
                if (i > 0) sb.append(" §7| ");
                sb.append(String.format(Locale.ROOT, "§f%s §7(%dx, §e%.2fms§7)", shortId(e.id()), e.count(), e.avgMs()));
            }
            send(source, sb.toString());
        }
        if (!topEntities.isEmpty()) {
            StringBuilder sb = new StringBuilder("§e[实时 Java 实体耗时 Top3] ");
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
            send(source, "§7完整 JSON 体检报告已保存至: §frenderpulse-benchmarks/" + savedName);
        }
        send(source, "§b============================================================");
    }

    private static String computeVerdict(
            boolean master,
            boolean shader,
            boolean profilingWasActive,
            double berMs,
            int berDrawn,
            BerMeshCacheManager.DiagSnapshot vbo,
            int hizTested,
            int hizCulled,
            List<RenderPulseProfiler.BerStatEntry> topLive
    ) {
        if (!master) {
            return "总开关处于关闭状态，当前为原版对照模式；可用 /renderpulse preset balanced 开启。";
        }
        if (vbo.disabledOnError()) {
            return "BER VBO 缓存因异常保护已熔断，请将游戏日志 latest.log 与此报告发给开发者排查。";
        }
        if (!profilingWasActive) {
            return "实时 BER/实体耗时采样此前处于零开销休眠态，已自动唤醒 2 秒采样窗口；请 1 秒后再运行一次 /renderpulse diag 查看精确毫秒级耗时。";
        }
        if (berMs < 1.0 && vbo.cachedHits() > 0) {
            return shader
                    ? "BER 方块实体单核开销已被 VBO 缓存压至 1ms 以下；当前帧率上限主要由光影 GPU 填充/阴影 Pass、静态区块面数或逻辑 TPS 决定。"
                    : "BER 方块实体单核开销已被 VBO 缓存压至 1ms 以下；剩余瓶颈主要在静态地形区块(Embeddium)/机械动力Flywheel、实体或单人TPS。";
        }
        if (berMs >= 2.5 && !topLive.isEmpty()) {
            RenderPulseProfiler.BerStatEntry top = topLive.get(0);
            return String.format(Locale.ROOT,
                    "当前 Java 侧仍有 %.2fms BER 耗时，最大开销为 %s (%dx)，多为持续动画或半透明/特效通道绕过所致。",
                    berMs, shortId(top.id()), top.count());
        }
        if (hizTested > 30 && hizCulled == 0 && !HiZOcclusionCuller.isAllowingOcclusionThisFrame()) {
            return "视角刚快速转动或移动触发了防闪保护，Hi-Z 本帧暂停剔除；静止站定半秒再跑一次 /renderpulse diag 查看真实互挡率。";
        }
        if (vbo.staticCount() == 0 && berDrawn == 0) {
            return "视野内几乎没有需要动态渲染的 BlockEntity（当前场景主要是普通方块地形或实体）。";
        }
        return "各渲染管线运行正常；若需对比前后帧率提升，可执行 /renderpulse bench 8 原地自动跑分。";
    }

    private static String saveJsonReport(
            Minecraft mc, boolean master, String preset, boolean shader, int fps,
            double berMs, int berDrawn, int berCulled, double entMs, int entDrawn, int entCulled,
            int entDenseThinned, int entShadowsSkipped, List<RenderPulseProfiler.BerStatEntry> topLive,
            List<RenderPulseProfiler.EntityStatEntry> topEntities,
            BerMeshCacheManager.DiagSnapshot vbo, double batchRatio,
            int hizTested, int hizCulled, double hizPct,
            int chkHizTested, int chkHizCulled, double chkHizPct,
            int hudSkip, int instCount, int instBatches, int partCount, int partDraws,
            int chunksCoalesced, int chunksPaced, int particlesThinned, String verdict
    ) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("timestamp", LocalDateTime.now().toString());
        root.put("version", RenderPulsePlatform.VERSION);
        root.put("loader", RenderPulsePlatform.getLoaderName() + " " + RenderPulsePlatform.getMcVersion());
        root.put("master_enabled", master);
        root.put("preset", preset);
        root.put("fps", fps);
        root.put("shader_pack_active", shader);
        if (mc.player != null) {
            root.put("dimension", mc.player.level.dimension().location().toString());
            root.put("player_pos", List.of(
                    round2(mc.player.getX()), round2(mc.player.getY()), round2(mc.player.getZ())));
        }

        Map<String, Object> vboMap = new LinkedHashMap<>();
        vboMap.put("active", vbo.active());
        vboMap.put("disabled_on_error", vbo.disabledOnError());
        vboMap.put("cached_hits_per_frame", vbo.cachedHits());
        vboMap.put("draw_calls", vbo.drawCalls());
        vboMap.put("batch_compression_ratio", round2(batchRatio));
        vboMap.put("sections_drawn", vbo.sectionsDrawn());
        vboMap.put("total_sections_resident", vbo.totalSections());
        vboMap.put("static_count", vbo.staticCount());
        vboMap.put("animated_count", vbo.animatedCount());
        vboMap.put("unsupported_count", vbo.unsupportedCount());
        vboMap.put("empty_count", vbo.emptyCount());
        vboMap.put("probing_count", vbo.probingCount());
        vboMap.put("top_static_cached", vbo.topStatic());
        vboMap.put("top_animated_bypass", vbo.topAnimated());
        vboMap.put("top_unsupported_bypass", vbo.topUnsupported());
        vboMap.put("reject_reasons", vbo.rejectReasonCounts());
        root.put("ber_vbo_cache", vboMap);

        Map<String, Object> hizMap = new LinkedHashMap<>();
        hizMap.put("enabled", RenderPulseConfigData.enableGpuHiZOcclusion);
        hizMap.put("chunk_hi_z_enabled", RenderPulseConfigData.enableChunkHiZOcclusion);
        hizMap.put("hardware_supported", HiZOcclusionCuller.isHardwareSupported());
        hizMap.put("unsupported_or_failed", HiZOcclusionCuller.isUnsupportedOrFailed());
        hizMap.put("allowing_occlusion_this_frame", HiZOcclusionCuller.isAllowingOcclusionThisFrame());
        hizMap.put("allowing_chunk_occlusion_this_frame", HiZOcclusionCuller.isAllowingChunkOcclusionThisFrame());
        hizMap.put("culled_per_frame", hizCulled);
        hizMap.put("tested_per_frame", hizTested);
        hizMap.put("cull_percent", round2(hizPct));
        hizMap.put("chunk_sections_culled", chkHizCulled);
        hizMap.put("chunk_sections_tested", chkHizTested);
        hizMap.put("chunk_cull_percent", round2(chkHizPct));
        root.put("hiz_2_0", hizMap);

        Map<String, Object> other = new LinkedHashMap<>();
        other.put("ber_drawn_java_per_frame", berDrawn);
        other.put("ber_culled_per_frame", berCulled);
        other.put("ber_java_ms_per_frame", round2(berMs));
        other.put("entities_culled_per_frame", entCulled);
        other.put("instanced_ber_count", instCount);
        other.put("instanced_draw_calls", instBatches);
        other.put("hud_cache_skip_pct", hudSkip);
        other.put("hud_avg_capture_ms", round2(GpuHudCache.getAvgCaptureMs()));
        other.put("hud_lightweight_passthrough", GpuHudCache.isLightweightPassthrough());
        other.put("gpu_particles_count", partCount);
        other.put("gpu_particles_draws", partDraws);
        other.put("particles_thinned_per_sec", particlesThinned);
        other.put("chunks_coalesced_per_sec", chunksCoalesced);
        other.put("chunks_paced_per_sec", chunksPaced);
        other.put("upscale_mode", RenderPulseConfigData.upscaleMode.name());
        other.put("upscale_active", master && WorldUpscaler.isActive());
        other.put("upscale_render_res", WorldUpscaler.isActive() ? (WorldUpscaler.getRenderWidth() + "x" + WorldUpscaler.getRenderHeight()) : "native");
        other.put("upscale_native_res", WorldUpscaler.getNativeWidth() > 0 ? (WorldUpscaler.getNativeWidth() + "x" + WorldUpscaler.getNativeHeight()) : "unknown");
        other.put("upscale_sharpness", round2(RenderPulseConfigData.upscaleSharpness));
        other.put("top_live_java_bers", topLive);
        root.put("subsystems", other);

        Map<String, Object> entMap = new LinkedHashMap<>();
        entMap.put("drawn_per_frame", entDrawn);
        entMap.put("java_ms_per_frame", round2(entMs));
        entMap.put("culled_per_frame", entCulled);
        entMap.put("dense_thinned_per_frame", entDenseThinned);
        entMap.put("blob_shadows_skipped_per_frame", entShadowsSkipped);
        entMap.put("top_live_entities", topEntities);
        root.put("entity_pipeline", entMap);

        if (shader && ShadowBerCacheBridge.isLastShadowPassActive()) {
            Map<String, Object> shadowMap = new LinkedHashMap<>();
            shadowMap.put("vbo_cache_enabled", ShadowBerCacheBridge.isEnabled());
            shadowMap.put("disabled_on_error", ShadowBerCacheBridge.isShadowDisabledOnError());
            shadowMap.put("total_ms", round2(ShadowBerCacheBridge.getLastShadowTotalMs()));
            shadowMap.put("ber_java_ms", round2(ShadowBerCacheBridge.getLastShadowBerMs()));
            shadowMap.put("vbo_cached_hits", ShadowBerCacheBridge.getLastShadowCachedHits());
            shadowMap.put("vbo_draw_calls", ShadowBerCacheBridge.getLastShadowDrawCalls());
            shadowMap.put("vbo_sections_drawn", ShadowBerCacheBridge.getLastShadowSectionsDrawn());
            shadowMap.put("java_bers_drawn", ShadowBerCacheBridge.getLastShadowRenderedBers());
            shadowMap.put("entities_drawn", ShadowBerCacheBridge.getLastShadowRenderedEntities());
            root.put("shadow_pass", shadowMap);
        }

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

    private static String formatReasons(Map<String, Integer> reasons) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (Map.Entry<String, Integer> e : reasons.entrySet()) {
            if (i >= 3) break;
            if (i > 0) sb.append(", ");
            sb.append(e.getKey()).append(':').append(e.getValue());
            i++;
        }
        return sb.toString();
    }

    private static String formatTopCounts(List<BerMeshCacheManager.TypeCount> list, int limit) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(limit, list.size());
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(", ");
            BerMeshCacheManager.TypeCount tc = list.get(i);
            sb.append(shortId(tc.id())).append(" x").append(tc.count());
        }
        return sb.toString();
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
