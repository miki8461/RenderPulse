package com.renderpulse.client.hiz;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.renderpulse.platform.RenderPulsePlatform;
import com.renderpulse.client.ImmersivePortalsCompat;
import com.renderpulse.client.ModCompatRules;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.SableCompat;
import com.renderpulse.client.upscale.WorldUpscaler;
import com.renderpulse.config.RenderPulseConfigData;
import it.unimi.dsi.fastutil.ints.Int2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.AABB;
import com.mojang.math.Matrix4f;
import com.mojang.math.Vector3f;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ARBBufferStorage;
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
 * OpenGL 4.3+ Compute Shader Hi-Z 2.0 Depth Pyramid Occlusion Culler:
 * Builds a conservative 512x512 mipmapped max-depth pyramid AFTER BlockEntities & cached VBOs
 * render so dense industrial machines & chests occlude each other with tight 0.06m AABB bounds,
 * and harvests results 1 frame later via coherent persistent SSBOs with 0ns CPU stall.
 */
public final class HiZOcclusionCuller {

    private static final int HIZ_SIZE = 512;
    private static final int HIZ_MIPS = 10; // 512..1
    private static final int MAX_OBJECTS = 12288;
    private static final int SLOT_VIS_STRIDE = MAX_OBJECTS + 1;
    private static final int MAX_CHUNK_SUBMISSIONS = 8192;
    private static final int SLOTS = 3;
    private static final float AABB_INFLATE = 0.12f;
    private static final float CHUNK_AABB_INFLATE = 0.5f;

    private static final long[][] SLOT_KEYS = new long[SLOTS][MAX_OBJECTS];
    private static final byte[][] SLOT_KINDS = new byte[SLOTS][MAX_OBJECTS]; // 0 = BER, 1 = Entity, 2 = ChunkSection
    private static final int[] SLOT_COUNTS = new int[SLOTS];
    private static final long[] FENCES = new long[SLOTS];
    private static final double[] SLOT_CAM_X = new double[SLOTS];
    private static final double[] SLOT_CAM_Y = new double[SLOTS];
    private static final double[] SLOT_CAM_Z = new double[SLOTS];
    private static final float[] SLOT_LOOK_X = new float[SLOTS];
    private static final float[] SLOT_LOOK_Y = new float[SLOTS];
    private static final float[] SLOT_LOOK_Z = new float[SLOTS];

    private static Long2ByteOpenHashMap berStreakFront = new Long2ByteOpenHashMap();
    private static Long2ByteOpenHashMap berStreakBack = new Long2ByteOpenHashMap();
    private static Int2ByteOpenHashMap entStreakFront = new Int2ByteOpenHashMap();
    private static Int2ByteOpenHashMap entStreakBack = new Int2ByteOpenHashMap();
    private static Long2ByteOpenHashMap chunkStreakFront = new Long2ByteOpenHashMap();
    private static Long2ByteOpenHashMap chunkStreakBack = new Long2ByteOpenHashMap();
    private static final LongOpenHashSet SUBMITTED_CHUNKS = new LongOpenHashSet(1024);

    private static int mip0Prog = 0;
    private static int downsampleProg = 0;
    private static int occProg = 0;
    private static int hizTex = 0;
    private static int aabbSsbo = 0;
    private static int visSsbo = 0;

    private static FloatBuffer aabbMappedFloats = null;
    private static IntBuffer visMappedInts = null;
    private static boolean initialized = false;
    private static boolean unsupportedOrFailed = false;

    private static int uMip0DepthTex = -1, uMip0DepthSize = -1, uMip0HizSize = -1;
    private static int uDownDstSize = -1;
    private static int uOccHizTex = -1, uOccViewProj = -1, uOccCount = -1;
    private static int uOccInBase = -1, uOccOutBase = -1, uOccHizSize = -1, uOccMaxMip = -1;
    private static int uOccCheckSubRect = -1, uOccMetaOutIdx = -1;

    private static final FloatBuffer MAT_BUF = BufferUtils.createFloatBuffer(16);
    private static final Matrix4f FRAME_VIEW_PROJ = new Matrix4f();

    private static int writeSlot = 0;
    private static int curCount = 0;
    private static boolean pyramidReady = false;
    private static boolean acceptingSubmissions = false;
    private static boolean writeSlotReady = false;
    private static boolean allowOcclusionThisFrame = false;
    private static boolean allowNearChunkOcclusionThisFrame = false;
    private static boolean allowChunkOcclusionThisFrame = false;
    private static boolean frameShaderActive = false;
    private static boolean framePathTracingShader = false;
    private static float frameObjInflate = AABB_INFLATE;
    private static float frameChunkInflate = CHUNK_AABB_INFLATE;

    private static double frameCamX, frameCamY, frameCamZ;
    private static float frameLookX, frameLookY, frameLookZ;
    private static int frameCamSecX, frameCamSecY, frameCamSecZ;
    private static double lastHarvestedCamX, lastHarvestedCamY, lastHarvestedCamZ;
    private static float lastHarvestedLookX, lastHarvestedLookY, lastHarvestedLookZ;
    private static boolean hasHarvestedResults = false;

    private static int chunkSubmittedThisFrame = 0;
    private static int frameTested = 0;
    private static int frameCulled = 0;
    private static int frameChunkTested = 0;
    private static int frameChunkCulled = 0;
    private static boolean loggedFirstBuild = false;
    private static volatile int lastTestedCount = 0;
    private static volatile int lastCulledCount = 0;
    private static volatile int lastChunkTestedCount = 0;
    private static volatile int lastChunkCulledCount = 0;

