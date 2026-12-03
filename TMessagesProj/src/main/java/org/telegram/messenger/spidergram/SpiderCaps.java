/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.json.JSONObject;
import org.telegram.messenger.FileLog;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the other devices of a chat can read. New formats (denser texts, compressed files, mailbox
 * items that hide who wrote them) are used in a chat only when every approved device there has said
 * that its build knows them; until then everything goes out in the old form, so nobody sees
 * ciphertext because they have not updated yet.
 *
 * Every device says its level once per chat key, in the mailbox of that key (SpiderRelayCodec.TYPE_HELLO).
 * Devices that stay silent (an old phone in a drawer) hold the others back for ten days at most.
 */
final class SpiderCaps {

    /** Level 2 (spider.25): SpiderPack texts, compressed files, sealed mailbox items for messages. */
    static final int LEVEL = 2;
    private static final long PATIENCE = 10L * 24 * 3600;
    private static final long CACHE_MS = 30_000;
    private static final String PREF_LEVELS = "caps";
    private static final String PREF_SINCE = "capsSince";

    private static boolean loaded;
    private static final Map<String, Integer> levels = new HashMap<>();
    /** When this device first had the new level in a chat. */
    private static final Map<Long, Long> since = new HashMap<>();
    /** dialog -> {time computed (ms), 1 or 0} */
    private static final ConcurrentHashMap<Long, long[]> cache = new ConcurrentHashMap<>();

    private SpiderCaps() {
    }

    /** May texts and files of this chat be packed in the new way? */
    static boolean canPack(long dialogId) {
        return ready(dialogId);
    }

    static boolean ready(long dialogId) {
        long now = System.currentTimeMillis();
        long[] c = cache.get(dialogId);
        if (c != null && now - c[0] < CACHE_MS && now >= c[0]) {
            return c[1] == 1;
        }
        boolean ready = false;
        try {
            ready = compute(dialogId);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        cache.put(dialogId, new long[]{now, ready ? 1 : 0});
        return ready;
    }

    private static synchronized boolean compute(long dialogId) {
        load();
        List<String> others = SpiderAuto.trustedOthers(dialogId);
        if (others == null) {
            return false; // a key entered by hand: nothing is known about who else has it
        }
        Long first = since.get(dialogId);
        if (first == null) {
            since.put(dialogId, first = SpiderKeys.now());
            save();
        }
        if (SpiderKeys.now() - first > PATIENCE) {
            return true;
        }
        for (String device : others) {
            Integer level = levels.get(device);
            if (level == null || level < LEVEL) {
                return false;
            }
        }
        return true;
    }

    /** SpiderRelay: this device said which level its build has (signed by it). */
    static synchronized void note(long userId, long deviceId, int level) {
        load();
        String k = userId + ":" + deviceId;
        Integer before = levels.get(k);
        if (before == null || before < level) {
            levels.put(k, level);
            cache.clear();
            save();
        }
    }

    private static void load() {
        if (loaded) {
            return;
        }
        loaded = true;
        try {
            JSONObject o = new JSONObject(SpiderKeys.prefs().getString(PREF_LEVELS, "{}"));
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                levels.put(k, o.getInt(k));
            }
            o = new JSONObject(SpiderKeys.prefs().getString(PREF_SINCE, "{}"));
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                since.put(Long.parseLong(k), o.getLong(k));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void save() {
        try {
            JSONObject a = new JSONObject();
            for (Map.Entry<String, Integer> e : levels.entrySet()) {
                a.put(e.getKey(), e.getValue());
            }
            JSONObject b = new JSONObject();
            for (Map.Entry<Long, Long> e : since.entrySet()) {
                b.put(Long.toString(e.getKey()), e.getValue());
            }
            SpiderKeys.prefs().edit().putString(PREF_LEVELS, a.toString()).putString(PREF_SINCE, b.toString()).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}
