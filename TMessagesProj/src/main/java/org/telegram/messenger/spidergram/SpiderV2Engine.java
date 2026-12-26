/*
 * Spidergram v2: pure state machine & key lifecycle engine (B1, B2, B3, B5).
 * Pure Java (no Android or Telegram classes), byte-compatible with Desktop src/spidergram/v2/engine.ts.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure v2 protocol engine managing rotating pre-keys, per-epoch sender chains, single-use message
 * keys, author signatures, v1-&gt;v2 upgrade, crash-safe write ordering, and key erasure.
 *
 * <p>The application supplies {@link Storage}, {@link ArchiveSink}, and {@link Clock}. The engine
 * itself enforces the ordering invariant: a message key is erased ONLY after {@link ArchiveSink#putDurable}
 * confirms persistence (or when the message is view-once).
 */
public final class SpiderV2Engine {

    public static final long PREKEY_ROTATE_SECONDS = 7L * 86400;
    public static final long PREKEY_KEEP_SECONDS = 30L * 86400;
    public static final long PREKEY_WAKEUP_GRACE_SECONDS = 24L * 3600;
    public static final long EPOCH_ROTATE_SECONDS = 7L * 86400;
    public static final int EPOCH_ROTATE_MESSAGES = 4096;
    public static final long EPOCH_KEEP_SECONDS = 30L * 86400;
    public static final long SEEN_EPOCHS_KEEP_SECONDS = 45L * 86400;
    public static final int MIN_SEEN_EPOCHS_KEPT = 512;
    public static final int MAX_SKIP_AHEAD = 8192;
    public static final int MAX_STORED_SKIPPED_PER_CHAIN = 2048;
    public static final int MAX_STORED_SKIPPED_PER_CHAT = 8192;
    public static final int MAX_EPOCH_SEQ_JUMP = 256;
    public static final long V2_UPGRADE_GRACE_SECONDS = 7L * 86400;
    public static final long SILENT_DEVICE_PATIENCE_SECONDS = 10L * 86400;
    public static final int MAX_ROTATIONS_PER_DAY = 8;
    public static final int MAX_CONSUMED_PER_EPOCH = 256;
    public static final long MAX_CLOCK_SKEW_SECONDS = 600L;
    public static final int BAD_JUMP_THRESHOLD = 256;
    public static final int BAD_JUMP_LIMIT_PER_MIN = 4;

    private static final int STATE_MAGIC = 0x53505632; // "SPV2"
    private static final byte STATE_VERSION = 1;

    // ---- Pluggable external dependencies --------------------------------------------------------

    public interface Clock {
        long nowSeconds();
    }

    /** External atomic state storage; {@code stage} lets crash tests inject SIGKILL at any write point. */
    public interface Storage {
        byte[] loadDeviceState();

        void saveDeviceState(String stage, byte[] data);

        byte[] loadChatState(long chatId);

        void saveChatState(long chatId, String stage, byte[] data);

        byte[] loadPreKey(int preKeyId);

        void savePreKey(int preKeyId, byte[] secretBlob);

        void deletePreKey(int preKeyId);
    }

    public static final class ArchiveEntry {
        public final byte[] wireId;
        public final long chatId;
        public final long senderUserId;
        public final long senderDeviceId;
        public final long date;
        public final byte[] body;
        public final boolean isMedia;
        public final byte[] v2Auth;

        public ArchiveEntry(byte[] wireId, long chatId, long senderUserId, long senderDeviceId,
                            long date, byte[] body, boolean isMedia, byte[] v2Auth) {
            this.wireId = wireId.clone();
            this.chatId = chatId;
            this.senderUserId = senderUserId;
            this.senderDeviceId = senderDeviceId;
            this.date = date;
            this.body = body.clone();
            this.isMedia = isMedia;
            this.v2Auth = v2Auth == null ? null : v2Auth.clone();
        }
    }

    /** External durable encrypted archive (A3). */
    public interface ArchiveSink {
        /** Returns true ONLY when the entry is durably committed to disk. */
        boolean putDurable(ArchiveEntry entry);

        ArchiveEntry get(byte[] wireId);

        boolean isDialogBackfillComplete(long chatId);
    }

    // ---- Result types ---------------------------------------------------------------------------

    public enum RecvStatus {
        OK,
        FROM_ARCHIVE,
        INVALID_SIGNATURE,
        DECRYPT_FAILED,
        UNKNOWN_EPOCH,
        EXPIRED_KEY,
        KEY_ERASED,
        SKIP_LIMIT_EXCEEDED,
        RATE_LIMITED,
        DOWNGRADE_REJECTED,
        MALFORMED
    }

    public static final class SendResult {
        public final boolean ok;
        public final String error;
        public final String wire;
        public final byte[] wireId;
        public final byte[] epochId;
        public final int senderIdx;
        public final int msgIndex;
        public final byte[] v2Auth;
        public final boolean archiveSaved;
        public final boolean needRotation;
        public final List<String> rotationPackets;

        SendResult(boolean ok, String error, String wire, byte[] wireId, byte[] epochId,
                   int senderIdx, int msgIndex, byte[] v2Auth, boolean archiveSaved,
                   boolean needRotation, List<String> rotationPackets) {
            this.ok = ok;
            this.error = error;
            this.wire = wire;
            this.wireId = wireId;
            this.epochId = epochId;
            this.senderIdx = senderIdx;
            this.msgIndex = msgIndex;
            this.v2Auth = v2Auth;
            this.archiveSaved = archiveSaved;
            this.needRotation = needRotation;
            this.rotationPackets = rotationPackets == null ? Collections.emptyList() : rotationPackets;
        }

        static SendResult fail(String error) {
            return new SendResult(false, error, null, null, null, -1, -1, null, false, false, null);
        }
    }

    public static final class RecvResult {
        public final RecvStatus status;
        public final byte[] body;
        public final boolean isMedia;
        public final long senderUserId;
        public final long senderDeviceId;
        public final byte[] epochId;
        public final int msgIndex;
        public final byte[] v2Auth;
        public final boolean archiveFailed;
        public final boolean needRotation;
        public final boolean snapshotRollbackDetected;
        public final boolean duplicateIndexAnomaly;

        RecvResult(RecvStatus status, byte[] body, boolean isMedia, long senderUserId, long senderDeviceId,
                   byte[] epochId, int msgIndex, byte[] v2Auth, boolean archiveFailed,
                   boolean needRotation, boolean snapshotRollbackDetected, boolean duplicateIndexAnomaly) {
            this.status = status;
            this.body = body;
            this.isMedia = isMedia;
            this.senderUserId = senderUserId;
            this.senderDeviceId = senderDeviceId;
            this.epochId = epochId;
            this.msgIndex = msgIndex;
            this.v2Auth = v2Auth;
            this.archiveFailed = archiveFailed;
            this.needRotation = needRotation;
            this.snapshotRollbackDetected = snapshotRollbackDetected;
            this.duplicateIndexAnomaly = duplicateIndexAnomaly;
        }

        static RecvResult of(RecvStatus status) {
            return new RecvResult(status, null, false, 0, 0, null, -1, null, false, false, false, false);
        }
    }

    public static final class ControlResult {
        public final boolean accepted;
        public final String reason;
        public final boolean needRotation;
        public final boolean preKeyExpired;
        public final byte[] epochId;

        ControlResult(boolean accepted, String reason, boolean needRotation, boolean preKeyExpired, byte[] epochId) {
            this.accepted = accepted;
            this.reason = reason;
            this.needRotation = needRotation;
            this.preKeyExpired = preKeyExpired;
            this.epochId = epochId;
        }
    }

    public static final class RotateResult {
        public final boolean ok;
        public final String reason;
        public final byte[] epochId;
        public final int epochSeq;
        public final List<String> packets;

        RotateResult(boolean ok, String reason, byte[] epochId, int epochSeq, List<String> packets) {
            this.ok = ok;
            this.reason = reason;
            this.epochId = epochId;
            this.epochSeq = epochSeq;
            this.packets = packets == null ? Collections.emptyList() : packets;
        }
    }

    // ---- Internal state models ------------------------------------------------------------------

    public static final class PreKeyMeta {
        public final int preKeyId;
        public final long createdAt;
        public long replacedAt;
        public final byte[] x25519Pub;
        public final byte[] mlkemPub;

        public PreKeyMeta(int preKeyId, long createdAt, long replacedAt, byte[] x25519Pub, byte[] mlkemPub) {
            this.preKeyId = preKeyId;
            this.createdAt = createdAt;
            this.replacedAt = replacedAt;
            this.x25519Pub = x25519Pub;
            this.mlkemPub = mlkemPub;
        }
    }

    public static final class DeviceState {
        public long ownerUid;
        public long deviceId;
        public byte[] ed25519Pub;
        public byte[] ed25519Priv;
        public int currentPreKeyId;
        public long lastOnlineAt;
        public final Map<Integer, PreKeyMeta> preKeys = new LinkedHashMap<>();
    }

    public static final class PeerDevice {
        public long userId;
        public long deviceId;
        public byte[] ed25519Pub;
        public boolean trusted;
        public boolean rejected;
        public boolean verified;
        public int capsLevel;
        public int highestPreKeyId;
        public long preKeyCreated;
        public byte[] x25519Pub;
        public byte[] mlkemPub;
        public long firstSeenAt;

        public String key() {
            return userId + ":" + deviceId;
        }
    }

    public static final class ChainState {
        public int nextIndex;
        public byte[] chainKey;
        public int badJumpCount;
        public long badJumpWindowAt;

        public ChainState(int nextIndex, byte[] chainKey) {
            this.nextIndex = nextIndex;
            this.chainKey = chainKey;
        }
    }

