package org.telegram.messenger.spidergram;

import java.util.ArrayDeque;

/** Account-local limit for newly started catalogue downloads. Uses a monotonic clock. */
final class SpiderCatalogDownloadBudget {
    static final long WINDOW_MS = 10 * 60 * 1000L;
    static final long FILE_LIMIT = 24 * 1024 * 1024L;
    static final long BYTE_LIMIT = 2 * FILE_LIMIT;
    static final int COUNT_LIMIT = 3;

    private static final class Start {
        final long at;
        final long bytes;

        Start(long at, long bytes) {
            this.at = at;
            this.bytes = bytes;
        }
    }

    private final ArrayDeque<Start> starts = new ArrayDeque<>();
    private long used;

    // 0 starts immediately; positive returns an exact retry delay; -1 rejects the file.
    long admit(long now, long bytes) {
        if (now < 0 || bytes <= 0 || bytes > FILE_LIMIT) return -1;
        while (!starts.isEmpty() && now - starts.peekFirst().at >= WINDOW_MS) {
            used -= starts.removeFirst().bytes;
        }
        if (starts.size() < COUNT_LIMIT && used + bytes <= BYTE_LIMIT) {
            starts.addLast(new Start(now, bytes));
            used += bytes;
            return 0;
        }
        long remaining = used;
        int count = starts.size();
        for (Start start : starts) {
            remaining -= start.bytes;
            if (--count < COUNT_LIMIT && remaining + bytes <= BYTE_LIMIT) {
                return WINDOW_MS - (now - start.at);
            }
        }
        throw new IllegalStateException("Catalogue budget invariant");
    }
}
