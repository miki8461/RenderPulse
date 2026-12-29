package com.renderpulse.client.gl;

import com.renderpulse.platform.RenderPulsePlatform;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ARBBufferStorage;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GLCapabilities;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Triple-buffered OpenGL 4.4 / ARB_buffer_storage persistent-coherent mapped ring buffer
 * with GLsync fences, eliminating per-frame glBufferData CPU-GPU synchronization stalls.
 * Cleanly falls back to a separate mutable STREAM_DRAW buffer on legacy GPUs or slot overflow.
 */
public final class PersistentRingBuffer {

    private static final int SLOTS = 3;

    private final int slotSizeBytes;
    private final long[] fences = new long[SLOTS];

    private int bufferId = 0;
    private int overflowBufferId = 0;
    private int lastWriteBufferId = 0;
    private boolean initialized = false;
    private boolean persistentActive = false;
    private ByteBuffer mappedBytes = null;
    private FloatBuffer mappedFloats = null;
    private FloatBuffer fallbackBuf = null;

    private int currentSlot = 0;
    private int slotCursorBytes = 0;
    private boolean frameWrotePersistent = false;
    /** True only when the current persistent slot is no longer in use by the GPU. */
    private boolean persistentSlotReady = true;

    public PersistentRingBuffer(int slotSizeBytes) {
        this.slotSizeBytes = (slotSizeBytes + 63) & ~63;
    }

    public boolean ensureInitialized() {
        if (initialized) return bufferId != 0;
        initialized = true;
        int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        try {
            bufferId = GL15.glGenBuffers();
            if (bufferId == 0) {
                return false;
            }
            GLCapabilities caps = GL.getCapabilities();
            long totalBytes = (long) slotSizeBytes * SLOTS;
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, bufferId);

            if (caps.OpenGL44 || caps.GL_ARB_buffer_storage) {
                int storageFlags = GL30.GL_MAP_WRITE_BIT
                        | GL44.GL_MAP_PERSISTENT_BIT
                        | GL44.GL_MAP_COHERENT_BIT;
                if (caps.OpenGL44) {
                    GL44.glBufferStorage(GL15.GL_ARRAY_BUFFER, totalBytes, storageFlags);
                } else {
                    ARBBufferStorage.glBufferStorage(GL15.GL_ARRAY_BUFFER, totalBytes, storageFlags);
                }
                int mapFlags = GL30.GL_MAP_WRITE_BIT
                        | GL44.GL_MAP_PERSISTENT_BIT
                        | GL44.GL_MAP_COHERENT_BIT
                        | GL30.GL_MAP_UNSYNCHRONIZED_BIT;
                ByteBuffer mapped = GL30.glMapBufferRange(GL15.GL_ARRAY_BUFFER, 0L, totalBytes, mapFlags);
                if (mapped != null) {
                    mapped.order(ByteOrder.nativeOrder());
                    mappedBytes = mapped;
                    mappedFloats = mapped.asFloatBuffer();
                    persistentActive = true;
                } else {
                    RenderPulsePlatform.LOGGER.warn("glMapBufferRange returned null; falling back to STREAM_DRAW.");
                    GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
                    GL15.glDeleteBuffers(bufferId);
                    bufferId = GL15.glGenBuffers();
                    GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, bufferId);
                }
            }

