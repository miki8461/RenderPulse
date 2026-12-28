package com.renderpulse.client.bercache;

import org.lwjgl.opengl.*;

/** One render-thread scope. Keep the GL snapshot independent of version-specific engine caches. */
abstract class BerGlState implements AutoCloseable {
    final int program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
    final int drawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
    final int readFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
    private final int vao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
    private final int vbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
    final int active = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
    // Diffuse, overlay, lightmap and (if different) the caller's active unit.
    final int[] textures = new int[active > GL13.GL_TEXTURE2 ? 4 : 3];
    private final int[] samplers = GL.getCapabilities().OpenGL33 || GL.getCapabilities().GL_ARB_sampler_objects
            ? new int[textures.length] : null;
    final int[] viewport = new int[4], mask = new int[4];
    final boolean discard = GL11.glIsEnabled(GL30.GL_RASTERIZER_DISCARD);
    final boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
    final boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
    final boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
    private final int cullMode = GL11.glGetInteger(GL11.GL_CULL_FACE_MODE);
    private final int winding = GL11.glGetInteger(GL11.GL_FRONT_FACE);
    final boolean depthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
    final int depthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
    final int srcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
    final int dstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
    final int srcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
    final int dstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
    private final int eqRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
    private final int eqA = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);

    BerGlState() {
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        GL11.glGetIntegerv(GL11.GL_COLOR_WRITEMASK, mask);
        try {
            for (int i = 0; i < textures.length; i++) {
                GL13.glActiveTexture(unit(i));
                textures[i] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                if (samplers != null) samplers[i] = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            }
        } finally {
            GL13.glActiveTexture(active);
        }
    }

    final int unit(int index) {
        return index < 3 ? GL13.GL_TEXTURE0 + index : active;
    }

    final boolean touchedGl() {
        return GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) != program
                || GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING) != drawFbo;
    }

    abstract void restoreEngineState(boolean programChanged, boolean bindingsChanged);

    @Override public final void close() {
        try {
            boolean changed = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) != program;
            restoreEngineState(changed, changed || GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING) != drawFbo
                    || GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING) != readFbo
                    || GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING) != vao
                    || GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING) != vbo);
        } finally {
            // Direct GL calls bypass engine caches. Enforce actual state, after any uploader reset.
            set(GL30.GL_RASTERIZER_DISCARD, discard);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readFbo);
            GL11.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            GL20.glUseProgram(program);
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL11.glDepthFunc(depthFunc);
            GL11.glDepthMask(depthMask);
            GL11.glCullFace(cullMode);
            GL11.glFrontFace(winding);
            restoreBlendAndMask();
            set(GL11.GL_DEPTH_TEST, depth);
            set(GL11.GL_CULL_FACE, cull);
            try {
                for (int i = 0; i < textures.length; i++) {
                    int unit = unit(i);
                    GL13.glActiveTexture(unit);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, textures[i]);
                    if (samplers != null) GL33.glBindSampler(unit - GL13.GL_TEXTURE0, samplers[i]);
                }
            } finally {
                GL13.glActiveTexture(active);
            }
        }
    }

    private void restoreBlendAndMask() {
        // Global setters also affect other draw buffers. Don't overwrite a shader pack's
        // independent MRT settings when the engine has already restored the queried state.
        if (GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB) != srcRgb || GL11.glGetInteger(GL14.GL_BLEND_DST_RGB) != dstRgb
                || GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA) != srcA || GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA) != dstA) {
            GL14.glBlendFuncSeparate(srcRgb, dstRgb, srcA, dstA);
        }
        if (GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB) != eqRgb || GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA) != eqA) {
            GL20.glBlendEquationSeparate(eqRgb, eqA);
        }
        if (GL11.glIsEnabled(GL11.GL_BLEND) != blend) set(GL11.GL_BLEND, blend);
        int[] current = new int[4];
        GL11.glGetIntegerv(GL11.GL_COLOR_WRITEMASK, current);
        if (!java.util.Arrays.equals(current, mask)) {
            GL11.glColorMask(mask[0] != 0, mask[1] != 0, mask[2] != 0, mask[3] != 0);
        }
    }

    private static void set(int cap, boolean enabled) {
        if (enabled) GL11.glEnable(cap); else GL11.glDisable(cap);
    }
}
