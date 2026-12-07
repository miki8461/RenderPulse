package com.renderpulse.mixin;

import com.renderpulse.client.ModCompatRules;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.SableCompat;
import com.renderpulse.client.particle.GpuParticleRenderer;
import com.renderpulse.config.RenderPulseConfigData;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.ParticlesRenderState;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Spatially thins dense decorative particles on MC 1.21.11 while preserving close-range fidelity.
 */
@Mixin(ParticleEngine.class)
public abstract class ParticleEngineMixin {

    @Unique
    private final Long2IntOpenHashMap renderpulse$cellCounts = new Long2IntOpenHashMap();

    @Inject(method = "tick", at = @At("HEAD"))
    private void renderpulse$onTickHead(CallbackInfo ci) {
        if (!renderpulse$cellCounts.isEmpty()) {
            renderpulse$cellCounts.clear();
        }
    }

    @Inject(
            method = "createParticle(Lnet/minecraft/core/particles/ParticleOptions;DDDDDD)Lnet/minecraft/client/particle/Particle;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void renderpulse$onCreateParticle(
            ParticleOptions options,
            double x, double y, double z,
            double xd, double yd, double zd,
            CallbackInfoReturnable<Particle> cir
    ) {
        if (!RenderPulseConfigData.masterEnabled
                || !RenderPulseConfigData.enableParticleThinning) {
            return;
        }
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        if (ModCompatRules.isShipyardBlockCoords(bx, bz)
                || SableCompat.isInPlotGrid(Minecraft.getInstance().level, bx >> 4, bz >> 4)) {
            return;
        }

        Camera cam = Minecraft.getInstance().gameRenderer.getMainCamera();
        if (cam == null) return;
        Vec3 cp = cam.position();
        double dx = x - cp.x;
        double dy = y - cp.y;
        double dz = z - cp.z;
        double distSq = dx * dx + dy * dy + dz * dz;

        double fullDist = RenderPulseConfigData.particleFullDistance;
        boolean nearZone = distSq <= fullDist * fullDist;
        if (distSq <= 16.0) {
            return;
        }

        double maxDist = RenderPulseConfigData.particleMaxDistance;
        if (!nearZone && distSq > maxDist * maxDist) {
            RenderPulseProfiler.recordParticleThinned();
            cir.setReturnValue(null);
            return;
        }

        long cx = ((long) Math.floor(x * 0.5)) & 0x1FFFFFL;
        long cy = ((long) Math.floor(y * 0.5)) & 0xFFFFFL;
        long cz = ((long) Math.floor(z * 0.5)) & 0x1FFFFFL;
        long cellKey = (cx << 42) | (cy << 22) | cz;

        int count = renderpulse$cellCounts.get(cellKey);
        int baseLimit = RenderPulseConfigData.particleMaxPerCell;
        int limit = nearZone ? Math.max(12, baseLimit * 4) : baseLimit;
        if (count >= limit) {
            RenderPulseProfiler.recordParticleThinned();
            cir.setReturnValue(null);
            return;
        }
        renderpulse$cellCounts.put(cellKey, count + 1);
    }

    @Inject(method = "extract", at = @At("HEAD"), require = 0)
    private void renderpulse$onExtractHead(
            ParticlesRenderState state, Frustum frustum, Camera camera, float partialTick, CallbackInfo ci
    ) {
        GpuParticleRenderer.beginExtract();
    }

    @Inject(method = "extract", at = @At("RETURN"), require = 0)
    private void renderpulse$onExtractReturn(
            ParticlesRenderState state, Frustum frustum, Camera camera, float partialTick, CallbackInfo ci
    ) {
        GpuParticleRenderer.endExtract();
    }
}
