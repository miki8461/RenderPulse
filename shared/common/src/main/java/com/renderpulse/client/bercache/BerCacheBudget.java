package com.renderpulse.client.bercache;

/** Render-thread admission limits. Reserve space for both the slices and their eventual VBO. */
final class BerCacheBudget {
    static final int MAX_SECTIONS = 1024;
    static final int MAX_PROBES = 32768;
    static final int PROBE_TRIM_BATCH = 128;
    static final int MAX_EVICTIONS_PER_FRAME = 4;
    static final long RETRY_FRAMES = 120L;
    private static final int MAX_ENTRIES = 16384;
    static final long MAX_VERTEX_BYTES = 64L << 20; // per copy; excludes driver overhead

    private int entries;
    private long reservedBytes;

    boolean fits(long incomingBytes) {
        return entries < MAX_ENTRIES && reservedBytes + incomingBytes <= MAX_VERTEX_BYTES;
    }

    // A removed entry can remain in a dirty VBO until the next rebuild. Account for the
    // larger copy per section so neither CPU nor GPU vertex payload exceeds the limit.
    final class Section {
        private long liveBytes;
        private long compiledBytes;

        void change(int entryDelta, long byteDelta) {
            entries += entryDelta;
            resize(liveBytes + byteDelta, compiledBytes);
        }

        void compiled(boolean present) {
            resize(liveBytes, present ? liveBytes : 0L);
        }

        void destroy(int count) {
            entries -= count;
            resize(0L, 0L);
        }

        private void resize(long live, long compiled) {
            reservedBytes += Math.max(live, compiled) - Math.max(liveBytes, compiledBytes);
            liveBytes = live;
            compiledBytes = compiled;
        }
    }
}
