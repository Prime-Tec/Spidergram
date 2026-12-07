/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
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
 * Automatic key exchange for a group ("option B": keys are kept, so history stays readable;
 * the group key changes every week and whenever someone leaves or a device is rejected).
 *
 * 1. Turning encryption on creates this device's identity (Ed25519 + X25519 + ML-KEM-768) and posts
 *    an ANNOUNCE with its public half.
 * 2. A new device gets nothing until a person approves it (a signed VOUCH, see SpiderTrust): its
 *    owner from an older device, or any member if the owner has no trusted device left. Approval is
 *    needed both ways: group keys go only to trusted devices and are taken only from them.
 * 3. Whoever holds the group key answers a trusted device with a KEYS message: the group key
 *    wrapped for that device. Answers are delayed a little and skipped if someone else answered.
 * 4. A member who opens the chat when the key is older than a week, or after someone left, makes a
 *    new key and sends it to every trusted device of the remaining members. Rejecting a device
 *    changes the key at once.
 *
 * Device keys are pinned on first sight: a different key for a known device is rejected and shown
 * as a warning. Comparing safety codes (by voice or in person) before approving makes even the
 * Telegram server unable to slip in a device of its own.
 */
public final class SpiderAuto {

    static final long ROTATE_AFTER = 7L * 24 * 3600;
    private static final long ANSWER_WINDOW = 3L * 24 * 3600;
    private static final long SERVE_HISTORY = 30L * 24 * 3600;
    private static final int SERVE_MAX_EPOCHS = 3;
    private static final long REANNOUNCE_GAP = 6L * 3600;
    /** How far in the future a received key may claim to be made (clock differences). */
    private static final long CLOCK_SKEW = 300;
    private static final int MAX_HELD_KEYS = 8;
    private static final int MAX_ASKED_KEYS = 32;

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

    private static final Object lock = new Object();
    private static final Random jitter = new Random();
    private static boolean loaded;
    private static final Map<Long, SpiderControl.Identity> identities = new HashMap<>();
    private static final Map<String, SpiderControl.Bundle> devices = new HashMap<>();
    private static final Map<Long, ChatState> chats = new HashMap<>();
    private static volatile boolean any;
    /** Chats where this device turned encryption off or deleted the keys: it does not rejoin by itself. */
    private static final Set<Long> optedOut = new HashSet<>();
    /** Who posted Spidergram messages (encrypted or key exchange) in a chat this device has not joined yet. */
    private static final Map<Long, Set<Long>> spiderSenders = new HashMap<>();

    private SpiderAuto() {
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
        final long dialogId;
        long uid;
        boolean rotate;
        /** If set, the pending rotation is needed only while no key is newer than this time. */
        long rotateSince;
        boolean needAnnounce;
        long announcedAt;
        long unknownSeenAt;
        final HashSet<Long> removed = new HashSet<>();
        final LinkedHashSet<String> members = new LinkedHashSet<>();
        final HashSet<String> served = new HashSet<>();
        final LinkedHashMap<String, SpiderControl.Vouch> vouches = new LinkedHashMap<>();
        final ArrayList<HeldKey> held = new ArrayList<>();
        /** Unknown key ids that already triggered one re-announce, so old history never loops. */
        final LinkedHashSet<Integer> askedKeys = new LinkedHashSet<>();
        /** Device keys whose safety code the user locally marked as verified. */
        final HashSet<String> verified = new HashSet<>();
        /** Earliest Unix timestamp (Telegram message.date) each device was seen in this chat. */
        final HashMap<String, Long> firstSeen = new HashMap<>();
        /** Last computed trust; recomputed when null or dirty. */
        SpiderTrust.Result trust;
        boolean trustDirty;

        ChatState(long dialogId) {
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
    }

    /** One device of the chat, for the device list and the approval prompts. */
    public static final class Device {
        public String key;
        public long userId;
        public String code;
        public int state;
        public boolean myAccount;
        public boolean left;
        /** Another device of the same person is trusted, so only that person should approve this one. */
        public boolean ownerHasOther;
        /** This device sent us a group key that waits for our approval. */
        public boolean sentKey;
        public long approvedByUser;
        /** True if this phone locally marked the safety code as verified. */
        public boolean verified;
        /** True if trusted automatically in a private chat (no manual approval needed). */
        public boolean autoTrusted;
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
            ChatState st = new ChatState(dialogId);
            st.uid = uid;
            st.announcedAt = SpiderKeys.now();
            chats.put(dialogId, st);
            devices.put(me.bundle.key(), me.bundle);
            st.members.add(me.bundle.key());
            for (SpiderControl.Bundle b : others) {
                devices.put(b.key(), b);
                st.members.add(b.key());
            }
            any = true;
            for (SpiderControl.Bundle b : others) {
                SpiderControl.Vouch v = SpiderControl.parseVouch(SpiderControl.vouchBytes(me, Spidergram.wireChatId(dialogId), b, SpiderControl.VERDICT_APPROVE, SpiderKeys.now()));
                st.vouches.put(v.id(), v);
            }
            st.trustDirty = true;
            save();
        }
        if (!SpiderKeys.hasKeys(dialogId)) {
            SpiderKeys.generate(dialogId);
        }
        SpiderKeys.setSendEnabled(dialogId, true);
    }

