package com.renderpulse.client;

import com.renderpulse.client.hiz.HiZOcclusionCuller;
import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.platform.RenderPulsePlatform;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * In-game F6 configuration GUI for RenderPulse on MC 1.21.11.
 */
public class RenderPulseScreen extends Screen {

    private final Screen parent;
    private final Map<AbstractWidget, List<Component>> widgetTooltips = new LinkedHashMap<>();

    public RenderPulseScreen(Screen parent) {
        super(Component.translatable("gui.renderpulse.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        this.clearWidgets();
        this.widgetTooltips.clear();

        int cx = this.width / 2;
        int y = 40;
        int rowH = 20;
        int rowStep = 23;

        RenderPulseConfigData.PresetMode curPreset = RenderPulseConfigData.activePreset;
        int pw = 106;
        int pgap = 6;
        Button offBtn = Button.builder(
                presetLabel("gui.renderpulse.preset.off", curPreset == RenderPulseConfigData.PresetMode.OFF), b -> {
            RenderPulseConfigData.applyPreset(RenderPulseConfigData.PresetMode.OFF, true);
            BerCullingHelper.invalidateCache();
            HiZOcclusionCuller.invalidateDepthCache();
            this.init();
        }).bounds(cx - pw / 2 - pgap - pw, y, pw, rowH).build();
        registerTooltip(addRenderableWidget(offBtn), "gui.renderpulse.tip.preset.off");

        Button balBtn = Button.builder(
                presetLabel("gui.renderpulse.preset.balanced", curPreset == RenderPulseConfigData.PresetMode.BALANCED), b -> {
            RenderPulseConfigData.applyPreset(RenderPulseConfigData.PresetMode.BALANCED, true);
            BerCullingHelper.invalidateCache();
            HiZOcclusionCuller.invalidateDepthCache();
            this.init();
        }).bounds(cx - pw / 2, y, pw, rowH).build();
        registerTooltip(addRenderableWidget(balBtn), "gui.renderpulse.tip.preset.balanced");

        Button ultBtn = Button.builder(
                presetLabel("gui.renderpulse.preset.ultra", curPreset == RenderPulseConfigData.PresetMode.ULTRA), b -> {
            RenderPulseConfigData.applyPreset(RenderPulseConfigData.PresetMode.ULTRA, true);
            BerCullingHelper.invalidateCache();
            HiZOcclusionCuller.invalidateDepthCache();
            this.init();
        }).bounds(cx + pw / 2 + pgap, y, pw, rowH).build();
        registerTooltip(addRenderableWidget(ultBtn), "gui.renderpulse.tip.preset.ultra");

        y += 26;

        int colW = 162;
        int leftX = cx - colW - 3;
        int rightX = cx + 3;
        boolean masterOn = RenderPulseConfigData.masterEnabled;

        addToggle(leftX, y, colW, rowH, "gui.renderpulse.opt.hiz", "gui.renderpulse.tip.hiz",
                RenderPulseConfigData.enableGpuHiZOcclusion, masterOn,
                v -> {
                    RenderPulseConfigData.enableGpuHiZOcclusion = v;
                    RenderPulseConfigData.enableChunkHiZOcclusion = v;
                });

        addToggle(rightX, y, colW, rowH, "gui.renderpulse.opt.entity", "gui.renderpulse.tip.entity",
                RenderPulseConfigData.enableEntityLodCulling, masterOn,
                v -> {
                    RenderPulseConfigData.enableEntityLodCulling = v;
                    RenderPulseConfigData.enableDenseEntityOptimization = v;
                });

        y += rowStep;

        addToggle(leftX, y, colW, rowH, "gui.renderpulse.opt.chunk", "gui.renderpulse.tip.chunk",
                RenderPulseConfigData.enableChunkRebuildCoalescing, masterOn,
                v -> {
                    RenderPulseConfigData.enableChunkRebuildCoalescing = v;
                    RenderPulseConfigData.enableChunkUploadPacing = v;
                });

        addToggle(rightX, y, colW, rowH, "gui.renderpulse.opt.particle", "gui.renderpulse.tip.particle",
                RenderPulseConfigData.enableParticleThinning, masterOn,
                v -> RenderPulseConfigData.enableParticleThinning = v);

        y += rowStep;

        addToggle(leftX, y, colW, rowH, "gui.renderpulse.opt.shadow", "gui.renderpulse.tip.shadow",
                RenderPulseConfigData.enableShadowPassCulling, masterOn,
                v -> RenderPulseConfigData.enableShadowPassCulling = v);

        addToggle(rightX, y, colW, rowH, "gui.renderpulse.opt.hud", "gui.renderpulse.tip.hud",
                RenderPulseConfigData.showProfilerHud, true,
                v -> RenderPulseConfigData.showProfilerHud = v);

        y += rowStep + 2;

        Button upscaleBtn = Button.builder(
                upscaleLabel(RenderPulseConfigData.upscaleMode, masterOn), b -> {
            RenderPulseConfigData.UpscaleMode next = RenderPulseConfigData.upscaleMode.next();
            RenderPulseConfigData.upscaleMode = next;
            RenderPulsePlatform.saveConfig();
            HiZOcclusionCuller.invalidateDepthCache();
            b.setMessage(upscaleLabel(next, true));
        }).bounds(leftX, y, colW, rowH).build();
        upscaleBtn.active = masterOn;
        registerTooltip(addRenderableWidget(upscaleBtn), "gui.renderpulse.tip.upscale");

        SimpleSlider sharpnessSlider = new SimpleSlider(
                rightX, y, colW, rowH,
                0.0, 1.0, RenderPulseConfigData.upscaleSharpness, 0.05,
                val -> Component.translatable("gui.renderpulse.slider.sharpness").append(Math.round(val * 100.0) + "%"),
                val -> RenderPulseConfigData.upscaleSharpness = Math.round(val * 20.0) / 20.0);
        sharpnessSlider.active = masterOn;
        registerTooltip(addRenderableWidget(sharpnessSlider), "gui.renderpulse.tip.slider.sharpness");

        y += rowStep;

        SimpleSlider nearSlider = new SimpleSlider(
                leftX, y, colW, rowH,
                8.0, 64.0, RenderPulseConfigData.nearFullDetailDistance, 1.0,
                val -> Component.translatable("gui.renderpulse.slider.near").append(Math.round(val) + "m"),
                val -> RenderPulseConfigData.nearFullDetailDistance = val);
        nearSlider.active = masterOn;
        registerTooltip(addRenderableWidget(nearSlider), "gui.renderpulse.tip.slider.near");

        SimpleSlider dropsSlider = new SimpleSlider(
                rightX, y, colW, rowH,
                1.0, 16.0, RenderPulseConfigData.maxDropsPerCell, 1.0,
                val -> Component.translatable("gui.renderpulse.slider.drops").append(String.valueOf(Math.round(val))),
                val -> RenderPulseConfigData.maxDropsPerCell = (int) Math.round(val));
        dropsSlider.active = masterOn;
        registerTooltip(addRenderableWidget(dropsSlider), "gui.renderpulse.tip.slider.drops");

        int bottomY = Math.max(y + rowStep + 10, this.height - 28);
        Button benchBtn = Button.builder(Component.translatable("gui.renderpulse.bench"), b -> {
            RenderPulsePlatform.saveConfig();
            BerCullingHelper.invalidateCache();
            HiZOcclusionCuller.invalidateDepthCache();
            Minecraft mc = Minecraft.getInstance();
            mc.setScreen(null);
            if (mc.player != null) {
                RenderPulseBenchmark.start(6);
            }
        }).bounds(leftX, bottomY, colW, rowH).build();
        benchBtn.active = (this.minecraft != null && this.minecraft.player != null);
        registerTooltip(addRenderableWidget(benchBtn), "gui.renderpulse.tip.bench");

        Button doneBtn = Button.builder(Component.translatable("gui.renderpulse.done"), b -> this.onClose())
                .bounds(rightX, bottomY, colW, rowH).build();
        registerTooltip(addRenderableWidget(doneBtn), "gui.renderpulse.tip.done");
    }

    private void addToggle(
            int x, int y, int w, int h,
            String labelKey, String tipKey,
            boolean initialState,
            boolean interactive,
            Consumer<Boolean> setter
    ) {
        final boolean[] state = { initialState };
        Button btn = Button.builder(toggleLabel(labelKey, state[0], interactive), b -> {
            state[0] = !state[0];
            setter.accept(state[0]);
            b.setMessage(toggleLabel(labelKey, state[0], true));
        }).bounds(x, y, w, h).build();
        btn.active = interactive;
        registerTooltip(addRenderableWidget(btn), tipKey);
    }

    private void registerTooltip(AbstractWidget widget, String tipKey) {
        String raw = Component.translatable(tipKey).getString();
        String[] split = raw.split("\\n");
        List<Component> lines = new ArrayList<>(split.length);
        for (String line : split) {
            lines.add(Component.literal(line));
        }
        widgetTooltips.put(widget, List.copyOf(lines));
    }

    private static Component presetLabel(String key, boolean active) {
        Component base = Component.translatable(key);
        return active ? Component.literal("§a✔ ").append(base) : base;
    }

    private static Component toggleLabel(String key, boolean enabled, boolean interactive) {
        if (!interactive) {
            return Component.literal("§7").append(Component.translatable(key))
                    .append(enabled ? " §8(ON)" : " §8(OFF)");
        }
        return Component.translatable(key).append(enabled ? " §aON" : " §cOFF");
    }

    private static Component upscaleLabel(RenderPulseConfigData.UpscaleMode mode, boolean interactive) {
        String modeKey = switch (mode) {
            case OFF -> "gui.renderpulse.upscale.off";
            case QUALITY_85 -> "gui.renderpulse.upscale.quality";
            case BALANCED_75 -> "gui.renderpulse.upscale.balanced";
            case PERFORMANCE_67 -> "gui.renderpulse.upscale.performance";
        };
        if (!interactive) {
            String plainMode = Component.translatable(modeKey).getString().replaceAll("§.", "");
            return Component.literal("§7").append(Component.translatable("gui.renderpulse.opt.upscale"))
                    .append("§8(" + plainMode + ")");
        }
        return Component.translatable("gui.renderpulse.opt.upscale").append(Component.translatable(modeKey));
    }

    @Override
    public void render(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        super.render(gg, mouseX, mouseY, partialTick);
        gg.drawCenteredString(this.font, this.title, this.width / 2, 8, 0xFF55FFFF);
        gg.drawCenteredString(this.font, Component.translatable("gui.renderpulse.subtitle"), this.width / 2, 19, 0xFFAAAAAA);
        gg.drawCenteredString(this.font, Component.translatable("gui.renderpulse.hover_hint"), this.width / 2, 29, 0xFF6E8B9E);

        for (Map.Entry<AbstractWidget, List<Component>> entry : widgetTooltips.entrySet()) {
            AbstractWidget widget = entry.getKey();
            if (widget.visible
                    && mouseX >= widget.getX() && mouseX < widget.getX() + widget.getWidth()
                    && mouseY >= widget.getY() && mouseY < widget.getY() + widget.getHeight()) {
                gg.setTooltipForNextFrame(this.font, entry.getValue(), Optional.empty(), mouseX, mouseY);
                break;
            }
        }
    }

    @Override
    public void onClose() {
        RenderPulsePlatform.saveConfig();
        BerCullingHelper.invalidateCache();
        HiZOcclusionCuller.invalidateDepthCache();
        if (this.minecraft != null) {
            this.minecraft.setScreen(this.parent);
        }
    }

    private static final class SimpleSlider extends AbstractSliderButton {
        private final double min;
        private final double max;
        private final double step;
        private final Function<Double, Component> labelFn;
        private final Consumer<Double> applyFn;

        SimpleSlider(
                int x, int y, int w, int h,
                double min, double max, double initial, double step,
                Function<Double, Component> labelFn,
                Consumer<Double> applyFn
        ) {
            super(x, y, w, h, Component.empty(), Mth.clamp((initial - min) / (max - min), 0.0, 1.0));
            this.min = min;
            this.max = max;
            this.step = step;
            this.labelFn = labelFn;
            this.applyFn = applyFn;
            updateMessage();
        }

        private double currentVal() {
            double raw = min + this.value * (max - min);
            double snapped = Math.round(raw / step) * step;
            return Mth.clamp(snapped, min, max);
        }

        @Override
        protected void updateMessage() {
            this.setMessage(labelFn.apply(currentVal()));
        }

        @Override
        protected void applyValue() {
            applyFn.accept(currentVal());
        }
    }
}
