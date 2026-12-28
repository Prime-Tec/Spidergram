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
 * What the other devices of a chat can read. New formats (denser texts, compressed files)
 * are used in a chat only when every approved device there has said
 * that its build knows them; until then everything goes out in the old form, so nobody sees
 * ciphertext because they have not updated yet.
 *
 * Every device says its level once per chat key, in the mailbox of that key (SpiderRelayCodec.TYPE_HELLO).
 * Devices that stay silent (an old phone in a drawer) hold the others back for ten days at most.
 */
final class SpiderCaps {

    /** Level 2 (spider.25): SpiderPack texts, compressed files, sealed mailbox items. */
    private static final int PACK = 2;
    /** Level 3 (spider.34): keeps to the switch against copying ({@link SpiderNoCopy}). */
    static final int NO_COPY = 3;
    /** The same build: joins a file that came in pieces ({@link SpiderParts}). */
    static final int PARTS = 3;
    /** The same build: finds the effect of a message inside it. */
    static final int EFFECTS = 3;
    /** What this build says of itself (level 4 = Release B v2 protocol). */
    static final int LEVEL = SpiderV2Codec.CAPS_LEVEL_V2;
    private static final long PATIENCE = 10L * 24 * 3600;
    private static final long CACHE_MS = 30_000;
    private static final String PREF_LEVELS = "caps";
    private static final String PREF_SINCE = "capsSince";

    private static boolean loaded;
    private static final Map<String, Integer> levels = new HashMap<>();
    /** When this device first had the new level in a chat ("ownerUid:dialogId"). */
    private static final Map<String, Long> since = new HashMap<>();
    /** "ownerUid:dialogId" -> {time computed (ms), 1 or 0} */
    private static final ConcurrentHashMap<String, long[]> cache = new ConcurrentHashMap<>();

    private SpiderCaps() {
    }

    /** May texts and files of this chat be packed in the new way? */
    static boolean canPack(long ownerUid, long dialogId) {
        return ready(ownerUid, dialogId);
    }

    static boolean ready(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return false;
        }
        String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        long now = System.currentTimeMillis();
        long[] c = cache.get(ck);
        if (c != null && now - c[0] < CACHE_MS && now >= c[0]) {
            return c[1] == 1;
        }
        boolean ready = false;
        try {
            ready = compute(SpiderAuto.trustedOthers(ownerUid, dialogId), ck);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        cache.put(ck, new long[]{now, ready ? 1 : 0});
        return ready;
    }

    private static synchronized boolean compute(List<String> others, String ck) {
        load();
        if (others == null) {
            return false; // a key entered by hand: nothing is known about who else has it
        }
        Long first = since.get(ck);
        if (first == null) {
            since.put(ck, first = SpiderKeys.now());
            save();
        }
        if (SpiderKeys.now() - first > PATIENCE) {
            return true;
        }
        for (String device : others) {
            Integer level = levels.get(device);
            if (level == null || level < PACK) {
                return false;
            }
        }
        return true;
    }

    /** Whether every other approved device of this chat has said that its build has this level. No patience ends this. */
    static boolean everybodyHas(long ownerUid, long dialogId, int wanted) {
        List<String> others = SpiderAuto.trustedOthers(ownerUid, dialogId);
        return others != null && allHave(others, wanted);
    }

    private static synchronized boolean allHave(List<String> others, int wanted) {
        load();
        for (String device : others) {
            Integer level = levels.get(device);
            if (level == null || level < wanted) {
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

    /** Context-aware variant that also notifies v2 upgrade tracking for the given chat. */
    static void note(long ownerUid, long dialogId, long userId, long deviceId, int level) {
        note(userId, deviceId, level);
        if (ownerUid != 0 && dialogId != 0) {
            SpiderControl.Bundle pinned = SpiderAuto.pinned(userId, deviceId);
            byte[] ed = pinned == null ? null : pinned.ed25519;
            boolean trusted = SpiderAuto.isTrusted(ownerUid, dialogId, userId, deviceId);
            SpiderV2Manager.notePeerCapsLevel(ownerUid, dialogId, userId, deviceId, level, ed, trusted);
        }
    }

    /** Highest capability level observed for a device (0 if unknown). */
    static synchronized int levelOf(long userId, long deviceId) {
        load();
        Integer v = levels.get(userId + ":" + deviceId);
        return v == null ? 0 : v;
    }

    static synchronized void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        load();
        String prefix = ownerUid + ":";
        boolean changed = false;
        for (Iterator<String> it = since.keySet().iterator(); it.hasNext(); ) {
            if (it.next().startsWith(prefix)) {
                it.remove();
                changed = true;
            }
        }
        for (String k : cache.keySet()) {
            if (k.startsWith(prefix)) {
                cache.remove(k);
            }
        }
        if (changed) {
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
                if (k.indexOf(':') > 0) {
                    since.put(k, o.getLong(k));
                } else {
                    long d = Long.parseLong(k);
                    long uid = SpiderKeys.legacyOwnerOf(d);
                    if (uid != 0) {
                        since.put(SpiderKeys.chatKey(uid, d), o.getLong(k));
                    }
                }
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
            for (Map.Entry<String, Long> e : since.entrySet()) {
                b.put(e.getKey(), e.getValue());
            }
            SpiderKeys.prefs().edit().putString(PREF_LEVELS, a.toString()).putString(PREF_SINCE, b.toString()).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}
