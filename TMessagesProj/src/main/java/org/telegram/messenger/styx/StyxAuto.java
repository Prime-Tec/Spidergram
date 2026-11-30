/*
 * Styxgram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.styx;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Automatic key exchange for a group ("option B": keys are kept, so history stays readable;
 * the group key changes every week and whenever someone leaves).
 *
 * 1. Turning encryption on creates this device's identity (Ed25519 + X25519 + ML-KEM-768) and posts
 *    an ANNOUNCE with its public half.
 * 2. Whoever holds the group key and sees an ANNOUNCE answers with a KEYS message: the group key
 *    wrapped for that device. Answers are delayed a little and skipped if someone else answered.
 * 3. A member who opens the chat when the key is older than a week, or after someone left, makes a
 *    new key and sends it to every known device of the remaining members.
 *
 * Device keys are pinned on first sight (TOFU): a different key for a known device is rejected and
 * shown as a warning. People who want certainty compare safety codes once, in person.
 */
public final class StyxAuto {

    static final long ROTATE_AFTER = 7L * 24 * 3600;
    private static final long ANSWER_WINDOW = 3L * 24 * 3600;
    private static final long SERVE_HISTORY = 30L * 24 * 3600;
    private static final int SERVE_MAX_EPOCHS = 3;
    private static final long REANNOUNCE_GAP = 6L * 3600;

    private static final String PREF_IDENTITIES = "identities";
    private static final String PREF_DEVICES = "devices";
    private static final String PREF_AUTO = "auto";

    private static final Object lock = new Object();
    private static final Random jitter = new Random();
    private static boolean loaded;
    private static final Map<Long, StyxControl.Identity> identities = new HashMap<>();
    private static final Map<String, StyxControl.Bundle> devices = new HashMap<>();
    private static final Map<Long, ChatState> chats = new HashMap<>();
    private static volatile boolean any;

    private StyxAuto() {
    }

    private static final class ChatState {
        long uid;
        boolean rotate;
        boolean needAnnounce;
        long announcedAt;
        long unknownSeenAt;
        final HashSet<Long> removed = new HashSet<>();
        final LinkedHashSet<String> members = new LinkedHashSet<>();
        final HashSet<String> served = new HashSet<>();
    }

    /** What the chat menu shows. */
    public static final class Status {
        public boolean auto;
        public boolean waitingForKey;
        public long keyCreated;
        public int devices;
        public String myCode;
    }

    // ---- queries --------------------------------------------------------------------------------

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

