package com.renderpulse.client.instancing;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.FloatBuffer;
import java.util.List;

/**
 * Holds GPU-resident static geometry (VBO + VAO) captured from a single BlockEntityRenderer call,
 * split into SubMeshes by texture so hundreds of identical BERs can be drawn via glDrawArraysInstanced.
 */
public final class CapturedMesh {

    // 12 floats per vertex: pos(3) + color(4) + uv(2) + normal(3) = 48 bytes
    public static final int FLOATS_PER_VERTEX = 12;
    public static final int STRIDE_BYTES = FLOATS_PER_VERTEX * Float.BYTES;

    public static final class SubMesh {
        public final ResourceLocation texture;
        public final int vao;
        public final int vbo;
        public final int vertexCount;

        public SubMesh(ResourceLocation texture, float[] vertexData, int vertexCount) {
            this.texture = texture;
            this.vertexCount = vertexCount;
            int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
            this.vao = GlStateManager._glGenVertexArrays();
            int buffer = 0;
            try {
                buffer = GlStateManager._glGenBuffers();
                this.vbo = buffer;
                try {
                    upload(vertexData);
                } finally {
                    try {
                        BufferUploader.reset();
                    } finally {
                        GlStateManager._glBindVertexArray(prevVao);
                        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
                    }
                }
            } catch (RuntimeException | Error failure) {
                GlStateManager._glDeleteVertexArrays(vao);
                if (buffer != 0) GlStateManager._glDeleteBuffers(buffer);
                throw failure;
            }
        }

        private void upload(float[] vertexData) {
            BufferUploader.reset();
            GlStateManager._glBindVertexArray(this.vao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, this.vbo);
            FloatBuffer buf = BufferUtils.createFloatBuffer(vertexData.length);
            buf.put(vertexData).flip();
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, buf, GL15.GL_STATIC_DRAW);

            // attr 0: pos (3f)
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, STRIDE_BYTES, 0);
            // attr 1: color (4f)
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 4, GL11.GL_FLOAT, false, STRIDE_BYTES, 3L * Float.BYTES);
            // attr 2: uv (2f)
            GL20.glEnableVertexAttribArray(2);
            GL20.glVertexAttribPointer(2, 2, GL11.GL_FLOAT, false, STRIDE_BYTES, 7L * Float.BYTES);
            // attr 3: normal (3f)
            GL20.glEnableVertexAttribArray(3);
            GL20.glVertexAttribPointer(3, 3, GL11.GL_FLOAT, false, STRIDE_BYTES, 9L * Float.BYTES);
        }

        public void destroy() {
            RenderSystem.assertOnRenderThread();
            GlStateManager._glDeleteVertexArrays(vao);
            GlStateManager._glDeleteBuffers(vbo);
        }
    }

    public final List<SubMesh> subMeshes;

    public CapturedMesh(List<SubMesh> subMeshes) {
        this.subMeshes = List.copyOf(subMeshes);
    }

    public void destroy() {
        for (SubMesh sm : subMeshes) {
            sm.destroy();
        }
    }
}
