package com.renderpulse.client.particle;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.RenderPassContext;
import com.renderpulse.client.gl.PersistentRingBuffer;
import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.platform.RenderPulsePlatform;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.joml.Matrix4f;
import org.joml.Vector3fc;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL33;

import java.nio.FloatBuffer;
import java.util.Arrays;

/**
 * OpenGL 3.3 Core + GL 4.4/ARB PersistentRingBuffer GPU-Instanced Particle Renderer for MC 1.21.11.
 * Intercepts standard billboard SingleQuadParticles during ParticleEngine.extract without CPU
 * quad expansion and draws opaque + translucent batches via glDrawArraysInstanced.
 */
public final class GpuParticleRenderer {

    public static final int FLOATS_PER_PARTICLE = 16;
    private static final int STRIDE_BYTES = FLOATS_PER_PARTICLE * Float.BYTES;
    private static final int MAX_PARTICLES = 65_536;

    private static final String VERT_SRC = """
            #version 330 core
            layout(location = 0) in vec4 inPosSize;
            layout(location = 1) in vec4 inUvRect;
            layout(location = 2) in vec4 inColor;
            layout(location = 3) in vec4 inRollLight;

            uniform mat4 uView;
            uniform mat4 uProj;
            uniform vec3 uCamRight;
            uniform vec3 uCamUp;

            out vec2 vUv;
            out vec4 vColor;
            out vec2 vLightUv;
            out float vLit;

            const vec2 CORNERS[6] = vec2[6](
                vec2(-1.0, -1.0),
                vec2(-1.0,  1.0),
                vec2( 1.0,  1.0),
                vec2(-1.0, -1.0),
                vec2( 1.0,  1.0),
                vec2( 1.0, -1.0)
            );

            void main() {
                vec2 c = CORNERS[gl_VertexID];
                float roll = inRollLight.x;
                vec2 rc = c;
                if (roll != 0.0) {
                    float s = sin(roll);
                    float cs = cos(roll);
                    rc = vec2(c.x * cs - c.y * s, c.x * s + c.y * cs);
                }

                vec3 worldRel = inPosSize.xyz + (uCamRight * rc.x + uCamUp * rc.y) * inPosSize.w;
                gl_Position = uProj * uView * vec4(worldRel, 1.0);

                float u = (c.x < 0.0) ? inUvRect.z : inUvRect.x;
                float v = (c.y < 0.0) ? inUvRect.w : inUvRect.y;
                vUv = vec2(u, v);
                vColor = inColor;
                vLightUv = (inRollLight.yz * 15.0 + 0.5) / 16.0;
                vLit = inRollLight.w;
            }
            """;

    private static final String FRAG_SRC = """
            #version 330 core
            in vec2 vUv;
            in vec4 vColor;
            in vec2 vLightUv;
            in float vLit;
            out vec4 fragColor;

            uniform sampler2D uAtlas;
            uniform sampler2D uLightmap;
            uniform float uAlphaCutoff;

            void main() {
                vec4 tex = texture(uAtlas, vUv) * vColor;
                if (tex.a < uAlphaCutoff) discard;
                vec3 lm = (vLit > 0.5) ? vec3(1.0) : texture(uLightmap, vLightUv).rgb;
                fragColor = vec4(tex.rgb * lm, tex.a);
            }
            """;

    private static final class ParticleBatch {
        float[] data = new float[1024 * FLOATS_PER_PARTICLE];
        int floatCount = 0;

        void add(
                float rx, float ry, float rz, float size,
                float u0, float v0, float u1, float v1,
                float r, float g, float b, float a,
                float roll, float blockL, float skyL, float litFlag
        ) {
            if (floatCount / FLOATS_PER_PARTICLE >= MAX_PARTICLES) {
                return;
            }
            if (floatCount + FLOATS_PER_PARTICLE > data.length) {
                int nextLength = Math.min(data.length * 2, MAX_PARTICLES * FLOATS_PER_PARTICLE);
                data = Arrays.copyOf(data, nextLength);
            }
            int i = floatCount;
            data[i] = rx;
            data[i + 1] = ry;
            data[i + 2] = rz;
            data[i + 3] = size;
            data[i + 4] = u0;
            data[i + 5] = v0;
            data[i + 6] = u1;
            data[i + 7] = v1;
            data[i + 8] = r;
            data[i + 9] = g;
            data[i + 10] = b;
            data[i + 11] = a;
            data[i + 12] = roll;
            data[i + 13] = blockL;
            data[i + 14] = skyL;
            data[i + 15] = litFlag;
            floatCount += FLOATS_PER_PARTICLE;
        }

