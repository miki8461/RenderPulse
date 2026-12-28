package com.renderpulse.client.hiz;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.renderpulse.client.ModCompatRules;
import com.renderpulse.client.OculusCompat;
import com.renderpulse.client.RenderPassContext;
import com.renderpulse.client.SableCompat;
import com.renderpulse.config.RenderPulseConfigData;
import com.renderpulse.platform.RenderPulsePlatform;
import it.unimi.dsi.fastutil.ints.Int2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3fc;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * OpenGL 4.3+ Compute Shader Hi-Z 2.0 Depth Pyramid Occlusion Culler (MC 1.21.11):
 * Culls wall-occluded BlockEntities, Entities, and Sodium 0.8 16x16x16 terrain sections
 * with zero CPU stall via triple-buffered coherent persistent SSBOs and camera-motion safety guards.
 */
public final class HiZOcclusionCuller {

    private static final int MAX_OBJECTS = HiZGlBackend.MAX_OBJECTS;
    private static final int SLOT_VIS_STRIDE = HiZGlBackend.SLOT_VIS_STRIDE;
    private static final int MAX_CHUNK_SUBMISSIONS = 8192;
    private static final int SLOTS = HiZGlBackend.SLOTS;
    private static final float AABB_INFLATE = 0.12f;
    private static final float CHUNK_AABB_INFLATE = 0.5f;

    private static final HiZGlBackend GL_BACKEND = new HiZGlBackend();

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

    private static final Matrix4f FRAME_VIEW_PROJ = new Matrix4f();

    private static int writeSlot = 0;
    private static int curCount = 0;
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
    private static volatile int lastHarvestedCount = 0;
    private static volatile int lastHarvestedZeroCount = 0;

    private static int cachedDepthTexId = 0;
    private static int cachedDepthW = 0;
    private static int cachedDepthH = 0;
    private static int cachedDepthFbo = -1;
    private static int cachedWinW = -1;
    private static int cachedWinH = -1;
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
    private static boolean loggedSubworldChunkYield = false;
    private static boolean entityCullingChecked = false;
    private static boolean entityCullingPresent = false;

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
    public static boolean isHardwareSupported() { return GL_BACKEND.initialized && !GL_BACKEND.unsupportedOrFailed; }
    public static boolean isAllowingOcclusionThisFrame() { return allowOcclusionThisFrame; }
    public static boolean isAllowingChunkOcclusionThisFrame() { return allowChunkOcclusionThisFrame; }
    public static boolean isUnsupportedOrFailed() { return GL_BACKEND.unsupportedOrFailed; }
    public static boolean isYieldedForShaderDistortion() { return activeShaderYieldReason != null; }
    public static String getShaderDistortionYieldReason() { return activeShaderYieldReason != null ? activeShaderYieldReason : ""; }
    public static boolean hasHarvested() { return hasHarvestedResults; }
    public static int getLastHarvestedCount() { return lastHarvestedCount; }
    public static int getLastHarvestedZeroCount() { return lastHarvestedZeroCount; }
    public static int getFirstBuildGlErr() { return GL_BACKEND.lastFirstBuildGlErr; }
    public static int getFirstDispatchGlErr() { return GL_BACKEND.lastFirstDispatchGlErr; }
    public static float[] sampleTopMipsForDiag() { return GL_BACKEND.sampleTopMipsForDiag(); }

    public static boolean isActive() {
        return !GL_BACKEND.unsupportedOrFailed
                && activeShaderYieldReason == null
                && RenderPulseConfigData.masterEnabled
                && RenderPulseConfigData.enableGpuHiZOcclusion
                && !RenderPulsePlatform.isVulkanModPresent()
                && !RenderPulsePlatform.isVivecraftPresent()
                && !OculusCompat.isRenderingShadows()
                && !RenderPassContext.isNestedOrPortalPass();
    }

