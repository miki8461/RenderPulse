package com.renderpulse.client.bercache;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Captures vanilla and modded MultiBufferSource submissions for a single BlockEntity
 * into a bounded pool of reusable BufferBuilders so Oculus/Iris extended vertex formats work natively.
 */
public final class BerCaptureSource implements MultiBufferSource {

    public record CapturedSlice(RenderType renderType, VertexFormat format, byte[] vertexBytes, int vertexSize, int vertexCount) {}

    public record CaptureResult(List<CapturedSlice> slices, long contentHash, boolean unsupported, String rejectReason) {}

    private static final int INITIAL_BUILDER_BYTES = 4096;
    private static final int MAX_RENDER_TYPES_PER_BER = 12;

    private static final class NoopVertexConsumer implements VertexConsumer {
        @Override public VertexConsumer vertex(double x, double y, double z) { return this; }
        @Override public VertexConsumer color(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer uv(float u, float v) { return this; }
        @Override public VertexConsumer overlayCoords(int u, int v) { return this; }
        @Override public VertexConsumer uv2(int u, int v) { return this; }
        @Override public VertexConsumer normal(float x, float y, float z) { return this; }
        @Override public void endVertex() {}
        @Override public void defaultColor(int r, int g, int b, int a) {}
        @Override public void unsetDefaultColor() {}
    }

    private static final NoopVertexConsumer NOOP = new NoopVertexConsumer();

    private final BufferBuilder[] slotBuilders = new BufferBuilder[MAX_RENDER_TYPES_PER_BER];
    private final RenderType[] slotTypes = new RenderType[MAX_RENDER_TYPES_PER_BER];
    private int usedSlots = 0;
    private boolean unsupported = false;
    private String rejectReason = null;

    // Composite transparency shards aren't exposed consistently. Resolve custom types once per frame.
    private static final java.util.IdentityHashMap<RenderType, Boolean> TRANSPARENCY = new java.util.IdentityHashMap<>();

    static void resetFrameTypes() {
        TRANSPARENCY.clear();
    }

    public static boolean isTransparentRenderType(RenderType rt) {
        if (rt == null) return false;
        if (rt == RenderType.translucent()) return true;
        if (rt == RenderType.solid() || rt == RenderType.cutout() || rt == RenderType.cutoutMipped()) return false;
        Boolean known = TRANSPARENCY.get(rt);
        if (known != null) return known;
        String s = rt.toString();
        boolean transparent = s.contains("translucent_transparency") || s.contains("additive_transparency");
        if (TRANSPARENCY.size() < 512) TRANSPARENCY.put(rt, transparent);
        return transparent;
    }

    public void beginCapture() {
        discardActiveBuilders();
        usedSlots = 0;
        unsupported = false;
        rejectReason = null;
    }

    @Override
    public VertexConsumer getBuffer(RenderType rt) {
        if (unsupported || rt == null) {
            return NOOP;
        }
        VertexFormat.Mode mode = rt.mode();
        if (mode != VertexFormat.Mode.QUADS && mode != VertexFormat.Mode.TRIANGLES) {
            unsupported = true;
            rejectReason = "mode:" + mode.name();
            return NOOP;
        }
        String reason = detectUnsupportedReason(rt);
        if (reason != null) {
            unsupported = true;
            rejectReason = reason;
            return NOOP;
        }

        for (int i = 0; i < usedSlots; i++) {
            if (rt.equals(slotTypes[i])) {
                BufferBuilder bb = slotBuilders[i];
                if (!bb.building()) {
                    bb.begin(mode, rt.format());
                }
                return bb;
            }
        }

        if (usedSlots >= MAX_RENDER_TYPES_PER_BER) {
            unsupported = true;
            rejectReason = "too_many_rt";
            return NOOP;
        }
        int slot = usedSlots++;
        BufferBuilder bb = slotBuilders[slot];
        if (bb == null) {
            bb = new BufferBuilder(INITIAL_BUILDER_BYTES);
            slotBuilders[slot] = bb;
        }
        slotTypes[slot] = rt;
        bb.begin(mode, rt.format());
        return bb;
    }

