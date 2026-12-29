package com.renderpulse.client.bercache;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.renderpulse.platform.RenderPulsePlatform;
import com.renderpulse.client.BerCullingHelper;
import com.renderpulse.client.FrameBudgetTracker;
import com.renderpulse.client.LightColorCache;
import com.renderpulse.client.ModCompatRules;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.RenderPulseConfigData;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ConduitBlockEntity;
import net.minecraft.world.level.block.entity.EnchantingTableBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.SkullBlockEntity;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;
import net.minecraft.world.level.block.entity.TheEndPortalBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.registries.BuiltInRegistries;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Zero-distance Section-Merged BlockEntity GPU Mesh Cache.
 * Automatically identifies static/low-frequency BERs via 2-frame vertex hashing across all mods,
 * merges their geometry into per-section static GPU VBOs batched by RenderType (shader-compatible),
 * and invalidates instantly on state, light, or packet updates.
 */
public final class BerMeshCacheManager {

    public record TypeCount(String id, int count) {}

    public record DiagSnapshot(
            boolean active,
            boolean disabledOnError,
            int cachedHits,
            int drawCalls,
            int sectionsDrawn,
            int totalSections,
            int staticCount,
            int animatedCount,
            int unsupportedCount,
            int emptyCount,
            int probingCount,
            List<TypeCount> topStatic,
            List<TypeCount> topAnimated,
            List<TypeCount> topUnsupported,
            Map<String, Integer> rejectReasonCounts
    ) {}

    private enum State {
        PROBE_1,
        STATIC_CACHED,
        ANIMATED,
        BYPASS_UNSUPPORTED,
        BYPASS_EMPTY
    }

    private static final class ProbeRecord {
        State state;
        final String typeId;
        String rejectReason;
        long hash1;
        long probeFrame;
        long probeGameTime;
        BlockState stateAtProbe;
        int lightAtProbe;
        long sectionKey;
        long nextRetryFrame;
        long lastAuditFrame;

        ProbeRecord(State state, String typeId, long hash1, long probeFrame, long probeGameTime, BlockState stateAtProbe, int lightAtProbe, long sectionKey) {
            this.state = state;
            this.typeId = typeId;
            this.hash1 = hash1;
            this.probeFrame = probeFrame;
            this.probeGameTime = probeGameTime;
            this.stateAtProbe = stateAtProbe;
            this.lightAtProbe = lightAtProbe;
            this.sectionKey = sectionKey;
            this.lastAuditFrame = probeFrame;
        }
    }

    private static final int MAX_CAPTURES_PER_FRAME = 8;
    private static final int MAX_CAPTURES_HEAVY_FRAME = 4;
    private static final long MAX_CAPTURE_BUDGET_NS = 1_500_000L;
    private static final int MAX_AUDITS_PER_FRAME = 2;
    private static final int MAX_REBUILDS_PER_FRAME = 6;
    private static final int MAX_REBUILDS_HEAVY_FRAME = 2;
    private static final long MAX_REBUILD_BUDGET_NS = 2_000_000L;
    private static final long ANIMATED_RETRY_INTERVAL = 1200L;
    private static final long AUDIT_INTERVAL_FRAMES = 120L;

    private static final BerCaptureSource CAPTURE_SOURCE = new BerCaptureSource();

    private static final Long2ObjectLinkedOpenHashMap<ProbeRecord> PROBES = new Long2ObjectLinkedOpenHashMap<>();
    private static int evictionsThisFrame;
    private static final Long2ObjectOpenHashMap<CachedBerSection> SECTIONS = new Long2ObjectOpenHashMap<>();
    private static final Long2ObjectOpenHashMap<CachedBerSection> FRAME_ACTIVE_BY_KEY = new Long2ObjectOpenHashMap<>();
    private static final java.util.IdentityHashMap<net.minecraft.world.level.block.entity.BlockEntityType<?>, Boolean> DYNAMIC_ECOSYSTEM_CACHE = new java.util.IdentityHashMap<>();
    private static final List<CachedBerSection> FRAME_ACTIVE_SECTIONS = new ArrayList<>();
    private static final List<CachedBerSection> TEMP_ACTIVE_SECTIONS = new ArrayList<>(64);
    private static final BerBuckets<RenderType, CachedBerSection> DRAW_BUCKETS = new BerBuckets<>();
    private static final PoseStack CAPTURE_POSE = new PoseStack();

    private static long currentFrame = 0L;
    private static int capturesThisFrame = 0;
    private static long captureNsThisFrame = 0L;
    private static int auditsThisFrame = 0;
    private static boolean capturing = false;
    private static boolean lastShaderActive = false;
    private static String lastShaderPackName = "";
    private static Object lastShaderPackToken = null;
    private static ClientLevel lastLevel = null;
    private static boolean disabledOnError = false;
    private static int captureWarnLogsLeft = 5;

