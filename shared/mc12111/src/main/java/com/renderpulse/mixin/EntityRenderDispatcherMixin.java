package com.renderpulse.mixin;

import com.renderpulse.client.DenseEntityOptimizer;
import com.renderpulse.client.ModCompatRules;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.RenderPassContext;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.SableCompat;
import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.config.RenderPulseConfigData;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Applies GPU Hi-Z 2.0 wall-occlusion culling, zero-distance overlapping drop/XP/crammed-mob
 * deduplication, Iris shadow-pass culling, and per-type extraction telemetry on MC 1.21.11.
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityRenderDispatcherMixin {

    @Shadow
    public abstract <T extends Entity> EntityRenderer<? super T, ?> getRenderer(T entity);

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
        if (entity instanceof Player || RenderPassContext.isNestedOrPortalPass()) {
            return;
        }
        EntityRenderer<? super E, ?> renderer = this.getRenderer(entity);
        if (renderer == null || !((EntityRendererAccessor) renderer).renderpulse$affectedByCulling(entity)) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || entity.level() != mc.level) {
            return;
        }
        if (ModCompatRules.isShipyardBlockCoords((int) Math.floor(entity.getX()), (int) Math.floor(entity.getZ()))
                || SableCompat.isEntityInSubLevel(entity)
                || ModCompatRules.isDynamicEcosystemEntity(
                RenderPulseProfiler.getEntityTypeId(entity.getType()), entity.getClass())) {
            return;
        }
        if (entity.isPassenger()) {
            Entity vehicle = entity.getVehicle();
            if (vehicle != null && (ModCompatRules.isShipyardBlockCoords(
                    (int) Math.floor(vehicle.getX()), (int) Math.floor(vehicle.getZ()))
                    || SableCompat.isEntityInSubLevel(vehicle)
                    || ModCompatRules.isDynamicEcosystemEntity(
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
                Vec3 cp = cam.position();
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
        AABB eb = ((EntityRendererAccessor) renderer).renderpulse$getBoundingBoxForCulling(entity);

        if (shadowPass && RenderPulseConfigData.enableShadowPassCulling) {
            if (entity instanceof ItemEntity || entity instanceof ExperienceOrb) {
                RenderPulseProfiler.recordEntityCulled();
                cir.setReturnValue(false);
                return;
            }
            if (isSmallDetail && distSq > 64.0) {
                RenderPulseProfiler.recordEntityCulled();
                cir.setReturnValue(false);
                return;
            }
            if (eb != null && eb.getSize() <= 3.0 && distSq > 784.0) {
                RenderPulseProfiler.recordEntityCulled();
                cir.setReturnValue(false);
                return;
            }
        }

        if (!shadowPass && DenseEntityOptimizer.shouldThinDenseEntity(entity, distSq)) {
            RenderPulseProfiler.recordDenseEntityThinned();
            RenderPulseProfiler.recordEntityCulled();
            cir.setReturnValue(false);
            return;
        }

        if (HiZOcclusionCuller.isEntityBerHiZActive()) {
            if (eb != null && eb.getXsize() <= 32.0 && eb.getYsize() <= 32.0 && eb.getZsize() <= 32.0) {
                if (HiZOcclusionCuller.testAndSubmitEntity(entity.getId(), eb)) {
                    RenderPulseProfiler.recordEntityCulled();
                    cir.setReturnValue(false);
                }
            }
        }
    }

    @Inject(method = "extractEntity", at = @At("HEAD"))
    private <E extends Entity> void renderpulse$onExtractEntityHead(
            E entity, float partialTick, CallbackInfoReturnable<EntityRenderState> cir
    ) {
        if (RenderPulseProfiler.isProfilingActive() && !OculusCompat.isRenderingShadows()) {
            RenderPulseProfiler.beginEntityTiming();
        }
    }

    @Inject(method = "extractEntity", at = @At("RETURN"))
    private <E extends Entity> void renderpulse$onExtractEntityReturn(
            E entity, float partialTick, CallbackInfoReturnable<EntityRenderState> cir
    ) {
        if (RenderPulseProfiler.isProfilingActive() && !OculusCompat.isRenderingShadows()) {
            RenderPulseProfiler.endEntityTiming(entity.getType());
        }
    }
}