    public static boolean isExternalEntityCullingPresent() {
        if (!entityCullingChecked) {
            entityCullingChecked = true;
            entityCullingPresent = RenderPulsePlatform.isModLoaded("entityculling");
            if (entityCullingPresent) {
                RenderPulsePlatform.LOGGER.info(
                        "Detected EntityCulling; yielding duplicate BER/Entity Hi-Z tests while keeping Sodium Terrain Chunk Hi-Z, Dense Entity Dedup, and Chunk Pacing active."
                );
            }
        }
        return entityCullingPresent;
    }

    public static boolean isEntityBerHiZActive() {
        return isActive() && !isExternalEntityCullingPresent();
    }

    public static boolean isChunkHiZActive() {
        String subworldMod = RenderPulsePlatform.getPhysicsSubworldMod();
        if (subworldMod != null && !SableCompat.hasPlotGridCheck()) {
            if (!loggedSubworldChunkYield) {
                loggedSubworldChunkYield = true;
                RenderPulsePlatform.LOGGER.info(
                        "Detected physics subworld mod '{}'; automatically yielding Chunk Hi-Z.",
                        subworldMod
                );
            }
            return false;
        }
        return isActive() && RenderPulseConfigData.enableChunkHiZOcclusion;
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
                    Math.max(10, Math.round((gpuDetectedSubRectCutoff + 1) * 100.0f / HiZGlBackend.HIZ_SIZE)));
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

        if (cam == null || viewMat == null || projMat == null || !isActive() || !GL_BACKEND.ensureResources()) {
            allowOcclusionThisFrame = false;
            allowNearChunkOcclusionThisFrame = false;
            allowChunkOcclusionThisFrame = false;
            return;
        }

        Vec3 camPos = cam.position();
        Vector3fc look = cam.forwardVector();
        frameCamX = camPos.x;
        frameCamY = camPos.y;
        frameCamZ = camPos.z;
        frameCamSecX = (int) Math.floor(frameCamX) >> 4;
        frameCamSecY = (int) Math.floor(frameCamY) >> 4;
        frameCamSecZ = (int) Math.floor(frameCamZ) >> 4;
        frameLookX = look.x();
        frameLookY = look.y();
        frameLookZ = look.z();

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

        if (FENCES[writeSlot] != 0L) {
            int wres = GL32.glClientWaitSync(FENCES[writeSlot], 0, 0L);
            if (wres != GL32.GL_ALREADY_SIGNALED && wres != GL32.GL_CONDITION_SATISFIED) {
                return;
            }
            GL32.glDeleteSync(FENCES[writeSlot]);
            FENCES[writeSlot] = 0L;
        }