    private static int frameCachedHits = 0;
    private static int frameOpaqueDraws = 0;
    private static int frameTransDraws = 0;
    private static volatile int lastCachedHits = 0;
    private static volatile int lastDrawCalls = 0;
    private static volatile int lastSectionsDrawn = 0;
    private static volatile int lastStaticTrackedCount = 0;
    private static volatile int lastAnimatedCount = 0;

    private BerMeshCacheManager() {}

    public static int getLastCachedHits() { return lastCachedHits; }
    public static int getLastDrawCalls() { return lastDrawCalls; }
    public static int getLastSectionsDrawn() { return lastSectionsDrawn; }
    public static int getLastStaticTrackedCount() { return lastStaticTrackedCount; }
    public static int getLastAnimatedCount() { return lastAnimatedCount; }
    public static boolean isDisabledOnError() { return disabledOnError; }

    public static DiagSnapshot collectDiagnostics() {
        int staticCount = 0, animCount = 0, unsupCount = 0, emptyCount = 0, probeCount = 0;
        Map<String, Integer> staticById = new HashMap<>();
        Map<String, Integer> animById = new HashMap<>();
        Map<String, Integer> unsupById = new HashMap<>();
        Map<String, Integer> reasonCounts = new HashMap<>();

        for (ProbeRecord r : PROBES.values()) {
            switch (r.state) {
                case STATIC_CACHED -> {
                    staticCount++;
                    staticById.merge(r.typeId, 1, Integer::sum);
                }
                case ANIMATED -> {
                    animCount++;
                    animById.merge(r.typeId, 1, Integer::sum);
                }
                case BYPASS_UNSUPPORTED -> {
                    unsupCount++;
                    unsupById.merge(r.typeId, 1, Integer::sum);
                    reasonCounts.merge(r.rejectReason != null ? r.rejectReason : "unknown", 1, Integer::sum);
                }
                case BYPASS_EMPTY -> emptyCount++;
                case PROBE_1 -> probeCount++;
            }
        }
        return new DiagSnapshot(
                isActive(), disabledOnError,
                lastCachedHits, lastDrawCalls, lastSectionsDrawn, SECTIONS.size(),
                staticCount, animCount, unsupCount, emptyCount, probeCount,
                topFive(staticById), topFive(animById), topFive(unsupById),
                Map.copyOf(reasonCounts)
        );
    }