    /** Test branch only: simulates a pre-v29 DM member (in members without firstSeen or vouches), then reloads through ensureLoaded(). */
    static void e2eAddLegacyMember(long dialogId, SpiderControl.Bundle legacy) {
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st == null) {
                return;
            }
            devices.put(legacy.key(), legacy);
            st.members.add(legacy.key());
            st.firstSeen.remove(legacy.key());
            st.trustDirty = true;
            save();
            // Force a real reload through ensureLoaded() so migration of missing "seen" entries is exercised end-to-end.
            identities.clear();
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

    public static boolean isAuto(long dialogId) {
        ensureLoaded();
        if (!any) {
            return false;
        }
        synchronized (lock) {
            return chats.containsKey(dialogId);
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

    /**
     * The user id this phone uses in a chat (the account that joined it), or the current account's
     * if it has not joined yet. A private chat's wire id is made from it.
     */
    static long uidOf(long dialogId) {
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st != null && st.uid != 0) {
                return st.uid;
            }
        }
        long uid = UserConfig.getInstance(UserConfig.selectedAccount).getClientUserId();
        if (uid != 0) {
            return uid;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated()) {
                return config.getClientUserId();
            }
        }
        return 0;
    }

    /** Null if this device does not take part in the chat's key exchange (it cannot sign for it). */
    static Self self(long dialogId) {
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st == null) {
                return null;
            }
            SpiderControl.Identity me = identities.get(st.uid);
            int account = accountFor(st.uid);
            return me == null || account < 0 ? null : new Self(account, st.uid, me);
        }
    }

    /** Everybody who may have written an encrypted message of this chat: the owners of the devices seen there and this person. */
    static Set<Long> people(long dialogId) {
        ensureLoaded();
        LinkedHashSet<Long> out = new LinkedHashSet<>();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st != null) {
                out.add(st.uid);
                for (String k : st.members) {
                    out.add(SpiderTrust.userOf(k));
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
     * it; null if this device does not take part in the key exchange here.
     */
    static List<String> trustedOthers(long dialogId) {
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            SpiderControl.Identity me = st == null ? null : identities.get(st.uid);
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

    /** True if this device is pinned, currently trusted in this chat, and its owner has not left. */
    static boolean isTrusted(long dialogId, long userId, long deviceId) {
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st == null || st.removed.contains(userId)) {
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
    static boolean isRejectedOrRemoved(long dialogId, long userId, long deviceId) {
        ensureLoaded();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st == null) {
                return false;
            }
            return st.removed.contains(userId) || trust(st).isRejected(userId + ":" + deviceId);
        }
    }

    /**
     * A key-exchange message that came over the backup channel. It is handled like the Telegram
     * copy (which may come later; handling it twice changes nothing), but it is not shown: the
     * Telegram copy shows it when it arrives.
     */
    static void onRelayControl(long dialogId, long senderId, String wire, long date) {
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.message = wire;
        m.date = (int) date;
        onControl(m, dialogId, senderId, true);
    }

    public static Status status(int account, long dialogId) {
        ensureLoaded();
        Status s = new Status();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            s.auto = st != null;
            if (st != null) {
                s.devices = st.members.size();
            }
            SpiderControl.Identity me = identities.get(UserConfig.getInstance(account).getClientUserId());
            s.myCode = me == null ? null : me.bundle.code();
        }
        for (Device d : devices(account, dialogId)) {
            if (d.state == STATE_PENDING && !d.left) {
                s.pending++;
            }
        }
        List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
        s.keyCreated = keys.isEmpty() ? 0 : keys.get(0).created;
        s.waitingForKey = s.auto && keys.isEmpty();
        return s;
    }

    /** Every known device of the chat except this one: trusted first, then waiting, then rejected. */
    public static List<Device> devices(int account, long dialogId) {
        ensureLoaded();
        List<Device> out = new ArrayList<>();
        long self = UserConfig.getInstance(account).getClientUserId();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            SpiderControl.Identity me = identities.get(self);
            if (st == null) {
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
                d.code = b.code();
                d.state = trust.isRejected(k) ? STATE_REJECTED : trust.isTrusted(k) ? STATE_TRUSTED : STATE_PENDING;
                d.myAccount = b.userId == self;
                d.left = st.removed.contains(b.userId);
                d.ownerHasOther = trust.ownerHasOtherTrusted(k);
                d.sentKey = withKeys.contains(k);
                String by = trust.approvedBy.get(k);
                d.approvedByUser = by == null ? 0 : SpiderTrust.userOf(by);
                d.verified = st.verified.contains(k) || (d.approvedByUser != 0 && d.approvedByUser == self);
                d.autoTrusted = isPrivateChat(dialogId) && d.state == STATE_TRUSTED && d.approvedByUser == 0;
                out.add(d);
            }
        }
        Collections.sort(out, (a, b) -> a.state != b.state ? Integer.compare(a.state, b.state) : Long.compare(a.userId, b.userId));
        return out;
    }

    /** Devices waiting for a decision this person may take (see {@link #approve}). Private chats auto-trust. */
    public static List<Device> needsDecision(int account, long dialogId) {
        if (isPrivateChat(dialogId)) {
            return Collections.emptyList();
        }
        List<Device> out = new ArrayList<>();
        for (Device d : devices(account, dialogId)) {
            if (d.state == STATE_PENDING && !d.left) {
                out.add(d);
            }
        }
        return out;
    }

    /** Optional local safety-code verification toggle. In private chats, verifying also unlocks history keys. */
    public static void setVerified(int account, long dialogId, String deviceKey, boolean verified) {
        ensureLoaded();
        SpiderControl.Bundle serveTarget = null;
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st == null || deviceKey == null) {
                return;
            }
            boolean changed = verified ? st.verified.add(deviceKey) : st.verified.remove(deviceKey);
            if (!changed) {
                return;
            }
            if (verified && isPrivateChat(dialogId) && trust(st).isTrusted(deviceKey)) {
                serveTarget = devices.get(deviceKey);
            }
            save();
        }
        if (serveTarget != null && SpiderKeys.hasKeys(dialogId)) {
            serve(dialogId, serveTarget);
        }
    }

    /** Names of devices that would lose their approval together with this one. */
    public static List<Long> wouldAlsoLose(int account, long dialogId, String deviceKey) {
        ensureLoaded();
        List<Long> out = new ArrayList<>();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            SpiderControl.Identity me = identities.get(UserConfig.getInstance(account).getClientUserId());
            SpiderControl.Bundle target = devices.get(deviceKey);
            if (st == null || me == null || target == null) {
                return out;
            }
            List<SpiderControl.Vouch> all = new ArrayList<>(st.vouches.values());
            all.add(new SpiderControl.Vouch(dialogId, me.bundle.userId, me.bundle.deviceId, me.bundle.ed25519, SpiderControl.VERDICT_REJECT,
                    target.userId, target.deviceId, target.hash(), SpiderKeys.now(), new byte[0]));
            SpiderTrust.Result now = trust(st);
            SpiderTrust.Result after = SpiderTrust.compute(me.bundle.key(), devices, all, isPrivateChat(dialogId), st.members, st.firstSeen);
            for (String k : now.trusted) {
                if (!k.equals(deviceKey) && !after.isTrusted(k)) {
                    out.add(SpiderTrust.userOf(k));
                }
            }
        }
        return out;
    }

    // ---- actions (UI thread) --------------------------------------------------------------------

    public static void enable(int account, long dialogId) {
        ensureLoaded();
        long uid = UserConfig.getInstance(account).getClientUserId();
        if (uid == 0 || !Spidergram.isSupportedDialog(dialogId)) {
            return;
        }
        SpiderControl.Identity me;
        boolean firstKey;
        synchronized (lock) {
            me = identities.get(uid);
            if (me == null) {
                me = SpiderControl.Identity.generate(uid);
                identities.put(uid, me);
            }
            ChatState st = chats.get(dialogId);
            if (st == null) {
                st = new ChatState(dialogId);
                chats.put(dialogId, st);
            }
            st.uid = uid;
            st.announcedAt = SpiderKeys.now();
            st.needAnnounce = false;
            optedOut.remove(dialogId);
            devices.put(me.bundle.key(), me.bundle);
            st.members.add(me.bundle.key());
            noteFirstSeen(st, me.bundle.key(), st.announcedAt);
            st.trustDirty = true;
            firstKey = !SpiderKeys.hasKeys(dialogId) && st.unknownSeenAt == 0 && !Spidergram.sawSpiderTraffic(dialogId) && knownOthers(st, me) == 0;
            any = true;
            save();
        }
        send(account, dialogId, SpiderControl.announce(me, Spidergram.wireChatId(dialogId), SpiderKeys.now()));
        if (firstKey) {
            rotate(account, dialogId);
        } else if (SpiderKeys.hasKeys(dialogId)) {
            SpiderKeys.setSendEnabled(dialogId, true);
        }
    }

    public static void disable(long dialogId) {
        ensureLoaded();
        synchronized (lock) {
            chats.remove(dialogId);
            optedOut.add(dialogId);
            any = !chats.isEmpty();
            save();
        }
    }

    /** Called on account logout: wipes this account's identity, keys, marks and chat state. */
    public static void forgetAccount(long userId) {
        if (userId == 0) {
            return;
        }
        ensureLoaded();
        List<Long> owned = new ArrayList<>();
        boolean emptyAfter;
        synchronized (lock) {
            identities.remove(userId);
            for (Iterator<Map.Entry<Long, ChatState>> it = chats.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Long, ChatState> e = it.next();
                if (e.getValue().uid == userId) {
                    owned.add(e.getKey());
                    it.remove();
                }
            }
            emptyAfter = chats.isEmpty() && identities.isEmpty();
            if (emptyAfter) {
                devices.clear();
                optedOut.clear();
                spiderSenders.clear();
            }
            any = !chats.isEmpty();
            save();
        }
        for (Long dialogId : owned) {
            SpiderKeys.removeAll(dialogId);
            SpiderMarks.forget(dialogId);
            SpiderChanges.forgetDialog(dialogId);
        }
        if (emptyAfter) {
            SpiderKeys.forgetAll();
            SpiderMarks.forgetAll();
            SpiderChanges.forgetAll();
        }
    }

    /** A Spidergram message from this person was seen in this chat (any thread). */
    static void noteSpiderSender(long dialogId, long userId) {
        if (dialogId == 0 || userId <= 0 || Spidergram.isMyUser(userId)) {
            return;
        }
        boolean added;
        synchronized (lock) {
            if (chats.containsKey(dialogId)) {
                return;
            }
            Set<Long> set = spiderSenders.get(dialogId);
            if (set == null) {
                set = new HashSet<>();
                spiderSenders.put(dialogId, set);
            }
            added = set.add(userId);
        }
        if (added) {
            // The open chat's history may load after the screen: try joining again.
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onSpiderSender(dialogId));
        }
    }

    /**
     * The chat is opened on a device that does not take part yet. If an admin of the chat uses
     * Spidergram encryption here, this device joins: it posts its public keys and waits for an
     * admin to approve it. Returns JOIN_LATER while the admin list is still loading.
     */
    public static int maybeJoin(int account, long dialogId) {
        ensureLoaded();
        if (!Spidergram.isSupportedDialog(dialogId) || UserConfig.getInstance(account).getClientUserId() == 0) {
            return NOT_JOINED;
        }
        List<Long> senders;
        synchronized (lock) {
            if (chats.containsKey(dialogId) || optedOut.contains(dialogId)) {
                return NOT_JOINED;
            }
            Set<Long> set = spiderSenders.get(dialogId);
            if (set == null || set.isEmpty()) {
                return NOT_JOINED;
            }
            senders = new ArrayList<>(set);
        }
        for (Long uid : senders) {
            if (uid != null && isChatAdmin(account, dialogId, uid)) {
                enable(account, dialogId);
                return JOINED;
            }
        }
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.Chat chat = controller.getChat(-dialogId);
        if (chat != null && org.telegram.messenger.ChatObject.isChannel(chat) && !controller.isChannelAdminsLoaded(-dialogId)) {
            controller.loadChannelAdmins(-dialogId, false);
            return JOIN_LATER;
        }
        return NOT_JOINED;
    }

    /** True if this person is the creator or an admin of the chat, as far as the app knows. */
    static boolean isChatAdmin(int account, long dialogId, long uid) {
        if (dialogId > 0) {
            // A private chat: both people manage it.
            return uid == dialogId || uid == UserConfig.getInstance(account).getClientUserId();
        }
        try {
            MessagesController controller = MessagesController.getInstance(account);
            long chatId = -dialogId;
            TLRPC.Chat chat = controller.getChat(chatId);
            if (chat == null) {
                return false;
            }
            if (uid == UserConfig.getInstance(account).getClientUserId()) {
                return chat.creator || org.telegram.messenger.ChatObject.hasAdminRights(chat);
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

    /**
     * Approves a device: posts the signed decision and gives the device the group keys.
     * Returns null on success.
     */
    public static String approve(int account, long dialogId, String deviceKey) {
        ensureLoaded();
        long uid = UserConfig.getInstance(account).getClientUserId();
        String text;
        List<SpiderControl.Bundle> fresh;
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            SpiderControl.Identity me = identities.get(uid);
            SpiderControl.Bundle target = devices.get(deviceKey);
            if (st == null || me == null || target == null || deviceKey.equals(me.bundle.key())) {
                return "gone";
            }
            SpiderTrust.Result trust = trust(st);
            if (trust.isRejected(deviceKey)) {
                return "rejected";
            }
            if (!isPrivateChat(dialogId) && target.userId != uid && !hasHeldFrom(st, deviceKey) && !isChatAdmin(account, dialogId, uid)) {
                return "admin";
            }
            byte[] raw = SpiderControl.vouchBytes(me, Spidergram.wireChatId(dialogId), target, SpiderControl.VERDICT_APPROVE, SpiderKeys.now());
            SpiderControl.Vouch v = SpiderControl.parseVouch(raw);
            if (v == null) {
                return "gone";
            }
            st.vouches.put(v.id(), v);
            st.verified.add(deviceKey);
            fresh = retrust(st);
            save();
            text = SpiderCodec.wrapBytes(raw);
        }
        send(account, dialogId, text);
        for (SpiderControl.Bundle b : fresh) {
            serve(dialogId, b);
        }
        return null;
    }

    private static boolean hasHeldFrom(ChatState st, String deviceKey) {
        for (HeldKey h : st.held) {
            if (deviceKey.equals(h.from)) {
                return true;
            }
        }
        return false;
    }

    /** Rejects a device for good and changes the group key at once. */
    public static void reject(int account, long dialogId, String deviceKey) {
        ensureLoaded();
        long uid = UserConfig.getInstance(account).getClientUserId();
        String text;
        boolean lost = false;
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            SpiderControl.Identity me = identities.get(uid);
            SpiderControl.Bundle target = devices.get(deviceKey);
            if (st == null || me == null || target == null || deviceKey.equals(me.bundle.key())) {
                return;
            }
            byte[] raw = SpiderControl.vouchBytes(me, Spidergram.wireChatId(dialogId), target, SpiderControl.VERDICT_REJECT, SpiderKeys.now());
            SpiderControl.Vouch v = SpiderControl.parseVouch(raw);
            if (v == null) {
                return;
            }
            SpiderTrust.Result before = trust(st);
            st.vouches.put(v.id(), v);
            retrust(st);
            SpiderTrust.Result after = trust(st);
            for (String k : before.trusted) {
                lost |= !after.isTrusted(k);
            }
            save();
            text = SpiderCodec.wrapBytes(raw);
        }
        send(account, dialogId, text);
        if (lost && SpiderKeys.hasKeys(dialogId)) {
            rotate(account, dialogId);
        }
    }

    /** Called when a chat is opened: weekly or after-leave key change, re-announce when stuck. */
    public static void onChatOpened(int account, long dialogId) {
        if (!isAuto(dialogId)) {
            return;
        }
        long uid = UserConfig.getInstance(account).getClientUserId();
        String announce = null;
        boolean rotate = false;
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            SpiderControl.Identity me = identities.get(uid);
            if (st == null || st.uid != uid || me == null) {
                return;
            }
            List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
            long now = SpiderKeys.now();
            boolean dropped = false;
            for (Iterator<HeldKey> it = st.held.iterator(); it.hasNext(); ) {
                HeldKey h = it.next();
                if (h.created > 0 && h.created < now - SpiderKeys.KEEP_SECONDS) {
                    it.remove();
                    dropped = true;
                }
            }
            if (dropped) {
                save();
            }
            if (!keys.isEmpty() && st.needAnnounce && st.askedKeys.isEmpty()) {
                // Clear stale needAnnounce left over from versions that flagged every old unreadable message.
                st.needAnnounce = false;
                save();
            }
            if ((keys.isEmpty() || st.needAnnounce) && now - st.announcedAt > REANNOUNCE_GAP) {
                st.announcedAt = now;
                st.needAnnounce = false;
                announce = SpiderControl.announce(me, Spidergram.wireChatId(dialogId), now);
                save();
            }
            if (!keys.isEmpty() && st.rotate && st.rotateSince > 0 && keys.get(0).created + 600 >= st.rotateSince) {
                // Someone already changed the key after the event that asked for it.
                st.rotate = false;
                st.rotateSince = 0;
                save();
            }
            if (!keys.isEmpty() && (st.rotate || now - keys.get(0).created > ROTATE_AFTER)) {
                rotate = true;
            }
        }
        if (announce != null) {
            send(account, dialogId, announce);
        }
        if (rotate) {
            rotate(account, dialogId);
        }
    }

    /** New group key, sent to every trusted device of the current members. */
    public static void rotate(int account, long dialogId) {
        long uid = UserConfig.getInstance(account).getClientUserId();
        List<String> texts;
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            SpiderControl.Identity me = identities.get(uid);
            if (st == null || me == null) {
                return;
            }
            SpiderKeys.Key key = SpiderKeys.generate(dialogId);
            List<SpiderControl.Bundle> recipients = otherDevices(st, me);
            HashSet<Long> current = participants(account, dialogId);
            if (current != null) {
                for (Iterator<SpiderControl.Bundle> it = recipients.iterator(); it.hasNext(); ) {
                    if (!current.contains(it.next().userId)) {
                        it.remove();
                    }
                }
            }
            texts = recipients.isEmpty() ? new ArrayList<String>() : SpiderControl.keys(me, Spidergram.wireChatId(dialogId), key.created, key.secret, key.keyId, recipients);
            for (SpiderControl.Bundle b : recipients) {
                st.served.add(servedKey(key.keyId, b));
            }
            st.rotate = false;
            st.rotateSince = 0;
            save();
        }
        for (String t : texts) {
            send(account, dialogId, t);
        }
    }

    // ---- incoming (deserializer threads) --------------------------------------------------------

    /** Handles a key-exchange message; returns the text to show instead, or null to leave it. */
    static String onControl(TLRPC.Message message, long dialogId, long senderId) {
        return onControl(message, dialogId, senderId, false);
    }

    private static String onControl(TLRPC.Message message, long dialogId, long senderId, boolean fromRelay) {
        byte[] raw = SpiderCodec.unwrapBytes(message.message);
        if (raw == null || raw.length < 2 || !hasAny()) {
            return null;
        }
        String shown = null;
        boolean prompt = false;
        String noticeKey = null;
        String noticeText = null;
        List<SpiderControl.Bundle> fresh = Collections.emptyList();
        final int keysBefore = SpiderKeys.keys(dialogId).size();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st == null) {
                return null;
            }
            SpiderControl.Identity me = identities.get(st.uid);
            long now = SpiderKeys.now();
            int account = accountFor(st.uid);
            if (raw[1] == SpiderControl.TYPE_ANNOUNCE) {
                SpiderControl.Announce a = SpiderControl.parseAnnounce(raw);
                if (a == null || a.chatId != Spidergram.wireChatId(dialogId) || a.bundle.userId != senderId) {
                    return SpiderStrings.CONTROL_FORGED;
                }
                if (fromRelay && st.removed.contains(a.bundle.userId)) {
                    return null; // backup channel never restores a removed member
                }
                if (!pin(a.bundle)) {
                    return SpiderStrings.CONTROL_KEY_CHANGED;
                }
                String k = a.bundle.key();
                boolean hadOtherOfUser = false;
                for (String existing : st.members) {
                    if (!existing.equals(k) && SpiderTrust.userOf(existing) == a.bundle.userId) {
                        hadOtherOfUser = true;
                        break;
                    }
                }
                if (st.members.contains(k) && !st.firstSeen.containsKey(k)) {
                    st.firstSeen.put(k, 1L);
                }
                st.members.add(k);
                // Backup-channel item.date is sender-chosen: never let it backdate seniority before local now.
                noteFirstSeen(st, k, fromRelay ? now : (message.date > 0 ? message.date : now));
                if (!fromRelay) {
                    st.removed.remove(a.bundle.userId);
                }
                fresh = retrust(st);
                save();
                boolean mine = me != null && k.equals(me.bundle.key());
                SpiderTrust.Result trust = trust(st);
                if (mine) {
                    shown = SpiderStrings.CONTROL_ANNOUNCE_SELF;
                } else if (trust.isRejected(k)) {
                    shown = String.format(SpiderStrings.CONTROL_ANNOUNCE_REJECTED, a.bundle.code());
                } else if (trust.isTrusted(k)) {
                    if (me != null && message.date > now - ANSWER_WINDOW) {
                        scheduleServe(dialogId, a.bundle);
                    }
                    if (isPrivateChat(dialogId)) {
                        if (a.bundle.userId == st.uid) {
                            shown = String.format(SpiderStrings.CONTROL_ANNOUNCE_MY_ACCOUNT_DM, a.bundle.code());
                            if (!fromRelay && message.date > now - ANSWER_WINDOW) {
                                noticeKey = k;
                                noticeText = String.format(SpiderStrings.DM_MY_NEW_DEVICE_BULLETIN, a.bundle.code());
                            }
                        } else if (hadOtherOfUser) {
                            shown = String.format(SpiderStrings.CONTROL_ANNOUNCE_DM_NEW, a.bundle.code());
                            if (!fromRelay && message.date > now - ANSWER_WINDOW) {
                                noticeKey = k;
                                noticeText = String.format(SpiderStrings.DM_NEW_DEVICE_BULLETIN, name(account, a.bundle.userId), a.bundle.code());
                            }
                        } else {
                            shown = String.format(SpiderStrings.CONTROL_ANNOUNCE_DM, a.bundle.code());
                        }
                    } else {
                        shown = String.format(SpiderStrings.CONTROL_ANNOUNCE, a.bundle.code());
                    }
                } else {
                    prompt = true;
                    shown = String.format(a.bundle.userId == st.uid ? SpiderStrings.CONTROL_ANNOUNCE_MY_ACCOUNT : SpiderStrings.CONTROL_ANNOUNCE_PENDING, a.bundle.code());
                }
            } else if (raw[1] == SpiderControl.TYPE_KEYS) {
                SpiderControl.Keys k = SpiderControl.parseKeys(raw, me);
                if (k == null || k.chatId != Spidergram.wireChatId(dialogId) || k.sender.userId != senderId) {
                    return SpiderStrings.CONTROL_FORGED;
                }
                if (fromRelay && st.removed.contains(k.sender.userId)) {
                    return null;
                }
                if (!pin(k.sender)) {
                    return SpiderStrings.CONTROL_KEY_CHANGED;
                }
                String from = k.sender.key();
                if (st.members.contains(from) && !st.firstSeen.containsKey(from)) {
                    st.firstSeen.put(from, 1L);
                }
                st.members.add(from);
                noteFirstSeen(st, from, fromRelay ? now : (message.date > 0 ? message.date : now));
                st.served.add(servedKey(k.epochKeyId, k.sender));
                for (long[] r : k.recipients) {
                    st.served.add(k.epochKeyId + ":" + r[0] + ":" + r[1]);
                }
                fresh = retrust(st);
                SpiderTrust.Result trust = trust(st);
                boolean fromMe = me != null && from.equals(me.bundle.key());
                boolean trusted = fromMe || trust.isTrusted(from);
                if (!fromMe && trusted && me != null && message.date > now - ANSWER_WINDOW) {
                    // The sender may lack our newer key (two keys made at once): offer ours too.
                    scheduleServe(dialogId, k.sender);
                }
                boolean received = false;
                boolean held = false;
                if (k.secretForMe != null) {
                    long created = Math.min(k.epochCreated, now + CLOCK_SKEW);
                    if (trusted) {
                        SpiderKeys.Key key = SpiderKeys.addEpoch(dialogId, k.secretForMe, created);
                        received = key != null && key.keyId == k.epochKeyId;
                    } else if (!trust.isRejected(from)) {
                        hold(st, new HeldKey(from, k.secretForMe, created));
                        held = true;
                        prompt = true;
                    }
                }
                save();
                shown = received ? SpiderStrings.CONTROL_KEYS_MINE : held ? SpiderStrings.CONTROL_KEYS_HELD : String.format(SpiderStrings.CONTROL_KEYS, k.recipients.size());
            } else if (raw[1] == SpiderControl.TYPE_VOUCH) {
                SpiderControl.Vouch v = SpiderControl.parseVouch(raw);
                if (v == null || v.chatId != Spidergram.wireChatId(dialogId) || v.userId != senderId) {
                    return SpiderStrings.CONTROL_FORGED;
                }
                if (fromRelay && st.removed.contains(v.userId)) {
                    return null;
                }
                SpiderControl.Bundle author = devices.get(v.key());
                if (author != null && !SpiderCrypto.constantTimeEquals(author.ed25519, v.ed25519)) {
                    return SpiderStrings.CONTROL_KEY_CHANGED;
                }
                SpiderTrust.Result before = trust(st);
                st.vouches.put(v.id(), v);
                fresh = retrust(st);
                SpiderTrust.Result after = trust(st);
                boolean lost = false;
                for (String k : before.trusted) {
                    lost |= !after.isTrusted(k);
                }
                if (lost) {
                    // Someone lost access: the key they had must go (the one who rejected
                    // usually changes it at once; this is the fallback).
                    st.rotate = true;
                    st.rotateSince = Math.max(st.rotateSince, Math.max(1, message.date));
                }
                save();
                SpiderControl.Bundle target = devices.get(v.targetKey());
                String code = target == null ? "—" : target.code();
                boolean aboutMe = me != null && v.targetKey().equals(me.bundle.key());
                if (v.approves()) {
                    if (aboutMe) {
                        shown = SpiderStrings.CONTROL_VOUCH_ME;
                    } else if (v.targetUserId == st.uid && v.userId != st.uid) {
                        shown = String.format(SpiderStrings.CONTROL_VOUCH_MY_ACCOUNT, code);
                    } else {
                        shown = String.format(SpiderStrings.CONTROL_VOUCH, name(account, v.targetUserId), code);
                    }
                } else {
                    shown = aboutMe ? SpiderStrings.CONTROL_REJECT_ME : String.format(SpiderStrings.CONTROL_REJECT, name(account, v.targetUserId), code);
                }
            }
        }
        if (!fresh.isEmpty() && SpiderKeys.hasKeys(dialogId)) {
            for (SpiderControl.Bundle b : fresh) {
                scheduleServe(dialogId, b);
            }
        }
        if (prompt && !isPrivateChat(dialogId)) {
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onDecisionNeeded(dialogId));
        }
        if (noticeKey != null && noticeText != null) {
            final String nk = noticeKey;
            final String nt = noticeText;
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onNewDeviceNotice(dialogId, nk, nt));
        }
        if (SpiderKeys.keys(dialogId).size() != keysBefore) {
            // A key arrived: the lock of an open chat stops waiting.
            AndroidUtilities.runOnUIThread(() -> SpidergramUi.onKeysChanged(dialogId));
        } else if (shown != null) {
            AndroidUtilities.runOnUIThread(() -> SpiderEncryptionActivity.onStateChanged(dialogId));
        }
        return shown;
    }

    /** Leaves and joins, to know who must not get the next key. */
    static void onService(TLRPC.Message message) {
        if (!(message instanceof TLRPC.TL_messageService) || message.action == null || !hasAny()) {
            return;
        }
        long dialogId = message.peer_id == null ? 0 : message.peer_id.channel_id != 0 ? -message.peer_id.channel_id : -message.peer_id.chat_id;
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st == null) {
                return;
            }
            TLRPC.MessageAction action = message.action;
            boolean changed = false;
            if (action instanceof TLRPC.TL_messageActionChatDeleteUser) {
                long left = action.user_id;
                List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
                if (st.removed.add(left)) {
                    changed = true;
                }
                if (!keys.isEmpty() && message.date >= keys.get(0).created && left != st.uid) {
                    st.rotate = true;
                    st.rotateSince = 0;
                    changed = true;
                }
            } else if (action instanceof TLRPC.TL_messageActionChatAddUser) {
                for (Long u : action.users) {
                    changed |= st.removed.remove(u);
                }
            } else if (action instanceof TLRPC.TL_messageActionChatJoinedByLink || action instanceof TLRPC.TL_messageActionChatJoinedByRequest) {
                if (message.from_id != null) {
                    changed |= st.removed.remove(message.from_id.user_id);
                }
            }
            if (changed) {
                save();
            }
        }
    }

    /** A fresh message under a key we do not have: ask once for that keyId the next time the chat opens. */
    static void onUnknownKey(long dialogId, int keyId, long messageDate) {
        if (!hasAny()) {
            return;
        }
        long now = SpiderKeys.now();
        if (SpiderKeys.hasKeys(dialogId) && messageDate > 0 && messageDate < now - ANSWER_WINDOW) {
            return; // old unreadable history must not cause endless re-announces
        }
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st == null || !st.askedKeys.add(keyId)) {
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

    private static SpiderTrust.Result trust(ChatState st) {
        if (st.trust == null || st.trustDirty) {
            SpiderControl.Identity me = identities.get(st.uid);
            st.trust = SpiderTrust.compute(me == null ? "" : me.bundle.key(), devices, st.vouches.values(), isPrivateChat(st.dialogId), st.members, st.firstSeen);
            st.trustDirty = false;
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
                SpiderKeys.addEpoch(st.dialogId, h.secret, h.created);
                it.remove();
            } else if (after.isRejected(h.from)) {
                it.remove();
            }
        }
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

    private static void scheduleServe(final long dialogId, final SpiderControl.Bundle bundle) {
        long delay = 3000 + jitter.nextInt(17000);
        AndroidUtilities.runOnUIThread(() -> serve(dialogId, bundle), delay);
    }

    private static void serve(long dialogId, SpiderControl.Bundle bundle) {
        int account;
        List<String> texts = new ArrayList<>();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            SpiderControl.Identity me = st == null ? null : identities.get(st.uid);
            account = st == null ? -1 : accountFor(st.uid);
            if (st == null || me == null || account < 0 || st.removed.contains(bundle.userId)) {
                return;
            }
            SpiderTrust.Result trust = trust(st);
            if (!trust.isTrusted(bundle.key())) {
                return;
            }
            HashSet<Long> current = participants(account, dialogId);
            if (current != null && !current.contains(bundle.userId)) {
                return;
            }
            long now = SpiderKeys.now();
            List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
            // In private chats, auto-trusted (unverified) devices receive only the current key, never past epochs.
            boolean fullHistory = !isPrivateChat(dialogId) || st.verified.contains(bundle.key()) || trust.approvedBy.containsKey(bundle.key());
            int maxEpochs = fullHistory ? SERVE_MAX_EPOCHS : 1;
            int served = 0;
            for (int i = 0; i < keys.size() && served < maxEpochs; i++) {
                SpiderKeys.Key key = keys.get(i);
                if (i > 0 && now - key.created > SERVE_HISTORY) {
                    break;
                }
                served++;
                String sk = servedKey(key.keyId, bundle);
                if (st.served.contains(sk)) {
                    continue;
                }
                List<SpiderControl.Bundle> one = new ArrayList<>();
                one.add(bundle);
                texts.addAll(SpiderControl.keys(me, Spidergram.wireChatId(dialogId), key.created, key.secret, key.keyId, one));
                st.served.add(sk);
            }
            if (!texts.isEmpty()) {
                save();
            }
        }
        for (String t : texts) {
            send(account, dialogId, t);
        }
    }

    private static void send(int account, long dialogId, String text) {
        if (account < 0) {
            return;
        }
        try {
            SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(text, dialogId, null, null, null, false, null, null, null, false, 0, 0, null, false);
            SendMessagesHelper.getInstance(account).sendMessage(params);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** User ids of the chat members if the app has the list loaded (small groups), else null. */
    private static HashSet<Long> participants(int account, long dialogId) {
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

    private static int accountFor(long uid) {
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
            if (b == null || st.removed.contains(b.userId) || !trust.isTrusted(k)) {
                continue;
            }
            if (k.equals(me.bundle.key())) {
                continue;
            }
            out.add(b);
        }
        return out;
    }

    /** Devices of other members seen in the chat, trusted or not. */
    private static int knownOthers(ChatState st, SpiderControl.Identity me) {
        int n = 0;
        for (String k : st.members) {
            SpiderControl.Bundle b = devices.get(k);
            if (b != null && !st.removed.contains(b.userId) && !k.equals(me.bundle.key())) {
                n++;
            }
        }
        return n;
    }

    /** Trust on first use: false if this device was seen before with different keys. */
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
        return SpiderCrypto.constantTimeEquals(known.ed25519, b.ed25519)
                && SpiderCrypto.constantTimeEquals(known.x25519, b.x25519)
                && SpiderCrypto.constantTimeEquals(known.mlkem, b.mlkem);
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
                    byte[] blob = SpiderKeys.unwrap(ids.getJSONObject(uid).getString("w"));
                    SpiderControl.Identity id = blob == null ? null : identityFromBytes(Long.parseLong(uid), ids.getJSONObject(uid).getLong("dev"), blob);
                    if (id != null) {
                        identities.put(id.bundle.userId, id);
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
                    String d = it.next();
                    JSONObject o = auto.getJSONObject(d);
                    ChatState st = new ChatState(Long.parseLong(d));
                    st.uid = o.getLong("uid");
                    st.rotate = o.optBoolean("rotate");
                    st.rotateSince = o.optLong("rotSince");
                    st.needAnnounce = o.optBoolean("needAnn");
                    st.announcedAt = o.optLong("ann");
                    st.unknownSeenAt = o.optLong("unk");
                    JSONArray removed = o.optJSONArray("removed");
                    for (int i = 0; removed != null && i < removed.length(); i++) {
                        st.removed.add(removed.getLong(i));
                    }
                    JSONArray members = o.optJSONArray("members");
                    for (int i = 0; members != null && i < members.length(); i++) {
                        st.members.add(members.getString(i));
                    }
                    JSONArray served = o.optJSONArray("served");
                    for (int i = 0; served != null && i < served.length(); i++) {
                        st.served.add(served.getString(i));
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
                        byte[] secret = SpiderKeys.unwrap(h.getString("w"));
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
                    // Migration: devices already in members before firstSeen tracking stay senior.
                    for (String mk : st.members) {
                        if (!st.firstSeen.containsKey(mk)) {
                            st.firstSeen.put(mk, 1L);
                        }
                    }
                    chats.put(Long.parseLong(d), st);
                }
                JSONArray out = new JSONArray(SpiderKeys.prefs().getString(PREF_OPT_OUT, "[]"));
                for (int i = 0; i < out.length(); i++) {
                    optedOut.add(out.getLong(i));
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            any = !chats.isEmpty();
            loaded = true;
        }
    }

    /** Caller holds {@link #lock}. */
    private static void save() {
        try {
            JSONObject ids = new JSONObject();
            for (SpiderControl.Identity id : identities.values()) {
                JSONObject o = new JSONObject();
                o.put("dev", id.bundle.deviceId);
                o.put("w", SpiderKeys.wrap(identityToBytes(id)));
                ids.put(Long.toString(id.bundle.userId), o);
            }
            JSONObject devs = new JSONObject();
            for (Map.Entry<String, SpiderControl.Bundle> e : devices.entrySet()) {
                SpiderControl.Bundle b = e.getValue();
                devs.put(e.getKey(), Base64.encodeToString(SpiderControl.concat(b.ed25519, b.x25519, b.mlkem), Base64.NO_WRAP));
            }
            JSONObject auto = new JSONObject();
            for (Map.Entry<Long, ChatState> e : chats.entrySet()) {
                ChatState st = e.getValue();
                JSONObject o = new JSONObject();
                o.put("uid", st.uid);
                o.put("rotate", st.rotate);
                o.put("rotSince", st.rotateSince);
                o.put("needAnn", st.needAnnounce);
                o.put("ann", st.announcedAt);
                o.put("unk", st.unknownSeenAt);
                o.put("removed", new JSONArray(st.removed));
                o.put("members", new JSONArray(st.members));
                o.put("served", new JSONArray(st.served));
                JSONArray vouches = new JSONArray();
                for (SpiderControl.Vouch v : st.vouches.values()) {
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
                if (!st.firstSeen.isEmpty()) {
                    JSONObject seen = new JSONObject();
                    for (Map.Entry<String, Long> se : st.firstSeen.entrySet()) {
                        seen.put(se.getKey(), se.getValue());
                    }
                    o.put("seen", seen);
                }
                auto.put(Long.toString(e.getKey()), o);
            }
            SpiderKeys.prefs().edit()
                    .putString(PREF_IDENTITIES, ids.toString())
                    .putString(PREF_DEVICES, devs.toString())
                    .putString(PREF_AUTO, auto.toString())
                    .putString(PREF_OPT_OUT, new JSONArray(optedOut).toString())
                    .apply();
        } catch (Exception e) {
            FileLog.e(e);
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
