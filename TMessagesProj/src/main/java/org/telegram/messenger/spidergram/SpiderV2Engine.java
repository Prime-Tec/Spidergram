package org.telegram.messenger.spidergram;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure, platform-agnostic v2 protocol state machine (Android/JVM).
 * Mirrors Desktop src/spidergram/v2/engine.ts 1:1 in behaviour, state transitions, and binary serialization.
 *
 * Security invariants enforced directly by the engine:
 *  - Own chain exists ONLY as sendChain (myIdx is never placed in recvChains).
 *  - Pre-keys are erased upon ACK of all active peers (+24h) and strictly within <=7d after rotate / <=14d from creation.
 *  - Skipped keys are stored row-by-row with capacity >= MAX_CHAIN_INDEX (no destructive eviction on reverse history load).
 *  - Active send epoch dynamically checks current peer trust (rejected/untrusted/removed devices never receive new sends).
 *  - Messages from rejected devices never get a trusted lock (existing archived messages remain untouched).
 *  - KEYS_V2 enforces creator membership in D and respects confirmNewDevices even before ANNOUNCE_V2.
 *  - Outgoing KEYS_V2 packets are committed atomically with the epoch (pendingKeyPackets) until confirmed sent.
 *  - Incoming KEYS_V2 expiry and seenEpochIds retention are measured relative to min(now, lastSyncedAt).
 *  - Legacy v1 messages in flight / in history still open while v1 keys exist; post-upgrade new v1 gets no trusted lock.
 *  - draftKey / callKey of superseded epochs expire in 24h / 1h (max 8d overall).
 *  - v2Auth verification checks the pinned Ed25519 key for (senderUserId, senderDeviceId).
 *  - v2 upgrade requires both CAPS_LEVEL_V2 and a valid pre-key for every active trusted peer.
 *  - viewOnce messages retain mk until explicit consumeViewOnce() (max 7d), never touching the archive.
 *  - All state + row-level epoch keys + archive writes commit atomically via Storage.commitBatch().
 */
public final class SpiderV2Engine {

    // ---- Protocol timing & bounds constants (matching src/spidergram/v2/engine.ts) --------------

    public static final long PREKEY_ROTATE_SECONDS = 7L * 86400L;
    public static final long PREKEY_KEEP_AFTER_ROTATE_SECONDS = 7L * 86400L;
    public static final long PREKEY_MAX_LIFETIME_SECONDS = 14L * 86400L;
    public static final long PREKEY_ACK_GRACE_SECONDS = 24L * 3600L;
    public static final long PREKEY_WAKEUP_GRACE_SECONDS = 24L * 3600L;

    public static final long EPOCH_ROTATE_SECONDS = 7L * 86400L;
    public static final int EPOCH_ROTATE_MESSAGES = 4096;
    public static final long EPOCH_KEEP_SECONDS = 30L * 86400L;

    public static final long DRAFT_KEY_KEEP_AFTER_SUPERSEDE_SECONDS = 24L * 3600L;
    public static final long CALL_KEY_KEEP_AFTER_SUPERSEDE_SECONDS = 3600L;
    public static final long SERVICE_KEY_MAX_LIFETIME_SECONDS = 8L * 86400L;

    public static final long VIEW_ONCE_MAX_KEEP_SECONDS = 7L * 86400L;
    public static final long V1_IN_FLIGHT_GRACE_SECONDS = 300L;

    public static final long SEEN_EPOCHS_KEEP_SECONDS = 45L * 86400L;
    public static final int MIN_SEEN_EPOCHS = 512;

    public static final int MAX_SKIP_AHEAD = SpiderV2Codec.MAX_CHAIN_INDEX;
    public static final int BAD_JUMP_THRESHOLD = 256;
    public static final int BAD_JUMP_LIMIT_PER_MIN = 5;
    public static final int MAX_EPOCH_SEQ_JUMP = 256;
    public static final long V2_UPGRADE_GRACE_SECONDS = 7L * 86400L;
    public static final long SILENT_DEVICE_PATIENCE_SECONDS = 10L * 86400L;
    public static final int MAX_ROTATIONS_PER_DAY = 8;
    public static final long MAX_CLOCK_SKEW_SECONDS = 600L;

    public static final byte KEY_KIND_SKIPPED = 1;
    public static final byte KEY_KIND_PENDING_ARCHIVE = 2;
    public static final byte KEY_KIND_VIEW_ONCE = 3;
    public static final byte KEY_KIND_CONSUMED = 4;

    private static final byte[] STATE_MAGIC = {'S', 'P', 'V', '2'};
    private static final byte STATE_VERSION = 2;
    private static final byte KIND_DEVICE = 1;
    private static final byte KIND_CHAT = 2;
    private static final byte KIND_PREKEY = 3;

    // ---- Unified transactional storage & archive interfaces -------------------------------------

    public enum Durability {
        FULL,
        NORMAL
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
        public final boolean legacyFormat;
        public final boolean trustedLock;

        public ArchiveEntry(byte[] wireId, long chatId, long senderUserId, long senderDeviceId,
                            long date, byte[] body, boolean isMedia, byte[] v2Auth,
                            boolean legacyFormat, boolean trustedLock) {
            this.wireId = wireId;
            this.chatId = chatId;
            this.senderUserId = senderUserId;
            this.senderDeviceId = senderDeviceId;
            this.date = date;
            this.body = body;
            this.isMedia = isMedia;
            this.v2Auth = v2Auth;
            this.legacyFormat = legacyFormat;
            this.trustedLock = trustedLock;
        }

        public ArchiveEntry copy() {
            return new ArchiveEntry(
                    wireId == null ? null : wireId.clone(), chatId, senderUserId, senderDeviceId, date,
                    body == null ? null : body.clone(), isMedia, v2Auth == null ? null : v2Auth.clone(),
                    legacyFormat, trustedLock);
        }
    }

    public static final class EpochKeyRow {
        public final long chatId;
        public final byte[] epochId;
        public final byte kind;
        public final int senderIdx;
        public final int msgIndex;
        public final byte[] msgKey;
        public final byte[] wireId;
        public final long createdAt;

        public EpochKeyRow(long chatId, byte[] epochId, byte kind, int senderIdx, int msgIndex,
                           byte[] msgKey, byte[] wireId, long createdAt) {
            this.chatId = chatId;
            this.epochId = epochId;
            this.kind = kind;
            this.senderIdx = senderIdx;
            this.msgIndex = msgIndex;
            this.msgKey = msgKey;
            this.wireId = wireId;
            this.createdAt = createdAt;
        }

        public EpochKeyRow copy() {
            return new EpochKeyRow(
                    chatId, epochId.clone(), kind, senderIdx, msgIndex,
                    msgKey == null ? null : msgKey.clone(),
                    wireId == null ? null : wireId.clone(),
                    createdAt);
        }
    }

    public enum WriteOpType {
        SAVE_DEVICE_META,
        SAVE_PREKEY,
        DELETE_PREKEY,
        SAVE_CHAT_META,
        PUT_EPOCH_KEY,
        DELETE_EPOCH_KEY,
        DELETE_ALL_EPOCH_KEYS,
        PUT_ARCHIVE
    }

    public static final class WriteOp {
        public final WriteOpType type;
        public final long chatId;
        public final int preKeyId;
        public final byte[] data;
        public final byte[] epochId;
        public final byte kind;
        public final int senderIdx;
        public final int msgIndex;
        public final EpochKeyRow row;
        public final ArchiveEntry archiveEntry;

        private WriteOp(WriteOpType type, long chatId, int preKeyId, byte[] data, byte[] epochId,
                        byte kind, int senderIdx, int msgIndex, EpochKeyRow row, ArchiveEntry archiveEntry) {
            this.type = type;
            this.chatId = chatId;
            this.preKeyId = preKeyId;
            this.data = data;
            this.epochId = epochId;
            this.kind = kind;
            this.senderIdx = senderIdx;
            this.msgIndex = msgIndex;
            this.row = row;
            this.archiveEntry = archiveEntry;
        }

        public static WriteOp saveDeviceMeta(byte[] data) {
            return new WriteOp(WriteOpType.SAVE_DEVICE_META, 0L, 0, data, null, (byte) 0, 0, 0, null, null);
        }

        public static WriteOp savePreKey(int preKeyId, byte[] blob) {
            return new WriteOp(WriteOpType.SAVE_PREKEY, 0L, preKeyId, blob, null, (byte) 0, 0, 0, null, null);
        }

        public static WriteOp deletePreKey(int preKeyId) {
            return new WriteOp(WriteOpType.DELETE_PREKEY, 0L, preKeyId, null, null, (byte) 0, 0, 0, null, null);
        }

        public static WriteOp saveChatMeta(long chatId, byte[] data) {
            return new WriteOp(WriteOpType.SAVE_CHAT_META, chatId, 0, data, null, (byte) 0, 0, 0, null, null);
        }

        public static WriteOp putEpochKey(EpochKeyRow row) {
            return new WriteOp(WriteOpType.PUT_EPOCH_KEY, row.chatId, 0, null, row.epochId, row.kind, row.senderIdx, row.msgIndex, row, null);
        }

        public static WriteOp deleteEpochKey(long chatId, byte[] epochId, byte kind, int senderIdx, int msgIndex) {
            return new WriteOp(WriteOpType.DELETE_EPOCH_KEY, chatId, 0, null, epochId, kind, senderIdx, msgIndex, null, null);
        }

        public static WriteOp deleteAllEpochKeys(long chatId, byte[] epochId) {
            return new WriteOp(WriteOpType.DELETE_ALL_EPOCH_KEYS, chatId, 0, null, epochId, (byte) 0, 0, 0, null, null);
        }

        public static WriteOp putArchive(ArchiveEntry entry) {
            return new WriteOp(WriteOpType.PUT_ARCHIVE, entry.chatId, 0, null, null, (byte) 0, 0, 0, null, entry);
        }
    }

    /**
     * Single transactional storage + archive interface backed by SQLite (secure_delete=ON)
     * in Android or an in-memory implementation in tests/simulation.
     */
    public interface Storage {
        byte[] loadDeviceMeta();
        byte[] loadPreKey(int preKeyId);
        byte[] loadChatMeta(long chatId);
        List<Long> listChatIds();
        EpochKeyRow getEpochKey(long chatId, byte[] epochId, byte kind, int senderIdx, int msgIndex);
        EpochKeyRow findEpochKeyByWireId(long chatId, byte kind, byte[] wireId);
        List<EpochKeyRow> listEpochKeys(long chatId, byte[] epochIdOrNull, byte kindOrZero);
        ArchiveEntry getArchive(byte[] wireId);
        boolean isDialogBackfillComplete(long chatId);
        boolean commitBatch(String stage, Durability durability, List<WriteOp> ops);
    }

    public interface Clock {
        long nowSeconds();
    }

    // ---- State data structures ------------------------------------------------------------------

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
        public final long ownerUid;
        public final long deviceId;
        public final byte[] ed25519Pub;
        public final byte[] ed25519Priv;
        public int currentPreKeyId;
        public long lastSyncedAt;
        public final Map<Integer, PreKeyMeta> preKeys = new HashMap<>();

