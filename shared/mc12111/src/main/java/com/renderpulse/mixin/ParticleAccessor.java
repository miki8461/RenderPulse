package com.renderpulse.mixin;

import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Particle.class)
public interface ParticleAccessor {

    @Accessor("xo")
    double renderpulse$getXo();

    @Accessor("yo")
    double renderpulse$getYo();

    @Accessor("zo")
    double renderpulse$getZo();

    @Accessor("x")
    double renderpulse$getX();

    @Accessor("y")
    double renderpulse$getY();

    @Accessor("z")
    double renderpulse$getZ();

    @Invoker("getLightColor")
    int renderpulse$getLightColor(float partialTick);
}
