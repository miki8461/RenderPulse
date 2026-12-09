package com.renderpulse.mixin;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Gui.class)
public interface GuiHudAccessor {

    @Accessor("overlayMessageTime")
    int renderpulse$getOverlayMessageTime();

    @Accessor("titleTime")
    int renderpulse$getTitleTime();

    @Accessor("toolHighlightTimer")
    int renderpulse$getToolHighlightTimer();

    @Invoker("renderCrosshair")
    void renderpulse$invokeRenderCrosshair(GuiGraphics guiGraphics, DeltaTracker deltaTracker);
}
