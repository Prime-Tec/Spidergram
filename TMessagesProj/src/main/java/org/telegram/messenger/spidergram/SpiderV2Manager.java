/*
 * Spidergram: Android v2 protocol runtime manager (Release B, Part 2).
 * Owns strictly one SpiderV2Engine + SpiderV2Store singleton per Telegram account (ownerUid),
 * server-anchored monotonic clock, exact markSynced() gating, unknown-epoch key search & live
 * redraw/notification refresh, retry-safe sent-wire cache, and v1 -> v2 migration.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single process-wide runtime for Spidergram v2 on Android.
 *
 * <p>All UI, network deserialization, storage queue, notification wakeups, widget reads, and relay
 * polling share the exact same {@link AccountRuntime} per {@code ownerUid}, preventing duplicate
 * engine instances on the same SQLite database.
 */
public final class SpiderV2Manager {

    private static final long UNKNOWN_SEARCH_COOLDOWN_MS = 5L * 60_000L;
    private static final long NEED_EPOCH_COOLDOWN_SEC = 3600L;
    private static final long CATCHUP_OFFLINE_THRESHOLD_SEC = 3600L;
    private static final long CATCHUP_SINCE_GRACE_SEC = 3600L;
    private static final int CATCHUP_PAGE_SIZE = 50;
    private static final int CATCHUP_PAGES_PER_PASS = 100;
    private static final long CATCHUP_CONTINUATION_DELAY_MS = 1200L;
    private static final long CATCHUP_MAX_HOLD_SECONDS = 7L * 86400L;
    private static final int MAX_CATCHUP_TOTAL_PAGES_PER_DIALOG = 2000;
    private static final int MAX_CATCHUP_TRANSIENT_RETRIES = 6;
    private static final long EPOCH_REFRESH_LEADER_STEP_MS = 2000L;
    private static final long EPOCH_REFRESH_LEADER_MAX_DELAY_MS = 12_000L;
    private static final long EPOCH_AUTO_REFRESH_FAIL_COOLDOWN_MS = 15_000L;
    private static final int MAX_PENDING_SEND_RETRIES_PER_MSG = 2;
    private static final String META_CATCHUP_CURSOR_PREFIX = "catchup_cur:";
    private static final String META_SENDABLE_SEQ_PREFIX = "v2_sendable_seq:";

    /** Result of preparing a v2 chat for an explicit outgoing message send. */
    enum EpochSendReady {
        SENDABLE,
        KEYS_PENDING,
        /** The server is being asked who is in the group, see {@link #askWhoIsHere}. */
        MEMBER_CHECK,
        NO_KEY
    }
    private static final int SEARCH_EPOCH_MAX_PAGES = 10;
    private static final long SEARCH_EPOCH_WINDOW_BACK_SEC = 7L * 86400L;
    private static final long SYNC_FRESHNESS_MAX_SEC = 1800L;
    private static final long INFLIGHT_KEY_PACKET_TTL_MS = 30_000L;
    private static final long SYNC_MIN_INTERVAL_MS = 60_000L;
    private static final long SENT_CACHE_TTL_SEC = 14L * 86400L;
    private static final long PENDING_WIRE_TTL_SEC = 7L * 86400L;
    private static final long LEGACY_IDENTITY_PRUNE_GRACE_SEC = 14L * 86400L;
    private static final long MIN_VALID_UNIX = 1_700_000_000L;

    /** Relay mailbox credentials derived from one live v2 epoch. */
    static final class RelayBox {
        final String epochHex;
        final int epochSeq;
        final long createdAt;
        final byte[] relayKey;
        final byte[] relayItemKey;

        RelayBox(String epochHex, int epochSeq, long createdAt, byte[] relayKey, byte[] relayItemKey) {
            this.epochHex = epochHex;
            this.epochSeq = epochSeq;
            this.createdAt = createdAt;
            this.relayKey = relayKey;
            this.relayItemKey = relayItemKey;
        }
    }

    /** Device still holding back a v1 -> v2 chat upgrade (shown in "Защита чата"). */
    public static final class WaitingPeer {
        public final String deviceKey;
        public final long userId;
        public final long deviceId;
        public final String code;
        public final boolean missingPreKey;
        public final boolean silentOver10Days;
        public final long silentDays;

        WaitingPeer(String deviceKey, long userId, long deviceId, String code,
                    boolean missingPreKey, boolean silentOver10Days, long silentDays) {
            this.deviceKey = deviceKey;
            this.userId = userId;
            this.deviceId = deviceId;
            this.code = code;
            this.missingPreKey = missingPreKey;
            this.silentOver10Days = silentOver10Days;
            this.silentDays = silentDays;
        }
    }

    /** Summary of v2 upgrade & code-format state for the chat security screen. */
    public static final class UpgradeStatus {
        public final boolean onV2;
        public final long v2ReadySince;
        public final int daysUntilV2;
        public final long activeEpochCreated;
        public final List<WaitingPeer> waitingPeers;
        public final boolean showCodeFormatNotice;

        UpgradeStatus(boolean onV2, long v2ReadySince, int daysUntilV2, long activeEpochCreated,
                      List<WaitingPeer> waitingPeers, boolean showCodeFormatNotice) {
            this.onV2 = onV2;
            this.v2ReadySince = v2ReadySince;
            this.daysUntilV2 = daysUntilV2;
            this.activeEpochCreated = activeEpochCreated;
            this.waitingPeers = waitingPeers;
            this.showCodeFormatNotice = showCodeFormatNotice;
        }
    }

