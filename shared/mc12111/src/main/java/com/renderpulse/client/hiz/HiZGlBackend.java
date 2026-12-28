package com.renderpulse.client.hiz;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTexture;
import com.renderpulse.platform.RenderPulsePlatform;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ARBBufferStorage;
import org.lwjgl.opengl.ARBComputeShader;
import org.lwjgl.opengl.ARBShaderImageLoadStore;
import org.lwjgl.opengl.ARBTextureStorage;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GLCapabilities;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * Low-level OpenGL compute shader & persistent-SSBO backend for Hi-Z 2.0 on MC 1.21.11.
 * Supports both OpenGL 4.3+ core contexts and MC 1.21.11's OpenGL 3.3 Core + ARB extension contexts
 * (GL_ARB_compute_shader, GL_ARB_shader_storage_buffer_object, GL_ARB_shader_image_load_store,
 * GL_ARB_texture_storage, GL_ARB_buffer_storage) with full GL state save/restore.
 */
final class HiZGlBackend {

    static final int HIZ_SIZE = 512;
    static final int HIZ_MIPS = 10;
    static final int MAX_OBJECTS = 12288;
    static final int SLOT_VIS_STRIDE = MAX_OBJECTS + 1;
    static final int SLOTS = 3;

    private static final String ARB_GLSL_HEADER = """
            #version 330 core
            #extension GL_ARB_compute_shader : require
            #extension GL_ARB_shader_image_load_store : require
            #extension GL_ARB_shader_storage_buffer_object : require
            #extension GL_ARB_shading_language_420pack : require
            """;

    int mip0Prog = 0;
    int downsampleProg = 0;
    int occProg = 0;
    int hizTex = 0;
    int aabbSsbo = 0;
    int visSsbo = 0;

    FloatBuffer aabbMappedFloats = null;
    IntBuffer visMappedInts = null;
    boolean initialized = false;
    boolean unsupportedOrFailed = false;

    private boolean useCore42 = false;
    private boolean useCore43 = false;
    private boolean useCore44 = false;
    private boolean hasStencilTexturing = false;

    private int uMip0DepthTex = -1, uMip0DepthSize = -1, uMip0HizSize = -1;
    private int uDownDstSize = -1;
    private int uOccHizTex = -1, uOccViewProj = -1, uOccCount = -1;
    private int uOccInBase = -1, uOccOutBase = -1, uOccHizSize = -1, uOccMaxMip = -1;
    private int uOccCheckSubRect = -1, uOccMetaOutIdx = -1;

    private final FloatBuffer matBuf = BufferUtils.createFloatBuffer(16);