    private static int cachedDepthTexId = 0;
    private static int cachedDepthW = 0;
    private static int cachedDepthH = 0;
    private static int cachedDepthFbo = -1;
    private static int cachedWinW = -1;
    private static int cachedWinH = -1;
    private static int cachedIrisDepthVer = Integer.MIN_VALUE;
    private static int depthVerifyCountdown = 0;
    private static boolean cachedShaderState = false;
    private static Object cachedLevelRef = null;
    private static Object lastBeginLevel = null;
    private static String lastBeginPackName = "";
    private static Object lastBeginPackToken = null;
    private static boolean gpuDetectedSubRect = false;
    private static int gpuDetectedSubRectCutoff = 0;
    private static int subRectDetectStreak = 0;
    private static boolean loggedShaderDistortionYield = false;
    private static volatile String activeShaderYieldReason = null;

    static {
        berStreakFront.defaultReturnValue((byte) 0);
        berStreakBack.defaultReturnValue((byte) 0);
        entStreakFront.defaultReturnValue((byte) 0);
        entStreakBack.defaultReturnValue((byte) 0);
        chunkStreakFront.defaultReturnValue((byte) 0);
        chunkStreakBack.defaultReturnValue((byte) 0);
    }

    private HiZOcclusionCuller() {}

    public static int getLastTestedCount() { return lastTestedCount; }
    public static int getLastCulledCount() { return lastCulledCount; }
    public static int getLastChunkTestedCount() { return lastChunkTestedCount; }
    public static int getLastChunkCulledCount() { return lastChunkCulledCount; }
    public static boolean isHardwareSupported() { return initialized && !unsupportedOrFailed; }
    public static boolean isAllowingOcclusionThisFrame() { return allowOcclusionThisFrame; }
    public static boolean isAllowingChunkOcclusionThisFrame() { return allowChunkOcclusionThisFrame; }
    public static boolean isUnsupportedOrFailed() { return unsupportedOrFailed; }
    public static boolean isYieldedForShaderDistortion() { return activeShaderYieldReason != null; }
    public static String getShaderDistortionYieldReason() { return activeShaderYieldReason != null ? activeShaderYieldReason : ""; }

    public static boolean isActive() {
        return !unsupportedOrFailed
                && activeShaderYieldReason == null
                && RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.enableGpuHiZOcclusion
                && !RenderPulsePlatform.isVulkanModPresent()
                && !RenderPulsePlatform.isVivecraftPresent()
                && !OculusCompat.isRenderingShadows()
                && !com.renderpulse.client.RenderPassContext.isNestedOrPortalPass();
    }

    private static boolean loggedSubworldChunkYield = false;

    public static boolean isChunkHiZActive() {
        String subworldMod = RenderPulsePlatform.getPhysicsSubworldMod();
        if (subworldMod != null && !SableCompat.hasPlotGridCheck()) {
            if (!loggedSubworldChunkYield) {
                loggedSubworldChunkYield = true;
                RenderPulsePlatform.LOGGER.info(
                        "Detected physics subworld mod '{}'; automatically yielding Chunk Hi-Z to keep subworld structures intact.",
                        subworldMod
                );
            }
            return false;
        }
        return isActive() && RenderPulseConfigData.enableChunkHiZOcclusion;
    }

    public static void onAfterBlockEntitiesStage() {
        onAfterBlockEntities();
    }

