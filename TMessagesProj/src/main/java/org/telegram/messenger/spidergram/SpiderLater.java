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
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ChatActivity;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/**
 * Scheduled messages of encrypted chats. Besides Telegram's own list such a message waits, sealed, on our mailbox
 * server (ops hold, drop, held; see relay-yc/) and goes from there into the chat's mailbox at its time, whether this
 * phone is on or not and whether Telegram can be reached or not. Both ways carry the same ciphertext.
 *
 * What the person does only changes what is wanted, and that is on the disk before anything goes to the network;
 * {@link #step} compares it with what the server and Telegram have confirmed and does the next thing. So it may stop
 * at any point and goes on from there after a restart.
 *
 * On the server the item says «mailbox only» until Telegram has confirmed the same ciphertext for the same time: then
 * people wait for Telegram's copy as with any other message. A new text or a new key makes a new version, which names
 * the ones before it ({@link SpiderExtras.Later}); of all of them people see one.
 *
 * Once the time has come nothing is put there again: the server is only asked what has become of it.
 *
 * Files, polls, repeated messages and those for «when online» are left to Telegram alone.
 */
public final class SpiderLater {

    /** Older keys may be gone from the others' phones after 30 days; the server takes 26. */
    private static final long AHEAD = 25L * 86400;
    private static final int PER_CHAT = 100;
    /** What is over is remembered for some time: Telegram's queue or its list may still bring it up. */
    private static final long REMEMBER = 2L * 86400;
    private static final int WHEN_ONLINE = 0x7FFFFFFE;
    /** The clocks of the server and of this phone may differ a little. */
    private static final long DUE = 2;
    private static final long LIST_EVERY_MS = 3600_000;
    private static final long TELEGRAM_AGAIN_MS = 60_000;
    /** An edit goes to Telegram by itself; only when it has not come through by then it is sent from here. */
    private static final long TELEGRAM_FIRST_MS = 15_000;
    private static final long REFUSED_MS = 5 * 60_000;
    private static final long KEY_AGAIN_MS = 10 * 60_000;
    /** Whoever wants the server to be first waits no longer than this. */
    private static final long SERVER_FIRST_MS = 6_000;
    private static final long MISSING_MS = 10_000;
    /** After its time Telegram's copy is waited for this long before the one from the server is shown. */
    private static final long TELEGRAM_COPY = 90;

    private static final int NOT_CANCELLED = 0;
    private static final int CANCEL_ALL = 1;
    /** It stays in Telegram's list and only leaves the server. */
    private static final int CANCEL_SERVER = 2;

    /** One message, by what its author wants. */
    static final class Entry {
        long uid;
        long dialogId;
        long topicId;
        int replyTo;
        String replyWire;
        long randomId;
        /** Hex of the secret that names it on the server. */
        String own;
        long at;
        String wire;
        /** Wire ids of the versions before this one, oldest first. */
        ArrayList<String> before = new ArrayList<>();
        /** The mailbox that belongs to the key of the wire. */
        String box;
        byte[] plain;
        boolean media;
        /** Sealed on this device: it looks after it. Others only do what the person asks for on them. */
        boolean made;
        /** Its number in the list of scheduled messages: this phone's own (< 0) until Telegram has it. */
        int mid;
        /** The number it had here before that: the screen may know it by this one a little longer. */
        int local;
        /** What Telegram has, null if it has not said so. */
        String tgWire;
        long tgAt;
        /** The person has moved it and Telegram has not confirmed that. */
        boolean moved;

        /** The last number of a change used, and the request that went out with it. */
        int v;
        int askedV;
        String askedKey;
        String askedItem;
        String askedWire;
        long askedAt;
        int askedFlag;
        /** What the server has confirmed. */
        int okV;
        String okWire;
        long okAt;
        int okFlag;
        /** Found in Telegram's list, put there by another device: the server is asked for the number first. */
        boolean unknown;
        /** Something the person has just done is not on the server yet. */
        boolean asked;
        boolean now;
        int cancel;
        /** It is certain that the server will not send it, and that Telegram will not. */
        boolean gone;
        boolean tgGone;
        /** The others have been told not to show it. */
        boolean told;
        /** The server has sent it. */
        boolean out;
        /** It is over; only remembered until then. */
        long done;

        /** Not saved. */
        String error;
        boolean oldKey;
        long nextMs;
        int tries;
        long changedMs = System.currentTimeMillis();
        long telegramMs;
        long sealMs;
        long missingMs;
        /** Something has changed since the current step began. */
        boolean kicked;
        ArrayList<Runnable> after = new ArrayList<>();

        private Entry() {
        }

        SpiderExtras.Later tag() {
            SpiderExtras.Later l = new SpiderExtras.Later();
            l.own = SpiderRelay.fromHex(own);
            l.before.addAll(before);
            return l;
        }

        /** For a version that takes the place of this one. */
        SpiderExtras.Later nextTag() {
            SpiderExtras.Later l = tag();
            if (wire != null) {
                l.before.add(id(wire));
            }
            return l;
        }

        /** The wire ids of all its versions, oldest first. */
        ArrayList<String> versions() {
            ArrayList<String> all = new ArrayList<>(before);
            if (wire != null) {
                all.add(id(wire));
            }
            return all;
        }

        private byte[] newPlain;
        private boolean newMedia;

        private JSONObject save() throws Exception {
            JSONObject o = new JSONObject();
            o.put("own", own).put("dl", dialogId).put("tp", topicId).put("rt", replyTo).put("r", randomId).put("at", at).put("mid", mid)
                    .put("made", made).put("tga", tgAt).put("mv", moved).put("v", v).put("unk", unknown).put("ask", asked).put("now", now)
                    .put("cn", cancel).put("gone", gone).put("tgn", tgGone).put("told", told).put("done", done).put("md", media).put("lm", local).put("out", out);
            putIf(o, "rw", replyWire);
            putIf(o, "w", wire);
            putIf(o, "bx", box);
            putIf(o, "tgw", tgWire);
            putIf(o, "pl", plain == null ? null : b64(plain));
            o.put("bf", new JSONArray(before));
            o.put("av", askedV).put("aa", askedAt).put("af", askedFlag).put("ov", okV).put("oa", okAt).put("of", okFlag);
            putIf(o, "ak", askedKey);
            putIf(o, "ad", askedItem);
            putIf(o, "aw", askedWire);
            putIf(o, "ow", okWire);
            return o;
        }

        private static void putIf(JSONObject o, String k, String value) throws Exception {
            if (value != null) {
                o.put(k, value);
            }
        }

        private static Entry read(long uid, JSONObject o) throws Exception {
            Entry e = new Entry();
            e.uid = uid;
            e.own = o.getString("own");
            e.dialogId = o.getLong("dl");
            e.topicId = o.optLong("tp");
            e.replyTo = o.optInt("rt");
            e.randomId = o.optLong("r");
            e.at = o.getLong("at");
            e.mid = o.optInt("mid");
            e.made = o.optBoolean("made");
            e.tgAt = o.optLong("tga");
            e.moved = o.optBoolean("mv");
            e.v = o.optInt("v");
            e.unknown = o.optBoolean("unk");
            e.asked = o.optBoolean("ask");
            e.now = o.optBoolean("now");
            e.cancel = o.optInt("cn");
            e.gone = o.optBoolean("gone");
            e.tgGone = o.optBoolean("tgn");
            e.told = o.optBoolean("told");
            e.done = o.optLong("done");
            e.media = o.optBoolean("md");
            e.local = o.optInt("lm");
            e.out = o.optBoolean("out");
            e.replyWire = text(o, "rw");
            e.wire = text(o, "w");
            e.box = text(o, "bx");
            e.tgWire = text(o, "tgw");
            e.plain = o.has("pl") ? Base64.decode(o.getString("pl"), Base64.NO_WRAP) : null;
            JSONArray a = o.optJSONArray("bf");
            for (int i = 0; a != null && i < a.length(); i++) {
                e.before.add(a.getString(i));
            }
            e.askedV = o.optInt("av");
            e.askedAt = o.optLong("aa");
            e.askedFlag = o.optInt("af");
            e.okV = o.optInt("ov");
            e.okAt = o.optLong("oa");
            e.okFlag = o.optInt("of");
            e.askedKey = text(o, "ak");
            e.askedItem = text(o, "ad");
            e.askedWire = text(o, "aw");
            e.okWire = text(o, "ow");
            e.changedMs = 0;
            return e;
        }