    boolean ensureResources() {
        if (unsupportedOrFailed) return false;
        if (initialized) return true;
        GLCapabilities caps = GL.getCapabilities();
        if (caps == null) {
            RenderPulsePlatform.LOGGER.info("GLCapabilities unavailable; Hi-Z compute culling disabled.");
            unsupportedOrFailed = true;
            return false;
        }
        boolean hasCompute = caps.OpenGL43 || caps.GL_ARB_compute_shader;
        boolean hasSsbo = caps.OpenGL43 || caps.GL_ARB_shader_storage_buffer_object;
        boolean hasImage = caps.OpenGL42 || caps.GL_ARB_shader_image_load_store;
        boolean hasTexStorage = caps.OpenGL42 || caps.GL_ARB_texture_storage;
        boolean hasBufStorage = caps.OpenGL44 || caps.GL_ARB_buffer_storage;

        if (!hasCompute || !hasSsbo || !hasImage || !hasTexStorage || !hasBufStorage) {
            String glVer = GL11.glGetString(GL11.GL_VERSION);
            String glRen = GL11.glGetString(GL11.GL_RENDERER);
            RenderPulsePlatform.LOGGER.info(
                    "Hi-Z compute requirements missing (GL='{}', GPU='{}', compute={}, ssbo={}, image={}, texStorage={}, bufStorage={}); Hi-Z disabled.",
                    glVer, glRen, hasCompute, hasSsbo, hasImage, hasTexStorage, hasBufStorage
            );
            unsupportedOrFailed = true;
            return false;
        }

        useCore42 = caps.OpenGL42;
        useCore43 = caps.OpenGL43;
        useCore44 = caps.OpenGL44;
        hasStencilTexturing = caps.OpenGL43 || caps.GL_ARB_stencil_texturing;

        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSsboGeneric = GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
        try {
            mip0Prog = compileComputeProgram(HiZShaders.MIP0_COMP);
            downsampleProg = compileComputeProgram(HiZShaders.DOWNSAMPLE_COMP);
            occProg = compileComputeProgram(HiZShaders.OCCLUSION_COMP);

            uMip0DepthTex = GL20.glGetUniformLocation(mip0Prog, "uDepthTex");
            uMip0DepthSize = GL20.glGetUniformLocation(mip0Prog, "uDepthSize");
            uMip0HizSize = GL20.glGetUniformLocation(mip0Prog, "uHizSize");
            uDownDstSize = GL20.glGetUniformLocation(downsampleProg, "uDstSize");
            uOccHizTex = GL20.glGetUniformLocation(occProg, "uHizTex");
            uOccViewProj = GL20.glGetUniformLocation(occProg, "uViewProj");
            uOccCount = GL20.glGetUniformLocation(occProg, "uCount");
            uOccInBase = GL20.glGetUniformLocation(occProg, "uInBase");
            uOccOutBase = GL20.glGetUniformLocation(occProg, "uOutBase");
            uOccHizSize = GL20.glGetUniformLocation(occProg, "uHizSize");
            uOccMaxMip = GL20.glGetUniformLocation(occProg, "uMaxMip");
            uOccCheckSubRect = GL20.glGetUniformLocation(occProg, "uCheckSubRect");
            uOccMetaOutIdx = GL20.glGetUniformLocation(occProg, "uMetaOutIdx");

            hizTex = GL11.glGenTextures();
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, hizTex);
            texStorage2D(GL11.GL_TEXTURE_2D, HIZ_MIPS, GL30.GL_R32F, HIZ_SIZE, HIZ_SIZE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST_MIPMAP_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            long aabbBytes = (long) SLOTS * MAX_OBJECTS * 32L;
            int aabbStorageFlags = GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
            aabbSsbo = GL15.glGenBuffers();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, aabbSsbo);
            allocImmutable(GL43.GL_SHADER_STORAGE_BUFFER, aabbBytes, aabbStorageFlags);
            ByteBuffer ab = GL30.glMapBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, 0L, aabbBytes,
                    aabbStorageFlags | GL30.GL_MAP_UNSYNCHRONIZED_BIT);
            if (ab == null) throw new IllegalStateException("Failed to map Hi-Z AABB SSBO");
            ab.order(ByteOrder.nativeOrder());
            aabbMappedFloats = ab.asFloatBuffer();