    public static final class StoredMsgKey {
        public final int senderIdx;
        public final int msgIndex;
        public final byte[] msgKey;
        public final byte[] wireId; // non-null for pendingArchiveKeys
        public final long createdAt;

        public StoredMsgKey(int senderIdx, int msgIndex, byte[] msgKey, byte[] wireId, long createdAt) {
            this.senderIdx = senderIdx;
            this.msgIndex = msgIndex;
            this.msgKey = msgKey;
            this.wireId = wireId;
            this.createdAt = createdAt;
        }

        public String key() {
            return senderIdx + ":" + msgIndex;
        }
    }

    public static final class EpochState {
        public byte[] epochId;
        public int epochSeq;
        public long createdAt;
        public long supersededAt;
        public long creatorUserId;
        public long creatorDeviceId;
        public byte[] membersHash;
        public final List<SpiderV2Codec.Member> members = new ArrayList<>();
        public boolean readOnly;
        public int myIdx;
        public ChainState sendChain;
        public final Map<Integer, ChainState> recvChains = new LinkedHashMap<>();
        public final Map<String, StoredMsgKey> skippedKeys = new LinkedHashMap<>();
        public final Map<String, StoredMsgKey> pendingArchiveKeys = new LinkedHashMap<>();
        public final Map<String, String> consumedIndices = new LinkedHashMap<>();
        public byte[] relayKey;
        public byte[] relayItemKey;
        public byte[] draftKey;
        public byte[] callKey;

        public String epochIdHex() {
            return SpiderControl.toHex(epochId);
        }
    }

    public static final class ChatState {
        public long chatId;
        public int protocolVersion = 1;
        public long v2ReadySince;
        public int maxEpochSeq;
        public boolean confirmNewDevices;
        public final Map<String, Long> seenEpochIds = new LinkedHashMap<>();
        public final Map<String, PeerDevice> knownDevices = new LinkedHashMap<>();
        public final Map<String, EpochState> epochs = new LinkedHashMap<>();
        public final List<Long> rotationTimestamps = new ArrayList<>();
        /** Legacy v1 chat secrets kept ONLY until local archive backfill is complete. */
        public final Map<Integer, byte[]> legacyV1Keys = new LinkedHashMap<>();
        /** Buffered external MEMBERS_V2 lists keyed by membersHash hex. */
        public final Map<String, List<SpiderV2Codec.Member>> pendingMembers = new LinkedHashMap<>();
    }

    // ---- Engine fields --------------------------------------------------------------------------

    private final long ownerUid;
    private final Storage storage;
    private final ArchiveSink archive;
    private final Clock clock;
    private DeviceState device;
    private final Map<Long, ChatState> chats = new HashMap<>();

    public SpiderV2Engine(long ownerUid, Storage storage, ArchiveSink archive, Clock clock) {
        this.ownerUid = ownerUid;
        this.storage = storage;
        this.archive = archive;
        this.clock = clock;
        byte[] rawDev = storage.loadDeviceState();
        if (rawDev != null) {
            this.device = decodeDeviceState(rawDev);
        }
    }

    /** Initializes a fresh device identity + preKey #1 if not yet present on storage. */
    public DeviceState ensureInitialized(long explicitDeviceId) {
        if (device != null) {
            return device;
        }
        long now = clock.nowSeconds();
        SpiderPq.KeyPair ed = SpiderPq.ed25519Generate();
        long did = explicitDeviceId > 0
                ? explicitDeviceId
                : (java.nio.ByteBuffer.wrap(SpiderCrypto.randomBytes(8)).getLong() & Long.MAX_VALUE);
        if (did == 0) did = 1;

        DeviceState ds = new DeviceState();
        ds.ownerUid = ownerUid;
        ds.deviceId = did;
        ds.ed25519Pub = ed.publicKey;
        ds.ed25519Priv = ed.privateKey;
        ds.currentPreKeyId = 1;
        ds.lastOnlineAt = now;

        SpiderPq.KeyPair x = SpiderPq.x25519Generate();
        SpiderPq.KeyPair kem = SpiderPq.mlKemGenerate();
        storage.savePreKey(1, encodePreKeySecret(1, x.privateKey, x.publicKey, kem.privateKey, kem.publicKey));
        ds.preKeys.put(1, new PreKeyMeta(1, now, 0, x.publicKey, kem.publicKey));
        storage.saveDeviceState("init_device", encodeDeviceState(ds));
        this.device = ds;
        return ds;
    }

    public DeviceState deviceState() {
        return device;
    }

    public SpiderV2Codec.Member selfMember() {
        return new SpiderV2Codec.Member(device.ownerUid, device.deviceId, device.ed25519Pub);
    }

    public PreKeyMeta currentPreKeyMeta() {
        return device == null ? null : device.preKeys.get(device.currentPreKeyId);
    }

    /** Rotates the device's X25519 + ML-KEM-768 pre-key when older than 7 days (or forced). */
    public boolean maybeRotatePreKey(boolean force) {
        ensureInitialized(0);
        long now = clock.nowSeconds();
        PreKeyMeta cur = device.preKeys.get(device.currentPreKeyId);
        if (!force && cur != null && now - cur.createdAt < PREKEY_ROTATE_SECONDS) {
            return false;
        }
        int nextId = device.currentPreKeyId + 1;
        SpiderPq.KeyPair x = SpiderPq.x25519Generate();
        SpiderPq.KeyPair kem = SpiderPq.mlKemGenerate();
        storage.savePreKey(nextId, encodePreKeySecret(nextId, x.privateKey, x.publicKey, kem.privateKey, kem.publicKey));
        if (cur != null && cur.replacedAt == 0) {
            cur.replacedAt = now;
        }
        device.preKeys.put(nextId, new PreKeyMeta(nextId, now, 0, x.publicKey, kem.publicKey));
        device.currentPreKeyId = nextId;
        device.lastOnlineAt = now;
        storage.saveDeviceState("prekey_rotate", encodeDeviceState(device));
        return true;
    }

    /**
     * Erases replaced pre-keys older than 30 days, respecting a 24h wakeup grace window if the
     * device has just returned from prolonged offline sleep and hasn't finished syncing history yet.
     */
    public int pruneExpiredPreKeys(boolean syncedSinceWakeup) {
        if (device == null) return 0;
        long now = clock.nowSeconds();
        long offlineGap = device.lastOnlineAt > 0 ? Math.max(0, now - device.lastOnlineAt) : 0;
        boolean protectRecentWakeup = !syncedSinceWakeup && offlineGap > PREKEY_KEEP_SECONDS;

        int latestReplacedId = -1;
        for (PreKeyMeta pk : device.preKeys.values()) {
            if (pk.preKeyId != device.currentPreKeyId && pk.preKeyId > latestReplacedId) {
                latestReplacedId = pk.preKeyId;
            }
        }

        List<Integer> toRemove = new ArrayList<>();
        for (PreKeyMeta pk : device.preKeys.values()) {
            if (pk.preKeyId == device.currentPreKeyId) continue;
            if (protectRecentWakeup && pk.preKeyId == latestReplacedId) continue;
            long refTime = pk.replacedAt > 0 ? pk.replacedAt : pk.createdAt;
            if (now - refTime > PREKEY_KEEP_SECONDS) {
                toRemove.add(pk.preKeyId);
            }
        }
        if (toRemove.isEmpty()) {
            if (syncedSinceWakeup) {
                device.lastOnlineAt = now;
                storage.saveDeviceState("online_mark", encodeDeviceState(device));
            }
            return 0;
        }
        for (int id : toRemove) {
            device.preKeys.remove(id);
            storage.deletePreKey(id);
        }
        if (syncedSinceWakeup) {
            device.lastOnlineAt = now;
        }
        storage.saveDeviceState("prekey_prune", encodeDeviceState(device));
        return toRemove.size();
    }

    public String buildAnnounce(long chatId, boolean needEpoch) {
        ensureInitialized(0);
        PreKeyMeta pk = device.preKeys.get(device.currentPreKeyId);
        long now = clock.nowSeconds();
        int flags = needEpoch ? SpiderV2Codec.ANNOUNCE_FLAG_NEED_EPOCH : 0;
        return SpiderV2Codec.buildAnnounceV2(
                chatId, device.ownerUid, device.deviceId, now,
                SpiderV2Codec.CAPS_LEVEL_V2, flags,
                device.ed25519Pub, device.ed25519Priv,
                pk.preKeyId, pk.createdAt, pk.x25519Pub, pk.mlkemPub);
    }

    public String buildVouch(long chatId, byte verdict, long targetUserId, long targetDeviceId, byte[] targetEd25519Pub) {
        ensureInitialized(0);
        return SpiderV2Codec.buildVouchV2(
                chatId, device.ownerUid, device.deviceId, device.ed25519Pub, device.ed25519Priv,
                verdict, targetUserId, targetDeviceId, targetEd25519Pub, clock.nowSeconds());
    }

    // ---- Chat loading & v1->v2 migration --------------------------------------------------------

    public ChatState chat(long chatId) {
        ChatState st = chats.get(chatId);
        if (st != null) return st;
        byte[] raw = storage.loadChatState(chatId);
        if (raw != null) {
            st = decodeChatState(raw);
        } else {
            st = new ChatState();
            st.chatId = chatId;
        }
        chats.put(chatId, st);
        return st;
    }

    /** Configures an existing v1 chat state (legacy key + already trusted devices with their v1 caps). */
    public void initV1Chat(long chatId, int legacyKeyId, byte[] legacySecret, List<PeerDevice> initialPeers, boolean confirmNewDevices) {
        ensureInitialized(0);
        ChatState st = chat(chatId);
        st.confirmNewDevices = confirmNewDevices;
        if (legacySecret != null && legacySecret.length == SpiderCrypto.KEY_BYTES) {
            st.legacyV1Keys.put(legacyKeyId, legacySecret.clone());
        }
        if (initialPeers != null) {
            for (PeerDevice p : initialPeers) {
                st.knownDevices.put(p.key(), copyPeer(p));
            }
        }
        storage.saveChatState(chatId, "init_v1", encodeChatState(st));
    }