    public static Status status(int account, long dialogId) {
        ensureLoaded();
        Status s = new Status();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            s.auto = st != null;
            if (st != null) {
                s.devices = st.members.size();
            }
            StyxControl.Identity me = identities.get(UserConfig.getInstance(account).getClientUserId());
            s.myCode = me == null ? null : me.bundle.code();
        }
        List<StyxKeys.Key> keys = StyxKeys.keys(dialogId);
        s.keyCreated = keys.isEmpty() ? 0 : keys.get(0).created;
        s.waitingForKey = s.auto && keys.isEmpty();
        return s;
    }

    /** {userId, safety code} of every known device in the chat except this one. */
    public static List<Object[]> codes(int account, long dialogId) {
        ensureLoaded();
        List<Object[]> out = new ArrayList<>();
        long self = UserConfig.getInstance(account).getClientUserId();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            StyxControl.Identity me = identities.get(self);
            if (st == null) {
                return out;
            }
            for (String k : st.members) {
                StyxControl.Bundle b = devices.get(k);
                if (b == null || me != null && b.deviceId == me.bundle.deviceId && b.userId == me.bundle.userId) {
                    continue;
                }
                out.add(new Object[]{b.userId, b.code(), st.removed.contains(b.userId)});
            }
        }
        return out;
    }

    // ---- actions (UI thread) --------------------------------------------------------------------

    public static void enable(int account, long dialogId) {
        ensureLoaded();
        long uid = UserConfig.getInstance(account).getClientUserId();
        if (uid == 0 || !StyxGram.isSupportedDialog(dialogId)) {
            return;
        }
        StyxControl.Identity me;
        boolean firstKey;
        synchronized (lock) {
            me = identities.get(uid);
            if (me == null) {
                me = StyxControl.Identity.generate(uid);
                identities.put(uid, me);
            }
            ChatState st = chats.get(dialogId);
            if (st == null) {
                st = new ChatState();
                chats.put(dialogId, st);
            }
            st.uid = uid;
            st.announcedAt = StyxKeys.now();
            st.needAnnounce = false;
            devices.put(deviceKey(me.bundle), me.bundle);
            st.members.add(deviceKey(me.bundle));
            firstKey = !StyxKeys.hasKeys(dialogId) && st.unknownSeenAt == 0 && !StyxGram.sawStyxTraffic(dialogId) && otherDevices(st, me).isEmpty();
            any = true;
            save();
        }
        send(account, dialogId, StyxControl.announce(me, dialogId, StyxKeys.now()));
        if (firstKey) {
            rotate(account, dialogId);
        } else if (StyxKeys.hasKeys(dialogId)) {
            StyxKeys.setSendEnabled(dialogId, true);
        }
    }

    public static void disable(long dialogId) {
        ensureLoaded();
        synchronized (lock) {
            chats.remove(dialogId);
            any = !chats.isEmpty();
            save();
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
            StyxControl.Identity me = identities.get(uid);
            if (st == null || st.uid != uid || me == null) {
                return;
            }
            List<StyxKeys.Key> keys = StyxKeys.keys(dialogId);
            long now = StyxKeys.now();
            if ((keys.isEmpty() || st.needAnnounce) && now - st.announcedAt > REANNOUNCE_GAP) {
                st.announcedAt = now;
                st.needAnnounce = false;
                announce = StyxControl.announce(me, dialogId, now);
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

    /** New group key, sent to every known device of the current members. */
    public static void rotate(int account, long dialogId) {
        long uid = UserConfig.getInstance(account).getClientUserId();
        List<String> texts;
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            StyxControl.Identity me = identities.get(uid);
            if (st == null || me == null) {
                return;
            }
            StyxKeys.Key key = StyxKeys.generate(dialogId);
            List<StyxControl.Bundle> recipients = otherDevices(st, me);
            HashSet<Long> current = participants(account, dialogId);
            if (current != null) {
                for (Iterator<StyxControl.Bundle> it = recipients.iterator(); it.hasNext(); ) {
                    if (!current.contains(it.next().userId)) {
                        it.remove();
                    }
                }
            }
            texts = recipients.isEmpty() ? new ArrayList<String>() : StyxControl.keys(me, dialogId, key.created, key.secret, key.keyId, recipients);
            for (StyxControl.Bundle b : recipients) {
                st.served.add(servedKey(key.keyId, b));
            }
            st.rotate = false;
            save();
        }
        for (String t : texts) {
            send(account, dialogId, t);
        }
    }

    // ---- incoming (deserializer threads) --------------------------------------------------------

    /** Handles a key-exchange message; returns the text to show instead, or null to leave it. */
    static String onControl(TLRPC.Message message, long dialogId, long senderId) {
        byte[] raw = StyxCodec.unwrapBytes(message.message);
        if (raw == null || raw.length < 2 || !hasAny()) {
            return null;
        }
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st == null) {
                return null;
            }
            StyxControl.Identity me = identities.get(st.uid);
            long now = StyxKeys.now();
            if (raw[1] == StyxControl.TYPE_ANNOUNCE) {
                StyxControl.Announce a = StyxControl.parseAnnounce(raw);
                if (a == null || a.chatId != dialogId || a.bundle.userId != senderId) {
                    return StyxStrings.CONTROL_FORGED;
                }
                if (!pin(a.bundle)) {
                    return StyxStrings.CONTROL_KEY_CHANGED;
                }
                st.members.add(deviceKey(a.bundle));
                st.removed.remove(a.bundle.userId);
                save();
                boolean mine = me != null && a.bundle.userId == me.bundle.userId && a.bundle.deviceId == me.bundle.deviceId;
                if (!mine && me != null && message.date > now - ANSWER_WINDOW) {
                    scheduleServe(dialogId, a.bundle);
                }
                return mine ? StyxStrings.CONTROL_ANNOUNCE_SELF : String.format(StyxStrings.CONTROL_ANNOUNCE, a.bundle.code());
            } else if (raw[1] == StyxControl.TYPE_KEYS) {
                StyxControl.Keys k = StyxControl.parseKeys(raw, me);
                if (k == null || k.chatId != dialogId || k.sender.userId != senderId) {
                    return StyxStrings.CONTROL_FORGED;
                }
                if (!pin(k.sender)) {
                    return StyxStrings.CONTROL_KEY_CHANGED;
                }
                st.members.add(deviceKey(k.sender));
                st.served.add(servedKey(k.epochKeyId, k.sender));
                for (long[] r : k.recipients) {
                    st.served.add(k.epochKeyId + ":" + r[0] + ":" + r[1]);
                }
                boolean fromMe = me != null && k.sender.userId == me.bundle.userId && k.sender.deviceId == me.bundle.deviceId;
                if (!fromMe && me != null && message.date > now - ANSWER_WINDOW) {
                    // The sender may lack our newer key (two keys made at once): offer ours too.
                    scheduleServe(dialogId, k.sender);
                }
                boolean received = false;
                if (k.secretForMe != null) {
                    StyxKeys.Key key = StyxKeys.addEpoch(dialogId, k.secretForMe, Math.min(k.epochCreated, now + 3600));
                    received = key != null && key.keyId == k.epochKeyId;
                }
                save();
                return received ? StyxStrings.CONTROL_KEYS_MINE : String.format(StyxStrings.CONTROL_KEYS, k.recipients.size());
            }
        }
        return null;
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
                List<StyxKeys.Key> keys = StyxKeys.keys(dialogId);
                if (st.removed.add(left)) {
                    changed = true;
                }
                if (!keys.isEmpty() && message.date >= keys.get(0).created && left != st.uid) {
                    st.rotate = true;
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

    /** A message under a key we do not have: ask again for keys the next time the chat opens. */
    static void onUnknownKey(long dialogId) {
        if (!hasAny()) {
            return;
        }
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            if (st != null && !st.needAnnounce) {
                st.needAnnounce = true;
                st.unknownSeenAt = StyxKeys.now();
                save();
            }
        }
    }

    // ---- internals ------------------------------------------------------------------------------

    private static void scheduleServe(final long dialogId, final StyxControl.Bundle bundle) {
        long delay = 3000 + jitter.nextInt(17000);
        AndroidUtilities.runOnUIThread(() -> serve(dialogId, bundle), delay);
    }

    private static void serve(long dialogId, StyxControl.Bundle bundle) {
        int account;
        List<String> texts = new ArrayList<>();
        synchronized (lock) {
            ChatState st = chats.get(dialogId);
            StyxControl.Identity me = st == null ? null : identities.get(st.uid);
            account = st == null ? -1 : accountFor(st.uid);
            if (me == null || account < 0 || st.removed.contains(bundle.userId)) {
                return;
            }
            HashSet<Long> current = participants(account, dialogId);
            if (current != null && !current.contains(bundle.userId)) {
                return;
            }
            long now = StyxKeys.now();
            List<StyxKeys.Key> keys = StyxKeys.keys(dialogId);
            int served = 0;
            for (int i = 0; i < keys.size() && served < SERVE_MAX_EPOCHS; i++) {
                StyxKeys.Key key = keys.get(i);
                if (i > 0 && now - key.created > SERVE_HISTORY) {
                    break;
                }
                served++;
                String sk = servedKey(key.keyId, bundle);
                if (st.served.contains(sk)) {
                    continue;
                }
                List<StyxControl.Bundle> one = new ArrayList<>();
                one.add(bundle);
                texts.addAll(StyxControl.keys(me, dialogId, key.created, key.secret, key.keyId, one));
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
            TLRPC.ChatFull full = org.telegram.messenger.MessagesController.getInstance(account).getChatFull(-dialogId);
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

    private static int accountFor(long uid) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated() && config.getClientUserId() == uid) {
                return a;
            }
        }
        return -1;
    }

    private static List<StyxControl.Bundle> otherDevices(ChatState st, StyxControl.Identity me) {
        List<StyxControl.Bundle> out = new ArrayList<>();
        for (String k : st.members) {
            StyxControl.Bundle b = devices.get(k);
            if (b == null || st.removed.contains(b.userId)) {
                continue;
            }
            if (b.userId == me.bundle.userId && b.deviceId == me.bundle.deviceId) {
                continue;
            }
            out.add(b);
        }
        return out;
    }

    /** Trust on first use: false if this device was seen before with different keys. */
    private static boolean pin(StyxControl.Bundle b) {
        String k = deviceKey(b);
        StyxControl.Bundle known = devices.get(k);
        if (known == null) {
            devices.put(k, b);
            return true;
        }
        return StyxCrypto.constantTimeEquals(known.ed25519, b.ed25519)
                && StyxCrypto.constantTimeEquals(known.x25519, b.x25519)
                && StyxCrypto.constantTimeEquals(known.mlkem, b.mlkem);
    }

    private static String deviceKey(StyxControl.Bundle b) {
        return b.userId + ":" + b.deviceId;
    }

    private static String servedKey(int keyId, StyxControl.Bundle b) {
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
                JSONObject ids = new JSONObject(StyxKeys.prefs().getString(PREF_IDENTITIES, "{}"));
                for (Iterator<String> it = ids.keys(); it.hasNext(); ) {
                    String uid = it.next();
                    byte[] blob = StyxKeys.unwrap(ids.getJSONObject(uid).getString("w"));
                    StyxControl.Identity id = blob == null ? null : identityFromBytes(Long.parseLong(uid), ids.getJSONObject(uid).getLong("dev"), blob);
                    if (id != null) {
                        identities.put(id.bundle.userId, id);
                    }
                }
                JSONObject devs = new JSONObject(StyxKeys.prefs().getString(PREF_DEVICES, "{}"));
                for (Iterator<String> it = devs.keys(); it.hasNext(); ) {
                    String k = it.next();
                    String[] parts = k.split(":");
                    byte[] pub = Base64.decode(devs.getString(k), Base64.NO_WRAP);
                    if (parts.length == 2 && pub.length == StyxPq.ED25519_PUBLIC_BYTES + StyxPq.X25519_BYTES + StyxPq.MLKEM_PUBLIC_BYTES) {
                        devices.put(k, bundleFromBytes(Long.parseLong(parts[0]), Long.parseLong(parts[1]), pub));
                    }
                }
                JSONObject auto = new JSONObject(StyxKeys.prefs().getString(PREF_AUTO, "{}"));
                for (Iterator<String> it = auto.keys(); it.hasNext(); ) {
                    String d = it.next();
                    JSONObject o = auto.getJSONObject(d);
                    ChatState st = new ChatState();
                    st.uid = o.getLong("uid");
                    st.rotate = o.optBoolean("rotate");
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
                    chats.put(Long.parseLong(d), st);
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
            for (StyxControl.Identity id : identities.values()) {
                JSONObject o = new JSONObject();
                o.put("dev", id.bundle.deviceId);
                o.put("w", StyxKeys.wrap(identityToBytes(id)));
                ids.put(Long.toString(id.bundle.userId), o);
            }
            JSONObject devs = new JSONObject();
            for (Map.Entry<String, StyxControl.Bundle> e : devices.entrySet()) {
                StyxControl.Bundle b = e.getValue();
                devs.put(e.getKey(), Base64.encodeToString(StyxControl.concat(b.ed25519, b.x25519, b.mlkem), Base64.NO_WRAP));
            }
            JSONObject auto = new JSONObject();
            for (Map.Entry<Long, ChatState> e : chats.entrySet()) {
                ChatState st = e.getValue();
                JSONObject o = new JSONObject();
                o.put("uid", st.uid);
                o.put("rotate", st.rotate);
                o.put("needAnn", st.needAnnounce);
                o.put("ann", st.announcedAt);
                o.put("unk", st.unknownSeenAt);
                o.put("removed", new JSONArray(st.removed));
                o.put("members", new JSONArray(st.members));
                o.put("served", new JSONArray(st.served));
                auto.put(Long.toString(e.getKey()), o);
            }
            StyxKeys.prefs().edit()
                    .putString(PREF_IDENTITIES, ids.toString())
                    .putString(PREF_DEVICES, devs.toString())
                    .putString(PREF_AUTO, auto.toString())
                    .apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static byte[] identityToBytes(StyxControl.Identity id) {
        return StyxControl.concat(id.ed25519Private, id.x25519Private, id.bundle.ed25519, id.bundle.x25519, id.bundle.mlkem, id.mlkemPrivate);
    }

    private static StyxControl.Identity identityFromBytes(long uid, long deviceId, byte[] blob) {
        int fixed = 32 + 32 + StyxPq.ED25519_PUBLIC_BYTES + StyxPq.X25519_BYTES + StyxPq.MLKEM_PUBLIC_BYTES;
        if (blob.length <= fixed) {
            return null;
        }
        ByteBuffer b = ByteBuffer.wrap(blob);
        byte[] edPriv = new byte[32];
        byte[] xPriv = new byte[32];
        byte[] edPub = new byte[StyxPq.ED25519_PUBLIC_BYTES];
        byte[] xPub = new byte[StyxPq.X25519_BYTES];
        byte[] kemPub = new byte[StyxPq.MLKEM_PUBLIC_BYTES];
        byte[] kemPriv = new byte[blob.length - fixed];
        b.get(edPriv).get(xPriv).get(edPub).get(xPub).get(kemPub).get(kemPriv);
        return new StyxControl.Identity(new StyxControl.Bundle(uid, deviceId, edPub, xPub, kemPub), edPriv, xPriv, kemPriv);
    }

    private static StyxControl.Bundle bundleFromBytes(long uid, long deviceId, byte[] pub) {
        ByteBuffer b = ByteBuffer.wrap(pub);
        byte[] ed = new byte[StyxPq.ED25519_PUBLIC_BYTES];
        byte[] x = new byte[StyxPq.X25519_BYTES];
        byte[] kem = new byte[StyxPq.MLKEM_PUBLIC_BYTES];
        b.get(ed).get(x).get(kem);
        return new StyxControl.Bundle(uid, deviceId, ed, x, kem);
    }
}
