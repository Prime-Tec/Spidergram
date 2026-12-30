/*
 * Spidergram: encrypted local archive codec and crash-safe WAL journal.
 * Pure Java (no Android classes), testable on a desktop JVM and byte-identical to Desktop TS.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Binary record layout and AES-256-GCM sealing for the per-account encrypted message archive (A3)
 * and backup stream (A4).
 *
 * <pre>
 * RecordV1:
 *   version(1)        = 1
 *   flags(4)          = bit 0: relayOnly, bit 1: out, bit 2: forwarded, bit 3: isMedia, bit 4: isChannel
 *   lockKind(1)       = 1 (telegram), 2 (relayOnly), 3 (forwarded), 4 (v2 verified)
 *   wireId(16)        = SpiderRelayCodec.wireId(wireText)
 *   dialogId(8)       = Spidergram dialogId (>0 DM, <0 group/supergroup)
 *   topicId(8)        = 0 (no topics), 1 (General), or topic id
 *   msgId(4)          = Telegram message id (0 if relay-only)
 *   senderId(8)       = sender userId (0 if anonymous / channel)
 *   date(4)           = unix timestamp (seconds)
 *   editDate(4)       = edit unix timestamp (0 if never edited)
 *   replyToMsgId(4)   = Telegram reply_to_msg_id (0 if none)
 *   groupedId(8)      = album grouped_id (0 if none)
 *   replyWireLen(1)   = 0 or 16
 *   [replyWire(16)]
 *   relayObjLen(1)    = 0 or 16
 *   [relayObjId(16) + relayObjSize(8)]
 *   bodyLen(4)        = raw decrypted payload length (Body.pack or Descriptor.pack)
 *   body(bodyLen)     = raw decrypted payload bytes
 *   v2AuthLen(2)      = optional v2 author signature & verification metadata (0 in Release A)
 *   [v2Auth(v2AuthLen)]
 * </pre>
 */
public final class SpiderArchiveCodec {

    public static final byte RECORD_VERSION = 1;

    public static final int FLAG_RELAY_ONLY = 1;
    public static final int FLAG_OUT = 1 << 1;
    public static final int FLAG_FORWARDED = 1 << 2;
    public static final int FLAG_IS_MEDIA = 1 << 3;
    public static final int FLAG_IS_CHANNEL = 1 << 4;
    /** Set when whether the dialog is a channel/supergroup vs DM/basic group was known for certain at write time. */
    public static final int FLAG_CHANNEL_KNOWN = 1 << 5;
    /** Set when a legacy v1 message arrived in a v2-upgraded chat after upgrade (shown as "старый формат"). */
    public static final int FLAG_LEGACY_FORMAT = 1 << 6;
    /** Set when this message must NOT display a trusted lock (e.g. post-upgrade v1 or unverified transfer). */
    public static final int FLAG_UNTRUSTED_LOCK = 1 << 7;
    /** Set when this record was imported via admin 30-day history transfer without a pinned Ed25519 signature. */
    public static final int FLAG_ADMIN_TRANSFERRED = 1 << 8;

    public static final byte LOCK_TELEGRAM = 1;
    public static final byte LOCK_RELAY_ONLY = 2;
    public static final byte LOCK_FORWARDED = 3;
    public static final byte LOCK_V2_VERIFIED = 4;

    public static final int WIRE_ID_BYTES = SpiderRelayCodec.WIRE_ID_BYTES;
    public static final int OBJECT_ID_BYTES = SpiderRelayCodec.OBJECT_ID_BYTES;
    public static final int KEY_BYTES = 32;
    public static final int NONCE_BYTES = 12;
    public static final int TAG_BYTES = 16;

    /** Maximum body size accepted in one archive record (2 MiB, far above TL message/descriptor limit). */
    public static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    /** Maximum v2Auth metadata length (1 KiB). */
    public static final int MAX_V2_AUTH_BYTES = 1024;

