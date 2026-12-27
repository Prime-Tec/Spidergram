/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.Utilities;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Which messages arrived encrypted, so the chat can draw a small lock next to their time.
 *
 * A message is decrypted as it arrives and the local database keeps the readable text, so after a
 * restart nothing in the message itself says it was encrypted. This is that record: per account
 * ({@code ownerUid}) and per chat, a sorted list of message ids, kept in a small file in the app's
 * private storage.
 */
public final class SpiderMarks {

    private static final String FILE = "spidergram_marks.bin";
    private static final int VERSION_LEGACY = 1;
    private static final int VERSION_V2 = 2;
    private static final int VERSION = 3;
    /** Oldest ids are dropped beyond this, per chat. */
    private static final int MAX_PER_CHAT = 500_000;
    private static final int MAX_FLAGS_PER_ACCOUNT = 20_000;
    private static final int MAX_OUTGOING_PER_ACCOUNT = 1000;

    /** Release B per-message status badges (bitmask). */
    public static final int FLAG_LEGACY_FORMAT = 1;
    public static final int FLAG_AUTHOR_UNVERIFIED = 2;
    public static final int FLAG_ADMIN_TRANSFERRED = 4;

    private static final Object lock = new Object();
    /** ownerUid -> (dialogId -> sorted message ids). */
    private static final Map<Long, Map<Long, IntList>> marks = new HashMap<>();
    /** ownerUid -> ("dialogId:msgId" -> badge bitmask). */
    private static final Map<Long, java.util.LinkedHashMap<String, Integer>> msgFlags = new HashMap<>();
    /** B4: ownerUid -> (randomId -> intended encryption boolean for unsent messages, persisted across restarts). */
    private static final Map<Long, java.util.LinkedHashMap<Long, Boolean>> outgoingEnc = new HashMap<>();
    private static boolean loaded;
    private static boolean saveQueued;

    private SpiderMarks() {
    }

    /** A sorted, growing list of ints (message ids mostly arrive in increasing order). */
    private static final class IntList {
        int[] items = new int[16];
        int size;

        boolean contains(int v) {
            return Arrays.binarySearch(items, 0, size, v) >= 0;
        }

        boolean add(int v) {
            if (size > 0 && v > items[size - 1]) {
                ensure();
                items[size++] = v;
                return true;
            }
            int at = Arrays.binarySearch(items, 0, size, v);
            if (at >= 0) {
                return false;
            }
            at = -at - 1;
            ensure();
            System.arraycopy(items, at, items, at + 1, size - at);
            items[at] = v;
            size++;
            if (size > MAX_PER_CHAT) {
                int drop = size - MAX_PER_CHAT;
                System.arraycopy(items, drop, items, 0, MAX_PER_CHAT);
                size = MAX_PER_CHAT;
            }
            return true;
        }

        private void ensure() {
            if (size == items.length) {
                items = Arrays.copyOf(items, items.length * 2);
            }
        }
    }

    /**
     * True if this message of this chat arrived encrypted on this device for the given account.
     * Negative ids are local messages that went through the backup channel only (see SpiderRelay).
     */
    public static boolean isEncrypted(int account, long dialogId, int messageId) {
        return isEncrypted(SpiderKeys.uidOf(account), dialogId, messageId);
    }

    static boolean isEncrypted(long ownerUid, long dialogId, int messageId) {
        if (ownerUid == 0 || messageId == 0) {
            return false;
        }
        synchronized (lock) {
            ensureLoaded();
            Map<Long, IntList> perAccount = marks.get(ownerUid);
            if (perAccount == null) {
                return false;
            }
            IntList list = perAccount.get(dialogId);
            return list != null && list.contains(messageId);
        }
    }

    /** Called when a message (with its server id, or a local one from the backup channel) was decrypted. */
    static void mark(long ownerUid, long dialogId, int messageId) {
        if (ownerUid == 0 || messageId == 0 || dialogId == 0) {
            return;
        }
        synchronized (lock) {
            ensureLoaded();
            Map<Long, IntList> perAccount = marks.get(ownerUid);
            if (perAccount == null) {
                marks.put(ownerUid, perAccount = new HashMap<>());
            }
            IntList list = perAccount.get(dialogId);
            if (list == null) {
                list = new IntList();
                perAccount.put(dialogId, list);
            }
            if (list.add(messageId) && !saveQueued) {
                saveQueued = true;
                Utilities.globalQueue.postRunnable(SpiderMarks::save, 2000);
            }
        }
    }