    public static void beginFrame(Camera cam, Matrix4f viewMat, Matrix4f projMat) {
        lastTestedCount = frameTested;
        lastCulledCount = frameCulled;
        lastChunkTestedCount = frameChunkTested;
        lastChunkCulledCount = frameChunkCulled;
        frameTested = 0;
        frameCulled = 0;
        frameChunkTested = 0;
        frameChunkCulled = 0;
        chunkSubmittedThisFrame = 0;
        SUBMITTED_CHUNKS.clear();
        acceptingSubmissions = false;
        writeSlotReady = false;
        curCount = 0;
        pyramidReady = false;

        if (!RenderPulseConfigData.masterEnabled || !RenderPulseConfigData.enableGpuHiZOcclusion) {
            if (hasHarvestedResults || !berStreakFront.isEmpty() || !entStreakFront.isEmpty() || !chunkStreakFront.isEmpty()) {
                clearVisibilityState();
            }
            activeShaderYieldReason = null;
            allowOcclusionThisFrame = false;
            allowNearChunkOcclusionThisFrame = false;
            allowChunkOcclusionThisFrame = false;
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        Object curLvl = mc != null ? mc.level : null;
        boolean shaderNow = OculusCompat.isShaderPackInUse();
        String curPack = shaderNow ? OculusCompat.getCurrentShaderPackName() : "";
        Object curPackToken = shaderNow ? OculusCompat.getCurrentPackToken() : null;
        if (curLvl != lastBeginLevel
                || !OculusCompat.samePackIdentity(curPackToken, lastBeginPackToken, curPack, lastBeginPackName)
                || !curPack.equals(lastBeginPackName)) {
            lastBeginLevel = curLvl;
            lastBeginPackName = curPack;
            lastBeginPackToken = curPackToken;
            gpuDetectedSubRect = false;
            gpuDetectedSubRectCutoff = 0;
            subRectDetectStreak = 0;
            loggedShaderDistortionYield = false;
            activeShaderYieldReason = null;
            invalidateDepthCache();
        }

        String optionYield = shaderNow ? OculusCompat.getDepthDistortionReason() : null;
        if (optionYield != null || gpuDetectedSubRect) {
            String reason = optionYield != null
                    ? optionYield
                    : String.format(java.util.Locale.ROOT, "Scaled Depth ~%d%% (TAAU)",
                    Math.max(10, Math.round((gpuDetectedSubRectCutoff + 1) * 100.0f / HIZ_SIZE)));
            activeShaderYieldReason = reason;
            if (!loggedShaderDistortionYield) {
                loggedShaderDistortionYield = true;
                RenderPulsePlatform.LOGGER.info(
                        "Detected depth/projection-modifying shader feature ({}) in pack '{}'; automatically yielding Hi-Z occlusion to prevent flickering/missing chests and distant terrain.",
                        reason, curPack
                );
            }
            if (hasHarvestedResults || !berStreakFront.isEmpty() || !entStreakFront.isEmpty() || !chunkStreakFront.isEmpty()) {
                clearVisibilityState();
            }
            allowOcclusionThisFrame = false;
            allowNearChunkOcclusionThisFrame = false;
            allowChunkOcclusionThisFrame = false;
            return;
        }
        activeShaderYieldReason = null;

        if (cam == null || !isActive() || !ensureResources()) {
            allowOcclusionThisFrame = false;
            allowNearChunkOcclusionThisFrame = false;
            allowChunkOcclusionThisFrame = false;
            return;
        }

        Vec3 camPos = cam.getPosition();
        Vector3f look = cam.getLookVector();
        frameCamX = camPos.x;
        frameCamY = camPos.y;
        frameCamZ = camPos.z;
        frameCamSecX = (int) Math.floor(frameCamX) >> 4;
        frameCamSecY = (int) Math.floor(frameCamY) >> 4;
        frameCamSecZ = (int) Math.floor(frameCamZ) >> 4;
        frameLookX = look.x();
        frameLookY = look.y();
        frameLookZ = look.z();

        // Harvest most recent finished slot without stalling CPU; fall back to 2-frame-old slot under deep GPU queues
        int slot1 = (writeSlot + SLOTS - 1) % SLOTS;
        int slot2 = (writeSlot + SLOTS - 2) % SLOTS;
        boolean harvestedNewest = false;
        if (FENCES[slot1] != 0L) {
            int res = GL32.glClientWaitSync(FENCES[slot1], 0, 0L);
            if (res == GL32.GL_ALREADY_SIGNALED || res == GL32.GL_CONDITION_SATISFIED) {
                harvestSlotResults(slot1);
                GL32.glDeleteSync(FENCES[slot1]);
                FENCES[slot1] = 0L;
                harvestedNewest = true;
            }
        }
        if (FENCES[slot2] != 0L) {
            int res2 = GL32.glClientWaitSync(FENCES[slot2], 0, 0L);
            if (res2 == GL32.GL_ALREADY_SIGNALED || res2 == GL32.GL_CONDITION_SATISFIED) {
                if (!harvestedNewest) {
                    harvestSlotResults(slot2);
                }
                GL32.glDeleteSync(FENCES[slot2]);
                FENCES[slot2] = 0L;
            }
        }

        if (gpuDetectedSubRect) {
            allowOcclusionThisFrame = false;
            allowNearChunkOcclusionThisFrame = false;
            allowChunkOcclusionThisFrame = false;
            return;
        }

        // Camera motion safety guards against pop-in on teleports, sharp snaps, or unharvested initial frames
        boolean ptShader = shaderNow && OculusCompat.isPathTracingOrVoxelGiShader();
        frameShaderActive = shaderNow;
        framePathTracingShader = ptShader;
        if (hasHarvestedResults) {
            double dx = frameCamX - lastHarvestedCamX;
            double dy = frameCamY - lastHarvestedCamY;
            double dz = frameCamZ - lastHarvestedCamZ;
            double movedSq = dx * dx + dy * dy + dz * dz;
            float dot = frameLookX * lastHarvestedLookX
                    + frameLookY * lastHarvestedLookY
                    + frameLookZ * lastHarvestedLookZ;
            float objDotLimit = ptShader ? 0.997f : (shaderNow ? 0.994f : 0.985f);
            double objMoveLimit = ptShader ? 0.16 : (shaderNow ? 0.25 : 0.49);
            float chunkDotLimit = ptShader ? 0.997f : (shaderNow ? 0.993f : 0.975f);
            float nearChunkDotLimit = ptShader ? 0.9985f : (shaderNow ? 0.995f : 0.990f);
            double chunkMoveLimit = ptShader ? 0.49 : (shaderNow ? 0.64 : 1.0);
            allowOcclusionThisFrame = (movedSq <= objMoveLimit) && (dot >= objDotLimit);
            allowNearChunkOcclusionThisFrame = (movedSq <= 0.25) && (dot >= nearChunkDotLimit);
            allowChunkOcclusionThisFrame = (movedSq <= chunkMoveLimit) && (dot >= chunkDotLimit);
            float moveDist = (float) Math.sqrt(Math.min(movedSq, 4.0));
            float rotMargin = (dot < 0.998f) ? Math.min(1.0f, (1.0f - Math.max(0.0f, dot)) * 20.0f) : 0.0f;
            float objBaseInflate = shaderNow ? 0.14f : AABB_INFLATE;
            frameObjInflate = Math.min(0.35f, objBaseInflate + moveDist * 0.25f + rotMargin * 0.15f);
            float baseInflate = ptShader ? 0.85f : (shaderNow ? 0.65f : CHUNK_AABB_INFLATE);
            float maxInflate = ptShader ? 1.75f : 1.25f;
            frameChunkInflate = Math.min(maxInflate, baseInflate + moveDist * 0.8f + rotMargin * 0.5f);
        } else {
            allowOcclusionThisFrame = false;
            allowNearChunkOcclusionThisFrame = false;
            allowChunkOcclusionThisFrame = false;
            frameObjInflate = shaderNow ? 0.14f : AABB_INFLATE;
            frameChunkInflate = ptShader ? 0.85f : CHUNK_AABB_INFLATE;
        }

        // Guard writeSlot fence before writing new AABBs
        if (FENCES[writeSlot] != 0L) {
            int wres = GL32.glClientWaitSync(FENCES[writeSlot], 0, 0L);
            if (wres != GL32.GL_ALREADY_SIGNALED && wres != GL32.GL_CONDITION_SATISFIED) {
                return;
            }
            GL32.glDeleteSync(FENCES[writeSlot]);
            FENCES[writeSlot] = 0L;
        }

        FRAME_VIEW_PROJ.load(projMat);
        FRAME_VIEW_PROJ.multiply(viewMat);
        curCount = 0;
        writeSlotReady = true;
        acceptingSubmissions = true;
    }

    private static int queryBoundDepthTexture(int fbo) {
        // Reject multisampled FBOs whose depth attachment is GL_TEXTURE_2D_MULTISAMPLE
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

    private static void harvestSlotResults(int slot) {
        int count = SLOT_COUNTS[slot];
        if (count <= 0 || visMappedInts == null) return;
        int base = slot * SLOT_VIS_STRIDE;
        int subRectCutoff = visMappedInts.get(base + MAX_OBJECTS);
        if (subRectCutoff > 0 && OculusCompat.isShaderPackInUse()) {
            berStreakFront.clear();
            berStreakBack.clear();
            entStreakFront.clear();
            entStreakBack.clear();
            chunkStreakFront.clear();
            chunkStreakBack.clear();
            hasHarvestedResults = false;
            subRectDetectStreak++;
            if (subRectDetectStreak >= 3) {
                gpuDetectedSubRect = true;
                gpuDetectedSubRectCutoff = subRectCutoff;
            }
            return;
        }
        subRectDetectStreak = 0;

        berStreakBack.clear();
        entStreakBack.clear();
        chunkStreakBack.clear();
        long[] keys = SLOT_KEYS[slot];
        byte[] kinds = SLOT_KINDS[slot];
        for (int i = 0; i < count; i++) {
            if (visMappedInts.get(base + i) != 0) {
                continue;
            }
            byte kind = kinds[i];
            if (kind == 0) {
                long k = keys[i];
                berStreakBack.put(k, (byte) Math.min(4, berStreakFront.get(k) + 1));
            } else if (kind == 1) {
                int k = (int) keys[i];
                entStreakBack.put(k, (byte) Math.min(4, entStreakFront.get(k) + 1));
            } else {
                long secKey = keys[i];
                chunkStreakBack.put(secKey, (byte) Math.min(4, chunkStreakFront.get(secKey) + 1));
            }
        }
        Long2ByteOpenHashMap tmpBer = berStreakFront;
        berStreakFront = berStreakBack;
        berStreakBack = tmpBer;
        Int2ByteOpenHashMap tmpEnt = entStreakFront;
        entStreakFront = entStreakBack;
        entStreakBack = tmpEnt;
        Long2ByteOpenHashMap tmpChk = chunkStreakFront;
        chunkStreakFront = chunkStreakBack;
        chunkStreakBack = tmpChk;
        lastHarvestedCamX = SLOT_CAM_X[slot];
        lastHarvestedCamY = SLOT_CAM_Y[slot];
        lastHarvestedCamZ = SLOT_CAM_Z[slot];
        lastHarvestedLookX = SLOT_LOOK_X[slot];
        lastHarvestedLookY = SLOT_LOOK_Y[slot];
        lastHarvestedLookZ = SLOT_LOOK_Z[slot];
        hasHarvestedResults = true;
    }

    private static void clearVisibilityState() {
        berStreakFront.clear();
        berStreakBack.clear();
        entStreakFront.clear();
        entStreakBack.clear();
        chunkStreakFront.clear();
        chunkStreakBack.clear();
        for (int i = 0; i < SLOTS; i++) {
            SLOT_COUNTS[i] = 0;
        }
        hasHarvestedResults = false;
    }

    public static void invalidateChunkSection(int chunkX, int chunkY, int chunkZ) {
        if (chunkStreakFront.isEmpty() && chunkStreakBack.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.isSameThread()) {
            return;
        }
        long key = SectionPos.asLong(chunkX, chunkY, chunkZ);
        chunkStreakFront.remove(key);
        chunkStreakBack.remove(key);
    }

    public static boolean testAndSubmitBer(long posLong, AABB worldAabb) {
        return testAndSubmit(posLong, (byte) 0, worldAabb);
    }

    public static boolean testAndSubmitEntity(int entityId, AABB worldAabb) {
        return testAndSubmit(entityId, (byte) 1, worldAabb);
    }

    public static boolean testAndSubmitChunkSection(int chunkX, int chunkY, int chunkZ) {
        if (!acceptingSubmissions || aabbMappedFloats == null || OculusCompat.isRenderingShadows()) {
            return false;
        }
        if (ModCompatRules.isShipyardChunkCoords(chunkX, chunkZ)
                || com.renderpulse.client.SableCompat.isInPlotGrid(Minecraft.getInstance().level, chunkX, chunkZ)) {
            return false;
        }
        int cheb = Math.max(Math.abs(chunkX - frameCamSecX),
                Math.max(Math.abs(chunkY - frameCamSecY), Math.abs(chunkZ - frameCamSecZ)));
        if (cheb <= 1 || cheb > 64) {
            return false;
        }
        boolean allowed = (cheb >= 3) ? allowChunkOcclusionThisFrame : allowNearChunkOcclusionThisFrame;
        int reqStreak = (frameShaderActive || framePathTracingShader || cheb < 4) ? 2 : 1;
        long secKey = SectionPos.asLong(chunkX, chunkY, chunkZ);
        if (SUBMITTED_CHUNKS.add(secKey)) {
            frameChunkTested++;
            if (chunkSubmittedThisFrame < MAX_CHUNK_SUBMISSIONS && curCount < MAX_OBJECTS) {
                int wx = chunkX << 4;
                int wy = chunkY << 4;
                int wz = chunkZ << 4;
                float inflate = frameChunkInflate;
                int idx = curCount++;
                chunkSubmittedThisFrame++;
                SLOT_KEYS[writeSlot][idx] = secKey;
                SLOT_KINDS[writeSlot][idx] = (byte) 2;
                int fBase = (writeSlot * MAX_OBJECTS + idx) * 8;
                aabbMappedFloats.put(fBase, (float) (wx - frameCamX) - inflate);
                aabbMappedFloats.put(fBase + 1, (float) (wy - frameCamY) - inflate);
                aabbMappedFloats.put(fBase + 2, (float) (wz - frameCamZ) - inflate);
                aabbMappedFloats.put(fBase + 3, 0.0f);
                aabbMappedFloats.put(fBase + 4, (float) ((wx + 16) - frameCamX) + inflate);
                aabbMappedFloats.put(fBase + 5, (float) ((wy + 16) - frameCamY) + inflate);
                aabbMappedFloats.put(fBase + 6, (float) ((wz + 16) - frameCamZ) + inflate);
                aabbMappedFloats.put(fBase + 7, 0.0f);
            }
            boolean culled = allowed && chunkStreakFront.get(secKey) >= reqStreak;
            if (culled) {
                frameChunkCulled++;
            }
            return culled;
        }
        return allowed && chunkStreakFront.get(secKey) >= reqStreak;
    }

    private static boolean testAndSubmit(long key, byte kind, AABB worldAabb) {
        if (!acceptingSubmissions || aabbMappedFloats == null) {
            return false;
        }
        if (Math.abs(worldAabb.minX) >= ModCompatRules.SHIPYARD_BLOCK_THRESHOLD
                || Math.abs(worldAabb.minZ) >= ModCompatRules.SHIPYARD_BLOCK_THRESHOLD) {
            return false;
        }

        float inflate = frameObjInflate;
        float minX = (float) (worldAabb.minX - frameCamX) - inflate;
        float minY = (float) (worldAabb.minY - frameCamY) - inflate;
        float minZ = (float) (worldAabb.minZ - frameCamZ) - inflate;
        float maxX = (float) (worldAabb.maxX - frameCamX) + inflate;
        float maxY = (float) (worldAabb.maxY - frameCamY) + inflate;
        float maxZ = (float) (worldAabb.maxZ - frameCamZ) + inflate;

        // Always re-submit occluded objects so they reappear immediately when uncovered
        if (curCount < MAX_OBJECTS) {
            int idx = curCount++;
            SLOT_KEYS[writeSlot][idx] = key;
            SLOT_KINDS[writeSlot][idx] = kind;
            int fBase = (writeSlot * MAX_OBJECTS + idx) * 8;
            aabbMappedFloats.put(fBase, minX);
            aabbMappedFloats.put(fBase + 1, minY);
            aabbMappedFloats.put(fBase + 2, minZ);
            aabbMappedFloats.put(fBase + 3, 0.0f);
            aabbMappedFloats.put(fBase + 4, maxX);
            aabbMappedFloats.put(fBase + 5, maxY);
            aabbMappedFloats.put(fBase + 6, maxZ);
            aabbMappedFloats.put(fBase + 7, 0.0f);
        }

        frameTested++;
        if (!allowOcclusionThisFrame) {
            return false;
        }

        float cx = (minX + maxX) * 0.5f;
        float cy = (minY + maxY) * 0.5f;
        float cz = (minZ + maxZ) * 0.5f;
        float nearSafeDistSq = (kind == 0) ? 16.0f : 9.0f;
        if (cx * cx + cy * cy + cz * cz <= nearSafeDistSq) {
            return false;
        }

        byte streak = (kind == 0) ? berStreakFront.get(key) : entStreakFront.get((int) key);
        if (streak >= 2) {
            frameCulled++;
            return true;
        }
        return false;
    }

    private static boolean isValidImageRestore(int texName, int access, int fmt) {
        return texName != 0
                && GL11.glIsTexture(texName)
                && fmt != 0
                && (access == GL15.GL_READ_ONLY || access == GL15.GL_WRITE_ONLY || access == GL15.GL_READ_WRITE);
    }

    private static boolean buildHiZPyramid(int depthTexId, int depthW, int depthH) {
        // MIP0_COMP caps each source tile to 16x16 samples.  Above 16x the
        // fixed 512px pyramid that cap would miss farther depth and cease to
        // be conservative, so yield Hi-Z for this unusual resolution.
        if ((long) depthW > (long) HIZ_SIZE * 16L || (long) depthH > (long) HIZ_SIZE * 16L) {
            return false;
        }
        int prevProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
        int prevActiveTex = GlStateManager._getInteger(GL13.GL_ACTIVE_TEXTURE);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GlStateManager._getInteger(GL11.GL_TEXTURE_BINDING_2D);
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
            BufferUploader.reset();
            GL33.glBindSampler(0, 0);
            GlStateManager._glUseProgram(mip0Prog);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(depthTexId);
            prevCmpMode = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE);
            if (prevCmpMode != GL11.GL_NONE) {
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
            }
            prevDsMode = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL43.GL_DEPTH_STENCIL_TEXTURE_MODE);
            if (prevDsMode != GL11.GL_DEPTH_COMPONENT) {
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL43.GL_DEPTH_STENCIL_TEXTURE_MODE, GL11.GL_DEPTH_COMPONENT);
            }
            GL20.glUniform1i(uMip0DepthTex, 0);
            GL20.glUniform2i(uMip0DepthSize, depthW, depthH);
            GL20.glUniform1i(uMip0HizSize, HIZ_SIZE);
            GL42.glBindImageTexture(0, hizTex, 0, false, 0, GL15.GL_WRITE_ONLY, GL30.GL_R32F);

