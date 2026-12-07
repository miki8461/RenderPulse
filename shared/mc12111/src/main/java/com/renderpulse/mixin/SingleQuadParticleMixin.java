package com.renderpulse.mixin;

import com.renderpulse.client.particle.GpuParticleRenderer;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.QuadParticleRenderState;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts standard billboard SingleQuadParticles during MC 1.21.11 ParticleEngine.extract
 * and feeds primitive parameters into GpuParticleRenderer's PersistentRingBuffer for GPU expansion.
 */
@Mixin(SingleQuadParticle.class)
public abstract class SingleQuadParticleMixin {

    @Shadow protected float rCol;
    @Shadow protected float gCol;
    @Shadow protected float bCol;
    @Shadow protected float alpha;
    @Shadow protected float roll;
    @Shadow protected float oRoll;

    @Shadow public abstract SingleQuadParticle.FacingCameraMode getFacingCameraMode();
    @Shadow public abstract float getQuadSize(float partialTick);
    @Shadow protected abstract float getU0();
    @Shadow protected abstract float getU1();
    @Shadow protected abstract float getV0();
    @Shadow protected abstract float getV1();
    @Shadow protected abstract SingleQuadParticle.Layer getLayer();

    @Inject(method = "extract", at = @At("HEAD"), cancellable = true)
    private void renderpulse$onExtract(
            QuadParticleRenderState state,
            Camera camera,
            float partialTick,
            CallbackInfo ci
    ) {
        if (!GpuParticleRenderer.isCapturing()) {
            return;
        }
        SingleQuadParticle.Layer layer = this.getLayer();
        boolean isOpaque = (layer == SingleQuadParticle.Layer.OPAQUE);
        boolean isTranslucent = (layer == SingleQuadParticle.Layer.TRANSLUCENT);
        if (!isOpaque && !isTranslucent) {
            return;
        }
        if (this.getFacingCameraMode() != SingleQuadParticle.FacingCameraMode.LOOKAT_XYZ) {
            return;
        }

        ParticleAccessor acc = (ParticleAccessor) this;
        Vec3 camPos = camera.position();
        float rx = (float) (Mth.lerp(partialTick, acc.renderpulse$getXo(), acc.renderpulse$getX()) - camPos.x);
        float ry = (float) (Mth.lerp(partialTick, acc.renderpulse$getYo(), acc.renderpulse$getY()) - camPos.y);
        float rz = (float) (Mth.lerp(partialTick, acc.renderpulse$getZo(), acc.renderpulse$getZ()) - camPos.z);
        float size = this.getQuadSize(partialTick);
        if (size <= 0.0f) {
            ci.cancel();
            return;
        }

        float rollAngle = (this.roll == 0.0f && this.oRoll == 0.0f) ? 0.0f : Mth.lerp(partialTick, this.oRoll, this.roll);
        int light = acc.renderpulse$getLightColor(partialTick);
        float blockL = (light & 0xFFFF) / 240.0f;
        float skyL = ((light >>> 16) & 0xFFFF) / 240.0f;

        GpuParticleRenderer.submitParticle(
                isTranslucent,
                rx, ry, rz, size,
                this.getU0(), this.getV0(), this.getU1(), this.getV1(),
                this.rCol, this.gCol, this.bCol, this.alpha,
                rollAngle, blockL, skyL, 0.0f
        );
        ci.cancel();
    }
}