    /** Sets one or more Release B badge flags for a message (legacy format, unverified author, admin transferred). */
    static void setFlags(long ownerUid, long dialogId, int messageId, int flags) {
        if (ownerUid == 0 || dialogId == 0 || messageId == 0) {
            return;
        }
        String k = dialogId + ":" + messageId;
        synchronized (lock) {
            ensureLoaded();
            java.util.LinkedHashMap<String, Integer> map = msgFlags.get(ownerUid);
            if (flags == 0) {
                if (map != null && map.remove(k) != null && !saveQueued) {
                    saveQueued = true;
                    Utilities.globalQueue.postRunnable(SpiderMarks::save, 2000);
                }
                return;
            }
            if (map == null) {
                msgFlags.put(ownerUid, map = new java.util.LinkedHashMap<String, Integer>(64, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                        return size() > MAX_FLAGS_PER_ACCOUNT;
                    }
                });
            }
            Integer prev = map.get(k);
            int next = (prev == null ? 0 : prev) | flags;
            if (prev == null || prev != next) {
                map.put(k, next);
                if (!saveQueued) {
                    saveQueued = true;
                    Utilities.globalQueue.postRunnable(SpiderMarks::save, 2000);
                }
            }
        }
    }

    /** Replaces badge flags for a message (used when an unknown-epoch or edited message is re-evaluated). */
    static void replaceFlags(long ownerUid, long dialogId, int messageId, int flags) {
        if (ownerUid == 0 || dialogId == 0 || messageId == 0) {
            return;
        }
        String k = dialogId + ":" + messageId;
        synchronized (lock) {
            ensureLoaded();
            java.util.LinkedHashMap<String, Integer> map = msgFlags.get(ownerUid);
            if (flags == 0) {
                if (map != null && map.remove(k) != null && !saveQueued) {
                    saveQueued = true;
                    Utilities.globalQueue.postRunnable(SpiderMarks::save, 2000);
                }
                return;
            }
            if (map == null) {
                msgFlags.put(ownerUid, map = new java.util.LinkedHashMap<String, Integer>(64, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                        return size() > MAX_FLAGS_PER_ACCOUNT;
                    }
                });
            }
            Integer prev = map.put(k, flags);
            if (prev == null || prev != flags) {
                if (!saveQueued) {
                    saveQueued = true;
                    Utilities.globalQueue.postRunnable(SpiderMarks::save, 2000);
                }
            }
        }
    }

    public static int flagsOf(int account, long dialogId, int messageId) {
        return flagsOf(SpiderKeys.uidOf(account), dialogId, messageId);
    }

    static int flagsOf(long ownerUid, long dialogId, int messageId) {
        if (ownerUid == 0 || dialogId == 0 || messageId == 0) {
            return 0;
        }
        synchronized (lock) {
            ensureLoaded();
            java.util.LinkedHashMap<String, Integer> map = msgFlags.get(ownerUid);
            if (map == null) {
                return 0;
            }
            Integer v = map.get(dialogId + ":" + messageId);
            return v == null ? 0 : v;
        }
    }

    /** True if this message carries a warning badge and must NOT display a trusted lock. */
    public static boolean hasUntrustedFlag(int account, long dialogId, int messageId) {
        int f = flagsOf(account, dialogId, messageId);
        return (f & (FLAG_LEGACY_FORMAT | FLAG_AUTHOR_UNVERIFIED | FLAG_ADMIN_TRANSFERRED)) != 0;
    }

    /** B4: records whether an unsent outgoing message will actually be sent encrypted (persisted across restarts). */
    static void noteOutgoingEncryption(long ownerUid, long randomId, boolean encrypted) {
        if (ownerUid == 0 || randomId == 0) {
            return;
        }
        synchronized (lock) {
            ensureLoaded();
            java.util.LinkedHashMap<Long, Boolean> map = outgoingEnc.get(ownerUid);
            if (map == null) {
                outgoingEnc.put(ownerUid, map = new java.util.LinkedHashMap<Long, Boolean>(32, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
                        return size() > MAX_OUTGOING_PER_ACCOUNT;
                    }
                });
            }
            Boolean prev = map.put(randomId, encrypted);
            if (prev == null || prev != encrypted) {
                if (!saveQueued) {
                    saveQueued = true;
                    Utilities.globalQueue.postRunnable(SpiderMarks::save, 500);
                }
            }
        }
    }

    /** B4: returns recorded send-time encryption intent for an unsent message, or null if not recorded. */
    public static Boolean outgoingEncryption(int account, long randomId) {
        return outgoingEncryption(SpiderKeys.uidOf(account), randomId);
    }

    static Boolean outgoingEncryption(long ownerUid, long randomId) {
        if (ownerUid == 0 || randomId == 0) {
            return null;
        }
        synchronized (lock) {
            ensureLoaded();
            java.util.LinkedHashMap<Long, Boolean> map = outgoingEnc.get(ownerUid);
            return map == null ? null : map.get(randomId);
        }
    }

    static void clearOutgoingEncryption(long ownerUid, long randomId) {
        if (ownerUid == 0 || randomId == 0) {
            return;
        }
        synchronized (lock) {
            ensureLoaded();
            java.util.LinkedHashMap<Long, Boolean> map = outgoingEnc.get(ownerUid);
            if (map != null && map.remove(randomId) != null && !saveQueued) {
                saveQueued = true;
                Utilities.globalQueue.postRunnable(SpiderMarks::save, 2000);
            }
        }
    }

    /** Called when the keys of a chat are deleted on this device for one account. */
    static void forget(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return;
        }
        synchronized (lock) {
            ensureLoaded();
            boolean changed = false;
            Map<Long, IntList> perAccount = marks.get(ownerUid);
            if (perAccount != null && perAccount.remove(dialogId) != null) {
                if (perAccount.isEmpty()) {
                    marks.remove(ownerUid);
                }
                changed = true;
            }
            java.util.LinkedHashMap<String, Integer> fMap = msgFlags.get(ownerUid);
            if (fMap != null) {
                String dp = dialogId + ":";
                if (fMap.keySet().removeIf(k -> k.startsWith(dp))) {
                    changed = true;
                }
                if (fMap.isEmpty()) {
                    msgFlags.remove(ownerUid);
                }
            }
            if (changed && !saveQueued) {
                saveQueued = true;
                Utilities.globalQueue.postRunnable(SpiderMarks::save, 2000);
            }
        }
    }

    /** Called on account logout: removes marks, flags, and outgoing B4 records for that account only. */
    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        synchronized (lock) {
            ensureLoaded();
            boolean changed = marks.remove(ownerUid) != null;
            changed |= msgFlags.remove(ownerUid) != null;
            changed |= outgoingEnc.remove(ownerUid) != null;
            if (changed && !saveQueued) {
                saveQueued = true;
                Utilities.globalQueue.postRunnable(SpiderMarks::save, 500);
            }
        }
    }

    static void forgetAll() {
        synchronized (lock) {
            ensureLoaded();
            marks.clear();
            msgFlags.clear();
            outgoingEnc.clear();
            if (!saveQueued) {
                saveQueued = true;
                Utilities.globalQueue.postRunnable(SpiderMarks::save, 500);
            }
        }
    }

    private static File file() {
        return new File(ApplicationLoader.getFilesDirFixed(), FILE);
    }

    /** Caller holds {@link #lock}. */
    private static void ensureLoaded() {
        if (loaded || ApplicationLoader.applicationContext == null) {
            return;
        }
        loaded = true;
        File f = file();
        if (!f.exists()) {
            return;
        }
        boolean migrated = false;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f)))) {
            int version = in.readInt();
            if (version == VERSION || version == VERSION_V2) {
                int accountCount = in.readInt();
                for (int a = 0; a < accountCount; a++) {
                    long ownerUid = in.readLong();
                    int chats = in.readInt();
                    Map<Long, IntList> perAccount = new HashMap<>();
                    for (int c = 0; c < chats; c++) {
                        long dialogId = in.readLong();
                        IntList list = readList(in);
                        if (list == null) {
                            return;
                        }
                        perAccount.put(dialogId, list);
                    }
                    if (ownerUid != 0 && !perAccount.isEmpty()) {
                        marks.put(ownerUid, perAccount);
                    }
                }
                if (version == VERSION) {
                    int flagAccounts = in.readInt();
                    for (int a = 0; a < flagAccounts; a++) {
                        long ownerUid = in.readLong();
                        int count = in.readInt();
                        java.util.LinkedHashMap<String, Integer> map = new java.util.LinkedHashMap<String, Integer>(Math.min(count + 8, 256), 0.75f, false) {
                            @Override
                            protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                                return size() > MAX_FLAGS_PER_ACCOUNT;
                            }
                        };
                        for (int i = 0; i < count; i++) {
                            long did = in.readLong();
                            int mid = in.readInt();
                            int fl = in.readInt();
                            map.put(did + ":" + mid, fl);
                        }
                        if (ownerUid != 0 && !map.isEmpty()) {
                            msgFlags.put(ownerUid, map);
                        }
                    }
                    int outAccounts = in.readInt();
                    for (int a = 0; a < outAccounts; a++) {
                        long ownerUid = in.readLong();
                        int count = in.readInt();
                        java.util.LinkedHashMap<Long, Boolean> map = new java.util.LinkedHashMap<Long, Boolean>(Math.min(count + 8, 64), 0.75f, false) {
                            @Override
                            protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
                                return size() > MAX_OUTGOING_PER_ACCOUNT;
                            }
                        };
                        for (int i = 0; i < count; i++) {
                            long rid = in.readLong();
                            boolean enc = in.readBoolean();
                            map.put(rid, enc);
                        }
                        if (ownerUid != 0 && !map.isEmpty()) {
                            outgoingEnc.put(ownerUid, map);
                        }
                    }
                }
            } else if (version == VERSION_LEGACY) {
                int chats = in.readInt();
                for (int c = 0; c < chats; c++) {
                    long dialogId = in.readLong();
                    IntList list = readList(in);
                    if (list == null) {
                        return;
                    }
                    long ownerUid = SpiderKeys.legacyOwnerOf(dialogId);
                    if (ownerUid != 0) {
                        Map<Long, IntList> perAccount = marks.get(ownerUid);
                        if (perAccount == null) {
                            marks.put(ownerUid, perAccount = new HashMap<>());
                        }
                        perAccount.put(dialogId, list);
                    }
                }
                migrated = true;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        if (migrated && !saveQueued) {
            saveQueued = true;
            Utilities.globalQueue.postRunnable(SpiderMarks::save, 500);
        }
    }

    private static IntList readList(DataInputStream in) throws Exception {
        int n = in.readInt();
        if (n < 0 || n > MAX_PER_CHAT) {
            return null;
        }
        IntList list = new IntList();
        list.items = new int[Math.max(16, n)];
        int prev = 0;
        for (int i = 0; i < n; i++) {
            prev += in.readInt();
            list.items[i] = prev;
        }
        list.size = n;
        return list;
    }

    private static void save() {
        File f = file();
        File tmp = new File(f.getPath() + ".tmp");
        synchronized (lock) {
            saveQueued = false;
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))) {
                out.writeInt(VERSION);
                out.writeInt(marks.size());
                for (Map.Entry<Long, Map<Long, IntList>> ae : marks.entrySet()) {
                    Map<Long, IntList> perAccount = ae.getValue();
                    out.writeLong(ae.getKey());
                    out.writeInt(perAccount.size());
                    for (Map.Entry<Long, IntList> e : perAccount.entrySet()) {
                        IntList list = e.getValue();
                        out.writeLong(e.getKey());
                        out.writeInt(list.size);
                        int prev = 0;
                        for (int i = 0; i < list.size; i++) {
                            out.writeInt(list.items[i] - prev);
                            prev = list.items[i];
                        }
                    }
                }
                out.writeInt(msgFlags.size());
                for (Map.Entry<Long, java.util.LinkedHashMap<String, Integer>> ae : msgFlags.entrySet()) {
                    out.writeLong(ae.getKey());
                    java.util.LinkedHashMap<String, Integer> map = ae.getValue();
                    out.writeInt(map.size());
                    for (Map.Entry<String, Integer> e : map.entrySet()) {
                        int c = e.getKey().indexOf(':');
                        long did = Long.parseLong(e.getKey().substring(0, c));
                        int mid = Integer.parseInt(e.getKey().substring(c + 1));
                        out.writeLong(did);
                        out.writeInt(mid);
                        out.writeInt(e.getValue());
                    }
                }
                out.writeInt(outgoingEnc.size());
                for (Map.Entry<Long, java.util.LinkedHashMap<Long, Boolean>> ae : outgoingEnc.entrySet()) {
                    out.writeLong(ae.getKey());
                    java.util.LinkedHashMap<Long, Boolean> map = ae.getValue();
                    out.writeInt(map.size());
                    for (Map.Entry<Long, Boolean> e : map.entrySet()) {
                        out.writeLong(e.getKey());
                        out.writeBoolean(e.getValue());
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
                return;
            }
        }
        if (!tmp.renameTo(f)) {
            FileLog.e("Spidergram: could not save message marks");
        }
    }
}