    /** Activates v2 immediately for a brand-new v2 chat (no v1 history). */
    public void initFreshV2Chat(long chatId, boolean confirmNewDevices) {
        ensureInitialized(0);
        ChatState st = chat(chatId);
        st.protocolVersion = 2;
        st.confirmNewDevices = confirmNewDevices;
        storage.saveChatState(chatId, "init_v2", encodeChatState(st));
    }

    public void setConfirmNewDevices(long chatId, boolean enabled) {
        ChatState st = chat(chatId);
        st.confirmNewDevices = enabled;
        storage.saveChatState(chatId, "confirm_flag", encodeChatState(st));
    }

    /**
     * Checks whether all trusted devices in this chat have announced {@code CAPS_LEVEL_V2} and
     * the 7-day upgrade grace period has elapsed.
     *
     * <p>Upgrading protocolVersion from 1 to 2 depends ONLY on device versions and the 7-day
     * window — NEVER on archive backfill completeness (so a broken/unloaded device cannot freeze
     * the chat on v1 forever).
     */
    public boolean checkV2Upgrade(long chatId) {
        ChatState st = chat(chatId);
        if (st.protocolVersion >= 2) {
            return true;
        }
        long now = clock.nowSeconds();
        boolean allV2 = true;
        for (PeerDevice p : st.knownDevices.values()) {
            if (!p.trusted || p.rejected) continue;
            if (p.userId == device.ownerUid && p.deviceId == device.deviceId) continue;
            if (p.capsLevel < SpiderV2Codec.CAPS_LEVEL_V2) {
                allV2 = false;
                break;
            }
        }
        if (!allV2) {
            return false;
        }
        if (st.v2ReadySince == 0) {
            st.v2ReadySince = now;
            storage.saveChatState(chatId, "v2_ready_timer", encodeChatState(st));
        }
        if (now - st.v2ReadySince >= V2_UPGRADE_GRACE_SECONDS) {
            st.protocolVersion = 2;
            storage.saveChatState(chatId, "v2_upgrade", encodeChatState(st));
            return true;
        }
        return false;
    }

    /**
     * Erases legacy v1 keys for this chat ONLY when this chat is already on v2 AND this device's
     * local archive backfill for this chat has durably completed.
     */
    public boolean maybePruneLegacyV1Keys(long chatId) {
        ChatState st = chat(chatId);
        if (st.protocolVersion < 2 || st.legacyV1Keys.isEmpty()) {
            return false;
        }
        if (!archive.isDialogBackfillComplete(chatId)) {
            return false;
        }
        for (byte[] k : st.legacyV1Keys.values()) {
            Arrays.fill(k, (byte) 0);
        }
        st.legacyV1Keys.clear();
        storage.saveChatState(chatId, "prune_v1_keys", encodeChatState(st));
        return true;
    }

    /** Rejects any v1 message or v1 KEYS after the chat has latched to v2. */
    public boolean acceptV1Packet(long chatId) {
        return chat(chatId).protocolVersion < 2;
    }

    // ---- Control packet handlers ----------------------------------------------------------------

    public ControlResult onAnnounceV2(long chatId, String wire, boolean autoTrust) {
        ensureInitialized(0);
        SpiderV2Codec.AnnounceV2 ann = SpiderV2Codec.parseAnnounceV2(wire);
        if (ann == null || ann.chatId != chatId) {
            return new ControlResult(false, "malformed_or_wrong_chat", false, false, null);
        }
        if (ann.userId == device.ownerUid && ann.deviceId == device.deviceId) {
            return new ControlResult(true, "self", false, false, null);
        }
        ChatState st = chat(chatId);
        long now = clock.nowSeconds();
        String k = ann.userId + ":" + ann.deviceId;
        PeerDevice existing = st.knownDevices.get(k);
        if (existing != null) {
            if (!SpiderCrypto.constantTimeEquals(existing.ed25519Pub, ann.ed25519Pub)) {
                return new ControlResult(false, "ed25519_pin_mismatch", false, false, null);
            }
            if (existing.rejected) {
                return new ControlResult(false, "device_rejected", false, false, null);
            }
            if (ann.preKeyId < existing.highestPreKeyId) {
                return new ControlResult(false, "prekey_rollback", false, false, null);
            }
            if (ann.preKeyId == existing.highestPreKeyId) {
                if (existing.x25519Pub != null
                        && (!SpiderCrypto.constantTimeEquals(existing.x25519Pub, ann.x25519Pub)
                        || !SpiderCrypto.constantTimeEquals(existing.mlkemPub, ann.mlkemPub))) {
                    return new ControlResult(false, "prekey_mismatch_same_id", false, false, null);
                }
            }
            boolean upgraded = ann.preKeyId > existing.highestPreKeyId || ann.capsLevel > existing.capsLevel;
            existing.highestPreKeyId = Math.max(existing.highestPreKeyId, ann.preKeyId);
            existing.preKeyCreated = ann.preKeyCreated;
            existing.x25519Pub = ann.x25519Pub.clone();
            existing.mlkemPub = ann.mlkemPub.clone();
            existing.capsLevel = Math.max(existing.capsLevel, ann.capsLevel);
            boolean needRot = existing.trusted && (ann.needsEpoch() || !isInActiveEpoch(st, ann.userId, ann.deviceId));
            if (upgraded || needRot) {
                storage.saveChatState(chatId, "announce_update", encodeChatState(st));
            }
            return new ControlResult(true, "updated", needRot, false, null);
        }

        PeerDevice fresh = new PeerDevice();
        fresh.userId = ann.userId;
        fresh.deviceId = ann.deviceId;
        fresh.ed25519Pub = ann.ed25519Pub.clone();
        fresh.trusted = autoTrust && !st.confirmNewDevices;
        fresh.rejected = false;
        fresh.verified = false;
        fresh.capsLevel = ann.capsLevel;
        fresh.highestPreKeyId = ann.preKeyId;
        fresh.preKeyCreated = ann.preKeyCreated;
        fresh.x25519Pub = ann.x25519Pub.clone();
        fresh.mlkemPub = ann.mlkemPub.clone();
        fresh.firstSeenAt = now;
        st.knownDevices.put(k, fresh);
        storage.saveChatState(chatId, "announce_new", encodeChatState(st));
        return new ControlResult(true, "new_device", fresh.trusted, false, null);
    }

    public ControlResult onVouchV2(long chatId, String wire, boolean senderIsAdminOrSelf) {
        ensureInitialized(0);
        SpiderV2Codec.VouchV2 v = SpiderV2Codec.parseVouchV2(wire);
        if (v == null || v.chatId != chatId) {
            return new ControlResult(false, "malformed_or_wrong_chat", false, false, null);
        }
        ChatState st = chat(chatId);
        if (!senderIsAdminOrSelf) {
            String sk = v.userId + ":" + v.deviceId;
            PeerDevice sender = st.knownDevices.get(sk);
            if (sender == null || !sender.trusted || sender.rejected
                    || !SpiderCrypto.constantTimeEquals(sender.ed25519Pub, v.ed25519Pub)) {
                return new ControlResult(false, "untrusted_voucher", false, false, null);
            }
        }
        String tk = v.targetUserId + ":" + v.targetDeviceId;
        PeerDevice target = st.knownDevices.get(tk);
        if (target == null) {
            return new ControlResult(false, "unknown_target", false, false, null);
        }
        byte[] expectedHash = SpiderV2Codec.identityHash(target.userId, target.deviceId, target.ed25519Pub);
        if (!SpiderCrypto.constantTimeEquals(expectedHash, v.targetIdentityHash)) {
            return new ControlResult(false, "target_hash_mismatch", false, false, null);
        }
        if (v.verdict == SpiderV2Codec.VERDICT_APPROVE) {
            target.trusted = true;
            target.rejected = false;
            storage.saveChatState(chatId, "vouch_approve", encodeChatState(st));
            return new ControlResult(true, "approved", true, false, null);
        }
        target.trusted = false;
        target.rejected = true;
        storage.saveChatState(chatId, "vouch_reject", encodeChatState(st));
        return new ControlResult(true, "rejected", true, false, null);
    }

    public boolean approveDevice(long chatId, long userId, long deviceId, byte[] expectedEd25519) {
        ChatState st = chat(chatId);
        PeerDevice p = st.knownDevices.get(userId + ":" + deviceId);
        if (p == null || (expectedEd25519 != null && !SpiderCrypto.constantTimeEquals(p.ed25519Pub, expectedEd25519))) {
            return false;
        }
        p.trusted = true;
        p.rejected = false;
        storage.saveChatState(chatId, "approve_local", encodeChatState(st));
        return true;
    }

    public boolean rejectDevice(long chatId, long userId, long deviceId) {
        ChatState st = chat(chatId);
        PeerDevice p = st.knownDevices.get(userId + ":" + deviceId);
        if (p == null) return false;
        p.trusted = false;
        p.rejected = true;
        storage.saveChatState(chatId, "reject_local", encodeChatState(st));
        return true;
    }

