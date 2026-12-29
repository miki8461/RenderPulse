package com.renderpulse.client.bercache;

import org.lwjgl.opengl.*;

/** One render-thread scope. Keep the GL snapshot independent of version-specific engine caches. */
abstract class BerGlState implements AutoCloseable {
    final int program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
    final int drawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
    final int readFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
    private final int vao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
    private final int vbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
    // ShaderInstance.clear can touch more than just diffuse, overlay and lightmap.
    static final int ENGINE_UNITS = 12;
    private final int active = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
    final int engineUnit;
    final int[] textures = new int[active >= GL13.GL_TEXTURE0 + ENGINE_UNITS ? ENGINE_UNITS + 1 : ENGINE_UNITS];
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

    private final GLCapabilities caps = GL.getCapabilities();
    private final boolean indexedBlend = caps.OpenGL40 || caps.GL_ARB_draw_buffers_blend;
    private final SecondaryTarget[] shadowTargets;

    BerGlState(boolean shadow, int cachedUnit) {
        // The engine's unit and GL_ACTIVE_TEXTURE can legitimately differ under Iris.
        engineUnit = cachedUnit >= GL13.GL_TEXTURE0 && cachedUnit < GL13.GL_TEXTURE0 + ENGINE_UNITS
                ? cachedUnit : GL13.GL_TEXTURE0;
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        GL11.glGetIntegerv(GL11.GL_COLOR_WRITEMASK, mask);
        // A shadow RenderType can itself change global blend state before close(). Save
        // only live outputs here, once per nonempty shadow pass, never per captured BER.
        shadowTargets = shadow && drawFbo != 0 ? new SecondaryTarget[GL11.glGetInteger(GL20.GL_MAX_DRAW_BUFFERS)] : null;
        if (shadowTargets != null) {
            for (int i = 1; i < shadowTargets.length; i++) {
                if (GL11.glGetInteger(GL20.GL_DRAW_BUFFER0 + i) != GL11.GL_NONE) {
                    shadowTargets[i] = new SecondaryTarget(i, indexedBlend, true, true);
                }
            }
        }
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
        return index < ENGINE_UNITS ? GL13.GL_TEXTURE0 + index : active;
    }

    final boolean touchedGl() {
        return GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) != program
                || GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING) != drawFbo;
    }

    abstract void restoreEngineState(boolean programChanged, boolean bindingsChanged);
    abstract void restoreEngineTextures();
    abstract void restoreEngineBlend(boolean factors, boolean enabled, boolean writes);

    @Override public final void close() {
        try {
            restoreBindingsAndRaster();
        } finally {
            try {
                restoreBlendAndMask();
            } finally {
                restoreTextures();
            }
        }
    }

    private void restoreBindingsAndRaster() {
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
            set(GL11.GL_DEPTH_TEST, depth);
            set(GL11.GL_CULL_FACE, cull);
        }
    }

    private void restoreTextures() {
        try {
            // Force the first unit even if Mojang already believes it is selected.
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            restoreEngineTextures();
        } finally {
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
        // Mojang's setters are global. Only synchronize fields which actually changed,
        // and protect every other index (including inactive ones) against that write.
        boolean factors = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB) != srcRgb || GL11.glGetInteger(GL14.GL_BLEND_DST_RGB) != dstRgb
                || GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA) != srcA || GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA) != dstA;
        boolean enabled = GL11.glIsEnabled(GL11.GL_BLEND) != blend;
        int[] current = new int[4];
        GL11.glGetIntegerv(GL11.GL_COLOR_WRITEMASK, current);
        boolean writes = !java.util.Arrays.equals(current, mask);
        SecondaryTarget[] targets = shadowTargets;
        if ((factors && indexedBlend) || enabled || writes) {
            if (targets == null) targets = new SecondaryTarget[GL11.glGetInteger(GL20.GL_MAX_DRAW_BUFFERS)];
            for (int i = 1; i < targets.length; i++) {
                if (targets[i] == null) targets[i] = new SecondaryTarget(i, factors && indexedBlend, enabled, writes);
            }
        }
        try {
            if (factors || enabled || writes) restoreEngineBlend(factors, enabled, writes);
        } finally {
            // Enforce the hardware result even if a cached engine setter was a no-op.
            if (factors) setFactors(0, srcRgb, dstRgb, srcA, dstA);
            if (enabled) setBlend(0, blend);
            if (writes) setMask(0, mask);
            if (targets != null) {
                for (int i = 1; i < targets.length; i++) {
                    if (targets[i] != null) targets[i].restore(i);
                }
            }
        }
        // Blend equations have no Mojang cache in these versions.
        if (GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB) != eqRgb || GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA) != eqA) {
            if (caps.OpenGL40) GL40.glBlendEquationSeparatei(0, eqRgb, eqA);
            else if (indexedBlend) ARBDrawBuffersBlend.glBlendEquationSeparateiARB(0, eqRgb, eqA);
            else GL20.glBlendEquationSeparate(eqRgb, eqA);
        }
    }

    private final class SecondaryTarget {
        private final int[] factors, writes;
        private final boolean saveEnable, enabled;

        SecondaryTarget(int index, boolean saveFactors, boolean saveEnable, boolean saveWrites) {
            factors = saveFactors ? new int[] {
                    GL30.glGetIntegeri(GL14.GL_BLEND_SRC_RGB, index), GL30.glGetIntegeri(GL14.GL_BLEND_DST_RGB, index),
                    GL30.glGetIntegeri(GL14.GL_BLEND_SRC_ALPHA, index), GL30.glGetIntegeri(GL14.GL_BLEND_DST_ALPHA, index)
            } : null;
            this.saveEnable = saveEnable;
            enabled = saveEnable && GL30.glIsEnabledi(GL11.GL_BLEND, index);
            writes = saveWrites ? new int[4] : null;
            if (saveWrites) GL30.glGetIntegeri_v(GL11.GL_COLOR_WRITEMASK, index, writes);
        }

        void restore(int index) {
            if (factors != null) setFactors(index, factors[0], factors[1], factors[2], factors[3]);
            if (saveEnable) setBlend(index, enabled);
            if (writes != null) setMask(index, writes);
        }
    }

    private void setFactors(int index, int src, int dst, int srcAlpha, int dstAlpha) {
        if (caps.OpenGL40) GL40.glBlendFuncSeparatei(index, src, dst, srcAlpha, dstAlpha);
        else if (indexedBlend) ARBDrawBuffersBlend.glBlendFuncSeparateiARB(index, src, dst, srcAlpha, dstAlpha);
        else GL14.glBlendFuncSeparate(src, dst, srcAlpha, dstAlpha); // No independent factors exist.
    }

    private static void setBlend(int index, boolean enabled) {
        if (enabled) GL30.glEnablei(GL11.GL_BLEND, index); else GL30.glDisablei(GL11.GL_BLEND, index);
    }

    private static void setMask(int index, int[] mask) {
        GL30.glColorMaski(index, mask[0] != 0, mask[1] != 0, mask[2] != 0, mask[3] != 0);
    }

    private static void set(int cap, boolean enabled) {
        if (enabled) GL11.glEnable(cap); else GL11.glDisable(cap);
    }
}
