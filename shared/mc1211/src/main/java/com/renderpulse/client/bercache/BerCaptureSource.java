package com.renderpulse.client.bercache;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * MC 1.21.1 MultiBufferSource capturer backed by a bounded pool of ByteBufferBuilders + MeshData
 * so Oculus/Iris extended vertex formats work natively across all mods without unbounded off-heap growth.
 */
public final class BerCaptureSource implements MultiBufferSource {

    public record CapturedSlice(RenderType renderType, VertexFormat format, byte[] vertexBytes, int vertexSize, int vertexCount) {}

    public record CaptureResult(List<CapturedSlice> slices, long contentHash, boolean unsupported, String rejectReason) {}

    private static final int INITIAL_BUILDER_BYTES = 4096;
    private static final int MAX_RENDER_TYPES_PER_BER = 12;

    private static final class NoopVertexConsumer implements VertexConsumer {
        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
    }

    private static final NoopVertexConsumer NOOP = new NoopVertexConsumer();

    private static final class PooledBuilder {
        final ByteBufferBuilder byteBuf = new ByteBufferBuilder(INITIAL_BUILDER_BYTES);
        BufferBuilder builder = null;
    }

    private final PooledBuilder[] slotBuilders = new PooledBuilder[MAX_RENDER_TYPES_PER_BER];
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
                PooledBuilder pb = slotBuilders[i];
                if (pb.builder == null) {
                    pb.byteBuf.clear();
                    pb.builder = new BufferBuilder(pb.byteBuf, mode, rt.format());
                }
                return pb.builder;
            }
        }

        if (usedSlots >= MAX_RENDER_TYPES_PER_BER) {
            unsupported = true;
            rejectReason = "too_many_rt";
            return NOOP;
        }
        int slot = usedSlots++;
        PooledBuilder pb = slotBuilders[slot];
        if (pb == null) {
            pb = new PooledBuilder();
            slotBuilders[slot] = pb;
        }
        slotTypes[slot] = rt;
        pb.byteBuf.clear();
        pb.builder = new BufferBuilder(pb.byteBuf, mode, rt.format());
        return pb.builder;
    }

    public CaptureResult endCapture() {
        List<CapturedSlice> slices = unsupported ? null : new ArrayList<>(usedSlots);
        long hash = 0xCBF29CE484222325L;

        try {
            for (int i = 0; i < usedSlots; i++) {
                RenderType rt = slotTypes[i];
                PooledBuilder pb = slotBuilders[i];
                if (rt == null || pb == null || pb.builder == null) {
                    continue;
                }
                MeshData mesh = null;
                try {
                    mesh = pb.builder.build();
                    pb.builder = null;
                    if (mesh != null && !unsupported) {
                        ByteBuffer vb = mesh.vertexBuffer();
                        int len = vb.remaining();
                        MeshData.DrawState ds = mesh.drawState();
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
                    pb.builder = null;
                    if (mesh != null) {
                        mesh.close();
                    }
                    pb.byteBuf.clear();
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
            PooledBuilder pb = slotBuilders[i];
            if (pb != null) {
                pb.byteBuf.close();
                slotBuilders[i] = null;
            }
            slotTypes[i] = null;
        }
        unsupported = false;
        rejectReason = null;
    }

    private void discardActiveBuilders() {
        for (int i = 0; i < usedSlots; i++) {
            PooledBuilder pb = slotBuilders[i];
            if (pb != null) {
                if (pb.builder != null) {
                    try {
                        pb.byteBuf.discard();
                    } catch (Throwable ignored) {}
                    pb.builder = null;
                }
                pb.byteBuf.clear();
            }
            slotTypes[i] = null;
        }
    }

    private static String detectUnsupportedReason(RenderType rt) {
        if (rt.isOutline()) return "isOutline";
        String s = rt.toString();
        if (s.contains("glint")) return "glint";
        if (s.contains("crumbling")) return "crumbling";
        if (s.contains("water_mask")) return "water_mask";
        if (s.contains("lines") || s.contains("line_strip")) return "lines";
        if (s.contains("beacon_beam")) return "beacon_beam";
        if (s.contains("end_portal") || s.contains("end_gateway")) return "portal";
        if (s.contains("lightning") || s.contains("energy_swirl")) return "fx_shader";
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
