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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
 * Receiving. The mailboxes are polled while the app is open and for a few seconds after a push:
 * whoever posts a mailbox-only message has the other phones woken (see relay-yc/). The mailbox of the
 * chat on the screen is looked into often, all the others now and then: every look costs the server
 * money, and it has none. A message from the mailbox becomes a local message in its chat and topic,
 * placed by its time. One that also went to Telegram is replaced by its Telegram copy when that
 * arrives; one that went only through the mailbox stays as it is.
 *
 * Messages from the mailbox do what ordinary ones do: they count as unread until seen, seeing them
 * gives the sender the second tick (TYPE_READ), they can be answered, quoted, forwarded, edited,
 * deleted and reacted to. What the app would ask Telegram's servers about them is answered on this
 * phone, see {@link SpiderServer}. In the same way as messages, every change goes to Telegram while it
 * is there, with a copy to the mailbox, and only to the mailbox while it is not; what Telegram does not
 * know is kept in {@link SpiderChanges}.
 *
 * A message is known by its wire id (the hash of its first ciphertext), on every phone and whichever
 * way it came.
 */
public final class SpiderRelay {

    static final String URL = SpiderLab.ON ? "http://10.0.2.2:8099/" : "https://functions.yandexcloud.net/d4e91natrhc78fg4tu0p";

    /** The open chat's mailbox without Telegram: while people write, some minutes later, and when it is quiet. */
    private static final long DOWN_FAST_MS = 3_000;
    private static final long DOWN_STEADY_MS = 5_000;
    private static final long DOWN_SLOW_MS = 8_000;
    /** The same with Telegram here: somebody uses this channel right now, or nobody does. */
    private static final long UP_FAST_MS = 4_000;
    private static final long UP_SLOW_MS = 12_000;
    /** All the mailboxes of this phone, without and with Telegram. */
    private static final long SWEEP_DOWN_MS = 25_000;
    private static final long SWEEP_UP_MS = 60_000;
    private static final long WAKE_SWEEP_MS = 4_000;
    /** Seconds after mailbox traffic in which the chat counts as a running conversation. */
    private static final long ACTIVE_SECONDS = 120;
    private static final long STEADY_SECONDS = 600;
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
    /** Failed calls in a row after which the channel counts as unreachable. */
    private static final int MAX_FAILURES = 3;
    private static final int KEYS_PER_CHAT = 2;
    /** Mailboxes of older epochs that are read now and then and that wake the phone: a message for later may have been put there weeks ago. */
    private static final int LIVE_BOXES = 12;
    /** Mailboxes in one call (a call costs the server one unit per box, and the phone one trip). */
    private static final int MAX_BOXES = 24;
    private static final int MAX_SEEN = 4000;
    private static final int MAX_HANDLED = 4000;
    private static final int MAX_VERSIONS = 1000;
    private static final int MAX_UNWANTED = 500;
    private static final int MAX_OUTDATED = 2000;
    private static final int MAX_LOCALS = 5000;
    private static final int MAX_REDIRECTS = 2000;
    private static final int MAX_SEALED = 100;
    private static final int MAX_OUTBOX = 300;
    private static final int MAX_WAITING = 200;
    private static final long WAITING_TTL = 14L * 24 * 3600;
    /** From devices that nobody has decided about yet: how many are kept for one chat, and for how long. */
    private static final int MAX_UNDECIDED = 64;
    private static final long UNDECIDED_TTL = 24L * 3600;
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
    private static final Object fileLock = new Object();
    private static volatile boolean loaded;
    private static boolean saveQueued;
    private static boolean observing;
    private static volatile long lastActivity;
    private static long lastPollMs;
    private static long lastSweepMs;
    /** Look into every mailbox at the next poll (the app came back, a push). */
    private static volatile boolean sweepNow = true;
    private static volatile int failures;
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

