package com.renderpulse.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.renderpulse.client.RenderPulseProfiler;
import com.renderpulse.client.particle.GpuParticleRenderer;
import com.renderpulse.config.RenderPulseConfigData;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.NoRenderParticle;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Spatially thins dense decorative particles at ParticleEngine#add so
 * ParticleEngine#createParticle always preserves its non-null contract for
 * vanilla callers (e.g. FireworkParticles$Starter) and third-party particle mods.
 */
@Mixin(ParticleEngine.class)
public abstract class ParticleEngineMixin {

    @Unique
    private final Long2IntOpenHashMap renderpulse$cellCounts = new Long2IntOpenHashMap();

    /**
     * Cell coordinates are packed relative to the camera for this tick. 21 signed bits per
     * axis cover more than four million blocks in every direction while leaving one bit unused,
     * so negative and distant world coordinates cannot alias. Out-of-range cells bypass thinning.
     */
    @Unique
    private long renderpulse$cellOriginX = Long.MIN_VALUE;
    @Unique
    private long renderpulse$cellOriginY = Long.MIN_VALUE;
    @Unique
    private long renderpulse$cellOriginZ = Long.MIN_VALUE;

    @Unique
    private static final long RENDERPULSE_CELL_MASK = (1L << 21) - 1L;
    @Unique
    private static final long RENDERPULSE_CELL_BIAS = 1L << 20;

    @Unique
    private long renderpulse$lastClearGameTime = Long.MIN_VALUE;

    @Unique
    private long renderpulse$lastClearNano = 0L;

    @Inject(method = "tick", at = @At("HEAD"))
    private void renderpulse$onTickHead(CallbackInfo ci) {
        if (!renderpulse$cellCounts.isEmpty()) {
            renderpulse$cellCounts.clear();
        }
        renderpulse$cellOriginX = Long.MIN_VALUE;
        renderpulse$cellOriginY = Long.MIN_VALUE;
        renderpulse$cellOriginZ = Long.MIN_VALUE;
        Minecraft mc = Minecraft.getInstance();
        renderpulse$lastClearGameTime = (mc != null && mc.level != null) ? mc.level.getGameTime() : Long.MIN_VALUE;
        renderpulse$lastClearNano = System.nanoTime();
    }

    @Inject(
            method = "add(Lnet/minecraft/client/particle/Particle;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void renderpulse$onAddParticle(Particle particle, CallbackInfo ci) {
        if (particle == null
                || !RenderPulseConfigData.masterEnabled
                || !RenderPulseConfigData.enableParticleThinning
                || com.renderpulse.platform.RenderPulsePlatform.getExternalParticleRendererMod() != null
                || particle instanceof NoRenderParticle
                || !(particle instanceof ParticleAccessor acc)) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.isSameThread()) {
            return;
        }
        // Fallback tick-boundary reset in case another mod cancels ParticleEngine#tick() at HEAD before our hook runs.
        long gameTime = (mc.level != null) ? mc.level.getGameTime() : Long.MIN_VALUE;
        long nowNano = System.nanoTime();
        if ((gameTime != Long.MIN_VALUE && gameTime != renderpulse$lastClearGameTime)
                || (gameTime == Long.MIN_VALUE && (nowNano - renderpulse$lastClearNano) >= 50_000_000L)
                || renderpulse$cellCounts.size() > 8192) {
            if (!renderpulse$cellCounts.isEmpty()) {
                renderpulse$cellCounts.clear();
            }
            renderpulse$cellOriginX = Long.MIN_VALUE;
            renderpulse$cellOriginY = Long.MIN_VALUE;
            renderpulse$cellOriginZ = Long.MIN_VALUE;
            renderpulse$lastClearGameTime = gameTime;
            renderpulse$lastClearNano = nowNano;
        }
        double x = acc.renderpulse$getX();
        double y = acc.renderpulse$getY();
        double z = acc.renderpulse$getZ();
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return;
        }
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        if (com.renderpulse.client.ModCompatRules.isShipyardBlockCoords(bx, bz)
                || com.renderpulse.client.SableCompat.isInPlotGrid(mc.level, bx >> 4, bz >> 4)) {
            return;
        }

        Camera cam = mc.gameRenderer != null ? mc.gameRenderer.getMainCamera() : null;
        if (cam == null) return;
        Vec3 cp = cam.getPosition();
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
            ci.cancel();
            return;
        }

        // 2x2x2 spatial cell key, packed as three signed 21-bit offsets from the camera cell.
        // The relative origin avoids truncation/wraparound for negative or far world positions.
        long cx = (long) Math.floor(x * 0.5);
        long cy = (long) Math.floor(y * 0.5);
        long cz = (long) Math.floor(z * 0.5);
        if (renderpulse$cellOriginX == Long.MIN_VALUE) {
            renderpulse$cellOriginX = (long) Math.floor(cp.x * 0.5);
            renderpulse$cellOriginY = (long) Math.floor(cp.y * 0.5);
            renderpulse$cellOriginZ = (long) Math.floor(cp.z * 0.5);
        }
        long ox = cx - renderpulse$cellOriginX;
        long oy = cy - renderpulse$cellOriginY;
        long oz = cz - renderpulse$cellOriginZ;
        if (ox < -RENDERPULSE_CELL_BIAS || ox >= RENDERPULSE_CELL_BIAS
                || oy < -RENDERPULSE_CELL_BIAS || oy >= RENDERPULSE_CELL_BIAS
                || oz < -RENDERPULSE_CELL_BIAS || oz >= RENDERPULSE_CELL_BIAS) {
            return;
        }
        long cellKey = ((ox + RENDERPULSE_CELL_BIAS) << 42)
                | ((oy + RENDERPULSE_CELL_BIAS) << 21)
                | ((oz + RENDERPULSE_CELL_BIAS) & RENDERPULSE_CELL_MASK);

        int count = renderpulse$cellCounts.get(cellKey);
        int baseLimit = RenderPulseConfigData.particleMaxPerCell;
        int limit = nearZone ? Math.max(12, baseLimit * 4) : baseLimit;
        if (count >= limit) {
            RenderPulseProfiler.recordParticleThinned();
            ci.cancel();
            return;
        }
        renderpulse$cellCounts.put(cellKey, count + 1);
    }

    @Inject(
            method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;F)V",
            at = @At("HEAD"),
            require = 0
    )
    private void renderpulse$onRenderParticlesVanillaHead(
            PoseStack poseStack,
            MultiBufferSource.BufferSource bufferSource,
            LightTexture lightTexture,
            Camera camera,
            float partialTick,
            CallbackInfo ci
    ) {
        GpuParticleRenderer.beginParticlePass();
    }

    @Inject(
            method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;F)V",
            at = @At("RETURN"),
            require = 0
    )
    private void renderpulse$onRenderParticlesVanillaReturn(
            PoseStack poseStack,
            MultiBufferSource.BufferSource bufferSource,
            LightTexture lightTexture,
            Camera camera,
            float partialTick,
            CallbackInfo ci
    ) {
        GpuParticleRenderer.flushParticlePass(poseStack, camera);
    }
}
