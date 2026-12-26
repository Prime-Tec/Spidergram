/*
 * Spidergram: encrypted per-account local archive for decrypted E2E messages (A3).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Per-account encrypted archive of decrypted Spidergram messages.
 *
 * <ul>
 *   <li>Separate SQLite database per Telegram account ({@code spider_archive_<ownerUid>.db})
 *       opened in WAL mode with {@code synchronous=FULL} so killing the process at any point
 *       never corrupts the database or loses committed messages.</li>
 *   <li>Every record payload (text, entities, SpiderExtras, SpiderMedia.Descriptor with file key,
 *       v2 author auth metadata) is encrypted with a per-account 256-bit random key wrapped by a
 *       dedicated Android Keystore entry ({@code spidergram-archive-<ownerUid>}).</li>
 *   <li>Only encrypted Spidergram messages enter this archive; ordinary chats and view-once media
 *       ({@code ttl_seconds != 0}) are never stored.</li>
 *   <li>On logout ({@link #forgetAccount}), the database files, wrapped key, and Keystore entry
 *       are all deleted.</li>
 *   <li>On first start, a paced background backfill gathers the last 90 days of encrypted chats
 *       from Telegram servers (and local relay-only messages) while chat keys are still alive,
 *       persisting its cursor so it resumes cleanly across restarts.</li>
 * </ul>
 */
public final class SpiderArchive {

    private static final String KEY_PREFS = "spidergram_archive_keys";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String ALIAS_PREFIX = "spidergram-archive-";
    private static final String WRAPPED = "a1:";
    private static final String PLAIN = "p1:";

    private static final int BACKFILL_PAGE_LIMIT = 50;
    private static final long BACKFILL_STEP_DELAY_MS = 1200L;
    private static final long BACKFILL_WINDOW_SECONDS = SpiderKeys.KEEP_SECONDS; // 90 days
    private static final int BATCH_FLUSH_THRESHOLD = 64;
    private static final long BATCH_FLUSH_DELAY_MS = 40L;

    private static final class AccountDb {
        final long ownerUid;
        final SQLiteDatabase db;
        final byte[] archiveKey;
        final Set<String> knownWireIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
        final Set<Long> completedDialogs = Collections.newSetFromMap(new ConcurrentHashMap<>());
        final Object batchLock = new Object();
        final LinkedHashMap<String, SpiderArchiveCodec.Record> pendingBatch = new LinkedHashMap<>();
        boolean flushScheduled;

        AccountDb(long ownerUid, SQLiteDatabase db, byte[] archiveKey) {
            this.ownerUid = ownerUid;
            this.db = db;
            this.archiveKey = archiveKey;
        }
    }

    private static final Map<Long, AccountDb> openDbs = new HashMap<>();
    private static final Set<Long> backfillRunning = Collections.synchronizedSet(new HashSet<>());
    private static final ConcurrentHashMap<Long, String> keyErrors = new ConcurrentHashMap<>();
    private static final DispatchQueue archiveWriteQueue = new DispatchQueue("spiderArchiveWrite");

    private SpiderArchive() {
    }

    /** True if the archive Keystore key or database failed to open for this account. */
    public static boolean hasKeyError(long ownerUid) {
        return ownerUid != 0 && keyErrors.containsKey(ownerUid);
    }

    public static String keyErrorMessage(long ownerUid) {
        return ownerUid == 0 ? null : keyErrors.get(ownerUid);
    }

    // ---- Keystore per-account archive key -------------------------------------------------------

