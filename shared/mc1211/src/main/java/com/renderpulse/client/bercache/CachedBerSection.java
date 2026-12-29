package com.renderpulse.client.bercache;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.lwjgl.system.MemoryUtil;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Holds merged static/low-frequency BlockEntity GPU VBOs for one 16x16x16 SectionPos (MC 1.21.1).
 */
public final class CachedBerSection {
    static final BerCacheBudget BUDGET = new BerCacheBudget();
    private static final BerBuckets<RenderType, BerCaptureSource.CapturedSlice> REBUILD_BUCKETS = new BerBuckets<>();
    private final BerCacheBudget.Section usage = BUDGET.new Section();

    public enum RebuildStatus {
        OK,
        EMPTY,
        FORMAT_MISMATCH
    }

    public static final class BerEntry {
        public final long posLong;
        public final BlockPos pos;
        public final BlockState state;
        public final int packedLight;
        public final long contentHash;
        public final List<BerCaptureSource.CapturedSlice> slices;
        final long vertexBytes;
        public final AABB worldBounds;
        public final WeakReference<BlockEntity> beRef;
        public long lastAuditFrame;

        public BerEntry(
                long posLong,
                BlockPos pos,
                BlockState state,
                int packedLight,
                long contentHash,
                List<BerCaptureSource.CapturedSlice> slices,
                AABB worldBounds,
                BlockEntity be,
                long currentFrame
        ) {
            this.posLong = posLong;
            this.pos = pos.immutable();
            this.state = state;
            this.packedLight = packedLight;
            this.contentHash = contentHash;
            this.slices = slices;
            long bytes = 0L;
            for (int i = 0; i < slices.size(); i++) bytes += slices.get(i).vertexBytes().length;
            this.vertexBytes = bytes;
            this.worldBounds = worldBounds;
            this.beRef = new WeakReference<>(be);
            this.lastAuditFrame = currentFrame;
        }
    }

    public final long sectionKey;
    public final int chunkX;
    public final int chunkZ;
    public final int originX;
    public final int originY;
    public final int originZ;

    private final Long2ObjectOpenHashMap<BerEntry> entries = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet compiledKeys = new LongOpenHashSet();
    private final Map<RenderType, VertexBuffer> compiledVbos = new LinkedHashMap<>();
    private AABB cullBounds;
    private boolean dirty = true;
    private long firstDirtyFrame = -1L;
    private long lastAdditionFrame = -1L;
    private boolean hasRemovalDirty = false;
    public long lastActiveFrame = -1L;
    public long lastShadowActiveFrame = -1L;

    public CachedBerSection(long sectionKey) {
        this.sectionKey = sectionKey;
        this.chunkX = SectionPos.x(sectionKey);
        this.chunkZ = SectionPos.z(sectionKey);
        this.originX = SectionPos.sectionToBlockCoord(chunkX);
        this.originY = SectionPos.sectionToBlockCoord(SectionPos.y(sectionKey));
        this.originZ = SectionPos.sectionToBlockCoord(chunkZ);
        this.cullBounds = new AABB(originX, originY, originZ, originX + 16.0, originY + 16.0, originZ + 16.0).inflate(2.0);
    }

    public void putOrUpdate(BerEntry entry, long currentFrame) {
        BerEntry old = entries.put(entry.posLong, entry);
        usage.change(old == null ? 1 : 0, entry.vertexBytes - (old == null ? 0L : old.vertexBytes));
        if (!dirty) {
            firstDirtyFrame = currentFrame;
        }
        lastAdditionFrame = currentFrame;
        dirty = true;
    }