    private static List<TypeCount> topFive(Map<String, Integer> map) {
        if (map.isEmpty()) return List.of();
        List<TypeCount> list = new ArrayList<>(map.size());
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            list.add(new TypeCount(e.getKey(), e.getValue()));
        }
        list.sort(Comparator.comparingInt(TypeCount::count).reversed());
        return list.size() > 5 ? List.copyOf(list.subList(0, 5)) : List.copyOf(list);
    }

    public static boolean isActive() {
        return !disabledOnError
                && RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.enableBerMeshCache
                && !RenderPulsePlatform.isVulkanModPresent()
                && !com.renderpulse.client.RenderPassContext.isNestedOrPortalPass();
    }

    public static void onFrameStart() {
        ShadowBerCacheBridge.resetShadowPassActive();
        ClientLevel curLevel = Minecraft.getInstance().level;
        boolean shaderNow = OculusCompat.isShaderPackInUse();
        String curPack = shaderNow ? OculusCompat.getCurrentShaderPackName() : "";
        Object curPackToken = shaderNow ? OculusCompat.getCurrentPackToken() : null;
        if (shaderNow != lastShaderActive || !OculusCompat.samePackIdentity(curPackToken, lastShaderPackToken, curPack, lastShaderPackName)
                || !curPack.equals(lastShaderPackName) || curLevel != lastLevel) {
            lastShaderActive = shaderNow;
            lastShaderPackName = curPack;
            lastShaderPackToken = curPackToken;
            invalidateAll();
            lastLevel = curLevel; // invalidateAll also drops the previous level reference.
            ShadowBerCacheBridge.resetErrorFlag();
        }
        if (!shaderNow && ShadowBerCacheBridge.isLastShadowPassActive()) {
            ShadowBerCacheBridge.clearTelemetryWhenNoShaders();
        }
        currentFrame++;
        BerCaptureSource.resetFrameTypes();
        evictionsThisFrame = 0;
        capturesThisFrame = 0;
        captureNsThisFrame = 0L;
        auditsThisFrame = 0;
        frameCachedHits = 0;
        frameOpaqueDraws = 0;
        frameTransDraws = 0;
        FRAME_ACTIVE_SECTIONS.clear();
        FRAME_ACTIVE_BY_KEY.clear();
    }

    public static <T extends BlockEntity> boolean tryHandleCached(
            T be, BlockEntityRenderer<T> renderer, float partialTick
    ) {
        return tryHandleCached(be, renderer, partialTick, false);
    }

    public static <T extends BlockEntity> boolean tryHandleCached(
            T be, BlockEntityRenderer<T> renderer, float partialTick, boolean mainWorldVerified
    ) {
        if (capturing || !isActive() || (!mainWorldVerified && BerCullingHelper.isNonMainWorldBlockEntity(be))) {
            return false;
        }
        if (isDynamicEcosystemBer(be, renderer)) {
            return false;
        }
        if (OculusCompat.isRenderingShadows()) {
            return ShadowBerCacheBridge.tryHandleShadowCached(be, partialTick);
        }

        BlockPos pos = be.getBlockPos();
        long posLong = pos.asLong();

        if (isDynamicNow(be, partialTick)) {
            ProbeRecord existing = PROBES.get(posLong);
            if (existing != null && existing.state == State.STATIC_CACHED) {
                invalidatePos(posLong);
            }
            return false;
        }

        Level lvl = be.getLevel();
        if (lvl == null || (!mainWorldVerified && lvl.getBlockEntity(pos) != be)) {
            return false;
        }
        BlockState curState = be.getBlockState();
        ProbeRecord rec = PROBES.get(posLong);
        // Permanent bypass entries never reach capture/promotion and do not
        // need a light query on every render call.
        if (rec != null && rec.state == State.BYPASS_UNSUPPORTED) {
            return false;
        }
        if (rec != null && rec.state == State.BYPASS_EMPTY) {
            if (rec.stateAtProbe == curState) {
                return false;
            }
            PROBES.remove(posLong);
            rec = null;
        }
        int curLight = lvl != null ? LevelRenderer.getLightColor(lvl, pos) : 15728880;

        if (rec != null) {
            switch (rec.state) {
                case STATIC_CACHED -> {
                    if (rec.stateAtProbe != curState || rec.lightAtProbe != curLight) {
                        invalidatePos(posLong);
                        return false;
                    }
                    CachedBerSection sec = SECTIONS.get(rec.sectionKey);
                    if (sec == null) {
                        PROBES.remove(posLong);
                        return false;
                    }
                    if ((currentFrame - rec.lastAuditFrame) >= AUDIT_INTERVAL_FRAMES
                            && auditsThisFrame < MAX_AUDITS_PER_FRAME
                            && !FrameBudgetTracker.hadClientTickThisFrame()
                            && !FrameBudgetTracker.isHeavyFrame()) {
                        auditsThisFrame++;
                        BerCaptureSource.CaptureResult audit = captureBlockEntity(be, renderer, partialTick);
                        if (audit == null || audit.unsupported() || audit.slices().isEmpty() || audit.contentHash() != rec.hash1) {
                            evictFromSection(posLong, rec.sectionKey);
                            boolean unsup = audit == null || audit.unsupported();
                            rec.state = unsup ? State.BYPASS_UNSUPPORTED : State.ANIMATED;
                            rec.rejectReason = unsup ? (audit != null ? audit.rejectReason() : "audit_null") : null;
                            rec.nextRetryFrame = currentFrame + ANIMATED_RETRY_INTERVAL;
                            return false;
                        }
                        rec.lastAuditFrame = currentFrame;
                    }
                    if (!sec.isCompiled(posLong)) {
                        sec.lastActiveFrame = currentFrame;
                        FRAME_ACTIVE_BY_KEY.put(rec.sectionKey, sec);
                        return false;
                    }
                    sec.lastActiveFrame = currentFrame;
                    FRAME_ACTIVE_BY_KEY.put(rec.sectionKey, sec);
                    frameCachedHits++;
                    return true;
                }
                case BYPASS_UNSUPPORTED -> {
                    return false;
                }
                case BYPASS_EMPTY -> {
                    if (rec.stateAtProbe == curState) {
                        return false;
                    }
                    PROBES.remove(posLong);
                    rec = null;
                }
                case ANIMATED -> {
                    if (currentFrame < rec.nextRetryFrame) {
                        return false;
                    }
                    PROBES.remove(posLong);
                    rec = null;
                }
                case PROBE_1 -> {
                    if (currentFrame < rec.nextRetryFrame) return false;
                    if ((currentFrame - rec.probeFrame) < 2L || (lvl.getGameTime() - rec.probeGameTime) < 2L) {
                        return false;
                    }
                }
            }
        }

        int capLimit = FrameBudgetTracker.isHeavyFrame() ? MAX_CAPTURES_HEAVY_FRAME : MAX_CAPTURES_PER_FRAME;
        if (capturesThisFrame >= capLimit || captureNsThisFrame >= MAX_CAPTURE_BUDGET_NS) {
            return false;
        }
        capturesThisFrame++;
        long capT0 = System.nanoTime();

        String typeId = RenderPulseProfiler.getTypeId(be.getType());
        BerCaptureSource.CaptureResult result = captureBlockEntity(be, renderer, partialTick);
        captureNsThisFrame += (System.nanoTime() - capT0);
        if (PROBES.get(posLong) != rec || (rec == null && !reserveProbe())) return false;
        long curGameTime = lvl.getGameTime();
        if (result == null || result.unsupported()) {
            ProbeRecord b = new ProbeRecord(State.BYPASS_UNSUPPORTED, typeId, 0L, currentFrame, curGameTime, curState, curLight, 0L);
            b.rejectReason = (result != null && result.rejectReason() != null) ? result.rejectReason() : "null_result";
            PROBES.put(posLong, b);
            return false;
        }
        if (result.slices().isEmpty()) {
            ProbeRecord b = new ProbeRecord(State.BYPASS_EMPTY, typeId, 0L, currentFrame, curGameTime, curState, curLight, 0L);
            PROBES.put(posLong, b);
            return false;
        }

        if (rec == null) {
            long secKey = SectionPos.asLong(pos);
            PROBES.put(posLong, new ProbeRecord(State.PROBE_1, typeId, result.contentHash(), currentFrame, curGameTime, curState, curLight, secKey));
            return false;
        }

        // Second probe matches first probe cleanly -> promote to section GPU VBO cache
        if (result.contentHash() == rec.hash1 && curState == rec.stateAtProbe && curLight == rec.lightAtProbe) {
            long secKey = SectionPos.asLong(pos);
            CachedBerSection sec = SECTIONS.get(secKey);
            AABB bounds = getSafeWorldBounds(be, pos);
            CachedBerSection.BerEntry entry = new CachedBerSection.BerEntry(
                    posLong, pos, curState, curLight, result.contentHash(), result.slices(), bounds, be, currentFrame
            );
            if (!reserveSection(sec, entry.vertexBytes)) {
                // Keep this a pending probe, not an animated BER; vanilla draws during backoff.
                rec.nextRetryFrame = currentFrame + BerCacheBudget.RETRY_FRAMES;
                return false;
            }
            if (sec == null) {
                sec = new CachedBerSection(secKey);
                SECTIONS.put(secKey, sec);
            }
            sec.putOrUpdate(entry, currentFrame);
            sec.lastActiveFrame = currentFrame;

            rec.state = State.STATIC_CACHED;
            rec.sectionKey = secKey;
            rec.lastAuditFrame = currentFrame;
            return false; // Vanilla renders this promotion frame; GPU VBO takes over next frame
        }

        rec.state = State.ANIMATED;
        rec.nextRetryFrame = currentFrame + ANIMATED_RETRY_INTERVAL;
        return false;
    }

    private static boolean reserveProbe() {
        if (PROBES.size() < BerCacheBudget.MAX_PROBES) return true;
        // Batch the oldest standalone probes. Static probes must stay paired with their entries.
        var it = PROBES.values().iterator();
        while (it.hasNext() && PROBES.size() > BerCacheBudget.MAX_PROBES - BerCacheBudget.PROBE_TRIM_BATCH) {
            if (it.next().state != State.STATIC_CACHED) it.remove();
        }
        return PROBES.size() < BerCacheBudget.MAX_PROBES;
    }

    private static boolean reserveSection(CachedBerSection target, long bytes) {
        if (bytes > BerCacheBudget.MAX_VERTEX_BYTES) return false;
        while ((target == null && SECTIONS.size() >= BerCacheBudget.MAX_SECTIONS)
                || !CachedBerSection.BUDGET.fits(bytes)) {
            if (evictionsThisFrame >= BerCacheBudget.MAX_EVICTIONS_PER_FRAME) return false;
            CachedBerSection oldest = null;
            for (CachedBerSection sec : SECTIONS.values()) {
                // Also protect last frame's working set until this frame's traversal catches up.
                if (sec == target || sec.lastActiveFrame >= currentFrame - 1
                        || FRAME_ACTIVE_BY_KEY.containsKey(sec.sectionKey)) continue;
                if (oldest == null || sec.lastActiveFrame < oldest.lastActiveFrame) oldest = sec;
            }
            if (oldest == null) return false;
            evictionsThisFrame++;
            SECTIONS.remove(oldest.sectionKey);
            var positions = oldest.entryPositions();
            while (positions.hasNext()) PROBES.remove(positions.nextLong());
            oldest.destroy();
        }
        return true;
    }

    static CachedBerSection lookupStaticSectionForShadow(BlockEntity be, float partialTick) {
        if (be == null || be.isRemoved() || isDynamicNow(be, partialTick)) {
            return null;
        }
        long posLong = be.getBlockPos().asLong();
        ProbeRecord rec = PROBES.get(posLong);
        if (rec == null || rec.state != State.STATIC_CACHED) {
            return null;
        }
        if (rec.stateAtProbe != be.getBlockState()) {
            invalidatePos(posLong);
            return null;
        }
        CachedBerSection sec = SECTIONS.get(rec.sectionKey);
        if (sec == null || sec.getCompiledVbos().isEmpty() || !sec.isCompiled(posLong)) {
            return null;
        }
        sec.lastActiveFrame = currentFrame;
        return sec;
    }

    private static <T extends BlockEntity> BerCaptureSource.CaptureResult captureBlockEntity(
            T be, BlockEntityRenderer<T> renderer, float partialTick
    ) {
        capturing = true;
        try (BerGlState state = saveGlState(false)) {
            CAPTURE_POSE.pushPose();
            if (!state.discard) {
                org.lwjgl.opengl.GL11.glEnable(org.lwjgl.opengl.GL30.GL_RASTERIZER_DISCARD);
            }
            BlockPos pos = be.getBlockPos();
            CAPTURE_POSE.setIdentity();
            CAPTURE_POSE.translate(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
            Level lvl = be.getLevel();
            int packedLight = lvl != null ? LevelRenderer.getLightColor(lvl, pos) : 15728880;
            CAPTURE_SOURCE.beginCapture();
            renderer.render(be, partialTick, CAPTURE_POSE, CAPTURE_SOURCE, packedLight, OverlayTexture.NO_OVERLAY);
            boolean touchedGl = state.touchedGl();
            BerCaptureSource.CaptureResult captured = CAPTURE_SOURCE.endCapture();
            if (touchedGl) {
                return new BerCaptureSource.CaptureResult(List.of(), 0L, true, "direct_gl");
            }
            return captured;
        } catch (Throwable t) {
            if (captureWarnLogsLeft > 0) {
                captureWarnLogsLeft--;
                RenderPulsePlatform.LOGGER.warn("BER capture fallback for {}: {}",
                        RenderPulseProfiler.getTypeId(be.getType()), t.toString());
            }
            return new BerCaptureSource.CaptureResult(List.of(), 0L, true, "ex:" + t.getClass().getSimpleName());
        } finally {
            try {
                while (!CAPTURE_POSE.clear()) CAPTURE_POSE.popPose();
            } finally {
                capturing = false;
            }
        }
    }

    static BerGlState saveGlState(boolean shadow) {
        return new BerGlState(shadow, GlStateManager._getActiveTexture()) {
            final ShaderInstance shader = RenderSystem.getShader();
            final int[] slots = new int[ENGINE_UNITS];

            {
                for (int i = 0; i < slots.length; i++) slots[i] = RenderSystem.getShaderTexture(i);
                // Do not let a cached no-op bind into a shader pack's high unit.
                GlStateManager._activeTexture(engineUnit);
                org.lwjgl.opengl.GL13.glActiveTexture(engineUnit);
            }

            @Override void restoreEngineState(boolean programChanged, boolean bindingsChanged) {
                try {
                    ShaderInstance current = RenderSystem.getShader();
                    if (programChanged && current != null) current.clear();
                } finally {
                    if (shadow || bindingsChanged) BufferUploader.reset();
                    if (RenderSystem.getShader() != shader) RenderSystem.setShader(() -> shader);
                    RenderSystem.viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
                    RenderSystem.depthFunc(depthFunc);
                    RenderSystem.depthMask(depthMask);
                    if (depth) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
                    if (cull) RenderSystem.enableCull(); else RenderSystem.disableCull();
                }
            }

            @Override void restoreEngineTextures() {
                try {
                    for (int i = 0; i < slots.length; i++) {
                        RenderSystem.setShaderTexture(i, slots[i]);
                        GlStateManager._activeTexture(unit(i));
                        GlStateManager._bindTexture(textures[i]);
                    }
                } finally {
                    GlStateManager._activeTexture(engineUnit);
                }
            }

            @Override void restoreEngineBlend(boolean factors, boolean enabled, boolean writes) {
                if (factors) RenderSystem.blendFuncSeparate(srcRgb, dstRgb, srcA, dstA);
                if (enabled) {
                    if (blend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
                }
                if (writes) RenderSystem.colorMask(mask[0] != 0, mask[1] != 0, mask[2] != 0, mask[3] != 0);
            }
        };
    }

    private static int validationCursor = 0;

    public static void onRenderLevelStageOpaque(Camera camera, Matrix4f baseView, Matrix4f projectionMatrix) {
        FRAME_ACTIVE_SECTIONS.clear();
        frameOpaqueDraws = 0;
        frameTransDraws = 0;
        if (!isActive() || OculusCompat.isRenderingShadows() || SECTIONS.isEmpty()) {
            lastCachedHits = 0;
            lastDrawCalls = 0;
            lastSectionsDrawn = 0;
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        List<CachedBerSection> activeSections = TEMP_ACTIVE_SECTIONS;
        activeSections.clear();
        int validationsLeft = ((currentFrame % 15L == 0L)
                && !FrameBudgetTracker.hadClientTickThisFrame()
                && !FrameBudgetTracker.isHeavyFrame()) ? 8 : 0;

        int totalSections = SECTIONS.size();
        int startIdx = (validationsLeft > 0 && totalSections > 0) ? (validationCursor % totalSections) : 0;
        int endIdx = startIdx + validationsLeft;
        int idx = 0;
        LongArrayList emptySectionKeys = null;
        if (validationsLeft > 0) {
            for (it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry<CachedBerSection> entry : SECTIONS.long2ObjectEntrySet()) {
                CachedBerSection sec = entry.getValue();
                boolean inWindow = (idx >= startIdx && idx < endIdx)
                        || (endIdx > totalSections && idx < (endIdx - totalSections));
                if (inWindow && !sec.isEmpty()) {
                    validationsLeft--;
                    LongArrayList evicted = sec.validateEntries(level);
                    if (evicted != null) {
                        for (int i = 0; i < evicted.size(); i++) {
                            PROBES.remove(evicted.getLong(i));
                        }
                    }
                }
                idx++;
                if (sec.isEmpty()) {
                    if (emptySectionKeys == null) {
                        emptySectionKeys = new LongArrayList(4);
                    }
                    emptySectionKeys.add(entry.getLongKey());
                }
            }
        }
        if (totalSections > 0 && ((currentFrame % 15L == 0L)
                && !FrameBudgetTracker.hadClientTickThisFrame()
                && !FrameBudgetTracker.isHeavyFrame())) {
            validationCursor = (startIdx + 8) % Math.max(1, totalSections);
        }
        if (emptySectionKeys == null && !FRAME_ACTIVE_BY_KEY.isEmpty()) {
            for (CachedBerSection sec : FRAME_ACTIVE_BY_KEY.values()) {
                if (sec.isEmpty()) {
                    if (emptySectionKeys == null) emptySectionKeys = new LongArrayList(2);
                    emptySectionKeys.add(sec.sectionKey);
                }
            }
        }
        if (emptySectionKeys != null) {
            for (int i = 0; i < emptySectionKeys.size(); i++) {
                CachedBerSection dead = SECTIONS.remove(emptySectionKeys.getLong(i));
                if (dead != null) {
                    dead.destroy();
                }
            }
        }

        for (CachedBerSection sec : FRAME_ACTIVE_BY_KEY.values()) {
            if (!sec.isEmpty() && SECTIONS.get(sec.sectionKey) == sec) {
                activeSections.add(sec);
            }
        }

        if (activeSections.isEmpty()) {
            publishTelemetry(0, 0);
            return;
        }

        int rebuildsLeft = FrameBudgetTracker.isHeavyFrame() ? MAX_REBUILDS_HEAVY_FRAME : MAX_REBUILDS_PER_FRAME;
        long rebuildStartNs = System.nanoTime();
        boolean formatMismatch = false;
        try {
            for (int i = 0; i < activeSections.size(); i++) {
                CachedBerSection sec = activeSections.get(i);
                if (!sec.isReadyForRebuild(currentFrame)) {
                    continue;
                }
                boolean urgentRemoval = sec.hasRemovalDirty();
                if (!urgentRemoval && (rebuildsLeft <= 0 || (System.nanoTime() - rebuildStartNs) >= MAX_REBUILD_BUDGET_NS)) {
                    continue;
                }
                rebuildsLeft--;
                CachedBerSection.RebuildStatus status = sec.rebuildIfDirty();
                if (status == CachedBerSection.RebuildStatus.FORMAT_MISMATCH) {
                    formatMismatch = true;
                    break;
                }
            }
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("BER GPU Mesh Cache rebuild failed; disabling cache.", t);
            disabledOnError = true;
            invalidateAll();
            publishTelemetry(0, 0);
            return;
        }

        if (formatMismatch) {
            invalidateAll();
            publishTelemetry(0, 0);
            return;
        }

        Frustum frustum = BerCullingHelper.getCurrentFrustum();
        for (int i = 0; i < activeSections.size(); i++) {
            CachedBerSection sec = activeSections.get(i);
            if (sec.getCompiledVbos().isEmpty()) {
                continue;
            }
            if (frustum != null && !frustum.isVisible(sec.getCullBounds())) {
                continue;
            }
            FRAME_ACTIVE_SECTIONS.add(sec);
        }

        if (FRAME_ACTIVE_SECTIONS.isEmpty()) {
            publishTelemetry(0, 0);
            return;
        }

        frameOpaqueDraws = drawPass(camera, baseView, projectionMatrix, false);
    }

    public static void onRenderLevelStageTranslucent(Camera camera, Matrix4f baseView, Matrix4f projectionMatrix) {
        if (!isActive() || OculusCompat.isRenderingShadows() || FRAME_ACTIVE_SECTIONS.isEmpty()) {
            publishTelemetry(frameOpaqueDraws, FRAME_ACTIVE_SECTIONS.size());
            FRAME_ACTIVE_SECTIONS.clear();
            return;
        }

        frameTransDraws = drawPass(camera, baseView, projectionMatrix, true);
        publishTelemetry(frameOpaqueDraws + frameTransDraws, FRAME_ACTIVE_SECTIONS.size());
        FRAME_ACTIVE_SECTIONS.clear();
        FRAME_ACTIVE_BY_KEY.clear();
    }

    private static int drawPass(Camera cam, Matrix4f baseView, Matrix4f projMat, boolean transparentPass) {
        try (var scratch = DRAW_BUCKETS.acquire()) {
            return drawBuckets(cam, baseView, projMat, transparentPass, scratch);
        }
    }

    private static int drawBuckets(Camera cam, Matrix4f baseView, Matrix4f projMat, boolean transparentPass,
                                   BerBuckets<RenderType, CachedBerSection> scratch) {
        Map<RenderType, List<CachedBerSection>> buckets = scratch.groups();
        for (int i = 0; i < FRAME_ACTIVE_SECTIONS.size(); i++) {
            CachedBerSection sec = FRAME_ACTIVE_SECTIONS.get(i);
            for (RenderType rt : sec.getCompiledVbos().keySet()) {
                if (BerCaptureSource.isTransparentRenderType(rt) == transparentPass) {
                    scratch.add(rt, sec);
                }
            }
        }
        if (buckets.isEmpty()) {
            return 0;
        }

        Vec3 camPos = cam.getPosition();
        Matrix4f mv = new Matrix4f();
        int drawCalls = 0;
        int prevDrawFbo = GlStateManager._getInteger(org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GlStateManager._getInteger(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER_BINDING);

        try {
            BufferUploader.reset();
            RenderTarget wt = WorldUpscaler.getActiveWorldTarget();
            if (wt != null && WorldUpscaler.isMainWorldDrawActive()) {
                GlStateManager._viewport(0, 0, wt.viewWidth, wt.viewHeight);
            }
            for (Map.Entry<RenderType, List<CachedBerSection>> e : buckets.entrySet()) {
                RenderType rt = e.getKey();
                List<CachedBerSection> list = e.getValue();
                try {
                    rt.setupRenderState();
                    ShaderInstance shader = RenderSystem.getShader();
                    if (shader != null) {
                        for (int i = 0; i < list.size(); i++) {
                            CachedBerSection sec = list.get(i);
                            VertexBuffer vbo = sec.getCompiledVbos().get(rt);
                            if (vbo == null || vbo.isInvalid()) {
                                continue;
                            }
                            mv.set(baseView).translate(
                                    (float) (sec.originX - camPos.x),
                                    (float) (sec.originY - camPos.y),
                                    (float) (sec.originZ - camPos.z)
                            );
                            vbo.bind();
                            try {
                                vbo.drawWithShader(mv, projMat, shader);
                            } finally {
                                VertexBuffer.unbind();
                            }
                            drawCalls++;
                        }
                    }
                } finally {
                    rt.clearRenderState();
                }
            }
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("BER GPU Mesh Cache draw failed; disabling cache.", t);
            disabledOnError = true;
            invalidateAll();
        } finally {
            int curDraw = GlStateManager._getInteger(org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            int curRead = GlStateManager._getInteger(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER_BINDING);
            if (curDraw != prevDrawFbo || curRead != prevReadFbo) {
                if (prevDrawFbo == prevReadFbo) {
                    GlStateManager._glBindFramebuffer(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, prevDrawFbo);
                } else {
                    GlStateManager._glBindFramebuffer(org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                    GlStateManager._glBindFramebuffer(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                }
            }
            BufferUploader.reset();
        }
        return drawCalls;
    }

    private static void publishTelemetry(int drawCalls, int sectionsDrawn) {
        lastCachedHits = frameCachedHits;
        lastDrawCalls = drawCalls;
        lastSectionsDrawn = sectionsDrawn;
        if ((currentFrame & 31L) == 0L) {
            int staticCount = 0;
            int animCount = 0;
            for (ProbeRecord r : PROBES.values()) {
                if (r.state == State.STATIC_CACHED) staticCount++;
                else if (r.state == State.ANIMATED) animCount++;
            }
            lastStaticTrackedCount = staticCount;
            lastAnimatedCount = animCount;
        }
    }

    public static void invalidatePos(BlockPos pos) {
        if (pos != null) {
            invalidatePos(pos.asLong());
        }
    }

    public static void invalidatePosAndNeighbors(BlockPos pos) {
        if (pos == null || PROBES.isEmpty()) {
            return;
        }
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        invalidatePos(BlockPos.asLong(x, y, z));
        invalidatePos(BlockPos.asLong(x + 1, y, z));
        invalidatePos(BlockPos.asLong(x - 1, y, z));
        invalidatePos(BlockPos.asLong(x, y + 1, z));
        invalidatePos(BlockPos.asLong(x, y - 1, z));
        invalidatePos(BlockPos.asLong(x, y, z + 1));
        invalidatePos(BlockPos.asLong(x, y, z - 1));
    }

    public static void invalidatePos(long posLong) {
        ProbeRecord removed = PROBES.remove(posLong);
        if (removed != null && removed.state == State.STATIC_CACHED) {
            evictFromSection(posLong, removed.sectionKey);
        }
    }

    public static void invalidateChunk(int chunkX, int chunkZ) {
        if (SECTIONS.isEmpty() && PROBES.isEmpty()) {
            return;
        }
        LongArrayList deadSections = new LongArrayList(8);
        for (CachedBerSection sec : SECTIONS.values()) {
            if (sec.chunkX == chunkX && sec.chunkZ == chunkZ) {
                deadSections.add(sec.sectionKey);
                sec.destroy();
            }
        }
        for (int i = 0; i < deadSections.size(); i++) {
            SECTIONS.remove(deadSections.getLong(i));
        }
        LongArrayList deadProbes = new LongArrayList(32);
        for (Long2ObjectOpenHashMap.Entry<ProbeRecord> e : PROBES.long2ObjectEntrySet()) {
            long p = e.getLongKey();
            if ((BlockPos.getX(p) >> 4) == chunkX && (BlockPos.getZ(p) >> 4) == chunkZ) {
                deadProbes.add(p);
            }
        }
        for (int i = 0; i < deadProbes.size(); i++) {
            PROBES.remove(deadProbes.getLong(i));
        }
    }

    public static void invalidateAll() {
        for (CachedBerSection sec : SECTIONS.values()) {
            sec.destroy();
        }
        SECTIONS.clear();
        PROBES.clear();
        FRAME_ACTIVE_SECTIONS.clear();
        FRAME_ACTIVE_BY_KEY.clear();
        TEMP_ACTIVE_SECTIONS.clear();
        DYNAMIC_ECOSYSTEM_CACHE.clear();
        lastLevel = null;
        CAPTURE_SOURCE.destroyAll();
        lastCachedHits = 0;
        lastDrawCalls = 0;
        lastSectionsDrawn = 0;
        lastStaticTrackedCount = 0;
        lastAnimatedCount = 0;
        ShadowBerCacheBridge.resetOnInvalidate();
    }

    public static void onLoggingOut() {
        RenderSystem.recordRenderCall(BerMeshCacheManager::invalidateAll);
    }

    public static void onResourceReload() {
        RenderSystem.recordRenderCall(BerMeshCacheManager::invalidateAll);
    }

    private static void evictFromSection(long posLong, long sectionKey) {
        CachedBerSection sec = SECTIONS.get(sectionKey);
        if (sec != null) {
            sec.remove(posLong);
            if (sec.isEmpty()) {
                sec.destroy();
                SECTIONS.remove(sectionKey);
            }
        }
    }

    private static boolean isDynamicEcosystemBer(BlockEntity be, BlockEntityRenderer<?> renderer) {
        net.minecraft.world.level.block.entity.BlockEntityType<?> type = be.getType();
        Boolean cached = DYNAMIC_ECOSYSTEM_CACHE.get(type);
        if (cached != null) return cached;
        String id = RenderPulseProfiler.getTypeId(type);
        boolean res = ModCompatRules.isDynamicEcosystemBer(id, renderer != null ? renderer.getClass() : null);
        DYNAMIC_ECOSYSTEM_CACHE.put(type, res);
        return res;
    }

    private static boolean isDynamicNow(BlockEntity be, float partialTick) {
        if (BerCullingHelper.isNeverCull(be)) return true;
        if (be instanceof BeaconBlockEntity
                || be instanceof EnchantingTableBlockEntity
                || be instanceof SpawnerBlockEntity
                || be instanceof TheEndPortalBlockEntity
                || be instanceof ConduitBlockEntity
                || be instanceof net.minecraft.world.level.block.entity.BannerBlockEntity
                || be instanceof net.minecraft.world.level.block.entity.BrushableBlockEntity
                || be instanceof net.minecraft.world.level.block.entity.TrialSpawnerBlockEntity
                || be instanceof net.minecraft.world.level.block.entity.vault.VaultBlockEntity
                || be instanceof net.minecraft.world.level.block.piston.PistonMovingBlockEntity) {
            return true;
        }
        if (be instanceof net.minecraft.world.level.block.entity.DecoratedPotBlockEntity pot
                && pot.lastWobbleStyle != null && pot.getLevel() != null
                && (pot.getLevel().getGameTime() - pot.wobbleStartedAtTick) < 12L) {
            return true;
        }
        if (be instanceof net.minecraft.world.level.block.entity.LidBlockEntity lid && lid.getOpenNess(partialTick) > 0.001f) return true;
        if (be instanceof ShulkerBoxBlockEntity shulker && shulker.getProgress(partialTick) > 0.001f) return true;
        if (be instanceof BellBlockEntity bell && bell.shaking) return true;
        if (be instanceof SkullBlockEntity skull) {
            if (skull.getAnimation(partialTick) > 0.001f) return true;
            String blockId = String.valueOf(BuiltInRegistries.BLOCK.getKey(be.getBlockState().getBlock()));
            if (blockId.contains("dragon") || blockId.contains("piglin")) return true;
        }
        return false;
    }

    private static AABB getSafeWorldBounds(BlockEntity be, BlockPos pos) {
        AABB raw = BerCullingHelper.getRenderBoundingBox(be);
        if (raw == null
                || Double.isInfinite(raw.minX) || Double.isInfinite(raw.maxX)
                || Double.isInfinite(raw.minY) || Double.isInfinite(raw.maxY)
                || Double.isInfinite(raw.minZ) || Double.isInfinite(raw.maxZ)
                || raw.getXsize() > 32.0 || raw.getYsize() > 32.0 || raw.getZsize() > 32.0) {
            return new AABB(pos).inflate(1.5);
        }
        return raw;
    }
}