    public ControlResult onMembersV2(long chatId, String wire) {
        ensureInitialized(0);
        SpiderV2Codec.MembersV2 pkt = SpiderV2Codec.parseMembersV2(wire);
        if (pkt == null || pkt.chatId != chatId) {
            return new ControlResult(false, "malformed_members", false, false, null);
        }
        ChatState st = chat(chatId);
        String sk = pkt.senderUserId + ":" + pkt.senderDeviceId;
        if (!(pkt.senderUserId == device.ownerUid && pkt.senderDeviceId == device.deviceId)) {
            PeerDevice sender = st.knownDevices.get(sk);
            if (sender != null && !SpiderCrypto.constantTimeEquals(sender.ed25519Pub, pkt.senderEd25519)) {
                return new ControlResult(false, "sender_pin_mismatch", false, false, null);
            }
        }
        st.pendingMembers.put(SpiderControl.toHex(pkt.membersHash), pkt.members);
        storage.saveChatState(chatId, "members_buffer", encodeChatState(st));
        return new ControlResult(true, "buffered", false, false, pkt.epochId);
    }

    // ---- Epoch rotation & reception -------------------------------------------------------------

    /**
     * Generates a fresh v2 epoch secret E, derives all per-member chains and service keys,
     * wraps E for every trusted device's current pre-key, erases E immediately, and persists state.
     */
    public RotateResult rotateEpoch(long chatId, boolean bypassRateLimit) {
        ensureInitialized(0);
        ChatState st = chat(chatId);
        if (st.protocolVersion < 2) {
            return new RotateResult(false, "not_on_v2", null, 0, null);
        }
        long now = clock.nowSeconds();
        pruneRotationTimestamps(st, now);
        if (!bypassRateLimit && st.rotationTimestamps.size() >= MAX_ROTATIONS_PER_DAY) {
            return new RotateResult(false, "rate_limited", null, 0, null);
        }

        List<SpiderV2Codec.Member> membersList = new ArrayList<>();
        List<SpiderV2Codec.RecipientPreKey> recipients = new ArrayList<>();
        membersList.add(selfMember());
        for (PeerDevice p : st.knownDevices.values()) {
            if (!p.trusted || p.rejected) continue;
            if (p.userId == device.ownerUid && p.deviceId == device.deviceId) continue;
            if (p.highestPreKeyId <= 0 || p.x25519Pub == null || p.mlkemPub == null) continue;
            membersList.add(new SpiderV2Codec.Member(p.userId, p.deviceId, p.ed25519Pub));
            recipients.add(new SpiderV2Codec.RecipientPreKey(p.userId, p.deviceId, p.highestPreKeyId, p.x25519Pub, p.mlkemPub));
        }
        List<SpiderV2Codec.Member> canonical = SpiderV2Codec.canonicalMembers(membersList);
        int newSeq = st.maxEpochSeq + 1;
        byte[] epochSecret = SpiderCrypto.randomBytes(SpiderCrypto.KEY_BYTES);
        PreKeyMeta myPk = device.preKeys.get(device.currentPreKeyId);

        byte[] membersHash = SpiderV2Codec.computeMembersHash(canonical);
        byte[] epochId = SpiderV2Codec.computeEpochId(chatId, newSeq, now, device.ownerUid, device.deviceId, membersHash, epochSecret);

        List<String> packets = SpiderV2Codec.buildKeysV2Packets(
                chatId, device.ownerUid, device.deviceId, device.ed25519Pub, device.ed25519Priv,
                SpiderV2Codec.CAPS_LEVEL_V2, myPk.preKeyId, myPk.createdAt, myPk.x25519Pub, myPk.mlkemPub,
                newSeq, now, epochSecret, canonical, recipients);

        EpochState ep = buildEpochState(chatId, epochId, newSeq, now, device.ownerUid, device.deviceId,
                membersHash, canonical, epochSecret, false);
        // Immediately erase E in RAM before saving!
        Arrays.fill(epochSecret, (byte) 0);

        installEpochLocked(st, ep, now);
        st.rotationTimestamps.add(now);
        storage.saveChatState(chatId, "epoch_rotate", encodeChatState(st));
        return new RotateResult(true, "ok", epochId, newSeq, packets);
    }

    public ControlResult onKeysV2(long chatId, String wire, boolean allowTofu) {
        ensureInitialized(0);
        SpiderV2Codec.KeysV2 pkt = SpiderV2Codec.parseKeysV2(wire, device.ownerUid, device.deviceId, this::loadPreKeySecret);
        if (pkt == null || pkt.chatId != chatId) {
            return new ControlResult(false, "malformed_or_wrong_chat", false, false, null);
        }
        ChatState st = chat(chatId);
        long now = clock.nowSeconds();

        // Enforce sender Ed25519 pin and trust
        String sk = pkt.senderUserId + ":" + pkt.senderDeviceId;
        if (!(pkt.senderUserId == device.ownerUid && pkt.senderDeviceId == device.deviceId)) {
            PeerDevice sender = st.knownDevices.get(sk);
            if (sender != null) {
                if (!SpiderCrypto.constantTimeEquals(sender.ed25519Pub, pkt.senderEd25519)) {
                    return new ControlResult(false, "sender_pin_mismatch", false, false, pkt.epochId);
                }
                if (sender.rejected) {
                    return new ControlResult(false, "sender_rejected", false, false, pkt.epochId);
                }
                if (!sender.trusted && !allowTofu) {
                    return new ControlResult(false, "sender_untrusted", false, false, pkt.epochId);
                }
                if (pkt.senderPreKeyId > sender.highestPreKeyId) {
                    sender.highestPreKeyId = pkt.senderPreKeyId;
                    sender.preKeyCreated = pkt.senderPreKeyCreated;
                    sender.x25519Pub = pkt.senderX25519.clone();
                    sender.mlkemPub = pkt.senderMlKem.clone();
                }
                sender.capsLevel = Math.max(sender.capsLevel, pkt.senderCapsLevel);
            } else {
                if (!allowTofu) {
                    return new ControlResult(false, "unknown_sender", false, false, pkt.epochId);
                }
                PeerDevice fresh = new PeerDevice();
                fresh.userId = pkt.senderUserId;
                fresh.deviceId = pkt.senderDeviceId;
                fresh.ed25519Pub = pkt.senderEd25519.clone();
                fresh.trusted = true;
                fresh.capsLevel = pkt.senderCapsLevel;
                fresh.highestPreKeyId = pkt.senderPreKeyId;
                fresh.preKeyCreated = pkt.senderPreKeyCreated;
                fresh.x25519Pub = pkt.senderX25519.clone();
                fresh.mlkemPub = pkt.senderMlKem.clone();
                fresh.firstSeenAt = now;
                st.knownDevices.put(sk, fresh);
            }
        }

        String epHex = SpiderControl.toHex(pkt.epochId);
        if (st.seenEpochIds.containsKey(epHex)) {
            return new ControlResult(false, "epoch_replay", false, false, pkt.epochId);
        }
        if (now - pkt.epochCreated > EPOCH_KEEP_SECONDS) {
            return new ControlResult(false, "epoch_expired", false, false, pkt.epochId);
        }
        if (st.maxEpochSeq > 0 && pkt.epochSeq > st.maxEpochSeq + MAX_EPOCH_SEQ_JUMP) {
            return new ControlResult(false, "epoch_seq_jump", false, false, pkt.epochId);
        }
        if (!pkt.myEntryFound) {
            return new ControlResult(false, "not_for_me", false, false, pkt.epochId);
        }
        if (pkt.epochSecretForMe == null) {
            boolean missingPreKey = !device.preKeys.containsKey(pkt.matchedPreKeyId);
            return new ControlResult(false, missingPreKey ? "prekey_expired" : "unwrap_failed",
                    missingPreKey, missingPreKey, pkt.epochId);
        }

        List<SpiderV2Codec.Member> members = pkt.inlineMembers != null
                ? pkt.inlineMembers
                : st.pendingMembers.get(SpiderControl.toHex(pkt.membersHash));
        if (members == null) {
            Arrays.fill(pkt.epochSecretForMe, (byte) 0);
            return new ControlResult(false, "missing_members_list", false, false, pkt.epochId);
        }
        if (!SpiderV2Codec.isCanonicalOrder(members)
                || !SpiderCrypto.constantTimeEquals(SpiderV2Codec.computeMembersHash(members), pkt.membersHash)) {
            Arrays.fill(pkt.epochSecretForMe, (byte) 0);
            return new ControlResult(false, "members_hash_mismatch", false, false, pkt.epochId);
        }

        // Verify self presence and check for unconfirmed devices (A5 readOnly epoch rule)
        int myIdx = findMemberIndex(members, device.ownerUid, device.deviceId, device.ed25519Pub);
        if (myIdx < 0) {
            Arrays.fill(pkt.epochSecretForMe, (byte) 0);
            return new ControlResult(false, "self_not_in_D", false, false, pkt.epochId);
        }
        boolean hasUnconfirmed = false;
        for (SpiderV2Codec.Member m : members) {
            if (m.userId == device.ownerUid && m.deviceId == device.deviceId) continue;
            PeerDevice known = st.knownDevices.get(m.key());
            if (known != null) {
                if (!SpiderCrypto.constantTimeEquals(known.ed25519Pub, m.ed25519Pub)) {
                    Arrays.fill(pkt.epochSecretForMe, (byte) 0);
                    return new ControlResult(false, "member_pin_mismatch", false, false, pkt.epochId);
                }
                if (known.rejected || (st.confirmNewDevices && !known.trusted)) {
                    hasUnconfirmed = true;
                }
            } else if (st.confirmNewDevices) {
                hasUnconfirmed = true;
            }
        }

        EpochState ep = buildEpochState(chatId, pkt.epochId, pkt.epochSeq, pkt.epochCreated,
                pkt.senderUserId, pkt.senderDeviceId, pkt.membersHash, members, pkt.epochSecretForMe, hasUnconfirmed);
        Arrays.fill(pkt.epochSecretForMe, (byte) 0);

        st.protocolVersion = 2; // Receiving a valid v2 epoch irreversibly latches chat to v2
        installEpochLocked(st, ep, now);
        st.pendingMembers.remove(SpiderControl.toHex(pkt.membersHash));
        storage.saveChatState(chatId, "epoch_install", encodeChatState(st));
        return new ControlResult(true, "installed", hasUnconfirmed, false, pkt.epochId);
    }