        private static String text(JSONObject o, String k) throws Exception {
            return o.has(k) ? o.getString(k) : null;
        }
    }

    private static final Object lock = new Object();
    /** By account and secret; an account is there once its entries have been read. */
    private static final HashMap<Long, LinkedHashMap<String, Entry>> accounts = new HashMap<>();
    /** random_id of a message that is about to be sent -> its number in the list here. */
    private static final HashMap<Long, Integer> localIds = new HashMap<>();
    /** Requests that carry a ciphertext already. */
    private static final Set<TLObject> ready = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
    /** "ownerUid:dialogId" -> when Telegram's list was last asked for. */
    private static final HashMap<String, Long> listed = new HashMap<>();
    /** Accounts that are being logged out at this moment. */
    private static final HashSet<Long> leaving = new HashSet<>();
    private static final Runnable run = SpiderLater::run;
    private static long runAt;

    private SpiderLater() {
    }

    private static String id(String wire) {
        return SpiderRelayCodec.wireId(wire);
    }

    private static String b64(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    private static long now(int account) {
        return SpiderV2Manager.serverNowSeconds(account);
    }

    // ---- what is kept -----------------------------------------------------------------------------

    /** False during a logout and after it: to ask the archive of such an account would create it anew. */
    private static boolean isHere(long uid) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (SpiderKeys.uidOf(a) == uid) {
                synchronized (lock) {
                    return !leaving.contains(uid);
                }
            }
        }
        return false;
    }

    /** Null if the archive cannot be opened (then Telegram alone has the scheduled messages). */
    private static LinkedHashMap<String, Entry> entriesOf(long uid) {
        if (uid == 0 || !isHere(uid)) {
            return null;
        }
        synchronized (lock) {
            LinkedHashMap<String, Entry> all = accounts.get(uid);
            if (all != null) {
                return all;
            }
        }
        List<byte[]> saved;
        try {
            saved = SpiderArchive.allLater(uid);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
        if (saved == null) {
            return null;
        }
        synchronized (lock) {
            LinkedHashMap<String, Entry> all = accounts.get(uid);
            if (all == null) {
                if (leaving.contains(uid)) {
                    return null;
                }
                accounts.put(uid, all = new LinkedHashMap<>());
                for (byte[] one : saved) {
                    try {
                        Entry e = Entry.read(uid, new JSONObject(new String(one, StandardCharsets.UTF_8)));
                        all.put(e.own, e);
                    } catch (Throwable t) {
                        FileLog.e(t);
                    }
                }
            }
            return all;
        }
    }

    static ArrayList<Entry> snapshot(long uid) { // test branch: SpiderE2ELater looks at them
        LinkedHashMap<String, Entry> all = entriesOf(uid);
        synchronized (lock) {
            return all == null ? new ArrayList<>() : new ArrayList<>(all.values());
        }
    }

    /** What is in memory only, for the screen: it must not wait for the disk. */
    private static Entry shown(long uid, long dialogId, int mid) {
        synchronized (lock) {
            LinkedHashMap<String, Entry> all = accounts.get(uid);
            if (all != null && mid != 0) {
                for (Entry e : all.values()) {
                    if ((e.mid == mid || mid < 0 && e.local == mid) && e.dialogId == dialogId && e.done == 0 && e.cancel != CANCEL_SERVER) {
                        return e;
                    }
                }
            }
            return null;
        }
    }

    private static Entry byNumber(long uid, long dialogId, int mid) {
        entriesOf(uid);
        return shown(uid, dialogId, mid);
    }

    /** False if it could not be written down: then nothing may rely on it. */
    private static boolean save(Entry e) {
        try {
            byte[] bytes;
            synchronized (lock) {
                LinkedHashMap<String, Entry> all = accounts.get(e.uid);
                if (all == null || all.get(e.own) != e) {
                    return false; // the account is gone
                }
                bytes = e.save().toString().getBytes(StandardCharsets.UTF_8);
            }
            return SpiderArchive.putLater(e.uid, e.own, bytes);
        } catch (Throwable t) {
            FileLog.e(t);
            return false;
        }
    }

    private static void remove(Entry e) {
        synchronized (lock) {
            LinkedHashMap<String, Entry> all = accounts.get(e.uid);
            if (all != null) {
                all.remove(e.own);
            }
        }
        SpiderArchive.removeLater(e.uid, e.own);
    }

    /** It is over. What it said and its secret are not kept any longer. */
    private static void finish(int account, Entry e) {
        synchronized (lock) {
            e.done = Math.max(1, Math.max(e.at, now(account)) + REMEMBER);
            e.plain = null;
            e.wire = e.okWire = e.askedWire = e.askedItem = e.askedKey = null;
        }
        save(e);
        redraw(account, e);
    }

    private static void redraw(int account, Entry e) {
        SpidergramUi.redrawLater(account, e.dialogId, e.mid);
    }

    static void forgetAccount(long uid) {
        synchronized (lock) {
            leaving.add(uid);
            accounts.remove(uid);
            String prefix = uid + ":";
            listed.keySet().removeIf(k -> k.startsWith(prefix));
        }
        AndroidUtilities.runOnUIThread(() -> { // the logout, which runs on this thread, is over by then
            synchronized (lock) {
                leaving.remove(uid);
            }
        });
    }

    /** SpiderArchive: the wires of messages whose time has not come; they are not part of the history. */
    static Set<String> waitingWires(long uid) {
        HashSet<String> out = new HashSet<>();
        for (Entry e : snapshot(uid)) {
            if (e.done == 0) {
                out.addAll(e.versions());
            }
        }
        return out;
    }

    /** AlertsCreator: what to know before a message for later is put into this chat, or null. */
    public static String note(int account, long dialogId) {
        if (dialogId >= 0 || org.telegram.messenger.ChatObject.isChannelAndNotMegaGroup(MessagesController.getInstance(account).getChat(-dialogId))) {
            return null;
        }
        return Spidergram.isEncrypted(account, dialogId) || SpiderGuard.waits(account, dialogId) ? SpiderStrings.LATER_IN_GROUP : null;
    }

    /** LogoutActivity: what happens to those that wait on the server, or nothing. */
    public static String logoutNote(int account) {
        int n = 0;
        for (Entry e : snapshot(SpiderKeys.uidOf(account))) {
            if (e.done == 0 && !e.gone && (e.v > 0 || e.unknown)) {
                n++;
            }
        }
        return n == 0 ? "" : String.format(SpiderStrings.LATER_LOGOUT, n);
    }

    // ---- the person writes, changes, moves, takes back --------------------------------------------

    /** SpiderRelay.sendInstead: the number under which this message is in the list here. */
    static void noteLocal(TLObject request, int mid) {
        long randomId = request instanceof TLRPC.TL_messages_sendMessage ? ((TLRPC.TL_messages_sendMessage) request).random_id
                : request instanceof TLRPC.TL_messages_sendMedia ? ((TLRPC.TL_messages_sendMedia) request).random_id : 0;
        if (randomId != 0 && mid < 0) {
            synchronized (lock) {
                localIds.put(randomId, mid);
            }
        }
    }

    /**
     * Spidergram.wireSendMessage: a scheduled message is about to be sealed for Telegram. What it will be on our server,
     * or null if Telegram alone gets it. One that is sent again keeps its ciphertext (wire).
     */
    static Entry begin(int account, long dialogId, long randomId, int at, int repeat, long topicId, int replyTo) throws Spidergram.Blocked {
        long uid = SpiderKeys.uidOf(account);
        LinkedHashMap<String, Entry> all = entriesOf(uid);
        if (all == null || randomId == 0) {
            return null;
        }
        Integer mid;
        int inChat = 0;
        synchronized (lock) {
            mid = localIds.remove(randomId);
            for (Entry e : all.values()) {
                if (e.randomId == randomId) {
                    if (e.done != 0 || e.cancel == CANCEL_ALL) {
                        throw new Spidergram.Blocked("later_over"); // Telegram's queue had kept it
                    }
                    if (mid != null && e.mid <= 0) {
                        e.mid = e.local = mid;
                    }
                    return e.cancel == NOT_CANCELLED ? e : null;
                }
                if (e.dialogId == dialogId && e.done == 0) {
                    inChat++;
                }
            }
        }
        if (repeat != 0 || at == WHEN_ONLINE || at <= now(account) + DUE || inChat >= PER_CHAT || SpiderGhost.isPutOff(dialogId, at)
                || SpiderRelay.sendBoxTag(uid, dialogId) == null) {
            return null;
        }
        Entry e = new Entry();
        e.uid = uid;
        e.dialogId = dialogId;
        e.topicId = topicId;
        Object[] answers = SpiderRelay.replyForLater(uid, account, dialogId, replyTo);
        e.replyTo = (Integer) answers[0];
        e.replyWire = (String) answers[1];
        e.randomId = randomId;
        e.own = SpiderControl.toHex(SpiderCrypto.randomBytes(SpiderExtras.Later.OWN_BYTES));
        e.at = at;
        e.mid = e.local = mid == null ? 0 : mid;
        return e;
    }

    /**
     * Spidergram.seal: this is what will be sealed for it. If nothing has changed since the last time (Telegram's request is
     * made once more), the ciphertext of then.
     */
    static String sealing(Entry e, byte[] body, boolean media) {
        byte[] plain = Spidergram.withoutLater(e.uid, body, media);
        if (e.wire != null && e.media == media && java.util.Arrays.equals(e.plain, plain) && e.box != null && e.box.equals(SpiderRelay.sendBoxTag(e.uid, e.dialogId))) {
            return e.wire;
        }
        e.newPlain = plain;
        e.newMedia = media;
        return null;
    }

    /** It has been sealed: from here on it waits. */
    static void sealed(Entry e, String wire) {
        if (wire == null || wire.equals(e.wire)) {
            return;
        }
        LinkedHashMap<String, Entry> all = entriesOf(e.uid);
        if (all == null) {
            return;
        }
        boolean isNew;
        synchronized (lock) {
            isNew = e.wire == null;
            if (!isNew) {
                e.before.add(id(e.wire));
                while (e.before.size() > SpiderExtras.Later.MAX_BEFORE) {
                    e.before.remove(0);
                }
            }
            e.wire = wire;
            e.plain = e.newPlain;
            e.media = e.newMedia;
            e.newPlain = null;
            e.box = SpiderRelay.sendBoxTag(e.uid, e.dialogId);
            e.made = true;
            e.asked = true;
            e.oldKey = false;
            e.changedMs = System.currentTimeMillis();
            all.put(e.own, e);
        }
        if (!save(e) && isNew) {
            synchronized (lock) {
                all.remove(e.own); // Telegram alone has it
            }
            return;
        }
        soon(e);
    }

    /** Spidergram.wireEditMessage: a scheduled message is being changed. Null if only Telegram has it. */
    static Entry forEdit(int account, long dialogId, TLRPC.TL_messages_editMessage r) {
        Entry e = byNumber(SpiderKeys.uidOf(account), dialogId, r.id);
        if (e == null || e.cancel != NOT_CANCELLED) {
            return null;
        }
        if (r.media != null || r.schedule_repeat_period != 0 || r.schedule_date == WHEN_ONLINE) {
            leave(e); // from now on it is something that only Telegram can carry
            return null;
        }
        if (e.at <= now(account) + DUE) {
            return null;
        }
        if (e.moved) {
            r.schedule_date = (int) e.at; // Telegram has not told the new time yet
        }
        return e;
    }

    static boolean isReady(TLObject request) {
        return ready.contains(request);
    }

    /**
     * SendMessagesHelper.editMessage: a scheduled message gets another time. The server is asked first, "go" asks Telegram
     * then. False if only Telegram has this message.
     */
    public static boolean move(int account, MessageObject message, int at, int repeat, Runnable go) {
        try {
            if (message == null || !message.scheduled || at == 0) {
                return false;
            }
            final Entry e = byNumber(SpiderKeys.uidOf(account), message.getDialogId(), message.getId());
            if (e == null || e.cancel != NOT_CANCELLED) {
                return false;
            }
            if (repeat != 0 || at == WHEN_ONLINE) {
                if (e.mid <= 0) {
                    Spidergram.toast(SpiderStrings.LATER_NO_NUMBER); // only Telegram can do that, and it has not got it yet
                    return true;
                }
                leave(e);
                return false;
            }
            if (e.at <= now(account) + DUE) {
                return false;
            }
            if (at > e.at || at - now(account) > AHEAD && (e.v > 0 || e.unknown)) {
                // Telegram may still send its copy at the old time, and that one names this letter: later than that it has another name.
                return renew(account, e, at) || e.mid <= 0;
            }
            synchronized (lock) {
                e.at = at;
                e.moved = true;
                e.asked = true;
                e.changedMs = System.currentTimeMillis();
            }
            save(e);
            requeue(account, e);
            show(account, e);
            first(account, e, go);
            return true;
        } catch (Throwable t) {
            FileLog.e(t);
            return false;
        }
    }

    // Requests for scheduled messages that Telegram has not answered yet: random id -> asks once more. What waits in the queue of
    // the connection has been written already, with the time of then.
    private static final java.util.concurrent.ConcurrentHashMap<Long, Runnable> queued = new java.util.concurrent.ConcurrentHashMap<>();

    private static long randomIdOf(TLObject request) {
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            return r.schedule_date != 0 && r.quick_reply_shortcut == null ? r.random_id : 0;
        }
        if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
            return r.schedule_date != 0 && r.quick_reply_shortcut == null ? r.random_id : 0;
        }
        return 0;
    }

    /** ConnectionsManager: this request has been handed over. "again" takes it back and makes it once more. */
    public static void onQueued(int account, TLObject request, Runnable again) {
        try {
            long randomId = randomIdOf(request);
            if (randomId == 0) {
                return;
            }
            synchronized (lock) {
                LinkedHashMap<String, Entry> all = accounts.get(SpiderKeys.uidOf(account));
                if (all != null) {
                    for (Entry e : all.values()) {
                        if (e.randomId == randomId && e.done == 0) {
                            queued.put(randomId, again);
                            return;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    /** Telegram is not connected and its request waits: it is made once more, with the time that holds now. */
    private static void requeue(int account, Entry e) {
        if (e.mid > 0 || e.randomId == 0
                || ConnectionsManager.getInstance(account).getConnectionState() == ConnectionsManager.ConnectionStateConnected) {
            return; // it gets the change as soon as its number is known
        }
        Runnable again = queued.remove(e.randomId);
        if (again != null) {
            again.run();
        }
    }

    /** Spidergram: the time to write into the request of this message, which may have been moved since it was made. */
    static int timeFor(Entry e, int scheduled) {
        return e != null && scheduled != 0 && e.moved && !e.now && e.at > 0 && e.at < WHEN_ONLINE ? (int) e.at : scheduled;
    }

    /**
     * SpiderServer: a scheduled message is being changed. Telegram may not have said yet by which number it knows this
     * one: then it changes here and on our server, and Telegram gets the change as soon as the number is known (step).
     * Null if the request can go to Telegram.
     */
    static TLObject answerEdit(int account, long dialogId, TLRPC.TL_messages_editMessage r) {
        final Entry e = byNumber(SpiderKeys.uidOf(account), dialogId, r.id);
        if (e == null || e.cancel != NOT_CANCELLED) {
            return SpiderServer.error("MESSAGE_ID_INVALID");
        }
        synchronized (lock) {
            if (e.mid > 0) {
                r.id = e.mid;
                return null;
            }
        }
        if (e.at <= now(account) + DUE) {
            return SpiderServer.error("MESSAGE_ID_INVALID");
        }
        boolean text = (r.flags & 2048) != 0 || r.rich_message != null;
        if (r.media != null && !(r.media instanceof TLRPC.TL_inputMediaEmpty) && !(r.media instanceof TLRPC.TL_inputMediaWebPage) || text && e.media) {
            return SpiderServer.error("SPIDERGRAM_BLOCKED_relay_media");
        }
        if (text) {
            try {
                sealed(e, Spidergram.sealAgain(e, account, r.message == null ? "" : r.message, r.entities, r.rich_message));
            } catch (Spidergram.Blocked b) {
                Spidergram.notifyBlocked(b.getMessage());
                return SpiderServer.error("SPIDERGRAM_BLOCKED_" + b.getMessage());
            }
        }
        synchronized (lock) {
            e.changedMs = 0; // nobody else tells Telegram
        }
        show(account, e);
        soon(e);
        return new TLRPC.TL_updates();
    }

    /** SpiderServer: numbers of this phone are never sent to Telegram; those that it has given meanwhile take their place. */
    static void numbers(int account, long dialogId, List<Integer> ids) {
        for (int i = ids.size() - 1; i >= 0; i--) {
            if (ids.get(i) < 0) {
                Entry e = byNumber(SpiderKeys.uidOf(account), dialogId, ids.get(i));
                if (e != null && e.mid > 0) {
                    ids.set(i, e.mid);
                } else {
                    ids.remove(i);
                }
            }
        }
    }

    /** MessageObject, ChatActivity: Telegram has not got it yet, and it can be changed all the same. */
    public static boolean canChange(int account, TLRPC.Message message) {
        if (message == null || message.id >= 0 || !message.out || message.send_state == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR) {
            return false;
        }
        Entry e = shown(SpiderKeys.uidOf(account), MessageObject.getDialogId(message), message.id);
        return e != null && e.made && e.cancel == NOT_CANCELLED && !e.now && e.at > now(account) + DUE;
    }

    /** The list on the screen says what is wanted, whether Telegram has heard of it or not. */
    static void show(int account, final Entry e) {
        final byte[] plain = e.plain;
        final boolean media = e.media;
        final long at = e.at;
        if (plain == null || e.mid == 0) {
            return;
        }
        SpiderChanges.applyWaiting(account, e.dialogId, e.mid, e.local, m -> {
            if (!media) {
                Spidergram.Body b = Spidergram.Body.unpack(plain);
                SpiderChanges.setWaiting(m, b.text, b.entities, b.extras.rich);
            }
            m.date = (int) at;
        });
    }

    /**
     * To a later time: it leaves the server and comes back under a new name, if need be when the time is near enough for it.
     * With the old name others could take the letter back, once Telegram has sent its own copy at the old time. False if it cannot be sealed anew now: then only Telegram moves it.
     */
    private static boolean renew(int account, Entry e, int at) {
        if (e.plain == null) {
            leave(e);
            return false;
        }
        Entry n = new Entry();
        n.uid = e.uid;
        n.dialogId = e.dialogId;
        n.topicId = e.topicId;
        n.replyTo = e.replyTo;
        n.replyWire = e.replyWire;
        n.local = e.local;
        n.own = SpiderControl.toHex(SpiderCrypto.randomBytes(SpiderExtras.Later.OWN_BYTES));
        n.at = at;
        n.plain = e.plain;
        n.media = e.media;
        n.before.addAll(e.versions());
        n.mid = e.mid;
        n.tgWire = e.tgWire;
        n.tgAt = e.tgAt;
        n.moved = true;
        String wire = null;
        try {
            wire = Spidergram.sealAgain(n, account);
        } catch (Spidergram.Blocked b) {
            FileLog.e(b);
        }
        if (wire == null && e.mid <= 0) {
            Spidergram.toast(SpiderStrings.LATER_NO_NUMBER); // it stays as it is
            return false;
        }
        leave(e);
        if (wire == null) {
            return false;
        }
        synchronized (lock) {
            n.randomId = e.randomId; // Telegram's queue asks by it
            e.randomId = 0;
        }
        save(e);
        sealed(n, wire);
        synchronized (lock) {
            n.changedMs = 0; // Telegram gets this version from here
        }
        requeue(account, n);
        show(account, n);
        soon(n);
        return true;
    }

    /** ChatActivity: «отправить сейчас». The server sends it, then "go" asks Telegram. False if only Telegram has them. */
    public static boolean sendNow(int account, long dialogId, List<Integer> ids, Runnable go) {
        try {
            final ArrayList<Entry> ours = new ArrayList<>();
            for (int mid : ids) {
                Entry e = byNumber(SpiderKeys.uidOf(account), dialogId, mid);
                if (e != null && e.cancel == NOT_CANCELLED && e.at > now(account) + DUE) {
                    synchronized (lock) {
                        e.now = true;
                        e.asked = true;
                        e.at = now(account);
                        e.telegramMs = 0;
                    }
                    save(e);
                    ours.add(e);
                }
            }
            if (ours.isEmpty()) {
                return false;
            }
            numbers(account, dialogId, ids);
            if (ids.isEmpty()) {
                for (Entry e : ours) {
                    soon(e); // Telegram has none of them: there is nothing to ask it for
                }
                return true;
            }
            final int[] left = {ours.size()};
            for (Entry e : ours) {
                first(account, e, () -> {
                    if (--left[0] == 0) {
                        go.run();
                    }
                });
            }
            return true;
        } catch (Throwable t) {
            FileLog.e(t);
            return false;
        }
    }

    /**
     * MessagesController.deleteMessages: scheduled messages are being deleted. Those that are ours stay in the list until it
     * is certain that they will not go out; the others are returned.
     */
    public static ArrayList<Integer> takeBack(int account, long dialogId, ArrayList<Integer> ids) {
        ArrayList<Integer> rest = new ArrayList<>();
        for (Integer mid : ids) {
            Entry e = null;
            try {
                e = mid == null ? null : byNumber(SpiderKeys.uidOf(account), dialogId, mid);
            } catch (Throwable t) {
                FileLog.e(t);
            }
            if (e == null) {
                rest.add(mid);
                continue;
            }
            synchronized (lock) {
                e.cancel = CANCEL_ALL;
                e.telegramMs = 0; // Telegram is asked at once, also if it has just been asked for a change
            }
            save(e);
            SpiderRelay.takeBack(e.uid, account, dialogId, e.versions());
            soon(e);
            redraw(account, e);
        }
        return rest;
    }

    /** Only Telegram keeps it from now on. */
    private static void leave(Entry e) {
        synchronized (lock) {
            e.cancel = CANCEL_SERVER;
        }
        save(e);
        soon(e);
    }

    /** "go" runs once (UI thread) the server has answered about this one, or cannot be reached. */
    private static void first(int account, Entry e, final Runnable go) {
        final boolean[] gone = new boolean[1];
        final Runnable once = () -> {
            if (!gone[0]) {
                gone[0] = true;
                if (e.mid > 0 && !SpiderRelay.telegramDown(account)) { // without a number it is not asked yet
                    e.telegramMs = System.currentTimeMillis();
                }
                go.run();
            }
        };
        synchronized (lock) {
            e.after.add(once);
            e.kicked = true;
        }
        AndroidUtilities.runOnUIThread(once, SERVER_FIRST_MS);
        soon(e);
    }

    // ---- what Telegram says -----------------------------------------------------------------------

    /** A message as it stands in the list of scheduled ones: its number has nothing to do with those of the chat. */
    static boolean isWaiting(int account, TLRPC.Message message) {
        return message.spiderScheduled || message.date > SpiderKeys.now() - 600 && message.date > now(account) + DUE;
    }

    /** ConnectionsManager: an answer has been read, its messages are about to be opened. */
    public static void onRead(TLObject request, TLObject response) {
        if ((request instanceof TLRPC.TL_messages_getScheduledHistory || request instanceof TLRPC.TL_messages_getScheduledMessages)
                && response instanceof TLRPC.messages_Messages) {
            for (TLRPC.Message m : ((TLRPC.messages_Messages) response).messages) {
                m.spiderScheduled = true;
            }
        }
    }

    /** Spidergram.applyDecrypted: Telegram's list has this ciphertext. */
    static void onListed(final int account, final long uid, final long dialogId, TLRPC.Message message, final String wire, final SpiderExtras.Later later) {
        if (later == null || later.own == null || uid == 0 || !message.out) {
            return;
        }
        final int mid = message.id;
        final long date = message.date;
        final boolean ours = message.schedule_repeat_period == 0 && message.date != WHEN_ONLINE;
        synchronized (lock) {
            // At once: the screen is about to use this number, and the queue may be waiting for the server.
            LinkedHashMap<String, Entry> all = accounts.get(uid);
            Entry e = all == null ? null : all.get(SpiderControl.toHex(later.own));
            if (e != null && e.done == 0 && e.cancel != CANCEL_SERVER && e.mid <= 0) {
                e.mid = mid;
            }
        }
        SpiderRelay.post(() -> {
            try {
                listed(account, uid, dialogId, mid, date, wire, later, ours);
            } catch (Throwable t) {
                FileLog.e(t);
            }
        }, 0);
    }

    private static void listed(int account, long uid, long dialogId, int mid, long date, String wire, SpiderExtras.Later later, boolean ours) {
        LinkedHashMap<String, Entry> all = entriesOf(uid);
        if (all == null) {
            return;
        }
        String own = SpiderControl.toHex(later.own);
        String got = id(wire);
        Entry e;
        boolean late = false;
        synchronized (lock) {
            e = all.get(own);
            if (e != null && (e.done != 0 || e.cancel == CANCEL_SERVER)) {
                // Moved far away, under a new name, before Telegram had said its number?
                for (Entry n : all.values()) {
                    if (n != e && n.done == 0 && n.dialogId == dialogId && n.mid <= 0 && n.before.contains(got)) {
                        e = n;
                        break;
                    }
                }
            }
            if (e != null && e.done != 0 && (e.out || e.cancel == CANCEL_ALL) && date > now(account) + DUE) {
                late = System.currentTimeMillis() - e.telegramMs > TELEGRAM_AGAIN_MS;
                e.mid = mid;
            }
            if (e == null) {
                if (!ours) {
                    return;
                }
                // Another device of this person has put it there. From here it can be taken back or changed as well.
                e = new Entry();
                e.uid = uid;
                e.dialogId = dialogId;
                e.own = own;
                e.at = date;
                e.mid = mid;
                e.wire = wire;
                e.before.addAll(later.before);
                e.tgWire = got;
                e.tgAt = date;
                e.unknown = true;
                for (Entry other : all.values()) {
                    if (other.mid == mid && other.dialogId == dialogId && other.done == 0) {
                        other.mid = 0; // it has a new name since it was moved far away
                    }
                }
                all.put(own, e);
            } else if (e.done != 0 || e.cancel == CANCEL_SERVER) {
                if (!late) {
                    return;
                }
                e.telegramMs = System.currentTimeMillis();
            } else {
                e.missingMs = 0;
                e.mid = mid;
                e.tgWire = got;
                e.tgAt = date;
                if (e.cancel == CANCEL_ALL) {
                    e.tgGone = false; // it had reached Telegram after all
                } else if (e.cancel == NOT_CANCELLED) {
                    if (!got.equals(id(e.wire)) && later.before.contains(id(e.wire))) {
                        // Changed on another device, which looks after it now.
                        e.wire = wire;
                        e.before = new ArrayList<>(later.before);
                        e.plain = null;
                        e.box = null;
                        e.made = false;
                        e.asked = false;
                        e.unknown = true;
                        e.at = date;
                    }
                    if (date == e.at) {
                        e.moved = false;
                    } else if (!e.moved && !e.now) {
                        e.at = date; // moved on another device, or in another app
                        e.asked = e.made;
                    }
                }
            }
        }
        if (late) {
            deleteInTelegram(account, e); // it had got it after all, when it was gone or taken back already
            return;
        }
        if (!ours && e.cancel == NOT_CANCELLED) {
            leave(e); // made into a repeated one, or one for «when online»: only Telegram can do that
            return;
        }
        save(e);
        redraw(account, e);
        soon(e);
        if (e.cancel == NOT_CANCELLED && e.made && (!got.equals(id(e.wire)) || date != e.at)) {
            final Entry changed = e;
            SpiderRelay.post(() -> show(account, changed), 1500); // after what Telegram has just said is on the screen
        }
    }

    /** Spidergram.applyDecrypted: my own message is in the chat, Telegram has brought it. */
    static void onWent(final long uid, final long dialogId, final String wire) {
        synchronized (lock) {
            LinkedHashMap<String, Entry> all = accounts.get(uid);
            if (all == null || all.isEmpty()) {
                return;
            }
        }
        SpiderRelay.post(() -> {
            String got = id(wire);
            for (Entry e : snapshot(uid)) {
                if (e.done == 0 && e.dialogId == dialogId && e.versions().contains(got)) {
                    soon(e);
                }
            }
        }, 200);
    }

    /** MessagesController: these have left Telegram's list. "sent" names the messages they have become, if they have. */
    public static void onUnlisted(final int account, final long dialogId, List<Integer> ids, List<Integer> sent) {
        if (sent != null && !sent.isEmpty()) {
            return;
        }
        final ArrayList<Integer> gone = new ArrayList<>(ids);
        SpiderRelay.post(() -> {
            long uid = SpiderKeys.uidOf(account);
            for (Entry e : snapshot(uid)) {
                if (e.done == 0 && e.dialogId == dialogId && e.mid > 0 && gone.contains(e.mid)) {
                    missing(e);
                }
            }
        }, 0);
    }

    private static void missing(Entry e) {
        if (e.cancel == CANCEL_ALL) {
            e.tgGone = true;
            save(e);
        } else if (e.missingMs == 0) {
            e.missingMs = System.currentTimeMillis();
        }
        soon(e);
    }

    /** ConnectionsManager: Telegram has answered. */
    public static void onAnswered(final int account, TLObject request, TLObject response, TLRPC.TL_error error) {
        try {
            final long randomId = randomIdOf(request);
            if (randomId != 0) {
                queued.remove(randomId);
            }
            if (error != null) {
                if (randomId != 0 && error.code != -2000 && !"RANDOM_ID_DUPLICATE".equals(error.text)) { // that one: Telegram has it
                    SpiderRelay.post(() -> refused(account, randomId), 0);
                }
                return;
            }
            if (request instanceof TLRPC.TL_messages_getScheduledHistory && response instanceof TLRPC.messages_Messages
                    && !(response instanceof TLRPC.TL_messages_messagesNotModified)) {
                final long dialogId = Spidergram.DialogIdOf.input(((TLRPC.TL_messages_getScheduledHistory) request).peer);
                final HashSet<Integer> there = new HashSet<>();
                for (TLRPC.Message m : ((TLRPC.messages_Messages) response).messages) {
                    there.add(m.id);
                }
                // After what was in the list (onListed goes through the same queue).
                SpiderRelay.post(() -> {
                    long nowMs = System.currentTimeMillis();
                    for (Entry e : snapshot(SpiderKeys.uidOf(account))) {
                        if (e.done == 0 && e.dialogId == dialogId && e.mid > 0 && !there.contains(e.mid) && nowMs - e.changedMs > MISSING_MS) {
                            missing(e);
                        }
                    }
                }, 0);
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    /** Telegram does not take this message: the person sees that and sends it again, so it must not go out from here as well. */
    private static void refused(int account, long randomId) {
        for (Entry e : snapshot(SpiderKeys.uidOf(account))) {
            if (e.randomId == randomId && e.done == 0 && e.cancel == NOT_CANCELLED && e.at > now(account) + DUE) {
                synchronized (lock) {
                    e.randomId = 0;
                }
                leave(e);
            }
        }
    }

    // ---- one step after another -------------------------------------------------------------------

    /** SpiderRelay's timer: goes on if there is anything to do and it is not planned already. */
    static void wake() {
        if (runAt == 0) {
            run();
        }
    }

    /** The app is on the screen again, or the connection has changed: nothing waits any longer. */
    static void poke() {
        SpiderRelay.post(() -> {
            synchronized (lock) {
                for (LinkedHashMap<String, Entry> all : accounts.values()) {
                    for (Entry e : all.values()) {
                        if (e.error == null) {
                            e.nextMs = 0;
                            e.tries = 0;
                        }
                    }
                }
            }
            run();
        }, 0);
    }

    /** The chat has a new key: what waits is sealed again at once. */
    static void onNewKey(final long uid, final long dialogId) {
        SpiderRelay.post(() -> {
            for (Entry e : snapshot(uid)) {
                if (e.dialogId == dialogId && e.done == 0 && e.made) {
                    soon(e);
                }
            }
        }, 0);
    }

    private static void soon(Entry e) {
        synchronized (lock) {
            e.nextMs = 0;
            e.kicked = true;
        }
        SpiderRelay.cancel(run);
        SpiderRelay.post(run, 0);
    }

    private static void run() {
        SpiderRelay.cancel(run);
        long next = Long.MAX_VALUE;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            long uid = SpiderKeys.uidOf(a);
            if (uid == 0 || !UserConfig.getInstance(a).isClientActivated()) {
                continue;
            }
            HashSet<Long> dialogs = new HashSet<>();
            for (Entry e : snapshot(uid)) {
                long wait;
                if (e.nextMs > System.currentTimeMillis()) {
                    wait = e.nextMs - System.currentTimeMillis();
                } else {
                    e.kicked = false;
                    try {
                        wait = Math.max(100, step(a, e));
                    } catch (Throwable t) {
                        FileLog.e(t);
                        wait = 60_000;
                    }
                    synchronized (lock) {
                        if (e.kicked) {
                            wait = 100; // changed while the server was being asked
                        }
                        e.nextMs = System.currentTimeMillis() + wait;
                    }
                }
                next = Math.min(next, wait);
                if (e.done == 0 || e.local < 0 && e.mid <= 0) {
                    dialogs.add(e.dialogId); // the second: Telegram never said whether it has got it
                }
            }
            for (long dialogId : dialogs) {
                next = Math.min(next, look(a, uid, dialogId));
            }
        }
        runAt = next == Long.MAX_VALUE ? 0 : System.currentTimeMillis() + next;
        if (runAt != 0) {
            SpiderRelay.post(run, next);
        }
    }

    /** A request for Telegram has been stopped, and it may have got it all the same: its list is asked for in a moment. */
    private static void lookSoon(Entry e) {
        synchronized (lock) {
            listed.put(e.uid + ":" + e.dialogId, System.currentTimeMillis() - LIST_EVERY_MS + 5_000);
        }
    }

    /** Telegram's list is looked through after a start and once an hour: it may have been changed in another app. Returns when next. */
    private static long look(int account, long uid, long dialogId) {
        if (SpiderRelay.telegramDown(account)) {
            return Long.MAX_VALUE;
        }
        long nowMs = System.currentTimeMillis();
        String k = uid + ":" + dialogId;
        synchronized (lock) {
            Long last = listed.get(k);
            if (last != null && nowMs - last < LIST_EVERY_MS) {
                return LIST_EVERY_MS - (nowMs - last) + 100;
            }
            listed.put(k, nowMs);
        }
        AndroidUtilities.runOnUIThread(() -> {
            TLRPC.TL_messages_getScheduledHistory req = new TLRPC.TL_messages_getScheduledHistory();
            req.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                if (error != null) {
                    synchronized (lock) {
                        listed.remove(k);
                    }
                }
            });
        });
        return LIST_EVERY_MS;
    }

    /** Does the next thing for this message. Returns in how many milliseconds to look at it again. */
    private static long step(int account, Entry e) throws Exception {
        long now = now(account);
        if (e.done != 0) {
            if (now > e.done) {
                remove(e);
            }
            return LIST_EVERY_MS;
        }
        if (e.cancel != NOT_CANCELLED) {
            return stepCancel(account, e, now);
        }
        if (e.missingMs != 0) {
            if (newestShown(e) >= 0) {
                e.missingMs = 0;
                if (e.at > now + DUE) { // «отправить сейчас» on another device
                    synchronized (lock) {
                        e.now = true;
                        e.asked = true;
                        e.at = now;
                    }
                    save(e);
                }
            } else if (e.at <= now + DUE) {
                e.missingMs = 0;
            } else if (System.currentTimeMillis() - e.missingMs < MISSING_MS) {
                return 2_000;
            } else {
                synchronized (lock) {
                    e.cancel = CANCEL_ALL;
                    e.tgGone = true;
                }
                save(e);
                return 0;
            }
        }
        if (e.now && e.okAt != e.at && now - e.at > 3600) {
            leave(e); // Telegram has sent it long ago; the server shall not bring it at the time it knows
            return 100;
        }
        if (e.at > now - DUE || e.now && e.okAt != e.at) {
            return stepWait(account, e, now);
        }
        return stepDue(account, e, now);
    }

    private static long untilDue(Entry e, long now) {
        return Math.min(LIST_EVERY_MS, Math.max(1, e.at - now + DUE + 1) * 1000);
    }

    private static long backOff(Entry e) {
        return Math.min(60_000, 2_000L << Math.min(5, e.tries++));
    }

    /** Its time has not come: the server and Telegram get what is wanted. */
    private static long stepWait(int account, Entry e, long now) throws Exception {
        if (!e.made && !e.asked) {
            return untilDue(e, now);
        }
        long nowMs = System.currentTimeMillis();
        boolean down = SpiderRelay.telegramDown(account);
        if (e.made && !e.now) {
            sealAgain(account, e, now, nowMs, down);
        }
        boolean telegram = e.mid > 0 && id(e.wire).equals(e.tgWire) && (e.tgAt == e.at || e.now && !down);
        if (!telegram && !down && e.mid > 0 && e.tgWire != null && !e.now && nowMs - e.changedMs > TELEGRAM_FIRST_MS && nowMs - e.telegramMs > TELEGRAM_AGAIN_MS) {
            e.telegramMs = nowMs;
            editInTelegram(account, e);
        }
        long again = telegram || down || e.mid <= 0 ? untilDue(e, now) : Math.min(untilDue(e, now), TELEGRAM_FIRST_MS);
        if (e.at - now > AHEAD) {
            return Math.min(again, LIST_EVERY_MS);
        }
        if (e.unknown) {
            Object state = held(e);
            if (state == null) {
                return backOff(e);
            }
            if (state != JSONObject.NULL && !"held".equals(((JSONObject) state).optString("state"))) {
                goAfter(e);
                return over(account, e, (JSONObject) state, now);
            }
            synchronized (lock) {
                e.unknown = false;
                e.v = state == JSONObject.NULL ? e.v : Math.max(e.v, ((JSONObject) state).optInt("v"));
            }
        }
        int flag = telegram ? 0 : SpiderRelayCodec.FLAG_RELAY_ONLY;
        if (e.okV > 0 && e.wire.equals(e.okWire) && e.okAt == e.at && e.okFlag == flag) {
            e.asked = false;
            return again;
        }
        // One that goes off at once may be out already: the same request once more tells which version that was.
        if (e.askedItem == null || !e.wire.equals(e.askedWire) || e.askedAt != e.at || e.askedFlag != flag && !e.now) {
            String box = e.box != null ? e.box : SpiderRelay.sendBoxTag(e.uid, e.dialogId);
            byte[][] item = SpiderRelay.itemForLater(e.uid, e.dialogId, box, e.wire, flag != 0, e.at, e.topicId, e.replyTo, e.replyWire);
            if (item == null) {
                fail(account, e, "no_key");
                return KEY_AGAIN_MS;
            }
            synchronized (lock) {
                e.v++;
                e.askedV = e.v;
                e.askedKey = b64(item[0]);
                e.askedItem = b64(item[1]);
                e.askedWire = e.wire;
                e.askedAt = e.at;
                e.askedFlag = flag;
            }
            if (!save(e)) {
                return backOff(e);
            }
        }
        String[] error = new String[1];
        JSONObject answer = SpiderRelay.ask(new JSONObject().put("op", "hold").put("own", b64(SpiderRelay.fromHex(e.own))).put("v", e.askedV)
                .put("k", e.askedKey).put("at", e.now ? 1 : e.askedAt).put("d", e.askedItem), error); // 1: at once, whatever its clock says
        if (answer == null) {
            if (error[0] == null || "busy".equals(error[0])) {
                return backOff(e);
            }
            fail(account, e, error[0]);
            goAfter(e);
            return REFUSED_MS;
        }
        e.tries = 0;
        String state = answer.optString("state");
        if ("held".equals(state)) {
            int v = answer.optInt("v");
            if (!answer.optBoolean("ok")) {
                // Another device has changed it meanwhile. What the person has just asked for here goes on top of that.
                synchronized (lock) {
                    e.v = Math.max(e.v, v);
                    e.askedItem = null;
                    if (!e.asked) {
                        e.made = false;
                    }
                }
                save(e);
                return 1_000;
            }
            confirmed(e);
            goAfter(e);
            redraw(account, e);
            return e.now ? 5_000 : 100;
        }
        goAfter(e);
        return over(account, e, answer, now);
    }

    private static void confirmed(Entry e) {
        synchronized (lock) {
            e.okV = e.askedV;
            e.okWire = e.askedWire;
            e.okAt = e.askedAt;
            e.okFlag = e.askedFlag;
            e.error = null;
            if (e.wire.equals(e.okWire) && e.at == e.okAt) {
                e.asked = false;
            }
        }
        save(e);
    }

    private static void fail(int account, Entry e, String why) {
        if (!why.equals(e.error)) {
            e.error = why;
            FileLog.d("spider later: not on the server: " + why);
            redraw(account, e);
        }
    }

    private static void goAfter(Entry e) {
        ArrayList<Runnable> go;
        synchronized (lock) {
            if (e.kicked) {
                return; // the server has answered about what was there before
            }
            go = e.after;
            e.after = new ArrayList<>();
        }
        for (Runnable r : go) {
            AndroidUtilities.runOnUIThread(r);
        }
    }

    /** The chat has a new key: whoever was removed must not read it, whoever has joined shall. */
    private static void sealAgain(int account, Entry e, long now, long nowMs, boolean down) {
        String box = SpiderRelay.sendBoxTag(e.uid, e.dialogId);
        if (box == null || box.equals(e.box) || e.plain == null || e.at - now < 60 || nowMs < e.sealMs) {
            return;
        }
        if (e.mid > 0 && down) {
            // Telegram would still send the old ciphertext, and older builds would show both.
            return;
        }
        try {
            boolean asked = e.asked;
            String wire = Spidergram.sealAgain(e, account);
            sealed(e, wire);
            synchronized (lock) {
                e.asked = asked; // the person has not asked for anything: a change made on another device wins
                e.changedMs = 0; // nobody else tells Telegram
            }
            save(e);
        } catch (Throwable t) {
            // The version with the old key stays, and its author sees that.
            FileLog.e(t);
            e.sealMs = nowMs + KEY_AGAIN_MS;
            e.oldKey = true;
            redraw(account, e);
        }
    }

    /** Telegram's copy gets this version and this time (sealed already). */
    private static void editInTelegram(final int account, final Entry e) {
        final String wire = e.wire;
        final long at = e.at;
        final int mid = e.mid;
        AndroidUtilities.runOnUIThread(() -> {
            final TLRPC.TL_messages_editMessage req = new TLRPC.TL_messages_editMessage();
            req.peer = MessagesController.getInstance(account).getInputPeer(e.dialogId);
            req.id = mid;
            req.message = wire;
            req.no_webpage = true;
            req.schedule_date = (int) at;
            req.flags |= 2048 | 32768;
            req.entities = Spidergram.wireEntities(wire);
            if (!req.entities.isEmpty()) {
                req.flags |= 8;
            }
            ready.add(req);
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                ready.remove(req);
                if (error == null) {
                    MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
                } else if (error.text != null && error.text.contains("MESSAGE_NOT_MODIFIED")) {
                    SpiderRelay.post(() -> {
                        synchronized (lock) {
                            e.tgWire = id(wire);
                            e.tgAt = at;
                            e.moved &= e.at != at;
                        }
                        save(e);
                        soon(e);
                    }, 0);
                }
            });
        });
    }

    /** What the server says about it: an object, JSONObject.NULL if it knows nothing, null without an answer. */
    private static Object held(Entry e) throws Exception {
        JSONObject answer = SpiderRelay.ask(new JSONObject().put("op", "held").put("own", new JSONArray().put(b64(SpiderRelay.fromHex(e.own)))), new String[1]);
        JSONArray states = answer == null ? null : answer.optJSONArray("held");
        if (states == null || states.length() != 1) {
            return null;
        }
        JSONObject state = states.optJSONObject(0);
        return state == null ? JSONObject.NULL : state;
    }

    /** Its place among the versions of the newest one that Telegram has brought into the chat, -1 if none. */
    private static int newestShown(Entry e) {
        ArrayList<String> all = e.versions();
        for (int i = all.size() - 1; i >= 0; i--) {
            if (SpiderRelay.isShown(e.uid, e.dialogId, all.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /** Its time has come. Nothing is put on the server any more: a letter that it has sent long ago would go out twice. */
    private static long stepDue(int account, Entry e, long now) throws Exception {
        goAfter(e);
        int newest = newestShown(e);
        if (newest >= 0 && newest == e.before.size()) {
            finish(account, e); // Telegram has brought the last version
            return LIST_EVERY_MS;
        }
        if (!e.made) {
            if (now > e.at + TELEGRAM_COPY) {
                finish(account, e); // the mailbox brings it here like everybody else's
            }
            return 10_000;
        }
        if (e.v == 0) {
            remove(e); // the server never heard of it, it is Telegram's alone
            redraw(account, e);
            return LIST_EVERY_MS;
        }
        if (e.okV == 0) {
            // It is not known whether the request came through. It must not come through now.
            JSONObject answer = SpiderRelay.ask(new JSONObject().put("op", "drop").put("own", b64(SpiderRelay.fromHex(e.own))), new String[1]);
            if (answer == null) {
                return backOff(e);
            }
            if (!"sent".equals(answer.optString("state"))) {
                remove(e);
                redraw(account, e);
                return LIST_EVERY_MS;
            }
            return over(account, e, answer, now);
        }
        Object state = held(e);
        if (state == null) {
            return backOff(e);
        }
        e.tries = 0;
        if (state == JSONObject.NULL) {
            return went(account, e, e.okV, now); // so long ago that the server has forgotten it
        }
        if ("held".equals(((JSONObject) state).optString("state"))) {
            if (((JSONObject) state).optLong("at") > now + DUE) {
                // It was moved to an earlier time, and the server has not heard of that. It is there for certain, so
                // sending it off cannot make a second one.
                synchronized (lock) {
                    e.now = true;
                    e.asked = true;
                    e.v = Math.max(e.v, ((JSONObject) state).optInt("v"));
                }
                save(e);
                return 100;
            }
            return now - e.at < 120 ? 10_000 : 60_000; // its timer comes once a minute
        }
        return over(account, e, (JSONObject) state, now);
    }

    /** The server says that it has sent it, or that it was taken back (on another device). */
    private static long over(int account, Entry e, JSONObject answer, long now) {
        if ("sent".equals(answer.optString("state"))) {
            return went(account, e, answer.optInt("v"), now);
        }
        // Another device has taken it from the server, and deals with Telegram's copy itself: it may have meant to keep that one.
        finish(account, e);
        return LIST_EVERY_MS;
    }

    /** This version of it has gone out from the server. */
    private static long went(final int account, final Entry e, int v, long now) {
        e.out = true;
        if (e.cancel == CANCEL_ALL) {
            // Too late to take it back. It is a message like any other now, and can be deleted in the chat.
            synchronized (lock) {
                e.cancel = NOT_CANCELLED;
            }
            save(e);
            SpiderRelay.keep(e.uid, e.versions());
            Spidergram.toast(SpiderStrings.LATER_TOO_LATE);
        }
        String wire = v == e.okV ? e.okWire : v == e.askedV ? e.askedWire : null;
        if (wire == null) {
            finish(account, e); // of another device: the mailbox brings it here
            return LIST_EVERY_MS;
        }
        String sent = id(wire);
        boolean down = SpiderRelay.telegramDown(account);
        ArrayList<String> all = e.versions();
        int place = all.indexOf(sent);
        boolean shown = SpiderRelay.isShown(e.uid, e.dialogId, sent);
        if (!shown && e.mid > 0 && !down && sent.equals(e.tgWire)
                && (e.tgAt <= now + DUE ? now - e.at < TELEGRAM_COPY : System.currentTimeMillis() - e.telegramMs < TELEGRAM_AGAIN_MS)) {
            return 3_000; // Telegram sends it as well, and is here
        }
        final int mid = e.mid;
        boolean news = false;
        if (!shown) {
            int flag = v == e.okV ? e.okFlag : e.askedFlag;
            news = SpiderRelay.showMine(e.uid, account, e.dialogId, wire, flag != 0, e.now ? now : Math.min(e.at, now), e.topicId, e.replyTo, e.replyWire);
        }
        if (!shown && mid > 0 && !e.tgGone && e.tgAt > now + DUE) {
            // It went out at another time than Telegram knows, whose copy goes now as well, or not at all if it is not the same.
            if (news) {
                AndroidUtilities.runOnUIThread(() -> unlist(account, e.dialogId, mid));
            }
            if (down) {
                return 30_000;
            }
            long nowMs = System.currentTimeMillis();
            if (nowMs - e.telegramMs > TELEGRAM_AGAIN_MS) {
                e.telegramMs = nowMs;
                if (sent.equals(e.tgWire)) {
                    sendInTelegram(account, e);
                } else {
                    deleteInTelegram(account, e);
                }
            }
            return 5_000;
        }
        if (mid < 0) {
            lookSoon(e);
        }
        if (mid != 0) {
            AndroidUtilities.runOnUIThread(() -> {
                if (mid < 0) {
                    SendMessagesHelper.getInstance(account).spiderTakeLater(mid);
                }
                unlist(account, e.dialogId, mid);
            });
        }
        if (place > 0) {
            // Telegram may have an older version and send it: that one is not wanted.
            ArrayList<String> older = new ArrayList<>(all.subList(0, place));
            SpiderRelay.takeBack(e.uid, account, e.dialogId, older);
            forgetWires(e, older);
        }
        if (place >= 0 && place < all.size() - 1) {
            Spidergram.toast(SpiderStrings.LATER_OLD_TEXT);
            if (mid <= 0) {
                forgetWires(e, all.subList(place + 1, all.size()));
            }
        }
        finish(account, e);
        return LIST_EVERY_MS;
    }

    private static void forgetWires(Entry e, List<String> ids) {
        ArrayList<byte[]> wires = new ArrayList<>();
        for (String one : ids) {
            wires.add(SpiderRelay.fromHex(one));
        }
        SpiderArchive.onDeletedWireIds(e.uid, wires);
    }

    /** UI thread: it leaves the list of scheduled messages on this phone. */
    private static void unlist(int account, long dialogId, int mid) {
        ArrayList<Integer> ids = new ArrayList<>();
        ids.add(mid);
        MessagesController.getInstance(account).deleteMessages(ids, null, null, dialogId, 0, false, ChatActivity.MODE_SCHEDULED, true);
    }

    /** It is not wanted any more. The person sees it until neither the server nor Telegram can send it. */
    private static long stepCancel(final int account, final Entry e, long now) throws Exception {
        long wait = LIST_EVERY_MS;
        if (!e.gone) {
            if (e.v == 0 && !e.unknown) {
                e.gone = true; // it never went there
                save(e);
            } else {
                JSONObject answer = SpiderRelay.ask(new JSONObject().put("op", "drop").put("own", b64(SpiderRelay.fromHex(e.own))), new String[1]);
                if (answer == null) {
                    wait = backOff(e);
                } else if ("sent".equals(answer.optString("state"))) {
                    if (e.cancel == CANCEL_SERVER) {
                        finish(account, e);
                        return LIST_EVERY_MS;
                    }
                    return went(account, e, answer.optInt("v"), now);
                } else {
                    synchronized (lock) {
                        e.gone = true;
                        e.tries = 0;
                    }
                    save(e);
                    redraw(account, e);
                }
            }
        }
        goAfter(e);
        if (e.cancel == CANCEL_SERVER) {
            if (e.gone) {
                finish(account, e);
            }
            return wait;
        }
        if (!e.tgGone) {
            if (e.mid <= 0) {
                final int local = e.mid;
                if (local != 0) {
                    lookSoon(e);
                    AndroidUtilities.runOnUIThread(() -> SendMessagesHelper.getInstance(account).spiderTakeLater(local));
                }
                e.tgGone = true; // out of Telegram's queue; its list is watched until the time has passed
            } else if (!SpiderRelay.telegramDown(account)) {
                long nowMs = System.currentTimeMillis();
                if (nowMs - e.telegramMs > TELEGRAM_AGAIN_MS) {
                    e.telegramMs = nowMs;
                    deleteInTelegram(account, e);
                }
                wait = Math.min(wait, TELEGRAM_AGAIN_MS);
            } else if (e.gone && !e.told) {
                e.told = true;
                save(e);
                SpiderRelay.tellTakenBack(e.uid, e.dialogId, e.versions());
            }
        }
        if (e.gone && e.mid > 0 && !e.tgGone && now > e.at + TELEGRAM_COPY) {
            e.tgGone = true; // it is not in the list any more; if Telegram has sent it, it is deleted from the chat (takeBack)
        }
        if (!e.gone || !e.tgGone) {
            return wait;
        }
        final int mid = e.mid;
        if (mid != 0) {
            AndroidUtilities.runOnUIThread(() -> unlist(account, e.dialogId, mid));
        }
        forgetWires(e, e.versions());
        if (now <= e.at + DUE && mid <= 0) {
            // Telegram may have got it although it never said so: then it turns up in the list.
            e.mid = 0;
            save(e);
            return untilDue(e, now);
        }
        finish(account, e);
        return LIST_EVERY_MS;
    }

    private static void sendInTelegram(final int account, final Entry e) {
        final int mid = e.mid;
        AndroidUtilities.runOnUIThread(() -> {
            TLRPC.TL_messages_sendScheduledMessages req = new TLRPC.TL_messages_sendScheduledMessages();
            req.peer = MessagesController.getInstance(account).getInputPeer(e.dialogId);
            req.id.add(mid);
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                if (error == null) {
                    MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
                } else if (error.text != null && error.text.contains("MESSAGE_ID_INVALID")) {
                    SpiderRelay.post(() -> {
                        e.tgGone = true; // not there any more
                        soon(e);
                    }, 0);
                }
            });
        });
    }

    private static void deleteInTelegram(final int account, final Entry e) {
        final int mid = e.mid;
        AndroidUtilities.runOnUIThread(() -> {
            TLRPC.TL_messages_deleteScheduledMessages req = new TLRPC.TL_messages_deleteScheduledMessages();
            req.peer = MessagesController.getInstance(account).getInputPeer(e.dialogId);
            req.id.add(mid);
            ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                if (error == null) {
                    MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
                } else if (error.text == null || !error.text.contains("MESSAGE_ID_INVALID")) {
                    return;
                }
                SpiderRelay.post(() -> {
                    synchronized (lock) {
                        e.tgGone = true;
                    }
                    save(e);
                    soon(e);
                }, 0);
            });
        });
    }

    // ---- what the person sees ---------------------------------------------------------------------

    /** The note before the time of a scheduled message, or null. */
    static String mark(MessageObject message) {
        if (message == null || !message.scheduled || message.messageOwner == null) {
            return null;
        }
        Entry e = shown(SpiderKeys.uidOf(message.currentAccount), message.getDialogId(), message.getId());
        if (e == null) {
            return null;
        }
        if (e.cancel == CANCEL_ALL) {
            return e.gone ? SpiderStrings.LATER_CANCELLING_TELEGRAM : SpiderStrings.LATER_CANCELLING;
        }
        if (e.cancel == CANCEL_SERVER || !e.made && !e.asked) {
            return null;
        }
        if (e.at - now(message.currentAccount) > AHEAD) {
            return SpiderStrings.LATER_FAR;
        }
        if (e.okV > 0) {
            boolean last = e.wire != null && e.wire.equals(e.okWire) && e.at == e.okAt;
            return !last ? SpiderStrings.LATER_OLD_THERE : e.oldKey ? SpiderStrings.LATER_OLD_KEY : SpiderStrings.LATER_ON_SERVER;
        }
        if (e.error != null) {
            return e.mid > 0 ? SpiderStrings.LATER_REFUSED : SpiderStrings.LATER_NOWHERE;
        }
        return SpiderStrings.LATER_WAITS;
    }
}