    /** One account's isolated v2 runtime (one engine + one store + one serialization lock). */
    static final class AccountRuntime {
        final long ownerUid;
        final Object engineLock = new Object();
        final SpiderV2Store store;
        final SpiderV2Engine engine;
        final Map<String, Long> epochToDialog = new ConcurrentHashMap<>();
        final Map<String, Long> unknownSearchAtMs = new ConcurrentHashMap<>();
        final Map<Long, Long> lastNeedEpochAtSec = new ConcurrentHashMap<>();
        final Map<String, byte[]> viewOnceWireByMsg = Collections.synchronizedMap(
                new LinkedHashMap<String, byte[]>(64, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                        return size() > 512;
                    }
                });
        final Map<String, String> sentWireLru = Collections.synchronizedMap(
                new LinkedHashMap<String, String>(64, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                        return size() > 256;
                    }
                });
        final Map<String, Long> inFlightKeyPackets = new ConcurrentHashMap<>();
        /** By dialog; guarded by engineLock, see {@link #heldLocked}. */
        final Map<Long, List<HeldPacket>> held = new HashMap<>();
        /** Packets Telegram has not confirmed yet, by dialog; guarded by engineLock. */
        final Map<Long, List<UnsentPacket>> telegramQueue = new HashMap<>();
        /** Dialog -> the wire id of this device's own ANNOUNCE_V2 that nobody has confirmed yet. */
        final Map<Long, String> announceOnItsWay = new ConcurrentHashMap<>();
        final Map<Long, Long> announcedAtMs = new ConcurrentHashMap<>();
        /** The same by the clock of the server. */
        final Map<Long, Long> announcedAt = new ConcurrentHashMap<>();
        /** Groups the server is asked about, see {@link #askWhoIsHere}: the next time (v2Queue only). */
        final Map<Long, Runnable> asking = new HashMap<>();
        /** Devices (dialog/user:device) that have introduced themselves a short time ago and wait for a decision. */
        final Set<String> recentlyAnnounced = Collections.newSetFromMap(new ConcurrentHashMap<>());
        final Object retryLock = new Object();
        final Map<Long, List<MessageObject>> pendingSendRetries = new HashMap<>();
        final Map<Integer, Integer> retryAttemptsByMsgId = new ConcurrentHashMap<>();
        final Set<Long> scheduledEpochRefresh = Collections.newSetFromMap(new ConcurrentHashMap<>());
        final Map<Long, Long> lastAutoEpochRefreshFailMs = new ConcurrentHashMap<>();
        /** Per-dialog syncGeneration for which Phase 1 top sweep has completed. */
        final Map<Long, Long> catchupTopSweptGen = new ConcurrentHashMap<>();
        volatile long syncGeneration = 1L;
        volatile long syncEpochStartedAtSec;
        volatile boolean telegramSynced;
        volatile long telegramSyncedGen;
        volatile long telegramSyncedAtSec;
        volatile long telegramSyncedElapsedSec;
        volatile boolean telegramCatchupRunning;
        volatile boolean relaySynced;
        volatile long relaySyncedGen;
        volatile long relaySyncedAtSec;
        volatile long relaySyncedElapsedSec;
        volatile long lastMarkSyncedMs;
        volatile long lastPartialMaintSec;
        volatile boolean migratedFromV1;
        volatile boolean hasCodeNotice;
        volatile boolean forgotten;

        AccountRuntime(long ownerUid) {
            this.ownerUid = ownerUid;
            this.store = new SpiderV2Store(ownerUid);
            this.engine = new SpiderV2Engine(ownerUid, store, () -> serverNowSeconds(accountForUid(ownerUid)));
        }
    }

    private static final ConcurrentHashMap<Long, AccountRuntime> runtimes = new ConcurrentHashMap<>();
    /** When the start of an account last failed because its device could not be read or written down. */
    private static final ConcurrentHashMap<Long, Long> startFailedAtMs = new ConcurrentHashMap<>();
    private static final long START_AGAIN_MS = 5_000L;
    private static final ConcurrentHashMap<Long, Boolean> accountsWithV2 = new ConcurrentHashMap<>();
    private static volatile boolean anyV2;
    private static final DispatchQueue v2Queue = new DispatchQueue("spiderV2Queue");

    /** A key-exchange packet that is fine, but waits for a decision, for the list of admins or for another packet. */
    private static final class HeldPacket {
        final String wire;
        final long senderId;
        final long date;
        final boolean fromRelay;
        final byte[] relayKey;
        final long heldAt;

        HeldPacket(String wire, long senderId, long date, boolean fromRelay, byte[] relayKey, long heldAt) {
            this.wire = wire;
            this.senderId = senderId;
            this.date = date;
            this.fromRelay = fromRelay;
            this.relayKey = relayKey;
            this.heldAt = heldAt;
        }
    }

    /** A packet of an epoch on its way to Telegram: the mailbox having it says nothing about Telegram. */
    private static final class UnsentPacket {
        final String epochHex;
        final String wire;

        UnsentPacket(String epochHex, String wire) {
            this.epochHex = epochHex;
            this.wire = wire;
        }
    }

    private static final long RECENT_ANNOUNCE_SEC = 2L * 86400L;
    private static final long ANNOUNCE_AGAIN_MS = 60_000L;
    private static final String META_HELD_PREFIX = "held:";
    private static final String META_TELEGRAM_QUEUE_PREFIX = "tgq:";
    private static final int MAX_HELD_PER_CHAT = 64;
    private static final long ASK_WHO_IS_HERE_MS = 30_000L;
    /** The service message about a departure, "dialogId:userId" -> its id. */
    private static final String META_LEFT_IN_PREFIX = "left_in:";
    private static final long HELD_KEEP_SEC = 7L * 86400L;

    // ---- Server-anchored monotonic clock (immune to phone clock manipulation, Item 7) -----------

    private static final Object clockLock = new Object();
    private static volatile long anchoredServerTimeSec;
    private static volatile long anchoredElapsedSec;
    private static volatile boolean hasFreshServerTime;
    private static volatile long persistedServerTimeSec;
    private static volatile long testClockOffsetSec;
    private static volatile boolean testBlockServerTime;

    private SpiderV2Manager() {
    }

    private static long elapsedSec() {
        try {
            return SystemClock.elapsedRealtime() / 1000L;
        } catch (Throwable ignore) {
            return System.currentTimeMillis() / 1000L;
        }
    }

    /** Records an authoritative server timestamp (Telegram MTProto or Yandex Cloud HTTP Date). */
    public static void noteServerTime(long serverSec) {
        if (testBlockServerTime || serverSec < MIN_VALID_UNIX) {
            return;
        }
        long el = elapsedSec();
        boolean persist = false;
        synchronized (clockLock) {
            if (anchoredServerTimeSec >= MIN_VALID_UNIX) {
                long currentAnchoredNow = anchoredServerTimeSec + Math.max(0L, el - anchoredElapsedSec);
                if (serverSec < currentAnchoredNow && currentAnchoredNow - serverSec <= SpiderV2Engine.MAX_CLOCK_SKEW_SECONDS) {
                    hasFreshServerTime = true;
                    return;
                }
            }
            long prev = persistedServerTimeSec;
            anchoredServerTimeSec = serverSec;
            anchoredElapsedSec = el;
            hasFreshServerTime = true;
            if (serverSec > prev) {
                persistedServerTimeSec = serverSec;
                if (serverSec - prev >= 300L) {
                    persist = true;
                }
            }
        }
        if (persist) {
            long snap = serverSec;
            v2Queue.postRunnable(() -> {
                for (AccountRuntime rt : runtimes.values()) {
                    if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) continue;
                    try {
                        rt.store.putMeta("last_server_time", Long.toString(snap));
                    } catch (Throwable ignore) {
                    }
                }
            });
        }
    }

    /** Authoritative server unix seconds, anchored to monotonic elapsedRealtime(). */
    public static long serverNowSeconds(int account) {
        long anchor = anchoredServerTimeSec;
        if (anchor >= MIN_VALID_UNIX) {
            long delta = Math.max(0L, elapsedSec() - anchoredElapsedSec);
            return anchor + delta + testClockOffsetSec;
        }
        if (account >= 0) {
            try {
                ConnectionsManager cm = ConnectionsManager.getInstance(account);
                int state = cm.getConnectionState();
                long t = cm.getCurrentTime();
                if (t >= MIN_VALID_UNIX) {
                    if (state == ConnectionsManager.ConnectionStateConnected) {
                        noteServerTime(t);
                    }
                    return t + testClockOffsetSec;
                }
            } catch (Throwable ignore) {
            }
        }
        long persisted = persistedServerTimeSec;
        long wall = System.currentTimeMillis() / 1000L;
        if (persisted >= MIN_VALID_UNIX) {
            // Never jump past a persisted server clock on an unverified offline reboot if wall clock was skewed
            long chosen = Math.abs(wall - persisted) > 86400L ? persisted : Math.max(persisted, wall);
            return chosen + testClockOffsetSec;
        }
        return wall + testClockOffsetSec;
    }

    public static boolean hasVerifiedServerTime() {
        return hasFreshServerTime;
    }

    /** Emulator/test-only clock offset (in seconds) for 35-day offline & 7-day upgrade verification. */
    public static void setTestClockOffsetSeconds(long offsetSec) {
        testClockOffsetSec = offsetSec;
    }

    /** Emulator/test-only: resets fresh server time flag to verify clock-skew protection without network. */
    public static void setTestFreshServerTime(boolean fresh) {
        hasFreshServerTime = fresh;
        if (!fresh) {
            synchronized (clockLock) {
                anchoredServerTimeSec = 0L;
                anchoredElapsedSec = 0L;
            }
        }
    }

    // ---- Runtime lifecycle & seamless v1 -> v2 migration ----------------------------------------

    static AccountRuntime runtime(long ownerUid) {
        if (ownerUid == 0) {
            return null;
        }
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt != null) {
            return rt;
        }
        synchronized (SpiderAuto.lock) { // the start reads what SpiderAuto knows, and its lock comes first
            synchronized (runtimes) {
                rt = runtimes.get(ownerUid);
                if (rt != null) {
                    return rt;
                }
                Long failed = startFailedAtMs.get(ownerUid);
                if (failed != null && SystemClock.elapsedRealtime() - failed < START_AGAIN_MS) {
                    return null;
                }
                rt = new AccountRuntime(ownerUid);
                try {
                    initRuntimeLocked(rt);
                } catch (IllegalStateException e) {
                    // Nothing is sent from a device that exists only until the next start: the next call tries again.
                    FileLog.e(e);
                    startFailedAtMs.put(ownerUid, SystemClock.elapsedRealtime());
                    return null;
                }
                startFailedAtMs.remove(ownerUid);
                runtimes.put(ownerUid, rt);
                return rt;
            }
        }
    }

    /** True if the keys of this account cannot be read or written down right now. */
    static boolean isStorageBroken(long ownerUid) {
        return ownerUid != 0 && !runtimes.containsKey(ownerUid) && startFailedAtMs.containsKey(ownerUid);
    }

    private static void initRuntimeLocked(AccountRuntime rt) {
        synchronized (rt.engineLock) {
            String savedTime = rt.store.getMeta("last_server_time");
            if (savedTime != null) {
                try {
                    long t = Long.parseLong(savedTime);
                    if (t >= MIN_VALID_UNIX && t > persistedServerTimeSec) {
                        persistedServerTimeSec = t;
                    }
                } catch (NumberFormatException ignore) {
                }
            }

            boolean hadDeviceBefore = rt.store.loadDeviceMeta() != null;
            SpiderControl.Identity legacyId = SpiderAuto.existingIdentityForMigration(rt.ownerUid);
            if (!hadDeviceBefore && legacyId != null) {
                rt.engine.ensureInitialized(legacyId.bundle.deviceId, legacyId.bundle.ed25519, legacyId.ed25519Private);
                rt.store.putMeta("code_notice", "1");
                rt.hasCodeNotice = true;
                rt.migratedFromV1 = true;
            } else {
                rt.engine.ensureInitialized(0L);
                rt.hasCodeNotice = "1".equals(rt.store.getMeta("code_notice"));
            }

            // Migrate existing v1 chats / keys / trusted & verified peers without asking any new questions
            if (!"1".equals(rt.store.getMeta("v1_migrated"))) {
                migrateExistingV1ChatsLocked(rt);
                rt.store.putMeta("v1_migrated", "1");
            }

            // Index all live epochs -> dialogId, record sendable seqs, and auto-create epoch #1 if empty
            boolean hasAnyEp = false;
            List<Long> clearPlainDialogs = new ArrayList<>();
            for (Long wireChatId : rt.store.listChatIds()) {
                long dialogId = rt.store.resolveDialogIdForWireChat(wireChatId);
                SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
                if (cs.trustUnproven && dialogId != 0) {
                    rt.engine.rebuildTrust(wireChatId, SpiderAuto.exportV1PeersForMigration(rt.ownerUid, dialogId));
                }
                if (dialogId != 0) {
                    notePresenceLocked(rt, dialogId, wireChatId);
                    SpiderV2Engine.EpochState activeEp = rt.engine.activeSendEpoch(wireChatId);
                    if (activeEp != null) {
                        recordSendableEpochSeqLocked(rt, wireChatId, activeEp.epochSeq);
                        clearPlainDialogs.add(dialogId);
                    } else if (cs.protocolVersion >= 2 && cs.epochs.isEmpty()) {
                        maybeEnsureSendableEpochLocked(rt, -1, dialogId, wireChatId, true, null);
                    }
                }
                if (!cs.epochs.isEmpty()) {
                    hasAnyEp = true;
                }
                if (dialogId != 0) {
                    for (String epHex : cs.epochs.keySet()) {
                        rt.epochToDialog.put(epHex, dialogId);
                    }
                }
            }
            if (hasAnyEp && !rt.forgotten) {
                accountsWithV2.put(rt.ownerUid, Boolean.TRUE);
                anyV2 = true;
            }
            if (!clearPlainDialogs.isEmpty()) {
                final long uid = rt.ownerUid;
                v2Queue.postRunnable(() -> {
                    for (long d : clearPlainDialogs) {
                        SpiderAuto.clearPlainOk(uid, d);
                    }
                });
            }
        }
    }

    private static void migrateExistingV1ChatsLocked(AccountRuntime rt) {
        Set<Long> dialogs = new HashSet<>();
        for (SpiderKeys.ChatRef ref : SpiderKeys.dialogsWithKeys()) {
            if (ref.ownerUid == rt.ownerUid) {
                dialogs.add(ref.dialogId);
            }
        }
        dialogs.addAll(SpiderAuto.listEnabledDialogsForUid(rt.ownerUid));
        for (long dialogId : dialogs) {
            migrateSingleChatLocked(rt, dialogId);
        }
    }

    private static void migrateSingleChatLocked(AccountRuntime rt, long dialogId) {
        if (dialogId == 0) return;
        long wireChatId = Spidergram.wireChatId(rt.ownerUid, dialogId);
        rt.store.rememberDialogMapping(wireChatId, dialogId);
        notePresenceLocked(rt, dialogId, wireChatId);
        List<SpiderV2Engine.PeerDevice> peers = SpiderAuto.exportV1PeersForMigration(rt.ownerUid, dialogId);
        boolean confirm = dialogId > 0 && SpiderSecurityPrefs.effectiveConfirmNewDevices(rt.ownerUid, dialogId);
        List<SpiderKeys.Key> v1Keys = SpiderKeys.keys(rt.ownerUid, dialogId);
        if (v1Keys.isEmpty()) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            cs.confirmNewDevices = confirm;
            rt.engine.takeV1Peers(cs, peers);
            rt.store.commitBatch("chat_migrate_empty", SpiderV2Engine.Durability.NORMAL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.saveChatMeta(wireChatId, SpiderV2Engine.encodeChatState(cs))));
        } else {
            for (int i = 0; i < v1Keys.size(); i++) {
                SpiderKeys.Key k = v1Keys.get(i);
                rt.engine.initV1Chat(wireChatId, k.keyId, k.aeadKey, i == 0 ? peers : null, confirm);
            }
        }
    }

    /** Who has left the group is known longer than the devices in v2 are. */
    private static void notePresenceLocked(AccountRuntime rt, long dialogId, long wireChatId) {
        for (Map.Entry<Long, long[]> e : SpiderAuto.peopleWhoLeft(rt.ownerUid, dialogId).entrySet()) {
            rt.engine.takePresence(wireChatId, e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]);
        }
    }

    /** Syncs a newly received/generated v1 chat AEAD key into v2 engine's legacyV1Keys (never downgrades a v2 chat). */
    static void noteV1ChatKey(long ownerUid, long dialogId, int keyId, byte[] aeadKey) {
        if (ownerUid == 0 || dialogId == 0 || aeadKey == null) return;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (SpiderAuto.lock) { // nobody is approved or rejected between the reading of the list and its use
            List<SpiderV2Engine.PeerDevice> peers = SpiderAuto.exportV1PeersForMigration(ownerUid, dialogId);
            synchronized (rt.engineLock) {
                rt.store.rememberDialogMapping(wireChatId, dialogId);
                boolean confirm = dialogId > 0 && SpiderSecurityPrefs.effectiveConfirmNewDevices(ownerUid, dialogId);
                rt.engine.initV1Chat(wireChatId, keyId, aeadKey, peers, confirm);
            }
        }
    }

    /** Returns the underlying store (for tests and WAL checkpointing). */
    public static SpiderV2Store storeFor(long ownerUid) {
        AccountRuntime rt = runtime(ownerUid);
        return rt == null ? null : rt.store;
    }

    /** Returns the device state of this account (creates & persists Ed25519 + PreKey #1 if needed). */
    public static SpiderV2Engine.DeviceState deviceState(long ownerUid) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        synchronized (rt.engineLock) {
            return rt.engine.deviceState();
        }
    }

    // ---- Device safety code (v2: depends ONLY on permanent Ed25519) -----------------------------

    public static String safetyCode16(byte[] ed25519Pub) {
        if (ed25519Pub == null || ed25519Pub.length != SpiderPq.ED25519_PUBLIC_BYTES) return "—";
        return SpiderV2Codec.safetyCode16(ed25519Pub);
    }

    public static String fullSafetyCode24(byte[] ed25519Pub) {
        if (ed25519Pub == null || ed25519Pub.length != SpiderPq.ED25519_PUBLIC_BYTES) return "—";
        return SpiderV2Codec.fullSafetyCode24(ed25519Pub);
    }

    public static String myFullCode(long ownerUid) {
        SpiderV2Engine.DeviceState d = deviceState(ownerUid);
        return d == null ? null : SpiderV2Codec.fullSafetyCode24(d.ed25519Pub);
    }

    public static boolean hasCodeFormatNotice(long ownerUid) {
        AccountRuntime rt = runtime(ownerUid);
        return rt != null && rt.hasCodeNotice;
    }

    // ---- Queries --------------------------------------------------------------------------------

    static boolean hasAnyV2() {
        return anyV2;
    }

    static boolean hasAnyV2(long ownerUid) {
        return ownerUid != 0 && runtimes.containsKey(ownerUid) && Boolean.TRUE.equals(accountsWithV2.get(ownerUid));
    }

    public static boolean isV2Chat(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return false;
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null) {
            if (!SpiderAuto.isAuto(ownerUid, dialogId) && !SpiderKeys.hasLegacyV1KeysForUid(ownerUid, dialogId)) {
                return false;
            }
            rt = runtime(ownerUid);
            if (rt == null) return SpiderAuto.wasOnV2(ownerUid, dialogId); // its state cannot be read now
        }
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        boolean v2;
        synchronized (rt.engineLock) {
            v2 = !rt.engine.canSendV1(wireChatId);
        }
        if (v2 && !Thread.holdsLock(rt.engineLock)) {
            SpiderAuto.noteOnV2(ownerUid, dialogId);
        }
        return v2;
    }

    public static boolean canSendV1(long ownerUid, long dialogId) {
        return !isV2Chat(ownerUid, dialogId);
    }

    public static boolean hasLiveV2Epochs(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return false;
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null) {
            if (!SpiderAuto.isAuto(ownerUid, dialogId)) return false;
            rt = runtime(ownerUid);
            if (rt == null) return false;
        }
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            return cs.protocolVersion >= 2 && !cs.epochs.isEmpty();
        }
    }

    /** True ONLY when this v2 chat currently has a clean, confirmed sending epoch. */
    public static boolean hasSendableV2Epoch(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return false;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            if (cs.protocolVersion < 2 || !rt.engine.usersInDoubt(wireChatId).isEmpty()) return false;
            return rt.engine.activeSendEpoch(wireChatId) != null;
        }
    }

    /** True if this v2 chat has unconfirmed MEMBERS_V2 / KEYS_V2 packets awaiting delivery confirmation. */
    static boolean hasPendingKeyPackets(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return false;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            return cs.protocolVersion >= 2 && !rt.engine.pendingEpochPackets(wireChatId).isEmpty();
        }
    }

    /**
     * Deterministic leader rank (0 = leader) among active trusted v2 devices in {@code cs}.
     * Used on passive triggers (open chat / reconnect / markSynced) so two devices opening a
     * silent chat at the same moment do not both emit simultaneous rotations.
     */
    private static int epochRefreshLeaderRankLocked(AccountRuntime rt, long wireChatId, SpiderV2Engine.ChatState cs) {
        SpiderV2Engine.DeviceState me = rt.engine.deviceState();
        byte[] myScore = leaderScoreBytes(wireChatId, cs.maxEpochSeq, me.ownerUid, me.deviceId);
        int rank = 0;
        for (SpiderV2Engine.PeerDevice p : cs.knownDevices.values()) {
            if (!p.trusted || p.rejected) continue;
            if (p.userId == me.ownerUid && p.deviceId == me.deviceId) continue;
            if (p.capsLevel < SpiderV2Codec.CAPS_LEVEL_V2
                    || p.highestPreKeyId <= 0
                    || p.x25519Pub == null
                    || p.mlkemPub == null) {
                continue;
            }
            byte[] peerScore = leaderScoreBytes(wireChatId, cs.maxEpochSeq, p.userId, p.deviceId);
            if (compareBytesUnsigned(peerScore, myScore) < 0) {
                rank++;
            }
        }
        return rank;
    }

    private static byte[] leaderScoreBytes(long wireChatId, int maxEpochSeq, long uid, long deviceId) {
        byte[] in = ByteBuffer.allocate(28)
                .putLong(wireChatId)
                .putInt(maxEpochSeq)
                .putLong(uid)
                .putLong(deviceId)
                .array();
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(in);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int compareBytesUnsigned(byte[] a, byte[] b) {
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int d = (a[i] & 0xff) - (b[i] & 0xff);
            if (d != 0) return d;
        }
        return Integer.compare(a.length, b.length);
    }

    private static void scheduleStaggeredEpochRefresh(final int account, final AccountRuntime rt,
                                                      final long dialogId, final long wireChatId, long delayMs) {
        if (account < 0 || rt == null || rt.forgotten) return;
        if (!rt.scheduledEpochRefresh.add(dialogId)) {
            return;
        }
        v2Queue.postRunnable(() -> {
            rt.scheduledEpochRefresh.remove(dialogId);
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt || SpiderKeys.uidOf(account) != rt.ownerUid) {
                return;
            }
            List<PendingOutboxDispatch> outbox = new ArrayList<>();
            int sendableSeq = 0;
            boolean created = false;
            synchronized (rt.engineLock) {
                if (rt.engine.hasSendableOrPendingCleanEpoch(wireChatId)) {
                    return;
                }
                created = maybeEnsureSendableEpochLocked(rt, account, dialogId, wireChatId, true, outbox);
                SpiderV2Engine.EpochState active = rt.engine.activeSendEpoch(wireChatId);
                if (active != null) {
                    recordSendableEpochSeqLocked(rt, wireChatId, active.epochSeq);
                    sendableSeq = active.epochSeq;
                }
            }
            for (PendingOutboxDispatch d : outbox) {
                dispatchEpochPackets(account, rt, d.dialogId, d.wireChatId, d.epochId, d.packets, null);
            }
            if (sendableSeq > 0) {
                onSendableEpochReady(account, rt, dialogId, sendableSeq);
            } else if (created) {
                AndroidUtilities.runOnUIThread(() -> SpiderAuto.onV2StateChanged(rt.ownerUid, dialogId));
            }
        }, delayMs);
    }

    /**
     * Caller holds {@code rt.engineLock}. Ensures a v2 chat with trusted v2 peers has either a
     * sendable or pending clean epoch (covers 0 epochs, 30-day expired epochs, and crash after reject/remove).
     */
    private static boolean maybeEnsureSendableEpochLocked(AccountRuntime rt, int account, long dialogId, long wireChatId,
                                                          boolean immediate, List<PendingOutboxDispatch> outboxOut) {
        SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
        if (cs.protocolVersion < 2 || rt.engine.hasSendableOrPendingCleanEpoch(wireChatId)) {
            return false;
        }
        if (!SpiderAuto.isAuto(rt.ownerUid, dialogId) || !rt.engine.hasRecipient(wireChatId)) {
            return false;
        }
        long nowMs = SystemClock.uptimeMillis();
        if (!immediate) {
            Long lastFail = rt.lastAutoEpochRefreshFailMs.get(dialogId);
            if (lastFail != null && nowMs - lastFail < EPOCH_AUTO_REFRESH_FAIL_COOLDOWN_MS) {
                return false;
            }
            int rank = epochRefreshLeaderRankLocked(rt, wireChatId, cs);
            if (rank > 0 && account >= 0) {
                long delay = Math.min(EPOCH_REFRESH_LEADER_MAX_DELAY_MS, rank * EPOCH_REFRESH_LEADER_STEP_MS);
                scheduleStaggeredEpochRefresh(account, rt, dialogId, wireChatId, delay);
                return false;
            }
        }
        boolean isInitialEpoch = cs.epochs.isEmpty();
        SpiderV2Engine.RotateResult rr = rt.engine.rotateEpoch(wireChatId, isInitialEpoch);
        if (!rr.ok || rr.epochId == null) {
            rt.lastAutoEpochRefreshFailMs.put(dialogId, nowMs);
            return false;
        }
        rt.lastAutoEpochRefreshFailMs.remove(dialogId);
        rt.epochToDialog.put(SpiderControl.toHex(rr.epochId), dialogId);
        if (!rt.forgotten && runtimes.get(rt.ownerUid) == rt) {
            accountsWithV2.put(rt.ownerUid, Boolean.TRUE);
            anyV2 = true;
        }
        if (outboxOut != null && rr.packets != null && !rr.packets.isEmpty()) {
            outboxOut.add(new PendingOutboxDispatch(dialogId, wireChatId, rr.epochId, rr.packets));
        }
        SpiderV2Engine.EpochState active = rt.engine.activeSendEpoch(wireChatId);
        if (active != null) {
            recordSendableEpochSeqLocked(rt, wireChatId, active.epochSeq);
        }
        return true;
    }

    /**
     * Explicit send path: if a v2 chat has no sendable epoch (e.g. >30d silent or post-reject),
     * immediately starts a clean epoch rotation and dispatches KEYS_V2 without waiting for passive stagger.
     */
    static EpochSendReady ensureEpochForSend(final int account, long ownerUid, final long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return EpochSendReady.NO_KEY;
        final AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return EpochSendReady.NO_KEY;
        final long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        List<PendingOutboxDispatch> outbox = new ArrayList<>();
        int sendableSeq = 0;
        boolean hasPendingClean = false;
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            if (cs.protocolVersion < 2) {
                return EpochSendReady.NO_KEY;
            }
            if (!rt.engine.usersInDoubt(wireChatId).isEmpty()) {
                askWhoIsHereSoon(account, rt, dialogId, 0L);
                return EpochSendReady.MEMBER_CHECK;
            }
            SpiderV2Engine.EpochState active = rt.engine.activeSendEpoch(wireChatId);
            if (active != null) {
                return EpochSendReady.SENDABLE;
            }
            if (rt.engine.hasSendableOrPendingCleanEpoch(wireChatId)) {
                hasPendingClean = true;
            } else if (maybeEnsureSendableEpochLocked(rt, account, dialogId, wireChatId, true, null)) {
                SpiderV2Engine.EpochState after = rt.engine.activeSendEpoch(wireChatId);
                if (after != null) {
                    recordSendableEpochSeqLocked(rt, wireChatId, after.epochSeq);
                    sendableSeq = after.epochSeq;
                } else if (rt.engine.hasSendableOrPendingCleanEpoch(wireChatId)) {
                    hasPendingClean = true;
                }
            }
            if (hasPendingClean && account >= 0) {
                for (SpiderV2Engine.PendingEpochOutbox ob : rt.engine.pendingEpochPackets(wireChatId)) {
                    outbox.add(new PendingOutboxDispatch(dialogId, wireChatId, ob.epochId, ob.packets));
                }
            }
        }
        if (sendableSeq > 0) {
            onSendableEpochReady(account, rt, dialogId, sendableSeq);
            return EpochSendReady.SENDABLE;
        }
        if (!outbox.isEmpty() && account >= 0) {
            final List<PendingOutboxDispatch> toSend = outbox;
            v2Queue.postRunnable(() -> {
                if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
                for (PendingOutboxDispatch d : toSend) {
                    dispatchEpochPackets(account, rt, d.dialogId, d.wireChatId, d.epochId, d.packets, null);
                }
            });
        }
        return hasPendingClean ? EpochSendReady.KEYS_PENDING : EpochSendReady.NO_KEY;
    }

    /** Why nothing can be sent encrypted to this chat right now, as {@link Spidergram.Blocked} says it. */
    static String whyNotSendable(int account, long ownerUid, long dialogId) {
        return isMemberCheck(account, ownerUid, dialogId) ? SpiderV2Engine.MEMBER_CHECK
                : hasPendingKeyPackets(ownerUid, dialogId) ? "keys_pending" : "no_key";
    }

    /** The same for what {@link SpiderV2Engine#sendMessage} has answered. */
    static String whyNotSent(SpiderV2Engine.SendResult res) {
        return res != null && SpiderV2Engine.MEMBER_CHECK.equals(res.error) ? SpiderV2Engine.MEMBER_CHECK
                : res != null && "epoch_keys_pending".equals(res.error) ? "keys_pending" : "no_key";
    }

    /** True while nothing is sent to this group because the server has not said yet who is in it. Asks once more. */
    static boolean isMemberCheck(int account, long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId >= 0) return false;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        boolean doubt;
        if (isV2Chat(ownerUid, dialogId)) {
            synchronized (rt.engineLock) {
                doubt = !rt.engine.usersInDoubt(Spidergram.wireChatId(ownerUid, dialogId)).isEmpty();
            }
        } else {
            doubt = !SpiderAuto.usersInDoubt(ownerUid, dialogId).isEmpty();
        }
        if (doubt) askWhoIsHereSoon(account, rt, dialogId, 0L);
        return doubt;
    }

    /** SendMessagesHelper: a message that goes out by itself as soon as what stands in its way is over. */
    public static boolean goesOutLater(TLRPC.TL_error error) {
        return error != null && ("SPIDERGRAM_BLOCKED_keys_pending".equals(error.text) || "SPIDERGRAM_BLOCKED_member_check".equals(error.text));
    }

    /** Registers a message temporarily blocked by {@code keys_pending} for automatic retry once KEYS_V2 confirms. */
    public static void rememberBlockedMessageForRetry(final int account, final long dialogId, final MessageObject msgObj) {
        if (account < 0 || dialogId == 0 || msgObj == null || msgObj.messageOwner == null) return;
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0) return;
        final AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null || rt.forgotten) return;
        final int msgId = msgObj.getId();
        Integer tries = rt.retryAttemptsByMsgId.get(msgId);
        if (tries != null && tries >= MAX_PENDING_SEND_RETRIES_PER_MSG) {
            return;
        }
        synchronized (rt.retryLock) {
            List<MessageObject> list = rt.pendingSendRetries.get(dialogId);
            if (list == null) {
                list = new ArrayList<>();
                rt.pendingSendRetries.put(dialogId, list);
            }
            boolean exists = false;
            for (MessageObject m : list) {
                if (m.getId() == msgId) {
                    exists = true;
                    break;
                }
            }
            if (!exists && list.size() < 32) {
                list.add(msgObj);
            }
        }
        // Double-check after inserting (zero lost-wakeup window without nested engineLock/retryLock).
        if (hasSendableV2Epoch(ownerUid, dialogId)) {
            boolean removed = false;
            synchronized (rt.retryLock) {
                List<MessageObject> list = rt.pendingSendRetries.get(dialogId);
                if (list != null) {
                    for (Iterator<MessageObject> it = list.iterator(); it.hasNext(); ) {
                        if (it.next().getId() == msgId) {
                            it.remove();
                            removed = true;
                            break;
                        }
                    }
                    if (list.isEmpty()) {
                        rt.pendingSendRetries.remove(dialogId);
                    }
                }
            }
            if (removed) {
                scheduleBlockedMessagesRetryOnUi(account, rt, Collections.singletonList(msgObj));
            }
        }
    }

    private static void scheduleBlockedMessagesRetryOnUi(final int account, final AccountRuntime rt,
                                                         final List<MessageObject> toRetry) {
        if (account < 0 || rt == null || toRetry == null || toRetry.isEmpty()) return;
        AndroidUtilities.runOnUIThread(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt || SpiderKeys.uidOf(account) != rt.ownerUid) {
                return;
            }
            SendMessagesHelper helper = SendMessagesHelper.getInstance(account);
            for (MessageObject m : toRetry) {
                if (m == null || m.messageOwner == null) continue;
                if (m.messageOwner.send_state != MessageObject.MESSAGE_SEND_STATE_SEND_ERROR) continue;
                int msgId = m.getId();
                int attempts = rt.retryAttemptsByMsgId.containsKey(msgId) ? rt.retryAttemptsByMsgId.get(msgId) : 0;
                if (attempts >= MAX_PENDING_SEND_RETRIES_PER_MSG) continue;
                rt.retryAttemptsByMsgId.put(msgId, attempts + 1);
                helper.retrySendMessage(m, true, 0);
            }
        });
    }

    /** Runs outside {@code rt.engineLock} whenever a v2 chat acquires or confirms a sendable epoch. */
    private static void onSendableEpochReady(final int account, final AccountRuntime rt, final long dialogId, int epochSeq) {
        if (rt == null || dialogId == 0 || rt.forgotten) return;
        SpiderAuto.clearPlainOk(rt.ownerUid, dialogId);
        SpiderLater.onNewKey(rt.ownerUid, dialogId);
        List<MessageObject> toRetry;
        synchronized (rt.retryLock) {
            toRetry = rt.pendingSendRetries.remove(dialogId);
        }
        if (toRetry != null && !toRetry.isEmpty() && account >= 0) {
            scheduleBlockedMessagesRetryOnUi(account, rt, toRetry);
        }
        AndroidUtilities.runOnUIThread(() -> SpiderAuto.onV2StateChanged(rt.ownerUid, dialogId));
    }

    // ---- Plaintext wait-consent lifecycle in v2 -------------------------------------------------

    private static void recordSendableEpochSeqLocked(AccountRuntime rt, long wireChatId, int epochSeq) {
        if (rt == null || wireChatId == 0 || epochSeq <= 0) return;
        String key = META_SENDABLE_SEQ_PREFIX + wireChatId;
        int prev = parseIntSafe(rt.store.getMeta(key), 0);
        if (epochSeq > prev) {
            rt.store.putMeta(key, Integer.toString(epochSeq));
        }
    }

    /** Highest v2 epochSeq observed for this chat when temporary plaintext consent is recorded. */
    static int currentEpochSeqForPlainConsent(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return 0;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return 0;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            int stored = parseIntSafe(rt.store.getMeta(META_SENDABLE_SEQ_PREFIX + wireChatId), 0);
            return Math.max(cs.maxEpochSeq, stored);
        }
    }

    /**
     * True if temporary plaintext consent ({@code plainOk}) is no longer valid because a sendable
     * v2 epoch exists now, arrived after {@code plainOkV2Seq}, or (for legacy saved state with
     * {@code plainOkV2Seq < 0}) the chat already had a v2 epoch.
     */
    static boolean isPlainConsentInvalidated(long ownerUid, long dialogId, int plainOkV2Seq) {
        if (ownerUid == 0 || dialogId == 0) return false;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            SpiderV2Engine.EpochState active = rt.engine.activeSendEpoch(wireChatId);
            if (active != null) {
                recordSendableEpochSeqLocked(rt, wireChatId, active.epochSeq);
                return true;
            }
            if (plainOkV2Seq < 0 && (!cs.epochs.isEmpty() || !cs.seenEpochIds.isEmpty() || cs.maxEpochSeq > 0)) {
                return true;
            }
            int stored = parseIntSafe(rt.store.getMeta(META_SENDABLE_SEQ_PREFIX + wireChatId), 0);
            return stored > 0 && (plainOkV2Seq < 0 || stored > plainOkV2Seq);
        }
    }

    private static int parseIntSafe(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignore) {
            return def;
        }
    }

    private static long parseLongSafe(String s, long def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignore) {
            return def;
        }
    }

    /** Returns all dialogs of this account that currently have v2 epochs (so relay polls them even after v1 keys are pruned). */
    static List<SpiderKeys.ChatRef> v2DialogsForRelay() {
        List<SpiderKeys.ChatRef> out = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            long uid = SpiderKeys.uidOf(a);
            if (uid == 0) continue;
            AccountRuntime rt = runtimes.get(uid);
            if (rt == null && !SpiderAuto.listEnabledDialogsForUid(uid).isEmpty()) {
                rt = runtime(uid);
            }
            if (rt == null) continue;
            synchronized (rt.engineLock) {
                for (Long wireChatId : rt.store.listChatIds()) {
                    SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
                    if (!cs.epochs.isEmpty()) {
                        long dialogId = rt.store.resolveDialogIdForWireChat(wireChatId);
                        if (dialogId != 0) {
                            out.add(new SpiderKeys.ChatRef(uid, dialogId));
                        }
                    }
                }
            }
        }
        return out;
    }

    /** Returns live v2 relay boxes (newest first) for one chat. */
    static List<RelayBox> relayBoxesForDialog(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return Collections.emptyList();
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null) return Collections.emptyList();
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        List<RelayBox> out = new ArrayList<>();
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            for (SpiderV2Engine.EpochState ep : cs.epochs.values()) {
                if (ep.relayKey != null && ep.relayItemKey != null) {
                    out.add(new RelayBox(ep.epochIdHex(), ep.epochSeq, ep.createdAt, ep.relayKey.clone(), ep.relayItemKey.clone()));
                }
            }
        }
        out.sort((a, b) -> {
            int c = Integer.compare(b.epochSeq, a.epochSeq);
            return c != 0 ? c : Long.compare(b.createdAt, a.createdAt);
        });
        return out;
    }

    /** Returns the active sending epoch's relay box (for posting outgoing messages/edits/live typing in v2). */
    static RelayBox activeSendRelayBox(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return null;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.EpochState ep = rt.engine.activeSendEpoch(wireChatId);
            if (ep == null) {
                List<RelayBox> all = relayBoxesForDialog(ownerUid, dialogId);
                return all.isEmpty() ? null : all.get(0);
            }
            return new RelayBox(ep.epochIdHex(), ep.epochSeq, ep.createdAt, ep.relayKey.clone(), ep.relayItemKey.clone());
        }
    }

    // ---- Sync lifecycle & exact markSynced() condition (Items 1, 2, 3, 4) -----------------------

    private enum CatchupErrorKind {
        PERMANENT,
        TRANSIENT
    }

    private static final class CatchupCursor {
        final long targetSinceUnix;
        final int downOffsetId;
        final int highWaterId;
        final int topOffsetId;
        final int topMaxId;
        final long startedAtSec;
        final int totalPages;

        CatchupCursor(long targetSinceUnix, int downOffsetId, int highWaterId,
                      int topOffsetId, int topMaxId, long startedAtSec, int totalPages) {
            this.targetSinceUnix = targetSinceUnix;
            this.downOffsetId = downOffsetId;
            this.highWaterId = highWaterId > 0 ? highWaterId : downOffsetId;
            this.topOffsetId = topOffsetId;
            this.topMaxId = topMaxId;
            this.startedAtSec = startedAtSec;
            this.totalPages = totalPages;
        }

        String serialize() {
            return targetSinceUnix + ":" + downOffsetId + ":" + highWaterId + ":"
                    + topOffsetId + ":" + topMaxId + ":" + startedAtSec + ":" + totalPages;
        }

        static CatchupCursor parse(String raw) {
            if (raw == null || raw.isEmpty()) return null;
            String[] parts = raw.split(":");
            if (parts.length == 7) {
                long target = parseLongSafe(parts[0], -1L);
                int downOff = parseIntSafe(parts[1], -1);
                int hw = parseIntSafe(parts[2], -1);
                int topOff = parseIntSafe(parts[3], -1);
                int topMax = parseIntSafe(parts[4], -1);
                long started = parseLongSafe(parts[5], -1L);
                int pages = parseIntSafe(parts[6], -1);
                if (target < 0L || downOff <= 0 || hw < 0 || topOff < 0 || topMax < 0 || started <= 0L || pages < 0) {
                    return null;
                }
                return new CatchupCursor(target, downOff, hw > 0 ? hw : downOff, topOff, topMax, started, pages);
            }
            // Backward-compatible upgrade from legacy 4-field cursor
            if (parts.length == 4) {
                long target = parseLongSafe(parts[0], -1L);
                int off = parseIntSafe(parts[1], -1);
                long started = parseLongSafe(parts[2], -1L);
                int pages = parseIntSafe(parts[3], -1);
                if (target < 0L || off <= 0 || started <= 0L || pages < 0) return null;
                return new CatchupCursor(target, off, off, 0, 0, started, pages);
            }
            return null;
        }
    }

    private static final class CatchupState {
        final int account;
        final AccountRuntime rt;
        final List<Long> dialogs;
        final long sinceUnix;
        final long targetSinceUnix;
        final long gen;
        int dialogIndex;
        boolean dialogInitialized;
        boolean phaseTop;
        long curTargetSinceUnix;
        long curStartedAtSec;
        int curTotalPages;
        int downOffsetId;
        int highWaterId;
        int topOffsetId;
        int topMaxId;
        int pagesFetched;
        int topPagesFetched;
        int downPagesFetched;
        int transientRetries;
        boolean triedDialogsFetch;
        boolean triedPeerNetResolve;
        boolean anyIncomplete;

        CatchupState(int account, AccountRuntime rt, List<Long> dialogs, long sinceUnix, long gen) {
            this.account = account;
            this.rt = rt;
            this.dialogs = dialogs;
            this.sinceUnix = sinceUnix;
            this.targetSinceUnix = sinceUnix > CATCHUP_SINCE_GRACE_SEC ? sinceUnix - CATCHUP_SINCE_GRACE_SEC : 0L;
            this.gen = gen;
        }
    }

    private static void invalidateSyncGeneration(AccountRuntime rt, long nowSec) {
        synchronized (rt.engineLock) {
            rt.syncGeneration++;
            rt.syncEpochStartedAtSec = nowSec;
            rt.telegramSynced = false;
            rt.telegramSyncedGen = 0L;
            rt.telegramSyncedAtSec = 0L;
            rt.telegramSyncedElapsedSec = 0L;
            rt.telegramCatchupRunning = false;
            rt.relaySynced = false;
            rt.relaySyncedGen = 0L;
            rt.relaySyncedAtSec = 0L;
            rt.relaySyncedElapsedSec = 0L;
            rt.catchupTopSweptGen.clear();
        }
    }

    /** Called by ConnectionsManager whenever MTProto leaves ConnectionStateConnected. */
    public static void onTelegramDisconnected(int account) {
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) return;
        AccountRuntime rt = runtimes.get(uid);
        if (rt == null) return;
        invalidateSyncGeneration(rt, serverNowSeconds(account));
    }

    /** Called by ConnectionsManager when MTProto reaches ConnectionStateConnected. */
    public static void onTelegramConnected(int account) {
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) return;
        try {
            long t = ConnectionsManager.getInstance(account).getCurrentTime();
            if (t >= MIN_VALID_UNIX) {
                noteServerTime(t);
            }
        } catch (Throwable ignore) {
        }
        AccountRuntime rt = runtimes.get(uid);
        long now = serverNowSeconds(account);
        if (rt != null) {
            synchronized (rt.engineLock) {
                if (rt.syncEpochStartedAtSec == 0L || !rt.telegramSynced || rt.telegramSyncedGen != rt.syncGeneration) {
                    rt.syncEpochStartedAtSec = now;
                }
            }
            if (!rt.relaySynced || rt.relaySyncedGen != rt.syncGeneration) {
                SpiderRelay.wake();
            }
            final AccountRuntime fRt = rt;
            v2Queue.postRunnable(() -> retryPendingOutboxAndMissingEpochs(account, fRt));
        }
        if (!MessagesController.getInstance(account).gettingDifference) {
            onTelegramSynced(account);
        }
    }

    private static void retryPendingOutboxAndMissingEpochs(int account, AccountRuntime rt) {
        if (rt == null || account < 0 || rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
        for (String k : rt.store.listMetaByPrefix(META_TELEGRAM_QUEUE_PREFIX).keySet()) {
            long d = parseLongSafe(k.substring(META_TELEGRAM_QUEUE_PREFIX.length()), 0L);
            if (d != 0L) sendQueuedToTelegram(account, rt, d, Spidergram.wireChatId(rt.ownerUid, d));
        }
        Set<Long> toAsk = new HashSet<>(SpiderAuto.dialogsInDoubt(rt.ownerUid));
        for (String k : rt.store.listMetaByPrefix(META_HELD_PREFIX).keySet()) {
            long d = parseLongSafe(k.substring(META_HELD_PREFIX.length()), 0L);
            if (d != 0L) {
                replayHeld(account, rt, d);
                toAsk.add(d);
            }
        }
        synchronized (rt.engineLock) {
            for (Long wireChatId : rt.store.listChatIds()) {
                if (!rt.engine.usersInDoubt(wireChatId).isEmpty()) toAsk.add(rt.store.resolveDialogIdForWireChat(wireChatId));
            }
        }
        for (long d : toAsk) askWhoIsHere(account, rt, d);
        List<PendingOutboxDispatch> outbox = new ArrayList<>();
        synchronized (rt.engineLock) {
            for (Long wireChatId : rt.store.listChatIds()) {
                long dialogId = rt.store.resolveDialogIdForWireChat(wireChatId);
                if (dialogId == 0) continue;
                maybeEnsureSendableEpochLocked(rt, account, dialogId, wireChatId, false, null);
                for (SpiderV2Engine.PendingEpochOutbox ob : rt.engine.pendingEpochPackets(wireChatId)) {
                    outbox.add(new PendingOutboxDispatch(dialogId, wireChatId, ob.epochId, ob.packets));
                }
            }
        }
        for (PendingOutboxDispatch d : outbox) {
            dispatchEpochPackets(account, rt, d.dialogId, d.wireChatId, d.epochId, d.packets, null);
        }
    }

    /** Called by MessagesController once getDifference finishes and connection is Connected. */
    public static void onTelegramSynced(final int account) {
        final long uid = SpiderKeys.uidOf(account);
        if (uid == 0) return;
        try {
            if (ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
                return;
            }
            long t = ConnectionsManager.getInstance(account).getCurrentTime();
            if (t >= MIN_VALID_UNIX) {
                noteServerTime(t);
            }
        } catch (Throwable ignore) {
        }
        final AccountRuntime rt = runtime(uid);
        if (rt == null) return;
        long now = serverNowSeconds(account);
        long el = elapsedSec();
        long lastSync;
        long gen;
        boolean needsCatchup;
        synchronized (rt.engineLock) {
            lastSync = rt.engine.deviceState().lastSyncedAt;
            boolean tgFreshForGen = rt.telegramSynced
                    && rt.telegramSyncedGen == rt.syncGeneration
                    && rt.telegramSyncedAtSec > 0L
                    && (now - rt.telegramSyncedAtSec <= SYNC_FRESHNESS_MAX_SEC)
                    && (el - rt.telegramSyncedElapsedSec <= SYNC_FRESHNESS_MAX_SEC);
            boolean relayFreshForGen = rt.relaySynced
                    && rt.relaySyncedGen == rt.syncGeneration
                    && rt.relaySyncedAtSec > 0L
                    && (now - rt.relaySyncedAtSec <= SYNC_FRESHNESS_MAX_SEC)
                    && (el - rt.relaySyncedElapsedSec <= SYNC_FRESHNESS_MAX_SEC);
            boolean hasPendingCursors = !rt.store.listMetaByPrefix(META_CATCHUP_CURSOR_PREFIX).isEmpty();
            if ((now - lastSync > CATCHUP_OFFLINE_THRESHOLD_SEC || hasPendingCursors) && !tgFreshForGen) {
                // Force a fresh generation if stale flags survived without a disconnect callback (e.g. Android Doze),
                // without discarding a relay poll that already freshly completed in this connection generation.
                boolean staleTg = rt.telegramSynced && !tgFreshForGen;
                boolean staleRelay = rt.relaySynced && !relayFreshForGen;
                if (staleTg || staleRelay) {
                    rt.syncGeneration++;
                    rt.syncEpochStartedAtSec = now;
                    rt.telegramSynced = false;
                    rt.telegramSyncedGen = 0L;
                    rt.telegramSyncedAtSec = 0L;
                    rt.telegramSyncedElapsedSec = 0L;
                    rt.telegramCatchupRunning = false;
                    rt.relaySynced = false;
                    rt.relaySyncedGen = 0L;
                    rt.relaySyncedAtSec = 0L;
                    rt.relaySyncedElapsedSec = 0L;
                    rt.catchupTopSweptGen.clear();
                } else if (rt.syncEpochStartedAtSec == 0L) {
                    rt.syncEpochStartedAtSec = relayFreshForGen ? Math.min(now, rt.relaySyncedAtSec) : now;
                }
                needsCatchup = true;
            } else {
                needsCatchup = false;
                if (rt.syncEpochStartedAtSec == 0L) {
                    rt.syncEpochStartedAtSec = relayFreshForGen ? Math.min(now, rt.relaySyncedAtSec) : now;
                }
            }
            gen = rt.syncGeneration;
        }
        if (needsCatchup) {
            // Wake backup-channel poll too so fresh relay poll happens in this connection generation.
            SpiderRelay.wake();
            runTelegramControlCatchup(account, rt, lastSync, gen);
        } else {
            synchronized (rt.engineLock) {
                if (rt.syncGeneration == gen) {
                    rt.telegramSynced = true;
                    rt.telegramSyncedGen = gen;
                    rt.telegramSyncedAtSec = now;
                    rt.telegramSyncedElapsedSec = el;
                }
            }
            maybeCompleteSync(account, rt);
        }
    }

    private static void runTelegramControlCatchup(final int account, final AccountRuntime rt,
                                                  final long sinceUnix, final long gen) {
        synchronized (rt.engineLock) {
            if (rt.telegramCatchupRunning || rt.syncGeneration != gen) return;
            rt.telegramCatchupRunning = true;
        }
        v2Queue.postRunnable(() -> {
            if (rt.syncGeneration != gen) {
                return;
            }
            List<Long> dialogs = new ArrayList<>();
            dialogs.addAll(SpiderAuto.listEnabledDialogsForUid(rt.ownerUid));
            dialogs.addAll(rt.store.listMappedDialogIds());
            for (String k : rt.store.listMetaByPrefix(META_CATCHUP_CURSOR_PREFIX).keySet()) {
                long d = parseLongSafe(k.substring(META_CATCHUP_CURSOR_PREFIX.length()), 0L);
                if (d != 0L) dialogs.add(d);
            }
            List<Long> unique = new ArrayList<>(new HashSet<>(dialogs));
            CatchupState st = new CatchupState(account, rt, unique, sinceUnix, gen);
            catchupStep(st);
        });
    }

    private static void advanceCatchupDialog(CatchupState st) {
        st.dialogIndex++;
        st.dialogInitialized = false;
        st.phaseTop = false;
        st.curTargetSinceUnix = 0L;
        st.curStartedAtSec = 0L;
        st.curTotalPages = 0;
        st.downOffsetId = 0;
        st.highWaterId = 0;
        st.topOffsetId = 0;
        st.topMaxId = 0;
        st.pagesFetched = 0;
        st.topPagesFetched = 0;
        st.downPagesFetched = 0;
        st.transientRetries = 0;
        st.triedPeerNetResolve = false;
        v2Queue.postRunnable(() -> catchupStep(st), 40);
    }

    private static void clearCatchupCursor(AccountRuntime rt, long dialogId) {
        rt.store.deleteMeta(META_CATCHUP_CURSOR_PREFIX + dialogId);
        rt.catchupTopSweptGen.remove(dialogId);
    }

    private static boolean isCatchupHoldDeadlineExceeded(long nowSec, long startedAtSec, int totalPages) {
        return (startedAtSec > 0L && nowSec - startedAtSec >= CATCHUP_MAX_HOLD_SECONDS)
                || totalPages >= MAX_CATCHUP_TOTAL_PAGES_PER_DIALOG;
    }

    /** How long an answer of Telegram is waited for while there is a connection. */
    static volatile long answerLimitMs = 60_000L;

    /** On the v2 queue, as {@code then} is: exactly one call of it, with an error of our own if no answer comes. */
    private static void askTelegram(final int account, final TLObject req, final RequestDelegate then) {
        final boolean[] over = new boolean[1];
        final Runnable[] limit = new Runnable[1];
        final int token = ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> v2Queue.postRunnable(() -> {
            if (over[0]) {
                return;
            }
            over[0] = true;
            v2Queue.cancelRunnable(limit[0]);
            then.run(response, error);
        }));
        limit[0] = () -> {
            if (over[0]) {
                return;
            }
            if (ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
                v2Queue.postRunnable(limit[0], answerLimitMs); // it goes out when the connection is back
                return;
            }
            over[0] = true;
            ConnectionsManager.getInstance(account).cancelRequest(token, false);
            TLRPC.TL_error none = new TLRPC.TL_error();
            none.code = -1;
            none.text = "NO_ANSWER";
            then.run(null, none);
        };
        v2Queue.postRunnable(limit[0], answerLimitMs);
    }

    private static void catchupStep(final CatchupState st) {
        final AccountRuntime rt = st.rt;
        if (rt.forgotten || runtimes.get(rt.ownerUid) != rt
                || SpiderKeys.uidOf(st.account) != rt.ownerUid || rt.syncGeneration != st.gen) {
            synchronized (rt.engineLock) {
                if (rt.syncGeneration == st.gen) {
                    rt.telegramCatchupRunning = false;
                }
            }
            return;
        }
        if (st.dialogIndex >= st.dialogs.size()) {
            if (st.anyIncomplete) {
                synchronized (rt.engineLock) {
                    if (rt.syncGeneration != st.gen) return;
                    rt.telegramCatchupRunning = false;
                }
                runSafePartialMaintenanceIfDue(st.account, rt);
                v2Queue.postRunnable(() -> {
                    if (!rt.forgotten && runtimes.get(rt.ownerUid) == rt && rt.syncGeneration == st.gen) {
                        runTelegramControlCatchup(st.account, rt, st.sinceUnix, st.gen);
                    }
                }, CATCHUP_CONTINUATION_DELAY_MS);
                return;
            }
            long now = serverNowSeconds(st.account);
            long el = elapsedSec();
            synchronized (rt.engineLock) {
                if (rt.syncGeneration != st.gen) return;
                rt.telegramCatchupRunning = false;
                rt.telegramSynced = true;
                rt.telegramSyncedGen = st.gen;
                rt.telegramSyncedAtSec = now;
                rt.telegramSyncedElapsedSec = el;
            }
            maybeCompleteSync(st.account, rt);
            return;
        }

        final long dialogId = st.dialogs.get(st.dialogIndex);
        long nowSec = serverNowSeconds(st.account);
        if (!st.dialogInitialized) {
            st.dialogInitialized = true;
            CatchupCursor saved = CatchupCursor.parse(rt.store.getMeta(META_CATCHUP_CURSOR_PREFIX + dialogId));
            if (saved != null) {
                st.curTargetSinceUnix = saved.targetSinceUnix;
                st.downOffsetId = saved.downOffsetId;
                st.highWaterId = saved.highWaterId;
                st.topOffsetId = saved.topOffsetId;
                st.topMaxId = saved.topMaxId;
                st.curStartedAtSec = saved.startedAtSec;
                st.curTotalPages = saved.totalPages;
                Long sweptGen = rt.catchupTopSweptGen.get(dialogId);
                st.phaseTop = saved.downOffsetId > 0
                        && (saved.topOffsetId > 0 || sweptGen == null || sweptGen.longValue() != st.gen);
            } else {
                st.curTargetSinceUnix = st.targetSinceUnix;
                st.downOffsetId = 0;
                st.highWaterId = 0;
                st.topOffsetId = 0;
                st.topMaxId = 0;
                st.curStartedAtSec = nowSec;
                st.curTotalPages = 0;
                st.phaseTop = false;
                rt.catchupTopSweptGen.put(dialogId, st.gen);
            }
        }

        TLRPC.InputPeer peer = resolveInputPeerFromMemoryOrStorage(st.account, dialogId);
        if (peer == null) {
            resolveMissingPeerForCatchup(st, dialogId);
            return;
        }

        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = peer;
        req.offset_id = st.phaseTop ? st.topOffsetId : st.downOffsetId;
        req.limit = CATCHUP_PAGE_SIZE;
        askTelegram(st.account, req, (response, error) -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt
                    || SpiderKeys.uidOf(st.account) != rt.ownerUid || rt.syncGeneration != st.gen) {
                return;
            }
            if (error != null) {
                handleCatchupError(st, error);
                return;
            }
            st.transientRetries = 0;
            ArrayList<TLRPC.Message> msgs = response instanceof TLRPC.messages_Messages
                    ? ((TLRPC.messages_Messages) response).messages : null;
            processUnprocessedMessagesIfAny(st.account, msgs);
            st.pagesFetched++;
            st.curTotalPages++;

            int minId = Integer.MAX_VALUE;
            int maxId = 0;
            long minDate = Long.MAX_VALUE;
            if (msgs != null) {
                for (TLRPC.Message m : msgs) {
                    if (m.id > 0 && m.id < minId) minId = m.id;
                    if (m.id > maxId) maxId = m.id;
                    if (m.date > 0 && m.date < minDate) minDate = m.date;
                }
            }

            if (st.phaseTop) {
                st.topPagesFetched++;
                if (maxId > st.topMaxId) st.topMaxId = maxId;
                boolean topNoProgress = msgs == null || msgs.isEmpty()
                        || minId == Integer.MAX_VALUE
                        || (st.topOffsetId > 0 && minId >= st.topOffsetId);
                boolean reachedHighWater = st.highWaterId > 0
                        && minId != Integer.MAX_VALUE
                        && minId <= st.highWaterId;
                boolean hitTopCap = st.topPagesFetched >= MAX_CATCHUP_TOTAL_PAGES_PER_DIALOG
                        || st.curTotalPages >= MAX_CATCHUP_TOTAL_PAGES_PER_DIALOG * 2;
                if (topNoProgress || reachedHighWater || hitTopCap) {
                    if (st.topMaxId > st.highWaterId) st.highWaterId = st.topMaxId;
                    st.topOffsetId = 0;
                    st.topMaxId = 0;
                    st.phaseTop = false;
                    rt.catchupTopSweptGen.put(dialogId, st.gen);
                    CatchupCursor cur = new CatchupCursor(st.curTargetSinceUnix, st.downOffsetId,
                            st.highWaterId, 0, 0, st.curStartedAtSec, st.curTotalPages);
                    rt.store.putMeta(META_CATCHUP_CURSOR_PREFIX + dialogId, cur.serialize());
                    if (st.pagesFetched >= CATCHUP_PAGES_PER_PASS) {
                        st.anyIncomplete = true;
                        advanceCatchupDialog(st);
                        return;
                    }
                    v2Queue.postRunnable(() -> catchupStep(st), 60);
                    return;
                }
                st.topOffsetId = minId;
                if (st.pagesFetched == 1 || st.pagesFetched % 10 == 0 || st.pagesFetched >= CATCHUP_PAGES_PER_PASS) {
                    CatchupCursor cur = new CatchupCursor(st.curTargetSinceUnix, st.downOffsetId,
                            st.highWaterId, st.topOffsetId, st.topMaxId, st.curStartedAtSec, st.curTotalPages);
                    rt.store.putMeta(META_CATCHUP_CURSOR_PREFIX + dialogId, cur.serialize());
                }
                if (st.pagesFetched >= CATCHUP_PAGES_PER_PASS) {
                    st.anyIncomplete = true;
                    advanceCatchupDialog(st);
                    return;
                }
                v2Queue.postRunnable(() -> catchupStep(st), 60);
                return;
            }

            // Phase 2: DOWN (continuation from downOffsetId toward curTargetSinceUnix)
            st.downPagesFetched++;
            if (st.highWaterId == 0 && maxId > 0) {
                st.highWaterId = maxId;
            }
            if (msgs == null || msgs.isEmpty()) {
                clearCatchupCursor(rt, dialogId);
                advanceCatchupDialog(st);
                return;
            }
            boolean noProgress = minId == Integer.MAX_VALUE || (st.downOffsetId > 0 && minId >= st.downOffsetId);
            boolean reachedSince = st.curTargetSinceUnix > 0L && minDate != Long.MAX_VALUE && minDate <= st.curTargetSinceUnix;
            if (noProgress || reachedSince) {
                clearCatchupCursor(rt, dialogId);
                advanceCatchupDialog(st);
                return;
            }
            st.downOffsetId = minId;
            if (st.pagesFetched >= CATCHUP_PAGES_PER_PASS) {
                long cbNow = serverNowSeconds(st.account);
                // Only apply 7-day / 2000-page hold deadline AFTER Phase 1 finished AND a real downward pass ran!
                if (st.downPagesFetched > 0 && isCatchupHoldDeadlineExceeded(cbNow, st.curStartedAtSec, st.curTotalPages)) {
                    clearCatchupCursor(rt, dialogId);
                    advanceCatchupDialog(st);
                    return;
                }
                CatchupCursor cur = new CatchupCursor(st.curTargetSinceUnix, st.downOffsetId,
                        st.highWaterId, 0, 0, st.curStartedAtSec, st.curTotalPages);
                rt.store.putMeta(META_CATCHUP_CURSOR_PREFIX + dialogId, cur.serialize());
                st.anyIncomplete = true;
                advanceCatchupDialog(st);
                return;
            }
            if (st.pagesFetched == 1 || st.pagesFetched % 10 == 0) {
                CatchupCursor cur = new CatchupCursor(st.curTargetSinceUnix, st.downOffsetId,
                        st.highWaterId, 0, 0, st.curStartedAtSec, st.curTotalPages);
                rt.store.putMeta(META_CATCHUP_CURSOR_PREFIX + dialogId, cur.serialize());
            }
            v2Queue.postRunnable(() -> catchupStep(st), 60);
        });
    }

    private static void handleCatchupError(CatchupState st, TLRPC.TL_error error) {
        if (classifyCatchupError(error) == CatchupErrorKind.PERMANENT) {
            long dialogId = st.dialogs.get(st.dialogIndex);
            FileLog.d("spidergram v2 catchup: skipping inaccessible dialog " + dialogId
                    + " (" + (error == null ? "null" : error.code + " " + error.text) + ")");
            clearCatchupCursor(st.rt, dialogId);
            advanceCatchupDialog(st);
            return;
        }
        if (st.transientRetries < MAX_CATCHUP_TRANSIENT_RETRIES) {
            st.transientRetries++;
            long delayMs = transientRetryDelayMs(error, st.transientRetries);
            v2Queue.postRunnable(() -> catchupStep(st), delayMs);
            return;
        }
        // Transient retries exhausted: do NOT mark telegramSynced=true so pre-keys are preserved.
        synchronized (st.rt.engineLock) {
            if (st.rt.syncGeneration == st.gen) {
                st.rt.telegramCatchupRunning = false;
            }
        }
        // The chats it has been through are remembered; the rest is asked for a little later.
        v2Queue.postRunnable(() -> {
            if (!st.rt.forgotten && runtimes.get(st.rt.ownerUid) == st.rt && st.rt.syncGeneration == st.gen) {
                onTelegramSynced(st.account);
            }
        }, 10 * answerLimitMs);
    }

    private static void resolveMissingPeerForCatchup(final CatchupState st, final long dialogId) {
        if (!st.triedDialogsFetch) {
            st.triedDialogsFetch = true;
            TLRPC.TL_messages_getDialogs req = new TLRPC.TL_messages_getDialogs();
            req.limit = 100;
            req.offset_peer = new TLRPC.TL_inputPeerEmpty();
            askTelegram(st.account, req, (response, error) -> {
                if (st.rt.syncGeneration != st.gen) return;
                if (error != null) {
                    handleCatchupError(st, error);
                    return;
                }
                if (response instanceof TLRPC.messages_Dialogs) {
                    TLRPC.messages_Dialogs dRes = (TLRPC.messages_Dialogs) response;
                    MessagesController mc = MessagesController.getInstance(st.account);
                    if (dRes.users != null && !dRes.users.isEmpty()) mc.putUsers(dRes.users, false);
                    if (dRes.chats != null && !dRes.chats.isEmpty()) mc.putChats(dRes.chats, false);
                }
                catchupStep(st);
            });
            return;
        }
        if (!st.triedPeerNetResolve) {
            st.triedPeerNetResolve = true;
            if (dialogId > 0) {
                TLRPC.TL_users_getUsers req = new TLRPC.TL_users_getUsers();
                TLRPC.TL_inputUser iu = new TLRPC.TL_inputUser();
                iu.user_id = dialogId;
                req.id.add(iu);
                askTelegram(st.account, req, (response, error) -> {
                    if (st.rt.syncGeneration != st.gen) return;
                    if (error != null) {
                        st.triedPeerNetResolve = classifyCatchupError(error) == CatchupErrorKind.PERMANENT;
                        handleCatchupError(st, error);
                        return;
                    }
                    if (response instanceof org.telegram.tgnet.Vector) {
                        ArrayList<TLRPC.User> users = new ArrayList<>();
                        for (Object o : ((org.telegram.tgnet.Vector) response).objects) {
                            if (o instanceof TLRPC.User) users.add((TLRPC.User) o);
                        }
                        if (!users.isEmpty()) {
                            MessagesController.getInstance(st.account).putUsers(users, false);
                            catchupStep(st);
                            return;
                        }
                    }
                    // Server confirmed peer does not exist / inaccessible
                    clearCatchupCursor(st.rt, dialogId);
                    advanceCatchupDialog(st);
                });
                return;
            }
            TLRPC.TL_messages_getChats req = new TLRPC.TL_messages_getChats();
            req.id.add(-dialogId);
            askTelegram(st.account, req, (response, error) -> {
                if (st.rt.syncGeneration != st.gen) return;
                if (error != null) {
                    st.triedPeerNetResolve = classifyCatchupError(error) == CatchupErrorKind.PERMANENT;
                    handleCatchupError(st, error);
                    return;
                }
                if (response instanceof TLRPC.messages_Chats) {
                    TLRPC.messages_Chats cRes = (TLRPC.messages_Chats) response;
                    if (cRes.chats != null && !cRes.chats.isEmpty()) {
                        MessagesController.getInstance(st.account).putChats(cRes.chats, false);
                        if (resolveInputPeerFromMemoryOrStorage(st.account, dialogId) != null) {
                            catchupStep(st);
                            return;
                        }
                    }
                }
                clearCatchupCursor(st.rt, dialogId);
                advanceCatchupDialog(st);
            });
            return;
        }
        clearCatchupCursor(st.rt, dialogId);
        advanceCatchupDialog(st);
    }

    private static TLRPC.InputPeer resolveInputPeerFromMemoryOrStorage(int account, long dialogId) {
        if (account < 0 || dialogId == 0) return null;
        MessagesController mc = MessagesController.getInstance(account);
        boolean known = dialogId > 0 ? mc.getUser(dialogId) != null : mc.getChat(-dialogId) != null;
        if (!known) {
            try {
                MessagesStorage ms = MessagesStorage.getInstance(account);
                if (dialogId > 0) {
                    TLRPC.User u = ms.getUserSync(dialogId);
                    if (u != null) {
                        mc.putUser(u, true);
                        known = true;
                    }
                } else {
                    TLRPC.Chat c = ms.getChatSync(-dialogId);
                    if (c != null) {
                        mc.putChat(c, true);
                        known = true;
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        if (!known) {
            return null;
        }
        TLRPC.InputPeer peer = mc.getInputPeer(dialogId);
        return peer != null && !(peer instanceof TLRPC.TL_inputPeerEmpty) ? peer : null;
    }

    private static CatchupErrorKind classifyCatchupError(TLRPC.TL_error error) {
        if (error == null) return CatchupErrorKind.TRANSIENT;
        String text = error.text == null ? "" : error.text.toUpperCase(java.util.Locale.US);
        if (error.code == 420 || text.startsWith("FLOOD_WAIT") || text.startsWith("SLOWMODE_WAIT")
                || error.code <= 0 || error.code >= 500 || error.code == -500) {
            return CatchupErrorKind.TRANSIENT;
        }
        if (text.contains("CHANNEL_PRIVATE")
                || text.contains("CHANNEL_INVALID")
                || text.contains("CHANNEL_PUBLIC_GROUP_NA")
                || text.contains("CHAT_ID_INVALID")
                || text.contains("CHAT_INVALID")
                || text.contains("CHAT_FORBIDDEN")
                || text.contains("CHAT_RESTRICTED")
                || text.contains("CHAT_WRITE_FORBIDDEN")
                || text.contains("USER_NOT_PARTICIPANT")
                || text.contains("USER_BANNED_IN_CHANNEL")
                || text.contains("PEER_ID_INVALID")
                || text.contains("INPUT_USER_DEACTIVATED")
                || text.contains("USER_ID_INVALID")
                || text.contains("USER_IS_BLOCKED")
                || text.contains("MIGRATED")) {
            return CatchupErrorKind.PERMANENT;
        }
        return CatchupErrorKind.TRANSIENT;
    }

    private static long transientRetryDelayMs(TLRPC.TL_error error, int attempt) {
        if (error != null && error.text != null) {
            String upper = error.text.toUpperCase(java.util.Locale.US);
            int idx = upper.indexOf("WAIT_");
            if (idx >= 0) {
                String tail = upper.substring(idx + 5);
                int end = 0;
                while (end < tail.length() && Character.isDigit(tail.charAt(end))) end++;
                if (end > 0) {
                    try {
                        long sec = Long.parseLong(tail.substring(0, end));
                        return Math.min(300_000L, Math.max(1000L, sec * 1000L + 200L));
                    } catch (NumberFormatException ignore) {
                    }
                }
            }
        }
        return Math.min(60_000L, 2000L << Math.min(Math.max(0, attempt - 1), 5));
    }

    private static void processUnprocessedMessagesIfAny(int account, ArrayList<TLRPC.Message> msgs) {
        if (msgs == null || msgs.isEmpty()) return;
        boolean anyEnc = false;
        for (TLRPC.Message m : msgs) {
            if (m != null && SpiderCodec.looksEncrypted(m.message)) {
                anyEnc = true;
                break;
            }
        }
        if (!anyEnc) return;
        int prev = Spidergram.pushAccount(account);
        Spidergram.beginMessageBatch(account);
        try {
            for (TLRPC.Message m : msgs) {
                if (m != null && SpiderCodec.looksEncrypted(m.message)) {
                    Spidergram.onMessage(m);
                }
            }
        } finally {
            Spidergram.endMessageBatch(account);
            Spidergram.popAccount(prev);
        }
    }

    /** Called by SpiderRelay after a full poll pass across all boxes of this account. */
    static void onRelayPollFinished(long ownerUid, boolean cleanComplete) {
        if (ownerUid == 0) return;
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null) return;
        int account = accountForUid(ownerUid);
        if (!cleanComplete) {
            // Relay unavailable or still has more pages: do NOT advance markSynced!
            runSafePartialMaintenanceIfDue(account, rt);
            return;
        }
        long now = serverNowSeconds(account);
        long el = elapsedSec();
        synchronized (rt.engineLock) {
            if (rt.syncEpochStartedAtSec == 0L) {
                rt.syncEpochStartedAtSec = now;
            }
            rt.relaySynced = true;
            rt.relaySyncedGen = rt.syncGeneration;
            rt.relaySyncedAtSec = now;
            rt.relaySyncedElapsedSec = el;
        }
        maybeCompleteSync(account, rt);
    }

    /**
     * Exact condition for calling engine.markSynced() (v2-design.md §5.5):
     *   hasVerifiedServerTime()
     *   && telegramSynced is fresh in current syncGeneration
     *   && (no relay boxes exist || relaySynced is fresh in current syncGeneration AND >= syncEpochStartedAtSec).
     */
    private static void maybeCompleteSync(final int account, final AccountRuntime rt) {
        if (!hasVerifiedServerTime()) {
            return;
        }
        long now = serverNowSeconds(account);
        long el = elapsedSec();
        boolean hasBoxes = hasAnyRelayBoxes(rt);
        boolean tgFresh;
        boolean relayFresh;
        synchronized (rt.engineLock) {
            long gen = rt.syncGeneration;
            tgFresh = rt.telegramSynced
                    && rt.telegramSyncedGen == gen
                    && rt.telegramSyncedAtSec > 0L
                    && (now - rt.telegramSyncedAtSec <= SYNC_FRESHNESS_MAX_SEC)
                    && (el - rt.telegramSyncedElapsedSec <= SYNC_FRESHNESS_MAX_SEC);
            relayFresh = !hasBoxes || (rt.relaySynced
                    && rt.relaySyncedGen == gen
                    && rt.relaySyncedAtSec > 0L
                    && (rt.syncEpochStartedAtSec == 0L || rt.relaySyncedAtSec >= rt.syncEpochStartedAtSec)
                    && (now - rt.relaySyncedAtSec <= SYNC_FRESHNESS_MAX_SEC)
                    && (el - rt.relaySyncedElapsedSec <= SYNC_FRESHNESS_MAX_SEC));
        }
        if (!tgFresh || !relayFresh) {
            if (tgFresh && hasBoxes && !relayFresh) {
                SpiderRelay.wake();
            }
            runSafePartialMaintenanceIfDue(account, rt);
            return;
        }
        long nowMs = SystemClock.uptimeMillis();
        if (rt.lastMarkSyncedMs != 0L && nowMs - rt.lastMarkSyncedMs < SYNC_MIN_INTERVAL_MS) {
            return;
        }
        rt.lastMarkSyncedMs = nowMs;
        v2Queue.postRunnable(() -> executeMarkSynced(account, rt));
    }

    private static boolean hasAnyRelayBoxes(AccountRuntime rt) {
        if (!SpiderKeys.dialogsWithKeys().isEmpty()) {
            for (SpiderKeys.ChatRef r : SpiderKeys.dialogsWithKeys()) {
                if (r.ownerUid == rt.ownerUid) return true;
            }
        }
        synchronized (rt.engineLock) {
            for (Long cid : rt.store.listChatIds()) {
                if (!rt.engine.chat(cid).epochs.isEmpty()) return true;
            }
        }
        return false;
    }

    private static void executeMarkSynced(int account, AccountRuntime rt) {
        if (rt == null || rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
        int preKeyBefore;
        int preKeyAfter;
        List<Long> upgradedDialogs = new ArrayList<>();
        List<Long> pruneV1Dialogs = new ArrayList<>();
        Set<Long> upgradedV2ForLegacyPrune;
        List<PendingOutboxDispatch> outboxToSend = new ArrayList<>();
        long now = serverNowSeconds(account);

        // Collect enabled chats BEFORE taking engineLock (preserves SpiderAuto.lock -> engineLock order).
        List<Long> enabledDialogs = SpiderAuto.listEnabledDialogsForUid(rt.ownerUid);

        synchronized (rt.engineLock) {
            preKeyBefore = rt.engine.deviceState().currentPreKeyId;
            // 1. Advance lastSyncedAt, rotate stale pre-key, prune expired pre-keys & service keys across all chats
            rt.engine.markSynced();
            preKeyAfter = rt.engine.deviceState().currentPreKeyId;

            // 2. Check v1 -> v2 upgrade timer, atomically create epoch #1 for any v2 chat with 0 epochs,
            //    prune legacy v1 keys, and collect all unconfirmed epoch packets in ONE locked pass.
            for (Long wireChatId : rt.store.listChatIds()) {
                long dialogId = rt.store.resolveDialogIdForWireChat(wireChatId);
                if (dialogId == 0) continue;
                boolean wasV1 = rt.engine.canSendV1(wireChatId);
                if (rt.engine.checkV2Upgrade(wireChatId)) {
                    if (wasV1) {
                        upgradedDialogs.add(dialogId);
                    }
                    if (rt.engine.maybePruneLegacyV1Keys(wireChatId)) {
                        pruneV1Dialogs.add(dialogId);
                    }
                }
                maybeEnsureSendableEpochLocked(rt, account, dialogId, wireChatId, false, null);
                for (SpiderV2Engine.PendingEpochOutbox ob : rt.engine.pendingEpochPackets(wireChatId)) {
                    outboxToSend.add(new PendingOutboxDispatch(dialogId, wireChatId, ob.epochId, ob.packets));
                }
            }
            upgradedV2ForLegacyPrune = collectUpgradedV2IfLegacyIdentityOverLocked(rt, now, enabledDialogs);
        }
        if (upgradedV2ForLegacyPrune != null) {
            SpiderAuto.eraseLegacyV1StaticKemPair(rt.ownerUid, upgradedV2ForLegacyPrune);
        }

        for (long d : pruneV1Dialogs) {
            SpiderKeys.pruneAllForV2Chat(rt.ownerUid, d);
        }

        // Dispatch all pending MEMBERS_V2 / KEYS_V2 packets (both crash-recovered and newly created)
        for (PendingOutboxDispatch d : outboxToSend) {
            dispatchEpochPackets(account, rt, d.dialogId, d.wireChatId, d.epochId, d.packets, null);
        }

        // Broadcast fresh ANNOUNCE_V2 to all active chats if pre-key rotated
        if (preKeyAfter > preKeyBefore && account >= 0) {
            for (long dialogId : SpiderAuto.listEnabledDialogsForUid(rt.ownerUid)) {
                sendAnnounceV2(account, rt.ownerUid, dialogId, false);
            }
        }

        for (long dialogId : upgradedDialogs) {
            AndroidUtilities.runOnUIThread(() -> SpiderAuto.onV2StateChanged(rt.ownerUid, dialogId));
        }

        long pruneNow = serverNowSeconds(account);
        rt.store.pruneSentCache(pruneNow - SENT_CACHE_TTL_SEC);
        rt.store.prunePendingWires(pruneNow - PENDING_WIRE_TTL_SEC);
    }

    /** Safe maintenance when only one channel is reachable: rotates pre-key (keeping old one) & scrubs draftKey/callKey. */
    private static void runSafePartialMaintenanceIfDue(final int account, final AccountRuntime rt) {
        if (!hasVerifiedServerTime()) return;
        long now = serverNowSeconds(account);
        if (now - rt.lastPartialMaintSec < 3600L) return;
        rt.lastPartialMaintSec = now;
        v2Queue.postRunnable(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
            boolean rotated;
            synchronized (rt.engineLock) {
                rotated = rt.engine.maybeRotatePreKey(false);
                for (Long wireChatId : rt.store.listChatIds()) {
                    rt.engine.maintenance(wireChatId);
                }
            }
            if (rotated && account >= 0) {
                for (long dialogId : SpiderAuto.listEnabledDialogsForUid(rt.ownerUid)) {
                    sendAnnounceV2(account, rt.ownerUid, dialogId, false);
                }
            }
        });
    }

    private static Set<Long> collectUpgradedV2IfLegacyIdentityOverLocked(
            AccountRuntime rt, long now, List<Long> enabledDialogs) {
        HashSet<Long> enabledWireChats = new HashSet<>();
        for (long dialogId : enabledDialogs) {
            enabledWireChats.add(Spidergram.wireChatId(rt.ownerUid, dialogId));
        }
        HashSet<Long> upgradedV2Chats = new HashSet<>();
        long latestUpgradeAt = 0L;
        for (Long cid : rt.store.listChatIds()) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(cid);
            if (cs.protocolVersion >= 2 && cs.legacyV1Keys.isEmpty()) {
                upgradedV2Chats.add(cid);
                if (cs.v2UpgradedAt > latestUpgradeAt) {
                    latestUpgradeAt = cs.v2UpgradedAt;
                }
            } else if (enabledWireChats.contains(cid) || (cs.protocolVersion >= 2 && !cs.legacyV1Keys.isEmpty())) {
                return null;
            }
        }
        for (long dialogId : enabledDialogs) {
            if (!upgradedV2Chats.contains(Spidergram.wireChatId(rt.ownerUid, dialogId))) {
                return null;
            }
        }
        if (latestUpgradeAt <= 0L || now - latestUpgradeAt < LEGACY_IDENTITY_PRUNE_GRACE_SEC) {
            return null;
        }
        return upgradedV2Chats;
    }

    /**
     * True when an incoming v1 control packet from {@code senderUid} genuinely indicates the peer
     * still runs an older build after our static v1 KEM pair was erased.
     */
    static boolean shouldWarnLegacyV1Peer(long ownerUid, long dialogId, long senderUid, long msgDateSec) {
        if (ownerUid == 0 || dialogId == 0 || senderUid <= 0 || senderUid == ownerUid) return false;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            if (cs == null) return true;
            if (!cs.epochs.isEmpty() || cs.maxEpochSeq > 0) return false;
            for (SpiderV2Engine.PeerDevice p : cs.knownDevices.values()) {
                if (p.userId == senderUid && p.capsLevel >= SpiderV2Codec.CAPS_LEVEL_V2) {
                    return false;
                }
            }
            if (!cs.knownDevices.isEmpty() && cs.v2UpgradedAt > 0L && msgDateSec > 0L && msgDateSec < cs.v2UpgradedAt) {
                return false;
            }
            return true;
        }
    }

    /** Initializes a newly enabled chat directly on v2 (used once static v1 KEM pair has been pruned). */
    static void initFreshV2Chat(long ownerUid, long dialogId, boolean confirmNewDevices) {
        if (ownerUid == 0 || dialogId == 0) return;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            rt.engine.initFreshV2Chat(wireChatId, confirmNewDevices);
            if (!rt.forgotten && runtimes.get(ownerUid) == rt) {
                accountsWithV2.put(ownerUid, Boolean.TRUE);
                anyV2 = true;
            }
        }
        SpiderAuto.noteOnV2(ownerUid, dialogId);
    }

    private static final class PendingOutboxDispatch {
        final long dialogId;
        final long wireChatId;
        final byte[] epochId;
        final List<String> packets;

        PendingOutboxDispatch(long dialogId, long wireChatId, byte[] epochId, List<String> packets) {
            this.dialogId = dialogId;
            this.wireChatId = wireChatId;
            this.epochId = epochId;
            this.packets = packets;
        }
    }

    // ---- Chat opened / control building & handling ----------------------------------------------

    static void onChatOpened(final int account, final long ownerUid, final long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return;
        final AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        v2Queue.postRunnable(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
            long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
            List<PendingOutboxDispatch> outbox = new ArrayList<>();
            boolean justUpgraded = false;
            boolean createdFirst = false;
            boolean pruneV1 = false;
            boolean needInitialAnnounce = false;
            synchronized (rt.engineLock) {
                rt.store.rememberDialogMapping(wireChatId, dialogId);
                boolean wasV1 = rt.engine.canSendV1(wireChatId);
                if (rt.engine.checkV2Upgrade(wireChatId)) {
                    justUpgraded = wasV1;
                    if (rt.engine.maybePruneLegacyV1Keys(wireChatId)) {
                        pruneV1 = true;
                    }
                }
                createdFirst = maybeEnsureSendableEpochLocked(rt, account, dialogId, wireChatId, false, null);
                for (SpiderV2Engine.PendingEpochOutbox ob : rt.engine.pendingEpochPackets(wireChatId)) {
                    outbox.add(new PendingOutboxDispatch(dialogId, wireChatId, ob.epochId, ob.packets));
                }
                if (parseLongSafe(rt.store.getMeta("ann_v2:" + wireChatId), 0L) == 0L && SpiderAuto.isAuto(ownerUid, dialogId)) {
                    Long before = rt.announcedAtMs.get(dialogId); // done when somebody confirms it, see onPacketDelivered
                    needInitialAnnounce = before == null || SystemClock.elapsedRealtime() - before > ANNOUNCE_AGAIN_MS;
                }
            }
            if (pruneV1) {
                SpiderKeys.pruneAllForV2Chat(ownerUid, dialogId);
            }
            for (PendingOutboxDispatch d : outbox) {
                dispatchEpochPackets(account, rt, d.dialogId, d.wireChatId, d.epochId, d.packets, null);
            }
            sendQueuedToTelegram(account, rt, dialogId, wireChatId);
            if (needInitialAnnounce) {
                sendAnnounceV2(account, ownerUid, dialogId, false);
            }
            replayHeld(account, rt, dialogId);
            askWhoIsHere(account, rt, dialogId);
            if (justUpgraded || createdFirst) {
                AndroidUtilities.runOnUIThread(() -> SpiderAuto.onV2StateChanged(ownerUid, dialogId));
            }
        });
    }

    /** Builds and sends ANNOUNCE_V2 to Telegram and backup-channel mailboxes. */
    static void sendAnnounceV2(int account, long ownerUid, long dialogId, boolean needEpoch) {
        if (ownerUid == 0 || dialogId == 0) return;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        String wire;
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            wire = rt.engine.buildAnnounce(wireChatId, needEpoch);
        }
        if (wire != null) {
            rt.announceOnItsWay.put(dialogId, SpiderRelayCodec.wireId(wire));
            rt.announcedAtMs.put(dialogId, SystemClock.elapsedRealtime());
            rt.announcedAt.put(dialogId, serverNowSeconds(account));
            SpiderRelay.postV2ControlOnce(ownerUid, dialogId, wire, SpiderAuto.sendControlRaw(account, dialogId, wire));
        }
    }

    /** Handles incoming v2 control packets (0x02 0x11..0x14) from Telegram or Yandex relay. */
    static String onControlV2(int account, long ownerUid, long dialogId, long senderId, String wire,
                              long messageDate, boolean fromRelay, byte[] sourceRelayKey) {
        return onControlV2(account, ownerUid, dialogId, senderId, wire, messageDate, fromRelay, sourceRelayKey, false);
    }

    /** @param again the packet was held before and is looked at once more */
    private static String onControlV2(int account, long ownerUid, long dialogId, long senderId, String wire,
                                      long messageDate, boolean fromRelay, byte[] sourceRelayKey, boolean again) {
        if (ownerUid == 0 || dialogId == 0 || wire == null) return null;
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        if (raw == null || raw.length < 2 || raw[0] != SpiderCodec.CONTROL) return null;
        byte type = raw[1];
        if (type != SpiderV2Codec.TYPE_ANNOUNCE_V2
                && type != SpiderV2Codec.TYPE_KEYS_V2
                && type != SpiderV2Codec.TYPE_VOUCH_V2
                && type != SpiderV2Codec.TYPE_MEMBERS_V2) {
            return null;
        }
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return notSaved(fromRelay);
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        boolean dm = dialogId > 0;

        boolean triggerRotate = false;
        boolean justUpgraded = false;
        boolean epochInstalled = false;
        boolean pruneV1 = false;
        boolean preKeyExpired = false;
        boolean progress = false;
        boolean askPerson = false;
        int sendableEpochSeq = 0;
        byte[] installedEpochId = null;
        String shown = null;
        List<PendingOutboxDispatch> immediateOutbox = new ArrayList<>();
        SpiderV2Codec.AnnounceV2 announced = null;
        SpiderV2Engine.ControlResult res;
        // Asked before engineLock is taken: the lock of SpiderAuto comes first.
        final SpiderV2Codec.AnnounceV2 ann = type == SpiderV2Codec.TYPE_ANNOUNCE_V2 ? SpiderV2Codec.parseAnnounceV2(wire) : null;
        final boolean codeCompared = ann != null && SpiderAuto.isVerified(ownerUid, dialogId, ann.userId, ann.deviceId, ann.ed25519Pub);

        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            SpiderV2Engine.ControlContext ctx = new SpiderV2Engine.ControlContext(
                    dm, dm ? dialogId : 0L, senderId, dm ? null : SpiderRoles.of(ownerUid, dialogId), fromRelay, messageDate);
            if (type == SpiderV2Codec.TYPE_ANNOUNCE_V2) {
                if (ann == null || ann.chatId != wireChatId) {
                    return SpiderStrings.CONTROL_FORGED;
                }
                res = rt.engine.onAnnounceV2(wireChatId, wire, ctx);
                if (res.hold) {
                    shown = String.format(dm ? SpiderStrings.CONTROL_ANNOUNCE_DM : SpiderStrings.CONTROL_ANNOUNCE_WAITS, safetyCode16(ann.ed25519Pub));
                } else if (!res.accepted) {
                    if (SpiderV2Engine.NOT_SAVED.equals(res.reason)) return notSaved(fromRelay);
                    dropHeldLocked(rt, dialogId, wire);
                    if ("ed25519_pin_mismatch".equals(res.reason)) return SpiderStrings.CONTROL_KEY_CHANGED;
                    if ("device_rejected".equals(res.reason)) {
                        return String.format(SpiderStrings.CONTROL_ANNOUNCE_REJECTED, safetyCode16(ann.ed25519Pub));
                    }
                    return "user_removed".equals(res.reason) || SpiderV2Engine.UNPROVEN.equals(res.reason)
                            ? String.format(SpiderStrings.CONTROL_ANNOUNCE_WAITS, safetyCode16(ann.ed25519Pub)) : SpiderStrings.CONTROL_FORGED;
                } else {
                    announced = ann;
                    progress = true;
                    boolean self = "self".equals(res.reason);
                    boolean needsEp = ann.needsEpoch();
                    SpiderV2Engine.PeerDevice p = rt.engine.chat(wireChatId).knownDevices.get(ann.userId + ":" + ann.deviceId);
                    boolean trusted = self || p != null && p.trusted;
                    boolean wasV1 = rt.engine.canSendV1(wireChatId);
                    if (rt.engine.checkV2Upgrade(wireChatId)) {
                        justUpgraded = wasV1;
                    }
                    if (p != null && codeCompared) {
                        rt.engine.setVerified(wireChatId, ann.userId, ann.deviceId, ann.ed25519Pub, true);
                    }
                    boolean createdFirst = account >= 0 && maybeEnsureSendableEpochLocked(rt, account, dialogId, wireChatId, true, immediateOutbox);
                    if (!createdFirst && !self && trusted && !rt.engine.canSendV1(wireChatId) && (res.needRotation || needsEp)) {
                        triggerRotate = true;
                    }
                    if (!trusted && !rt.engine.canSendV1(wireChatId)
                            && Math.max(messageDate, ann.created) > serverNowSeconds(account) - RECENT_ANNOUNCE_SEC) {
                        rt.recentlyAnnounced.add(dialogId + "/" + ann.userId + ":" + ann.deviceId);
                        askPerson = true;
                    }
                    shown = self ? SpiderStrings.CONTROL_ANNOUNCE_SELF
                            : String.format(dm ? SpiderStrings.CONTROL_ANNOUNCE_DM : trusted ? SpiderStrings.CONTROL_ANNOUNCE : SpiderStrings.CONTROL_ANNOUNCE_WAITS,
                            safetyCode16(ann.ed25519Pub));
                }
            } else if (type == SpiderV2Codec.TYPE_VOUCH_V2) {
                SpiderV2Codec.VouchV2 v = SpiderV2Codec.parseVouchV2(wire);
                if (v == null || v.chatId != wireChatId) {
                    return SpiderStrings.CONTROL_FORGED;
                }
                res = rt.engine.onVouchV2(wireChatId, wire, ctx);
                boolean approves = v.verdict == SpiderV2Codec.VERDICT_APPROVE;
                if (SpiderV2Engine.NOT_SAVED.equals(res.reason)) {
                    return notSaved(fromRelay);
                } else if (res.hold) {
                    shown = SpiderStrings.CONTROL_KEYS_V2;
                } else if (!res.accepted) {
                    dropHeldLocked(rt, dialogId, wire);
                    SpiderV2Engine.PeerDevice author = rt.engine.chat(wireChatId).knownDevices.get(v.userId + ":" + v.deviceId);
                    if ("about_this_device".equals(res.reason) && author != null && author.trusted && Arrays.equals(author.ed25519Pub, v.ed25519Pub)) {
                        return approves ? SpiderStrings.CONTROL_VOUCH_ME : SpiderStrings.CONTROL_REJECT_ME;
                    }
                    return SpiderStrings.CONTROL_FORGED;
                } else {
                    progress = res.needRotation;
                    if (!approves && res.needRotation && !rt.engine.canSendV1(wireChatId)) {
                        triggerRotate = true;
                    } else {
                        SpiderV2Engine.EpochState active = rt.engine.activeSendEpoch(wireChatId);
                        if (active != null) {
                            recordSendableEpochSeqLocked(rt, wireChatId, active.epochSeq);
                            sendableEpochSeq = active.epochSeq;
                        }
                    }
                    shown = approves
                            ? String.format(SpiderStrings.CONTROL_VOUCH_NO_CODE, SpiderAuto.name(account, v.targetUserId))
                            : String.format(SpiderStrings.CONTROL_REJECT_NO_CODE, SpiderAuto.name(account, v.targetUserId));
                }
            } else if (type == SpiderV2Codec.TYPE_MEMBERS_V2) {
                res = rt.engine.onMembersV2(wireChatId, wire, ctx);
                if (SpiderV2Engine.NOT_SAVED.equals(res.reason)) {
                    return notSaved(fromRelay);
                }
                if (!res.accepted && !res.hold) {
                    dropHeldLocked(rt, dialogId, wire);
                    return SpiderStrings.CONTROL_FORGED;
                }
                progress = res.accepted;
                shown = SpiderStrings.CONTROL_KEYS_V2_MEMBERS;
            } else {
                res = rt.engine.onKeysV2(wireChatId, wire, ctx);
                if (res.accepted) {
                    epochInstalled = true;
                    progress = true;
                    installedEpochId = res.epochId;
                    if (!rt.forgotten && runtimes.get(ownerUid) == rt) {
                        accountsWithV2.put(ownerUid, Boolean.TRUE);
                        anyV2 = true;
                    }
                    if (installedEpochId != null) {
                        rt.epochToDialog.put(SpiderControl.toHex(installedEpochId), dialogId);
                    }
                    SpiderV2Engine.EpochState active = rt.engine.activeSendEpoch(wireChatId);
                    if (active != null) {
                        recordSendableEpochSeqLocked(rt, wireChatId, active.epochSeq);
                        sendableEpochSeq = active.epochSeq;
                    }
                    if (res.needRotation && !rt.engine.canSendV1(wireChatId)) {
                        triggerRotate = true;
                    }
                    if (!rt.engine.canSendV1(wireChatId) && rt.engine.maybePruneLegacyV1Keys(wireChatId)) {
                        pruneV1 = true;
                    }
                    shown = dm ? SpiderStrings.CONTROL_KEYS_MINE_DM : SpiderStrings.CONTROL_KEYS_MINE;
                } else if (SpiderV2Engine.NOT_SAVED.equals(res.reason)) {
                    return notSaved(fromRelay);
                } else {
                    preKeyExpired = res.preKeyExpired;
                    if (SpiderE2E.isOn() && !"epoch_replay".equals(res.reason)) {
                        SpiderE2E.log("note: a key is not taken: " + res.reason); // test branch
                    }
                    askPerson = "sender_untrusted".equals(res.reason);
                    if (res.hold || preKeyExpired || "epoch_expired".equals(res.reason)) {
                        shown = SpiderStrings.CONTROL_KEYS_V2;
                    } else if ("not_for_me".equals(res.reason) || "epoch_replay".equals(res.reason)) { // for others, or seen before
                        shown = SpiderStrings.CONTROL_KEYS_V2;
                    } else {
                        dropHeldLocked(rt, dialogId, wire);
                        return SpiderStrings.CONTROL_FORGED;
                    }
                }
            }
            if (res.hold) {
                if (!holdLocked(rt, dialogId, senderId, wire, messageDate, fromRelay, sourceRelayKey)) {
                    return notSaved(fromRelay);
                }
            } else {
                dropHeldLocked(rt, dialogId, wire);
            }
        }
        if (res.hold && account >= 0) {
            if ("need_admins".equals(res.reason)) {
                SpiderRoles.ask(account, ownerUid, dialogId);
            } else if (!again && (SpiderV2Engine.MEMBER_CHECK.equals(res.reason) || "user_removed".equals(res.reason))) {
                askWhoIsHereSoon(account, rt, dialogId, 0L);
            }
        }
        if (askPerson && !again) {
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onDecisionNeeded(ownerUid, dialogId));
        }
        if (announced != null) {
            SpiderCaps.note(announced.userId, announced.deviceId, announced.capsLevel);
            if (!"self".equals(res.reason)) {
                SpiderAuto.clearLegacyPeerNeedsUpdate(ownerUid, dialogId);
            }
        } else if (epochInstalled) {
            SpiderAuto.clearLegacyPeerNeedsUpdate(ownerUid, dialogId);
        }
        if (pruneV1) {
            SpiderKeys.pruneAllForV2Chat(ownerUid, dialogId);
        }

        if (preKeyExpired && account >= 0) {
            v2Queue.postRunnable(() -> sendAnnounceV2(account, ownerUid, dialogId, true));
        }
        if (!immediateOutbox.isEmpty()) {
            final List<byte[]> extraBoxes = sourceRelayKey != null ? Collections.singletonList(sourceRelayKey.clone()) : null;
            final List<PendingOutboxDispatch> toDispatch = immediateOutbox;
            v2Queue.postRunnable(() -> {
                for (PendingOutboxDispatch d : toDispatch) {
                    dispatchEpochPackets(account, rt, d.dialogId, d.wireChatId, d.epochId, d.packets, extraBoxes);
                }
            });
        }
        if ((triggerRotate || (justUpgraded && immediateOutbox.isEmpty())) && account >= 0) {
            final boolean bypass = justUpgraded;
            final List<byte[]> extraBoxes = sourceRelayKey != null ? Collections.singletonList(sourceRelayKey.clone()) : null;
            v2Queue.postRunnable(() -> rotateEpoch(account, ownerUid, dialogId, bypass, extraBoxes));
        }
        if (progress && !again) {
            replayHeld(account, rt, dialogId);
        }
        if (sendableEpochSeq > 0) {
            onSendableEpochReady(account, rt, dialogId, sendableEpochSeq);
        }
        if (epochInstalled && installedEpochId != null) {
            final byte[] epCopy = installedEpochId.clone();
            v2Queue.postRunnable(() -> onEpochInstalled(account, ownerUid, dialogId, epCopy));
            if (sendableEpochSeq <= 0) {
                AndroidUtilities.runOnUIThread(() -> SpiderAuto.onV2StateChanged(ownerUid, dialogId));
            }
        } else if (justUpgraded || !immediateOutbox.isEmpty()) {
            if (sendableEpochSeq <= 0) {
                AndroidUtilities.runOnUIThread(() -> SpiderAuto.onV2StateChanged(ownerUid, dialogId));
            }
        }
        return shown;
    }

    /**
     * Null leaves the message of Telegram as it came, so it is read again when the chat is. The mailbox gives a
     * packet once: SpiderRelay keeps it then.
     */
    private static String notSaved(boolean fromRelay) {
        if (fromRelay) {
            throw new IllegalStateException("a key packet could not be written down");
        }
        return null;
    }

    // ---- Packets that wait ----------------------------------------------------------------------

    /** Caller holds engineLock. The packets of this chat that wait, as they are on disk. */
    private static List<HeldPacket> heldLocked(AccountRuntime rt, long dialogId) {
        List<HeldPacket> list = rt.held.get(dialogId);
        if (list != null) return list;
        list = new ArrayList<>();
        String saved = rt.store.getSealedMeta(META_HELD_PREFIX + dialogId);
        if (saved != null) {
            try {
                JSONArray a = new JSONArray(saved);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    String k = o.optString("k", "");
                    list.add(new HeldPacket(o.getString("w"), o.optLong("s"), o.optLong("d"), o.optBoolean("r"),
                            k.isEmpty() ? null : SpiderArchiveCodec.fromHex(k), o.optLong("t")));
                }
            } catch (JSONException e) {
                FileLog.e(e);
            }
        }
        rt.held.put(dialogId, list);
        return list;
    }

    private static boolean saveHeldLocked(AccountRuntime rt, long dialogId, List<HeldPacket> list) {
        try {
            JSONArray a = new JSONArray();
            for (HeldPacket p : list) {
                a.put(new JSONObject().put("w", p.wire).put("s", p.senderId).put("d", p.date).put("r", p.fromRelay)
                        .put("k", p.relayKey == null ? "" : SpiderControl.toHex(p.relayKey)).put("t", p.heldAt));
            }
            if (rt.store.putSealedMeta(META_HELD_PREFIX + dialogId, a.length() == 0 ? null : a.toString())) {
                return true;
            }
        } catch (JSONException e) {
            FileLog.e(e);
        }
        rt.held.remove(dialogId); // what is on disk counts
        return false;
    }

    /** Caller holds engineLock. False if the packet could not be written down. */
    private static boolean holdLocked(AccountRuntime rt, long dialogId, long senderId, String wire, long date, boolean fromRelay, byte[] relayKey) {
        List<HeldPacket> list = heldLocked(rt, dialogId);
        for (HeldPacket p : list) {
            if (p.wire.equals(wire) && (fromRelay || !p.fromRelay)) return true;
        }
        list.removeIf(p -> p.wire.equals(wire)); // Telegram says more about it than the mailbox did
        long now = serverNowSeconds(accountForUid(rt.ownerUid));
        list.removeIf(p -> now - p.heldAt > HELD_KEEP_SEC);
        list.add(new HeldPacket(wire, senderId, date, fromRelay, relayKey == null ? null : relayKey.clone(), now));
        while (list.size() > MAX_HELD_PER_CHAT) {
            // Whoever sends the most gives way first, so that one person cannot push out what others sent.
            Map<Long, Integer> count = new HashMap<>();
            long most = senderId;
            for (HeldPacket p : list) {
                int n = count.merge(p.senderId, 1, Integer::sum);
                if (n > count.getOrDefault(most, 0)) most = p.senderId;
            }
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).senderId == most) {
                    list.remove(i);
                    break;
                }
            }
        }
        return saveHeldLocked(rt, dialogId, list);
    }

    private static void dropHeldLocked(AccountRuntime rt, long dialogId, String wire) {
        List<HeldPacket> list = heldLocked(rt, dialogId);
        if (list.removeIf(p -> p.wire.equals(wire))) {
            saveHeldLocked(rt, dialogId, list);
        }
    }

    /** Something has changed (a decision, the list of admins, a new packet): the waiting packets are looked at again. */
    private static void replayHeld(int account, AccountRuntime rt, long dialogId) {
        for (int pass = 0; pass < 4; pass++) {
            List<HeldPacket> todo;
            synchronized (rt.engineLock) {
                todo = new ArrayList<>(heldLocked(rt, dialogId));
            }
            if (todo.isEmpty() || rt.forgotten) return;
            for (HeldPacket p : todo) {
                try {
                    if (SpiderV2Codec.isV2Control(p.wire)) {
                        onControlV2(account, rt.ownerUid, dialogId, p.senderId, p.wire, p.date, p.fromRelay, p.relayKey, true);
                    } else if (SpiderAuto.onHeldControl(rt.ownerUid, dialogId, p.senderId, p.wire, p.date, p.fromRelay, p.relayKey)) {
                        synchronized (rt.engineLock) {
                            dropHeldLocked(rt, dialogId, p.wire);
                        }
                    }
                } catch (RuntimeException e) {
                    FileLog.e(e); // it stays where it is
                }
            }
            synchronized (rt.engineLock) {
                if (heldLocked(rt, dialogId).size() >= todo.size()) return;
            }
        }
    }

    private static void replayHeldSoon(int account, AccountRuntime rt, long dialogId) {
        v2Queue.postRunnable(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
            replayHeld(account, rt, dialogId);
            SpiderTransfers.retry(account, rt.ownerUid, dialogId);
            askWhoIsHere(account, rt, dialogId);
        });
    }

    /** The server has said who manages this group ({@link SpiderRoles}) and, if {@code members} is given, who is in it. */
    static void onGroupKnown(int account, long ownerUid, long dialogId, Set<Long> members, long askedAt) {
        AccountRuntime rt = runtimes.get(ownerUid);
        SpiderTransfers.retry(account, ownerUid, dialogId);
        if (rt == null) return;
        v2Queue.postRunnable(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
            if (members != null) {
                Map<Long, Integer> known = new HashMap<>();
                for (long userId : peopleToAskAbout(rt, dialogId)) {
                    known.put(userId, members.contains(userId) ? SpiderV2Engine.SAYS_PRESENT : SpiderV2Engine.SAYS_ABSENT);
                }
                for (Map.Entry<Long, Integer> e : known.entrySet()) {
                    onServerSays(account, rt, dialogId, e.getKey(), e.getValue(), askedAt);
                }
            }
            replayHeld(account, rt, dialogId);
        });
    }

    // ---- Who is in the group --------------------------------------------------------------------

    /** A packet of the older key exchange that has to wait, see {@link SpiderAuto#onHeldControl}. False if it could not be written down. */
    static boolean hold(long ownerUid, long dialogId, long senderId, String wire, long date, boolean fromRelay, byte[] relayKey) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        synchronized (rt.engineLock) {
            return holdLocked(rt, dialogId, senderId, wire, date, fromRelay, relayKey);
        }
    }

    /** Something has changed in the older key exchange: what waits is looked at again. */
    static void lookAgain(int account, long ownerUid, long dialogId) {
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt != null) replayHeldSoon(account, rt, dialogId);
    }

    /** People of this group whose departure is to be checked, and those who are out here but have sent something since. */
    private static Set<Long> peopleToAskAbout(AccountRuntime rt, long dialogId) {
        Set<Long> out = new HashSet<>(SpiderAuto.usersInDoubt(rt.ownerUid, dialogId));
        List<HeldPacket> held;
        long wireChatId = Spidergram.wireChatId(rt.ownerUid, dialogId);
        synchronized (rt.engineLock) {
            out.addAll(rt.engine.usersInDoubt(wireChatId));
            held = new ArrayList<>(heldLocked(rt, dialogId));
        }
        for (HeldPacket p : held) {
            long userId = subjectOf(p.wire);
            if (userId > 0L && isUserOut(rt, dialogId, userId)) out.add(userId);
        }
        return out;
    }

    /** Whom an announcement or an approval is about, 0 for other packets. */
    private static long subjectOf(String wire) {
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        if (raw == null || raw.length < 2) return 0L;
        if (raw[1] == SpiderV2Codec.TYPE_ANNOUNCE_V2) {
            SpiderV2Codec.AnnounceV2 a = SpiderV2Codec.parseAnnounceV2(wire);
            return a == null ? 0L : a.userId;
        }
        if (raw[1] == SpiderV2Codec.TYPE_VOUCH_V2) {
            SpiderV2Codec.VouchV2 v = SpiderV2Codec.parseVouchV2(wire);
            return v == null ? 0L : v.targetUserId;
        }
        return SpiderAuto.subjectOf(raw);
    }

    private static boolean isUserOut(AccountRuntime rt, long dialogId, long userId) {
        synchronized (rt.engineLock) {
            if (rt.engine.isUserOut(Spidergram.wireChatId(rt.ownerUid, dialogId), userId)) return true;
        }
        return SpiderAuto.isUserOut(rt.ownerUid, dialogId, userId);
    }

    /** True if this person has left the group, as far as this phone knows: until they join again nothing of theirs is accepted. */
    static boolean isUserOut(long ownerUid, long dialogId, long userId) {
        AccountRuntime rt = dialogId >= 0 ? null : runtime(ownerUid);
        return rt != null && isUserOut(rt, dialogId, userId);
    }

    /** True if the newer exchange has devices or approvals of this person in the group, or cannot say now. */
    static boolean hasSomethingOf(long ownerUid, long dialogId, long userId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return true;
        synchronized (rt.engineLock) {
            return rt.engine.hasSomethingOf(Spidergram.wireChatId(ownerUid, dialogId), userId);
        }
    }

    /** True while the server is being asked whether this person is still in the group: what they send waits. */
    static boolean isUserInDoubt(long ownerUid, long dialogId, long userId) {
        AccountRuntime rt = dialogId >= 0 ? null : runtime(ownerUid);
        if (rt == null) return false;
        if (!isV2Chat(ownerUid, dialogId)) return SpiderAuto.usersInDoubt(ownerUid, dialogId).contains(userId);
        synchronized (rt.engineLock) {
            return rt.engine.isUserInDoubt(Spidergram.wireChatId(ownerUid, dialogId), userId);
        }
    }

    private static void askWhoIsHereSoon(int account, AccountRuntime rt, long dialogId, long delayMs) {
        v2Queue.postRunnable(() -> askWhoIsHere(account, rt, dialogId), delayMs);
    }

    /**
     * v2Queue only. Asks the server about everybody of {@link #peopleToAskAbout}. While somebody is in doubt this is done
     * again and again as long as the chat is open or a message waits; otherwise when it is opened or Telegram is back.
     */
    private static void askWhoIsHere(int account, AccountRuntime rt, long dialogId) {
        if (dialogId >= 0 || rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
        Runnable next = rt.asking.remove(dialogId);
        if (next != null) v2Queue.cancelRunnable(next);
        long wireChatId = Spidergram.wireChatId(rt.ownerUid, dialogId);
        Map<Long, Integer> now = new HashMap<>();
        long serverNow = serverNowSeconds(account);
        long clockDelay = 0L;
        for (long userId : peopleToAskAbout(rt, dialogId)) {
            long since = SpiderAuto.leftAt(rt.ownerUid, dialogId, userId);
            synchronized (rt.engineLock) {
                since = Math.max(since, rt.engine.leftAt(wireChatId, userId));
            }
            if (serverNow <= since) { // an answer of the same second would not tell what came first
                long in = (since - serverNow + 1L) * 1000L;
                clockDelay = clockDelay == 0L ? in : Math.min(clockDelay, in);
            } else {
                now.put(userId, parseIntSafe(rt.store.getMeta(META_LEFT_IN_PREFIX + dialogId + ":" + userId), 0));
            }
        }
        if (now.isEmpty() && clockDelay == 0L) return;
        long retryDelay = now.isEmpty() ? 0L : SpiderRoles.askMembers(account, rt.ownerUid, dialogId, now,
                (userId, what, askedAt) -> v2Queue.postRunnable(() -> onServerSays(account, rt, dialogId, userId, what, askedAt)));
        SpiderKeys.ChatRef open = SpidergramUi.openChatRef();
        boolean waits = open != null && open.ownerUid == rt.ownerUid && open.dialogId == dialogId;
        synchronized (rt.retryLock) {
            waits |= rt.pendingSendRetries.containsKey(dialogId);
        }
        long delay = clockDelay;
        if (waits) {
            long nextWait = retryDelay > 0L ? retryDelay : ASK_WHO_IS_HERE_MS;
            delay = delay == 0L ? nextWait : Math.min(delay, nextWait);
        }
        if (delay == 0L) return;
        final Runnable again = () -> {
            rt.asking.remove(dialogId);
            askWhoIsHere(account, rt, dialogId);
        };
        rt.asking.put(dialogId, again);
        v2Queue.postRunnable(again, delay);
    }

    /** v2Queue only. */
    private static void onServerSays(int account, AccountRuntime rt, long dialogId, long userId, int what, long askedAt) {
        if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
        if (what == SpiderV2Engine.SAYS_NOTHING) {
            List<HeldPacket> held;
            synchronized (rt.engineLock) {
                held = new ArrayList<>(heldLocked(rt, dialogId));
            }
            for (HeldPacket p : held) {
                if (!p.fromRelay && p.senderId == userId && subjectOf(p.wire) == userId) what = SpiderV2Engine.SAYS_NOTHING_BUT_WROTE;
            }
        }
        int todo = SpiderAuto.onServerSays(rt.ownerUid, dialogId, userId, what, askedAt);
        synchronized (rt.engineLock) {
            todo |= onPresenceLocked(rt, dialogId, rt.engine.onServerSays(Spidergram.wireChatId(rt.ownerUid, dialogId), userId, what, askedAt));
        }
        onPresence(account, rt, dialogId, todo);
        if (what >= SpiderV2Engine.SAYS_NOTHING && (todo & NEW_KEY_V2) != 0) {
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onDecisionNeeded(rt.ownerUid, dialogId));
        }
    }

    /** The chat on v2 needs a new key: {@link SpiderAuto} takes care of the older one itself. */
    private static final int NEW_KEY_V2 = 8;

    private static int onPresenceLocked(AccountRuntime rt, long dialogId, int todo) {
        return (todo & SpiderV2Engine.NEW_KEY) != 0 && !rt.engine.canSendV1(Spidergram.wireChatId(rt.ownerUid, dialogId)) ? todo | NEW_KEY_V2 : todo;
    }

    /** What Telegram has said about a person has changed something. */
    private static void onPresence(int account, AccountRuntime rt, long dialogId, int todo) {
        if (todo == 0) return;
        v2Queue.postRunnable(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
            if ((todo & SpiderV2Engine.CLEARED) != 0) {
                replayHeld(account, rt, dialogId);
                SpiderTransfers.retry(account, rt.ownerUid, dialogId);
                SpiderRelay.onDeviceDecided();
            }
            long wireChatId = Spidergram.wireChatId(rt.ownerUid, dialogId);
            boolean v2;
            boolean doubt;
            boolean rotate;
            int sendable = 0;
            synchronized (rt.engineLock) {
                v2 = !rt.engine.canSendV1(wireChatId);
                doubt = !rt.engine.usersInDoubt(wireChatId).isEmpty();
                rotate = v2 && !doubt && ((todo & NEW_KEY_V2) != 0 || rt.engine.needsNewEpoch(wireChatId)) && rt.engine.hasRecipient(wireChatId);
                SpiderV2Engine.EpochState active = v2 && !doubt ? rt.engine.activeSendEpoch(wireChatId) : null;
                if (active != null) sendable = active.epochSeq;
            }
            if (rotate && account >= 0) {
                rotateEpoch(account, rt.ownerUid, dialogId, true, null);
            }
            if (sendable > 0 && (todo & NEW_KEY_V2) == 0) {
                onSendableEpochReady(account, rt, dialogId, sendable);
            } else if (!v2 && SpiderAuto.usersInDoubt(rt.ownerUid, dialogId).isEmpty()) {
                List<MessageObject> toRetry;
                synchronized (rt.retryLock) {
                    toRetry = rt.pendingSendRetries.remove(dialogId);
                }
                SpiderAuto.onAllKnown(account, rt.ownerUid, dialogId, toRetry != null && !toRetry.isEmpty());
                scheduleBlockedMessagesRetryOnUi(account, rt, toRetry);
            }
            if ((todo & SpiderV2Engine.ASK_SERVER) != 0) {
                askWhoIsHere(account, rt, dialogId);
            }
            AndroidUtilities.runOnUIThread(() -> SpiderAuto.onV2StateChanged(rt.ownerUid, dialogId));
        });
    }

    /** Creates a new v2 epoch, persists its outbox atomically, sends packets via Telegram + Relay, and confirms sent. */
    public static boolean rotateEpoch(int account, long ownerUid, long dialogId, boolean bypassRateLimit, List<byte[]> extraRelayKeys) {
        if (ownerUid == 0 || dialogId == 0) return false;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        SpiderV2Engine.RotateResult res;
        int sendableSeq = 0;
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            res = rt.engine.rotateEpoch(wireChatId, bypassRateLimit);
            if (res.ok && res.epochId != null) {
                rt.epochToDialog.put(SpiderControl.toHex(res.epochId), dialogId);
                if (!rt.forgotten && runtimes.get(ownerUid) == rt) {
                    accountsWithV2.put(ownerUid, Boolean.TRUE);
                    anyV2 = true;
                }
                SpiderV2Engine.EpochState active = rt.engine.activeSendEpoch(wireChatId);
                if (active != null) {
                    recordSendableEpochSeqLocked(rt, wireChatId, active.epochSeq);
                    sendableSeq = active.epochSeq;
                }
            }
        }
        if (!res.ok || res.epochId == null) {
            return false;
        }
        if (sendableSeq > 0) {
            onSendableEpochReady(account, rt, dialogId, sendableSeq);
        }
        dispatchEpochPackets(account, rt, dialogId, wireChatId, res.epochId, res.packets, extraRelayKeys);
        return true;
    }

    /**
     * Hands the packets of a new epoch to both ways out. Each way confirms for itself, by its server's answer; the
     * first confirmation of every packet makes the epoch usable, and the other way goes on trying on its own.
     */
    private static void dispatchEpochPackets(final int account, final AccountRuntime rt,
                                             final long dialogId, final long wireChatId,
                                             final byte[] epochId, final List<String> packets,
                                             final List<byte[]> extraRelayKeys) {
        if (packets == null || packets.isEmpty() || epochId == null) {
            return;
        }
        final String epHex = SpiderControl.toHex(epochId);
        synchronized (rt.engineLock) {
            List<UnsentPacket> queue = telegramQueueLocked(rt, dialogId);
            boolean changed = false;
            for (String pkt : packets) {
                if (pkt == null || pkt.isEmpty()) continue;
                boolean there = false;
                for (UnsentPacket u : queue) there |= u.wire.equals(pkt);
                if (!there) {
                    queue.add(new UnsentPacket(epHex, pkt));
                    changed = true;
                }
            }
            if (changed) saveTelegramQueueLocked(rt, dialogId, queue);
        }
        for (final String pkt : packets) {
            if (pkt == null || pkt.isEmpty()) continue;
            // Into the PREVIOUS boxes only: nobody knows the box of the new epoch yet. See onRelayTook.
            SpiderRelay.postV2ControlDurable(rt.ownerUid, dialogId, pkt, extraRelayKeys, epochId);
        }
        sendQueuedToTelegram(account, rt, dialogId, wireChatId);
    }

    private static List<UnsentPacket> telegramQueueLocked(AccountRuntime rt, long dialogId) {
        List<UnsentPacket> list = rt.telegramQueue.get(dialogId);
        if (list != null) return list;
        list = new ArrayList<>();
        String saved = rt.store.getSealedMeta(META_TELEGRAM_QUEUE_PREFIX + dialogId);
        if (saved != null) {
            try {
                JSONArray a = new JSONArray(saved);
                for (int i = 0; i < a.length(); i++) {
                    list.add(new UnsentPacket(a.getJSONObject(i).getString("e"), a.getJSONObject(i).getString("w")));
                }
            } catch (JSONException e) {
                FileLog.e(e);
            }
        }
        rt.telegramQueue.put(dialogId, list);
        return list;
    }

    private static void saveTelegramQueueLocked(AccountRuntime rt, long dialogId, List<UnsentPacket> list) {
        try {
            JSONArray a = new JSONArray();
            for (UnsentPacket u : list) {
                a.put(new JSONObject().put("e", u.epochHex).put("w", u.wire));
            }
            rt.store.putSealedMeta(META_TELEGRAM_QUEUE_PREFIX + dialogId, a.length() == 0 ? null : a.toString());
        } catch (JSONException e) {
            FileLog.e(e);
        }
    }

    /** Sends what Telegram has not confirmed yet, as long as the epoch is the current one. */
    private static void sendQueuedToTelegram(final int account, final AccountRuntime rt, final long dialogId, final long wireChatId) {
        if (account < 0 || rt.forgotten) return;
        List<UnsentPacket> todo;
        synchronized (rt.engineLock) {
            List<UnsentPacket> queue = telegramQueueLocked(rt, dialogId);
            if (queue.isEmpty()) return;
            Map<String, SpiderV2Engine.EpochState> epochs = rt.engine.chat(wireChatId).epochs;
            if (queue.removeIf(u -> !epochs.containsKey(u.epochHex) || epochs.get(u.epochHex).supersededAt > 0L)) {
                saveTelegramQueueLocked(rt, dialogId, queue);
            }
            todo = new ArrayList<>(queue);
        }
        for (UnsentPacket u : todo) {
            final String pkt = u.wire;
            final String pktKey = SpiderRelayCodec.wireId(pkt);
            long nowMs = SystemClock.uptimeMillis();
            Long prevSent = rt.inFlightKeyPackets.get(pktKey);
            if (prevSent != null && nowMs - prevSent < INFLIGHT_KEY_PACKET_TTL_MS) {
                continue;
            }
            TLRPC.InputPeer peer = resolveInputPeerFromMemoryOrStorage(account, dialogId);
            if (peer == null) {
                return;
            }
            rt.inFlightKeyPackets.put(pktKey, nowMs);
            TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
            req.peer = peer;
            req.message = pkt;
            // The same packet has the same number every time: if only the answer was lost, Telegram does not post it twice.
            req.random_id = ByteBuffer.wrap(SpiderControl.sha256(longBytes(dialogId), pkt.getBytes(StandardCharsets.US_ASCII))).getLong();
            req.no_webpage = true;
            req.flags |= 2;
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                rt.inFlightKeyPackets.remove(pktKey);
                boolean there = error == null && response != null || error != null && "RANDOM_ID_DUPLICATE".equals(error.text);
                if (there) {
                    v2Queue.postRunnable(() -> onTelegramTook(rt, dialogId, pkt));
                }
                if (response instanceof TLRPC.Updates) {
                    MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
                }
            });
        }
    }

    private static byte[] longBytes(long v) {
        return ByteBuffer.allocate(8).putLong(v).array();
    }

    private static void onTelegramTook(AccountRuntime rt, long dialogId, String wire) {
        if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
        synchronized (rt.engineLock) {
            List<UnsentPacket> queue = telegramQueueLocked(rt, dialogId);
            if (queue.removeIf(u -> u.wire.equals(wire))) {
                saveTelegramQueueLocked(rt, dialogId, queue);
            }
        }
        onPacketDelivered(rt, dialogId, SpiderRelayCodec.wireId(wire), true);
    }

    /** The mailbox server has answered that it has this packet ({@code wireId} as in {@link SpiderRelayCodec#wireId}). */
    static void onRelayTook(long ownerUid, long dialogId, String wireId) {
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null || wireId == null) return;
        v2Queue.postRunnable(() -> onPacketDelivered(rt, dialogId, wireId, false));
    }

    /** One of the two ways out has confirmed this packet. */
    private static void onPacketDelivered(AccountRuntime rt, long dialogId, String wireId, boolean byTelegram) {
        if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
        long wireChatId = Spidergram.wireChatId(rt.ownerUid, dialogId);
        int sendableSeq = 0;
        synchronized (rt.engineLock) {
            // Only Telegram says whose device this is, so an announcement that is in the mailbox alone does not count.
            if (byTelegram && wireId.equals(rt.announceOnItsWay.get(dialogId))) {
                rt.announceOnItsWay.remove(dialogId);
                Long at = rt.announcedAt.get(dialogId);
                rt.store.putMeta("ann_v2:" + wireChatId, Long.toString(at == null ? 1L : at));
            }
            for (SpiderV2Engine.PendingEpochOutbox ob : rt.engine.pendingEpochPackets(wireChatId)) {
                for (String pkt : ob.packets) {
                    if (!SpiderRelayCodec.wireId(pkt).equals(wireId)) continue;
                    if (rt.engine.confirmEpochPacketSent(wireChatId, ob.epochId, pkt)) {
                        SpiderV2Engine.EpochState active = rt.engine.activeSendEpoch(wireChatId);
                        if (active != null) {
                            recordSendableEpochSeqLocked(rt, wireChatId, active.epochSeq);
                            sendableSeq = active.epochSeq;
                        }
                    }
                }
            }
        }
        if (sendableSeq > 0) {
            onSendableEpochReady(accountForUid(rt.ownerUid), rt, dialogId, sendableSeq);
        }
    }

    /** Confirms a packet that was sent through the regular SendMessagesHelper path. */
    static void onTelegramControlConfirmed(long ownerUid, long dialogId, String rawControlWire) {
        if (ownerUid == 0 || dialogId == 0 || rawControlWire == null || !SpiderV2Codec.isV2Control(rawControlWire)) {
            return;
        }
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null) return;
        v2Queue.postRunnable(() -> onTelegramTook(rt, dialogId, rawControlWire));
    }

    // ---- Device trust mutations (approve / reject / remove / confirmNewDevices / caps) ----------

    /** False if this could not be written down (or the device is gone): then nothing was sent either. */
    static boolean approveDevice(int account, long ownerUid, long dialogId, long userId, long deviceId, byte[] ed25519Pub, boolean broadcast) {
        if (ownerUid == 0 || dialogId == 0) return false;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        String vouchWire = null;
        boolean onV2;
        int sendableSeq = 0;
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            if (!rt.engine.approveDevice(wireChatId, userId, deviceId, ed25519Pub)) {
                return false;
            }
            onV2 = !rt.engine.canSendV1(wireChatId);
            if (onV2) {
                SpiderV2Engine.EpochState active = rt.engine.activeSendEpoch(wireChatId);
                if (active != null) {
                    recordSendableEpochSeqLocked(rt, wireChatId, active.epochSeq);
                    sendableSeq = active.epochSeq;
                }
            }
            if (broadcast && onV2 && ed25519Pub != null) {
                vouchWire = rt.engine.buildVouch(wireChatId, SpiderV2Codec.VERDICT_APPROVE, userId, deviceId, ed25519Pub);
            }
        }
        if (sendableSeq > 0) {
            onSendableEpochReady(account, rt, dialogId, sendableSeq);
        }
        if (vouchWire != null && account >= 0) {
            SpiderRelay.postV2ControlOnce(ownerUid, dialogId, vouchWire, SpiderAuto.sendControlRaw(account, dialogId, vouchWire));
        }
        v2Queue.postRunnable(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
            replayHeld(account, rt, dialogId); // the key that came from this device
            SpiderTransfers.retry(account, ownerUid, dialogId); // and the history it has sent
            SpiderRelay.onDeviceDecided();
            if (onV2 && account >= 0) {
                rotateEpoch(account, ownerUid, dialogId, true, null);
            }
        });
        return true;
    }

    /** False if this could not be written down (or the device is not known): then nothing was sent either. */
    static boolean rejectDevice(int account, long ownerUid, long dialogId, long userId, long deviceId, byte[] ed25519Pub, boolean broadcast) {
        if (ownerUid == 0 || dialogId == 0) return false;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        String vouchWire = null;
        boolean onV2;
        boolean justUpgraded = false;
        List<PendingOutboxDispatch> immediateOutbox = new ArrayList<>();
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            if (!rt.engine.rejectDevice(wireChatId, userId, deviceId)) {
                return false;
            }
            boolean wasV1 = rt.engine.canSendV1(wireChatId);
            if (rt.engine.checkV2Upgrade(wireChatId)) {
                justUpgraded = wasV1;
            }
            onV2 = !rt.engine.canSendV1(wireChatId);
            if (onV2 && account >= 0) {
                maybeEnsureSendableEpochLocked(rt, account, dialogId, wireChatId, true, immediateOutbox);
            }
            if (broadcast && onV2 && ed25519Pub != null) {
                vouchWire = rt.engine.buildVouch(wireChatId, SpiderV2Codec.VERDICT_REJECT, userId, deviceId, ed25519Pub);
            }
        }
        if (vouchWire != null && account >= 0) {
            SpiderRelay.postV2ControlOnce(ownerUid, dialogId, vouchWire, SpiderAuto.sendControlRaw(account, dialogId, vouchWire));
        }
        if (!immediateOutbox.isEmpty()) {
            final List<PendingOutboxDispatch> toDispatch = immediateOutbox;
            v2Queue.postRunnable(() -> {
                for (PendingOutboxDispatch d : toDispatch) {
                    dispatchEpochPackets(account, rt, d.dialogId, d.wireChatId, d.epochId, d.packets, null);
                }
            });
        } else if ((onV2 || justUpgraded) && account >= 0) {
            v2Queue.postRunnable(() -> rotateEpoch(account, ownerUid, dialogId, true, null));
        }
        replayHeldSoon(account, rt, dialogId); // what this device sent does not wait any more
        SpiderRelay.onDeviceDecided();
        return true;
    }

    /** The person has compared the code of this device, or takes that back. */
    static void setVerified(long ownerUid, long dialogId, long userId, long deviceId, byte[] ed25519Pub, boolean verified) {
        AccountRuntime rt = ownerUid == 0 || dialogId == 0 ? null : runtime(ownerUid);
        if (rt == null) return;
        synchronized (rt.engineLock) {
            rt.engine.setVerified(Spidergram.wireChatId(ownerUid, dialogId), userId, deviceId, ed25519Pub, verified);
        }
    }

    /**
     * Telegram says that this person left the group or was taken out.
     *
     * @param v1 what {@link SpiderAuto} has to do because of it
     */
    static void onUserLeft(int account, long ownerUid, long dialogId, long userId, long at, int msgId, int v1) {
        if (ownerUid == 0 || dialogId == 0 || userId <= 0) return;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        int todo;
        synchronized (rt.engineLock) {
            todo = v1 | onPresenceLocked(rt, dialogId, rt.engine.noteLeft(Spidergram.wireChatId(ownerUid, dialogId), userId, at));
            if ((todo & SpiderV2Engine.ASK_SERVER) != 0 && msgId > 0) {
                rt.store.putMeta(META_LEFT_IN_PREFIX + dialogId + ":" + userId, Integer.toString(msgId));
            }
        }
        onPresence(account, rt, dialogId, todo);
    }

    static void onUserJoined(int account, long ownerUid, long dialogId, long userId, long at, int v1) {
        if (ownerUid == 0 || dialogId == 0 || userId <= 0) return;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        int todo;
        boolean announce = false;
        synchronized (rt.engineLock) {
            todo = v1 | onPresenceLocked(rt, dialogId, rt.engine.noteJoined(wireChatId, userId, at));
            if (userId == ownerUid) {
                // For the others this device went with its owner: it introduces itself again.
                String key = "ann_v2:" + wireChatId;
                String told = rt.store.getMeta(key);
                if (told != null && at > parseLongSafe(told, 0L)) {
                    rt.store.putMeta(key, "0");
                    told = null;
                }
                Long sent = rt.announcedAt.get(dialogId);
                announce = told == null && (sent == null || at > sent) && SpiderAuto.isAuto(ownerUid, dialogId);
            }
        }
        if (announce && account >= 0) {
            v2Queue.postRunnable(() -> sendAnnounceV2(account, ownerUid, dialogId, false));
        }
        onPresence(account, rt, dialogId, todo);
    }

    // ---- What the screens and the mailbox ask about devices -------------------------------------

    /** One device of a chat on v2 for the screens. */
    static final class PeerView {
        long userId;
        long deviceId;
        byte[] ed25519;
        boolean trusted;
        boolean rejected;
        boolean verified;
        /** It has sent a chat key that waits for this decision. */
        boolean sentKey;
        /** It has introduced itself a short time ago. */
        boolean recent;
        /** Telegram does not say whether its owner, who had left once, is in the group now. */
        boolean unsaid;

        String key() {
            return userId + ":" + deviceId;
        }
    }

    /** The other devices of this chat, or null if the chat is not on v2 (then {@link SpiderAuto} knows them). */
    static List<PeerView> peers(long ownerUid, long dialogId) {
        if (!isV2Chat(ownerUid, dialogId)) return null;
        List<PeerView> out = new ArrayList<>();
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return out;
        synchronized (rt.engineLock) {
            Set<String> senders = new HashSet<>();
            for (HeldPacket p : heldLocked(rt, dialogId)) {
                byte[] raw = SpiderCodec.unwrapBytes(p.wire);
                if (raw != null && raw.length > 1 && raw[1] == SpiderV2Codec.TYPE_KEYS_V2) {
                    SpiderV2Codec.KeysV2 k = SpiderV2Codec.parseKeysV2(p.wire, 0L, 0L, id -> null);
                    if (k != null) senders.add(k.senderUserId + ":" + k.senderDeviceId);
                }
            }
            for (SpiderV2Engine.PeerDevice p : rt.engine.chat(Spidergram.wireChatId(ownerUid, dialogId)).knownDevices.values()) {
                PeerView v = new PeerView();
                v.userId = p.userId;
                v.deviceId = p.deviceId;
                v.ed25519 = p.ed25519Pub.clone();
                v.trusted = p.trusted && !p.rejected;
                v.rejected = p.rejected;
                v.verified = p.verified;
                v.unsaid = !v.trusted && !v.rejected && rt.engine.isUserUnsaid(Spidergram.wireChatId(ownerUid, dialogId), p.userId);
                v.sentKey = senders.contains(p.key());
                v.recent = rt.recentlyAnnounced.contains(dialogId + "/" + p.key());
                out.add(v);
            }
        }
        return out;
    }

    /** The same for one device; null if it is not known in this chat. */
    static PeerView peer(long ownerUid, long dialogId, long userId, long deviceId) {
        List<PeerView> all = peers(ownerUid, dialogId);
        if (all != null) {
            for (PeerView v : all) {
                if (v.userId == userId && v.deviceId == deviceId) return v;
            }
        }
        return null;
    }

    /** What may be taken from a device in the mailbox of a chat on v2. */
    enum Acceptance {
        /** Trusted. */
        ALL,
        /** Not known or not decided yet: only packets of the key exchange, the rest is read again later. */
        KEY_EXCHANGE,
        /** Rejected, or its owner is out of the group. */
        NOTHING
    }

    static Acceptance acceptance(long ownerUid, long dialogId, long userId, long deviceId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return Acceptance.KEY_EXCHANGE;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            if (rt.engine.isUserOut(wireChatId, userId)) return Acceptance.NOTHING;
            SpiderV2Engine.PeerDevice p = rt.engine.chat(wireChatId).knownDevices.get(userId + ":" + deviceId);
            if (p == null) return Acceptance.KEY_EXCHANGE;
            if (!p.rejected && rt.engine.isUserInDoubt(wireChatId, userId)) return Acceptance.KEY_EXCHANGE;
            return p.rejected ? Acceptance.NOTHING : p.trusted ? Acceptance.ALL : Acceptance.KEY_EXCHANGE;
        }
    }

    /** The signing key of a device of this chat, or null. */
    static byte[] signingKeyOf(long ownerUid, long dialogId, long userId, long deviceId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        synchronized (rt.engineLock) {
            SpiderV2Engine.PeerDevice p = rt.engine.chat(Spidergram.wireChatId(ownerUid, dialogId)).knownDevices.get(userId + ":" + deviceId);
            return p == null ? null : p.ed25519Pub.clone();
        }
    }

    /** A chat on v2 that has nobody to write to: every device waits, is rejected or has left. */
    static boolean hasNobodyToWriteTo(long ownerUid, long dialogId) {
        AccountRuntime rt = ownerUid == 0 || dialogId == 0 ? null : runtime(ownerUid);
        if (rt == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            return !rt.engine.canSendV1(wireChatId) && !rt.engine.hasRecipient(wireChatId);
        }
    }

    static void setConfirmNewDevices(long ownerUid, long dialogId, boolean enabled) {
        if (ownerUid == 0 || dialogId == 0) return;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            rt.engine.setConfirmNewDevices(wireChatId, enabled);
        }
    }

    static void notePeerCapsLevel(long ownerUid, long dialogId, long userId, long deviceId, int capsLevel, byte[] ed25519Pub, boolean trusted) {
        if (ownerUid == 0 || dialogId == 0) return;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            rt.engine.notePeerCapsLevel(wireChatId, userId, deviceId, capsLevel, ed25519Pub, trusted);
        }
    }

    /**
     * Basic group -> supergroup on v2: devices, decisions and who has left go along once, the keys do not. True if the
     * new chat is on v2 because of that, now or since an earlier call.
     */
    static boolean migrateGroupToSupergroup(long ownerUid, long fromDialogId, long toDialogId) {
        if (ownerUid == 0 || fromDialogId >= 0 || toDialogId >= 0 || fromDialogId == toDialogId) return false;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        long fromWire = Spidergram.wireChatId(ownerUid, fromDialogId);
        long toWire = Spidergram.wireChatId(ownerUid, toDialogId);
        synchronized (SpiderAuto.lock) { // it is asked who has left, and its lock comes first
            synchronized (rt.engineLock) {
                if (rt.engine.migratedTo(fromWire) == toWire) return true;
                notePresenceLocked(rt, fromDialogId, fromWire);
                if (!rt.engine.migrateChat(fromWire, toWire)) return false;
                rt.store.rememberDialogMapping(toWire, toDialogId);
                return true;
            }
        }
    }

    /** The new supergroup gets one epoch, from one of the devices, unless it has a usable one already. */
    static void startMigratedChat(int account, long ownerUid, long dialogId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null || account < 0) return;
        v2Queue.postRunnable(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
            long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
            List<PendingOutboxDispatch> outbox = new ArrayList<>();
            synchronized (rt.engineLock) {
                maybeEnsureSendableEpochLocked(rt, account, dialogId, wireChatId, false, outbox);
            }
            for (PendingOutboxDispatch d : outbox) {
                dispatchEpochPackets(account, rt, d.dialogId, d.wireChatId, d.epochId, d.packets, null);
            }
            AndroidUtilities.runOnUIThread(() -> SpiderAuto.onV2StateChanged(ownerUid, dialogId));
        });
    }

    // ---- Sending v2 messages (with retry/restart idempotent wire cache, Item 4) -----------------

    /** Looks up a previously sealed outgoing wire for retry/restart without advancing sendChain. */
    static String lookupCachedSentWire(long ownerUid, String cacheKey) {
        if (ownerUid == 0 || cacheKey == null) return null;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        String mem = rt.sentWireLru.get(cacheKey);
        if (mem != null) return mem;
        String disk = rt.store.getSentCache(cacheKey);
        if (disk != null) {
            rt.sentWireLru.put(cacheKey, disk);
        }
        return disk;
    }

    static void clearSentCache(long ownerUid, String cacheKey) {
        if (ownerUid == 0 || cacheKey == null) return;
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null) return;
        rt.sentWireLru.remove(cacheKey);
        v2Queue.postRunnable(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
            rt.store.removeSentCache(cacheKey);
        });
    }

    /**
     * Encrypts an outgoing message in v2, committing sendChain + CONSUMED + archive + v2_sent_cache
     * in ONE FULL SQLite transaction. If {@code cacheKey} already produced a wire earlier (retry or
     * process restart), returns the exact same wire without touching sendChain.
     */
    static SpiderV2Engine.SendResult sendMessage(int account, long ownerUid, long sourceDialogId, byte context,
                                                 byte[] body, boolean isMedia, boolean viewOnce,
                                                 String cacheKey, SpiderV2Store.ArchiveContext arcCtx) {
        if (ownerUid == 0 || sourceDialogId == 0 || body == null) return null;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        if (cacheKey != null) {
            String cached = lookupCachedSentWire(ownerUid, cacheKey);
            if (cached != null) {
                return new SpiderV2Engine.SendResult(true, null, cached, SpiderRelayCodec.wireIdBytes(cached),
                        null, -1, -1, null, true, false, Collections.emptyList());
            }
        }
        long wireChatId = Spidergram.wireChatId(ownerUid, sourceDialogId);
        SpiderV2Engine.SendResult res;
        PendingOutboxDispatch bgRotation = null;
        long now = serverNowSeconds(account);
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, sourceDialogId);
            // Never encrypt a data message in a freshly rotated epoch before ALL its KEYS_V2 packets are confirmed.
            // If the current confirmed epoch reached its rotation threshold, kick off background rotation and seal
            // this message in the current confirmed epoch until the new epoch's key packets are confirmed.
            SpiderV2Engine.EpochState cur = rt.engine.activeSendEpoch(wireChatId);
            if (cur != null
                    && (cur.sendChain.nextIndex >= SpiderV2Engine.EPOCH_ROTATE_MESSAGES
                        || now - cur.createdAt >= SpiderV2Engine.EPOCH_ROTATE_SECONDS)
                    && rt.engine.pendingEpochPackets(wireChatId).isEmpty()) {
                SpiderV2Engine.RotateResult bg = rt.engine.rotateEpoch(wireChatId, true);
                if (bg.ok && bg.epochId != null && bg.packets != null && !bg.packets.isEmpty()) {
                    rt.epochToDialog.put(SpiderControl.toHex(bg.epochId), sourceDialogId);
                    bgRotation = new PendingOutboxDispatch(sourceDialogId, wireChatId, bg.epochId, bg.packets);
                }
            }
            if (arcCtx != null) {
                arcCtx.sentCacheKey = cacheKey;
                rt.store.setSingleArchiveContext(arcCtx);
            }
            try {
                res = rt.engine.sendMessage(wireChatId, context, body, isMedia, viewOnce, false);
            } finally {
                rt.store.setSingleArchiveContext(null);
            }
            if (res.ok && res.epochId != null) {
                rt.epochToDialog.put(SpiderControl.toHex(res.epochId), sourceDialogId);
            }
        }
        if (bgRotation != null) {
            final PendingOutboxDispatch bg = bgRotation;
            v2Queue.postRunnable(() -> dispatchEpochPackets(account, rt, bg.dialogId, bg.wireChatId, bg.epochId, bg.packets, null));
        }
        if (res.ok && res.wire != null) {
            if (cacheKey != null) {
                rt.sentWireLru.put(cacheKey, res.wire);
                // Also persist sent cache if sendMessage didn't run PUT_ARCHIVE (e.g. viewOnce)
                String epHex = res.epochId == null ? null : SpiderControl.toHex(res.epochId);
                rt.store.putSentCache(cacheKey, arcCtx != null && arcCtx.dialogId != 0 ? arcCtx.dialogId : sourceDialogId, res.wire, epHex);
            }
        }
        return res;
    }

    // ---- Receiving v2 messages (single & batch) & unknown-epoch resolution (Items 3 & 8) --------

    static SpiderV2Engine.RecvResult receiveSingle(long ownerUid, long dialogId, byte context, String wire,
                                                   long transportSenderUid, boolean viewOnce, long messageDate,
                                                   SpiderV2Store.ArchiveContext arcCtx) {
        if (ownerUid == 0 || dialogId == 0 || wire == null) return null;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        SpiderV2Engine.RecvResult r;
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            if (arcCtx != null) {
                rt.store.setSingleArchiveContext(arcCtx);
            }
            try {
                r = rt.engine.receiveMessage(wireChatId, context, wire, transportSenderUid, viewOnce, messageDate);
            } finally {
                rt.store.setSingleArchiveContext(null);
            }
        }
        if (r != null && viewOnce && r.status == SpiderV2Engine.RecvStatus.OK && arcCtx != null && arcCtx.msgId != 0) {
            rememberViewOnceWire(rt, dialogId, arcCtx.msgId, SpiderRelayCodec.wireIdBytes(wire));
        }
        return r;
    }

    static List<SpiderV2Engine.RecvResult> receiveBatch(long ownerUid, long dialogId,
                                                        List<SpiderV2Engine.BatchRecvItem> items,
                                                        Map<String, SpiderV2Store.ArchiveContext> ctxByWireHex) {
        if (ownerUid == 0 || dialogId == 0 || items == null || items.isEmpty()) {
            return Collections.emptyList();
        }
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return Collections.emptyList();
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        List<SpiderV2Engine.RecvResult> results;
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            if (ctxByWireHex != null) {
                for (Map.Entry<String, SpiderV2Store.ArchiveContext> e : ctxByWireHex.entrySet()) {
                    rt.store.putBatchArchiveContext(e.getKey(), e.getValue());
                }
            }
            try {
                results = rt.engine.receiveMessageBatch(wireChatId, items);
            } finally {
                rt.store.clearBatchArchiveContexts();
            }
        }
        if (ctxByWireHex != null) {
            for (int i = 0; i < items.size() && i < results.size(); i++) {
                SpiderV2Engine.BatchRecvItem it = items.get(i);
                SpiderV2Engine.RecvResult r = results.get(i);
                if (it.viewOnce && r.status == SpiderV2Engine.RecvStatus.OK) {
                    byte[] wid = SpiderRelayCodec.wireIdBytes(it.wire);
                    SpiderV2Store.ArchiveContext c = ctxByWireHex.get(SpiderControl.toHex(wid));
                    if (c != null && c.msgId != 0) {
                        rememberViewOnceWire(rt, dialogId, c.msgId, wid);
                    }
                }
            }
        }
        return results;
    }

    /**
     * Item 3: Unknown epoch encountered.
     * Step 1: persist pending wire so no raw ciphertext is ever shown.
     * Step 2: search KEYS_V2 in local Telegram DB & Yandex relay first, then Telegram recent history.
     * Step 3: ONLY if still missing after searching both channels, send ANNOUNCE_V2(FLAG_NEED_EPOCH=1) (rate-limited 1/hour).
     */
    static void onUnknownEpoch(final int account, final long ownerUid, final long dialogId, final String wire,
                               final int msgId, final long senderId, final int msgDate, final boolean viewOnce) {
        if (ownerUid == 0 || dialogId == 0 || wire == null) return;
        SpiderV2Codec.ParsedMessageV2 parsed = SpiderV2Codec.parseMessageV2(wire);
        if (parsed == null || parsed.epochId == null) return;
        final String epHex = SpiderControl.toHex(parsed.epochId);
        final String wireHex = SpiderRelayCodec.wireId(wire);
        final AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        long nowSec = serverNowSeconds(account);
        rt.store.putPendingWire(dialogId, msgId, wireHex, epHex, senderId, msgDate, viewOnce, nowSec, wire);
        if (hasEpochInstalled(rt, Spidergram.wireChatId(ownerUid, dialogId), epHex)) {
            // The key came while this was being written down, and what it opened did not include this one.
            v2Queue.postRunnable(() -> onEpochInstalled(account, ownerUid, dialogId, parsed.epochId));
            return;
        }

        String searchKey = dialogId + ":" + epHex;
        long nowMs = SystemClock.uptimeMillis();
        Long prev = rt.unknownSearchAtMs.get(searchKey);
        if (prev != null && nowMs - prev < UNKNOWN_SEARCH_COOLDOWN_MS) {
            return;
        }
        rt.unknownSearchAtMs.put(searchKey, nowMs);

        v2Queue.postRunnable(() -> searchEpochKeyBeforeAsking(account, rt, dialogId, epHex, msgDate));
    }

    private static void searchEpochKeyBeforeAsking(final int account, final AccountRuntime rt,
                                                   final long dialogId, final String epHex, final int msgDate) {
        final long wireChatId = Spidergram.wireChatId(rt.ownerUid, dialogId);
        // 1. Poll Yandex relay mailboxes off v2Queue so slow/offline relay HTTP never stalls v2Queue.
        Utilities.globalQueue.postRunnable(() -> {
            if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
            SpiderRelay.pollDialogForKeys(rt.ownerUid, dialogId);
            v2Queue.postRunnable(() -> {
                if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) return;
                if (hasEpochInstalled(rt, wireChatId, epHex)) {
                    return;
                }
                // 2. Search Telegram history anchored near msgDate and paginate backwards until found or window reached
                if (account >= 0) {
                    TLRPC.InputPeer peer = resolveInputPeerFromMemoryOrStorage(account, dialogId);
                    if (peer != null) {
                        searchEpochHistoryPage(account, rt, dialogId, wireChatId, peer, epHex, msgDate, 0, 0);
                        return;
                    }
                }
                maybeAskNeedEpochAfterSearch(account, rt, dialogId, wireChatId, epHex, msgDate);
            });
        });
    }

    private static void searchEpochHistoryPage(final int account, final AccountRuntime rt,
                                               final long dialogId, final long wireChatId,
                                               final TLRPC.InputPeer peer, final String epHex,
                                               final int msgDate, final int offsetId, final int page) {
        if (hasEpochInstalled(rt, wireChatId, epHex)) {
            return;
        }
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = peer;
        req.limit = CATCHUP_PAGE_SIZE;
        if (page == 0 && msgDate > 0) {
            req.offset_date = msgDate + 300;
            req.add_offset = -10;
        } else {
            req.offset_id = offsetId;
        }
        askTelegram(account, req, (response, error) -> {
            if (hasEpochInstalled(rt, wireChatId, epHex)) {
                return;
            }
            if (error != null) {
                maybeAskNeedEpochAfterSearch(account, rt, dialogId, wireChatId, epHex, msgDate);
                return;
            }
            ArrayList<TLRPC.Message> msgs = response instanceof TLRPC.messages_Messages
                    ? ((TLRPC.messages_Messages) response).messages : null;
            processUnprocessedMessagesIfAny(account, msgs);
            if (hasEpochInstalled(rt, wireChatId, epHex)) {
                return;
            }
            if (msgs == null || msgs.isEmpty() || page + 1 >= SEARCH_EPOCH_MAX_PAGES) {
                maybeAskNeedEpochAfterSearch(account, rt, dialogId, wireChatId, epHex, msgDate);
                return;
            }
            int minId = Integer.MAX_VALUE;
            long minDate = Long.MAX_VALUE;
            for (TLRPC.Message m : msgs) {
                if (m.id > 0 && m.id < minId) minId = m.id;
                if (m.date > 0 && m.date < minDate) minDate = m.date;
            }
            boolean noProgress = minId == Integer.MAX_VALUE || (offsetId > 0 && minId >= offsetId);
            boolean reachedWindow = msgDate > 0 && minDate != Long.MAX_VALUE
                    && minDate <= (long) msgDate - SEARCH_EPOCH_WINDOW_BACK_SEC;
            if (noProgress || reachedWindow) {
                maybeAskNeedEpochAfterSearch(account, rt, dialogId, wireChatId, epHex, msgDate);
                return;
            }
            final int nextOffsetId = minId;
            v2Queue.postRunnable(() -> searchEpochHistoryPage(account, rt, dialogId, wireChatId, peer, epHex, msgDate, nextOffsetId, page + 1), 40);
        });
    }

    private static void maybeAskNeedEpochAfterSearch(int account, AccountRuntime rt, long dialogId,
                                                     long wireChatId, String epHex, int msgDate) {
        if (hasEpochInstalled(rt, wireChatId, epHex)) {
            return;
        }
        long now = serverNowSeconds(account);
        if (msgDate > 0 && now - msgDate > 30L * 86400L) {
            return; // ancient history: never spam NEED_EPOCH
        }
        Long lastAsk = rt.lastNeedEpochAtSec.get(dialogId);
        if (lastAsk != null && now - lastAsk < NEED_EPOCH_COOLDOWN_SEC) {
            return;
        }
        rt.lastNeedEpochAtSec.put(dialogId, now);
        sendAnnounceV2(account, rt.ownerUid, dialogId, true);
    }

    private static boolean hasEpochInstalled(AccountRuntime rt, long wireChatId, String epHex) {
        synchronized (rt.engineLock) {
            return rt.engine.chat(wireChatId).epochs.containsKey(epHex);
        }
    }

    /**
     * Item 3: When KEYS_V2 arrives and installs {@code epochId}, decrypt all pending wires waiting on
     * this epoch in a batch, update MessagesStorage, redraw the open chat, and refresh notifications!
     */
    private static void onEpochInstalled(final int account, final long ownerUid, final long dialogId, final byte[] epochId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null || epochId == null) return;
        String epHex = SpiderControl.toHex(epochId);
        List<SpiderV2Store.PendingWire> pending = rt.store.takePendingWiresForEpoch(dialogId, epHex);
        if (pending.isEmpty()) {
            return;
        }
        List<SpiderV2Engine.BatchRecvItem> batch = new ArrayList<>(pending.size());
        Map<String, SpiderV2Store.ArchiveContext> ctxMap = new HashMap<>(pending.size() * 2);
        int chState = account >= 0 ? SpiderArchive.channelStateOf(account, dialogId, null) : (dialogId > 0 ? 0 : -1);
        for (SpiderV2Store.PendingWire pw : pending) {
            batch.add(new SpiderV2Engine.BatchRecvItem(
                    SpiderCodec.CONTEXT_MESSAGE, pw.wire, pw.senderId, pw.viewOnce, pw.date));
            SpiderV2Store.ArchiveContext ctx = new SpiderV2Store.ArchiveContext();
            ctx.dialogId = dialogId;
            ctx.msgId = pw.msgId;
            ctx.date = pw.date;
            ctx.out = pw.senderId == ownerUid;
            ctx.channelState = chState;
            ctxMap.put(pw.wireHex, ctx);
        }
        List<SpiderV2Engine.RecvResult> results = receiveBatch(ownerUid, dialogId, batch, ctxMap);
        for (int i = 0; i < pending.size() && i < results.size(); i++) {
            if (results.get(i).status == SpiderV2Engine.RecvStatus.UNKNOWN_EPOCH) { // not yet, so it goes on waiting
                SpiderV2Store.PendingWire pw = pending.get(i);
                rt.store.putPendingWire(dialogId, pw.msgId, pw.wireHex, epHex, pw.senderId, pw.date, pw.viewOnce, pw.createdAt, pw.wire);
            }
        }
        if (account < 0) return;

        final ArrayList<TLRPC.Message> updatedMsgs = new ArrayList<>();
        final ArrayList<MessageObject> updatedObjs = new ArrayList<>();
        final ArrayList<TLRPC.Message> toNotify = new ArrayList<>();
        for (int i = 0; i < pending.size() && i < results.size(); i++) {
            SpiderV2Store.PendingWire pw = pending.get(i);
            SpiderV2Engine.RecvResult res = results.get(i);
            if (res.status != SpiderV2Engine.RecvStatus.OK && res.status != SpiderV2Engine.RecvStatus.FROM_ARCHIVE) {
                continue;
            }
            TLRPC.Message m = pw.msgId > 0 ? MessagesStorage.getInstance(account).getMessage(dialogId, pw.msgId) : null;
            if (m == null) {
                SpiderArchiveCodec.Record rec = SpiderArchive.get(ownerUid, SpiderArchiveCodec.fromHex(pw.wireHex));
                if (rec != null) {
                    m = Spidergram.buildMessageFromArchiveRecord(account, ownerUid, rec);
                }
            } else {
                Spidergram.applyV2ResultToMessage(ownerUid, dialogId, m, res);
            }
            if (m != null) {
                if (pw.msgId != 0) m.id = pw.msgId;
                m.dialog_id = dialogId;
                SpiderMarks.mark(ownerUid, dialogId, m.id);
                updatedMsgs.add(m);
                updatedObjs.add(new MessageObject(account, m, true, true));
                if (!m.out && m.unread) {
                    toNotify.add(m);
                }
            }
        }
        if (!updatedMsgs.isEmpty()) {
            MessagesStorage.getInstance(account).putMessages(updatedMsgs, false, true, false, 0, false, 0, 0);
            AndroidUtilities.runOnUIThread(() -> {
                NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.replaceMessagesObjects, dialogId, updatedObjs, false);
                NotificationCenter.getInstance(account).postNotificationName(
                        NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT | MessagesController.UPDATE_MASK_MESSAGE_TEXT);
                for (TLRPC.Message nm : toNotify) {
                    SpiderPush.ring(account, nm);
                }
            });
        }
    }

    // ---- View-once consumption (Section 4.3 / 5.2) ----------------------------------------------

    private static void rememberViewOnceWire(AccountRuntime rt, long dialogId, int msgId, byte[] wireId) {
        if (rt == null || dialogId == 0 || msgId == 0 || wireId == null) return;
        rt.viewOnceWireByMsg.put(dialogId + ":" + msgId, wireId.clone());
    }

    /** Called by MessagesController.markMessageContentAsRead when a view-once media is opened by the user. */
    public static void consumeViewOnce(int account, long dialogId, int msgId) {
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || dialogId == 0 || msgId == 0) return;
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null) return;
        byte[] wireId = rt.viewOnceWireByMsg.remove(dialogId + ":" + msgId);
        if (wireId == null) {
            String hex = SpiderRelay.wireOf(ownerUid, dialogId, msgId);
            if (hex != null) wireId = SpiderArchiveCodec.fromHex(hex);
        }
        if (wireId == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            rt.engine.consumeViewOnce(wireChatId, wireId);
        }
    }

    // ---- Drafts, voice calls, forwarded messages, and imported v2Auth (Section 7) ---------------

    static String sealDraft(long ownerUid, long dialogId, byte[] body) {
        if (ownerUid == 0 || dialogId == 0 || body == null) return null;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            return rt.engine.sealDraft(wireChatId, body);
        }
    }

    static byte[] openDraft(long ownerUid, String wire) {
        if (wire == null) return null;
        byte[] epId = SpiderV2Codec.peekServiceEpochId(wire);
        if (epId == null) return null;
        String epHex = SpiderControl.toHex(epId);
        if (ownerUid != 0) {
            return openDraftForAccount(ownerUid, epHex, wire);
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            long uid = SpiderKeys.uidOf(a);
            if (uid == 0) continue;
            byte[] res = openDraftForAccount(uid, epHex, wire);
            if (res != null) return res;
        }
        return null;
    }

    private static byte[] openDraftForAccount(long ownerUid, String epHex, String wire) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        Long dialogId = rt.epochToDialog.get(epHex);
        synchronized (rt.engineLock) {
            if (dialogId != null) {
                return rt.engine.openDraft(Spidergram.wireChatId(ownerUid, dialogId), wire);
            }
            for (Long wireChatId : rt.store.listChatIds()) {
                if (rt.engine.chat(wireChatId).epochs.containsKey(epHex)) {
                    long d = rt.store.resolveDialogIdForWireChat(wireChatId);
                    if (d != 0) rt.epochToDialog.put(epHex, d);
                    return rt.engine.openDraft(wireChatId, wire);
                }
            }
        }
        return null;
    }

    static String sealCallMessage(long ownerUid, long dialogId, long scopeId, long senderId, byte[] body) {
        if (ownerUid == 0 || dialogId == 0 || body == null) return null;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            return rt.engine.sealCallMessage(wireChatId, scopeId, senderId, body);
        }
    }

    static byte[] openCallMessage(long ownerUid, long dialogIdHint, long scopeId, long senderId, String wire) {
        if (ownerUid == 0 || wire == null) return null;
        byte[] epId = SpiderV2Codec.peekServiceEpochId(wire);
        if (epId == null) return null;
        String epHex = SpiderControl.toHex(epId);
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        Long dialogId = dialogIdHint != 0 ? dialogIdHint : rt.epochToDialog.get(epHex);
        synchronized (rt.engineLock) {
            if (dialogId != null && dialogId != 0) {
                byte[] res = rt.engine.openCallMessage(Spidergram.wireChatId(ownerUid, dialogId), scopeId, senderId, wire);
                if (res != null) return res;
            }
            for (Long wireChatId : rt.store.listChatIds()) {
                if (rt.engine.chat(wireChatId).epochs.containsKey(epHex)) {
                    return rt.engine.openCallMessage(wireChatId, scopeId, senderId, wire);
                }
            }
        }
        return null;
    }

    /** The chat whose key a v2 ciphertext was sealed with, 0 if that is not known here. */
    static long dialogOfWire(long ownerUid, String wire) {
        SpiderV2Codec.ParsedMessageV2 parsed = wire == null ? null : SpiderV2Codec.parseMessageV2(wire);
        AccountRuntime rt = parsed == null ? null : runtime(ownerUid);
        Long d = rt == null ? null : rt.epochToDialog.get(SpiderControl.toHex(parsed.epochId));
        return d == null ? 0L : d;
    }

    /** Opens a v2 CONTEXT_FORWARD message by locating the original chat via epochId. */
    static ForwardedOpenResult openForwardedV2(long ownerUid, String wire, long targetDialogId, long transportSenderUid,
                                               int msgId, int msgDate, boolean viewOnce, int channelState) {
        if (ownerUid == 0 || wire == null) return null;
        SpiderV2Codec.ParsedMessageV2 parsed = SpiderV2Codec.parseMessageV2(wire);
        if (parsed == null || parsed.epochId == null) return null;
        String epHex = SpiderControl.toHex(parsed.epochId);
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        long sourceDialogId = 0L;
        Long cachedDialog = rt.epochToDialog.get(epHex);
        if (cachedDialog != null) {
            sourceDialogId = cachedDialog;
        } else {
            synchronized (rt.engineLock) {
                for (Long wireChatId : rt.store.listChatIds()) {
                    if (rt.engine.chat(wireChatId).epochs.containsKey(epHex)) {
                        sourceDialogId = rt.store.resolveDialogIdForWireChat(wireChatId);
                        if (sourceDialogId != 0) rt.epochToDialog.put(epHex, sourceDialogId);
                        break;
                    }
                }
            }
        }
        if (sourceDialogId == 0L) return null;
        SpiderV2Store.ArchiveContext ctx = new SpiderV2Store.ArchiveContext();
        ctx.dialogId = targetDialogId;
        ctx.msgId = msgId;
        ctx.date = msgDate;
        ctx.forwarded = true;
        ctx.channelState = channelState;
        SpiderV2Engine.RecvResult r = receiveSingle(ownerUid, sourceDialogId, SpiderCodec.CONTEXT_FORWARD,
                wire, transportSenderUid, viewOnce, msgDate, ctx);
        if (r == null || (r.status != SpiderV2Engine.RecvStatus.OK && r.status != SpiderV2Engine.RecvStatus.FROM_ARCHIVE)) {
            return null;
        }
        return new ForwardedOpenResult(sourceDialogId, r);
    }

    static final class ForwardedOpenResult {
        final long sourceDialogId;
        final SpiderV2Engine.RecvResult result;

        ForwardedOpenResult(long sourceDialogId, SpiderV2Engine.RecvResult result) {
            this.sourceDialogId = sourceDialogId;
            this.result = result;
        }
    }

    /** Verifies imported archive record's Ed25519 signature against pinned peer keys (admin 30d & A2 transfer). */
    static SpiderV2Codec.V2AuthVerifyResult verifyImportedAuth(long ownerUid, long dialogId, long senderUserId,
                                                               byte[] body, boolean isMedia, byte[] v2Auth) {
        if (ownerUid == 0 || dialogId == 0 || v2Auth == null || v2Auth.length == 0) {
            return SpiderV2Codec.V2AuthVerifyResult.invalid();
        }
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return SpiderV2Codec.V2AuthVerifyResult.invalid();
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            return rt.engine.verifyImportedAuth(wireChatId, senderUserId, body, isMedia, v2Auth);
        }
    }

    /** Finds a known peer's latest encryption public keys (preferring v2 pre-key if available) for history transfer. */
    static SpiderControl.Bundle encryptionTargetForDevice(long ownerUid, long dialogId, long userId, long deviceId) {
        if (ownerUid == 0 || dialogId == 0) return null;
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.PeerDevice p = rt.engine.chat(wireChatId).knownDevices.get(userId + ":" + deviceId);
            if (p != null && p.x25519Pub != null && p.mlkemPub != null) {
                return new SpiderControl.Bundle(p.userId, p.deviceId, p.ed25519Pub.clone(), p.x25519Pub.clone(), p.mlkemPub.clone());
            }
        }
        return null;
    }

    /** Unwraps a history transfer packet trying current/past v2 pre-keys first, then falling back to v1 identity. */
    static SpiderHistoryTransfer.OpenedTransfer openHistoryTransfer(long ownerUid, byte[] packet, SpiderControl.Bundle senderBundle,
                                                                    SpiderControl.Identity legacyIdentity) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt != null) {
            synchronized (rt.engineLock) {
                SpiderV2Engine.DeviceState d = rt.engine.deviceState();
                List<Integer> ids = new ArrayList<>(d.preKeys.keySet());
                ids.sort(Collections.reverseOrder());
                for (int pkId : ids) {
                    SpiderV2Engine.PreKeyMeta meta = d.preKeys.get(pkId);
                    byte[] blob = rt.store.loadPreKey(pkId);
                    if (meta == null || blob == null) continue;
                    SpiderV2Codec.PreKeySecret sec = SpiderV2Engine.decodePreKeySecret(blob, pkId, meta.x25519Pub, meta.mlkemPub);
                    if (sec == null) continue;
                    try {
                        SpiderControl.Identity id = new SpiderControl.Identity(
                                new SpiderControl.Bundle(d.ownerUid, d.deviceId, d.ed25519Pub, sec.x25519Pub, sec.mlkemPub),
                                d.ed25519Priv, sec.x25519Priv, sec.mlkemPriv);
                        SpiderHistoryTransfer.OpenedTransfer opened = SpiderHistoryTransfer.open(packet, id, senderBundle);
                        if (opened != null) return opened;
                    } finally {
                        Arrays.fill(sec.x25519Priv, (byte) 0);
                        Arrays.fill(sec.mlkemPriv, (byte) 0);
                    }
                }
            }
        }
        return legacyIdentity == null ? null : SpiderHistoryTransfer.open(packet, legacyIdentity, senderBundle);
    }

    // ---- UI status for "Защита чата" (Step 3) ---------------------------------------------------

    public static UpgradeStatus upgradeStatus(int account, long dialogId) {
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || dialogId == 0) {
            return new UpgradeStatus(false, 0L, 0, 0L, Collections.emptyList(), false);
        }
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) {
            return new UpgradeStatus(false, 0L, 0, 0L, Collections.emptyList(), false);
        }
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        long now = serverNowSeconds(account);
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            boolean onV2 = cs.protocolVersion >= 2;
            long epCreated = 0L;
            if (onV2) {
                SpiderV2Engine.EpochState ep = rt.engine.activeSendEpoch(wireChatId);
                if (ep != null) epCreated = ep.createdAt;
                return new UpgradeStatus(true, cs.v2ReadySince, 0, epCreated, Collections.emptyList(), rt.hasCodeNotice);
            }
            List<WaitingPeer> waiting = new ArrayList<>();
            for (SpiderV2Engine.PeerDevice p : cs.knownDevices.values()) {
                if (!p.trusted || p.rejected) continue;
                boolean hasPk = p.highestPreKeyId > 0 && p.x25519Pub != null && p.mlkemPub != null;
                if (p.capsLevel < SpiderV2Codec.CAPS_LEVEL_V2 || !hasPk) {
                    long ageSec = p.firstSeenAt > 0 ? Math.max(0L, now - p.firstSeenAt) : 0L;
                    boolean silent = ageSec >= SpiderV2Engine.SILENT_DEVICE_PATIENCE_SECONDS;
                    long days = ageSec / 86400L;
                    waiting.add(new WaitingPeer(
                            p.key(), p.userId, p.deviceId, safetyCode16(p.ed25519Pub),
                            p.capsLevel >= SpiderV2Codec.CAPS_LEVEL_V2 && !hasPk, silent, days));
                }
            }
            int daysLeft = 0;
            if (waiting.isEmpty() && cs.v2ReadySince > 0L) {
                long rem = Math.max(0L, (cs.v2ReadySince + SpiderV2Engine.V2_UPGRADE_GRACE_SECONDS) - now);
                daysLeft = (int) ((rem + 86399L) / 86400L);
            }
            return new UpgradeStatus(false, cs.v2ReadySince, daysLeft, 0L, waiting, rt.hasCodeNotice);
        }
    }

    // ---- App lifecycle & account logout (Items 8 & 10) ------------------------------------------

    /** Called when app goes to background so erased keys leave -wal immediately. */
    public static void onAppPaused() {
        v2Queue.postRunnable(() -> {
            for (AccountRuntime rt : runtimes.values()) {
                if (rt.forgotten || runtimes.get(rt.ownerUid) != rt) continue;
                try {
                    rt.store.checkpointNow();
                } catch (Throwable ignore) {
                }
            }
        });
    }

    /** Wipes ALL in-memory v2 state for one logged-out account (disk & Keystore wiped by SpiderArchive.forgetAccount). */
    public static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) return;
        accountsWithV2.remove(ownerUid);
        anyV2 = !accountsWithV2.isEmpty();
        AccountRuntime rt = runtimes.remove(ownerUid);
        if (rt == null) return;
        rt.forgotten = true;
        synchronized (rt.engineLock) {
            rt.epochToDialog.clear();
            rt.unknownSearchAtMs.clear();
            rt.lastNeedEpochAtSec.clear();
            rt.viewOnceWireByMsg.clear();
            rt.sentWireLru.clear();
            rt.inFlightKeyPackets.clear();
            rt.held.clear();
            rt.telegramQueue.clear();
            rt.scheduledEpochRefresh.clear();
            rt.lastAutoEpochRefreshFailMs.clear();
            rt.catchupTopSweptGen.clear();
            rt.retryAttemptsByMsgId.clear();
            synchronized (rt.retryLock) {
                rt.pendingSendRetries.clear();
            }
            rt.syncGeneration++;
            rt.syncEpochStartedAtSec = 0L;
            rt.telegramSynced = false;
            rt.telegramSyncedGen = 0L;
            rt.telegramSyncedAtSec = 0L;
            rt.telegramSyncedElapsedSec = 0L;
            rt.telegramCatchupRunning = false;
            rt.relaySynced = false;
            rt.relaySyncedGen = 0L;
            rt.relaySyncedAtSec = 0L;
            rt.relaySyncedElapsedSec = 0L;
        }
        // Drain any already-running v2Queue work before SpiderArchive deletes the SQLite DB file.
        if (Thread.currentThread() != v2Queue) {
            final java.util.concurrent.CountDownLatch drain = new java.util.concurrent.CountDownLatch(1);
            v2Queue.postRunnable(drain::countDown);
            try {
                drain.await(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Removes all live v2 epochs for one chat when the user explicitly deletes chat keys. */
    public static void forgetChatKeys(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) return;
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            for (String epHex : new ArrayList<>(cs.epochs.keySet())) {
                rt.epochToDialog.remove(epHex);
                rt.store.commitBatch("delete_chat_keys", SpiderV2Engine.Durability.FULL,
                        Collections.singletonList(SpiderV2Engine.WriteOp.deleteAllEpochKeys(wireChatId, SpiderArchiveCodec.fromHex(epHex))));
            }
            cs.epochs.clear();
            cs.legacyV1Keys.clear();
            rt.store.deleteMeta(META_CATCHUP_CURSOR_PREFIX + dialogId);
            rt.store.deleteMeta(META_SENDABLE_SEQ_PREFIX + wireChatId);
            rt.store.commitBatch("delete_chat_keys_meta", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.saveChatMeta(wireChatId, SpiderV2Engine.encodeChatState(cs))));
        }
    }

    private static int accountForUid(long ownerUid) {
        if (ownerUid == 0) return -1;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (SpiderKeys.uidOf(a) == ownerUid) return a;
        }
        return -1;
    }

    // ---- Test branch only (spider-e2e) helpers --------------------------------------------------

    static String buildAnnounceWireForTest(long ownerUid, long dialogId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            return rt.engine.buildAnnounce(wireChatId, false);
        }
    }

    static List<SpiderV2Engine.PendingEpochOutbox> peekAllEpochPacketsForTest(long ownerUid, long dialogId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return Collections.emptyList();
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            return rt.engine.pendingEpochPackets(wireChatId);
        }
    }

    static int activeSendIndexForTest(long ownerUid, long dialogId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return -1;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderV2Engine.EpochState ep = rt.engine.activeSendEpoch(wireChatId);
            return ep == null || ep.sendChain == null ? -1 : ep.sendChain.nextIndex;
        }
    }

    static void setTestBlockServerTimeForTest(boolean block) {
        testBlockServerTime = block;
    }

    static void completeTelegramSyncForTest(int account) {
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) return;
        AccountRuntime rt = runtime(uid);
        if (rt == null) return;
        long now = serverNowSeconds(account);
        long el = elapsedSec();
        synchronized (rt.engineLock) {
            if (rt.syncEpochStartedAtSec == 0L) {
                rt.syncEpochStartedAtSec = rt.relaySynced && rt.relaySyncedAtSec > 0L
                        ? Math.min(now, rt.relaySyncedAtSec) : now;
            }
            rt.telegramSynced = true;
            rt.telegramSyncedGen = rt.syncGeneration;
            rt.telegramSyncedAtSec = now;
            rt.telegramSyncedElapsedSec = el;
            rt.telegramCatchupRunning = false;
            rt.lastMarkSyncedMs = 0L;
        }
        maybeCompleteSync(account, rt);
    }

    static void resetSyncFlagsForTest(long ownerUid) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        synchronized (rt.engineLock) {
            rt.syncEpochStartedAtSec = 0L;
            rt.telegramSynced = false;
            rt.telegramSyncedGen = 0L;
            rt.telegramSyncedAtSec = 0L;
            rt.telegramSyncedElapsedSec = 0L;
            rt.telegramCatchupRunning = false;
            rt.relaySynced = false;
            rt.relaySyncedGen = 0L;
            rt.relaySyncedAtSec = 0L;
            rt.relaySyncedElapsedSec = 0L;
            rt.lastMarkSyncedMs = 0L;
            rt.lastPartialMaintSec = 0L;
            rt.inFlightKeyPackets.clear();
            rt.held.clear();
        }
    }

    static void seedV1ChatForTest(long ownerUid, long dialogId, int keyId, byte[] aeadKey,
                                  long v2Uid, long v2DevId, byte[] v2Ed, byte[] v2X, byte[] v2Kem,
                                  long oldUid, long oldDevId, byte[] oldEd, long oldFirstSeenSec) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        long now = serverNowSeconds(0);
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            SpiderV2Engine.PeerDevice pV2 = new SpiderV2Engine.PeerDevice(
                    v2Uid, v2DevId, v2Ed.clone(), true, false, 0L, false,
                    SpiderV2Codec.CAPS_LEVEL_V2, 1, now - 3600L, v2X.clone(), v2Kem.clone(), 0, now - 3600L);
            SpiderV2Engine.PeerDevice pOld = new SpiderV2Engine.PeerDevice(
                    oldUid, oldDevId, oldEd.clone(), true, false, 0L, false,
                    3, 0, 0L, null, null, 0, oldFirstSeenSec);
            List<SpiderV2Engine.PeerDevice> peers = new ArrayList<>();
            peers.add(pV2);
            peers.add(pOld);
            rt.engine.initV1Chat(wireChatId, keyId, aeadKey, peers, false);
            // Force exact test peer metadata (including 12-day old firstSeenAt) even if e2eJoin seeded it seconds ago
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            cs.knownDevices.put(pV2.key(), pV2);
            cs.knownDevices.put(pOld.key(), pOld);
            rt.store.commitBatch("e2e_seed_v1", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.saveChatMeta(wireChatId, SpiderV2Engine.encodeChatState(cs))));
        }
    }

    static boolean runCheckV2UpgradeForTest(int account, long ownerUid, long dialogId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        boolean upgraded;
        synchronized (rt.engineLock) {
            upgraded = rt.engine.checkV2Upgrade(wireChatId);
        }
        if (upgraded) {
            rotateEpoch(account, ownerUid, dialogId, true, null);
        }
        return upgraded;
    }

    static String rotateUnconfirmedAndSendForTest(long ownerUid, long dialogId, String text) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return null;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            if (rt.engine.canSendV1(wireChatId)) {
                rt.engine.initFreshV2Chat(wireChatId, false);
            }
            SpiderV2Engine.RotateResult rot = rt.engine.rotateEpoch(wireChatId, true);
            if (!rot.ok) return null;
            byte[] body = Spidergram.Body.pack(ownerUid, text, new ArrayList<>(), null, null);
            SpiderV2Store.ArchiveContext ctx = new SpiderV2Store.ArchiveContext();
            ctx.dialogId = dialogId;
            ctx.date = (int) serverNowSeconds(0);
            ctx.out = true;
            rt.store.setSingleArchiveContext(ctx);
            try {
                SpiderV2Engine.SendResult sr = rt.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, body, false, false, true);
                return sr.ok ? sr.wire : null;
            } finally {
                rt.store.setSingleArchiveContext(null);
            }
        }
    }

    static void seedV2WithoutEpochsForTest(long ownerUid, long dialogId,
                                           long peerUid, long peerDevId, byte[] peerEd, byte[] peerX, byte[] peerKem) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        long now = serverNowSeconds(0);
        synchronized (rt.engineLock) {
            rt.store.rememberDialogMapping(wireChatId, dialogId);
            SpiderV2Engine.ChatState cs = rt.engine.chat(wireChatId);
            cs.protocolVersion = 2;
            cs.v2UpgradedAt = now - 60L;
            cs.epochs.clear();
            if (peerUid > 0 && peerEd != null) {
                SpiderV2Engine.PeerDevice p = new SpiderV2Engine.PeerDevice(
                        peerUid, peerDevId, peerEd.clone(), true, false, 0L, false,
                        SpiderV2Codec.CAPS_LEVEL_V2, 1, now - 3600L,
                        peerX == null ? null : peerX.clone(),
                        peerKem == null ? null : peerKem.clone(),
                        0, now - 3600L);
                cs.knownDevices.put(p.key(), p);
            }
            rt.store.commitBatch("e2e_v2_no_epoch", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.saveChatMeta(wireChatId, SpiderV2Engine.encodeChatState(cs))));
        }
    }

    static void dropRuntimeInMemoryForTest(long ownerUid) {
        runtimes.remove(ownerUid);
    }

    static void setLastSyncedAtForTest(long ownerUid, long unixSec) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return;
        synchronized (rt.engineLock) {
            SpiderV2Engine.DeviceState d = rt.engine.deviceState();
            d.lastSyncedAt = unixSec;
            rt.store.commitBatch("e2e_set_last_sync", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.saveDeviceMeta(SpiderV2Engine.encodeDeviceState(d))));
        }
    }

    static boolean isTelegramSyncedForTest(long ownerUid) {
        AccountRuntime rt = runtimes.get(ownerUid);
        return rt != null && rt.telegramSynced;
    }

    static boolean isRelaySyncedForTest(long ownerUid) {
        AccountRuntime rt = runtimes.get(ownerUid);
        return rt != null && rt.relaySynced;
    }

    static void clearMarkSyncedThrottleForTest(long ownerUid) {
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt != null) {
            rt.lastMarkSyncedMs = 0L;
        }
    }

    static int maxEpochSeqForTest(long ownerUid, long dialogId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null) return 0;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            return rt.engine.chat(wireChatId).maxEpochSeq;
        }
    }

    static boolean hasEpochInstalledForTest(long ownerUid, long dialogId, byte[] epochId) {
        AccountRuntime rt = runtime(ownerUid);
        if (rt == null || epochId == null) return false;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            return rt.engine.chat(wireChatId).epochs.containsKey(SpiderControl.toHex(epochId));
        }
    }

    static void forgetChatCompletelyForTest(long ownerUid, long dialogId) {
        forgetChatKeys(ownerUid, dialogId);
        AccountRuntime rt = runtimes.get(ownerUid);
        if (rt == null) return;
        long wireChatId = Spidergram.wireChatId(ownerUid, dialogId);
        synchronized (rt.engineLock) {
            SpiderArchive.AccountDb adb = SpiderArchive.openAccountDb(ownerUid);
            if (adb != null) {
                adb.queue.runExclusiveSync(SpiderArchiveQueue.DEFAULT_SYNC_TIMEOUT_MS, Boolean.FALSE, () -> {
                    adb.db.delete("v2_chats", "chat_id = ?", new String[]{Long.toString(wireChatId)});
                    adb.db.delete("v2_meta", "k = ?", new String[]{"dlg:" + wireChatId});
                    return Boolean.TRUE;
                });
            }
        }
    }
}