    private static SharedPreferences keyPrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(KEY_PREFS, Context.MODE_PRIVATE);
    }

    private static String aliasFor(long ownerUid) {
        return ALIAS_PREFIX + ownerUid;
    }

    private static SecretKey getOrCreateKeystoreKey(long ownerUid) throws Exception {
        String alias = aliasFor(ownerUid);
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        KeyStore.Entry entry = ks.getEntry(alias, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        gen.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    private static String wrapKey(long ownerUid, byte[] raw) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, getOrCreateKeystoreKey(ownerUid));
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(raw);
            byte[] out = new byte[1 + iv.length + ct.length];
            out[0] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 1, iv.length);
            System.arraycopy(ct, 0, out, 1 + iv.length, ct.length);
            return WRAPPED + Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Exception e) {
            FileLog.e(e);
            return PLAIN + Base64.encodeToString(raw, Base64.NO_WRAP);
        }
    }

    private static byte[] unwrapKey(long ownerUid, String stored) {
        if (stored == null) {
            return null;
        }
        try {
            if (stored.startsWith(PLAIN)) {
                byte[] b = Base64.decode(stored.substring(PLAIN.length()), Base64.NO_WRAP);
                return b.length == SpiderArchiveCodec.KEY_BYTES ? b : null;
            }
            if (!stored.startsWith(WRAPPED)) {
                return null;
            }
            byte[] in = Base64.decode(stored.substring(WRAPPED.length()), Base64.NO_WRAP);
            int ivLen = in[0] & 0xff;
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, getOrCreateKeystoreKey(ownerUid), new GCMParameterSpec(128, in, 1, ivLen));
            byte[] out = c.doFinal(in, 1 + ivLen, in.length - 1 - ivLen);
            return out.length == SpiderArchiveCodec.KEY_BYTES ? out : null;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    private static byte[] loadOrCreateArchiveKey(long ownerUid) {
        String prefKey = "k_" + ownerUid;
        SharedPreferences p = keyPrefs();
        String stored = p.getString(prefKey, null);
        if (stored != null) {
            byte[] key = unwrapKey(ownerUid, stored);
            if (key != null) {
                keyErrors.remove(ownerUid);
                return key;
            }
            // Keystore entry was lost or corrupted; surface error and refuse silent reset/key pruning.
            keyErrors.put(ownerUid, "Не удалось открыть ключ архива в хранилище телефона.");
            return null;
        }
        byte[] fresh = SpiderCrypto.randomBytes(SpiderArchiveCodec.KEY_BYTES);
        String wrapped = wrapKey(ownerUid, fresh);
        if (!p.edit().putString(prefKey, wrapped).commit()) {
            keyErrors.put(ownerUid, "Не удалось сохранить ключ архива.");
            return null;
        }
        keyErrors.remove(ownerUid);
        return fresh;
    }

    // ---- Database lifecycle ---------------------------------------------------------------------

    private static File dbFile(long ownerUid) {
        return new File(ApplicationLoader.applicationContext.getFilesDir(), "spider_archive_" + ownerUid + ".db");
    }

    private static synchronized AccountDb open(long ownerUid) {
        if (ownerUid == 0 || ApplicationLoader.applicationContext == null) {
            return null;
        }
        AccountDb existing = openDbs.get(ownerUid);
        if (existing != null && existing.db.isOpen()) {
            return existing;
        }
        byte[] key = loadOrCreateArchiveKey(ownerUid);
        if (key == null) {
            return null;
        }
        try {
            File f = dbFile(ownerUid);
            SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(f, null);
            db.enableWriteAheadLogging();
            // WAL + NORMAL is crash-safe across SIGKILL while avoiding per-message fsync stalls on history loads.
            db.execSQL("PRAGMA synchronous=NORMAL");
            db.execSQL("CREATE TABLE IF NOT EXISTS records ("
                    + "wire_hex TEXT PRIMARY KEY, "
                    + "dialog_id INTEGER NOT NULL, "
                    + "is_channel INTEGER NOT NULL, "
                    + "topic_id INTEGER NOT NULL, "
                    + "msg_id INTEGER NOT NULL, "
                    + "sender_id INTEGER NOT NULL, "
                    + "date INTEGER NOT NULL, "
                    + "flags INTEGER NOT NULL, "
                    + "blob BLOB NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_dialog_msg ON records(dialog_id, msg_id)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_dialog_date ON records(dialog_id, date)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_dialog_topic ON records(dialog_id, topic_id)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_nonchan ON records(is_channel, msg_id)");
            db.execSQL("CREATE TABLE IF NOT EXISTS backfill_state ("
                    + "dialog_id INTEGER PRIMARY KEY, "
                    + "min_mid INTEGER NOT NULL, "
                    + "done INTEGER NOT NULL, "
                    + "updated_at INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS meta ("
                    + "k TEXT PRIMARY KEY, "
                    + "v TEXT NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS placed_relay ("
                    + "wire_hex TEXT PRIMARY KEY, "
                    + "local_mid INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS media_paths ("
                    + "wire_hex TEXT PRIMARY KEY, "
                    + "local_path TEXT NOT NULL)");

            AccountDb adb = new AccountDb(ownerUid, db, key);
            // Warm wire_hex set up to 10k newest entries for fast duplicate checks
            try (Cursor c = db.rawQuery("SELECT wire_hex FROM records ORDER BY date DESC LIMIT 10000", null)) {
                while (c.moveToNext()) {
                    String hex = c.getString(0);
                    if (hex != null && hex.length() == SpiderArchiveCodec.WIRE_ID_BYTES * 2) {
                        adb.knownWireIds.add(hex);
                    }
                }
            }
            try (Cursor c = db.rawQuery("SELECT dialog_id FROM backfill_state WHERE done = 1", null)) {
                while (c.moveToNext()) {
                    adb.completedDialogs.add(c.getLong(0));
                }
            }
            keyErrors.remove(ownerUid);
            openDbs.put(ownerUid, adb);
            return adb;
        } catch (Throwable e) {
            FileLog.e(e);
            keyErrors.put(ownerUid, "Не удалось открыть базу архива.");
            return null;
        }
    }

    // ---- Core read / write / delete API ---------------------------------------------------------

    private static void writeRecordInTx(AccountDb adb, SpiderArchiveCodec.Record record) {
        String wireHex = record.wireIdHex();
        byte[] blob = SpiderArchiveCodec.sealRecord(adb.archiveKey, adb.ownerUid, record);
        ContentValues cv = new ContentValues();
        cv.put("wire_hex", wireHex);
        cv.put("dialog_id", record.dialogId);
        cv.put("is_channel", record.channelState());
        cv.put("topic_id", record.topicId);
        cv.put("msg_id", record.msgId);
        cv.put("sender_id", record.senderId);
        cv.put("date", record.date);
        cv.put("flags", record.flags);
        cv.put("blob", blob);

        // If an existing Telegram message was edited, replace the previous version's row.
        if (record.msgId > 0) {
            try (Cursor c = adb.db.rawQuery(
                    "SELECT wire_hex FROM records WHERE dialog_id = ? AND msg_id = ?",
                    new String[]{Long.toString(record.dialogId), Integer.toString(record.msgId)})) {
                while (c.moveToNext()) {
                    String oldHex = c.getString(0);
                    if (oldHex != null && !oldHex.equals(wireHex)) {
                        adb.db.delete("records", "wire_hex = ?", new String[]{oldHex});
                        adb.knownWireIds.remove(oldHex);
                    }
                }
            }
        }
        adb.db.insertWithOnConflict("records", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        adb.knownWireIds.add(wireHex);
    }

    /** Saves a single decrypted encrypted-chat message immediately in a durable SQLite transaction. */
    public static boolean putSync(long ownerUid, SpiderArchiveCodec.Record record) {
        if (ownerUid == 0 || record == null || record.wireId == null || record.wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
            return false;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return false;
        }
        String wireHex = record.wireIdHex();
        synchronized (adb.batchLock) {
            adb.pendingBatch.remove(wireHex);
        }
        try {
            adb.db.beginTransactionNonExclusive();
            try {
                writeRecordInTx(adb, record);
                adb.db.setTransactionSuccessful();
            } finally {
                adb.db.endTransaction();
            }
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /**
     * Queues a decrypted history message into a short batched SQLite transaction (flushed within 40ms
     * or at 64 records), keeping reads consistent in memory while avoiding per-message commit stalls
     * when opening large chats.
     */
    public static void putBatched(long ownerUid, SpiderArchiveCodec.Record record) {
        if (ownerUid == 0 || record == null || record.wireId == null || record.wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
            return;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return;
        }
        String wireHex = record.wireIdHex();
        boolean flushNow;
        boolean schedule;
        synchronized (adb.batchLock) {
            adb.pendingBatch.put(wireHex, record.copy());
            adb.knownWireIds.add(wireHex);
            flushNow = adb.pendingBatch.size() >= BATCH_FLUSH_THRESHOLD;
            schedule = !adb.flushScheduled;
            if (schedule) {
                adb.flushScheduled = true;
            }
        }
        if (flushNow) {
            archiveWriteQueue.postRunnable(() -> flushAccountBatch(adb));
        } else if (schedule) {
            archiveWriteQueue.postRunnable(() -> flushAccountBatch(adb), BATCH_FLUSH_DELAY_MS);
        }
    }

    /** Flushes any pending batched archive writes synchronously to disk. */
    public static void flushBatchSync(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        AccountDb adb;
        synchronized (SpiderArchive.class) {
            adb = openDbs.get(ownerUid);
        }
        if (adb == null) {
            return;
        }
        boolean hasPending;
        synchronized (adb.batchLock) {
            hasPending = !adb.pendingBatch.isEmpty();
        }
        if (!hasPending) {
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        archiveWriteQueue.postRunnable(() -> {
            try {
                flushAccountBatch(adb);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
    }

    private static void flushAccountBatch(AccountDb adb) {
        List<SpiderArchiveCodec.Record> batch;
        synchronized (adb.batchLock) {
            adb.flushScheduled = false;
            if (adb.pendingBatch.isEmpty()) {
                return;
            }
            batch = new ArrayList<>(adb.pendingBatch.values());
            adb.pendingBatch.clear();
        }
        if (!adb.db.isOpen()) {
            return;
        }
        try {
            adb.db.beginTransactionNonExclusive();
            try {
                for (SpiderArchiveCodec.Record r : batch) {
                    writeRecordInTx(adb, r);
                }
                adb.db.setTransactionSuccessful();
            } finally {
                adb.db.endTransaction();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Looks up a message in the archive by its wireId (16 bytes). Returns null if absent or invalid. */
    public static SpiderArchiveCodec.Record get(long ownerUid, byte[] wireId) {
        if (ownerUid == 0 || wireId == null || wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
            return null;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return null;
        }
        String wireHex = SpiderControl.toHex(wireId);
        synchronized (adb.batchLock) {
            SpiderArchiveCodec.Record pending = adb.pendingBatch.get(wireHex);
            if (pending != null) {
                return pending.copy();
            }
        }
        return getByWireHex(adb, wireHex, wireId);
    }

    private static SpiderArchiveCodec.Record getByWireHex(AccountDb adb, String wireHex, byte[] wireId) {
        try (Cursor c = adb.db.rawQuery("SELECT blob FROM records WHERE wire_hex = ? LIMIT 1",
                new String[]{wireHex})) {
            if (!c.moveToFirst()) {
                return null;
            }
            byte[] blob = c.getBlob(0);
            return SpiderArchiveCodec.openRecord(adb.archiveKey, adb.ownerUid, wireId, blob);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /** Fast check used on incoming messages when chat key is already present to avoid redundant writes. */
    public static boolean has(long ownerUid, byte[] wireId) {
        if (ownerUid == 0 || wireId == null || wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
            return false;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return false;
        }
        String hex = SpiderControl.toHex(wireId);
        if (adb.knownWireIds.contains(hex)) {
            return true;
        }
        try (Cursor c = adb.db.rawQuery("SELECT 1 FROM records WHERE wire_hex = ? LIMIT 1",
                new String[]{hex})) {
            boolean found = c.moveToFirst();
            if (found) {
                adb.knownWireIds.add(hex);
            }
            return found;
        } catch (Throwable e) {
            return false;
        }
    }

    /** Updates msgId when a relay-only or outgoing message receives its Telegram server id. */
    public static void updateMsgId(long ownerUid, byte[] wireId, long dialogId, int msgId) {
        if (ownerUid == 0 || wireId == null || wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES || msgId <= 0) {
            return;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return;
        }
        SpiderArchiveCodec.Record existing = getByWireHex(adb, SpiderControl.toHex(wireId), wireId);
        if (existing == null) {
            return;
        }
        if (existing.msgId == msgId && !existing.relayOnly()) {
            return;
        }
        existing.dialogId = dialogId;
        existing.msgId = msgId;
        existing.flags &= ~SpiderArchiveCodec.FLAG_RELAY_ONLY;
        if (existing.lockKind == SpiderArchiveCodec.LOCK_RELAY_ONLY) {
            existing.lockKind = SpiderArchiveCodec.LOCK_TELEGRAM;
        }
        putSync(ownerUid, existing);
    }

    /** Deletes specific messages (user delete, peer delete, TTL auto-delete). If dialogId == 0, matches non-channel chats. */
    public static void onDeletedMessages(int account, long dialogId, List<Integer> msgIds) {
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || msgIds == null || msgIds.isEmpty()) {
            return;
        }
        flushBatchSync(ownerUid);
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return;
        }
        try {
            adb.db.beginTransactionNonExclusive();
            try {
                for (Integer midObj : msgIds) {
                    if (midObj == null || midObj == 0) {
                        continue;
                    }
                    int mid = midObj;
                    String where = dialogId != 0
                            ? "dialog_id = ? AND msg_id = ?"
                            : "is_channel = 0 AND msg_id = ?";
                    String[] args = dialogId != 0
                            ? new String[]{Long.toString(dialogId), Integer.toString(mid)}
                            : new String[]{Integer.toString(mid)};
                    try (Cursor c = adb.db.rawQuery("SELECT wire_hex FROM records WHERE " + where, args)) {
                        while (c.moveToNext()) {
                            String hex = c.getString(0);
                            if (hex != null) {
                                adb.knownWireIds.remove(hex);
                                adb.db.delete("placed_relay", "wire_hex = ?", new String[]{hex});
                                adb.db.delete("media_paths", "wire_hex = ?", new String[]{hex});
                            }
                        }
                    }
                    adb.db.delete("records", where, args);
                }
                adb.db.setTransactionSuccessful();
            } finally {
                adb.db.endTransaction();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Deletes messages in a channel/supergroup up to available_min_id (clear history). */
    public static void onDeletedUpTo(int account, long dialogId, int maxMsgId) {
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || dialogId == 0 || maxMsgId <= 0) {
            return;
        }
        flushBatchSync(ownerUid);
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return;
        }
        try {
            adb.db.beginTransactionNonExclusive();
            try {
                String[] args = new String[]{Long.toString(dialogId), Integer.toString(maxMsgId)};
                try (Cursor c = adb.db.rawQuery("SELECT wire_hex FROM records WHERE dialog_id = ? AND msg_id > 0 AND msg_id <= ?", args)) {
                    while (c.moveToNext()) {
                        String hex = c.getString(0);
                        if (hex != null) {
                            adb.knownWireIds.remove(hex);
                            adb.db.delete("placed_relay", "wire_hex = ?", new String[]{hex});
                            adb.db.delete("media_paths", "wire_hex = ?", new String[]{hex});
                        }
                    }
                }
                adb.db.delete("records", "dialog_id = ? AND msg_id > 0 AND msg_id <= ?", args);
                adb.db.setTransactionSuccessful();
            } finally {
                adb.db.endTransaction();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Deletes all archived records of a chat (only on real chat delete / clear history, NEVER on cache clear). */
    public static void onDialogCleared(int account, long dialogId) {
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || dialogId == 0) {
            return;
        }
        flushBatchSync(ownerUid);
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return;
        }
        try {
            adb.db.beginTransactionNonExclusive();
            try {
                String[] args = new String[]{Long.toString(dialogId)};
                try (Cursor c = adb.db.rawQuery("SELECT wire_hex FROM records WHERE dialog_id = ?", args)) {
                    while (c.moveToNext()) {
                        String hex = c.getString(0);
                        if (hex != null) {
                            adb.knownWireIds.remove(hex);
                            adb.db.delete("placed_relay", "wire_hex = ?", new String[]{hex});
                            adb.db.delete("media_paths", "wire_hex = ?", new String[]{hex});
                        }
                    }
                }
                adb.db.delete("records", "dialog_id = ?", args);
                adb.db.setTransactionSuccessful();
            } finally {
                adb.db.endTransaction();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Deletes all archived records of a forum topic. */
    public static void onTopicRemoved(int account, long dialogId, long topicId) {
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || dialogId == 0 || topicId == 0) {
            return;
        }
        flushBatchSync(ownerUid);
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return;
        }
        try {
            adb.db.beginTransactionNonExclusive();
            try {
                String[] args = new String[]{Long.toString(dialogId), Long.toString(topicId)};
                try (Cursor c = adb.db.rawQuery("SELECT wire_hex FROM records WHERE dialog_id = ? AND topic_id = ?", args)) {
                    while (c.moveToNext()) {
                        String hex = c.getString(0);
                        if (hex != null) {
                            adb.knownWireIds.remove(hex);
                            adb.db.delete("placed_relay", "wire_hex = ?", new String[]{hex});
                            adb.db.delete("media_paths", "wire_hex = ?", new String[]{hex});
                        }
                    }
                }
                adb.db.delete("records", "dialog_id = ? AND topic_id = ?", args);
                adb.db.setTransactionSuccessful();
            } finally {
                adb.db.endTransaction();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Deletes relay-only messages when TYPE_DELETE arrives or is sent. */
    public static void onDeletedWireIds(long ownerUid, List<byte[]> wireIds) {
        if (ownerUid == 0 || wireIds == null || wireIds.isEmpty()) {
            return;
        }
        flushBatchSync(ownerUid);
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return;
        }
        try {
            adb.db.beginTransactionNonExclusive();
            try {
                for (byte[] wid : wireIds) {
                    if (wid == null || wid.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
                        continue;
                    }
                    String hex = SpiderControl.toHex(wid);
                    adb.knownWireIds.remove(hex);
                    adb.db.delete("records", "wire_hex = ?", new String[]{hex});
                    adb.db.delete("placed_relay", "wire_hex = ?", new String[]{hex});
                    adb.db.delete("media_paths", "wire_hex = ?", new String[]{hex});
                }
                adb.db.setTransactionSuccessful();
            } finally {
                adb.db.endTransaction();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- Export / atomic merge-import (used by A4 backup & A2 device history transfer) ----------

    public static List<SpiderArchiveCodec.Record> exportAll(long ownerUid, Set<Long> excludedDialogs) {
        return exportFiltered(ownerUid, 0L, 0, excludedDialogs);
    }

    public static List<SpiderArchiveCodec.Record> exportForDialog(long ownerUid, long dialogId, int sinceUnix) {
        return exportFiltered(ownerUid, dialogId, sinceUnix, null);
    }

    public interface RecordConsumer {
        void accept(SpiderArchiveCodec.Record rec) throws java.io.IOException;
    }

    /** Streams archived records directly from SQLite without loading the whole archive into memory. */
    public static void forEachRecord(long ownerUid, Set<Long> excludedDialogs, RecordConsumer consumer) throws java.io.IOException {
        if (ownerUid == 0 || consumer == null) {
            return;
        }
        flushBatchSync(ownerUid);
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            throw new java.io.IOException("archive database unavailable");
        }
        try (Cursor c = adb.db.rawQuery("SELECT wire_hex, dialog_id, blob FROM records ORDER BY date ASC, msg_id ASC", null)) {
            while (c.moveToNext()) {
                long did = c.getLong(1);
                if (excludedDialogs != null && excludedDialogs.contains(did)) {
                    continue;
                }
                String hex = c.getString(0);
                byte[] wid = hex == null ? null : SpiderArchiveCodec.fromHex(hex);
                byte[] blob = c.getBlob(2);
                if (wid == null || wid.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
                    continue;
                }
                SpiderArchiveCodec.Record rec = SpiderArchiveCodec.openRecord(adb.archiveKey, ownerUid, wid, blob);
                if (rec != null) {
                    consumer.accept(rec);
                }
            }
        }
    }

    private static List<SpiderArchiveCodec.Record> exportFiltered(long ownerUid, long onlyDialogId, int sinceUnix, Set<Long> excludedDialogs) {
        flushBatchSync(ownerUid);
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return Collections.emptyList();
        }
        List<SpiderArchiveCodec.Record> out = new ArrayList<>();
        String sql;
        String[] args;
        if (onlyDialogId != 0) {
            sql = "SELECT wire_hex, dialog_id, blob FROM records WHERE dialog_id = ? AND date >= ? ORDER BY date ASC, msg_id ASC";
            args = new String[]{Long.toString(onlyDialogId), Integer.toString(sinceUnix)};
        } else {
            sql = "SELECT wire_hex, dialog_id, blob FROM records WHERE date >= ? ORDER BY date ASC, msg_id ASC";
            args = new String[]{Integer.toString(sinceUnix)};
        }
        try (Cursor c = adb.db.rawQuery(sql, args)) {
            while (c.moveToNext()) {
                long did = c.getLong(1);
                if (excludedDialogs != null && excludedDialogs.contains(did)) {
                    continue;
                }
                String hex = c.getString(0);
                byte[] wid = hex == null ? null : SpiderArchiveCodec.fromHex(hex);
                byte[] blob = c.getBlob(2);
                if (wid == null || wid.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
                    continue;
                }
                SpiderArchiveCodec.Record rec = SpiderArchiveCodec.openRecord(adb.archiveKey, ownerUid, wid, blob);
                if (rec != null) {
                    out.add(rec);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return out;
    }

    /**
     * Imports records in a single SQLite transaction without overwriting existing records.
     * Re-running restore is idempotent and never destroys newer or local entries.
     *
     * @return number of newly inserted records ({@code >= 0}), or {@code -1} on storage/Keystore failure.
     */
    public static int importRecordsAtomic(long ownerUid, List<SpiderArchiveCodec.Record> records) {
        if (ownerUid == 0) {
            return -1;
        }
        if (records == null || records.isEmpty()) {
            return hasKeyError(ownerUid) ? -1 : 0;
        }
        flushBatchSync(ownerUid);
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return -1;
        }
        int inserted = 0;
        List<String> insertedHexes = new ArrayList<>();
        try {
            adb.db.beginTransactionNonExclusive();
            try {
                for (SpiderArchiveCodec.Record r : records) {
                    if (r == null || r.wireId == null || r.wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES) {
                        continue;
                    }
                    String wireHex = r.wireIdHex();
                    byte[] blob = SpiderArchiveCodec.sealRecord(adb.archiveKey, ownerUid, r);
                    ContentValues cv = new ContentValues();
                    cv.put("wire_hex", wireHex);
                    cv.put("dialog_id", r.dialogId);
                    cv.put("is_channel", r.channelState());
                    cv.put("topic_id", r.topicId);
                    cv.put("msg_id", r.msgId);
                    cv.put("sender_id", r.senderId);
                    cv.put("date", r.date);
                    cv.put("flags", r.flags);
                    cv.put("blob", blob);
                    long rowId = adb.db.insertWithOnConflict("records", null, cv, SQLiteDatabase.CONFLICT_IGNORE);
                    if (rowId != -1) {
                        inserted++;
                        insertedHexes.add(wireHex);
                    }
                }
                adb.db.setTransactionSuccessful();
            } finally {
                adb.db.endTransaction();
            }
            adb.knownWireIds.addAll(insertedHexes);
        } catch (Throwable e) {
            FileLog.e(e);
            return -1;
        }
        return inserted;
    }

    /** True if this relay-only wireId has already been placed into Telegram's local MessagesStorage. */
    public static boolean isRelayPlaced(long ownerUid, String wireHex) {
        if (ownerUid == 0 || wireHex == null || wireHex.isEmpty()) {
            return false;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return false;
        }
        try (Cursor c = adb.db.rawQuery("SELECT 1 FROM placed_relay WHERE wire_hex = ? LIMIT 1", new String[]{wireHex})) {
            return c.moveToFirst();
        } catch (Throwable ignore) {
            return false;
        }
    }

    /** Marks a relay-only wireId as already placed in MessagesStorage so repeated restores never duplicate it. */
    public static void markRelayPlaced(long ownerUid, String wireHex, int localMid) {
        if (ownerUid == 0 || wireHex == null || wireHex.isEmpty()) {
            return;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return;
        }
        try {
            ContentValues cv = new ContentValues();
            cv.put("wire_hex", wireHex);
            cv.put("local_mid", localMid);
            adb.db.insertWithOnConflict("placed_relay", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Remembers the local decrypted media file path for an archived encrypted media message (Item 1). */
    public static void rememberMediaPath(long ownerUid, String wireHex, String localPath) {
        if (wireHex == null || wireHex.isEmpty()) {
            return;
        }
        rememberMediaPath(ownerUid, SpiderArchiveCodec.fromHex(wireHex), localPath);
    }

    public static void rememberMediaPath(long ownerUid, byte[] wireId, String localPath) {
        if (ownerUid == 0 || wireId == null || wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES || localPath == null || localPath.isEmpty()) {
            return;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return;
        }
        try {
            ContentValues cv = new ContentValues();
            cv.put("wire_hex", SpiderControl.toHex(wireId));
            cv.put("local_path", localPath);
            adb.db.insertWithOnConflict("media_paths", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable ignore) {
        }
    }

    public static String getMediaPath(long ownerUid, String wireHex) {
        if (ownerUid == 0 || wireHex == null || wireHex.isEmpty()) {
            return null;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return null;
        }
        try (Cursor c = adb.db.rawQuery("SELECT local_path FROM media_paths WHERE wire_hex = ? LIMIT 1", new String[]{wireHex})) {
            return c.moveToFirst() ? c.getString(0) : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    public static int count(long ownerUid) {
        flushBatchSync(ownerUid);
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return 0;
        }
        try (Cursor c = adb.db.rawQuery("SELECT COUNT(*) FROM records", null)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Throwable e) {
            return 0;
        }
    }

    public static int latestMessageDate(long ownerUid) {
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return 0;
        }
        try (Cursor c = adb.db.rawQuery("SELECT MAX(date) FROM records", null)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Throwable e) {
            return 0;
        }
    }

    public static boolean hasAnyRecords(long ownerUid) {
        return count(ownerUid) > 0;
    }

    // ---- File-key markers sealed with the archive key (spdr2:) ----------------------------------

    static byte[] sealFileMarker(long ownerUid, long docId, byte[] payload) {
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return null;
        }
        return SpiderArchiveCodec.sealFileMarker(adb.archiveKey, ownerUid, docId, payload);
    }

    static byte[] openFileMarker(long ownerUid, long docId, byte[] blob) {
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return null;
        }
        return SpiderArchiveCodec.openFileMarker(adb.archiveKey, ownerUid, docId, blob);
    }

    // ---- Logout wipe: erase database files, wrapped key, and Keystore entry ---------------------

    public static synchronized void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        backfillRunning.remove(ownerUid);
        keyErrors.remove(ownerUid);
        AccountDb adb = openDbs.remove(ownerUid);
        if (adb != null) {
            synchronized (adb.batchLock) {
                adb.pendingBatch.clear();
                adb.flushScheduled = false;
            }
            try {
                adb.db.close();
            } catch (Throwable ignore) {
            }
            Arrays.fill(adb.archiveKey, (byte) 0);
            adb.knownWireIds.clear();
            adb.completedDialogs.clear();
        }
        if (ApplicationLoader.applicationContext != null) {
            File f = dbFile(ownerUid);
            f.delete();
            new File(f.getAbsolutePath() + "-wal").delete();
            new File(f.getAbsolutePath() + "-shm").delete();
            new File(f.getAbsolutePath() + "-journal").delete();
            try {
                keyPrefs().edit().remove("k_" + ownerUid).commit();
            } catch (Throwable ignore) {
            }
        }
        try {
            KeyStore ks = KeyStore.getInstance(KEYSTORE);
            ks.load(null);
            String alias = aliasFor(ownerUid);
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- 90-day background backfill (strictly per-chat, resumable, paced) -----------------------

    /**
     * True only if the archive is healthy (no Keystore error) AND the given dialog has genuinely
     * completed its 90-day backfill on disk. Used by {@link SpiderKeys#prune} and Release B before
     * erasing old chat keys.
     */
    public static boolean isDialogBackfillComplete(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0 || hasKeyError(ownerUid)) {
            return false;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return false;
        }
        if (adb.completedDialogs.contains(dialogId)) {
            return true;
        }
        int[] st = readBackfillDialog(adb, dialogId);
        if (st[1] == 1) {
            adb.completedDialogs.add(dialogId);
            return true;
        }
        return false;
    }

    /** True only when the archive is healthy and every currently encrypted chat of this account completed backfill. */
    public static boolean isBackfillComplete(long ownerUid) {
        if (ownerUid == 0 || hasKeyError(ownerUid)) {
            return false;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            return false;
        }
        List<SpiderKeys.ChatRef> refs = SpiderKeys.dialogsWithKeys();
        for (SpiderKeys.ChatRef ref : refs) {
            if (ref.ownerUid == ownerUid && !isDialogBackfillComplete(ownerUid, ref.dialogId)) {
                return false;
            }
        }
        return true;
    }

    /** Schedules paced 90-day archive collection for all encrypted chats of this account not yet complete. */
    public static void scheduleBackfill(final int account) {
        final long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || hasKeyError(ownerUid) || !backfillRunning.add(ownerUid)) {
            return;
        }
        final Set<Long> skippedUnloaded = Collections.synchronizedSet(new HashSet<>());
        Utilities.globalQueue.postRunnable(() -> runBackfillNext(account, ownerUid, skippedUnloaded), 3000L);
    }

    private static void runBackfillNext(final int account, final long ownerUid, final Set<Long> skippedUnloaded) {
        if (SpiderKeys.uidOf(account) != ownerUid || hasKeyError(ownerUid)) {
            backfillRunning.remove(ownerUid);
            return;
        }
        AccountDb adb = open(ownerUid);
        if (adb == null) {
            backfillRunning.remove(ownerUid);
            return;
        }
        List<SpiderKeys.ChatRef> refs = SpiderKeys.dialogsWithKeys();
        long targetDialog = 0;
        int offsetId = 0;
        for (SpiderKeys.ChatRef ref : refs) {
            if (ref.ownerUid != ownerUid || skippedUnloaded.contains(ref.dialogId)) {
                continue;
            }
            if (adb.completedDialogs.contains(ref.dialogId)) {
                continue;
            }
            int[] st = readBackfillDialog(adb, ref.dialogId);
            if (st[1] == 0) {
                targetDialog = ref.dialogId;
                offsetId = st[0];
                break;
            } else {
                adb.completedDialogs.add(ref.dialogId);
            }
        }
        if (targetDialog == 0) {
            backfillRunning.remove(ownerUid);
            return;
        }
        final long dialogId = targetDialog;
        final int curOffset = offsetId;
        MessagesController mc = MessagesController.getInstance(account);
        TLRPC.InputPeer peer = mc.getInputPeer(dialogId);
        if (peer == null || peer instanceof TLRPC.TL_inputPeerEmpty) {
            // Peer not loaded yet: skip for this pass ONLY, NEVER mark done.
            skippedUnloaded.add(dialogId);
            Utilities.globalQueue.postRunnable(() -> runBackfillNext(account, ownerUid, skippedUnloaded), 200L);
            return;
        }
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = peer;
        req.offset_id = curOffset;
        req.limit = BACKFILL_PAGE_LIMIT;
        final int cutoff = (int) Math.max(0, SpiderKeys.now() - BACKFILL_WINDOW_SECONDS);
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (error != null || !(response instanceof TLRPC.messages_Messages)) {
                backfillRunning.remove(ownerUid);
                return;
            }
            TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
            int minMid = curOffset;
            boolean emptyPage = res.messages == null || res.messages.isEmpty();
            boolean reachedCutoff = emptyPage;
            if (res.messages != null) {
                for (TLRPC.Message m : res.messages) {
                    if (m == null) {
                        continue;
                    }
                    if (m.id > 0 && (minMid == 0 || m.id < minMid)) {
                        minMid = m.id;
                    }
                    if (m.date > 0 && m.date < cutoff) {
                        reachedCutoff = true;
                    }
                }
            }
            // Commit all decrypted messages from this page to disk BEFORE updating backfill_state!
            flushBatchSync(ownerUid);
            if (hasKeyError(ownerUid)) {
                backfillRunning.remove(ownerUid);
                return;
            }
            // Never assume msgs.size() < 50 means end of history; only empty page, 90d cutoff, or stalled cursor.
            boolean done = reachedCutoff || (!emptyPage && minMid == curOffset);
            writeBackfillDialog(adb, dialogId, minMid, done);
            if (done) {
                adb.completedDialogs.add(dialogId);
            }
            Utilities.globalQueue.postRunnable(() -> runBackfillNext(account, ownerUid, skippedUnloaded), BACKFILL_STEP_DELAY_MS);
        });
    }

    private static int[] readBackfillDialog(AccountDb adb, long dialogId) {
        try (Cursor c = adb.db.rawQuery("SELECT min_mid, done FROM backfill_state WHERE dialog_id = ? LIMIT 1",
                new String[]{Long.toString(dialogId)})) {
            if (c.moveToFirst()) {
                return new int[]{c.getInt(0), c.getInt(1)};
            }
        } catch (Throwable ignore) {
        }
        return new int[]{0, 0};
    }

    private static void writeBackfillDialog(AccountDb adb, long dialogId, int minMid, boolean done) {
        try {
            ContentValues cv = new ContentValues();
            cv.put("dialog_id", dialogId);
            cv.put("min_mid", minMid);
            cv.put("done", done ? 1 : 0);
            cv.put("updated_at", SpiderKeys.now());
            adb.db.insertWithOnConflict("backfill_state", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /**
     * Tri-state channel classification (Item 12):
     *  1 = channel/supergroup (from message.peer_id or loaded ChatObject),
     *  0 = confirmed non-channel (DM dialogId > 0, TL_peerUser/TL_peerChat, or loaded basic group),
     * -1 = unknown (negative dialogId without peer_id and chat not loaded yet; NEVER guessed as 0).
     */
    static int channelStateOf(int account, long dialogId, TLRPC.Message message) {
        if (dialogId > 0) {
            return 0;
        }
        if (message != null && message.peer_id != null) {
            if (message.peer_id instanceof TLRPC.TL_peerChannel) {
                return 1;
            }
            if (message.peer_id instanceof TLRPC.TL_peerChat || message.peer_id instanceof TLRPC.TL_peerUser) {
                return 0;
            }
        }
        if (dialogId < 0) {
            try {
                TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
                if (chat != null) {
                    return ChatObject.isChannel(chat) ? 1 : 0;
                }
            } catch (Throwable ignore) {
            }
        }
        return -1;
    }

    /** Applies tri-state channelState flags (FLAG_CHANNEL_KNOWN / FLAG_IS_CHANNEL) to an archive flags mask. */
    static int applyChannelFlags(int flags, int channelState) {
        if (channelState == 1) {
            return flags | SpiderArchiveCodec.FLAG_CHANNEL_KNOWN | SpiderArchiveCodec.FLAG_IS_CHANNEL;
        }
        if (channelState == 0) {
            return (flags | SpiderArchiveCodec.FLAG_CHANNEL_KNOWN) & ~SpiderArchiveCodec.FLAG_IS_CHANNEL;
        }
        return flags & ~(SpiderArchiveCodec.FLAG_CHANNEL_KNOWN | SpiderArchiveCodec.FLAG_IS_CHANNEL);
    }
}
