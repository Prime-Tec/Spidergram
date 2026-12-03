package org.telegram.messenger.spidergram;

import java.util.ArrayDeque;
import java.util.Iterator;

/** Shared admission budget for new music prefetches, not user-initiated downloads. */
public final class SpiderMusicPrefetchBudget {
    public static final long WINDOW_MS = 10 * 60 * 1000L;
    public static final long WIFI_BYTES = 24 * 1024 * 1024L;
    public static final long MOBILE_BYTES = 8 * 1024 * 1024L;

    private final ArrayDeque<Charge> charges = new ArrayDeque<>();

    private static final class Charge {
        final long time;
        final boolean wifi;
        final long bytes;
        Charge(long time, boolean wifi, long bytes) { this.time = time; this.wifi = wifi; this.bytes = bytes; }
    }

    public SpiderMusicPrefetchBudget() {}

    public SpiderMusicPrefetchBudget(String saved, long now) {
        if (saved == null || saved.length() > 65536) return;
        for (String line : saved.split(";")) {
            String[] parts = line.split(",");
            if (parts.length != 3 || (!"1".equals(parts[1]) && !"0".equals(parts[1]))) continue;
            try {
                reserve(now, Long.parseLong(parts[0]), "1".equals(parts[1]), Long.parseLong(parts[2]));
            } catch (NumberFormatException ignored) {}
        }
    }

    public synchronized boolean reserve(long now, boolean wifi, long bytes) {
        return reserve(now, now, wifi, bytes);
    }

    private boolean reserve(long now, long time, boolean wifi, long bytes) {
        if (bytes <= 0 || time < 0 || time > now || now - time >= WINDOW_MS) return false;
        long remaining = wifi ? WIFI_BYTES : MOBILE_BYTES;
        int inPool = 0;
        for (Iterator<Charge> it = charges.iterator(); it.hasNext();) {
            Charge c = it.next();
            if (c.time > now || now - c.time >= WINDOW_MS) it.remove();
            else if (c.wifi == wifi) {
                remaining -= c.bytes;
                inPool++;
            }
        }
        if (bytes > remaining || inPool >= 512) return false;
        charges.add(new Charge(time, wifi, bytes));
        return true;
    }

    public synchronized String serialize() {
        StringBuilder saved = new StringBuilder();
        for (Charge c : charges) saved.append(c.time).append(',').append(c.wifi ? '1' : '0').append(',').append(c.bytes).append(';');
        return saved.toString();
    }
}
