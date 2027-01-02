/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Automatic key exchange for a chat, isolated per logged-in Telegram account ({@code ownerUid}).
 *
 * 1. Turning encryption on creates this account's device identity (Ed25519 + X25519 + ML-KEM-768)
 *    and posts an ANNOUNCE with its public half.
 * 2. Private chats auto-trust pinned devices (TOFU), but every new one is shown to the person when it
 *    takes part, and a device that is only seen in old messages gets no key until it asks. Groups require an
 *    admin's signed VOUCH before handing out group keys. When a joining device receives the group key
 *    from a chat admin, it accepts it right away (TOFU) and lets the user verify the safety code or
 *    reject later; once it has a key, an admin's other device is accepted without a question only if it
 *    has shown that it holds a key of this chat too ({@link #onProof}).
 * 3. Whoever holds the chat key answers a trusted device's fresh ANNOUNCE with KEYS messages.
 *    Answers are jittered and skipped if someone already answered that ANNOUNCE, while a newer
 *    ANNOUNCE from a device that lost its keys gets answered again.
 * 4. Keys rotate weekly, when someone leaves, or when a device is rejected. A key that came from
 *    somebody who is out by now never stays the newest one, however it was dated.
 * 5. When Telegram turns a basic group into a supergroup, every phone makes the new chat's keys from
 *    the old ones ({@link #migrateGroup}).
 */
public final class SpiderAuto {

    static final long ROTATE_AFTER = 7L * 24 * 3600;
    private static final long ANSWER_WINDOW = 3L * 24 * 3600;
    private static final long SERVE_HISTORY = 30L * 24 * 3600;
    private static final int SERVE_MAX_EPOCHS = 3;
    private static final long REANNOUNCE_GAP = 6L * 3600;
    /** Minimum interval before re-serving the same keyId to the same device after a fresh ANNOUNCE. */
    private static final long RESERVE_COOLDOWN = 5;
    /** How far in the future a received key may claim to be made (clock differences). */
    private static final long CLOCK_SKEW = 300;
    /** Margin when deciding whether a device appeared in history before this phone joined. */
    private static final long HISTORICAL_MARGIN = 120;
    /** Keys and events are dated by different clocks: a key this much older than an event may have been made after it. */
    private static final long CLOCK_TOLERANCE = 600;
    /** A signed ANNOUNCE delivered later than this after it was made counts as made then (somebody may be repeating it). */
    private static final long ANNOUNCE_DELAY = 24L * 3600;
    /** A key handed to a device this long after its owner left says that they are back in the chat. */
    private static final long BACK_AGAIN = 3600;
    private static final int MAX_HELD_KEYS = 8;
    private static final int MAX_ASKED_KEYS = 32;
    private static final int MAX_VOUCHES = 512;
    /** Daily cap on automatic DM key rotations triggered by newly announced devices (anti-DoS). */
    private static final int MAX_DM_NEW_DEVICE_ROTATIONS_PER_DAY = 8;
    private static final long ONE_DAY_SECONDS = 86_400L;
    /** Max gap between two sides' fresh ANNOUNCEs in a DM before treating it as a mutual wait deadlock. */
    private static final long DM_DEADLOCK_WINDOW = 600;
    private static final long DM_DEADLOCK_DELAY_MS = 8000;
    /** An opened chat first takes in what came meanwhile: another phone may have sent the key already, or changed it. */
    private static final long SETTLE_MS = 3000;
    private static final long SETTLE_KEYLESS_MS = 1200;
    /** Telegram is still handing over the news: how often to look again, and how many times at most. */
    private static final long SETTLE_AGAIN_MS = 2000;
    private static final int SETTLE_TRIES = 5;
    /** The key is asked for first; whether it has to be changed is decided when there was time for an answer (somebody is out: for an admin's answer). */
    private static final long SETTLE_ANSWER_MS = 30_000;
    private static final long SETTLE_ANSWER_OUT_MS = 8000;
    /** Devices that come this close together are answered together. */
    private static final long SERVE_TOGETHER_MS = 50;

    public static final int STATE_TRUSTED = 0;
    public static final int STATE_PENDING = 1;
    public static final int STATE_REJECTED = 2;

    private static final String PREF_IDENTITIES = "identities";
    private static final String PREF_DEVICES = "devices";
    private static final String PREF_AUTO = "auto";
    private static final String PREF_OPT_OUT = "optOut";

    /** {@link #maybeJoin} results. */
    public static final int NOT_JOINED = 0;
    public static final int JOINED = 1;
    public static final int JOIN_LATER = 2;

    /**
     * The order in which these are taken: this one, SpiderKeys.class, SpiderV2Manager.runtimes, engineLock of a runtime.
     * Whoever holds a later one does not call what takes an earlier one, unless it already has that one too.
     */
    static final Object lock = new Object();
    private static final Random jitter = new Random();
    private static volatile boolean loaded;
    private static final Map<Long, SpiderControl.Identity> identities = new HashMap<>();
    /** Identities the Android Keystore could not open this time, as they are stored (by user id): kept and tried again. */
    private static final Map<Long, JSONObject> unreadableIdentities = new HashMap<>();
    private static final Map<String, SpiderControl.Bundle> devices = new HashMap<>();
    /** Keyed by {@link SpiderKeys#chatKey(long, long)} = "ownerUid:dialogId". */
    private static final Map<String, ChatState> chats = new HashMap<>();
    private static volatile boolean any;
    /** The enabled ones of {@link #chats}. Replaced as a whole, so the screens read it without {@link #lock}. */
    private static volatile Set<String> autoChats = Collections.emptySet();
    /** Of these, where the person agreed to write without encryption until the key comes. */
    private static volatile Set<String> agreedChats = Collections.emptySet();
    /** Chats ("ownerUid:dialogId") where this account turned encryption off: do not auto-rejoin. */
    private static final Set<String> optedOut = new HashSet<>();
    /** Who posted Spidergram messages in a chat ("ownerUid:dialogId") this account has not joined yet. */
    private static final Map<String, Set<Long>> spiderSenders = new HashMap<>();
    /** In-flight admin-list retries for held group keys ("ownerUid:dialogId"). */
    private static final Set<String> adminCheckPending = new HashSet<>();
    /** In-flight admin-list refreshes for group trust convergence ("ownerUid:dialogId"). */
    private static final Set<String> trustAdminPending = new HashSet<>();
    /** Uptime ms until which failed trust admin-list refresh retries are throttled ("ownerUid:dialogId"). */
    private static final Map<String, Long> trustAdminCooldown = new HashMap<>();
    private static final long TRUST_ADMIN_COOLDOWN_MS = 60_000;
    /** In-flight DM deadlock-breaker timers ("ownerUid:dialogId"). */
    private static final Set<String> dmDeadlockPending = new HashSet<>();
    /** Chats ("ownerUid:dialogId") opened a moment ago, see {@link #settle}. */
    private static final Set<String> settling = new HashSet<>();
    /** Devices that wait for an answer of this phone, by chat ("ownerUid:dialogId") and device key. */
    private static final Map<String, Map<String, Waiting>> waiting = new HashMap<>();
    /** Coalesced background persistence (never blocks {@link #lock} or the UI thread). */
    private static final Object saveWriteLock = new Object();
    private static final long SAVE_COALESCE_MS = 250;
    private static boolean saveQueued;
    private static long saveVersion;
    private static long savedVersion;

    private SpiderAuto() {
    }

    /** A device that gets the keys at a certain moment, see {@link #scheduleServe}. */
    private static final class Waiting {
        final SpiderControl.Bundle bundle;
        final long due;

        Waiting(SpiderControl.Bundle bundle, long due) {
            this.bundle = bundle;
            this.due = due;
        }
    }

    /** A group key that came from a device this one does not trust (yet). */
    private static final class HeldKey {
        final String from;
        final byte[] secret;
        final long created;

        HeldKey(String from, byte[] secret, long created) {
            this.from = from;
            this.secret = secret;
            this.created = created;
        }
    }

    private static final class ChatState {
        final long uid;
        final long dialogId;
        /** False when the user disabled auto-exchange here; keeps trust/rejections/members if re-enabled. */
        boolean enabled = true;
        /** Unix time this phone joined/enabled encryption here; devices seen earlier are historical. */
        long joinedAt;
        boolean rotate;
        /** If set, the pending rotation is needed only while no key is newer than this time. */
        long rotateSince;
        boolean needAnnounce;
        long announcedAt;
        long unknownSeenAt;
        /** Latest fresh ANNOUNCE timestamp from the peer in a DM (for deadlock recovery when both lack keys). */
        long peerFreshAnnounceAt;
        /** The person agreed to write here without encryption until the key comes (see {@link SpiderGuard#ask}). */
        boolean plainOk;
        /** Highest v2 epochSeq observed when {@link #plainOk} was granted (-1 for legacy saved state). */
        int plainOkV2Seq = -1;
        /** userId -> latest leave/kick message timestamp. */
        final HashMap<Long, Long> removedAt = new HashMap<>();
        /** userId -> the last time they were certainly in the group: a join message or the word of the server. */
        final HashMap<Long, Long> rejoinedAt = new HashMap<>();
        /** userId -> a leave/kick message the server has to be asked about, see {@link SpiderV2Engine.Presence}. */
        final HashMap<Long, Long> doubtAt = new HashMap<>();
        /** Vouch id -> when it was sent, for those whose own clock says something else. */
        final HashMap<String, Long> vouchSentAt = new HashMap<>();
        final LinkedHashSet<String> members = new LinkedHashSet<>();
        /** "keyId:uid:deviceId" -> Unix timestamp when that key was last served to that device. */
        final HashMap<String, Long> served = new HashMap<>();
        /** "uid:deviceId" -> latest fresh ANNOUNCE timestamp from that device. */
        final HashMap<String, Long> wantedAfter = new HashMap<>();
        final LinkedHashMap<String, SpiderControl.Vouch> vouches = new LinkedHashMap<>();
        final ArrayList<HeldKey> held = new ArrayList<>();
        /** Unknown key ids that already triggered one re-announce, so old history never loops. */
        final LinkedHashSet<Integer> askedKeys = new LinkedHashSet<>();
        /** Device keys whose safety code the user locally marked as verified. */
        final HashSet<String> verified = new HashSet<>();
        /** The signing key each of {@link #verified} had when the person compared the code. */
        final HashMap<String, byte[]> verifiedKeys = new HashMap<>();
        /** Group admin device keys auto-accepted on join/rotation (local trust root, TOFU). */
        final HashSet<String> autoAccepted = new HashSet<>();
        /** Device keys rejected locally by a non-admin (never broadcast as a group-wide VOUCH). */
        final HashSet<String> localRejected = new HashSet<>();
        /** Earliest Unix timestamp (Telegram message.date) each device was seen in this chat. */
        final HashMap<String, Long> firstSeen = new HashMap<>();
        /** keyId -> the device ("uid:deviceId") this phone has that key from (itself, if it made the key). */
        final HashMap<Integer, String> issuers = new HashMap<>();
        /** Devices that have shown that they hold a key of this chat (see {@link #onProof}). */
        final HashSet<String> proven = new HashSet<>();
        /** Private chats: devices this person knows about: told on the screen, or there before anybody had to be. */
        final LinkedHashSet<String> told = new LinkedHashSet<>();
        /** Private chats: new devices that take part and were not shown to this person yet. */
        final LinkedHashSet<String> notices = new LinkedHashSet<>();
        /** Private chats (A2): devices we already rotated the key for (prevents repeated rotations / loops). */
        final HashSet<String> rotatedForDevice = new HashSet<>();
        /** Private chats (A2): timestamps of automatic new-device rotations in the trailing 24h (cap 8/day). */
        final ArrayList<Long> dmNewDeviceRotations = new ArrayList<>();
        /** Private chats (A5): unconfirmed recipients we already rotated once against (older peer build). */
        final HashSet<String> rotatedForUnconfirmed = new HashSet<>();
        /** True when a DM peer (older build) shared a key epoch with a device we have not confirmed. */
        boolean peerOutdatedConfirmWarning;
        /** True when a legacy v1 peer spoke in a chat after our static v1 KEM pair was erased. */
        boolean peerNeedsUpdateForV2;
        /** Own new devices (userId == uid) eligible for optional 1-tap encrypted archive transfer (A2). */
        final LinkedHashSet<String> historyOffers = new LinkedHashSet<>();
        /** The supergroup this basic group has become, or 0. */
        long migratedTo;
        /** This chat is on v2: known here too, for the time when the store of v2 cannot be read. */
        boolean onV2;
        /** Last computed trust; recomputed when null or dirty. */
        SpiderTrust.Result trust;
        boolean trustDirty;
        /** True if {@link #trust} was computed for a DM or with the group's admin list loaded. */
        boolean trustHadAdmins;

        ChatState(long uid, long dialogId) {
            this.uid = uid;
            this.dialogId = dialogId;
        }
    }

    /** What the chat menu shows. */
    public static final class Status {
        public boolean auto;
        public boolean waitingForKey;
        public long keyCreated;
        public int devices;
        public int pending;
        public String myCode;
        public boolean peerOutdatedConfirmWarning;
        public boolean peerNeedsUpdateForV2;
        public boolean confirmNewDevicesActive;
        public boolean confirmByPeer;
        public int historyOffers;
    }

    /** One device of the chat, for the device list and the approval prompts. */
    public static final class Device {
        public String key;
        public long userId;
        /** To name it in a line of text. */
        public String code;
        /** To compare it with what the owner sees. */
        public String fullCode;
        public int state;
        public boolean myAccount;
        public boolean left;
        /** Another device of the same person is trusted. */
        public boolean ownerHasOther;
        /** Telegram does not say whether its owner is in the group, see {@link SpiderV2Manager.PeerView#unsaid}. */
        public boolean unsaid;
        /** This device sent us a group key that waits for our approval. */
        public boolean sentKey;
        public long approvedByUser;
        /** True if this phone locally marked the safety code as verified. */
        public boolean verified;
        /** True if trusted automatically (DM TOFU or group admin key auto-accepted). */
        public boolean autoTrusted;
        /** True if this device is a locally auto-accepted group admin (so even a non-admin can reject it locally). */
        public boolean autoAccepted;
        /** True if first seen in chat history before this phone joined (not a newly connected device). */
        public boolean historical;
        /** True if this device sent a fresh ANNOUNCE within ANSWER_WINDOW. */
        public boolean recentAnnounce;
    }

    /** Test branch only: this phone and the others take part in the chat and trust each other. */
    static void e2eJoin(long dialogId, long uid, SpiderControl.Bundle... others) {
        ensureLoaded();
        synchronized (lock) {
            SpiderControl.Identity me = identities.get(uid);
            if (me == null) {
                me = SpiderControl.Identity.generate(uid);
                identities.put(uid, me);
            }
            ChatState st = new ChatState(uid, dialogId);
            st.announcedAt = SpiderKeys.now();
            st.joinedAt = st.announcedAt;
            chats.put(SpiderKeys.chatKey(uid, dialogId), st);
            devices.put(me.bundle.key(), me.bundle);
            st.members.add(me.bundle.key());
            for (SpiderControl.Bundle b : others) {
                devices.put(b.key(), b);
                st.members.add(b.key());
            }
            recomputeAnyLocked();
            for (SpiderControl.Bundle b : others) {
                SpiderControl.Vouch v = SpiderControl.parseVouch(SpiderControl.vouchBytes(me, Spidergram.wireChatId(uid, dialogId), b, SpiderControl.VERDICT_APPROVE, SpiderKeys.now()));
                st.vouches.put(v.id(), v);
            }
            st.trustDirty = true;
            save();
        }
        if (!SpiderKeys.hasKeysForUid(uid, dialogId)) {
            SpiderKeys.generate(uid, dialogId);
        }
        SpiderKeys.setSendEnabled(uid, dialogId, true);
    }

    /** Test branch only: simulates a pre-v29 DM member (in members without firstSeen or vouches), then reloads through ensureLoaded(). */
    static void e2eAddLegacyMember(long ownerUid, long dialogId, SpiderControl.Bundle legacy) {
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null) {
                return;
            }
            devices.put(legacy.key(), legacy);
            st.members.add(legacy.key());
            st.firstSeen.remove(legacy.key());
            st.trustDirty = true;
            save();
        }
        flushSave();
        synchronized (lock) {
            // Force a real reload through ensureLoaded() so migration of missing "seen" entries is exercised end-to-end.
            identities.clear();
            unreadableIdentities.clear();
            devices.clear();
            chats.clear();
            optedOut.clear();
            loaded = false;
        }
        ensureLoaded();
    }

    // ---- queries --------------------------------------------------------------------------------

    public static boolean isPrivateChat(long dialogId) {
        return dialogId > 0;
    }

    public static boolean isAuto(int account, long dialogId) {
        return isAuto(SpiderKeys.uidOf(account), dialogId);
    }

    static boolean isAuto(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return false;
        }
        ensureLoaded();
        return any && autoChats.contains(SpiderKeys.chatKey(ownerUid, dialogId));
    }

    /** Encryption is on in this chat, but its sendable key/epoch has not come yet and nobody agreed to write without it. */
    static boolean waitsForKey(long ownerUid, long dialogId) {
        return isAuto(ownerUid, dialogId) && !SpiderKeys.hasSendableKeyForUid(ownerUid, dialogId)
                && !hasAgreedPlain(ownerUid, dialogId);
    }

    /** True if the user explicitly consented to send plaintext in this chat while waiting for a key. */
    static boolean hasAgreedPlain(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return false;
        }
        ensureLoaded();
        String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        if (!any || !agreedChats.contains(ck)) {
            return false;
        }
        boolean agreed;
        int seq;
        synchronized (lock) {
            ChatState st = chats.get(ck);
            agreed = st != null && st.enabled && st.plainOk;
            seq = st != null ? st.plainOkV2Seq : -1;
        }
        if (!agreed) {
            return false;
        }
        if (SpiderV2Manager.isPlainConsentInvalidated(ownerUid, dialogId, seq)) {
            clearPlainOk(ownerUid, dialogId);
            return false;
        }
        return true;
    }

    /** The person agreed to write here without encryption until the key comes. */
    static void agreePlain(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) {
            return;
        }
        ensureLoaded();
        if (SpiderKeys.hasSendableKeyForUid(ownerUid, dialogId)) {
            return;
        }
        int v2Seq = SpiderV2Manager.currentEpochSeqForPlainConsent(ownerUid, dialogId);
        boolean changed = false;
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st != null && st.enabled && !st.plainOk) {
                st.plainOk = true;
                st.plainOkV2Seq = v2Seq;
                recomputeAnyLocked();
                save();
                changed = true;
            }
        }
        if (changed) {
            Utilities.globalQueue.postRunnable(SpiderAuto::flushSave);
        }
    }

    /** Clears temporary plaintext consent once a chat receives or confirms a sendable v2 epoch. */
    static void clearPlainOk(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) {
            return;
        }
        ensureLoaded();
        String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        if (!agreedChats.contains(ck)) {
            return;
        }
        boolean changed = false;
        synchronized (lock) {
            ChatState st = chats.get(ck);
            if (st != null && st.plainOk) {
                st.plainOk = false;
                st.plainOkV2Seq = -1;
                recomputeAnyLocked();
                save();
                changed = true;
            }
        }
        if (changed) {
            Utilities.globalQueue.postRunnable(SpiderAuto::flushSave);
        }
    }

    static boolean hasAny() {
        ensureLoaded();
        return any;
    }

    // ---- backup channel (SpiderRelay) -----------------------------------------------------------

    /** This device in one chat: the account it uses there and its signing identity. */
    static final class Self {
        final int account;
        final long uid;
        final SpiderControl.Identity identity;

        Self(int account, long uid, SpiderControl.Identity identity) {
            this.account = account;
            this.uid = uid;
            this.identity = identity;
        }
    }

    /** Null if this account does not take part in the chat's key exchange (it cannot sign for it). */
    static Self self(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return null;
        }
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled) {
                return null;
            }
            SpiderControl.Identity me = identities.get(st.uid);
            int account = accountFor(st.uid);
            return me == null || account < 0 ? null : new Self(account, st.uid, me);
        }
    }

    /** Everybody who may have written an encrypted message of this chat: owners of seen devices and this person. */
    static Set<Long> people(long ownerUid, long dialogId) {
        ensureLoaded();
        LinkedHashSet<Long> out = new LinkedHashSet<>();
        if (ownerUid != 0) {
            out.add(ownerUid);
            synchronized (lock) {
                ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
                if (st != null) {
                    for (String k : st.members) {
                        out.add(SpiderTrust.userOf(k));
                    }
                }
            }
        }
        if (dialogId > 0) {
            out.add(dialogId);
        }
        return out;
    }

    /**
     * The approved devices of this chat except this one ("uid:device"), of people who are still in
     * it; null if this account does not take part in the key exchange here.
     */
    static List<String> trustedOthers(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return null;
        }
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            SpiderControl.Identity me = st == null || !st.enabled ? null : identities.get(st.uid);
            if (me == null) {
                return null;
            }
            List<String> out = new ArrayList<>();
            for (SpiderControl.Bundle b : otherDevices(st, me)) {
                out.add(b.key());
            }
            return out;
        }
    }

    /** The pinned public keys of a device seen in some chat, or null if it was never seen. */
    static SpiderControl.Bundle pinned(long userId, long deviceId) {
        ensureLoaded();
        synchronized (lock) {
            return devices.get(userId + ":" + deviceId);
        }
    }

    /** The key a device of this chat signs with, whichever key exchange it is known from; null if it is not known. */
    static byte[] signingKey(long ownerUid, long dialogId, long userId, long deviceId) {
        SpiderControl.Bundle b = pinned(userId, deviceId);
        if (b != null && !SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            return b.ed25519;
        }
        byte[] ed = SpiderV2Manager.signingKeyOf(ownerUid, dialogId, userId, deviceId);
        return ed != null ? ed : b == null ? null : b.ed25519;
    }

    /**
     * The keys to seal something for this device with, or to check what it has signed: those of its v2 key exchange
     * if it has them, else its permanent ones. Null if it is not known.
     */
    private static SpiderControl.Bundle bundleOf(long ownerUid, long dialogId, String deviceKey) {
        int colon = deviceKey == null ? -1 : deviceKey.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        try {
            SpiderControl.Bundle b = SpiderV2Manager.encryptionTargetForDevice(ownerUid, dialogId,
                    Long.parseLong(deviceKey.substring(0, colon)), Long.parseLong(deviceKey.substring(colon + 1)));
            if (b != null) {
                return b;
            }
        } catch (NumberFormatException ignore) {
            return null;
        }
        synchronized (lock) {
            return devices.get(deviceKey);
        }
    }

    /** People who are known to have left this chat: user id -> when, when they were last in it, and a departure to be checked (0 if none). */
    static Map<Long, long[]> peopleWhoLeft(long ownerUid, long dialogId) {
        ensureLoaded();
        Map<Long, long[]> out = new HashMap<>();
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st != null) {
                Set<Long> people = new HashSet<>(st.removedAt.keySet());
                people.addAll(st.doubtAt.keySet());
                for (long u : people) {
                    out.put(u, new long[]{at(st.removedAt, u), at(st.rejoinedAt, u), at(st.doubtAt, u)});
                }
            }
        }
        return out;
    }

    /** The person has compared the code of a device with this very key in this chat. */
    static boolean isVerified(long ownerUid, long dialogId, long userId, long deviceId, byte[] ed25519) {
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            return st != null && isVerifiedLocked(st, userId + ":" + deviceId, ed25519);
        }
    }

    /** A mark without the key it was made for counts for nothing: another device may use the same number. */
    private static boolean isVerifiedLocked(ChatState st, String device, byte[] ed25519) {
        byte[] seen = st.verified.contains(device) ? st.verifiedKeys.get(device) : null;
        return seen != null && ed25519 != null && SpiderCrypto.constantTimeEquals(seen, ed25519);
    }

    private static boolean isVerifiedLocked(ChatState st, String device) {
        SpiderControl.Bundle b = devices.get(device);
        return b != null && isVerifiedLocked(st, device, b.ed25519);
    }

    /** Returns false if nothing has changed. */
    private static boolean markVerifiedLocked(ChatState st, String device, byte[] ed25519, boolean verified) {
        if (!verified) {
            st.verifiedKeys.remove(device);
            return st.verified.remove(device);
        }
        if (ed25519 == null || isVerifiedLocked(st, device, ed25519)) {
            return false;
        }
        st.verified.add(device);
        st.verifiedKeys.put(device, ed25519.clone());
        return true;
    }

    /** True if this device is pinned, currently trusted in this chat, and its owner has not left. */
    static boolean isTrusted(long ownerUid, long dialogId, long userId, long deviceId) {
        if (ownerUid == 0) {
            return false;
        }
        ensureLoaded();
        if (SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            return isAuto(ownerUid, dialogId)
                    && SpiderV2Manager.acceptance(ownerUid, dialogId, userId, deviceId) == SpiderV2Manager.Acceptance.ALL;
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled || isRemoved(st, userId) || inDoubt(st, userId)) {
                return false;
            }
            String k = userId + ":" + deviceId;
            if (!devices.containsKey(k)) {
                return false;
            }
            SpiderTrust.Result t = trust(st);
            return t.isTrusted(k) && !t.isRejected(k);
        }
    }

    /** True if this device was explicitly rejected in this chat or its owner left/was removed. */
    static boolean isRejectedOrRemoved(long ownerUid, long dialogId, long userId, long deviceId) {
        if (ownerUid == 0) {
            return false;
        }
        ensureLoaded();
        if (SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            return isAuto(ownerUid, dialogId)
                    && SpiderV2Manager.acceptance(ownerUid, dialogId, userId, deviceId) == SpiderV2Manager.Acceptance.NOTHING;
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled) {
                return false;
            }
            return isRemoved(st, userId) || trust(st).isRejected(userId + ":" + deviceId);
        }
    }

    /**
     * A key-exchange message that came over the backup channel. It is handled like the Telegram
     * copy (which may come later; handling it twice changes nothing), but it is not shown: the
     * Telegram copy shows it when it arrives.
     */
    static void onRelayControl(long ownerUid, long dialogId, long senderId, String wire, long date) {
        onRelayControl(ownerUid, dialogId, senderId, wire, date, null);
    }

    static void onRelayControl(long ownerUid, long dialogId, long senderId, String wire, long date, byte[] sourceRelayKey) {
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.message = wire;
        m.date = (int) date;
        onControl(ownerUid, m, dialogId, senderId, true, sourceRelayKey);
    }

    /** SpiderV2Manager: a packet of the older key exchange that was held is looked at again. True if it does not wait any more. */
    static boolean onHeldControl(long ownerUid, long dialogId, long senderId, String wire, long date, boolean fromRelay, byte[] relayKey) {
        byte[] raw = SpiderCodec.unwrapBytes(wire);
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (raw == null || st == null || !st.enabled) {
                return true;
            }
            if (gateLocked(st, raw, senderId, fromRelay, date) == GATE_WAIT) {
                return false;
            }
        }
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.message = wire;
        m.date = (int) date;
        onControl(ownerUid, m, dialogId, senderId, fromRelay, relayKey);
        return true;
    }

    private static final int GATE_OPEN = 0;
    /** It has to wait on disk: for the word of the server or for the trust of its author. */
    private static final int GATE_WAIT = 1;
    /** Nothing is to be done because of it. */
    private static final int GATE_SHUT = 2;

    /** Caller holds {@link #lock}. The same rules as in {@link SpiderV2Engine}: who may say something in this group now, and by which way. */
    private static int gateLocked(ChatState st, byte[] raw, long senderId, boolean fromRelay, long date) {
        SpiderControl.Identity me = identities.get(st.uid);
        long user;
        String device;
        byte[] ed25519;
        long created;
        SpiderControl.Vouch vouch = null;
        if (raw[1] == SpiderControl.TYPE_ANNOUNCE) {
            SpiderControl.Announce a = SpiderControl.parseAnnounce(raw);
            if (a == null) return GATE_OPEN; // whoever reads it says what is wrong
            user = a.bundle.userId;
            device = a.bundle.key();
            ed25519 = a.bundle.ed25519;
            created = a.created;
        } else if (raw[1] == SpiderControl.TYPE_KEYS) {
            SpiderControl.Keys k = SpiderControl.parseKeys(raw, me);
            if (k == null) return GATE_OPEN;
            user = k.sender.userId;
            device = k.sender.key();
            ed25519 = k.sender.ed25519;
            created = 0L;
        } else if (raw[1] == SpiderControl.TYPE_VOUCH) {
            vouch = SpiderControl.parseVouch(raw);
            if (vouch == null) return GATE_OPEN;
            user = vouch.userId;
            device = vouch.key();
            ed25519 = vouch.ed25519;
            created = vouch.created;
        } else {
            return GATE_OPEN;
        }
        if (me != null && device.equals(me.bundle.key())
                || validateSenderLocked(accountFor(st.uid), st.dialogId, user, SpiderTrust.deviceOf(device), ed25519, senderId, fromRelay) != null) {
            return GATE_OPEN;
        }
        SpiderControl.Bundle known = devices.get(device);
        SpiderTrust.Result trust = trust(st);
        if (trust.isRejected(device) || known != null && !SpiderCrypto.constantTimeEquals(known.ed25519, ed25519)) {
            return GATE_OPEN;
        }
        long sentAt = sentAt(fromRelay, date, created);
        if (isRemoved(st, user)) {
            return raw[1] == SpiderControl.TYPE_ANNOUNCE && sentAt > at(st.removedAt, user) ? GATE_WAIT : GATE_SHUT;
        }
        if (inDoubt(st, user)) {
            return GATE_WAIT;
        }
        if (fromRelay && !trust.isTrusted(device)) {
            // The mailbox does not say who it is from: a device becomes known and trusted only through Telegram.
            return raw[1] == SpiderControl.TYPE_ANNOUNCE ? GATE_SHUT : GATE_WAIT;
        }
        if (vouch != null && vouch.approves()) {
            if (sentAt <= at(st.removedAt, vouch.targetUserId)) {
                return GATE_SHUT;
            }
            if (isRemoved(st, vouch.targetUserId) || inDoubt(st, vouch.targetUserId)) {
                return GATE_WAIT;
            }
        }
        return GATE_OPEN;
    }

    private static long sentAt(boolean fromRelay, long date, long created) {
        long now = SpiderKeys.now();
        return !fromRelay && date > 0 ? date : created > 0 ? Math.min(created, now) : now;
    }

    /** Whom an announcement or an approval is about, 0 for other packets. */
    static long subjectOf(byte[] raw) {
        if (raw[1] == SpiderControl.TYPE_ANNOUNCE) {
            SpiderControl.Announce a = SpiderControl.parseAnnounce(raw);
            return a == null ? 0 : a.bundle.userId;
        } else if (raw[1] == SpiderControl.TYPE_VOUCH) {
            SpiderControl.Vouch v = SpiderControl.parseVouch(raw);
            return v == null ? 0 : v.targetUserId;
        }
        return 0;
    }

    public static Status status(int account, long dialogId) {
        ensureLoaded();
        Status s = new Status();
        long uid = SpiderKeys.uidOf(account);
        byte[] myEd = null;
        synchronized (lock) {
            ChatState st = uid == 0 ? null : chats.get(SpiderKeys.chatKey(uid, dialogId));
            s.auto = st != null && st.enabled;
            SpiderControl.Identity me = uid == 0 ? null : identities.get(uid);
            if (st != null && st.enabled) {
                SpiderTrust.Result trust = trust(st);
                int active = 0;
                for (String k : st.members) {
                    if (me != null && k.equals(me.bundle.key())) {
                        active++;
                    } else if (!trust.isRejected(k) && !isRemoved(st, SpiderTrust.userOf(k))) {
                        active++;
                    }
                }
                List<SpiderV2Manager.PeerView> v2 = SpiderV2Manager.peers(uid, dialogId);
                if (v2 != null) {
                    active = 1;
                    for (SpiderV2Manager.PeerView p : v2) {
                        active += p.rejected ? 0 : 1;
                    }
                }
                s.devices = Math.max(active, me != null ? 1 : 0);
                s.peerOutdatedConfirmWarning = st.peerOutdatedConfirmWarning;
                s.peerNeedsUpdateForV2 = st.peerNeedsUpdateForV2;
                s.historyOffers = st.historyOffers.size();
            }
            if (uid != 0 && isPrivateChat(dialogId)) {
                SpiderSecurityPrefs.Effective eff = SpiderSecurityPrefs.effective(uid, dialogId);
                s.confirmNewDevicesActive = eff.confirmNewDevices || eff.peerConfirmNewDevices;
                s.confirmByPeer = eff.peerConfirmNewDevices && !eff.confirmNewDevices;
            }
            if (me != null) {
                myEd = me.bundle.ed25519;
            }
        }
        s.myCode = myEd != null ? SpiderV2Manager.fullSafetyCode24(myEd) : SpiderV2Manager.myFullCode(uid);
        for (Device d : needsDecision(account, dialogId)) {
            if (!d.left) {
                s.pending++;
            }
        }
        SpiderV2Manager.UpgradeStatus v2St = uid == 0 ? null : SpiderV2Manager.upgradeStatus(account, dialogId);
        List<SpiderKeys.Key> keys = SpiderKeys.keys(uid, dialogId);
        if (v2St != null && v2St.onV2) {
            s.keyCreated = v2St.activeEpochCreated > 0 ? v2St.activeEpochCreated : (keys.isEmpty() ? 0 : keys.get(0).created);
            boolean hasSendable = SpiderV2Manager.hasSendableV2Epoch(uid, dialogId);
            s.waitingForKey = s.auto && !hasSendable;
            if (hasSendable) {
                s.peerNeedsUpdateForV2 = false;
            }
        } else {
            s.keyCreated = keys.isEmpty() ? 0 : keys.get(0).created;
            s.waitingForKey = s.auto && !SpiderKeys.hasKeysForUid(uid, dialogId);
        }
        return s;
    }

    /** Every known device of the chat except this one: trusted first, then waiting, then rejected. */
    public static List<Device> devices(int account, long dialogId) {
        ensureLoaded();
        List<Device> out = new ArrayList<>();
        long self = SpiderKeys.uidOf(account);
        if (self == 0) {
            return out;
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(self, dialogId));
            SpiderControl.Identity me = identities.get(self);
            if (st == null || !st.enabled) {
                return out;
            }
            List<SpiderV2Manager.PeerView> v2 = SpiderV2Manager.peers(self, dialogId);
            if (v2 != null) {
                for (SpiderV2Manager.PeerView p : v2) {
                    out.add(deviceOf(st, p, v2));
                }
                sortDevices(out);
                return out;
            }
            SpiderTrust.Result trust = trust(st);
            HashSet<String> withKeys = new HashSet<>();
            for (HeldKey h : st.held) {
                withKeys.add(h.from);
            }
            for (String k : st.members) {
                SpiderControl.Bundle b = devices.get(k);
                if (b == null || me != null && k.equals(me.bundle.key())) {
                    continue;
                }
                Device d = new Device();
                d.key = k;
                d.userId = b.userId;
                d.code = SpiderV2Manager.safetyCode16(b.ed25519);
                d.fullCode = SpiderV2Manager.fullSafetyCode24(b.ed25519);
                d.state = trust.isRejected(k) ? STATE_REJECTED : trust.isTrusted(k) ? STATE_TRUSTED : STATE_PENDING;
                d.myAccount = b.userId == self;
                d.left = isRemoved(st, b.userId);
                d.ownerHasOther = trust.ownerHasOtherTrusted(k);
                d.sentKey = withKeys.contains(k);
                String by = trust.approvedBy.get(k);
                d.approvedByUser = by == null ? 0 : SpiderTrust.userOf(by);
                d.verified = isVerifiedLocked(st, k) || (d.approvedByUser != 0 && d.approvedByUser == self);
                d.autoAccepted = !isPrivateChat(dialogId) && st.autoAccepted.contains(k);
                d.autoTrusted = d.state == STATE_TRUSTED && d.approvedByUser == 0
                        && (isPrivateChat(dialogId) ? !SpiderSecurityPrefs.effectiveConfirmNewDevices(self, dialogId) : d.autoAccepted);
                d.historical = isHistoricalDevice(st, k);
                Long w = st.wantedAfter.get(k);
                d.recentAnnounce = w != null && SpiderKeys.now() - w <= ANSWER_WINDOW;
                out.add(d);
            }
        }
        sortDevices(out);
        return out;
    }

    private static void sortDevices(List<Device> list) {
        Collections.sort(list, (a, b) -> a.state != b.state ? Integer.compare(a.state, b.state) : Long.compare(a.userId, b.userId));
    }

    /** Caller holds {@link #lock}. A device of a chat on v2: there the v2 engine alone says who is trusted. */
    private static Device deviceOf(ChatState st, SpiderV2Manager.PeerView p, List<SpiderV2Manager.PeerView> all) {
        Device d = new Device();
        d.key = p.key();
        d.userId = p.userId;
        d.code = SpiderV2Manager.safetyCode16(p.ed25519);
        d.fullCode = SpiderV2Manager.fullSafetyCode24(p.ed25519);
        d.state = p.rejected ? STATE_REJECTED : p.trusted ? STATE_TRUSTED : STATE_PENDING;
        d.myAccount = p.userId == st.uid;
        for (SpiderV2Manager.PeerView o : all) {
            d.ownerHasOther |= o != p && o.userId == p.userId && o.trusted;
        }
        d.sentKey = p.sentKey;
        d.unsaid = p.unsaid;
        d.verified = p.verified || isVerifiedLocked(st, d.key, p.ed25519);
        d.autoTrusted = d.state == STATE_TRUSTED && !d.verified && isPrivateChat(st.dialogId)
                && !SpiderSecurityPrefs.effectiveConfirmNewDevices(st.uid, st.dialogId);
        d.recentAnnounce = p.recent;
        d.historical = !p.recent && !p.sentKey;
        return d;
    }

    /**
     * Devices waiting for a decision this person may take (see {@link #approve}).
     * In private chats, devices only wait here when "Confirm new devices" (A5) is active for the chat.
     * While this device has no chat key yet, only devices that actually sent us a chat key can be acted on.
     */
    public static List<Device> needsDecision(int account, long dialogId) {
        boolean dm = isPrivateChat(dialogId);
        boolean hasKeys = SpiderKeys.hasKeys(account, dialogId);
        boolean v2 = SpiderV2Manager.isV2Chat(SpiderKeys.uidOf(account), dialogId);
        List<Device> out = new ArrayList<>();
        for (Device d : devices(account, dialogId)) {
            if (d.state != STATE_PENDING || d.left) {
                continue;
            }
            if (v2) {
                out.add(d);
                continue;
            }
            if (dm) {
                if ((hasKeys && (!d.historical || d.recentAnnounce)) || d.sentKey) {
                    out.add(d);
                }
            } else if (hasKeys || d.sentKey) {
                out.add(d);
            }
        }
        return out;
    }

    /**
     * Called when "Confirm new devices" (or Max Protection, or peer's TAG_CONFIRM_DEVICES) changes.
     * Snapshots already-active trusted DM devices into localTrust so existing devices stay connected,
     * while any newly announced device afterwards stays PENDING until confirmed.
     */
    public static void onConfirmDevicesSettingChanged(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return;
        }
        ensureLoaded();
        List<Long> affectedDialogs = new ArrayList<>();
        synchronized (lock) {
            for (ChatState st : chats.values()) {
                if (st.uid != ownerUid || !isPrivateChat(st.dialogId)) {
                    continue;
                }
                if (dialogId > 0 && st.dialogId != dialogId) {
                    continue;
                }
                if (SpiderSecurityPrefs.effectiveConfirmNewDevices(ownerUid, st.dialogId)) {
                    snapshotActiveDmDevicesLocked(st);
                }
                st.trustDirty = true;
                affectedDialogs.add(st.dialogId);
            }
            save();
        }
        for (long d : affectedDialogs) {
            SpiderV2Manager.setConfirmNewDevices(ownerUid, d, SpiderSecurityPrefs.effectiveConfirmNewDevices(ownerUid, d));
        }
    }

    private static void snapshotActiveDmDevicesLocked(ChatState st) {
        SpiderControl.Identity me = identities.get(st.uid);
        String selfKey = me == null ? "" : me.bundle.key();
        SpiderTrust.Result prev = SpiderTrust.compute(selfKey, devices, st.vouches.values(),
                true, st.members, st.firstSeen, st.autoAccepted, st.localRejected, null);
        for (String k : prev.trusted) {
            if (k.equals(selfKey) || prev.isRejected(k) || isRemoved(st, SpiderTrust.userOf(k))) {
                continue;
            }
            if (st.told.contains(k) || isVerifiedLocked(st, k) || wasServedLocked(st, k)) {
                st.autoAccepted.add(k);
            }
        }
    }

    /** Optional local safety-code verification toggle. In A2, past DM keys are never shared automatically. */
    public static void setVerified(int account, long dialogId, String deviceKey, boolean verified) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || deviceKey == null) {
            return;
        }
        long[] ids = parseKey(deviceKey);
        byte[] ed = ids == null ? null : signingKey(uid, dialogId, ids[0], ids[1]);
        if (ed == null) {
            return;
        }
        SpiderV2Manager.setVerified(uid, dialogId, ids[0], ids[1], ed, verified);
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            if (st == null || !st.enabled) {
                return;
            }
            if (!markVerifiedLocked(st, deviceKey, ed, verified)) {
                return;
            }
            if (isPrivateChat(dialogId)) {
                st.told.add(deviceKey); // this person has just looked at it
                st.notices.remove(deviceKey);
            }
            save();
        }
    }

    /** "uid:deviceId" as two numbers, or null. */
    private static long[] parseKey(String deviceKey) {
        int colon = deviceKey == null ? -1 : deviceKey.indexOf(':');
        try {
            return colon <= 0 ? null : new long[]{Long.parseLong(deviceKey.substring(0, colon)), Long.parseLong(deviceKey.substring(colon + 1))};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Distinct user ids of devices that would lose their approval together with this one. */
    public static List<Long> wouldAlsoLose(int account, long dialogId, String deviceKey) {
        ensureLoaded();
        LinkedHashSet<Long> out = new LinkedHashSet<>();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || SpiderV2Manager.isV2Chat(uid, dialogId)) {
            return new ArrayList<>(); // on v2 every decision stands for itself
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            SpiderControl.Identity me = identities.get(uid);
            SpiderControl.Bundle target = devices.get(deviceKey);
            if (st == null || !st.enabled || me == null || target == null) {
                return new ArrayList<>();
            }
            List<SpiderControl.Vouch> all = new ArrayList<>(st.vouches.values());
            all.add(new SpiderControl.Vouch(Spidergram.wireChatId(uid, dialogId), me.bundle.userId, me.bundle.deviceId, me.bundle.ed25519, SpiderControl.VERDICT_REJECT,
                    target.userId, target.deviceId, target.hash(), SpiderKeys.now(), new byte[0]));
            HashSet<String> locRej = new HashSet<>(st.localRejected);
            locRej.add(deviceKey);
            SpiderTrust.Result now = trust(st);
            boolean dmAutoTrust = isPrivateChat(dialogId) && !SpiderSecurityPrefs.effectiveConfirmNewDevices(uid, dialogId);
            SpiderTrust.Result after = SpiderTrust.compute(me.bundle.key(), devices, all, dmAutoTrust,
                    st.members, st.firstSeen, st.autoAccepted, locRej, groupAdminsFor(st));
            for (String k : now.trusted) {
                if (!k.equals(deviceKey) && !after.isTrusted(k)) {
                    out.add(SpiderTrust.userOf(k));
                }
            }
        }
        return new ArrayList<>(out);
    }

    // ---- actions (UI thread) --------------------------------------------------------------------

    public static void enable(int account, long dialogId) {
        enable(account, dialogId, true);
    }

    private static void enable(int account, long dialogId, boolean manual) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || !Spidergram.isSupportedDialog(account, dialogId)) {
            return;
        }
        String ck = SpiderKeys.chatKey(uid, dialogId);
        SpiderControl.Identity me;
        boolean firstKey;
        boolean checkDmDeadlock = false;
        boolean legacyErased;
        long now = syncedNow(account);
        synchronized (lock) {
            me = identities.get(uid);
            if (me == null) {
                me = SpiderControl.Identity.generate(uid);
                identities.put(uid, me);
            }
            legacyErased = isLegacyV1StaticKemErasedLocked(me);
            ChatState st = chats.get(ck);
            if (st == null) {
                st = new ChatState(uid, dialogId);
                st.joinedAt = now;
                chats.put(ck, st);
            } else {
                st.enabled = true;
                if (st.joinedAt == 0) {
                    st.joinedAt = now;
                }
            }
            st.announcedAt = now;
            st.needAnnounce = false;
            st.plainOk = false;
            optedOut.remove(ck);
            devices.put(me.bundle.key(), me.bundle);
            st.members.add(me.bundle.key());
            noteFirstSeen(st, me.bundle.key(), now);
            noteJoinedLocked(st, uid, now);
            st.trustDirty = true;
            firstKey = !legacyErased && manual && !SpiderKeys.hasKeysForUid(uid, dialogId) && st.unknownSeenAt == 0
                    && !Spidergram.sawRecentSpiderTraffic(uid, dialogId, ANSWER_WINDOW) && knownOthers(st, me) == 0;
            if (!legacyErased && isPrivateChat(dialogId) && !firstKey && !SpiderKeys.hasKeysForUid(uid, dialogId)
                    && st.peerFreshAnnounceAt >= now - DM_DEADLOCK_WINDOW) {
                checkDmDeadlock = true;
            }
            recomputeAnyLocked();
            save();
        }
        SpidergramUi.clearPrompted(uid, dialogId);
        if (legacyErased && !SpiderV2Manager.isV2Chat(uid, dialogId)) {
            SpiderV2Manager.initFreshV2Chat(uid, dialogId, SpiderSecurityPrefs.effectiveConfirmNewDevices(uid, dialogId));
        }
        boolean v2 = legacyErased || SpiderV2Manager.isV2Chat(uid, dialogId);
        if (!v2) {
            send(account, dialogId, SpiderControl.announce(me, Spidergram.wireChatId(uid, dialogId), now));
        }
        boolean needEpoch = v2 ? !SpiderV2Manager.hasLiveV2Epochs(uid, dialogId) : !SpiderKeys.hasKeysForUid(uid, dialogId);
        SpiderV2Manager.sendAnnounceV2(account, uid, dialogId, needEpoch);
        if (manual) {
            SpiderKeys.setSendEnabled(uid, dialogId, true); // only the user turns on what the user has turned off
        }
        if (firstKey) {
            rotate(account, dialogId);
        } else if (checkDmDeadlock && !SpiderKeys.hasKeysForUid(uid, dialogId)) {
            scheduleDmDeadlockCheck(account, uid, dialogId);
        }
    }

    public static void disable(int account, long dialogId) {
        disable(SpiderKeys.uidOf(account), dialogId);
    }

    static void disable(long ownerUid, long dialogId) {
        if (ownerUid == 0) {
            return;
        }
        ensureLoaded();
        String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        synchronized (lock) {
            ChatState st = chats.get(ck);
            if (st != null) {
                // Keep members, vouches, verified and rejections intact in case encryption is re-enabled later.
                st.enabled = false;
            }
            optedOut.add(ck);
            dmDeadlockPending.remove(ck);
            trustAdminPending.remove(ck);
            trustAdminCooldown.remove(ck);
            recomputeAnyLocked();
            save();
        }
    }

    /** Called on account logout: wipes ONLY this account's identity, keys, marks and chat state. */
    public static void forgetAccount(long userId) {
        if (userId == 0) {
            return;
        }
        ensureLoaded();
        String prefix = userId + ":";
        synchronized (lock) {
            identities.remove(userId);
            unreadableIdentities.remove(userId);
            for (Iterator<Map.Entry<String, ChatState>> it = chats.entrySet().iterator(); it.hasNext(); ) {
                if (it.next().getValue().uid == userId) {
                    it.remove();
                }
            }
            onV2.removeIf(k -> k.startsWith(prefix));
            for (Iterator<String> it = optedOut.iterator(); it.hasNext(); ) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                }
            }
            for (Iterator<String> it = spiderSenders.keySet().iterator(); it.hasNext(); ) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                }
            }
            for (Iterator<String> it = adminCheckPending.iterator(); it.hasNext(); ) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                }
            }
            for (Iterator<String> it = trustAdminPending.iterator(); it.hasNext(); ) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                }
            }
            for (Iterator<String> it = trustAdminCooldown.keySet().iterator(); it.hasNext(); ) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                }
            }
            for (Iterator<String> it = dmDeadlockPending.iterator(); it.hasNext(); ) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                }
            }
            if (chats.isEmpty() && identities.isEmpty()) {
                devices.clear();
            }
            recomputeAnyLocked();
            save();
        }
        Utilities.globalQueue.postRunnable(SpiderAuto::flushSave);
        SpiderKeys.forgetAccount(userId);
        SpiderMarks.forgetAccount(userId);
        SpiderRoles.forgetAccount(userId);
        SpiderTransfers.forgetAccount(userId);
        SpiderChanges.forgetAccount(userId);
        SpiderForward.forgetAccount(userId);
        SpiderMedia.forgetAccount(userId);
        Spidergram.forgetAccount(userId);
        SpidergramUi.forgetAccount(userId);
        SpiderRelay.forgetAccount(userId);
        SpiderLater.forgetAccount(userId);
        SpiderCaps.forgetAccount(userId);
        SpiderGhost.forgetAccount(userId);
        SpiderGifs.forgetAccount(userId);
        SpiderBoards.forgetAccount(userId);
        SpiderNoCopy.forgetAccount(userId);
        SpiderParts.forgetAccount(userId);
        SpiderCircle.forgetAccount(userId);
        SpiderAvatars.forgetAccount(userId);
        SpiderTags.forgetAccount(userId);
        SpiderFolders.forgetAccount(userId);
        SpiderV2Manager.forgetAccount(userId);
        SpiderArchive.forgetAccount(userId);
        SpiderBackup.forgetAccount(userId);
        SpiderSecurityPrefs.forgetAccount(userId);
        SpiderMusic.forget(userId);
    }

    /** Public Ed25519 key of a known device (for A4 backup; never returns private keys). */
    static byte[] publicEd25519Of(long ownerUid, long dialogId, long userId, long deviceId) {
        byte[] ed = signingKey(ownerUid, dialogId, userId, deviceId);
        return ed == null ? null : ed.clone();
    }

    /** Restores a locally verified device mark (public key only) from an authenticated backup. */
    static void restoreVerifiedDevice(long ownerUid, long dialogId, long userId, long deviceId, byte[] ed25519Public) {
        if (ownerUid == 0 || dialogId == 0 || userId == 0 || deviceId == 0 || ed25519Public == null || ed25519Public.length == 0) {
            return;
        }
        ensureLoaded();
        String dk = userId + ":" + deviceId;
        byte[] known = signingKey(ownerUid, dialogId, userId, deviceId);
        if (known != null && !SpiderCrypto.constantTimeEquals(known, ed25519Public)) {
            return; // key mismatch: never verify a different public key
        }
        SpiderV2Manager.setVerified(ownerUid, dialogId, userId, deviceId, ed25519Public, true);
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null) {
                st = new ChatState(ownerUid, dialogId);
                chats.put(SpiderKeys.chatKey(ownerUid, dialogId), st);
            }
            markVerifiedLocked(st, dk, ed25519Public, true); // counts when a device with this very key is met
            save();
        }
    }

    /** A Spidergram message from this person was seen in this chat for this account (any thread). */
    static void noteSpiderSender(long ownerUid, long dialogId, long userId) {
        if (ownerUid == 0 || dialogId == 0 || userId <= 0 || userId == ownerUid) {
            return;
        }
        String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        boolean added;
        synchronized (lock) {
            ChatState existing = chats.get(ck);
            if (existing != null && existing.enabled) {
                return;
            }
            Set<Long> set = spiderSenders.get(ck);
            if (set == null) {
                set = new HashSet<>();
                spiderSenders.put(ck, set);
            }
            added = set.add(userId);
        }
        if (added) {
            // The open chat's history may load after the screen: try joining again.
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onSpiderSender(ownerUid, dialogId));
        }
    }

    /**
     * The chat is opened on an account that does not take part yet. If an admin of the chat uses
     * Spidergram encryption here, this device joins: it posts its public keys and waits for an
     * admin to approve it. Returns JOIN_LATER while the admin list is still loading.
     */
    public static int maybeJoin(int account, long dialogId) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || !Spidergram.isSupportedDialog(account, dialogId)) {
            return NOT_JOINED;
        }
        migrateIfNeeded(account, uid, dialogId);
        String ck = SpiderKeys.chatKey(uid, dialogId);
        List<Long> senders;
        synchronized (lock) {
            ChatState existing = chats.get(ck);
            if ((existing != null && existing.enabled) || optedOut.contains(ck)) {
                return NOT_JOINED;
            }
            Set<Long> set = spiderSenders.get(ck);
            if (set == null || set.isEmpty()) {
                return NOT_JOINED;
            }
            senders = new ArrayList<>(set);
        }
        for (Long sender : senders) {
            if (sender != null && isChatAdmin(account, dialogId, sender)) {
                enable(account, dialogId, false);
                return JOINED;
            }
        }
        if (dialogId < 0) {
            MessagesController controller = MessagesController.getInstance(account);
            TLRPC.Chat chat = controller.getChat(-dialogId);
            if (chat != null && ChatObject.isChannel(chat) && !controller.isChannelAdminsLoaded(-dialogId)) {
                controller.loadChannelAdmins(-dialogId, false);
                return JOIN_LATER;
            } else if (chat != null && !ChatObject.isChannel(chat) && !adminsKnown(account, dialogId)) {
                controller.loadFullChat(-dialogId, 0, true);
                return JOIN_LATER;
            }
        }
        return NOT_JOINED;
    }

    /** True if this person is the creator or an admin of the chat, as far as the app knows. */
    static boolean isChatAdmin(int account, long dialogId, long uid) {
        if (dialogId > 0) {
            // A private chat: both people manage it.
            return uid == dialogId || uid == SpiderKeys.uidOf(account);
        }
        try {
            MessagesController controller = MessagesController.getInstance(account);
            long chatId = -dialogId;
            TLRPC.Chat chat = controller.getChat(chatId);
            if (chat == null) {
                return false;
            }
            if (uid == SpiderKeys.uidOf(account)) {
                return chat.creator || ChatObject.hasAdminRights(chat);
            }
            TLRPC.ChannelParticipant p = controller.getAdminInChannel(uid, chatId);
            if (p instanceof TLRPC.TL_channelParticipantAdmin || p instanceof TLRPC.TL_channelParticipantCreator) {
                return true;
            }
            TLRPC.ChatFull full = controller.getChatFull(chatId);
            if (full != null && full.participants != null && full.participants.participants != null) {
                for (TLRPC.ChatParticipant cp : full.participants.participants) {
                    if (cp == null || cp.user_id != uid) {
                        continue;
                    }
                    if (cp instanceof TLRPC.TL_chatParticipantAdmin || cp instanceof TLRPC.TL_chatParticipantCreator) {
                        return true;
                    }
                    if (cp instanceof TLRPC.TL_chatChannelParticipant) {
                        TLRPC.ChannelParticipant inner = ((TLRPC.TL_chatChannelParticipant) cp).channelParticipant;
                        return inner instanceof TLRPC.TL_channelParticipantAdmin || inner instanceof TLRPC.TL_channelParticipantCreator;
                    }
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    /** True if the app already has the admin/participant list for this group cached. */
    private static boolean adminsKnown(int account, long dialogId) {
        if (dialogId >= 0) {
            return true;
        }
        try {
            MessagesController controller = MessagesController.getInstance(account);
            long chatId = -dialogId;
            TLRPC.Chat chat = controller.getChat(chatId);
            if (chat == null) {
                return false;
            }
            if (ChatObject.isChannel(chat)) {
                return controller.isChannelAdminsLoaded(chatId);
            }
            TLRPC.ChatFull full = controller.getChatFull(chatId);
            return full != null && full.participants != null && full.participants.participants != null
                    && !full.participants.participants.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /** True if a group's admin check is currently loading before deciding on held keys. */
    static boolean isCheckingAdmins(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId >= 0) {
            return false;
        }
        synchronized (lock) {
            return adminCheckPending.contains(SpiderKeys.chatKey(ownerUid, dialogId));
        }
    }

    /**
     * Approves a device: posts the signed decision and gives the device the group keys.
     * Returns null on success.
     */
    public static String approve(int account, long dialogId, String deviceKey) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) {
            return "gone";
        }
        if (SpiderV2Manager.isV2Chat(uid, dialogId)) {
            return approveOnV2(account, uid, dialogId, deviceKey);
        }
        String text;
        List<SpiderControl.Bundle> fresh;
        List<SpiderControl.Bundle> unserved = Collections.emptyList();
        boolean hadKeysBefore;
        boolean dmRotateNew = false;
        long targetUserId;
        long targetDeviceId;
        byte[] targetEd25519;
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            SpiderControl.Identity me = identities.get(uid);
            SpiderControl.Bundle target = devices.get(deviceKey);
            if (st == null || !st.enabled || me == null || target == null || deviceKey.equals(me.bundle.key())) {
                return "gone";
            }
            targetUserId = target.userId;
            targetDeviceId = target.deviceId;
            targetEd25519 = target.ed25519 == null ? null : target.ed25519.clone();
            SpiderTrust.Result trust = trust(st);
            if (trust.isRejected(deviceKey)) {
                return "rejected";
            }
            hadKeysBefore = SpiderKeys.hasKeysForUid(uid, dialogId);
            boolean sentUsKey = hasHeldFrom(st, deviceKey);
            if (!hadKeysBefore && !sentUsKey) {
                // A brand-new device without chat keys must not approve old/other devices from history.
                return "no_key";
            }
            if (!isPrivateChat(dialogId) && target.userId != uid && !sentUsKey && !isChatAdmin(account, dialogId, uid)) {
                return "admin";
            }
            byte[] raw = SpiderControl.vouchBytes(me, Spidergram.wireChatId(uid, dialogId), target, SpiderControl.VERDICT_APPROVE, SpiderKeys.now());
            SpiderControl.Vouch v = SpiderControl.parseVouch(raw);
            if (v == null) {
                return "gone";
            }
            st.vouches.put(v.id(), v);
            markVerifiedLocked(st, deviceKey, target.ed25519, true);
            if (isPrivateChat(dialogId)) {
                st.told.add(deviceKey);
                st.notices.remove(deviceKey);
                if (hadKeysBefore && st.rotatedForDevice.add(deviceKey)) {
                    dmRotateNew = true;
                }
                if (target.userId == uid && SpiderArchive.hasAnyRecords(uid)) {
                    st.historyOffers.add(deviceKey);
                }
            }
            fresh = retrust(st);
            cleanAskedKeysLocked(st);
            if (!hadKeysBefore && SpiderKeys.hasKeysForUid(uid, dialogId)) {
                unserved = collectUnservedLocked(st);
            }
            save();
            text = SpiderCodec.wrapBytes(raw);
        }
        SpidergramUi.clearPrompted(uid, dialogId);
        SpiderV2Manager.approveDevice(account, uid, dialogId, targetUserId, targetDeviceId, targetEd25519, true);
        send(account, dialogId, text);
        if (dmRotateNew) {
            rotate(account, dialogId);
        } else if (hadKeysBefore) {
            serve(uid, dialogId, fresh, false);
        }
        for (SpiderControl.Bundle b : unserved) {
            scheduleServe(uid, dialogId, b);
        }
        return null;
    }

    /** The other members take such a decision only from an admin or, in a private chat, from the two people. */
    private static String approveOnV2(int account, long uid, long dialogId, String deviceKey) {
        long[] ids = parseKey(deviceKey);
        SpiderV2Manager.PeerView target = ids == null ? null : SpiderV2Manager.peer(uid, dialogId, ids[0], ids[1]);
        if (target == null || !isAuto(uid, dialogId)) {
            return "gone";
        }
        if (target.rejected) {
            return "rejected";
        }
        boolean decidesForAll = isPrivateChat(dialogId) || isChatAdmin(account, dialogId, uid);
        if (!decidesForAll && target.userId != uid && !target.sentKey) {
            return "admin";
        }
        if (!SpiderV2Manager.approveDevice(account, uid, dialogId, target.userId, target.deviceId, target.ed25519, decidesForAll)) {
            return "not_saved";
        }
        SpiderV2Manager.setVerified(uid, dialogId, target.userId, target.deviceId, target.ed25519, true);
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            if (st != null) {
                markVerifiedLocked(st, deviceKey, target.ed25519, true);
                if (isPrivateChat(dialogId)) {
                    st.told.add(deviceKey);
                    st.notices.remove(deviceKey);
                    if (target.userId == uid && SpiderArchive.hasAnyRecords(uid)) {
                        st.historyOffers.add(deviceKey);
                    }
                }
                save();
            }
        }
        SpidergramUi.clearPrompted(uid, dialogId);
        return null;
    }

    /** False if this could not be written down. */
    private static boolean rejectOnV2(int account, long uid, long dialogId, String deviceKey) {
        long[] ids = parseKey(deviceKey);
        SpiderV2Manager.PeerView target = ids == null ? null : SpiderV2Manager.peer(uid, dialogId, ids[0], ids[1]);
        if (target == null || !isAuto(uid, dialogId)) {
            return false;
        }
        boolean decidesForAll = isPrivateChat(dialogId) || target.userId == uid || isChatAdmin(account, dialogId, uid);
        if (!SpiderV2Manager.rejectDevice(account, uid, dialogId, target.userId, target.deviceId, target.ed25519, decidesForAll)) {
            return false;
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            if (st != null) {
                markVerifiedLocked(st, deviceKey, null, false);
                st.historyOffers.remove(deviceKey);
                st.notices.remove(deviceKey);
                save();
            }
        }
        SpidergramUi.clearPrompted(uid, dialogId);
        return true;
    }

    private static boolean hasHeldFrom(ChatState st, String deviceKey) {
        for (HeldKey h : st.held) {
            if (deviceKey.equals(h.from)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rejects a device for good and changes the group key at once (or locally if non-admin in a group).
     * Returns false if this could not be written down, so that it has to be pressed again.
     */
    public static boolean reject(int account, long dialogId, String deviceKey) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) {
            return false;
        }
        if (SpiderV2Manager.isV2Chat(uid, dialogId)) {
            return rejectOnV2(account, uid, dialogId, deviceKey);
        }
        String text = null;
        boolean lost = false;
        boolean broadcast = false;
        long targetUserId;
        long targetDeviceId;
        byte[] targetEd25519;
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            SpiderControl.Identity me = identities.get(uid);
            SpiderControl.Bundle target = devices.get(deviceKey);
            if (st == null || !st.enabled || me == null || target == null || deviceKey.equals(me.bundle.key())) {
                return true; // nothing to do
            }
            targetUserId = target.userId;
            targetDeviceId = target.deviceId;
            targetEd25519 = target.ed25519 == null ? null : target.ed25519.clone();
            boolean hasKeys = SpiderKeys.hasKeysForUid(uid, dialogId);
            boolean sentUsKey = hasHeldFrom(st, deviceKey);
            boolean isAutoAcc = st.autoAccepted.contains(deviceKey);
            if (!hasKeys && !sentUsKey) {
                return true; // nothing to do
            }
            boolean dm = isPrivateChat(dialogId);
            boolean isOwn = target.userId == uid;
            boolean isAdmin = !dm && isChatAdmin(account, dialogId, uid);
            if (!dm && !isAdmin && !isOwn && !sentUsKey && !isAutoAcc) {
                return true; // nothing to do
            }
            SpiderTrust.Result before = trust(st);
            broadcast = dm || isAdmin || isOwn;
            if (broadcast) {
                byte[] raw = SpiderControl.vouchBytes(me, Spidergram.wireChatId(uid, dialogId), target, SpiderControl.VERDICT_REJECT, SpiderKeys.now());
                SpiderControl.Vouch v = SpiderControl.parseVouch(raw);
                if (v == null) {
                    return true; // nothing to do
                }
                st.vouches.put(v.id(), v);
                text = SpiderCodec.wrapBytes(raw);
            } else {
                // Non-admin rejecting a held key or auto-accepted admin: keep rejection local so it never disrupts the group.
                st.localRejected.add(deviceKey);
            }
            st.autoAccepted.remove(deviceKey);
            retrust(st);
            SpiderTrust.Result after = trust(st);
            for (String k : before.trusted) {
                lost |= !after.isTrusted(k);
            }
            save();
        }
        SpidergramUi.clearPrompted(uid, dialogId);
        SpiderV2Manager.rejectDevice(account, uid, dialogId, targetUserId, targetDeviceId, targetEd25519, broadcast);
        if (text != null) {
            send(account, dialogId, text);
        }
        if (broadcast && lost && SpiderKeys.hasKeysForUid(uid, dialogId)) {
            rotate(account, dialogId);
        }
        return true;
    }

    /** B5: disables a device silent >10 days blocking v1 -> v2 upgrade (broadcasts reject & updates v2 engine). */
    public static void disableSilentDevice(int account, long dialogId, String deviceKey) {
        if (deviceKey == null) {
            return;
        }
        reject(account, dialogId, deviceKey);
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) {
            return;
        }
        int colon = deviceKey.indexOf(':');
        if (colon > 0) {
            try {
                long targetUid = Long.parseLong(deviceKey.substring(0, colon));
                long targetDid = Long.parseLong(deviceKey.substring(colon + 1));
                SpiderControl.Bundle b = pinned(targetUid, targetDid);
                boolean canBroadcast = isPrivateChat(dialogId) || targetUid == uid || isChatAdmin(account, dialogId, uid);
                SpiderV2Manager.rejectDevice(account, uid, dialogId, targetUid, targetDid, b == null ? null : b.ed25519, canBroadcast);
            } catch (NumberFormatException ignore) {
            }
        }
        AndroidUtilities.runOnUIThread(() -> SpiderEncryptionActivity.onStateChanged(uid, dialogId));
    }

    /** Called when a chat is opened: check held admin keys, serve unserved devices, see whether to ask for a key or to change it. */
    public static void onChatOpened(int account, long dialogId) {
        long uid = SpiderKeys.uidOf(account);
        if (uid != 0 && SpiderKeys.hasAny(uid)) {
            SpiderArchive.scheduleBackfill(account);
        }
        if (uid == 0 || !isAuto(uid, dialogId)) {
            return;
        }
        SpiderV2Manager.onChatOpened(account, uid, dialogId);
        if (SpiderV2Manager.isV2Chat(uid, dialogId)) {
            return; // v2 handles epoch rotation, announcements, and key sync natively
        }
        long settleIn = 0;
        boolean keysAdded = false;
        boolean needAdminsRetry = false;
        boolean checkDmDeadlock = false;
        List<SpiderControl.Bundle> unserved = Collections.emptyList();
        boolean newIdentity = false;
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            SpiderControl.Identity me = identities.get(uid);
            if (me == null) {
                me = retryIdentityLocked(uid);
                newIdentity = me == null && !unreadableIdentities.containsKey(uid);
            }
            if (st == null || !st.enabled || st.uid != uid) {
                return;
            }
        }
        if (newIdentity) {
            // The keys of this device are gone for good (its Keystore was reset): it joins again as a new one.
            enable(account, dialogId, false);
            return;
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            SpiderControl.Identity me = identities.get(uid);
            if (st == null || !st.enabled || st.uid != uid || me == null) {
                return;
            }
            if (!isPrivateChat(dialogId) && adminsKnown(account, dialogId)) {
                st.trustDirty = true;
            }
            int keysBefore = SpiderKeys.keys(uid, dialogId).size();
            if (!isPrivateChat(dialogId) && !st.held.isEmpty()) {
                if (tryAutoAcceptHeldLocked(account, st)) {
                    cleanAskedKeysLocked(st);
                    save();
                    keysAdded = SpiderKeys.keys(uid, dialogId).size() > keysBefore;
                }
                if (!st.held.isEmpty() && !adminsKnown(account, dialogId) && hasAutoAcceptEligibleHeldLocked(st)) {
                    needAdminsRetry = true;
                }
            }
            List<SpiderKeys.Key> keys = SpiderKeys.keys(uid, dialogId);
            long now = SpiderKeys.now();
            boolean changed = false;
            for (Iterator<HeldKey> it = st.held.iterator(); it.hasNext(); ) {
                HeldKey h = it.next();
                if (h.created > 0 && h.created < now - SpiderKeys.KEEP_SECONDS) {
                    it.remove();
                    changed = true;
                }
            }
            if (cleanAskedKeysLocked(st)) {
                changed = true;
            }
            if (st.rotate && keyChangedLocked(st)) {
                st.rotate = false;
                st.rotateSince = 0;
                changed = true;
            }
            boolean ask = asksForKeyLocked(st);
            boolean change = changesKeyLocked(st);
            if (ask || change) {
                if (settling.add(SpiderKeys.chatKey(uid, dialogId))) {
                    settleIn = ask ? keys.isEmpty() ? SETTLE_KEYLESS_MS : SETTLE_MS : changeDelay(account, dialogId, uid);
                }
            }
            if (!keys.isEmpty() && !change) {
                unserved = collectUnservedLocked(st);
            }
            if (isPrivateChat(dialogId) && keys.isEmpty() && st.announcedAt > 0
                    && st.peerFreshAnnounceAt >= st.announcedAt - DM_DEADLOCK_WINDOW) {
                checkDmDeadlock = true;
            }
            if (changed) {
                save();
            }
        }
        if (keysAdded) {
            SpidergramUi.onKeysChanged(uid, dialogId);
        }
        if (needAdminsRetry) {
            loadAdminsAndRetryHeld(account, uid, dialogId);
        }
        if (settleIn > 0) {
            AndroidUtilities.runOnUIThread(() -> settle(uid, dialogId, 0), settleIn);
        }
        for (SpiderControl.Bundle b : unserved) {
            scheduleServe(uid, dialogId, b);
        }
        if (checkDmDeadlock) {
            scheduleDmDeadlockCheck(account, uid, dialogId);
        }
    }

    /** Caller holds {@link #lock}. No key, or messages under one this device does not have. */
    private static boolean asksForKeyLocked(ChatState st) {
        return (st.needAnnounce || !SpiderKeys.hasKeysForUid(st.uid, st.dialogId)) && SpiderKeys.now() - st.announcedAt > REANNOUNCE_GAP;
    }

    /** Caller holds {@link #lock}. The key is a week old, or somebody who is out knows it. */
    private static boolean changesKeyLocked(ChatState st) {
        List<SpiderKeys.Key> keys = SpiderKeys.keys(st.uid, st.dialogId);
        if (keys.isEmpty()) {
            return false;
        }
        return st.rotate && !keyChangedLocked(st) || SpiderKeys.now() - keys.get(0).created > ROTATE_AFTER;
    }

    /** Several people may open the chat in the same minute: one of them changes the key, admins first. */
    private static long changeDelay(int account, long dialogId, long uid) {
        return isPrivateChat(dialogId) || isChatAdmin(account, dialogId, uid) ? SETTLE_MS + jitter.nextInt(3000) : 3 * SETTLE_MS + jitter.nextInt(9000);
    }

    private static boolean isCatchingUp(int account) {
        try {
            return ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateConnected;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * A moment after a chat was opened: asks for a missing key and changes an old one, unless what came in
     * the meantime has made it unnecessary. Doing it at once meant one more key, and answers to a question
     * nobody had to ask, whenever another phone had been first.
     */
    private static void settle(final long ownerUid, final long dialogId, final int attempt) {
        final int account = accountFor(ownerUid);
        final String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        if (account >= 0 && attempt < SETTLE_TRIES && isCatchingUp(account)) {
            AndroidUtilities.runOnUIThread(() -> settle(ownerUid, dialogId, attempt + 1), SETTLE_AGAIN_MS);
            return;
        }
        String announce = null;
        boolean rotate = false;
        long changeIn = 0;
        boolean checkDmDeadlock = false;
        List<SpiderControl.Bundle> unserved = Collections.emptyList();
        synchronized (lock) {
            settling.remove(ck);
            ChatState st = chats.get(ck);
            SpiderControl.Identity me = identities.get(ownerUid);
            if (account < 0 || st == null || !st.enabled || me == null) {
                return;
            }
            if (st.onV2 || isLegacyV1StaticKemErasedLocked(me)) {
                return;
            }
            boolean changed = cleanAskedKeysLocked(st);
            if (asksForKeyLocked(st)) {
                long now = syncedNow(account);
                st.announcedAt = now;
                st.needAnnounce = false;
                announce = SpiderControl.announce(me, Spidergram.wireChatId(ownerUid, dialogId), now);
                changed = true;
            }
            if (st.rotate && keyChangedLocked(st)) {
                st.rotate = false;
                st.rotateSince = 0;
                changed = true;
            }
            if (changesKeyLocked(st)) {
                if (announce != null) {
                    settling.add(ck);
                    changeIn = (st.rotate ? SETTLE_ANSWER_OUT_MS : SETTLE_ANSWER_MS) + changeDelay(account, dialogId, ownerUid);
                } else {
                    rotate = true;
                }
            } else {
                unserved = collectUnservedLocked(st);
            }
            if (isPrivateChat(dialogId) && !SpiderKeys.hasKeysForUid(ownerUid, dialogId) && st.announcedAt > 0
                    && st.peerFreshAnnounceAt >= st.announcedAt - DM_DEADLOCK_WINDOW) {
                checkDmDeadlock = true;
            }
            if (changed) {
                save();
            }
        }
        if (announce != null) {
            send(account, dialogId, announce);
        }
        if (rotate) {
            rotate(account, dialogId);
        } else if (changeIn > 0) {
            AndroidUtilities.runOnUIThread(() -> settle(ownerUid, dialogId, 0), changeIn);
        }
        for (SpiderControl.Bundle b : unserved) {
            scheduleServe(ownerUid, dialogId, b);
        }
        if (checkDmDeadlock) {
            scheduleDmDeadlockCheck(account, ownerUid, dialogId);
        }
    }

    /** Caller holds {@link #lock}. True if the key was changed after the event that asked for it, and nobody who is out knows it. */
    private static boolean keyChangedLocked(ChatState st) {
        List<SpiderKeys.Key> keys = SpiderKeys.keys(st.uid, st.dialogId);
        if (keys.isEmpty() || st.rotateSince <= 0) {
            return false;
        }
        SpiderKeys.Key newest = keys.get(0);
        if (newest.created + CLOCK_TOLERANCE < st.rotateSince) {
            return false;
        }
        // "created" is by its maker's clock, hence the tolerance. When it was handed out is Telegram's time, like that of the event.
        String prefix = newest.keyId + ":";
        for (Map.Entry<String, Long> e : st.served.entrySet()) {
            if (e.getValue() > 1 && e.getValue() < st.rotateSince && e.getKey().startsWith(prefix)) {
                return false;
            }
        }
        return !knownOutsideLocked(st, newest.keyId);
    }

    /**
     * Somebody who knows the key has just left: it is changed by the first phone that is awake (admins
     * first), not when somebody opens the chat. The others see the new key and leave it at that.
     */
    private static void scheduleRotate(final long ownerUid, final long dialogId) {
        final int account = accountFor(ownerUid);
        if (account < 0) {
            return;
        }
        long delay = isChatAdmin(account, dialogId, ownerUid) ? 2000 + jitter.nextInt(10_000) : 15_000 + jitter.nextInt(25_000);
        AndroidUtilities.runOnUIThread(() -> rotateIfStillNeeded(account, ownerUid, dialogId, 0), delay);
    }

    private static void rotateIfStillNeeded(final int account, final long ownerUid, final long dialogId, final int attempt) {
        if (attempt < SETTLE_TRIES && isCatchingUp(account)) {
            // The new key of another phone may be in what is still on the way.
            AndroidUtilities.runOnUIThread(() -> rotateIfStillNeeded(account, ownerUid, dialogId, attempt + 1), SETTLE_AGAIN_MS);
            return;
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled || !st.rotate) {
                return;
            }
            if (keyChangedLocked(st)) {
                st.rotate = false;
                st.rotateSince = 0;
                save();
                return;
            }
        }
        rotate(account, dialogId);
    }

    /** New group key, sent to every trusted device of the current members. */
    public static void rotate(int account, long dialogId) {
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) {
            return;
        }
        if (SpiderV2Manager.isV2Chat(uid, dialogId)) {
            SpiderV2Manager.rotateEpoch(account, uid, dialogId, true, null);
            return;
        }
        if (isLegacyV1StaticKemErased(uid)) {
            return;
        }
        List<String> texts;
        List<SpiderControl.Bundle> recipients;
        int keyId;
        long servedTs = syncedNow(account);
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            SpiderControl.Identity me = identities.get(uid);
            if (st == null || !st.enabled || me == null) {
                return;
            }
            if (anyInDoubt(st)) { // it is made as soon as the server has said who is in the group
                st.rotate = true;
                st.rotateSince = Math.max(st.rotateSince, 1);
                save();
                return;
            }
            SpiderKeys.Key key = SpiderKeys.generate(uid, dialogId, servedTs);
            if (key == null) {
                return;
            }
            keyId = key.keyId;
            st.issuers.put(keyId, me.bundle.key());
            onKeyReceivedLocked(st, key.keyId);
            recipients = keyHolders(st, me);
            HashSet<Long> current = participants(account, dialogId);
            if (current != null) {
                for (Iterator<SpiderControl.Bundle> it = recipients.iterator(); it.hasNext(); ) {
                    if (!current.contains(it.next().userId)) {
                        it.remove();
                    }
                }
            }
            long wireId = Spidergram.wireChatId(uid, dialogId);
            texts = recipients.isEmpty() ? new ArrayList<String>() : SpiderControl.keys(me, wireId, key.created, key.secret, key.keyId, recipients);
            st.rotate = false;
            st.rotateSince = 0;
            save();
        }
        boolean allSent = !texts.isEmpty();
        for (String t : texts) {
            if (!send(account, dialogId, t)) {
                allSent = false;
            }
        }
        if (allSent && !recipients.isEmpty()) {
            synchronized (lock) {
                ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
                if (st != null) {
                    for (SpiderControl.Bundle b : recipients) {
                        markServed(st, servedKey(keyId, b), servedTs);
                    }
                    save();
                }
            }
        }
    }

    // ---- incoming (deserializer threads) --------------------------------------------------------

    /** Handles a key-exchange message; returns the text to show instead, or null to leave it. */
    static String onControl(long ownerUid, TLRPC.Message message, long dialogId, long senderId) {
        return onControl(ownerUid, message, dialogId, senderId, false, null);
    }

    private static String onControl(long ownerUid, TLRPC.Message message, long dialogId, long senderId, boolean fromRelay, byte[] sourceRelayKey) {
        byte[] raw = SpiderCodec.unwrapBytes(message.message);
        if (ownerUid == 0 || raw == null || raw.length < 2 || !hasAny()) {
            return null;
        }
        if (raw[0] == SpiderCodec.CONTROL && (raw[1] == SpiderV2Codec.TYPE_ANNOUNCE_V2
                || raw[1] == SpiderV2Codec.TYPE_KEYS_V2
                || raw[1] == SpiderV2Codec.TYPE_VOUCH_V2
                || raw[1] == SpiderV2Codec.TYPE_MEMBERS_V2)) {
            if (!isAuto(ownerUid, dialogId)) {
                return null;
            }
            long effectiveDate = Math.max(message.date, message.edit_date);
            int acc = accountFor(ownerUid);
            return SpiderV2Manager.onControlV2(acc, ownerUid, dialogId, senderId, message.message, effectiveDate, fromRelay, sourceRelayKey);
        }
        String shown = null;
        boolean prompt = false;
        boolean needAdminsRetry = false;
        boolean checkDmDeadlock = false;
        boolean dmRotateNow = false;
        int dmRotateAccount = -1;
        int retryAccount = -1;
        boolean notices = false;
        List<SpiderControl.Bundle> fresh = Collections.emptyList();
        List<SpiderControl.Bundle> unservedAfterKey = Collections.emptyList();
        SpiderControl.Bundle directServe = null;
        final int keysBefore = SpiderKeys.keys(ownerUid, dialogId).size();
        final long wireId = Spidergram.wireChatId(ownerUid, dialogId);
        final boolean dm = isPrivateChat(dialogId);
        final long effectiveDatePre = Math.max(message.date, message.edit_date);
        final long effectiveSenderPre = senderId > 0 ? senderId : (dm && !message.out ? dialogId : 0L);
        final boolean allowLegacyPeerWarn = (raw[1] == SpiderControl.TYPE_ANNOUNCE || raw[1] == SpiderControl.TYPE_KEYS)
                && SpiderV2Manager.shouldWarnLegacyV1Peer(ownerUid, dialogId, effectiveSenderPre, effectiveDatePre);
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled) {
                return null;
            }
            SpiderControl.Identity me = identities.get(st.uid);
            boolean legacyErased = isLegacyV1StaticKemErasedLocked(me);
            long now = SpiderKeys.now();
            // Edited messages keep their original message.date in Telegram: use max(date, edit_date) so an admin
            // cannot edit a pre-join message into a new device's ANNOUNCE/KEYS to backdate firstSeen.
            long effectiveDate = Math.max(message.date, message.edit_date);
            int account = accountFor(st.uid);
            int gate = gateLocked(st, raw, senderId, fromRelay, effectiveDate);
            if (gate == GATE_WAIT) {
                if (!SpiderV2Manager.hold(ownerUid, dialogId, senderId, message.message, effectiveDate, fromRelay, sourceRelayKey)) {
                    if (fromRelay) {
                        throw new IllegalStateException("a key packet could not be written down");
                    }
                    return null;
                }
                SpiderV2Manager.lookAgain(account, ownerUid, dialogId); // the server is asked there
                return SpiderStrings.CONTROL_KEYS_V2;
            } else if (gate == GATE_SHUT) {
                SpiderControl.Vouch v = fromRelay || raw[1] != SpiderControl.TYPE_VOUCH ? null : SpiderControl.parseVouch(raw);
                if (v != null && v.approves() && st.vouches.remove(v.id()) != null) {
                    // The mailbox had brought the same and could not tell how old it is.
                    retrust(st);
                    st.rotate = true;
                    st.rotateSince = Math.max(st.rotateSince, now);
                    save();
                }
                return SpiderStrings.CONTROL_KEYS_V2;
            }
            if (raw[1] == SpiderControl.TYPE_ANNOUNCE) {
                SpiderControl.Announce a = SpiderControl.parseAnnounce(raw);
                if (a == null || a.chatId != wireId) {
                    return SpiderStrings.CONTROL_FORGED;
                }
                String senderErr = validateSenderLocked(account, dialogId, a.bundle.userId, a.bundle.deviceId, a.bundle.ed25519, senderId, fromRelay);
                if (senderErr != null) {
                    return senderErr;
                }
                if (!pin(a.bundle)) {
                    return SpiderStrings.CONTROL_KEY_CHANGED;
                }
                String k = a.bundle.key();
                boolean mine = me != null && k.equals(me.bundle.key());
                if (legacyErased) {
                    if (!mine && a.bundle.userId != ownerUid && allowLegacyPeerWarn) {
                        st.peerNeedsUpdateForV2 = true;
                        save();
                        shown = SpiderStrings.LEGACY_V1_PEER_UPDATE;
                    } else {
                        shown = mine ? SpiderStrings.CONTROL_ANNOUNCE_SELF
                                : String.format(dm ? SpiderStrings.CONTROL_ANNOUNCE_DM : SpiderStrings.CONTROL_ANNOUNCE, a.bundle.code());
                    }
                } else {
                boolean wasKnownMember = st.members.contains(k);
                if (wasKnownMember && !st.firstSeen.containsKey(k)) {
                    st.firstSeen.put(k, 1L);
                }
                st.members.add(k);
                // Backup-channel item.date is sender-chosen: never let it backdate firstSeen seniority before local now,
                // but keep the real announce timestamp (clamped to now) for wantedAfter so late relay reads never re-serve keys.
                long firstSeenDate = fromRelay ? now : (effectiveDate > 0 ? effectiveDate : now);
                long rawAnnDate = effectiveDate > 0 ? effectiveDate : (a.created > 0 ? a.created : now);
                if (a.created > 0) {
                    // An old one sent once more by somebody else does not bring back who has left, and asks for no keys.
                    rawAnnDate = Math.min(rawAnnDate, a.created + ANNOUNCE_DELAY);
                }
                long announceDate = fromRelay ? Math.min(rawAnnDate, now) : Math.min(rawAnnDate, now + CLOCK_SKEW);
                noteFirstSeen(st, k, firstSeenDate);
                fresh = retrust(st);
                if (!dm && !fromRelay && hasHeldFrom(st, k)) {
                    SpiderTrust.Result tNow = trust(st);
                    if (!tNow.isTrusted(k) && !tNow.isRejected(k) && !tNow.ownerHasOtherTrusted(k) && mayAutoAcceptAdminLocked(st, k)) {
                        if (account >= 0 && isChatAdmin(account, dialogId, a.bundle.userId)) {
                            st.autoAccepted.add(k);
                            List<SpiderControl.Bundle> more = retrust(st);
                            if (!more.isEmpty()) {
                                if (fresh.isEmpty()) {
                                    fresh = more;
                                } else {
                                    List<SpiderControl.Bundle> merged = new ArrayList<>(fresh);
                                    for (SpiderControl.Bundle mb : more) {
                                        if (!containsBundle(merged, mb.key())) {
                                            merged.add(mb);
                                        }
                                    }
                                    fresh = merged;
                                }
                            }
                            cleanAskedKeysLocked(st);
                            if (keysBefore == 0 && SpiderKeys.hasKeysForUid(ownerUid, dialogId)) {
                                unservedAfterKey = collectUnservedLocked(st);
                            }
                        } else if (account >= 0 && !adminsKnown(account, dialogId)) {
                            needAdminsRetry = true;
                            retryAccount = account;
                        }
                    }
                }
                SpiderTrust.Result trust = trust(st);
                boolean isHistorical = isHistoricalDevice(st, k);
                boolean isRecent = !fromRelay && announceDate > now - ANSWER_WINDOW;
                boolean dmConfirmOn = dm && SpiderSecurityPrefs.effectiveConfirmNewDevices(ownerUid, dialogId);
                // It asks for a key now, or came while this phone was in the chat (not just an old message being read).
                boolean newDevice = dm && !mine && trust.isTrusted(k) && (announceDate > now - ANSWER_WINDOW || !isHistorical)
                        && (noteDmDeviceLocked(st, k) || st.notices.contains(k));
                if (!mine && !trust.isRejected(k) && announceDate > now - ANSWER_WINDOW) {
                    noteWanted(st, k, announceDate);
                }
                if (dm && !mine && !trust.isRejected(k) && isRecent && a.bundle.userId == st.uid
                        && SpiderArchive.hasAnyRecords(ownerUid)) {
                    st.historyOffers.add(k);
                }
                if (!mine && trust.isTrusted(k) && announceDate > now - ANSWER_WINDOW) {
                    if (dm && !fromRelay && keysBefore > 0 && !st.rotatedForDevice.contains(k)) {
                        // A2: new DM device immediately triggers key rotation (never receives old chat keys).
                        pruneDmRotationsLocked(st, now);
                        if (st.dmNewDeviceRotations.size() < MAX_DM_NEW_DEVICE_ROTATIONS_PER_DAY) {
                            st.rotatedForDevice.add(k);
                            st.dmNewDeviceRotations.add(now);
                            st.told.add(k);
                            dmRotateNow = true;
                            dmRotateAccount = account;
                        }
                        // If daily cap reached, do NOT auto-rotate and do NOT auto-serve old key.
                    } else if (me != null && !containsBundle(fresh, k)) {
                        directServe = a.bundle;
                    }
                }
                if (!mine && dm && announceDate > now - DM_DEADLOCK_WINDOW && !trust.isRejected(k) && !dmConfirmOn) {
                    if (announceDate > st.peerFreshAnnounceAt) {
                        st.peerFreshAnnounceAt = announceDate;
                    }
                    if (!SpiderKeys.hasKeysForUid(ownerUid, dialogId)) {
                        checkDmDeadlock = true;
                        retryAccount = account;
                    }
                }
                save();
                if (mine) {
                    shown = SpiderStrings.CONTROL_ANNOUNCE_SELF;
                } else if (trust.isRejected(k)) {
                    shown = String.format(SpiderStrings.CONTROL_ANNOUNCE_REJECTED, a.bundle.code());
                } else if (trust.isTrusted(k)) {
                    if (dm) {
                        if (newDevice) {
                            shown = String.format(a.bundle.userId == st.uid ? SpiderStrings.CONTROL_ANNOUNCE_MY_ACCOUNT_DM : SpiderStrings.CONTROL_ANNOUNCE_DM_NEW, a.bundle.code());
                        } else if (a.bundle.userId == st.uid && isHistorical) {
                            shown = String.format(SpiderStrings.CONTROL_ANNOUNCE_OLD_MY_ACCOUNT, a.bundle.code());
                        } else {
                            shown = String.format(SpiderStrings.CONTROL_ANNOUNCE_DM, a.bundle.code());
                        }
                    } else {
                        shown = String.format(SpiderStrings.CONTROL_ANNOUNCE, a.bundle.code());
                    }
                } else {
                    // Only pop up a prompt when THIS device already holds chat keys and the announce is recent & newer than our join.
                    prompt = isRecent && !isHistorical && SpiderKeys.hasKeysForUid(ownerUid, dialogId);
                    if (a.bundle.userId == st.uid && isHistorical) {
                        shown = String.format(SpiderStrings.CONTROL_ANNOUNCE_OLD_MY_ACCOUNT, a.bundle.code());
                    } else {
                        shown = String.format(a.bundle.userId == st.uid ? SpiderStrings.CONTROL_ANNOUNCE_MY_ACCOUNT : SpiderStrings.CONTROL_ANNOUNCE_PENDING, a.bundle.code());
                    }
                }
                }
            } else if (raw[1] == SpiderControl.TYPE_KEYS) {
                SpiderControl.Keys k = SpiderControl.parseKeys(raw, me);
                if (k == null || k.chatId != wireId) {
                    return SpiderStrings.CONTROL_FORGED;
                }
                String senderErr = validateSenderLocked(account, dialogId, k.sender.userId, k.sender.deviceId, k.sender.ed25519, senderId, fromRelay);
                if (senderErr != null) {
                    return senderErr;
                }
                if (!pin(k.sender)) {
                    return SpiderStrings.CONTROL_KEY_CHANGED;
                }
                String from = k.sender.key();
                boolean fromMe = me != null && from.equals(me.bundle.key());
                if (legacyErased) {
                    if (!fromMe && k.sender.userId != ownerUid && allowLegacyPeerWarn) {
                        st.peerNeedsUpdateForV2 = true;
                        save();
                        shown = SpiderStrings.LEGACY_V1_PEER_UPDATE;
                    } else {
                        shown = String.format(dm ? SpiderStrings.CONTROL_KEYS_DM : SpiderStrings.CONTROL_KEYS, k.recipients.size());
                    }
                } else {
                if (st.members.contains(from) && !st.firstSeen.containsKey(from)) {
                    st.firstSeen.put(from, 1L);
                }
                st.members.add(from);
                long keyMsgDate = effectiveDate > 0 ? Math.min(effectiveDate, now + CLOCK_SKEW) : now;
                if (fromRelay) {
                    keyMsgDate = Math.min(keyMsgDate, now);
                }
                noteFirstSeen(st, from, fromRelay ? now : keyMsgDate);
                fresh = retrust(st);
                SpiderTrust.Result trust = trust(st);
                boolean trusted = fromMe || trust.isTrusted(from);
                // A5 DM deadlock recovery (all old own devices lost while confirmNewDevices is active):
                // if this fresh device has NO chat keys yet and announced in this DM, accept KEYS from the peer.
                if (!trusted && !fromMe && dm && k.secretForMe != null && !trust.isRejected(from)
                        && keysBefore == 0 && st.announcedAt > 0 && k.sender.userId == dialogId) {
                    st.autoAccepted.add(from);
                    st.told.add(from);
                    retrust(st);
                    trust = trust(st);
                    trusted = trust.isTrusted(from);
                }
                // Group admin TOFU: while keyless (Variant B) auto-accept a non-rejected admin; once keys are
                // already held, only auto-accept an admin device seen in Telegram history before this phone joined
                // that has proved to hold a key of this chat (see mayAutoAcceptAdminLocked). Never auto-accept when
                // the admin already has another trusted device.
                if (!trusted && !fromMe && k.secretForMe != null && !trust.isRejected(from)
                        && !dm && !trust.ownerHasOtherTrusted(from) && mayAutoAcceptAdminLocked(st, from)) {
                    if (account >= 0 && isChatAdmin(account, dialogId, k.sender.userId)) {
                        st.autoAccepted.add(from);
                        retrust(st);
                        trust = trust(st);
                        trusted = trust.isTrusted(from);
                    } else if (account >= 0 && !adminsKnown(account, dialogId)) {
                        needAdminsRetry = true;
                        retryAccount = account;
                    }
                } else if (!trusted && !fromMe && k.secretForMe != null && !trust.isRejected(from) && account >= 0
                        && !trust.ownerHasOtherTrusted(from) && awaitsProofLocked(st, from)) {
                    // Its proof may be in the mailbox: look there for a moment before asking the person.
                    needAdminsRetry = true;
                    retryAccount = account;
                }
                // Private chats take it as it is, but nobody new takes part without this person hearing about it.
                boolean newSender = dm && !fromMe && trusted && (k.secretForMe != null || keyMsgDate > now - ANSWER_WINDOW)
                        && (noteDmDeviceLocked(st, from) || st.notices.contains(from));
                // Only record served entries from trusted, non-rejected senders so untrusted packets cannot suppress serving.
                if (trusted && !trust.isRejected(from)) {
                    markServed(st, servedKey(k.epochKeyId, k.sender), keyMsgDate);
                    for (long[] r : k.recipients) {
                        markServed(st, k.epochKeyId + ":" + r[0] + ":" + r[1], keyMsgDate);
                    }
                }
                if (!fromMe && trusted && me != null && keysBefore > 0 && keyMsgDate > now - ANSWER_WINDOW) {
                    // The sender may lack our newer key (two keys made at once): offer ours too.
                    directServe = k.sender;
                }
                boolean received = false;
                boolean receivedHistory = false;
                boolean held = false;
                boolean duplicateHeld = false;
                if (k.secretForMe != null) {
                    // Not newer than the message it came in, also when that is read much later.
                    long created = Math.min(k.epochCreated, (fromRelay ? now : keyMsgDate) + CLOCK_SKEW);
                    if (trusted) {
                        boolean alreadyHad = SpiderKeys.byId(ownerUid, k.epochKeyId) != null;
                        SpiderKeys.Key key = SpiderKeys.addEpoch(ownerUid, dialogId, k.secretForMe, created);
                        if (key != null && key.keyId == k.epochKeyId) {
                            if (!alreadyHad) {
                                st.issuers.put(key.keyId, from);
                            }
                            // A5: if we require device confirmation in this DM and peer (e.g. older build)
                            // shared this epoch with an unconfirmed recipient, keep it read-only and rotate once.
                            if (dm && !fromMe && SpiderSecurityPrefs.myConfirmNewDevices(ownerUid, dialogId)) {
                                String selfK = me == null ? "" : me.bundle.key();
                                boolean hasUnconfirmed = false;
                                boolean needCleanRotate = false;
                                for (long[] r : k.recipients) {
                                    String rk = r[0] + ":" + r[1];
                                    if (!rk.equals(selfK) && !rk.equals(from) && !trust.isTrusted(rk)) {
                                        hasUnconfirmed = true;
                                        if (st.rotatedForUnconfirmed.add(rk)) {
                                            needCleanRotate = true;
                                        }
                                    }
                                }
                                if (hasUnconfirmed) {
                                    SpiderKeys.markReadOnlyForSending(ownerUid, key.keyId);
                                    st.peerOutdatedConfirmWarning = true;
                                    if (needCleanRotate && account >= 0) {
                                        dmRotateNow = true;
                                        dmRotateAccount = account;
                                    }
                                }
                            }
                            onKeyReceivedLocked(st, key.keyId);
                            demoteOutsidersLocked(st);
                            if (!alreadyHad) {
                                received = true;
                                List<SpiderKeys.Key> cur = SpiderKeys.keys(ownerUid, dialogId);
                                receivedHistory = keysBefore > 0 && !cur.isEmpty() && cur.get(0).keyId != key.keyId;
                            }
                        }
                    } else if (!trust.isRejected(from)) {
                        duplicateHeld = hasHeldFrom(st, from);
                        hold(st, new HeldKey(from, k.secretForMe, created));
                        held = true;
                        prompt = !duplicateHeld && !needAdminsRetry;
                    }
                }
                if (keysBefore == 0 && SpiderKeys.hasKeysForUid(ownerUid, dialogId)) {
                    cleanAskedKeysLocked(st);
                    unservedAfterKey = collectUnservedLocked(st);
                }
                save();
                if (newSender) {
                    shown = String.format(k.sender.userId == st.uid ? SpiderStrings.CONTROL_KEYS_NEW_MY_DEVICE_DM : SpiderStrings.CONTROL_KEYS_NEW_DEVICE_DM, k.sender.code());
                } else if (receivedHistory) {
                    shown = dm ? SpiderStrings.CONTROL_KEYS_HISTORY_DM : SpiderStrings.CONTROL_KEYS_HISTORY;
                } else if (received) {
                    shown = dm ? SpiderStrings.CONTROL_KEYS_MINE_DM : SpiderStrings.CONTROL_KEYS_MINE;
                } else if (held && needAdminsRetry) {
                    // Leave raw ciphertext in storage until the async admin check resolves (usually <1.5s),
                    // so we do not permanently save a false "confirm sender" line for an auto-accepted admin.
                    shown = null;
                } else if (held && duplicateHeld) {
                    shown = SpiderStrings.CONTROL_KEYS_HELD_EXTRA;
                } else if (held) {
                    shown = String.format(SpiderStrings.CONTROL_KEYS_HELD, name(account, k.sender.userId));
                } else {
                    shown = String.format(dm ? SpiderStrings.CONTROL_KEYS_DM : SpiderStrings.CONTROL_KEYS, k.recipients.size());
                }
                }
            } else if (raw[1] == SpiderControl.TYPE_VOUCH) {
                SpiderControl.Vouch v = SpiderControl.parseVouch(raw);
                if (v == null || v.chatId != wireId) {
                    return SpiderStrings.CONTROL_FORGED;
                }
                String senderErr = validateSenderLocked(account, dialogId, v.userId, v.deviceId, v.ed25519, senderId, fromRelay);
                if (senderErr != null) {
                    return senderErr;
                }
                SpiderControl.Bundle author = devices.get(v.key());
                if (author != null && !SpiderCrypto.constantTimeEquals(author.ed25519, v.ed25519)) {
                    return SpiderStrings.CONTROL_KEY_CHANGED;
                }
                if (st.vouches.size() >= MAX_VOUCHES && !st.vouches.containsKey(v.id()) && author == null) {
                    return null; // ignore unknown-author vouch spam when full
                }
                SpiderTrust.Result before = trust(st);
                st.vouches.put(v.id(), v);
                long vouchSent = sentAt(fromRelay, effectiveDate, v.created);
                if (vouchSent == v.created) {
                    st.vouchSentAt.remove(v.id());
                } else if (!fromRelay || !st.vouchSentAt.containsKey(v.id())) {
                    st.vouchSentAt.put(v.id(), vouchSent);
                }
                fresh = retrust(st);
                cleanAskedKeysLocked(st);
                SpiderTrust.Result after = trust(st);
                boolean lost = false;
                for (String k : before.trusted) {
                    lost |= !after.isTrusted(k);
                }
                if (lost) {
                    // Someone lost access: the key they had must go (the one who rejected
                    // usually changes it at once; this is the fallback).
                    demoteOutsidersLocked(st);
                    st.rotate = true;
                    st.rotateSince = Math.max(st.rotateSince, Math.max(1, effectiveDate));
                }
                save();
                SpiderControl.Bundle target = devices.get(v.targetKey());
                boolean aboutMe = me != null && v.targetKey().equals(me.bundle.key());
                if (v.approves()) {
                    if (aboutMe) {
                        shown = SpiderStrings.CONTROL_VOUCH_ME;
                    } else if (v.targetUserId == st.uid && v.userId != st.uid) {
                        shown = target == null ? SpiderStrings.CONTROL_VOUCH_MY_ACCOUNT_NO_CODE
                                : String.format(SpiderStrings.CONTROL_VOUCH_MY_ACCOUNT, target.code());
                    } else if (target == null) {
                        shown = String.format(SpiderStrings.CONTROL_VOUCH_NO_CODE, name(account, v.targetUserId));
                    } else {
                        shown = String.format(SpiderStrings.CONTROL_VOUCH, name(account, v.targetUserId), target.code());
                    }
                } else {
                    if (aboutMe) {
                        shown = SpiderStrings.CONTROL_REJECT_ME;
                    } else if (target == null) {
                        shown = String.format(SpiderStrings.CONTROL_REJECT_NO_CODE, name(account, v.targetUserId));
                    } else {
                        shown = String.format(SpiderStrings.CONTROL_REJECT, name(account, v.targetUserId), target.code());
                    }
                }
            }
            notices = !st.notices.isEmpty();
        }
        if (!fresh.isEmpty()) {
            SpiderV2Manager.lookAgain(accountFor(ownerUid), ownerUid, dialogId); // what these devices sent waits for that
        }
        if (dmRotateNow && dmRotateAccount >= 0) {
            final int rotAcc = dmRotateAccount;
            AndroidUtilities.runOnUIThread(() -> rotate(rotAcc, dialogId));
        } else {
            if (directServe != null && SpiderKeys.hasKeysForUid(ownerUid, dialogId)) {
                scheduleServe(ownerUid, dialogId, directServe);
            }
            if (keysBefore > 0 && !fresh.isEmpty() && SpiderKeys.hasKeysForUid(ownerUid, dialogId)) {
                for (SpiderControl.Bundle b : fresh) {
                    scheduleServe(ownerUid, dialogId, b);
                }
            }
        }
        for (SpiderControl.Bundle b : unservedAfterKey) {
            scheduleServe(ownerUid, dialogId, b);
        }
        if (needAdminsRetry && retryAccount >= 0) {
            final int acc = retryAccount;
            AndroidUtilities.runOnUIThread(() -> loadAdminsAndRetryHeld(acc, ownerUid, dialogId));
        }
        if (checkDmDeadlock && retryAccount >= 0) {
            final int acc = retryAccount;
            AndroidUtilities.runOnUIThread(() -> scheduleDmDeadlockCheck(acc, ownerUid, dialogId));
        }
        if (prompt) {
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onDecisionNeeded(ownerUid, dialogId));
        }
        if (notices) {
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.showDeviceNotices(ownerUid, dialogId));
        }
        if (SpiderKeys.keys(ownerUid, dialogId).size() != keysBefore) {
            // A key arrived: the lock of an open chat stops waiting.
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onKeysChanged(ownerUid, dialogId));
        } else if (shown != null) {
            AndroidUtilities.runOnUIThread(() -> SpiderEncryptionActivity.onStateChanged(ownerUid, dialogId));
        }
        return shown;
    }

    /** True if this device was seen in Telegram chat history before this phone joined/enabled encryption here. */
    private static boolean isHistoricalDevice(ChatState st, String deviceKey) {
        Long seen = st.firstSeen.get(deviceKey);
        return seen != null && seen > 0 && st.joinedAt > HISTORICAL_MARGIN && seen < st.joinedAt - HISTORICAL_MARGIN;
    }

    /**
     * Group admin TOFU eligibility (caller holds {@link #lock}):
     * - Initial keyless join ("Variant B"): any non-rejected admin device may bootstrap this phone.
     * - Once this phone already holds chat keys: only an admin device that already existed in this chat
     *   before this phone joined (historical Telegram firstSeen) may auto-accept, and only if it has proved to
     *   hold a key of this chat: who an admin is and when a message was sent are the word of Telegram's
     *   servers alone. A newly-seen admin device must be confirmed manually.
     */
    private static boolean mayAutoAcceptAdminLocked(ChatState st, String deviceKey) {
        if (isPrivateChat(st.dialogId)) {
            return false;
        }
        return !SpiderKeys.hasKeysForUid(st.uid, st.dialogId) || isHistoricalDevice(st, deviceKey) && st.proven.contains(deviceKey);
    }

    /** Caller holds {@link #lock}. True if nothing but the proof is missing to accept this admin's device without a question. */
    private static boolean awaitsProofLocked(ChatState st, String deviceKey) {
        return !isPrivateChat(st.dialogId) && SpiderKeys.hasKeysForUid(st.uid, st.dialogId)
                && isHistoricalDevice(st, deviceKey) && !st.proven.contains(deviceKey);
    }

    /**
     * SpiderRelay: this device has put an item, sealed with a secret of this chat and signed with its own key, into
     * the mailbox of the chat key {@code keyId}: so it holds that key. The servers cannot make such an item, and a
     * device they slip in under an admin's name never gets here.
     */
    static void onProof(final long ownerUid, final long dialogId, int keyId, long userId, long deviceId) {
        if (ownerUid == 0 || isPrivateChat(dialogId)) {
            return;
        }
        ensureLoaded();
        String device = userId + ":" + deviceId;
        boolean keysAdded = false;
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled || st.proven.contains(device) || knownOutsideLocked(st, keyId)) {
                return;
            }
            st.proven.add(device);
            if (hasHeldFrom(st, device)) {
                int before = SpiderKeys.keys(ownerUid, dialogId).size();
                tryAutoAcceptHeldLocked(accountFor(ownerUid), st);
                keysAdded = SpiderKeys.keys(ownerUid, dialogId).size() > before;
            }
            save();
        }
        if (keysAdded) {
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onKeysChanged(ownerUid, dialogId));
        }
    }

    /** Caller holds {@link #lock}. True if any held key could be auto-accepted once the admin list loads. */
    private static boolean hasAutoAcceptEligibleHeldLocked(ChatState st) {
        if (isPrivateChat(st.dialogId) || st.held.isEmpty()) {
            return false;
        }
        SpiderTrust.Result t = trust(st);
        for (HeldKey h : st.held) {
            if (!t.isRejected(h.from) && !t.isTrusted(h.from) && !t.ownerHasOtherTrusted(h.from)
                    && mayAutoAcceptAdminLocked(st, h.from)) {
                return true;
            }
        }
        return false;
    }

    /** Caller holds {@link #lock}. True if the proof of some device that sent a held key may still come. */
    private static boolean heldAwaitProofLocked(ChatState st) {
        for (HeldKey h : st.held) {
            if (awaitsProofLocked(st, h.from)) {
                return true;
            }
        }
        return false;
    }

    /** Caller holds {@link #lock}. Auto-accepts eligible held keys from a non-rejected chat admin (TOFU). */
    private static boolean tryAutoAcceptHeldLocked(int account, ChatState st) {
        if (account < 0 || isPrivateChat(st.dialogId) || st.held.isEmpty()) {
            return false;
        }
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        for (HeldKey h : st.held) {
            candidates.add(h.from);
        }
        boolean added = false;
        for (String from : candidates) {
            SpiderTrust.Result t = trust(st);
            if (t.isRejected(from) || t.isTrusted(from) || t.ownerHasOtherTrusted(from)) {
                continue;
            }
            if (!mayAutoAcceptAdminLocked(st, from)) {
                continue;
            }
            if (isChatAdmin(account, st.dialogId, SpiderTrust.userOf(from))) {
                st.autoAccepted.add(from);
                retrust(st);
                added = true;
            }
        }
        if (added) {
            cleanAskedKeysLocked(st);
        }
        return added;
    }

    /** Called by MessagesController when a group's admin/participant list is loaded into RAM. */
    public static void onGroupAdminsLoaded(int account, long dialogId) {
        if (dialogId >= 0 || !any) {
            return;
        }
        long uid = SpiderKeys.uidOf(account);
        migrateIfNeeded(account, uid, dialogId);
        if (uid == 0 || !adminsKnown(account, dialogId)) {
            return;
        }
        refreshTrustWithAdmins(account, uid, dialogId);
    }

    /** Caller holds {@link #lock}. Requests the group's admin list so trust converges across phones. */
    private static void scheduleTrustAdminRefreshLocked(final int account, final long ownerUid, final long dialogId) {
        if (dialogId >= 0 || account < 0 || ownerUid == 0) {
            return;
        }
        final String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        if (trustAdminPending.contains(ck)) {
            return;
        }
        long nowMs = android.os.SystemClock.uptimeMillis();
        Long until = trustAdminCooldown.get(ck);
        if (until != null && nowMs < until) {
            return;
        }
        trustAdminPending.add(ck);
        AndroidUtilities.runOnUIThread(() -> {
            if (adminsKnown(account, dialogId)) {
                refreshTrustWithAdmins(account, ownerUid, dialogId);
                return;
            }
            requestGroupAdmins(account, dialogId);
            retryTrustAdminStep(account, ownerUid, dialogId, ck, 0);
        });
    }

    private static void retryTrustAdminStep(final int account, final long ownerUid, final long dialogId,
                                            final String ck, final int attempt) {
        AndroidUtilities.runOnUIThread(() -> {
            synchronized (lock) {
                ChatState st = chats.get(ck);
                if (!trustAdminPending.contains(ck) || st == null || !st.enabled) {
                    trustAdminPending.remove(ck);
                    return;
                }
            }
            if (adminsKnown(account, dialogId)) {
                refreshTrustWithAdmins(account, ownerUid, dialogId);
                return;
            }
            if (attempt + 1 < ADMIN_RETRY_DELAYS_MS.length) {
                requestGroupAdmins(account, dialogId);
                retryTrustAdminStep(account, ownerUid, dialogId, ck, attempt + 1);
            } else {
                synchronized (lock) {
                    trustAdminPending.remove(ck);
                    trustAdminCooldown.put(ck, android.os.SystemClock.uptimeMillis() + TRUST_ADMIN_COOLDOWN_MS);
                }
            }
        }, ADMIN_RETRY_DELAYS_MS[attempt]);
    }

    private static void refreshTrustWithAdmins(int account, long ownerUid, long dialogId) {
        final String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        boolean keysAdded = false;
        boolean stateChanged = false;
        boolean stillHeld = false;
        boolean wasCheckingHeld = false;
        List<SpiderControl.Bundle> fresh = Collections.emptyList();
        List<SpiderControl.Bundle> unserved = Collections.emptyList();
        synchronized (lock) {
            trustAdminPending.remove(ck);
            trustAdminCooldown.remove(ck);
            ChatState st = chats.get(ck);
            if (st == null || !st.enabled) {
                adminCheckPending.remove(ck);
                return;
            }
            SpiderTrust.Result before = st.trust;
            int keysBefore = SpiderKeys.keys(ownerUid, dialogId).size();
            int heldBefore = st.held.size();
            int autoAccBefore = st.autoAccepted.size();
            boolean rotateBefore = st.rotate;
            long rotSinceBefore = st.rotateSince;
            st.trustDirty = true;
            fresh = retrust(st);
            if (!st.held.isEmpty() && tryAutoAcceptHeldLocked(account, st)) {
                cleanAskedKeysLocked(st);
            }
            SpiderTrust.Result after = trust(st);
            if (before != null) {
                stateChanged = !before.trusted.equals(after.trusted) || !before.rejected.equals(after.rejected);
                long now = SpiderKeys.now();
                long maxLostRejectTs = 0;
                for (String k : before.trusted) {
                    if (!after.isTrusted(k)) {
                        for (SpiderControl.Vouch v : st.vouches.values()) {
                            if (!v.approves() && k.equals(v.targetKey())) {
                                long ts = Math.min(v.created, now);
                                if (ts > maxLostRejectTs) {
                                    maxLostRejectTs = ts;
                                }
                            }
                        }
                        if (maxLostRejectTs == 0) {
                            maxLostRejectTs = 1;
                        }
                    }
                }
                if (maxLostRejectTs > 0) {
                    st.rotate = true;
                    st.rotateSince = Math.max(st.rotateSince, maxLostRejectTs);
                }
            }
            keysAdded = SpiderKeys.keys(ownerUid, dialogId).size() > keysBefore;
            if (keysBefore == 0 && keysAdded) {
                unserved = collectUnservedLocked(st);
            }
            stillHeld = !st.held.isEmpty();
            if (adminCheckPending.remove(ck)) {
                wasCheckingHeld = true;
            }
            boolean persistedChanged = keysAdded || st.held.size() != heldBefore || st.autoAccepted.size() != autoAccBefore
                    || st.rotate != rotateBefore || st.rotateSince != rotSinceBefore;
            if (persistedChanged) {
                save();
            }
        }
        if (keysAdded) {
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onKeysChanged(ownerUid, dialogId));
        } else if (stateChanged) {
            AndroidUtilities.runOnUIThread(() -> SpiderEncryptionActivity.onStateChanged(ownerUid, dialogId));
        }
        if (SpiderKeys.hasKeysForUid(ownerUid, dialogId)) {
            for (SpiderControl.Bundle b : fresh) {
                scheduleServe(ownerUid, dialogId, b);
            }
            for (SpiderControl.Bundle b : unserved) {
                scheduleServe(ownerUid, dialogId, b);
            }
        }
        if (wasCheckingHeld && stillHeld) {
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onDecisionNeeded(ownerUid, dialogId));
        }
    }

    private static final long[] ADMIN_RETRY_DELAYS_MS = {1500, 3000, 6000};

    /** Loads the group's admin list (if not cached yet) and retries checking held keys with backoff. */
    private static void loadAdminsAndRetryHeld(final int account, final long ownerUid, final long dialogId) {
        if (dialogId >= 0 || account < 0) {
            return;
        }
        final String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        synchronized (lock) {
            if (!adminCheckPending.add(ck)) {
                return;
            }
        }
        requestGroupAdmins(account, dialogId);
        SpiderRelay.lookForProofs(ownerUid, dialogId); // the sending device may have shown there that it is one of us
        retryHeldStep(account, ownerUid, dialogId, ck, 0);
    }

    private static void requestGroupAdmins(int account, long dialogId) {
        try {
            MessagesController controller = MessagesController.getInstance(account);
            long chatId = -dialogId;
            TLRPC.Chat chat = controller.getChat(chatId);
            if (chat != null && ChatObject.isChannel(chat)) {
                if (!controller.isChannelAdminsLoaded(chatId)) {
                    controller.loadChannelAdmins(chatId, false);
                }
            } else if (chat != null && !adminsKnown(account, dialogId)) {
                controller.loadFullChat(chatId, 0, true);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void retryHeldStep(final int account, final long ownerUid, final long dialogId, final String ck, final int attempt) {
        AndroidUtilities.runOnUIThread(() -> {
            boolean keysAdded = false;
            boolean stillHeld = false;
            boolean known = adminsKnown(account, dialogId);
            boolean retryAgain = false;
            List<SpiderControl.Bundle> unserved = Collections.emptyList();
            synchronized (lock) {
                ChatState st = chats.get(ck);
                if (st == null || !st.enabled || st.held.isEmpty()) {
                    adminCheckPending.remove(ck);
                    return;
                }
                if (known) {
                    st.trustDirty = true;
                }
                int before = SpiderKeys.keys(ownerUid, dialogId).size();
                if (tryAutoAcceptHeldLocked(account, st)) {
                    save();
                    keysAdded = SpiderKeys.keys(ownerUid, dialogId).size() > before;
                    if (before == 0 && keysAdded) {
                        unserved = collectUnservedLocked(st);
                    }
                }
                stillHeld = !st.held.isEmpty();
                if (stillHeld && (!known || heldAwaitProofLocked(st)) && attempt + 1 < ADMIN_RETRY_DELAYS_MS.length) {
                    retryAgain = true;
                } else {
                    adminCheckPending.remove(ck);
                }
            }
            if (keysAdded) {
                SpidergramUi.onKeysChanged(ownerUid, dialogId);
                for (SpiderControl.Bundle b : unserved) {
                    scheduleServe(ownerUid, dialogId, b);
                }
            }
            if (retryAgain) {
                requestGroupAdmins(account, dialogId);
                retryHeldStep(account, ownerUid, dialogId, ck, attempt + 1);
            } else if (stillHeld) {
                SpidergramUi.onDecisionNeeded(ownerUid, dialogId);
            }
        }, ADMIN_RETRY_DELAYS_MS[attempt]);
    }

    /** Leaves and joins, to know who must not get the next key. */
    static void onService(long ownerUid, TLRPC.Message message) {
        if (ownerUid == 0 || !(message instanceof TLRPC.TL_messageService) || message.action == null || !hasAny()) {
            return;
        }
        final long dialogId = message.peer_id == null ? 0 : message.peer_id.channel_id != 0 ? -message.peer_id.channel_id : -message.peer_id.chat_id;
        if (message.action instanceof TLRPC.TL_messageActionChatMigrateTo) {
            migrateGroup(ownerUid, dialogId, -message.action.channel_id);
            return;
        } else if (message.action instanceof TLRPC.TL_messageActionChannelMigrateFrom) {
            migrateGroup(ownerUid, -message.action.chat_id, dialogId);
            return;
        }
        final long at = message.date > 0 ? message.date : SpiderKeys.now();
        long left = 0L;
        final Map<Long, Integer> todo = new HashMap<>();
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled) {
                return;
            }
            TLRPC.MessageAction action = message.action;
            if (action instanceof TLRPC.TL_messageActionChatDeleteUser) {
                left = action.user_id;
                if (left > 0L && left != st.uid) {
                    todo.put(left, noteLeftLocked(st, left, at));
                }
            } else if (action instanceof TLRPC.TL_messageActionChatAddUser) {
                for (Long u : action.users) {
                    todo.put(u, noteJoinedLocked(st, u, at));
                }
            } else if ((action instanceof TLRPC.TL_messageActionChatJoinedByLink || action instanceof TLRPC.TL_messageActionChatJoinedByRequest)
                    && message.from_id != null) {
                todo.put(message.from_id.user_id, noteJoinedLocked(st, message.from_id.user_id, at));
            }
            if (todo.isEmpty()) {
                return;
            }
            save();
        }
        for (Map.Entry<Long, Integer> e : todo.entrySet()) {
            if (e.getKey() == left) {
                SpiderV2Manager.onUserLeft(accountFor(ownerUid), ownerUid, dialogId, left, at, message.id, e.getValue());
            } else {
                SpiderV2Manager.onUserJoined(accountFor(ownerUid), ownerUid, dialogId, e.getKey(), at, e.getValue());
            }
        }
    }

    // ---- who is in the group: the same rules as in SpiderV2Engine ------------------------------------

    private static long at(Map<Long, Long> times, long userId) {
        Long t = times.get(userId);
        return t == null ? 0L : t;
    }

    private static boolean inDoubt(ChatState st, long userId) {
        long q = at(st.doubtAt, userId);
        return q > at(st.removedAt, userId) && q > at(st.rejoinedAt, userId);
    }

    private static boolean anyInDoubt(ChatState st) {
        for (long u : st.doubtAt.keySet()) {
            if (inDoubt(st, u)) {
                return true;
            }
        }
        return false;
    }

    /** Nobody of the group is in doubt any more. A new key that is due goes out at once if a message waits for it. */
    static void onAllKnown(int account, long ownerUid, long dialogId, boolean atOnce) {
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled || !st.rotate || anyInDoubt(st)) {
                return;
            }
        }
        if (atOnce && account >= 0) {
            rotate(account, dialogId);
        } else {
            scheduleRotate(ownerUid, dialogId);
        }
    }

    /** Caller holds {@link #lock}. Returns {@code SpiderV2Engine.ASK_SERVER}, {@code NEW_KEY}, both or 0. */
    private static int noteLeftLocked(ChatState st, long userId, long t) {
        long joined = at(st.rejoinedAt, userId);
        if (t < joined || t <= at(st.removedAt, userId) || t <= at(st.doubtAt, userId)) {
            return inDoubt(st, userId) ? SpiderV2Engine.ASK_SERVER : 0;
        }
        if (t == joined) { // which was first cannot be told
            st.doubtAt.remove(userId);
            return SpiderV2Engine.ASK_SERVER | takeOutLocked(st, userId, t);
        }
        for (String k : st.members) {
            if (SpiderTrust.userOf(k) == userId) {
                st.doubtAt.put(userId, t);
                return SpiderV2Engine.ASK_SERVER;
            }
        }
        for (SpiderControl.Vouch v : st.vouches.values()) {
            if (v.targetUserId == userId && v.approves()) {
                st.doubtAt.put(userId, t);
                return SpiderV2Engine.ASK_SERVER;
            }
        }
        if (SpiderV2Manager.hasSomethingOf(st.uid, st.dialogId, userId)) {
            st.doubtAt.put(userId, t); // what is written here is merged into the newer exchange at the next start
            return SpiderV2Engine.ASK_SERVER;
        }
        return takeOutLocked(st, userId, t);
    }

    private static int noteJoinedLocked(ChatState st, long userId, long t) {
        if (userId <= 0 || t <= at(st.rejoinedAt, userId)) {
            return 0;
        }
        boolean stood = isRemoved(st, userId) || inDoubt(st, userId);
        long q = at(st.doubtAt, userId);
        st.rejoinedAt.put(userId, t);
        if (q <= t) {
            st.doubtAt.remove(userId);
        }
        if (q == t) {
            return SpiderV2Engine.ASK_SERVER | takeOutLocked(st, userId, t);
        }
        if (userId == st.uid && st.announcedAt > 0 && t > st.announcedAt) {
            st.needAnnounce = true; // for the others this device went with its owner
        }
        return stood && !isRemoved(st, userId) && !inDoubt(st, userId) ? SpiderV2Engine.CLEARED : 0;
    }

    /** What the server says about a person; see {@link SpiderV2Engine#onServerSays}. */
    static int onServerSays(long ownerUid, long dialogId, long userId, int what, long askedAt) {
        int todo;
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled || userId == st.uid) {
                return 0;
            }
            boolean doubt = inDoubt(st, userId);
            if (!doubt && !isRemoved(st, userId)) {
                return 0;
            }
            long out = Math.max(at(st.removedAt, userId), at(st.doubtAt, userId));
            if (askedAt <= out) {
                return SpiderV2Engine.ASK_SERVER;
            }
            if (what == SpiderV2Engine.SAYS_PRESENT) {
                st.rejoinedAt.put(userId, Math.max(askedAt, at(st.rejoinedAt, userId)));
                st.doubtAt.remove(userId);
                todo = SpiderV2Engine.CLEARED;
            } else if (what == SpiderV2Engine.SAYS_NOTHING_BUT_WROTE || what == SpiderV2Engine.SAYS_NOTHING && doubt) {
                st.doubtAt.remove(userId);
                st.removedAt.put(userId, out);
                st.rejoinedAt.put(userId, out + 1);
                todo = SpiderV2Engine.CLEARED | burnTrustLocked(st, userId, out, askedAt);
            } else if (doubt) {
                st.doubtAt.remove(userId);
                todo = SpiderV2Engine.CLEARED | takeOutLocked(st, userId, out);
            } else {
                return 0;
            }
            save();
        }
        return todo;
    }

    /** Caller holds {@link #lock}. */
    private static int takeOutLocked(ChatState st, long userId, long t) {
        st.removedAt.put(userId, Math.max(t, at(st.removedAt, userId)));
        int todo = burnTrustLocked(st, userId, t, t);
        demoteOutsidersLocked(st);
        return todo;
    }

    /** Caller holds {@link #lock}. Whatever made this person trusted until then does not hold any more, and the key they have goes. */
    private static int burnTrustLocked(ChatState st, long userId, long until, long since) {
        boolean lost = false;
        SpiderTrust.Result before = trust(st);
        for (String k : st.members) {
            if (SpiderTrust.userOf(k) != userId) {
                continue;
            }
            lost |= before.isTrusted(k);
            st.autoAccepted.remove(k);
            st.verified.remove(k);
            st.verifiedKeys.remove(k);
            st.proven.remove(k);
        }
        for (Iterator<SpiderControl.Vouch> it = st.vouches.values().iterator(); it.hasNext(); ) {
            SpiderControl.Vouch v = it.next();
            Long sent = st.vouchSentAt.get(v.id());
            if (v.targetUserId == userId && v.approves() && (sent == null ? v.created : sent) <= until) {
                it.remove();
                st.vouchSentAt.remove(v.id());
            }
        }
        retrust(st);
        List<SpiderKeys.Key> keys = SpiderKeys.keys(st.uid, st.dialogId);
        if (keys.isEmpty() || !lost && until < keys.get(0).created && !knownOutsideLocked(st, keys.get(0).keyId)) {
            return 0;
        }
        st.rotate = true;
        st.rotateSince = Math.max(st.rotateSince, Math.max(1, since));
        return SpiderV2Engine.NEW_KEY;
    }

    static List<Long> usersInDoubt(long ownerUid, long dialogId) {
        ensureLoaded();
        List<Long> out = new ArrayList<>();
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st != null && st.enabled) {
                for (long u : st.doubtAt.keySet()) {
                    if (inDoubt(st, u)) {
                        out.add(u);
                    }
                }
            }
        }
        return out;
    }

    /** Groups where the server has to be asked about somebody. */
    static List<Long> dialogsInDoubt(long ownerUid) {
        ensureLoaded();
        List<Long> out = new ArrayList<>();
        synchronized (lock) {
            for (ChatState st : chats.values()) {
                if (st.uid == ownerUid && st.enabled && !st.doubtAt.isEmpty()) {
                    out.add(st.dialogId);
                }
            }
        }
        return out;
    }

    static long leftAt(long ownerUid, long dialogId, long userId) {
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            return st == null ? 0L : Math.max(at(st.removedAt, userId), at(st.doubtAt, userId));
        }
    }

    static boolean isUserOut(long ownerUid, long dialogId, long userId) {
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            return st != null && st.enabled && isRemoved(st, userId);
        }
    }

    /** The full info of a supergroup names the basic group it was: for a phone that has missed the message about it. */
    private static void migrateIfNeeded(int account, long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId >= 0 || !any || SpiderKeys.hasKeysForUid(ownerUid, dialogId)) {
            return;
        }
        try {
            TLRPC.ChatFull full = MessagesController.getInstance(account).getChatFull(-dialogId);
            if (full != null && full.migrated_from_chat_id != 0) {
                migrateGroup(ownerUid, -full.migrated_from_chat_id, dialogId);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /**
     * Telegram has said that an encrypted group is this supergroup now, but the message about it has not been read yet.
     * True if the encryption of the old group goes on here.
     */
    static boolean takeOverOldGroup(int account, long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId >= 0) {
            return false;
        }
        for (SpiderKeys.ChatRef ref : SpiderKeys.allEncryptedDialogs()) {
            if (ref.ownerUid != ownerUid || ref.dialogId >= 0 || ref.dialogId == dialogId) {
                continue;
            }
            TLRPC.Chat old = MessagesController.getInstance(account).getChat(-ref.dialogId);
            if (old != null && old.migrated_to != null && old.migrated_to.channel_id == -dialogId) {
                migrateGroup(ownerUid, ref.dialogId, dialogId);
                return isAuto(ownerUid, dialogId) || SpiderKeys.hasKeysForUid(ownerUid, dialogId);
            }
        }
        return false;
    }

    /**
     * Telegram turned a basic group into a supergroup, for it another chat with another id. Encryption goes on
     * there by itself: every phone makes the same new keys from the old ones and takes over what it knows
     * about the devices. Only who had the old keys can do that, so it does not matter who says the group has moved.
     */
    private static void migrateGroup(final long ownerUid, long from, final long to) {
        if (ownerUid == 0 || from >= 0 || to >= 0 || from == to) {
            return;
        }
        ensureLoaded();
        boolean isNew = !isAuto(ownerUid, to) && !SpiderV2Manager.isV2Chat(ownerUid, to);
        if (isNew && SpiderKeys.isSendExplicitlyDisabled(ownerUid, from)) {
            SpiderKeys.setSendEnabled(ownerUid, to, false); // the user has turned it off
        }
        boolean migratedV2 = SpiderV2Manager.migrateGroupToSupergroup(ownerUid, from, to);
        String ck = SpiderKeys.chatKey(ownerUid, to);
        synchronized (lock) {
            ChatState old = chats.get(SpiderKeys.chatKey(ownerUid, from));
            ChatState st = chats.get(ck);
            if (old == null || !old.enabled || old.migratedTo != 0 || optedOut.contains(ck)
                    || st != null && (!st.enabled || (!migratedV2 && SpiderKeys.hasKeysForUid(ownerUid, to)))) {
                return;
            }
            old.migratedTo = to;
            Map<Integer, Integer> ids = migratedV2 ? Collections.<Integer, Integer>emptyMap() : SpiderKeys.migrate(ownerUid, from, to);
            if (st == null) {
                st = new ChatState(ownerUid, to);
                chats.put(ck, st);
            }
            st.joinedAt = old.joinedAt;
            st.rotate = !migratedV2 && old.rotate;
            st.rotateSince = migratedV2 ? 0 : old.rotateSince;
            st.needAnnounce |= old.needAnnounce;
            st.announcedAt = Math.max(st.announcedAt, old.announcedAt);
            st.plainOk = !migratedV2 && old.plainOk && ids.isEmpty();
            later(st.removedAt, old.removedAt);
            later(st.rejoinedAt, old.rejoinedAt);
            later(st.doubtAt, old.doubtAt);
            st.vouchSentAt.putAll(old.vouchSentAt);
            st.members.addAll(old.members);
            st.wantedAfter.putAll(old.wantedAfter);
            st.vouches.putAll(old.vouches);
            for (Map.Entry<String, byte[]> v : old.verifiedKeys.entrySet()) {
                markVerifiedLocked(st, v.getKey(), v.getValue(), true);
            }
            st.autoAccepted.addAll(old.autoAccepted);
            st.localRejected.addAll(old.localRejected);
            st.firstSeen.putAll(old.firstSeen);
            st.proven.addAll(old.proven);
            if (!migratedV2) {
                for (HeldKey h : old.held) {
                    hold(st, new HeldKey(h.from, SpiderKeys.migratedSecret(h.secret, to), h.created));
                }
                for (Map.Entry<Integer, Integer> id : ids.entrySet()) {
                    String issuer = old.issuers.get(id.getKey());
                    if (issuer != null) {
                        st.issuers.put(id.getValue(), issuer);
                    }
                    String prefix = id.getKey() + ":";
                    for (Map.Entry<String, Long> s : old.served.entrySet()) {
                        if (s.getKey().startsWith(prefix)) {
                            st.served.put(id.getValue() + ":" + s.getKey().substring(prefix.length()), s.getValue());
                        }
                    }
                }
            }
            st.trustDirty = true;
            recomputeAnyLocked();
            save();
        }
        if (migratedV2) {
            SpiderV2Manager.startMigratedChat(accountFor(ownerUid), ownerUid, to);
        }
        AndroidUtilities.runOnUIThread(() -> SpidergramUi.onKeysChanged(ownerUid, to));
    }

    /** A fresh message under a key we do not have: ask once for that keyId the next time the chat opens. */
    static void onUnknownKey(long ownerUid, long dialogId, int keyId, long messageDate) {
        if (ownerUid == 0 || !hasAny()) {
            return;
        }
        long now = SpiderKeys.now();
        if (SpiderKeys.hasKeysForUid(ownerUid, dialogId) && messageDate > 0 && messageDate < now - ANSWER_WINDOW) {
            return; // old unreadable history must not cause endless re-announces
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled || !st.askedKeys.add(keyId)) {
                return;
            }
            while (st.askedKeys.size() > MAX_ASKED_KEYS) {
                Iterator<Integer> it = st.askedKeys.iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            st.needAnnounce = true;
            st.unknownSeenAt = now;
            save();
        }
    }

    // ---- trust (caller holds lock) --------------------------------------------------------------

    private static void recomputeAnyLocked() {
        Set<String> on = new HashSet<>();
        Set<String> agreed = new HashSet<>();
        for (Map.Entry<String, ChatState> e : chats.entrySet()) {
            if (e.getValue().enabled) {
                on.add(e.getKey());
                if (e.getValue().plainOk) {
                    agreed.add(e.getKey());
                }
            }
        }
        autoChats = on;
        agreedChats = agreed;
        any = !on.isEmpty();
    }

    private static boolean isRemoved(ChatState st, long userId) {
        long rem = at(st.removedAt, userId);
        return rem > 0 && rem >= at(st.rejoinedAt, userId);
    }

    private static void later(Map<Long, Long> into, Map<Long, Long> from) {
        for (Map.Entry<Long, Long> e : from.entrySet()) {
            into.put(e.getKey(), Math.max(e.getValue(), at(into, e.getKey())));
        }
    }

    private static void readTimes(JSONObject o, Map<Long, Long> into) {
        if (o == null) {
            return;
        }
        for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            try {
                into.put(Long.parseLong(k), o.optLong(k, 1L));
            } catch (NumberFormatException ignore) {
            }
        }
    }

    /**
     * Validates that the Telegram sender matches the signed CONTROL packet (caller holds {@link #lock}).
     * Returns null if valid, or the user-facing notice string if rejected.
     */
    private static String validateSenderLocked(int account, long dialogId, long claimedUserId, long claimedDeviceId,
                                               byte[] claimedEd25519, long senderId, boolean fromRelay) {
        if (claimedUserId <= 0) {
            return SpiderStrings.CONTROL_FORGED;
        }
        if (claimedUserId == senderId) {
            return null;
        }
        // Anonymous admin in a supergroup posts with from_id = peerChannel(-chatId) == dialogId.
        // Never allow anonymous messages to introduce new devices or spoof another user: accept ONLY
        // if this exact device (userId:deviceId + Ed25519 key) was already pinned from a non-anonymous
        // message (its Ed25519 signature proves it is that device), and when admins are known, it must
        // still be a chat admin.
        if (!fromRelay && dialogId < 0 && senderId == dialogId) {
            if (account >= 0 && adminsKnown(account, dialogId) && !isChatAdmin(account, dialogId, claimedUserId)) {
                return SpiderStrings.CONTROL_FORGED;
            }
            SpiderControl.Bundle known = devices.get(claimedUserId + ":" + claimedDeviceId);
            if (known == null) {
                return SpiderStrings.CONTROL_ANON_UNKNOWN;
            }
            if (claimedEd25519 == null || !SpiderCrypto.constantTimeEquals(known.ed25519, claimedEd25519)) {
                return SpiderStrings.CONTROL_FORGED;
            }
            return null;
        }
        return SpiderStrings.CONTROL_FORGED;
    }

    private static Set<Long> groupAdminsFor(ChatState st) {
        if (isPrivateChat(st.dialogId)) {
            return null;
        }
        int account = accountFor(st.uid);
        if (account < 0 || !adminsKnown(account, st.dialogId)) {
            return null;
        }
        HashSet<Long> candidates = new HashSet<>();
        candidates.add(st.uid);
        for (String k : st.members) {
            candidates.add(SpiderTrust.userOf(k));
        }
        for (SpiderControl.Vouch v : st.vouches.values()) {
            candidates.add(v.userId);
            candidates.add(v.targetUserId);
        }
        HashSet<Long> admins = new HashSet<>();
        for (Long u : candidates) {
            if (u != null && u > 0 && isChatAdmin(account, st.dialogId, u)) {
                admins.add(u);
            }
        }
        return admins;
    }

    /** Caller holds {@link #lock}. Since when this device has no place in the chat (its owner left, or it was rejected); 0 if it has one. */
    private static long outsideSinceLocked(ChatState st, String device) {
        long user = SpiderTrust.userOf(device);
        if (user != st.uid && isRemoved(st, user)) {
            return Math.max(1, st.removedAt.get(user));
        }
        if (!trust(st).isRejected(device)) {
            return 0;
        }
        long since = 0;
        for (SpiderControl.Vouch v : st.vouches.values()) {
            if (!v.approves() && device.equals(v.targetKey())) {
                since = Math.max(since, v.created);
            }
        }
        long now = SpiderKeys.now();
        return since == 0 ? now : Math.min(since, now);
    }

    /** Caller holds {@link #lock}. True if this key is known to somebody who has no place in the chat any more. */
    private static boolean knownOutsideLocked(ChatState st, int keyId) {
        String issuer = st.issuers.get(keyId);
        if (issuer != null && outsideSinceLocked(st, issuer) > 0) {
            return true;
        }
        String prefix = keyId + ":";
        for (Map.Entry<String, Long> e : st.served.entrySet()) {
            if (e.getKey().startsWith(prefix)) {
                long since = outsideSinceLocked(st, e.getKey().substring(prefix.length()));
                if (since > 0 && e.getValue() < since + BACK_AGAIN) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Caller holds {@link #lock}. A key that came from somebody who is out by now must not stay the newest one: it
     * could be dated ahead, or have been given to a few phones only. It moves back before the moment they
     * left, and before the keys that were made without them; messages under it stay readable.
     */
    private static void demoteOutsidersLocked(ChatState st) {
        List<SpiderKeys.Key> keys = SpiderKeys.keys(st.uid, st.dialogId);
        for (SpiderKeys.Key k : keys) {
            String issuer = st.issuers.get(k.keyId);
            long since = issuer == null ? 0 : outsideSinceLocked(st, issuer);
            if (since <= 0) {
                continue;
            }
            long limit = since - 1;
            for (SpiderKeys.Key clean : keys) {
                if (clean.created + CLOCK_TOLERANCE >= since && !knownOutsideLocked(st, clean.keyId)) {
                    limit = Math.min(limit, clean.created - 1);
                    break;
                }
            }
            if (k.created > limit) {
                SpiderKeys.notNewerThan(st.uid, st.dialogId, k.keyId, limit);
            }
        }
    }

    /**
     * Caller holds {@link #lock}. Private chats take every device of the two people by themselves, so each new one that
     * takes part has to be shown to the person: it asks for a key, gives us one, or is about to get one. Not worth
     * a word is only the first device of the other person: that is whom encryption was turned on with. Returns true
     * if this device is news.
     */
    private static boolean noteDmDeviceLocked(ChatState st, String device) {
        SpiderControl.Identity me = identities.get(st.uid);
        if (!isPrivateChat(st.dialogId) || me != null && device.equals(me.bundle.key()) || st.told.contains(device) || st.notices.contains(device)) {
            return false;
        }
        long user = SpiderTrust.userOf(device);
        boolean another = user == st.uid;
        for (String k : st.told) {
            another |= SpiderTrust.userOf(k) == user;
        }
        for (String k : st.notices) {
            another |= SpiderTrust.userOf(k) == user;
        }
        if (!another || isVerifiedLocked(st, device)) {
            st.told.add(device);
            return false;
        }
        st.notices.add(device);
        return true;
    }

    /** New devices of a private chat nobody was told about yet; from here on they count as told. */
    static List<Device> takeNotices(long ownerUid, long dialogId) {
        ensureLoaded();
        List<Device> out = new ArrayList<>();
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st == null || !st.enabled || st.notices.isEmpty()) {
                return out;
            }
            SpiderTrust.Result trust = trust(st);
            for (String k : st.notices) {
                SpiderControl.Bundle b = devices.get(k);
                if (b == null || trust.isRejected(k) || isVerifiedLocked(st, k)) {
                    continue; // decided already
                }
                Device d = new Device();
                d.key = k;
                d.userId = b.userId;
                d.code = SpiderV2Manager.safetyCode16(b.ed25519);
                d.fullCode = SpiderV2Manager.fullSafetyCode24(b.ed25519);
                d.myAccount = b.userId == st.uid;
                d.historical = isHistoricalDevice(st, k);
                out.add(d);
            }
            st.told.addAll(st.notices);
            st.notices.clear();
            save();
        }
        return out;
    }

    private static void onKeyReceivedLocked(ChatState st, int keyId) {
        st.askedKeys.remove(keyId);
        cleanAskedKeysLocked(st);
        if (st.plainOk) {
            st.plainOk = false; // from here on messages are encrypted; should the key ever be lost, it asks again
            st.plainOkV2Seq = -1;
            recomputeAnyLocked();
        }
        if (st.migratedTo != 0) {
            // The group is a supergroup already: a key that comes late counts there too.
            Integer id = SpiderKeys.migrate(st.uid, st.dialogId, st.migratedTo).get(keyId);
            ChatState next = chats.get(SpiderKeys.chatKey(st.uid, st.migratedTo));
            if (id != null && next != null && st.issuers.containsKey(keyId)) {
                next.issuers.put(id, st.issuers.get(keyId));
            }
        }
    }

    private static boolean cleanAskedKeysLocked(ChatState st) {
        boolean changed = false;
        for (Iterator<Integer> it = st.askedKeys.iterator(); it.hasNext(); ) {
            int kid = it.next();
            if (SpiderKeys.byId(st.uid, kid) != null || SpiderKeys.wasPruned(st.uid, kid)) {
                it.remove();
                changed = true;
            }
        }
        if (st.needAnnounce && st.askedKeys.isEmpty() && SpiderKeys.hasKeysForUid(st.uid, st.dialogId)) {
            st.needAnnounce = false;
            changed = true;
        }
        return changed;
    }

    /** Trusted non-removed devices that still need our current chat key served to them. */
    private static List<SpiderControl.Bundle> collectUnservedLocked(ChatState st) {
        if (!st.enabled || !SpiderKeys.hasKeysForUid(st.uid, st.dialogId)) {
            return Collections.emptyList();
        }
        SpiderControl.Identity me = identities.get(st.uid);
        List<SpiderKeys.Key> keys = SpiderKeys.keys(st.uid, st.dialogId);
        if (me == null || keys.isEmpty()) {
            return Collections.emptyList();
        }
        SpiderKeys.Key newest = keys.get(0);
        long now = SpiderKeys.now();
        boolean dm = isPrivateChat(st.dialogId);
        List<SpiderControl.Bundle> out = new ArrayList<>();
        for (SpiderControl.Bundle b : keyHolders(st, me)) {
            Long wantedObj = st.wantedAfter.get(b.key());
            long wanted = wantedObj == null ? 0L : wantedObj;
            Long servedAt = st.served.get(servedKey(newest.keyId, b));
            boolean wantedPending = wanted > 0 && now - wanted <= ANSWER_WINDOW
                    && (servedAt == null || (servedAt < wanted && wanted - servedAt >= RESERVE_COOLDOWN));
            boolean dmNeverServed = dm && servedAt == null;
            if (wantedPending || dmNeverServed) {
                out.add(b);
            }
        }
        return out;
    }

    private static long syncedNow(int account) {
        if (account >= 0) {
            try {
                long t = ConnectionsManager.getInstance(account).getCurrentTime();
                if (t > 1_600_000_000L) {
                    return t;
                }
            } catch (Throwable ignore) {
            }
        }
        return SpiderKeys.now();
    }

    private static void noteFirstSeen(ChatState st, String deviceKey, long date) {
        if (date <= 0) {
            return;
        }
        Long prev = st.firstSeen.get(deviceKey);
        if (prev == null || date < prev) {
            st.firstSeen.put(deviceKey, date);
            st.trustDirty = true;
        }
    }

    private static void noteWanted(ChatState st, String deviceKey, long date) {
        if (date <= 0) {
            return;
        }
        Long prev = st.wantedAfter.get(deviceKey);
        if (prev == null || date > prev) {
            st.wantedAfter.put(deviceKey, date);
        }
    }

    private static void markServed(ChatState st, String sk, long date) {
        long t = date > 0 ? date : SpiderKeys.now();
        Long prev = st.served.get(sk);
        if (prev == null || t > prev) {
            st.served.put(sk, t);
        }
    }

    private static boolean containsBundle(List<SpiderControl.Bundle> list, String key) {
        for (SpiderControl.Bundle b : list) {
            if (key.equals(b.key())) {
                return true;
            }
        }
        return false;
    }

    private static SpiderTrust.Result trust(ChatState st) {
        if (st.trust != null && !st.trustDirty && st.trustHadAdmins) {
            return st.trust;
        }
        boolean group = !isPrivateChat(st.dialogId);
        int account = group ? accountFor(st.uid) : -1;
        if (st.trust != null && !st.trustDirty && group && !st.trustHadAdmins && account >= 0 && adminsKnown(account, st.dialogId)) {
            st.trustDirty = true;
        }
        if (st.trust == null || st.trustDirty) {
            SpiderControl.Identity me = identities.get(st.uid);
            Set<Long> admins = group ? groupAdminsFor(st) : null;
            boolean dmAutoTrust = !group && !SpiderSecurityPrefs.effectiveConfirmNewDevices(st.uid, st.dialogId);
            st.trust = SpiderTrust.compute(me == null ? "" : me.bundle.key(), devices, st.vouches.values(),
                    dmAutoTrust, st.members, st.firstSeen, st.autoAccepted, st.localRejected, admins);
            st.trustDirty = false;
            st.trustHadAdmins = !group || admins != null;
            if (group && admins == null && st.enabled && account >= 0) {
                scheduleTrustAdminRefreshLocked(account, st.uid, st.dialogId);
            }
        } else if (group && !st.trustHadAdmins && st.enabled && account >= 0) {
            scheduleTrustAdminRefreshLocked(account, st.uid, st.dialogId);
        }
        return st.trust;
    }

    /**
     * Recomputes trust after a change. Held keys from devices that became trusted are taken,
     * those from rejected devices are dropped. Returns the devices that became trusted (they may
     * need the group key).
     */
    private static List<SpiderControl.Bundle> retrust(ChatState st) {
        SpiderTrust.Result before = st.trust;
        st.trustDirty = true;
        SpiderTrust.Result after = trust(st);
        for (Iterator<HeldKey> it = st.held.iterator(); it.hasNext(); ) {
            HeldKey h = it.next();
            if (after.isTrusted(h.from)) {
                SpiderKeys.Key added = SpiderKeys.addEpoch(st.uid, st.dialogId, h.secret, h.created);
                if (added != null) {
                    if (!st.issuers.containsKey(added.keyId)) {
                        st.issuers.put(added.keyId, h.from);
                    }
                    onKeyReceivedLocked(st, added.keyId);
                }
                it.remove();
            } else if (after.isRejected(h.from)) {
                it.remove();
            }
        }
        demoteOutsidersLocked(st);
        List<SpiderControl.Bundle> fresh = new ArrayList<>();
        SpiderControl.Identity me = identities.get(st.uid);
        for (String k : after.trusted) {
            if (before != null && before.isTrusted(k) || me != null && k.equals(me.bundle.key())) {
                continue;
            }
            SpiderControl.Bundle b = devices.get(k);
            if (b != null && st.members.contains(k)) {
                fresh.add(b);
            }
        }
        if (before == null) {
            // First computation after loading: nothing "became" trusted.
            fresh.clear();
        }
        return fresh;
    }

    private static void hold(ChatState st, HeldKey key) {
        for (HeldKey h : st.held) {
            if (h.from.equals(key.from) && SpiderCrypto.constantTimeEquals(h.secret, key.secret)) {
                return;
            }
        }
        st.held.add(key);
        while (st.held.size() > MAX_HELD_KEYS) {
            st.held.remove(0);
        }
    }

    // ---- internals ------------------------------------------------------------------------------

    /**
     * Breaks mutual "both sides waiting for key" deadlocks in DMs (e.g. after old traffic or key deletion):
     * if both sides freshly announced and no key arrived within 8s, the higher-uid side (or whoever saw
     * the peer announce after them) generates the key and sends it to the peer.
     */
    private static void scheduleDmDeadlockCheck(final int account, final long ownerUid, final long dialogId) {
        if (!isPrivateChat(dialogId) || account < 0 || ownerUid == 0) {
            return;
        }
        final String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        synchronized (lock) {
            if (!dmDeadlockPending.add(ck)) {
                return;
            }
        }
        AndroidUtilities.runOnUIThread(() -> {
            boolean shouldCreate = false;
            synchronized (lock) {
                dmDeadlockPending.remove(ck);
                ChatState st = chats.get(ck);
                SpiderControl.Identity me = st == null ? null : identities.get(st.uid);
                if (st != null && st.enabled && me != null && !isLegacyV1StaticKemErasedLocked(me) && isPrivateChat(dialogId)
                        && !SpiderKeys.hasKeysForUid(ownerUid, dialogId)
                        && st.announcedAt > 0 && st.peerFreshAnnounceAt >= st.announcedAt - DM_DEADLOCK_WINDOW
                        && !otherDevices(st, me).isEmpty()) {
                    shouldCreate = ownerUid > dialogId || st.peerFreshAnnounceAt > st.announcedAt + 2;
                }
            }
            if (shouldCreate) {
                int acc = accountFor(ownerUid);
                if (acc >= 0) {
                    rotate(acc, dialogId);
                    SpidergramUi.onKeysChanged(ownerUid, dialogId);
                }
            }
        }, DM_DEADLOCK_DELAY_MS);
    }

    /** The device gets the keys in a moment, together with the others that came at the same time. */
    private static void scheduleServe(final long ownerUid, final long dialogId, final SpiderControl.Bundle bundle) {
        final int least, spread;
        if (isPrivateChat(dialogId)) {
            least = 100; // 1-on-1 DM: no thundering herd to jitter against
            spread = 1;
        } else {
            int acc = accountFor(ownerUid);
            // Admins answer first so newcomers auto-accept their key without a prompt; non-admins act as fallback.
            if (acc >= 0 && isChatAdmin(acc, dialogId, ownerUid)) {
                least = 1500;
                spread = 3500;
            } else {
                least = 8000;
                spread = 14000;
            }
        }
        final String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        final long now = SystemClock.uptimeMillis();
        long due = 0;
        synchronized (lock) {
            Map<String, Waiting> all = waiting.get(ck);
            if (all == null) {
                waiting.put(ck, all = new LinkedHashMap<>());
            }
            if (all.containsKey(bundle.key())) {
                return;
            }
            boolean joins = false;
            for (Waiting w : all.values()) {
                if (w.due >= now + least - SERVE_TOGETHER_MS) {
                    due = w.due;
                    joins = true;
                    break;
                }
            }
            if (!joins) {
                due = now + least + jitter.nextInt(spread);
            }
            all.put(bundle.key(), new Waiting(bundle, due));
            if (joins) {
                return;
            }
        }
        AndroidUtilities.runOnUIThread(() -> serveWaiting(ownerUid, dialogId), due - now);
    }

    private static void serveWaiting(long ownerUid, long dialogId) {
        final String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        List<SpiderControl.Bundle> ready = new ArrayList<>();
        synchronized (lock) {
            Map<String, Waiting> all = waiting.get(ck);
            if (all == null) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            for (Iterator<Waiting> it = all.values().iterator(); it.hasNext(); ) {
                Waiting w = it.next();
                if (w.due <= now + SERVE_TOGETHER_MS) {
                    ready.add(w.bundle);
                    it.remove();
                }
            }
            if (all.isEmpty()) {
                waiting.remove(ck);
            }
        }
        if (!ready.isEmpty()) {
            serve(ownerUid, dialogId, ready, false);
        }
    }

    private static void serve(long ownerUid, long dialogId, SpiderControl.Bundle bundle) {
        serve(ownerUid, dialogId, Collections.singletonList(bundle), false);
    }

    /** One message per key and four devices, not one for each device. */
    private static void serve(final long ownerUid, final long dialogId, final List<SpiderControl.Bundle> bundles, final boolean peerLoaded) {
        final int account;
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            account = st == null || !st.enabled ? -1 : accountFor(st.uid);
        }
        if (account < 0) {
            return;
        }
        // Background accounts may not have the peer's access_hash cached in RAM yet: load from SQLite first
        // so SendMessagesHelper does not send with access_hash = 0 and fail silently.
        final MessagesController controller = MessagesController.getInstance(account);
        boolean hasPeer = dialogId > 0 ? controller.getUser(dialogId) != null : controller.getChat(-dialogId) != null;
        if (!hasPeer) {
            if (!peerLoaded) {
                final MessagesStorage storage = MessagesStorage.getInstance(account);
                storage.getStorageQueue().postRunnable(() -> {
                    boolean loadedPeer = false;
                    try {
                        if (dialogId > 0) {
                            TLRPC.User u = storage.getUser(dialogId);
                            if (u != null) {
                                controller.putUser(u, true);
                                loadedPeer = true;
                            }
                        } else {
                            TLRPC.Chat c = storage.getChat(-dialogId);
                            if (c != null) {
                                controller.putChat(c, true);
                                loadedPeer = true;
                            }
                        }
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                    if (loadedPeer) {
                        AndroidUtilities.runOnUIThread(() -> serve(ownerUid, dialogId, bundles, true));
                    }
                });
            }
            return;
        }

        List<String> texts = new ArrayList<>();
        List<List<String>> marks = new ArrayList<>(); // what each of them hands out, see servedKey
        long asked = 0;
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            SpiderControl.Identity me = st == null || !st.enabled ? null : identities.get(st.uid);
            if (st == null || me == null || isLegacyV1StaticKemErasedLocked(me)) {
                return;
            }
            SpiderTrust.Result trust = trust(st);
            HashSet<Long> current = participants(account, dialogId);
            List<SpiderControl.Bundle> ready = new ArrayList<>(bundles.size());
            for (SpiderControl.Bundle b : bundles) {
                if (!isRemoved(st, b.userId) && !inDoubt(st, b.userId) && trust.isTrusted(b.key()) && mayHoldLocked(st, b.key())
                        && (current == null || current.contains(b.userId))) {
                    ready.add(b);
                }
            }
            long now = SpiderKeys.now();
            List<SpiderKeys.Key> keys = SpiderKeys.keys(ownerUid, dialogId);
            long wireId = Spidergram.wireChatId(ownerUid, dialogId);
            for (int i = 0; i < keys.size() && i < SERVE_MAX_EPOCHS; i++) {
                SpiderKeys.Key key = keys.get(i);
                if (SpiderKeys.isReadOnlyForSending(ownerUid, key.keyId)) {
                    continue;
                }
                // A2: private chats NEVER automatically serve past keys; history goes via own-device archive transfer.
                if (i > 0 && isPrivateChat(dialogId)) {
                    break;
                }
                if (i > 0 && now - key.created > SERVE_HISTORY) {
                    break;
                }
                List<SpiderControl.Bundle> need = new ArrayList<>();
                for (SpiderControl.Bundle b : ready) {
                    Long wantedObj = st.wantedAfter.get(b.key());
                    long wanted = wantedObj == null ? 0L : wantedObj;
                    Long servedAt = st.served.get(servedKey(key.keyId, b));
                    if (servedAt != null && (wanted == 0 || servedAt >= wanted || wanted - servedAt < RESERVE_COOLDOWN)) {
                        continue;
                    }
                    asked = Math.max(asked, wanted);
                    need.add(b);
                }
                for (int from = 0; from < need.size(); from += SpiderControl.MAX_ENTRIES_PER_MESSAGE) {
                    List<SpiderControl.Bundle> part = need.subList(from, Math.min(need.size(), from + SpiderControl.MAX_ENTRIES_PER_MESSAGE));
                    List<String> built = SpiderControl.keys(me, wireId, key.created, key.secret, key.keyId, part);
                    if (!built.isEmpty()) {
                        List<String> sks = new ArrayList<>(part.size());
                        for (SpiderControl.Bundle b : part) {
                            sks.add(servedKey(key.keyId, b));
                        }
                        texts.add(built.get(0));
                        marks.add(sks);
                    }
                }
            }
        }
        List<String> sentSks = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            if (send(account, dialogId, texts.get(i))) {
                sentSks.addAll(marks.get(i));
            }
        }
        if (!sentSks.isEmpty()) {
            long serveTs = Math.max(asked, syncedNow(account));
            synchronized (lock) {
                ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
                if (st != null) {
                    for (String sk : sentSks) {
                        markServed(st, sk, serveTs);
                    }
                    save();
                }
            }
        }
    }

    private static boolean send(int account, long dialogId, String text) {
        if (account < 0 || text == null) {
            return false;
        }
        try {
            SpiderRelay.onControlMade(text);
            SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(text, dialogId, null, null, null, false, null, null, null, false, 0, 0, null, false);
            SendMessagesHelper.getInstance(account).sendMessage(params);
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    /** User ids of the chat members if the app has the list loaded (small groups), else null. */
    private static HashSet<Long> participants(int account, long dialogId) {
        if (dialogId > 0) {
            return null;
        }
        try {
            TLRPC.ChatFull full = MessagesController.getInstance(account).getChatFull(-dialogId);
            if (full == null || full.participants == null || full.participants.participants == null || full.participants.participants.isEmpty()) {
                return null;
            }
            int count = Math.max(full.participants_count, 0);
            if (count > 0 && full.participants.participants.size() < count) {
                return null; // partial list: do not drop anyone on its basis
            }
            HashSet<Long> ids = new HashSet<>();
            for (TLRPC.ChatParticipant p : full.participants.participants) {
                ids.add(p.user_id);
            }
            return ids;
        } catch (Exception e) {
            return null;
        }
    }

    static String name(int account, long uid) {
        try {
            if (account >= 0) {
                TLRPC.User user = MessagesController.getInstance(account).getUser(uid);
                if (user != null) {
                    String n = UserObject.getFirstName(user);
                    if (n != null && !n.isEmpty()) {
                        return n;
                    }
                }
            }
        } catch (Exception ignore) {
        }
        return "id" + uid;
    }

    static int accountFor(long uid) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated() && config.getClientUserId() == uid) {
                return a;
            }
        }
        return -1;
    }

    /** Trusted devices of the members still in the chat, except this one. */
    private static List<SpiderControl.Bundle> otherDevices(ChatState st, SpiderControl.Identity me) {
        List<SpiderControl.Bundle> out = new ArrayList<>();
        SpiderTrust.Result trust = trust(st);
        for (String k : st.members) {
            SpiderControl.Bundle b = devices.get(k);
            if (b == null || isRemoved(st, b.userId) || !trust.isTrusted(k)) {
                continue;
            }
            if (k.equals(me.bundle.key())) {
                continue;
            }
            out.add(b);
        }
        return out;
    }

    /** {@link #otherDevices} that get the chat's keys. */
    private static List<SpiderControl.Bundle> keyHolders(ChatState st, SpiderControl.Identity me) {
        List<SpiderControl.Bundle> out = otherDevices(st, me);
        for (Iterator<SpiderControl.Bundle> it = out.iterator(); it.hasNext(); ) {
            if (!mayHoldLocked(st, it.next().key())) {
                it.remove();
            }
        }
        return out;
    }

    /**
     * Private chats: a device that is only known from old messages gets no key. If it is still in use it asks for one
     * (it meets messages it cannot read), and then this person hears about it ({@link #noteDmDeviceLocked}).
     */
    private static boolean mayHoldLocked(ChatState st, String device) {
        return !isPrivateChat(st.dialogId) || st.told.contains(device) || st.notices.contains(device) || isVerifiedLocked(st, device)
                || trust(st).approvedBy.containsKey(device);
    }

    /** Caller holds {@link #lock}. The identity the Keystore could not open at the start, if it can now. */
    private static SpiderControl.Identity retryIdentityLocked(long uid) {
        JSONObject stored = unreadableIdentities.get(uid);
        if (stored == null) {
            return null;
        }
        boolean[] lost = new boolean[1];
        SpiderControl.Identity id = readIdentity(uid, stored, lost);
        if (id != null) {
            identities.put(uid, id);
            for (ChatState st : chats.values()) {
                st.trustDirty |= st.uid == uid; // trust starts at this device
            }
        }
        if (id != null || lost[0]) {
            unreadableIdentities.remove(uid);
        }
        return id;
    }

    private static SpiderControl.Identity readIdentity(long uid, JSONObject stored, boolean[] lost) {
        byte[] blob = SpiderKeys.unwrap(stored.optString("w"), lost);
        SpiderControl.Identity id = blob == null ? null : identityFromBytes(uid, stored.optLong("dev"), blob);
        if (blob != null && id == null) {
            lost[0] = true;
        }
        return id;
    }

    /** Devices of other members seen in the chat, trusted or not. */
    private static int knownOthers(ChatState st, SpiderControl.Identity me) {
        int n = 0;
        for (String k : st.members) {
            SpiderControl.Bundle b = devices.get(k);
            if (b != null && !isRemoved(st, b.userId) && !k.equals(me.bundle.key())) {
                n++;
            }
        }
        return n;
    }

    /** Trust on first use: false if this device was seen before with another signing key. {@code b} comes from a packet it has signed. */
    private static boolean pin(SpiderControl.Bundle b) {
        String k = b.key();
        SpiderControl.Bundle known = devices.get(k);
        if (known == null) {
            devices.put(k, b);
            for (ChatState st : chats.values()) {
                st.trustDirty = true; // vouches about this device may count now
            }
            return true;
        }
        if (!SpiderCrypto.constantTimeEquals(known.ed25519, b.ed25519)) {
            return false;
        }
        if (!SpiderCrypto.constantTimeEquals(known.x25519, b.x25519) || !SpiderCrypto.constantTimeEquals(known.mlkem, b.mlkem)) {
            // Signed by the same device: these are the keys it opens a chat key with.
            devices.put(k, b);
            for (ChatState st : chats.values()) {
                st.trustDirty = true;
            }
        }
        return true;
    }

    private static void pruneDmRotationsLocked(ChatState st, long now) {
        long cutoff = now - ONE_DAY_SECONDS;
        for (Iterator<Long> it = st.dmNewDeviceRotations.iterator(); it.hasNext(); ) {
            Long ts = it.next();
            if (ts == null || ts < cutoff) {
                it.remove();
            }
        }
    }

    /** Own new devices (same account) eligible for optional 1-tap encrypted archive transfer (A2). */
    public static List<Device> pendingHistoryOffers(int account, long dialogId) {
        ensureLoaded();
        List<Device> out = new ArrayList<>();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || !isPrivateChat(dialogId)) {
            return out;
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            SpiderControl.Identity me = identities.get(uid);
            if (st == null || !st.enabled || st.historyOffers.isEmpty()) {
                return out;
            }
            for (String k : st.historyOffers) {
                SpiderControl.Bundle b = bundleOf(uid, dialogId, k);
                if (b == null || b.userId != uid || (me != null && k.equals(me.bundle.key()))) {
                    continue;
                }
                if (!isTrusted(uid, dialogId, b.userId, b.deviceId)) {
                    continue; // Wait until device is confirmed first
                }
                Device d = new Device();
                d.key = k;
                d.userId = b.userId;
                d.code = SpiderV2Manager.safetyCode16(b.ed25519);
                d.fullCode = SpiderV2Manager.fullSafetyCode24(b.ed25519);
                d.state = STATE_TRUSTED;
                d.myAccount = true;
                out.add(d);
            }
        }
        return out;
    }

    /** Dismisses an own-device history transfer prompt for this chat. */
    public static void dismissHistoryOffer(int account, long dialogId, String deviceKey) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || deviceKey == null) {
            return;
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            if (st != null && st.historyOffers.remove(deviceKey)) {
                save();
            }
        }
    }

    /**
     * Builds an encrypted, Ed25519-signed own-device archive transfer packet ({@code SPHT})
     * addressed strictly to another device of the SAME account ({@code target.userId == ownerUid}).
     */
    public static byte[] buildOwnHistoryTransfer(int account, long dialogId, String targetDeviceKey) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || targetDeviceKey == null) {
            return null;
        }
        SpiderControl.Identity me;
        SpiderControl.Bundle target;
        synchronized (lock) {
            me = identities.get(uid);
            target = bundleOf(uid, dialogId, targetDeviceKey);
            if (me == null || target == null || target.userId != uid || target.deviceId == me.bundle.deviceId) {
                return null;
            }
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            if (st != null) {
                if (isRejectedOrRemoved(uid, dialogId, target.userId, target.deviceId)) {
                    return null;
                }
                st.historyOffers.remove(targetDeviceKey);
                save();
            }
        }
        try {
            List<SpiderArchiveCodec.Record> records = dialogId != 0
                    ? SpiderArchive.exportForDialog(uid, dialogId, 0)
                    : SpiderArchive.exportAll(uid, null);
            return SpiderHistoryTransfer.sealForOwnDevice(me, target, dialogId, records, SpiderKeys.now());
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /** Sends an encrypted own-device archive transfer packet via Saved Messages (.spiderhistory). */
    public static boolean sendOwnHistoryToDevice(int account, long dialogId, String targetDeviceKey) {
        long uid = SpiderKeys.uidOf(account);
        byte[] packet = buildOwnHistoryTransfer(account, dialogId, targetDeviceKey);
        if (uid == 0 || packet == null || packet.length == 0 || org.telegram.messenger.ApplicationLoader.applicationContext == null) {
            return false;
        }
        try {
            java.io.File dir = new java.io.File(org.telegram.messenger.ApplicationLoader.applicationContext.getCacheDir(), "spider_transfer");
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String safeTarget = targetDeviceKey.replace(':', '_');
            java.io.File out = new java.io.File(dir, "spidergram-history-" + dialogId + "-" + safeTarget + ".spiderhistory");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                fos.write(packet);
                fos.getFD().sync();
            }
            SpiderTransfers.send(account, uid, out, null);
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /**
     * Verifies and atomically imports an encrypted {@code SPHT} own-device archive transfer packet.
     * Enforces {@code senderUid == ownerUid} and Ed25519 signature by a known non-rejected own device.
     * Returns number of imported records, or -1 if rejected.
     */
    public static int importOwnHistoryTransfer(int account, byte[] packet) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || packet == null || packet.length < 66) {
            return -1;
        }
        ByteBuffer hb = ByteBuffer.wrap(packet, 0, 66);
        byte[] magic = new byte[4];
        hb.get(magic);
        if (magic[0] != 'S' || magic[1] != 'P' || magic[2] != 'H' || magic[3] != 'T') {
            return -1;
        }
        hb.get(); // version
        hb.get(); // kind
        long dialogId = hb.getLong();
        long senderUid = hb.getLong();
        long senderDeviceId = hb.getLong();
        if (senderUid != uid) {
            return -1; // strictly own-device only in A2
        }
        SpiderControl.Identity me;
        SpiderControl.Bundle senderBundle;
        synchronized (lock) {
            me = identities.get(uid);
            senderBundle = bundleOf(uid, dialogId, senderUid + ":" + senderDeviceId);
            if (me == null || senderBundle == null) {
                return -1;
            }
            if (dialogId != 0 && isRejectedOrRemoved(uid, dialogId, senderUid, senderDeviceId)) {
                return -1;
            }
        }
        SpiderHistoryTransfer.OpenedTransfer opened = SpiderV2Manager.openHistoryTransfer(uid, packet, senderBundle, me);
        if (opened == null || opened.senderUid != uid) {
            return -1;
        }
        return SpiderArchive.importRecordsAtomic(uid, opened.records);
    }

    // ---- Release B: admin explicit 30-day group history transfer --------------------------------

    private static final long ADMIN_HISTORY_WINDOW_SEC = 30L * 86400L;

    /**
     * Builds an encrypted, Ed25519-signed admin 30-day group history transfer packet ({@code SPHT},
     * kind 2). Never includes view-once records. Returns null if caller is not an admin or no records.
     */
    public static byte[] buildAdminHistoryTransfer(int account, long dialogId, String targetDeviceKey) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || dialogId >= 0 || targetDeviceKey == null || !isChatAdmin(account, dialogId, uid)) {
            return null;
        }
        SpiderControl.Identity me;
        SpiderControl.Bundle target;
        synchronized (lock) {
            me = identities.get(uid);
            target = bundleOf(uid, dialogId, targetDeviceKey);
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            if (me == null || target == null || st == null || !st.enabled) {
                return null;
            }
            if (target.userId == uid && target.deviceId == me.bundle.deviceId) {
                return null;
            }
            if (isRejectedOrRemoved(uid, dialogId, target.userId, target.deviceId)) {
                return null;
            }
        }
        try {
            long minDate = Math.max(0L, SpiderKeys.now() - ADMIN_HISTORY_WINDOW_SEC);
            List<SpiderArchiveCodec.Record> records = SpiderArchive.exportForDialog(uid, dialogId, (int) minDate);
            if (records.isEmpty()) {
                return new byte[0];
            }
            return SpiderHistoryTransfer.sealForAdminGroup(me, target, dialogId, records, SpiderKeys.now());
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * Explicitly sends a 30-day group history archive packet to a target device into the group chat
     * with a visible audit line naming who shared history with whom. Never invoked automatically.
     */
    public static int sendAdminHistoryToDevice(int account, long dialogId, String targetDeviceKey) {
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || dialogId >= 0 || targetDeviceKey == null || org.telegram.messenger.ApplicationLoader.applicationContext == null) {
            return -1;
        }
        byte[] packet = buildAdminHistoryTransfer(account, dialogId, targetDeviceKey);
        if (packet == null) {
            return -1;
        }
        if (packet.length == 0) {
            return 0;
        }
        SpiderControl.Bundle target = bundleOf(uid, dialogId, targetDeviceKey);
        if (target == null) {
            return -1;
        }
        String caption = String.format(SpiderStrings.ADMIN_HISTORY_LINE,
                SpiderForward.nameOf(MessagesController.getInstance(account).getUser(uid)),
                SpiderForward.nameOf(MessagesController.getInstance(account).getUser(target.userId)), SpiderV2Manager.safetyCode16(target.ed25519));
        try {
            java.io.File dir = new java.io.File(org.telegram.messenger.ApplicationLoader.applicationContext.getCacheDir(), "spider_transfer");
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String safeTarget = targetDeviceKey.replace(':', '_');
            java.io.File out = new java.io.File(dir, "spidergram-admin30d-" + (-dialogId) + "-" + safeTarget + ".spiderhistory");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                fos.write(packet);
                fos.getFD().sync();
            }
            SpiderTransfers.send(account, dialogId, out, caption);
            return 1;
        } catch (Throwable e) {
            FileLog.e(e);
            return -1;
        }
    }

    /**
     * Opens, verifies, and imports an admin 30-day group history packet ({@code KIND_ADMIN_GROUP}).
     * Every record's {@code v2Auth} Ed25519 signature is checked against pinned peer keys:
     * - valid pinned signature -> verified author;
     * - missing signature or unknown device -> marked "передано админом" (no trusted lock);
     * - forged/invalid signature -> record rejected!
     * {@link SpiderTransfers#WAITS} if it is not known yet who manages the group or whether the sender is to be trusted.
     */
    public static int importAdminHistoryTransfer(int account, long dialogId, long transportSenderUid, byte[] packet) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || dialogId >= 0 || packet == null || packet.length < 66) {
            return -1;
        }
        ByteBuffer hb = ByteBuffer.wrap(packet, 0, 66);
        byte[] magic = new byte[4];
        hb.get(magic);
        if (magic[0] != 'S' || magic[1] != 'P' || magic[2] != 'H' || magic[3] != 'T') {
            return -1;
        }
        hb.get(); // version
        byte kind = hb.get();
        if (kind != SpiderHistoryTransfer.KIND_ADMIN_GROUP) {
            return -1;
        }
        long packetDialog = hb.getLong();
        long senderUid = hb.getLong();
        long senderDeviceId = hb.getLong();
        long targetUid = hb.getLong();
        if (packetDialog != dialogId || targetUid != uid) {
            return -1;
        }
        if (transportSenderUid > 0 && transportSenderUid != senderUid) {
            return -1;
        }
        if (account >= 0) {
            SpiderV2Engine.Roles roles = SpiderRoles.of(uid, dialogId);
            if (!roles.known()) {
                SpiderRoles.ask(account, uid, dialogId);
                return SpiderTransfers.WAITS;
            }
            if (!roles.isAdmin(senderUid)) {
                return -1;
            }
        }
        SpiderControl.Identity me;
        SpiderControl.Bundle senderBundle;
        synchronized (lock) {
            me = identities.get(uid);
            senderBundle = bundleOf(uid, dialogId, senderUid + ":" + senderDeviceId);
            ChatState st = chats.get(SpiderKeys.chatKey(uid, dialogId));
            if (senderBundle == null || st == null || !st.enabled) {
                return SpiderTransfers.WAITS;
            }
        }
        if (isRejectedOrRemoved(uid, dialogId, senderUid, senderDeviceId)) {
            return -1;
        }
        if (!isTrusted(uid, dialogId, senderUid, senderDeviceId)) {
            return SpiderTransfers.WAITS;
        }
        SpiderHistoryTransfer.OpenedTransfer opened = SpiderV2Manager.openHistoryTransfer(uid, packet, senderBundle, me);
        if (opened == null || opened.kind != SpiderHistoryTransfer.KIND_ADMIN_GROUP || opened.dialogId != dialogId) {
            return -1;
        }
        List<SpiderArchiveCodec.Record> accepted = new ArrayList<>();
        for (SpiderArchiveCodec.Record rec : opened.records) {
            if (rec == null || rec.dialogId != dialogId || rec.body == null) {
                continue;
            }
            if (rec.v2Auth != null && rec.v2Auth.length > 0) {
                SpiderV2Codec.V2AuthVerifyResult vr = SpiderV2Manager.verifyImportedAuth(
                        uid, dialogId, rec.senderId, rec.body, rec.isMedia(), rec.v2Auth);
                if (vr.status == SpiderV2Codec.V2AuthVerifyStatus.INVALID) {
                    continue; // forged or tampered message: drop strictly
                }
                if (vr.status == SpiderV2Codec.V2AuthVerifyStatus.UNVERIFIED_UNKNOWN_DEVICE) {
                    rec.flags |= SpiderArchiveCodec.FLAG_ADMIN_TRANSFERRED | SpiderArchiveCodec.FLAG_UNTRUSTED_LOCK;
                }
            } else {
                // Unsigned (v1 or missing v2Auth): mark explicitly as admin-transferred without trusted lock
                rec.flags |= SpiderArchiveCodec.FLAG_ADMIN_TRANSFERRED | SpiderArchiveCodec.FLAG_UNTRUSTED_LOCK;
            }
            accepted.add(rec);
        }
        int imported = SpiderArchive.importRecordsAtomic(uid, accepted);
        if (imported > 0) {
            for (SpiderArchiveCodec.Record rec : accepted) {
                if (rec.msgId != 0) {
                    if (rec.isAdminTransferred()) {
                        SpiderMarks.setFlags(uid, dialogId, rec.msgId, SpiderMarks.FLAG_ADMIN_TRANSFERRED);
                    } else {
                        SpiderMarks.mark(uid, dialogId, rec.msgId);
                    }
                }
            }
            if (account >= 0) {
                final int count = imported;
                Spidergram.toast(String.format(SpiderStrings.ADMIN_HISTORY_IMPORTED, count));
                AndroidUtilities.runOnUIThread(() -> SpidergramUi.onKeysChanged(uid, dialogId));
            }
        }
        return imported;
    }

    static long myDeviceId(long ownerUid) {
        ensureLoaded();
        synchronized (lock) {
            SpiderControl.Identity me = identities.get(ownerUid);
            return me == null ? 0 : me.bundle.deviceId;
        }
    }

    /** Returns this account's own device bundle code (24 digits, Ed25519-only v2 format) for "My devices" settings. */
    public static String myDeviceCode(int account) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) {
            return null;
        }
        byte[] ed = null;
        synchronized (lock) {
            SpiderControl.Identity me = identities.get(uid);
            if (me != null) {
                ed = me.bundle.ed25519;
            }
        }
        return ed != null ? SpiderV2Manager.fullSafetyCode24(ed) : SpiderV2Manager.myFullCode(uid);
    }

    // ---- v2 manager bridges (called under SpiderV2Manager's engineLock; NEVER call back into SpiderV2Manager) ---

    /** Returns existing v1 Identity (without creating one) so v2 keeps the exact same deviceId & Ed25519 key. */
    static SpiderControl.Identity existingIdentityForMigration(long ownerUid) {
        ensureLoaded();
        synchronized (lock) {
            return identities.get(ownerUid);
        }
    }

    static List<Long> listEnabledDialogsForUid(long ownerUid) {
        ensureLoaded();
        List<Long> out = new ArrayList<>();
        if (ownerUid == 0) {
            return out;
        }
        synchronized (lock) {
            for (ChatState st : chats.values()) {
                if (st.uid == ownerUid && st.enabled) {
                    out.add(st.dialogId);
                }
            }
        }
        return out;
    }

    /** Exports known v1 peers of a chat into v2 PeerDevice records, preserving trust, rejections, verified, and firstSeen. */
    static List<SpiderV2Engine.PeerDevice> exportV1PeersForMigration(long ownerUid, long dialogId) {
        ensureLoaded();
        List<SpiderV2Engine.PeerDevice> out = new ArrayList<>();
        if (ownerUid == 0 || dialogId == 0) {
            return out;
        }
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            SpiderControl.Identity me = identities.get(ownerUid);
            if (st == null) {
                return out;
            }
            SpiderTrust.Result t = trust(st);
            for (String k : st.members) {
                SpiderControl.Bundle b = devices.get(k);
                if (b == null || (me != null && k.equals(me.bundle.key()))) {
                    continue;
                }
                if (isRemoved(st, b.userId)) {
                    continue; // see peopleWhoLeft
                }
                boolean rejected = t.isRejected(k);
                boolean trusted = !rejected && t.isTrusted(k);
                boolean verified = isVerifiedLocked(st, k);
                boolean rejectedHere = false;
                long rejectedAt = 0L;
                if (rejected) {
                    rejectedHere = st.localRejected.contains(k);
                    for (SpiderControl.Vouch v : st.vouches.values()) {
                        if (!v.approves() && k.equals(v.targetKey())) {
                            rejectedHere |= me != null && me.bundle.key().equals(v.key());
                            rejectedAt = Math.max(rejectedAt, v.created);
                        }
                    }
                    if (rejectedAt == 0L) {
                        rejectedAt = SpiderKeys.now();
                    }
                }
                long firstSeen = st.firstSeen.containsKey(k) ? st.firstSeen.get(k) : st.joinedAt;
                int caps = SpiderCaps.levelOf(b.userId, b.deviceId);
                SpiderV2Engine.PeerDevice p = new SpiderV2Engine.PeerDevice(
                        b.userId, b.deviceId, b.ed25519.clone(),
                        trusted, rejected, rejectedAt, verified,
                        caps, 0, 0L, null, null, 0, firstSeen);
                p.rejectedHere = rejectedHere;
                out.add(p);
            }
        }
        return out;
    }

    /** Chats known to be on v2, by {@link SpiderKeys#chatKey}. */
    private static final Set<String> onV2 = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    static void noteOnV2(long ownerUid, long dialogId) {
        String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        if (onV2.contains(ck)) {
            return;
        }
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(ck);
            if (st != null) {
                onV2.add(ck);
                if (!st.onV2) {
                    st.onV2 = true;
                    save();
                }
            }
        }
    }

    static boolean wasOnV2(long ownerUid, long dialogId) {
        ensureLoaded();
        return onV2.contains(SpiderKeys.chatKey(ownerUid, dialogId));
    }

    static boolean sendControlRaw(int account, long dialogId, String wire) {
        return send(account, dialogId, wire);
    }

    static void onV2StateChanged(long ownerUid, long dialogId) {
        SpidergramUi.onKeysChanged(ownerUid, dialogId);
        SpiderEncryptionActivity.onStateChanged(ownerUid, dialogId);
    }

    static boolean isLegacyV1StaticKemErased(long ownerUid) {
        if (ownerUid == 0) {
            return false;
        }
        ensureLoaded();
        synchronized (lock) {
            return isLegacyV1StaticKemErasedLocked(identities.get(ownerUid));
        }
    }

    private static boolean isLegacyV1StaticKemErasedLocked(SpiderControl.Identity id) {
        return id != null && (SpiderControl.isAllZero(id.x25519Private) || SpiderControl.isAllZero(id.mlkemPrivate));
    }

    static void clearLegacyPeerNeedsUpdate(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) {
            return;
        }
        ensureLoaded();
        boolean changed = false;
        synchronized (lock) {
            ChatState st = chats.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (st != null && st.peerNeedsUpdateForV2) {
                st.peerNeedsUpdateForV2 = false;
                changed = true;
                save();
            }
        }
        if (changed) {
            AndroidUtilities.runOnUIThread(() -> onV2StateChanged(ownerUid, dialogId));
        }
    }

    /** Erases legacy static X25519 & ML-KEM private keys once all chats have migrated to v2 (keeps permanent Ed25519). */
    static void eraseLegacyV1StaticKemPair(long ownerUid) {
        eraseLegacyV1StaticKemPair(ownerUid, null);
    }

    static void eraseLegacyV1StaticKemPair(long ownerUid, Set<Long> expectedUpgradedWireChats) {
        if (ownerUid == 0) {
            return;
        }
        ensureLoaded();
        synchronized (lock) {
            SpiderControl.Identity id = identities.get(ownerUid);
            if (id == null) {
                return;
            }
            if (expectedUpgradedWireChats != null) {
                for (ChatState st : chats.values()) {
                    if (st.uid == ownerUid && st.enabled
                            && !expectedUpgradedWireChats.contains(Spidergram.wireChatId(ownerUid, st.dialogId))) {
                        return;
                    }
                }
            }
            boolean nonZero = !SpiderControl.isAllZero(id.x25519Private) || !SpiderControl.isAllZero(id.mlkemPrivate);
            if (!nonZero) {
                return;
            }
            java.util.Arrays.fill(id.x25519Private, (byte) 0);
            java.util.Arrays.fill(id.mlkemPrivate, (byte) 0);
            save();
        }
    }

    /** Returns list of all chats with Spidergram auto-exchange enabled for this account (for "Защита и копия"). */
    public static List<Long> listEnabledDialogs(int account) {
        ensureLoaded();
        long uid = SpiderKeys.uidOf(account);
        List<Long> out = new ArrayList<>();
        if (uid == 0) {
            return out;
        }
        synchronized (lock) {
            for (ChatState st : chats.values()) {
                if (st.uid == uid && st.enabled) {
                    out.add(st.dialogId);
                }
            }
        }
        return out;
    }

    /** Total number of pending device confirmations across all enabled chats of this account. */
    public static int totalPendingDecisions(int account) {
        int total = 0;
        for (long dialogId : listEnabledDialogs(account)) {
            total += needsDecision(account, dialogId).size();
        }
        return total;
    }

    private static String servedKey(int keyId, SpiderControl.Bundle b) {
        return keyId + ":" + b.userId + ":" + b.deviceId;
    }

    // ---- persistence ----------------------------------------------------------------------------

    private static void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (lock) {
            if (loaded || org.telegram.messenger.ApplicationLoader.applicationContext == null) {
                return;
            }
            try {
                JSONObject ids = new JSONObject(SpiderKeys.prefs().getString(PREF_IDENTITIES, "{}"));
                for (Iterator<String> it = ids.keys(); it.hasNext(); ) {
                    String uid = it.next();
                    boolean[] lost = new boolean[1];
                    SpiderControl.Identity id = readIdentity(Long.parseLong(uid), ids.getJSONObject(uid), lost);
                    if (id != null) {
                        identities.put(id.bundle.userId, id);
                    } else if (!lost[0]) {
                        unreadableIdentities.put(Long.parseLong(uid), ids.getJSONObject(uid));
                    }
                }
                JSONObject devs = new JSONObject(SpiderKeys.prefs().getString(PREF_DEVICES, "{}"));
                for (Iterator<String> it = devs.keys(); it.hasNext(); ) {
                    String k = it.next();
                    String[] parts = k.split(":");
                    byte[] pub = Base64.decode(devs.getString(k), Base64.NO_WRAP);
                    if (parts.length == 2 && pub.length == SpiderPq.ED25519_PUBLIC_BYTES + SpiderPq.X25519_BYTES + SpiderPq.MLKEM_PUBLIC_BYTES) {
                        devices.put(k, bundleFromBytes(Long.parseLong(parts[0]), Long.parseLong(parts[1]), pub));
                    }
                }
                JSONObject auto = new JSONObject(SpiderKeys.prefs().getString(PREF_AUTO, "{}"));
                for (Iterator<String> it = auto.keys(); it.hasNext(); ) {
                    String key = it.next();
                    JSONObject o = auto.getJSONObject(key);
                    long uid;
                    long dialogId;
                    int colon = key.indexOf(':');
                    if (colon > 0) {
                        uid = Long.parseLong(key.substring(0, colon));
                        dialogId = Long.parseLong(key.substring(colon + 1));
                    } else {
                        dialogId = Long.parseLong(key);
                        uid = o.getLong("uid");
                    }
                    if (uid == 0 || dialogId == 0) {
                        continue;
                    }
                    ChatState st = new ChatState(uid, dialogId);
                    st.enabled = o.optBoolean("on", true);
                    st.joinedAt = o.optLong("joined");
                    st.rotate = o.optBoolean("rotate");
                    st.rotateSince = o.optLong("rotSince");
                    st.needAnnounce = o.optBoolean("needAnn");
                    st.announcedAt = o.optLong("ann");
                    if (st.joinedAt == 0 && st.announcedAt > 0) {
                        // Do not use announcedAt (updated on re-announces): mark existing chats as joined long ago.
                        st.joinedAt = 1L;
                    }
                    st.unknownSeenAt = o.optLong("unk");
                    st.plainOk = o.optBoolean("plainOk");
                    st.plainOkV2Seq = o.optInt("plainOkV2Seq", -1);
                    Object remObj = o.opt("removedAt");
                    if (remObj instanceof JSONObject) {
                        JSONObject rm = (JSONObject) remObj;
                        for (Iterator<String> rit = rm.keys(); rit.hasNext(); ) {
                            String rk = rit.next();
                            try {
                                st.removedAt.put(Long.parseLong(rk), rm.optLong(rk, 1L));
                            } catch (NumberFormatException ignore) {
                            }
                        }
                    } else {
                        JSONArray removed = o.optJSONArray("removed");
                        for (int i = 0; removed != null && i < removed.length(); i++) {
                            st.removedAt.put(removed.getLong(i), 1L);
                        }
                    }
                    readTimes(o.optJSONObject("rejoinedAt"), st.rejoinedAt);
                    readTimes(o.optJSONObject("doubtAt"), st.doubtAt);
                    JSONObject sentObj = o.optJSONObject("vouchSent");
                    if (sentObj != null) {
                        for (Iterator<String> vit = sentObj.keys(); vit.hasNext(); ) {
                            String vk = vit.next();
                            st.vouchSentAt.put(vk, sentObj.optLong(vk));
                        }
                    }
                    JSONArray members = o.optJSONArray("members");
                    for (int i = 0; members != null && i < members.length(); i++) {
                        st.members.add(members.getString(i));
                    }
                    Object servedObj = o.opt("served");
                    if (servedObj instanceof JSONObject) {
                        JSONObject sm = (JSONObject) servedObj;
                        for (Iterator<String> sit = sm.keys(); sit.hasNext(); ) {
                            String sk = sit.next();
                            st.served.put(sk, sm.optLong(sk, 1L));
                        }
                    } else if (servedObj instanceof JSONArray) {
                        JSONArray sa = (JSONArray) servedObj;
                        for (int i = 0; i < sa.length(); i++) {
                            st.served.put(sa.getString(i), 1L);
                        }
                    }
                    JSONObject wantObj = o.optJSONObject("want");
                    if (wantObj != null) {
                        for (Iterator<String> wit = wantObj.keys(); wit.hasNext(); ) {
                            String wk = wit.next();
                            long wv = wantObj.optLong(wk);
                            if (wv > 0) {
                                st.wantedAfter.put(wk, wv);
                            }
                        }
                    }
                    JSONArray vouches = o.optJSONArray("vouches");
                    for (int i = 0; vouches != null && i < vouches.length(); i++) {
                        SpiderControl.Vouch v = SpiderControl.parseVouch(Base64.decode(vouches.getString(i), Base64.NO_WRAP));
                        if (v != null) {
                            st.vouches.put(v.id(), v);
                        }
                    }
                    JSONArray held = o.optJSONArray("held");
                    for (int i = 0; held != null && i < held.length(); i++) {
                        JSONObject h = held.getJSONObject(i);
                        byte[] secret = SpiderKeys.unwrap(h.getString("w"), new boolean[1]);
                        if (secret != null && secret.length == SpiderCrypto.KEY_BYTES) {
                            st.held.add(new HeldKey(h.getString("from"), secret, h.optLong("t")));
                        }
                    }
                    JSONArray asked = o.optJSONArray("asked");
                    for (int i = 0; asked != null && i < asked.length(); i++) {
                        st.askedKeys.add(asked.getInt(i));
                    }
                    JSONArray verified = o.optJSONArray("verified");
                    for (int i = 0; verified != null && i < verified.length(); i++) {
                        st.verified.add(verified.getString(i));
                    }
                    JSONObject verifiedKeys = o.optJSONObject("verifiedKeys");
                    if (verifiedKeys != null) {
                        for (Iterator<String> vit = verifiedKeys.keys(); vit.hasNext(); ) {
                            String vk = vit.next();
                            st.verifiedKeys.put(vk, Base64.decode(verifiedKeys.getString(vk), Base64.NO_WRAP));
                        }
                    } else {
                        for (String vk : st.verified) { // from a build that did not keep the key: the pinned one never changes
                            SpiderControl.Bundle b = devices.get(vk);
                            if (b != null) {
                                st.verifiedKeys.put(vk, b.ed25519.clone());
                            }
                        }
                    }
                    JSONArray autoAcc = o.optJSONArray("autoAcc");
                    for (int i = 0; autoAcc != null && i < autoAcc.length(); i++) {
                        st.autoAccepted.add(autoAcc.getString(i));
                    }
                    JSONArray locRej = o.optJSONArray("locRej");
                    for (int i = 0; locRej != null && i < locRej.length(); i++) {
                        st.localRejected.add(locRej.getString(i));
                    }
                    JSONObject seen = o.optJSONObject("seen");
                    if (seen != null) {
                        for (Iterator<String> sit = seen.keys(); sit.hasNext(); ) {
                            String sk = sit.next();
                            long sv = seen.optLong(sk);
                            if (sv > 0) {
                                st.firstSeen.put(sk, sv);
                            }
                        }
                    }
                    JSONObject issuers = o.optJSONObject("issuers");
                    if (issuers != null) {
                        for (Iterator<String> sit = issuers.keys(); sit.hasNext(); ) {
                            String sk = sit.next();
                            try {
                                st.issuers.put(Integer.parseInt(sk), issuers.getString(sk));
                            } catch (NumberFormatException ignore) {
                            }
                        }
                    }
                    addAll(st.proven, o.optJSONArray("proven"));
                    addAll(st.notices, o.optJSONArray("notices"));
                    addAll(st.rotatedForDevice, o.optJSONArray("rotDev"));
                    addAll(st.rotatedForUnconfirmed, o.optJSONArray("rotUnc"));
                    addAll(st.historyOffers, o.optJSONArray("histOff"));
                    st.peerOutdatedConfirmWarning = o.optBoolean("peerOldConf", false);
                    st.peerNeedsUpdateForV2 = o.optBoolean("pnu", false);
                    JSONArray dmRots = o.optJSONArray("dmRots");
                    for (int i = 0; dmRots != null && i < dmRots.length(); i++) {
                        st.dmNewDeviceRotations.add(dmRots.getLong(i));
                    }
                    st.migratedTo = o.optLong("movedTo");
                    st.onV2 = o.optBoolean("v2");
                    if (st.onV2) {
                        onV2.add(SpiderKeys.chatKey(uid, dialogId));
                    }
                    if (o.has("told")) {
                        addAll(st.told, o.optJSONArray("told"));
                    } else if (isPrivateChat(dialogId)) {
                        // From a build that did not keep this: who has taken part so far is no news.
                        for (String mk : st.members) {
                            if (!isHistoricalDevice(st, mk) || st.wantedAfter.containsKey(mk) || wasServedLocked(st, mk)) {
                                st.told.add(mk);
                            }
                        }
                    }
                    // Migration: devices already in members before firstSeen tracking stay senior.
                    for (String mk : st.members) {
                        if (!st.firstSeen.containsKey(mk)) {
                            st.firstSeen.put(mk, 1L);
                        }
                    }
                    chats.put(SpiderKeys.chatKey(uid, dialogId), st);
                }
                JSONArray out = new JSONArray(SpiderKeys.prefs().getString(PREF_OPT_OUT, "[]"));
                long defUid = SpiderKeys.defaultOwnerUid();
                for (int i = 0; i < out.length(); i++) {
                    Object item = out.get(i);
                    if (item instanceof String && ((String) item).indexOf(':') > 0) {
                        optedOut.add((String) item);
                    } else if (defUid != 0) {
                        try {
                            long d = Long.parseLong(String.valueOf(item));
                            optedOut.add(SpiderKeys.chatKey(defUid, d));
                        } catch (NumberFormatException ignore) {
                        }
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            recomputeAnyLocked();
            loaded = true;
        }
    }

    private static void addAll(java.util.Collection<String> to, JSONArray from) throws Exception {
        for (int i = 0; from != null && i < from.length(); i++) {
            to.add(from.getString(i));
        }
    }

    private static boolean wasServedLocked(ChatState st, String device) {
        String suffix = ":" + device;
        for (String sk : st.served.keySet()) {
            if (sk.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static final class ChatSnapshot {
        final String key;
        final long uid;
        final boolean enabled;
        final long joinedAt;
        final boolean rotate;
        final long rotateSince;
        final boolean needAnnounce;
        final long announcedAt;
        final long unknownSeenAt;
        final boolean plainOk;
        final int plainOkV2Seq;
        final Map<Long, Long> removedAt;
        final Map<Long, Long> rejoinedAt;
        final Map<Long, Long> doubtAt;
        final Map<String, Long> vouchSentAt;
        final List<String> members;
        final Map<String, Long> served;
        final Map<String, Long> wantedAfter;
        final List<SpiderControl.Vouch> vouches;
        final List<HeldKey> held;
        final List<Integer> askedKeys;
        final List<String> verified;
        final Map<String, byte[]> verifiedKeys;
        final boolean onV2;
        final List<String> autoAccepted;
        final List<String> localRejected;
        final Map<String, Long> firstSeen;
        final Map<Integer, String> issuers;
        final List<String> proven;
        final List<String> told;
        final List<String> notices;
        final List<String> rotatedForDevice;
        final List<Long> dmNewDeviceRotations;
        final List<String> rotatedForUnconfirmed;
        final boolean peerOutdatedConfirmWarning;
        final boolean peerNeedsUpdateForV2;
        final List<String> historyOffers;
        final long migratedTo;

        ChatSnapshot(String key, ChatState st) {
            this.key = key;
            this.uid = st.uid;
            this.enabled = st.enabled;
            this.joinedAt = st.joinedAt;
            this.rotate = st.rotate;
            this.rotateSince = st.rotateSince;
            this.needAnnounce = st.needAnnounce;
            this.announcedAt = st.announcedAt;
            this.unknownSeenAt = st.unknownSeenAt;
            this.plainOk = st.plainOk;
            this.plainOkV2Seq = st.plainOkV2Seq;
            this.removedAt = st.removedAt.isEmpty() ? Collections.<Long, Long>emptyMap() : new HashMap<>(st.removedAt);
            this.rejoinedAt = st.rejoinedAt.isEmpty() ? Collections.<Long, Long>emptyMap() : new HashMap<>(st.rejoinedAt);
            this.doubtAt = new HashMap<>(st.doubtAt);
            this.vouchSentAt = new HashMap<>(st.vouchSentAt);
            this.members = new ArrayList<>(st.members);
            this.served = new HashMap<>(st.served);
            this.wantedAfter = st.wantedAfter.isEmpty() ? Collections.<String, Long>emptyMap() : new HashMap<>(st.wantedAfter);
            this.vouches = new ArrayList<>(st.vouches.values());
            this.held = new ArrayList<>(st.held);
            this.askedKeys = st.askedKeys.isEmpty() ? Collections.<Integer>emptyList() : new ArrayList<>(st.askedKeys);
            this.verified = st.verified.isEmpty() ? Collections.<String>emptyList() : new ArrayList<>(st.verified);
            this.autoAccepted = st.autoAccepted.isEmpty() ? Collections.<String>emptyList() : new ArrayList<>(st.autoAccepted);
            this.localRejected = st.localRejected.isEmpty() ? Collections.<String>emptyList() : new ArrayList<>(st.localRejected);
            this.firstSeen = st.firstSeen.isEmpty() ? Collections.<String, Long>emptyMap() : new HashMap<>(st.firstSeen);
            this.issuers = st.issuers.isEmpty() ? Collections.<Integer, String>emptyMap() : new HashMap<>(st.issuers);
            this.proven = st.proven.isEmpty() ? Collections.<String>emptyList() : new ArrayList<>(st.proven);
            this.told = isPrivateChat(st.dialogId) ? new ArrayList<>(st.told) : null;
            this.notices = st.notices.isEmpty() ? Collections.<String>emptyList() : new ArrayList<>(st.notices);
            this.rotatedForDevice = st.rotatedForDevice.isEmpty() ? Collections.<String>emptyList() : new ArrayList<>(st.rotatedForDevice);
            this.dmNewDeviceRotations = st.dmNewDeviceRotations.isEmpty() ? Collections.<Long>emptyList() : new ArrayList<>(st.dmNewDeviceRotations);
            this.rotatedForUnconfirmed = st.rotatedForUnconfirmed.isEmpty() ? Collections.<String>emptyList() : new ArrayList<>(st.rotatedForUnconfirmed);
            this.peerOutdatedConfirmWarning = st.peerOutdatedConfirmWarning;
            this.peerNeedsUpdateForV2 = st.peerNeedsUpdateForV2;
            this.historyOffers = st.historyOffers.isEmpty() ? Collections.<String>emptyList() : new ArrayList<>(st.historyOffers);
            this.migratedTo = st.migratedTo;
            this.verifiedKeys = new HashMap<>(st.verifiedKeys);
            this.onV2 = st.onV2;
        }
    }

    private static final class StateSnapshot {
        final List<SpiderControl.Identity> identities;
        final Map<Long, JSONObject> unreadableIdentities;
        final Map<String, SpiderControl.Bundle> devices;
        final List<ChatSnapshot> chats;
        final List<String> optedOut;

        StateSnapshot(List<SpiderControl.Identity> identities, Map<Long, JSONObject> unreadableIdentities, Map<String, SpiderControl.Bundle> devices,
                      List<ChatSnapshot> chats, List<String> optedOut) {
            this.identities = identities;
            this.unreadableIdentities = unreadableIdentities;
            this.devices = devices;
            this.chats = chats;
            this.optedOut = optedOut;
        }
    }

    /** Caller holds {@link #lock}. Schedules a coalesced background write outside {@link #lock}. */
    private static void save() {
        saveVersion++;
        if (saveQueued) {
            return;
        }
        saveQueued = true;
        Utilities.globalQueue.postRunnable(SpiderAuto::flushSave, SAVE_COALESCE_MS);
    }

    /** Flushes any pending state changes synchronously outside {@link #lock}. */
    static void flushSave() {
        if (org.telegram.messenger.ApplicationLoader.applicationContext == null) {
            return;
        }
        synchronized (saveWriteLock) {
            StateSnapshot snap;
            long version;
            synchronized (lock) {
                saveQueued = false;
                if (saveVersion == savedVersion) {
                    return;
                }
                version = saveVersion;
                snap = snapshotLocked();
            }
            if (writeSnapshot(snap)) {
                synchronized (lock) {
                    if (version > savedVersion) {
                        savedVersion = version;
                    }
                }
            }
        }
    }

    /** Caller holds {@link #lock}. Fast in-memory copy of immutable values so JSON/Keystore/IO run off-lock. */
    private static StateSnapshot snapshotLocked() {
        List<SpiderControl.Identity> ids = new ArrayList<>(identities.values());
        Map<String, SpiderControl.Bundle> devs = new HashMap<>(devices);
        List<ChatSnapshot> cs = new ArrayList<>(chats.size());
        for (Map.Entry<String, ChatState> e : chats.entrySet()) {
            cs.add(new ChatSnapshot(e.getKey(), e.getValue()));
        }
        List<String> out = new ArrayList<>(optedOut);
        return new StateSnapshot(ids, new HashMap<>(unreadableIdentities), devs, cs, out);
    }

    /** Runs outside {@link #lock} on a background thread (or via {@link #flushSave}). */
    private static boolean writeSnapshot(StateSnapshot snap) {
        try {
            JSONObject ids = new JSONObject();
            for (Map.Entry<Long, JSONObject> e : snap.unreadableIdentities.entrySet()) {
                ids.put(Long.toString(e.getKey()), e.getValue());
            }
            for (SpiderControl.Identity id : snap.identities) {
                JSONObject o = new JSONObject();
                o.put("dev", id.bundle.deviceId);
                o.put("w", SpiderKeys.wrap(identityToBytes(id)));
                ids.put(Long.toString(id.bundle.userId), o);
            }
            JSONObject devs = new JSONObject();
            for (Map.Entry<String, SpiderControl.Bundle> e : snap.devices.entrySet()) {
                SpiderControl.Bundle b = e.getValue();
                devs.put(e.getKey(), Base64.encodeToString(SpiderControl.concat(b.ed25519, b.x25519, b.mlkem), Base64.NO_WRAP));
            }
            JSONObject auto = new JSONObject();
            for (ChatSnapshot st : snap.chats) {
                JSONObject o = new JSONObject();
                o.put("uid", st.uid);
                if (!st.enabled) {
                    o.put("on", false);
                }
                if (st.joinedAt > 0) {
                    o.put("joined", st.joinedAt);
                }
                o.put("rotate", st.rotate);
                o.put("rotSince", st.rotateSince);
                o.put("needAnn", st.needAnnounce);
                o.put("ann", st.announcedAt);
                o.put("unk", st.unknownSeenAt);
                if (st.plainOk) {
                    o.put("plainOk", true);
                    if (st.plainOkV2Seq >= 0) {
                        o.put("plainOkV2Seq", st.plainOkV2Seq);
                    }
                }
                if (!st.removedAt.isEmpty()) {
                    JSONObject rm = new JSONObject();
                    for (Map.Entry<Long, Long> re : st.removedAt.entrySet()) {
                        rm.put(Long.toString(re.getKey()), re.getValue());
                    }
                    o.put("removedAt", rm);
                }
                if (!st.rejoinedAt.isEmpty()) {
                    JSONObject rj = new JSONObject();
                    for (Map.Entry<Long, Long> re : st.rejoinedAt.entrySet()) {
                        rj.put(Long.toString(re.getKey()), re.getValue());
                    }
                    o.put("rejoinedAt", rj);
                }
                if (!st.doubtAt.isEmpty()) {
                    JSONObject dj = new JSONObject();
                    for (Map.Entry<Long, Long> de : st.doubtAt.entrySet()) {
                        dj.put(Long.toString(de.getKey()), de.getValue());
                    }
                    o.put("doubtAt", dj);
                }
                if (!st.vouchSentAt.isEmpty()) {
                    o.put("vouchSent", new JSONObject(st.vouchSentAt));
                }
                o.put("members", new JSONArray(st.members));
                JSONObject servedObj = new JSONObject();
                for (Map.Entry<String, Long> se : st.served.entrySet()) {
                    servedObj.put(se.getKey(), se.getValue());
                }
                o.put("served", servedObj);
                if (!st.wantedAfter.isEmpty()) {
                    JSONObject wantObj = new JSONObject();
                    for (Map.Entry<String, Long> we : st.wantedAfter.entrySet()) {
                        wantObj.put(we.getKey(), we.getValue());
                    }
                    o.put("want", wantObj);
                }
                JSONArray vouches = new JSONArray();
                for (SpiderControl.Vouch v : st.vouches) {
                    vouches.put(Base64.encodeToString(v.raw, Base64.NO_WRAP));
                }
                o.put("vouches", vouches);
                JSONArray held = new JSONArray();
                for (HeldKey h : st.held) {
                    JSONObject j = new JSONObject();
                    j.put("from", h.from);
                    j.put("w", SpiderKeys.wrap(h.secret));
                    j.put("t", h.created);
                    held.put(j);
                }
                o.put("held", held);
                if (!st.askedKeys.isEmpty()) {
                    o.put("asked", new JSONArray(st.askedKeys));
                }
                if (!st.verified.isEmpty()) {
                    o.put("verified", new JSONArray(st.verified));
                }
                if (!st.verified.isEmpty() || !st.verifiedKeys.isEmpty()) {
                    JSONObject verifiedKeys = new JSONObject();
                    for (Map.Entry<String, byte[]> ve : st.verifiedKeys.entrySet()) {
                        verifiedKeys.put(ve.getKey(), Base64.encodeToString(ve.getValue(), Base64.NO_WRAP));
                    }
                    o.put("verifiedKeys", verifiedKeys);
                }
                if (st.onV2) {
                    o.put("v2", true);
                }
                if (!st.autoAccepted.isEmpty()) {
                    o.put("autoAcc", new JSONArray(st.autoAccepted));
                }
                if (!st.localRejected.isEmpty()) {
                    o.put("locRej", new JSONArray(st.localRejected));
                }
                if (!st.firstSeen.isEmpty()) {
                    JSONObject seen = new JSONObject();
                    for (Map.Entry<String, Long> se : st.firstSeen.entrySet()) {
                        seen.put(se.getKey(), se.getValue());
                    }
                    o.put("seen", seen);
                }
                if (!st.issuers.isEmpty()) {
                    JSONObject issuers = new JSONObject();
                    for (Map.Entry<Integer, String> ie : st.issuers.entrySet()) {
                        if (SpiderKeys.byId(st.uid, ie.getKey()) != null) {
                            issuers.put(Integer.toString(ie.getKey()), ie.getValue());
                        }
                    }
                    o.put("issuers", issuers);
                }
                if (!st.proven.isEmpty()) {
                    o.put("proven", new JSONArray(st.proven));
                }
                if (st.told != null) {
                    o.put("told", new JSONArray(st.told));
                }
                if (!st.notices.isEmpty()) {
                    o.put("notices", new JSONArray(st.notices));
                }
                if (!st.rotatedForDevice.isEmpty()) {
                    o.put("rotDev", new JSONArray(st.rotatedForDevice));
                }
                if (!st.dmNewDeviceRotations.isEmpty()) {
                    o.put("dmRots", new JSONArray(st.dmNewDeviceRotations));
                }
                if (!st.rotatedForUnconfirmed.isEmpty()) {
                    o.put("rotUnc", new JSONArray(st.rotatedForUnconfirmed));
                }
                if (st.peerOutdatedConfirmWarning) {
                    o.put("peerOldConf", true);
                }
                if (st.peerNeedsUpdateForV2) {
                    o.put("pnu", true);
                }
                if (!st.historyOffers.isEmpty()) {
                    o.put("histOff", new JSONArray(st.historyOffers));
                }
                if (st.migratedTo != 0) {
                    o.put("movedTo", st.migratedTo);
                }
                auto.put(st.key, o);
            }
            SpiderKeys.prefs().edit()
                    .putString(PREF_IDENTITIES, ids.toString())
                    .putString(PREF_DEVICES, devs.toString())
                    .putString(PREF_AUTO, auto.toString())
                    .putString(PREF_OPT_OUT, new JSONArray(snap.optedOut).toString())
                    .commit();
            return true;
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    private static byte[] identityToBytes(SpiderControl.Identity id) {
        return SpiderControl.concat(id.ed25519Private, id.x25519Private, id.bundle.ed25519, id.bundle.x25519, id.bundle.mlkem, id.mlkemPrivate);
    }

    private static SpiderControl.Identity identityFromBytes(long uid, long deviceId, byte[] blob) {
        int fixed = 32 + 32 + SpiderPq.ED25519_PUBLIC_BYTES + SpiderPq.X25519_BYTES + SpiderPq.MLKEM_PUBLIC_BYTES;
        if (blob.length <= fixed) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(blob);
        byte[] edPriv = new byte[32];
        byte[] xPriv = new byte[32];
        byte[] edPub = new byte[SpiderPq.ED25519_PUBLIC_BYTES];
        byte[] xPub = new byte[SpiderPq.X25519_BYTES];
        byte[] kemPub = new byte[SpiderPq.MLKEM_PUBLIC_BYTES];
        byte[] kemPriv = new byte[blob.length - fixed];
        b.get(edPriv).get(xPriv).get(edPub).get(xPub).get(kemPub).get(kemPriv);
        return new SpiderControl.Identity(new SpiderControl.Bundle(uid, deviceId, edPub, xPub, kemPub), edPriv, xPriv, kemPriv);
    }

    private static SpiderControl.Bundle bundleFromBytes(long uid, long deviceId, byte[] pub) {
        ByteBuffer b = ByteBuffer.wrap(pub);
        byte[] ed = new byte[SpiderPq.ED25519_PUBLIC_BYTES];
        byte[] x = new byte[SpiderPq.X25519_BYTES];
        byte[] kem = new byte[SpiderPq.MLKEM_PUBLIC_BYTES];
        b.get(ed).get(x).get(kem);
        return new SpiderControl.Bundle(uid, deviceId, ed, x, kem);
    }
}