    public CaptureResult endCapture() {
        List<CapturedSlice> slices = unsupported ? null : new ArrayList<>(usedSlots);
        long hash = 0xCBF29CE484222325L;

        try {
            for (int i = 0; i < usedSlots; i++) {
                RenderType rt = slotTypes[i];
                BufferBuilder bb = slotBuilders[i];
                if (rt == null || bb == null || !bb.building()) {
                    continue;
                }
                BufferBuilder.RenderedBuffer rb = null;
                try {
                    rb = bb.endOrDiscardIfEmpty();
                    if (rb != null && !unsupported) {
                        ByteBuffer vb = rb.vertexBuffer();
                        int len = vb.remaining();
                        BufferBuilder.DrawState ds = rb.drawState();
                        VertexFormat actualFmt = ds != null && ds.format() != null ? ds.format() : rt.format();
                        int vertexSize = actualFmt.getVertexSize();
                        int vertexCount = ds != null ? ds.vertexCount() : (vertexSize > 0 ? len / vertexSize : 0);
                        if (len > 0 && vertexSize > 0 && vertexCount > 0 && len == vertexCount * vertexSize) {
                            byte[] raw = new byte[len];
                            vb.get(raw);
                            slices.add(new CapturedSlice(rt, actualFmt, raw, vertexSize, vertexCount));
                            hash = mixHash(hash, rt.hashCode(), raw);
                        } else if (len > 0) {
                            unsupported = true;
                            rejectReason = "stride_mismatch";
                        }
                    }
                } finally {
                    if (rb != null) {
                        rb.release();
                    }
                }
            }
        } finally {
            discardActiveBuilders();
            usedSlots = 0;
        }

        if (unsupported || slices == null || slices.isEmpty()) {
            return new CaptureResult(List.of(), 0L, unsupported, rejectReason);
        }
        return new CaptureResult(slices, hash, false, null);
    }

    public void destroyAll() {
        resetFrameTypes();
        discardActiveBuilders();
        usedSlots = 0;
        for (int i = 0; i < MAX_RENDER_TYPES_PER_BER; i++) {
            slotBuilders[i] = null;
            slotTypes[i] = null;
        }
        unsupported = false;
        rejectReason = null;
    }

    private void discardActiveBuilders() {
        for (int i = 0; i < usedSlots; i++) {
            BufferBuilder bb = slotBuilders[i];
            if (bb != null && bb.building()) {
                try {
                    bb.discard();
                } catch (Throwable ignored) {}
            }
            slotTypes[i] = null;
        }
    }

    private static String detectUnsupportedReason(RenderType rt) {
        if (rt.isOutline()) return "isOutline";
        String s = rt.toString();
        if (s.contains("glint")) return "glint";
        if (s.contains("end_portal") || s.contains("end_gateway")) return "portal";
        if (s.contains("lightning") || s.contains("energy_swirl")) return "fx_shader";
        if (s.contains("crumbling")) return "crumbling";
        if (s.contains("water_mask")) return "water_mask";
        if (s.contains("lines") || s.contains("line_strip")) return "lines";
        if (s.contains("beacon_beam")) return "beacon_beam";
        if (rt.format().getVertexSize() <= 0) return "empty_fmt";
        return null;
    }

    private static long mixHash(long h, int rtHash, byte[] raw) {
        h ^= rtHash;
        h *= 0x100000001B3L;
        h ^= raw.length;
        h *= 0x100000001B3L;
        int i = 0;
        int limit = raw.length & ~7;
        for (; i < limit; i += 8) {
            long word = ((long) raw[i] & 0xFFL)
                    | (((long) raw[i + 1] & 0xFFL) << 8)
                    | (((long) raw[i + 2] & 0xFFL) << 16)
                    | (((long) raw[i + 3] & 0xFFL) << 24)
                    | (((long) raw[i + 4] & 0xFFL) << 32)
                    | (((long) raw[i + 5] & 0xFFL) << 40)
                    | (((long) raw[i + 6] & 0xFFL) << 48)
                    | (((long) raw[i + 7] & 0xFFL) << 56);
            h ^= word;
            h *= 0x9E3779B97F4A7C15L;
            h = Long.rotateLeft(h, 27);
        }
        for (; i < raw.length; i++) {
            h ^= (raw[i] & 0xFFL);
            h *= 0x100000001B3L;
        }
        return h;
    }
}