    // ---- Sending & receiving v2 messages --------------------------------------------------------

    public SendResult sendMessage(long chatId, byte context, byte[] body, boolean isMedia, boolean viewOnce, boolean autoRotate) {
        ensureInitialized(0);
        ChatState st = chat(chatId);
        if (st.protocolVersion < 2) {
            return SendResult.fail("chat_not_on_v2");
        }
        long now = clock.nowSeconds();
        EpochState ep = activeSendEpoch(st, now);
        List<String> rotPackets = null;
        if (ep == null || ep.sendChain.nextIndex >= EPOCH_ROTATE_MESSAGES
                || now - ep.createdAt >= EPOCH_ROTATE_SECONDS) {
            if (autoRotate) {
                RotateResult rr = rotateEpoch(chatId, true);
                if (rr.ok) {
                    rotPackets = rr.packets;
                    ep = activeSendEpoch(st, now);
                }
            }
        }
        if (ep == null) {
            return SendResult.fail("no_sendable_epoch");
        }
        if (ep.sendChain.nextIndex >= SpiderV2Codec.MAX_CHAIN_INDEX) {
            return SendResult.fail("chain_exhausted");
        }

        int i = ep.sendChain.nextIndex;
        byte[] oldCk = ep.sendChain.chainKey;
        byte[] mk = SpiderV2Codec.deriveMsgKey(oldCk, chatId, ep.epochId, ep.myIdx, i);
        byte[] nextCk = SpiderV2Codec.deriveNextChainKey(oldCk, chatId, ep.epochId, ep.myIdx, i);

        SpiderV2Codec.Member me = ep.members.get(ep.myIdx);
        SpiderV2Codec.SealedMessage sealed = SpiderV2Codec.sealMessageV2(
                mk, device.ed25519Priv, context, chatId, ep.epochId, ep.epochSeq, ep.membersHash,
                me, ep.myIdx, i, body, isMedia, true, null);

        // Step A (BEFORE network): commit advanced sendChain + erase oldCk; park mk in pendingArchiveKeys until archive confirms.
        ep.sendChain.nextIndex = i + 1;
        ep.sendChain.chainKey = nextCk;
        Arrays.fill(oldCk, (byte) 0);
        putConsumedIndex(ep, ep.myIdx + ":" + i, SpiderControl.toHex(sealed.wireId));
        if (!viewOnce) {
            ep.pendingArchiveKeys.put(ep.myIdx + ":" + i,
                    new StoredMsgKey(ep.myIdx, i, mk.clone(), sealed.wireId, now));
        }
        storage.saveChatState(chatId, "pre_send_advance", encodeChatState(st));

        // Step B: durable write to encrypted archive (skipped for view-once).
        boolean archived = viewOnce || archive.putDurable(new ArchiveEntry(
                sealed.wireId, chatId, device.ownerUid, device.deviceId, now, body, isMedia, sealed.v2Auth));

        // Step C: erase mk ONLY after confirmed archive write (or viewOnce).
        if (archived) {
            StoredMsgKey parked = ep.pendingArchiveKeys.remove(ep.myIdx + ":" + i);
            if (parked != null) {
                Arrays.fill(parked.msgKey, (byte) 0);
            }
            Arrays.fill(mk, (byte) 0);
            storage.saveChatState(chatId, "post_send_erase_mk", encodeChatState(st));
        } else {
            Arrays.fill(mk, (byte) 0);
        }

        boolean needRot = ep.sendChain.nextIndex >= EPOCH_ROTATE_MESSAGES;
        return new SendResult(true, null, sealed.wire, sealed.wireId, ep.epochId.clone(),
                ep.myIdx, i, sealed.v2Auth, archived, needRot, rotPackets);
    }

