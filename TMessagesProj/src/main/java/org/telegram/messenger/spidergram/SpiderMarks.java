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
    private static final int VERSION = 2;
    /** Oldest ids are dropped beyond this, per chat. */
    private static final int MAX_PER_CHAT = 500_000;

    private static final Object lock = new Object();
    /** ownerUid -> (dialogId -> sorted message ids). */
    private static final Map<Long, Map<Long, IntList>> marks = new HashMap<>();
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

    /** Called when the keys of a chat are deleted on this device for one account. */
    static void forget(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return;
        }
        synchronized (lock) {
            ensureLoaded();
            Map<Long, IntList> perAccount = marks.get(ownerUid);
            if (perAccount != null && perAccount.remove(dialogId) != null) {
                if (perAccount.isEmpty()) {
                    marks.remove(ownerUid);
                }
                if (!saveQueued) {
                    saveQueued = true;
                    Utilities.globalQueue.postRunnable(SpiderMarks::save, 2000);
                }
            }
        }
    }

    /** Called on account logout: removes marks for that account only. */
    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        synchronized (lock) {
            ensureLoaded();
            if (marks.remove(ownerUid) != null && !saveQueued) {
                saveQueued = true;
                Utilities.globalQueue.postRunnable(SpiderMarks::save, 500);
            }
        }
    }

    static void forgetAll() {
        synchronized (lock) {
            ensureLoaded();
            marks.clear();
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
            if (version == VERSION) {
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