        FRAME_VIEW_PROJ.set(projMat).mul(viewMat);
        curCount = 0;
        writeSlotReady = true;
        acceptingSubmissions = true;
    }

    private static void harvestSlotResults(int slot) {
        int count = SLOT_COUNTS[slot];
        IntBuffer visMapped = GL_BACKEND.visMappedInts;
        if (count <= 0 || visMapped == null) return;
        int base = slot * SLOT_VIS_STRIDE;
        int subRectCutoff = visMapped.get(base + MAX_OBJECTS);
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
        int zeros = 0;
        for (int i = 0; i < count; i++) {
            if (visMapped.get(base + i) != 0) {
                continue;
            }
            zeros++;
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
        lastHarvestedCount = count;
        lastHarvestedZeroCount = zeros;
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
        FloatBuffer aabbBuf = GL_BACKEND.aabbMappedFloats;
        if (!acceptingSubmissions || aabbBuf == null || OculusCompat.isRenderingShadows()) {
            return false;
        }
        if (ModCompatRules.isShipyardChunkCoords(chunkX, chunkZ)
                || SableCompat.isInPlotGrid(Minecraft.getInstance().level, chunkX, chunkZ)) {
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
                aabbBuf.put(fBase, (float) (wx - frameCamX) - inflate);
                aabbBuf.put(fBase + 1, (float) (wy - frameCamY) - inflate);
                aabbBuf.put(fBase + 2, (float) (wz - frameCamZ) - inflate);
                aabbBuf.put(fBase + 3, 0.0f);
                aabbBuf.put(fBase + 4, (float) ((wx + 16) - frameCamX) + inflate);
                aabbBuf.put(fBase + 5, (float) ((wy + 16) - frameCamY) + inflate);
                aabbBuf.put(fBase + 6, (float) ((wz + 16) - frameCamZ) + inflate);
                aabbBuf.put(fBase + 7, 0.0f);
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
        FloatBuffer aabbBuf = GL_BACKEND.aabbMappedFloats;
        if (!acceptingSubmissions || aabbBuf == null) {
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

        if (curCount < MAX_OBJECTS) {
            int idx = curCount++;
            SLOT_KEYS[writeSlot][idx] = key;
            SLOT_KINDS[writeSlot][idx] = kind;
            int fBase = (writeSlot * MAX_OBJECTS + idx) * 8;
            aabbBuf.put(fBase, minX);
            aabbBuf.put(fBase + 1, minY);
            aabbBuf.put(fBase + 2, minZ);
            aabbBuf.put(fBase + 3, 0.0f);
            aabbBuf.put(fBase + 4, maxX);
            aabbBuf.put(fBase + 5, maxY);
            aabbBuf.put(fBase + 6, maxZ);
            aabbBuf.put(fBase + 7, 0.0f);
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

    public static void onAfterOpaqueAndEntities() {
        acceptingSubmissions = false;
        if (!writeSlotReady || curCount <= 0 || GL_BACKEND.unsupportedOrFailed || !isActive()) {
            writeSlotReady = false;
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        RenderTarget activeMain = mc.getMainRenderTarget();
        int winW = (activeMain != null && activeMain.width > 0) ? activeMain.width : mc.getWindow().getWidth();
        int winH = (activeMain != null && activeMain.height > 0) ? activeMain.height : mc.getWindow().getHeight();
        boolean shaderNow = OculusCompat.isShaderPackInUse();
        Object lvl = mc.level;
        int curFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);

        if (cachedDepthTexId <= 0 || curFbo != cachedDepthFbo || winW != cachedWinW || winH != cachedWinH
                || shaderNow != cachedShaderState || lvl != cachedLevelRef
                || !GL11.glIsTexture(cachedDepthTexId) || --depthVerifyCountdown <= 0) {
            int[] sz = new int[2];
            int depthTexId = GL_BACKEND.resolveDepthTexture(mc, curFbo, sz);
            if (depthTexId <= 0 || sz[0] <= 0 || sz[1] <= 0) {
                return;
            }
            cachedDepthTexId = depthTexId;
            cachedDepthW = sz[0];
            cachedDepthH = sz[1];
            cachedDepthFbo = curFbo;
            cachedWinW = winW;
            cachedWinH = winH;
            cachedShaderState = shaderNow;
            cachedLevelRef = lvl;
            depthVerifyCountdown = 120;
        }

        if (!GL_BACKEND.buildHiZPyramid(cachedDepthTexId, cachedDepthW, cachedDepthH)) {
            return;
        }
        if (!loggedFirstBuild) {
            loggedFirstBuild = true;
            RenderPulsePlatform.LOGGER.info("Hi-Z 2.0 Compute Culler active on MC 1.21.11 (512x512, depthTex={}, {}x{}, FBO={})",
                    cachedDepthTexId, cachedDepthW, cachedDepthH, cachedDepthFbo);
        }

        long fence = GL_BACKEND.dispatchOcclusionTest(FRAME_VIEW_PROJ, writeSlot, curCount, shaderNow && !gpuDetectedSubRect);
        if (fence != 0L) {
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
        }
        // A frame may submit at most once; a failed backend dispatch must not be retried
        // with the same AABB batch on a later callback.
        writeSlotReady = false;
    }

    public static void invalidateDepthCache() {
        cachedDepthTexId = 0;
        depthVerifyCountdown = 0;
        clearVisibilityState();
    }

    public static void onLoggingOut() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.execute(HiZOcclusionCuller::destroyResources);
        }
    }

    public static void destroyResources() {
        acceptingSubmissions = false;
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
        GL_BACKEND.destroyResources();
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
}