    public boolean remove(long posLong) {
        BerEntry removed = entries.remove(posLong);
        if (removed != null) {
            usage.change(-1, -removed.vertexBytes);
            dirty = true;
            hasRemovalDirty = true;
            return true;
        }
        return false;
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public int entryCount() {
        return entries.size();
    }

    it.unimi.dsi.fastutil.longs.LongIterator entryPositions() {
        return entries.keySet().iterator();
    }

    public boolean isDirty() {
        return dirty;
    }

    public boolean isCompiled(long posLong) {
        return compiledKeys.contains(posLong);
    }

    public boolean hasRemovalDirty() {
        return hasRemovalDirty;
    }

    public boolean isReadyForRebuild(long currentFrame) {
        return dirty && (hasRemovalDirty
                || (currentFrame - lastAdditionFrame) >= 3L
                || (currentFrame - firstDirtyFrame) >= 12L);
    }

    public AABB getCullBounds() {
        return cullBounds;
    }

    public Map<RenderType, VertexBuffer> getCompiledVbos() {
        return compiledVbos;
    }

    public LongArrayList validateEntries(ClientLevel level) {
        LongArrayList evicted = null;
        if (level == null || entries.isEmpty()) {
            return null;
        }
        for (BerEntry entry : entries.values()) {
            BlockEntity live = level.getBlockEntity(entry.pos);
            if (live == null || live.isRemoved() || live != entry.beRef.get()) {
                if (evicted == null) {
                    evicted = new LongArrayList(4);
                }
                evicted.add(entry.posLong);
            }
        }
        if (evicted != null) {
            for (int i = 0; i < evicted.size(); i++) {
                remove(evicted.getLong(i));
            }
        }
        return evicted;
    }

    public RebuildStatus rebuildIfDirty() {
        if (!dirty) {
            return entries.isEmpty() ? RebuildStatus.EMPTY : RebuildStatus.OK;
        }

        closeVbos();

        if (entries.isEmpty()) {
            compiledKeys.clear();
            dirty = false;
            hasRemovalDirty = false;
            return RebuildStatus.EMPTY;
        }

        try (var buckets = REBUILD_BUCKETS.acquire()) {
            return rebuild(buckets);
        }
    }

    private RebuildStatus rebuild(BerBuckets<RenderType, BerCaptureSource.CapturedSlice> buckets) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;

        for (BerEntry entry : entries.values()) {
            AABB b = entry.worldBounds;
            if (b.minX < minX) minX = b.minX;
            if (b.minY < minY) minY = b.minY;
            if (b.minZ < minZ) minZ = b.minZ;
            if (b.maxX > maxX) maxX = b.maxX;
            if (b.maxY > maxY) maxY = b.maxY;
            if (b.maxZ > maxZ) maxZ = b.maxZ;

            List<BerCaptureSource.CapturedSlice> slices = entry.slices;
            for (int i = 0; i < slices.size(); i++) {
                BerCaptureSource.CapturedSlice s = slices.get(i);
                buckets.add(s.renderType(), s);
            }
        }

        if (!Double.isInfinite(minX)) {
            this.cullBounds = new AABB(minX, minY, minZ, maxX, maxY, maxZ).inflate(0.5);
        }

        try {
            for (Map.Entry<RenderType, List<BerCaptureSource.CapturedSlice>> e : buckets.groups().entrySet()) {
                RenderType rt = e.getKey();
                List<BerCaptureSource.CapturedSlice> list = e.getValue();
                if (list.isEmpty()) {
                    continue;
                }
                VertexFormat fmt = list.get(0).format() != null ? list.get(0).format() : rt.format();
                VertexFormat.Mode mode = rt.mode();
                int expectedStride = fmt.getVertexSize();

                long totalBytes = 0L;
                int totalVerts = 0;
                for (int i = 0; i < list.size(); i++) {
                    BerCaptureSource.CapturedSlice s = list.get(i);
                    if (s.vertexSize() != expectedStride
                            || (s.format() != null && s.format() != fmt)
                            || s.vertexBytes().length != s.vertexCount() * expectedStride) {
                        closeVbos();
                        return RebuildStatus.FORMAT_MISMATCH;
                    }
                    totalBytes += s.vertexBytes().length;
                    totalVerts += s.vertexCount();
                }
                if (totalBytes <= 0L || totalVerts <= 0 || totalBytes > Integer.MAX_VALUE) {
                    continue;
                }

                try (ByteBufferBuilder bbb = new ByteBufferBuilder((int) totalBytes)) {
                    long ptr = bbb.reserve((int) totalBytes);
                    ByteBuffer dst = MemoryUtil.memByteBuffer(ptr, (int) totalBytes);
                    for (int i = 0; i < list.size(); i++) {
                        dst.put(list.get(i).vertexBytes());
                    }
                    ByteBufferBuilder.Result res = bbb.build();
                    if (res != null) {
                        int idxCount = mode.indexCount(totalVerts);
                        VertexFormat.IndexType idxType = VertexFormat.IndexType.least(idxCount);
                        try (MeshData mesh = new MeshData(res, new MeshData.DrawState(fmt, totalVerts, idxCount, mode, idxType))) {
                            VertexBuffer vbo = new VertexBuffer(VertexBuffer.Usage.STATIC);
                            try {
                                vbo.bind();
                                vbo.upload(mesh);
                            } catch (Throwable uploadErr) {
                                try {
                                    vbo.close();
                                } catch (Throwable ignored) {}
                                throw uploadErr;
                            } finally {
                                VertexBuffer.unbind();
                            }
                            compiledVbos.put(rt, vbo);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            closeVbos();
            throw t;
        }

        compiledKeys.clear();
        compiledKeys.addAll(entries.keySet());
        usage.compiled(!compiledVbos.isEmpty());
        dirty = false;
        hasRemovalDirty = false;
        return compiledVbos.isEmpty() ? RebuildStatus.EMPTY : RebuildStatus.OK;
    }

    private void closeVbos() {
        compiledKeys.clear();
        for (VertexBuffer vbo : compiledVbos.values()) {
            try {
                vbo.close();
            } catch (Throwable ignored) {}
        }
        compiledVbos.clear();
        usage.compiled(false);
    }

    public void destroy() {
        closeVbos();
        usage.destroy(entries.size());
        entries.clear();
        compiledKeys.clear();
        dirty = true;
        hasRemovalDirty = false;
    }
}