            if (!persistentActive) {
                fallbackBuf = BufferUtils.createFloatBuffer(65536);
            }
            return true;
        } catch (Throwable t) {
            RenderPulsePlatform.LOGGER.warn("PersistentRingBuffer initialization error, falling back to STREAM_DRAW: {}", t.getMessage());
            persistentActive = false;
            mappedBytes = null;
            mappedFloats = null;
            if (bufferId != 0) {
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
                GL15.glDeleteBuffers(bufferId);
                bufferId = GL15.glGenBuffers();
            }
            if (bufferId != 0 && fallbackBuf == null) {
                fallbackBuf = BufferUtils.createFloatBuffer(65536);
            }
            return bufferId != 0;
        } finally {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
        }
    }

    public void beginFrame() {
        if (!ensureInitialized()) return;
        currentSlot = (currentSlot + 1) % SLOTS;
        slotCursorBytes = 0;
        frameWrotePersistent = false;
        lastWriteBufferId = bufferId;
        persistentSlotReady = true;

        if (persistentActive && fences[currentSlot] != 0L) {
            int result = GL32.glClientWaitSync(fences[currentSlot], 0, 0L);
            if (result == GL32.GL_ALREADY_SIGNALED || result == GL32.GL_CONDITION_SATISFIED) {
                GL32.glDeleteSync(fences[currentSlot]);
                fences[currentSlot] = 0L;
            } else {
                // Never block the render thread or overwrite a slot still owned by the GPU.
                // writeFloats() will use the mutable overflow VBO for this frame instead.
                persistentSlotReady = false;
            }
        }
    }

    public long writeFloats(float[] src, int floatCount) {
        if (floatCount <= 0 || !ensureInitialized()) return -1L;

        int alignedCursor = (slotCursorBytes + 15) & ~15;
        int byteLen = floatCount * Float.BYTES;

        if (persistentActive && persistentSlotReady && mappedFloats != null && alignedCursor + byteLen <= slotSizeBytes) {
            long slotBaseBytes = (long) currentSlot * slotSizeBytes;
            long byteOffset = slotBaseBytes + alignedCursor;
            int floatIndex = (int) (byteOffset >> 2);
            mappedFloats.position(floatIndex);
            mappedFloats.put(src, 0, floatCount);
            slotCursorBytes = alignedCursor + byteLen;
            frameWrotePersistent = true;
            lastWriteBufferId = bufferId;
            return byteOffset;
        }

        // Never call glBufferData on an immutable glBufferStorage buffer; use a separate mutable overflow VBO.
        int targetVbo;
        if (persistentActive) {
            if (overflowBufferId == 0) {
                overflowBufferId = GL15.glGenBuffers();
                if (overflowBufferId == 0) {
                    return -1L;
                }
            }
            targetVbo = overflowBufferId;
        } else {
            targetVbo = bufferId;
        }

        if (fallbackBuf == null || fallbackBuf.capacity() < floatCount) {
            int nextCap = fallbackBuf == null ? Math.max(65536, floatCount) : Math.max(floatCount, fallbackBuf.capacity() * 2);
            fallbackBuf = BufferUtils.createFloatBuffer(nextCap);
        }
        fallbackBuf.clear();
        fallbackBuf.put(src, 0, floatCount);
        fallbackBuf.flip();

        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, targetVbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, fallbackBuf, GL15.GL_STREAM_DRAW);
        lastWriteBufferId = targetVbo;
        return 0L;
    }

    public void endFrame() {
        if (!initialized || !persistentActive) return;
        if (frameWrotePersistent && slotCursorBytes > 0) {
            if (fences[currentSlot] != 0L) {
                GL32.glDeleteSync(fences[currentSlot]);
            }
            fences[currentSlot] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        }
    }

    public int getBufferId() {
        return bufferId;
    }

    public int getLastWriteBufferId() {
        return lastWriteBufferId != 0 ? lastWriteBufferId : bufferId;
    }

    public boolean isPersistentActive() {
        return persistentActive;
    }

    public void destroy() {
        for (int i = 0; i < SLOTS; i++) {
            if (fences[i] != 0L) {
                GL32.glDeleteSync(fences[i]);
                fences[i] = 0L;
            }
        }
        if (bufferId != 0) {
            if (persistentActive) {
                int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, bufferId);
                GL15.glUnmapBuffer(GL15.GL_ARRAY_BUFFER);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
            }
            GL15.glDeleteBuffers(bufferId);
            bufferId = 0;
        }
        if (overflowBufferId != 0) {
            GL15.glDeleteBuffers(overflowBufferId);
            overflowBufferId = 0;
        }
        lastWriteBufferId = 0;
        mappedBytes = null;
        mappedFloats = null;
        fallbackBuf = null;
        persistentActive = false;
        initialized = false;
        currentSlot = 0;
        slotCursorBytes = 0;
        frameWrotePersistent = false;
        persistentSlotReady = true;
    }
}
