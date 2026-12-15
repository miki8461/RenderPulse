package com.renderpulse.client.gl;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.ShaderInstance;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;

/**
 * Captures the GL/RenderSystem state that RenderPulse passthrough and composite passes
 * override, so it can be restored exactly instead of being reset to assumed defaults.
 * Values are read from the GL context (not GlStateManager's cache) and written back through
 * RenderSystem so the cache ends up consistent with the restored GL state.
 */
public final class GlStateSnapshot {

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
    private int vertexArray;
    private int arrayBuffer;
    private int program;
    private ShaderInstance shader;
    private final float[] shaderColor = new float[4];

    public static GlStateSnapshot capture() {
        GlStateSnapshot s = new GlStateSnapshot();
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
        s.vertexArray = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        s.arrayBuffer = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        s.program = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
        s.shader = RenderSystem.getShader();
        System.arraycopy(RenderSystem.getShaderColor(), 0, s.shaderColor, 0, 4);
        return s;
    }

    public void restore() {
        GlStateManager._scissorBox(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
        if (scissorTest) {
            GlStateManager._enableScissorTest();
        } else {
            GlStateManager._disableScissorTest();
        }
        RenderSystem.colorMask(colorMaskR, colorMaskG, colorMaskB, colorMaskA);
        if (depthTest) {
            RenderSystem.enableDepthTest();
        } else {
            RenderSystem.disableDepthTest();
        }
        RenderSystem.depthMask(depthMask);
        RenderSystem.depthFunc(depthFunc);
        RenderSystem.clearDepth(clearDepth);
        if (blend) {
            RenderSystem.enableBlend();
        } else {
            RenderSystem.disableBlend();
        }
        RenderSystem.blendFuncSeparate(blendSrcRgb, blendDstRgb, blendSrcAlpha, blendDstAlpha);
        GL20.glBlendEquationSeparate(blendEquationRgb, blendEquationAlpha);
        if (cull) {
            RenderSystem.enableCull();
        } else {
            RenderSystem.disableCull();
        }
        GlStateManager._glBindVertexArray(vertexArray);
        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, arrayBuffer);
        GlStateManager._glUseProgram(program);
        ShaderInstance prevShader = shader;
        RenderSystem.setShader(() -> prevShader);
        RenderSystem.setShaderColor(shaderColor[0], shaderColor[1], shaderColor[2], shaderColor[3]);
    }
}