    private static final byte[] AAD_PREFIX = "spidergram/archive/1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] FILE_MARKER_AAD_PREFIX = "spidergram/file-marker/2".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PLAYLIST_MARKER_AAD_PREFIX = "spidergram/playlist-marker/2".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] STORE_BLOB_AAD_PREFIX = "spidergram/v2-store/".getBytes(StandardCharsets.US_ASCII);

    private SpiderArchiveCodec() {
    }

    public static byte[] fromHex(String hex) {
        if (hex == null || (hex.length() & 1) != 0) {
            return null;
        }
        int len = hex.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    public static final class Record {
        public byte[] wireId;
        public long dialogId;
        public long topicId;
        public int msgId;
        public long senderId;
        public int date;
        public int editDate;
        public int replyToMsgId;
        public long groupedId;
        public byte[] replyWire;
        public byte[] relayObjectId;
        public long relayObjectSize;
        public byte lockKind = LOCK_TELEGRAM;
        public int flags;
        public byte[] body;
        public byte[] v2Auth;

        public boolean relayOnly() {
            return (flags & FLAG_RELAY_ONLY) != 0;
        }

        public boolean isOut() {
            return (flags & FLAG_OUT) != 0;
        }

        public boolean isForwarded() {
            return (flags & FLAG_FORWARDED) != 0;
        }

        public boolean isMedia() {
            return (flags & FLAG_IS_MEDIA) != 0;
        }

        public boolean isChannel() {
            return (flags & FLAG_IS_CHANNEL) != 0;
        }

        public boolean isLegacyFormat() {
            return (flags & FLAG_LEGACY_FORMAT) != 0;
        }

        public boolean hasTrustedLock() {
            return (flags & FLAG_UNTRUSTED_LOCK) == 0;
        }

        public boolean isAdminTransferred() {
            return (flags & FLAG_ADMIN_TRANSFERRED) != 0;
        }

        /**
         * Tri-state channel classification:
         *  1 = channel/supergroup,
         *  0 = confirmed non-channel (DM or basic group),
         * -1 = unknown (never affected by dialogId == 0 DM/basic-group deletion updates).
         */
        public int channelState() {
            if ((flags & FLAG_CHANNEL_KNOWN) != 0) {
                return (flags & FLAG_IS_CHANNEL) != 0 ? 1 : 0;
            }
            if ((flags & FLAG_IS_CHANNEL) != 0) {
                return 1;
            }
            return dialogId > 0 ? 0 : -1;
        }

        public String wireIdHex() {
            return wireId == null ? "" : SpiderControl.toHex(wireId);
        }

        public Record copy() {
            Record r = new Record();
            r.wireId = wireId == null ? null : Arrays.copyOf(wireId, wireId.length);
            r.dialogId = dialogId;
            r.topicId = topicId;
            r.msgId = msgId;
            r.senderId = senderId;
            r.date = date;
            r.editDate = editDate;
            r.replyToMsgId = replyToMsgId;
            r.groupedId = groupedId;
            r.replyWire = replyWire == null ? null : Arrays.copyOf(replyWire, replyWire.length);
            r.relayObjectId = relayObjectId == null ? null : Arrays.copyOf(relayObjectId, relayObjectId.length);
            r.relayObjectSize = relayObjectSize;
            r.lockKind = lockKind;
            r.flags = flags;
            r.body = body == null ? null : Arrays.copyOf(body, body.length);
            r.v2Auth = v2Auth == null ? null : Arrays.copyOf(v2Auth, v2Auth.length);
            return r;
        }
    }

    public static byte[] packRecord(Record r) {
        if (r == null || r.wireId == null || r.wireId.length != WIRE_ID_BYTES) {
            throw new IllegalArgumentException("wireId");
        }
        byte[] body = r.body == null ? new byte[0] : r.body;
        if (body.length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException("body too large");
        }
        byte[] v2Auth = r.v2Auth == null ? new byte[0] : r.v2Auth;
        if (v2Auth.length > MAX_V2_AUTH_BYTES) {
            throw new IllegalArgumentException("v2Auth too large");
        }
        boolean hasReplyWire = r.replyWire != null && r.replyWire.length == WIRE_ID_BYTES;
        boolean hasRelayObj = r.relayObjectId != null && r.relayObjectId.length == OBJECT_ID_BYTES && r.relayObjectSize > 0;

        int size = 1 + 4 + 1 + WIRE_ID_BYTES + 8 + 8 + 4 + 8 + 4 + 4 + 4 + 8
                + 1 + (hasReplyWire ? WIRE_ID_BYTES : 0)
                + 1 + (hasRelayObj ? OBJECT_ID_BYTES + 8 : 0)
                + 4 + body.length
                + 2 + v2Auth.length;

        ByteBuffer b = ByteBuffer.allocate(size);
        b.put(RECORD_VERSION);
        b.putInt(r.flags);
        b.put(r.lockKind);
        b.put(r.wireId);
        b.putLong(r.dialogId);
        b.putLong(r.topicId);
        b.putInt(r.msgId);
        b.putLong(r.senderId);
        b.putInt(r.date);
        b.putInt(r.editDate);
        b.putInt(r.replyToMsgId);
        b.putLong(r.groupedId);
        if (hasReplyWire) {
            b.put((byte) WIRE_ID_BYTES);
            b.put(r.replyWire);
        } else {
            b.put((byte) 0);
        }
        if (hasRelayObj) {
            b.put((byte) OBJECT_ID_BYTES);
            b.put(r.relayObjectId);
            b.putLong(r.relayObjectSize);
        } else {
            b.put((byte) 0);
        }
        b.putInt(body.length);
        b.put(body);
        b.putShort((short) v2Auth.length);
        if (v2Auth.length > 0) {
            b.put(v2Auth);
        }
        return b.array();
    }

    /** Returns null if malformed or unsupported version. */
    public static Record unpackRecord(byte[] raw) {
        if (raw == null || raw.length < 1 + 4 + 1 + WIRE_ID_BYTES + 8 + 8 + 4 + 8 + 4 + 4 + 4 + 8 + 1 + 1 + 4 + 2) {
            return null;
        }
        try {
            ByteBuffer b = ByteBuffer.wrap(raw);
            byte version = b.get();
            if (version != RECORD_VERSION) {
                return null;
            }
            Record r = new Record();
            r.flags = b.getInt();
            r.lockKind = b.get();
            r.wireId = new byte[WIRE_ID_BYTES];
            b.get(r.wireId);
            r.dialogId = b.getLong();
            r.topicId = b.getLong();
            r.msgId = b.getInt();
            r.senderId = b.getLong();
            r.date = b.getInt();
            r.editDate = b.getInt();
            r.replyToMsgId = b.getInt();
            r.groupedId = b.getLong();

            int replyWireLen = b.get() & 0xff;
            if (replyWireLen == WIRE_ID_BYTES) {
                if (b.remaining() < WIRE_ID_BYTES) {
                    return null;
                }
                r.replyWire = new byte[WIRE_ID_BYTES];
                b.get(r.replyWire);
            } else if (replyWireLen != 0) {
                return null;
            }

            if (b.remaining() < 1) {
                return null;
            }
            int relayObjLen = b.get() & 0xff;
            if (relayObjLen == OBJECT_ID_BYTES) {
                if (b.remaining() < OBJECT_ID_BYTES + 8) {
                    return null;
                }
                r.relayObjectId = new byte[OBJECT_ID_BYTES];
                b.get(r.relayObjectId);
                r.relayObjectSize = b.getLong();
                if (r.relayObjectSize < 0) {
                    return null;
                }
            } else if (relayObjLen != 0) {
                return null;
            }

            if (b.remaining() < 4) {
                return null;
            }
            int bodyLen = b.getInt();
            if (bodyLen < 0 || bodyLen > MAX_BODY_BYTES || b.remaining() < bodyLen + 2) {
                return null;
            }
            r.body = new byte[bodyLen];
            b.get(r.body);

            int v2AuthLen = b.getShort() & 0xffff;
            if (v2AuthLen > MAX_V2_AUTH_BYTES || b.remaining() < v2AuthLen) {
                return null;
            }
            if (v2AuthLen > 0) {
                r.v2Auth = new byte[v2AuthLen];
                b.get(r.v2Auth);
            }
            if (b.hasRemaining()) {
                return null;
            }
            return r;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---- AES-256-GCM sealing for local archive database -----------------------------------------

    public static byte[] recordAad(long ownerUid, byte[] wireId) {
        if (wireId == null || wireId.length != WIRE_ID_BYTES) {
            throw new IllegalArgumentException("wireId");
        }
        ByteBuffer b = ByteBuffer.allocate(AAD_PREFIX.length + 8 + WIRE_ID_BYTES);
        b.put(AAD_PREFIX).putLong(ownerUid).put(wireId);
        return b.array();
    }

    public static byte[] sealRecord(byte[] archiveKey, long ownerUid, Record record) {
        return sealRecord(archiveKey, ownerUid, record, SpiderCrypto.randomBytes(NONCE_BYTES));
    }

    public static byte[] sealRecord(byte[] archiveKey, long ownerUid, Record record, byte[] nonce) {
        if (archiveKey == null || archiveKey.length != KEY_BYTES) {
            throw new IllegalArgumentException("bad archive key");
        }
        if (nonce == null || nonce.length != NONCE_BYTES) {
            throw new IllegalArgumentException("bad nonce");
        }
        byte[] plain = packRecord(record);
        byte[] aad = recordAad(ownerUid, record.wireId);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(archiveKey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
            c.updateAAD(aad);
            byte[] ct = c.doFinal(plain);
            byte[] out = new byte[NONCE_BYTES + ct.length];
            System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
            System.arraycopy(ct, 0, out, NONCE_BYTES, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Record openRecord(byte[] archiveKey, long ownerUid, byte[] wireId, byte[] blob) {
        if (archiveKey == null || archiveKey.length != KEY_BYTES || wireId == null || wireId.length != WIRE_ID_BYTES
                || blob == null || blob.length < NONCE_BYTES + TAG_BYTES) {
            return null;
        }
        try {
            byte[] aad = recordAad(ownerUid, wireId);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(archiveKey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, blob, 0, NONCE_BYTES));
            c.updateAAD(aad);
            byte[] plain = c.doFinal(blob, NONCE_BYTES, blob.length - NONCE_BYTES);
            Record r = unpackRecord(plain);
            if (r == null || !Arrays.equals(r.wireId, wireId)) {
                return null;
            }
            return r;
        } catch (AEADBadTagException e) {
            return null;
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    // ---- File-key markers sealed with the archive key (spdr4:, survives 90-day chat key expiry) --

    public static byte[] sealFileMarker(byte[] archiveKey, long ownerUid, long docId, byte[] payload) {
        if (archiveKey == null || archiveKey.length != KEY_BYTES) {
            throw new IllegalArgumentException("bad archive key");
        }
        byte[] nonce = SpiderCrypto.randomBytes(NONCE_BYTES);
        byte[] aad = ByteBuffer.allocate(FILE_MARKER_AAD_PREFIX.length + 16)
                .put(FILE_MARKER_AAD_PREFIX).putLong(ownerUid).putLong(docId).array();
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(archiveKey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
            c.updateAAD(aad);
            byte[] ct = c.doFinal(payload);
            byte[] out = new byte[NONCE_BYTES + ct.length];
            System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
            System.arraycopy(ct, 0, out, NONCE_BYTES, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] openFileMarker(byte[] archiveKey, long ownerUid, long docId, byte[] blob) {
        if (archiveKey == null || archiveKey.length != KEY_BYTES || blob == null || blob.length < NONCE_BYTES + TAG_BYTES) {
            return null;
        }
        byte[] aad = ByteBuffer.allocate(FILE_MARKER_AAD_PREFIX.length + 16)
                .put(FILE_MARKER_AAD_PREFIX).putLong(ownerUid).putLong(docId).array();
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(archiveKey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, blob, 0, NONCE_BYTES));
            c.updateAAD(aad);
            return c.doFinal(blob, NONCE_BYTES, blob.length - NONCE_BYTES);
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    // ---- Playlist markers sealed with the archive key (sppl2:, survives v2 epoch expiry) --------

    public static byte[] sealPlaylistMarker(byte[] archiveKey, long ownerUid, long dialogId, String wireHex, byte[] payload) {
        if (archiveKey == null || archiveKey.length != KEY_BYTES || wireHex == null || payload == null) {
            throw new IllegalArgumentException("bad playlist marker args");
        }
        byte[] wireBytes = wireHex.getBytes(StandardCharsets.US_ASCII);
        byte[] nonce = SpiderCrypto.randomBytes(NONCE_BYTES);
        byte[] aad = ByteBuffer.allocate(PLAYLIST_MARKER_AAD_PREFIX.length + 16 + wireBytes.length)
                .put(PLAYLIST_MARKER_AAD_PREFIX).putLong(ownerUid).putLong(dialogId).put(wireBytes).array();
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(archiveKey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
            c.updateAAD(aad);
            byte[] ct = c.doFinal(payload);
            byte[] out = new byte[NONCE_BYTES + ct.length];
            System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
            System.arraycopy(ct, 0, out, NONCE_BYTES, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] openPlaylistMarker(byte[] archiveKey, long ownerUid, long dialogId, String wireHex, byte[] blob) {
        if (archiveKey == null || archiveKey.length != KEY_BYTES || wireHex == null || blob == null || blob.length < NONCE_BYTES + TAG_BYTES) {
            return null;
        }
        byte[] wireBytes = wireHex.getBytes(StandardCharsets.US_ASCII);
        byte[] aad = ByteBuffer.allocate(PLAYLIST_MARKER_AAD_PREFIX.length + 16 + wireBytes.length)
                .put(PLAYLIST_MARKER_AAD_PREFIX).putLong(ownerUid).putLong(dialogId).put(wireBytes).array();
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(archiveKey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, blob, 0, NONCE_BYTES));
            c.updateAAD(aad);
            return c.doFinal(blob, NONCE_BYTES, blob.length - NONCE_BYTES);
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    // ---- Generic encrypted blobs for v2 state tables inside the unified SQLite DB ---------------

    public static byte[] sealStoreBlob(byte[] archiveKey, String domain, long ownerUid, byte[] scope, byte[] plain) {
        if (archiveKey == null || archiveKey.length != KEY_BYTES || domain == null || plain == null) {
            throw new IllegalArgumentException("bad store blob args");
        }
        byte[] dom = domain.getBytes(StandardCharsets.US_ASCII);
        byte[] sc = scope == null ? new byte[0] : scope;
        byte[] nonce = SpiderCrypto.randomBytes(NONCE_BYTES);
        byte[] aad = ByteBuffer.allocate(STORE_BLOB_AAD_PREFIX.length + dom.length + 1 + 8 + sc.length)
                .put(STORE_BLOB_AAD_PREFIX).put(dom).put((byte) 0).putLong(ownerUid).put(sc).array();
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(archiveKey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, nonce));
            c.updateAAD(aad);
            byte[] ct = c.doFinal(plain);
            byte[] out = new byte[NONCE_BYTES + ct.length];
            System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
            System.arraycopy(ct, 0, out, NONCE_BYTES, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] openStoreBlob(byte[] archiveKey, String domain, long ownerUid, byte[] scope, byte[] blob) {
        if (archiveKey == null || archiveKey.length != KEY_BYTES || domain == null || blob == null || blob.length < NONCE_BYTES + TAG_BYTES) {
            return null;
        }
        byte[] dom = domain.getBytes(StandardCharsets.US_ASCII);
        byte[] sc = scope == null ? new byte[0] : scope;
        byte[] aad = ByteBuffer.allocate(STORE_BLOB_AAD_PREFIX.length + dom.length + 1 + 8 + sc.length)
                .put(STORE_BLOB_AAD_PREFIX).put(dom).put((byte) 0).putLong(ownerUid).put(sc).array();
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(archiveKey, "AES"), new GCMParameterSpec(TAG_BYTES * 8, blob, 0, NONCE_BYTES));
            c.updateAAD(aad);
            return c.doFinal(blob, NONCE_BYTES, blob.length - NONCE_BYTES);
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    // ---- Crash-safe atomic file-backed store (used by JVM crash tests and as standalone engine) --

    /**
     * Simulated crash hook for fault-injection tests: called at each disk boundary so tests can
     * throw an abrupt error simulating SIGKILL at any point during write/commit.
     */
    public interface CrashHook {
        void point(String stage) throws IOException;
    }

    /**
     * Pure-Java crash-safe encrypted archive store backed by an atomic snapshot + append-only WAL
     * with per-entry CRC/AEAD verification. Every mutation either completes durably or rolls back
     * cleanly on restart without losing previously committed records.
     */
    public static final class FileArchiveStore {
        private static final int SNAP_MAGIC = 0x53504131; // "SPA1"
        private static final byte OP_PUT = 1;
        private static final byte OP_DEL_WIRE = 2;
        private static final byte OP_DEL_DIALOG = 3;
        private static final int WAL_COMPACT_OPS = 256;

        private final File dir;
        private final long ownerUid;
        private final byte[] archiveKey;
        private final File snapFile;
        private final File walFile;
        private final Map<String, Record> records = new LinkedHashMap<>();
        private int walOps;
        private CrashHook crashHook;

        public FileArchiveStore(File dir, long ownerUid, byte[] archiveKey) throws IOException {
            if (archiveKey == null || archiveKey.length != KEY_BYTES) {
                throw new IllegalArgumentException("bad archive key");
            }
            this.dir = dir;
            this.ownerUid = ownerUid;
            this.archiveKey = Arrays.copyOf(archiveKey, KEY_BYTES);
            this.snapFile = new File(dir, "archive_" + ownerUid + ".snap");
            this.walFile = new File(dir, "archive_" + ownerUid + ".wal");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("cannot create archive dir");
            }
            recover();
        }

        public void setCrashHook(CrashHook hook) {
            this.crashHook = hook;
        }

        private void hook(String stage) throws IOException {
            if (crashHook != null) {
                crashHook.point(stage);
            }
        }

        public synchronized void recover() throws IOException {
            records.clear();
            walOps = 0;
            // Clean up any leftover temp snapshot from a crash before rename
            File tmp = new File(dir, snapFile.getName() + ".tmp");
            if (tmp.exists()) {
                tmp.delete();
            }
            if (snapFile.exists()) {
                loadSnapshot(snapFile);
            }
            if (walFile.exists()) {
                replayWal(walFile);
            }
        }

        private void loadSnapshot(File f) throws IOException {
            byte[] data = readAll(f);
            if (data.length < 8) {
                return;
            }
            ByteBuffer b = ByteBuffer.wrap(data);
            if (b.getInt() != SNAP_MAGIC) {
                return;
            }
            int count = b.getInt();
            for (int i = 0; i < count; i++) {
                if (b.remaining() < WIRE_ID_BYTES + 4) {
                    return;
                }
                byte[] wireId = new byte[WIRE_ID_BYTES];
                b.get(wireId);
                int blobLen = b.getInt();
                if (blobLen < 0 || b.remaining() < blobLen) {
                    return;
                }
                byte[] blob = new byte[blobLen];
                b.get(blob);
                Record rec = openRecord(archiveKey, ownerUid, wireId, blob);
                if (rec != null) {
                    records.put(SpiderControl.toHex(wireId), rec);
                }
            }
        }

        private void replayWal(File f) throws IOException {
            byte[] data = readAll(f);
            ByteBuffer b = ByteBuffer.wrap(data);
            while (b.remaining() >= 5) {
                int entryStart = b.position();
                int len = b.getInt();
                if (len <= 0 || b.remaining() < len + 4) {
                    // Truncated tail record from a crash mid-append: stop replaying cleanly
                    truncateFile(f, entryStart);
                    break;
                }
                byte[] payload = new byte[len];
                b.get(payload);
                int storedCrc = b.getInt();
                if (crc32(payload) != storedCrc) {
                    truncateFile(f, entryStart);
                    break;
                }
                applyWalEntry(payload);
                walOps++;
            }
        }

        private void applyWalEntry(byte[] payload) {
            if (payload.length < 1) {
                return;
            }
            ByteBuffer b = ByteBuffer.wrap(payload);
            byte op = b.get();
            if (op == OP_PUT) {
                if (b.remaining() < WIRE_ID_BYTES + 4) {
                    return;
                }
                byte[] wireId = new byte[WIRE_ID_BYTES];
                b.get(wireId);
                int blobLen = b.getInt();
                if (blobLen < 0 || b.remaining() < blobLen) {
                    return;
                }
                byte[] blob = new byte[blobLen];
                b.get(blob);
                Record rec = openRecord(archiveKey, ownerUid, wireId, blob);
                if (rec != null) {
                    putInMemory(rec);
                }
            } else if (op == OP_DEL_WIRE) {
                if (b.remaining() < WIRE_ID_BYTES) {
                    return;
                }
                byte[] wireId = new byte[WIRE_ID_BYTES];
                b.get(wireId);
                records.remove(SpiderControl.toHex(wireId));
            } else if (op == OP_DEL_DIALOG) {
                if (b.remaining() < 8) {
                    return;
                }
                long dialogId = b.getLong();
                records.entrySet().removeIf(e -> e.getValue().dialogId == dialogId);
            }
        }

        private void putInMemory(Record rec) {
            if (rec.msgId > 0) {
                String newHex = rec.wireIdHex();
                records.entrySet().removeIf(e -> e.getValue().dialogId == rec.dialogId
                        && e.getValue().msgId == rec.msgId
                        && !e.getKey().equals(newHex));
            }
            records.put(rec.wireIdHex(), rec.copy());
        }

        public synchronized void put(Record record) throws IOException {
            byte[] blob = sealRecord(archiveKey, ownerUid, record);
            ByteBuffer entry = ByteBuffer.allocate(1 + WIRE_ID_BYTES + 4 + blob.length);
            entry.put(OP_PUT).put(record.wireId).putInt(blob.length).put(blob);
            appendWal(entry.array());
            putInMemory(record);
            maybeCompact();
        }

        public synchronized void deleteByWireId(byte[] wireId) throws IOException {
            if (wireId == null || wireId.length != WIRE_ID_BYTES) {
                return;
            }
            ByteBuffer entry = ByteBuffer.allocate(1 + WIRE_ID_BYTES);
            entry.put(OP_DEL_WIRE).put(wireId);
            appendWal(entry.array());
            records.remove(SpiderControl.toHex(wireId));
            maybeCompact();
        }

        public synchronized void deleteDialog(long dialogId) throws IOException {
            ByteBuffer entry = ByteBuffer.allocate(1 + 8);
            entry.put(OP_DEL_DIALOG).putLong(dialogId);
            appendWal(entry.array());
            records.entrySet().removeIf(e -> e.getValue().dialogId == dialogId);
            maybeCompact();
        }

        /** Atomic merge-import: never overwrites existing records; survives crash at any boundary. */
        public synchronized int importAtomic(List<Record> incoming) throws IOException {
            Map<String, Record> merged = new LinkedHashMap<>(records);
            int added = 0;
            for (Record r : incoming) {
                if (r == null || r.wireId == null || r.wireId.length != WIRE_ID_BYTES) {
                    continue;
                }
                String hex = r.wireIdHex();
                if (!merged.containsKey(hex)) {
                    merged.put(hex, r.copy());
                    added++;
                }
            }
            if (added == 0) {
                return 0;
            }
            writeSnapshotAtomic(merged);
            records.clear();
            records.putAll(merged);
            if (walFile.exists()) {
                walFile.delete();
            }
            walOps = 0;
            return added;
        }

        public synchronized Record get(byte[] wireId) {
            if (wireId == null || wireId.length != WIRE_ID_BYTES) {
                return null;
            }
            Record r = records.get(SpiderControl.toHex(wireId));
            return r == null ? null : r.copy();
        }

        public synchronized List<Record> all() {
            List<Record> out = new ArrayList<>(records.size());
            for (Record r : records.values()) {
                out.add(r.copy());
            }
            return out;
        }

        public synchronized int size() {
            return records.size();
        }

        public synchronized void compact() throws IOException {
            writeSnapshotAtomic(records);
            hook("after_snapshot_before_wal_clear");
            if (walFile.exists()) {
                walFile.delete();
            }
            walOps = 0;
        }

        public synchronized void wipe() {
            records.clear();
            Arrays.fill(archiveKey, (byte) 0);
            snapFile.delete();
            walFile.delete();
            new File(dir, snapFile.getName() + ".tmp").delete();
        }

        private void appendWal(byte[] payload) throws IOException {
            int crc = crc32(payload);
            ByteBuffer frame = ByteBuffer.allocate(4 + payload.length + 4);
            frame.putInt(payload.length).put(payload).putInt(crc);
            byte[] bytes = frame.array();

            hook("before_wal_write");
            try (FileOutputStream fos = new FileOutputStream(walFile, true)) {
                int half = Math.max(1, bytes.length / 2);
                fos.write(bytes, 0, half);
                hook("mid_wal_write");
                fos.write(bytes, half, bytes.length - half);
                fos.getFD().sync();
            }
            hook("after_wal_sync");
            walOps++;
        }

        private void maybeCompact() throws IOException {
            if (walOps >= WAL_COMPACT_OPS) {
                compact();
            }
        }

        private void writeSnapshotAtomic(Map<String, Record> map) throws IOException {
            File tmp = new File(dir, snapFile.getName() + ".tmp");
            hook("before_tmp_write");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                ByteBuffer header = ByteBuffer.allocate(8);
                header.putInt(SNAP_MAGIC).putInt(map.size());
                fos.write(header.array());
                int idx = 0;
                for (Record r : map.values()) {
                    byte[] blob = sealRecord(archiveKey, ownerUid, r);
                    ByteBuffer entry = ByteBuffer.allocate(WIRE_ID_BYTES + 4 + blob.length);
                    entry.put(r.wireId).putInt(blob.length).put(blob);
                    fos.write(entry.array());
                    if (idx == 0) {
                        hook("mid_tmp_write");
                    }
                    idx++;
                }
                fos.getFD().sync();
            }
            hook("after_tmp_sync_before_rename");
            if (snapFile.exists() && !tmp.renameTo(snapFile)) {
                // Windows renameTo fails if target exists; use Files.move with REPLACE_EXISTING
                java.nio.file.Files.move(tmp.toPath(), snapFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } else if (!snapFile.exists()) {
                java.nio.file.Files.move(tmp.toPath(), snapFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            hook("after_rename");
        }

        private static byte[] readAll(File f) throws IOException {
            try (FileInputStream fis = new FileInputStream(f)) {
                byte[] buf = new byte[(int) f.length()];
                int off = 0;
                while (off < buf.length) {
                    int n = fis.read(buf, off, buf.length - off);
                    if (n < 0) {
                        break;
                    }
                    off += n;
                }
                return off == buf.length ? buf : Arrays.copyOf(buf, off);
            }
        }

        private static void truncateFile(File f, long len) {
            try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
                raf.setLength(len);
            } catch (IOException ignore) {
            }
        }

        private static int crc32(byte[] data) {
            java.util.zip.CRC32 c = new java.util.zip.CRC32();
            c.update(data);
            return (int) c.getValue();
        }
    }
}