        int particleCount() { return floatCount / FLOATS_PER_PARTICLE; }
        void clear() { floatCount = 0; }
    }

    private static final ParticleBatch OPAQUE_BATCH = new ParticleBatch();
    private static final ParticleBatch TRANSLUCENT_BATCH = new ParticleBatch();
    private static final PersistentRingBuffer RING_BUFFER = new PersistentRingBuffer(4 * 1024 * 1024);
    private static final FloatBuffer MAT_BUF = BufferUtils.createFloatBuffer(16);
    private static final Matrix4f FRAME_VIEW = new Matrix4f();
    private static final Matrix4f FRAME_PROJ = new Matrix4f();

    private static int prog = 0;
    private static int vao = 0;
    private static int targetFbo = 0;
    private static int targetFboColorTex = 0;
    private static int targetFboDepthTex = 0;

    private static int uView = -1, uProj = -1, uCamRight = -1, uCamUp = -1;
    private static int uAtlas = -1, uLightmap = -1, uAlphaCutoff = -1;

    private static boolean initialized = false;
    private static boolean disabled = false;
    private static boolean capturing = false;
    private static boolean frameMatricesReady = false;
    private static boolean loggedActive = false;

    private static volatile int lastParticlesCount = 0;
    private static volatile int lastDrawCount = 0;

    private GpuParticleRenderer() {}

    public static int getLastParticlesCount() { return lastParticlesCount; }
    public static int getLastDrawCount() { return lastDrawCount; }
    public static boolean isPersistentActive() { return RING_BUFFER.isPersistentActive(); }

    public static boolean isEnabled() {
        return !disabled
                && RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.enableParticleThinning
                && !RenderPulsePlatform.isVulkanModPresent()
                && RenderPulsePlatform.getExternalParticleRendererMod() == null
                && !OculusCompat.isShaderPackInUse()
                && !RenderPassContext.isNestedOrPortalPass();
    }

    public static boolean isCapturing() {
        Minecraft mc = Minecraft.getInstance();
        return capturing && frameMatricesReady && mc != null && mc.isSameThread() && isEnabled();
    }

    public static void onLevelRenderStart(Matrix4f viewMat, Matrix4f projMat) {
        OPAQUE_BATCH.clear();
        TRANSLUCENT_BATCH.clear();
        capturing = false;
        if (viewMat != null && projMat != null && isEnabled() && ensureInitialized()) {
            FRAME_VIEW.set(viewMat);
            FRAME_PROJ.set(projMat);
            RING_BUFFER.beginFrame();
            frameMatricesReady = true;
        } else {
            frameMatricesReady = false;
            lastParticlesCount = 0;
            lastDrawCount = 0;
        }
    }

    public static void beginExtract() {
        Minecraft mc = Minecraft.getInstance();
        capturing = frameMatricesReady && mc != null && mc.isSameThread() && isEnabled();
    }