        public DeviceState(long ownerUid, long deviceId, byte[] ed25519Pub, byte[] ed25519Priv,
                           int currentPreKeyId, long lastSyncedAt) {
            this.ownerUid = ownerUid;
            this.deviceId = deviceId;
            this.ed25519Pub = ed25519Pub;
            this.ed25519Priv = ed25519Priv;
            this.currentPreKeyId = currentPreKeyId;
            this.lastSyncedAt = lastSyncedAt;
        }
    }

    public static final class PeerDevice {
        public final long userId;
        public final long deviceId;
        public final byte[] ed25519Pub;
        public boolean trusted;
        public boolean rejected;
        public long rejectedAt;
        public boolean verified;
        public int capsLevel;
        public int highestPreKeyId;
        public long preKeyCreated;
        public byte[] x25519Pub;
        public byte[] mlkemPub;
        public int ackedMyPreKeyId;
        public final long firstSeenAt;

        public PeerDevice(long userId, long deviceId, byte[] ed25519Pub, boolean trusted, boolean rejected,
                          long rejectedAt, boolean verified, int capsLevel, int highestPreKeyId,
                          long preKeyCreated, byte[] x25519Pub, byte[] mlkemPub, int ackedMyPreKeyId, long firstSeenAt) {
            this.userId = userId;
            this.deviceId = deviceId;
            this.ed25519Pub = ed25519Pub;
            this.trusted = trusted;
            this.rejected = rejected;
            this.rejectedAt = rejectedAt;
            this.verified = verified;
            this.capsLevel = capsLevel;
            this.highestPreKeyId = highestPreKeyId;
            this.preKeyCreated = preKeyCreated;
            this.x25519Pub = x25519Pub;
            this.mlkemPub = mlkemPub;
            this.ackedMyPreKeyId = ackedMyPreKeyId;
            this.firstSeenAt = firstSeenAt;
        }

        public String key() {
            return peerKey(userId, deviceId);
        }
    }

    public static final class ChainState {
        public int nextIndex;
        public byte[] chainKey;
        public int badJumpCount;
        public long badJumpWindowAt;

        public ChainState(int nextIndex, byte[] chainKey, int badJumpCount, long badJumpWindowAt) {
            this.nextIndex = nextIndex;
            this.chainKey = chainKey;
            this.badJumpCount = badJumpCount;
            this.badJumpWindowAt = badJumpWindowAt;
        }
    }

    public static final class EpochState {
        public final byte[] epochId;
        public final int epochSeq;
        public final long createdAt;
        public final long installedAt;
        public long supersededAt;
        public final long creatorUserId;
        public final long creatorDeviceId;
        public final byte[] membersHash;
        public final List<SpiderV2Codec.Member> members;
        public boolean readOnly;
        public final int myIdx;
        public final ChainState sendChain;
        /** Strictly for peer indices idx != myIdx. Own chain NEVER resides here. */
        public final Map<Integer, ChainState> recvChains = new HashMap<>();
        public final byte[] relayKey;
        public final byte[] relayItemKey;
        public byte[] draftKey;
        public byte[] callKey;
        public List<String> pendingKeyPackets;

        public EpochState(byte[] epochId, int epochSeq, long createdAt, long installedAt, long supersededAt,
                          long creatorUserId, long creatorDeviceId, byte[] membersHash,
                          List<SpiderV2Codec.Member> members, boolean readOnly, int myIdx, ChainState sendChain,
                          byte[] relayKey, byte[] relayItemKey, byte[] draftKey, byte[] callKey,
                          List<String> pendingKeyPackets) {
            this.epochId = epochId;
            this.epochSeq = epochSeq;
            this.createdAt = createdAt;
            this.installedAt = installedAt;
            this.supersededAt = supersededAt;
            this.creatorUserId = creatorUserId;
            this.creatorDeviceId = creatorDeviceId;
            this.membersHash = membersHash;
            this.members = new ArrayList<>(members);
            this.readOnly = readOnly;
            this.myIdx = myIdx;
            this.sendChain = sendChain;
            this.relayKey = relayKey;
            this.relayItemKey = relayItemKey;
            this.draftKey = draftKey;
            this.callKey = callKey;
            this.pendingKeyPackets = new ArrayList<>(pendingKeyPackets);
        }

        public String epochIdHex() {
            return SpiderControl.toHex(epochId);
        }
    }

    public static final class ChatState {
        public final long chatId;
        public int protocolVersion = 1;
        public boolean confirmNewDevices = false;
        public long v2ReadySince = 0L;
        public long v2UpgradedAt = 0L;
        public int maxEpochSeq = 0;
        public final Map<Integer, byte[]> legacyV1Keys = new HashMap<>();
        public final Map<String, Long> seenEpochIds = new HashMap<>();
        public List<Long> rotationTimestamps = new ArrayList<>();
        public final Map<String, PeerDevice> knownDevices = new HashMap<>();
        public final Map<String, List<SpiderV2Codec.Member>> pendingMembers = new HashMap<>();
        public final Map<String, EpochState> epochs = new HashMap<>();

        public ChatState(long chatId) {
            this.chatId = chatId;
        }
    }

    // ---- Operation result types -----------------------------------------------------------------

    public static final class ControlResult {
        public final boolean accepted;
        public final String reason;
        public final boolean needRotation;
        public final boolean preKeyExpired;
        public final byte[] epochId;

        public ControlResult(boolean accepted, String reason, boolean needRotation, boolean preKeyExpired, byte[] epochId) {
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
        public final List<String> skippedDevicesWithoutPreKey;

        public RotateResult(boolean ok, String reason, byte[] epochId, int epochSeq,
                            List<String> packets, List<String> skippedDevicesWithoutPreKey) {
            this.ok = ok;
            this.reason = reason;
            this.epochId = epochId;
            this.epochSeq = epochSeq;
            this.packets = packets;
            this.skippedDevicesWithoutPreKey = skippedDevicesWithoutPreKey;
        }
    }

    public static final class PendingEpochOutbox {
        public final byte[] epochId;
        public final int epochSeq;
        public final List<String> packets;

        public PendingEpochOutbox(byte[] epochId, int epochSeq, List<String> packets) {
            this.epochId = epochId;
            this.epochSeq = epochSeq;
            this.packets = packets;
        }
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

        public SendResult(boolean ok, String error, String wire, byte[] wireId, byte[] epochId,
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
            this.rotationPackets = rotationPackets;
        }

        static SendResult fail(String error, boolean needRotation) {
            return new SendResult(false, error, null, null, null, -1, -1, null, false, needRotation, Collections.emptyList());
        }
    }

    public enum RecvStatus {
        OK,
        FROM_ARCHIVE,
        OK_LEGACY_V1,
        DOWNGRADE_LEGACY_V1,
        DOWNGRADE_REJECTED,
        SENDER_REJECTED,
        UNKNOWN_EPOCH,
        EXPIRED_KEY,
        KEY_ERASED,
        SKIP_LIMIT_EXCEEDED,
        RATE_LIMITED,
        DECRYPT_FAILED,
        INVALID_SIGNATURE,
        MALFORMED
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
        public final boolean trustedLock;
        public final boolean legacyFormat;

        public RecvResult(RecvStatus status, byte[] body, boolean isMedia, long senderUserId, long senderDeviceId,
                          byte[] epochId, int msgIndex, byte[] v2Auth, boolean archiveFailed, boolean needRotation,
                          boolean snapshotRollbackDetected, boolean duplicateIndexAnomaly,
                          boolean trustedLock, boolean legacyFormat) {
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
            this.trustedLock = trustedLock;
            this.legacyFormat = legacyFormat;
        }

        static RecvResult of(RecvStatus status) {
            return new RecvResult(status, null, false, 0L, 0L, null, -1, null, false, false, false, false, false, false);
        }
    }

    public static final class BatchRecvItem {
        public final byte context;
        public final String wire;
        public final long transportSenderUid;
        public final boolean viewOnce;
        public final long messageDate;

        public BatchRecvItem(byte context, String wire, long transportSenderUid, boolean viewOnce, long messageDate) {
            this.context = context;
            this.wire = wire;
            this.transportSenderUid = transportSenderUid;
            this.viewOnce = viewOnce;
            this.messageDate = messageDate;
        }
    }

    // ---- Engine instance fields -----------------------------------------------------------------

    private final long ownerUid;
    private final Storage storage;
    private final Clock clock;
    private DeviceState device;
    private final Map<Long, ChatState> chats = new HashMap<>();

    public SpiderV2Engine(long ownerUid, Storage storage, Clock clock) {
        this.ownerUid = ownerUid;
        this.storage = storage;
        this.clock = clock;
    }

    // ---- Device identity & pre-key lifecycle ----------------------------------------------------

    public DeviceState ensureInitialized(long explicitDeviceId) {
        return ensureInitialized(explicitDeviceId, null, null);
    }

    public DeviceState ensureInitialized(long explicitDeviceId, byte[] existingEd25519Pub, byte[] existingEd25519Priv) {
        if (device != null) return device;
        byte[] raw = storage.loadDeviceMeta();
        if (raw != null) {
            DeviceState loaded = decodeDeviceState(raw);
            if (loaded != null && loaded.ownerUid == ownerUid) {
                device = loaded;
                return device;
            }
        }
        long devId = explicitDeviceId > 0 ? explicitDeviceId : randomPositiveLong();
        byte[] edPub;
        byte[] edPriv;
        if (existingEd25519Pub != null && existingEd25519Priv != null
                && existingEd25519Pub.length == SpiderPq.ED25519_PUBLIC_BYTES
                && existingEd25519Priv.length == 32) {
            edPub = existingEd25519Pub.clone();
            edPriv = existingEd25519Priv.clone();
        } else {
            SpiderPq.KeyPair ed = SpiderPq.ed25519Generate();
            edPub = ed.publicKey;
            edPriv = ed.privateKey;
        }
        SpiderPq.KeyPair x = SpiderPq.x25519Generate();
        SpiderPq.KeyPair kem = SpiderPq.mlKemGenerate();
        long now = clock.nowSeconds();

        DeviceState st = new DeviceState(ownerUid, devId, edPub, edPriv, 1, now);
        st.preKeys.put(1, new PreKeyMeta(1, now, 0L, x.publicKey, kem.publicKey));
        byte[] pkBlob = encodePreKeySecret(x.privateKey, kem.privateKey);
        Arrays.fill(x.privateKey, (byte) 0);
        Arrays.fill(kem.privateKey, (byte) 0);

        List<WriteOp> ops = new ArrayList<>(2);
        ops.add(WriteOp.savePreKey(1, pkBlob));
        ops.add(WriteOp.saveDeviceMeta(encodeDeviceState(st)));
        commitOrClearDevice("device_init", Durability.FULL, ops);
        device = st;
        return st;
    }

    public DeviceState deviceState() {
        return ensureInitialized(0L);
    }

    public PreKeyMeta currentPreKeyMeta() {
        DeviceState d = ensureInitialized(0L);
        PreKeyMeta pk = d.preKeys.get(d.currentPreKeyId);
        if (pk == null) throw new IllegalStateException("missing current pre-key");
        return pk;
    }

    public int markSynced() {
        DeviceState d = ensureInitialized(0L);
        long now = clock.nowSeconds();
        if (now > d.lastSyncedAt) {
            d.lastSyncedAt = now;
            commitOrClearDevice("mark_synced", Durability.NORMAL,
                    Collections.singletonList(WriteOp.saveDeviceMeta(encodeDeviceState(d))));
        }
        maybeRotatePreKey(false);
        Set<Long> allChatIds = new LinkedHashSet<>();
        List<Long> storedIds = storage.listChatIds();
        if (storedIds != null) allChatIds.addAll(storedIds);
        allChatIds.addAll(chats.keySet());
        for (Long cid : allChatIds) {
            maintenance(cid);
        }
        return pruneExpiredPreKeys(true);
    }

    public boolean maybeRotatePreKey(boolean force) {
        DeviceState d = ensureInitialized(0L);
        long now = clock.nowSeconds();
        PreKeyMeta cur = d.preKeys.get(d.currentPreKeyId);
        if (!force && cur != null && now - cur.createdAt < PREKEY_ROTATE_SECONDS) {
            return false;
        }
        int nextId = d.currentPreKeyId + 1;
        SpiderPq.KeyPair x = SpiderPq.x25519Generate();
        SpiderPq.KeyPair kem = SpiderPq.mlKemGenerate();
        if (cur != null && cur.replacedAt == 0L) {
            cur.replacedAt = now;
        }
        d.preKeys.put(nextId, new PreKeyMeta(nextId, now, 0L, x.publicKey, kem.publicKey));
        d.currentPreKeyId = nextId;
        byte[] pkBlob = encodePreKeySecret(x.privateKey, kem.privateKey);
        Arrays.fill(x.privateKey, (byte) 0);
        Arrays.fill(kem.privateKey, (byte) 0);

        List<WriteOp> ops = new ArrayList<>(2);
        ops.add(WriteOp.savePreKey(nextId, pkBlob));
        ops.add(WriteOp.saveDeviceMeta(encodeDeviceState(d)));
        commitOrClearDevice("prekey_rotate", Durability.NORMAL, ops);
        return true;
    }

    public int pruneExpiredPreKeys(boolean synced) {
        if (!synced) return 0;
        DeviceState d = ensureInitialized(0L);
        long now = clock.nowSeconds();
        boolean updatedSync = false;
        if (now > d.lastSyncedAt) {
            d.lastSyncedAt = now;
            updatedSync = true;
        }
        boolean allAcked = allActiveTrustedPeersAckedPreKey(d.currentPreKeyId);
        List<Integer> toDelete = new ArrayList<>();
        for (PreKeyMeta pk : d.preKeys.values()) {
            if (pk.preKeyId == d.currentPreKeyId) continue;
            if (pk.replacedAt <= 0L) continue;
            boolean pastRotateKeep = now - pk.replacedAt >= PREKEY_KEEP_AFTER_ROTATE_SECONDS;
            boolean pastMaxLife = now - pk.createdAt >= PREKEY_MAX_LIFETIME_SECONDS;
            boolean ackedAndGraced = allAcked && now - pk.replacedAt >= PREKEY_ACK_GRACE_SECONDS;
            if (pastRotateKeep || pastMaxLife || ackedAndGraced) {
                toDelete.add(pk.preKeyId);
            }
        }
        if (toDelete.isEmpty()) {
            if (updatedSync) {
                commitOrClearDevice("prekey_sync_ts", Durability.NORMAL,
                        Collections.singletonList(WriteOp.saveDeviceMeta(encodeDeviceState(d))));
            }
            return 0;
        }
        List<WriteOp> ops = new ArrayList<>(toDelete.size() + 1);
        for (int id : toDelete) {
            d.preKeys.remove(id);
            ops.add(WriteOp.deletePreKey(id));
        }
        ops.add(WriteOp.saveDeviceMeta(encodeDeviceState(d)));
        commitOrClearDevice("prekey_prune", Durability.NORMAL, ops);
        return toDelete.size();
    }

    private boolean allActiveTrustedPeersAckedPreKey(int targetPreKeyId) {
        boolean sawAnyPeer = false;
        Set<Long> allChatIds = new LinkedHashSet<>();
        List<Long> storedIds = storage.listChatIds();
        if (storedIds != null) allChatIds.addAll(storedIds);
        allChatIds.addAll(chats.keySet());
        for (Long cid : allChatIds) {
            ChatState st = chat(cid);
            if (st.protocolVersion < 2) continue;
            for (PeerDevice p : st.knownDevices.values()) {
                if (!p.trusted || p.rejected) continue;
                sawAnyPeer = true;
                if (p.ackedMyPreKeyId < targetPreKeyId) return false;
            }
        }
        return sawAnyPeer;
    }

    public String buildAnnounce(long chatId, boolean needEpoch) {
        DeviceState d = ensureInitialized(0L);
        PreKeyMeta pk = currentPreKeyMeta();
        return SpiderV2Codec.buildAnnounceV2(
                chatId, d.ownerUid, d.deviceId, clock.nowSeconds(), SpiderV2Codec.CAPS_LEVEL_V2,
                needEpoch ? SpiderV2Codec.ANNOUNCE_FLAG_NEED_EPOCH : 0,
                d.ed25519Pub, d.ed25519Priv, pk.preKeyId, pk.createdAt, pk.x25519Pub, pk.mlkemPub);
    }

    public String buildVouch(long chatId, byte verdict, long targetUserId, long targetDeviceId, byte[] targetEd25519) {
        DeviceState d = ensureInitialized(0L);
        return SpiderV2Codec.buildVouchV2(
                chatId, d.ownerUid, d.deviceId, d.ed25519Pub, d.ed25519Priv, verdict,
                targetUserId, targetDeviceId, targetEd25519, clock.nowSeconds());
    }

    // ---- Chat initialization & v1 -> v2 upgrade -------------------------------------------------

    public ChatState chat(long chatId) {
        ChatState st = chats.get(chatId);
        if (st != null) return st;
        byte[] raw = storage.loadChatMeta(chatId);
        if (raw != null) {
            ChatState loaded = decodeChatState(raw);
            if (loaded != null && loaded.chatId == chatId) {
                chats.put(chatId, loaded);
                return loaded;
            }
        }
        st = new ChatState(chatId);
        chats.put(chatId, st);
        return st;
    }

    public void initV1Chat(long chatId, int v1KeyId, byte[] v1Secret, List<PeerDevice> existingPeers, boolean confirmNewDevices) {
        ensureInitialized(0L);
        ChatState st = chat(chatId);
        if (st.protocolVersion < 2) {
            st.protocolVersion = 1;
            st.v2UpgradedAt = 0L;
        }
        st.confirmNewDevices = confirmNewDevices;
        if (v1Secret != null && v1Secret.length == SpiderCrypto.KEY_BYTES) {
            st.legacyV1Keys.put(v1KeyId, v1Secret.clone());
        }
        if (existingPeers != null) {
            for (PeerDevice p : existingPeers) {
                PeerDevice cur = st.knownDevices.get(p.key());
                if (cur == null) {
                    st.knownDevices.put(p.key(), p);
                } else if (Arrays.equals(cur.ed25519Pub, p.ed25519Pub)) {
                    cur.trusted = p.trusted;
                    cur.rejected = p.rejected;
                    if (p.rejected && cur.rejectedAt == 0L) cur.rejectedAt = p.rejectedAt;
                    cur.verified = cur.verified || p.verified;
                    cur.capsLevel = Math.max(cur.capsLevel, p.capsLevel);
                }
            }
        }
        commitOrClearChat(chatId, "chat_init_v1", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
    }

    public void initFreshV2Chat(long chatId, boolean confirmNewDevices) {
        ensureInitialized(0L);
        ChatState st = chat(chatId);
        st.protocolVersion = 2;
        if (st.v2UpgradedAt == 0L) st.v2UpgradedAt = clock.nowSeconds();
        st.confirmNewDevices = confirmNewDevices;
        commitOrClearChat(chatId, "chat_init_v2", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
    }

    public void setConfirmNewDevices(long chatId, boolean enabled) {
        ChatState st = chat(chatId);
        st.confirmNewDevices = enabled;
        commitOrClearChat(chatId, "set_confirm", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
    }

    public void notePeerCapsLevel(long chatId, long userId, long deviceId, int capsLevel, byte[] ed25519Pub, boolean trusted) {
        DeviceState d = ensureInitialized(0L);
        if (userId == d.ownerUid && deviceId == d.deviceId) return;
        ChatState st = chat(chatId);
        String k = peerKey(userId, deviceId);
        PeerDevice existing = st.knownDevices.get(k);
        if (existing != null) {
            if (capsLevel > existing.capsLevel) {
                existing.capsLevel = capsLevel;
                commitOrClearChat(chatId, "note_peer_caps", Durability.NORMAL,
                        Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
            }
            return;
        }
        if (ed25519Pub == null || ed25519Pub.length != SpiderPq.ED25519_PUBLIC_BYTES) return;
        st.knownDevices.put(k, new PeerDevice(
                userId, deviceId, ed25519Pub.clone(), trusted && !st.confirmNewDevices, false, 0L, false,
                capsLevel, 0, 0L, null, null, 0, clock.nowSeconds()));
        commitOrClearChat(chatId, "note_peer_caps", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
    }

    public boolean checkV2Upgrade(long chatId) {
        ChatState st = chat(chatId);
        if (st.protocolVersion >= 2) return true;
        int trustedCount = 0;
        for (PeerDevice p : st.knownDevices.values()) {
            if (!p.trusted || p.rejected) continue;
            trustedCount++;
            boolean hasPreKey = p.highestPreKeyId > 0
                    && p.x25519Pub != null
                    && p.mlkemPub != null
                    && SpiderPq.isValidX25519Public(p.x25519Pub)
                    && SpiderPq.isValidMlKemPublic(p.mlkemPub);
            if (p.capsLevel < SpiderV2Codec.CAPS_LEVEL_V2 || !hasPreKey) {
                if (st.v2ReadySince != 0L) {
                    st.v2ReadySince = 0L;
                    commitOrClearChat(chatId, "v2_ready_reset", Durability.NORMAL,
                            Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
                }
                return false;
            }
        }
        if (trustedCount == 0) return false;
        long now = clock.nowSeconds();
        if (st.v2ReadySince == 0L) {
            st.v2ReadySince = now;
            commitOrClearChat(chatId, "v2_ready_timer", Durability.NORMAL,
                    Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
        }
        if (now - st.v2ReadySince >= V2_UPGRADE_GRACE_SECONDS) {
            st.protocolVersion = 2;
            st.v2UpgradedAt = now;
            commitOrClearChat(chatId, "v2_upgrade", Durability.NORMAL,
                    Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
            return true;
        }
        return false;
    }

    public boolean maybePruneLegacyV1Keys(long chatId) {
        ChatState st = chat(chatId);
        if (st.protocolVersion < 2 || st.legacyV1Keys.isEmpty()) return false;
        if (!storage.isDialogBackfillComplete(chatId)) return false;
        for (byte[] k : st.legacyV1Keys.values()) Arrays.fill(k, (byte) 0);
        st.legacyV1Keys.clear();
        commitOrClearChat(chatId, "prune_v1_keys", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
        return true;
    }

    public boolean canSendV1(long chatId) {
        return chat(chatId).protocolVersion < 2;
    }

    // ---- Control handlers -----------------------------------------------------------------------

    public ControlResult onAnnounceV2(long chatId, String wire, boolean autoTrust) {
        DeviceState d = ensureInitialized(0L);
        SpiderV2Codec.AnnounceV2 ann = SpiderV2Codec.parseAnnounceV2(wire);
        if (ann == null || ann.chatId != chatId) {
            return new ControlResult(false, "malformed_or_wrong_chat", false, false, null);
        }
        if (ann.userId == d.ownerUid && ann.deviceId == d.deviceId) {
            return new ControlResult(true, "self", false, false, null);
        }
        ChatState st = chat(chatId);
        long now = clock.nowSeconds();
        String k = peerKey(ann.userId, ann.deviceId);
        PeerDevice existing = st.knownDevices.get(k);
        if (existing != null) {
            if (!Arrays.equals(existing.ed25519Pub, ann.ed25519Pub)) {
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
                        && (!Arrays.equals(existing.x25519Pub, ann.x25519Pub)
                        || !Arrays.equals(existing.mlkemPub, ann.mlkemPub))) {
                    return new ControlResult(false, "prekey_mismatch_same_id", false, false, null);
                }
            }
            boolean upgraded = ann.preKeyId > existing.highestPreKeyId
                    || ann.capsLevel > existing.capsLevel
                    || existing.x25519Pub == null;
            existing.highestPreKeyId = Math.max(existing.highestPreKeyId, ann.preKeyId);
            existing.preKeyCreated = ann.preKeyCreated;
            existing.x25519Pub = ann.x25519Pub.clone();
            existing.mlkemPub = ann.mlkemPub.clone();
            existing.capsLevel = Math.max(existing.capsLevel, ann.capsLevel);
            boolean needsEpochFlag = (ann.flags & SpiderV2Codec.ANNOUNCE_FLAG_NEED_EPOCH) != 0;
            boolean needRot = existing.trusted && (needsEpochFlag || !isInActiveEpoch(st, ann.userId, ann.deviceId, now));
            if (upgraded || needRot) {
                commitOrClearChat(chatId, "announce_update", Durability.NORMAL,
                        Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
            }
            return new ControlResult(true, "updated", needRot, false, null);
        }

        PeerDevice fresh = new PeerDevice(
                ann.userId, ann.deviceId, ann.ed25519Pub.clone(),
                autoTrust && !st.confirmNewDevices, false, 0L, false,
                ann.capsLevel, ann.preKeyId, ann.preKeyCreated,
                ann.x25519Pub.clone(), ann.mlkemPub.clone(), 0, now);
        st.knownDevices.put(k, fresh);
        commitOrClearChat(chatId, "announce_new", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
        return new ControlResult(true, "new_device", fresh.trusted, false, null);
    }

    public ControlResult onVouchV2(long chatId, String wire, boolean senderIsAdminOrSelf) {
        ensureInitialized(0L);
        SpiderV2Codec.VouchV2 v = SpiderV2Codec.parseVouchV2(wire);
        if (v == null || v.chatId != chatId) {
            return new ControlResult(false, "malformed_or_wrong_chat", false, false, null);
        }
        ChatState st = chat(chatId);
        if (!senderIsAdminOrSelf) {
            PeerDevice sender = st.knownDevices.get(peerKey(v.userId, v.deviceId));
            if (sender == null || !sender.trusted || sender.rejected || !Arrays.equals(sender.ed25519Pub, v.ed25519Pub)) {
                return new ControlResult(false, "untrusted_voucher", false, false, null);
            }
        }
        PeerDevice target = st.knownDevices.get(peerKey(v.targetUserId, v.targetDeviceId));
        if (target == null) {
            return new ControlResult(false, "unknown_target", false, false, null);
        }
        byte[] expectedHash = SpiderV2Codec.identityHash(target.userId, target.deviceId, target.ed25519Pub);
        if (!Arrays.equals(expectedHash, v.targetIdentityHash)) {
            return new ControlResult(false, "target_hash_mismatch", false, false, null);
        }
        if (v.verdict == SpiderV2Codec.VERDICT_APPROVE) {
            target.trusted = true;
            target.rejected = false;
            target.rejectedAt = 0L;
            commitOrClearChat(chatId, "vouch_approve", Durability.NORMAL,
                    Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
            return new ControlResult(true, "approved", true, false, null);
        }
        target.trusted = false;
        target.rejected = true;
        target.rejectedAt = clock.nowSeconds();
        commitOrClearChat(chatId, "vouch_reject", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
        return new ControlResult(true, "rejected", true, false, null);
    }

    public boolean approveDevice(long chatId, long userId, long deviceId, byte[] expectedEd25519) {
        ChatState st = chat(chatId);
        PeerDevice p = st.knownDevices.get(peerKey(userId, deviceId));
        if (p == null || (expectedEd25519 != null && !Arrays.equals(p.ed25519Pub, expectedEd25519))) {
            return false;
        }
        p.trusted = true;
        p.rejected = false;
        p.rejectedAt = 0L;
        commitOrClearChat(chatId, "approve_local", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
        return true;
    }

    public boolean rejectDevice(long chatId, long userId, long deviceId) {
        ChatState st = chat(chatId);
        PeerDevice p = st.knownDevices.get(peerKey(userId, deviceId));
        if (p == null) return false;
        p.trusted = false;
        p.rejected = true;
        p.rejectedAt = clock.nowSeconds();
        commitOrClearChat(chatId, "reject_local", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
        return true;
    }

    public boolean removeDevice(long chatId, long userId, long deviceId) {
        ChatState st = chat(chatId);
        if (st.knownDevices.remove(peerKey(userId, deviceId)) == null) return false;
        commitOrClearChat(chatId, "remove_device", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
        return true;
    }

    /** The packet is good, but it could not be written down: it has to be given again. */
    static final String NOT_SAVED = "not_saved";

    public ControlResult onMembersV2(long chatId, String wire) {
        DeviceState d = ensureInitialized(0L);
        SpiderV2Codec.MembersV2 pkt = SpiderV2Codec.parseMembersV2(wire);
        if (pkt == null || pkt.chatId != chatId) {
            return new ControlResult(false, "malformed_members", false, false, null);
        }
        ChatState st = chat(chatId);
        if (!(pkt.senderUserId == d.ownerUid && pkt.senderDeviceId == d.deviceId)) {
            PeerDevice sender = st.knownDevices.get(peerKey(pkt.senderUserId, pkt.senderDeviceId));
            if (sender != null && !Arrays.equals(sender.ed25519Pub, pkt.senderEd25519)) {
                return new ControlResult(false, "sender_pin_mismatch", false, false, null);
            }
        }
        st.pendingMembers.put(SpiderControl.toHex(pkt.membersHash), pkt.members);
        if (!commitOrClearChat(chatId, "members_buffer", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))))) {
            return new ControlResult(false, NOT_SAVED, false, false, pkt.epochId);
        }
        return new ControlResult(true, "buffered", false, false, pkt.epochId);
    }

    // ---- Epoch rotation, atomic outbox & reception ----------------------------------------------

    public RotateResult rotateEpoch(long chatId, boolean bypassRateLimit) {
        DeviceState d = ensureInitialized(0L);
        ChatState st = chat(chatId);
        if (st.protocolVersion < 2) {
            return new RotateResult(false, "not_on_v2", null, 0, Collections.emptyList(), Collections.emptyList());
        }
        long now = clock.nowSeconds();
        List<Long> kept = new ArrayList<>();
        for (long ts : st.rotationTimestamps) {
            if (now - ts <= 86400L) kept.add(ts);
        }
        st.rotationTimestamps = kept;
        if (!bypassRateLimit && st.rotationTimestamps.size() >= MAX_ROTATIONS_PER_DAY) {
            return new RotateResult(false, "rate_limited", null, 0, Collections.emptyList(), Collections.emptyList());
        }

        List<SpiderV2Codec.Member> membersList = new ArrayList<>();
        membersList.add(selfMember());
        List<SpiderV2Codec.RecipientPreKey> recipients = new ArrayList<>();
        List<String> skippedNoPk = new ArrayList<>();
        for (PeerDevice p : st.knownDevices.values()) {
            if (!p.trusted || p.rejected) continue;
            if (p.userId == d.ownerUid && p.deviceId == d.deviceId) continue;
            if (p.highestPreKeyId <= 0 || p.x25519Pub == null || p.mlkemPub == null) {
                skippedNoPk.add(peerKey(p.userId, p.deviceId));
                continue;
            }
            membersList.add(new SpiderV2Codec.Member(p.userId, p.deviceId, p.ed25519Pub));
            recipients.add(new SpiderV2Codec.RecipientPreKey(p.userId, p.deviceId, p.highestPreKeyId, p.x25519Pub, p.mlkemPub));
        }
        List<SpiderV2Codec.Member> canonical = SpiderV2Codec.canonicalMembers(membersList);
        int newSeq = st.maxEpochSeq + 1;
        byte[] epochSecret = SpiderCrypto.randomBytes(SpiderCrypto.KEY_BYTES);
        PreKeyMeta myPk = currentPreKeyMeta();
        byte[] membersHash = SpiderV2Codec.computeMembersHash(canonical);
        byte[] epochId = SpiderV2Codec.computeEpochId(chatId, newSeq, now, d.ownerUid, d.deviceId, membersHash, epochSecret);

        List<String> packets = SpiderV2Codec.buildKeysV2Packets(
                chatId, d.ownerUid, d.deviceId, d.ed25519Pub, d.ed25519Priv, SpiderV2Codec.CAPS_LEVEL_V2,
                myPk.preKeyId, myPk.createdAt, myPk.x25519Pub, myPk.mlkemPub,
                newSeq, now, epochSecret, canonical, recipients);

        EpochState ep = buildEpochState(
                chatId, epochId, newSeq, now, now, d.ownerUid, d.deviceId, membersHash, canonical, epochSecret, false, packets);
        Arrays.fill(epochSecret, (byte) 0);

        installEpochLocked(st, ep, now);
        st.rotationTimestamps.add(now);
        if (!commitOrClearChat(chatId, "epoch_rotate", Durability.FULL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))))) {
            return new RotateResult(false, "storage_commit_failed", null, 0, Collections.emptyList(), skippedNoPk);
        }
        return new RotateResult(true, "ok", epochId, newSeq, packets, skippedNoPk);
    }

    public List<PendingEpochOutbox> pendingEpochPackets(long chatId) {
        ChatState st = chat(chatId);
        List<PendingEpochOutbox> out = new ArrayList<>();
        for (EpochState ep : st.epochs.values()) {
            if (!ep.pendingKeyPackets.isEmpty()) {
                out.add(new PendingEpochOutbox(ep.epochId.clone(), ep.epochSeq, new ArrayList<>(ep.pendingKeyPackets)));
            }
        }
        out.sort(Comparator.comparingInt(a -> a.epochSeq));
        return out;
    }

    /** Confirms ONE specific MEMBERS_V2 / KEYS_V2 packet delivered; keeps remaining packets until every chunk is confirmed. */
    public boolean confirmEpochPacketSent(long chatId, byte[] epochId, String packetWire) {
        if (epochId == null || packetWire == null || packetWire.isEmpty()) return false;
        ChatState st = chat(chatId);
        EpochState ep = st.epochs.get(SpiderControl.toHex(epochId));
        if (ep == null || ep.pendingKeyPackets.isEmpty()) return false;
        if (!ep.pendingKeyPackets.remove(packetWire)) return false;
        return commitOrClearChat(chatId, "epoch_packet_sent", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))));
    }

    public ControlResult onKeysV2(long chatId, String wire, boolean allowTofu) {
        DeviceState d = ensureInitialized(0L);
        SpiderV2Codec.KeysV2 pkt = SpiderV2Codec.parseKeysV2(wire, d.ownerUid, d.deviceId, this::loadPreKeySecret);
        if (pkt == null || pkt.chatId != chatId) {
            return new ControlResult(false, "malformed_or_wrong_chat", false, false, null);
        }
        ChatState st = chat(chatId);
        long now = clock.nowSeconds();
        String sk = peerKey(pkt.senderUserId, pkt.senderDeviceId);
        boolean isSelfSender = pkt.senderUserId == d.ownerUid && pkt.senderDeviceId == d.deviceId;
        PeerDevice senderPeer = null;
        PeerDevice newPeerToAdd = null;

        if (!isSelfSender) {
            senderPeer = st.knownDevices.get(sk);
            if (senderPeer != null) {
                if (!Arrays.equals(senderPeer.ed25519Pub, pkt.senderEd25519)) {
                    zeroize(pkt.epochSecretForMe);
                    return new ControlResult(false, "sender_pin_mismatch", false, false, pkt.epochId);
                }
                if (senderPeer.rejected) {
                    zeroize(pkt.epochSecretForMe);
                    return new ControlResult(false, "sender_rejected", false, false, pkt.epochId);
                }
                if (!senderPeer.trusted && !allowTofu) {
                    zeroize(pkt.epochSecretForMe);
                    return new ControlResult(false, "sender_untrusted", false, false, pkt.epochId);
                }
            } else {
                if (!allowTofu) {
                    zeroize(pkt.epochSecretForMe);
                    return new ControlResult(false, "unknown_sender", false, false, pkt.epochId);
                }
                newPeerToAdd = new PeerDevice(
                        pkt.senderUserId, pkt.senderDeviceId, pkt.senderEd25519.clone(),
                        !st.confirmNewDevices, false, 0L, false,
                        pkt.senderCapsLevel, pkt.senderPreKeyId, pkt.senderPreKeyCreated,
                        pkt.senderX25519.clone(), pkt.senderMlKem.clone(),
                        Math.max(pkt.matchedPreKeyId, 0), now);
            }
        }

        String epHex = SpiderControl.toHex(pkt.epochId);
        if (st.seenEpochIds.containsKey(epHex)) {
            zeroize(pkt.epochSecretForMe);
            return new ControlResult(false, "epoch_replay", false, false, pkt.epochId);
        }
        long refTime = Math.min(now, d.lastSyncedAt);
        if (refTime - pkt.epochCreated > EPOCH_KEEP_SECONDS) {
            zeroize(pkt.epochSecretForMe);
            return new ControlResult(false, "epoch_expired", false, false, pkt.epochId);
        }
        if (st.maxEpochSeq > 0 && pkt.epochSeq > st.maxEpochSeq + MAX_EPOCH_SEQ_JUMP) {
            zeroize(pkt.epochSecretForMe);
            return new ControlResult(false, "epoch_seq_jump", false, false, pkt.epochId);
        }
        if (!pkt.myEntryFound) {
            zeroize(pkt.epochSecretForMe);
            return new ControlResult(false, "not_for_me", false, false, pkt.epochId);
        }
        if (pkt.epochSecretForMe == null) {
            boolean missingPreKey = !d.preKeys.containsKey(pkt.matchedPreKeyId);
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
                || !Arrays.equals(SpiderV2Codec.computeMembersHash(members), pkt.membersHash)) {
            Arrays.fill(pkt.epochSecretForMe, (byte) 0);
            return new ControlResult(false, "members_hash_mismatch", false, false, pkt.epochId);
        }
        int myIdx = findMemberIndex(members, d.ownerUid, d.deviceId, d.ed25519Pub);
        if (myIdx < 0) {
            Arrays.fill(pkt.epochSecretForMe, (byte) 0);
            return new ControlResult(false, "self_not_in_D", false, false, pkt.epochId);
        }
        int creatorIdx = findMemberIndex(members, pkt.senderUserId, pkt.senderDeviceId, pkt.senderEd25519);
        if (creatorIdx < 0) {
            Arrays.fill(pkt.epochSecretForMe, (byte) 0);
            return new ControlResult(false, "creator_not_in_D", false, false, pkt.epochId);
        }

        boolean creatorWasPreviouslyTrusted = isSelfSender
                || (senderPeer != null && senderPeer.trusted && !senderPeer.rejected);
        boolean hadLegacyV1 = !st.legacyV1Keys.isEmpty();
        boolean hadOtherTrustedBefore = false;
        for (PeerDevice p : st.knownDevices.values()) {
            if (p.trusted && !p.rejected) {
                hadOtherTrustedBefore = true;
                break;
            }
        }

        // Validate all member pins before mutating st.knownDevices
        for (SpiderV2Codec.Member m : members) {
            if (m.userId == d.ownerUid && m.deviceId == d.deviceId) continue;
            PeerDevice known = st.knownDevices.get(peerKey(m.userId, m.deviceId));
            if (known != null && !Arrays.equals(known.ed25519Pub, m.ed25519Pub)) {
                Arrays.fill(pkt.epochSecretForMe, (byte) 0);
                return new ControlResult(false, "member_pin_mismatch", false, false, pkt.epochId);
            }
        }

        if (newPeerToAdd != null) {
            st.knownDevices.put(sk, newPeerToAdd);
            senderPeer = newPeerToAdd;
        } else if (senderPeer != null) {
            if (pkt.senderPreKeyId > senderPeer.highestPreKeyId) {
                senderPeer.highestPreKeyId = pkt.senderPreKeyId;
                senderPeer.preKeyCreated = pkt.senderPreKeyCreated;
                senderPeer.x25519Pub = pkt.senderX25519.clone();
                senderPeer.mlkemPub = pkt.senderMlKem.clone();
            }
            senderPeer.capsLevel = Math.max(senderPeer.capsLevel, pkt.senderCapsLevel);
            if (pkt.matchedPreKeyId > senderPeer.ackedMyPreKeyId) {
                senderPeer.ackedMyPreKeyId = pkt.matchedPreKeyId;
            }
        }

        boolean creatorTrusted = isSelfSender || (senderPeer != null && senderPeer.trusted && !senderPeer.rejected);
        boolean hasUnconfirmed = !creatorTrusted;
        for (SpiderV2Codec.Member m : members) {
            if (m.userId == d.ownerUid && m.deviceId == d.deviceId) continue;
            String mk = peerKey(m.userId, m.deviceId);
            PeerDevice known = st.knownDevices.get(mk);
            if (known != null) {
                if (known.rejected || !known.trusted) hasUnconfirmed = true;
            } else {
                boolean autoTrustMember = allowTofu && !st.confirmNewDevices && creatorTrusted;
                st.knownDevices.put(mk, new PeerDevice(
                        m.userId, m.deviceId, m.ed25519Pub.clone(), autoTrustMember, false, 0L, false,
                        SpiderV2Codec.CAPS_LEVEL_V2, 0, 0L, null, null, 0, now));
                if (!autoTrustMember) hasUnconfirmed = true;
            }
        }

        EpochState ep = buildEpochState(
                chatId, pkt.epochId, pkt.epochSeq, pkt.epochCreated, now,
                pkt.senderUserId, pkt.senderDeviceId, pkt.membersHash, members,
                pkt.epochSecretForMe, hasUnconfirmed, Collections.emptyList());
        Arrays.fill(pkt.epochSecretForMe, (byte) 0);

        if (st.protocolVersion < 2 && creatorTrusted && !hasUnconfirmed) {
            boolean canUpgrade = creatorWasPreviouslyTrusted || (!hadLegacyV1 && !hadOtherTrustedBefore);
            if (canUpgrade) {
                Set<String> memberKeySet = new HashSet<>(members.size() * 2);
                for (SpiderV2Codec.Member m : members) {
                    memberKeySet.add(peerKey(m.userId, m.deviceId));
                }
                for (PeerDevice p : st.knownDevices.values()) {
                    if (!p.trusted || p.rejected) continue;
                    boolean hasValidPreKey = p.highestPreKeyId > 0
                            && p.x25519Pub != null
                            && p.mlkemPub != null;
                    if (p.capsLevel < SpiderV2Codec.CAPS_LEVEL_V2 || (!hasValidPreKey && !memberKeySet.contains(p.key()))) {
                        canUpgrade = false;
                        break;
                    }
                }
            }
            if (canUpgrade) {
                st.protocolVersion = 2;
                st.v2UpgradedAt = now;
            }
        }
        installEpochLocked(st, ep, now);
        st.pendingMembers.remove(SpiderControl.toHex(pkt.membersHash));
        if (!commitOrClearChat(chatId, "epoch_install", Durability.NORMAL,
                Collections.singletonList(WriteOp.saveChatMeta(chatId, encodeChatState(st))))) {
            return new ControlResult(false, NOT_SAVED, false, false, pkt.epochId);
        }
        return new ControlResult(true, "installed", hasUnconfirmed, false, pkt.epochId);
    }

    // ---- Sending v2 messages (single FULL atomic transaction) -----------------------------------

    public SendResult sendMessage(long chatId, byte context, byte[] body, boolean isMedia, boolean viewOnce, boolean autoRotate) {
        DeviceState d = ensureInitialized(0L);
        ChatState st = chat(chatId);
        if (st.protocolVersion < 2) {
            return SendResult.fail("chat_not_on_v2", false);
        }
        long now = clock.nowSeconds();
        scrubExpiredServiceKeys(st, now);
        EpochState ep = selectSendEpoch(st, now, true);
        List<String> rotPackets = Collections.emptyList();

        EpochState pendingClean = selectSendEpoch(st, now, false);
        if (ep != null && pendingClean != null && !Arrays.equals(ep.epochId, pendingClean.epochId)
                && !pendingClean.pendingKeyPackets.isEmpty()) {
            rotPackets = new ArrayList<>(pendingClean.pendingKeyPackets);
        }

        boolean needsFresh = ep == null
                || ep.sendChain.nextIndex >= EPOCH_ROTATE_MESSAGES
                || now - ep.createdAt >= EPOCH_ROTATE_SECONDS;

        if (needsFresh) {
            if (autoRotate) {
                if (pendingClean != null && !pendingClean.pendingKeyPackets.isEmpty()
                        && pendingClean.sendChain.nextIndex < EPOCH_ROTATE_MESSAGES
                        && now - pendingClean.createdAt < EPOCH_ROTATE_SECONDS) {
                    ep = pendingClean;
                    rotPackets = new ArrayList<>(pendingClean.pendingKeyPackets);
                } else {
                    RotateResult rr = rotateEpoch(chatId, true);
                    if (rr.ok && rr.epochId != null) {
                        rotPackets = rr.packets;
                        ep = st.epochs.get(SpiderControl.toHex(rr.epochId));
                    }
                }
            } else if (ep == null) {
                if (pendingClean != null && !pendingClean.pendingKeyPackets.isEmpty()) {
                    return new SendResult(false, "epoch_keys_pending", null, null, null, -1, -1, null, false, false,
                            new ArrayList<>(pendingClean.pendingKeyPackets));
                }
                return SendResult.fail("no_sendable_epoch", true);
            }
        }

        if (ep == null) return SendResult.fail("no_sendable_epoch", true);
        if (ep.sendChain.nextIndex >= SpiderV2Codec.MAX_CHAIN_INDEX) return SendResult.fail("chain_exhausted", true);

        int i = ep.sendChain.nextIndex;
        byte[] oldCk = ep.sendChain.chainKey.clone();
        byte[] mk = SpiderV2Codec.deriveMsgKey(oldCk, chatId, ep.epochId, ep.myIdx, i);
        byte[] nextCk = SpiderV2Codec.deriveNextChainKey(oldCk, chatId, ep.epochId, ep.myIdx, i);
        SpiderV2Codec.Member me = ep.members.get(ep.myIdx);
        SpiderV2Codec.SealedMessage sealed = SpiderV2Codec.sealMessageV2(
                mk, d.ed25519Priv, context, chatId, ep.epochId, ep.epochSeq, ep.membersHash,
                me, ep.myIdx, i, body, isMedia, true, null);

        ep.sendChain.nextIndex = i + 1;
        ep.sendChain.chainKey = nextCk;

        EpochKeyRow consumedRow = new EpochKeyRow(chatId, ep.epochId.clone(), KEY_KIND_CONSUMED, ep.myIdx, i, null, sealed.wireId.clone(), now);
        byte[] metaBytes = encodeChatState(st);

        List<WriteOp> primaryOps = new ArrayList<>(3);
        primaryOps.add(WriteOp.saveChatMeta(chatId, metaBytes));
        primaryOps.add(WriteOp.putEpochKey(consumedRow));
        if (!viewOnce) {
            primaryOps.add(WriteOp.putArchive(new ArchiveEntry(
                    sealed.wireId, chatId, d.ownerUid, d.deviceId, now, body, isMedia, sealed.v2Auth, false, true)));
        }

        boolean archived;
        try {
            archived = storage.commitBatch("pre_send_commit", Durability.FULL, primaryOps);
        } catch (RuntimeException err) {
            chats.remove(chatId);
            Arrays.fill(mk, (byte) 0);
            Arrays.fill(oldCk, (byte) 0);
            throw err;
        }

        if (!archived && !viewOnce) {
            List<WriteOp> fallbackOps = new ArrayList<>(3);
            fallbackOps.add(WriteOp.saveChatMeta(chatId, metaBytes));
            fallbackOps.add(WriteOp.putEpochKey(consumedRow));
            fallbackOps.add(WriteOp.putEpochKey(new EpochKeyRow(
                    chatId, ep.epochId.clone(), KEY_KIND_PENDING_ARCHIVE, ep.myIdx, i, mk.clone(), sealed.wireId.clone(), now)));
            boolean fbOk;
            try {
                fbOk = storage.commitBatch("pre_send_archive_fallback", Durability.FULL, fallbackOps);
            } catch (RuntimeException err) {
                chats.remove(chatId);
                Arrays.fill(mk, (byte) 0);
                Arrays.fill(oldCk, (byte) 0);
                throw err;
            }
            if (!fbOk) {
                ep.sendChain.nextIndex = i;
                ep.sendChain.chainKey = oldCk;
                chats.remove(chatId);
                Arrays.fill(mk, (byte) 0);
                return SendResult.fail("storage_commit_failed", false);
            }
        } else if (!archived) {
            ep.sendChain.nextIndex = i;
            ep.sendChain.chainKey = oldCk;
            chats.remove(chatId);
            Arrays.fill(mk, (byte) 0);
            return SendResult.fail("storage_commit_failed", false);
        }

        Arrays.fill(oldCk, (byte) 0);
        Arrays.fill(mk, (byte) 0);
        return new SendResult(
                true, null, sealed.wire, sealed.wireId, ep.epochId.clone(), ep.myIdx, i,
                sealed.v2Auth, viewOnce || archived, ep.sendChain.nextIndex >= EPOCH_ROTATE_MESSAGES, rotPackets);
    }

    // ---- Receiving messages (single & batch atomic transaction) ---------------------------------

    public RecvResult receiveMessage(long chatId, byte expectedContext, String wire, long transportSenderUid, boolean viewOnce) {
        return receiveMessage(chatId, expectedContext, wire, transportSenderUid, viewOnce, 0L);
    }

    public RecvResult receiveMessage(long chatId, byte expectedContext, String wire, long transportSenderUid, boolean viewOnce, long messageDate) {
        ensureInitialized(0L);
        return receiveInternal(chatId, expectedContext, wire, transportSenderUid, viewOnce, messageDate,
                new ArrayList<>(), new HashMap<>(), true);
    }

    public List<RecvResult> receiveMessageBatch(long chatId, List<BatchRecvItem> items) {
        ensureInitialized(0L);
        if (items == null || items.isEmpty()) return Collections.emptyList();
        if (items.size() == 1) {
            BatchRecvItem it = items.get(0);
            return Collections.singletonList(receiveMessage(chatId, it.context, it.wire, it.transportSenderUid, it.viewOnce, it.messageDate));
        }

        ChatState st = chat(chatId);
        byte[] snapshotBefore = encodeChatState(st);
        List<WriteOp> ops = new ArrayList<>();
        Map<String, EpochKeyRow> overlay = new HashMap<>();
        List<RecvResult> results = new ArrayList<>(items.size());
        boolean stateMutated = false;

        for (BatchRecvItem it : items) {
            int prevLen = ops.size();
            RecvResult r = receiveInternal(chatId, it.context, it.wire, it.transportSenderUid, it.viewOnce, it.messageDate, ops, overlay, false);
            if (ops.size() > prevLen) stateMutated = true;
            results.add(r);
        }
        if (!stateMutated) return results;

        List<WriteOp> collapsed = collapseBatchOps(chatId, encodeChatState(st), ops);
        boolean ok;
        try {
            ok = storage.commitBatch("recv_batch", Durability.NORMAL, collapsed);
        } catch (RuntimeException err) {
            chats.remove(chatId);
            throw err;
        }
        if (ok) return results;

        ChatState restored = decodeChatState(snapshotBefore);
        if (restored != null) chats.put(chatId, restored);
        else chats.remove(chatId);
        List<RecvResult> fallback = new ArrayList<>(items.size());
        for (BatchRecvItem it : items) {
            fallback.add(receiveMessage(chatId, it.context, it.wire, it.transportSenderUid, it.viewOnce, it.messageDate));
        }
        return fallback;
    }

    public boolean consumeViewOnce(long chatId, byte[] wireId) {
        ensureInitialized(0L);
        EpochKeyRow row = storage.findEpochKeyByWireId(chatId, KEY_KIND_VIEW_ONCE, wireId);
        if (row == null) return false;
        List<WriteOp> ops = new ArrayList<>(2);
        ops.add(WriteOp.deleteEpochKey(chatId, row.epochId, KEY_KIND_VIEW_ONCE, row.senderIdx, row.msgIndex));
        ops.add(WriteOp.putEpochKey(new EpochKeyRow(
                chatId, row.epochId.clone(), KEY_KIND_CONSUMED, row.senderIdx, row.msgIndex, null, wireId.clone(), clock.nowSeconds())));
        return storage.commitBatch("view_once_consume", Durability.NORMAL, ops);
    }

    public SpiderV2Codec.V2AuthVerifyResult verifyImportedAuth(long chatId, long senderUserId, byte[] body, boolean isMedia, byte[] v2Auth) {
        DeviceState d = ensureInitialized(0L);
        long senderDeviceId = SpiderV2Codec.extractV2AuthDeviceId(v2Auth);
        if (senderDeviceId < 0L) return SpiderV2Codec.V2AuthVerifyResult.invalid();
        byte[] pinnedEd = null;
        if (senderUserId == d.ownerUid && senderDeviceId == d.deviceId) {
            pinnedEd = d.ed25519Pub;
        } else {
            PeerDevice peer = chat(chatId).knownDevices.get(peerKey(senderUserId, senderDeviceId));
            if (peer != null) pinnedEd = peer.ed25519Pub;
        }
        return SpiderV2Codec.verifyV2Auth(chatId, senderUserId, body, isMedia, v2Auth, pinnedEd);
    }

    private RecvResult receiveInternal(long chatId, byte expectedContext, String wire, long transportSenderUid,
                                       boolean viewOnce, long messageDate, List<WriteOp> batchOps,
                                       Map<String, EpochKeyRow> overlay, boolean commitNow) {
        if (wire == null || wire.isEmpty()) return RecvResult.of(RecvStatus.MALFORMED);
        byte[] wireId = SpiderRelayCodec.wireIdBytes(wire);
        long now = clock.nowSeconds();

        // 1. Archive-first lookup
        ArchiveEntry cached = storage.getArchive(wireId);
        if (cached != null && cached.chatId == chatId) {
            EpochKeyRow pending = storage.findEpochKeyByWireId(chatId, KEY_KIND_PENDING_ARCHIVE, wireId);
            if (pending != null) {
                WriteOp delOp = WriteOp.deleteEpochKey(chatId, pending.epochId, KEY_KIND_PENDING_ARCHIVE, pending.senderIdx, pending.msgIndex);
                if (commitNow) storage.commitBatch("cleanup_pending_archive", Durability.NORMAL, Collections.singletonList(delOp));
                else batchOps.add(delOp);
            }
            return new RecvResult(
                    RecvStatus.FROM_ARCHIVE, cached.body, cached.isMedia, cached.senderUserId, cached.senderDeviceId,
                    null, -1, cached.v2Auth, false, false, false, false, cached.trustedLock, cached.legacyFormat);
        }

        ChatState st = chat(chatId);
        int kind = SpiderCodec.kind(wire);

        // 2. Legacy v1 envelope handling
        if (kind == SpiderCodec.VERSION) {
            SpiderCodec.Envelope env = SpiderCodec.parse(wire);
            if (env != null) {
                byte[] v1Key = st.legacyV1Keys.get(env.keyId);
                if (v1Key != null) {
                    try {
                        SpiderCodec.Opened openedV1 = SpiderCodec.openAny(env, v1Key, expectedContext, chatId, transportSenderUid);
                        long effDate = messageDate > 0L ? messageDate : now;
                        boolean isHistoricalOrInFlight = st.protocolVersion < 2
                                || (st.v2UpgradedAt > 0L && effDate <= st.v2UpgradedAt + V1_IN_FLIGHT_GRACE_SECONDS);
                        RecvStatus status = isHistoricalOrInFlight ? RecvStatus.OK_LEGACY_V1 : RecvStatus.DOWNGRADE_LEGACY_V1;
                        boolean trustedLock = isHistoricalOrInFlight;
                        boolean archiveFailed = false;
                        if (!viewOnce) {
                            WriteOp arcOp = WriteOp.putArchive(new ArchiveEntry(
                                    wireId, chatId, transportSenderUid, 0L, effDate, openedV1.body, openedV1.media, null, true, trustedLock));
                            if (commitNow) archiveFailed = !storage.commitBatch("recv_legacy_v1", Durability.NORMAL, Collections.singletonList(arcOp));
                            else batchOps.add(arcOp);
                        }
                        return new RecvResult(status, openedV1.body, openedV1.media, transportSenderUid, 0L, null, -1, null,
                                archiveFailed, false, false, false, trustedLock, true);
                    } catch (SpiderCrypto.AuthenticationException ignored) {
                        // fall through
                    }
                }
            }
            return RecvResult.of(st.protocolVersion >= 2 ? RecvStatus.DOWNGRADE_REJECTED : RecvStatus.DECRYPT_FAILED);
        }

        if (kind != SpiderV2Codec.VERSION_MSG_V2) return RecvResult.of(RecvStatus.MALFORMED);

        SpiderV2Codec.ParsedMessageV2 parsed = SpiderV2Codec.parseMessageV2(wire);
        if (parsed == null) return RecvResult.of(RecvStatus.MALFORMED);
        String epHex = SpiderControl.toHex(parsed.epochId);
        EpochState ep = st.epochs.get(epHex);
        if (ep == null) {
            return RecvResult.of(st.seenEpochIds.containsKey(epHex) ? RecvStatus.EXPIRED_KEY : RecvStatus.UNKNOWN_EPOCH);
        }
        if (parsed.senderIdx < 0 || parsed.senderIdx >= ep.members.size()) return RecvResult.of(RecvStatus.MALFORMED);
        SpiderV2Codec.Member sender = ep.members.get(parsed.senderIdx);
        if (transportSenderUid > 0L && sender.userId != transportSenderUid) {
            return RecvResult.of(RecvStatus.INVALID_SIGNATURE);
        }

        // 3. Reject NEW messages from a rejected device
        boolean isOwnSender = parsed.senderIdx == ep.myIdx;
        if (!isOwnSender) {
            PeerDevice peer = st.knownDevices.get(peerKey(sender.userId, sender.deviceId));
            if (peer != null && peer.rejected) {
                return new RecvResult(RecvStatus.SENDER_REJECTED, null, false, sender.userId, sender.deviceId,
                        parsed.epochId, parsed.msgIndex, null, false, false, false, false, false, false);
            }
        }

        byte[] candidateMk;
        byte sourceKind = 0;
        byte[] nextCkCandidate = null;
        List<EpochKeyRow> newSkipped = Collections.emptyList();
        int jump = 0;
        boolean rollbackDetected = false;

        EpochKeyRow pendingArc = getOverlayRow(overlay, chatId, epHex, ep.epochId, KEY_KIND_PENDING_ARCHIVE, parsed.senderIdx, parsed.msgIndex);
        EpochKeyRow pendingVo = pendingArc == null ? getOverlayRow(overlay, chatId, epHex, ep.epochId, KEY_KIND_VIEW_ONCE, parsed.senderIdx, parsed.msgIndex) : null;
        EpochKeyRow skippedRow = (pendingArc == null && pendingVo == null) ? getOverlayRow(overlay, chatId, epHex, ep.epochId, KEY_KIND_SKIPPED, parsed.senderIdx, parsed.msgIndex) : null;

        if (pendingArc != null && pendingArc.msgKey != null) {
            candidateMk = pendingArc.msgKey.clone();
            sourceKind = KEY_KIND_PENDING_ARCHIVE;
        } else if (pendingVo != null && pendingVo.msgKey != null) {
            candidateMk = pendingVo.msgKey.clone();
            sourceKind = KEY_KIND_VIEW_ONCE;
        } else if (skippedRow != null && skippedRow.msgKey != null) {
            candidateMk = skippedRow.msgKey.clone();
            sourceKind = KEY_KIND_SKIPPED;
        } else if (isOwnSender) {
            if (parsed.msgIndex < ep.sendChain.nextIndex) {
                EpochKeyRow cons = getOverlayRow(overlay, chatId, epHex, ep.epochId, KEY_KIND_CONSUMED, parsed.senderIdx, parsed.msgIndex);
                boolean dupAnomaly = cons != null && cons.wireId != null && !Arrays.equals(cons.wireId, wireId);
                return new RecvResult(RecvStatus.KEY_ERASED, null, false, sender.userId, sender.deviceId,
                        parsed.epochId, parsed.msgIndex, null, false, dupAnomaly, false, dupAnomaly, false, false);
            }
            jump = parsed.msgIndex - ep.sendChain.nextIndex;
            if (jump > MAX_SKIP_AHEAD) return RecvResult.of(RecvStatus.SKIP_LIMIT_EXCEEDED);
            rollbackDetected = true;
            byte[] tmpCk = ep.sendChain.chainKey.clone();
            newSkipped = new ArrayList<>(jump);
            for (int idx = ep.sendChain.nextIndex; idx < parsed.msgIndex; idx++) {
                byte[] skMk = SpiderV2Codec.deriveMsgKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, idx);
                byte[] next = SpiderV2Codec.deriveNextChainKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, idx);
                Arrays.fill(tmpCk, (byte) 0);
                tmpCk = next;
                newSkipped.add(new EpochKeyRow(chatId, ep.epochId.clone(), KEY_KIND_SKIPPED, parsed.senderIdx, idx, skMk, null, now));
            }
            candidateMk = SpiderV2Codec.deriveMsgKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, parsed.msgIndex);
            nextCkCandidate = SpiderV2Codec.deriveNextChainKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, parsed.msgIndex);
            Arrays.fill(tmpCk, (byte) 0);
        } else {
            ChainState recvChain = ep.recvChains.get(parsed.senderIdx);
            if (recvChain == null) return RecvResult.of(RecvStatus.MALFORMED);
            if (parsed.msgIndex < recvChain.nextIndex) {
                EpochKeyRow cons = getOverlayRow(overlay, chatId, epHex, ep.epochId, KEY_KIND_CONSUMED, parsed.senderIdx, parsed.msgIndex);
                boolean dupAnomaly = cons != null && cons.wireId != null && !Arrays.equals(cons.wireId, wireId);
                return new RecvResult(RecvStatus.KEY_ERASED, null, false, sender.userId, sender.deviceId,
                        parsed.epochId, parsed.msgIndex, null, false, dupAnomaly, false, dupAnomaly, false, false);
            }
            jump = parsed.msgIndex - recvChain.nextIndex;
            if (jump > MAX_SKIP_AHEAD) return RecvResult.of(RecvStatus.SKIP_LIMIT_EXCEEDED);
            if (jump > BAD_JUMP_THRESHOLD) {
                if (now - recvChain.badJumpWindowAt > 60L) {
                    recvChain.badJumpWindowAt = now;
                    recvChain.badJumpCount = 0;
                }
                if (recvChain.badJumpCount >= BAD_JUMP_LIMIT_PER_MIN) return RecvResult.of(RecvStatus.RATE_LIMITED);
            }
            byte[] tmpCk = recvChain.chainKey.clone();
            newSkipped = new ArrayList<>(jump);
            for (int idx = recvChain.nextIndex; idx < parsed.msgIndex; idx++) {
                byte[] skMk = SpiderV2Codec.deriveMsgKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, idx);
                byte[] next = SpiderV2Codec.deriveNextChainKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, idx);
                Arrays.fill(tmpCk, (byte) 0);
                tmpCk = next;
                newSkipped.add(new EpochKeyRow(chatId, ep.epochId.clone(), KEY_KIND_SKIPPED, parsed.senderIdx, idx, skMk, null, now));
            }
            candidateMk = SpiderV2Codec.deriveMsgKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, parsed.msgIndex);
            nextCkCandidate = SpiderV2Codec.deriveNextChainKey(tmpCk, chatId, ep.epochId, parsed.senderIdx, parsed.msgIndex);
            Arrays.fill(tmpCk, (byte) 0);
        }

        // 4. Verify BOTH AEAD and Ed25519 BEFORE mutating any chain or erasing any key!
        SpiderV2Codec.OpenedMessageV2 opened = SpiderV2Codec.openMessageV2(
                parsed, candidateMk, expectedContext, chatId, ep.epochSeq, ep.membersHash, sender);
        if (opened.status != SpiderV2Codec.OpenStatus.OK || opened.body == null) {
            Arrays.fill(candidateMk, (byte) 0);
            zeroize(nextCkCandidate);
            for (EpochKeyRow sm : newSkipped) zeroize(sm.msgKey);
            if (!isOwnSender && opened.status == SpiderV2Codec.OpenStatus.DECRYPT_FAILED && jump > BAD_JUMP_THRESHOLD) {
                ChainState rc = ep.recvChains.get(parsed.senderIdx);
                if (rc != null) {
                    rc.badJumpCount++;
                    rc.badJumpWindowAt = now;
                }
            }
            return new RecvResult(
                    opened.status == SpiderV2Codec.OpenStatus.INVALID_SIGNATURE ? RecvStatus.INVALID_SIGNATURE : RecvStatus.DECRYPT_FAILED,
                    null, false, sender.userId, sender.deviceId, parsed.epochId, parsed.msgIndex, null,
                    false, false, false, false, false, false);
        }

        // 5. Build atomic transaction ops
        List<WriteOp> itemOps = new ArrayList<>();
        long effDate = messageDate > 0L ? messageDate : now;

        ChainState targetChain = isOwnSender ? ep.sendChain : ep.recvChains.get(parsed.senderIdx);
        int prevNextIdx = targetChain.nextIndex;
        byte[] prevChainKey = targetChain.chainKey.clone();
        int prevBadJump = targetChain.badJumpCount;
        boolean chainAdvanced = false;

        if (sourceKind == 0) {
            Arrays.fill(targetChain.chainKey, (byte) 0);
            targetChain.chainKey = nextCkCandidate;
            targetChain.nextIndex = parsed.msgIndex + 1;
            targetChain.badJumpCount = 0;
            chainAdvanced = true;
            for (EpochKeyRow sm : newSkipped) {
                itemOps.add(WriteOp.putEpochKey(sm));
                overlay.put(epochKeyMapId(chatId, epHex, sm.kind, sm.senderIdx, sm.msgIndex), sm);
            }
        }

        if (viewOnce) {
            if (sourceKind == KEY_KIND_SKIPPED) {
                itemOps.add(WriteOp.deleteEpochKey(chatId, ep.epochId.clone(), KEY_KIND_SKIPPED, parsed.senderIdx, parsed.msgIndex));
                overlay.put(epochKeyMapId(chatId, epHex, KEY_KIND_SKIPPED, parsed.senderIdx, parsed.msgIndex), null);
            }
            if (sourceKind != KEY_KIND_VIEW_ONCE) {
                EpochKeyRow voRow = new EpochKeyRow(chatId, ep.epochId.clone(), KEY_KIND_VIEW_ONCE, parsed.senderIdx, parsed.msgIndex,
                        candidateMk.clone(), wireId.clone(), now);
                itemOps.add(WriteOp.putEpochKey(voRow));
                overlay.put(epochKeyMapId(chatId, epHex, KEY_KIND_VIEW_ONCE, parsed.senderIdx, parsed.msgIndex), voRow);
            }
            if (chainAdvanced) {
                itemOps.add(WriteOp.saveChatMeta(chatId, encodeChatState(st)));
            }
            Arrays.fill(candidateMk, (byte) 0);
            Arrays.fill(prevChainKey, (byte) 0);
            if (commitNow && !itemOps.isEmpty()) {
                try {
                    storage.commitBatch("recv_view_once", Durability.NORMAL, itemOps);
                } catch (RuntimeException err) {
                    chats.remove(chatId);
                    throw err;
                }
            } else {
                batchOps.addAll(itemOps);
            }
            return new RecvResult(RecvStatus.OK, opened.body, opened.isMedia, sender.userId, sender.deviceId,
                    parsed.epochId, parsed.msgIndex, opened.v2Auth, false, rollbackDetected, rollbackDetected, false, true, false);
        }

        WriteOp archiveOp = WriteOp.putArchive(new ArchiveEntry(
                wireId, chatId, sender.userId, sender.deviceId, effDate, opened.body, opened.isMedia, opened.v2Auth, false, true));
        EpochKeyRow consumedRow = new EpochKeyRow(chatId, ep.epochId.clone(), KEY_KIND_CONSUMED, parsed.senderIdx, parsed.msgIndex, null, wireId.clone(), now);

        List<WriteOp> primaryOps = new ArrayList<>(itemOps.size() + 4);
        primaryOps.addAll(itemOps);
        primaryOps.add(archiveOp);
        primaryOps.add(WriteOp.putEpochKey(consumedRow));
        if (sourceKind == KEY_KIND_SKIPPED || sourceKind == KEY_KIND_PENDING_ARCHIVE || sourceKind == KEY_KIND_VIEW_ONCE) {
            primaryOps.add(WriteOp.deleteEpochKey(chatId, ep.epochId.clone(), sourceKind, parsed.senderIdx, parsed.msgIndex));
        }
        if (chainAdvanced) {
            primaryOps.add(WriteOp.saveChatMeta(chatId, encodeChatState(st)));
        }

        if (!commitNow) {
            if (sourceKind == KEY_KIND_SKIPPED || sourceKind == KEY_KIND_PENDING_ARCHIVE || sourceKind == KEY_KIND_VIEW_ONCE) {
                overlay.put(epochKeyMapId(chatId, epHex, sourceKind, parsed.senderIdx, parsed.msgIndex), null);
            }
            overlay.put(epochKeyMapId(chatId, epHex, KEY_KIND_CONSUMED, parsed.senderIdx, parsed.msgIndex), consumedRow);
            batchOps.addAll(primaryOps);
            Arrays.fill(candidateMk, (byte) 0);
            Arrays.fill(prevChainKey, (byte) 0);
            return new RecvResult(RecvStatus.OK, opened.body, opened.isMedia, sender.userId, sender.deviceId,
                    parsed.epochId, parsed.msgIndex, opened.v2Auth, false, rollbackDetected, rollbackDetected, false, true, false);
        }

        boolean committed;
        try {
            committed = storage.commitBatch("recv_commit", Durability.NORMAL, primaryOps);
        } catch (RuntimeException err) {
            chats.remove(chatId);
            Arrays.fill(candidateMk, (byte) 0);
            Arrays.fill(prevChainKey, (byte) 0);
            throw err;
        }

        if (!committed) {
            List<WriteOp> fallbackOps = new ArrayList<>(itemOps.size() + 4);
            fallbackOps.addAll(itemOps);
            fallbackOps.add(WriteOp.putEpochKey(consumedRow));
            if (sourceKind == KEY_KIND_SKIPPED) {
                fallbackOps.add(WriteOp.deleteEpochKey(chatId, ep.epochId.clone(), KEY_KIND_SKIPPED, parsed.senderIdx, parsed.msgIndex));
            }
            if (sourceKind != KEY_KIND_PENDING_ARCHIVE) {
                fallbackOps.add(WriteOp.putEpochKey(new EpochKeyRow(
                        chatId, ep.epochId.clone(), KEY_KIND_PENDING_ARCHIVE, parsed.senderIdx, parsed.msgIndex,
                        candidateMk.clone(), wireId.clone(), now)));
            }
            if (chainAdvanced) {
                fallbackOps.add(WriteOp.saveChatMeta(chatId, encodeChatState(st)));
            }
            boolean fbOk;
            try {
                fbOk = storage.commitBatch("recv_archive_fallback", Durability.NORMAL, fallbackOps);
            } catch (RuntimeException err) {
                chats.remove(chatId);
                Arrays.fill(candidateMk, (byte) 0);
                Arrays.fill(prevChainKey, (byte) 0);
                throw err;
            }
            if (!fbOk) {
                targetChain.nextIndex = prevNextIdx;
                targetChain.chainKey = prevChainKey;
                targetChain.badJumpCount = prevBadJump;
                Arrays.fill(candidateMk, (byte) 0);
                return RecvResult.of(RecvStatus.DECRYPT_FAILED);
            }
        }

        Arrays.fill(candidateMk, (byte) 0);
        Arrays.fill(prevChainKey, (byte) 0);
        return new RecvResult(RecvStatus.OK, opened.body, opened.isMedia, sender.userId, sender.deviceId,
                parsed.epochId, parsed.msgIndex, opened.v2Auth, !committed, rollbackDetected, rollbackDetected, false, true, false);
    }

    // ---- Service messages: drafts & group voice calls (short TTL keys) --------------------------

    public String sealDraft(long chatId, byte[] body) {
        DeviceState d = ensureInitialized(0L);
        long now = clock.nowSeconds();
        EpochState ep = activeSendEpoch(chatId);
        if (ep == null || ep.draftKey == null || now - ep.createdAt >= SERVICE_KEY_MAX_LIFETIME_SECONDS) return null;
        return SpiderV2Codec.sealServiceV2(ep.draftKey, SpiderCodec.CONTEXT_DRAFT, ep.epochId, chatId, d.ownerUid, body, true, null);
    }

    public byte[] openDraft(long chatId, String wire) {
        DeviceState d = ensureInitialized(0L);
        byte[] epId = extractServiceEpochId(wire, SpiderCodec.CONTEXT_DRAFT);
        if (epId == null) return null;
        EpochState ep = chat(chatId).epochs.get(SpiderControl.toHex(epId));
        if (ep == null || ep.draftKey == null) return null;
        if (isDraftKeyExpired(ep, clock.nowSeconds())) return null;
        return SpiderV2Codec.openServiceV2(wire, ep.draftKey, SpiderCodec.CONTEXT_DRAFT, ep.epochId, chatId, d.ownerUid);
    }

    public String sealCallMessage(long chatId, long scopeId, long senderId, byte[] body) {
        long now = clock.nowSeconds();
        EpochState ep = activeSendEpoch(chatId);
        if (ep == null || ep.callKey == null || now - ep.createdAt >= SERVICE_KEY_MAX_LIFETIME_SECONDS) return null;
        return SpiderV2Codec.sealServiceV2(ep.callKey, SpiderCodec.CONTEXT_CALL, ep.epochId, scopeId, senderId, body, true, null);
    }

    public byte[] openCallMessage(long chatId, long scopeId, long senderId, String wire) {
        byte[] epId = extractServiceEpochId(wire, SpiderCodec.CONTEXT_CALL);
        if (epId == null) return null;
        EpochState ep = chat(chatId).epochs.get(SpiderControl.toHex(epId));
        if (ep == null || ep.callKey == null) return null;
        if (isCallKeyExpired(ep, clock.nowSeconds())) return null;
        return SpiderV2Codec.openServiceV2(wire, ep.callKey, SpiderCodec.CONTEXT_CALL, ep.epochId, scopeId, senderId);
    }

    // ---- Maintenance & key expiration -----------------------------------------------------------

    public boolean maintenance(long chatId) {
        DeviceState d = ensureInitialized(0L);
        ChatState st = chat(chatId);
        long now = clock.nowSeconds();
        long refTime = Math.min(now, d.lastSyncedAt);
        boolean metaChanged = false;
        List<WriteOp> ops = new ArrayList<>();

        for (String epHex : new ArrayList<>(st.epochs.keySet())) {
            EpochState ep = st.epochs.get(epHex);
            if (ep == null) continue;
            if (ep.draftKey != null && isDraftKeyExpired(ep, now)) {
                Arrays.fill(ep.draftKey, (byte) 0);
                ep.draftKey = null;
                metaChanged = true;
            }
            if (ep.callKey != null && isCallKeyExpired(ep, now)) {
                Arrays.fill(ep.callKey, (byte) 0);
                ep.callKey = null;
                metaChanged = true;
            }
            if (ep.supersededAt > 0L
                    && now - ep.supersededAt >= EPOCH_KEEP_SECONDS
                    && now - ep.installedAt >= EPOCH_KEEP_SECONDS) {
                zeroizeEpoch(ep);
                st.epochs.remove(epHex);
                ops.add(WriteOp.deleteAllEpochKeys(chatId, ep.epochId.clone()));
                metaChanged = true;
            }
        }

        for (EpochKeyRow row : storage.listEpochKeys(chatId, null, (byte) 0)) {
            if (!st.epochs.containsKey(SpiderControl.toHex(row.epochId))) continue;
            if (row.kind == KEY_KIND_SKIPPED && now - row.createdAt >= EPOCH_KEEP_SECONDS) {
                ops.add(WriteOp.deleteEpochKey(chatId, row.epochId, row.kind, row.senderIdx, row.msgIndex));
            } else if (row.kind == KEY_KIND_VIEW_ONCE && now - row.createdAt >= VIEW_ONCE_MAX_KEEP_SECONDS) {
                ops.add(WriteOp.deleteEpochKey(chatId, row.epochId, row.kind, row.senderIdx, row.msgIndex));
            }
        }

        if (st.seenEpochIds.size() > MIN_SEEN_EPOCHS) {
            List<Map.Entry<String, Long>> entries = new ArrayList<>(st.seenEpochIds.entrySet());
            entries.sort(Comparator.comparingLong(Map.Entry::getValue));
            for (Map.Entry<String, Long> e : entries) {
                if (st.seenEpochIds.size() <= MIN_SEEN_EPOCHS) break;
                if (!st.epochs.containsKey(e.getKey()) && refTime - e.getValue() > SEEN_EPOCHS_KEEP_SECONDS) {
                    st.seenEpochIds.remove(e.getKey());
                    metaChanged = true;
                }
            }
        }

        if (metaChanged) {
            ops.add(WriteOp.saveChatMeta(chatId, encodeChatState(st)));
        }
        if (!ops.isEmpty()) {
            commitOrClearChat(chatId, "maintenance", Durability.NORMAL, ops);
            return true;
        }
        return false;
    }

    public EpochState activeSendEpoch(long chatId) {
        return selectSendEpoch(chat(chatId), clock.nowSeconds(), true);
    }

    /** True if this v2 chat currently has a clean epoch that is sendable now or awaiting key confirmation. */
    public boolean hasSendableOrPendingCleanEpoch(long chatId) {
        ChatState st = chat(chatId);
        if (st.protocolVersion < 2) return false;
        return selectSendEpoch(st, clock.nowSeconds(), false) != null;
    }

    // ---- Internal helpers -----------------------------------------------------------------------

    private EpochState selectSendEpoch(ChatState st, long now, boolean requireConfirmedKeys) {
        DeviceState d = ensureInitialized(0L);
        // Never roll back sending to an older superseded epoch once a higher non-readOnly epoch was confirmed!
        int maxConfirmedSeq = 0;
        for (EpochState ep : st.epochs.values()) {
            if (!ep.readOnly && ep.pendingKeyPackets.isEmpty() && ep.epochSeq > maxConfirmedSeq) {
                maxConfirmedSeq = ep.epochSeq;
            }
        }
        EpochState best = null;
        for (EpochState ep : st.epochs.values()) {
            if (ep.epochSeq < maxConfirmedSeq) continue;
            if (!isEpochSendable(st, ep, d.ownerUid, d.deviceId, now, requireConfirmedKeys)) continue;
            if (best == null || compareEpochPrecedence(ep, best, now) > 0) {
                best = ep;
            }
        }
        return best;
    }

    private boolean isInActiveEpoch(ChatState st, long userId, long deviceId, long now) {
        EpochState active = selectSendEpoch(st, now, false);
        if (active == null) return false;
        for (SpiderV2Codec.Member m : active.members) {
            if (m.userId == userId && m.deviceId == deviceId) return true;
        }
        return false;
    }

    private boolean commitOrClearDevice(String stage, Durability durability, List<WriteOp> ops) {
        try {
            boolean ok = storage.commitBatch(stage, durability, ops);
            if (!ok) {
                device = null;
            }
            return ok;
        } catch (RuntimeException err) {
            device = null;
            throw err;
        }
    }

    private boolean commitOrClearChat(long chatId, String stage, Durability durability, List<WriteOp> ops) {
        try {
            boolean ok = storage.commitBatch(stage, durability, ops);
            if (!ok) {
                chats.remove(chatId);
            }
            return ok;
        } catch (RuntimeException err) {
            chats.remove(chatId);
            throw err;
        }
    }

    private EpochKeyRow getOverlayRow(Map<String, EpochKeyRow> overlay, long chatId, String epHex, byte[] epochId,
                                      byte kind, int senderIdx, int msgIndex) {
        String k = epochKeyMapId(chatId, epHex, kind, senderIdx, msgIndex);
        if (overlay.containsKey(k)) return overlay.get(k);
        return storage.getEpochKey(chatId, epochId, kind, senderIdx, msgIndex);
    }

    private SpiderV2Codec.Member selfMember() {
        DeviceState d = ensureInitialized(0L);
        return new SpiderV2Codec.Member(d.ownerUid, d.deviceId, d.ed25519Pub);
    }

    private SpiderV2Codec.PreKeySecret loadPreKeySecret(int preKeyId) {
        DeviceState d = ensureInitialized(0L);
        PreKeyMeta meta = d.preKeys.get(preKeyId);
        byte[] blob = storage.loadPreKey(preKeyId);
        if (meta == null || blob == null) return null;
        return decodePreKeySecret(blob, preKeyId, meta.x25519Pub, meta.mlkemPub);
    }

    private EpochState buildEpochState(long chatId, byte[] epochId, int epochSeq, long createdAt, long installedAt,
                                       long creatorUserId, long creatorDeviceId, byte[] membersHash,
                                       List<SpiderV2Codec.Member> members, byte[] epochSecret, boolean readOnly,
                                       List<String> pendingKeyPackets) {
        DeviceState d = ensureInitialized(0L);
        int myIdx = findMemberIndex(members, d.ownerUid, d.deviceId, d.ed25519Pub);
        if (myIdx < 0) throw new IllegalStateException("self missing in epoch members");
        SpiderV2Codec.ServiceKeys svc = SpiderV2Codec.deriveServiceKeys(epochSecret, chatId, epochId);
        byte[] draftKey = svc.draftKey;
        byte[] callKey = svc.callKey;
        if (installedAt - createdAt >= SERVICE_KEY_MAX_LIFETIME_SECONDS) {
            Arrays.fill(draftKey, (byte) 0);
            Arrays.fill(callKey, (byte) 0);
            draftKey = null;
            callKey = null;
        }
        ChainState sendChain = null;
        Map<Integer, ChainState> recvChains = new HashMap<>();
        for (int idx = 0; idx < members.size(); idx++) {
            byte[] ck0 = SpiderV2Codec.deriveChainKey0(epochSecret, chatId, epochId, epochSeq, membersHash, members.get(idx), idx);
            if (idx == myIdx) {
                // CRITICAL: own chain is ONLY sendChain — NEVER stored in recvChains!
                sendChain = new ChainState(0, ck0, 0, 0L);
            } else {
                recvChains.put(idx, new ChainState(0, ck0, 0, 0L));
            }
        }
        EpochState ep = new EpochState(
                epochId.clone(), epochSeq, createdAt, installedAt, 0L,
                creatorUserId, creatorDeviceId, membersHash.clone(), members, readOnly, myIdx, sendChain,
                svc.relayKey, svc.relayItemKey, draftKey, callKey, pendingKeyPackets);
        ep.recvChains.putAll(recvChains);
        return ep;
    }

    private static int findMemberIndex(List<SpiderV2Codec.Member> members, long userId, long deviceId, byte[] ed25519Pub) {
        for (int i = 0; i < members.size(); i++) {
            SpiderV2Codec.Member m = members.get(i);
            if (m.userId == userId && m.deviceId == deviceId && Arrays.equals(m.ed25519Pub, ed25519Pub)) return i;
        }
        return -1;
    }

    private static byte[] extractServiceEpochId(String wire, byte expectedSubtype) {
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        if (raw == null || raw.length < 2 + SpiderV2Codec.EPOCH_ID_BYTES
                || raw[0] != SpiderV2Codec.VERSION_SVC_V2 || raw[1] != expectedSubtype) {
            return null;
        }
        return SpiderCodec.slice(raw, 2, SpiderV2Codec.EPOCH_ID_BYTES);
    }

    private static boolean isDraftKeyExpired(EpochState ep, long now) {
        if (now - ep.createdAt >= SERVICE_KEY_MAX_LIFETIME_SECONDS) return true;
        return ep.supersededAt > 0L && now - ep.supersededAt >= DRAFT_KEY_KEEP_AFTER_SUPERSEDE_SECONDS;
    }

    private static boolean isCallKeyExpired(EpochState ep, long now) {
        if (now - ep.createdAt >= SERVICE_KEY_MAX_LIFETIME_SECONDS) return true;
        return ep.supersededAt > 0L && now - ep.supersededAt >= CALL_KEY_KEEP_AFTER_SUPERSEDE_SECONDS;
    }

    private static boolean scrubExpiredServiceKeys(ChatState st, long now) {
        boolean changed = false;
        for (EpochState ep : st.epochs.values()) {
            if (ep.draftKey != null && isDraftKeyExpired(ep, now)) {
                Arrays.fill(ep.draftKey, (byte) 0);
                ep.draftKey = null;
                changed = true;
            }
            if (ep.callKey != null && isCallKeyExpired(ep, now)) {
                Arrays.fill(ep.callKey, (byte) 0);
                ep.callKey = null;
                changed = true;
            }
        }
        return changed;
    }

    private static boolean isEpochSendable(ChatState st, EpochState ep, long myUid, long myDid, long now, boolean requireConfirmedKeys) {
        if (ep.readOnly) return false;
        if (now - ep.createdAt >= EPOCH_KEEP_SECONDS) return false;
        if (requireConfirmedKeys && !ep.pendingKeyPackets.isEmpty()) return false;
        for (SpiderV2Codec.Member m : ep.members) {
            if (m.userId == myUid && m.deviceId == myDid) continue;
            PeerDevice known = st.knownDevices.get(peerKey(m.userId, m.deviceId));
            if (known == null || !known.trusted || known.rejected) return false;
            if (!Arrays.equals(known.ed25519Pub, m.ed25519Pub)) return false;
        }
        return true;
    }

    private static void installEpochLocked(ChatState st, EpochState ep, long now) {
        String epHex = ep.epochIdHex();
        st.epochs.put(epHex, ep);
        st.seenEpochIds.put(epHex, now);
        if (ep.epochSeq > st.maxEpochSeq) st.maxEpochSeq = ep.epochSeq;
        EpochState winner = null;
        for (EpochState cand : st.epochs.values()) {
            if (cand.readOnly) continue;
            if (winner == null || compareEpochPrecedence(cand, winner, now) > 0) winner = cand;
        }
        for (EpochState cand : st.epochs.values()) {
            if (cand == winner) {
                cand.supersededAt = 0L;
            } else if (cand.supersededAt == 0L) {
                cand.supersededAt = now;
            }
        }
        scrubExpiredServiceKeys(st, now);
    }

    private static int compareEpochPrecedence(EpochState a, EpochState b, long now) {
        if (a.epochSeq != b.epochSeq) return Long.compare(a.epochSeq & 0xffffffffL, b.epochSeq & 0xffffffffL);
        long maxAllowed = now + MAX_CLOCK_SKEW_SECONDS;
        long ac = Math.min(a.createdAt, maxAllowed);
        long bc = Math.min(b.createdAt, maxAllowed);
        if (ac != bc) return Long.compare(ac, bc);
        return SpiderV2Codec.compareEpochIdUnsigned(a.epochId, b.epochId);
    }

    private static List<WriteOp> collapseBatchOps(long chatId, byte[] finalMetaBytes, List<WriteOp> rawOps) {
        Map<String, WriteOp> keyState = new LinkedHashMap<>();
        List<WriteOp> archiveOps = new ArrayList<>();
        for (WriteOp op : rawOps) {
            if (op.type == WriteOpType.PUT_ARCHIVE) {
                archiveOps.add(op);
            } else if (op.type == WriteOpType.PUT_EPOCH_KEY) {
                String k = epochKeyMapId(op.row.chatId, SpiderControl.toHex(op.row.epochId), op.row.kind, op.row.senderIdx, op.row.msgIndex);
                keyState.put(k, op);
            } else if (op.type == WriteOpType.DELETE_EPOCH_KEY) {
                String k = epochKeyMapId(op.chatId, SpiderControl.toHex(op.epochId), op.kind, op.senderIdx, op.msgIndex);
                WriteOp prev = keyState.get(k);
                if (prev != null && prev.type == WriteOpType.PUT_EPOCH_KEY) {
                    keyState.remove(k);
                } else {
                    keyState.put(k, op);
                }
            }
        }
        List<WriteOp> out = new ArrayList<>(archiveOps.size() + keyState.size() + 1);
        out.addAll(archiveOps);
        out.addAll(keyState.values());
        out.add(WriteOp.saveChatMeta(chatId, finalMetaBytes));
        return out;
    }

    private static void zeroizeEpoch(EpochState ep) {
        Arrays.fill(ep.sendChain.chainKey, (byte) 0);
        for (ChainState c : ep.recvChains.values()) Arrays.fill(c.chainKey, (byte) 0);
        Arrays.fill(ep.relayKey, (byte) 0);
        Arrays.fill(ep.relayItemKey, (byte) 0);
        zeroize(ep.draftKey);
        zeroize(ep.callKey);
        ep.draftKey = null;
        ep.callKey = null;
        ep.pendingKeyPackets.clear();
    }

    private static void zeroize(byte[] a) {
        if (a != null) Arrays.fill(a, (byte) 0);
    }

    private static String peerKey(long uid, long did) {
        return uid + ":" + did;
    }

    private static String epochKeyMapId(long chatId, String epochIdHex, byte kind, int senderIdx, int msgIndex) {
        return chatId + "|" + epochIdHex + "|" + kind + "|" + senderIdx + "|" + msgIndex;
    }

    private static long randomPositiveLong() {
        byte[] b = SpiderCrypto.randomBytes(8);
        long v = ByteBuffer.wrap(b).getLong() & Long.MAX_VALUE;
        return v == 0L ? 1L : v;
    }

    // ---- Cross-platform binary serialization (SPV2 v2, byte-identical to engine.ts) -------------

    public static byte[] encodePreKeySecret(byte[] x25519Priv, byte[] mlkemPriv) {
        ByteBuffer b = ByteBuffer.allocate(STATE_MAGIC.length + 2 + 4 + x25519Priv.length + 4 + mlkemPriv.length);
        b.put(STATE_MAGIC).put(STATE_VERSION).put(KIND_PREKEY)
                .putInt(x25519Priv.length).put(x25519Priv)
                .putInt(mlkemPriv.length).put(mlkemPriv);
        return b.array();
    }

    public static SpiderV2Codec.PreKeySecret decodePreKeySecret(byte[] raw) {
        return decodePreKeySecret(raw, 0, new byte[SpiderPq.X25519_BYTES], new byte[SpiderPq.MLKEM_PUBLIC_BYTES]);
    }

    public static SpiderV2Codec.PreKeySecret decodePreKeySecret(byte[] raw, int preKeyId, byte[] x25519Pub, byte[] mlkemPub) {
        if (raw == null || raw.length < 14 || !hasMagic(raw, KIND_PREKEY)) return null;
        ByteBuffer b = ByteBuffer.wrap(raw, 6, raw.length - 6);
        int xl = b.getInt();
        if (xl != SpiderPq.X25519_BYTES || b.remaining() < xl + 4) return null;
        byte[] x = take(b, xl);
        int ml = b.getInt();
        if (ml <= 0 || b.remaining() != ml) return null;
        byte[] m = take(b, ml);
        return new SpiderV2Codec.PreKeySecret(preKeyId, x, x25519Pub, m, mlkemPub);
    }

    public static byte[] encodeDeviceState(DeviceState d) {
        List<PreKeyMeta> pks = new ArrayList<>(d.preKeys.values());
        pks.sort(Comparator.comparingInt(a -> a.preKeyId));
        int pkEntryBytes = 4 + 8 + 8 + SpiderPq.X25519_BYTES + SpiderPq.MLKEM_PUBLIC_BYTES;
        ByteBuffer b = ByteBuffer.allocate(6 + 8 + 8 + SpiderPq.ED25519_PUBLIC_BYTES * 2 + 4 + 8 + 4 + pks.size() * pkEntryBytes);
        b.put(STATE_MAGIC).put(STATE_VERSION).put(KIND_DEVICE)
                .putLong(d.ownerUid).putLong(d.deviceId)
                .put(d.ed25519Pub).put(d.ed25519Priv)
                .putInt(d.currentPreKeyId)
                .putLong(d.lastSyncedAt)
                .putInt(pks.size());
        for (PreKeyMeta pk : pks) {
            b.putInt(pk.preKeyId).putLong(pk.createdAt).putLong(pk.replacedAt)
                    .put(pk.x25519Pub).put(pk.mlkemPub);
        }
        return b.array();
    }

    public static DeviceState decodeDeviceState(byte[] raw) {
        if (raw == null || raw.length < 6 + 16 + 64 + 4 + 8 + 4 || !hasMagic(raw, KIND_DEVICE)) return null;
        ByteBuffer b = ByteBuffer.wrap(raw, 6, raw.length - 6);
        long ownerUid = b.getLong();
        long deviceId = b.getLong();
        byte[] edPub = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
        byte[] edPriv = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
        int curId = b.getInt();
        long lastSyncedAt = b.getLong();
        int n = b.getInt();
        DeviceState d = new DeviceState(ownerUid, deviceId, edPub, edPriv, curId, lastSyncedAt);
        for (int i = 0; i < n; i++) {
            int id = b.getInt();
            long cr = b.getLong();
            long rep = b.getLong();
            byte[] xp = take(b, SpiderPq.X25519_BYTES);
            byte[] mp = take(b, SpiderPq.MLKEM_PUBLIC_BYTES);
            d.preKeys.put(id, new PreKeyMeta(id, cr, rep, xp, mp));
        }
        return d;
    }

    public static byte[] encodeChatState(ChatState st) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        write(out, ByteBuffer.allocate(6 + 8 + 1 + 1 + 8 + 8 + 4)
                .put(STATE_MAGIC).put(STATE_VERSION).put(KIND_CHAT)
                .putLong(st.chatId).put((byte) st.protocolVersion).put((byte) (st.confirmNewDevices ? 1 : 0))
                .putLong(st.v2ReadySince).putLong(st.v2UpgradedAt).putInt(st.maxEpochSeq).array());

        // legacyV1Keys
        List<Map.Entry<Integer, byte[]>> v1s = new ArrayList<>(st.legacyV1Keys.entrySet());
        v1s.sort(Comparator.comparingInt(Map.Entry::getKey));
        ByteBuffer bv1 = ByteBuffer.allocate(4 + v1s.size() * (4 + SpiderCrypto.KEY_BYTES));
        bv1.putInt(v1s.size());
        for (Map.Entry<Integer, byte[]> e : v1s) bv1.putInt(e.getKey()).put(e.getValue());
        write(out, bv1.array());

        // seenEpochIds
        List<Map.Entry<String, Long>> seen = new ArrayList<>(st.seenEpochIds.entrySet());
        seen.sort(Map.Entry.comparingByKey());
        ByteBuffer bSeen = ByteBuffer.allocate(4 + seen.size() * (SpiderV2Codec.EPOCH_ID_BYTES + 8));
        bSeen.putInt(seen.size());
        for (Map.Entry<String, Long> e : seen) bSeen.put(SpiderArchiveCodec.fromHex(e.getKey())).putLong(e.getValue());
        write(out, bSeen.array());

        // rotationTimestamps
        ByteBuffer bRot = ByteBuffer.allocate(4 + st.rotationTimestamps.size() * 8);
        bRot.putInt(st.rotationTimestamps.size());
        for (long ts : st.rotationTimestamps) bRot.putLong(ts);
        write(out, bRot.array());

        // knownDevices
        List<PeerDevice> peers = new ArrayList<>(st.knownDevices.values());
        peers.sort((a, b) -> {
            int c = Long.compare(a.userId, b.userId);
            return c != 0 ? c : Long.compare(a.deviceId, b.deviceId);
        });
        writeInt(out, peers.size());
        for (PeerDevice p : peers) {
            boolean hasPk = p.x25519Pub != null && p.mlkemPub != null;
            int flags = (p.trusted ? 1 : 0) | (p.rejected ? 2 : 0) | (p.verified ? 4 : 0) | (hasPk ? 8 : 0);
            ByteBuffer bp = ByteBuffer.allocate(16 + SpiderPq.ED25519_PUBLIC_BYTES + 1 + 8 + 2 + 4 + 8 + 4 + 8
                    + (hasPk ? SpiderPq.X25519_BYTES + SpiderPq.MLKEM_PUBLIC_BYTES : 0));
            bp.putLong(p.userId).putLong(p.deviceId).put(p.ed25519Pub).put((byte) flags)
                    .putLong(p.rejectedAt)
                    .putShort((short) p.capsLevel)
                    .putInt(p.highestPreKeyId).putLong(p.preKeyCreated)
                    .putInt(p.ackedMyPreKeyId).putLong(p.firstSeenAt);
            if (hasPk) bp.put(p.x25519Pub).put(p.mlkemPub);
            write(out, bp.array());
        }

        // pendingMembers
        List<Map.Entry<String, List<SpiderV2Codec.Member>>> pmEntries = new ArrayList<>(st.pendingMembers.entrySet());
        pmEntries.sort(Map.Entry.comparingByKey());
        writeInt(out, pmEntries.size());
        for (Map.Entry<String, List<SpiderV2Codec.Member>> e : pmEntries) {
            List<SpiderV2Codec.Member> list = e.getValue();
            ByteBuffer bpm = ByteBuffer.allocate(SpiderV2Codec.MEMBERS_HASH_BYTES + 2 + list.size() * (16 + SpiderPq.ED25519_PUBLIC_BYTES));
            bpm.put(SpiderArchiveCodec.fromHex(e.getKey())).putShort((short) list.size());
            for (SpiderV2Codec.Member m : list) bpm.putLong(m.userId).putLong(m.deviceId).put(m.ed25519Pub);
            write(out, bpm.array());
        }

        // epochs
        List<EpochState> eps = new ArrayList<>(st.epochs.values());
        eps.sort(Comparator.comparing(EpochState::epochIdHex));
        writeInt(out, eps.size());
        for (EpochState ep : eps) {
            List<Map.Entry<Integer, ChainState>> rcs = new ArrayList<>(ep.recvChains.entrySet());
            rcs.sort(Comparator.comparingInt(Map.Entry::getKey));
            int headLen = SpiderV2Codec.EPOCH_ID_BYTES + 4 + 8 + 8 + 8 + 16 + SpiderV2Codec.MEMBERS_HASH_BYTES + 1 + 2 + 2
                    + ep.members.size() * (16 + SpiderPq.ED25519_PUBLIC_BYTES)
                    + 4 + SpiderCrypto.KEY_BYTES + 2 + rcs.size() * (2 + 4 + SpiderCrypto.KEY_BYTES + 4 + 8)
                    + SpiderCrypto.KEY_BYTES * 2
                    + 1 + (ep.draftKey != null ? SpiderCrypto.KEY_BYTES : 0)
                    + 1 + (ep.callKey != null ? SpiderCrypto.KEY_BYTES : 0)
                    + 2;
            ByteBuffer be = ByteBuffer.allocate(headLen);
            be.put(ep.epochId).putInt(ep.epochSeq)
                    .putLong(ep.createdAt).putLong(ep.installedAt).putLong(ep.supersededAt)
                    .putLong(ep.creatorUserId).putLong(ep.creatorDeviceId)
                    .put(ep.membersHash).put((byte) (ep.readOnly ? 1 : 0))
                    .putShort((short) ep.myIdx).putShort((short) ep.members.size());
            for (SpiderV2Codec.Member m : ep.members) be.putLong(m.userId).putLong(m.deviceId).put(m.ed25519Pub);
            be.putInt(ep.sendChain.nextIndex).put(ep.sendChain.chainKey);
            be.putShort((short) rcs.size());
            for (Map.Entry<Integer, ChainState> rc : rcs) {
                ChainState c = rc.getValue();
                be.putShort((short) rc.getKey().intValue())
                        .putInt(c.nextIndex).put(c.chainKey).putInt(c.badJumpCount).putLong(c.badJumpWindowAt);
            }
            be.put(ep.relayKey).put(ep.relayItemKey);
            if (ep.draftKey != null) be.put((byte) 1).put(ep.draftKey);
            else be.put((byte) 0);
            if (ep.callKey != null) be.put((byte) 1).put(ep.callKey);
            else be.put((byte) 0);
            be.putShort((short) ep.pendingKeyPackets.size());
            write(out, be.array());
            for (String pkt : ep.pendingKeyPackets) {
                byte[] pb = pkt.getBytes(StandardCharsets.UTF_8);
                writeInt(out, pb.length);
                write(out, pb);
            }
        }
        return out.toByteArray();
    }

    public static ChatState decodeChatState(byte[] raw) {
        if (raw == null || raw.length < 36 || !hasMagic(raw, KIND_CHAT)) return null;
        ByteBuffer b = ByteBuffer.wrap(raw, 6, raw.length - 6);
        long chatId = b.getLong();
        ChatState st = new ChatState(chatId);
        st.protocolVersion = b.get() & 0xff;
        st.confirmNewDevices = b.get() != 0;
        st.v2ReadySince = b.getLong();
        st.v2UpgradedAt = b.getLong();
        st.maxEpochSeq = b.getInt();

        int v1n = b.getInt();
        for (int i = 0; i < v1n; i++) st.legacyV1Keys.put(b.getInt(), take(b, SpiderCrypto.KEY_BYTES));

        int sn = b.getInt();
        for (int i = 0; i < sn; i++) st.seenEpochIds.put(SpiderControl.toHex(take(b, SpiderV2Codec.EPOCH_ID_BYTES)), b.getLong());

        int rn = b.getInt();
        for (int i = 0; i < rn; i++) st.rotationTimestamps.add(b.getLong());

        int kn = b.getInt();
        for (int i = 0; i < kn; i++) {
            long uid = b.getLong();
            long did = b.getLong();
            byte[] ed = take(b, SpiderPq.ED25519_PUBLIC_BYTES);
            int fl = b.get() & 0xff;
            long rejectedAt = b.getLong();
            int caps = b.getShort() & 0xffff;
            int hp = b.getInt();
            long pc = b.getLong();
            int acked = b.getInt();
            long fs = b.getLong();
            byte[] xp = (fl & 8) != 0 ? take(b, SpiderPq.X25519_BYTES) : null;
            byte[] mp = (fl & 8) != 0 ? take(b, SpiderPq.MLKEM_PUBLIC_BYTES) : null;
            PeerDevice p = new PeerDevice(uid, did, ed, (fl & 1) != 0, (fl & 2) != 0, rejectedAt, (fl & 4) != 0,
                    caps, hp, pc, xp, mp, acked, fs);
            st.knownDevices.put(p.key(), p);
        }

        int pmn = b.getInt();
        for (int i = 0; i < pmn; i++) {
            String mh = SpiderControl.toHex(take(b, SpiderV2Codec.MEMBERS_HASH_BYTES));
            int mc = b.getShort() & 0xffff;
            List<SpiderV2Codec.Member> list = new ArrayList<>(mc);
            for (int j = 0; j < mc; j++) {
                list.add(new SpiderV2Codec.Member(b.getLong(), b.getLong(), take(b, SpiderPq.ED25519_PUBLIC_BYTES)));
            }
            st.pendingMembers.put(mh, list);
        }

        int en = b.getInt();
        for (int i = 0; i < en; i++) {
            byte[] epochId = take(b, SpiderV2Codec.EPOCH_ID_BYTES);
            int epochSeq = b.getInt();
            long createdAt = b.getLong();
            long installedAt = b.getLong();
            long supersededAt = b.getLong();
            long creatorUid = b.getLong();
            long creatorDid = b.getLong();
            byte[] membersHash = take(b, SpiderV2Codec.MEMBERS_HASH_BYTES);
            boolean readOnly = b.get() != 0;
            int myIdx = b.getShort() & 0xffff;
            int mc = b.getShort() & 0xffff;
            List<SpiderV2Codec.Member> members = new ArrayList<>(mc);
            for (int j = 0; j < mc; j++) {
                members.add(new SpiderV2Codec.Member(b.getLong(), b.getLong(), take(b, SpiderPq.ED25519_PUBLIC_BYTES)));
            }
            ChainState sendChain = new ChainState(b.getInt(), take(b, SpiderCrypto.KEY_BYTES), 0, 0L);
            int rcn = b.getShort() & 0xffff;
            Map<Integer, ChainState> recvChains = new HashMap<>();
            for (int j = 0; j < rcn; j++) {
                int idx = b.getShort() & 0xffff;
                recvChains.put(idx, new ChainState(b.getInt(), take(b, SpiderCrypto.KEY_BYTES), b.getInt(), b.getLong()));
            }
            byte[] relayKey = take(b, SpiderCrypto.KEY_BYTES);
            byte[] relayItemKey = take(b, SpiderCrypto.KEY_BYTES);
            byte[] draftKey = b.get() != 0 ? take(b, SpiderCrypto.KEY_BYTES) : null;
            byte[] callKey = b.get() != 0 ? take(b, SpiderCrypto.KEY_BYTES) : null;
            int pktCount = b.getShort() & 0xffff;
            List<String> pendingPkts = new ArrayList<>(pktCount);
            for (int j = 0; j < pktCount; j++) {
                int plen = b.getInt();
                pendingPkts.add(new String(take(b, plen), StandardCharsets.UTF_8));
            }
            EpochState ep = new EpochState(
                    epochId, epochSeq, createdAt, installedAt, supersededAt,
                    creatorUid, creatorDid, membersHash, members, readOnly, myIdx, sendChain,
                    relayKey, relayItemKey, draftKey, callKey, pendingPkts);
            ep.recvChains.putAll(recvChains);
            st.epochs.put(ep.epochIdHex(), ep);
        }
        return st;
    }

    private static boolean hasMagic(byte[] raw, byte kind) {
        return raw.length >= 6
                && raw[0] == STATE_MAGIC[0] && raw[1] == STATE_MAGIC[1]
                && raw[2] == STATE_MAGIC[2] && raw[3] == STATE_MAGIC[3]
                && raw[4] == STATE_VERSION && raw[5] == kind;
    }

    private static byte[] take(ByteBuffer b, int len) {
        byte[] out = new byte[len];
        b.get(out);
        return out;
    }

    private static void write(ByteArrayOutputStream out, byte[] data) {
        out.write(data, 0, data.length);
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xff);
        out.write((v >>> 16) & 0xff);
        out.write((v >>> 8) & 0xff);
        out.write(v & 0xff);
    }
}