            int groups = (HIZ_SIZE + 7) / 8;
            GL43.glDispatchCompute(groups, groups, 1);
            GL42.glMemoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);

            GlStateManager._glUseProgram(downsampleProg);
            int size = HIZ_SIZE;
            for (int mip = 1; mip < HIZ_MIPS; mip++) {
                size = Math.max(1, size >> 1);
                GL20.glUniform1i(uDownDstSize, size);
                GL42.glBindImageTexture(0, hizTex, mip - 1, false, 0, GL15.GL_READ_ONLY, GL30.GL_R32F);
                GL42.glBindImageTexture(1, hizTex, mip, false, 0, GL15.GL_WRITE_ONLY, GL30.GL_R32F);
                int g = (size + 7) / 8;
                GL43.glDispatchCompute(g, g, 1);
                GL42.glMemoryBarrier(GL42.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
            }

            GL42.glMemoryBarrier(GL42.GL_TEXTURE_FETCH_BARRIER_BIT);
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Hi-Z pyramid compute pass failed; disabling Hi-Z culling.", t);
            unsupportedOrFailed = true;
            return false;
        } finally {
            if (prevCmpMode != GL11.GL_NONE || prevDsMode != GL11.GL_DEPTH_COMPONENT) {
                GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                GlStateManager._bindTexture(depthTexId);
                if (prevCmpMode != GL11.GL_NONE) {
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE, prevCmpMode);
                }
                if (prevDsMode != GL11.GL_DEPTH_COMPONENT) {
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL43.GL_DEPTH_STENCIL_TEXTURE_MODE, prevDsMode);
                }
            }
            if (isValidImageRestore(prevImg0Name, prevImg0Access, prevImg0Fmt)) {
                GL42.glBindImageTexture(0, prevImg0Name, prevImg0Level, prevImg0Layered, prevImg0Layer, prevImg0Access, prevImg0Fmt);
            } else {
                GL42.glBindImageTexture(0, 0, 0, false, 0, GL15.GL_READ_ONLY, GL30.GL_R32F);
            }
            if (isValidImageRestore(prevImg1Name, prevImg1Access, prevImg1Fmt)) {
                GL42.glBindImageTexture(1, prevImg1Name, prevImg1Level, prevImg1Layered, prevImg1Layer, prevImg1Access, prevImg1Fmt);
            } else {
                GL42.glBindImageTexture(1, 0, 0, false, 0, GL15.GL_READ_ONLY, GL30.GL_R32F);
            }
            GL33.glBindSampler(0, prevSampler0);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(prevTex0);
            GlStateManager._activeTexture(prevActiveTex);
            GlStateManager._glUseProgram(prevProgram);
            BufferUploader.reset();
        }
    }

    public static void onAfterBlockEntities() {
        acceptingSubmissions = false;
        if (!writeSlotReady || curCount <= 0 || unsupportedOrFailed || !isActive()) {
            writeSlotReady = false;
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        RenderTarget activeMain = mc.getMainRenderTarget();
        int winW = (activeMain != null && activeMain.width > 0) ? activeMain.width : mc.getWindow().getWidth();
        int winH = (activeMain != null && activeMain.height > 0) ? activeMain.height : mc.getWindow().getHeight();
        boolean shaderNow = OculusCompat.isShaderPackInUse();
        Object lvl = mc.level;
        int curFbo = GlStateManager._getInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int irisDepthVer = WorldUpscaler.getIrisDepthVersion(activeMain);

        if (cachedDepthTexId <= 0 || curFbo != cachedDepthFbo || winW != cachedWinW || winH != cachedWinH
                || shaderNow != cachedShaderState || lvl != cachedLevelRef
                || irisDepthVer != cachedIrisDepthVer || !GL11.glIsTexture(cachedDepthTexId)
                || --depthVerifyCountdown <= 0) {
            int depthTexId = 0;
            int depthW = 0;
            int depthH = 0;
            int probeActiveTex = GlStateManager._getInteger(GL13.GL_ACTIVE_TEXTURE);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            int probeTex0 = GlStateManager._getInteger(GL11.GL_TEXTURE_BINDING_2D);
            try {
                if (curFbo != 0) {
                    depthTexId = queryBoundDepthTexture(curFbo);
                    if (depthTexId > 0) {
                        GlStateManager._bindTexture(depthTexId);
                        depthW = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
                        depthH = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
                    }
                }

                if (depthTexId <= 0 || depthW <= 0 || depthH <= 0) {
                    RenderTarget main = mc.getMainRenderTarget();
                    if (main == null || main.width <= 0 || main.height <= 0 || main.getDepthTextureId() == 0) {
                        return;
                    }
                    depthTexId = main.getDepthTextureId();
                    depthW = main.width;
                    depthH = main.height;
                }
            } finally {
                GlStateManager._activeTexture(GL13.GL_TEXTURE0);
                GlStateManager._bindTexture(probeTex0);
                GlStateManager._activeTexture(probeActiveTex);
            }

            cachedDepthTexId = depthTexId;
            cachedDepthW = depthW;
            cachedDepthH = depthH;
            cachedDepthFbo = curFbo;
            cachedWinW = winW;
            cachedWinH = winH;
            cachedShaderState = shaderNow;
            cachedLevelRef = lvl;
            cachedIrisDepthVer = irisDepthVer;
            depthVerifyCountdown = 120;
        }

        if (!buildHiZPyramid(cachedDepthTexId, cachedDepthW, cachedDepthH)) {
            return;
        }
        pyramidReady = true;
        if (!loggedFirstBuild) {
            loggedFirstBuild = true;
            RenderPulsePlatform.LOGGER.info("Hi-Z 2.0 Compute Culler active (512x512 full-depth, depthTex={}, {}x{}, FBO={})",
                    cachedDepthTexId, cachedDepthW, cachedDepthH, cachedDepthFbo);
        }

        int prevProgram = GlStateManager._getInteger(GL20.GL_CURRENT_PROGRAM);
        int prevActiveTex = GlStateManager._getInteger(GL13.GL_ACTIVE_TEXTURE);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GlStateManager._getInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        int prevSsboGeneric = GlStateManager._getInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
        int prevSsbo0 = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, 0);
        long prevSsbo0Size = prevSsbo0 != 0 ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, 0) : 0L;
        long prevSsbo0Start = prevSsbo0Size > 0L ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, 0) : 0L;
        int prevSsbo1 = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, 1);
        long prevSsbo1Size = prevSsbo1 != 0 ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, 1) : 0L;
        long prevSsbo1Start = prevSsbo1Size > 0L ? GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, 1) : 0L;
        try {
            BufferUploader.reset();
            GL33.glBindSampler(0, 0);
            GlStateManager._glUseProgram(occProg);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(hizTex);
            GL20.glUniform1i(uOccHizTex, 0);

            MAT_BUF.clear();
            FRAME_VIEW_PROJ.store(MAT_BUF);
            MAT_BUF.rewind();
            GL20.glUniformMatrix4fv(uOccViewProj, false, MAT_BUF);

            int inBase = writeSlot * MAX_OBJECTS;
            int outBase = writeSlot * SLOT_VIS_STRIDE;
            GL20.glUniform1i(uOccCount, curCount);
            GL20.glUniform1i(uOccInBase, inBase);
            GL20.glUniform1i(uOccOutBase, outBase);
            GL20.glUniform1i(uOccHizSize, HIZ_SIZE);
            GL20.glUniform1i(uOccMaxMip, HIZ_MIPS - 1);
            if (uOccCheckSubRect >= 0) GL20.glUniform1i(uOccCheckSubRect, (shaderNow && !gpuDetectedSubRect) ? 1 : 0);
            if (uOccMetaOutIdx >= 0) GL20.glUniform1i(uOccMetaOutIdx, outBase + MAX_OBJECTS);

            GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, aabbSsbo);
            GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, visSsbo);

            GL43.glDispatchCompute((curCount + 63) / 64, 1, 1);
            GL42.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT | GL44.GL_CLIENT_MAPPED_BUFFER_BARRIER_BIT);

            long fence = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (fence == 0L) {
                throw new IllegalStateException("Cannot safely reuse the Hi-Z write slot without a GPU fence");
            }
            SLOT_COUNTS[writeSlot] = curCount;
            SLOT_CAM_X[writeSlot] = frameCamX;
            SLOT_CAM_Y[writeSlot] = frameCamY;
            SLOT_CAM_Z[writeSlot] = frameCamZ;
            SLOT_LOOK_X[writeSlot] = frameLookX;
            SLOT_LOOK_Y[writeSlot] = frameLookY;
            SLOT_LOOK_Z[writeSlot] = frameLookZ;
            FENCES[writeSlot] = fence;
            writeSlot = (writeSlot + 1) % SLOTS;
            writeSlotReady = false;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Hi-Z occlusion compute dispatch failed; disabling Hi-Z culling.", t);
            unsupportedOrFailed = true;
            writeSlotReady = false;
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
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(prevTex0);
            GlStateManager._activeTexture(prevActiveTex);
            GlStateManager._glUseProgram(prevProgram);
            BufferUploader.reset();
        }
    }

    private static boolean ensureResources() {
        if (unsupportedOrFailed) return false;
        if (initialized) return true;
        GLCapabilities caps = GL.getCapabilities();
        if (!caps.OpenGL43 || (!caps.OpenGL44 && !caps.GL_ARB_buffer_storage)) {
            RenderPulsePlatform.LOGGER.info("OpenGL 4.3+ / Persistent SSBO not supported; Hi-Z compute culling disabled.");
            unsupportedOrFailed = true;
            return false;
        }
        int prevActiveTex = GlStateManager._getInteger(GL13.GL_ACTIVE_TEXTURE);
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GlStateManager._getInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSsboGeneric = GlStateManager._getInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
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
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(hizTex);
            GL42.glTexStorage2D(GL11.GL_TEXTURE_2D, HIZ_MIPS, GL30.GL_R32F, HIZ_SIZE, HIZ_SIZE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST_MIPMAP_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            long aabbBytes = (long) SLOTS * MAX_OBJECTS * 32L;
            int aabbStorageFlags = GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
            aabbSsbo = GlStateManager._glGenBuffers();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, aabbSsbo);
            allocImmutable(GL43.GL_SHADER_STORAGE_BUFFER, aabbBytes, aabbStorageFlags, caps.OpenGL44);
            ByteBuffer ab = GL30.glMapBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, 0L, aabbBytes,
                    aabbStorageFlags | GL30.GL_MAP_UNSYNCHRONIZED_BIT);
            if (ab == null) throw new IllegalStateException("Failed to map Hi-Z AABB SSBO");
            ab.order(ByteOrder.nativeOrder());
            aabbMappedFloats = ab.asFloatBuffer();

            long visBytes = (long) SLOTS * SLOT_VIS_STRIDE * 4L;
            int visStorageFlags = GL30.GL_MAP_READ_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
            visSsbo = GlStateManager._glGenBuffers();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, visSsbo);
            allocImmutable(GL43.GL_SHADER_STORAGE_BUFFER, visBytes, visStorageFlags, caps.OpenGL44);
            ByteBuffer vb = GL30.glMapBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, 0L, visBytes, visStorageFlags);
            if (vb == null) throw new IllegalStateException("Failed to map Hi-Z Visibility SSBO");
            vb.order(ByteOrder.nativeOrder());
            visMappedInts = vb.asIntBuffer();
            BufferUploader.reset();

            initialized = true;
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.error("Hi-Z Compute Culler init failed; disabling.", t);
            destroyResources();
            unsupportedOrFailed = true;
            return false;
        } finally {
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, prevSsboGeneric);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            GlStateManager._bindTexture(prevTex0);
            GlStateManager._activeTexture(prevActiveTex);
        }
    }

    private static void allocImmutable(int target, long bytes, int flags, boolean gl44) {
        if (gl44) {
            GL44.glBufferStorage(target, bytes, flags);
        } else {
            ARBBufferStorage.glBufferStorage(target, bytes, flags);
        }
    }

    public static void invalidateDepthCache() {
        cachedDepthTexId = 0;
        cachedIrisDepthVer = Integer.MIN_VALUE;
        depthVerifyCountdown = 0;
        clearVisibilityState();
    }

    public static void onLoggingOut() {
        RenderSystem.recordRenderCall(HiZOcclusionCuller::destroyResources);
    }

    public static void destroyResources() {
        acceptingSubmissions = false;
        pyramidReady = false;
        allowOcclusionThisFrame = false;
        allowNearChunkOcclusionThisFrame = false;
        allowChunkOcclusionThisFrame = false;
        writeSlot = 0;
        curCount = 0;
        clearVisibilityState();
        SUBMITTED_CHUNKS.clear();
        for (int i = 0; i < SLOTS; i++) {
            if (FENCES[i] != 0L) {
                GL32.glDeleteSync(FENCES[i]);
                FENCES[i] = 0L;
            }
        }
        if (aabbSsbo != 0 || visSsbo != 0) {
            int oldAabb = aabbSsbo;
            int oldVis = visSsbo;
            int prevSsboGeneric = GlStateManager._getInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
            if (aabbSsbo != 0) {
                if (aabbMappedFloats != null) {
                    GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, aabbSsbo);
                    GL15.glUnmapBuffer(GL43.GL_SHADER_STORAGE_BUFFER);
                }
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, 0);
                GlStateManager._glDeleteBuffers(aabbSsbo);
                aabbSsbo = 0;
            }
            if (visSsbo != 0) {
                if (visMappedInts != null) {
                    GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, visSsbo);
                    GL15.glUnmapBuffer(GL43.GL_SHADER_STORAGE_BUFFER);
                }
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, 0);
                GlStateManager._glDeleteBuffers(visSsbo);
                visSsbo = 0;
            }
            if (prevSsboGeneric != 0 && prevSsboGeneric != oldAabb && prevSsboGeneric != oldVis) {
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, prevSsboGeneric);
            }
        }
        if (hizTex != 0) {
            GlStateManager._deleteTexture(hizTex);
            hizTex = 0;
        }
        if (mip0Prog != 0) { GL20.glDeleteProgram(mip0Prog); mip0Prog = 0; }
        if (downsampleProg != 0) { GL20.glDeleteProgram(downsampleProg); downsampleProg = 0; }
        if (occProg != 0) { GL20.glDeleteProgram(occProg); occProg = 0; }
        aabbMappedFloats = null;
        visMappedInts = null;
        initialized = false;
        loggedFirstBuild = false;
        lastTestedCount = 0;
        lastCulledCount = 0;
        lastChunkTestedCount = 0;
        lastChunkCulledCount = 0;
        cachedDepthTexId = 0;
        cachedDepthW = 0;
        cachedDepthH = 0;
        cachedDepthFbo = -1;
        cachedWinW = -1;
        cachedWinH = -1;
        cachedIrisDepthVer = Integer.MIN_VALUE;
        depthVerifyCountdown = 0;
        cachedShaderState = false;
        cachedLevelRef = null;
        lastBeginLevel = null;
        lastBeginPackName = "";
        lastBeginPackToken = null;
        gpuDetectedSubRect = false;
        gpuDetectedSubRectCutoff = 0;
        subRectDetectStreak = 0;
        loggedShaderDistortionYield = false;
        activeShaderYieldReason = null;
    }

    private static int compileComputeProgram(String src) {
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