            long visBytes = (long) SLOTS * SLOT_VIS_STRIDE * 4L;
            int visStorageFlags = GL30.GL_MAP_READ_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
            visSsbo = GL15.glGenBuffers();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, visSsbo);
            allocImmutable(GL43.GL_SHADER_STORAGE_BUFFER, visBytes, visStorageFlags);
            ByteBuffer vb = GL30.glMapBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, 0L, visBytes, visStorageFlags);
            if (vb == null) throw new IllegalStateException("Failed to map Hi-Z Visibility SSBO");
            vb.order(ByteOrder.nativeOrder());
            visMappedInts = vb.asIntBuffer();

            initialized = true;
            RenderPulsePlatform.LOGGER.info(
                    "Hi-Z 2.0 Compute Backend initialized (GL='{}', core43={}, arbFallback={})",
                    GL11.glGetString(GL11.GL_VERSION), useCore43, !useCore43
            );
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Hi-Z Compute Culler init failed; disabling.", t);
            destroyResources();
            unsupportedOrFailed = true;
            return false;
        } finally {
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, prevSsboGeneric);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);
        }
    }

    int resolveDepthTexture(Minecraft mc, int curFbo, int[] outSize) {
        int depthTexId = 0;
        int depthW = 0;
        int depthH = 0;
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            if (curFbo != 0) {
                depthTexId = queryBoundDepthTexture();
                if (depthTexId > 0) {
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTexId);
                    depthW = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
                    depthH = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
                }
            }
            if (depthTexId <= 0 || depthW <= 0 || depthH <= 0) {
                RenderTarget main = mc.getMainRenderTarget();
                if (main != null && main.width > 0 && main.height > 0) {
                    GpuTexture gt = main.getDepthTexture();
                    if (gt instanceof GlTexture glTex && !glTex.isClosed()) {
                        int id = glTex.glId();
                        if (id > 0 && GL11.glIsTexture(id)) {
                            depthTexId = id;
                            depthW = main.width;
                            depthH = main.height;
                        }
                    }
                }
            }
        } finally {
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);
        }
        outSize[0] = depthW;
        outSize[1] = depthH;
        return depthTexId;
    }

    private static int queryBoundDepthTexture() {
        if (GL11.glGetInteger(GL13.GL_SAMPLES) > 1) {
            return 0;
        }
        int type = GL30.glGetFramebufferAttachmentParameteri(
                GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
        if (type == GL11.GL_TEXTURE) {
            return GL30.glGetFramebufferAttachmentParameteri(
                    GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        }
        int dsType = GL30.glGetFramebufferAttachmentParameteri(
                GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
        if (dsType == GL11.GL_TEXTURE) {
            return GL30.glGetFramebufferAttachmentParameteri(
                    GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        }
        return 0;
    }

    int lastFirstBuildGlErr = 0;
    int lastFirstDispatchGlErr = 0;

    float[] sampleTopMipsForDiag() {
        if (!initialized || hizTex == 0) return new float[]{-1f, -1f, -1f, -1f, -1f};
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, hizTex);
            float[] mip8 = new float[4];
            float[] mip9 = new float[1];
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, HIZ_MIPS - 2, GL11.GL_RED, GL11.GL_FLOAT, mip8);
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, HIZ_MIPS - 1, GL11.GL_RED, GL11.GL_FLOAT, mip9);
            return new float[]{mip9[0], mip8[0], mip8[1], mip8[2], mip8[3]};
        } catch (Throwable t) {
            return new float[]{-2f, -2f, -2f, -2f, -2f};
        } finally {
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);
        }
    }

    boolean buildHiZPyramid(int depthTexId, int depthW, int depthH) {
        // MIP0_COMP caps each source tile to 16x16 samples.  Above 16x the
        // fixed 512px pyramid that cap would miss farther depth and cease to
        // be conservative, so yield Hi-Z for this unusual resolution.
        if ((long) depthW > (long) HIZ_SIZE * 16L || (long) depthH > (long) HIZ_SIZE * 16L) {
            return false;
        }
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        int prevCmpMode = GL11.GL_NONE;
        int prevDsMode = GL11.GL_DEPTH_COMPONENT;

        int prevImg0Name = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_NAME, 0);
        int prevImg0Level = 0, prevImg0Layer = 0, prevImg0Access = GL15.GL_READ_ONLY, prevImg0Fmt = GL30.GL_R32F;
        boolean prevImg0Layered = false;
        if (prevImg0Name != 0) {
            prevImg0Level = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_LEVEL, 0);
            prevImg0Layered = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_LAYERED, 0) != 0;
            prevImg0Layer = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_LAYER, 0);
            prevImg0Access = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_ACCESS, 0);
            prevImg0Fmt = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_FORMAT, 0);
        }
        int prevImg1Name = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_NAME, 1);
        int prevImg1Level = 0, prevImg1Layer = 0, prevImg1Access = GL15.GL_READ_ONLY, prevImg1Fmt = GL30.GL_R32F;
        boolean prevImg1Layered = false;
        if (prevImg1Name != 0) {
            prevImg1Level = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_LEVEL, 1);
            prevImg1Layered = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_LAYERED, 1) != 0;
            prevImg1Layer = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_LAYER, 1);
            prevImg1Access = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_ACCESS, 1);
            prevImg1Fmt = GL30.glGetIntegeri(GL42.GL_IMAGE_BINDING_FORMAT, 1);
        }

        try {
            GL33.glBindSampler(0, 0);
            GL20.glUseProgram(mip0Prog);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTexId);
            prevCmpMode = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE);
            if (prevCmpMode != GL11.GL_NONE) {
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
            }
            if (hasStencilTexturing) {
                prevDsMode = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL43.GL_DEPTH_STENCIL_TEXTURE_MODE);
                if (prevDsMode != GL11.GL_DEPTH_COMPONENT) {
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL43.GL_DEPTH_STENCIL_TEXTURE_MODE, GL11.GL_DEPTH_COMPONENT);
                }
            }
            GL20.glUniform1i(uMip0DepthTex, 0);
            GL20.glUniform2i(uMip0DepthSize, depthW, depthH);
            GL20.glUniform1i(uMip0HizSize, HIZ_SIZE);
            bindImageTexture(0, hizTex, 0, false, 0, GL15.GL_WRITE_ONLY, GL30.GL_R32F);

            int groups = (HIZ_SIZE + 7) / 8;
            dispatchCompute(groups, groups, 1);
            memoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);

            GL20.glUseProgram(downsampleProg);
            int size = HIZ_SIZE;
            for (int mip = 1; mip < HIZ_MIPS; mip++) {
                size = Math.max(1, size >> 1);
                GL20.glUniform1i(uDownDstSize, size);
                bindImageTexture(0, hizTex, mip - 1, false, 0, GL15.GL_READ_ONLY, GL30.GL_R32F);
                bindImageTexture(1, hizTex, mip, false, 0, GL15.GL_WRITE_ONLY, GL30.GL_R32F);
                int g = (size + 7) / 8;
                dispatchCompute(g, g, 1);
                memoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
            }
            memoryBarrier(GL42.GL_TEXTURE_FETCH_BARRIER_BIT);
            if (lastFirstBuildGlErr == 0) {
                int err = GL11.glGetError();
                if (err != GL11.GL_NO_ERROR) {
                    lastFirstBuildGlErr = err;
                }
            }
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Hi-Z pyramid compute pass failed; disabling Hi-Z culling.", t);
            unsupportedOrFailed = true;
            return false;
        } finally {
            if (prevCmpMode != GL11.GL_NONE || (hasStencilTexturing && prevDsMode != GL11.GL_DEPTH_COMPONENT)) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTexId);
                if (prevCmpMode != GL11.GL_NONE) {
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE, prevCmpMode);
                }
                if (hasStencilTexturing && prevDsMode != GL11.GL_DEPTH_COMPONENT) {
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL43.GL_DEPTH_STENCIL_TEXTURE_MODE, prevDsMode);
                }
            }
            if (isValidImageRestore(prevImg0Name, prevImg0Access, prevImg0Fmt)) {
                bindImageTexture(0, prevImg0Name, prevImg0Level, prevImg0Layered, prevImg0Layer, prevImg0Access, prevImg0Fmt);
            } else {
                bindImageTexture(0, 0, 0, false, 0, GL15.GL_READ_ONLY, GL30.GL_R32F);
            }
            if (isValidImageRestore(prevImg1Name, prevImg1Access, prevImg1Fmt)) {
                bindImageTexture(1, prevImg1Name, prevImg1Level, prevImg1Layered, prevImg1Layer, prevImg1Access, prevImg1Fmt);
            } else {
                bindImageTexture(1, 0, 0, false, 0, GL15.GL_READ_ONLY, GL30.GL_R32F);
            }
            GL33.glBindSampler(0, prevSampler0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);
            GL20.glUseProgram(prevProgram);
        }
    }

    long dispatchOcclusionTest(Matrix4f viewProj, int writeSlot, int curCount, boolean checkSubRect) {
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        int prevSsboGeneric = GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
        int prevSsbo0 = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, 0);
        long prevSsbo0Size = prevSsbo0 != 0 ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, 0) : 0L;
        long prevSsbo0Start = prevSsbo0Size > 0L ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, 0) : 0L;
        int prevSsbo1 = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, 1);
        long prevSsbo1Size = prevSsbo1 != 0 ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, 1) : 0L;
        long prevSsbo1Start = prevSsbo1Size > 0L ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, 1) : 0L;
        try {
            GL33.glBindSampler(0, 0);
            GL20.glUseProgram(occProg);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, hizTex);
            GL20.glUniform1i(uOccHizTex, 0);

            matBuf.clear();
            viewProj.get(matBuf);
            matBuf.rewind();
            GL20.glUniformMatrix4fv(uOccViewProj, false, matBuf);

            int inBase = writeSlot * MAX_OBJECTS;
            int outBase = writeSlot * SLOT_VIS_STRIDE;
            GL20.glUniform1i(uOccCount, curCount);
            GL20.glUniform1i(uOccInBase, inBase);
            GL20.glUniform1i(uOccOutBase, outBase);
            GL20.glUniform1i(uOccHizSize, HIZ_SIZE);
            GL20.glUniform1i(uOccMaxMip, HIZ_MIPS - 1);
            if (uOccCheckSubRect >= 0) GL20.glUniform1i(uOccCheckSubRect, checkSubRect ? 1 : 0);
            if (uOccMetaOutIdx >= 0) GL20.glUniform1i(uOccMetaOutIdx, outBase + MAX_OBJECTS);

            GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, aabbSsbo);
            GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, visSsbo);

            dispatchCompute((curCount + 63) / 64, 1, 1);
            memoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL44.GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT);
            if (lastFirstDispatchGlErr == 0) {
                int err = GL11.glGetError();
                if (err != GL11.GL_NO_ERROR) {
                    lastFirstDispatchGlErr = err;
                }
            }
            long fence = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (fence == 0L) {
                throw new IllegalStateException("Cannot safely reuse the Hi-Z write slot without a GPU fence");
            }
            return fence;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Hi-Z occlusion compute dispatch failed; disabling Hi-Z culling.", t);
            unsupportedOrFailed = true;
            return 0L;
        } finally {
            if (prevSsbo0 != 0 && prevSsbo0Size > 0L) {
                GL30.glBindBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, 0, prevSsbo0, prevSsbo0Start, prevSsbo0Size);
            } else {
                GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, prevSsbo0);
            }
            if (prevSsbo1 != 0 && prevSsbo1Size > 0L) {
                GL30.glBindBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, 1, prevSsbo1, prevSsbo1Start, prevSsbo1Size);
            } else {
                GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, prevSsbo1);
            }
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, prevSsboGeneric);
            GL33.glBindSampler(0, prevSampler0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);
            GL20.glUseProgram(prevProgram);
        }
    }

    void destroyResources() {
        if (aabbSsbo != 0 || visSsbo != 0) {
            int oldAabb = aabbSsbo;
            int oldVis = visSsbo;
            int prevSsboGeneric = GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
            if (aabbSsbo != 0) {
                if (aabbMappedFloats != null) {
                    GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, aabbSsbo);
                    GL15.glUnmapBuffer(GL43.GL_SHADER_STORAGE_BUFFER);
                }
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, 0);
                GL15.glDeleteBuffers(aabbSsbo);
                aabbSsbo = 0;
            }
            if (visSsbo != 0) {
                if (visMappedInts != null) {
                    GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, visSsbo);
                    GL15.glUnmapBuffer(GL43.GL_SHADER_STORAGE_BUFFER);
                }
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, 0);
                GL15.glDeleteBuffers(visSsbo);
                visSsbo = 0;
            }
            if (prevSsboGeneric != 0 && prevSsboGeneric != oldAabb && prevSsboGeneric != oldVis) {
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, prevSsboGeneric);
            }
        }
        if (hizTex != 0) { GL11.glDeleteTextures(hizTex); hizTex = 0; }
        if (mip0Prog != 0) { GL20.glDeleteProgram(mip0Prog); mip0Prog = 0; }
        if (downsampleProg != 0) { GL20.glDeleteProgram(downsampleProg); downsampleProg = 0; }
        if (occProg != 0) { GL20.glDeleteProgram(occProg); occProg = 0; }
        aabbMappedFloats = null;
        visMappedInts = null;
        initialized = false;
    }

    private void texStorage2D(int target, int levels, int internalFormat, int width, int height) {
        if (useCore42) {
            GL42.glTexStorage2D(target, levels, internalFormat, width, height);
        } else {
            ARBTextureStorage.glTexStorage2D(target, levels, internalFormat, width, height);
        }
    }

    private void bindImageTexture(int unit, int texture, int level, boolean layered, int layer, int access, int format) {
        if (useCore42) {
            GL42.glBindImageTexture(unit, texture, level, layered, layer, access, format);
        } else {
            ARBShaderImageLoadStore.glBindImageTexture(unit, texture, level, layered, layer, access, format);
        }
    }

    private void memoryBarrier(int barriers) {
        if (useCore42) {
            GL42.glMemoryBarrier(barriers);
        } else {
            ARBShaderImageLoadStore.glMemoryBarrier(barriers);
        }
    }

    private void dispatchCompute(int x, int y, int z) {
        if (useCore43) {
            GL43.glDispatchCompute(x, y, z);
        } else {
            ARBComputeShader.glDispatchCompute(x, y, z);
        }
    }

    private void allocImmutable(int target, long bytes, int flags) {
        if (useCore44) {
            GL44.glBufferStorage(target, bytes, flags);
        } else {
            ARBBufferStorage.glBufferStorage(target, bytes, flags);
        }
    }

    private static boolean isValidImageRestore(int texName, int access, int fmt) {
        return texName != 0
                && GL11.glIsTexture(texName)
                && fmt != 0
                && (access == GL15.GL_READ_ONLY || access == GL15.GL_WRITE_ONLY || access == GL15.GL_READ_WRITE);
    }

    private int compileComputeProgram(String src) {
        if (useCore43) {
            try {
                return compileComputeProgramRaw(src);
            } catch (IllegalStateException primaryFailure) {
                String arbSrc = src.replaceFirst("#version\\s+430\\s+core", ARB_GLSL_HEADER.trim());
                return compileComputeProgramRaw(arbSrc);
            }
        }
        String arbSrc = src.replaceFirst("#version\\s+430\\s+core", ARB_GLSL_HEADER.trim());
        try {
            return compileComputeProgramRaw(arbSrc);
        } catch (IllegalStateException arbFailure) {
            return compileComputeProgramRaw(src);
        }
    }

    private static int compileComputeProgramRaw(String src) {
        int sh = 0;
        int prog = 0;
        try {
            sh = GL20.glCreateShader(GL43.GL_COMPUTE_SHADER);
            GL20.glShaderSource(sh, src);
            GL20.glCompileShader(sh);
            if (GL20.glGetShaderi(sh, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException("Hi-Z compute shader compile failed: " + GL20.glGetShaderInfoLog(sh));
            }
            prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, sh);
            GL20.glLinkProgram(prog);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException("Hi-Z compute program link failed: " + GL20.glGetProgramInfoLog(prog));
            }
            GL20.glDeleteShader(sh);
            return prog;
        } catch (Throwable t) {
            if (sh != 0) GL20.glDeleteShader(sh);
            if (prog != 0) GL20.glDeleteProgram(prog);
            throw t;
        }
    }
}