    public static void endExtract() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && !mc.isSameThread()) return;
        capturing = false;
    }

    public static void submitParticle(
            boolean translucent,
            float rx, float ry, float rz, float size,
            float u0, float v0, float u1, float v1,
            float r, float g, float b, float a,
            float roll, float blockL, float skyL, float litFlag
    ) {
        if (!isCapturing()) return;
        if (!Float.isFinite(rx) || !Float.isFinite(ry) || !Float.isFinite(rz)
                || !Float.isFinite(size) || !Float.isFinite(u0) || !Float.isFinite(v0)
                || !Float.isFinite(u1) || !Float.isFinite(v1) || !Float.isFinite(r)
                || !Float.isFinite(g) || !Float.isFinite(b) || !Float.isFinite(a)
                || !Float.isFinite(roll) || !Float.isFinite(blockL)
                || !Float.isFinite(skyL) || !Float.isFinite(litFlag)) {
            return;
        }
        if (translucent) {
            TRANSLUCENT_BATCH.add(rx, ry, rz, size, u0, v0, u1, v1, r, g, b, a, roll, blockL, skyL, litFlag);
        } else {
            OPAQUE_BATCH.add(rx, ry, rz, size, u0, v0, u1, v1, r, g, b, a, roll, blockL, skyL, litFlag);
        }
    }

    public static void flushParticlePass(Camera camera) {
        capturing = false;
        int opaqueCount = OPAQUE_BATCH.particleCount();
        int transCount = TRANSLUCENT_BATCH.particleCount();
        int totalCount = opaqueCount + transCount;
        if (totalCount == 0 || !frameMatricesReady || !isEnabled() || camera == null) {
            OPAQUE_BATCH.clear();
            TRANSLUCENT_BATCH.clear();
            lastParticlesCount = 0;
            lastDrawCount = 0;
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.getMainRenderTarget();
        if (target == null || target.width <= 0 || target.height <= 0) {
            OPAQUE_BATCH.clear();
            TRANSLUCENT_BATCH.clear();
            return;
        }
        int colorTexId = extractGlId(target.getColorTexture());
        int depthTexId = extractGlId(target.getDepthTexture());
        AbstractTexture atlasTex = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_PARTICLES);
        int atlasId = (atlasTex != null) ? extractGlId(atlasTex.getTexture()) : 0;
        int lightmapId = (mc.gameRenderer.lightTexture() != null && mc.gameRenderer.lightTexture().getTextureView() != null)
                ? extractGlId(mc.gameRenderer.lightTexture().getTextureView().texture()) : 0;
        if (colorTexId <= 0 || depthTexId <= 0 || atlasId <= 0 || lightmapId <= 0) {
            OPAQUE_BATCH.clear();
            TRANSLUCENT_BATCH.clear();
            return;
        }

        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        int prevTex1 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler1 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        boolean prevSrgb = GL11.glIsEnabled(GL30.GL_FRAMEBUFFER_SRGB);
        boolean prevStencil = GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
        int[] mask = new int[4];
        GL11.glGetIntegerv(GL11.GL_COLOR_WRITEMASK, mask);
        int prevDepthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        int[] prevScissorBox = new int[4];
        GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevScissorBox);
        int prevBlendSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        int prevBlendDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        int prevBlendSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        int prevBlendDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        int prevBlendEqRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
        int prevBlendEqA = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
        boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int[] prevViewport = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);

        int draws = 0;
        int drawn = 0;
        try {
            int fbo = getOrBindTargetFbo(colorTexId, depthTexId);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            GL11.glViewport(0, 0, target.width, target.height);

            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(GL11.GL_LEQUAL);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glColorMask(true, true, true, true);

            GL20.glUseProgram(prog);
            GL30.glBindVertexArray(vao);

            MAT_BUF.clear();
            FRAME_VIEW.get(MAT_BUF);
            MAT_BUF.rewind();
            GL20.glUniformMatrix4fv(uView, false, MAT_BUF);

            MAT_BUF.clear();
            FRAME_PROJ.get(MAT_BUF);
            MAT_BUF.rewind();
            GL20.glUniformMatrix4fv(uProj, false, MAT_BUF);

            Vector3fc left = camera.leftVector();
            Vector3fc up = camera.upVector();
            GL20.glUniform3f(uCamRight, -left.x(), -left.y(), -left.z());
            GL20.glUniform3f(uCamUp, up.x(), up.y(), up.z());

            GL33.glBindSampler(0, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, atlasId);
            GL20.glUniform1i(uAtlas, 0);

            GL33.glBindSampler(1, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, lightmapId);
            GL20.glUniform1i(uLightmap, 1);

            if (opaqueCount > 0) {
                GL11.glDisable(GL11.GL_BLEND);
                GL11.glDepthMask(true);
                GL20.glUniform1f(uAlphaCutoff, 0.1f);
                if (drawBatch(OPAQUE_BATCH)) {
                    drawn += opaqueCount;
                    draws++;
                }
            }
            if (transCount > 0) {
                GL11.glEnable(GL11.GL_BLEND);
                GL20.glBlendEquationSeparate(GL14.GL_FUNC_ADD, GL14.GL_FUNC_ADD);
                GL14.glBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GL11.glDepthMask(false);
                GL20.glUniform1f(uAlphaCutoff, 0.00392f);
                if (drawBatch(TRANSLUCENT_BATCH)) {
                    drawn += transCount;
                    draws++;
                }
            }

            RING_BUFFER.endFrame();
            lastParticlesCount = drawn;
            lastDrawCount = draws;
            if (!loggedActive) {
                loggedActive = true;
                RenderPulsePlatform.LOGGER.info("GPU Instanced Particles active on MC 1.21.11 (persistentRing={}).",
                        RING_BUFFER.isPersistentActive());
            }
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("GPU Instanced Particle pass failed; disabling.", t);
            disabled = true;
            lastParticlesCount = 0;
            lastDrawCount = 0;
        } finally {
            OPAQUE_BATCH.clear();
            TRANSLUCENT_BATCH.clear();
            GL11.glDepthMask(prevDepthMask);
            GL11.glDepthFunc(prevDepthFunc);
            GL20.glBlendEquationSeparate(prevBlendEqRgb, prevBlendEqA);
            GL14.glBlendFuncSeparate(prevBlendSrcRgb, prevBlendDstRgb, prevBlendSrcA, prevBlendDstA);
            if (prevBlend) GL11.glEnable(GL11.GL_BLEND); else GL11.glDisable(GL11.GL_BLEND);
            if (prevDepth) GL11.glEnable(GL11.GL_DEPTH_TEST); else GL11.glDisable(GL11.GL_DEPTH_TEST);
            if (prevCull) GL11.glEnable(GL11.GL_CULL_FACE); else GL11.glDisable(GL11.GL_CULL_FACE);
            if (prevScissor) GL11.glEnable(GL11.GL_SCISSOR_TEST); else GL11.glDisable(GL11.GL_SCISSOR_TEST);
            if (prevSrgb) GL11.glEnable(GL30.GL_FRAMEBUFFER_SRGB); else GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            if (prevStencil) GL11.glEnable(GL11.GL_STENCIL_TEST); else GL11.glDisable(GL11.GL_STENCIL_TEST);
            GL11.glColorMask(mask[0] != 0, mask[1] != 0, mask[2] != 0, mask[3] != 0);
            GL11.glScissor(prevScissorBox[0], prevScissorBox[1], prevScissorBox[2], prevScissorBox[3]);
            GL33.glBindSampler(1, prevSampler1);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex1);
            GL33.glBindSampler(0, prevSampler0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
            GL30.glBindVertexArray(prevVao);
            GL20.glUseProgram(prevProg);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL11.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
        }
    }

    private static boolean drawBatch(ParticleBatch batch) {
        long byteOffset = RING_BUFFER.writeFloats(batch.data, batch.floatCount);
        if (byteOffset < 0L) return false;
        int vbo = RING_BUFFER.getLastWriteBufferId();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL20.glVertexAttribPointer(0, 4, GL11.GL_FLOAT, false, STRIDE_BYTES, byteOffset);
        GL20.glVertexAttribPointer(1, 4, GL11.GL_FLOAT, false, STRIDE_BYTES, byteOffset + 16L);
        GL20.glVertexAttribPointer(2, 4, GL11.GL_FLOAT, false, STRIDE_BYTES, byteOffset + 32L);
        GL20.glVertexAttribPointer(3, 4, GL11.GL_FLOAT, false, STRIDE_BYTES, byteOffset + 48L);
        GL31.glDrawArraysInstanced(GL11.GL_TRIANGLES, 0, 6, batch.particleCount());
        return true;
    }

    private static int getOrBindTargetFbo(int colorTexId, int depthTexId) {
        if (targetFbo == 0) {
            targetFbo = GL30.glGenFramebuffers();
            targetFboColorTex = 0;
            targetFboDepthTex = 0;
        }
        if (targetFboColorTex != colorTexId || targetFboDepthTex != depthTexId) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, targetFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, colorTexId, 0);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, depthTexId, 0);
            targetFboColorTex = colorTexId;
            targetFboDepthTex = depthTexId;
        }
        return targetFbo;
    }

    private static int extractGlId(GpuTexture tex) {
        if (tex instanceof GlTexture gl && !gl.isClosed()) {
            return gl.glId();
        }
        return 0;
    }

    private static boolean ensureInitialized() {
        if (disabled) return false;
        if (initialized) return true;
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        try {
            if (!RING_BUFFER.ensureInitialized()) {
                disabled = true;
                return false;
            }
            prog = compileProgram(VERT_SRC, FRAG_SRC);
            uView = GL20.glGetUniformLocation(prog, "uView");
            uProj = GL20.glGetUniformLocation(prog, "uProj");
            uCamRight = GL20.glGetUniformLocation(prog, "uCamRight");
            uCamUp = GL20.glGetUniformLocation(prog, "uCamUp");
            uAtlas = GL20.glGetUniformLocation(prog, "uAtlas");
            uLightmap = GL20.glGetUniformLocation(prog, "uLightmap");
            uAlphaCutoff = GL20.glGetUniformLocation(prog, "uAlphaCutoff");

            vao = GL30.glGenVertexArrays();
            GL30.glBindVertexArray(vao);
            for (int loc = 0; loc < 4; loc++) {
                GL20.glEnableVertexAttribArray(loc);
                GL33.glVertexAttribDivisor(loc, 1);
            }
            initialized = true;
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("GPU Instanced Particle init failed; disabling.", t);
            destroyResources();
            disabled = true;
            return false;
        } finally {
            GL30.glBindVertexArray(prevVao);
        }
    }

    private static int compileProgram(String vertSrc, String fragSrc) {
        int vs = 0, fs = 0, p = 0;
        try {
            vs = GL20.glCreateShader(GL20.GL_VERTEX_SHADER);
            GL20.glShaderSource(vs, vertSrc);
            GL20.glCompileShader(vs);
            if (GL20.glGetShaderi(vs, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException("Particle VS compile failed: " + GL20.glGetShaderInfoLog(vs));
            }
            fs = GL20.glCreateShader(GL20.GL_FRAGMENT_SHADER);
            GL20.glShaderSource(fs, fragSrc);
            GL20.glCompileShader(fs);
            if (GL20.glGetShaderi(fs, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException("Particle FS compile failed: " + GL20.glGetShaderInfoLog(fs));
            }
            p = GL20.glCreateProgram();
            GL20.glAttachShader(p, vs);
            GL20.glAttachShader(p, fs);
            GL20.glLinkProgram(p);
            if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException("Particle program link failed: " + GL20.glGetProgramInfoLog(p));
            }
            GL20.glDeleteShader(vs);
            GL20.glDeleteShader(fs);
            return p;
        } catch (Throwable t) {
            if (vs != 0) GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
            if (p != 0) GL20.glDeleteProgram(p);
            throw t;
        }
    }

    public static void onLoggingOut() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.execute(GpuParticleRenderer::destroyResources);
        }
    }

    public static void destroyResources() {
        capturing = false;
        frameMatricesReady = false;
        OPAQUE_BATCH.clear();
        TRANSLUCENT_BATCH.clear();
        RING_BUFFER.destroy();
        if (targetFbo != 0) { GL30.glDeleteFramebuffers(targetFbo); targetFbo = 0; }
        if (vao != 0) { GL30.glDeleteVertexArrays(vao); vao = 0; }
        if (prog != 0) { GL20.glDeleteProgram(prog); prog = 0; }
        targetFboColorTex = 0;
        targetFboDepthTex = 0;
        initialized = false;
        loggedActive = false;
        lastParticlesCount = 0;
        lastDrawCount = 0;
    }
}
