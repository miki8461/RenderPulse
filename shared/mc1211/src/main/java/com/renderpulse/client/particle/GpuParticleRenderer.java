package com.renderpulse.client.particle;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.renderpulse.platform.RenderPulsePlatform;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.gl.PersistentRingBuffer;
import com.renderpulse.config.RenderPulseConfigData;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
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
 * Modern OpenGL 4.4 GPU-Driven Particle Renderer:
 * Captures SingleQuadParticle instances into primitive float batches during ParticleEngine.render
 * without CPU quad-vertex expansion, streams them via a triple-buffered PersistentRingBuffer,
 * and expands & draws billboards entirely on the GPU via glDrawArraysInstanced.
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
            uniform int uFogShape;

            out vec2 vUv;
            out vec4 vColor;
            out vec2 vLightUv;
            out float vLit;
            out float vFogDist;

            const vec2 CORNERS[6] = vec2[6](
                vec2(-1.0, -1.0),
                vec2(-1.0,  1.0),
                vec2( 1.0,  1.0),
                vec2(-1.0, -1.0),
                vec2( 1.0,  1.0),
                vec2( 1.0, -1.0)
            );

            void main() {
                int vid = gl_VertexID;
                vec2 c = CORNERS[vid];

                float roll = inRollLight.x;
                vec2 rc = c;
                if (roll != 0.0) {
                    float s = sin(roll);
                    float cs = cos(roll);
                    rc = vec2(c.x * cs - c.y * s, c.x * s + c.y * cs);
                }

                vec3 worldRel = inPosSize.xyz + (uCamRight * rc.x + uCamUp * rc.y) * inPosSize.w;
                gl_Position = uProj * uView * vec4(worldRel, 1.0);
                if (uFogShape == 0) {
                    vFogDist = length(worldRel);
                } else {
                    vFogDist = max(length(worldRel.xz), abs(worldRel.y));
                }

                // Match vanilla SingleQuadParticle UV orientation:
                // (-1,-1)->(u1,v1), (-1,1)->(u1,v0), (1,1)->(u0,v0), (1,-1)->(u0,v1)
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
            in float vFogDist;
            out vec4 fragColor;

            uniform sampler2D uAtlas;
            uniform sampler2D uLightmap;
            uniform float uAlphaCutoff;
            uniform float uFogStart;
            uniform float uFogEnd;
            uniform vec4 uFogColor;

            void main() {
                vec4 tex = texture(uAtlas, vUv) * vColor;
                if (tex.a < uAlphaCutoff) discard;
                vec3 lm = (vLit > 0.5) ? vec3(1.0) : texture(uLightmap, vLightUv).rgb;
                vec4 col = vec4(tex.rgb * lm, tex.a);
                if (vFogDist > uFogStart && uFogEnd > uFogStart) {
                    float fogFactor = clamp((vFogDist - uFogStart) / (uFogEnd - uFogStart), 0.0, 1.0) * uFogColor.a;
                    col.rgb = mix(col.rgb, uFogColor.rgb, fogFactor);
                }
                fragColor = col;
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
            floatCount = i + FLOATS_PER_PARTICLE;
        }

        int count() {
            return floatCount / FLOATS_PER_PARTICLE;
        }

        void clear() {
            floatCount = 0;
        }
    }

    private static final PersistentRingBuffer RING = new PersistentRingBuffer(4 * 1024 * 1024);
    private static final ParticleBatch OPAQUE_BATCH = new ParticleBatch();
    private static final ParticleBatch LIT_BATCH = new ParticleBatch();
    private static final ParticleBatch TRANSLUCENT_BATCH = new ParticleBatch();

    private static int program = 0;
    private static int vao = 0;
    private static int uViewLoc = -1;
    private static int uProjLoc = -1;
    private static int uCamRightLoc = -1;
    private static int uCamUpLoc = -1;
    private static int uAtlasLoc = -1;
    private static int uLightmapLoc = -1;
    private static int uAlphaCutoffLoc = -1;
    private static int uFogStartLoc = -1;
    private static int uFogEndLoc = -1;
    private static int uFogColorLoc = -1;
    private static int uFogShapeLoc = -1;

    private static boolean initFailed = false;
    private static boolean capturing = false;
    private static int renderDepth = 0;
    private static final FloatBuffer MAT_BUF = BufferUtils.createFloatBuffer(16);
    private static final Matrix4f COMBINED_VIEW = new Matrix4f();
    private static final Vector3f CAM_RIGHT = new Vector3f();
    private static final Vector3f CAM_UP = new Vector3f();

    private static int accParticlesThisFrame = 0;
    private static int accDrawsThisFrame = 0;
    private static volatile int lastParticlesCount = 0;
    private static volatile int lastDrawCount = 0;

    private GpuParticleRenderer() {}

    public static int getLastParticlesCount() { return lastParticlesCount; }
    public static int getLastDrawCount() { return lastDrawCount; }
    public static boolean isPersistentActive() { return RING.isPersistentActive(); }

    private static boolean loggedExternalParticleYield = false;

    public static boolean isActive() {
        String extParticleMod = RenderPulsePlatform.getExternalParticleRendererMod();
        if (extParticleMod != null) {
            if (!loggedExternalParticleYield) {
                loggedExternalParticleYield = true;
                RenderPulsePlatform.LOGGER.info(
                        "Detected external particle optimizer '{}'; automatically yielding GPU Particle batcher.",
                        extParticleMod
                );
            }
            return false;
        }
        return RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.enableGpuParticles
                && !initFailed
                && !RenderPulsePlatform.isVulkanModPresent()
                && !OculusCompat.isShaderPackInUse();
    }

    public static boolean isCapturing() {
        return capturing && RenderSystem.isOnRenderThread();
    }

    private static boolean ringBegunThisFrame = false;

    public static void onFrameStart() {
        if (ringBegunThisFrame) {
            RING.endFrame();
            ringBegunThisFrame = false;
        }
        lastParticlesCount = accParticlesThisFrame;
        lastDrawCount = accDrawsThisFrame;
        accParticlesThisFrame = 0;
        accDrawsThisFrame = 0;
        capturing = false;
        renderDepth = 0;
    }

    public static void onFrameEnd() {
        if (ringBegunThisFrame) {
            RING.endFrame();
            ringBegunThisFrame = false;
        }
    }

    public static void beginParticlePass() {
        if (!RenderSystem.isOnRenderThread()) return;
        if (renderDepth++ > 0) return;
        OPAQUE_BATCH.clear();
        LIT_BATCH.clear();
        TRANSLUCENT_BATCH.clear();
        capturing = isActive();
    }

    public static void submit(
            ParticleRenderType type,
            float rx, float ry, float rz, float size,
            float u0, float v0, float u1, float v1,
            float r, float g, float b, float a,
            float roll, int packedLight
    ) {
        if (!capturing || !RenderSystem.isOnRenderThread()) return;
        if (!Float.isFinite(rx) || !Float.isFinite(ry) || !Float.isFinite(rz)
                || !Float.isFinite(size) || !Float.isFinite(u0) || !Float.isFinite(v0)
                || !Float.isFinite(u1) || !Float.isFinite(v1) || !Float.isFinite(r)
                || !Float.isFinite(g) || !Float.isFinite(b) || !Float.isFinite(a)
                || !Float.isFinite(roll)) {
            return;
        }
        float blockL = ((packedLight & 0xFFFF) >> 4) / 15.0f;
        float skyL = (((packedLight >> 16) & 0xFFFF) >> 4) / 15.0f;
        if (type == ParticleRenderType.PARTICLE_SHEET_OPAQUE) {
            OPAQUE_BATCH.add(rx, ry, rz, size, u0, v0, u1, v1, r, g, b, a, roll, blockL, skyL, 0.0f);
        } else if (type == ParticleRenderType.PARTICLE_SHEET_LIT) {
            LIT_BATCH.add(rx, ry, rz, size, u0, v0, u1, v1, r, g, b, a, roll, 1.0f, 1.0f, 1.0f);
        } else if (type == ParticleRenderType.PARTICLE_SHEET_TRANSLUCENT) {
            TRANSLUCENT_BATCH.add(rx, ry, rz, size, u0, v0, u1, v1, r, g, b, a, roll, blockL, skyL, 0.0f);
        }
    }

    public static void flushParticlePass(Camera camera) {
        if (!RenderSystem.isOnRenderThread()) return;
        if (--renderDepth > 0) return;
        renderDepth = 0;
        if (!capturing) return;
        capturing = false;

        int total = OPAQUE_BATCH.count() + LIT_BATCH.count() + TRANSLUCENT_BATCH.count();
        if (total == 0) return;

        if (!ensureProgram() || !RING.ensureInitialized()) {
            OPAQUE_BATCH.clear();
            LIT_BATCH.clear();
            TRANSLUCENT_BATCH.clear();
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (!ringBegunThisFrame) {
            RING.beginFrame();
            ringBegunThisFrame = true;
        }

        int prevProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int prevLight = RenderSystem.getShaderTexture(2);
        int prevActiveTex = GlStateManager._getInteger(GL13.GL_ACTIVE_TEXTURE);
        int prevManagedTex = GlStateManager._getActiveTexture();
        // A shader mod may have selected a raw unit behind the engine cache's back.
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        int prevTex2 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GlStateManager._getInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        int prevTex1 = GlStateManager._getInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler1 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        boolean prevSrgb = GL11.glIsEnabled(GL30.GL_FRAMEBUFFER_SRGB);
        boolean prevStencil = GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
        int[] mask = new int[4];
        GL11.glGetIntegerv(GL11.GL_COLOR_WRITEMASK, mask);
        boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int prevDepthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        int prevBlendSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        int prevBlendDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        int prevBlendSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        int prevBlendDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        int prevBlendEqRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
        int prevBlendEqA = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
        int[] prevScissorBox = new int[4];
        GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevScissorBox);
        int[] prevViewport = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);
        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        boolean lightLayerOn = false;

        try {
            GlStateManager._activeTexture(GL13.GL_TEXTURE1); // Match the last raw selection before engine calls.
            BufferUploader.reset();
            GL33.glBindSampler(0, 0);
            GL33.glBindSampler(1, 0);
            RenderSystem.enableDepthTest();
            RenderSystem.disableCull();

            mc.gameRenderer.lightTexture().turnOnLightLayer();
            lightLayerOn = true;
            int lightmapTexId = RenderSystem.getShaderTexture(2);
            AbstractTexture atlasTex = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_PARTICLES);

            COMBINED_VIEW.set(RenderSystem.getModelViewMatrix());
            Quaternionf camRot = camera.rotation();
            CAM_RIGHT.set(1.0f, 0.0f, 0.0f).rotate(camRot);
            CAM_UP.set(0.0f, 1.0f, 0.0f).rotate(camRot);

            // Don't clear the vanilla shader: that also unbinds its other samplers.
            GlStateManager._glUseProgram(program);
            uploadMat4(uViewLoc, COMBINED_VIEW);
            uploadMat4(uProjLoc, RenderSystem.getProjectionMatrix());
            GL20.glUniform3f(uCamRightLoc, CAM_RIGHT.x, CAM_RIGHT.y, CAM_RIGHT.z);
            GL20.glUniform3f(uCamUpLoc, CAM_UP.x, CAM_UP.y, CAM_UP.z);
            GL20.glUniform1i(uAtlasLoc, 0);
            GL20.glUniform1i(uLightmapLoc, 1);
            if (uFogStartLoc >= 0) GL20.glUniform1f(uFogStartLoc, RenderSystem.getShaderFogStart());
            if (uFogEndLoc >= 0) GL20.glUniform1f(uFogEndLoc, RenderSystem.getShaderFogEnd());
            if (uFogColorLoc >= 0) {
                float[] fc = RenderSystem.getShaderFogColor();
                if (fc != null && fc.length >= 4) {
                    GL20.glUniform4f(uFogColorLoc, fc[0], fc[1], fc[2], fc[3]);
                } else {
                    GL20.glUniform4f(uFogColorLoc, 0f, 0f, 0f, 0f);
                }
            }
            if (uFogShapeLoc >= 0) {
                FogShape shape = RenderSystem.getShaderFogShape();
                GL20.glUniform1i(uFogShapeLoc, shape != null ? shape.getIndex() : 0);
            }

            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(lightmapTexId);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(atlasTex.getId());

            GlStateManager._glBindVertexArray(vao);

            if (OPAQUE_BATCH.count() > 0) {
                RenderSystem.depthMask(true);
                RenderSystem.disableBlend();
                GL20.glUniform1f(uAlphaCutoffLoc, 0.1f);
                drawBatch(OPAQUE_BATCH);
            }
            if (LIT_BATCH.count() > 0) {
                RenderSystem.depthMask(true);
                RenderSystem.disableBlend();
                GL20.glUniform1f(uAlphaCutoffLoc, 0.1f);
                drawBatch(LIT_BATCH);
            }
            if (TRANSLUCENT_BATCH.count() > 0) {
                RenderSystem.depthMask(true);
                RenderSystem.enableBlend();
                RenderSystem.blendEquation(org.lwjgl.opengl.GL14.GL_FUNC_ADD);
                RenderSystem.defaultBlendFunc();
                GL20.glUniform1f(uAlphaCutoffLoc, 0.00392f);
                drawBatch(TRANSLUCENT_BATCH);
            }
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("GPU Particle Renderer failed; disabling.", t);
            initFailed = true;
        } finally {
            try {
                if (lightLayerOn) mc.gameRenderer.lightTexture().turnOffLightLayer();
            } catch (Throwable t) {
                initFailed = true;
                RenderPulsePlatform.LOGGER.error("GPU particle cleanup failed; disabling.", t);
            }
            RenderSystem.setShaderTexture(2, prevLight);
            GlStateManager._activeTexture(GL13.GL_TEXTURE2);
            GlStateManager._bindTexture(prevTex2);
            GL33.glBindSampler(1, prevSampler1);
            GL33.glBindSampler(0, prevSampler0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE1);
            GlStateManager._bindTexture(prevTex1);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(prevTex0);
            // Only vanilla's 12 managed slots belong in its cache. Restore external units via GL.
            if (prevManagedTex >= GL13.GL_TEXTURE0 && prevManagedTex <= GL13.GL_TEXTURE11) {
                GlStateManager._activeTexture(prevManagedTex);
            }
            if (prevActiveTex != GlStateManager._getActiveTexture()) GL13.glActiveTexture(prevActiveTex);
            BufferUploader.reset();
            GlStateManager._glBindVertexArray(prevVao);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
            GlStateManager._glUseProgram(prevProgram);
            RenderSystem.depthMask(prevDepthMask);
            RenderSystem.depthFunc(prevDepthFunc);
            GL20.glBlendEquationSeparate(prevBlendEqRgb, prevBlendEqA);
            RenderSystem.blendFuncSeparate(prevBlendSrcRgb, prevBlendDstRgb, prevBlendSrcA, prevBlendDstA);
            if (prevBlend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
            if (prevDepth) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
            if (prevCull) RenderSystem.enableCull(); else RenderSystem.disableCull();
            if (prevScissor) RenderSystem.enableScissor(prevScissorBox[0], prevScissorBox[1], prevScissorBox[2], prevScissorBox[3]);
            else RenderSystem.disableScissor();
            if (prevSrgb) GL11.glEnable(GL30.GL_FRAMEBUFFER_SRGB); else GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            if (prevStencil) GL11.glEnable(GL11.GL_STENCIL_TEST); else GL11.glDisable(GL11.GL_STENCIL_TEST);
            RenderSystem.colorMask(mask[0] != 0, mask[1] != 0, mask[2] != 0, mask[3] != 0);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            RenderSystem.viewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);

            OPAQUE_BATCH.clear();
            LIT_BATCH.clear();
            TRANSLUCENT_BATCH.clear();
        }
    }

    private static void drawBatch(ParticleBatch batch) {
        int count = batch.count();
        long byteOffset = RING.writeFloats(batch.data, batch.floatCount);
        if (byteOffset < 0L) return;

        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, RING.getLastWriteBufferId());
        for (int a = 0; a < 4; a++) {
            GL20.glEnableVertexAttribArray(a);
            GL20.glVertexAttribPointer(a, 4, GL11.GL_FLOAT, false, STRIDE_BYTES, byteOffset + (long) a * 16L);
            GL33.glVertexAttribDivisor(a, 1);
        }
        GL31.glDrawArraysInstanced(GL11.GL_TRIANGLES, 0, 6, count);
        accParticlesThisFrame += count;
        accDrawsThisFrame++;
    }

    public static void onLoggingOut() {
        RenderSystem.recordRenderCall(GpuParticleRenderer::destroyResources);
    }

    public static void destroyResources() {
        ringBegunThisFrame = false;
        RING.destroy();
        if (vao != 0) {
            GL30.glDeleteVertexArrays(vao);
            vao = 0;
        }
        if (program != 0) {
            GL20.glDeleteProgram(program);
            program = 0;
        }
        uViewLoc = uProjLoc = uCamRightLoc = uCamUpLoc = -1;
        uAtlasLoc = uLightmapLoc = uAlphaCutoffLoc = -1;
        uFogStartLoc = uFogEndLoc = uFogColorLoc = uFogShapeLoc = -1;
        OPAQUE_BATCH.clear();
        LIT_BATCH.clear();
        TRANSLUCENT_BATCH.clear();
        lastParticlesCount = 0;
        lastDrawCount = 0;
    }

    private static void uploadMat4(int loc, Matrix4f mat) {
        if (loc < 0) return;
        MAT_BUF.clear();
        mat.get(MAT_BUF);
        MAT_BUF.rewind();
        GL20.glUniformMatrix4fv(loc, false, MAT_BUF);
    }

    private static boolean ensureProgram() {
        if (initFailed) return false;
        if (program != 0 && vao != 0) return true;
        int newVao = 0;
        int vs = 0;
        int fs = 0;
        int prog = 0;
        try {
            if (!GL.getCapabilities().OpenGL33) {
                initFailed = true;
                return false;
            }
            newVao = GL30.glGenVertexArrays();
            vs = compileShader(GL20.GL_VERTEX_SHADER, VERT_SRC);
            fs = compileShader(GL20.GL_FRAGMENT_SHADER, FRAG_SRC);
            prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vs);
            GL20.glAttachShader(prog, fs);
            GL20.glLinkProgram(prog);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException(GL20.glGetProgramInfoLog(prog));
            }
            GL20.glDeleteShader(vs);
            vs = 0;
            GL20.glDeleteShader(fs);
            fs = 0;
            vao = newVao;
            program = prog;
            uViewLoc = GL20.glGetUniformLocation(program, "uView");
            uProjLoc = GL20.glGetUniformLocation(program, "uProj");
            uCamRightLoc = GL20.glGetUniformLocation(program, "uCamRight");
            uCamUpLoc = GL20.glGetUniformLocation(program, "uCamUp");
            uAtlasLoc = GL20.glGetUniformLocation(program, "uAtlas");
            uLightmapLoc = GL20.glGetUniformLocation(program, "uLightmap");
            uAlphaCutoffLoc = GL20.glGetUniformLocation(program, "uAlphaCutoff");
            uFogStartLoc = GL20.glGetUniformLocation(program, "uFogStart");
            uFogEndLoc = GL20.glGetUniformLocation(program, "uFogEnd");
            uFogColorLoc = GL20.glGetUniformLocation(program, "uFogColor");
            uFogShapeLoc = GL20.glGetUniformLocation(program, "uFogShape");
            return true;
        } catch (Throwable t) {
            if (vs != 0) GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
            if (prog != 0) GL20.glDeleteProgram(prog);
            if (newVao != 0) GL30.glDeleteVertexArrays(newVao);
            RenderPulsePlatform.LOGGER.error("Failed to init GPU Particle Renderer shader", t);
            initFailed = true;
            return false;
        }
    }

    private static int compileShader(int type, String src) {
        int sh = GL20.glCreateShader(type);
        GL20.glShaderSource(sh, src);
        GL20.glCompileShader(sh);
        if (GL20.glGetShaderi(sh, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(sh);
            GL20.glDeleteShader(sh);
            throw new IllegalStateException(log);
        }
        return sh;
    }
}
