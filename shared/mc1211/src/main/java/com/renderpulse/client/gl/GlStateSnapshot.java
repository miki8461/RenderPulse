package com.renderpulse.client.gl;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import net.minecraft.client.renderer.ShaderInstance;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/**
 * Captures the GL/RenderSystem state that the live HUD passthrough hooks
 * (vignette/Xaero/crosshair/YSM) override, so it can be restored exactly instead of being reset to assumed defaults.
 *
 * <p>Deliberately does NOT capture/restore the VAO, array buffer or program bindings:
 * those belong to {@link BufferUploader}'s immediate-buffer cache, and rebinding a saved
 * VAO behind its back desyncs {@code lastImmediateBuffer} (the next HUD draw with the
 * same vertex format would skip its bind and draw on VAO 0 / a stale VAO). Restore
 * instead invalidates that cache and unbinds, forcing the next draw to rebind.
 *
 * <p>Instances are pooled (render thread only) so the per-frame hooks allocate nothing.
 * Restore force-writes through GlStateManager's Java-side caches (toggle-then-set), so
 * state changed by code that bypassed GlStateManager is still actually written back.
 */
public final class GlStateSnapshot {

    private static final ArrayDeque<GlStateSnapshot> POOL = new ArrayDeque<>(4);

    private boolean scissorTest;
    private final int[] scissorBox = new int[4];
    private boolean colorMaskR;
    private boolean colorMaskG;
    private boolean colorMaskB;
    private boolean colorMaskA;
    private boolean depthTest;
    private boolean depthMask;
    private int depthFunc;
    private double clearDepth;
    private boolean blend;
    private int blendSrcRgb;
    private int blendDstRgb;
    private int blendSrcAlpha;
    private int blendDstAlpha;
    private int blendEquationRgb;
    private int blendEquationAlpha;
    private boolean cull;
    private ShaderInstance shader;
    private final float[] shaderColor = new float[4];

    private GlStateSnapshot() {
    }

    public static GlStateSnapshot capture() {
        GlStateSnapshot s = POOL.pollFirst();
        if (s == null) {
            s = new GlStateSnapshot();
        }
        s.scissorTest = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, s.scissorBox);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer mask = stack.malloc(4);
            GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, mask);
            s.colorMaskR = mask.get(0) != 0;
            s.colorMaskG = mask.get(1) != 0;
            s.colorMaskB = mask.get(2) != 0;
            s.colorMaskA = mask.get(3) != 0;
        }
        s.depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        s.depthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        s.depthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        s.clearDepth = GL11.glGetDouble(GL11.GL_DEPTH_CLEAR_VALUE);
        s.blend = GL11.glIsEnabled(GL11.GL_BLEND);
        s.blendSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        s.blendDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        s.blendSrcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        s.blendDstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        s.blendEquationRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
        s.blendEquationAlpha = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
        s.cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        s.shader = RenderSystem.getShader();
        System.arraycopy(RenderSystem.getShaderColor(), 0, s.shaderColor, 0, 4);
        return s;
    }

    public void restore() {
        // VAO/VBO belong to BufferUploader's cache; never rebind a saved one behind it.
        BufferUploader.invalidate();
        GlStateManager._glBindVertexArray(0);
        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

        GL11.glScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
        GlStateManager._scissorBox(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
        forceBoolean(scissorTest, GlStateManager::_enableScissorTest, GlStateManager::_disableScissorTest);

        // Toggle-then-set: guarantees a real GL write even if GlStateManager's cache
        // already equals the target while the actual GL state was changed externally.
        RenderSystem.colorMask(!colorMaskR, !colorMaskG, !colorMaskB, !colorMaskA);
        RenderSystem.colorMask(colorMaskR, colorMaskG, colorMaskB, colorMaskA);

        forceBoolean(depthTest, RenderSystem::enableDepthTest, RenderSystem::disableDepthTest);
        RenderSystem.depthMask(!depthMask);
        RenderSystem.depthMask(depthMask);
        RenderSystem.depthFunc(depthFunc == GL11.GL_NEVER ? GL11.GL_ALWAYS : GL11.GL_NEVER);
        RenderSystem.depthFunc(depthFunc);
        RenderSystem.clearDepth(clearDepth);

        forceBoolean(blend, RenderSystem::enableBlend, RenderSystem::disableBlend);
        RenderSystem.blendFuncSeparate(GL11.GL_ONE, GL11.GL_ZERO, GL11.GL_ONE, GL11.GL_ZERO);
        RenderSystem.blendFuncSeparate(blendSrcRgb, blendDstRgb, blendSrcAlpha, blendDstAlpha);
        GL20.glBlendEquationSeparate(blendEquationRgb, blendEquationAlpha);

        forceBoolean(cull, RenderSystem::enableCull, RenderSystem::disableCull);

        ShaderInstance prevShader = shader;
        RenderSystem.setShader(() -> prevShader);
        // Unconditional: a hook may leave its own program bound (e.g. YSM's
        // ShaderInstance.clear() path, vignette's position-tex program) while
        // RenderSystem's shader field points elsewhere. Unbinding forces the
        // next drawWithShader()/apply() to rebind instead of silently drawing
        // with the hook's leftover program.
        GlStateManager._glUseProgram(0);
        RenderSystem.setShaderColor(shaderColor[0], shaderColor[1], shaderColor[2], shaderColor[3]);

        shader = null;
        if (POOL.size() < 4) {
            POOL.offerFirst(this);
        }
    }

    private static void forceBoolean(boolean value, Runnable enable, Runnable disable) {
        if (value) {
            disable.run();
            enable.run();
        } else {
            enable.run();
            disable.run();
        }
    }
}