    /** Mailbox cursors: "ownerUid:boxHex" -> last item read. */
    private static final HashMap<String, Long> cursors = new HashMap<>();
    /** Posts waiting for the server. */
    private static final ArrayList<Pending> outbox = new ArrayList<>();
    /** Our messages that went to Telegram (and the mailbox), by random_id, until Telegram has them. */
    private static final ConcurrentHashMap<Long, Sealed> sealed = new ConcurrentHashMap<>();
    /** Our messages that go only through the mailbox, by random_id, until they are marked sent. */
    private static final ConcurrentHashMap<Long, Taken> taken = new ConcurrentHashMap<>();
    /** Encrypted messages that came from Telegram, by "ownerUid:wireId" (newest last). */
    private static final LinkedHashMap<String, Seen> seen = new LinkedHashMap<String, Seen>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Seen> eldest) {
            if (size() > MAX_SEEN) {
                Seen v = eldest.getValue();
                String k = msgKey(v.ownerUid, v.dialogId, v.msgId);
                String cur = seenWire.get(k);
                if (cur != null && eldest.getKey().equals(scoped(v.ownerUid, cur))) {
                    seenWire.remove(k);
                }
                return true;
            }
            return false;
        }
    };
    /** "ownerUid:dialogId:msgId" -> raw wire id, the reverse of {@link #seen}. */
    private static final HashMap<String, String> seenWire = new HashMap<>();
    /** Wire id of an edited version -> wire id of the message. */
    private static final LinkedHashMap<String, String> versions = lru(MAX_VERSIONS);
    /** Copies deleted here before their Telegram twin came: "ownerUid:wireId" -> whether Telegram has to delete it too. */
    private static final LinkedHashMap<String, Boolean> unwanted = lru(MAX_UNWANTED);
    /** Messages for later that gave way to a newer version or were taken back, by "ownerUid:wireId". */
    private static final LinkedHashMap<String, Outdated> outdated = lru(MAX_OUTDATED);
    /** "ownerUid:wireId" of mailbox items already acted on. */
    private static final LinkedHashMap<String, Boolean> handled = lru(MAX_HANDLED);
    /** Key messages that some thread is taking in right now (under {@link #lock}). */
    private static final HashSet<String> takingIn = new HashSet<>();
    /** Messages this device knows only through the mailbox (shown copies and our own), by "ownerUid:wireId". */
    private static final LinkedHashMap<String, Local> locals = new LinkedHashMap<String, Local>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Local> eldest) {
            if (size() > MAX_LOCALS) {
                Local l = eldest.getValue();
                localWire.remove(msgKey(l.ownerUid, l.dialogId, l.msgId));
                return true;
            }
            return false;
        }
    };
    /** "ownerUid:dialogId:msgId" -> raw wire id, the reverse of {@link #locals}. */
    private static final HashMap<String, String> localWire = new HashMap<>();
    /** "ownerUid:dialogId:localId" -> Telegram id: a shown copy that was replaced by its Telegram copy. */
    private static final LinkedHashMap<String, Integer> redirects = lru(MAX_REDIRECTS);
    /** Mailbox items that cannot be read yet: their key or their sender's keys have not arrived. */
    private static final ArrayList<Deferred> waiting = new ArrayList<>();
    /** Waiting letters, as they are stored, that the Android Keystore could not open this time. */
    private static final ArrayList<JSONObject> waitingClosed = new ArrayList<>();
    /** Mailbox copies waiting a moment for their Telegram copy. */
    private static final ArrayList<Deferred> deferred = new ArrayList<>();
    /** Telegram's twins of copies that had been shown from the mailbox, "ownerUid:dialogId:msgId" (not saved). */
    private static final LinkedHashMap<String, Boolean> twins = lru(1000);
    /** Late Telegram copies removed in this session, "account:dialogId:msgId" -> time (not saved). */
    private static final HashMap<String, Long> hidden = new HashMap<>();

    private static String scoped(long ownerUid, String id) {
        return ownerUid + ":" + id;
    }

    private static String msgKey(long ownerUid, long dialogId, int msgId) {
        return ownerUid + ":" + dialogId + ":" + msgId;
    }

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
        /** Days the server keeps it (0 = as long as it keeps anything). */
        final int days;
        /** For a packet of the v2 key exchange: "owner:chat:id of the packet", see {@link SpiderV2Manager#onRelayTook}. */
        String tag;

        Pending(String k, String d, long randomId, long added, String wakeFrom, int days) {
            this.k = k;
            this.d = d;
            this.randomId = randomId;
            this.added = added;
            this.wakeFrom = wakeFrom;
            this.days = days;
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

    /** An encrypted message as Telegram has it. */
    private static final class Seen {
        final long ownerUid;
        /** 0 if a build before spider.25 noted it. */
        final long dialogId;
        final int msgId;

        Seen(long ownerUid, long dialogId, int msgId) {
            this.ownerUid = ownerUid;
            this.dialogId = dialogId;
            this.msgId = msgId;
        }
    }

    /** Whoever wrote a message for later may replace it or take it back, nobody else. */
    private static final class Outdated {
        final long author;
        final long dialogId;

        Outdated(long author, long dialogId) {
            this.author = author;
            this.dialogId = dialogId;
        }
    }

    /** A message known on this device only through the mailbox. */
    private static final class Local {
        final long ownerUid;
        final int account;
        final long dialogId;
        final int msgId;
        /** It never goes to Telegram: there will be no Telegram copy to replace it. */
        final boolean relayOnly;
        final long topicId;
        /** Written by this person (on this phone or another one of theirs). */
        final boolean mine;
        /** Somebody else's and not seen yet. */
        boolean unread;
        /** The key it was sealed with (its sender reads that mailbox for sure), 0 if not noted. */
        int keyId;
        /** Who wrote it, 0 if not noted. */
        long author;
        /** The time it is shown with (noted while it is unread). */
        long date;
        /** Who has seen it (ours only): user id -> time. */
        TreeMap<Long, Long> readers;

        Local(long ownerUid, int account, long dialogId, int msgId, boolean relayOnly, long topicId, boolean mine, boolean unread) {
            this.ownerUid = ownerUid;
            this.account = account;
            this.dialogId = dialogId;
            this.msgId = msgId;
            this.relayOnly = relayOnly;
            this.topicId = topicId;
            this.mine = mine;
            this.unread = unread;
        }
    }

    private static final class Deferred {
        final long ownerUid;
        final long dialogId;
        final byte[] relayKey;
        final byte[] raw;
        final long due;
        /** It came sealed with the secret of the chat key (not only addressed to its mailbox). */
        final boolean sealed;
        /** The device ("uid:deviceId") it is from, if nobody has decided about that one yet, else null. */
        String undecided;
        /** The message that this edit or reaction is about, else null. */
        final String about;
        /** As a waiting letter lies in the storage. It is encrypted once: the Android Keystore is slow. */
        private String stored;

        Deferred(long ownerUid, long dialogId, byte[] relayKey, byte[] raw, long due, boolean sealed) {
            this.sealed = sealed;
            this.ownerUid = ownerUid;
            this.dialogId = dialogId;
            this.relayKey = relayKey;
            this.raw = raw;
            this.due = due;
            SpiderRelayCodec.Item item = SpiderRelayCodec.parse(raw);
            about = item == null || item.replyWire == null || item.type != SpiderRelayCodec.TYPE_EDIT && item.type != SpiderRelayCodec.TYPE_REACTION
                    ? null : SpiderControl.toHex(item.replyWire);
        }

        /** Best called before {@link #lock} is taken. */
        String stored() {
            if (stored == null) {
                stored = SpiderKeys.wrap(ByteBuffer.allocate(1 + relayKey.length + raw.length).put((byte) relayKey.length).put(relayKey).put(raw).array());
            }
            return stored;
        }
    }

    /** Unified mailbox descriptor for both v2 epochs and legacy v1 chat keys. */
    private static final class BoxSpec {
        final byte[] relayKey;
        final byte[] itemKey;
        final String idTag;
        final long createdAt;
        final boolean isV2;

        BoxSpec(byte[] relayKey, byte[] itemKey, String idTag, long createdAt, boolean isV2) {
            this.relayKey = relayKey;
            this.itemKey = itemKey;
            this.idTag = idTag;
            this.createdAt = createdAt;
            this.isV2 = isV2;
        }

        static BoxSpec fromV1(SpiderKeys.Key key) {
            return new BoxSpec(
                    SpiderRelayCodec.relayKey(key.secret),
                    SpiderRelayCodec.itemKey(key.secret),
                    "v1:" + key.keyId,
                    key.created,
                    false);
        }

        static BoxSpec fromV2(SpiderV2Manager.RelayBox box) {
            return new BoxSpec(
                    box.relayKey,
                    box.relayItemKey,
                    "v2:" + box.epochHex,
                    box.createdAt,
                    true);
        }
    }

    /** Signing identity for relay items (works for v1 and pure-v2 devices). */
    private static final class Signer {
        final long uid;
        final long deviceId;
        final byte[] ed25519Priv;

        Signer(long uid, long deviceId, byte[] ed25519Priv) {
            this.uid = uid;
            this.deviceId = deviceId;
            this.ed25519Priv = ed25519Priv;
        }
    }

    private static Signer signerFor(long ownerUid, long dialogId) {
        SpiderAuto.Self self = SpiderAuto.self(ownerUid, dialogId);
        if (self != null) {
            return new Signer(self.uid, self.identity.bundle.deviceId, self.identity.ed25519Private);
        }
        if (!SpiderAuto.isAuto(ownerUid, dialogId)) {
            return null;
        }
        SpiderV2Engine.DeviceState d = SpiderV2Manager.deviceState(ownerUid);
        return d == null ? null : new Signer(d.ownerUid, d.deviceId, d.ed25519Priv);
    }

    private static List<BoxSpec> boxesForDialog(long ownerUid, long dialogId, int maxV2, int maxV1) {
        ArrayList<BoxSpec> out = new ArrayList<>();
        HashSet<String> seenHex = new HashSet<>();
        if (maxV2 > 0) {
            List<SpiderV2Manager.RelayBox> v2 = SpiderV2Manager.relayBoxesForDialog(ownerUid, dialogId);
            for (int i = 0; i < v2.size() && i < maxV2; i++) {
                BoxSpec bs = BoxSpec.fromV2(v2.get(i));
                if (seenHex.add(SpiderControl.toHex(bs.relayKey))) {
                    out.add(bs);
                }
            }
        }
        if (maxV1 > 0) {
            List<SpiderKeys.Key> v1 = SpiderKeys.keys(ownerUid, dialogId);
            for (int i = 0; i < v1.size() && i < maxV1; i++) {
                BoxSpec bs = BoxSpec.fromV1(v1.get(i));
                if (seenHex.add(SpiderControl.toHex(bs.relayKey))) {
                    out.add(bs);
                }
            }
        }
        return out;
    }

    private static BoxSpec activeSendBox(long ownerUid, long dialogId, SpiderKeys.Key preferredV1) {
        if (SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            SpiderV2Manager.RelayBox v2 = SpiderV2Manager.activeSendRelayBox(ownerUid, dialogId);
            if (v2 != null) {
                return BoxSpec.fromV2(v2);
            }
        }
        if (preferredV1 != null) {
            return BoxSpec.fromV1(preferredV1);
        }
        SpiderV2Manager.RelayBox v2 = SpiderV2Manager.activeSendRelayBox(ownerUid, dialogId);
        if (v2 != null) {
            return BoxSpec.fromV2(v2);
        }
        List<SpiderKeys.Key> v1 = SpiderKeys.keys(ownerUid, dialogId);
        return v1.isEmpty() ? null : BoxSpec.fromV1(v1.get(0));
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
                    NotificationCenter.getInstance(a).addObserver((id, account, args) -> {
                        SpiderLater.poke();
                        wake();
                    }, NotificationCenter.didUpdateConnectionState);
                }
            }
            lastStart = System.currentTimeMillis();
            SpiderPush.releaseWakeLock();
            sweepNow = true;
            SpiderLater.poke();
            wake();
            if (SpiderKeys.hasAny()) {
                SpiderPack.warmUp();
                SpiderGallery.recountOnce();
            }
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
        sweepNow = true;
        wake();
    }

    /** Test-branch-only switch to simulate Yandex relay being temporarily unreachable. */
    static volatile boolean testRelayUnreachable;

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
            if (ApplicationLoader.mainInterfacePaused) {
                SpiderPush.releaseWakeLock();
            }
            schedule(SWEEP_DOWN_MS);
        }
    }

    /** Since the start of the app the mailboxes of the older keys have been read to the end too. */
    private static boolean oldBoxesRead;

    private static void tickInternal() {
        ensureLoaded();
        flushOutbox();
        SpiderLater.wake();
        boolean down = telegramDown();
        if (down) {
            reroute();
        }
        processDeferred(telegramGone());
        boolean background = ApplicationLoader.mainInterfacePaused;
        if (background && System.currentTimeMillis() > wakeUntil) {
            flushSeen();
            SpiderPush.releaseWakeLock();
            return; // onAppResumed or the next push starts again
        }
        List<SpiderKeys.ChatRef> dialogs = SpiderKeys.allEncryptedDialogs();
        if (dialogs.isEmpty()) {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                long uid = SpiderKeys.uidOf(a);
                if (uid != 0) {
                    SpiderV2Manager.onRelayPollFinished(uid, true);
                }
            }
            if (background) {
                SpiderPush.releaseWakeLock();
            }
            return;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated() && ConnectionsManager.getInstance(a).getConnectionState() == ConnectionsManager.ConnectionStateConnected) {
                SpiderQuiet.refresh(a);
            }
        }
        SpiderKeys.ChatRef open = SpidergramUi.openChatRef();
        boolean chatOpen = !background && open != null && SpiderKeys.hasKeysForUid(open.ownerUid, open.dialogId);
        long nowMs = System.currentTimeMillis();
        long sinceLast = nowMs - lastPollMs;
        if (sinceLast < MIN_GAP_MS && sinceLast >= 0) {
            schedule(MIN_GAP_MS - sinceLast);
            return;
        }
        long sweepEvery = background ? WAKE_SWEEP_MS : down ? SWEEP_DOWN_MS : SWEEP_UP_MS;
        long sinceSweep = nowMs - lastSweepMs;
        boolean sweep = sweepNow || !chatOpen || sinceSweep >= sweepEvery - 500 || sinceSweep < 0;
        boolean more = false;
        boolean answered = false;
        try {
            lastPollMs = nowMs;
            if (sweep) {
                sweepNow = false;
                lastSweepMs = nowMs;
            }
            if (testRelayUnreachable) {
                throw new java.io.IOException("test relay unreachable");
            }
            boolean withOldKeys = sweep && (pollCount++ % OLD_BOX_EVERY == 0 || background || !oldBoxesRead);
            more = poll(sweep ? dialogs : Collections.singletonList(open), withOldKeys, !sweep);
            answered = true;
            if (withOldKeys && !more) {
                oldBoxesRead = true;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            if (sweep) {
                sweepNow = true;
            }
        }
        processWaiting();
        flushSeen();
        if (sweep) {
            boolean cleanDone = answered && !more && oldBoxesRead;
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                long uid = SpiderKeys.uidOf(a);
                if (uid != 0) {
                    SpiderV2Manager.onRelayPollFinished(uid, cleanDone);
                }
            }
        }
        long next = sweepEvery;
        if (chatOpen) {
            long quiet = SpiderKeys.now() - lastActivity;
            next = down ? (quiet < ACTIVE_SECONDS ? DOWN_FAST_MS : quiet < STEADY_SECONDS ? DOWN_STEADY_MS : DOWN_SLOW_MS)
                    : quiet < ACTIVE_SECONDS || someoneWithoutTelegram(open.ownerUid, open.dialogId) ? UP_FAST_MS : UP_SLOW_MS;
            if (down) {
                sayHere(open.ownerUid, open.dialogId);
            }
        }
        if (!deferred.isEmpty()) {
            next = Math.min(next, 2_000);
        }
        if (background && answered && !more && deferred.isEmpty()) {
            wakeUntil = 0;
            SpiderPush.releaseWakeLock();
        }
        schedule(more ? 200 : next);
        if (answered && sweep) {
            register(dialogs);
            sayHello(dialogs);
        }
    }

    /**
     * True if this chat works although Telegram cannot be reached: it is encrypted, so the backup
     * channel carries it, and the channel answers. The chat then shows its usual header and not
     * «Соединение…».
     */
    public static boolean covers(int account, long dialogId) {
        try {
            return Spidergram.isSupportedDialog(account, dialogId) && telegramDown(account) && failures < MAX_FAILURES && SpiderKeys.hasKeys(account, dialogId)
                    && SpiderAuto.isAuto(account, dialogId) && ApplicationLoader.isNetworkOnline();
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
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

    public static boolean telegramDown(int account) {
        if (SpiderE2E.telegramUp) {
            return false;
        }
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
            SpiderBoards.prepare(req, msgObj == null ? null : msgObj.messageOwner);
            if (scheduled && msgObj != null) {
                SpiderLater.noteLocal(req, msgObj.getId());
            }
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
                    Spidergram.noteEffect(r);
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
                    Spidergram.noteEffect(r);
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
            Spidergram.noteEffect(r);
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
        long ownerUid = SpiderKeys.uidOf(account);
        if (m.reply_to != null && m.reply_to.reply_to_peer_id != null && org.telegram.messenger.DialogObject.getPeerDialogId(m.reply_to.reply_to_peer_id) != dialogId) {
            ref = null; // it answers a message of another chat: SpiderExtras.ReplyFrom says whose
        } else if (replyTo < 0) {
            ref = refOfLocal(ownerUid, dialogId, replyTo);
        } else if (replyTo > 0 && !sharedIds(account, dialogId)) {
            TLRPC.Message t = target != null ? target.messageOwner : m.replyMessage;
            if (t != null && t.id == replyTo) {
                ref = Spidergram.Ref.time(authorOf(account, dialogId, t), t.date);
            }
        }
        Spidergram.noteReply(randomId, ref, SpiderForward.replyFrom(account, dialogId, m.reply_to, target), m.grouped_id);
    }

    private static long authorOf(int account, long dialogId, TLRPC.Message m) {
        if (dialogId > 0) {
            return m.out ? UserConfig.getInstance(account).getClientUserId() : dialogId;
        }
        return m.from_id == null ? 0 : m.from_id.user_id;
    }

    /** Names a message this device knows only through the mailbox, or null. */
    static Spidergram.Ref refOfLocal(long ownerUid, long dialogId, int msgId) {
        String wire = wireOfLocal(ownerUid, dialogId, msgId);
        return wire == null ? null : Spidergram.Ref.wire(fromHex(wire));
    }

    private static Taken newTaken(int account, TLRPC.Message m, int replyTo, Spidergram.RelayDraft draft) {
        if (draft == null) {
            return null;
        }
        long ownerUid = SpiderKeys.uidOf(account);
        SpiderAuto.Self self = SpiderAuto.self(ownerUid, draft.dialogId);
        if (self == null || self.account != account) {
            return null;
        }
        String replyWire = null;
        if (m.reply_to != null && m.reply_to.reply_to_peer_id != null && org.telegram.messenger.DialogObject.getPeerDialogId(m.reply_to.reply_to_peer_id) != draft.dialogId) {
            replyTo = 0; // a message of another chat
        } else if (replyTo < 0) {
            replyWire = wireOfLocal(ownerUid, draft.dialogId, replyTo);
            replyTo = 0;
        } else if (replyTo > 0 && !sharedIds(account, draft.dialogId)) {
            replyTo = 0; // means another message on the other phone; the ciphertext names the right one
        }
        long date = m.date > 0 ? m.date : SpiderKeys.now();
        int kid = draft.key == null ? 0 : draft.key.keyId;
        Taken t = new Taken(account, draft.dialogId, m.id, kid, draft.wire, date, draft.topicId, replyTo, replyWire);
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
        long ownerUid = SpiderKeys.uidOf(account);
        SpiderMarks.mark(ownerUid, t.dialogId, t.msgId);
        remember(ownerUid, t.wire, new Local(ownerUid, account, t.dialogId, t.msgId, true, t.topicId, true, false), t.keyId, ownerUid);
        SpiderBoards.onTaken(account, randomId, t.dialogId, m);
        noteForwarded(randomId, t);
        noteActivity();
        if (t.delivered) {
            final Taken done = t;
            AndroidUtilities.runOnUIThread(() -> finishTaken(done));
        } else if (!t.posted) {
            BoxSpec box = activeSendBox(ownerUid, t.dialogId, t.keyId != 0 ? SpiderKeys.byId(ownerUid, t.keyId) : null);
            if (box == null) {
                final Taken failed = t;
                AndroidUtilities.runOnUIThread(() -> SendMessagesHelper.getInstance(failed.account).spiderSendFailed(failed.msgId));
            } else {
                t.posted = true;
                postToBoxes(ownerUid, t.dialogId, Collections.singletonList(box), SpiderRelayCodec.TYPE_MESSAGE, SpiderRelayCodec.FLAG_RELAY_ONLY,
                        t.topicId, t.replyTo, t.replyWire == null ? null : fromHex(t.replyWire), SpiderCodec.unwrapBytes(t.wire), randomId, t.time,
                        t.object == null ? null : fromHex(t.object), t.objectSize, 0);
                SpiderGhost.onAnsweredIn(account, t.dialogId, t.topicId, 0);
            }
        }
        scheduleSave();
        return true;
    }

    private static void noteForwarded(long randomId, Taken t) {
        if (t.delivered) {
            SpiderForward.sent(randomId);
        }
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

    /** Spidergram.wireSendMessage: an encrypted text message is being handed to Telegram (v1 or v2). */
    static void onSealed(int account, long dialogId, SpiderKeys.Key key, long randomId, long topicId, int replyTo, String wire) {
        long ownerUid = key != null ? key.ownerUid : SpiderKeys.uidOf(account);
        if (randomId == 0 || ownerUid == 0 || wire == null) {
            return;
        }
        try {
            ensureLoaded();
            Sealed previous = sealed.get(randomId);
            if (previous != null && previous.wire.equals(wire)) {
                return; // the same message serialized again: posted already
            }
            BoxSpec box = activeSendBox(ownerUid, dialogId, key);
            if (box == null) {
                return;
            }
            if (!sharedIds(account, dialogId)) {
                replyTo = 0; // means another message on the other phone; the ciphertext names the right one
            }
            int kid = key == null ? 0 : key.keyId;
            sealed.put(randomId, new Sealed(account, dialogId, kid, wire, SpiderKeys.now(), topicId, replyTo));
            noteActivity();
            scheduleSave();
            postToBoxes(ownerUid, dialogId, Collections.singletonList(box), SpiderRelayCodec.TYPE_MESSAGE, 0, topicId, replyTo, null,
                    SpiderCodec.unwrapBytes(wire), randomId, SpiderKeys.now(), null, 0, 0);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Key-exchange messages of this run of the app that are not in the mailboxes yet. */
    private static final ConcurrentHashMap<String, Boolean> newControls = new ConcurrentHashMap<>();

    /** SpiderAuto: a key-exchange message was made and goes to Telegram now. */
    static void onControlMade(String wire) {
        newControls.put(wire, true);
    }

    /**
     * Spidergram.wireSendMessage: a key-exchange message is being handed to Telegram. One that has been waiting
     * for a connection since an earlier run of the app is handed over at every start: it was posted the first time.
     */
    static void onControlSent(long ownerUid, long dialogId, String wire) {
        try {
            if (wire == null || newControls.remove(wire) == null) {
                return;
            }
            if (SpiderV2Codec.isV2Control(wire)) {
                postV2Control(ownerUid, dialogId, wire, null);
                return;
            }
            List<BoxSpec> boxes = boxesForDialog(ownerUid, dialogId, 2, KEYS_PER_CHAT);
            if (boxes.isEmpty()) {
                return; // nothing to address it with: the first key always comes through Telegram
            }
            // Into the mailboxes of the newest keys: a device that lacks the newest one reads an older one.
            postToBoxes(ownerUid, dialogId, boxes, SpiderRelayCodec.TYPE_CONTROL, 0, 0, 0, null,
                    SpiderCodec.unwrapBytes(wire), 0, SpiderKeys.now(), null, 0, 0, SpiderV2Codec.isV2Control(wire) ? controlTag(ownerUid, dialogId, wire) : null);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static String controlTag(long ownerUid, long dialogId, String wire) {
        return ownerUid + ":" + dialogId + ":" + SpiderRelayCodec.wireId(wire);
    }

    /** The server has answered that a packet of the v2 key exchange is in one of the mailboxes. */
    private static void onControlTaken(String tag) {
        String[] p = tag.split(":");
        try {
            SpiderV2Manager.onRelayTook(Long.parseLong(p[0]), Long.parseLong(p[1]), p[2]);
        } catch (RuntimeException e) {
            FileLog.e(e);
        }
    }

    /**
     * The same for a v2 packet that its maker puts into the mailboxes itself, without waiting for Telegram:
     * whoever comes first, this or {@link #onControlSent}, posts it, and the other one does not.
     */
    static void postV2ControlOnce(long ownerUid, long dialogId, String wire, boolean handedOver) {
        if (wire != null && (!handedOver || newControls.remove(wire) != null)) {
            postV2Control(ownerUid, dialogId, wire, null);
        }
    }

    /**
     * Item 2: Posts a v2 control packet (ANNOUNCE_V2 / VOUCH_V2) to the backup channel.
     */
    static boolean postV2Control(long ownerUid, long dialogId, String wire, List<byte[]> extraRelayKeys) {
        if (ownerUid == 0 || dialogId == 0 || wire == null) {
            return false;
        }
        try {
            ArrayList<BoxSpec> boxes = collectV2ControlBoxes(ownerUid, dialogId, extraRelayKeys, null);
            if (boxes.isEmpty()) {
                return false;
            }
            byte[] env = SpiderCodec.unwrapBytes(wire);
            if (env == null || env.length > SpiderRelayCodec.MAX_ENVELOPE || signerFor(ownerUid, dialogId) == null) {
                return false;
            }
            postToBoxes(ownerUid, dialogId, boxes, SpiderRelayCodec.TYPE_CONTROL, 0, 0, 0, null, env, 0, SpiderKeys.now(), null, 0, 0, controlTag(ownerUid, dialogId, wire));
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /**
     * Persists ONE MEMBERS_V2 / KEYS_V2 packet durably (fsync) into the backup-channel outbox
     * targeting at least one PREVIOUS box already known to recipients (excluding {@code excludeEpochId}).
     * Returns {@code true} ONLY after the outbox file is synced and atomically renamed on disk. That is not yet a
     * delivery: {@link SpiderV2Manager#onRelayTook} hears of it when the server has answered.
     */
    static boolean postV2ControlDurable(long ownerUid, long dialogId, String wire, List<byte[]> extraRelayKeys, byte[] excludeEpochId) {
        if (ownerUid == 0 || dialogId == 0 || wire == null || ApplicationLoader.applicationContext == null) {
            return false;
        }
        try {
            ensureLoaded();
            String tag = controlTag(ownerUid, dialogId, wire);
            synchronized (lock) {
                for (Pending p : outbox) {
                    if (tag.equals(p.tag)) {
                        queue.postRunnable(flush);
                        return true; // it waits here already
                    }
                }
            }
            String excludeHex = excludeEpochId == null ? null : SpiderControl.toHex(excludeEpochId);
            ArrayList<BoxSpec> boxes = collectV2ControlBoxes(ownerUid, dialogId, extraRelayKeys, excludeHex);
            if (boxes.isEmpty()) {
                return false;
            }
            Signer signer = signerFor(ownerUid, dialogId);
            byte[] env = SpiderCodec.unwrapBytes(wire);
            if (signer == null || env == null || env.length > SpiderRelayCodec.MAX_ENVELOPE) {
                return false;
            }
            SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
            item.type = SpiderRelayCodec.TYPE_CONTROL;
            item.flags = 0;
            item.userId = signer.uid;
            item.deviceId = signer.deviceId;
            item.date = SpiderKeys.now();
            item.envelope = env;
            final ArrayList<Pending> posts = new ArrayList<>(boxes.size());
            for (BoxSpec box : boxes) {
                byte[] relayKey = box.relayKey;
                byte[] raw = SpiderRelayCodec.seal(item, relayKey, signer.ed25519Priv);
                raw = SpiderRelayCodec.hide(raw, relayKey, box.itemKey);
                Pending p = new Pending(b64(relayKey), b64(raw), 0L, SpiderKeys.now(), null, 0);
                p.tag = tag;
                posts.add(p);
            }
            if (posts.isEmpty()) {
                return false;
            }
            ensureLoaded();
            synchronized (lock) {
                outbox.addAll(posts);
                while (outbox.size() > MAX_OUTBOX + posts.size()) {
                    dropPending(outbox.remove(0));
                }
            }
            boolean saved = saveSync();
            if (saved) {
                queue.postRunnable(flush);
            }
            return saved;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    private static ArrayList<BoxSpec> collectV2ControlBoxes(long ownerUid, long dialogId,
                                                           List<byte[]> extraRelayKeys, String excludeEpochHex) {
        ArrayList<BoxSpec> boxes = new ArrayList<>();
        HashSet<String> have = new HashSet<>();
        String excludeLabel = excludeEpochHex == null ? null : "v2:" + excludeEpochHex;
        for (BoxSpec b : boxesForDialog(ownerUid, dialogId, 4, KEYS_PER_CHAT)) {
            if (excludeLabel != null && excludeLabel.equals(b.idTag)) {
                continue;
            }
            String hex = SpiderControl.toHex(b.relayKey);
            if (have.add(hex)) {
                boxes.add(b);
            }
        }
        if (extraRelayKeys != null && !extraRelayKeys.isEmpty()) {
            List<BoxSpec> allKnown = boxesForDialog(ownerUid, dialogId, 16, 8);
            for (byte[] extra : extraRelayKeys) {
                if (extra == null) continue;
                String hex = SpiderControl.toHex(extra);
                if (have.contains(hex)) continue;
                for (BoxSpec cand : allKnown) {
                    if (excludeLabel != null && excludeLabel.equals(cand.idTag)) continue;
                    if (SpiderControl.toHex(cand.relayKey).equals(hex)) {
                        boxes.add(cand);
                        have.add(hex);
                        break;
                    }
                }
            }
        }
        return boxes;
    }

    private static void post(long ownerUid, long dialogId, List<SpiderKeys.Key> keys, byte type, int flags, long topicId, int replyTo, byte[] replyWire, String wire, long randomId, long date) {
        post(ownerUid, dialogId, keys, type, flags, topicId, replyTo, replyWire, wire, randomId, date, null, 0);
    }

    private static void post(long ownerUid, long dialogId, List<SpiderKeys.Key> keys, byte type, int flags, long topicId, int replyTo, byte[] replyWire, String wire, long randomId, long date,
                             byte[] objectId, long objectSize) {
        post(ownerUid, dialogId, keys, type, flags, topicId, replyTo, replyWire, SpiderCodec.unwrapBytes(wire), randomId, date, objectId, objectSize);
    }

    private static void post(long ownerUid, long dialogId, List<SpiderKeys.Key> keys, byte type, int flags, long topicId, int replyTo, byte[] replyWire, byte[] envelope, long randomId, long date,
                             byte[] objectId, long objectSize) {
        post(ownerUid, dialogId, keys, type, flags, topicId, replyTo, replyWire, envelope, randomId, date, objectId, objectSize, 0);
    }

    private static void post(long ownerUid, long dialogId, List<SpiderKeys.Key> keys, byte type, int flags, long topicId, int replyTo, byte[] replyWire, byte[] envelope, long randomId, long date,
                             byte[] objectId, long objectSize, int days) {
        ArrayList<BoxSpec> boxes = new ArrayList<>(keys.size());
        for (SpiderKeys.Key k : keys) {
            boxes.add(BoxSpec.fromV1(k));
        }
        postToBoxes(ownerUid, dialogId, boxes, type, flags, topicId, replyTo, replyWire, envelope, randomId, date, objectId, objectSize, days);
    }

    private static void postToBoxes(long ownerUid, long dialogId, List<BoxSpec> boxes, byte type, int flags, long topicId, int replyTo, byte[] replyWire, byte[] envelope, long randomId, long date,
                                    byte[] objectId, long objectSize, int days) {
        postToBoxes(ownerUid, dialogId, boxes, type, flags, topicId, replyTo, replyWire, envelope, randomId, date, objectId, objectSize, days, null);
    }

    private static void postToBoxes(long ownerUid, long dialogId, List<BoxSpec> boxes, byte type, int flags, long topicId, int replyTo, byte[] replyWire, byte[] envelope, long randomId, long date,
                                    byte[] objectId, long objectSize, int days, String tag) {
        Signer signer = signerFor(ownerUid, dialogId);
        if (signer == null || boxes == null || boxes.isEmpty() || envelope == null || envelope.length > SpiderRelayCodec.MAX_ENVELOPE) {
            return;
        }
        SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
        item.type = type;
        item.flags = flags;
        item.userId = signer.uid;
        item.deviceId = signer.deviceId;
        item.date = date;
        item.topicId = topicId;
        item.replyTo = replyTo;
        item.replyWire = replyWire;
        item.objectId = objectId;
        item.objectSize = objectSize;
        item.envelope = envelope;
        // Who wrote, when and where is hidden from the server too: every build since spider.25 reads that form.
        final ArrayList<Pending> posts = new ArrayList<>();
        for (BoxSpec box : boxes) {
            byte[] relayKey = box.relayKey;
            byte[] raw = SpiderRelayCodec.seal(item, relayKey, signer.ed25519Priv);
            raw = SpiderRelayCodec.hide(raw, relayKey, box.itemKey);
            boolean wakes = type == SpiderRelayCodec.TYPE_MESSAGE && item.relayOnly(); // Telegram has no push for it
            Pending p = new Pending(b64(relayKey), b64(raw), randomId, SpiderKeys.now(), wakes ? SpiderRelayCodec.deviceName(item.deviceId, relayKey) : null, days);
            p.tag = tag;
            posts.add(p);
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
                if (p.days > 0) {
                    req.put("ttl", p.days);
                }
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
            if (p.tag != null) {
                onControlTaken(p.tag);
            }
            if (p.randomId != 0) {
                Sealed s = sealed.get(p.randomId);
                if (s != null) {
                    s.delivered = true;
                }
                final Taken t = taken.get(p.randomId);
                if (t != null && !t.delivered) {
                    t.delivered = true;
                    SpiderForward.sent(p.randomId);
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
    private static void register(List<SpiderKeys.ChatRef> dialogs) {
        try {
            String token = org.telegram.messenger.SharedConfig.pushString;
            if (org.telegram.messenger.SharedConfig.pushType != org.telegram.messenger.PushListenerController.PUSH_TYPE_FIREBASE
                    || token == null || !PUSH_TOKEN.matcher(token).matches()) {
                return;
            }
            ArrayList<String> boxes = new ArrayList<>();
            ArrayList<String> devs = new ArrayList<>();
            StringBuilder all = new StringBuilder(token);
            for (SpiderKeys.ChatRef ref : dialogs) {
                Signer signer = signerFor(ref.ownerUid, ref.dialogId);
                if (signer == null) {
                    continue;
                }
                for (BoxSpec box : boxesForDialog(ref.ownerUid, ref.dialogId, LIVE_BOXES, KEYS_PER_CHAT)) {
                    boxes.add(b64(box.relayKey));
                    devs.add(SpiderRelayCodec.deviceName(signer.deviceId, box.relayKey));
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
                    long ownerUid = SpiderKeys.uidOf(s.account);
                    SpiderMarks.mark(ownerUid, s.dialogId, mid);
                    remember(ownerUid, s.wire, new Local(ownerUid, s.account, s.dialogId, mid, true, s.topicId, true, false), s.keyId, ownerUid);
                    scheduleSave();
                    // Tell the mailbox it is the only copy (the same ciphertext: whoever has it skips it).
                    BoxSpec box = activeSendBox(ownerUid, s.dialogId, s.keyId != 0 ? SpiderKeys.byId(ownerUid, s.keyId) : null);
                    if (box != null) {
                        postToBoxes(ownerUid, s.dialogId, Collections.singletonList(box), SpiderRelayCodec.TYPE_MESSAGE, SpiderRelayCodec.FLAG_RELAY_ONLY,
                                s.topicId, s.replyTo, null, SpiderCodec.unwrapBytes(s.wire), 0, s.time, null, 0, 0);
                    }
                } catch (Throwable ex) {
                    FileLog.e(ex);
                }
            });
        }
    }

    // ---- receiving --------------------------------------------------------------------------------

    private static final int MAX_CHAIN_HOPS = 8;

    /**
     * Polls the mailboxes of these chats (supporting both v2 epochs and v1 keys).
     * Item 2: performs bounded chain-hopping so if a KEYS_V2 arrives in box N and installs epoch N+1,
     * box N+1 is polled in the very same sweep before markSynced() runs.
     */
    private static boolean poll(List<SpiderKeys.ChatRef> dialogs, boolean withOldKeys, boolean onlyNewest) throws Exception {
        HashSet<String> polledBoxHex = new HashSet<>();
        boolean more = false;
        long now = SpiderKeys.now();
        for (int hop = 0; hop < MAX_CHAIN_HOPS; hop++) {
            ArrayList<SpiderKeys.ChatRef> boxRefs = new ArrayList<>();
            ArrayList<BoxSpec> boxSpecs = new ArrayList<>();
            for (SpiderKeys.ChatRef ref : dialogs) {
                if (signerFor(ref.ownerUid, ref.dialogId) == null) {
                    continue;
                }
                List<BoxSpec> allBoxes = boxesForDialog(ref.ownerUid, ref.dialogId,
                        withOldKeys ? LIVE_BOXES : KEYS_PER_CHAT, KEYS_PER_CHAT);
                for (int i = 0; i < allBoxes.size(); i++) {
                    BoxSpec bs = allBoxes.get(i);
                    // On hop 0: read older boxes periodically or right after a change; on subsequent hops only newly installed v2 boxes
                    if (hop == 0 && i > 0 && (onlyNewest || (!withOldKeys && !bs.isV2 && now - allBoxes.get(0).createdAt > 24 * 3600))) {
                        continue;
                    }
                    String keyHex = ref.ownerUid + ":" + SpiderControl.toHex(bs.relayKey);
                    if (polledBoxHex.add(keyHex)) {
                        boxRefs.add(ref);
                        boxSpecs.add(bs);
                    }
                }
            }
            if (boxSpecs.isEmpty()) {
                break;
            }
            for (int from = 0; from < boxSpecs.size(); from += MAX_BOXES) {
                int to = Math.min(boxSpecs.size(), from + MAX_BOXES);
                JSONArray boxes = new JSONArray();
                for (int i = from; i < to; i++) {
                    JSONObject b = new JSONObject();
                    b.put("k", b64(boxSpecs.get(i).relayKey));
                    b.put("after", cursor(boxRefs.get(i).ownerUid, boxSpecs.get(i).relayKey));
                    boxes.put(b);
                }
                JSONObject req = new JSONObject();
                req.put("op", "poll");
                req.put("boxes", boxes);
                JSONObject answer = call(req);
                if (answer == null && SpiderE2E.isOn()) {
                    SpiderE2E.log("note: no answer about the mailboxes: " + lastError); // test branch
                }
                JSONArray got = answer == null ? null : answer.optJSONArray("boxes");
                if (got == null || got.length() < to - from) {
                    throw new java.io.IOException("the mailboxes were not read"); // not the same as empty ones
                }
                more |= answer.optBoolean("more");
                for (int i = from; i < to; i++) {
                    JSONObject b = got.optJSONObject(i - from);
                    if (b != null) {
                        SpiderKeys.ChatRef ref = boxRefs.get(i);
                        onBox(ref.ownerUid, ref.dialogId, boxSpecs.get(i), b);
                    }
                }
            }
        }
        return more;
    }

    /** Item 3: immediate single-dialog mailbox search (with old boxes & chain-hopping) before sending NEED_EPOCH. */
    /** Test branch only. */
    static String lastErrorForTest() {
        return lastError;
    }

    /** Test branch only. */
    static String debugStateForTest(long ownerUid, long dialogId) {
        long nowMs = System.currentTimeMillis();
        SpiderKeys.ChatRef open = SpidergramUi.openChatRef();
        StringBuilder sb = new StringBuilder();
        sb.append("bg=").append(ApplicationLoader.mainInterfacePaused)
                .append(" open=").append(open == null ? "null" : (open.ownerUid + ":" + open.dialogId))
                .append(" down=").append(telegramDown(0))
                .append(" agoPoll=").append(nowMs - lastPollMs)
                .append(" agoSweep=").append(nowMs - lastSweepMs)
                .append(" polls=").append(pollCount)
                .append(" err=").append(lastError);
        synchronized (lock) {
            sb.append(" wait=").append(waiting.size())
                    .append(" def=").append(deferred.size())
                    .append(" out=").append(outbox.size());
        }
        sb.append(" boxes=[");
        List<BoxSpec> boxes = boxesForDialog(ownerUid, dialogId, 4, 4);
        for (int i = 0; i < boxes.size(); i++) {
            BoxSpec b = boxes.get(i);
            if (i > 0) sb.append(',');
            String hex = SpiderControl.toHex(b.relayKey);
            sb.append(b.isV2 ? "v2:" : "v1:").append(hex.substring(0, Math.min(8, hex.length())))
                    .append("@").append(cursor(ownerUid, b.relayKey));
        }
        sb.append(']');
        return sb.toString();
    }

    static void pollDialogForKeys(long ownerUid, long dialogId) {
        if (ownerUid == 0 || dialogId == 0) {
            return;
        }
        try {
            ensureLoaded();
            List<SpiderKeys.ChatRef> chat = Collections.singletonList(new SpiderKeys.ChatRef(ownerUid, dialogId));
            long from = android.os.SystemClock.elapsedRealtime();
            try {
                poll(chat, true, false);
            } catch (java.io.IOException e) {
                if (android.os.SystemClock.elapsedRealtime() - from > 2000) {
                    throw e; // there is no network: the next usual reading will find it
                }
                poll(chat, true, false); // the connection broke off; reading changes nothing on the server
            }
            processWaiting();
        } catch (Throwable e) {
            if (SpiderE2E.isOn()) {
                SpiderE2E.log("note: the mailbox of " + dialogId + " was not read: " + e); // test branch
            }
            FileLog.e(e);
        }
    }

    private static void onBox(long ownerUid, long dialogId, BoxSpec boxSpec, JSONObject box) {
        byte[] relayKey = boxSpec.relayKey;
        onLive(ownerUid, dialogId, boxSpec, box.optJSONArray("live"));
        long last = box.optLong("last");
        long cursor = cursor(ownerUid, relayKey);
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
                boolean sealed = SpiderRelayCodec.isHidden(raw);
                if (sealed) {
                    raw = SpiderRelayCodec.unhide(raw, relayKey, boxSpec.itemKey);
                }
                if (raw != null && !onItem(ownerUid, dialogId, relayKey, raw, firstRead, sealed)) {
                    // The box is read once, in order: what cannot be read yet is kept here.
                    if (SpiderE2E.isOn()) {
                        SpiderE2E.log("note: a letter has to wait in " + dialogId); // test branch
                    }
                    keepWaiting(ownerUid, dialogId, relayKey, raw, sealed);
                    scheduleSave();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            cursor = Math.max(cursor, seq);
        }
        cursor = Math.max(cursor, box.optLong("upto")); // some of it has expired on the server: nothing is left up to here
        setCursor(ownerUid, relayKey, cursor);
    }

    /** What cannot be read yet is tried again later, see {@link #processWaiting}. */
    private static void keepWaiting(long ownerUid, long dialogId, byte[] relayKey, byte[] raw, boolean sealed) {
        SpiderRelayCodec.Item item = SpiderRelayCodec.parse(raw);
        boolean early = item != null && (item.type == SpiderRelayCodec.TYPE_EDIT || item.type == SpiderRelayCodec.TYPE_REACTION);
        boolean undecided = early || item != null && (item.type != SpiderRelayCodec.TYPE_CONTROL || SpiderV2Manager.isUserOut(ownerUid, dialogId, item.userId))
                && (SpiderV2Manager.isV2Chat(ownerUid, dialogId) || SpiderV2Manager.isUserInDoubt(ownerUid, dialogId, item.userId))
                && !SpiderAuto.isTrusted(ownerUid, dialogId, item.userId, item.deviceId);
        Deferred d = new Deferred(ownerUid, dialogId, relayKey, raw, SpiderKeys.now() + (undecided ? UNDECIDED_TTL : WAITING_TTL), sealed);
        d.undecided = undecided ? item.userId + ":" + item.deviceId : null;
        d.stored();
        synchronized (lock) {
            for (Deferred w : waiting) {
                if (w.ownerUid == ownerUid && w.dialogId == dialogId && Arrays.equals(w.raw, raw)) {
                    return; // two readings of the same box at once
                }
            }
            waiting.add(d);
            if (undecided) {
                // Whoever has sent the most gives way first: one device does not push out what others sent.
                HashMap<String, Integer> count = new HashMap<>();
                int all = 0;
                String most = d.undecided;
                for (Deferred w : waiting) {
                    if (w.undecided != null && w.ownerUid == ownerUid && w.dialogId == dialogId) {
                        all++;
                        Integer n = count.get(w.undecided);
                        count.put(w.undecided, n = n == null ? 1 : n + 1);
                        if (n > count.get(most)) {
                            most = w.undecided;
                        }
                    }
                }
                if (all > MAX_UNDECIDED) {
                    for (int i = 0; i < waiting.size(); i++) {
                        Deferred w = waiting.get(i);
                        if (most.equals(w.undecided) && w.ownerUid == ownerUid && w.dialogId == dialogId) {
                            waiting.remove(i);
                            break;
                        }
                    }
                }
            }
            while (waiting.size() > MAX_WAITING) {
                int at = 0;
                for (int i = 0; i < waiting.size(); i++) {
                    if (waiting.get(i).undecided != null) {
                        at = i;
                        break;
                    }
                }
                waiting.remove(at);
            }
        }
    }

    /** Test branch: letters of undecided devices kept for this chat. */
    static int undecidedForTest(long ownerUid, long dialogId) {
        int n = 0;
        synchronized (lock) {
            for (Deferred w : waiting) {
                if (w.undecided != null && w.ownerUid == ownerUid && w.dialogId == dialogId) {
                    n++;
                }
            }
        }
        return n;
    }

    /** Test branch. */
    static String waitingForTest(long ownerUid, long dialogId) {
        StringBuilder sb = new StringBuilder();
        ArrayList<Deferred> all;
        synchronized (lock) {
            all = new ArrayList<>(waiting);
        }
        for (Deferred w : all) {
            SpiderRelayCodec.Item item = w.ownerUid == ownerUid && w.dialogId == dialogId ? SpiderRelayCodec.parse(w.raw) : null;
            if (item != null) {
                sb.append(" [type ").append(item.type).append(" of ").append(item.userId).append(" about ").append(w.about).append(", ").append(w.undecided);
                if (item.type == SpiderRelayCodec.TYPE_MESSAGE) {
                    SpiderV2Engine.RecvResult r = SpiderV2Manager.receiveSingle(ownerUid, dialogId, SpiderCodec.CONTEXT_MESSAGE, SpiderCodec.wrapBytes(item.envelope), item.userId, true, item.date, null);
                    sb.append(' ').append(r == null ? null : r.status);
                }
                sb.append(']');
            }
        }
        return sb.toString();
    }

    /** Somebody has decided about a device: what it sent is looked at now. */
    static void onDeviceDecided() {
        queue.postRunnable(() -> {
            try {
                ensureLoaded();
                processWaiting();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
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
                if (d.due <= now || onItemNow(d.ownerUid, d.dialogId, d.relayKey, d.raw, false, d.sealed)) {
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
                if (!onItemNow(d.ownerUid, d.dialogId, d.relayKey, d.raw, false, d.sealed)) {
                    keepWaiting(d.ownerUid, d.dialogId, d.relayKey, d.raw, d.sealed);
                    scheduleSave();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    /** False if the item cannot be read yet and has to be tried again later. */
    private static boolean onItem(long ownerUid, long dialogId, byte[] relayKey, byte[] raw, boolean firstRead, boolean sealed) {
        SpiderRelayCodec.Item item = SpiderRelayCodec.parse(raw);
        if (item == null || item.type != SpiderRelayCodec.TYPE_MESSAGE || item.relayOnly() || telegramGone()) {
            return onItemNow(ownerUid, dialogId, relayKey, raw, firstRead, sealed);
        }
        long now = SpiderKeys.now();
        boolean connecting = telegramDown();
        if (connecting || item.date > now - TELEGRAM_GRACE && !firstRead) {
            // Telegram works (or is connecting) and has this one too: give its copy a moment, so nothing flickers.
            synchronized (lock) {
                deferred.add(new Deferred(ownerUid, dialogId, relayKey, raw, Math.max(item.date + TELEGRAM_GRACE, connecting ? now + SETTLE_MS / 1000 + 1 : 0), sealed));
            }
            scheduleSave();
            return true;
        }
        return onItemNow(ownerUid, dialogId, relayKey, raw, firstRead, sealed);
    }

    /**
     * An admin's device that this phone does not know yet has sent a key. Every device says hello in the mailbox of
     * each new key, mostly right after it was made: the beginning of the mailbox is read once more to see
     * whether this one did ({@link SpiderAuto#onProof}).
     */
    static void lookForProofs(final long ownerUid, final long dialogId) {
        queue.postRunnable(() -> {
            try {
                List<SpiderKeys.Key> keys = SpiderKeys.keys(ownerUid, dialogId);
                for (int i = 0; i < keys.size() && i < KEYS_PER_CHAT; i++) {
                    byte[] relayKey = SpiderRelayCodec.relayKey(keys.get(i).secret);
                    byte[] itemKey = SpiderRelayCodec.itemKey(keys.get(i).secret);
                    JSONObject answer = call(new JSONObject().put("op", "poll")
                            .put("boxes", new JSONArray().put(new JSONObject().put("k", b64(relayKey)).put("after", 0))));
                    JSONArray boxes = answer == null ? null : answer.optJSONArray("boxes");
                    JSONObject box = boxes == null ? null : boxes.optJSONObject(0);
                    JSONArray items = box == null ? null : box.optJSONArray("items");
                    for (int j = 0; items != null && j < items.length(); j++) {
                        JSONObject it = items.optJSONObject(j);
                        byte[] raw = it == null ? null : Base64.decode(it.optString("d"), Base64.NO_WRAP);
                        raw = SpiderRelayCodec.isHidden(raw) ? SpiderRelayCodec.unhide(raw, relayKey, itemKey) : null;
                        SpiderRelayCodec.Item item = raw == null ? null : SpiderRelayCodec.parse(raw);
                        if (item != null && item.type == SpiderRelayCodec.TYPE_HELLO) {
                            onItemNow(ownerUid, dialogId, relayKey, raw, false, true);
                        }
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e); // no mailbox: the person is asked
            }
        });
    }

    /** The chat key this mailbox belongs to (0 if it is gone). */
    private static int keyIdOfBox(long ownerUid, long dialogId, byte[] relayKey) {
        for (SpiderKeys.Key key : SpiderKeys.keys(ownerUid, dialogId)) {
            if (java.util.Arrays.equals(SpiderRelayCodec.relayKey(key.secret), relayKey)) {
                return key.keyId;
            }
        }
        return 0;
    }

    private static boolean onItemNow(long ownerUid, long dialogId, byte[] relayKey, byte[] raw, boolean firstRead, boolean sealed) {
        SpiderRelayCodec.Item item = SpiderRelayCodec.parse(raw);
        SpiderAuto.Self self = SpiderAuto.self(ownerUid, dialogId);
        if (item == null || self == null) {
            return true;
        }
        boolean mine = item.userId == self.uid;
        if (mine && item.deviceId == self.identity.bundle.deviceId) {
            return true; // posted by this very device
        }
        if (item.type != SpiderRelayCodec.TYPE_CONTROL && SpiderV2Manager.isUserInDoubt(ownerUid, dialogId, item.userId)) {
            return false; // the server is being asked whether they are still in the group
        }
        if (item.type == SpiderRelayCodec.TYPE_CONTROL && SpiderV2Manager.isUserOut(ownerUid, dialogId, item.userId)) {
            return false; // Telegram's word that they are back may still be on its way
        }
        if (SpiderAuto.isRejectedOrRemoved(ownerUid, dialogId, item.userId, item.deviceId)) {
            return true; // rejected device or removed member must not act via old mailbox keys
        }
        boolean v2Chat = SpiderV2Manager.isV2Chat(ownerUid, dialogId);
        byte[] signingKey = SpiderAuto.signingKey(ownerUid, dialogId, item.userId, item.deviceId);
        if (signingKey == null) {
            return !v2Chat && !item.relayOnly(); // a device not met in the key exchange yet
        }
        if (!SpiderRelayCodec.verify(raw, relayKey, signingKey)) {
            return true;
        }
        if (sealed && item.type == SpiderRelayCodec.TYPE_HELLO) {
            // Signed by the device and sealed with the chat's secret: it holds this key.
            int keyId = keyIdOfBox(ownerUid, dialogId, relayKey);
            if (keyId != 0) {
                SpiderAuto.onProof(ownerUid, dialogId, keyId, item.userId, item.deviceId);
            }
        }
        if (item.type != SpiderRelayCodec.TYPE_CONTROL && !SpiderAuto.isTrusted(ownerUid, dialogId, item.userId, item.deviceId)) {
            return !v2Chat && !item.relayOnly(); // untrusted device: wait until approved before showing messages or applying changes
        }
        if (item.type == SpiderRelayCodec.TYPE_DELETE) {
            onDeleteItem(ownerUid, self.account, dialogId, item);
            return true;
        }
        if (item.type == SpiderRelayCodec.TYPE_ACK) {
            return true; // «the phone has it» is not a tick: the second one means that a person has seen it
        }
        if (item.type == SpiderRelayCodec.TYPE_HELLO) {
            SpiderCaps.note(ownerUid, dialogId, item.userId, item.deviceId, item.envelope[0]);
            return true;
        }
        if (item.type == SpiderRelayCodec.TYPE_READ) {
            if (item.contentRead()) {
                onListenedItem(ownerUid, dialogId, item);
            } else if (mine) {
                onReadElsewhere(ownerUid, dialogId, item);
            } else {
                onReadItem(ownerUid, self.account, dialogId, item);
            }
            return true;
        }
        if (item.type == SpiderRelayCodec.TYPE_EDIT || item.type == SpiderRelayCodec.TYPE_REACTION) {
            return onChangeItem(ownerUid, self.account, dialogId, item);
        }
        if (item.type == SpiderRelayCodec.TYPE_BOARD) {
            SpiderBoards.onLetter(ownerUid, self.account, dialogId, item);
            return true;
        }
        String wire = SpiderCodec.wrapBytes(item.envelope);
        String id = SpiderRelayCodec.wireId(wire);
        String sid = scoped(ownerUid, id);
        boolean relayOnly = item.relayOnly();
        if (item.type == SpiderRelayCodec.TYPE_MESSAGE && isOutdated(ownerUid, dialogId, id, item.userId)) {
            markHandled(ownerUid, id);
            return true; // a newer version of it is here, or its author took it back
        }
        synchronized (lock) {
            if (item.type == SpiderRelayCodec.TYPE_CONTROL && takingIn.contains(sid)) {
                return false; // nobody knows yet whether the other thread can write it down: look again later
            }
            if (seen.containsKey(scoped(ownerUid, rootOf(id))) || handled.containsKey(sid) || locals.containsKey(sid)) {
                return true;
            }
            if (item.type == SpiderRelayCodec.TYPE_CONTROL) {
                takingIn.add(sid);
            }
        }
        int kind = SpiderCodec.kind(wire);
        if (item.type == SpiderRelayCodec.TYPE_CONTROL) {
            if (SpiderE2E.isOn()) {
                SpiderE2E.log("note: a control letter of kind " + kind + " in " + dialogId); // test branch
            }
            markHandled(ownerUid, id);
            if (kind == SpiderCodec.CONTROL) {
                try {
                    SpiderAuto.onRelayControl(ownerUid, dialogId, item.userId, wire, item.date, relayKey);
                } catch (RuntimeException e) {
                    // It could not be written down. The box is read once, so it waits here for another try.
                    FileLog.e(e);
                    synchronized (lock) {
                        handled.remove(sid);
                    }
                    return false;
                } finally {
                    synchronized (lock) {
                        takingIn.remove(sid);
                    }
                }
            } else {
                synchronized (lock) {
                    takingIn.remove(sid);
                }
            }
            return true;
        }
        if (kind != SpiderCodec.VERSION && kind != SpiderV2Codec.VERSION_MSG_V2) {
            markHandled(ownerUid, id);
            return true;
        }
        long now = SpiderKeys.now();
        if (!relayOnly && !telegramGone() && (firstRead || item.date < now - FRESH)) {
            // Also went to Telegram, and Telegram is here: its copy is (or will be) in the history.
            // Not marked handled: a later copy of it that says "mailbox only" must still get through.
            return true;
        }
        Spidergram.Body body = null;
        SpiderMedia.Descriptor media = null;
        boolean oldFormat = false;
        if (kind == SpiderV2Codec.VERSION_MSG_V2 || v2Chat) {
            SpiderV2Engine.RecvResult v2Res = Spidergram.openRelayV2(ownerUid, dialogId, item.userId, wire, item.date, false);
            if (v2Res == null || v2Res.body == null) {
                return !relayOnly; // epoch key may arrive later: retry from waiting queue
            }
            oldFormat = !v2Res.trustedLock; // sealed the older way after this chat has moved to the new one
            if (v2Res.isMedia) {
                media = SpiderMedia.Descriptor.unpack(v2Res.body);
                if (media != null) {
                    SpiderParts.accept(media, ownerUid, dialogId, v2Res.senderUserId > 0 ? v2Res.senderUserId : item.userId);
                }
            } else {
                body = Spidergram.Body.unpack(v2Res.body);
            }
            if (body == null && media == null) {
                return true;
            }
            if (media != null && media.hasFile() && (item.objectId == null || item.objectSize != media.cipherSize)) {
                return true;
            }
        } else {
            body = Spidergram.openRelay(ownerUid, dialogId, item.userId, wire, item.date);
            if (body == null) {
                media = Spidergram.openRelayMedia(ownerUid, dialogId, item.userId, wire, item.date);
                if (media == null) {
                    return Spidergram.keyOfWire(ownerUid, wire) != null || !relayOnly; // no key yet: again after the key exchange
                }
                if (media.hasFile() && (item.objectId == null || item.objectSize != media.cipherSize)) {
                    // The file is only on Telegram: its Telegram copy shows it.
                    return true;
                }
            }
        }
        markHandled(ownerUid, id);
        noteActivity();
        // What was already here when this phone got the key is history, not news.
        boolean news = !firstRead || item.date > now - 24 * 3600;
        boolean shown = showLocal(ownerUid, self.account, dialogId, item, body, media, wire, id, mine, relayOnly, news, oldFormat);
        SpiderExtras extras = body != null ? body.extras : media.extras;
        if (shown && extras != null && extras.later != null) {
            replaceOlder(ownerUid, self.account, dialogId, item.userId, id, extras.later.before);
        }
        return true;
    }

    // ---- unread, seen, and the second tick ----------------------------------------------------------

    /** Unread mailbox messages: "ownerUid:dialogId" -> topic (0 in a chat without topics) -> how many. Replaced as a whole. */
    private static volatile Map<String, Map<Long, Integer>> unread = Collections.emptyMap();
    private static final HashMap<String, Integer> unreadAccounts = new HashMap<>();
    /** Messages seen on the screen whose senders have not been told yet, by "ownerUid:keyId". */
    private static final HashMap<String, ArrayList<String>> seenIds = new HashMap<>();
    /** The same for those seen in ghost mode: their senders are told when {@link SpiderGhost} says so. */
    private static final LinkedHashMap<String, ArrayList<String>> seenSecretly = new LinkedHashMap<String, ArrayList<String>>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, ArrayList<String>> eldest) {
            return size() > 300;
        }
    };
    private static final int MAX_IDS = 200;
    private static final int MAX_SECRET_IDS = 1000;
    private static final int READ_DAYS = 30;
    private static final Runnable flushSeenSoon = () -> {
        try {
            flushSeen();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    };

    /** Caller holds the lock. */
    private static void countUnread() {
        HashMap<String, Map<Long, Integer>> next = new HashMap<>();
        for (Local l : locals.values()) {
            if (!l.unread) {
                continue;
            }
            String ck = SpiderKeys.chatKey(l.ownerUid, l.dialogId);
            Map<Long, Integer> topics = next.get(ck);
            if (topics == null) {
                next.put(ck, topics = new HashMap<>());
            }
            Integer n = topics.get(l.topicId);
            topics.put(l.topicId, n == null ? 1 : n + 1);
            unreadAccounts.put(ck, l.account);
        }
        Map<String, Map<Long, Integer>> before = unread;
        unread = next;
        HashSet<String> changed = new HashSet<>(before.keySet());
        changed.addAll(next.keySet());
        for (final String ck : changed) {
            final Integer account = unreadAccounts.get(ck);
            if (account != null && before.containsKey(ck) != next.containsKey(ck)) {
                int at = ck.indexOf(':');
                if (at > 0) {
                    final long dialogId = Long.parseLong(ck.substring(at + 1));
                    queue.postRunnable(() -> MessagesStorage.getInstance(account).updateSpiderUnread(dialogId));
                }
            }
        }
    }

    /** The chats with unread messages that Telegram knows nothing about, for one account. */
    public static ArrayList<Long> unreadDialogs(int account) {
        long uid = SpiderKeys.uidOf(account);
        ArrayList<Long> out = new ArrayList<>();
        if (uid == 0) {
            return out;
        }
        String prefix = uid + ":";
        for (String ck : unread.keySet()) {
            if (ck.startsWith(prefix)) {
                out.add(Long.parseLong(ck.substring(prefix.length())));
            }
        }
        return out;
    }

    /** Newest first. The phone's own ids, for messages that Telegram does not have, count down. */
    static int newerFirst(int dateA, int idA, int dateB, int idB) {
        if (dateA != dateB) {
            return Integer.compare(dateB, dateA);
        }
        if (idA < 0 && idB < 0) {
            return Integer.compare(idA, idB);
        }
        if (idA < 0 != idB < 0) {
            return idA < 0 ? -1 : 1;
        }
        return Integer.compare(idB, idA);
    }

    /**
     * Unread messages of this chat that Telegram knows nothing about (its own counter does not
     * include them); in all topics if topicId is 0.
     */
    public static int unreadCount(int account, long dialogId, long topicId) {
        Map<String, Map<Long, Integer>> all = unread;
        if (all.isEmpty()) {
            return 0;
        }
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0) {
            return 0;
        }
        Map<Long, Integer> topics = all.get(SpiderKeys.chatKey(uid, dialogId));
        if (topics == null) {
            return 0;
        }
        if (topicId != 0) {
            Integer n = topics.get(topicId);
            return n == null ? 0 : n;
        }
        int sum = 0;
        for (Integer n : topics.values()) {
            sum += n;
        }
        return sum;
    }

    private static void unreadChanged(final int account) {
        if (account < 0) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.topicsDidLoaded, 0L, false);
        });
    }

    /** The oldest unread message of the mailbox in this chat (and topic, if not 0): its id here, or 0. */
    public static int firstUnread(int account, long dialogId, long topicId) {
        if (unreadCount(account, dialogId, topicId) == 0) {
            return 0;
        }
        long uid = SpiderKeys.uidOf(account);
        synchronized (lock) {
            Local first = null;
            for (Local l : locals.values()) {
                if (l.unread && l.ownerUid == uid && l.dialogId == dialogId && (topicId == 0 || l.topicId == topicId)
                        && (first == null || l.date < first.date || l.date == first.date && l.msgId > first.msgId)) {
                    first = l;
                }
            }
            return first == null ? 0 : first.msgId;
        }
    }

    /**
     * ChatActivity (UI thread): somebody is looking at this message of the mailbox. As everywhere in
     * Telegram, what is older in its chat (or topic) counts as read too. True if it was drawn as unread.
     */
    public static boolean onSeen(MessageObject message) {
        if (message == null || message.messageOwner == null || message.isOut() || message.getId() >= 0) {
            return false;
        }
        boolean drawnUnread = message.isUnread();
        message.setIsRead();
        // Whether it is unread is known here: reading the chat on Telegram also ticks off what has no Telegram id.
        int account = message.currentAccount;
        long ownerUid = SpiderKeys.uidOf(account);
        long dialogId = message.getDialogId();
        if (unreadCount(account, dialogId, 0) == 0) {
            return drawnUnread;
        }
        Local seen;
        synchronized (lock) {
            String id = localWire.get(msgKey(ownerUid, dialogId, message.getId()));
            seen = id == null ? null : locals.get(scoped(ownerUid, id));
        }
        if (seen != null && seen.unread) {
            markSeen(account, ownerUid, dialogId, seen.topicId, message.messageOwner.date);
        }
        return drawnUnread;
    }

    /** MessagesController.markDialogAsRead: everything in this chat (or topic, if not 0) is read now. */
    public static void onChatRead(int account, long dialogId, long topicId) {
        if (unreadCount(account, dialogId, topicId) != 0) {
            markSeen(account, SpiderKeys.uidOf(account), dialogId, topicId, Long.MAX_VALUE);
        }
    }

    private static void markSeen(int acc, final long ownerUid, final long dialogId, long topicId, long upTo) {
        try {
            final ArrayList<Integer> ids = new ArrayList<>();
            int account = acc;
            List<SpiderKeys.Key> keys = SpiderKeys.keys(ownerUid, dialogId);
            final HashMap<String, ArrayList<String>> notes = SpiderGhost.hidesReading(acc, dialogId) ? seenSecretly : seenIds;
            synchronized (lock) {
                for (Map.Entry<String, Local> e : locals.entrySet()) {
                    Local l = e.getValue();
                    if (!l.unread || l.ownerUid != ownerUid || l.dialogId != dialogId || topicId != 0 && l.topicId != topicId || l.date > upTo) {
                        continue;
                    }
                    l.unread = false;
                    ids.add(l.msgId);
                    account = l.account;
                    // Telegram tells the sender itself about messages it has too, once it can.
                    int keyId = l.keyId != 0 ? l.keyId : keys.isEmpty() ? 0 : keys.get(0).keyId;
                    boolean hasBox = keyId != 0 || SpiderV2Manager.hasLiveV2Epochs(ownerUid, dialogId);
                    if (hasBox && (l.relayOnly || telegramDown(l.account))) {
                        String sk = keyId != 0 ? (ownerUid + ":" + keyId) : (ownerUid + ":d:" + dialogId);
                        ArrayList<String> seen = notes.get(sk);
                        if (seen == null) {
                            notes.put(sk, seen = new ArrayList<>());
                        }
                        int colon = e.getKey().indexOf(':');
                        seen.add(colon > 0 ? e.getKey().substring(colon + 1) : e.getKey());
                        if (notes == seenSecretly && seen.size() > MAX_SECRET_IDS) {
                            seen.remove(0);
                        }
                    }
                }
                if (ids.isEmpty()) {
                    return;
                }
                countUnread();
            }
            scheduleSave();
            markInDatabase(account, dialogId, ids, false);
            SpiderPush.silence(account, dialogId, ids);
            unreadChanged(account);
            queue.cancelRunnable(flushSeenSoon);
            queue.postRunnable(flushSeenSoon, 700); // a screenful at once
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Whether messages of this chat were seen here in ghost mode and their senders do not know. */
    static boolean hasSecretSeen(long ownerUid, long dialogId) {
        if (ownerUid == 0 || !SpiderKeys.hasAny()) {
            return false;
        }
        return !secretSeen(ownerUid, dialogId).isEmpty();
    }

    /** The entries of {@link #seenSecretly} that belong to this chat. */
    private static ArrayList<String> secretSeen(long ownerUid, long dialogId) {
        ensureLoaded();
        ArrayList<String> out;
        synchronized (lock) {
            out = new ArrayList<>(seenSecretly.keySet());
        }
        String prefix = ownerUid + ":";
        for (Iterator<String> it = out.iterator(); it.hasNext(); ) {
            String k = it.next();
            if (!k.startsWith(prefix)) {
                it.remove();
                continue;
            }
            String rest = k.substring(prefix.length());
            if (rest.startsWith("d:")) {
                if (Long.parseLong(rest.substring(2)) != dialogId) {
                    it.remove();
                }
            } else {
                SpiderKeys.Key key = SpiderKeys.byId(ownerUid, Integer.parseInt(rest));
                if (key == null || key.dialogId != dialogId) {
                    it.remove();
                }
            }
        }
        return out;
    }

    /** SpiderGhost: the senders are told after all. */
    static void tellSeen(long ownerUid, long dialogId) {
        if (!hasSecretSeen(ownerUid, dialogId)) {
            return;
        }
        ArrayList<String> mine = secretSeen(ownerUid, dialogId);
        synchronized (lock) {
            for (String k : mine) {
                ArrayList<String> now = seenSecretly.remove(k), seen = seenIds.get(k);
                if (now == null) {
                    continue;
                }
                if (seen == null) {
                    seenIds.put(k, now);
                } else {
                    seen.addAll(now);
                }
            }
        }
        scheduleSave();
        queue.cancelRunnable(flushSeenSoon);
        queue.postRunnable(flushSeenSoon, 100);
    }

    private static void flushSeen() {
        HashMap<String, ArrayList<String>> todo;
        synchronized (lock) {
            if (seenIds.isEmpty()) {
                return;
            }
            todo = new HashMap<>(seenIds);
            seenIds.clear();
        }
        scheduleSave();
        for (Map.Entry<String, ArrayList<String>> e : todo.entrySet()) {
            String k = e.getKey();
            int colon = k.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            long ownerUid = Long.parseLong(k.substring(0, colon));
            String rest = k.substring(colon + 1);
            long dlgId;
            BoxSpec box;
            if (rest.startsWith("d:")) {
                dlgId = Long.parseLong(rest.substring(2));
                box = activeSendBox(ownerUid, dlgId, null);
            } else {
                int keyId = Integer.parseInt(rest);
                SpiderKeys.Key key = SpiderKeys.byId(ownerUid, keyId);
                if (key == null) {
                    continue;
                }
                dlgId = key.dialogId;
                box = BoxSpec.fromV1(key);
            }
            if (box == null) {
                continue;
            }
            ArrayList<String> ids = e.getValue();
            for (int from = 0; from < ids.size(); from += MAX_IDS) {
                byte[] wires = wireIds(ids.subList(from, Math.min(ids.size(), from + MAX_IDS)));
                postToBoxes(ownerUid, dlgId, Collections.singletonList(box), SpiderRelayCodec.TYPE_READ, SpiderRelayCodec.FLAG_RELAY_ONLY,
                        0, 0, null, wires, 0, SpiderKeys.now(), null, 0, READ_DAYS);
            }
        }
    }

    private static byte[] wireIds(List<String> ids) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String id : ids) {
            byte[] b = fromHex(id);
            out.write(b, 0, b.length);
        }
        return out.toByteArray();
    }

    /** This person has seen messages on another phone of theirs: they are not news here any more. */
    private static void onReadElsewhere(final long ownerUid, final long dialogId, SpiderRelayCodec.Item item) {
        int size = SpiderRelayCodec.WIRE_ID_BYTES;
        final ArrayList<Integer> ids = new ArrayList<>();
        int account = -1;
        synchronized (lock) {
            for (int at = 0; at + size <= item.envelope.length; at += size) {
                Local l = locals.get(scoped(ownerUid, rootOf(SpiderControl.toHex(SpiderCodec.slice(item.envelope, at, size)))));
                if (l != null && l.ownerUid == ownerUid && l.dialogId == dialogId && l.unread) {
                    l.unread = false;
                    ids.add(l.msgId);
                    account = l.account;
                }
            }
            if (ids.isEmpty()) {
                return;
            }
            countUnread();
        }
        scheduleSave();
        markInDatabase(account, dialogId, ids, false);
        SpiderPush.silence(account, dialogId, ids);
        unreadChanged(account);
        AndroidUtilities.runOnUIThread(() -> SpidergramUi.showRead(ownerUid, dialogId, ids));
    }

    /** Somebody has seen messages: ours among them get the second tick. */
    private static void onReadItem(final long ownerUid, final int account, final long dialogId, SpiderRelayCodec.Item item) {
        int size = SpiderRelayCodec.WIRE_ID_BYTES;
        final ArrayList<Integer> ids = new ArrayList<>();
        ArrayList<Integer> telegram = new ArrayList<>();
        synchronized (lock) {
            for (int at = 0; at + size <= item.envelope.length; at += size) {
                String id = rootOf(SpiderControl.toHex(SpiderCodec.slice(item.envelope, at, size)));
                String sid = scoped(ownerUid, id);
                Local l = locals.get(sid);
                if (l != null) {
                    if (l.ownerUid == ownerUid && l.dialogId == dialogId && l.mine) {
                        if (l.readers == null) {
                            l.readers = new TreeMap<>();
                        }
                        if (!l.readers.containsKey(item.userId)) {
                            l.readers.put(item.userId, item.date);
                        }
                        ids.add(l.msgId);
                    }
                } else {
                    Seen tg = SpiderRelay.seen.get(sid);
                    if (tg != null && tg.msgId > 0 && (tg.dialogId == dialogId || tg.dialogId == 0)) {
                        telegram.add(tg.msgId);
                    }
                }
            }
        }
        noteActivity();
        if (!telegram.isEmpty()) {
            // A message that is on Telegram, seen by somebody who cannot reach Telegram.
            readOnTelegram(account, dialogId, telegram);
        }
        if (ids.isEmpty()) {
            return;
        }
        scheduleSave();
        markInDatabase(account, dialogId, ids, true);
        MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> AndroidUtilities.runOnUIThread(() -> {
            try {
                ArrayList<MessageObject> last = MessagesController.getInstance(account).dialogMessage.get(dialogId);
                for (int i = 0; last != null && i < last.size(); i++) {
                    MessageObject o = last.get(i);
                    if (o != null && o.isOut() && ids.contains(o.getId())) {
                        o.setIsRead();
                    }
                }
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE);
                SpidergramUi.showRead(ownerUid, dialogId, ids);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }));
    }

    private static void markInDatabase(int account, long dialogId, List<Integer> ids, boolean out) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        final String where = " SET read_state = read_state | 1 WHERE uid = " + dialogId + " AND out = " + (out ? 1 : 0) + " AND mid IN (" + android.text.TextUtils.join(",", ids) + ")";
        storage.getStorageQueue().postRunnable(() -> {
            try {
                storage.getDatabase().executeFast("UPDATE messages_v2" + where).stepThis().dispose();
                storage.getDatabase().executeFast("UPDATE messages_topics" + where).stepThis().dispose();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    /**
     * Ours among these Telegram messages count as read up to the newest one, as if Telegram had said
     * so; it will say the same when the reader's phone reaches it again.
     */
    private static void readOnTelegram(final int account, final long dialogId, final ArrayList<Integer> ids) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            final HashMap<Long, Integer> newest = new HashMap<>(); // by topic
            org.telegram.SQLite.SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT mid, data FROM messages_v2 WHERE uid = " + dialogId + " AND out = 1 AND mid IN (" + android.text.TextUtils.join(",", ids) + ")");
                while (cursor.next()) {
                    int mid = cursor.intValue(0);
                    org.telegram.tgnet.NativeByteBuffer data = cursor.byteBufferValue(1);
                    if (data == null) {
                        continue;
                    }
                    TLRPC.Message m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                    data.reuse();
                    long topic = m != null && Spidergram.isForum(account, dialogId) ? MessageObject.getTopicId(account, m, true) : 0;
                    Integer before = newest.get(topic);
                    newest.put(topic, before == null ? mid : Math.max(before, mid));
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            if (newest.isEmpty()) {
                return;
            }
            ArrayList<TLRPC.Update> updates = new ArrayList<>();
            TLRPC.Chat chat = dialogId < 0 ? MessagesController.getInstance(account).getChat(-dialogId) : null;
            for (Map.Entry<Long, Integer> e : newest.entrySet()) {
                if (e.getKey() != 0) {
                    org.telegram.tgnet.tl.TL_update.TL_updateReadChannelDiscussionOutbox u = new org.telegram.tgnet.tl.TL_update.TL_updateReadChannelDiscussionOutbox();
                    u.channel_id = -dialogId;
                    u.top_msg_id = (int) (long) e.getKey();
                    u.read_max_id = e.getValue();
                    updates.add(u);
                } else if (ChatObject.isChannel(chat)) {
                    org.telegram.tgnet.tl.TL_update.TL_updateReadChannelOutbox u = new org.telegram.tgnet.tl.TL_update.TL_updateReadChannelOutbox();
                    u.channel_id = -dialogId;
                    u.max_id = e.getValue();
                    updates.add(u);
                } else {
                    org.telegram.tgnet.tl.TL_update.TL_updateReadHistoryOutbox u = new org.telegram.tgnet.tl.TL_update.TL_updateReadHistoryOutbox();
                    u.peer = MessagesController.getInstance(account).getPeer(dialogId);
                    u.max_id = e.getValue();
                    updates.add(u);
                }
            }
            apply(account, updates);
        });
    }

    /** MessagesController.markMessageContentAsRead: a voice message of the mailbox was played here. */
    public static void onListened(int account, long dialogId, int msgId) {
        try {
            long ownerUid = SpiderKeys.uidOf(account);
            String id = wireOf(ownerUid, dialogId, msgId);
            if (id == null) {
                return;
            }
            SpiderKeys.Key key = null;
            synchronized (lock) {
                Local l = locals.get(scoped(ownerUid, id));
                if (l != null && l.keyId != 0) {
                    key = SpiderKeys.byId(ownerUid, l.keyId);
                }
            }
            BoxSpec box = activeSendBox(ownerUid, dialogId, key);
            if (box == null) {
                return;
            }
            postToBoxes(ownerUid, dialogId, Collections.singletonList(box), SpiderRelayCodec.TYPE_READ, SpiderRelayCodec.FLAG_RELAY_ONLY | SpiderRelayCodec.FLAG_CONTENT,
                    0, 0, null, fromHex(id), 0, SpiderKeys.now(), null, 0, READ_DAYS);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void onListenedItem(final long ownerUid, final long dialogId, SpiderRelayCodec.Item item) {
        int size = SpiderRelayCodec.WIRE_ID_BYTES;
        final ArrayList<Integer> ids = new ArrayList<>();
        int account = -1;
        synchronized (lock) {
            for (int at = 0; at + size <= item.envelope.length; at += size) {
                Local l = locals.get(scoped(ownerUid, rootOf(SpiderControl.toHex(SpiderCodec.slice(item.envelope, at, size)))));
                // Ours was played by somebody, or somebody's was played on another phone of this person.
                if (l != null && l.ownerUid == ownerUid && l.dialogId == dialogId && (l.mine || item.userId == ownerUid)) {
                    ids.add(l.msgId);
                    account = l.account;
                }
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        MessagesStorage.getInstance(account).markMessagesContentAsRead(dialogId, ids, 0, 0);
        final int acc = account;
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(acc).postNotificationName(NotificationCenter.messagesReadContent, dialogId, ids));
    }

    /** Telegram messages that had been read here as mailbox copies: "account:dialog:topic" -> their ids. */
    private static final HashMap<String, java.util.TreeSet<Integer>> readBefore = new HashMap<>();
    private static final Runnable applyReadBefore = () -> {
        try {
            applyReadBefore();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    };

    /** The Telegram twin of a copy that was read here has come: it is not news either. */
    private static void noteReadBefore(Local copy, int msgId) {
        synchronized (readBefore) {
            String k = copy.account + ":" + copy.dialogId + ":" + copy.topicId;
            java.util.TreeSet<Integer> ids = readBefore.get(k);
            if (ids == null) {
                readBefore.put(k, ids = new java.util.TreeSet<>());
            }
            ids.add(msgId);
        }
        queue.cancelRunnable(applyReadBefore);
        queue.postRunnable(applyReadBefore, 4_000); // the rest of them is on its way
    }

    /** Marks a chat read on Telegram as far as everything in it had been read here without Telegram. */
    private static void applyReadBefore() {
        HashMap<String, java.util.TreeSet<Integer>> todo;
        synchronized (readBefore) {
            todo = new HashMap<>(readBefore);
            readBefore.clear();
        }
        for (Map.Entry<String, java.util.TreeSet<Integer>> e : todo.entrySet()) {
            String[] k = e.getKey().split(":");
            final int account = Integer.parseInt(k[0]);
            final long dialogId = Long.parseLong(k[1]);
            final long topicId = Long.parseLong(k[2]);
            final java.util.TreeSet<Integer> ids = e.getValue();
            final MessagesStorage storage = MessagesStorage.getInstance(account);
            storage.getStorageQueue().postRunnable(() -> {
                org.telegram.SQLite.SQLiteCursor cursor = null;
                try {
                    int max;
                    if (topicId != 0) {
                        TLRPC.TL_forumTopic topic = MessagesController.getInstance(account).getTopicsController().findTopic(-dialogId, topicId);
                        if (topic == null) {
                            return;
                        }
                        max = topic.read_inbox_max_id;
                    } else {
                        Integer read = MessagesController.getInstance(account).dialogs_read_inbox_max.get(dialogId);
                        if (read == null) {
                            return;
                        }
                        max = read;
                    }
                    int last = 0;
                    int count = 0;
                    String chat = " WHERE uid = " + dialogId + (topicId != 0 ? " AND topic_id = " + topicId : "");
                    cursor = storage.getDatabase().queryFinalized("SELECT mid, out FROM " + (topicId != 0 ? "messages_topics" : "messages_v2") + chat + " AND mid > " + max + " ORDER BY mid ASC LIMIT 1000");
                    while (cursor.next()) {
                        int mid = cursor.intValue(0);
                        if (cursor.intValue(1) == 0) {
                            if (!ids.contains(mid)) {
                                break; // the first one that is really new
                            }
                            count++;
                        }
                        last = mid;
                    }
                    cursor.dispose();
                    cursor = null;
                    if (count == 0) {
                        return;
                    }
                    cursor = storage.getDatabase().queryFinalized("SELECT start FROM " + (topicId != 0 ? "messages_holes_topics" : "messages_holes") + chat + " AND start < " + last + " AND end > " + max + " LIMIT 1");
                    if (cursor.next()) {
                        return; // something in between has not been loaded: nobody has read it
                    }
                    final int upTo = last;
                    final int read = count;
                    AndroidUtilities.runOnUIThread(() -> MessagesController.getInstance(account).markDialogAsRead(dialogId, upTo, upTo, 0, false, topicId, read, true, 0));
                } catch (Throwable ex) {
                    FileLog.e(ex);
                } finally {
                    if (cursor != null) {
                        cursor.dispose();
                    }
                }
            });
        }
    }

    /** Hands updates made on this phone to the app, as if the server had sent them. */
    static void apply(int account, ArrayList<TLRPC.Update> updates) {
        org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> {
            try {
                MessagesController.getInstance(account).processUpdateArray(updates, null, null, false, ConnectionsManager.getInstance(account).getCurrentTime());
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    /** Who has seen a message of ours that only went through this channel: user id -> time; null if it is no such message. */
    static Map<Long, Long> readersOf(long ownerUid, long dialogId, int msgId) {
        ensureLoaded();
        synchronized (lock) {
            String id = localWire.get(msgKey(ownerUid, dialogId, msgId));
            Local l = id == null ? null : locals.get(scoped(ownerUid, id));
            return l == null ? null : l.readers == null ? new TreeMap<>() : new TreeMap<>(l.readers);
        }
    }

    // ---- what the others' builds can read -----------------------------------------------------------

    /** "ownerUid:keyId:level" this device has said in the mailbox of that key. */
    private static final LinkedHashMap<String, Boolean> hellos = lru(400);

    private static void sayHello(List<SpiderKeys.ChatRef> dialogs) {
        for (SpiderKeys.ChatRef ref : dialogs) {
            BoxSpec box = activeSendBox(ref.ownerUid, ref.dialogId, null);
            if (box == null || signerFor(ref.ownerUid, ref.dialogId) == null) {
                continue;
            }
            String id = ref.ownerUid + ":" + box.idTag + ":" + SpiderCaps.LEVEL;
            synchronized (lock) {
                if (hellos.containsKey(id)) {
                    continue;
                }
                hellos.put(id, true);
            }
            postToBoxes(ref.ownerUid, ref.dialogId, Collections.singletonList(box), SpiderRelayCodec.TYPE_HELLO, SpiderRelayCodec.FLAG_RELAY_ONLY, 0, 0, null,
                    new byte[]{(byte) SpiderCaps.LEVEL}, 0, SpiderKeys.now(), null, 0, 0);
        }
    }

    // ---- typing, and who is here --------------------------------------------------------------------

    private static final long TYPING_GAP_MS = 4_500;
    private static final long HERE_GAP_MS = 45_000;
    /** Seconds a person counts as being here after their phone said so. */
    private static final int HERE_SECONDS = 70;
    private static final int TYPING_SECONDS = 9;

    private static final class Here {
        boolean noTelegram;
        long until;
        int age = Integer.MAX_VALUE;
    }

    /** "ownerUid:dialogId" -> "user:device" -> their last sign of life. */
    private static final HashMap<String, HashMap<String, Here>> here = new HashMap<>();
    /** "ownerUid:dialogId:action" -> when this phone said it last (ms). */
    private static final HashMap<String, Long> liveSent = new HashMap<>();

    /** True if somebody has this chat open and cannot reach Telegram: they see typing only through this channel. */
    private static boolean someoneWithoutTelegram(long ownerUid, long dialogId) {
        synchronized (here) {
            HashMap<String, Here> people = here.get(SpiderKeys.chatKey(ownerUid, dialogId));
            if (people != null) {
                long now = SpiderKeys.now();
                for (Here h : people.values()) {
                    if (h.noTelegram && h.until > now) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /**
     * MessagesController.sendTyping: this person is typing (recording, choosing a sticker...). True
     * if that is all there is to do, i.e. Telegram cannot be reached.
     */
    public static boolean onTyping(int account, long dialogId, long topicId, int action) {
        try {
            long ownerUid = SpiderKeys.uidOf(account);
            if (action > 10 || !Spidergram.isSupportedDialog(account, dialogId) || !SpiderKeys.hasKeysForUid(ownerUid, dialogId)) {
                return false;
            }
            boolean down = telegramDown(account);
            if (!down && !someoneWithoutTelegram(ownerUid, dialogId)) {
                return false;
            }
            long now = System.currentTimeMillis();
            String ck = SpiderKeys.chatKey(ownerUid, dialogId);
            String k = ck + ":" + topicId + ":" + action;
            synchronized (here) {
                Long before = liveSent.get(k);
                if (before != null && now - before < TYPING_GAP_MS && now >= before) {
                    return down;
                }
                liveSent.put(k, now);
                liveSent.put(ck + ":here", now);
            }
            noteActivity();
            final int said = action;
            queue.postRunnable(() -> sendLive(ownerUid, dialogId, 1 + said, Spidergram.normalizeTopic(account, dialogId, topicId), down));
            return down;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    /** Without Telegram, the others are told now and then that this person has the chat open. */
    private static void sayHere(long ownerUid, long dialogId) {
        SpiderAuto.Self self = SpiderAuto.self(ownerUid, dialogId);
        if (self == null || SpiderQuiet.quiet(self.account, dialogId)) {
            return;
        }
        long now = System.currentTimeMillis();
        String hk = SpiderKeys.chatKey(ownerUid, dialogId) + ":here";
        synchronized (here) {
            Long before = liveSent.get(hk);
            if (before != null && now - before < HERE_GAP_MS && now >= before) {
                return;
            }
            liveSent.put(hk, now);
            if (liveSent.size() > 500) {
                liveSent.clear();
            }
        }
        sendLive(ownerUid, dialogId, 0, 0, true);
    }

    private static void sendLive(long ownerUid, long dialogId, int action, long topicId, boolean noTelegram) {
        try {
            SpiderAuto.Self self = SpiderAuto.self(ownerUid, dialogId);
            BoxSpec box = activeSendBox(ownerUid, dialogId, null);
            if (self == null || box == null) {
                return;
            }
            SpiderRelayCodec.Live live = new SpiderRelayCodec.Live();
            live.userId = self.uid;
            live.deviceId = self.identity.bundle.deviceId;
            live.flags = (noTelegram ? SpiderRelayCodec.Live.NO_TELEGRAM : 0) | (SpiderQuiet.quiet(self.account, dialogId) ? SpiderRelayCodec.Live.QUIET : 0);
            live.action = action;
            live.topicId = topicId;
            byte[] relayKey = box.relayKey;
            byte[] raw = SpiderRelayCodec.sealLive(live, relayKey, box.itemKey);
            call(new JSONObject().put("op", "live").put("k", b64(relayKey)).put("dev", SpiderRelayCodec.deviceName(live.deviceId, relayKey)).put("d", b64(raw)));
        } catch (Throwable e) {
            FileLog.e(e); // the next one will do
        }
    }

    /** [[age in seconds, b64], ...]: who is here and who is typing in the chat of this mailbox. */
    private static void onLive(long ownerUid, long dialogId, BoxSpec boxSpec, JSONArray list) {
        if (list == null || list.length() == 0) {
            return;
        }
        SpiderAuto.Self self = SpiderAuto.self(ownerUid, dialogId);
        if (self == null) {
            return;
        }
        byte[] relayKey = boxSpec.relayKey;
        byte[] itemKey = boxSpec.itemKey;
        ArrayList<TLRPC.Update> updates = new ArrayList<>();
        long now = SpiderKeys.now();
        int serverNow = ConnectionsManager.getInstance(self.account).getCurrentTime();
        String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        for (int i = 0; i < list.length(); i++) {
            JSONArray e = list.optJSONArray(i);
            if (e == null) {
                continue;
            }
            int age = Math.max(0, e.optInt(0));
            SpiderRelayCodec.Live live = null;
            try {
                live = SpiderRelayCodec.openLive(Base64.decode(e.optString(1), Base64.NO_WRAP), relayKey, itemKey);
            } catch (Throwable t) {
                FileLog.e(t);
            }
            if (live == null || live.userId == self.uid || age > HERE_SECONDS || !SpiderAuto.isTrusted(ownerUid, dialogId, live.userId, live.deviceId)) {
                continue;
            }
            boolean news;
            synchronized (here) {
                HashMap<String, Here> people = here.get(ck);
                if (people == null) {
                    here.put(ck, people = new HashMap<>());
                }
                Here h = people.get(live.userId + ":" + live.deviceId);
                if (h == null) {
                    people.put(live.userId + ":" + live.deviceId, h = new Here());
                }
                long until = now - age + HERE_SECONDS;
                news = until > h.until + 1; // the same sign of life read again is only older
                h.until = Math.max(h.until, until);
                h.noTelegram = live.noTelegram();
            }
            if (!news) {
                continue;
            }
            if (!live.quiet()) {
                org.telegram.tgnet.tl.TL_update.TL_updateUserStatus status = new org.telegram.tgnet.tl.TL_update.TL_updateUserStatus();
                status.user_id = live.userId;
                status.status = new TLRPC.TL_userStatusOnline();
                status.status.expires = serverNow - age + HERE_SECONDS;
                updates.add(status);
            }
            if (live.action > 0 && age <= TYPING_SECONDS) {
                TLRPC.Update typing = typing(self.account, dialogId, live);
                if (typing != null) {
                    updates.add(typing);
                    noteActivity();
                }
            }
        }
        if (!updates.isEmpty()) {
            apply(self.account, updates);
        }
    }

    private static TLRPC.Update typing(int account, long dialogId, SpiderRelayCodec.Live live) {
        TLRPC.SendMessageAction action;
        switch (live.action - 1) {
            case 0:
                action = new TLRPC.TL_sendMessageTypingAction();
                break;
            case 1:
                action = new TLRPC.TL_sendMessageRecordAudioAction();
                break;
            case 2:
                action = new TLRPC.TL_sendMessageCancelAction();
                break;
            case 3:
                action = new TLRPC.TL_sendMessageUploadDocumentAction();
                break;
            case 4:
                action = new TLRPC.TL_sendMessageUploadPhotoAction();
                break;
            case 5:
                action = new TLRPC.TL_sendMessageUploadVideoAction();
                break;
            case 7:
                action = new TLRPC.TL_sendMessageRecordRoundAction();
                break;
            case 8:
                action = new TLRPC.TL_sendMessageUploadRoundAction();
                break;
            case 9:
                action = new TLRPC.TL_sendMessageUploadAudioAction();
                break;
            case 10:
                action = new TLRPC.TL_sendMessageChooseStickerAction();
                break;
            default:
                return null;
        }
        if (dialogId > 0) {
            org.telegram.tgnet.tl.TL_update.TL_updateUserTyping u = new org.telegram.tgnet.tl.TL_update.TL_updateUserTyping();
            u.user_id = live.userId;
            u.action = action;
            return u;
        }
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = live.userId;
        if (ChatObject.isChannel(chatOf(account, dialogId))) {
            org.telegram.tgnet.tl.TL_update.TL_updateChannelUserTyping u = new org.telegram.tgnet.tl.TL_update.TL_updateChannelUserTyping();
            u.channel_id = -dialogId;
            u.from_id = from;
            u.action = action;
            if (live.topicId > 1) {
                u.top_msg_id = (int) live.topicId;
                u.flags |= 1;
            }
            return u;
        }
        org.telegram.tgnet.tl.TL_update.TL_updateChatUserTyping u = new org.telegram.tgnet.tl.TL_update.TL_updateChatUserTyping();
        u.chat_id = -dialogId;
        u.from_id = from;
        u.action = action;
        return u;
    }

    // ---- edits and reactions --------------------------------------------------------------------------

    /**
     * A message was changed here: the others are told. "only" if Telegram does not hear about the
     * change. False if this channel does not know the message.
     */
    static boolean postChange(long ownerUid, long dialogId, int msgId, byte type, boolean only, byte[] envelope) {
        String id = wireOf(ownerUid, dialogId, msgId);
        BoxSpec box = activeSendBox(ownerUid, dialogId, null);
        if (id == null || box == null || signerFor(ownerUid, dialogId) == null) {
            return false;
        }
        noteActivity();
        postToBoxes(ownerUid, dialogId, Collections.singletonList(box), type, only ? SpiderRelayCodec.FLAG_RELAY_ONLY : 0, 0, 0, fromHex(id), envelope, 0, SpiderKeys.now(), null, 0, 0);
        return true;
    }

    /** SpiderBoards: what somebody has done with a poll or a checklist. False if there is no key for this chat. */
    static boolean postBoard(long ownerUid, long dialogId, byte[] letter, long date) {
        BoxSpec box = activeSendBox(ownerUid, dialogId, null);
        if (box == null || signerFor(ownerUid, dialogId) == null) {
            return false;
        }
        noteActivity();
        postToBoxes(ownerUid, dialogId, Collections.singletonList(box), SpiderRelayCodec.TYPE_BOARD, SpiderRelayCodec.FLAG_RELAY_ONLY, 0, 0, null, letter, 0, date, null, 0, 0);
        return true;
    }

    /** Spidergram.wireEditMessage: an edit of an encrypted message is being handed to Telegram. */
    static void onEdited(long ownerUid, long dialogId, int msgId, String wire) {
        try {
            String id = wireOf(ownerUid, dialogId, msgId);
            if (id == null) {
                return;
            }
            synchronized (lock) {
                versions.put(SpiderRelayCodec.wireId(wire), id);
            }
            SpiderChanges.forgetEdit(ownerUid, id);
            postChange(ownerUid, dialogId, msgId, SpiderRelayCodec.TYPE_EDIT, false, SpiderCodec.unwrapBytes(wire));
            scheduleSave();
        } catch (Throwable e) {
            FileLog.e(e); // Telegram carries the edit, whatever happens here
        }
    }

    /** Who wrote a message of this chat, by what this phone has noted, kept or shows. 0 if it does not know. */
    private static long authorOf(long ownerUid, int account, long dialogId, int msgId, String id, SpiderArchiveCodec.Record kept) {
        synchronized (lock) {
            Local l = locals.get(scoped(ownerUid, id));
            if (l != null && l.author != 0) {
                return l.author;
            }
        }
        if (kept != null && kept.senderId != 0) {
            return kept.senderId;
        }
        try {
            TLRPC.Message m = msgId == 0 ? null : MessagesStorage.getInstance(account).getMessage(dialogId, msgId);
            if (m != null) {
                return m.out ? ownerUid : m.from_id != null && m.from_id.user_id != 0 ? m.from_id.user_id : dialogId > 0 && m.from_id == null ? dialogId : 0;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return 0;
    }

    /** The archive's record of a message. After a change without Telegram it lies there under the wire id of that version. */
    private static SpiderArchiveCodec.Record keptOf(long ownerUid, String id) {
        ArrayList<String> ids = new ArrayList<>();
        ids.add(id);
        synchronized (lock) {
            for (Map.Entry<String, String> e : versions.entrySet()) {
                if (id.equals(e.getValue())) {
                    ids.add(e.getKey());
                }
            }
        }
        for (String x : ids) {
            byte[] wireId = fromHex(x);
            SpiderArchiveCodec.Record r = wireId == null ? null : SpiderArchive.get(ownerUid, wireId);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    /** False if the message it is about has not come yet (it is tried again later). */
    private static boolean onChangeItem(long ownerUid, int account, long dialogId, SpiderRelayCodec.Item item) {
        if (item.replyWire == null) {
            return true;
        }
        boolean edit = item.type == SpiderRelayCodec.TYPE_EDIT;
        String wire = edit ? SpiderCodec.wrapBytes(item.envelope) : null;
        String version = edit ? SpiderRelayCodec.wireId(wire) : null;
        String id = SpiderControl.toHex(item.replyWire);
        int msgId = 0;
        boolean relayOnly = false;
        SpiderArchiveCodec.Record original = null;
        if (edit) {
            // Only who wrote it changes it, and that is found out before anything is opened or noted.
            Seen shown;
            synchronized (lock) {
                id = rootOf(id);
                shown = seen.get(scoped(ownerUid, id));
                if (shown != null && shown.dialogId != dialogId) {
                    shown = null;
                }
            }
            original = keptOf(ownerUid, id);
            if (original == null && shown != null && shown.msgId > 0) {
                original = SpiderArchive.getByDialogMsg(ownerUid, dialogId, shown.msgId);
            }
            long author = original != null && original.dialogId != dialogId ? -1 : authorOf(ownerUid, account, dialogId, shown == null ? 0 : shown.msgId, id, original);
            if (author == 0) {
                synchronized (lock) {
                    return handled.containsKey(scoped(ownerUid, id)); // deleted here, or not here yet: once more when it comes
                }
            }
            if (author != item.userId) {
                return true;
            }
            if (original != null && original.v2Auth != null && original.v2Auth.length > 0 && SpiderCodec.kind(wire) != SpiderV2Codec.VERSION_MSG_V2) {
                return true; // the older format does not replace a message of the new one
            }
        }
        synchronized (lock) {
            id = rootOf(id);
            String sid = scoped(ownerUid, id);
            Local l = locals.get(sid);
            Seen s = seen.get(sid);
            if (edit && !version.equals(id)) {
                Seen newer = seen.remove(scoped(ownerUid, version)); // Telegram brought the edited version before this phone knew what it is
                if (newer != null && s == null) {
                    seen.put(sid, s = newer);
                    seenWire.put(msgKey(ownerUid, newer.dialogId, newer.msgId), id);
                }
                versions.put(version, id);
            }
            if (l != null && l.ownerUid == ownerUid && l.dialogId == dialogId) {
                if (!l.relayOnly && s != null && s.dialogId == dialogId && s.msgId > 0) {
                    replacedBy(ownerUid, id, l, s.msgId);
                    msgId = s.msgId;
                } else {
                    msgId = l.msgId;
                    relayOnly = l.relayOnly;
                }
            } else if (s != null && s.dialogId == dialogId) {
                msgId = s.msgId;
            } else if (handled.containsKey(sid)) {
                return true; // deleted here
            }
        }
        if (msgId == 0 && original != null && original.msgId != 0) {
            msgId = original.msgId; // noted so long ago that only the archive knows its number
        }
        if (msgId == 0) {
            return false; // the message is not here yet; the letter waits as it is, see keepWaiting
        }
        noteActivity();
        scheduleSave();
        boolean only = item.relayOnly();
        boolean byTelegram = msgId > 0 && !only && !telegramDown(account); // Telegram brings it here itself
        boolean remember = only && !relayOnly; // Telegram has the message, but will never know this about it
        if (!edit) {
            ArrayList<SpiderRelayCodec.Reaction> list = SpiderRelayCodec.reactions(item.envelope);
            if (list == null) {
                return true;
            }
            if (remember) {
                SpiderChanges.rememberReaction(ownerUid, dialogId, id, item.userId, list, item.date);
            } else {
                SpiderChanges.forgetReaction(ownerUid, id, item.userId);
            }
            if (!byTelegram) {
                SpiderChanges.applyReaction(account, dialogId, msgId, item.userId, list, item.date);
            }
            return true;
        }
        Spidergram.Body body = Spidergram.openRelay(ownerUid, dialogId, item.userId, wire, item.date);
        SpiderMedia.Descriptor media = body != null ? null : Spidergram.openRelayMedia(ownerUid, dialogId, item.userId, wire, item.date);
        if (body == null && media == null) {
            return Spidergram.keyOfWire(ownerUid, wire) != null;
        }
        if (remember) {
            SpiderChanges.rememberEdit(ownerUid, dialogId, id, item.userId, wire, item.date);
        } else {
            SpiderChanges.forgetEdit(ownerUid, id);
        }
        try {
            SpiderArchiveCodec.Record prev = original;
            // The v2 engine has written down what it opened, with the bytes and the signature as they came.
            SpiderArchiveCodec.Record opened = SpiderArchive.get(ownerUid, SpiderRelayCodec.wireIdBytes(wire));
            SpiderArchiveCodec.Record ar = new SpiderArchiveCodec.Record();
            ar.wireId = SpiderRelayCodec.wireIdBytes(wire);
            ar.dialogId = dialogId;
            ar.msgId = msgId > 0 ? msgId : 0;
            ar.senderId = item.userId != 0 ? item.userId : (prev != null ? prev.senderId : 0);
            ar.date = prev != null && prev.date > 0 ? prev.date : (int) item.date;
            ar.editDate = (int) item.date;
            if (prev != null) {
                ar.topicId = prev.topicId;
                ar.replyToMsgId = prev.replyToMsgId;
                ar.replyWire = prev.replyWire;
                ar.groupedId = prev.groupedId;
                ar.relayObjectId = prev.relayObjectId;
                ar.relayObjectSize = prev.relayObjectSize;
            }
            int aFlags = 0;
            if (relayOnly && msgId <= 0) {
                aFlags |= SpiderArchiveCodec.FLAG_RELAY_ONLY;
            }
            if (item.userId == ownerUid || (prev != null && prev.isOut())) {
                aFlags |= SpiderArchiveCodec.FLAG_OUT;
            }
            if (prev != null && prev.isForwarded()) {
                aFlags |= SpiderArchiveCodec.FLAG_FORWARDED;
            }
            if (media != null) {
                aFlags |= SpiderArchiveCodec.FLAG_IS_MEDIA;
            }
            if (opened != null) {
                ar.body = opened.body;
                ar.v2Auth = opened.v2Auth;
                aFlags |= opened.flags & (SpiderArchiveCodec.FLAG_LEGACY_FORMAT | SpiderArchiveCodec.FLAG_UNTRUSTED_LOCK);
            } else if (media != null) {
                ar.body = media.pack();
            } else {
                ar.body = Spidergram.Body.pack(ownerUid, body.text, body.entities, body.ref, body.extras);
            }
            int chState = SpiderArchive.channelStateOf(account, dialogId, null);
            if (chState == -1 && prev != null) {
                chState = prev.channelState();
            }
            ar.flags = SpiderArchive.applyChannelFlags(aFlags, chState);
            ar.lockKind = (aFlags & SpiderArchiveCodec.FLAG_RELAY_ONLY) != 0
                    ? SpiderArchiveCodec.LOCK_RELAY_ONLY
                    : SpiderArchiveCodec.LOCK_TELEGRAM;
            String replaceHex = (aFlags & SpiderArchiveCodec.FLAG_RELAY_ONLY) != 0
                    ? (prev != null ? prev.wireIdHex() : id)
                    : null;
            if (SpiderArchive.putSyncReplacing(ownerUid, ar, replaceHex) && (aFlags & SpiderArchiveCodec.FLAG_RELAY_ONLY) != 0) {
                SpiderArchive.markRelayPlaced(ownerUid, ar.wireIdHex(), msgId);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (!byTelegram) {
            SpiderChanges.applyEdit(account, dialogId, msgId, item.userId, body != null ? body.text : media.caption, body != null ? body.entities : media.entities, body != null ? body.extras.rich : null, item.date);
        }
        return true;
    }

    // ---- deleting ---------------------------------------------------------------------------------

    private static final int MAX_DELETE = 64;

    /**
     * MessagesController.deleteMessages: messages are being deleted (the caller removes them from
     * this phone and asks Telegram to delete those it has). If they are to go for everyone, the
     * others are told through the mailbox too.
     */
    public static void onDelete(int account, long dialogId, List<Integer> ids, boolean forAll) {
        try {
            long ownerUid = SpiderKeys.uidOf(account);
            if (ids == null || !Spidergram.isSupportedDialog(account, dialogId) || !SpiderKeys.hasKeysForUid(ownerUid, dialogId)) {
                return;
            }
            ensureLoaded();
            boolean everyone = forAll || sharedIds(account, dialogId); // a supergroup has no "only for me"
            ByteArrayOutputStream wires = new ByteArrayOutputStream();
            int n = 0;
            boolean changed = false;
            boolean counts = false;
            synchronized (lock) {
                for (Integer mid : ids) {
                    if (mid == null || mid == 0) {
                        continue;
                    }
                    String wire;
                    if (mid > 0) {
                        wire = seenWire.get(msgKey(ownerUid, dialogId, mid));
                        if (wire == null || !everyone) {
                            continue;
                        }
                    } else {
                        wire = localWire.remove(msgKey(ownerUid, dialogId, mid));
                        String sid = wire == null ? null : scoped(ownerUid, wire);
                        Local local = sid == null ? null : locals.remove(sid);
                        if (local == null) {
                            continue;
                        }
                        handled.put(sid, true); // never shown again
                        changed = true;
                        counts |= local.unread;
                        if (!local.relayOnly) {
                            // Telegram has it as well and will bring it: it goes then, for everyone if that was asked.
                            unwanted.put(sid, everyone && (local.mine || dialogId > 0));
                            if (!local.mine && dialogId < 0) {
                                continue;
                            }
                        }
                        if (!everyone) {
                            continue;
                        }
                    }
                    if (n < MAX_DELETE) {
                        byte[] id = fromHex(wire);
                        wires.write(id, 0, id.length);
                        n++;
                    }
                }
                if (counts) {
                    countUnread();
                }
            }
            if (counts) {
                unreadChanged(account);
            }
            if (changed) {
                scheduleSave();
            }
            if (n > 0) {
                byte[] flatWires = wires.toByteArray();
                ArrayList<byte[]> delList = new ArrayList<>(n);
                for (int i = 0; i + SpiderRelayCodec.WIRE_ID_BYTES <= flatWires.length; i += SpiderRelayCodec.WIRE_ID_BYTES) {
                    delList.add(SpiderCodec.slice(flatWires, i, SpiderRelayCodec.WIRE_ID_BYTES));
                }
                SpiderArchive.onDeletedWireIds(ownerUid, delList);
            }
            List<BoxSpec> delBoxes = boxesForDialog(ownerUid, dialogId, KEYS_PER_CHAT, KEYS_PER_CHAT);
            if (n == 0 || delBoxes.isEmpty()) {
                return;
            }
            postToBoxes(ownerUid, dialogId, delBoxes, SpiderRelayCodec.TYPE_DELETE, SpiderRelayCodec.FLAG_RELAY_ONLY,
                    0, 0, null, wires.toByteArray(), 0, SpiderKeys.now(), null, 0, 0);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Someone deleted messages for everyone: their own ones, or in a private chat any. */
    private static void onDeleteItem(final long ownerUid, final int account, final long dialogId, SpiderRelayCodec.Item item) {
        int size = SpiderRelayCodec.WIRE_ID_BYTES;
        for (int at = 0; at + size <= item.envelope.length; at += size) {
            final String id;
            final String sid;
            final Local local;
            Seen telegram;
            synchronized (lock) {
                id = rootOf(SpiderControl.toHex(SpiderCodec.slice(item.envelope, at, size)));
                sid = scoped(ownerUid, id);
                Local l = locals.get(sid);
                local = l != null && l.ownerUid == ownerUid && l.dialogId == dialogId ? l : null;
                Seen s = seen.get(sid);
                telegram = local == null && s != null && s.dialogId == dialogId && s.msgId > 0 ? s : null;
                if (local == null && telegram == null) {
                    noteOutdated(ownerUid, dialogId, id, item.userId); // Telegram may still bring it, at its time
                }
            }
            if (local == null && telegram != null && item.contentRead()) {
                // Telegram could not be asked to delete it: whoever has it hides it.
                if (authorOfTelegram(account, dialogId, telegram.msgId) == item.userId) {
                    noteOutdated(ownerUid, dialogId, id, item.userId);
                    hide(account, dialogId, telegram.msgId);
                }
                continue;
            }
            if (local == null && (telegram == null || !telegramDown(account))) {
                continue; // deleted here already, never came (the box is read in order), or Telegram deletes it
            }
            final int msgId = local != null ? local.msgId : telegram.msgId;
            if (dialogId < 0) {
                long author = local == null ? 0 : local.author;
                if (author == 0) {
                    TLRPC.Message m = MessagesStorage.getInstance(account).getMessage(dialogId, msgId);
                    author = m == null || m.from_id == null ? 0 : m.from_id.user_id;
                }
                if (author != item.userId) {
                    continue;
                }
            }
            if (local == null) {
                AndroidUtilities.runOnUIThread(() -> {
                    ArrayList<Integer> ids = new ArrayList<>();
                    ids.add(msgId);
                    MessagesController.getInstance(account).deleteMessages(ids, null, null, dialogId, 0, false, 0, true);
                });
                continue;
            }
            synchronized (lock) {
                locals.remove(sid);
                localWire.remove(msgKey(ownerUid, dialogId, local.msgId));
                handled.put(sid, true);
                if (local.unread) {
                    countUnread();
                    unreadChanged(account);
                }
            }
            SpiderArchive.onDeletedWireIds(ownerUid, Collections.singletonList(fromHex(id)));
            scheduleSave();
            AndroidUtilities.runOnUIThread(() -> removeLocal(local));
        }
    }

    // ---- messages for later: of several versions only the newest is shown ---------------------------

    private static long authorOfTelegram(int account, long dialogId, int msgId) {
        TLRPC.Message m = MessagesStorage.getInstance(account).getMessage(dialogId, msgId);
        return m == null ? 0 : authorOf(account, dialogId, m);
    }

    private static void noteOutdated(long ownerUid, long dialogId, String id, long author) {
        synchronized (lock) {
            outdated.put(scoped(ownerUid, id) + ":" + author, new Outdated(author, dialogId)); // each author apart
        }
        scheduleSave();
    }

    private static boolean isOutdated(long ownerUid, long dialogId, String id, long author) {
        synchronized (lock) {
            Outdated o = outdated.get(scoped(ownerUid, id) + ":" + author);
            return o != null && o.dialogId == dialogId;
        }
    }

    /**
     * The version "id" of a message for later is here, and it names the ones before it. Those of them that are shown go,
     * the others will not be shown when they come. Only their own author can do that (the caller has checked who wrote
     * this one).
     */
    private static void replaceOlder(long ownerUid, final int account, final long dialogId, long author, String id, List<String> before) {
        int newer;
        synchronized (lock) {
            Local l = locals.get(scoped(ownerUid, id));
            Seen s = seen.get(scoped(ownerUid, id));
            newer = l != null ? l.msgId : s != null ? s.msgId : 0;
        }
        for (String old : before) {
            if (old.equals(id)) {
                continue;
            }
            String sid = scoped(ownerUid, old);
            final Local shown;
            Seen telegram;
            synchronized (lock) {
                Local l = locals.get(sid);
                if (l != null && (l.dialogId != dialogId || l.author != author)) {
                    continue; // somebody else's
                }
                shown = l;
                Seen s = seen.get(sid);
                telegram = s != null && s.dialogId == dialogId && s.msgId > 0 && s.msgId != newer ? s : null;
            }
            if (telegram != null && authorOfTelegram(account, dialogId, telegram.msgId) != author) {
                continue;
            }
            noteOutdated(ownerUid, dialogId, old, author);
            if (telegram != null) {
                hide(account, dialogId, telegram.msgId);
            }
            if (shown == null) {
                continue;
            }
            synchronized (lock) {
                locals.remove(sid);
                localWire.remove(msgKey(ownerUid, dialogId, shown.msgId));
                handled.put(sid, true);
                if (newer != 0) {
                    redirects.put(msgKey(ownerUid, dialogId, shown.msgId), newer);
                }
                if (shown.unread) {
                    countUnread();
                    unreadChanged(account);
                }
            }
            SpiderArchive.onDeletedWireIds(ownerUid, Collections.singletonList(fromHex(old)));
            scheduleSave();
            AndroidUtilities.runOnUIThread(() -> removeLocal(shown));
        }
    }

    /**
     * Spidergram.applyDecrypted: a message from Telegram has been opened, "author" is whose signature (or whose name at
     * Telegram) it has. A version that is out of date is hidden again, one that names older versions takes their place.
     */
    static void onOpened(final long ownerUid, final int account, final long dialogId, final int msgId, final long author, String wire, final SpiderExtras.Later later) {
        if (ownerUid == 0 || msgId <= 0 || author <= 0) {
            return;
        }
        ensureLoaded();
        final String id = SpiderRelayCodec.wireId(wire);
        if (isOutdated(ownerUid, dialogId, id, author)) {
            synchronized (lock) {
                twins.put(msgKey(ownerUid, dialogId, msgId), true); // no news
            }
            hide(account, dialogId, msgId);
            return;
        }
        if (later != null && !later.before.isEmpty()) {
            // Not on this thread: it may be the database's own.
            queue.postRunnable(() -> replaceOlder(ownerUid, account, dialogId, author, id, later.before));
        }
    }

    /** SpiderLater: Telegram may bring these versions of my message although I do not want them any more: they go for everyone. */
    static void takeBack(long ownerUid, final int account, final long dialogId, List<String> wireIds) {
        ensureLoaded();
        final ArrayList<Integer> here = new ArrayList<>();
        synchronized (lock) {
            for (String id : wireIds) {
                Seen s = seen.get(scoped(ownerUid, id));
                if (s != null && s.dialogId == dialogId && s.msgId > 0) {
                    here.add(s.msgId);
                } else {
                    unwanted.put(scoped(ownerUid, id), true);
                }
            }
        }
        scheduleSave();
        if (!here.isEmpty()) {
            AndroidUtilities.runOnUIThread(() -> MessagesController.getInstance(account).deleteMessages(here, null, null, dialogId, 0, true, 0));
        }
    }

    /** SpiderLater: it was too late, the message is out: Telegram's copy of it is welcome after all. */
    static void keep(long ownerUid, List<String> wireIds) {
        synchronized (lock) {
            for (String id : wireIds) {
                unwanted.remove(scoped(ownerUid, id));
            }
        }
        scheduleSave();
    }

    /** SpiderLater: how what it answers is named to the others: {number or 0, wire id or null}, as for any message of mine. */
    static Object[] replyForLater(long ownerUid, int account, long dialogId, int replyTo) {
        if (replyTo < 0) {
            return new Object[]{0, wireOfLocal(ownerUid, dialogId, replyTo)};
        }
        return new Object[]{sharedIds(account, dialogId) ? replyTo : 0, null};
    }

    /**
     * SpiderLater: the same said to the others, when Telegram cannot be asked: their phones hide what it brings. Builds
     * before spider.36 ignore this about messages that they have not seen.
     */
    static void tellTakenBack(long ownerUid, long dialogId, List<String> wireIds) {
        ByteArrayOutputStream wires = new ByteArrayOutputStream();
        for (int i = Math.max(0, wireIds.size() - MAX_DELETE); i < wireIds.size(); i++) {
            byte[] id = fromHex(wireIds.get(i));
            wires.write(id, 0, id.length);
        }
        List<BoxSpec> boxes = boxesForDialog(ownerUid, dialogId, KEYS_PER_CHAT, KEYS_PER_CHAT);
        if (wires.size() > 0 && !boxes.isEmpty()) {
            postToBoxes(ownerUid, dialogId, boxes, SpiderRelayCodec.TYPE_DELETE, SpiderRelayCodec.FLAG_RELAY_ONLY | SpiderRelayCodec.FLAG_CONTENT,
                    0, 0, null, wires.toByteArray(), 0, SpiderKeys.now(), null, 0, 0);
        }
    }

    /** The name of the mailbox that what is sealed now goes to, or null. */
    static String sendBoxTag(long ownerUid, long dialogId) {
        BoxSpec box = activeSendBox(ownerUid, dialogId, SpiderKeys.currentForSending(ownerUid, dialogId));
        return box == null ? null : box.idTag;
    }

    /** What the server keeps until its time: {the mailbox's key, the item}, or null if the mailbox or the device's signature is gone. */
    static byte[][] itemForLater(long ownerUid, long dialogId, String boxTag, String wire, boolean relayOnly, long at, long topicId, int replyTo, String replyWire) {
        Signer signer = signerFor(ownerUid, dialogId);
        if (signer == null) {
            return null;
        }
        for (BoxSpec box : boxesForDialog(ownerUid, dialogId, Integer.MAX_VALUE, Integer.MAX_VALUE)) {
            if (!box.idTag.equals(boxTag)) {
                continue;
            }
            SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
            item.type = SpiderRelayCodec.TYPE_MESSAGE;
            item.flags = relayOnly ? SpiderRelayCodec.FLAG_RELAY_ONLY : 0;
            item.userId = signer.uid;
            item.deviceId = signer.deviceId;
            item.date = at;
            item.topicId = topicId;
            item.replyTo = replyTo;
            item.replyWire = replyWire == null ? null : fromHex(replyWire);
            item.envelope = SpiderCodec.unwrapBytes(wire);
            byte[] raw = SpiderRelayCodec.seal(item, box.relayKey, signer.ed25519Priv);
            return new byte[][]{box.relayKey, SpiderRelayCodec.hide(raw, box.relayKey, box.itemKey)};
        }
        return null;
    }

    /** My message went out from the server, and Telegram has not brought it here: it is shown in its chat. */
    static boolean showMine(long ownerUid, int account, long dialogId, String wire, boolean relayOnly, long at, long topicId, int replyTo, String replyWire) {
        ensureLoaded();
        String id = SpiderRelayCodec.wireId(wire);
        synchronized (lock) {
            if (seen.containsKey(scoped(ownerUid, id)) || locals.containsKey(scoped(ownerUid, id)) || handled.containsKey(scoped(ownerUid, id))) {
                return false;
            }
        }
        SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
        item.type = SpiderRelayCodec.TYPE_MESSAGE;
        item.flags = relayOnly ? SpiderRelayCodec.FLAG_RELAY_ONLY : 0;
        item.userId = ownerUid;
        item.date = at;
        item.topicId = topicId;
        item.replyTo = replyTo;
        item.replyWire = replyWire == null ? null : fromHex(replyWire);
        Spidergram.Body body = Spidergram.openMine(ownerUid, dialogId, wire);
        SpiderMedia.Descriptor media = body != null ? null : Spidergram.openMyMedia(ownerUid, dialogId, wire);
        if (body != null || media != null) {
            markHandled(ownerUid, id); // the mailbox gives this device its own letters too
        }
        return (body != null || media != null) && showLocal(ownerUid, account, dialogId, item, body, media, wire, id, true, relayOnly, true, false);
    }

    static boolean isShown(long ownerUid, long dialogId, String wireId) {
        ensureLoaded();
        synchronized (lock) {
            Seen s = seen.get(scoped(ownerUid, wireId));
            return s != null && s.dialogId == dialogId && s.msgId > 0;
        }
    }

    /** SpiderLater works on this thread: its requests go one after another with those of the mailboxes. */
    static void post(Runnable what, long delayMs) {
        queue.postRunnable(what, delayMs);
    }

    static void cancel(Runnable what) {
        queue.cancelRunnable(what);
    }

    /** SpiderLater: one request; null without an answer. "error" gets the server's reason if it refused. */
    static JSONObject ask(JSONObject request, String[] error) {
        try {
            int[] status = new int[1];
            JSONObject answer = exchange(request, status, error);
            noteHealth(answer != null || status[0] == 503 || status[0] == 507 || status[0] == 400 || status[0] == 413);
            return answer;
        } catch (Throwable e) {
            noteHealth(false);
            return null;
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

    private static void markHandled(long ownerUid, String id) {
        synchronized (lock) {
            handled.put(scoped(ownerUid, id), true);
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
    private static boolean showLocal(final long ownerUid, final int account, final long dialogId, final SpiderRelayCodec.Item item, final Spidergram.Body body,
                                  final SpiderMedia.Descriptor attachment, final String wire, final String id, final boolean mine, final boolean relayOnly, final boolean news, final boolean oldFormat) {
        final boolean fresh = news && !mine;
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
        SpiderExtras extras = attachment != null ? attachment.extras : body.extras;
        if (extras == null) {
            extras = new SpiderExtras();
        }
        if (extras.replyFrom != null) {
            replyTo = 0; // a message of another chat, see below
        } else if (ref != null && ref.wireId != null) {
            replyTo = localIdForWire(ownerUid, dialogId, SpiderControl.toHex(ref.wireId));
        } else if (ref != null) {
            replyTo = findByTime(account, dialogId, ref);
        } else if (item.replyWire != null) {
            replyTo = localIdForWire(ownerUid, dialogId, SpiderControl.toHex(item.replyWire));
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
                SpiderKeys.Key key = Spidergram.keyOfWire(ownerUid, wire);
                if (key == null && SpiderCodec.kind(wire) != SpiderV2Codec.VERSION_MSG_V2) {
                    return false;
                }
                m.media = SpiderMedia.relayMedia(ownerUid, attachment, key, item.objectId, m.date);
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
            SpiderBoards.show(ownerUid, m, dialogId, extras, dialogId, item.userId, mine, m.date);
            if (extras.rich != null && !extras.hasBoard()) {
                SpiderRich.show(m, extras.rich);
            }
        }
        SpiderEntities.complete(m.message, m.entities);
        if (!m.entities.isEmpty()) {
            m.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        m.out = mine;
        m.unread = news; // not seen yet: here, or by the others if this person wrote it on another phone
        m.media_unread = false;
        m.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
        if (extras.forward != null) {
            SpiderExtras.applyForward(m, extras.forward);
        }
        if (extras.groupId != 0) {
            m.grouped_id = extras.groupId;
            m.flags |= 131072;
        }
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
        if (extras.replyFrom != null) {
            m.reply_to = Spidergram.withReplyFrom(m.reply_to, extras.replyFrom);
            m.flags |= TLRPC.MESSAGE_FLAG_REPLY;
        }
        if (extras.quote != null && m.reply_to != null) {
            SpiderExtras.applyQuote(m.reply_to, extras.quote);
        }
        extras.applyReplyItem(m.reply_to);
        extras.applyEffect(m, dialogId);
        if (fresh && attachment != null && (MessageObject.isVoiceMessage(m) || MessageObject.isRoundVideoMessage(m))) {
            m.media_unread = true; // not played yet
        }
        if (fresh && dialogId < 0 && (SpiderMentions.names(m, config.getClientUserId()) || replyMessage != null && replyTo != 0 && replyMessage.out)) {
            m.mentioned = true; // Telegram does this for what it delivers: the «@» mark and a notification
            m.media_unread = true;
        }

        if (oldFormat) {
            SpiderMarks.replaceFlags(ownerUid, dialogId, m.id, SpiderMarks.FLAG_LEGACY_FORMAT);
        } else {
            SpiderMarks.mark(ownerUid, dialogId, m.id);
        }
        try {
            if (m.media == null || m.media.ttl_seconds == 0) {
                byte[] widBytes = SpiderRelayCodec.wireIdBytes(wire);
                // What the v2 engine has opened is written down already.
                SpiderArchiveCodec.Record existingV2 = SpiderCodec.kind(wire) == SpiderV2Codec.VERSION_MSG_V2 || SpiderV2Manager.isV2Chat(ownerUid, dialogId)
                        ? SpiderArchive.get(ownerUid, widBytes) : null;
                if (existingV2 != null) {
                    existingV2.topicId = topic;
                    existingV2.replyToMsgId = replyTo > 0 ? replyTo : existingV2.replyToMsgId;
                    existingV2.replyWire = item.replyWire != null ? item.replyWire : existingV2.replyWire;
                    existingV2.groupedId = m.grouped_id != 0 ? m.grouped_id : existingV2.groupedId;
                    existingV2.relayObjectId = item.objectId;
                    existingV2.relayObjectSize = item.objectSize;
                    existingV2.flags |= SpiderArchiveCodec.FLAG_RELAY_ONLY;
                    existingV2.lockKind = SpiderArchiveCodec.LOCK_RELAY_ONLY;
                    SpiderArchive.putSync(ownerUid, existingV2);
                    SpiderArchive.markRelayPlaced(ownerUid, existingV2.wireIdHex(), m.id);
                    if (attachment != null) {
                        SpiderMedia.rememberWireForMessage(account, ownerUid, m, existingV2.wireIdHex());
                    }
                } else {
                    SpiderArchiveCodec.Record ar = new SpiderArchiveCodec.Record();
                    ar.wireId = widBytes;
                    ar.dialogId = dialogId;
                    ar.topicId = topic;
                    ar.msgId = 0;
                    ar.senderId = item.userId;
                    ar.date = m.date;
                    ar.replyToMsgId = replyTo > 0 ? replyTo : 0;
                    ar.replyWire = item.replyWire;
                    ar.groupedId = m.grouped_id;
                    ar.relayObjectId = item.objectId;
                    ar.relayObjectSize = item.objectSize;
                    int aFlags = SpiderArchiveCodec.FLAG_RELAY_ONLY;
                    if (mine) {
                        aFlags |= SpiderArchiveCodec.FLAG_OUT;
                    }
                    if (attachment != null) {
                        aFlags |= SpiderArchiveCodec.FLAG_IS_MEDIA;
                        ar.body = attachment.pack();
                    } else {
                        ar.body = Spidergram.Body.pack(ownerUid, body.text, body.entities, body.ref, body.extras);
                    }
                    aFlags = SpiderArchive.applyChannelFlags(aFlags, SpiderArchive.channelStateOf(account, dialogId, m));
                    ar.flags = aFlags;
                    ar.lockKind = SpiderArchiveCodec.LOCK_RELAY_ONLY;
                    SpiderArchive.putSync(ownerUid, ar);
                    SpiderArchive.markRelayPlaced(ownerUid, ar.wireIdHex(), m.id);
                    if (attachment != null) {
                        SpiderMedia.rememberWireForMessage(account, ownerUid, m, ar.wireIdHex());
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        Local local = new Local(ownerUid, account, dialogId, m.id, relayOnly, topic, mine, fresh);
        SpiderKeys.Key sealedWith = Spidergram.keyOfWire(ownerUid, wire);
        local.date = m.date;
        remember(ownerUid, wire, local, sealedWith == null ? 0 : sealedWith.keyId, item.userId);
        if (fresh) {
            synchronized (lock) {
                countUnread();
            }
            unreadChanged(account);
        }
        scheduleSave();

        final String sid = scoped(ownerUid, id);
        AndroidUtilities.runOnUIThread(() -> {
            synchronized (lock) {
                if (!locals.containsKey(sid)) {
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
            if (fresh) {
                SpiderPush.ring(account, m);
            }
            if (ApplicationLoader.mainInterfacePaused && controller.dialogs_dict.get(dialogId) == null) {
                return; // started by a push, no chats are loaded: they come from the database later
            }
            try {
                ArrayList<MessageObject> objects = new ArrayList<>();
                MessageObject object = new MessageObject(account, m, true, true);
                objects.add(object);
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
     * With {@code once} (what somebody else has written here, not forwarded) true means that Telegram
     * has brought this very ciphertext before, under an older number.
     */
    static boolean onTelegramCopy(long ownerUid, String wire, long dialogId, int msgId, boolean once) {
        if (ownerUid == 0 || wire == null) {
            return false;
        }
        try {
            return onTelegramCopyInternal(ownerUid, wire, dialogId, msgId, once);
        } catch (Throwable e) {
            FileLog.e(e); // called while a message is being read: never let it fail
            return false;
        }
    }

    private static boolean onTelegramCopyInternal(long ownerUid, String wire, long dialogId, int msgId, boolean once) {
        ensureLoaded();
        String id = SpiderRelayCodec.wireId(wire);
        boolean changed = false;
        Local local;
        Boolean deleted;
        synchronized (lock) {
            id = rootOf(id);
            if (msgId > 0) {
                String k = msgKey(ownerUid, dialogId, msgId);
                String first = seenWire.get(k);
                if (first != null && !first.equals(id)) {
                    versions.put(id, first); // it was edited: the new ciphertext is another version of the same message
                    id = first;
                    changed = true;
                }
                String sid = scoped(ownerUid, id);
                Seen before = seen.get(sid);
                if (once && before != null && before.msgId > 0 && before.msgId < msgId && before.dialogId == dialogId) {
                    return true; // the first one keeps its place
                }
                if (before == null || before.msgId != msgId || before.dialogId != dialogId) {
                    seen.put(sid, new Seen(ownerUid, dialogId, msgId));
                    for (Deferred d : waiting) {
                        if (d.about != null && d.ownerUid == ownerUid && d.about.equals(id)) {
                            queue.postRunnable(SpiderRelay::onDeviceDecided, 1000); // when the message is written down
                            break;
                        }
                    }
                    seenWire.put(k, id);
                    changed = true;
                }
            }
            String sid = scoped(ownerUid, id);
            local = locals.get(sid);
            deleted = msgId > 0 ? unwanted.get(sid) : null;
        }
        if (deleted != null) {
            dropTwin(ownerUid, id, dialogId, msgId, deleted);
        }
        if (msgId > 0) {
            SpiderArchive.updateMsgId(ownerUid, fromHex(id), dialogId, msgId);
        }
        if (!sealed.isEmpty()) {
            for (Iterator<Map.Entry<Long, Sealed>> it = sealed.entrySet().iterator(); it.hasNext(); ) {
                Sealed s = it.next().getValue();
                if (!s.wire.equals(wire) || SpiderKeys.uidOf(s.account) != ownerUid) {
                    continue;
                }
                if (!s.rerouted) {
                    it.remove(); // our message reached Telegram
                    changed = true;
                }
            }
        }
        if (local != null && msgId > 0 && local.ownerUid == ownerUid && local.dialogId == dialogId) {
            if (local.relayOnly) {
                // Went through the mailbox only, yet Telegram got it after all (a request that was
                // already on its way): keep the copy in its place, drop the late one.
                hide(local.account, dialogId, msgId);
            } else {
                synchronized (lock) {
                    replacedBy(ownerUid, id, local, msgId);
                }
                changed = true;
            }
        }
        if (changed) {
            scheduleSave();
        }
        return false;
    }

    /** Caller holds the lock: the Telegram twin of a copy from the mailbox is here, so the copy goes. */
    private static void replacedBy(long ownerUid, String id, final Local copy, int msgId) {
        locals.remove(scoped(ownerUid, id));
        localWire.remove(msgKey(ownerUid, copy.dialogId, copy.msgId));
        redirects.put(msgKey(ownerUid, copy.dialogId, copy.msgId), msgId);
        twins.put(msgKey(ownerUid, copy.dialogId, msgId), true);
        if (copy.unread) {
            countUnread();
            unreadChanged(copy.account);
        } else if (!copy.mine) {
            noteReadBefore(copy, msgId);
        }
        AndroidUtilities.runOnUIThread(() -> removeLocal(copy));
    }

    /** The Telegram twin of a copy that was deleted here. */
    private static void dropTwin(long ownerUid, String id, final long dialogId, final int msgId, boolean everywhere) {
        SpiderAuto.Self self = SpiderAuto.self(ownerUid, dialogId);
        if (self == null) {
            return;
        }
        if (!everywhere) {
            hide(self.account, dialogId, msgId);
            return;
        }
        final int account = self.account;
        synchronized (lock) {
            unwanted.put(scoped(ownerUid, id), false); // asked once
        }
        AndroidUtilities.runOnUIThread(() -> {
            ArrayList<Integer> ids = new ArrayList<>();
            ids.add(msgId);
            MessagesController.getInstance(account).deleteMessages(ids, null, null, dialogId, 0, true, 0);
        }, 2000);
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
    static void redirectReply(long ownerUid, TLRPC.Message message) {
        if (ownerUid == 0 || message.reply_to == null || message.reply_to.reply_to_msg_id >= 0 || message.peer_id == null) {
            return;
        }
        try {
            ensureLoaded();
            long dialogId = Spidergram.dialogOf(ownerUid, message);
            if (dialogId == 0) {
                return;
            }
            Integer to;
            synchronized (lock) {
                if (redirects.isEmpty()) {
                    return;
                }
                to = redirects.get(msgKey(ownerUid, dialogId, message.reply_to.reply_to_msg_id));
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
        return SpiderMarks.isEncrypted(message.currentAccount, message.getDialogId(), message.getId());
    }

    /** SpiderPush: this message from Telegram had been shown before, from the mailbox; it is no news. */
    static boolean cameBefore(long ownerUid, long dialogId, int msgId) {
        synchronized (lock) {
            return ownerUid != 0 && msgId > 0 && twins.containsKey(msgKey(ownerUid, dialogId, msgId));
        }
    }

    /** MessageObject: one of our messages without a Telegram id; its text can be changed like that of any other. */
    public static boolean canEdit(int account, TLRPC.Message message) {
        return SpiderLater.canChange(account, message) || message != null && message.id < 0 && message.out && message.send_state == MessageObject.MESSAGE_SEND_STATE_SENT
                && wireOf(SpiderKeys.uidOf(account), MessageObject.getDialogId(message), message.id) != null;
    }

    /** MessagesStorage: a message of the mailbox, which Telegram's unread counters do not know. */
    public static boolean isLocal(int account, TLRPC.Message message) {
        return message != null && message.id < 0 && SpiderMarks.isEncrypted(account, MessageObject.getDialogId(message), message.id);
    }

    /** The same for an id of this phone. */
    public static boolean isLocalId(int account, long dialogId, int id) {
        return id < 0 && SpiderMarks.isEncrypted(account, dialogId, id);
    }

    /**
     * MessagesStorage, before it reads the list of chats (storage queue): where the newest message is one of the
     * backup channel, the chat has it as its last one. Telegram's servers, whose word the list takes, do not know it.
     */
    public static void freshenDialogs(int account, org.telegram.SQLite.SQLiteDatabase database) {
        if (!SpiderKeys.hasAny()) {
            return;
        }
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0) {
            return;
        }
        for (SpiderKeys.ChatRef ref : SpiderKeys.allEncryptedDialogs()) {
            if (ref.ownerUid != ownerUid) {
                continue;
            }
            long dialogId = ref.dialogId;
            org.telegram.SQLite.SQLiteCursor cursor = null;
            try {
                cursor = database.queryFinalized("SELECT last_mid, date FROM dialogs WHERE did = " + dialogId);
                if (!cursor.next()) {
                    continue;
                }
                int lastId = cursor.intValue(0);
                int lastDate = cursor.intValue(1);
                cursor.dispose();
                cursor = database.queryFinalized("SELECT mid, date FROM messages_v2 WHERE uid = " + dialogId + " AND date > " + lastDate + " AND mid < 0 AND send_state = 0 ORDER BY date DESC, mid ASC LIMIT 1");
                if (cursor.next() && cursor.intValue(0) != lastId && isLocalId(account, dialogId, cursor.intValue(0))) {
                    int id = cursor.intValue(0);
                    int date = cursor.intValue(1);
                    cursor.dispose();
                    cursor = null;
                    database.executeFast("UPDATE dialogs SET last_mid = " + id + ", date = " + date + ", last_mid_group = NULL WHERE did = " + dialogId).stepThis().dispose();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
        }
    }

    /** Such a message when it is complete: it can be answered, copied and deleted like any other. */
    public static boolean isMessage(MessageObject message) {
        return viaRelay(message) && !message.isSendError();
    }

    /** ChatActivity: a mailbox message that arrives late goes where its time puts it, not to the bottom. */
    public static boolean placeByDate(MessageObject message) {
        return viaRelay(message);
    }

    // ---- local ids and wire ids -------------------------------------------------------------------

    /** The Telegram id of a copy that was shown from the mailbox first, or 0. */
    static int redirected(long ownerUid, long dialogId, int localId) {
        if (ownerUid == 0) {
            return 0;
        }
        ensureLoaded();
        synchronized (lock) {
            Integer id = redirects.get(msgKey(ownerUid, dialogId, localId));
            return id == null ? 0 : id;
        }
    }

    private static void remember(long ownerUid, String wire, Local local, int keyId, long author) {
        local.keyId = keyId;
        local.author = author;
        String id = SpiderRelayCodec.wireId(wire);
        synchronized (lock) {
            locals.put(scoped(ownerUid, id), local);
            localWire.put(msgKey(ownerUid, local.dialogId, local.msgId), id);
        }
    }

    /** Caller holds the lock: the id of the message whose edited version this may be. */
    private static String rootOf(String wireId) {
        String root = versions.get(wireId);
        return root == null ? wireId : root;
    }

    /** The wire id of an encrypted message of this chat, from the mailbox or from Telegram; null if this device has not noted it. */
    static String wireOf(long ownerUid, long dialogId, int msgId) {
        if (ownerUid == 0) {
            return null;
        }
        ensureLoaded();
        synchronized (lock) {
            return (msgId < 0 ? localWire : seenWire).get(msgKey(ownerUid, dialogId, msgId));
        }
    }

    /** True if Telegram never gets to know this message (it went through the mailbox only). */
    static boolean isRelayOnly(long ownerUid, long dialogId, int msgId) {
        if (ownerUid == 0) {
            return false;
        }
        ensureLoaded();
        synchronized (lock) {
            String id = localWire.get(msgKey(ownerUid, dialogId, msgId));
            Local l = id == null ? null : locals.get(scoped(ownerUid, id));
            return l != null && l.relayOnly;
        }
    }

    /** The wire id of a message this device knows only through the mailbox, or null. */
    private static String wireOfLocal(long ownerUid, long dialogId, int msgId) {
        if (ownerUid == 0) {
            return null;
        }
        ensureLoaded();
        synchronized (lock) {
            return localWire.get(msgKey(ownerUid, dialogId, msgId));
        }
    }

    /** The id the message with this wire id has here (local or Telegram), or 0. */
    static int localIdForWire(long ownerUid, long dialogId, String wireId) {
        if (ownerUid == 0) {
            return 0;
        }
        ensureLoaded();
        synchronized (lock) {
            String sid = scoped(ownerUid, rootOf(wireId));
            Local l = locals.get(sid);
            if (l != null && l.dialogId == dialogId) {
                return l.msgId;
            }
            Seen tg = seen.get(sid);
            return tg == null || tg.dialogId != dialogId ? 0 : tg.msgId;
        }
    }

    /** Stable root identity for a local backup message, scoped to the current account and chat. */
    static String playlistWireId(MessageObject message) {
        if (message == null || !isMessage(message)) return null;
        ensureLoaded();
        long ownerUid = SpiderKeys.uidOf(message.currentAccount);
        long dialog = message.getDialogId();
        synchronized (lock) {
            String id = localWire.get(msgKey(ownerUid, dialog, message.getId()));
            if (id == null) return null;
            String root = rootOf(id);
            Local local = locals.get(scoped(ownerUid, root));
            return local != null && local.ownerUid == ownerUid && local.dialogId == dialog ? root : null;
        }
    }

    /** 0 means no local or known Telegram copy. Never resurrect an untracked or deleted relay item. */
    static int playlistMessageId(int account, long dialog, String wireId) {
        ensureLoaded();
        long ownerUid = SpiderKeys.uidOf(account);
        synchronized (lock) {
            String sid = scoped(ownerUid, rootOf(wireId));
            Local local = locals.get(sid);
            if (local != null && local.ownerUid == ownerUid && local.dialogId == dialog) {
                Integer redirected = redirects.get(msgKey(ownerUid, dialog, local.msgId));
                if (redirected != null && redirected > 0) return redirected;
                return local.msgId;
            }
            Seen telegram = seen.get(sid);
            return telegram != null && telegram.dialogId == dialog ? Math.max(0, telegram.msgId) : 0;
        }
    }

    static SpiderKeys.Key playlistKey(int account, long dialog, String wireId) {
        ensureLoaded();
        long ownerUid = SpiderKeys.uidOf(account);
        int keyId;
        synchronized (lock) {
            Local local = locals.get(scoped(ownerUid, rootOf(wireId)));
            if (local == null || local.ownerUid != ownerUid || local.dialogId != dialog) return null;
            keyId = local.keyId;
        }
        SpiderKeys.Key key = SpiderKeys.byId(ownerUid, keyId);
        return key != null && key.dialogId == dialog ? key : null;
    }

    private static final LinkedHashMap<String, Boolean> missingPlaylistObjects = lru(256);

    static boolean playlistObjectGone(String object) {
        synchronized (lock) {
            return object != null && missingPlaylistObjects.containsKey(object);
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
                if (data == null) {
                    synchronized (lock) {
                        missingPlaylistObjects.put(objectHex, true);
                    }
                    throw new java.io.FileNotFoundException("Relay chunk " + n + " gone");
                }
                if (data.length != expected) {
                    throw new java.io.IOException("chunk " + n + ": " + data.length + " != " + expected);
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
            final long ownerUid = key != null ? key.ownerUid : SpiderKeys.uidOf(account);
            final File source = sent == null ? null : sent.source;
            if (randomId == 0 || ownerUid == 0 || wire == null || source == null || sent.relayObject != null
                    || sent.cipherSize <= 0 || sent.cipherSize > MAX_COPY_FILE || copies.putIfAbsent(randomId, true) != null) {
                return;
            }
            final BoxSpec box = activeSendBox(ownerUid, dialogId, key);
            if (box == null || !source.isFile() || source.length() != sent.plainSize || signerFor(ownerUid, dialogId) == null) {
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
                    postToBoxes(ownerUid, dialogId, Collections.singletonList(box), SpiderRelayCodec.TYPE_MESSAGE, 0, topicId, reply, null,
                            SpiderCodec.unwrapBytes(wire), 0, date, fromHex(object), cipherSize, 0);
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
            noteHealth(answer != null);
            return answer;
        } catch (Exception e) {
            noteHealth(false);
            String text = e.getMessage();
            lastError = e.getClass().getSimpleName() + (text == null ? "" : ": " + (text.length() > 120 ? text.substring(0, 120) : text));
            throw e;
        }
    }

    private static void noteHealth(boolean ok) {
        int before = failures;
        failures = ok ? 0 : Math.min(MAX_FAILURES, before + 1);
        if (before >= MAX_FAILURES != failures >= MAX_FAILURES) {
            AndroidUtilities.runOnUIThread(SpidergramUi::onRelayHealth);
        }
    }

    private static JSONObject callServer(JSONObject request) throws Exception {
        int[] status = new int[1];
        JSONObject answer = exchange(request, status);
        if (answer == null && status[0] != 200) {
            lastError = "HTTP " + status[0];
        }
        return answer;
    }

    /** One question to our server, also of {@link SpiderCircle}. Null if there is no answer to it; status[0] says why. */
    static JSONObject exchange(JSONObject request, int[] status) throws Exception {
        return exchange(request, status, null);
    }

    private static JSONObject exchange(JSONObject request, int[] status, String[] error) throws Exception {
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
            status[0] = c.getResponseCode();
            long hdrDateMs = c.getHeaderFieldDate("Date", 0L);
            if (hdrDateMs > 0L) {
                SpiderV2Manager.noteServerTime(hdrDateMs / 1000L);
            }
            if (status[0] != 200) {
                if (error != null) {
                    error[0] = "HTTP " + status[0];
                    try (InputStream in = c.getErrorStream()) {
                        byte[] chunk = new byte[512];
                        int n = in == null ? 0 : in.read(chunk);
                        String reason = n <= 0 ? "" : new JSONObject(new String(chunk, 0, n, StandardCharsets.UTF_8)).optString("error");
                        if (!reason.isEmpty()) {
                            error[0] = reason;
                        }
                    } catch (Throwable ignore) {
                    }
                }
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

    private static String boxName(long ownerUid, byte[] relayKey) {
        return ownerUid + ":" + SpiderControl.toHex(SpiderRelayCodec.box(relayKey));
    }

    private static long cursor(long ownerUid, byte[] relayKey) {
        synchronized (lock) {
            Long c = cursors.get(boxName(ownerUid, relayKey));
            if (c == null) {
                c = cursors.get(SpiderControl.toHex(SpiderRelayCodec.box(relayKey)));
            }
            return c == null ? 0 : c;
        }
    }

    private static void setCursor(long ownerUid, byte[] relayKey, long value) {
        synchronized (lock) {
            String key = boxName(ownerUid, relayKey);
            Long old = cursors.put(key, value);
            if (old != null && old == value) {
                return;
            }
        }
        scheduleSave();
    }

    /** Called on account logout: removes relay state belonging to that account only. */
    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        ensureLoaded();
        String prefix = ownerUid + ":";
        synchronized (lock) {
            cursors.keySet().removeIf(k -> k.startsWith(prefix));
            seen.keySet().removeIf(k -> k.startsWith(prefix));
            seenWire.keySet().removeIf(k -> k.startsWith(prefix));
            locals.keySet().removeIf(k -> k.startsWith(prefix));
            localWire.keySet().removeIf(k -> k.startsWith(prefix));
            redirects.keySet().removeIf(k -> k.startsWith(prefix));
            twins.keySet().removeIf(k -> k.startsWith(prefix));
            handled.keySet().removeIf(k -> k.startsWith(prefix));
            unwanted.keySet().removeIf(k -> k.startsWith(prefix));
            outdated.keySet().removeIf(k -> k.startsWith(prefix));
            seenIds.keySet().removeIf(k -> k.startsWith(prefix));
            seenSecretly.keySet().removeIf(k -> k.startsWith(prefix));
            hellos.keySet().removeIf(k -> k.startsWith(prefix));
            waiting.removeIf(d -> d.ownerUid == ownerUid);
            waitingClosed.removeIf(w -> w.optLong("ou") == ownerUid);
            deferred.removeIf(d -> d.ownerUid == ownerUid);
            countUnread();
        }
        synchronized (here) {
            here.keySet().removeIf(k -> k.startsWith(prefix));
            liveSent.keySet().removeIf(k -> k.startsWith(prefix));
        }
        scheduleSave();
    }

    // ---- storage ----------------------------------------------------------------------------------

    private static File file() {
        return new File(ApplicationLoader.getFilesDirFixed(), FILE);
    }

    private static void ensureLoaded() {
        if (loaded || ApplicationLoader.applicationContext == null) {
            return;
        }
        synchronized (fileLock) {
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
                    Pending x = new Pending(p.getString("k"), p.getString("d"), p.optLong("r"), p.optLong("t"), p.has("w") ? p.getString("w") : null, p.optInt("y"));
                    x.tag = p.has("c") ? p.getString("c") : null;
                    outbox.add(x);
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
                    long d = g.getLong("d");
                    int acc = g.getInt("a");
                    long ownerUid = g.optLong("ou");
                    if (ownerUid == 0) {
                        ownerUid = SpiderKeys.uidOf(acc);
                        if (ownerUid == 0) {
                            ownerUid = SpiderKeys.legacyOwnerOf(d);
                        }
                    }
                    Local l = new Local(ownerUid, acc, d, g.getInt("m"), g.optBoolean("o"), g.optLong("p"), g.optBoolean("mi"), g.optBoolean("u"));
                    l.keyId = g.optInt("k");
                    l.author = g.optLong("au");
                    l.date = g.optLong("dt");
                    JSONObject readers = g.optJSONObject("rd");
                    if (readers != null) {
                        l.readers = new TreeMap<>();
                        for (Iterator<String> it = readers.keys(); it.hasNext(); ) {
                            String uid = it.next();
                            l.readers.put(Long.parseLong(uid), readers.optLong(uid));
                        }
                    }
                    String rawId = g.getString("i");
                    int colon = rawId.indexOf(':');
                    String wireId = colon > 0 ? rawId.substring(colon + 1) : rawId;
                    locals.put(scoped(ownerUid, wireId), l);
                    localWire.put(msgKey(ownerUid, l.dialogId, l.msgId), wireId);
                }
                a = o.optJSONArray("ghosts"); // spider.11: copies that wait for their Telegram copy
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject g = a.getJSONObject(i);
                    long d = g.getLong("d");
                    int acc = g.getInt("a");
                    long ownerUid = SpiderKeys.uidOf(acc);
                    if (ownerUid == 0) {
                        ownerUid = SpiderKeys.legacyOwnerOf(d);
                    }
                    Local l = new Local(ownerUid, acc, d, g.getInt("m"), false, g.optLong("p"), false, false);
                    String wireId = g.getString("i");
                    locals.put(scoped(ownerUid, wireId), l);
                    localWire.put(msgKey(ownerUid, l.dialogId, l.msgId), wireId);
                }
                a = o.optJSONArray("seen");
                for (int i = 0; a != null && i < a.length(); i++) {
                    Object v = a.get(i);
                    if (v instanceof JSONArray) {
                        JSONArray arr = (JSONArray) v;
                        String rawKey = arr.getString(0);
                        int msgId = arr.optInt(1);
                        long d = arr.optLong(2);
                        long ownerUid = arr.length() > 3 ? arr.optLong(3) : 0;
                        int colon = rawKey.indexOf(':');
                        String wireId = colon > 0 ? rawKey.substring(colon + 1) : rawKey;
                        if (ownerUid == 0 && colon > 0) {
                            try {
                                ownerUid = Long.parseLong(rawKey.substring(0, colon));
                            } catch (NumberFormatException ignore) {
                            }
                        }
                        if (ownerUid == 0) {
                            ownerUid = SpiderKeys.legacyOwnerOf(d);
                        }
                        if (ownerUid != 0) {
                            Seen x = new Seen(ownerUid, d, msgId);
                            seen.put(scoped(ownerUid, wireId), x);
                            if (x.dialogId != 0 && x.msgId > 0) {
                                seenWire.put(msgKey(ownerUid, x.dialogId, x.msgId), wireId);
                            }
                        }
                    } else {
                        long defUid = SpiderKeys.defaultOwnerUid();
                        if (defUid != 0) {
                            seen.put(scoped(defUid, String.valueOf(v)), new Seen(defUid, 0, 0));
                        }
                    }
                }
                JSONObject w2 = o.optJSONObject("versions");
                for (Iterator<String> it = w2 == null ? null : w2.keys(); it != null && it.hasNext(); ) {
                    String k = it.next();
                    versions.put(k, w2.getString(k));
                }
                long defUid = SpiderKeys.defaultOwnerUid();
                JSONObject un = o.optJSONObject("unwanted");
                for (Iterator<String> it = un == null ? null : un.keys(); it != null && it.hasNext(); ) {
                    String k = it.next();
                    unwanted.put(k.indexOf(':') > 0 ? k : (defUid != 0 ? scoped(defUid, k) : k), un.optBoolean(k));
                }
                a = o.optJSONArray("outdated");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONArray x = a.getJSONArray(i);
                    outdated.put(x.getString(0), new Outdated(x.getLong(1), x.getLong(2)));
                }
                a = o.optJSONArray("handled");
                for (int i = 0; a != null && i < a.length(); i++) {
                    String k = a.getString(i);
                    handled.put(k.indexOf(':') > 0 ? k : (defUid != 0 ? scoped(defUid, k) : k), true);
                }
                JSONObject seenLater = o.optJSONObject("seenIds");
                for (Iterator<String> it = seenLater == null ? null : seenLater.keys(); it != null && it.hasNext(); ) {
                    String k = it.next();
                    JSONArray ids = seenLater.getJSONArray(k);
                    ArrayList<String> list = new ArrayList<>();
                    for (int i = 0; i < ids.length(); i++) {
                        list.add(ids.getString(i));
                    }
                    String sk = k.indexOf(':') > 0 ? k : (defUid != 0 ? defUid + ":" + k : null);
                    if (sk != null) {
                        seenIds.put(sk, list);
                    }
                }
                seenLater = o.optJSONObject("seenSecretly");
                for (Iterator<String> it = seenLater == null ? null : seenLater.keys(); it != null && it.hasNext(); ) {
                    String k = it.next();
                    JSONArray ids = seenLater.getJSONArray(k);
                    ArrayList<String> list = new ArrayList<>();
                    for (int i = 0; i < ids.length(); i++) {
                        list.add(ids.getString(i));
                    }
                    seenSecretly.put(k, list);
                }
                registered = o.optString("reg");
                registeredAt = o.optLong("regAt");
                a = o.optJSONArray("hellos");
                for (int i = 0; a != null && i < a.length(); i++) {
                    hellos.put(a.getString(i), true);
                }
                a = o.optJSONArray("deferred");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject w = a.getJSONObject(i);
                    long dl = w.getLong("dl");
                    long ou = w.optLong("ou");
                    if (ou == 0) {
                        ou = SpiderKeys.legacyOwnerOf(dl);
                    }
                    if (ou != 0) {
                        deferred.add(new Deferred(ou, dl, Base64.decode(w.getString("k"), Base64.NO_WRAP), Base64.decode(w.getString("d"), Base64.NO_WRAP), w.optLong("t"), w.optBoolean("s")));
                    }
                }
                a = o.optJSONArray("waiting");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject w = a.getJSONObject(i);
                    long dl = w.getLong("dl");
                    long ou = w.optLong("ou");
                    if (ou == 0) {
                        ou = SpiderKeys.legacyOwnerOf(dl);
                    }
                    String stored = w.has("w") ? w.getString("w") : null;
                    byte[] relayKey, raw;
                    if (stored != null) {
                        boolean[] lost = new boolean[1];
                        byte[] both = SpiderKeys.unwrap(stored, lost);
                        if (both == null || both.length < 1 || both.length < 1 + (both[0] & 0xff)) {
                            if (!lost[0] && both == null && w.optLong("t") > SpiderKeys.now()) {
                                waitingClosed.add(w); // cannot be opened this time: kept for the next start
                            }
                            continue;
                        }
                        relayKey = Arrays.copyOfRange(both, 1, 1 + (both[0] & 0xff));
                        raw = Arrays.copyOfRange(both, 1 + relayKey.length, both.length);
                    } else { // as versions before wrote it
                        relayKey = Base64.decode(w.getString("k"), Base64.NO_WRAP);
                        raw = Base64.decode(w.getString("d"), Base64.NO_WRAP);
                    }
                    if (ou != 0) {
                        Deferred x = new Deferred(ou, dl, relayKey, raw, w.optLong("t"), w.optBoolean("s"));
                        x.stored = stored;
                        x.undecided = w.has("u") ? w.getString("u") : null;
                        waiting.add(x);
                    }
                }
                a = o.optJSONArray("redirects");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONArray r = a.getJSONArray(i);
                    String rk = r.getString(0);
                    if (rk.indexOf(':') != rk.lastIndexOf(':')) {
                        redirects.put(rk, r.getInt(1));
                    } else if (defUid != 0) {
                        redirects.put(defUid + ":" + rk, r.getInt(1));
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            countUnread();
            HashMap<Integer, Boolean> accounts = new HashMap<>();
            for (Local l : locals.values()) {
                if (l.unread) {
                    accounts.put(l.account, true);
                }
            }
            for (int account : accounts.keySet()) {
                unreadChanged(account);
            }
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
        saveSync();
    }

    private static boolean saveSync() {
        synchronized (fileLock) {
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
                    if (p.days != 0) {
                        x.put("y", p.days);
                    }
                    if (p.tag != null) {
                        x.put("c", p.tag);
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
                    JSONObject x = new JSONObject().put("i", e.getKey()).put("ou", l.ownerUid).put("a", l.account).put("d", l.dialogId).put("m", l.msgId).put("o", l.relayOnly).put("p", l.topicId);
                    if (l.mine) {
                        x.put("mi", true);
                    }
                    if (l.unread) {
                        x.put("u", true).put("dt", l.date);
                    }
                    if (l.keyId != 0) {
                        x.put("k", l.keyId);
                    }
                    if (l.author != 0) {
                        x.put("au", l.author);
                    }
                    if (l.readers != null && !l.readers.isEmpty()) {
                        JSONObject readers = new JSONObject();
                        for (Map.Entry<Long, Long> r : l.readers.entrySet()) {
                            readers.put(Long.toString(r.getKey()), (long) r.getValue());
                        }
                        x.put("rd", readers);
                    }
                    a.put(x);
                }
                o.put("locals", a);
                a = new JSONArray();
                for (Map.Entry<String, Seen> e : seen.entrySet()) {
                    a.put(new JSONArray().put(e.getKey()).put(e.getValue().msgId).put(e.getValue().dialogId).put(e.getValue().ownerUid));
                }
                o.put("seen", a);
                o.put("versions", new JSONObject(versions));
                o.put("unwanted", new JSONObject(unwanted));
                a = new JSONArray();
                for (Map.Entry<String, Outdated> e : outdated.entrySet()) {
                    a.put(new JSONArray().put(e.getKey()).put(e.getValue().author).put(e.getValue().dialogId));
                }
                o.put("outdated", a);
                a = new JSONArray();
                for (String id : handled.keySet()) {
                    a.put(id);
                }
                o.put("handled", a);
                a = new JSONArray();
                for (JSONObject w : waitingClosed) {
                    a.put(w);
                }
                for (Deferred d : waiting) {
                    a.put(new JSONObject().put("ou", d.ownerUid).put("dl", d.dialogId).put("w", d.stored()).put("t", d.due).put("s", d.sealed).put("u", d.undecided));
                }
                o.put("waiting", a);
                a = new JSONArray();
                for (Deferred d : deferred) {
                    a.put(new JSONObject().put("ou", d.ownerUid).put("dl", d.dialogId).put("k", b64(d.relayKey)).put("d", b64(d.raw)).put("t", d.due).put("s", d.sealed));
                }
                o.put("deferred", a);
                JSONObject seenLater = new JSONObject();
                for (Map.Entry<String, ArrayList<String>> e : seenIds.entrySet()) {
                    seenLater.put(e.getKey(), new JSONArray(e.getValue()));
                }
                o.put("seenIds", seenLater);
                if (!seenSecretly.isEmpty()) {
                    seenLater = new JSONObject();
                    for (Map.Entry<String, ArrayList<String>> e : seenSecretly.entrySet()) {
                        seenLater.put(e.getKey(), new JSONArray(e.getValue()));
                    }
                    o.put("seenSecretly", seenLater);
                }
                o.put("reg", registered).put("regAt", registeredAt);
                o.put("hellos", new JSONArray(hellos.keySet()));
                a = new JSONArray();
                for (Map.Entry<String, Integer> e : redirects.entrySet()) {
                    a.put(new JSONArray().put(e.getKey()).put(e.getValue()));
                }
                o.put("redirects", a);
                text = o.toString();
            } catch (Throwable e) {
                FileLog.e(e);
                return false;
            }
        }
        File f = file();
        if (f == null) {
            return false;
        }
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
        if (!tmp.renameTo(f)) {
            FileLog.e("spidergram relay: cannot save state");
            return false;
        }
        return true;
        }
    }
}
