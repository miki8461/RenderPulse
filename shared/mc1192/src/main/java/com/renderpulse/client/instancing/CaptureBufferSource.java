package com.renderpulse.client.instancing;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Captures standard MultiBufferSource vertex submissions from a BlockEntityRenderer
 * and converts quads/triangles into GPU-ready SubMeshes grouped by texture.
 * Rejects translucent, glint, additive, or non-QUADS/TRIANGLES render types so
 * animated/glowing BERs cleanly fall back to vanilla rendering.
 */
public final class CaptureBufferSource implements MultiBufferSource {

    private static final int MAX_COLLECTORS = 12;
    private static final int MAX_SUB_MESHES = 8;
    private static final int MAX_VERTICES = 65_536;
    private static final int MAX_EXPANDED_BYTES = 4 * 1024 * 1024;
    private final Map<ResourceLocation, VertexCollector> collectors = new LinkedHashMap<>();
    private int vertexCount, expandedBytes;
    private boolean unsupported = false;

    private static final VertexConsumer NOOP_CONSUMER = new VertexConsumer() {
        @Override public VertexConsumer vertex(double x, double y, double z) { return this; }
        @Override public VertexConsumer color(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer uv(float u, float v) { return this; }
        @Override public VertexConsumer overlayCoords(int u, int v) { return this; }
        @Override public VertexConsumer uv2(int u, int v) { return this; }
        @Override public VertexConsumer normal(float x, float y, float z) { return this; }
        @Override public void endVertex() {}
        @Override public void defaultColor(int r, int g, int b, int a) {}
        @Override public void unsetDefaultColor() {}
    };

    @Override
    public VertexConsumer getBuffer(RenderType renderType) {
        if (unsupported) {
            return NOOP_CONSUMER;
        }
        VertexFormat.Mode mode = renderType.mode();
        if (mode != VertexFormat.Mode.QUADS && mode != VertexFormat.Mode.TRIANGLES) {
            return reject();
        }
        if (renderType.isOutline() || renderType == RenderType.translucent()) return reject();
        ResourceLocation tex;
        if (renderType == RenderType.solid() || renderType == RenderType.cutout() || renderType == RenderType.cutoutMipped()) {
            tex = net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS;
        } else {
            // No common texture accessor for arbitrary composite or shader-wrapped types.
            String rtStr = renderType.toString();
            if (rtStr.contains("translucent_transparency") || rtStr.contains("additive_transparency")
                    || rtStr.contains("glint") || rtStr.contains("no_texture")) return reject();
            tex = extractTexture(rtStr);
        }
        if (tex == null) {
            return reject();
        }
        VertexCollector existing = collectors.get(tex);
        if (existing != null) {
            if (existing.mode != mode) {
                return reject();
            }
            return existing;
        }
        if (collectors.size() >= MAX_COLLECTORS) return reject();
        VertexCollector created = new VertexCollector(mode);
        collectors.put(tex, created);
        return created;
    }

    private VertexConsumer reject() {
        unsupported = true;
        for (VertexCollector vc : collectors.values()) vc.vertices.clear();
        collectors.clear();
        return NOOP_CONSUMER;
    }

    private boolean reserveVertex(VertexFormat.Mode mode) {
        if (unsupported) return false; // A previously returned consumer may still be in use.
        // A quad produces six output vertices from four input vertices.
        int bytes = mode == VertexFormat.Mode.QUADS ? CapturedMesh.STRIDE_BYTES * 6 / 4 : CapturedMesh.STRIDE_BYTES;
        if (vertexCount >= MAX_VERTICES || bytes > MAX_EXPANDED_BYTES - expandedBytes) {
            reject();
            return false;
        }
        vertexCount++;
        expandedBytes += bytes;
        return true;
    }

    public CapturedMesh buildMesh() {
        if (unsupported) return null;
        List<CapturedMesh.SubMesh> meshes = new ArrayList<>(MAX_SUB_MESHES);
        CapturedMesh result = null;
        try {
            for (Map.Entry<ResourceLocation, VertexCollector> e : collectors.entrySet()) {
                float[] tris = e.getValue().toTriangleArray();
                int triVertCount = tris.length / CapturedMesh.FLOATS_PER_VERTEX;
                if (triVertCount == 0) continue;
                if (meshes.size() >= MAX_SUB_MESHES) {
                    reject();
                    return null;
                }
                meshes.add(new CapturedMesh.SubMesh(e.getKey(), tris, triVertCount));
            }
            if (!meshes.isEmpty()) result = new CapturedMesh(meshes);
            return result;
        } finally {
            if (result == null) for (CapturedMesh.SubMesh sm : meshes) sm.destroy();
        }
    }

    private static ResourceLocation extractTexture(String rtStr) {
        int optIdx = rtStr.indexOf("texture[Optional[");
        if (optIdx >= 0) {
            int start = optIdx + "texture[Optional[".length();
            int end = rtStr.indexOf(']', start);
            if (end > start) {
                return ResourceLocation.tryParse(rtStr.substring(start, end).trim());
            }
        }
        int idx = rtStr.indexOf("texture[");
        if (idx >= 0) {
            int start = idx + "texture[".length();
            int comma = rtStr.indexOf(',', start);
            int bracket = rtStr.indexOf(']', start);
            int end = (comma >= 0 && (bracket < 0 || comma < bracket)) ? comma : bracket;
            if (end > start) {
                String loc = rtStr.substring(start, end).trim();
                if (loc.startsWith("Optional[") && loc.endsWith("]")) {
                    loc = loc.substring(9, loc.length() - 1).trim();
                }
                return ResourceLocation.tryParse(loc);
            }
        }
        return null;
    }

    private final class VertexCollector implements VertexConsumer {
        final VertexFormat.Mode mode;
        private final List<float[]> vertices = new ArrayList<>(256);
        private float x, y, z, r = 1f, g = 1f, b = 1f, a = 1f, u, v, nx = 0f, ny = 1f, nz = 0f;
        private boolean hasDefaultColor = false;
        private boolean colorSet = false;
        private float defR = 1f, defG = 1f, defB = 1f, defA = 1f;

        VertexCollector(VertexFormat.Mode mode) {
            this.mode = mode;
        }

        @Override public VertexConsumer vertex(double x, double y, double z) { this.x = (float) x; this.y = (float) y; this.z = (float) z; return this; }
        @Override public VertexConsumer color(int r, int g, int b, int a) {
            this.r = r / 255f; this.g = g / 255f; this.b = b / 255f; this.a = a / 255f;
            this.colorSet = true;
            return this;
        }
        @Override public VertexConsumer uv(float u, float v) { this.u = u; this.v = v; return this; }
        @Override public VertexConsumer overlayCoords(int u, int v) { return this; }
        @Override public VertexConsumer uv2(int u, int v) { return this; }
        @Override public VertexConsumer normal(float x, float y, float z) { this.nx = x; this.ny = y; this.nz = z; return this; }

        @Override
        public void endVertex() {
            if (!reserveVertex(mode)) return;
            float vr = colorSet ? r : (hasDefaultColor ? defR : 1f);
            float vg = colorSet ? g : (hasDefaultColor ? defG : 1f);
            float vb = colorSet ? b : (hasDefaultColor ? defB : 1f);
            float va = colorSet ? a : (hasDefaultColor ? defA : 1f);
            vertices.add(new float[]{x, y, z, vr, vg, vb, va, u, v, nx, ny, nz});
            r = g = b = a = 1f;
            colorSet = false;
            nx = 0f; ny = 1f; nz = 0f;
        }

        @Override
        public void defaultColor(int r, int g, int b, int a) {
            this.hasDefaultColor = true;
            this.defR = r / 255f;
            this.defG = g / 255f;
            this.defB = b / 255f;
            this.defA = a / 255f;
        }

        @Override
        public void unsetDefaultColor() {
            this.hasDefaultColor = false;
            this.defR = this.defG = this.defB = this.defA = 1f;
        }

        float[] toTriangleArray() {
            if (mode == VertexFormat.Mode.TRIANGLES) {
                int numTris = vertices.size() / 3;
                float[] out = new float[numTris * 3 * CapturedMesh.FLOATS_PER_VERTEX];
                int p = 0;
                for (int i = 0; i < numTris * 3; i++) {
                    System.arraycopy(vertices.get(i), 0, out, p, 12);
                    p += 12;
                }
                return out;
            }
            int numQuads = vertices.size() / 4;
            float[] out = new float[numQuads * 6 * CapturedMesh.FLOATS_PER_VERTEX];
            int p = 0;
            for (int q = 0; q < numQuads; q++) {
                float[] v0 = vertices.get(q * 4);
                float[] v1 = vertices.get(q * 4 + 1);
                float[] v2 = vertices.get(q * 4 + 2);
                float[] v3 = vertices.get(q * 4 + 3);
                System.arraycopy(v0, 0, out, p, 12); p += 12;
                System.arraycopy(v1, 0, out, p, 12); p += 12;
                System.arraycopy(v2, 0, out, p, 12); p += 12;
                System.arraycopy(v0, 0, out, p, 12); p += 12;
                System.arraycopy(v2, 0, out, p, 12); p += 12;
                System.arraycopy(v3, 0, out, p, 12); p += 12;
            }
            return out;
        }
    }
}
