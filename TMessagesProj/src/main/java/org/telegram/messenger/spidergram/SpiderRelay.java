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
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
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
 * Sending: every encrypted text message and every key-exchange message is posted to the mailbox of
 * its group key, signed by this device, at the moment it is handed to Telegram. Telegram keeps the
 * message in its own queue (with the same ciphertext, see {@link #reuse}) and delivers it when it
 * can, so the chat's history on Telegram stays complete.
 *
 * Receiving: while the app is open and Telegram cannot connect, the mailboxes of the chats are
 * polled every few seconds (every 20 seconds while Telegram works and an encrypted chat is open).
 * A message from the mailbox is shown at once as a local message ("ghost") in its chat and topic;
 * when its Telegram copy arrives (same wire text), the ghost is removed and the real one stays.
 */
public final class SpiderRelay {

    static final String URL = "https://functions.yandexcloud.net/d4e91natrhc78fg4tu0p";

    private static final long FAST_MS = 3_000;
    private static final long SLOW_MS = 20_000;
    private static final long RETRY_MS = 10_000;
    private static final int KEYS_PER_CHAT = 2;
    private static final int MAX_BOXES = 8;
    private static final int MAX_SEEN = 4000;
    private static final int MAX_HANDLED = 2000;
    private static final int MAX_SEALED = 100;
    private static final int MAX_OUTBOX = 200;
    private static final long SEALED_TTL = 3L * 24 * 3600;
    private static final long OUTBOX_TTL = 2L * 24 * 3600;
    private static final long GHOST_TTL = 30L * 24 * 3600;
    private static final String FILE = "spidergram_relay.json";

    private static final DispatchQueue queue = new DispatchQueue("spiderRelay");
    private static final Object lock = new Object();
    private static boolean loaded;
    private static boolean saveQueued;
    private static boolean observing;

    /** Mailbox cursors: box (hex) -> last item read. */
    private static final HashMap<String, Long> cursors = new HashMap<>();
    /** Posts waiting for the server. */
    private static final ArrayList<Pending> outbox = new ArrayList<>();
    /** What this device sealed for Telegram, by random_id, until its Telegram copy is seen. */
    private static final ConcurrentHashMap<Long, Sealed> sealed = new ConcurrentHashMap<>();
    /** Wire ids of messages that came from Telegram (newest last). */
    private static final LinkedHashMap<String, Boolean> seen = lru(MAX_SEEN);
    /** Wire ids of mailbox items already acted on. */
    private static final LinkedHashMap<String, Boolean> handled = lru(MAX_HANDLED);
    /** Messages shown from the mailbox, by wire id. */
    private static final ConcurrentHashMap<String, Ghost> ghosts = new ConcurrentHashMap<>();
    /** "dialogId:messageId" of the ghosts, for the chat's drawing code. */
    private static final ConcurrentHashMap<String, Boolean> ghostIds = new ConcurrentHashMap<>();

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

        Pending(String k, String d, long randomId, long added) {
            this.k = k;
            this.d = d;
            this.randomId = randomId;
            this.added = added;
        }
    }

    private static final class Sealed {
        final int keyId;
        final String wire;
        final long time;
        volatile boolean delivered;

        Sealed(int keyId, String wire, long time, boolean delivered) {
            this.keyId = keyId;
            this.wire = wire;
            this.time = time;
            this.delivered = delivered;
        }
    }

    private static final class Ghost {
        final int account;
        final long dialogId;
        final int messageId;
        final long topicId;
        final long time;

        Ghost(int account, long dialogId, int messageId, long topicId, long time) {
            this.account = account;
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.topicId = topicId;
            this.time = time;
        }
    }

    private static <K> LinkedHashMap<K, Boolean> lru(final int max) {
        return new LinkedHashMap<K, Boolean>(64, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, Boolean> eldest) {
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
            wake();
        } catch (Throwable e) {
            FileLog.e(e);
        }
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
            schedule(SLOW_MS);
        }
    }

    private static void tickInternal() {
        ensureLoaded();
        flushOutbox();
        if (ApplicationLoader.mainInterfacePaused) {
            return; // onAppResumed starts again
        }
        List<Long> dialogs = SpiderKeys.dialogsWithKeys();
        if (dialogs.isEmpty()) {
            return;
        }
        boolean down = telegramDown();
        boolean chatOpen = SpiderKeys.hasKeys(SpidergramUi.openDialogId());
        if (!down && !chatOpen) {
            return; // idle; an opened chat or a lost connection wakes it
        }
        boolean more = false;
        try {
            more = poll(dialogs);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        schedule(more ? 200 : down ? FAST_MS : SLOW_MS);
    }

    /** True if no account can reach Telegram right now. */
    private static boolean telegramDown() {
        boolean any = false;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) {
                continue;
            }
            int state = ConnectionsManager.getInstance(a).getConnectionState();
            if (state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating) {
                return false;
            }
            any = true;
        }
        return any;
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
            Sealed s = sealed.get(randomId);
            return s != null && s.keyId == key.keyId ? s.wire : null;
        } catch (Throwable e) {
            FileLog.e(e); // the backup channel must never stop a message from going to Telegram
            return null;
        }
    }

    /** Spidergram.wireSendMessage: an encrypted text message is being handed to Telegram. */
    static void onSealed(long dialogId, SpiderKeys.Key key, long randomId, long topicId, int replyTo, String wire) {
        if (randomId == 0 || key == null || wire == null) {
            return;
        }
        try {
            ensureLoaded();
            Sealed previous = sealed.get(randomId);
            if (previous != null && previous.wire.equals(wire)) {
                return; // the same message serialized again: posted already
            }
            sealed.put(randomId, new Sealed(key.keyId, wire, SpiderKeys.now(), false));
            scheduleSave();
            post(dialogId, Collections.singletonList(key), SpiderRelayCodec.TYPE_MESSAGE, topicId, replyTo, wire, randomId);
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
            post(dialogId, keys.subList(0, Math.min(KEYS_PER_CHAT, keys.size())), SpiderRelayCodec.TYPE_CONTROL, 0, 0, wire, 0);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void post(long dialogId, List<SpiderKeys.Key> keys, byte type, long topicId, int replyTo, String wire, long randomId) {
        SpiderAuto.Self self = SpiderAuto.self(dialogId);
        byte[] envelope = SpiderCodec.unwrapBytes(wire);
        if (self == null || envelope == null || envelope.length > SpiderRelayCodec.MAX_ENVELOPE) {
            return;
        }
        SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
        item.type = type;
        item.userId = self.uid;
        item.deviceId = self.identity.bundle.deviceId;
        item.date = SpiderKeys.now();
        item.topicId = topicId;
        item.replyTo = replyTo;
        item.envelope = envelope;
        final ArrayList<Pending> posts = new ArrayList<>();
        for (SpiderKeys.Key key : keys) {
            byte[] relayKey = SpiderRelayCodec.relayKey(key.secret);
            byte[] raw = SpiderRelayCodec.seal(item, relayKey, self.identity.ed25519Private);
            posts.add(new Pending(b64(relayKey), b64(raw), randomId, SpiderKeys.now()));
        }
        queue.postRunnable(() -> {
            ensureLoaded();
            synchronized (lock) {
                outbox.addAll(posts);
                while (outbox.size() > MAX_OUTBOX) {
                    outbox.remove(0);
                }
            }
            scheduleSave();
            flush.run();
        });
    }

    private static void flushOutbox() {
        ArrayList<Pending> todo;
        synchronized (lock) {
            long cutoff = SpiderKeys.now() - OUTBOX_TTL;
            for (Iterator<Pending> it = outbox.iterator(); it.hasNext(); ) {
                if (it.next().added < cutoff) {
                    it.remove();
                }
            }
            todo = new ArrayList<>(outbox);
        }
        if (todo.isEmpty()) {
            return;
        }
        boolean delivered = false;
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
                if (s != null && !s.delivered) {
                    s.delivered = true;
                    delivered = true;
                }
            }
            scheduleSave();
        }
        if (delivered) {
            AndroidUtilities.runOnUIThread(SpidergramUi::redrawOpenChat);
        }
    }

    // ---- receiving --------------------------------------------------------------------------------

    /** Polls the mailboxes of these chats; true if the server has more right away. */
    private static boolean poll(List<Long> dialogs) throws Exception {
        ArrayList<Long> boxDialogs = new ArrayList<>();
        ArrayList<byte[]> boxKeys = new ArrayList<>();
        for (long dialogId : dialogs) {
            if (SpiderAuto.self(dialogId) == null) {
                continue;
            }
            List<SpiderKeys.Key> keys = SpiderKeys.keys(dialogId);
            for (int i = 0; i < keys.size() && i < KEYS_PER_CHAT; i++) {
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
                onItem(dialogId, relayKey, Base64.decode(it.optString("d"), Base64.NO_WRAP));
            } catch (Throwable e) {
                FileLog.e(e);
            }
            cursor = Math.max(cursor, seq);
        }
        setCursor(relayKey, cursor);
    }

    private static void onItem(long dialogId, byte[] relayKey, byte[] raw) {
        SpiderRelayCodec.Item item = SpiderRelayCodec.parse(raw);
        if (item == null || isMyUser(item.userId)) {
            return; // our own posts are in the chat already
        }
        SpiderAuto.Self self = SpiderAuto.self(dialogId);
        SpiderControl.Bundle sender = SpiderAuto.pinned(item.userId, item.deviceId);
        if (self == null || sender == null || !SpiderRelayCodec.verify(raw, relayKey, sender.ed25519)) {
            return; // only devices met in the key exchange; anything else waits for Telegram
        }
        String wire = SpiderCodec.wrapBytes(item.envelope);
        String id = SpiderRelayCodec.wireId(wire);
        synchronized (lock) {
            if (seen.containsKey(id) || handled.containsKey(id) || ghosts.containsKey(id)) {
                return;
            }
            handled.put(id, true);
        }
        scheduleSave();
        int kind = SpiderCodec.kind(wire);
        if (item.type == SpiderRelayCodec.TYPE_CONTROL) {
            if (kind == SpiderCodec.CONTROL) {
                SpiderAuto.onRelayControl(dialogId, item.userId, wire, item.date);
            }
            return;
        }
        if (kind != SpiderCodec.VERSION) {
            return;
        }
        Spidergram.Body body = Spidergram.openRelay(dialogId, item.userId, wire);
        if (body != null) {
            showGhost(self.account, dialogId, item, body, id);
        }
    }

    /** Shows a message from the mailbox in its chat as a local message. */
    private static void showGhost(final int account, final long dialogId, final SpiderRelayCodec.Item item, final Spidergram.Body body, final String id) {
        AndroidUtilities.runOnUIThread(() -> {
            synchronized (lock) {
                if (seen.containsKey(id)) {
                    return; // the Telegram copy came in the meantime
                }
            }
            try {
                MessagesController controller = MessagesController.getInstance(account);
                TLRPC.Chat chat = controller.getChat(-dialogId);
                boolean forum = ChatObject.isForum(chat);
                long now = SpiderKeys.now();

                TLRPC.TL_message m = new TLRPC.TL_message();
                UserConfig config = UserConfig.getInstance(account);
                m.id = config.getNewMessageId();
                config.saveConfig(false);
                m.dialog_id = dialogId;
                m.peer_id = controller.getPeer(dialogId);
                m.from_id = new TLRPC.TL_peerUser();
                m.from_id.user_id = item.userId;
                m.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
                m.date = (int) Math.max(now - GHOST_TTL, Math.min(item.date, now));
                m.message = body.text;
                m.entities = body.entities;
                if (!body.entities.isEmpty()) {
                    m.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
                }
                m.media = new TLRPC.TL_messageMediaEmpty();
                m.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
                m.out = false;
                m.unread = false;
                m.media_unread = false;
                m.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
                long topic = forum ? Math.max(1, item.topicId) : 0;
                int replyTo = item.replyTo == topic ? 0 : item.replyTo;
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
                }

                Ghost ghost = new Ghost(account, dialogId, m.id, topic, now);
                ghosts.put(id, ghost);
                ghostIds.put(dialogId + ":" + m.id, true);
                scheduleSave();

                ArrayList<MessageObject> objects = new ArrayList<>();
                objects.add(new MessageObject(account, m, true, true));
                controller.updateInterfaceWithMessages(dialogId, objects, 0);
                NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
                ArrayList<TLRPC.Message> list = new ArrayList<>();
                list.add(m);
                MessagesStorage.getInstance(account).putMessages(list, false, true, false, 0, 0, 0);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        });
    }

    /**
     * Spidergram.onMessage: an encrypted message came from Telegram (network or local database).
     * Its mailbox copy is not needed any more, and a ghost of it is removed.
     */
    static void onTelegramCopy(String wire) {
        if (wire == null) {
            return;
        }
        try {
            onTelegramCopyInternal(wire);
        } catch (Throwable e) {
            FileLog.e(e); // called while a message is being read: never let it fail
        }
    }

    private static void onTelegramCopyInternal(String wire) {
        ensureLoaded();
        String id = SpiderRelayCodec.wireId(wire);
        boolean added;
        synchronized (lock) {
            added = seen.put(id, true) == null;
        }
        if (!sealed.isEmpty()) {
            for (Iterator<Map.Entry<Long, Sealed>> it = sealed.entrySet().iterator(); it.hasNext(); ) {
                if (it.next().getValue().wire.equals(wire)) {
                    it.remove(); // our own message reached Telegram
                    added = true;
                }
            }
        }
        final Ghost ghost = ghosts.remove(id);
        if (ghost != null) {
            ghostIds.remove(ghost.dialogId + ":" + ghost.messageId);
            AndroidUtilities.runOnUIThread(() -> removeGhost(ghost));
            added = true;
        }
        if (added) {
            scheduleSave();
        }
    }

    private static void removeGhost(Ghost ghost) {
        try {
            ArrayList<Integer> ids = new ArrayList<>();
            ids.add(ghost.messageId);
            MessagesController.getInstance(ghost.account).deleteMessages(ids, null, null, ghost.dialogId, ghost.topicId > 1 ? (int) ghost.topicId : 0, false, 0, true);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ---- what the chat draws ----------------------------------------------------------------------

    /** A message shown from the mailbox (not yet from Telegram). */
    public static boolean isGhost(long dialogId, int messageId) {
        return messageId < 0 && !ghostIds.isEmpty() && ghostIds.containsKey(dialogId + ":" + messageId);
    }

    /** Our message still waits in Telegram's queue, but the mailbox has delivered it. */
    public static boolean isRelayed(MessageObject message) {
        if (message == null || message.messageOwner == null || message.getId() >= 0 || sealed.isEmpty()) {
            return false;
        }
        Sealed s = sealed.get(message.messageOwner.random_id);
        return s != null && s.delivered;
    }

    // ---- server -----------------------------------------------------------------------------------

    private static JSONObject call(JSONObject request) throws Exception {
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
                JSONObject c = o.optJSONObject("cursors");
                if (c != null) {
                    for (Iterator<String> it = c.keys(); it.hasNext(); ) {
                        String k = it.next();
                        cursors.put(k, c.optLong(k));
                    }
                }
                JSONArray a = o.optJSONArray("outbox");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject p = a.getJSONObject(i);
                    outbox.add(new Pending(p.getString("k"), p.getString("d"), p.optLong("r"), p.optLong("t")));
                }
                a = o.optJSONArray("sealed");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject s = a.getJSONObject(i);
                    if (s.optLong("t") > now - SEALED_TTL) {
                        sealed.put(s.getLong("r"), new Sealed(s.getInt("k"), s.getString("w"), s.optLong("t"), s.optBoolean("d")));
                    }
                }
                a = o.optJSONArray("ghosts");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject g = a.getJSONObject(i);
                    if (g.optLong("t") > now - GHOST_TTL) {
                        Ghost ghost = new Ghost(g.getInt("a"), g.getLong("d"), g.getInt("m"), g.optLong("p"), g.optLong("t"));
                        ghosts.put(g.getString("i"), ghost);
                        ghostIds.put(ghost.dialogId + ":" + ghost.messageId, true);
                    }
                }
                a = o.optJSONArray("seen");
                for (int i = 0; a != null && i < a.length(); i++) {
                    seen.put(a.getString(i), true);
                }
                a = o.optJSONArray("handled");
                for (int i = 0; a != null && i < a.length(); i++) {
                    handled.put(a.getString(i), true);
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
                JSONObject o = new JSONObject();
                JSONObject c = new JSONObject();
                for (Map.Entry<String, Long> e : cursors.entrySet()) {
                    c.put(e.getKey(), e.getValue());
                }
                o.put("cursors", c);
                JSONArray a = new JSONArray();
                for (Pending p : outbox) {
                    a.put(new JSONObject().put("k", p.k).put("d", p.d).put("r", p.randomId).put("t", p.added));
                }
                o.put("outbox", a);
                a = new JSONArray();
                ArrayList<Map.Entry<Long, Sealed>> entries = new ArrayList<>(sealed.entrySet());
                Collections.sort(entries, (x, y) -> Long.compare(y.getValue().time, x.getValue().time));
                for (int i = 0; i < entries.size(); i++) {
                    Map.Entry<Long, Sealed> e = entries.get(i);
                    if (i >= MAX_SEALED) {
                        sealed.remove(e.getKey());
                        continue;
                    }
                    Sealed s = e.getValue();
                    a.put(new JSONObject().put("r", e.getKey()).put("k", s.keyId).put("w", s.wire).put("t", s.time).put("d", s.delivered));
                }
                o.put("sealed", a);
                a = new JSONArray();
                for (Map.Entry<String, Ghost> e : ghosts.entrySet()) {
                    Ghost g = e.getValue();
                    a.put(new JSONObject().put("i", e.getKey()).put("a", g.account).put("d", g.dialogId).put("m", g.messageId).put("p", g.topicId).put("t", g.time));
                }
                o.put("ghosts", a);
                a = new JSONArray();
                for (String id : seen.keySet()) {
                    a.put(id);
                }
                o.put("seen", a);
                a = new JSONArray();
                for (String id : handled.keySet()) {
                    a.put(id);
                }
                o.put("handled", a);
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
