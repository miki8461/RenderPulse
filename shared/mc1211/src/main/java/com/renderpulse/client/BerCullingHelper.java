package com.renderpulse.client;

import com.renderpulse.config.RenderPulseConfigData;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Evaluates whether a BlockEntity's dynamic renderer (BER) should be skipped
 * based on smart pipe/detail/global distance tiers, screen-space footprint,
 * frustum visibility, and universal Oculus/Iris shadow-pass culling.
 */
public final class BerCullingHelper {

    public enum Decision {
        RENDER_FULL,
        RENDER_PROXY,
        CULL
    }

    private enum Category {
        NEVER_CULL,
        PIPE,
        DETAIL,
        DEFAULT
    }

    private static final String[] PIPE_PREFIXES = {
            "mekanism:basic_universal_cable",
            "mekanism:advanced_universal_cable",
            "mekanism:elite_universal_cable",
            "mekanism:ultimate_universal_cable",
            "mekanism:basic_pressurized_tube",
            "mekanism:advanced_pressurized_tube",
            "mekanism:elite_pressurized_tube",
            "mekanism:ultimate_pressurized_tube",
            "mekanism:basic_mechanical_pipe",
            "mekanism:advanced_mechanical_pipe",
            "mekanism:elite_mechanical_pipe",
            "mekanism:ultimate_mechanical_pipe",
            "mekanism:basic_logistical_transporter",
            "mekanism:advanced_logistical_transporter",
            "mekanism:elite_logistical_transporter",
            "mekanism:ultimate_logistical_transporter",
            "mekanism:basic_thermodynamic_conductor",
            "mekanism:advanced_thermodynamic_conductor",
            "mekanism:elite_thermodynamic_conductor",
            "mekanism:ultimate_thermodynamic_conductor",
            "pipez:",
            "laserio:",
            "enderio:conduit",
            "ae2:cable_bus",
            "xnet:",
            "refinedstorage:cable",
            "integrateddynamics:cable"
    };

    private static final String[] BUILTIN_NO_MODEL_PREFIXES = {
            "minecraft:chest",
            "minecraft:trapped_chest",
            "minecraft:ender_chest",
            "minecraft:shulker_box",
            "minecraft:bed",
            "minecraft:skull",
            "minecraft:banner",
            "minecraft:bell",
            "minecraft:conduit",
            "minecraft:decorated_pot",
            "minecraft:mob_spawner",
            "lootr:",
            "ironchest:",
            "sophisticatedstorage:",
            "draconicevolution:io_crystal"
    };

    private static final IdentityHashMap<BlockEntityType<?>, Category> CATEGORY_CACHE = new IdentityHashMap<>();
    private static final IdentityHashMap<BlockEntityType<?>, Boolean> PROXY_CACHE = new IdentityHashMap<>();
    private static final IdentityHashMap<BlockEntityType<?>, Boolean> CREATE_SHADOW_CACHE = new IdentityHashMap<>();

    private static int lastConfigHash = 0;
    private static long lastHashCheckMs = 0L;
    private static volatile Frustum currentFrustum = null;

    // Frame-level cached settings & camera projection scalars (updated once per frame)
    private static boolean cachedMaster = true;
    private static boolean cachedBerEnabled = true;
    private static boolean cachedKeepNoModel = true;
    private static boolean cachedGlobalFrustum = true;
    private static boolean cachedShadowCull = true;
    private static RenderPulseConfigData.ProxyLodMode cachedProxyMode = RenderPulseConfigData.ProxyLodMode.OFF;
    private static double cachedNearDist = 24.0;
    private static double cachedNearDistSq = 24.0 * 24.0;
    private static double cachedPipeDistSq = 14.0 * 14.0;
    private static double cachedDetailDist = 32.0;
    private static double cachedDetailDistSq = 32.0 * 32.0;
    private static double cachedDefaultDist = 48.0;
    private static double cachedDefaultDistSq = 48.0 * 48.0;
    private static double cachedGlobalDist = 96.0;
    private static double cachedGlobalDistSq = 96.0 * 96.0;
    private static double cachedMinPixels = 6.0;
    private static int cachedScreenH = 1080;
    private static double cachedTanHalfFov = Math.tan(Math.toRadians(35.0));

    private BerCullingHelper() {}

    public static void setCurrentFrustum(Frustum frustum) {
        currentFrustum = frustum;
    }

    public static Frustum getCurrentFrustum() {
        return currentFrustum;
    }

