/*
 * Spidergram: unified SQLite storage for v2 protocol state and message archive (Release B).
 * Shares spider_archive_<ownerUid>.db and SpiderArchiveQueue so state, row-level epoch keys,
 * sent-wire cache, and archive records commit in ONE atomic SQLite transaction with
 * PRAGMA secure_delete = ON and WAL TRUNCATE checkpoints.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.telegram.messenger.FileLog;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Android SQLite implementation of {@link SpiderV2Engine.Storage} backed by the same
 * {@code spider_archive_<ownerUid>.db} as {@link SpiderArchive}.
 */
public final class SpiderV2Store implements SpiderV2Engine.Storage {

    private static final String KEYSTORE = "AndroidKeyStore";
    private static final byte PREKEY_WRAP_KEYSTORE = 1;
    private static final byte PREKEY_WRAP_ARCHIVE = 2;
    private static final long CHECKPOINT_COALESCE_MS = 250L;

    /** Per-message Telegram metadata supplied by caller before send/receive so PUT_ARCHIVE writes complete records atomically. */
    static final class ArchiveContext {
        long dialogId;
        long topicId;
        int msgId;
        int date;
        int editDate;
        int replyToMsgId;
        long groupedId;
        byte[] replyWire;
        byte[] relayObjectId;
        long relayObjectSize;
        boolean out;
        boolean forwarded;
        boolean relayOnly;
        int channelState = -1;
        String replacesWireHex;
        /** Optional v2_sent_cache key written atomically in the same FULL pre_send_commit transaction. */
        String sentCacheKey;
        String sentWire;
        String sentEpochHex;
    }

    /** Pending encrypted message waiting for an unknown v2 epoch key. */
    static final class PendingWire {
        final long dialogId;
        final int msgId;
        final String wireHex;
        final String epochHex;
        final long senderId;
        final int date;
        final boolean viewOnce;
        final long createdAt;
        final String wire;

        PendingWire(long dialogId, int msgId, String wireHex, String epochHex, long senderId,
                    int date, boolean viewOnce, long createdAt, String wire) {
            this.dialogId = dialogId;
            this.msgId = msgId;
            this.wireHex = wireHex;
            this.epochHex = epochHex;
            this.senderId = senderId;
            this.date = date;
            this.viewOnce = viewOnce;
            this.createdAt = createdAt;
            this.wire = wire;
        }
    }

    /** Optional hook invoked at commit boundaries (used by emulator crash tests). */
    public interface CrashHook {
        void onStage(String stage, boolean afterCommit);
    }

    private final long ownerUid;
    private final Map<String, ArchiveContext> pendingContexts = new ConcurrentHashMap<>();
    private final ThreadLocal<ArchiveContext> singleContext = new ThreadLocal<>();
    private final AtomicBoolean checkpointScheduled = new AtomicBoolean(false);
    private volatile CrashHook crashHook;
    /** Test branch only: the database takes no writes of this kind, as when the disk is full. */
    static volatile String refuseForTest;

    SpiderV2Store(long ownerUid) {
        this.ownerUid = ownerUid;
    }

    /** Sets an optional crash hook for emulator fault-injection tests (null clears). */
    public void setCrashHook(CrashHook hook) {
        this.crashHook = hook;
    }

    void setSingleArchiveContext(ArchiveContext ctx) {
        if (ctx == null) {
            singleContext.remove();
        } else {
            singleContext.set(ctx);
        }
    }

    void putBatchArchiveContext(String wireHex, ArchiveContext ctx) {
        if (wireHex != null && ctx != null) {
            pendingContexts.put(wireHex, ctx);
        }
    }

    void clearBatchArchiveContexts() {
        pendingContexts.clear();
    }

    private ArchiveContext consumeContext(String wireHex) {
        ArchiveContext ctx = wireHex == null ? null : pendingContexts.remove(wireHex);
        if (ctx != null) {
            return ctx;
        }
        return singleContext.get();
    }

    private SpiderArchive.AccountDb db() {
        return SpiderArchive.openAccountDb(ownerUid);
    }

    // ---- SpiderV2Engine.Storage implementation --------------------------------------------------