    public RecvResult receiveMessage(long chatId, byte expectedContext, String wire, long transportSenderUid, boolean viewOnce) {
        ensureInitialized(0);
        if (wire == null || wire.isEmpty()) {
            return RecvResult.of(RecvStatus.MALFORMED);
        }
        byte[] wireId = SpiderRelayCodec.wireIdBytes(wire);

        // 1. Archive-first lookup: erased keys never break already-archived messages.
        ArchiveEntry cached = archive.get(wireId);
        if (cached != null && cached.chatId == chatId) {
            cleanupArchivedPendingKey(chatId, wireId);
            return new RecvResult(RecvStatus.FROM_ARCHIVE, cached.body, cached.isMedia,
                    cached.senderUserId, cached.senderDeviceId, null, -1, cached.v2Auth,
                    false, false, false, false);
        }

        ChatState st = chat(chatId);
        int kind = SpiderCodec.kind(wire);
        if (kind == SpiderCodec.VERSION) {
            if (st.protocolVersion >= 2) {
                return RecvResult.of(RecvStatus.DOWNGRADE_REJECTED);
            }
            return RecvResult.of(RecvStatus.MALFORMED);
        }
        if (kind != SpiderV2Codec.VERSION_MSG_V2) {
            return RecvResult.of(RecvStatus.MALFORMED);
        }

        SpiderV2Codec.ParsedMessageV2 parsed = SpiderV2Codec.parseMessageV2(wire);
        if (parsed == null) {
            return RecvResult.of(RecvStatus.MALFORMED);
        }
        String epHex = SpiderControl.toHex(parsed.epochId);
        EpochState ep = st.epochs.get(epHex);
        if (ep == null) {
            if (st.seenEpochIds.containsKey(epHex)) {
                return RecvResult.of(RecvStatus.EXPIRED_KEY);
            }
            return RecvResult.of(RecvStatus.UNKNOWN_EPOCH);
        }
        if (parsed.senderIdx < 0 || parsed.senderIdx >= ep.members.size()) {
            return RecvResult.of(RecvStatus.MALFORMED);
        }
        SpiderV2Codec.Member sender = ep.members.get(parsed.senderIdx);
        if (transportSenderUid > 0 && sender.userId != transportSenderUid) {
            return RecvResult.of(RecvStatus.INVALID_SIGNATURE);
        }

        long now = clock.nowSeconds();
        String keySlot = parsed.senderIdx + ":" + parsed.msgIndex;

        // Snapshot rollback detection: if we observe our own message with msgIndex >= sendChain.nextIndex!
        boolean rollbackDetected = false;
        if (parsed.senderIdx == ep.myIdx && parsed.msgIndex >= ep.sendChain.nextIndex) {
            rollbackDetected = true;
        }

        // Resolve candidate message key WITHOUT mutating durable state!
        byte[] candidateMk = null;
        boolean fromPendingArchive = false;
        boolean fromSkipped = false;
        byte[] nextCkCandidate = null;
        List<StoredMsgKey> newSkipped = null;
        int jump = 0;

        ChainState recvChain = ep.recvChains.get(parsed.senderIdx);
        if (recvChain == null) {
            return RecvResult.of(RecvStatus.MALFORMED);
        }

        StoredMsgKey pendingArc = ep.pendingArchiveKeys.get(keySlot);
        if (pendingArc != null) {
            candidateMk = pendingArc.msgKey.clone();
            fromPendingArchive = true;
        } else {
            StoredMsgKey skipped = ep.skippedKeys.get(keySlot);
            if (skipped != null) {
                candidateMk = skipped.msgKey.clone();
                fromSkipped = true;
            } else if (parsed.msgIndex < recvChain.nextIndex) {
                String existingWireHex = ep.consumedIndices.get(keySlot);
                boolean dupAnomaly = existingWireHex != null && !existingWireHex.equals(SpiderControl.toHex(wireId));
                return new RecvResult(RecvStatus.KEY_ERASED, null, false, sender.userId, sender.deviceId,
                        parsed.epochId, parsed.msgIndex, null, false, dupAnomaly, rollbackDetected, dupAnomaly);
            } else {
                jump = parsed.msgIndex - recvChain.nextIndex;
                if (jump > MAX_SKIP_AHEAD) {
                    return RecvResult.of(RecvStatus.SKIP_LIMIT_EXCEEDED);
                }
                if (jump > BAD_JUMP_THRESHOLD) {
                    if (now - recvChain.badJumpWindowAt > 60) {
                        recvChain.badJumpWindowAt = now;
                        recvChain.badJumpCount = 0;
                    }
                    if (recvChain.badJumpCount >= BAD_JUMP_LIMIT_PER_MIN) {
                        return RecvResult.of(RecvStatus.RATE_LIMITED);
                    }
                }
                byte[] tmpCk = recvChain.chainKey.clone();
                newSkipped = jump > 0 ? new ArrayList<>(Math.min(jump, MAX_STORED_SKIPPED_PER_CHAIN)) : Collections.emptyList();
                for (int idx = recvChain.nextIndex; idx < parsed.msgIndex; idx++) {
                    byte[] skMk = SpiderV2Codec.deriveMsgKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, idx);
                    byte[] next = SpiderV2Codec.deriveNextChainKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, idx);
                    Arrays.fill(tmpCk, (byte) 0);
                    tmpCk = next;
                    newSkipped.add(new StoredMsgKey(parsed.senderIdx, idx, skMk, null, now));
                }
                candidateMk = SpiderV2Codec.deriveMsgKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, parsed.msgIndex);
                nextCkCandidate = SpiderV2Codec.deriveNextChainKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, parsed.msgIndex);
                Arrays.fill(tmpCk, (byte) 0);
            }
        }

        // Verify BOTH AEAD and Ed25519 BEFORE touching any chain or erasing any key!
        SpiderV2Codec.OpenedMessageV2 opened = SpiderV2Codec.openMessageV2(
                parsed, candidateMk, expectedContext, chatId, ep.epochSeq, ep.membersHash, sender);
        if (opened.status != SpiderV2Codec.OpenStatus.OK) {
            Arrays.fill(candidateMk, (byte) 0);
            if (nextCkCandidate != null) Arrays.fill(nextCkCandidate, (byte) 0);
            if (newSkipped != null) {
                for (StoredMsgKey sm : newSkipped) Arrays.fill(sm.msgKey, (byte) 0);
            }
            if (opened.status == SpiderV2Codec.OpenStatus.DECRYPT_FAILED && jump > BAD_JUMP_THRESHOLD) {
                recvChain.badJumpCount++;
                recvChain.badJumpWindowAt = now;
            }
            return new RecvResult(
                    opened.status == SpiderV2Codec.OpenStatus.INVALID_SIGNATURE
                            ? RecvStatus.INVALID_SIGNATURE
                            : RecvStatus.DECRYPT_FAILED,
                    null, false, sender.userId, sender.deviceId, parsed.epochId, parsed.msgIndex,
                    null, false, false, false, false);
        }

        // Both AEAD and Ed25519 verified!
        // Step D: Durable write to archive FIRST (unless view-once).
        boolean archived = viewOnce || archive.putDurable(new ArchiveEntry(
                wireId, chatId, sender.userId, sender.deviceId, now, opened.body, opened.isMedia, opened.v2Auth));

        // Step E: Advance chain & erase mk ONLY if archived (or viewOnce); otherwise park mk in pendingArchiveKeys.
        if (fromPendingArchive) {
            if (archived) {
                StoredMsgKey removed = ep.pendingArchiveKeys.remove(keySlot);
                if (removed != null) Arrays.fill(removed.msgKey, (byte) 0);
            }
        } else if (fromSkipped) {
            StoredMsgKey removed = ep.skippedKeys.remove(keySlot);
            if (removed != null) Arrays.fill(removed.msgKey, (byte) 0);
            if (!archived) {
                ep.pendingArchiveKeys.put(keySlot, new StoredMsgKey(parsed.senderIdx, parsed.msgIndex, candidateMk.clone(), wireId, now));
            }
        } else {
            // Advance recvChain & store skipped keys
            Arrays.fill(recvChain.chainKey, (byte) 0);
            recvChain.chainKey = nextCkCandidate;
            recvChain.nextIndex = parsed.msgIndex + 1;
            recvChain.badJumpCount = 0;
            for (StoredMsgKey sm : newSkipped) {
                ep.skippedKeys.put(sm.key(), sm);
            }
            enforceSkippedLimits(ep, parsed.senderIdx);
            if (!archived) {
                ep.pendingArchiveKeys.put(keySlot, new StoredMsgKey(parsed.senderIdx, parsed.msgIndex, candidateMk.clone(), wireId, now));
            }
        }

        // If snapshot rollback on our own chain was observed, leapfrog sendChain past the seen index!
        if (rollbackDetected) {
            byte[] tmpSend = ep.sendChain.chainKey.clone();
            for (int sIdx = ep.sendChain.nextIndex; sIdx <= parsed.msgIndex; sIdx++) {
                byte[] nextS = SpiderV2Codec.deriveNextChainKey(tmpSend, chatId, ep.epochId, ep.myIdx, sIdx);
                Arrays.fill(tmpSend, (byte) 0);
                tmpSend = nextS;
            }
            Arrays.fill(ep.sendChain.chainKey, (byte) 0);
            ep.sendChain.chainKey = tmpSend;
            ep.sendChain.nextIndex = parsed.msgIndex + 1;
        }

        putConsumedIndex(ep, keySlot, SpiderControl.toHex(wireId));
        Arrays.fill(candidateMk, (byte) 0);
        storage.saveChatState(chatId, archived ? "post_recv_erase_mk" : "post_recv_archive_failed", encodeChatState(st));

        return new RecvResult(RecvStatus.OK, opened.body, opened.isMedia, sender.userId, sender.deviceId,
                parsed.epochId, parsed.msgIndex, opened.v2Auth, !archived, rollbackDetected, rollbackDetected, false);
    }

    // ---- Service messages (drafts & voice calls) ------------------------------------------------

    public String sealDraft(long chatId, byte[] body) {
        ensureInitialized(0);
        ChatState st = chat(chatId);
        EpochState ep = activeSendEpoch(st, clock.nowSeconds());
        if (ep == null) return null;
        return SpiderV2Codec.sealServiceV2(ep.draftKey, SpiderCodec.CONTEXT_DRAFT, ep.epochId, chatId, device.ownerUid, body, true, null);
    }

    public byte[] openDraft(long chatId, String wire) {
        ensureInitialized(0);
        byte[] epId = SpiderV2Codec.peekServiceEpochId(wire);
        if (epId == null) return null;
        EpochState ep = chat(chatId).epochs.get(SpiderControl.toHex(epId));
        if (ep == null) return null;
        return SpiderV2Codec.openServiceV2(wire, ep.draftKey, SpiderCodec.CONTEXT_DRAFT, ep.epochId, chatId, device.ownerUid);
    }

    public String sealCallMessage(long chatId, long callScope, long senderId, byte[] body) {
        ensureInitialized(0);
        EpochState ep = activeSendEpoch(chat(chatId), clock.nowSeconds());
        if (ep == null) return null;
        return SpiderV2Codec.sealServiceV2(ep.callKey, SpiderCodec.CONTEXT_CALL, ep.epochId, callScope, senderId, body, true, null);
    }

    public byte[] openCallMessage(long chatId, long callScope, long senderId, String wire) {
        ensureInitialized(0);
        byte[] epId = SpiderV2Codec.peekServiceEpochId(wire);
        if (epId == null) return null;
        EpochState ep = chat(chatId).epochs.get(SpiderControl.toHex(epId));
        if (ep == null) return null;
        return SpiderV2Codec.openServiceV2(wire, ep.callKey, SpiderCodec.CONTEXT_CALL, ep.epochId, callScope, senderId);
    }

    // ---- Maintenance: epoch pruning, pending-archive cleanup, legacy v1 pruning -----------------

    public boolean maintenance(long chatId) {
        ensureInitialized(0);
        ChatState st = chat(chatId);
        long now = clock.nowSeconds();
        boolean changed = false;

        // 1. Reclaim any pendingArchiveKeys whose message is now confirmed in archive
        for (EpochState ep : st.epochs.values()) {
            for (Iterator<Map.Entry<String, StoredMsgKey>> it = ep.pendingArchiveKeys.entrySet().iterator(); it.hasNext(); ) {
                StoredMsgKey sm = it.next().getValue();
                boolean inArchive = sm.wireId != null && archive.get(sm.wireId) != null;
                boolean expired = now - sm.createdAt > EPOCH_KEEP_SECONDS;
                if (inArchive || expired) {
                    Arrays.fill(sm.msgKey, (byte) 0);
                    it.remove();
                    changed = true;
                }
            }
            for (Iterator<Map.Entry<String, StoredMsgKey>> it = ep.skippedKeys.entrySet().iterator(); it.hasNext(); ) {
                StoredMsgKey sm = it.next().getValue();
                if (now - sm.createdAt > EPOCH_KEEP_SECONDS) {
                    Arrays.fill(sm.msgKey, (byte) 0);
                    it.remove();
                    changed = true;
                }
            }
        }

        // 2. Erase superseded epochs older than 30 days (keep the active send epoch!)
        EpochState active = activeSendEpoch(st, now);
        String activeHex = active == null ? null : active.epochIdHex();
        for (Iterator<Map.Entry<String, EpochState>> it = st.epochs.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, EpochState> e = it.next();
            EpochState ep = e.getValue();
            if (e.getKey().equals(activeHex)) continue;
            long ref = ep.supersededAt > 0 ? ep.supersededAt : ep.createdAt;
            if (now - ref > EPOCH_KEEP_SECONDS) {
                wipeEpochMemory(ep);
                it.remove();
                changed = true;
            }
        }

        // 3. Prune very old seenEpochIds only beyond 45 days AND keeping at least 512 newest
        if (st.seenEpochIds.size() > MIN_SEEN_EPOCHS_KEPT) {
            List<Map.Entry<String, Long>> entries = new ArrayList<>(st.seenEpochIds.entrySet());
            entries.sort(Comparator.comparingLong(Map.Entry::getValue));
            int removable = st.seenEpochIds.size() - MIN_SEEN_EPOCHS_KEPT;
            for (int i = 0; i < entries.size() && removable > 0; i++) {
                if (now - entries.get(i).getValue() > SEEN_EPOCHS_KEEP_SECONDS && !st.epochs.containsKey(entries.get(i).getKey())) {
                    st.seenEpochIds.remove(entries.get(i).getKey());
                    removable--;
                    changed = true;
                }
            }
        }

        if (changed) {
            storage.saveChatState(chatId, "epoch_prune", encodeChatState(st));
        }
        if (maybePruneLegacyV1Keys(chatId)) {
            changed = true;
        }
        return changed;
    }

    public EpochState activeSendEpoch(long chatId) {
        return activeSendEpoch(chat(chatId), clock.nowSeconds());
    }

    // ---- Internal helpers -----------------------------------------------------------------------

    private void cleanupArchivedPendingKey(long chatId, byte[] wireId) {
        ChatState st = chat(chatId);
        boolean changed = false;
        for (EpochState ep : st.epochs.values()) {
            for (Iterator<Map.Entry<String, StoredMsgKey>> it = ep.pendingArchiveKeys.entrySet().iterator(); it.hasNext(); ) {
                StoredMsgKey sm = it.next().getValue();
                if (sm.wireId != null && SpiderCrypto.constantTimeEquals(sm.wireId, wireId)) {
                    Arrays.fill(sm.msgKey, (byte) 0);
                    it.remove();
                    changed = true;
                }
            }
        }
        if (changed) {
            storage.saveChatState(chatId, "cleanup_archived_mk", encodeChatState(st));
        }
    }

    private EpochState buildEpochState(long chatId, byte[] epochId, int epochSeq, long createdAt,
                                       long creatorUid, long creatorDid, byte[] membersHash,
                                       List<SpiderV2Codec.Member> canonical, byte[] epochSecret, boolean readOnly) {
        int myIdx = findMemberIndex(canonical, device.ownerUid, device.deviceId, device.ed25519Pub);
        if (myIdx < 0) {
            throw new IllegalStateException("self not present in D");
        }
        EpochState ep = new EpochState();
        ep.epochId = epochId.clone();
        ep.epochSeq = epochSeq;
        ep.createdAt = createdAt;
        ep.supersededAt = 0;
        ep.creatorUserId = creatorUid;
        ep.creatorDeviceId = creatorDid;
        ep.membersHash = membersHash.clone();
        ep.members.addAll(canonical);
        ep.readOnly = readOnly;
        ep.myIdx = myIdx;
        for (int idx = 0; idx < canonical.size(); idx++) {
            byte[] ck0 = SpiderV2Codec.deriveChainKey0(epochSecret, chatId, epochId, epochSeq, membersHash, canonical.get(idx), idx);
            if (idx == myIdx) {
                ep.sendChain = new ChainState(0, ck0.clone());
            }
            ep.recvChains.put(idx, new ChainState(0, ck0));
        }
        SpiderV2Codec.ServiceKeys svc = SpiderV2Codec.deriveServiceKeys(epochSecret, chatId, epochId);
        ep.relayKey = svc.relayKey;
        ep.relayItemKey = svc.relayItemKey;
        ep.draftKey = svc.draftKey;
        ep.callKey = svc.callKey;
        return ep;
    }

    private void installEpochLocked(ChatState st, EpochState ep, long now) {
        String epHex = ep.epochIdHex();
        st.seenEpochIds.put(epHex, now);
        st.epochs.put(epHex, ep);
        if (ep.epochSeq > st.maxEpochSeq) {
            st.maxEpochSeq = ep.epochSeq;
        }
        EpochState winner = activeSendEpoch(st, now);
        String winnerHex = winner == null ? null : winner.epochIdHex();
        for (EpochState other : st.epochs.values()) {
            if (other.epochIdHex().equals(winnerHex)) {
                other.supersededAt = 0;
            } else if (other.supersededAt == 0) {
                other.supersededAt = now;
            }
        }
    }

    private static EpochState activeSendEpoch(ChatState st, long now) {
        EpochState best = null;
        for (EpochState ep : st.epochs.values()) {
            if (ep.readOnly || ep.sendChain == null) continue;
            if (best == null || compareEpochs(ep, best, now) > 0) {
                best = ep;
            }
        }
        return best;
    }

    /** Deterministic ordering: (epochSeq, min(createdAt, now + 600), epochId_unsigned). */
    public static int compareEpochs(EpochState a, EpochState b, long now) {
        int c = Integer.compare(a.epochSeq, b.epochSeq);
        if (c != 0) return c;
        long ca = Math.min(a.createdAt, now + MAX_CLOCK_SKEW_SECONDS);
        long cb = Math.min(b.createdAt, now + MAX_CLOCK_SKEW_SECONDS);
        c = Long.compare(ca, cb);
        if (c != 0) return c;
        return SpiderV2Codec.compareEpochIdUnsigned(a.epochId, b.epochId);
    }

    private static boolean isInActiveEpoch(ChatState st, long userId, long deviceId) {
        for (EpochState ep : st.epochs.values()) {
            if (ep.supersededAt != 0) continue;
            for (SpiderV2Codec.Member m : ep.members) {
                if (m.userId == userId && m.deviceId == deviceId) return true;
            }
        }
        return false;
    }

    private static int findMemberIndex(List<SpiderV2Codec.Member> members, long uid, long did, byte[] ed) {
        for (int i = 0; i < members.size(); i++) {
            SpiderV2Codec.Member m = members.get(i);
            if (m.userId == uid && m.deviceId == did && SpiderCrypto.constantTimeEquals(m.ed25519Pub, ed)) {
                return i;
            }
        }
        return -1;
    }

    private static void putConsumedIndex(EpochState ep, String slotKey, String wireHex) {
        ep.consumedIndices.put(slotKey, wireHex);
        if (ep.consumedIndices.size() > MAX_CONSUMED_PER_EPOCH) {
            Iterator<String> it = ep.consumedIndices.keySet().iterator();
            while (ep.consumedIndices.size() > MAX_CONSUMED_PER_EPOCH && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
    }

    private static void enforceSkippedLimits(EpochState ep, int senderIdx) {
        // Per-chain limit (2048): evict lowest msgIndex first
        List<StoredMsgKey> chainEntries = new ArrayList<>();
        for (StoredMsgKey sm : ep.skippedKeys.values()) {
            if (sm.senderIdx == senderIdx) {
                chainEntries.add(sm);
            }
        }
        if (chainEntries.size() > MAX_STORED_SKIPPED_PER_CHAIN) {
            chainEntries.sort(Comparator.comparingInt(a -> a.msgIndex));
            int toDrop = chainEntries.size() - MAX_STORED_SKIPPED_PER_CHAIN;
            for (int i = 0; i < toDrop; i++) {
                StoredMsgKey sm = chainEntries.get(i);
                Arrays.fill(sm.msgKey, (byte) 0);
                ep.skippedKeys.remove(sm.key());
            }
        }
        // Per-chat limit (8192): evict oldest createdAt first
        if (ep.skippedKeys.size() > MAX_STORED_SKIPPED_PER_CHAT) {
            List<StoredMsgKey> all = new ArrayList<>(ep.skippedKeys.values());
            all.sort((a, b) -> {
                int c = Long.compare(a.createdAt, b.createdAt);
                return c != 0 ? c : Integer.compare(a.msgIndex, b.msgIndex);
            });
            int toDrop = ep.skippedKeys.size() - MAX_STORED_SKIPPED_PER_CHAT;
            for (int i = 0; i < toDrop; i++) {
                StoredMsgKey sm = all.get(i);
                Arrays.fill(sm.msgKey, (byte) 0);
                ep.skippedKeys.remove(sm.key());
            }
        }
    }

    private static void pruneRotationTimestamps(ChatState st, long now) {
        st.rotationTimestamps.removeIf(ts -> now - ts > 86400L);
    }

    private static void wipeEpochMemory(EpochState ep) {
        if (ep.sendChain != null && ep.sendChain.chainKey != null) {
            Arrays.fill(ep.sendChain.chainKey, (byte) 0);
        }
        for (ChainState cs : ep.recvChains.values()) {
            if (cs.chainKey != null) Arrays.fill(cs.chainKey, (byte) 0);
        }
        for (StoredMsgKey sm : ep.skippedKeys.values()) Arrays.fill(sm.msgKey, (byte) 0);
        for (StoredMsgKey sm : ep.pendingArchiveKeys.values()) Arrays.fill(sm.msgKey, (byte) 0);
        if (ep.relayKey != null) Arrays.fill(ep.relayKey, (byte) 0);
        if (ep.relayItemKey != null) Arrays.fill(ep.relayItemKey, (byte) 0);
        if (ep.draftKey != null) Arrays.fill(ep.draftKey, (byte) 0);
        if (ep.callKey != null) Arrays.fill(ep.callKey, (byte) 0);
    }

    private static PeerDevice copyPeer(PeerDevice p) {
        PeerDevice c = new PeerDevice();
        c.userId = p.userId;
        c.deviceId = p.deviceId;
        c.ed25519Pub = p.ed25519Pub == null ? null : p.ed25519Pub.clone();
        c.trusted = p.trusted;
        c.rejected = p.rejected;
        c.verified = p.verified;
        c.capsLevel = p.capsLevel;
        c.highestPreKeyId = p.highestPreKeyId;
        c.preKeyCreated = p.preKeyCreated;
        c.x25519Pub = p.x25519Pub == null ? null : p.x25519Pub.clone();
        c.mlkemPub = p.mlkemPub == null ? null : p.mlkemPub.clone();
        c.firstSeenAt = p.firstSeenAt;
        return c;
    }

    private SpiderV2Codec.PreKeySecret loadPreKeySecret(int preKeyId) {
        byte[] blob = storage.loadPreKey(preKeyId);
        return blob == null ? null : decodePreKeySecret(blob);
    }

    // ---- Compact cross-platform binary state codecs (identical in Java and TS) ------------------

    public static byte[] encodePreKeySecret(int preKeyId, byte[] xPriv, byte[] xPub, byte[] kemPriv, byte[] kemPub) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(STATE_MAGIC);
            out.writeByte(STATE_VERSION);
            out.writeInt(preKeyId);
            writeBytes(out, xPriv);
            writeBytes(out, xPub);
            writeBytes(out, kemPriv);
            writeBytes(out, kemPub);
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static SpiderV2Codec.PreKeySecret decodePreKeySecret(byte[] blob) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(blob));
            if (in.readInt() != STATE_MAGIC || in.readByte() != STATE_VERSION) return null;
            int id = in.readInt();
            byte[] xPriv = readBytes(in);
            byte[] xPub = readBytes(in);
            byte[] kemPriv = readBytes(in);
            byte[] kemPub = readBytes(in);
            return new SpiderV2Codec.PreKeySecret(id, xPriv, xPub, kemPriv, kemPub);
        } catch (IOException e) {
            return null;
        }
    }

    public static byte[] encodeDeviceState(DeviceState ds) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(STATE_MAGIC);
            out.writeByte(STATE_VERSION);
            out.writeLong(ds.ownerUid);
            out.writeLong(ds.deviceId);
            writeBytes(out, ds.ed25519Pub);
            writeBytes(out, ds.ed25519Priv);
            out.writeInt(ds.currentPreKeyId);
            out.writeLong(ds.lastOnlineAt);
            out.writeInt(ds.preKeys.size());
            for (PreKeyMeta pk : ds.preKeys.values()) {
                out.writeInt(pk.preKeyId);
                out.writeLong(pk.createdAt);
                out.writeLong(pk.replacedAt);
                writeBytes(out, pk.x25519Pub);
                writeBytes(out, pk.mlkemPub);
            }
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static DeviceState decodeDeviceState(byte[] raw) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
            if (in.readInt() != STATE_MAGIC || in.readByte() != STATE_VERSION) return null;
            DeviceState ds = new DeviceState();
            ds.ownerUid = in.readLong();
            ds.deviceId = in.readLong();
            ds.ed25519Pub = readBytes(in);
            ds.ed25519Priv = readBytes(in);
            ds.currentPreKeyId = in.readInt();
            ds.lastOnlineAt = in.readLong();
            int n = in.readInt();
            for (int i = 0; i < n; i++) {
                int id = in.readInt();
                long created = in.readLong();
                long replaced = in.readLong();
                byte[] xPub = readBytes(in);
                byte[] kemPub = readBytes(in);
                ds.preKeys.put(id, new PreKeyMeta(id, created, replaced, xPub, kemPub));
            }
            return ds;
        } catch (IOException e) {
            return null;
        }
    }

    public static byte[] encodeChatState(ChatState st) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(STATE_MAGIC);
            out.writeByte(STATE_VERSION);
            out.writeLong(st.chatId);
            out.writeInt(st.protocolVersion);
            out.writeLong(st.v2ReadySince);
            out.writeInt(st.maxEpochSeq);
            out.writeBoolean(st.confirmNewDevices);

            out.writeInt(st.seenEpochIds.size());
            for (Map.Entry<String, Long> e : st.seenEpochIds.entrySet()) {
                out.writeUTF(e.getKey());
                out.writeLong(e.getValue());
            }

            out.writeInt(st.knownDevices.size());
            for (PeerDevice p : st.knownDevices.values()) {
                out.writeLong(p.userId);
                out.writeLong(p.deviceId);
                writeBytes(out, p.ed25519Pub);
                out.writeBoolean(p.trusted);
                out.writeBoolean(p.rejected);
                out.writeBoolean(p.verified);
                out.writeInt(p.capsLevel);
                out.writeInt(p.highestPreKeyId);
                out.writeLong(p.preKeyCreated);
                writeBytes(out, p.x25519Pub);
                writeBytes(out, p.mlkemPub);
                out.writeLong(p.firstSeenAt);
            }

            out.writeInt(st.epochs.size());
            for (EpochState ep : st.epochs.values()) {
                writeBytes(out, ep.epochId);
                out.writeInt(ep.epochSeq);
                out.writeLong(ep.createdAt);
                out.writeLong(ep.supersededAt);
                out.writeLong(ep.creatorUserId);
                out.writeLong(ep.creatorDeviceId);
                writeBytes(out, ep.membersHash);
                out.writeInt(ep.members.size());
                for (SpiderV2Codec.Member m : ep.members) {
                    out.writeLong(m.userId);
                    out.writeLong(m.deviceId);
                    writeBytes(out, m.ed25519Pub);
                }
                out.writeBoolean(ep.readOnly);
                out.writeInt(ep.myIdx);
                out.writeInt(ep.sendChain.nextIndex);
                writeBytes(out, ep.sendChain.chainKey);
                out.writeInt(ep.recvChains.size());
                for (Map.Entry<Integer, ChainState> rc : ep.recvChains.entrySet()) {
                    out.writeInt(rc.getKey());
                    out.writeInt(rc.getValue().nextIndex);
                    writeBytes(out, rc.getValue().chainKey);
                }
                writeStoredKeys(out, ep.skippedKeys);
                writeStoredKeys(out, ep.pendingArchiveKeys);
                out.writeInt(ep.consumedIndices.size());
                for (Map.Entry<String, String> c : ep.consumedIndices.entrySet()) {
                    out.writeUTF(c.getKey());
                    out.writeUTF(c.getValue());
                }
                writeBytes(out, ep.relayKey);
                writeBytes(out, ep.relayItemKey);
                writeBytes(out, ep.draftKey);
                writeBytes(out, ep.callKey);
            }

            out.writeInt(st.rotationTimestamps.size());
            for (long ts : st.rotationTimestamps) out.writeLong(ts);

            out.writeInt(st.legacyV1Keys.size());
            for (Map.Entry<Integer, byte[]> lk : st.legacyV1Keys.entrySet()) {
                out.writeInt(lk.getKey());
                writeBytes(out, lk.getValue());
            }

            out.writeInt(st.pendingMembers.size());
            for (Map.Entry<String, List<SpiderV2Codec.Member>> pm : st.pendingMembers.entrySet()) {
                out.writeUTF(pm.getKey());
                out.writeInt(pm.getValue().size());
                for (SpiderV2Codec.Member m : pm.getValue()) {
                    out.writeLong(m.userId);
                    out.writeLong(m.deviceId);
                    writeBytes(out, m.ed25519Pub);
                }
            }
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static ChatState decodeChatState(byte[] raw) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
            if (in.readInt() != STATE_MAGIC || in.readByte() != STATE_VERSION) return null;
            ChatState st = new ChatState();
            st.chatId = in.readLong();
            st.protocolVersion = in.readInt();
            st.v2ReadySince = in.readLong();
            st.maxEpochSeq = in.readInt();
            st.confirmNewDevices = in.readBoolean();

            int seenN = in.readInt();
            for (int i = 0; i < seenN; i++) st.seenEpochIds.put(in.readUTF(), in.readLong());

            int devN = in.readInt();
            for (int i = 0; i < devN; i++) {
                PeerDevice p = new PeerDevice();
                p.userId = in.readLong();
                p.deviceId = in.readLong();
                p.ed25519Pub = readBytes(in);
                p.trusted = in.readBoolean();
                p.rejected = in.readBoolean();
                p.verified = in.readBoolean();
                p.capsLevel = in.readInt();
                p.highestPreKeyId = in.readInt();
                p.preKeyCreated = in.readLong();
                p.x25519Pub = readBytes(in);
                p.mlkemPub = readBytes(in);
                p.firstSeenAt = in.readLong();
                st.knownDevices.put(p.key(), p);
            }

            int epN = in.readInt();
            for (int i = 0; i < epN; i++) {
                EpochState ep = new EpochState();
                ep.epochId = readBytes(in);
                ep.epochSeq = in.readInt();
                ep.createdAt = in.readLong();
                ep.supersededAt = in.readLong();
                ep.creatorUserId = in.readLong();
                ep.creatorDeviceId = in.readLong();
                ep.membersHash = readBytes(in);
                int mN = in.readInt();
                for (int j = 0; j < mN; j++) {
                    ep.members.add(new SpiderV2Codec.Member(in.readLong(), in.readLong(), readBytes(in)));
                }
                ep.readOnly = in.readBoolean();
                ep.myIdx = in.readInt();
                ep.sendChain = new ChainState(in.readInt(), readBytes(in));
                int rcN = in.readInt();
                for (int j = 0; j < rcN; j++) {
                    int idx = in.readInt();
                    ep.recvChains.put(idx, new ChainState(in.readInt(), readBytes(in)));
                }
                readStoredKeys(in, ep.skippedKeys);
                readStoredKeys(in, ep.pendingArchiveKeys);
                int consN = in.readInt();
                for (int j = 0; j < consN; j++) ep.consumedIndices.put(in.readUTF(), in.readUTF());
                ep.relayKey = readBytes(in);
                ep.relayItemKey = readBytes(in);
                ep.draftKey = readBytes(in);
                ep.callKey = readBytes(in);
                st.epochs.put(ep.epochIdHex(), ep);
            }

            int rotN = in.readInt();
            for (int i = 0; i < rotN; i++) st.rotationTimestamps.add(in.readLong());

            int legN = in.readInt();
            for (int i = 0; i < legN; i++) st.legacyV1Keys.put(in.readInt(), readBytes(in));

            int pmN = in.readInt();
            for (int i = 0; i < pmN; i++) {
                String mh = in.readUTF();
                int mN = in.readInt();
                List<SpiderV2Codec.Member> list = new ArrayList<>(mN);
                for (int j = 0; j < mN; j++) {
                    list.add(new SpiderV2Codec.Member(in.readLong(), in.readLong(), readBytes(in)));
                }
                st.pendingMembers.put(mh, list);
            }
            return st;
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeStoredKeys(DataOutputStream out, Map<String, StoredMsgKey> map) throws IOException {
        out.writeInt(map.size());
        for (StoredMsgKey sm : map.values()) {
            out.writeInt(sm.senderIdx);
            out.writeInt(sm.msgIndex);
            writeBytes(out, sm.msgKey);
            writeBytes(out, sm.wireId);
            out.writeLong(sm.createdAt);
        }
    }

    private static void readStoredKeys(DataInputStream in, Map<String, StoredMsgKey> map) throws IOException {
        int n = in.readInt();
        for (int i = 0; i < n; i++) {
            StoredMsgKey sm = new StoredMsgKey(in.readInt(), in.readInt(), readBytes(in), readBytes(in), in.readLong());
            map.put(sm.key(), sm);
        }
    }

    private static void writeBytes(DataOutputStream out, byte[] b) throws IOException {
        if (b == null) {
            out.writeInt(-1);
            return;
        }
        out.writeInt(b.length);
        out.write(b);
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0) return null;
        byte[] out = new byte[len];
        in.readFully(out);
        return out;
    }
}