    public static int getCachedScreenH() {
        return cachedScreenH;
    }

    public static double getCachedTanHalfFov() {
        return cachedTanHalfFov;
    }

    public static void onFrameStart(Minecraft mc) {
        cachedMaster = RenderPulseConfigData.masterEnabled;
        cachedBerEnabled = RenderPulseConfigData.enableBerLodCulling;
        cachedKeepNoModel = RenderPulseConfigData.keepNoModelBers;
        cachedGlobalFrustum = RenderPulseConfigData.enableGlobalBerFrustumCulling;
        cachedShadowCull = RenderPulseConfigData.enableShadowPassCulling;
        cachedProxyMode = RenderPulseConfigData.proxyLodMode;

        double near = RenderPulseConfigData.nearFullDetailDistance;
        double pipe = RenderPulseConfigData.pipeBerMaxDistance;
        double detail = RenderPulseConfigData.detailBerMaxDistance;
        double def = RenderPulseConfigData.defaultBerMaxDistance;
        double glob = RenderPulseConfigData.globalBerMaxDistance;

        cachedNearDist = near;
        cachedNearDistSq = near * near;
        cachedPipeDistSq = pipe * pipe;
        cachedDetailDist = detail;
        cachedDetailDistSq = detail * detail;
        cachedDefaultDist = def;
        cachedDefaultDistSq = def * def;
        cachedGlobalDist = glob;
        cachedGlobalDistSq = glob * glob;
        cachedMinPixels = RenderPulseConfigData.minScreenSizePixels;

        if (mc != null) {
            cachedScreenH = Math.max(1, mc.getWindow().getHeight());
            cachedTanHalfFov = Math.tan(Math.toRadians(mc.options.fov().get() * 0.5));
        }

        long now = System.currentTimeMillis();
        if (now - lastHashCheckMs >= 2000L) {
            lastHashCheckMs = now;
            syncConfigHash();
        }
    }

    public static void invalidateCache() {
        CATEGORY_CACHE.clear();
        PROXY_CACHE.clear();
        CREATE_SHADOW_CACHE.clear();
        lastHashCheckMs = 0L;
    }

