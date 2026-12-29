package com.renderpulse.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.renderpulse.client.DenseEntityOptimizer;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.RenderPassContext;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.config.RenderPulseConfigData;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Applies GPU Hi-Z 2.0 wall-occlusion culling, zero-distance overlapping drop/XP/crammed-mob
 * deduplication, tiny/far shadow-blob skipping, shadow-pass drop shadow skipping, and per-type
 * Java render telemetry without removing visible entities/drops by distance or touching pickup rates.
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityRenderDispatcherMixin {

    @Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true)
    private <E extends Entity> void renderpulse$onShouldRender(
            E entity,
            Frustum frustum,
            double camX,
            double camY,
            double camZ,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (!RenderPulseConfigData.masterEnabled
                || !RenderPulseConfigData.enableEntityLodCulling) {
            return;
        }
        if (entity instanceof Player || entity.noCulling || RenderPassContext.isNestedOrPortalPass()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || entity.level() != mc.level) {
            return;
        }
        if (com.renderpulse.client.ModCompatRules.isShipyardBlockCoords((int) Math.floor(entity.getX()), (int) Math.floor(entity.getZ()))
                || com.renderpulse.client.SableCompat.isEntityInSubLevel(entity)
                || com.renderpulse.client.ModCompatRules.isDynamicEcosystemEntity(
                RenderPulseProfiler.getEntityTypeId(entity.getType()), entity.getClass())) {
            return;
        }
        if (entity.isPassenger()) {
            Entity vehicle = entity.getVehicle();
            if (vehicle != null && (com.renderpulse.client.ModCompatRules.isShipyardBlockCoords(
                    (int) Math.floor(vehicle.getX()), (int) Math.floor(vehicle.getZ()))
                    || com.renderpulse.client.SableCompat.isEntityInSubLevel(vehicle)
                    || com.renderpulse.client.ModCompatRules.isDynamicEcosystemEntity(
                    RenderPulseProfiler.getEntityTypeId(vehicle.getType()), vehicle.getClass()))) {
                return;
            }
        }

        boolean shadowPass = OculusCompat.isRenderingShadows();
        double refX = camX;
        double refY = camY;
        double refZ = camZ;
        if (shadowPass) {
            Camera cam = mc.gameRenderer.getMainCamera();
            if (cam != null) {
                Vec3 cp = cam.getPosition();
                refX = cp.x;
                refY = cp.y;
                refZ = cp.z;
            }
        }
        double dx = entity.getX() - refX;
        double dy = entity.getY() - refY;
        double dz = entity.getZ() - refZ;
        double distSq = dx * dx + dy * dy + dz * dz;

        boolean isSmallDetail = (entity instanceof ItemEntity)
                || (entity instanceof ExperienceOrb)
                || (entity instanceof ItemFrame)
                || (entity instanceof ArmorStand);
        AABB eb = entity.getBoundingBoxForCulling();

        // Universal Oculus/Iris shadow-pass culling for tiny drops and distant non-boss entities
        if (shadowPass && RenderPulseConfigData.enableShadowPassCulling) {
            if (entity instanceof ItemEntity || entity instanceof ExperienceOrb) {
                RenderPulseProfiler.recordEntityCulled();
                cir.setReturnValue(false);
                return;
            }
            if (isSmallDetail && distSq > 64.0) { // > 8m for ItemFrames / ArmorStands
                RenderPulseProfiler.recordEntityCulled();
                cir.setReturnValue(false);
                return;
            }
            if (eb != null && eb.getSize() <= 3.0 && distSq > 784.0) { // > 28m
                RenderPulseProfiler.recordEntityCulled();
                cir.setReturnValue(false);
                return;
            }
        }

        // Zero-distance dense cell deduplication for overlapping drops, XP orbs, and crammed mobs
        if (!shadowPass && DenseEntityOptimizer.shouldThinDenseEntity(entity, distSq)) {
            cir.setReturnValue(false);
            return;
        }

        // Near-field & far Hi-Z 2.0 occlusion culling for wall-hidden entities
        if (HiZOcclusionCuller.isActive()) {
            if (eb != null && eb.getXsize() <= 32.0 && eb.getYsize() <= 32.0 && eb.getZsize() <= 32.0) {
                if (HiZOcclusionCuller.testAndSubmitEntity(entity.getId(), eb)) {
                    RenderPulseProfiler.recordEntityCulled();
                    cir.setReturnValue(false);
                }
            }
        }
    }

    @Inject(method = "renderShadow", at = @At("HEAD"), cancellable = true)
    private static void renderpulse$onRenderShadow(
            PoseStack poseStack,
            MultiBufferSource buffer,
            Entity entity,
            float weight,
            float partialTicks,
            LevelReader level,
            float radius,
            CallbackInfo ci
    ) {
        if (DenseEntityOptimizer.shouldSkipBlobShadow(entity)) {
            RenderPulseProfiler.recordEntityShadowSkipped();
            ci.cancel();
        }
    }

    @Inject(method = "render", at = @At("HEAD"))
    private <E extends Entity> void renderpulse$onRenderHead(
            E entity,
            double x,
            double y,
            double z,
            float yaw,
            float partialTicks,
            PoseStack poseStack,
            MultiBufferSource buffer,
            int packedLight,
            CallbackInfo ci
    ) {
        if (RenderPulseProfiler.isProfilingActive() && !OculusCompat.isRenderingShadows()) {
            RenderPulseProfiler.beginEntityTiming();
        }
    }

    @Inject(method = "render", at = @At("RETURN"))
    private <E extends Entity> void renderpulse$onRenderReturn(
            E entity,
            double x,
            double y,
            double z,
            float yaw,
            float partialTicks,
            PoseStack poseStack,
            MultiBufferSource buffer,
            int packedLight,
            CallbackInfo ci
    ) {
        if (RenderPulseProfiler.isProfilingActive() && !OculusCompat.isRenderingShadows()) {
            RenderPulseProfiler.endEntityTiming(entity.getType());
        }
    }
}
