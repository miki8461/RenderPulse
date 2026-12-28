package com.renderpulse.client;

import com.renderpulse.config.RenderPulseConfigData;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * Zero-distance 3D spatial cell deduplicator for overlapping item drops, XP orbs,
 * and crammed farm mobs, plus distant/tiny vanilla blob-shadow culling.
 * Zero server/TPS/pickup impact.
 */
public final class DenseEntityOptimizer {

    private static final Long2IntOpenHashMap DROP_CELL_COUNTS = new Long2IntOpenHashMap();
    private static final Long2IntOpenHashMap XP_CELL_COUNTS = new Long2IntOpenHashMap();
    private static final Long2IntOpenHashMap MOB_CELL_COUNTS = new Long2IntOpenHashMap();
    /** Entity ids already judged in the primary pass this frame. */
    private static final IntOpenHashSet SEEN_ENTITY_IDS = new IntOpenHashSet();

    private static boolean cachedEnabled = true;
    private static int cachedMaxDrops = 3;
    private static int cachedMaxMobs = 10;

    static {
        DROP_CELL_COUNTS.defaultReturnValue(0);
        XP_CELL_COUNTS.defaultReturnValue(0);
        MOB_CELL_COUNTS.defaultReturnValue(0);
    }

    private DenseEntityOptimizer() {}

    public static void onFrameStart() {
        DROP_CELL_COUNTS.clear();
        XP_CELL_COUNTS.clear();
        MOB_CELL_COUNTS.clear();
        SEEN_ENTITY_IDS.clear();

        cachedEnabled = RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.enableDenseEntityOptimization;
        cachedMaxDrops = Math.max(1, RenderPulseConfigData.maxDropsPerCell);
        cachedMaxMobs = Math.max(2, RenderPulseConfigData.maxMobsPerCell);
    }

    public static boolean shouldThinDenseEntity(Entity entity, double distSq) {
        if (!cachedEnabled || entity == null || entity instanceof Player) {
            return false;
        }

        if (!(entity instanceof ItemEntity)
                && !(entity instanceof ExperienceOrb)
                && !(entity instanceof Mob)) {
            return false;
        }

        // shouldRender can be called more than once for outlines/layers.  Only the
        // first primary-pass judgment participates in cell budgeting; never let a
        // later pass turn an already-rendered entity into a different decision.
        int entityId = entity.getId();
        if (SEEN_ENTITY_IDS.contains(entityId)) {
            return false;
        }
        SEEN_ENTITY_IDS.add(entityId);

        // Keep the near field intact: dense deduplication is only for distant,
        // overlapping detail where hiding one instance is not perceptible.
        if (distSq <= 9.0) {
            return false;
        }

        if (entity instanceof ItemEntity itemEntity) {
            int cx = (int) Math.floor(entity.getX() * 1.3333333);
            int cy = (int) Math.floor(entity.getY() * 1.3333333);
            int cz = (int) Math.floor(entity.getZ() * 1.3333333);
            long key = BlockPos.asLong(cx, cy, cz)
                    ^ ((long) System.identityHashCode(itemEntity.getItem().getItem()) * 0x9E3779B97F4A7C15L);
            int count = DROP_CELL_COUNTS.get(key);
            if (count >= cachedMaxDrops) {
                return true;
            }
            DROP_CELL_COUNTS.put(key, count + 1);
            return false;
        }

        if (entity instanceof ExperienceOrb) {
            long key = BlockPos.asLong(entity.getBlockX(), entity.getBlockY(), entity.getBlockZ());
            int count = XP_CELL_COUNTS.get(key);
            if (count >= cachedMaxDrops) {
                return true;
            }
            XP_CELL_COUNTS.put(key, count + 1);
            return false;
        }

        if (entity instanceof Mob mob) {
            if (distSq <= 9.0
                    || !entity.canChangeDimensions()
                    || mob.getMaxHealth() >= 100.0f
                    || mob.hasCustomName()
                    || mob.isCurrentlyGlowing()
                    || mob.isVehicle()
                    || mob.isPassenger()
                    || mob.hurtTime > 0
                    || mob.isLeashed()
                    || mob.isBaby()
                    || (mob instanceof TamableAnimal tame && tame.isTame())) {
                return false;
            }
            int cx = entity.getBlockX() >> 1;
            int cy = entity.getBlockY() >> 1;
            int cz = entity.getBlockZ() >> 1;
            long key = BlockPos.asLong(cx, cy, cz)
                    ^ ((long) System.identityHashCode(entity.getType()) * 0x9E3779B97F4A7C15L);
            int count = MOB_CELL_COUNTS.get(key);
            if (count >= cachedMaxMobs) {
                return true;
            }
            MOB_CELL_COUNTS.put(key, count + 1);
        }

        return false;
    }

    public static boolean shouldSkipBlobShadow(Entity entity) {
        if (!cachedEnabled || entity == null || entity instanceof Player) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || entity.level() != mc.level) {
            return false;
        }
        if (ModCompatRules.isShipyardBlockCoords((int) Math.floor(entity.getX()), (int) Math.floor(entity.getZ()))
                || SableCompat.isEntityInSubLevel(entity)) {
            return false;
        }
        if (entity instanceof ItemEntity || entity instanceof ExperienceOrb) {
            return true;
        }
        Camera cam = mc.gameRenderer.getMainCamera();
        if (cam == null) {
            return false;
        }
        Vec3 cp = cam.getPosition();
        double dx = entity.getX() - cp.x;
        double dy = entity.getY() - cp.y;
        double dz = entity.getZ() - cp.z;
        return (dx * dx + dy * dy + dz * dz) > 256.0; // > 16m
    }
}
