/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The backup channel ("запасной канал"): encrypted messages also go through a small mailbox server
 * of our own in Russia (Yandex Cloud), so a chat keeps working when Telegram itself is blocked.
 *
 * Sending. While Telegram is connected, an encrypted text message goes to Telegram as usual and a
 * copy goes to the mailbox, for the members who cannot reach Telegram right now. While Telegram is
 * not connected, the message goes ONLY to the mailbox ({@link #sendInstead}) and never to Telegram:
 * it keeps its local id and is marked sent once the mailbox has it. A message that was already in
 * Telegram's queue when the connection dropped is taken out of it the same way ({@link #reroute}),
 * so nothing arrives hours later with a late time. Replies to such messages go the same way, since
 * Telegram has no id to point at.
 *
 * Receiving. The mailboxes are polled while the app is open (often while an encrypted chat is open),
 * and for a few seconds after a push: whoever posts a mailbox-only message has the other phones woken
 * (see relay-yc/). A phone that has fetched such a message says so, which is the sender's second tick.
 * A message from the mailbox becomes a local message in its chat and topic, placed by its time.
 * One that also went to Telegram is replaced by its Telegram copy when that arrives; one that went
 * only through the mailbox stays as it is.
 */
public final class SpiderRelay {

    static final String URL = "https://functions.yandexcloud.net/d4e91natrhc78fg4tu0p";

    /** Polling: an encrypted chat is open and Telegram is down, or people are writing right now. */
    private static final long OPEN_FAST_MS = 3_000;
    /** Polling: an encrypted chat is open, Telegram works. */
    private static final long OPEN_MS = 6_000;
    /** Polling: the app is open on some other screen. */
    private static final long IDLE_MS = 30_000;
    /** Seconds after mailbox traffic in which the chat counts as a running conversation. */
    private static final long ACTIVE_SECONDS = 90;
    /** No two polls closer than this, however often something wakes the poller. */
    private static final long MIN_GAP_MS = 1_500;
    private static final long RETRY_MS = 10_000;
    /** A message Telegram has held this long while it is not connected goes through the mailbox only. */
    private static final long REROUTE_AFTER = 8;
    /** A mailbox copy of a message that also went to Telegram waits this long for the Telegram copy. */
    private static final long TELEGRAM_GRACE = 8;
    /** Such copies older than this are not shown while Telegram works (Telegram has them). */
    private static final long FRESH = 10 * 60;
    /** The previous key's mailbox is read on every n-th poll only. */
    private static final int OLD_BOX_EVERY = 5;
    private static final int KEYS_PER_CHAT = 2;
    private static final int MAX_BOXES = 8;
    private static final int MAX_SEEN = 4000;
    private static final int MAX_HANDLED = 4000;
    private static final int MAX_LOCALS = 5000;
    private static final int MAX_REDIRECTS = 2000;
    private static final int MAX_SEALED = 100;
    private static final int MAX_OUTBOX = 300;
    private static final int MAX_WAITING = 200;
    private static final long WAITING_TTL = 14L * 24 * 3600;
    private static final long SEALED_TTL = 3L * 24 * 3600;
    private static final long TAKEN_TTL = 3L * 24 * 3600;
    private static final long OUTBOX_TTL = 2L * 24 * 3600;
    private static final String FILE = "spidergram_relay.json";
    private static final int STATE_VERSION = 2;
    /** A phone woken by a push looks into its mailboxes this long. */
    private static final long WAKE_POLL_MS = 12_000;
    /** Telegram gets this long to connect after a start before it counts as unreachable for reading. */
    private static final long SETTLE_MS = 7_000;
    private static final long REGISTER_EVERY = 3L * 24 * 3600;
    private static final long REGISTER_RETRY_MS = 60_000;
    private static final int MAX_REGISTER = 32;
    private static final java.util.regex.Pattern PUSH_TOKEN = java.util.regex.Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_:\\-]{19,511}$");

    private static final DispatchQueue queue = new DispatchQueue("spiderRelay");
    private static final Object lock = new Object();
    private static boolean loaded;
    private static boolean saveQueued;
    private static boolean observing;
    private static volatile long lastActivity;
    private static long lastPollMs;
    /** When the mailbox server last answered (unix time), and what went wrong since (null = nothing). */
    private static volatile long lastAnswer;
    /** When the app came to the screen or was woken by a push (ms), and until when a woken app polls. */
    private static volatile long lastStart;
    private static volatile long wakeUntil;
    /** What this phone's push address was last registered for, and when. */
    private static String registered = "";
    private static long registeredAt;
    private static long registerTriedMs;
    private static volatile String lastError;
    private static int pollCount;

    /** Mailbox cursors: box (hex) -> last item read. */
    private static final HashMap<String, Long> cursors = new HashMap<>();
    /** Posts waiting for the server. */
    private static final ArrayList<Pending> outbox = new ArrayList<>();
    /** Our messages that went to Telegram (and the mailbox), by random_id, until Telegram has them. */
    private static final ConcurrentHashMap<Long, Sealed> sealed = new ConcurrentHashMap<>();
    /** Our messages that go only through the mailbox, by random_id, until they are marked sent. */
    private static final ConcurrentHashMap<Long, Taken> taken = new ConcurrentHashMap<>();
    /** Wire id -> Telegram message id of encrypted messages seen from Telegram (newest last). */
    private static final LinkedHashMap<String, Integer> seen = lru(MAX_SEEN);
    /** Wire ids of mailbox items already acted on. */
    private static final LinkedHashMap<String, Boolean> handled = lru(MAX_HANDLED);
    /** Messages this device knows only through the mailbox (shown copies and our own), by wire id. */
    private static final LinkedHashMap<String, Local> locals = new LinkedHashMap<String, Local>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Local> eldest) {
            if (size() > MAX_LOCALS) {
                Local l = eldest.getValue();
                localWire.remove(l.dialogId + ":" + l.msgId);
                return true;
            }
            return false;
        }
    };
    /** "dialogId:msgId" -> wire id, the reverse of {@link #locals}. */
    private static final HashMap<String, String> localWire = new HashMap<>();
    /** "dialogId:localId" -> Telegram id: a shown copy that was replaced by its Telegram copy. */
    private static final LinkedHashMap<String, Integer> redirects = lru(MAX_REDIRECTS);
    /** Mailbox items that cannot be read yet: their key or their sender's keys have not arrived. */
    private static final ArrayList<Deferred> waiting = new ArrayList<>();
    /** Mailbox copies waiting a moment for their Telegram copy. */
    private static final ArrayList<Deferred> deferred = new ArrayList<>();
    /** Late Telegram copies removed in this session, "account:dialogId:msgId" -> time (not saved). */
    private static final HashMap<String, Long> hidden = new HashMap<>();

    private static final Runnable tick = SpiderRelay::tick;
    private static final Runnable flush = () -> {
        try {
            flushOutbox();
        } catch (Throwable e) {
            FileLog.e(e); // never take the app down from this thread
        }
    };

    private SpiderRelay() {
    }

    private static final class Pending {
        final String k;
        final String d;
        final long randomId;
        final long added;
        /** This device's name in the box if the other phones should be woken for it, else null. */
        final String wakeFrom;

        Pending(String k, String d, long randomId, long added, String wakeFrom) {
            this.k = k;
            this.d = d;
            this.randomId = randomId;
            this.added = added;
            this.wakeFrom = wakeFrom;
        }
    }

    /** One of our messages on its way to Telegram, with a copy in the mailbox. */
    private static final class Sealed {
        final int account;
        final long dialogId;
        final int keyId;
        final String wire;
        final long time;
        final long topicId;
        final int replyTo;
        volatile boolean delivered;
        /** Telegram never got it: it went through the mailbox only (see {@link #reroute}). */
        volatile boolean rerouted;

        Sealed(int account, long dialogId, int keyId, String wire, long time, long topicId, int replyTo) {
            this.account = account;
            this.dialogId = dialogId;
            this.keyId = keyId;
            this.wire = wire;
            this.time = time;
            this.topicId = topicId;
            this.replyTo = replyTo;
        }
    }

    /** One of our messages that goes through the mailbox only. */
    private static final class Taken {
        final int account;
        final long dialogId;
        final int msgId;
        final int keyId;
        final String wire;
        /** The message's own time (shown the same on every phone). */
        final long time;
        final long topicId;
        final int replyTo;
        /** Hex wire id of the message it answers, if that one has no Telegram id. */
        final String replyWire;
        /** Its attachment in the channel's storage (hex id) and the attachment's encrypted size. */
        volatile String object;
        volatile long objectSize;
        volatile boolean posted;
        volatile boolean delivered;

        Taken(int account, long dialogId, int msgId, int keyId, String wire, long time, long topicId, int replyTo, String replyWire) {
            this.account = account;
            this.dialogId = dialogId;
            this.msgId = msgId;
            this.keyId = keyId;
            this.wire = wire;
            this.time = time;
            this.topicId = topicId;
            this.replyTo = replyTo;
            this.replyWire = replyWire;
        }

        Taken withMessageId(int id) {
            Taken t = new Taken(account, dialogId, id, keyId, wire, time, topicId, replyTo, replyWire);
            t.object = object;
            t.objectSize = objectSize;
            t.posted = posted;
            t.delivered = delivered;
            return t;
        }
    }

    /** A message known on this device only through the mailbox. */
    private static final class Local {
        final int account;
        final long dialogId;
        final int msgId;
        /** It never goes to Telegram: there will be no Telegram copy to replace it. */
        final boolean relayOnly;
        final long topicId;

        Local(int account, long dialogId, int msgId, boolean relayOnly, long topicId) {
            this.account = account;
            this.dialogId = dialogId;
            this.msgId = msgId;
            this.relayOnly = relayOnly;
            this.topicId = topicId;
        }
    }

    private static final class Deferred {
        final long dialogId;
        final byte[] relayKey;
        final byte[] raw;
        final long due;

        Deferred(long dialogId, byte[] relayKey, byte[] raw, long due) {
            this.dialogId = dialogId;
            this.relayKey = relayKey;
            this.raw = raw;
            this.due = due;
        }
    }

    private static <K, V> LinkedHashMap<K, V> lru(final int max) {
        return new LinkedHashMap<K, V>(64, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > max;
            }
        };
    }

    // ---- lifecycle --------------------------------------------------------------------------------

    /** LaunchActivity.onResume: the app is on screen again. */
    public static void onAppResumed() {
        try {
            if (!observing) {
                observing = true;
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    NotificationCenter.getInstance(a).addObserver((id, account, args) -> wake(), NotificationCenter.didUpdateConnectionState);
                }
            }
            lastStart = System.currentTimeMillis();
            wake();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** SpiderPush: a push woke the phone (the app may be closed). What waits in the mailboxes is fetched now. */
    static void onPush() {
        long now = System.currentTimeMillis();
        if (ApplicationLoader.mainInterfacePaused && now > wakeUntil) {
            lastStart = now;
        }
        wakeUntil = now + WAKE_POLL_MS;
        wake();
    }

    /** Poll now (an encrypted chat opened, the connection changed, the app came back). */
    public static void wake() {
        queue.cancelRunnable(tick);
        queue.postRunnable(tick);
    }

    private static void schedule(long delayMs) {
        queue.cancelRunnable(tick);
        queue.postRunnable(tick, delayMs);
    }

    private static void tick() {
        try {
            tickInternal();
        } catch (Throwable e) {
            FileLog.e(e);
            schedule(IDLE_MS);
        }
    }

    private static void tickInternal() {
        ensureLoaded();
        flushOutbox();
        boolean down = telegramDown();
        if (down) {
            reroute();
        }
        processDeferred(telegramGone());
        boolean background = ApplicationLoader.mainInterfacePaused;
        if (background && System.currentTimeMillis() > wakeUntil) {
            flushAcks();
            return; // onAppResumed or the next push starts again
        }
        List<Long> dialogs = SpiderKeys.dialogsWithKeys();
        if (dialogs.isEmpty()) {
            return;
        }
        long open = SpidergramUi.openDialogId();
        boolean chatOpen = open != 0 && SpiderKeys.hasKeys(open);
        boolean active = SpiderKeys.now() - lastActivity < ACTIVE_SECONDS;
        long next = background ? OPEN_FAST_MS : chatOpen ? (down || active ? OPEN_FAST_MS : OPEN_MS) : IDLE_MS;
        if (!deferred.isEmpty()) {
            next = Math.min(next, 2_000);
        }
        long sinceLast = System.currentTimeMillis() - lastPollMs;
        if (sinceLast < MIN_GAP_MS) {
            schedule(MIN_GAP_MS - sinceLast);
            return;
        }
        boolean more = false;
        try {
            lastPollMs = System.currentTimeMillis();
            more = poll(dialogs, pollCount++ % OLD_BOX_EVERY == 0);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        processWaiting();
        flushAcks();
        schedule(more ? 200 : next);
        register(dialogs);
    }

    /** One line for the lock's info window: does this phone reach the backup channel? */
    static String stateLine() {
        long at = lastAnswer;
        String error = lastError;
        if (error != null) {
            return String.format(SpiderStrings.RELAY_STATE_ERROR, error, at == 0 ? SpiderStrings.RELAY_STATE_NEVER : ago(at));
        }
        return at == 0 ? SpiderStrings.RELAY_STATE_UNKNOWN : String.format(SpiderStrings.RELAY_STATE_OK, ago(at));
    }

    private static String ago(long time) {
        long s = Math.max(0, SpiderKeys.now() - time);
        return s < 60 ? s + " с назад" : s < 3600 ? s / 60 + " мин назад" : s / 3600 + " ч назад";
    }

    /** True if no account can reach Telegram right now. */
    private static boolean telegramDown() {
        boolean any = false;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) {
                continue;
            }
            if (!telegramDown(a)) {
                return false;
            }
            any = true;
        }
        return any;
    }

    private static boolean telegramDown(int account) {
        int state = ConnectionsManager.getInstance(account).getConnectionState();
        return state != ConnectionsManager.ConnectionStateConnected && state != ConnectionsManager.ConnectionStateUpdating;
    }

    /**
     * For what comes in: Telegram is not just connecting after a start, it cannot be reached. Until
     * then its copy of a message is given time, so messages do not appear twice and jump.
     */
    private static boolean telegramGone() {
        return telegramDown() && System.currentTimeMillis() - lastStart > SETTLE_MS;
    }

    private static void noteActivity() {
        lastActivity = SpiderKeys.now();
    }

    // ---- sending ----------------------------------------------------------------------------------

    /**
     * The ciphertext sealed earlier for this message, if it is still under the current key: a
     * message Telegram sends again (after a restart, a retry) keeps the wire text the mailbox has.
     */
    static String reuse(long randomId, SpiderKeys.Key key) {
        if (randomId == 0 || key == null) {
            return null;
        }
        try {
            ensureLoaded();
            Taken t = taken.get(randomId);
            if (t != null) {
                return t.wire;
            }
            Sealed s = sealed.get(randomId);
            return s != null && s.keyId == key.keyId ? s.wire : null;
        } catch (Throwable e) {
            FileLog.e(e); // the backup channel must never stop a message from going to Telegram
            return null;
        }
    }

    /**
     * SendMessagesHelper, right before a message is handed to Telegram: true if the mailbox takes
     * it instead (Telegram is not connected, it answers a message Telegram has no id for, or its
     * file went to the channel's storage). The message then stays in "sending" until the mailbox
     * has it, and never reaches Telegram.
     */
    public static boolean sendInstead(int account, TLObject req, MessageObject msgObj, boolean scheduled) {
        try {
            if (scheduled || msgObj == null || msgObj.messageOwner == null) {
                return false;
            }
            TLRPC.Message m = msgObj.messageOwner;
            if (req instanceof TLRPC.TL_messages_sendMessage) {
                TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) req;
                if (m.id >= 0 || r.random_id == 0 || r.schedule_date != 0 || r.quick_reply_shortcut != null) {
                    return false;
                }
                ensureLoaded();
                Taken t = taken.get(r.random_id);
                if (t == null) {
                    int replyTo = Spidergram.replyToId(r.reply_to);
                    noteReply(account, r.random_id, m, msgObj.replyMessageObject, replyTo);
                    if (!telegramDown(account)) {
                        return false; // Telegram is here: it sends, with a copy to the mailbox (see onSealed)
                    }
                    t = newTaken(account, m, replyTo, Spidergram.draftForRelay(account, r));
                    if (t == null) {
                        return false; // not encrypted here, or not something the mailbox can carry
                    }
                    taken.put(r.random_id, t);
                }
                return take(account, r.random_id, t, m);
            }
            if (req instanceof TLRPC.TL_messages_sendMedia) {
                TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) req;
                if (m.id >= 0 || r.random_id == 0 || r.schedule_date != 0 || r.quick_reply_shortcut != null || r.media instanceof TLRPC.TL_inputMediaDice) {
                    return false;
                }
                ensureLoaded();
                Taken t = taken.get(r.random_id);
                if (t == null) {
                    int replyTo = Spidergram.replyToId(r.reply_to);
                    noteReply(account, r.random_id, m, msgObj.replyMessageObject, replyTo);
                    Spidergram.RelayDraft draft = Spidergram.draftMediaForRelay(account, r.peer, r.reply_to, r.send_as, r.media, r.message, r.entities, r.random_id);
                    if (draft == null || !draft.mustRelay && !telegramDown(account)) {
                        return false;
                    }
                    t = newTaken(account, m, replyTo, draft);
                    if (t == null) {
                        return false;
                    }
                    taken.put(r.random_id, t);
                }
                return take(account, r.random_id, t, m);
            }
            return false;
        } catch (Throwable e) {
            FileLog.e(e);
            return false; // whatever went wrong here, Telegram still gets the message
        }
    }

    /**
     * SendMessagesHelper: an album about to be handed to Telegram. True if the mailbox takes all of
     * it (its files went to the channel's storage, or Telegram is not connected and it can).
     */
    public static boolean sendInsteadMulti(int account, TLObject req, ArrayList<MessageObject> msgObjs, boolean scheduled) {
        try {
            if (scheduled || !(req instanceof TLRPC.TL_messages_sendMultiMedia) || msgObjs == null) {
                return false;
            }
            TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) req;
            if (r.schedule_date != 0 || r.quick_reply_shortcut != null || r.multi_media.size() != msgObjs.size() || r.multi_media.isEmpty()) {
                return false;
            }
            ensureLoaded();
            int replyTo = Spidergram.replyToId(r.reply_to);
            ArrayList<Taken> items = new ArrayList<>();
            boolean must = false;
            boolean missing = false;
            for (int i = 0; i < r.multi_media.size(); i++) {
                TLRPC.TL_inputSingleMedia single = r.multi_media.get(i);
                TLRPC.Message m = msgObjs.get(i).messageOwner;
                if (m == null || m.id >= 0 || single.random_id == 0) {
                    return false;
                }
                Taken t = taken.get(single.random_id);
                if (t == null) {
                    noteReply(account, single.random_id, m, msgObjs.get(i).replyMessageObject, replyTo);
                    Spidergram.RelayDraft draft = Spidergram.draftMediaForRelay(account, r.peer, r.reply_to, r.send_as, single.media, single.message, single.entities, single.random_id);
                    t = draft == null ? null : newTaken(account, m, replyTo, draft);
                    if (t == null) {
                        missing = true;
                        continue;
                    }
                    must |= draft.mustRelay;
                } else {
                    must = true;
                }
                items.add(t);
            }
            if (missing) {
                if (!must) {
                    return false; // Telegram sends it
                }
                // Some files went to the channel's storage and some cannot go there: none can go anywhere.
                for (MessageObject o : msgObjs) {
                    final int mid = o.getId();
                    AndroidUtilities.runOnUIThread(() -> SendMessagesHelper.getInstance(account).spiderSendFailed(mid));
                }
                return true;
            }
            if (!must && !telegramDown(account)) {
                return false;
            }
            for (int i = 0; i < items.size(); i++) {
                long randomId = r.multi_media.get(i).random_id;
                if (!taken.containsKey(randomId)) {
                    taken.put(randomId, items.get(i));
                }
                take(account, randomId, items.get(i), msgObjs.get(i).messageOwner);
            }
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /** True if message ids are the same for everyone in this chat (supergroups), so they can travel. */
    private static boolean sharedIds(int account, long dialogId) {
        return dialogId < 0 && ChatObject.isChannel(MessagesController.getInstance(account).getChat(-dialogId));
    }

    /**
     * A message of ours is about to be sent: if what it answers has no id that works on the other
     * phones, it is named inside the ciphertext (see Spidergram.Ref).
     */
    private static void noteReply(int account, long randomId, TLRPC.Message m, MessageObject target, int replyTo) {
        long dialogId = MessageObject.getDialogId(m);
        Spidergram.Ref ref = null;
        if (replyTo < 0) {
            ref = refOfLocal(dialogId, replyTo);
        } else if (replyTo > 0 && !sharedIds(account, dialogId)) {
            TLRPC.Message t = target != null ? target.messageOwner : m.replyMessage;
            if (t != null && t.id == replyTo) {
                ref = Spidergram.Ref.time(authorOf(account, dialogId, t), t.date);
            }
        }
        Spidergram.noteReply(randomId, ref);
    }

    private static long authorOf(int account, long dialogId, TLRPC.Message m) {
        if (dialogId > 0) {
            return m.out ? UserConfig.getInstance(account).getClientUserId() : dialogId;
        }
        return m.from_id == null ? 0 : m.from_id.user_id;
    }

    /** Names a message this device knows only through the mailbox, or null. */
    static Spidergram.Ref refOfLocal(long dialogId, int msgId) {
        String wire = wireOfLocal(dialogId, msgId);
        return wire == null ? null : Spidergram.Ref.wire(fromHex(wire));
    }

    private static Taken newTaken(int account, TLRPC.Message m, int replyTo, Spidergram.RelayDraft draft) {
        if (draft == null) {
            return null;
        }
        SpiderAuto.Self self = SpiderAuto.self(draft.dialogId);
        if (self == null || self.account != account) {
            return null;
        }
        String replyWire = null;
        if (replyTo < 0) {
            replyWire = wireOfLocal(draft.dialogId, replyTo);
            replyTo = 0;
        } else if (replyTo > 0 && !sharedIds(account, draft.dialogId)) {
            replyTo = 0; // means another message on the other phone; the ciphertext names the right one
        }
        long date = m.date > 0 ? m.date : SpiderKeys.now();
        Taken t = new Taken(account, draft.dialogId, m.id, draft.key.keyId, draft.wire, date, draft.topicId, replyTo, replyWire);
        t.object = draft.object;
        t.objectSize = draft.objectSize;
        return t;
    }

    /** The mailbox takes this message: post it (once) and mark it sent when the server has it. */
    private static boolean take(int account, long randomId, Taken t, TLRPC.Message m) {
        if (t.msgId != m.id) {
            t = t.withMessageId(m.id);
            taken.put(randomId, t);
        }
        SpiderMarks.mark(t.dialogId, t.msgId);
        remember(t.wire, new Local(account, t.dialogId, t.msgId, true, t.topicId));
        noteActivity();
        if (t.delivered) {
            final Taken done = t;
            AndroidUtilities.runOnUIThread(() -> finishTaken(done));
        } else if (!t.posted) {
            SpiderKeys.Key key = SpiderKeys.byId(t.keyId);
            if (key == null) {
                final Taken failed = t;
                AndroidUtilities.runOnUIThread(() -> SendMessagesHelper.getInstance(failed.account).spiderSendFailed(failed.msgId));
            } else {
                t.posted = true;
                post(t.dialogId, Collections.singletonList(key), SpiderRelayCodec.TYPE_MESSAGE, SpiderRelayCodec.FLAG_RELAY_ONLY,
                        t.topicId, t.replyTo, t.replyWire == null ? null : fromHex(t.replyWire), t.wire, randomId, t.time,
                        t.object == null ? null : fromHex(t.object), t.objectSize);
            }
        }
        scheduleSave();
        return true;
    }

    /**
     * Spidergram.localAnswer: messages.uploadMedia for a file that went to the channel's storage.
     * The answer is a document of our own, so the album goes on to sendMultiMedia (taken above).
     */
    static TLRPC.MessageMedia localUploadMedia(TLRPC.TL_messages_uploadMedia req) {
        if (req.media == null || req.media.file == null) {
            return null;
        }
        SpiderMedia.Sent sent = SpiderMedia.sentForFile(req.media.file);
        if (sent == null || sent.relayObject == null) {
            return null;
        }
        sent.fillFrom(req.media); // what kind of file it is (Telegram's path learns it at wire time)
        byte[] objectId = fromHex(sent.relayObject);
        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = java.nio.ByteBuffer.wrap(objectId).getLong() & Long.MAX_VALUE | 1L << 62;
        doc.access_hash = SpiderMedia.RELAY_HASH;
        doc.file_reference = objectId;
        doc.date = (int) SpiderKeys.now();
        doc.mime_type = SpiderMedia.CONTAINER_MIME;
        doc.size = sent.cipherSize;
        doc.dc_id = 2;
        TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
        name.file_name = SpiderMedia.CONTAINER_NAME;
        doc.attributes.add(name);
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = doc;
        media.flags |= 1;
        return media;
    }

    /** Spidergram.wireSendMessage: an encrypted text message is being handed to Telegram. */
    static void onSealed(int account, long dialogId, SpiderKeys.Key key, long randomId, long topicId, int replyTo, String wire) {
        if (randomId == 0 || key == null || wire == null) {
            return;
        }
        try {
            ensureLoaded();
            Sealed previous = sealed.get(randomId);
            if (previous != null && previous.wire.equals(wire)) {
                return; // the same message serialized again: posted already
            }
            if (!sharedIds(account, dialogId)) {
                replyTo = 0; // means another message on the other phone; the ciphertext names the right one
            }
            sealed.put(randomId, new Sealed(account, dialogId, key.keyId, wire, SpiderKeys.now(), topicId, replyTo));
            noteActivity();
            scheduleSave();
            post(dialogId, Collections.singletonList(key), SpiderRelayCodec.TYPE_MESSAGE, 0, topicId, replyTo, null, wire, randomId, SpiderKeys.now());
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Spidergram.wireSendMessage: a key-exchange message is being handed to Telegram. */
    static void onControlSent(long dialogId, String wire) {
        try {
            List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
            if (keys.isEmpty() || wire == null) {
                return; // nothing to address it with: the first key always comes through Telegram
            }
            // Into the mailboxes of the newest keys: a device that lacks the newest one reads an older one.
            post(dialogId, keys.subList(0, Math.min(KEYS_PER_CHAT, keys.size())), SpiderRelayCodec.TYPE_CONTROL, 0, 0, 0, null, wire, 0, SpiderKeys.now());
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void post(long dialogId, List<SpiderKeys.Key> keys, byte type, int flags, long topicId, int replyTo, byte[] replyWire, String wire, long randomId, long date) {
        post(dialogId, keys, type, flags, topicId, replyTo, replyWire, wire, randomId, date, null, 0);
    }

    private static void post(long dialogId, List<SpiderKeys.Key> keys, byte type, int flags, long topicId, int replyTo, byte[] replyWire, String wire, long randomId, long date,
                             byte[] objectId, long objectSize) {
        post(dialogId, keys, type, flags, topicId, replyTo, replyWire, SpiderCodec.unwrapBytes(wire), randomId, date, objectId, objectSize);
    }

    private static void post(long dialogId, List<SpiderKeys.Key> keys, byte type, int flags, long topicId, int replyTo, byte[] replyWire, byte[] envelope, long randomId, long date,
                             byte[] objectId, long objectSize) {
        SpiderAuto.Self self = SpiderAuto.self(dialogId);
        if (self == null || envelope == null || envelope.length > SpiderRelayCodec.MAX_ENVELOPE) {
            return;
        }
        SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
        item.type = type;
        item.flags = flags;
        item.userId = self.uid;
        item.deviceId = self.identity.bundle.deviceId;
        item.date = date;
        item.topicId = topicId;
        item.replyTo = replyTo;
        item.replyWire = replyWire;
        item.objectId = objectId;
        item.objectSize = objectSize;
        item.envelope = envelope;
        final ArrayList<Pending> posts = new ArrayList<>();
        for (SpiderKeys.Key key : keys) {
            byte[] relayKey = SpiderRelayCodec.relayKey(key.secret);
            byte[] raw = SpiderRelayCodec.seal(item, relayKey, self.identity.ed25519Private);
            boolean wakes = type == SpiderRelayCodec.TYPE_MESSAGE && item.relayOnly(); // Telegram has no push for it
            posts.add(new Pending(b64(relayKey), b64(raw), randomId, SpiderKeys.now(), wakes ? SpiderRelayCodec.deviceName(item.deviceId, relayKey) : null));
        }
        queue.postRunnable(() -> {
            ensureLoaded();
            synchronized (lock) {
                outbox.addAll(posts);
                while (outbox.size() > MAX_OUTBOX) {
                    dropPending(outbox.remove(0));
                }
            }
            scheduleSave();
            flush.run();
        });
    }

    private static void flushOutbox() {
        ArrayList<Pending> todo;
        ArrayList<Pending> expired = new ArrayList<>();
        synchronized (lock) {
            long cutoff = SpiderKeys.now() - OUTBOX_TTL;
            for (Iterator<Pending> it = outbox.iterator(); it.hasNext(); ) {
                Pending p = it.next();
                if (p.added < cutoff) {
                    it.remove();
                    expired.add(p);
                }
            }
            todo = new ArrayList<>(outbox);
        }
        for (Pending p : expired) {
            dropPending(p);
        }
        if (todo.isEmpty()) {
            return;
        }
        LinkedHashMap<String, String> wakes = new LinkedHashMap<>();
        for (Pending p : todo) {
            JSONObject answer;
            try {
                JSONObject req = new JSONObject();
                req.put("op", "send");
                req.put("k", p.k);
                req.put("d", p.d);
                answer = call(req);
            } catch (Throwable e) {
                answer = null;
            }
            if (answer == null || !answer.has("seq")) {
                // No network or server busy: everything left waits for the next try.
                queue.cancelRunnable(flush);
                queue.postRunnable(flush, RETRY_MS);
                break;
            }
            synchronized (lock) {
                outbox.remove(p);
            }
            if (p.randomId != 0) {
                Sealed s = sealed.get(p.randomId);
                if (s != null) {
                    s.delivered = true;
                }
                final Taken t = taken.get(p.randomId);
                if (t != null && !t.delivered) {
                    t.delivered = true;
                    AndroidUtilities.runOnUIThread(() -> finishTaken(t));
                }
            }
            if (p.wakeFrom != null) {
                wakes.put(p.k, p.wakeFrom);
            }
            scheduleSave();
        }
        for (Map.Entry<String, String> w : wakes.entrySet()) {
            try {
                call(new JSONObject().put("op", "wake").put("k", w.getKey()).put("dev", w.getValue()));
            } catch (Throwable e) {
                FileLog.e(e); // they find the message when they open the app
            }
        }
    }

    /** Tells the mailbox server where this phone can be woken, for every box it reads. */
    private static void register(List<Long> dialogs) {
        try {
            String token = org.telegram.messenger.SharedConfig.pushString;
            if (org.telegram.messenger.SharedConfig.pushType != org.telegram.messenger.PushListenerController.PUSH_TYPE_FIREBASE
                    || token == null || !PUSH_TOKEN.matcher(token).matches()) {
                return;
            }
            ArrayList<String> boxes = new ArrayList<>();
            ArrayList<String> devs = new ArrayList<>();
            StringBuilder all = new StringBuilder(token);
            for (long dialogId : dialogs) {
                SpiderAuto.Self self = SpiderAuto.self(dialogId);
                if (self == null) {
                    continue;
                }
                List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
                for (int i = 0; i < keys.size() && i < KEYS_PER_CHAT; i++) {
                    byte[] relayKey = SpiderRelayCodec.relayKey(keys.get(i).secret);
                    boxes.add(b64(relayKey));
                    devs.add(SpiderRelayCodec.deviceName(self.identity.bundle.deviceId, relayKey));
                    all.append(' ').append(devs.get(devs.size() - 1));
                }
            }
            String state = SpiderControl.toHex(SpiderControl.sha256(all.toString().getBytes(StandardCharsets.UTF_8)));
            long now = SpiderKeys.now();
            long nowMs = System.currentTimeMillis();
            if (boxes.isEmpty() || state.equals(registered) && now - registeredAt < REGISTER_EVERY || nowMs - registerTriedMs < REGISTER_RETRY_MS) {
                return;
            }
            registerTriedMs = nowMs;
            for (int from = 0; from < boxes.size(); from += MAX_REGISTER) {
                int to = Math.min(boxes.size(), from + MAX_REGISTER);
                JSONObject answer = call(new JSONObject().put("op", "reg").put("token", token)
                        .put("boxes", new JSONArray(boxes.subList(from, to))).put("devs", new JSONArray(devs.subList(from, to))));
                if (answer == null || !answer.optBoolean("ok")) {
                    return;
                }
            }
            registered = state;
            registeredAt = now;
            scheduleSave();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** A post the server never took: a message that had no other way out fails visibly. */
    private static void dropPending(Pending p) {
        if (p.randomId == 0) {
            return;
        }
        final Taken t = taken.get(p.randomId);
        if (t == null || t.delivered) {
            return;
        }
        t.posted = false; // a retry from the chat posts it again
        AndroidUtilities.runOnUIThread(() -> {
            try {
                SendMessagesHelper.getInstance(t.account).spiderSendFailed(t.msgId);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    /** UI thread: the mailbox has one of our mailbox-only messages, so it is sent. */
    private static void finishTaken(Taken t) {
        try {
            // If Telegram is not sending it right now (e.g. after a restart, before its retry), the
            // retry comes back to sendInstead, which finds it delivered and finishes it then.
            SendMessagesHelper.getInstance(t.account).spiderSentElsewhere(t.msgId);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /**
     * Telegram is not connected: our messages it still holds although the mailbox delivered them
     * are taken out of its queue and count as sent, so they never arrive late through Telegram.
     */
    private static void reroute() {
        if (sealed.isEmpty()) {
            return;
        }
        long now = SpiderKeys.now();
        for (Map.Entry<Long, Sealed> e : sealed.entrySet()) {
            final Sealed s = e.getValue();
            final long randomId = e.getKey();
            if (!s.delivered || s.rerouted || now - s.time < REROUTE_AFTER || !telegramDown(s.account)) {
                continue;
            }
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    if (s.rerouted || !sealed.containsKey(randomId)) {
                        return;
                    }
                    int mid = SendMessagesHelper.getInstance(s.account).spiderReroute(randomId);
                    if (mid == 0) {
                        sealed.remove(randomId); // Telegram has sent it already, or it is not being sent
                        scheduleSave();
                        return;
                    }
                    s.rerouted = true;
                    SpiderMarks.mark(s.dialogId, mid);
                    remember(s.wire, new Local(s.account, s.dialogId, mid, true, s.topicId));
                    scheduleSave();
                    // Tell the mailbox it is the only copy (the same ciphertext: whoever has it skips it).
                    SpiderKeys.Key key = SpiderKeys.byId(s.keyId);
                    if (key != null) {
                        post(s.dialogId, Collections.singletonList(key), SpiderRelayCodec.TYPE_MESSAGE, SpiderRelayCodec.FLAG_RELAY_ONLY,
                                s.topicId, s.replyTo, null, s.wire, 0, s.time);
                    }
                } catch (Throwable ex) {
                    FileLog.e(ex);
                }
            });
        }
    }

    // ---- receiving --------------------------------------------------------------------------------

    /** Polls the mailboxes of these chats; true if the server has more right away. */
    private static boolean poll(List<Long> dialogs, boolean withOldKeys) throws Exception {
        ArrayList<Long> boxDialogs = new ArrayList<>();
        ArrayList<byte[]> boxKeys = new ArrayList<>();
        long now = SpiderKeys.now();
        for (long dialogId : dialogs) {
            if (SpiderAuto.self(dialogId) == null) {
                continue;
            }
            List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
            for (int i = 0; i < keys.size() && i < KEYS_PER_CHAT; i++) {
                // The previous key's box gets late writers only: read it now and then, or right after a change.
                if (i > 0 && !withOldKeys && now - keys.get(0).created > 24 * 3600) {
                    continue;
                }
                boxDialogs.add(dialogId);
                boxKeys.add(SpiderRelayCodec.relayKey(keys.get(i).secret));
            }
        }
        boolean more = false;
        for (int from = 0; from < boxKeys.size(); from += MAX_BOXES) {
            int to = Math.min(boxKeys.size(), from + MAX_BOXES);
            JSONArray boxes = new JSONArray();
            for (int i = from; i < to; i++) {
                JSONObject b = new JSONObject();
                b.put("k", b64(boxKeys.get(i)));
                b.put("after", cursor(boxKeys.get(i)));
                boxes.put(b);
            }
            JSONObject req = new JSONObject();
            req.put("op", "poll");
            req.put("boxes", boxes);
            JSONObject answer = call(req);
            if (answer == null) {
                return false;
            }
            more |= answer.optBoolean("more");
            JSONArray got = answer.optJSONArray("boxes");
            for (int i = from; got != null && i < to; i++) {
                JSONObject b = got.optJSONObject(i - from);
                if (b != null) {
                    onBox(boxDialogs.get(i), boxKeys.get(i), b);
                }
            }
        }
        return more;
    }

    private static void onBox(long dialogId, byte[] relayKey, JSONObject box) {
        long last = box.optLong("last");
        long cursor = cursor(relayKey);
        boolean firstRead = cursor == 0;
        if (cursor > last) {
            cursor = 0; // the box was reset on the server: read it again (known items are skipped)
        }
        JSONArray items = box.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) {
                continue;
            }
            long seq = it.optLong("s");
            try {
                byte[] raw = Base64.decode(it.optString("d"), Base64.NO_WRAP);
                if (!onItem(dialogId, relayKey, raw, firstRead)) {
                    // The box is read once, in order: what cannot be read yet is kept here.
                    synchronized (lock) {
                        waiting.add(new Deferred(dialogId, relayKey, raw, SpiderKeys.now() + WAITING_TTL));
                        while (waiting.size() > MAX_WAITING) {
                            waiting.remove(0);
                        }
                    }
                    scheduleSave();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            cursor = Math.max(cursor, seq);
        }
        setCursor(relayKey, cursor);
    }

    /** Tries again what could not be read when it came (the keys may be here now). */
    private static void processWaiting() {
        ArrayList<Deferred> todo;
        synchronized (lock) {
            if (waiting.isEmpty()) {
                return;
            }
            todo = new ArrayList<>(waiting);
        }
        long now = SpiderKeys.now();
        ArrayList<Deferred> done = new ArrayList<>();
        for (Deferred d : todo) {
            try {
                if (d.due <= now || onItemNow(d.dialogId, d.relayKey, d.raw, false)) {
                    done.add(d);
                }
            } catch (Throwable e) {
                FileLog.e(e);
                done.add(d);
            }
        }
        if (!done.isEmpty()) {
            synchronized (lock) {
                waiting.removeAll(done);
            }
            scheduleSave();
        }
    }

    private static void processDeferred(boolean gone) {
        ArrayList<Deferred> due = new ArrayList<>();
        synchronized (lock) {
            if (deferred.isEmpty()) {
                return;
            }
            long now = SpiderKeys.now();
            boolean connecting = !gone && telegramDown();
            for (Iterator<Deferred> it = deferred.iterator(); it.hasNext(); ) {
                Deferred d = it.next();
                // While Telegram is still connecting nobody knows yet whether its copy will come.
                if (gone || d.due <= now && !connecting) {
                    it.remove();
                    due.add(d);
                }
            }
        }
        if (!due.isEmpty()) {
            scheduleSave();
        }
        for (Deferred d : due) {
            try {
                if (!onItemNow(d.dialogId, d.relayKey, d.raw, false)) {
                    synchronized (lock) {
                        waiting.add(new Deferred(d.dialogId, d.relayKey, d.raw, SpiderKeys.now() + WAITING_TTL));
                    }
                    scheduleSave();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    /** False if the item cannot be read yet and has to be tried again later. */
    private static boolean onItem(long dialogId, byte[] relayKey, byte[] raw, boolean firstRead) {
        SpiderRelayCodec.Item item = SpiderRelayCodec.parse(raw);
        if (item == null || item.type != SpiderRelayCodec.TYPE_MESSAGE || item.relayOnly() || telegramGone()) {
            return onItemNow(dialogId, relayKey, raw, firstRead);
        }
        long now = SpiderKeys.now();
        boolean connecting = telegramDown();
        if (connecting || item.date > now - TELEGRAM_GRACE && !firstRead) {
            // Telegram works (or is connecting) and has this one too: give its copy a moment, so nothing flickers.
            synchronized (lock) {
                deferred.add(new Deferred(dialogId, relayKey, raw, Math.max(item.date + TELEGRAM_GRACE, connecting ? now + SETTLE_MS / 1000 + 1 : 0)));
            }
            scheduleSave();
            return true;
        }
        return onItemNow(dialogId, relayKey, raw, firstRead);
    }

    private static boolean onItemNow(long dialogId, byte[] relayKey, byte[] raw, boolean firstRead) {
        SpiderRelayCodec.Item item = SpiderRelayCodec.parse(raw);
        SpiderAuto.Self self = SpiderAuto.self(dialogId);
        if (item == null || self == null) {
            return true;
        }
        boolean mine = isMyUser(item.userId);
        if (mine && item.userId == self.uid && item.deviceId == self.identity.bundle.deviceId) {
            return true; // posted by this very device
        }
        SpiderControl.Bundle sender = SpiderAuto.pinned(item.userId, item.deviceId);
        if (sender == null) {
            return !item.relayOnly(); // a device not met in the key exchange yet
        }
        if (!SpiderRelayCodec.verify(raw, relayKey, sender.ed25519)) {
            return true;
        }
        if (item.type == SpiderRelayCodec.TYPE_DELETE) {
            onDeleteItem(self.account, dialogId, item);
            return true;
        }
        if (item.type == SpiderRelayCodec.TYPE_ACK) {
            if (!mine) {
                onAckItem(self.account, dialogId, item);
            }
            return true;
        }
        String wire = SpiderCodec.wrapBytes(item.envelope);
        String id = SpiderRelayCodec.wireId(wire);
        boolean relayOnly = item.relayOnly();
        synchronized (lock) {
            if (seen.containsKey(id) || handled.containsKey(id) || locals.containsKey(id)) {
                if (firstRead && relayOnly && !mine && locals.containsKey(id)) {
                    noteAck(wire, id); // fetched by a build that did not say so
                }
                return true;
            }
        }
        int kind = SpiderCodec.kind(wire);
        if (item.type == SpiderRelayCodec.TYPE_CONTROL) {
            markHandled(id);
            if (kind == SpiderCodec.CONTROL) {
                SpiderAuto.onRelayControl(dialogId, item.userId, wire, item.date);
            }
            return true;
        }
        if (kind != SpiderCodec.VERSION) {
            markHandled(id);
            return true;
        }
        long now = SpiderKeys.now();
        if (!relayOnly && !telegramGone() && (firstRead || item.date < now - FRESH)) {
            // Also went to Telegram, and Telegram is here: its copy is (or will be) in the history.
            // Not marked handled: a later copy of it that says "mailbox only" must still get through.
            return true;
        }
        Spidergram.Body body = Spidergram.openRelay(dialogId, item.userId, wire);
        SpiderMedia.Descriptor media = null;
        if (body == null) {
            media = Spidergram.openRelayMedia(dialogId, item.userId, wire);
            if (media == null) {
                return Spidergram.keyOfWire(wire) != null || !relayOnly; // no key yet: again after the key exchange
            }
            if (media.hasFile() && (item.objectId == null || item.objectSize != media.cipherSize)) {
                // The file is only on Telegram: its Telegram copy shows it.
                return true;
            }
        }
        markHandled(id);
        noteActivity();
        if (showLocal(self.account, dialogId, item, body, media, wire, id, mine, relayOnly) && relayOnly && !mine) {
            noteAck(wire, id);
        }
        return true;
    }

    // ---- the second tick --------------------------------------------------------------------------

    /** Wire ids of fetched messages to report, by the id of the key they were sealed with. */
    private static final HashMap<Integer, ArrayList<String>> acks = new HashMap<>();
    private static final int MAX_ACK = 200;

    private static void noteAck(String wire, String id) {
        SpiderKeys.Key key = Spidergram.keyOfWire(wire);
        if (key == null) {
            return;
        }
        synchronized (lock) {
            ArrayList<String> ids = acks.get(key.keyId);
            if (ids == null) {
                ids = new ArrayList<>();
                acks.put(key.keyId, ids);
            }
            ids.add(id);
        }
    }

    private static void flushAcks() {
        HashMap<Integer, ArrayList<String>> todo;
        synchronized (lock) {
            if (acks.isEmpty()) {
                return;
            }
            todo = new HashMap<>(acks);
            acks.clear();
        }
        for (Map.Entry<Integer, ArrayList<String>> e : todo.entrySet()) {
            // Under the key the sender used: that box the sender reads for sure.
            SpiderKeys.Key key = SpiderKeys.byId(e.getKey());
            if (key == null) {
                continue;
            }
            ArrayList<String> ids = e.getValue();
            for (int from = 0; from < ids.size(); from += MAX_ACK) {
                ByteArrayOutputStream wires = new ByteArrayOutputStream();
                for (String id : ids.subList(from, Math.min(ids.size(), from + MAX_ACK))) {
                    byte[] b = fromHex(id);
                    wires.write(b, 0, b.length);
                }
                post(key.dialogId, Collections.singletonList(key), SpiderRelayCodec.TYPE_ACK, SpiderRelayCodec.FLAG_RELAY_ONLY,
                        0, 0, null, wires.toByteArray(), 0, SpiderKeys.now(), null, 0);
            }
        }
    }

    /** Another person's phone has fetched messages: ours among them get the second tick. */
    private static void onAckItem(final int account, final long dialogId, SpiderRelayCodec.Item item) {
        int size = SpiderRelayCodec.WIRE_ID_BYTES;
        final ArrayList<Integer> ids = new ArrayList<>();
        synchronized (lock) {
            for (int at = 0; at + size <= item.envelope.length; at += size) {
                Local l = locals.get(SpiderControl.toHex(SpiderCodec.slice(item.envelope, at, size)));
                if (l != null && l.dialogId == dialogId && l.relayOnly && l.msgId < 0) {
                    ids.add(l.msgId);
                }
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                String where = " SET read_state = read_state | 1 WHERE uid = " + dialogId + " AND out = 1 AND mid IN (" + android.text.TextUtils.join(",", ids) + ")";
                storage.getDatabase().executeFast("UPDATE messages_v2" + where).stepThis().dispose();
                storage.getDatabase().executeFast("UPDATE messages_topics" + where).stepThis().dispose();
            } catch (Throwable e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    ArrayList<MessageObject> last = MessagesController.getInstance(account).dialogMessage.get(dialogId);
                    for (int i = 0; last != null && i < last.size(); i++) {
                        MessageObject o = last.get(i);
                        if (o != null && o.isOut() && ids.contains(o.getId())) {
                            o.setIsRead();
                        }
                    }
                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE);
                    SpidergramUi.showDelivered(dialogId, ids);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            });
        });
    }

    // ---- deleting ---------------------------------------------------------------------------------

    private static final int MAX_DELETE = 64;

    /**
     * MessagesController.deleteMessages: messages that only exist here are being deleted (the caller
     * removes them from this phone). If they are to go for everyone, the others are told.
     */
    public static void onDelete(int account, long dialogId, List<Integer> ids, boolean forAll) {
        try {
            if (!Spidergram.isSupportedDialog(dialogId) || ids == null) {
                return;
            }
            boolean everyone = forAll || sharedIds(account, dialogId); // a supergroup has no "only for me"
            java.io.ByteArrayOutputStream wires = new java.io.ByteArrayOutputStream();
            int n = 0;
            boolean changed = false;
            for (Integer mid : ids) {
                if (mid == null || mid >= 0) {
                    continue;
                }
                ensureLoaded();
                synchronized (lock) {
                    String wire = localWire.remove(dialogId + ":" + mid);
                    Local local = wire == null ? null : locals.remove(wire);
                    if (local == null) {
                        continue;
                    }
                    handled.put(wire, true); // never shown again
                    changed = true;
                    if (local.relayOnly && everyone && n < MAX_DELETE) {
                        byte[] id = fromHex(wire);
                        wires.write(id, 0, id.length);
                        n++;
                    }
                }
            }
            if (changed) {
                scheduleSave();
            }
            List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
            if (n == 0 || keys.isEmpty()) {
                return;
            }
            post(dialogId, keys.subList(0, Math.min(KEYS_PER_CHAT, keys.size())), SpiderRelayCodec.TYPE_DELETE, SpiderRelayCodec.FLAG_RELAY_ONLY,
                    0, 0, null, wires.toByteArray(), 0, SpiderKeys.now(), null, 0);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Someone deleted messages for everyone: their own ones, or in a private chat any. */
    private static void onDeleteItem(int account, long dialogId, SpiderRelayCodec.Item item) {
        int size = SpiderRelayCodec.WIRE_ID_BYTES;
        for (int at = 0; at + size <= item.envelope.length; at += size) {
            String id = SpiderControl.toHex(SpiderCodec.slice(item.envelope, at, size));
            final Local local;
            synchronized (lock) {
                Local l = locals.get(id);
                local = l != null && l.dialogId == dialogId && l.relayOnly ? l : null;
            }
            if (local == null) {
                continue; // deleted here already, or never came (the box is read in order)
            }
            if (dialogId < 0) {
                TLRPC.Message m = MessagesStorage.getInstance(account).getMessage(dialogId, local.msgId);
                if (m == null || m.from_id == null || m.from_id.user_id != item.userId) {
                    continue;
                }
            }
            synchronized (lock) {
                locals.remove(id);
                localWire.remove(dialogId + ":" + local.msgId);
                handled.put(id, true);
            }
            scheduleSave();
            AndroidUtilities.runOnUIThread(() -> removeLocal(local));
        }
    }

    /** The message a reply names by author and time, or 0 (not on the storage thread). */
    private static int findByTime(int account, long dialogId, Spidergram.Ref ref) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        final int[] found = {0};
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        storage.getStorageQueue().postRunnable(() -> {
            org.telegram.SQLite.SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT mid, data FROM messages_v2 WHERE uid = " + dialogId + " AND date = " + ref.date + " ORDER BY mid ASC");
                while (found[0] == 0 && cursor.next()) {
                    org.telegram.tgnet.NativeByteBuffer data = cursor.byteBufferValue(1);
                    if (data == null) {
                        continue;
                    }
                    TLRPC.Message m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                    data.reuse();
                    if (m != null && !(m instanceof TLRPC.TL_messageService) && authorOf(account, dialogId, m) == ref.sender) {
                        found[0] = cursor.intValue(0);
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
                done.countDown();
            }
        });
        try {
            done.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        return found[0];
    }

    private static void markHandled(String id) {
        synchronized (lock) {
            handled.put(id, true);
        }
        scheduleSave();
    }

    /** The chat or null; from the database if a push started the app and nothing is loaded yet (not on the storage thread). */
    private static TLRPC.Chat chatOf(int account, long dialogId) {
        if (dialogId >= 0) {
            return null;
        }
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.Chat chat = controller.getChat(-dialogId);
        if (chat == null) {
            chat = MessagesStorage.getInstance(account).getChatSync(-dialogId);
            if (chat != null) {
                controller.putChat(chat, true);
            }
        }
        return chat;
    }

    /** Adds a message from the mailbox to its chat as a local message, placed by its time. False if it cannot be shown. */
    private static boolean showLocal(final int account, final long dialogId, final SpiderRelayCodec.Item item, final Spidergram.Body body,
                                  final SpiderMedia.Descriptor attachment, final String wire, final String id, final boolean mine, final boolean relayOnly) {
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.Chat chat = chatOf(account, dialogId);
        if (controller.getUser(item.userId) == null) {
            TLRPC.User user = MessagesStorage.getInstance(account).getUserSync(item.userId);
            if (user != null) {
                controller.putUser(user, true);
            }
        }
        boolean forum = ChatObject.isForum(chat);
        long now = SpiderKeys.now();
        long topic = forum ? Math.max(1, item.topicId) : 0;

        // What it answers: a Telegram id, or a message known here only through the mailbox.
        int replyTo = item.replyTo;
        Spidergram.Ref ref = attachment != null ? attachment.ref : body.ref;
        if (ref != null && ref.wireId != null) {
            replyTo = localIdForWire(dialogId, SpiderControl.toHex(ref.wireId));
        } else if (ref != null) {
            replyTo = findByTime(account, dialogId, ref);
        } else if (item.replyWire != null) {
            replyTo = localIdForWire(dialogId, SpiderControl.toHex(item.replyWire));
        } else if (replyTo < 0 || !sharedIds(account, dialogId)) {
            replyTo = 0; // an id of another phone means nothing here
        }
        if (replyTo == topic) {
            replyTo = 0;
        }
        TLRPC.Message replyMessage = null;
        if (replyTo != 0) {
            try {
                replyMessage = MessagesStorage.getInstance(account).getMessage(dialogId, replyTo);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }

        TLRPC.TL_message m = new TLRPC.TL_message();
        UserConfig config = UserConfig.getInstance(account);
        m.id = config.getNewMessageId();
        config.saveConfig(false);
        m.dialog_id = dialogId;
        m.peer_id = controller.getPeer(dialogId);
        m.from_id = new TLRPC.TL_peerUser();
        m.from_id.user_id = item.userId;
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        m.date = (int) Math.max(now - SpiderKeys.KEEP_SECONDS, Math.min(item.date, now));
        if (attachment != null) {
            m.message = attachment.caption;
            m.entities = attachment.entities;
            if (attachment.hasFile()) {
                SpiderKeys.Key key = Spidergram.keyOfWire(wire);
                if (key == null) {
                    return false;
                }
                m.media = SpiderMedia.relayMedia(attachment, key, item.objectId, m.date);
            } else {
                m.media = SpiderMedia.inlineMedia(attachment);
            }
            if (m.media == null) {
                return false;
            }
        } else {
            m.message = body.text;
            m.entities = body.entities;
            m.media = new TLRPC.TL_messageMediaEmpty();
        }
        if (!m.entities.isEmpty()) {
            m.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        m.out = mine;
        m.unread = false;
        m.media_unread = false;
        m.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
        if (topic > 1 || replyTo != 0) {
            TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
            if (topic > 1) {
                header.forum_topic = true;
                if (replyTo != 0) {
                    header.reply_to_msg_id = replyTo;
                    header.reply_to_top_id = (int) topic;
                    header.flags |= 16 | 2;
                } else {
                    header.reply_to_msg_id = (int) topic;
                    header.flags |= 16;
                }
            } else {
                header.reply_to_msg_id = replyTo;
                header.flags |= 16;
            }
            m.reply_to = header;
            m.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            if (replyMessage != null && replyTo != 0) {
                m.replyMessage = replyMessage;
            }
        }

        SpiderMarks.mark(dialogId, m.id);
        remember(wire, new Local(account, dialogId, m.id, relayOnly, topic));
        scheduleSave();

        AndroidUtilities.runOnUIThread(() -> {
            synchronized (lock) {
                if (!locals.containsKey(id)) {
                    return; // the Telegram copy came in the meantime
                }
            }
            try {
                // Stored first: whatever goes wrong on the screen, the message is in the chat's history.
                ArrayList<TLRPC.Message> list = new ArrayList<>();
                list.add(m);
                MessagesStorage.getInstance(account).putMessages(list, false, true, false, 0, 0, 0);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            if (ApplicationLoader.mainInterfacePaused && controller.dialogs_dict.get(dialogId) == null) {
                return; // started by a push, no chats are loaded: they come from the database later
            }
            try {
                ArrayList<MessageObject> objects = new ArrayList<>();
                objects.add(new MessageObject(account, m, true, true));
                controller.updateInterfaceWithMessages(dialogId, objects, 0);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
        return true;
    }

    /**
     * Spidergram.onMessage: an encrypted message came from Telegram (network or local database).
     * A copy of it shown from the mailbox gives way to it; a late copy of something that went
     * through the mailbox only is removed again.
     */
    static void onTelegramCopy(String wire, long dialogId, int msgId) {
        if (wire == null) {
            return;
        }
        try {
            onTelegramCopyInternal(wire, dialogId, msgId);
        } catch (Throwable e) {
            FileLog.e(e); // called while a message is being read: never let it fail
        }
    }

    private static void onTelegramCopyInternal(String wire, long dialogId, int msgId) {
        ensureLoaded();
        String id = SpiderRelayCodec.wireId(wire);
        boolean changed;
        Local local;
        synchronized (lock) {
            Integer before = msgId > 0 ? seen.put(id, msgId) : null;
            changed = msgId > 0 && (before == null || before != msgId);
            local = locals.get(id);
        }
        if (!sealed.isEmpty()) {
            for (Iterator<Map.Entry<Long, Sealed>> it = sealed.entrySet().iterator(); it.hasNext(); ) {
                Sealed s = it.next().getValue();
                if (!s.wire.equals(wire)) {
                    continue;
                }
                if (!s.rerouted) {
                    it.remove(); // our message reached Telegram
                    changed = true;
                }
            }
        }
        if (local != null && msgId > 0 && local.dialogId == dialogId) {
            if (local.relayOnly) {
                // Went through the mailbox only, yet Telegram got it after all (a request that was
                // already on its way): keep the copy in its place, drop the late one.
                hide(local.account, dialogId, msgId);
            } else {
                synchronized (lock) {
                    locals.remove(id);
                    localWire.remove(local.dialogId + ":" + local.msgId);
                    redirects.put(dialogId + ":" + local.msgId, msgId);
                }
                final Local gone = local;
                AndroidUtilities.runOnUIThread(() -> removeLocal(gone));
                changed = true;
            }
        }
        if (changed) {
            scheduleSave();
        }
    }

    private static void removeLocal(Local local) {
        try {
            ArrayList<Integer> ids = new ArrayList<>();
            ids.add(local.msgId);
            MessagesController.getInstance(local.account).deleteMessages(ids, null, null, local.dialogId, local.topicId > 1 ? (int) local.topicId : 0, false, 0, true);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Removes a late Telegram copy from this device (only from the local cache). */
    private static void hide(final int account, final long dialogId, final int msgId) {
        String k = account + ":" + dialogId + ":" + msgId;
        long now = SpiderKeys.now();
        synchronized (lock) {
            Long at = hidden.get(k);
            if (at != null && now - at < 60) {
                return;
            }
            hidden.put(k, now);
        }
        // After the message has been stored and shown, so the deletion does not run ahead of it.
        AndroidUtilities.runOnUIThread(() -> {
            try {
                ArrayList<Integer> ids = new ArrayList<>();
                ids.add(msgId);
                MessagesController.getInstance(account).deleteMessages(ids, null, null, dialogId, 0, false, 0, true);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }, 2000);
    }

    /**
     * Spidergram.onMessage: a message that answers a copy from the mailbox which has since been
     * replaced by its Telegram copy now points at the Telegram one.
     */
    static void redirectReply(TLRPC.Message message) {
        if (message.reply_to == null || message.reply_to.reply_to_msg_id >= 0 || message.peer_id == null) {
            return;
        }
        try {
            ensureLoaded();
            long dialogId = Spidergram.dialogOf(message);
            if (dialogId == 0) {
                return;
            }
            Integer to;
            synchronized (lock) {
                if (redirects.isEmpty()) {
                    return;
                }
                to = redirects.get(dialogId + ":" + message.reply_to.reply_to_msg_id);
            }
            if (to != null) {
                message.reply_to.reply_to_msg_id = to;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- what the chat draws ----------------------------------------------------------------------

    /** Went through the mailbox only (or has not reached Telegram here): the hollow lock. */
    public static boolean viaRelay(MessageObject message) {
        if (message == null || message.messageOwner == null || message.getId() >= 0 || message.isSending()) {
            return false;
        }
        return SpiderMarks.isEncrypted(message.getDialogId(), message.getId());
    }

    /** Such a message when it is complete: it can be answered, copied and deleted like any other. */
    public static boolean isMessage(MessageObject message) {
        return viaRelay(message) && !message.isSendError();
    }

    /** ChatActivity: a mailbox message that arrives late goes where its time puts it, not to the bottom. */
    public static boolean placeByDate(MessageObject message) {
        return viaRelay(message);
    }

    /** ChatActivity: a message of this phone only is not loaded; calls back with a Telegram message next to it (or 0). */
    public static void findNeighbour(int account, long dialogId, int msgId, org.telegram.messenger.Utilities.Callback<Integer> done) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            int id = 0;
            org.telegram.SQLite.SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT mid FROM messages_v2 WHERE uid = " + dialogId + " AND mid > 0 AND date <= (SELECT date FROM messages_v2 WHERE uid = " + dialogId
                        + " AND mid = " + msgId + ") ORDER BY date DESC, mid DESC LIMIT 1");
                if (cursor.next()) {
                    id = cursor.intValue(0);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            final int found = id;
            AndroidUtilities.runOnUIThread(() -> done.run(found));
        });
    }

    // ---- local ids and wire ids -------------------------------------------------------------------

    /** The Telegram id of a copy that was shown from the mailbox first, or 0. */
    static int redirected(long dialogId, int localId) {
        ensureLoaded();
        synchronized (lock) {
            Integer id = redirects.get(dialogId + ":" + localId);
            return id == null ? 0 : id;
        }
    }

    private static void remember(String wire, Local local) {
        String id = SpiderRelayCodec.wireId(wire);
        synchronized (lock) {
            locals.put(id, local);
            localWire.put(local.dialogId + ":" + local.msgId, id);
        }
    }

    /** The wire id of a message this device knows only through the mailbox, or null. */
    private static String wireOfLocal(long dialogId, int msgId) {
        ensureLoaded();
        synchronized (lock) {
            return localWire.get(dialogId + ":" + msgId);
        }
    }

    /** The id the message with this wire id has here (local or Telegram), or 0. */
    static int localIdForWire(long dialogId, String wireId) {
        ensureLoaded();
        synchronized (lock) {
            Local l = locals.get(wireId);
            if (l != null && l.dialogId == dialogId) {
                return l.msgId;
            }
            Integer tg = seen.get(wireId);
            return tg == null ? 0 : tg;
        }
    }

    // ---- attachments in the channel's storage -----------------------------------------------------

    /** Bytes per stored chunk (the server takes at most 2 MiB per request). */
    public static final int CHUNK = 2 * 1024 * 1024;
    /** Largest attachment that goes through the channel when Telegram is not connected. */
    public static final long MAX_RELAY_ONLY_FILE = 200L * 1024 * 1024;
    /** Largest attachment that also gets a copy in the channel while Telegram works. */
    private static final long MAX_COPY_FILE = 50L * 1024 * 1024;
    private static final int CHUNK_TRIES = 4;
    private static final DispatchQueue copyQueue = new DispatchQueue("spiderRelayCopy");

    /** Thrown when the channel's storage is full (the bucket's 1 GB cap). */
    public static final class StorageFullException extends java.io.IOException {
        StorageFullException() {
            super("storage full");
        }
    }

    public interface Progress {
        /** Return false to stop. */
        boolean onProgress(long done, long total);
    }

    /** FileUploadOperation: an encrypted upload goes to the channel's storage instead of Telegram. */
    public static boolean uploadViaRelay(int account, long size) {
        try {
            return size > 0 && size <= MAX_RELAY_ONLY_FILE && SpiderKeys.hasAny() && telegramDown(account);
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /**
     * Uploads an encrypted file, chunk by chunk, under a new random object id; returns that id (hex).
     * Runs on the caller's thread.
     */
    public static String uploadObject(SpiderFile.Encryptor source, Progress progress) throws java.io.IOException {
        byte[] objectId = SpiderCrypto.randomBytes(SpiderRelayCodec.OBJECT_ID_BYTES);
        String hex = SpiderControl.toHex(objectId);
        long total = source.length();
        byte[] buf = new byte[CHUNK];
        long done = 0;
        int n = 0;
        while (done < total) {
            int len = 0;
            while (len < CHUNK) {
                int r = source.read(buf, len, CHUNK - len);
                if (r < 0) {
                    break;
                }
                len += r;
            }
            if (len == 0) {
                break;
            }
            putChunk(hex, n, buf, len);
            done += len;
            n++;
            if (progress != null && !progress.onProgress(done, total)) {
                throw new java.io.InterruptedIOException("cancelled");
            }
        }
        if (done != total) {
            throw new java.io.IOException("short read " + done + " of " + total);
        }
        noteActivity();
        return hex;
    }

    /** Downloads an object into a file (the ciphertext, decrypted by the caller). */
    public static void downloadObject(String objectHex, long size, File out, Progress progress) throws java.io.IOException {
        int chunks = (int) ((size + CHUNK - 1) / CHUNK);
        long done = 0;
        try (FileOutputStream os = new FileOutputStream(out)) {
            for (int n = 0; n < chunks; n++) {
                byte[] data = getChunk(objectHex, n);
                long expected = Math.min(CHUNK, size - (long) n * CHUNK);
                if (data == null || data.length != expected) {
                    throw new java.io.IOException("chunk " + n + ": " + (data == null ? "gone" : data.length + " != " + expected));
                }
                os.write(data);
                done += data.length;
                if (progress != null && !progress.onProgress(done, size)) {
                    throw new java.io.InterruptedIOException("cancelled");
                }
            }
            os.getFD().sync();
        }
    }

    private static void putChunk(String objectHex, int n, byte[] data, int len) throws java.io.IOException {
        java.io.IOException last = null;
        for (int attempt = 0; attempt < CHUNK_TRIES; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(1500L * attempt);
                } catch (InterruptedException e) {
                    throw new java.io.InterruptedIOException("interrupted");
                }
            }
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(URL + "?op=put&o=" + objectHex + "&n=" + n).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(60000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setUseCaches(false);
                c.setRequestProperty("Content-Type", "application/octet-stream");
                c.setFixedLengthStreamingMode(len);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(data, 0, len);
                }
                int code = c.getResponseCode();
                if (code == 200) {
                    return;
                }
                if (code == 507) {
                    throw new StorageFullException();
                }
                last = new java.io.IOException("put " + code);
                if (code == 400 || code == 413) {
                    break;
                }
            } catch (StorageFullException e) {
                throw e;
            } catch (java.io.IOException e) {
                last = e;
            } finally {
                if (c != null) {
                    c.disconnect();
                }
            }
        }
        throw last != null ? last : new java.io.IOException("put failed");
    }

    /** The chunk's bytes, or null if the server no longer has it. */
    private static byte[] getChunk(String objectHex, int n) throws java.io.IOException {
        java.io.IOException last = null;
        for (int attempt = 0; attempt < CHUNK_TRIES; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(1500L * attempt);
                } catch (InterruptedException e) {
                    throw new java.io.InterruptedIOException("interrupted");
                }
            }
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(URL + "?op=get&o=" + objectHex + "&n=" + n).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(60000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setUseCaches(false);
                c.setFixedLengthStreamingMode(0);
                c.getOutputStream().close();
                int code = c.getResponseCode();
                if (code == 404) {
                    return null;
                }
                if (code != 200) {
                    last = new java.io.IOException("get " + code);
                    continue;
                }
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream buf = new ByteArrayOutputStream(CHUNK);
                    byte[] b = new byte[64 * 1024];
                    int r;
                    while ((r = in.read(b)) > 0) {
                        buf.write(b, 0, r);
                        if (buf.size() > CHUNK) {
                            throw new java.io.IOException("chunk too big");
                        }
                    }
                    return buf.toByteArray();
                }
            } catch (java.io.IOException e) {
                last = e;
            } finally {
                if (c != null) {
                    c.disconnect();
                }
            }
        }
        throw last != null ? last : new java.io.IOException("get failed");
    }

    /** FileUploadOperation: an upload to the storage failed (a full storage is worth a word). */
    public static void onUploadFailed(Throwable e) {
        if (e instanceof StorageFullException) {
            Spidergram.toast(SpiderStrings.RELAY_STORAGE_FULL);
        }
    }

    /** Attachments already copied to the storage for Telegram-bound messages, by random_id. */
    private static final ConcurrentHashMap<Long, Boolean> copies = new ConcurrentHashMap<>();

    /**
     * Spidergram.wireSendMedia: an encrypted attachment goes to Telegram. A copy of the same
     * ciphertext also goes to the channel's storage (in the background), with a mailbox item for
     * those who cannot reach Telegram right now. Large files only go to Telegram.
     */
    static void onSealedMedia(int account, long dialogId, SpiderKeys.Key key, long randomId, long topicId, int replyTo, String wire, SpiderMedia.Sent sent) {
        try {
            if (randomId == 0 || key == null || wire == null || sent == null || sent.relayObject != null || sent.sourcePath == null
                    || sent.cipherSize <= 0 || sent.cipherSize > MAX_COPY_FILE || copies.putIfAbsent(randomId, true) != null) {
                return;
            }
            final File source = new File(sent.sourcePath);
            if (!source.isFile() || source.length() != sent.plainSize || SpiderAuto.self(dialogId) == null) {
                return;
            }
            final byte[] fileKey = sent.key;
            final long cipherSize = sent.cipherSize;
            final long date = SpiderKeys.now();
            final int reply = sharedIds(account, dialogId) ? replyTo : 0;
            copyQueue.postRunnable(() -> {
                try (SpiderFile.Encryptor enc = new SpiderFile.Encryptor(source, fileKey)) {
                    if (enc.length() != cipherSize) {
                        return;
                    }
                    String object = uploadObject(enc, null);
                    post(dialogId, Collections.singletonList(key), SpiderRelayCodec.TYPE_MESSAGE, 0, topicId, reply, null, wire, 0, date,
                            fromHex(object), cipherSize);
                } catch (Throwable e) {
                    FileLog.e(e); // Telegram still has it
                }
            });
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- server -----------------------------------------------------------------------------------

    private static JSONObject call(JSONObject request) throws Exception {
        try {
            JSONObject answer = callServer(request);
            if (answer != null) {
                lastAnswer = SpiderKeys.now();
                lastError = null;
            }
            return answer;
        } catch (Exception e) {
            String text = e.getMessage();
            lastError = e.getClass().getSimpleName() + (text == null ? "" : ": " + (text.length() > 120 ? text.substring(0, 120) : text));
            throw e;
        }
    }

    private static JSONObject callServer(JSONObject request) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(URL).openConnection();
        try {
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] body = request.toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            int code = c.getResponseCode();
            if (code != 200) {
                lastError = "HTTP " + code;
                return null;
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                    if (buf.size() > 4 * 1024 * 1024) {
                        return null;
                    }
                }
                return new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            c.disconnect();
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static boolean isMyUser(long userId) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated() && config.getClientUserId() == userId) {
                return true;
            }
        }
        return false;
    }

    private static String b64(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }

    static byte[] fromHex(String hex) {
        if (hex == null || hex.length() % 2 != 0) {
            return null;
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(2 * i), 16);
            int lo = Character.digit(hex.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) (hi << 4 | lo);
        }
        return out;
    }

    private static String boxName(byte[] relayKey) {
        return SpiderControl.toHex(SpiderRelayCodec.box(relayKey));
    }

    private static long cursor(byte[] relayKey) {
        synchronized (lock) {
            Long c = cursors.get(boxName(relayKey));
            return c == null ? 0 : c;
        }
    }

    private static void setCursor(byte[] relayKey, long value) {
        synchronized (lock) {
            Long old = cursors.put(boxName(relayKey), value);
            if (old != null && old == value) {
                return;
            }
        }
        scheduleSave();
    }

    // ---- storage ----------------------------------------------------------------------------------

    private static File file() {
        return new File(ApplicationLoader.getFilesDirFixed(), FILE);
    }

    private static void ensureLoaded() {
        synchronized (lock) {
            if (loaded || ApplicationLoader.applicationContext == null) {
                return;
            }
            loaded = true;
            File f = file();
            if (!f.exists()) {
                return;
            }
            try (FileInputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                }
                JSONObject o = new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
                long now = SpiderKeys.now();
                // Builds before spider.15 skipped for good what they could not read at once: the boxes
                // are read from the start one more time (known messages are recognised and skipped).
                JSONObject c = o.optInt("v") < STATE_VERSION ? null : o.optJSONObject("cursors");
                if (c != null) {
                    for (Iterator<String> it = c.keys(); it.hasNext(); ) {
                        String k = it.next();
                        cursors.put(k, c.optLong(k));
                    }
                }
                JSONArray a = o.optJSONArray("outbox");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject p = a.getJSONObject(i);
                    outbox.add(new Pending(p.getString("k"), p.getString("d"), p.optLong("r"), p.optLong("t"), p.has("w") ? p.getString("w") : null));
                }
                a = o.optJSONArray("sealed");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject s = a.getJSONObject(i);
                    if (s.optLong("t") > now - SEALED_TTL) {
                        Sealed x = new Sealed(s.optInt("a"), s.optLong("dl"), s.getInt("k"), s.getString("w"), s.optLong("t"), s.optLong("p"), s.optInt("rt"));
                        x.delivered = s.optBoolean("d");
                        x.rerouted = s.optBoolean("rr");
                        sealed.put(s.getLong("r"), x);
                    }
                }
                a = o.optJSONArray("taken");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject s = a.getJSONObject(i);
                    if (s.optLong("t") > now - TAKEN_TTL) {
                        Taken x = new Taken(s.getInt("a"), s.getLong("dl"), s.getInt("m"), s.getInt("k"), s.getString("w"), s.optLong("t"),
                                s.optLong("p"), s.optInt("rt"), s.has("rw") ? s.getString("rw") : null);
                        x.delivered = s.optBoolean("d");
                        x.posted = s.optBoolean("po");
                        x.object = s.has("ob") ? s.getString("ob") : null;
                        x.objectSize = s.optLong("os");
                        taken.put(s.getLong("r"), x);
                    }
                }
                a = o.optJSONArray("locals");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject g = a.getJSONObject(i);
                    Local l = new Local(g.getInt("a"), g.getLong("d"), g.getInt("m"), g.optBoolean("o"), g.optLong("p"));
                    locals.put(g.getString("i"), l);
                    localWire.put(l.dialogId + ":" + l.msgId, g.getString("i"));
                }
                a = o.optJSONArray("ghosts"); // spider.11: copies that wait for their Telegram copy
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject g = a.getJSONObject(i);
                    Local l = new Local(g.getInt("a"), g.getLong("d"), g.getInt("m"), false, g.optLong("p"));
                    locals.put(g.getString("i"), l);
                    localWire.put(l.dialogId + ":" + l.msgId, g.getString("i"));
                }
                a = o.optJSONArray("seen");
                for (int i = 0; a != null && i < a.length(); i++) {
                    Object v = a.get(i);
                    if (v instanceof JSONArray) {
                        seen.put(((JSONArray) v).getString(0), ((JSONArray) v).optInt(1));
                    } else {
                        seen.put(String.valueOf(v), 0);
                    }
                }
                a = o.optJSONArray("handled");
                for (int i = 0; a != null && i < a.length(); i++) {
                    handled.put(a.getString(i), true);
                }
                registered = o.optString("reg");
                registeredAt = o.optLong("regAt");
                a = o.optJSONArray("deferred");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject w = a.getJSONObject(i);
                    deferred.add(new Deferred(w.getLong("dl"), Base64.decode(w.getString("k"), Base64.NO_WRAP), Base64.decode(w.getString("d"), Base64.NO_WRAP), w.optLong("t")));
                }
                a = o.optJSONArray("waiting");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject w = a.getJSONObject(i);
                    waiting.add(new Deferred(w.getLong("dl"), Base64.decode(w.getString("k"), Base64.NO_WRAP), Base64.decode(w.getString("d"), Base64.NO_WRAP), w.optLong("t")));
                }
                a = o.optJSONArray("redirects");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONArray r = a.getJSONArray(i);
                    redirects.put(r.getString(0), r.getInt(1));
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    private static void scheduleSave() {
        synchronized (lock) {
            if (saveQueued) {
                return;
            }
            saveQueued = true;
        }
        queue.postRunnable(SpiderRelay::save, 1500);
    }

    private static void save() {
        String text;
        synchronized (lock) {
            saveQueued = false;
            try {
                long now = SpiderKeys.now();
                JSONObject o = new JSONObject();
                JSONObject c = new JSONObject();
                for (Map.Entry<String, Long> e : cursors.entrySet()) {
                    c.put(e.getKey(), e.getValue());
                }
                o.put("v", STATE_VERSION);
                o.put("cursors", c);
                JSONArray a = new JSONArray();
                for (Pending p : outbox) {
                    JSONObject x = new JSONObject().put("k", p.k).put("d", p.d).put("r", p.randomId).put("t", p.added);
                    if (p.wakeFrom != null) {
                        x.put("w", p.wakeFrom);
                    }
                    a.put(x);
                }
                o.put("outbox", a);
                a = new JSONArray();
                ArrayList<Map.Entry<Long, Sealed>> entries = new ArrayList<>(sealed.entrySet());
                Collections.sort(entries, (x, y) -> Long.compare(y.getValue().time, x.getValue().time));
                for (int i = 0; i < entries.size(); i++) {
                    Map.Entry<Long, Sealed> e = entries.get(i);
                    Sealed s = e.getValue();
                    if (i >= MAX_SEALED || s.time < now - SEALED_TTL) {
                        sealed.remove(e.getKey());
                        continue;
                    }
                    a.put(new JSONObject().put("r", e.getKey()).put("a", s.account).put("dl", s.dialogId).put("k", s.keyId).put("w", s.wire)
                            .put("t", s.time).put("p", s.topicId).put("rt", s.replyTo).put("d", s.delivered).put("rr", s.rerouted));
                }
                o.put("sealed", a);
                a = new JSONArray();
                for (Iterator<Map.Entry<Long, Taken>> it = taken.entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<Long, Taken> e = it.next();
                    Taken t = e.getValue();
                    if (t.time < now - TAKEN_TTL) {
                        it.remove();
                        continue;
                    }
                    JSONObject x = new JSONObject().put("r", e.getKey()).put("a", t.account).put("dl", t.dialogId).put("m", t.msgId).put("k", t.keyId)
                            .put("w", t.wire).put("t", t.time).put("p", t.topicId).put("rt", t.replyTo).put("d", t.delivered).put("po", t.posted);
                    if (t.replyWire != null) {
                        x.put("rw", t.replyWire);
                    }
                    if (t.object != null) {
                        x.put("ob", t.object).put("os", t.objectSize);
                    }
                    a.put(x);
                }
                o.put("taken", a);
                a = new JSONArray();
                for (Map.Entry<String, Local> e : locals.entrySet()) {
                    Local l = e.getValue();
                    a.put(new JSONObject().put("i", e.getKey()).put("a", l.account).put("d", l.dialogId).put("m", l.msgId).put("o", l.relayOnly).put("p", l.topicId));
                }
                o.put("locals", a);
                a = new JSONArray();
                for (Map.Entry<String, Integer> e : seen.entrySet()) {
                    a.put(new JSONArray().put(e.getKey()).put(e.getValue()));
                }
                o.put("seen", a);
                a = new JSONArray();
                for (String id : handled.keySet()) {
                    a.put(id);
                }
                o.put("handled", a);
                a = new JSONArray();
                for (Deferred d : waiting) {
                    a.put(new JSONObject().put("dl", d.dialogId).put("k", b64(d.relayKey)).put("d", b64(d.raw)).put("t", d.due));
                }
                o.put("waiting", a);
                a = new JSONArray();
                for (Deferred d : deferred) {
                    a.put(new JSONObject().put("dl", d.dialogId).put("k", b64(d.relayKey)).put("d", b64(d.raw)).put("t", d.due));
                }
                o.put("deferred", a);
                o.put("reg", registered).put("regAt", registeredAt);
                a = new JSONArray();
                for (Map.Entry<String, Integer> e : redirects.entrySet()) {
                    a.put(new JSONArray().put(e.getKey()).put(e.getValue()));
                }
                o.put("redirects", a);
                text = o.toString();
            } catch (Throwable e) {
                FileLog.e(e);
                return;
            }
        }
        File f = file();
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Throwable e) {
            FileLog.e(e);
            return;
        }
        if (!tmp.renameTo(f)) {
            FileLog.e("spidergram relay: cannot save state");
        }
    }
}