    @Override
    public byte[] loadDeviceMeta() {
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return null;
        try (Cursor c = adb.db.rawQuery("SELECT blob FROM v2_device WHERE id = 1 LIMIT 1", null)) {
            if (!c.moveToFirst()) return null;
            byte[] blob = c.getBlob(0);
            return SpiderArchiveCodec.openStoreBlob(adb.archiveKey, "device", ownerUid, null, blob);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /** The device is written down, or that cannot be seen now: then a new one must not be made in its place. */
    @Override
    public boolean isDeviceUnreadable() {
        SpiderArchive.AccountDb adb = db();
        if (adb == null || SpiderArchive.hasKeyError(ownerUid)) return true;
        try (Cursor c = adb.db.rawQuery("SELECT 1 FROM v2_device WHERE id = 1 LIMIT 1", null)) {
            return c.moveToFirst(); // it is there and was not read a moment ago: a new one must not replace it
        } catch (Throwable e) {
            FileLog.e(e);
            return true;
        }
    }

    @Override
    public byte[] loadPreKey(int preKeyId) {
        SpiderArchive.AccountDb adb = db();
        if (adb == null || preKeyId <= 0) return null;
        try (Cursor c = adb.db.rawQuery("SELECT blob FROM v2_prekeys WHERE prekey_id = ? LIMIT 1",
                new String[]{Integer.toString(preKeyId)})) {
            if (!c.moveToFirst()) return null;
            byte[] blob = c.getBlob(0);
            return unwrapPreKey(adb.archiveKey, preKeyId, blob);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    @Override
    public byte[] loadChatMeta(long chatId) {
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return null;
        try (Cursor c = adb.db.rawQuery("SELECT blob FROM v2_chats WHERE chat_id = ? LIMIT 1",
                new String[]{Long.toString(chatId)})) {
            if (!c.moveToFirst()) return null;
            byte[] blob = c.getBlob(0);
            return SpiderArchiveCodec.openStoreBlob(adb.archiveKey, "chat", ownerUid, longBytes(chatId), blob);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    @Override
    public List<Long> listChatIds() {
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return Collections.emptyList();
        List<Long> out = new ArrayList<>();
        try (Cursor c = adb.db.rawQuery("SELECT chat_id FROM v2_chats", null)) {
            while (c.moveToNext()) {
                out.add(c.getLong(0));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return out;
    }

    @Override
    public SpiderV2Engine.EpochKeyRow getEpochKey(long chatId, byte[] epochId, byte kind, int senderIdx, int msgIndex) {
        SpiderArchive.AccountDb adb = db();
        if (adb == null || epochId == null) return null;
        String epHex = SpiderControl.toHex(epochId);
        try (Cursor c = adb.db.rawQuery(
                "SELECT wire_hex, created_at, blob FROM v2_epoch_keys "
                        + "WHERE chat_id = ? AND epoch_hex = ? AND kind = ? AND sender_idx = ? AND msg_index = ? LIMIT 1",
                new String[]{Long.toString(chatId), epHex, Integer.toString(kind & 0xff),
                        Integer.toString(senderIdx), Integer.toString(msgIndex)})) {
            if (!c.moveToFirst()) return null;
            return decodeEpochKeyRow(adb.archiveKey, chatId, epochId, kind, senderIdx, msgIndex,
                    c.getString(0), c.getLong(1), c.getBlob(2));
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    @Override
    public SpiderV2Engine.EpochKeyRow findEpochKeyByWireId(long chatId, byte kind, byte[] wireId) {
        SpiderArchive.AccountDb adb = db();
        if (adb == null || wireId == null) return null;
        String wireHex = SpiderControl.toHex(wireId);
        try (Cursor c = adb.db.rawQuery(
                "SELECT epoch_hex, sender_idx, msg_index, created_at, blob FROM v2_epoch_keys "
                        + "WHERE chat_id = ? AND kind = ? AND wire_hex = ? LIMIT 1",
                new String[]{Long.toString(chatId), Integer.toString(kind & 0xff), wireHex})) {
            if (!c.moveToFirst()) return null;
            byte[] epId = SpiderArchiveCodec.fromHex(c.getString(0));
            if (epId == null || epId.length != SpiderV2Codec.EPOCH_ID_BYTES) return null;
            return decodeEpochKeyRow(adb.archiveKey, chatId, epId, kind, c.getInt(1), c.getInt(2),
                    wireHex, c.getLong(3), c.getBlob(4));
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    @Override
    public List<SpiderV2Engine.EpochKeyRow> listEpochKeys(long chatId, byte[] epochIdOrNull, byte kindOrZero) {
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return Collections.emptyList();
        StringBuilder sql = new StringBuilder(
                "SELECT epoch_hex, kind, sender_idx, msg_index, wire_hex, created_at, blob FROM v2_epoch_keys WHERE chat_id = ?");
        List<String> args = new ArrayList<>(3);
        args.add(Long.toString(chatId));
        if (epochIdOrNull != null) {
            sql.append(" AND epoch_hex = ?");
            args.add(SpiderControl.toHex(epochIdOrNull));
        }
        if (kindOrZero != 0) {
            sql.append(" AND kind = ?");
            args.add(Integer.toString(kindOrZero & 0xff));
        }
        List<SpiderV2Engine.EpochKeyRow> out = new ArrayList<>();
        try (Cursor c = adb.db.rawQuery(sql.toString(), args.toArray(new String[0]))) {
            while (c.moveToNext()) {
                byte[] epId = SpiderArchiveCodec.fromHex(c.getString(0));
                if (epId == null || epId.length != SpiderV2Codec.EPOCH_ID_BYTES) continue;
                SpiderV2Engine.EpochKeyRow row = decodeEpochKeyRow(
                        adb.archiveKey, chatId, epId, (byte) c.getInt(1), c.getInt(2), c.getInt(3),
                        c.getString(4), c.getLong(5), c.getBlob(6));
                if (row != null) out.add(row);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return out;
    }

    @Override
    public SpiderV2Engine.ArchiveEntry getArchive(byte[] wireId) {
        if (wireId == null || wireId.length != SpiderArchiveCodec.WIRE_ID_BYTES) return null;
        SpiderArchiveCodec.Record rec = SpiderArchive.get(ownerUid, wireId);
        if (rec == null) return null;
        long wireChatId = Spidergram.wireChatId(ownerUid, rec.dialogId);
        long devId = rec.v2Auth != null ? Math.max(0L, SpiderV2Codec.extractV2AuthDeviceId(rec.v2Auth)) : 0L;
        SpiderV2Engine.ArchiveEntry entry = new SpiderV2Engine.ArchiveEntry(
                rec.wireId,
                wireChatId,
                rec.senderId,
                devId,
                rec.date,
                rec.body,
                rec.isMedia(),
                rec.v2Auth,
                rec.isLegacyFormat(),
                rec.hasTrustedLock());
        entry.forwarded = rec.isForwarded();
        return entry;
    }

    @Override
    public boolean isDialogBackfillComplete(long chatId) {
        // chatId inside engine is wireChatId; map back to dialogId if known, else negative group dialogId == chatId
        long dialogId = resolveDialogIdForWireChat(chatId);
        return dialogId != 0 && SpiderArchive.isDialogBackfillComplete(ownerUid, dialogId);
    }

    @Override
    public boolean commitBatch(final String stage, final SpiderV2Engine.Durability durability, final List<SpiderV2Engine.WriteOp> ops) {
        if (ops == null || ops.isEmpty()) {
            return true;
        }
        final SpiderArchive.AccountDb adb = db();
        if (adb == null || SpiderArchive.hasKeyError(ownerUid)) {
            return false;
        }
        CrashHook hook = crashHook;
        if (hook != null) {
            hook.onStage(stage, false);
        }
        if (stage != null && stage.equals(refuseForTest)) {
            return false;
        }

        // Snapshot archive contexts on the calling thread BEFORE crossing onto archiveWriteQueue
        final Map<String, ArchiveContext> ctxByWireHex = new HashMap<>();
        ArchiveContext fallbackSingle = singleContext.get();
        for (SpiderV2Engine.WriteOp op : ops) {
            if (op.type == SpiderV2Engine.WriteOpType.PUT_ARCHIVE && op.archiveEntry != null && op.archiveEntry.wireId != null) {
                String hex = SpiderControl.toHex(op.archiveEntry.wireId);
                ArchiveContext ctx = consumeContext(hex);
                if (ctx != null) {
                    ctxByWireHex.put(hex, ctx);
                }
            }
        }
        if (fallbackSingle != null && fallbackSingle.sentCacheKey != null && fallbackSingle.sentWire != null) {
            ctxByWireHex.put("__single_send__", fallbackSingle);
        }

        final List<Integer> deletedPreKeys = new ArrayList<>();
        final boolean[] needsImmediateCheckpoint = new boolean[1];
        final boolean[] needsDeferredCheckpoint = new boolean[1];

        Boolean committed = adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
            if (!adb.db.isOpen()) {
                return Boolean.FALSE;
            }
            boolean switchedSync = durability == SpiderV2Engine.Durability.FULL;
            if (switchedSync) {
                SpiderArchive.execPragma(adb.db, "PRAGMA synchronous = FULL");
            }
            List<String> addedWires = new ArrayList<>();
            List<String> removedWires = new ArrayList<>();
            try {
                adb.db.beginTransactionNonExclusive();
                try {
                    for (SpiderV2Engine.WriteOp op : ops) {
                        switch (op.type) {
                            case SAVE_DEVICE_META: {
                                byte[] blob = SpiderArchiveCodec.sealStoreBlob(adb.archiveKey, "device", ownerUid, null, op.data);
                                ContentValues cv = new ContentValues();
                                cv.put("id", 1);
                                cv.put("blob", blob);
                                adb.db.insertWithOnConflict("v2_device", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                                break;
                            }
                            case SAVE_PREKEY: {
                                byte[] wrapped = wrapPreKey(adb.archiveKey, op.preKeyId, op.data);
                                ContentValues cv = new ContentValues();
                                cv.put("prekey_id", op.preKeyId);
                                cv.put("blob", wrapped);
                                adb.db.insertWithOnConflict("v2_prekeys", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                                break;
                            }
                            case DELETE_PREKEY: {
                                adb.db.delete("v2_prekeys", "prekey_id = ?", new String[]{Integer.toString(op.preKeyId)});
                                deletedPreKeys.add(op.preKeyId);
                                needsImmediateCheckpoint[0] = true;
                                break;
                            }
                            case SAVE_CHAT_META: {
                                byte[] blob = SpiderArchiveCodec.sealStoreBlob(adb.archiveKey, "chat", ownerUid, longBytes(op.chatId), op.data);
                                ContentValues cv = new ContentValues();
                                cv.put("chat_id", op.chatId);
                                cv.put("blob", blob);
                                adb.db.insertWithOnConflict("v2_chats", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                                needsDeferredCheckpoint[0] = true;
                                break;
                            }
                            case PUT_EPOCH_KEY: {
                                SpiderV2Engine.EpochKeyRow row = op.row;
                                String epHex = SpiderControl.toHex(row.epochId);
                                ContentValues cv = new ContentValues();
                                cv.put("chat_id", row.chatId);
                                cv.put("epoch_hex", epHex);
                                cv.put("kind", row.kind & 0xff);
                                cv.put("sender_idx", row.senderIdx);
                                cv.put("msg_index", row.msgIndex);
                                cv.put("wire_hex", row.wireId == null ? null : SpiderControl.toHex(row.wireId));
                                cv.put("created_at", row.createdAt);
                                if (row.msgKey != null) {
                                    byte[] scope = epochKeyScope(row.chatId, row.epochId, row.kind, row.senderIdx, row.msgIndex);
                                    cv.put("blob", SpiderArchiveCodec.sealStoreBlob(adb.archiveKey, "ek", ownerUid, scope, row.msgKey));
                                } else {
                                    cv.putNull("blob");
                                }
                                adb.db.insertWithOnConflict("v2_epoch_keys", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                                break;
                            }
                            case DELETE_EPOCH_KEY: {
                                String epHex = SpiderControl.toHex(op.epochId);
                                adb.db.delete("v2_epoch_keys",
                                        "chat_id = ? AND epoch_hex = ? AND kind = ? AND sender_idx = ? AND msg_index = ?",
                                        new String[]{Long.toString(op.chatId), epHex, Integer.toString(op.kind & 0xff),
                                                Integer.toString(op.senderIdx), Integer.toString(op.msgIndex)});
                                if ("view_once_consume".equals(stage) || "maintenance".equals(stage)) {
                                    needsImmediateCheckpoint[0] = true;
                                } else {
                                    needsDeferredCheckpoint[0] = true;
                                }
                                break;
                            }
                            case DELETE_ALL_EPOCH_KEYS: {
                                String epHex = SpiderControl.toHex(op.epochId);
                                adb.db.delete("v2_epoch_keys", "chat_id = ? AND epoch_hex = ?",
                                        new String[]{Long.toString(op.chatId), epHex});
                                needsImmediateCheckpoint[0] = true;
                                break;
                            }
                            case PUT_ARCHIVE: {
                                SpiderV2Engine.ArchiveEntry e = op.archiveEntry;
                                String hex = SpiderControl.toHex(e.wireId);
                                ArchiveContext ctx = ctxByWireHex.get(hex);
                                if (ctx == null) {
                                    ctx = ctxByWireHex.get("__single_send__");
                                }
                                SpiderArchiveCodec.Record rec = buildArchiveRecord(e, ctx);
                                if (ctx != null && ctx.replacesWireHex != null && !ctx.replacesWireHex.isEmpty()
                                        && !ctx.replacesWireHex.equals(hex)) {
                                    adb.backend.deleteByWireHexInTx(ctx.replacesWireHex);
                                    removedWires.add(ctx.replacesWireHex);
                                }
                                List<String> replaced = adb.backend.putInTx(rec);
                                removedWires.addAll(replaced);
                                addedWires.add(hex);
                                break;
                            }
                        }
                    }

                    // Atomically persist outgoing wire cache inside pre_send_commit FULL transaction
                    ArchiveContext sendCtx = ctxByWireHex.get("__single_send__");
                    if (sendCtx != null && sendCtx.sentCacheKey != null && sendCtx.sentWire != null
                            && ("pre_send_commit".equals(stage) || "pre_send_archive_fallback".equals(stage))) {
                        writeSentCacheInTx(adb, sendCtx.sentCacheKey, sendCtx.dialogId, sendCtx.sentWire, sendCtx.sentEpochHex);
                    }

                    adb.db.setTransactionSuccessful();
                } finally {
                    adb.db.endTransaction();
                }

                for (String r : removedWires) {
                    adb.queue.removeKnownWireId(r);
                }
                if (!addedWires.isEmpty()) {
                    adb.queue.addKnownWireIds(addedWires);
                }

                if ("maintenance".equals(stage) || "mark_synced".equals(stage) || "prekey_prune".equals(stage)) {
                    needsImmediateCheckpoint[0] = true;
                }
                if (needsImmediateCheckpoint[0]) {
                    SpiderArchive.execPragma(adb.db, "PRAGMA wal_checkpoint(TRUNCATE)");
                    checkpointScheduled.set(false);
                }
                return Boolean.TRUE;
            } catch (Throwable e) {
                FileLog.e(e);
                return Boolean.FALSE;
            } finally {
                if (switchedSync) {
                    try {
                        SpiderArchive.execPragma(adb.db, "PRAGMA synchronous = NORMAL");
                    } catch (Throwable ignore) {
                    }
                }
            }
        });

        boolean ok = Boolean.TRUE.equals(committed);
        if (ok) {
            for (int pkId : deletedPreKeys) {
                deletePreKeyAlias(pkId);
            }
            if (!needsImmediateCheckpoint[0] && needsDeferredCheckpoint[0]) {
                scheduleDeferredCheckpoint();
            }
            if (hook != null) {
                hook.onStage(stage, true);
            }
        }
        return ok;
    }

    private void scheduleDeferredCheckpoint() {
        if (!checkpointScheduled.compareAndSet(false, true)) {
            return;
        }
        SpiderArchive.postWriteQueue(() -> {
            checkpointScheduled.set(false);
            SpiderArchive.AccountDb adb = db();
            if (adb != null && adb.db.isOpen()) {
                try {
                    SpiderArchive.execPragma(adb.db, "PRAGMA wal_checkpoint(TRUNCATE)");
                } catch (Throwable ignore) {
                }
            }
        }, CHECKPOINT_COALESCE_MS);
    }

    /** Forces an immediate WAL TRUNCATE checkpoint so erased key material leaves both .db and -wal. */
    public boolean checkpointNow() {
        checkpointScheduled.set(false);
        return SpiderArchive.checkpointWalTruncate(ownerUid);
    }

    // ---- Sent wire cache (retry / restart idempotency, Item 4) ----------------------------------

    private void writeSentCacheInTx(SpiderArchive.AccountDb adb, String cacheKey, long dialogId, String wire, String epochHex) {
        byte[] wireBytes = wire.getBytes(StandardCharsets.UTF_8);
        byte[] scope = cacheKey.getBytes(StandardCharsets.UTF_8);
        byte[] blob = SpiderArchiveCodec.sealStoreBlob(adb.archiveKey, "sent_cache", ownerUid, scope, wireBytes);
        ContentValues cv = new ContentValues();
        cv.put("cache_key", cacheKey);
        cv.put("dialog_id", dialogId);
        cv.put("wire_hex", SpiderRelayCodec.wireId(wire));
        cv.put("epoch_hex", epochHex);
        cv.put("created_at", SpiderKeys.now());
        cv.put("blob", blob);
        adb.db.insertWithOnConflict("v2_sent_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    void putSentCache(String cacheKey, long dialogId, String wire, String epochHex) {
        if (cacheKey == null || wire == null) return;
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return;
        adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
            writeSentCacheInTx(adb, cacheKey, dialogId, wire, epochHex);
            return Boolean.TRUE;
        });
    }

    String getSentCache(String cacheKey) {
        if (cacheKey == null) return null;
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return null;
        try (Cursor c = adb.db.rawQuery("SELECT blob FROM v2_sent_cache WHERE cache_key = ? LIMIT 1",
                new String[]{cacheKey})) {
            if (!c.moveToFirst()) return null;
            byte[] plain = SpiderArchiveCodec.openStoreBlob(adb.archiveKey, "sent_cache", ownerUid,
                    cacheKey.getBytes(StandardCharsets.UTF_8), c.getBlob(0));
            return plain == null ? null : new String(plain, StandardCharsets.UTF_8);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    void removeSentCache(String cacheKey) {
        if (cacheKey == null) return;
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return;
        adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
            adb.db.delete("v2_sent_cache", "cache_key = ?", new String[]{cacheKey});
            return Boolean.TRUE;
        });
    }

    void pruneSentCache(long olderThanUnix) {
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return;
        adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
            adb.db.delete("v2_sent_cache", "created_at < ?", new String[]{Long.toString(olderThanUnix)});
            return Boolean.TRUE;
        });
    }

    // ---- Pending wires waiting for unknown epoch (Item 3) ---------------------------------------

    void putPendingWire(long dialogId, int msgId, String wireHex, String epochHex, long senderId,
                        int date, boolean viewOnce, long now, String wire) {
        if (dialogId == 0 || wireHex == null || epochHex == null || wire == null) return;
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return;
        byte[] scope = (dialogId + ":" + wireHex).getBytes(StandardCharsets.UTF_8);
        byte[] blob = SpiderArchiveCodec.sealStoreBlob(adb.archiveKey, "pending_wire", ownerUid,
                scope, wire.getBytes(StandardCharsets.UTF_8));
        adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
            ContentValues cv = new ContentValues();
            cv.put("dialog_id", dialogId);
            cv.put("msg_id", msgId);
            cv.put("wire_hex", wireHex);
            cv.put("epoch_hex", epochHex);
            cv.put("sender_id", senderId);
            cv.put("date", date);
            cv.put("view_once", viewOnce ? 1 : 0);
            cv.put("created_at", now);
            cv.put("blob", blob);
            adb.db.insertWithOnConflict("v2_pending_wire", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            return Boolean.TRUE;
        });
    }

    List<PendingWire> takePendingWiresForEpoch(long dialogId, String epochHex) {
        if (dialogId == 0 || epochHex == null) return Collections.emptyList();
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return Collections.emptyList();
        return adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Collections.emptyList(), () -> {
            List<PendingWire> out = new ArrayList<>();
            try (Cursor c = adb.db.rawQuery(
                    "SELECT msg_id, wire_hex, sender_id, date, view_once, created_at, blob FROM v2_pending_wire "
                            + "WHERE dialog_id = ? AND epoch_hex = ? ORDER BY date ASC, msg_id ASC",
                    new String[]{Long.toString(dialogId), epochHex})) {
                while (c.moveToNext()) {
                    int msgId = c.getInt(0);
                    String wireHex = c.getString(1);
                    long senderId = c.getLong(2);
                    int date = c.getInt(3);
                    boolean vo = c.getInt(4) != 0;
                    long createdAt = c.getLong(5);
                    byte[] scope = (dialogId + ":" + wireHex).getBytes(StandardCharsets.UTF_8);
                    byte[] plain = SpiderArchiveCodec.openStoreBlob(adb.archiveKey, "pending_wire", ownerUid, scope, c.getBlob(6));
                    if (plain != null) {
                        out.add(new PendingWire(dialogId, msgId, wireHex, epochHex, senderId, date, vo, createdAt,
                                new String(plain, StandardCharsets.UTF_8)));
                    }
                }
            }
            if (!out.isEmpty()) {
                adb.db.delete("v2_pending_wire", "dialog_id = ? AND epoch_hex = ?",
                        new String[]{Long.toString(dialogId), epochHex});
            }
            return out;
        });
    }

    void prunePendingWires(long olderThanUnix) {
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return;
        adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
            adb.db.delete("v2_pending_wire", "created_at < ?", new String[]{Long.toString(olderThanUnix)});
            return Boolean.TRUE;
        });
    }

    // ---- Metadata & dialogId <-> wireChatId mapping ---------------------------------------------

    void putMeta(String key, String value) {
        if (key == null || value == null) return;
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return;
        adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
            ContentValues cv = new ContentValues();
            cv.put("k", key);
            cv.put("v", value);
            adb.db.insertWithOnConflict("v2_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            return Boolean.TRUE;
        });
    }

    String getMeta(String key) {
        if (key == null) return null;
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return null;
        try (Cursor c = adb.db.rawQuery("SELECT v FROM v2_meta WHERE k = ? LIMIT 1", new String[]{key})) {
            return c.moveToFirst() ? c.getString(0) : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    void deleteMeta(String key) {
        if (key == null) return;
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return;
        adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
            adb.db.delete("v2_meta", "k = ?", new String[]{key});
            return Boolean.TRUE;
        });
    }

    /** Like {@link #putMeta}, for what nobody else may read; null deletes. False if it could not be written down. */
    boolean putSealedMeta(String key, String value) {
        SpiderArchive.AccountDb adb = db();
        if (key == null || adb == null) return false;
        final String sealed = value == null ? null : android.util.Base64.encodeToString(SpiderArchiveCodec.sealStoreBlob(adb.archiveKey, "meta", ownerUid,
                key.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8)), android.util.Base64.NO_WRAP);
        return adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
            if (sealed == null) {
                adb.db.delete("v2_meta", "k = ?", new String[]{key});
                return Boolean.TRUE;
            }
            ContentValues cv = new ContentValues();
            cv.put("k", key);
            cv.put("v", sealed);
            return adb.db.insertWithOnConflict("v2_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE) != -1L;
        });
    }

    String getSealedMeta(String key) {
        SpiderArchive.AccountDb adb = db();
        String sealed = adb == null ? null : getMeta(key);
        if (sealed == null) return null;
        try {
            byte[] plain = SpiderArchiveCodec.openStoreBlob(adb.archiveKey, "meta", ownerUid,
                    key.getBytes(StandardCharsets.UTF_8), android.util.Base64.decode(sealed, android.util.Base64.NO_WRAP));
            return plain == null ? null : new String(plain, StandardCharsets.UTF_8);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    Map<String, String> listMetaByPrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) return Collections.emptyMap();
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return Collections.emptyMap();
        Map<String, String> out = new HashMap<>();
        try (Cursor c = adb.db.rawQuery("SELECT k, v FROM v2_meta WHERE k LIKE ?", new String[]{prefix + "%"})) {
            while (c.moveToNext()) {
                out.put(c.getString(0), c.getString(1));
            }
        } catch (Throwable ignore) {
        }
        return out;
    }

    void rememberDialogMapping(long wireChatId, long dialogId) {
        if (wireChatId == 0 || dialogId == 0) return;
        String k = "dlg:" + wireChatId;
        String cur = getMeta(k);
        String target = Long.toString(dialogId);
        if (!target.equals(cur)) {
            putMeta(k, target);
        }
    }

    long resolveDialogIdForWireChat(long wireChatId) {
        if (wireChatId == 0) return 0;
        String v = getMeta("dlg:" + wireChatId);
        if (v != null) {
            try {
                return Long.parseLong(v);
            } catch (NumberFormatException ignore) {
            }
        }
        // For groups/supergroups, wireChatId == dialogId (< 0)
        return wireChatId < 0 ? wireChatId : 0L;
    }

    Set<Long> listMappedDialogIds() {
        SpiderArchive.AccountDb adb = db();
        if (adb == null) return Collections.emptySet();
        Set<Long> out = new HashSet<>();
        try (Cursor c = adb.db.rawQuery("SELECT k, v FROM v2_meta WHERE k LIKE 'dlg:%'", null)) {
            while (c.moveToNext()) {
                try {
                    long d = Long.parseLong(c.getString(1));
                    if (d != 0) out.add(d);
                } catch (NumberFormatException ignore) {
                }
            }
        } catch (Throwable ignore) {
        }
        for (Long cid : listChatIds()) {
            if (cid < 0) out.add(cid);
        }
        return out;
    }

    // ---- Per-preKey Android Keystore isolation (Section 2.2) ------------------------------------

    private String preKeyAlias(int preKeyId) {
        return SpiderArchive.PREKEY_ALIAS_PREFIX + ownerUid + "-" + preKeyId;
    }

    private SecretKey getOrCreatePreKeyKeystoreKey(int preKeyId) throws Exception {
        String alias = preKeyAlias(preKeyId);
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

    private byte[] wrapPreKey(byte[] archiveKey, int preKeyId, byte[] plain) {
        try {
            SecretKey ksKey = getOrCreatePreKeyKeystoreKey(preKeyId);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, ksKey);
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(plain);
            byte[] out = new byte[2 + iv.length + ct.length];
            out[0] = PREKEY_WRAP_KEYSTORE;
            out[1] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 2, iv.length);
            System.arraycopy(ct, 0, out, 2 + iv.length, ct.length);
            return out;
        } catch (Throwable e) {
            FileLog.e(e);
            byte[] sealed = SpiderArchiveCodec.sealStoreBlob(archiveKey, "prekey", ownerUid, intBytes(preKeyId), plain);
            byte[] out = new byte[1 + sealed.length];
            out[0] = PREKEY_WRAP_ARCHIVE;
            System.arraycopy(sealed, 0, out, 1, sealed.length);
            return out;
        }
    }

    private byte[] unwrapPreKey(byte[] archiveKey, int preKeyId, byte[] stored) {
        if (stored == null || stored.length < 3) return null;
        if (stored[0] == PREKEY_WRAP_ARCHIVE) {
            return SpiderArchiveCodec.openStoreBlob(archiveKey, "prekey", ownerUid, intBytes(preKeyId),
                    Arrays.copyOfRange(stored, 1, stored.length));
        }
        if (stored[0] != PREKEY_WRAP_KEYSTORE) return null;
        try {
            int ivLen = stored[1] & 0xff;
            if (ivLen < 12 || stored.length <= 2 + ivLen) return null;
            KeyStore ks = KeyStore.getInstance(KEYSTORE);
            ks.load(null);
            KeyStore.Entry entry = ks.getEntry(preKeyAlias(preKeyId), null);
            if (!(entry instanceof KeyStore.SecretKeyEntry)) {
                return null;
            }
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, ((KeyStore.SecretKeyEntry) entry).getSecretKey(),
                    new GCMParameterSpec(128, stored, 2, ivLen));
            return c.doFinal(stored, 2 + ivLen, stored.length - 2 - ivLen);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private void deletePreKeyAlias(int preKeyId) {
        try {
            KeyStore ks = KeyStore.getInstance(KEYSTORE);
            ks.load(null);
            String alias = preKeyAlias(preKeyId);
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- Internal helpers -----------------------------------------------------------------------

    private SpiderArchiveCodec.Record buildArchiveRecord(SpiderV2Engine.ArchiveEntry e, ArchiveContext ctx) {
        SpiderArchiveCodec.Record rec = new SpiderArchiveCodec.Record();
        rec.wireId = e.wireId.clone();
        rec.dialogId = ctx != null && ctx.dialogId != 0 ? ctx.dialogId : resolveDialogIdForWireChat(e.chatId);
        rec.topicId = ctx != null ? ctx.topicId : 0L;
        rec.msgId = ctx != null ? Math.max(0, ctx.msgId) : 0;
        rec.senderId = e.senderUserId;
        rec.date = ctx != null && ctx.date > 0 ? ctx.date : (int) e.date;
        rec.editDate = ctx != null ? ctx.editDate : 0;
        rec.replyToMsgId = ctx != null ? ctx.replyToMsgId : 0;
        rec.groupedId = ctx != null ? ctx.groupedId : 0L;
        rec.replyWire = ctx != null && ctx.replyWire != null ? ctx.replyWire.clone() : null;
        rec.relayObjectId = ctx != null && ctx.relayObjectId != null ? ctx.relayObjectId.clone() : null;
        rec.relayObjectSize = ctx != null ? ctx.relayObjectSize : 0L;

        int flags = 0;
        if (ctx != null && ctx.out) flags |= SpiderArchiveCodec.FLAG_OUT;
        if (ctx != null && ctx.forwarded) flags |= SpiderArchiveCodec.FLAG_FORWARDED;
        if (e.isMedia) flags |= SpiderArchiveCodec.FLAG_IS_MEDIA;
        if (ctx != null && (ctx.relayOnly || (ctx.relayObjectId != null && rec.msgId == 0))) flags |= SpiderArchiveCodec.FLAG_RELAY_ONLY;
        if (e.legacyFormat) flags |= SpiderArchiveCodec.FLAG_LEGACY_FORMAT;
        if (!e.trustedLock) flags |= SpiderArchiveCodec.FLAG_UNTRUSTED_LOCK;
        int chState = ctx != null ? ctx.channelState : (rec.dialogId > 0 ? 0 : -1);
        flags = SpiderArchive.applyChannelFlags(flags, chState);
        rec.flags = flags;
        if (ctx != null && ctx.forwarded) {
            rec.lockKind = SpiderArchiveCodec.LOCK_FORWARDED;
        } else if (ctx != null && ctx.relayOnly) {
            rec.lockKind = SpiderArchiveCodec.LOCK_RELAY_ONLY;
        } else if (e.v2Auth != null && e.v2Auth.length > 0 && e.trustedLock) {
            rec.lockKind = SpiderArchiveCodec.LOCK_V2_VERIFIED;
        } else {
            rec.lockKind = SpiderArchiveCodec.LOCK_TELEGRAM;
        }
        rec.body = e.body == null ? new byte[0] : e.body.clone();
        rec.v2Auth = e.v2Auth == null ? null : e.v2Auth.clone();
        return rec;
    }

    private SpiderV2Engine.EpochKeyRow decodeEpochKeyRow(byte[] archiveKey, long chatId, byte[] epochId, byte kind,
                                                         int senderIdx, int msgIndex, String wireHex, long createdAt, byte[] blob) {
        byte[] msgKey = null;
        if (blob != null && blob.length > 0) {
            byte[] scope = epochKeyScope(chatId, epochId, kind, senderIdx, msgIndex);
            msgKey = SpiderArchiveCodec.openStoreBlob(archiveKey, "ek", ownerUid, scope, blob);
            if (msgKey == null) return null;
        }
        byte[] wireId = wireHex == null || wireHex.isEmpty() ? null : SpiderArchiveCodec.fromHex(wireHex);
        return new SpiderV2Engine.EpochKeyRow(chatId, epochId.clone(), kind, senderIdx, msgIndex, msgKey, wireId, createdAt);
    }

    private static byte[] longBytes(long v) {
        return ByteBuffer.allocate(8).putLong(v).array();
    }

    private static byte[] intBytes(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }

    private static byte[] epochKeyScope(long chatId, byte[] epochId, byte kind, int senderIdx, int msgIndex) {
        return ByteBuffer.allocate(8 + epochId.length + 1 + 4 + 4)
                .putLong(chatId).put(epochId).put(kind).putInt(senderIdx).putInt(msgIndex).array();
    }
}