    public static boolean isNonMainWorldBlockEntity(BlockEntity blockEntity) {
        if (blockEntity == null || blockEntity.isRemoved()) return true;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || blockEntity.getLevel() != mc.level) {
            return true;
        }
        BlockPos pos = blockEntity.getBlockPos();
        if (mc.level.getBlockEntity(pos) != blockEntity) {
            return true;
        }
        return ModCompatRules.isShipyardBlockCoords(pos.getX(), pos.getZ())
                || SableCompat.isBlockEntityInSubLevel(blockEntity);
    }

    public static boolean isNeverCull(BlockEntity be) {
        return getCategory(be.getType()) == Category.NEVER_CULL;
    }

    private static void syncConfigHash() {
        List<? extends String> never = RenderPulseConfigData.neverCullIds;
        List<? extends String> detail = RenderPulseConfigData.detailBerPrefixes;
        List<? extends String> proxy = RenderPulseConfigData.proxyBoxPrefixes;
        int hash = (never.hashCode() * 31 + detail.hashCode()) * 31 + proxy.hashCode();
        if (hash != lastConfigHash) {
            CATEGORY_CACHE.clear();
            PROXY_CACHE.clear();
            CREATE_SHADOW_CACHE.clear();
            lastConfigHash = hash;
        }
    }

    private static Category getCategory(BlockEntityType<?> type) {
        Category cached = CATEGORY_CACHE.get(type);
        if (cached != null) return cached;

        List<? extends String> never = RenderPulseConfigData.neverCullIds;
        List<? extends String> detail = RenderPulseConfigData.detailBerPrefixes;
        String id = RenderPulseProfiler.getTypeId(type);
        Category result = Category.DEFAULT;

        if (ModCompatRules.isBuiltinNeverCullId(id)) {
            result = Category.NEVER_CULL;
        }
        if (result == Category.DEFAULT) {
            for (String n : never) {
                if (!n.isEmpty() && id.equals(n)) {
                    result = Category.NEVER_CULL;
                    break;
                }
            }
        }
        if (result == Category.DEFAULT) {
            for (String p : PIPE_PREFIXES) {
                if (id.equals(p) || id.startsWith(p)) {
                    result = Category.PIPE;
                    break;
                }
            }
        }
        if (result == Category.DEFAULT && !ModCompatRules.isLegacyCreateDetailOverride(id)) {
            for (String prefix : detail) {
                if (!prefix.isEmpty() && (id.equals(prefix) || id.startsWith(prefix))) {
                    result = Category.DETAIL;
                    break;
                }
            }
        }
        CATEGORY_CACHE.put(type, result);
        return result;
    }

    private static boolean isCreateShadowDetail(BlockEntityType<?> type) {
        Boolean cached = CREATE_SHADOW_CACHE.get(type);
        if (cached != null) return cached;
        boolean res = ModCompatRules.isCreateShadowDetailId(RenderPulseProfiler.getTypeId(type));
        CREATE_SHADOW_CACHE.put(type, res);
        return res;
    }

    private static boolean isProxyEligible(BlockEntityType<?> type) {
        Boolean cached = PROXY_CACHE.get(type);
        if (cached != null) return cached;
        String id = RenderPulseProfiler.getTypeId(type);
        boolean res = false;
        for (String bp : BUILTIN_NO_MODEL_PREFIXES) {
            if (id.equals(bp) || id.startsWith(bp)) {
                res = true;
                break;
            }
        }
        if (!res) {
            for (String prefix : RenderPulseConfigData.proxyBoxPrefixes) {
                if (!prefix.isEmpty() && (id.equals(prefix) || id.startsWith(prefix))) {
                    res = true;
                    break;
                }
            }
        }
        PROXY_CACHE.put(type, res);
        return res;
    }

    public static <T extends BlockEntity> Decision evaluate(T blockEntity, BlockEntityRenderer<T> renderer, Camera camera) {
        return evaluateInternal(blockEntity, renderer, camera, false, null);
    }

    public static <T extends BlockEntity> Decision evaluateMainWorld(
            T blockEntity, BlockEntityRenderer<T> renderer, Camera camera, AABB[] outRenderBounds
    ) {
        return evaluateInternal(blockEntity, renderer, camera, true, outRenderBounds);
    }

    private static <T extends BlockEntity> Decision evaluateInternal(
            T blockEntity, BlockEntityRenderer<T> renderer, Camera camera,
            boolean mainWorldVerified, AABB[] outRenderBounds
    ) {
        if (outRenderBounds != null) {
            outRenderBounds[0] = null;
        }
        if (!cachedMaster || !cachedBerEnabled || (!mainWorldVerified && isNonMainWorldBlockEntity(blockEntity))) {
            return Decision.RENDER_FULL;
        }

        BlockEntityType<?> type = blockEntity.getType();
        Category category = getCategory(type);
        if (category == Category.NEVER_CULL) {
            return Decision.RENDER_FULL;
        }

        Vec3 camPos = camera.getPosition();
        BlockPos pos = blockEntity.getBlockPos();
        double dx = (pos.getX() + 0.5) - camPos.x;
        double dy = (pos.getY() + 0.5) - camPos.y;
        double dz = (pos.getZ() + 0.5) - camPos.z;
        double distSq = dx * dx + dy * dy + dz * dz;

        boolean shadowPass = OculusCompat.isRenderingShadows();
        if (shadowPass && cachedShadowCull) {
            if (category == Category.PIPE) {
                if (distSq > 36.0) return Decision.CULL; // 6m cap; outer static block hull already casts pipe shadow
            } else if (category == Category.DETAIL) {
                if (distSq > 144.0) return Decision.CULL; // 12m cap in shadow maps
            } else if (isCreateShadowDetail(type)) {
                if (distSq > 256.0) return Decision.CULL; // 16m cap for Create internal BER details in shadow maps
            } else if (isProxyEligible(type)) {
                if (distSq > 324.0) return Decision.CULL; // 18m cap for chest/crystal shadows
            } else if (!renderer.shouldRenderOffScreen(blockEntity) && distSq > 1024.0) {
                AABB b = getRenderBoundingBox(renderer, blockEntity);
                if (outRenderBounds != null) {
                    outRenderBounds[0] = b;
                }
                if (b == null || b.getSize() <= 2.5) {
                    return Decision.CULL; // 32m cap for small non-offscreen machine shadows
                }
            }
        }

        if (cachedKeepNoModel && (isProxyEligible(type)
                || (category != Category.DETAIL && category != Category.PIPE
                    && blockEntity.getBlockState().getRenderShape() != net.minecraft.world.level.block.RenderShape.MODEL))) {
            return Decision.RENDER_FULL;
        }

        // Pipes/cables already have full Embeddium outer static hulls; inner core BER only needed close-up
        if (category == Category.PIPE && distSq > cachedPipeDistSq) {
            return Decision.CULL;
        }

        if (distSq <= cachedNearDistSq) {
            return Decision.RENDER_FULL;
        }

        boolean isOffscreenRenderer = renderer.shouldRenderOffScreen(blockEntity);

        // Frustum guard for greedy "shouldRenderOffScreen" BERs (disabled during shadow pass,
        // on platforms without accurate render bounds, or when bounds are default 1x1x1 / >48m / infinite)
        if (isOffscreenRenderer && cachedGlobalFrustum && !shadowPass && hasAccurateRenderBounds()) {
            Frustum frustum = currentFrustum;
            if (frustum != null) {
                AABB raw = getRenderBoundingBox(renderer, blockEntity);
                if (outRenderBounds != null) {
                    outRenderBounds[0] = raw;
                }
                if (raw != null && !isInfiniteAabb(raw) && raw.getSize() <= 48.0 && !isDefaultUnitBox(raw, pos)) {
                    if (!frustum.isVisible(raw)) {
                        return Decision.CULL;
                    }
                }
            }
        }

        if (distSq > cachedGlobalDistSq) {
            return Decision.CULL;
        }

        boolean shouldDowngrade = false;
        double maxDistSq = isOffscreenRenderer
                ? cachedGlobalDistSq
                : (category == Category.DETAIL ? cachedDetailDistSq : cachedDefaultDistSq);

        if (distSq > maxDistSq) {
            shouldDowngrade = true;
        }

        if (!shouldDowngrade && !isOffscreenRenderer && cachedMinPixels > 0.0 && cachedTanHalfFov > 0.0) {
            double dist = Math.sqrt(distSq);
            double worldHeightAtDist = 2.0 * dist * cachedTanHalfFov;
            if (worldHeightAtDist > 0.001) {
                AABB rawBox = getRenderBoundingBox(renderer, blockEntity);
                if (outRenderBounds != null) {
                    outRenderBounds[0] = rawBox;
                }
                double approxSize = 1.0;
                if (rawBox != null && !Double.isInfinite(rawBox.minX) && !Double.isInfinite(rawBox.maxX)) {
                    approxSize = Math.max(0.4, Math.min(8.0, rawBox.getSize()));
                }
                double projectedPx = (approxSize / worldHeightAtDist) * cachedScreenH;
                if (projectedPx < cachedMinPixels) {
                    shouldDowngrade = true;
                }
            }
        }

        if (!shouldDowngrade) {
            return Decision.RENDER_FULL;
        }
        if (cachedProxyMode != RenderPulseConfigData.ProxyLodMode.OFF && isProxyEligible(type)) {
            return Decision.RENDER_PROXY;
        }
        return Decision.CULL;
    }

    /**
     * Returns a smooth scale factor [0.05 .. 1.0] in the last 5 blocks before culling
     * for no-static-model BERs when Proxy LOD is OFF, eliminating sudden pop-out.
     */
    public static <T extends BlockEntity> float getSmoothFadeScale(T blockEntity, BlockEntityRenderer<T> renderer, Camera camera) {
        return getSmoothFadeScale(blockEntity, renderer, camera, false);
    }

    public static <T extends BlockEntity> float getSmoothFadeScale(
            T blockEntity, BlockEntityRenderer<T> renderer, Camera camera, boolean mainWorldVerified
    ) {
        if (!cachedMaster || !cachedBerEnabled || cachedProxyMode != RenderPulseConfigData.ProxyLodMode.OFF) {
            return 1.0f;
        }
        if (!mainWorldVerified && isNonMainWorldBlockEntity(blockEntity)) {
            return 1.0f;
        }
        BlockEntityType<?> type = blockEntity.getType();
        if (cachedKeepNoModel || !isProxyEligible(type)) {
            return 1.0f;
        }
        Vec3 camPos = camera.getPosition();
        BlockPos pos = blockEntity.getBlockPos();
        double dx = (pos.getX() + 0.5) - camPos.x;
        double dy = (pos.getY() + 0.5) - camPos.y;
        double dz = (pos.getZ() + 0.5) - camPos.z;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);

        double maxDist = renderer.shouldRenderOffScreen(blockEntity)
                ? cachedGlobalDist
                : (getCategory(type) == Category.DETAIL ? cachedDetailDist : cachedDefaultDist);

        double fadeStart = Math.max(cachedNearDist, maxDist - 5.0);
        if (dist <= fadeStart || maxDist <= fadeStart) {
            return 1.0f;
        }
        double t = Math.max(0.0, Math.min(1.0, (maxDist - dist) / (maxDist - fadeStart)));
        return (float) (0.05 + 0.95 * t);
    }

    private static volatile boolean berBoundsChecked = false;
    private static volatile MethodHandle berRendererBoundsHandle = null;
    private static volatile MethodHandle beBoundsHandle = null;

    private static void ensureBoundsHandles() {
        if (!berBoundsChecked) {
            berBoundsChecked = true;
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            try {
                berRendererBoundsHandle = lookup.unreflect(
                        BlockEntityRenderer.class.getMethod("getRenderBoundingBox", BlockEntity.class));
            } catch (Throwable ignored) {
                berRendererBoundsHandle = null;
            }
            try {
                beBoundsHandle = lookup.unreflect(
                        BlockEntity.class.getMethod("getRenderBoundingBox"));
            } catch (Throwable ignored) {
                beBoundsHandle = null;
            }
        }
    }

    public static boolean hasAccurateRenderBounds() {
        ensureBoundsHandles();
        return berRendererBoundsHandle != null || beBoundsHandle != null;
    }

    public static boolean isInfiniteAabb(AABB aabb) {
        return aabb == null
                || !Double.isFinite(aabb.minX) || !Double.isFinite(aabb.maxX)
                || !Double.isFinite(aabb.minY) || !Double.isFinite(aabb.maxY)
                || !Double.isFinite(aabb.minZ) || !Double.isFinite(aabb.maxZ);
    }

    public static boolean isInfiniteOrOversizedAabb(AABB aabb) {
        return isInfiniteAabb(aabb)
                || aabb.getXsize() > 64.0 || aabb.getYsize() > 64.0 || aabb.getZsize() > 64.0;
    }

    @SuppressWarnings("unchecked")
    public static <T extends BlockEntity> AABB getRenderBoundingBox(BlockEntityRenderer<T> renderer, T be) {
        ensureBoundsHandles();
        MethodHandle handle = berRendererBoundsHandle;
        if (handle != null && renderer != null && be != null) {
            try {
                Object res = handle.invoke(renderer, be);
                if (res instanceof AABB aabb) {
                    return expandMultiBlockBounds(be, aabb);
                }
            } catch (Throwable ignored) {}
        }
        MethodHandle beHandle = beBoundsHandle;
        if (beHandle != null && be != null) {
            try {
                Object res = beHandle.invoke(be);
                if (res instanceof AABB aabb) {
                    return expandMultiBlockBounds(be, aabb);
                }
            } catch (Throwable ignored) {}
        }
        return be != null ? expandMultiBlockBounds(be, new AABB(be.getBlockPos())) : null;
    }

    private static AABB expandMultiBlockBounds(BlockEntity be, AABB base) {
        if (be == null || base == null || isInfiniteAabb(base)) {
            return base;
        }
        BlockState state = be.getBlockState();
        if (state != null) {
            if (state.hasProperty(ChestBlock.TYPE) && state.hasProperty(ChestBlock.FACING)
                    && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                Direction connected = ChestBlock.getConnectedDirection(state);
                if (connected != null) {
                    base = base.minmax(new AABB(be.getBlockPos().relative(connected)));
                }
            } else if (state.hasProperty(BedBlock.PART) && state.hasProperty(BedBlock.FACING)) {
                Direction connected = BedBlock.getConnectedDirection(state);
                if (connected != null) {
                    base = base.minmax(new AABB(be.getBlockPos().relative(connected)));
                }
            }
        }
        if (be instanceof ShulkerBoxBlockEntity shulker && shulker.getProgress(1.0f) > 0.001f) {
            base = base.inflate(0.5);
        }
        return base;
    }

    public static AABB getRenderBoundingBox(BlockEntity be) {
        if (be == null) return null;
        BlockEntityRenderer<BlockEntity> renderer = Minecraft.getInstance().getBlockEntityRenderDispatcher().getRenderer(be);
        return getRenderBoundingBox(renderer, be);
    }

    private static boolean isDefaultUnitBox(AABB aabb, BlockPos pos) {
        return aabb.minX == pos.getX() && aabb.minY == pos.getY() && aabb.minZ == pos.getZ()
                && aabb.maxX == pos.getX() + 1.0 && aabb.maxY == pos.getY() + 1.0 && aabb.maxZ == pos.getZ() + 1.0;
    }
}
