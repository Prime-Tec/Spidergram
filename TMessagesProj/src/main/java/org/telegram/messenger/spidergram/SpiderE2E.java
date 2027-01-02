/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.util.Base64;
import android.util.Log;
import android.view.View;

import androidx.core.app.NotificationCompat;
import androidx.core.app.RemoteInput;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.WearReplyReceiver;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AnimatedTextView;
import org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble;
import org.telegram.ui.LaunchActivity;

import android.content.DialogInterface;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.widget.TextView;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Cells.AudioPlayerCell;
import org.telegram.ui.Components.AudioPlayerAlert;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SpiderPlaylistsActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Test branch only. The app believes it is logged in, Telegram is unreachable, and the other people are
 * made of code: they talk through the mailbox server like a second phone would.
 */
public final class SpiderE2E {

    private static final String TAG = "E2E";
    static final long ME = 777001L;
    static final long ME2 = 777099L;
    static final long ME3 = 777098L;
    static final long PEER = 777002L;
    static final long PLAIN = 777003L;
    static final long GROUP_ID = 1234567890L;
    static final long GROUP = -GROUP_ID;
    static final long FORUM_ID = 2234567890L;
    static final long FORUM = -FORUM_ID;
    static final long GROUP_REKEY_ID = 1999000001L;
    static final long GROUP_REKEY = -GROUP_REKEY_ID;
    static final long GROUP_JOIN_ID = 1999000002L;
    static final long GROUP_JOIN = -GROUP_JOIN_ID;
    static final long GROUP_TRUST_SYNC_ID = 1999000003L;
    static final long GROUP_TRUST_SYNC = -GROUP_TRUST_SYNC_ID;

    static volatile boolean on;

    public static boolean isOn() {
        return on || "1".equals(property("debug.spider.e2e"));
    }

    private static int failed;
    private static int passed;

    private SpiderE2E() {
    }

    // ---- small tools -----------------------------------------------------------------------------------

    private static String property(String name) {
        try {
            return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, name);
        } catch (Throwable e) {
            return "";
        }
    }

    static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("e2e", Context.MODE_PRIVATE);
    }

    static void log(String s) {
        Log.i(TAG, s);
    }

    static void check(String name, boolean ok, Object detail) {
        if (ok) {
            passed++;
            log("PASS " + name);
        } else {
            failed++;
            log("FAIL " + name + " :: " + detail);
        }
        watch(name);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }

    interface Test {
        boolean get() throws Exception;
    }

    interface Text {
        Object get() throws Exception;
    }

    static boolean await(String name, long ms, Test t, Text detail) {
        long end = System.currentTimeMillis() + ms;
        Throwable last = null;
        while (System.currentTimeMillis() < end) {
            try {
                if (t.get()) {
                    check(name, true, null);
                    return true;
                }
            } catch (Throwable e) {
                last = e;
            }
            sleep(150);
        }
        Object d;
        try {
            d = detail == null ? "timeout" : detail.get();
        } catch (Throwable e) {
            d = e;
        }
        check(name, false, d + (last == null ? "" : " last " + last));
        return false;
    }

    static void ui(Runnable r) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            r.run(); // a helper inside a helper: it would wait for itself
            return;
        }
        CountDownLatch done = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                r.run();
            } catch (Throwable e) {
                Log.e(TAG, "ui", e);
                check("ui code", false, e);
            } finally {
                done.countDown();
            }
        });
        try {
            if (!done.await(30, TimeUnit.SECONDS)) {
                check("ui thread answers", false, "30 s");
            }
        } catch (InterruptedException ignore) {
        }
    }

    /** The script outside takes a picture of the screen and says so in a property. */
    static void shot(String name) {
        sleep(1200);
        log("SHOT " + name);
        long end = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < end && !name.equals(property("debug.spider.shot"))) {
            sleep(200);
        }
    }

    static void setFontScale(String scale) {
        log("FONT " + scale);
        long end = System.currentTimeMillis() + 15000;
        while (System.currentTimeMillis() < end && !scale.equals(property("debug.spider.font"))) {
            sleep(200);
        }
        sleep(1000);
    }

    // ---- the account -----------------------------------------------------------------------------------------

    static TLRPC.TL_user user(long id, String first, String last, String username) {
        TLRPC.TL_user u = new TLRPC.TL_user();
        u.id = id;
        u.access_hash = 1000 + id;
        u.first_name = first;
        u.last_name = last;
        u.username = username;
        u.status = new TLRPC.TL_userStatusOffline();
        u.status.expires = now() - 7200;
        u.flags |= 1 | 2 | 4 | 8 | 64;
        return u;
    }

    static int now() {
        return (int) (System.currentTimeMillis() / 1000);
    }

    static TLRPC.TL_channel group() {
        TLRPC.TL_channel c = new TLRPC.TL_channel();
        c.id = GROUP_ID;
        c.title = "Паучий чат";
        c.megagroup = true;
        c.creator = true;
        c.access_hash = 4242;
        c.photo = new TLRPC.TL_chatPhotoEmpty();
        c.date = now() - 1000000;
        c.participants_count = 3;
        c.flags |= 8192 | 131072;
        return c;
    }

    private static TLRPC.TL_channel forum() {
        TLRPC.TL_channel c = group();
        c.id = FORUM_ID;
        c.title = "Чат с темами";
        c.forum = true;
        return c;
    }

    private static TLRPC.TL_forumTopic topic(int id, String title) {
        TLRPC.TL_forumTopic t = new TLRPC.TL_forumTopic();
        t.id = id;
        t.title = title;
        t.date = now() - 900000;
        t.icon_color = 0x6FB9F0;
        t.top_message = 40 + id;
        t.read_inbox_max_id = 60;
        t.read_outbox_max_id = 60;
        t.from_id = new TLRPC.TL_peerUser();
        t.from_id.user_id = PEER;
        t.peer = new TLRPC.TL_peerChannel();
        t.peer.channel_id = FORUM_ID;
        t.notify_settings = new TLRPC.TL_peerNotifySettings();
        TLRPC.TL_messageService m = new TLRPC.TL_messageService();
        m.id = id;
        m.date = t.date;
        m.dialog_id = FORUM;
        m.peer_id = t.peer;
        m.from_id = t.from_id;
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        TLRPC.TL_messageActionTopicCreate a = new TLRPC.TL_messageActionTopicCreate();
        a.title = title;
        a.icon_color = t.icon_color;
        m.action = a;
        t.topicStartMessage = m;
        return t;
    }

    /** LaunchActivity.onCreate, before it looks for an account. */
    public static void prepare() {
        if (on || !"1".equals(property("debug.spider.e2e"))) {
            return;
        }
        on = true;
        if (UserConfig.getInstance(0).isClientActivated()) {
            return;
        }
        serverGifs = new ArrayList<>(); // a question without an answer would keep the app from asking again
        try {
            login();
        } catch (Throwable e) {
            Log.e(TAG, "login", e);
        }
    }

    private static void login() {
        TLRPC.TL_user me = user(ME, "Дима", "Тестов", "dima_test");
        me.self = true;
        me.phone = "79990000001";
        me.flags |= 16 | 1024;
        ConnectionsManager.getInstance(0).setUserId(ME);
        UserConfig config = UserConfig.getInstance(0);
        config.clearConfig();
        config.syncContacts = false;
        config.setCurrentUser(me);
        config.saveConfig(true);
        MessagesStorage storage = MessagesStorage.getInstance(0);
        for (int i = 0; i < 2; i++) { // the first opening of the database reads the folders in a step of its own
            java.util.concurrent.CountDownLatch opened = new java.util.concurrent.CountDownLatch(1);
            storage.getStorageQueue().postRunnable(opened::countDown);
            try {
                opened.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Log.e(TAG, "storage", e);
            }
        }
        storage.cleanup(true);

        TLRPC.TL_messages_dialogs d = new TLRPC.TL_messages_dialogs();
        d.users.add(me);
        d.users.add(user(PEER, "Тимофей", "Второй", "timofey_test"));
        d.users.add(user(PLAIN, "Обычный", "Собеседник", "plain_test"));
        d.chats.add(group());
        d.chats.add(forum());
        dialog(d, PEER, 100, "Старое сообщение в личке", 5000);
        dialog(d, GROUP, 50, "Старое сообщение в группе", 4000);
        dialog(d, PLAIN, 101, "А здесь шифрования нет", 3000);
        dialog(d, FORUM, 47, "Старое сообщение в теме", 6000);
        storage.putUsersAndChats(d.users, d.chats, true, true);
        MessagesController controller = MessagesController.getInstance(0);
        controller.putUsers(d.users, false);
        controller.putChats(d.chats, false);
        storage.putDialogs(d, 0);
        ArrayList<TLRPC.TL_forumTopic> topics = new ArrayList<>();
        topics.add(topic(1, "General"));
        topics.add(topic(5, "Лабы"));
        topics.add(topic(7, "Болталка"));
        topics.add(topic(9, "Прыжки"));
        storage.saveTopics(FORUM, topics, false, true, now());
        config.setDialogsLoadOffset(0, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, 1);
        config.setDialogsLoadOffset(1, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, 1);
        config.saveConfig(false);
        log("logged in");
    }

    static TLRPC.TL_message message(long dialogId, long from, int id, String text, int date) {
        return message(new TLRPC.TL_message(), dialogId, from, id, text, date);
    }

    private static TLRPC.TL_message message(TLRPC.TL_message m, long dialogId, long from, int id, String text, int date) {
        m.id = id;
        m.date = date;
        m.message = text;
        m.dialog_id = dialogId;
        if (dialogId > 0) {
            m.peer_id = new TLRPC.TL_peerUser();
            m.peer_id.user_id = dialogId;
        } else {
            m.peer_id = new TLRPC.TL_peerChannel();
            m.peer_id.channel_id = -dialogId;
        }
        if (from < 0) {
            m.from_id = new TLRPC.TL_peerChannel();
            m.from_id.channel_id = -from;
        } else {
            m.from_id = new TLRPC.TL_peerUser();
            m.from_id.user_id = from;
        }
        m.out = from == ME;
        m.media = new TLRPC.TL_messageMediaEmpty();
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID | TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        return m;
    }

    private static void dialog(TLRPC.TL_messages_dialogs d, long id, int top, String text, int ago) {
        TLRPC.TL_dialog x = new TLRPC.TL_dialog();
        x.id = id;
        if (id > 0) {
            x.peer = new TLRPC.TL_peerUser();
            x.peer.user_id = id;
        } else {
            x.peer = new TLRPC.TL_peerChannel();
            x.peer.channel_id = -id;
            x.pts = 1;
            x.flags |= 1;
        }
        x.top_message = top;
        x.read_inbox_max_id = top;
        x.read_outbox_max_id = top;
        x.notify_settings = new TLRPC.TL_peerNotifySettings();
        x.last_message_date = now() - ago;
        d.dialogs.add(x);
        d.messages.add(message(id, id > 0 ? id : PEER, top, text, now() - ago));
    }

    // ---- the other phone ------------------------------------------------------------------------------------------

    static final class Peer {
        final long uid;
        final SpiderControl.Identity id;
        private final HashMap<Long, Integer> read = new HashMap<>();
        /** Where this person writes in a forum. */
        long topic;

        Peer(long uid) {
            this.uid = uid;
            this.id = load(uid);
        }

        private static SpiderControl.Identity load(long uid) {
            String s = prefs().getString("peer" + uid, null);
            if (s != null) {
                String[] p = s.split(",");
                return new SpiderControl.Identity(new SpiderControl.Bundle(uid, Long.parseLong(p[0]), SpiderRelay.fromHex(p[1]), SpiderRelay.fromHex(p[2]), SpiderRelay.fromHex(p[3])),
                        SpiderRelay.fromHex(p[4]), SpiderRelay.fromHex(p[5]), SpiderRelay.fromHex(p[6]));
            }
            SpiderControl.Identity x = SpiderControl.Identity.generate(uid);
            prefs().edit().putString("peer" + uid, x.bundle.deviceId + "," + SpiderControl.toHex(x.bundle.ed25519) + "," + SpiderControl.toHex(x.bundle.x25519) + "," + SpiderControl.toHex(x.bundle.mlkem)
                    + "," + SpiderControl.toHex(x.ed25519Private) + "," + SpiderControl.toHex(x.x25519Private) + "," + SpiderControl.toHex(x.mlkemPrivate)).commit();
            return x;
        }

        private static SpiderKeys.Key key(long dialogId) {
            return SpiderKeys.keys(ME, dialogId).get(0);
        }

        String seal(long dialogId, String text, Spidergram.Ref ref, SpiderExtras extras) {
            SpiderKeys.Key k = key(dialogId);
            ArrayList<TLRPC.MessageEntity> none = new ArrayList<>();
            return SpiderCodec.seal(k.aeadKey, k.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, dialogId), uid, Spidergram.Body.pack(text, none, ref, extras), false, true);
        }

        void post(long dialogId, byte type, int flags, String target, byte[] envelope) throws Exception {
            post(dialogId, type, flags, target, envelope, now());
        }

        void post(long dialogId, byte type, int flags, String target, byte[] envelope, long date) throws Exception {
            post(dialogId, type, flags, target, envelope, date, null, 0);
        }

        void post(long dialogId, byte type, int flags, String target, byte[] envelope, long date, byte[] object, long objectSize) throws Exception {
            SpiderKeys.Key k = key(dialogId);
            byte[] relayKey = SpiderRelayCodec.relayKey(k.secret);
            SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
            item.type = type;
            item.flags = flags;
            item.userId = uid;
            item.deviceId = id.bundle.deviceId;
            item.date = date;
            item.replyWire = target == null ? null : SpiderRelay.fromHex(target);
            item.envelope = envelope;
            item.topicId = topic;
            item.objectId = object;
            item.objectSize = objectSize;
            byte[] raw = SpiderRelayCodec.hide(SpiderRelayCodec.seal(item, relayKey, id.ed25519Private), relayKey, SpiderRelayCodec.itemKey(k.secret));
            http(new JSONObject().put("op", "send").put("k", b64(relayKey)).put("d", b64(raw)));
        }

        /** Returns the wire id. */
        String say(long dialogId, String text) throws Exception {
            return say(dialogId, text, null, null, SpiderRelayCodec.FLAG_RELAY_ONLY);
        }

        String say(long dialogId, String text, Spidergram.Ref ref, SpiderExtras extras, int flags) throws Exception {
            String wire = seal(dialogId, text, ref, extras);
            post(dialogId, SpiderRelayCodec.TYPE_MESSAGE, flags, null, SpiderCodec.unwrapBytes(wire));
            return SpiderRelayCodec.wireId(wire);
        }

        void live(long dialogId, int action) throws Exception {
            SpiderKeys.Key k = key(dialogId);
            byte[] relayKey = SpiderRelayCodec.relayKey(k.secret);
            SpiderRelayCodec.Live l = new SpiderRelayCodec.Live();
            l.userId = uid;
            l.deviceId = id.bundle.deviceId;
            l.flags = SpiderRelayCodec.Live.NO_TELEGRAM;
            l.action = action;
            l.topicId = topic;
            http(new JSONObject().put("op", "live").put("k", b64(relayKey)).put("dev", SpiderRelayCodec.deviceName(l.deviceId, relayKey))
                    .put("d", b64(SpiderRelayCodec.sealLive(l, relayKey, SpiderRelayCodec.itemKey(k.secret)))));
        }

        private JSONObject poll(long dialogId, int after) throws Exception {
            SpiderKeys.Key k = key(dialogId);
            JSONObject b = new JSONObject().put("k", b64(SpiderRelayCodec.relayKey(k.secret))).put("after", after);
            return http(new JSONObject().put("op", "poll").put("boxes", new JSONArray().put(b))).getJSONArray("boxes").getJSONObject(0);
        }

        /** What this person's app is doing right now: the numbers of sendTyping + 1. */
        List<Integer> seesLive(long dialogId) throws Exception {
            SpiderKeys.Key k = key(dialogId);
            byte[] relayKey = SpiderRelayCodec.relayKey(k.secret);
            List<Integer> out = new ArrayList<>();
            JSONArray a = poll(dialogId, 1000000).optJSONArray("live");
            for (int i = 0; a != null && i < a.length(); i++) {
                SpiderRelayCodec.Live l = SpiderRelayCodec.openLive(Base64.decode(a.getJSONArray(i).getString(1), Base64.NO_WRAP), relayKey, SpiderRelayCodec.itemKey(k.secret));
                if (l != null && l.userId == ME) {
                    out.add(l.action);
                }
            }
            return out;
        }

        private final ArrayList<SpiderRelayCodec.Item> inbox = new ArrayList<>();

        /** The newest item of this type that the app has posted into the chat's mailbox and that has not been asked for yet. */
        SpiderRelayCodec.Item next(long dialogId, byte type) throws Exception {
            SpiderKeys.Key k = key(dialogId);
            byte[] relayKey = SpiderRelayCodec.relayKey(k.secret);
            Integer after = read.get(dialogId);
            JSONObject box = poll(dialogId, after == null ? 0 : after);
            JSONArray a = box.getJSONArray("items");
            for (int i = 0; i < a.length(); i++) {
                byte[] raw = Base64.decode(a.getJSONObject(i).getString("d"), Base64.NO_WRAP);
                if (SpiderRelayCodec.isHidden(raw)) {
                    raw = SpiderRelayCodec.unhide(raw, relayKey, SpiderRelayCodec.itemKey(k.secret));
                }
                SpiderRelayCodec.Item item = SpiderRelayCodec.parse(raw);
                read.put(dialogId, a.getJSONObject(i).getInt("s"));
                if (item == null || item.userId != ME) {
                    continue;
                }
                if (!SpiderRelayCodec.verify(raw, relayKey, SpiderAuto.self(ME, dialogId).identity.bundle.ed25519)) {
                    check("signature of item " + item.type, false, "bad");
                }
                inbox.add(item);
            }
            for (int i = 0; i < inbox.size(); i++) {
                if (inbox.get(i).type == type) {
                    return inbox.remove(i);
                }
            }
            return null;
        }

        /** Everything that is in the mailbox by now has been seen. */
        void skip(long dialogId) throws Exception {
            next(dialogId, (byte) -1);
            inbox.clear();
        }

        SpiderRelayCodec.Item await(long dialogId, byte type, String name) {
            SpiderRelayCodec.Item[] got = new SpiderRelayCodec.Item[1];
            SpiderE2E.await(name, 30000, () -> (got[0] = next(dialogId, type)) != null, null);
            return got[0];
        }

        Spidergram.Body open(long dialogId, SpiderRelayCodec.Item item) throws Exception {
            SpiderKeys.Key k = key(dialogId);
            SpiderCodec.Envelope e = SpiderCodec.parse(SpiderCodec.wrapBytes(item.envelope));
            return Spidergram.Body.unpack(SpiderCodec.open(e, k.aeadKey, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, dialogId), item.userId));
        }
    }

    private static String b64(byte[] b) {
        return Base64.encodeToString(b, Base64.NO_WRAP);
    }

    static JSONObject http(JSONObject o) throws Exception {
        for (int i = 0; ; i++) {
            try {
                return httpOnce(o);
            } catch (java.net.ConnectException e) { // nothing was sent: the network of the emulator is not always there at once
                if (i == 4) {
                    throw e;
                }
                log("note: no connection to the bench server, once more");
                sleep(2000);
            }
        }
    }

    private static JSONObject httpOnce(JSONObject o) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(SpiderRelay.URL).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.getOutputStream().write(o.toString().getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (InputStream in = c.getInputStream()) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) {
                buf.write(b, 0, n);
            }
        }
        return new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
    }

    // ---- looking into the app --------------------------------------------------------------------------------------

    static TLRPC.Message[] all(long dialogId) {
        ArrayList<TLRPC.Message> out = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        MessagesStorage storage = MessagesStorage.getInstance(0);
        storage.getStorageQueue().postRunnable(() -> {
            SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT data, read_state, send_state, mid FROM messages_v2 WHERE uid = " + dialogId + " ORDER BY date ASC");
                while (cursor.next()) {
                    NativeByteBuffer data = cursor.byteBufferValue(0);
                    TLRPC.Message m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                    m.readAttachPath(data, ME);
                    data.reuse();
                    MessageObject.setUnreadFlags(m, cursor.intValue(1));
                    m.send_state = cursor.intValue(2);
                    m.id = cursor.intValue(3);
                    m.dialog_id = dialogId;
                    out.add(m);
                }
            } catch (Throwable e) {
                Log.e(TAG, "all", e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
                done.countDown();
            }
        });
        try {
            done.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        return out.toArray(new TLRPC.Message[0]);
    }

    /** What a query gives, as text. */
    private static String rows(String sql, int columns) {
        StringBuilder sb = new StringBuilder();
        CountDownLatch done = new CountDownLatch(1);
        MessagesStorage storage = MessagesStorage.getInstance(0);
        storage.getStorageQueue().postRunnable(() -> {
            SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized(sql);
                while (cursor.next()) {
                    sb.append(" [");
                    for (int i = 0; i < columns; i++) {
                        sb.append(i == 0 ? "" : " ").append(cursor.longValue(i));
                    }
                    sb.append("]");
                }
            } catch (Throwable e) {
                sb.append(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
                done.countDown();
            }
        });
        try {
            done.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        return sb.toString();
    }

    private static void counts(String when) {
        StringBuilder sb = new StringBuilder("counts " + when + ": badge " + MessagesStorage.getInstance(0).getMainUnreadCount() + ", in memory");
        for (long d : new long[]{PEER, GROUP, PLAIN, FORUM}) {
            TLRPC.Dialog x = MessagesController.getInstance(0).dialogs_dict.get(d);
            sb.append(" ").append(d).append("=").append(x == null ? "none" : x.unread_count + "/" + x.unread_mentions_count + "+" + SpiderRelay.unreadCount(0, d, 0) + " top " + x.top_message);
        }
        log(sb.toString());
        log("  dialogs did unread mentions flags last inbox:" + rows("SELECT did, unread_count, unread_count_i, flags, last_mid, inbox_max FROM dialogs", 6));
        log("  topics id unread mentions top read:" + rows("SELECT topic_id, unread_count, unread_mentions, top_message, max_read_id FROM topics WHERE did = " + FORUM, 5));
    }

    static TLRPC.Message find(long dialogId, String text) {
        for (TLRPC.Message m : all(dialogId)) {
            if (text.equals(m.message)) {
                return m;
            }
        }
        return null;
    }

    static String dump(long dialogId) {
        StringBuilder sb = new StringBuilder();
        for (TLRPC.Message m : all(dialogId)) {
            sb.append("\n    ").append(m.id).append(m.out ? " out " : " in ").append(m.unread ? "unread " : "read ").append("st").append(m.send_state).append(" «")
                    .append(m.message == null ? "null" : m.message.substring(0, Math.min(40, m.message.length()))).append("»");
        }
        return sb.toString();
    }

    static ChatActivity chat() {
        BaseFragment f = LaunchActivity.getLastFragment();
        return f instanceof ChatActivity ? (ChatActivity) f : null;
    }

    static MessageObject shown(String text) {
        ChatActivity c = chat();
        if (c == null) {
            return null;
        }
        for (MessageObject o : new ArrayList<>(c.messages)) {
            if (o != null && o.messageOwner != null && text.equals(o.messageOwner.message)) {
                return o;
            }
        }
        return null;
    }

    private static String header() {
        ChatActivity c = chat();
        View v = c == null || c.getAvatarContainer() == null ? null : c.getAvatarContainer().getSubtitleTextView();
        CharSequence s = v instanceof SimpleTextView ? ((SimpleTextView) v).getText() : v instanceof AnimatedTextView ? ((AnimatedTextView) v).getText() : null;
        return s == null ? "null" : s.toString();
    }

    static void open(long dialogId) {
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(ChatActivity.of(dialogId)));
        await("chat " + dialogId + " opened", 30000, () -> chat() != null && chat().getDialogId() == dialogId && !chat().messages.isEmpty(), () -> LaunchActivity.getLastFragment());
        sleep(1500);
    }

    static void back() {
        ui(() -> {
            ChatActivity c = chat();
            if (c != null) {
                c.finishFragment();
            }
        });
        sleep(1500);
    }

    private static void send(long dialogId, String text, MessageObject replyTo, ChatActivity.ReplyQuote quote) {
        ui(() -> {
            SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(text, dialogId, replyTo, null, null, true, null, null, null, true, 0, 0, null, false);
            p.replyQuote = quote;
            SendMessagesHelper.getInstance(0).sendMessage(p);
        });
    }

    private static String notifications() {
        StringBuilder sb = new StringBuilder();
        NotificationManager nm = (NotificationManager) ApplicationLoader.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE);
        for (StatusBarNotification n : nm.getActiveNotifications()) {
            Notification x = n.getNotification();
            sb.append("[").append(x.extras.getCharSequence(Notification.EXTRA_TITLE)).append(" | ").append(x.extras.getCharSequence(Notification.EXTRA_TEXT))
                    .append(" | ").append(x.extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            CharSequence[] lines = x.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (lines != null && lines.length > 0) {
                sb.append(" | lines:");
                for (CharSequence line : lines) {
                    sb.append(" «").append(line).append("»");
                }
            }
            NotificationCompat.MessagingStyle style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(x);
            if (style != null) {
                sb.append(" | style(").append(style.getMessages().size()).append("):");
                for (NotificationCompat.MessagingStyle.Message m : style.getMessages()) {
                    sb.append(" <").append(m.getPerson() == null ? "" : m.getPerson().getName()).append(": ").append(m.getText()).append(">");
                }
            }
            sb.append("]");
        }
        return sb.toString();
    }

    private static int forumNotificationMessages() {
        NotificationManager nm = (NotificationManager) ApplicationLoader.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE);
        int max = 0;
        for (StatusBarNotification n : nm.getActiveNotifications()) {
            Notification x = n.getNotification();
            CharSequence title = x.extras.getCharSequence(Notification.EXTRA_TITLE);
            if (title == null || !title.toString().contains("Чат с темами")) {
                continue;
            }
            NotificationCompat.MessagingStyle style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(x);
            if (style != null) {
                max = Math.max(max, style.getMessages().size());
            } else {
                max = Math.max(max, 1);
            }
        }
        return max;
    }

    // ---- fake server for pinned dialogs ---------------------------------------------------------------------------

    private static final int SERVER_PIN_LIMIT = 5;
    private static final Object pinLock = new Object();
    private static final HashMap<Integer, ArrayList<Long>> serverPins = new HashMap<>();
    private static volatile int lastReorderCount = -1;
    private static volatile ArrayList<Long> lastReorderOrder = new ArrayList<>();
    private static volatile String lastPinError;
    private static volatile int reorderCalls;

    static long peerIdOf(TLRPC.InputPeer p) {
        if (p instanceof TLRPC.TL_inputPeerUser) {
            return p.user_id;
        } else if (p instanceof TLRPC.TL_inputPeerChat) {
            return -p.chat_id;
        } else if (p instanceof TLRPC.TL_inputPeerChannel) {
            return -p.channel_id;
        } else if (p instanceof TLRPC.TL_inputPeerSelf) {
            return ME;
        }
        return 0;
    }

    /** ConnectionsManager (e2e branch): fake Telegram server answers for pinned dialogs. */
    public static TLObject localAnswer(TLObject request, int account) {
        if (!on) {
            return null;
        }
        if (account == 0) {
            TLObject members = SpiderE2EV2.membersAnswer(request);
            if (members != null) {
                return members;
            }
            TLObject v2Mock = SpiderE2EV2.mockLocalAnswer(request, account);
            if (v2Mock != null) {
                return v2Mock;
            }
        }
        if (account == 0 && request instanceof TLRPC.TL_users_getFullUser && ((TLRPC.TL_users_getFullUser) request).id != null) {
            long id = ((TLRPC.TL_users_getFullUser) request).id.user_id;
            TLRPC.UserFull full = profiles.get(id);
            if (full != null) {
                TLRPC.TL_users_userFull r = new TLRPC.TL_users_userFull();
                r.full_user = full;
                r.users.add(MessagesController.getInstance(0).getUser(id));
                return r;
            }
        }
        if (telegramAnswers && account == 0) {
            TLObject plain = answerPlain(request);
            if (plain != null) {
                return plain;
            }
        }
        if (serverGifs != null && account == 0 && request instanceof TLRPC.TL_messages_getSavedGifs) {
            TLRPC.TL_messages_savedGifs r = new TLRPC.TL_messages_savedGifs();
            r.gifs = new ArrayList<>(serverGifs);
            return r;
        }
        if (serverFiles != null && account == 0 && request instanceof TLRPC.TL_upload_getFile) {
            TLRPC.TL_upload_getFile req = (TLRPC.TL_upload_getFile) request;
            String what = req.location.id + " " + req.location.thumb_size;
            if (!what.startsWith("5000")) { // GIFs of another stage, this Telegram does not have them
                filesAsked.add(what);
            }
            byte[] b = serverFiles.get(what);
            if (b != null) {
                try {
                    int from = (int) Math.min(b.length, req.offset), n = Math.min(b.length - from, req.limit);
                    TLRPC.TL_upload_file r = new TLRPC.TL_upload_file();
                    r.type = new TLRPC.TL_storage_fileUnknown();
                    r.bytes = new org.telegram.tgnet.NativeByteBuffer(n);
                    r.bytes.writeBytes(b, from, n);
                    r.bytes.position(0);
                    return r;
                } catch (Exception e) {
                    log("file: " + e);
                }
            }
        }
        if (request instanceof TLRPC.TL_messages_reorderPinnedDialogs) {
            TLRPC.TL_messages_reorderPinnedDialogs req = (TLRPC.TL_messages_reorderPinnedDialogs) request;
            ArrayList<Long> order = new ArrayList<>();
            for (TLRPC.InputDialogPeer idp : req.order) {
                if (idp instanceof TLRPC.TL_inputDialogPeer) {
                    long did = peerIdOf(((TLRPC.TL_inputDialogPeer) idp).peer);
                    if (did != 0) {
                        order.add(did);
                    }
                }
            }
            synchronized (pinLock) {
                lastReorderCount = order.size();
                lastReorderOrder = new ArrayList<>(order);
                reorderCalls++;
                int limit = req.folder_id == 0 ? SERVER_PIN_LIMIT : 100;
                if (order.size() > limit) {
                    lastPinError = "PINNED_DIALOGS_TOO_MUCH";
                    TLRPC.TL_error err = new TLRPC.TL_error();
                    err.code = 400;
                    err.text = "PINNED_DIALOGS_TOO_MUCH";
                    return err;
                }
                lastPinError = null;
                serverPins.put(req.folder_id, new ArrayList<>(order));
            }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_toggleDialogPin) {
            TLRPC.TL_messages_toggleDialogPin req = (TLRPC.TL_messages_toggleDialogPin) request;
            long did = req.peer instanceof TLRPC.TL_inputDialogPeer ? peerIdOf(((TLRPC.TL_inputDialogPeer) req.peer).peer) : 0;
            TLRPC.Dialog d = MessagesController.getInstance(account).dialogs_dict.get(did);
            int fid = d == null ? 0 : d.folder_id;
            synchronized (pinLock) {
                ArrayList<Long> list = serverPins.get(fid);
                if (list == null) {
                    list = new ArrayList<>();
                    serverPins.put(fid, list);
                }
                int limit = fid == 0 ? SERVER_PIN_LIMIT : 100;
                if (req.pinned) {
                    if (!list.contains(did) && list.size() >= limit) {
                        lastPinError = "PINNED_DIALOGS_TOO_MUCH";
                        TLRPC.TL_error err = new TLRPC.TL_error();
                        err.code = 400;
                        err.text = "PINNED_DIALOGS_TOO_MUCH";
                        return err;
                    }
                    list.remove(did);
                    list.add(0, did);
                } else {
                    list.remove(did);
                }
                lastPinError = null;
            }
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_getPinnedDialogs) {
            TLRPC.TL_messages_getPinnedDialogs req = (TLRPC.TL_messages_getPinnedDialogs) request;
            TLRPC.TL_messages_peerDialogs res = new TLRPC.TL_messages_peerDialogs();
            MessagesController controller = MessagesController.getInstance(account);
            ArrayList<Long> ids;
            synchronized (pinLock) {
                ArrayList<Long> stored = serverPins.get(req.folder_id);
                ids = stored == null ? new ArrayList<>() : new ArrayList<>(stored);
            }
            for (long did : ids) {
                TLRPC.Dialog cur = controller.dialogs_dict.get(did);
                TLRPC.TL_dialog copy = new TLRPC.TL_dialog();
                copy.id = did;
                copy.peer = controller.getPeer(did);
                copy.pinned = true;
                copy.folder_id = req.folder_id;
                if (cur != null) {
                    copy.top_message = cur.top_message;
                    copy.read_inbox_max_id = cur.read_inbox_max_id;
                    copy.read_outbox_max_id = cur.read_outbox_max_id;
                    copy.unread_count = cur.unread_count;
                    copy.unread_mentions_count = cur.unread_mentions_count;
                    copy.last_message_date = cur.last_message_date;
                    copy.pts = cur.pts;
                    copy.flags = cur.flags;
                }
                copy.notify_settings = new TLRPC.TL_peerNotifySettings();
                res.dialogs.add(copy);
                if (did > 0) {
                    TLRPC.User u = controller.getUser(did);
                    if (u != null) {
                        res.users.add(u);
                    }
                } else {
                    TLRPC.Chat c = controller.getChat(-did);
                    if (c != null) {
                        res.chats.add(c);
                    }
                }
            }
            res.state = new TLRPC.TL_updates_state();
            return res;
        }
        return null;
    }

    /** ConnectionsManager: the text that really goes to Telegram. */
    private static final CopyOnWriteArrayList<String> wires = new CopyOnWriteArrayList<>();

    private static volatile String canary;
    private static final CopyOnWriteArrayList<String> spotted = new CopyOnWriteArrayList<>();

    /** While {@link #canary} is set: notes every request that would carry this word readable. */
    private static void spot(TLObject request) {
        String word = canary;
        if (word == null) {
            return;
        }
        try {
            SerializedData out = new SerializedData();
            request.serializeToStream(out);
            if (new String(out.toByteArray(), StandardCharsets.ISO_8859_1).contains(new String(word.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1))) {
                spotted.add(request.getClass().getSimpleName());
            }
        } catch (Throwable e) {
            Log.e(TAG, "spot", e);
        }
    }

    public static void onWire(TLObject request) {
        spot(request);
        if (on) {
            note(request);
        }
        if (request instanceof TLRPC.TL_messages_saveDraft) {
            drafts.add((((TLRPC.TL_messages_saveDraft) request).rich_message == null ? "" : "BLOCKS ") + ((TLRPC.TL_messages_saveDraft) request).message);
        }
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            wires.add(((TLRPC.TL_messages_sendMessage) request).message);
        } else if (on && request instanceof TLRPC.TL_messages_reportMusicListen) {
            listens.add(((TLRPC.TL_messages_reportMusicListen) request).id.id);
        }
    }

    /** A message as it comes from Telegram's servers. */
    static TLRPC.Message fromTelegram(long dialogId, long from, int id, String text, int date) {
        return fromTelegram(0, dialogId, from, id, text, date);
    }

    static TLRPC.Message fromTelegram(int account, long dialogId, long from, int id, String text, int date) {
        return fromTelegram(account, dialogId, from, id, text, date, 0);
    }

    static TLRPC.Message fromTelegram(int account, long dialogId, long from, int id, String text, int date, int editDate) {
        TLRPC.TL_message raw = message(dialogId, from, id, text, date);
        raw.out = from == SpiderKeys.uidOf(account);
        if (editDate > 0) {
            raw.edit_date = editDate;
            raw.flags |= TLRPC.MESSAGE_FLAG_EDITED;
        }
        SerializedData out = new SerializedData();
        raw.serializeToStream(out);
        SerializedData in = new SerializedData(out.toByteArray());
        int prev = Spidergram.pushAccount(account);
        TLRPC.Message m;
        try {
            m = TLRPC.Message.TLdeserialize(in, in.readInt32(false), false);
        } finally {
            Spidergram.popAccount(prev);
        }
        m.unread = from != SpiderKeys.uidOf(account);
        return m;
    }

    // ---- the walk -------------------------------------------------------------------------------------------------------

    interface Stage {
        void run() throws Exception;
    }

    /** e2e/ONLY names the stages to run (the whole walk takes a quarter of an hour); empty = all of them. */
    private static String only() {
        String s = property("debug.spider.only");
        return s == null ? "" : s.trim();
    }

    /** Which part of the run this is (see e2e/run.sh): walk, update, later, or empty for all of it. */
    static String part() {
        String s = property("debug.spider.part");
        return s == null ? "" : s.trim();
    }

    static boolean isWhole() {
        return whole();
    }

    private static boolean whole() {
        return only().isEmpty();
    }

    static String keyIds(long dialogId) {
        StringBuilder sb = new StringBuilder();
        for (SpiderKeys.Key k : SpiderKeys.keys(ME, dialogId)) {
            sb.append(k.keyId).append('@').append(k.created).append(' ');
        }
        return sb.toString().trim();
    }

    /** What has to stay as it is until the restart: says after which check it has changed. */
    private static volatile boolean watching;
    private static String watched = "";

    private static void watch(String what) {
        if (!watching) {
            return;
        }
        String s = "draft " + (MediaDataController.getInstance(0).getDraft(PEER, 0) != null) + ", keys of the group " + keyIds(GROUP);
        if (!s.equals(watched)) {
            watched = s;
            log("  now " + s + " (after: " + what + ")");
        }
    }

    private static void stage(String name, Stage s) {
        if (whole() || java.util.Arrays.asList(only().split(",")).contains(name)) {
            try {
                s.run();
            } catch (Throwable e) { // the other stages do not depend on this one
                Log.e(TAG, name, e);
                check("the stage " + name + " without an exception", false, e);
                serverFiles = null;
                serverGifs = null;
                server = false;
                sells = false;
                connected = false;
                telegramUp = false;
                serverDelay = 0;
                quickFile = 0;
                canary = null;
                SpiderParts.limitForTests = 0;
            }
        }
    }

    private static boolean started;

    public static void start() {
        if (on && !started) {
            started = true;
            new Thread(() -> {
                try {
                    run();
                } catch (Throwable e) {
                    Log.e(TAG, "run", e);
                    check("no exception", false, e);
                }
                log("DONE passed " + passed + " failed " + failed);
            }, "e2e").start();
        }
    }

    private static void run() throws Exception {
        boolean afterSigkill = prefs().getBoolean("after_sigkill", false);
        if (afterSigkill) {
            passed = prefs().getInt("kill_passed", 0);
            failed = prefs().getInt("kill_failed", 0);
            prefs().edit().putBoolean("after_sigkill", false).commit();
            await("chats are listed after SIGKILL", 90000, () -> MessagesController.getInstance(0).getDialogs(0).size() >= 3, () -> MessagesController.getInstance(0).getDialogs(0).size());
            SpiderE2EV2.afterSigkill();
            stage("later", SpiderE2ELater::afterKill);
            SpiderE2EV2.runStep0AfterRestart();
            musicAfterRestart();
            multiAccountAfterLogout();
            SpiderE2EV2.verifyLogoutWipedV2();
            log("END");
            return;
        }
        boolean second = prefs().getBoolean("second", false);
        boolean afterLaterKill = prefs().getBoolean("after_later_kill", false);
        if (afterLaterKill) {
            passed = prefs().getInt("kill_passed", 0);
            failed = prefs().getInt("kill_failed", 0);
            prefs().edit().putBoolean("after_later_kill", false).commit();
        }
        await("chats are listed", 90000, () -> MessagesController.getInstance(0).getDialogs(0).size() >= 3, () -> MessagesController.getInstance(0).getDialogs(0).size());
        await("Telegram is unreachable", 60000, () -> SpiderRelay.telegramDown(0), null);
        // The profile of the other person is known, as it is after their chat was opened once with Telegram.
        ui(() -> MessagesController.getInstance(0).processUserInfo(user(PEER, "Тимофей", "Второй", "timofey_test"), profile(PEER, null), false, false, 0, null, null, 0, true));
        Peer peer = new Peer(PEER);
        if (afterLaterKill) {
            SpiderE2ELater.afterKill();
            log("END");
            return;
        }
        if (second) {
            afterRestart(peer);
            return;
        }
        SpiderAuto.e2eJoin(PEER, ME, peer.id.bundle);
        SpiderAuto.e2eJoin(GROUP, ME, peer.id.bundle);
        SpiderAuto.e2eJoin(FORUM, ME, peer.id.bundle);
        for (long d : new long[]{PEER, GROUP, FORUM}) {
            peer.post(d, SpiderRelayCodec.TYPE_HELLO, SpiderRelayCodec.FLAG_RELAY_ONLY, null, new byte[]{(byte) SpiderCaps.LEVEL});
        }
        SpiderRelay.wake();
        check("the hello of this phone is in the mailbox", peer.await(PEER, SpiderRelayCodec.TYPE_HELLO, "hello") != null, null);
        await("the other phone can read the new formats", 40000, () -> {
            SpiderRelay.wake();
            sleep(2000);
            return SpiderCaps.ready(ME, PEER) && SpiderCaps.ready(ME, GROUP) && SpiderCaps.ready(ME, FORUM);
        }, null);
        sleep(8000); // Telegram counts as gone only after a while

        stage("list", () -> listAndNotifications(peer));
        stage("private", () -> privateChat(peer));
        stage("forwards", () -> forwards(peer));
        stage("twins", () -> telegramTwins(peer));
        stage("long", () -> longText(peer));
        stage("many", () -> manyInGroup(peer));
        stage("search", () -> search(peer));
        stage("files", () -> files(peer));
        stage("gallery", () -> gallery(peer));
        stage("forwardfiles", () -> forwardFiles(peer));
        stage("voice", () -> voice(peer));
        stage("partly", () -> partly(peer));
        stage("forum", () -> forumTopics(peer));
        stage("settings", () -> settings());
        stage("reply", () -> notificationsAndReply(peer));
        stage("jumps", () -> jumps(peer));
        stage("music", () -> music(peer));
        stage("pins", () -> pins());
        stage("trust", () -> securityAndTrust());
        stage("accounts", () -> multiAccountAndTrust());
        stage("leaks", () -> leaks());
        stage("keys", () -> keyLine(peer));
        stage("boards", () -> boards(peer));
        stage("gifs", () -> gifs(peer));
        stage("stickers", () -> stickers(peer));
        stage("nocopy", () -> noCopy(peer));
        stage("parts", SpiderE2E::parts);
        stage("rich", () -> rich(peer));
        stage("share", SpiderE2EShare::run);
        stage("circle", SpiderE2E::circle);
        stage("tags", SpiderE2E::tags);
        stage("folders", SpiderE2E::folders);
        stage("ghost", () -> ghost(peer));
        stage("rich", SpiderE2E::richDraft);
        stage("release_a", () -> releaseA(peer));
        stage("release_b", () -> SpiderE2EV2.runAll(peer, false));
        stage("v2_step0", SpiderE2EV2::runStep0Checks);
        stage("v2_mail", SpiderE2EV2::mailbox);
        stage("members", SpiderE2EV2::members);
        if (!whole()) {
            stage("later", () -> SpiderE2ELater.run(peer));
            stage("later", () -> SpiderE2ELater.beforeKill(peer));
            if ("later".equals(part())) {
                prefs().edit().putBoolean("after_later_kill", true).putInt("kill_passed", passed).putInt("kill_failed", failed).commit();
                log("SIGKILL_NOW");
                sleep(60000);
                check("the app was killed", false, null);
                return;
            }
        }
        stage("last", () -> lastOne(peer));
        Integer read = MessagesController.getInstance(0).dialogs_read_inbox_max.get(PEER);
        prefs().edit().putBoolean("second", true).putInt("read", read == null ? 0 : read).commit();
        log("RESTART");
    }

    /** What notifications of encrypted chats say: the name and the text unless told otherwise. */
    private static void notifyMode(int mode) {
        SpiderSecurityPrefs.GlobalConfig c = SpiderSecurityPrefs.getGlobal(ME);
        c.notifyMode = mode;
        SpiderSecurityPrefs.setGlobal(ME, c);
    }

    private static void listAndNotifications(Peer peer) throws Exception {
        check("notifications have the text unless told otherwise", SpiderSecurityPrefs.notifyMode(0, PEER) == SpiderSecurityPrefs.NOTIFY_NAME_AND_TEXT, SpiderSecurityPrefs.notifyMode(0, PEER));
        notifyMode(SpiderSecurityPrefs.NOTIFY_NAME_ONLY);
        peer.say(PEER, "Привет! Это пришло без Telegram");
        peer.say(PEER, "Ссылка https://example.com/паук и тег #паук");
        peer.say(GROUP, "@dima_test глянь сюда, это секрет");
        SpiderRelay.wake();
        await("two unread in the private chat", 60000, () -> SpiderRelay.unreadCount(0, PEER, 0) == 2, () -> SpiderRelay.unreadCount(0, PEER, 0));
        await("one unread in the group", 60000, () -> SpiderRelay.unreadCount(0, GROUP, 0) == 1, () -> SpiderRelay.unreadCount(0, GROUP, 0));
        await("links and hashtags are marked", 10000, () -> {
            TLRPC.Message link = find(PEER, "Ссылка https://example.com/паук и тег #паук");
            return link != null && link.entities.size() == 2;
        }, () -> dump(PEER)); // counted first, stored a moment later
        await("the tag is counted", 20000, () -> {
            TLRPC.Dialog d = MessagesController.getInstance(0).dialogs_dict.get(GROUP);
            return d != null && d.unread_mentions_count == 1 && d.unread_count == 0;
        }, () -> {
            TLRPC.Dialog d = MessagesController.getInstance(0).dialogs_dict.get(GROUP);
            return d == null ? null : d.unread_mentions_count + " mentions, " + d.unread_count + " unread";
        });
        await("the tag rings", 20000, () -> notifications().contains("Отметил"), SpiderE2E::notifications);
        check("but says nothing of the text", !notifications().contains("секрет"), notifications());
        await("the private messages ring too, without text", 20000, () -> notifications().contains("Шифрованное сообщение"), SpiderE2E::notifications);
        check("private notification leaks nothing", !notifications().contains("Привет") && !notifications().contains("Ссылка"), notifications());
        check("hidden encrypted messages do not allow reply popup", !NotificationsController.getInstance(0).hasMessagesToReply(), notifications());
        await("both chats are in the badge of the list", 15000, () -> MessagesStorage.getInstance(0).getMainUnreadCount() == 2, () -> MessagesStorage.getInstance(0).getMainUnreadCount());
        shot("01-list");
        final MessageObject first = new MessageObject(0, find(PEER, "Привет! Это пришло без Telegram"), false, false);
        String hidden = SpiderPush.textOf(first);
        notifyMode(SpiderSecurityPrefs.NOTIFY_NAME_AND_TEXT);
        check("the text is hidden by the setting only", SpiderStrings.NOTIFY_TEXT.equals(hidden) && SpiderPush.textOf(first) == null, hidden + " / " + SpiderPush.textOf(first));
    }

    private static void privateChat(Peer peer) throws Exception {
        open(PEER);
        await("the header is as usual", 20000, () -> !header().contains("onnect") && !header().contains("etwork") && !header().equals("null"), SpiderE2E::header);
        log("header: " + header());
        await("seen, so nothing is unread", 20000, () -> SpiderRelay.unreadCount(0, PEER, 0) == 0, () -> SpiderRelay.unreadCount(0, PEER, 0));
        await("and the badge says one", 15000, () -> MessagesStorage.getInstance(0).getMainUnreadCount() == 1, () -> MessagesStorage.getInstance(0).getMainUnreadCount());
        SpiderRelayCodec.Item readItem = peer.await(PEER, SpiderRelayCodec.TYPE_READ, "the sender is told that it was read");
        check("both messages are named in it", readItem != null && readItem.envelope.length == 2 * SpiderRelayCodec.WIRE_ID_BYTES, readItem == null ? null : readItem.envelope.length);
        shot("02-private");

        // typing, both ways
        peer.live(PEER, 1);
        await("«печатает» is shown", 20000, () -> MessagesController.getInstance(0).getPrintingString(PEER, 0, false) != null, SpiderE2E::header);
        shot("03-typing");
        ui(() -> MessagesController.getInstance(0).sendTyping(PEER, 0, 0, 0));
        await("my typing reaches the other phone", 15000, () -> peer.seesLive(PEER).contains(1), () -> peer.seesLive(PEER));
        await("the person is online", 5000, () -> {
            TLRPC.User u = MessagesController.getInstance(0).getUser(PEER);
            return u.status.expires > now();
        }, null);

        // sending, the second tick
        send(PEER, "Ответ из приложения без VPN", null, null);
        SpiderRelayCodec.Item mine = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "my message is in the mailbox");
        Spidergram.Body body = mine == null ? null : peer.open(PEER, mine);
        check("and can be read there", body != null && "Ответ из приложения без VPN".equals(body.text), body == null ? null : body.text);
        String mineId = SpiderRelayCodec.wireId(SpiderCodec.wrapBytes(mine.envelope));
        await("it is sent, with one tick", 20000, () -> {
            TLRPC.Message m = find(PEER, "Ответ из приложения без VPN");
            return m != null && m.send_state == 0 && m.unread && m.id < 0;
        }, () -> dump(PEER));
        MessageObject shown = shown("Ответ из приложения без VPN");
        check("the chat shows it as not read yet", shown != null && shown.isUnread() && shown.isSent(), shown);
        shot("04-one-tick");
        peer.post(PEER, SpiderRelayCodec.TYPE_READ, SpiderRelayCodec.FLAG_RELAY_ONLY, null, SpiderRelay.fromHex(mineId));
        await("the second tick comes with the read mark", 30000, () -> {
            TLRPC.Message m = find(PEER, "Ответ из приложения без VPN");
            MessageObject o = shown("Ответ из приложения без VPN");
            return m != null && !m.unread && o != null && !o.isUnread();
        }, () -> dump(PEER));
        check("who has read it is known", SpiderRelay.readersOf(ME, PEER, shown.getId()).containsKey(PEER), SpiderRelay.readersOf(ME, PEER, shown.getId()));

        // an answer with a quote
        SpiderExtras quoted = new SpiderExtras();
        quoted.quote = new SpiderExtras.Quote();
        quoted.quote.text = "без VPN";
        quoted.quote.offset = "Ответ из приложения ".length();
        String answer = peer.say(PEER, "Вот это да, цитирую", Spidergram.Ref.wire(SpiderRelay.fromHex(mineId)), quoted, SpiderRelayCodec.FLAG_RELAY_ONLY);
        await("the answer quotes a piece of my message", 30000, () -> {
            TLRPC.Message m = find(PEER, "Вот это да, цитирую");
            return m != null && m.reply_to != null && "без VPN".equals(m.reply_to.quote_text) && m.reply_to.reply_to_msg_id == shown.getId();
        }, () -> dump(PEER));

        // reactions and edits by the other person
        ArrayList<SpiderRelayCodec.Reaction> heart = new ArrayList<>();
        heart.add(new SpiderRelayCodec.Reaction("❤", 0));
        peer.post(PEER, SpiderRelayCodec.TYPE_REACTION, SpiderRelayCodec.FLAG_RELAY_ONLY, mineId, SpiderRelayCodec.packReactions(heart));
        await("a reaction to my message is shown", 30000, () -> {
            MessageObject o = shown("Ответ из приложения без VPN");
            return o != null && o.messageOwner.reactions != null && o.messageOwner.reactions.results.size() == 1 && o.messageOwner.reactions.results.get(0).count == 1;
        }, () -> dump(PEER));
        peer.post(PEER, SpiderRelayCodec.TYPE_EDIT, SpiderRelayCodec.FLAG_RELAY_ONLY, answer, SpiderCodec.unwrapBytes(peer.seal(PEER, "Вот это да, цитирую и правлю", null, null)));
        await("an edit changes the text", 30000, () -> {
            MessageObject o = shown("Вот это да, цитирую и правлю");
            TLRPC.Message m = find(PEER, "Вот это да, цитирую и правлю");
            return o != null && o.isEdited() && m != null && m.edit_date != 0 && m.reply_to != null && "без VPN".equals(m.reply_to.quote_text);
        }, () -> dump(PEER));
        shot("05-quote-edit-reaction");

        // my reaction and my edit
        MessageObject theirs = shown("Вот это да, цитирую и правлю");
        check("their message can get a reaction", theirs.canSetReaction() && theirs.isReactionsAvailable(), null);
        ui(() -> {
            ReactionsLayoutInBubble.VisibleReaction fire = ReactionsLayoutInBubble.VisibleReaction.fromEmojicon("🔥");
            theirs.selectReaction(fire, false, false);
            ArrayList<ReactionsLayoutInBubble.VisibleReaction> list = new ArrayList<>();
            list.add(fire);
            SendMessagesHelper.getInstance(0).sendReaction(theirs, list, fire, false, false, chat(), null);
        });
        SpiderRelayCodec.Item reaction = peer.await(PEER, SpiderRelayCodec.TYPE_REACTION, "my reaction is in the mailbox");
        check("with the right emoji, on the right message", reaction != null && answer.equals(SpiderControl.toHex(reaction.replyWire)) && "🔥".equals(SpiderRelayCodec.reactions(reaction.envelope).get(0).emoji), reaction);
        await("and in the database once", 10000, () -> {
            TLRPC.Message m = find(PEER, "Вот это да, цитирую и правлю");
            return m.reactions != null && m.reactions.results.size() == 1 && m.reactions.results.get(0).count == 1 && m.reactions.results.get(0).chosen;
        }, null);
        MessageObject own = shown("Ответ из приложения без VPN");
        check("my message can be edited", own.canEditMessage(null) && !own.canEditMedia(), own.canEditMessage(null) + " " + own.canEditMedia());
        ui(() -> {
            own.editingMessage = "Ответ из приложения, исправленный";
            own.editingMessageEntities = new ArrayList<>();
            SendMessagesHelper.getInstance(0).editMessage(own, null, null, null, null, null, null, false, false, null);
        });
        SpiderRelayCodec.Item edit = peer.await(PEER, SpiderRelayCodec.TYPE_EDIT, "my edit is in the mailbox");
        check("with the new text", edit != null && mineId.equals(SpiderControl.toHex(edit.replyWire)) && "Ответ из приложения, исправленный".equals(peer.open(PEER, edit).text), null);
        await("and here", 15000, () -> {
            MessageObject o = shown("Ответ из приложения, исправленный");
            TLRPC.Message m = find(PEER, "Ответ из приложения, исправленный");
            return o != null && o.isEdited() && !o.isSending() && o.isSent() && m != null && m.send_state == 0 && m.reactions != null;
        }, () -> dump(PEER));

        // my answer with a quote
        MessageObject target = shown("Вот это да, цитирую и правлю");
        ui(() -> {
            ChatActivity.ReplyQuote q = ChatActivity.ReplyQuote.from(target, 0, 10);
            SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of("Цитата от меня", PEER, target, null, null, true, null, null, null, true, 0, 0, null, false);
            p.replyQuote = q;
            SendMessagesHelper.getInstance(0).sendMessage(p);
        });
        SpiderRelayCodec.Item myQuote = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "my answer is in the mailbox");
        Spidergram.Body q = myQuote == null ? null : peer.open(PEER, myQuote);
        check("it names the message and the quoted piece", q != null && q.ref != null && answer.equals(SpiderControl.toHex(q.ref.wireId)) && q.extras.quote != null && "Вот это да".equals(q.extras.quote.text),
                q == null ? null : q.ref + " " + (q.extras.quote == null ? null : q.extras.quote.text));
        shot("06-mine");

        // deleting, both ways
        String gone = peer.say(PEER, "Это сообщение исчезнет");
        await("it comes", 30000, () -> shown("Это сообщение исчезнет") != null, null);
        peer.post(PEER, SpiderRelayCodec.TYPE_DELETE, SpiderRelayCodec.FLAG_RELAY_ONLY, null, SpiderRelay.fromHex(gone));
        await("and goes when its author deletes it", 30000, () -> shown("Это сообщение исчезнет") == null && find(PEER, "Это сообщение исчезнет") == null, () -> dump(PEER));
        MessageObject my = shown("Цитата от меня");
        ui(() -> {
            ArrayList<Integer> ids = new ArrayList<>(Collections.singletonList(my.getId()));
            MessagesController.getInstance(0).deleteMessages(ids, null, null, PEER, 0, true, 0);
        });
        SpiderRelayCodec.Item delete = peer.await(PEER, SpiderRelayCodec.TYPE_DELETE, "my deletion is in the mailbox");
        check("it names the message", delete != null && SpiderControl.toHex(delete.envelope).equals(SpiderRelayCodec.wireId(SpiderCodec.wrapBytes(myQuote.envelope))), null);
        await("and the message is gone here", 10000, () -> find(PEER, "Цитата от меня") == null, () -> dump(PEER));
        back();
    }

    private static void forwards(Peer peer) throws Exception {
        open(GROUP);
        await("the tagged message is read", 20000, () -> SpiderRelay.unreadCount(0, GROUP, 0) == 0, null);
        await("and the mark of the tag is gone", 20000, () -> MessagesController.getInstance(0).dialogs_dict.get(GROUP).unread_mentions_count == 0, () -> MessagesController.getInstance(0).dialogs_dict.get(GROUP).unread_mentions_count);
        await("the badge is gone", 15000, () -> MessagesStorage.getInstance(0).getMainUnreadCount() == 0, () -> MessagesStorage.getInstance(0).getMainUnreadCount());
        await("its notification is gone", 20000, () -> !notifications().contains("Отметил"), SpiderE2E::notifications);
        MessageObject secret = shown("@dima_test глянь сюда, это секрет");
        check("a message of the mailbox can be forwarded", secret != null && secret.canForwardMessage(), secret);
        ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(secret)), PEER, false, false, true, 0, 0));
        SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "the forwarded message is in the other mailbox");
        Spidergram.Body b = item == null ? null : peer.open(PEER, item);
        check("with the text and its author", b != null && b.text.contains("секрет") && b.extras.forward != null && b.extras.forward.fromId == PEER, b == null ? null : b.text + " " + b.extras.forward);
        await("here it is marked as forwarded", 15000, () -> {
            TLRPC.Message m = find(PEER, "@dima_test глянь сюда, это секрет");
            return m != null && m.fwd_from != null && m.fwd_from.from_id != null && m.fwd_from.from_id.user_id == PEER && m.send_state == 0;
        }, () -> dump(PEER));

        // into a chat without encryption: still sealed, for the members of the group
        wires.clear();
        ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(secret)), PLAIN, false, false, true, 0, 0));
        await("Telegram gets ciphertext", 15000, () -> !wires.isEmpty(), null);
        String wire = wires.isEmpty() ? null : wires.get(0);
        check("and nothing readable", wire != null && SpiderCodec.looksEncrypted(wire) && !wire.contains("секрет"), wire);
        if (wire != null) {
            SpiderKeys.Key k = SpiderKeys.keys(ME, GROUP).get(0);
            Spidergram.Body f = Spidergram.Body.unpack(SpiderCodec.open(SpiderCodec.parse(wire), k.aeadKey, SpiderCodec.CONTEXT_FORWARD, Spidergram.wireChatId(ME, GROUP), ME));
            check("a member of the group reads it there", f != null && f.text.contains("секрет") && f.extras.forward.fromId == PEER, f);
            TLRPC.Message got = fromTelegram(PLAIN, PLAIN, 600, wire, now());
            check("the copy of somebody else is not accepted", SpiderCodec.looksEncrypted(got.message), got.message);
            TLRPC.Message mine = fromTelegram(PLAIN, ME, 601, wire, now());
            check("mine is opened when it comes back from Telegram", mine.message != null && mine.message.contains("секрет") && mine.fwd_from != null, mine.message);
        }
        back();
        open(PEER);
        shot("07-forwarded");
        back();
        authors(secret);
    }

    private static final long AUTHOR = 954_400;
    /** What Telegram says about these people: null for one it keeps silent about. */
    private static final java.util.concurrent.ConcurrentHashMap<Long, TLRPC.UserFull> profiles = new java.util.concurrent.ConcurrentHashMap<>();

    static TLRPC.UserFull profile(long id, String instead) {
        TLRPC.TL_userFull full = new TLRPC.TL_userFull();
        full.id = id;
        full.settings = new TLRPC.TL_peerSettings();
        full.notify_settings = new TLRPC.TL_peerNotifySettings();
        if (instead != null) {
            full.private_forward_name = instead;
            full.flags |= 65536;
        }
        return full;
    }

    /** Whether a forward links to its author is up to them, and only their full profile says it. */
    private static void authors(MessageObject message) throws Exception {
        profiles.put(AUTHOR, profile(AUTHOR, null));
        profiles.put(AUTHOR + 1, profile(AUTHOR + 1, "Закрытая ссылка"));
        String[] names = {"Открытый Автор", "Закрытый Автор", "Молчащий Автор"}, right = {AUTHOR + " Открытый Автор", "0 Закрытая ссылка", "0 Молчащий Автор"};
        TLRPC.MessageFwdHeader was = message.messageOwner.fwd_from;
        int flags = message.messageOwner.flags;
        telegramUp = true;
        try {
            for (int i = 0; i < names.length; i++) {
                final TLRPC.User author = user(AUTHOR + i, names[i].split(" ")[0], names[i].split(" ")[1], "author_" + i);
                TLRPC.TL_messageFwdHeader header = new TLRPC.TL_messageFwdHeader();
                TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
                from.user_id = author.id;
                header.from_id = from;
                header.flags |= 1;
                header.date = now();
                wires.clear();
                long start = System.currentTimeMillis();
                ui(() -> {
                    MessagesController.getInstance(0).putUser(author, false);
                    message.messageOwner.fwd_from = header;
                    message.messageOwner.flags |= TLRPC.MESSAGE_FLAG_FWD;
                    SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(message)), PLAIN, false, false, true, 0, 0);
                });
                await("a forward goes out: " + names[i], 15000, () -> !wires.isEmpty(), null);
                long took = System.currentTimeMillis() - start;
                SpiderKeys.Key k = SpiderKeys.keys(ME, GROUP).get(0);
                Spidergram.Body b = wires.isEmpty() ? null : Spidergram.Body.unpack(SpiderCodec.open(SpiderCodec.parse(wires.get(0)), k.aeadKey, SpiderCodec.CONTEXT_FORWARD, Spidergram.wireChatId(ME, GROUP), ME));
                String said = b == null || b.extras.forward == null ? "nothing" : b.extras.forward.fromId + " " + b.extras.forward.fromName;
                check("it says of its author what they allow: " + names[i], right[i].equals(said) && took < 8000, said + ", " + took + " ms");
            }
        } finally {
            telegramUp = false;
            ui(() -> {
                message.messageOwner.fwd_from = was;
                message.messageOwner.flags = flags;
            });
            profiles.clear();
        }
    }

    private static void telegramTwins(Peer peer) throws Exception {
        // a message that went to Telegram too: first the copy from the mailbox, then Telegram's own
        String wire = peer.seal(PEER, "Есть и в Telegram, и в ящике", null, null);
        String id = SpiderRelayCodec.wireId(wire);
        peer.post(PEER, SpiderRelayCodec.TYPE_MESSAGE, 0, null, SpiderCodec.unwrapBytes(wire));
        SpiderRelay.wake();
        await("the copy is shown while Telegram is away", 60000, () -> {
            TLRPC.Message m = find(PEER, "Есть и в Telegram, и в ящике");
            return m != null && m.id < 0;
        }, () -> dump(PEER));
        open(PEER);
        ArrayList<SpiderRelayCodec.Reaction> like = new ArrayList<>();
        like.add(new SpiderRelayCodec.Reaction("👍", 0));
        peer.post(PEER, SpiderRelayCodec.TYPE_EDIT, SpiderRelayCodec.FLAG_RELAY_ONLY, id, SpiderCodec.unwrapBytes(peer.seal(PEER, "Исправлено без Telegram", null, null)));
        peer.post(PEER, SpiderRelayCodec.TYPE_REACTION, SpiderRelayCodec.FLAG_RELAY_ONLY, id, SpiderRelayCodec.packReactions(like));
        await("an edit made without Telegram changes the copy", 30000, () -> {
            TLRPC.Message m = find(PEER, "Исправлено без Telegram");
            return m != null && m.id < 0 && m.reactions != null && m.reactions.results.size() == 1;
        }, () -> dump(PEER));
        back();
        TLRPC.Message tg = fromTelegram(PEER, PEER, 500, wire, now());
        check("Telegram's copy comes with the change made without it", "Исправлено без Telegram".equals(tg.message) && tg.edit_date != 0 && tg.reactions != null && tg.reactions.results.size() == 1, tg.message);
        TL_update.TL_updateNewMessage u = new TL_update.TL_updateNewMessage();
        u.message = tg;
        u.pts = MessagesStorage.getInstance(0).getLastPtsValue() + 1;
        u.pts_count = 1;
        ArrayList<TLRPC.Update> list = new ArrayList<>();
        list.add(u);
        SpiderRelay.apply(0, list);
        await("it takes the place of the copy from the mailbox", 20000, () -> {
            int n = 0;
            int last = 0;
            for (TLRPC.Message m : all(PEER)) {
                if ("Исправлено без Telegram".equals(m.message)) {
                    n++;
                    last = m.id;
                }
            }
            return n == 1 && last == 500;
        }, () -> dump(PEER));
        await("it is not unread again", 15000, () -> MessagesController.getInstance(0).dialogs_dict.get(PEER).unread_count == 0 && SpiderRelay.unreadCount(0, PEER, 0) == 0,
                () -> MessagesController.getInstance(0).dialogs_dict.get(PEER).unread_count + " on Telegram, " + SpiderRelay.unreadCount(0, PEER, 0) + " in the mailbox, read up to "
                        + MessagesController.getInstance(0).dialogs_read_inbox_max.get(PEER) + ", badge " + MessagesStorage.getInstance(0).getMainUnreadCount());
        check("its id is known both ways", id.equals(SpiderRelay.wireOf(ME, PEER, 500)) && SpiderRelay.localIdForWire(ME, PEER, id) == 500, SpiderRelay.wireOf(ME, PEER, 500));
        // reactions from Telegram keep the one it does not know
        TLRPC.TL_messageReactions fresh = new TLRPC.TL_messageReactions();
        SpiderChanges.mergeReactions(0, PEER, 500, fresh);
        check("reactions from Telegram get the missing one", fresh.results.size() == 1 && fresh.results.get(0).count == 1, fresh.results.size());
        SpiderChanges.mergeReactions(0, PEER, 500, fresh);
        check("only once", fresh.results.size() == 1 && fresh.results.get(0).count == 1, fresh.results.get(0).count);
    }

    private static void longText(Peer peer) throws Exception {
        StringBuilder sb = new StringBuilder();
        String[] words = {"паук ", "сегодня ", "вечером ", "можно ", "созвониться, ", "если ", "никто ", "не ", "против. ", "Кстати, ", "что ", "там ", "с ", "лабораторной? "};
        int x = 7;
        while (sb.length() < 3990) {
            x = x * 1103515245 + 12345;
            sb.append(words[(x >>> 16 & 0x7fff) % words.length]);
        }
        String text = sb.substring(0, 3990).trim();
        check("a text of full length is one message", Spidergram.limitText(0, PEER, 4096, text) == 4096, Spidergram.limitText(0, PEER, 4096, text));
        send(PEER, text, null, null);
        SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "the long text is in the mailbox");
        check("whole", item != null && text.equals(peer.open(PEER, item).text), null);
        await("the list shows it as sent", 10000, () -> {
            ArrayList<MessageObject> last = MessagesController.getInstance(0).dialogMessage.get(PEER);
            return last != null && !last.isEmpty() && text.equals(last.get(0).messageOwner.message) && last.get(0).isSent();
        }, () -> {
            ArrayList<MessageObject> last = MessagesController.getInstance(0).dialogMessage.get(PEER);
            return last == null || last.isEmpty() ? null : last.get(0).getId() + " state " + last.get(0).messageOwner.send_state + " " + last.get(0).messageOwner.message.length();
        });
        log("long text: " + text.length() + " characters, " + (item == null ? 0 : item.envelope.length) + " bytes sealed");
    }

    private static void manyInGroup(Peer peer) throws Exception {
        for (int i = 1; i <= 30; i++) {
            peer.say(GROUP, "Сообщение номер " + i + ": обычный текст подлиннее, чтобы занять пару строк на экране телефона");
        }
        SpiderRelay.wake();
        await("thirty unread", 90000, () -> {
            SpiderRelay.wake();
            sleep(1500);
            return SpiderRelay.unreadCount(0, GROUP, 0) == 30;
        }, () -> SpiderRelay.unreadCount(0, GROUP, 0));
        shot("08-list-30");
        open(GROUP);
        sleep(1500);
        int left = SpiderRelay.unreadCount(0, GROUP, 0);
        check("the chat opens at the first unread message", left > 5 && left < 30, left);
        shot("09-divider");
        ui(() -> chat().scrollToLastMessage(false, false));
        await("at the end everything is read", 30000, () -> SpiderRelay.unreadCount(0, GROUP, 0) == 0, () -> SpiderRelay.unreadCount(0, GROUP, 0));
        back();
    }

    // ---- searching --------------------------------------------------------------------------------------------------

    private static TLRPC.messages_Messages ask(TLObject request) throws Exception {
        TLObject[] got = new TLObject[1];
        CountDownLatch done = new CountDownLatch(1);
        ConnectionsManager.getInstance(0).sendRequest(request, (response, error) -> {
            got[0] = response;
            done.countDown();
        });
        done.await(30, TimeUnit.SECONDS);
        return (TLRPC.messages_Messages) got[0];
    }

    private static TLRPC.TL_messages_search searchIn(long dialogId, String q, int offsetId) {
        TLRPC.TL_messages_search r = new TLRPC.TL_messages_search();
        r.peer = MessagesController.getInstance(0).getInputPeer(dialogId);
        r.q = q;
        r.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        r.limit = 21;
        r.offset_id = offsetId;
        return r;
    }

    private static String texts(TLRPC.messages_Messages m) {
        if (m == null) {
            return "no answer";
        }
        StringBuilder sb = new StringBuilder("count " + m.count + ", " + m.messages.size() + " here:");
        for (TLRPC.Message x : m.messages) {
            sb.append(" «").append(x.message.substring(0, Math.min(24, x.message.length()))).append("»").append(x.id);
        }
        return sb.toString();
    }

    private static void search(Peer peer) throws Exception {
        TLRPC.messages_Messages first = ask(searchIn(GROUP, "НОМЕР обыч", 0));
        check("a search in the chat finds the encrypted messages", first != null && first.count == 30 && first.messages.size() == 21 && first.messages.get(0).message.contains("номер 30:"), texts(first));
        if (first != null && first.messages.size() == 21) {
            TLRPC.messages_Messages second = ask(searchIn(GROUP, "НОМЕР обыч", first.messages.get(19).id));
            check("and goes on where the first page ended", second != null && second.count == 30 && second.messages.size() == 10 && second.messages.get(0).message.contains("номер 10:")
                    && second.messages.get(9).message.contains("номер 1:"), texts(second));
        }
        TLRPC.messages_Messages none = ask(searchIn(GROUP, "омер", 0));
        check("words are found from their beginning", none != null && none.messages.isEmpty(), texts(none));
        TLRPC.TL_messages_search by = searchIn(GROUP, "номер", 0);
        by.from_id = MessagesController.getInputPeer(UserConfig.getInstance(0).getCurrentUser());
        by.flags |= 1;
        TLRPC.messages_Messages mine = ask(by);
        check("nothing of mine among them", mine != null && mine.messages.isEmpty(), texts(mine));
        TLRPC.TL_messages_searchGlobal g = new TLRPC.TL_messages_searchGlobal();
        g.q = "исправленный";
        g.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        g.offset_peer = new TLRPC.TL_inputPeerEmpty();
        g.limit = 20;
        TLRPC.messages_Messages all = ask(g);
        check("the search over all chats finds them too", all != null && all.messages.size() == 1 && all.messages.get(0).message.contains("исправленный") && !all.users.isEmpty(), texts(all));
        open(GROUP);
        ui(() -> chat().openSearchWithText("номер 17"));
        await("the chat goes to what was found", 20000, () -> shown("Сообщение номер 17: обычный текст подлиннее, чтобы занять пару строк на экране телефона") != null, null);
        shot("12-search");
        back();
        if (chat() != null) {
            back(); // the first «back» closes the search
        }
    }

    // ---- files ------------------------------------------------------------------------------------------------------

    static void write(File f, byte[] b) throws Exception {
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(b);
        }
    }

    private static byte[] read(File f) throws Exception {
        byte[] b = new byte[(int) f.length()];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(f))) {
            in.readFully(b);
        }
        return b;
    }

    private static byte[] table(int step) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20000; i++) {
            sb.append(i).append(';').append(i * step % 10007).append(";строка таблицы\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static MessageObject shownFile(String caption) {
        MessageObject o = shown(caption);
        return o == null || o.getDocument() == null ? null : o;
    }

    private static void files(Peer peer) throws Exception {
        File dir = ApplicationLoader.applicationContext.getExternalFilesDir(null);
        byte[] table = table(7919);
        File file = new File(dir, "таблица.csv");
        write(file, table);
        open(PEER);
        ui(() -> SendMessagesHelper.prepareSendingDocument(AccountInstance.getInstance(0), file.getAbsolutePath(), file.getAbsolutePath(), null, "Таблица из приложения", "text/csv", PEER, null, null, null, null, null, true, 0, null, null, false));
        SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "a file sent without Telegram is in the mailbox");
        SpiderMedia.Descriptor d = item == null ? null : Spidergram.openRelayMedia(ME, PEER, ME, SpiderCodec.wrapBytes(item.envelope), now());
        check("with its caption and its size", d != null && "Таблица из приложения".equals(d.caption) && d.realSize == table.length, d == null ? null : d.caption + " " + d.realSize);
        if (d != null) {
            check("compressed before it was encrypted", d.plainSize < table.length / 3 && item.objectSize == d.cipherSize, table.length + " -> " + d.plainSize + " -> " + item.objectSize);
            log("file: " + table.length + " -> " + d.plainSize + " -> " + item.objectSize);
            File cipher = new File(dir, "cipher");
            File plain = new File(dir, "plain");
            SpiderRelay.downloadObject(SpiderControl.toHex(item.objectId), item.objectSize, cipher, null);
            SpiderMedia.decrypt(cipher, plain, new SpiderMedia.FileKey(d.fileKey, d.plainSize, d.cipherSize, d.realSize));
            check("the other phone gets the same file", java.util.Arrays.equals(table, read(plain)), plain.length());
        }
        await("it is sent here", 20000, () -> {
            MessageObject o = shownFile("Таблица из приложения");
            return o != null && o.isSent() && SpiderMedia.shownSize(o.getDocument()) == table.length && (o.attachPathExists || o.mediaExists);
        }, () -> dump(PEER));

        // and one for the app
        byte[] other = table(104729);
        File source = new File(dir, "source");
        File packed = new File(dir, "packed");
        write(source, other);
        check("the other phone compresses its file", SpiderFile.pack(source, packed), packed.length());
        byte[] fileKey = SpiderCrypto.randomBytes(SpiderFile.KEY_BYTES);
        SpiderMedia.Descriptor x = new SpiderMedia.Descriptor();
        x.kind = SpiderMedia.KIND_DOCUMENT;
        x.fileKey = fileKey;
        x.plainSize = packed.length();
        x.cipherSize = SpiderFile.encryptedLength(packed.length());
        x.realSize = other.length;
        x.mime = "text/csv";
        TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
        name.file_name = "от второго.csv";
        x.attributes.add(name);
        x.caption = "Таблица от второго";
        String object;
        try (SpiderFile.Encryptor enc = new SpiderFile.Encryptor(packed, fileKey)) {
            object = SpiderRelay.uploadObject(enc, null);
        }
        SpiderKeys.Key k = SpiderKeys.keys(ME, PEER).get(0);
        String wire = SpiderCodec.seal(k.aeadKey, k.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, PEER), PEER, x.pack(), true, true);
        peer.post(PEER, SpiderRelayCodec.TYPE_MESSAGE, SpiderRelayCodec.FLAG_RELAY_ONLY, null, SpiderCodec.unwrapBytes(wire), now(), SpiderRelay.fromHex(object), x.cipherSize);
        await("a file comes", 30000, () -> shownFile("Таблица от второго") != null, () -> dump(PEER));
        MessageObject got = shownFile("Таблица от второго");
        if (got != null) {
            check("it shows the size of the file itself", SpiderMedia.shownSize(got.getDocument()) == other.length, SpiderMedia.shownSize(got.getDocument()));
            ui(() -> FileLoader.getInstance(0).loadFile(got.getDocument(), got, FileLoader.PRIORITY_HIGH, 0));
            File[] path = new File[1];
            await("it is downloaded, decrypted and unpacked", 30000, () -> {
                path[0] = FileLoader.getInstance(0).getPathToMessage(got.messageOwner);
                return path[0].isFile() && java.util.Arrays.equals(other, read(path[0]));
            }, () -> path[0] + " " + (path[0] == null ? 0 : path[0].length()));
        }
        TLRPC.messages_Messages byName = ask(searchIn(PEER, "второго.csv", 0));
        check("a file is found by its name", byName != null && byName.messages.size() == 1, texts(byName));
        shot("13-files");
        back();
    }

    // ---- the tabs of a profile -------------------------------------------------------------------------------------------

    private static Object[] listen(int event, Runnable start, java.util.function.Predicate<Object[]> mine) throws Exception {
        Object[][] got = new Object[1][];
        CountDownLatch done = new CountDownLatch(1);
        NotificationCenter.NotificationCenterDelegate d = (id, account, args) -> {
            if (id == event && got[0] == null && mine.test(args)) {
                got[0] = args;
                done.countDown();
            }
        };
        ui(() -> {
            NotificationCenter.getInstance(0).addObserver(d, event);
            start.run();
        });
        done.await(30, TimeUnit.SECONDS);
        ui(() -> NotificationCenter.getInstance(0).removeObserver(d, event));
        return got[0];
    }

    /** What the phone has comes first, the rest in answers after that. */
    /** The first lines of the messages in the tab with links: it asks for them bit by bit. */
    private static String linksOnScreen() {
        StringBuilder sb = new StringBuilder();
        ui(() -> {
            ArrayList<org.telegram.ui.Cells.SharedLinkCell> cells = new ArrayList<>();
            collect(LaunchActivity.getLastFragment().getFragmentView(), org.telegram.ui.Cells.SharedLinkCell.class, cells);
            for (org.telegram.ui.Cells.SharedLinkCell c : cells) {
                TLRPC.Message m = c.getMessage() == null ? null : c.getMessage().messageOwner;
                String words = m == null ? null : SpiderRich.textOf(m);
                sb.append(" «").append(words != null ? words.split("\n")[0] : m == null ? null : m.message).append("»");
            }
        });
        return sb.toString();
    }

    private static String tab(long dialogId, int type) throws Exception {
        int guid = ConnectionsManager.generateClassGuid();
        Object[] a = listen(NotificationCenter.mediaDidLoad, () -> MediaDataController.getInstance(0).loadMedia(dialogId, 50, 0, 0, type, 0, 1, guid, 0, null, null),
                x -> (Integer) x[3] == guid && (Integer) x[4] == type);
        if (a == null) {
            return "no answer";
        }
        StringBuilder sb = new StringBuilder().append(((ArrayList<?>) a[2]).size()).append((Boolean) a[5] ? " end" : " more");
        for (Object o : (ArrayList<?>) a[2]) {
            String title = titleOf((MessageObject) o);
            String words = SpiderRich.textOf(((MessageObject) o).messageOwner);
            sb.append(" «").append(title != null ? title : words != null ? words.split("\n")[0] : ((MessageObject) o).messageOwner.message).append("»");
        }
        return sb.toString();
    }

    private static void gallery(Peer peer) throws Exception {
        File dir = ApplicationLoader.applicationContext.getExternalFilesDir(null);
        File jpg = new File(dir, "photo.jpg");
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(960, 640, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
        canvas.drawColor(0xff336699);
        android.graphics.Paint paint = new android.graphics.Paint();
        for (int i = 0; i < 40; i++) {
            paint.setColor(0xff000000 | i * 654321);
            canvas.drawCircle(i * 97 % 960, i * 61 % 640, 30 + i, paint);
        }
        try (FileOutputStream o = new FileOutputStream(jpg)) {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, o);
        }
        open(PEER);
        ui(() -> SendMessagesHelper.prepareSendingPhoto(AccountInstance.getInstance(0), jpg.getAbsolutePath(), null, PEER, null, null, null, "Фото из приложения", null, null, null, 0, null, true, 0, 0, null));
        SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "a photo sent without Telegram is in the mailbox");
        SpiderMedia.Descriptor d = item == null ? null : Spidergram.openRelayMedia(ME, PEER, ME, SpiderCodec.wrapBytes(item.envelope), now());
        check("as a photo", d != null && d.kind == SpiderMedia.KIND_PHOTO && "Фото из приложения".equals(d.caption), d == null ? null : d.kind + " " + d.realSize + " " + d.caption);
        if (d != null) {
            File cipher = new File(dir, "cipher");
            File plain = new File(dir, "plain");
            SpiderRelay.downloadObject(SpiderControl.toHex(item.objectId), item.objectSize, cipher, null);
            SpiderMedia.decrypt(cipher, plain, new SpiderMedia.FileKey(d.fileKey, d.plainSize, d.cipherSize, d.realSize));
            byte[] b = read(plain);
            check("which the other phone can open", b.length > 1000 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8, b.length);
        }
        await("it is sent here too", 20000, () -> {
            MessageObject o = shown("Фото из приложения");
            return o != null && o.isSent() && o.isPhoto() && (o.attachPathExists || o.mediaExists);
        }, () -> dump(PEER));
        shot("14-photo");
        back();
        String files = tab(PEER, MediaDataController.MEDIA_FILE);
        check("the tab with files has the two files", files.equals("2 end «Таблица от второго» «Таблица из приложения»"), files);
        String photos = tab(PEER, MediaDataController.MEDIA_PHOTOVIDEO);
        check("the tab with photos has the photo", photos.equals("1 end «Фото из приложения»"), photos);
        String photosOnly = tab(PEER, MediaDataController.MEDIA_PHOTOS_ONLY);
        check("also when only photos are shown", photosOnly.equals("1 end «Фото из приложения»"), photosOnly);
        String videos = tab(PEER, MediaDataController.MEDIA_VIDEOS_ONLY);
        check("and not among the videos", videos.equals("0 end"), videos);
        String links = tab(PEER, MediaDataController.MEDIA_URL);
        check("the tab with links has the link", links.equals("1 end «Ссылка https://example.com/паук и тег #паук»"), links);
        Object[] counts = listen(NotificationCenter.mediaCountsDidLoad, () -> MediaDataController.getInstance(0).getMediaCounts(PEER, 0, ConnectionsManager.generateClassGuid()),
                x -> (Long) x[0] == PEER && ((int[]) x[2])[MediaDataController.MEDIA_FILE] >= 0);
        check("the numbers of the tabs are right", counts != null && ((int[]) counts[2])[0] == 1 && ((int[]) counts[2])[1] == 2 && ((int[]) counts[2])[3] == 1, counts == null ? null : java.util.Arrays.toString((int[]) counts[2]));
        TLRPC.TL_messages_search in = searchIn(PEER, "таблица второго", 0);
        in.filter = new TLRPC.TL_inputMessagesFilterDocument();
        TLRPC.messages_Messages one = ask(in);
        check("a search in the tab finds one of them", one != null && one.messages.size() == 1 && "Таблица от второго".equals(one.messages.get(0).message), texts(one));
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(org.telegram.ui.ProfileActivity.of(PEER)));
        sleep(3000);
        shot("15-profile");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(1500);
    }

    private static SpiderMedia.Descriptor forwarded(Peer peer, MessageObject what, String name, java.util.function.Predicate<byte[]> right) throws Exception {
        ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(what)), GROUP, false, false, true, 0, 0));
        SpiderRelayCodec.Item item = peer.await(GROUP, SpiderRelayCodec.TYPE_MESSAGE, name + " is in the group's mailbox");
        SpiderMedia.Descriptor d = item == null ? null : Spidergram.openRelayMedia(ME, GROUP, ME, SpiderCodec.wrapBytes(item.envelope), now());
        check(name + " can be read there", d != null && d.hasFile(), item == null ? "no item" : "not a file");
        if (d != null) {
            File dir = ApplicationLoader.applicationContext.getExternalFilesDir(null);
            File cipher = new File(dir, "cipher2");
            File plain = new File(dir, "plain2");
            SpiderRelay.downloadObject(SpiderControl.toHex(item.objectId), item.objectSize, cipher, null);
            SpiderMedia.decrypt(cipher, plain, new SpiderMedia.FileKey(d.fileKey, d.plainSize, d.cipherSize, d.realSize));
            check(name + " is the same", right.test(read(plain)), plain.length());
        }
        return d;
    }

    private static void forwardFiles(Peer peer) throws Exception {
        open(PEER);
        MessageObject table = shownFile("Таблица от второго");
        MessageObject photo = shown("Фото из приложения");
        check("both can be forwarded", table != null && table.canForwardMessage() && photo != null && photo.canForwardMessage(), table + " " + photo);
        if (table != null) {
            SpiderMedia.Descriptor d = forwarded(peer, table, "a forwarded file", b -> java.util.Arrays.equals(b, table(104729)));
            check("it names its author", d != null && d.extras != null && d.extras.forward != null && d.extras.forward.fromId == PEER && "Таблица от второго".equals(d.caption), d == null ? null : d.caption + " " + d.extras);
        }
        if (photo != null) {
            SpiderMedia.Descriptor d = forwarded(peer, photo, "a forwarded photo", b -> b.length > 1000 && (b[0] & 0xff) == 0xff && (b[1] & 0xff) == 0xd8);
            check("it is still a photo", d != null && d.kind == SpiderMedia.KIND_PHOTO, d == null ? null : d.kind);
        }
        back();
        await("the forwarded ones are sent here", 20000, () -> {
            int n = 0;
            for (TLRPC.Message m : all(GROUP)) {
                if (m.out && m.send_state == 0 && m.fwd_from != null && m.media != null && (m.media.document != null || m.media.photo != null)) {
                    n++;
                }
            }
            return n == 2;
        }, () -> dump(GROUP));
        open(GROUP);
        shot("16-forwarded-files");
        back();
    }

    private static void forumTopics(Peer peer) throws Exception {
        org.telegram.messenger.TopicsController topics = MessagesController.getInstance(0).getTopicsController();
        ui(() -> topics.loadTopics(FORUM_ID, true, org.telegram.messenger.TopicsController.LOAD_TYPE_PRELOAD));
        await("the topics are here", 20000, () -> topics.findTopic(FORUM_ID, 5) != null && topics.findTopic(FORUM_ID, 7) != null, () -> topics.getTopics(FORUM_ID));
        int badge = MessagesStorage.getInstance(0).getMainUnreadCount();
        peer.topic = 5;
        peer.say(FORUM, "@dima_test отчёт по лабе готов?");
        peer.topic = 7;
        peer.say(FORUM, "А тут просто болтаем");
        SpiderRelay.wake();
        await("one unread in each topic", 60000, () -> {
            SpiderRelay.wake();
            sleep(1000);
            return SpiderRelay.unreadCount(0, FORUM, 5) == 1 && SpiderRelay.unreadCount(0, FORUM, 7) == 1 && SpiderRelay.unreadCount(0, FORUM, 1) == 0 && SpiderRelay.unreadCount(0, FORUM, 0) == 2;
        }, () -> SpiderRelay.unreadCount(0, FORUM, 5) + " " + SpiderRelay.unreadCount(0, FORUM, 7) + " " + SpiderRelay.unreadCount(0, FORUM, 0));
        int[] n = topics.getForumUnreadCount(FORUM_ID);
        check("the chat with topics shows two unread topics", n[0] == 2, java.util.Arrays.toString(n));
        await("it is in the badge", 15000, () -> MessagesStorage.getInstance(0).getMainUnreadCount() == badge + 1, () -> badge + " -> " + MessagesStorage.getInstance(0).getMainUnreadCount());
        shot("17-forum-in-list");
        ui(() -> {
            android.os.Bundle b = new android.os.Bundle();
            b.putLong("chat_id", FORUM_ID);
            LaunchActivity.instance.getActionBarLayout().presentFragment(new org.telegram.ui.TopicsFragment(b));
        });
        sleep(2500);
        shot("18-topics");
        ui(() -> org.telegram.ui.Components.Forum.ForumUtilities.openTopic(LaunchActivity.getLastFragment(), FORUM_ID, topics.findTopic(FORUM_ID, 5), 0));
        await("the topic is open", 30000, () -> chat() != null && chat().getTopicId() == 5 && shown("@dima_test отчёт по лабе готов?") != null, () -> LaunchActivity.getLastFragment() + dump(FORUM));
        await("its message is read, the other topic is not", 20000, () -> SpiderRelay.unreadCount(0, FORUM, 5) == 0 && SpiderRelay.unreadCount(0, FORUM, 7) == 1, () -> SpiderRelay.unreadCount(0, FORUM, 5) + " " + SpiderRelay.unreadCount(0, FORUM, 7));
        check("the message of the other topic is not here", shown("А тут просто болтаем") == null, null);
        check("the author is told", peer.await(FORUM, SpiderRelayCodec.TYPE_READ, "the read mark of the topic") != null, null);
        check("the header is as usual in a topic", !header().contains("onnect"), header());
        peer.topic = 5;
        peer.live(FORUM, 1);
        await("typing is shown in the topic", 20000, () -> MessagesController.getInstance(0).getPrintingString(FORUM, 5, false) != null, SpiderE2E::header);
        check("and not in the other one", MessagesController.getInstance(0).getPrintingString(FORUM, 7, false) == null, null);
        shot("19-topic");
        ui(() -> {
            chat().getChatActivityEnterView().setFieldText("Готов, скину вечером");
            chat().getChatActivityEnterView().getSendButton().performClick();
        });
        SpiderRelayCodec.Item item = peer.await(FORUM, SpiderRelayCodec.TYPE_MESSAGE, "my message in the topic is in the mailbox");
        check("with its topic", item != null && item.topicId == 5 && "Готов, скину вечером".equals(peer.open(FORUM, item).text), item == null ? null : item.topicId);
        await("and is shown there as sent", 20000, () -> {
            MessageObject o = shown("Готов, скину вечером");
            return o != null && o.isSent() && o.getTopicId() == 5;
        }, () -> dump(FORUM));
        TLRPC.TL_messages_search in = searchIn(FORUM, "скину", 0);
        in.top_msg_id = 5;
        in.flags |= 2;
        TLRPC.messages_Messages found = ask(in);
        check("a search in the topic finds it", found != null && found.messages.size() == 1, texts(found));
        in = searchIn(FORUM, "скину", 0);
        in.top_msg_id = 7;
        in.flags |= 2;
        found = ask(in);
        check("in the other topic it does not", found != null && found.messages.isEmpty(), texts(found));
        back();
        shot("20-topics-after");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(1500);
    }

    private static void settings() throws Exception {
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new org.telegram.ui.NotificationsSettingsActivity()));
        sleep(2500);
        int[] itemCount = new int[1];
        ui(() -> {
            ArrayList<RecyclerListView> lists = new ArrayList<>();
            collect(LaunchActivity.getLastFragment().getFragmentView(), RecyclerListView.class, lists);
            if (!lists.isEmpty() && lists.get(0).getAdapter() != null) {
                itemCount[0] = lists.get(0).getAdapter().getItemCount();
            }
        });
        ArrayList<String> allSettings = new ArrayList<>();
        for (int pos = 0; pos < itemCount[0] + 5; pos += 5) {
            final int target = Math.min(pos, Math.max(0, itemCount[0] - 1));
            ui(() -> {
                ArrayList<RecyclerListView> lists = new ArrayList<>();
                collect(LaunchActivity.getLastFragment().getFragmentView(), RecyclerListView.class, lists);
                if (!lists.isEmpty()) {
                    lists.get(0).scrollToPosition(target);
                }
            });
            sleep(300);
            allSettings.addAll(windowTexts());
        }
        check("the old encrypted notifications setting is gone", itemCount[0] > 0 && !allSettings.contains("Шифрованные сообщения"), itemCount[0] + " " + allSettings);
        shot("21-notifications");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(1500);
        open(PEER);
        ui(() -> SpidergramUi.show(chat(), PEER));
        sleep(2500);
        shot("22-encryption");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(1500);
        if (chat() != null) {
            back();
        }
    }

    /** Somebody else's voice message in the private chat; returns what is on the wire. */
    private static String postVoice(Peer peer) throws Exception {
        File dir = ApplicationLoader.applicationContext.getExternalFilesDir(null);
        File sound = new File(dir, "voice.ogg");
        write(sound, SpiderCrypto.randomBytes(20000)); // nobody plays it here
        byte[] fileKey = SpiderCrypto.randomBytes(SpiderFile.KEY_BYTES);
        SpiderMedia.Descriptor x = new SpiderMedia.Descriptor();
        x.kind = SpiderMedia.KIND_DOCUMENT;
        x.fileKey = fileKey;
        x.plainSize = sound.length();
        x.cipherSize = SpiderFile.encryptedLength(sound.length());
        x.mime = "audio/ogg";
        TLRPC.TL_documentAttributeAudio a = new TLRPC.TL_documentAttributeAudio();
        a.voice = true;
        a.duration = 7;
        a.waveform = SpiderCrypto.randomBytes(63);
        a.flags |= 4;
        x.attributes.add(a);
        String object;
        try (SpiderFile.Encryptor enc = new SpiderFile.Encryptor(sound, fileKey)) {
            object = SpiderRelay.uploadObject(enc, null);
        }
        SpiderKeys.Key k = SpiderKeys.keys(ME, PEER).get(0);
        String wire = SpiderCodec.seal(k.aeadKey, k.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, PEER), PEER, x.pack(), true, true);
        peer.post(PEER, SpiderRelayCodec.TYPE_MESSAGE, SpiderRelayCodec.FLAG_RELAY_ONLY, null, SpiderCodec.unwrapBytes(wire), now(), SpiderRelay.fromHex(object), x.cipherSize);
        return wire;
    }

    private static void voice(Peer peer) throws Exception {
        open(PEER);
        String wire = postVoice(peer);
        MessageObject[] got = new MessageObject[1];
        await("a voice message comes", 30000, () -> {
            for (MessageObject o : new ArrayList<>(chat().messages)) {
                if (o != null && o.isVoice()) {
                    got[0] = o;
                }
            }
            return got[0] != null;
        }, () -> dump(PEER));
        if (got[0] == null) {
            return;
        }
        check("it has not been listened to", got[0].isContentUnread(), null);
        shot("23-voice");
        ui(() -> MessagesController.getInstance(0).markMessageContentAsRead(got[0]));
        String id = SpiderRelayCodec.wireId(wire);
        await("its author learns that it was listened to", 30000, () -> {
            SpiderRelayCodec.Item item = peer.next(PEER, SpiderRelayCodec.TYPE_READ);
            return item != null && (item.flags & SpiderRelayCodec.FLAG_CONTENT) != 0 && SpiderControl.toHex(item.envelope).contains(id);
        }, null);
        await("and the dot is gone", 10000, () -> !got[0].isContentUnread(), null);
        back();
        String tab = tab(PEER, MediaDataController.MEDIA_AUDIO);
        check("it is in the tab with voice messages", tab.startsWith("1 end"), tab);
    }

    // ---- jumps in a long history ------------------------------------------------------------------------------------------

    private static final int JUMPS = 9;

    /** A page of the topic as if it had been loaded from Telegram. */
    private static void history(int firstId, int count, int firstDate, int step, String text) {
        TLRPC.TL_messages_channelMessages page = new TLRPC.TL_messages_channelMessages();
        for (int i = count; i >= 1; i--) {
            TLRPC.TL_message m = message(FORUM, PEER, firstId + i - 1, text + i, firstDate + (i - 1) * step);
            TLRPC.TL_messageReplyHeader r = new TLRPC.TL_messageReplyHeader();
            r.forum_topic = true;
            r.reply_to_msg_id = JUMPS;
            r.flags |= 8 | 16;
            m.reply_to = r;
            m.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            page.messages.add(m);
        }
        MessagesStorage.getInstance(0).putMessages(page, FORUM, 0, 0, false, 0, JUMPS);
    }

    private static boolean onScreen(String text) {
        boolean[] yes = new boolean[1];
        ui(() -> {
            org.telegram.ui.Components.RecyclerListView list = chat().getChatListView();
            for (int i = 0; i < list.getChildCount(); i++) {
                View v = list.getChildAt(i);
                if (v instanceof org.telegram.ui.Cells.ChatMessageCell && v.getBottom() > 0 && v.getTop() < list.getHeight()) {
                    MessageObject o = ((org.telegram.ui.Cells.ChatMessageCell) v).getMessageObject();
                    yes[0] |= o != null && o.messageOwner != null && text.equals(o.messageOwner.message);
                }
            }
        });
        return yes[0];
    }

    /** The texts the chat has loaded, oldest first. */
    private static ArrayList<String> loaded() {
        ArrayList<String> out = new ArrayList<>();
        ui(() -> {
            for (MessageObject o : chat().messages) {
                if (o.getId() != 0 && o.messageOwner instanceof TLRPC.TL_message && o.messageOwner.message != null && !o.messageOwner.message.isEmpty()) {
                    out.add(0, o.messageOwner.message);
                }
            }
        });
        return out;
    }

    private static String ends(ArrayList<String> l) {
        return l.isEmpty() ? "nothing" : l.size() + ": " + l.get(0) + " .. " + l.get(l.size() - 1);
    }

    /** Scrolls until this text is loaded and on the screen; what is loaded has to be a piece of the whole without a gap. */
    private static void scrollTo(String name, String text, boolean down, ArrayList<String> whole) {
        boolean there = false;
        for (int i = 0; i < 500 && !there; i++) {
            ui(() -> chat().getChatListView().scrollBy(0, (down ? 1 : -1) * chat().getChatListView().getHeight() * 3 / 4));
            sleep(70);
            there = onScreen(text);
        }
        ArrayList<String> l = loaded();
        check(name, there, ends(l));
        int at = l.isEmpty() ? -1 : whole.indexOf(l.get(0));
        boolean same = at >= 0 && at + l.size() <= whole.size() && whole.subList(at, at + l.size()).equals(l);
        String first = "";
        for (int i = 0; !same && at >= 0 && i < l.size() && first.isEmpty(); i++) {
            if (at + i >= whole.size() || !whole.get(at + i).equals(l.get(i))) {
                first = ", after «" + (i == 0 ? "" : l.get(i - 1)) + "» comes «" + l.get(i) + "»";
            }
        }
        check("  nothing is missing and all is in order", same, ends(l) + first);
    }

    private static void jump(String name, int id, String text) {
        ui(() -> chat().scrollToMessageId(id, 0, true, 0, true, 0)); // what a tap on the pinned message does
        await(name, 15000, () -> onScreen(text), () -> ends(loaded()));
        sleep(1200);
        check("  and stays there", onScreen(text), ends(loaded()));
    }

    private static void jumps(Peer peer) throws Exception {
        org.telegram.messenger.TopicsController topics = MessagesController.getInstance(0).getTopicsController();
        ArrayList<String> whole = new ArrayList<>();
        history(1001, 300, now() - 7200, 20, "Тема ");
        for (int i = 1; i <= 300; i++) {
            whole.add("Тема " + i);
        }
        peer.topic = JUMPS;
        for (int i = 1; i <= 70; i++) {
            peer.say(FORUM, "Ящик номер " + i);
            whole.add("Ящик номер " + i);
        }
        await("seventy of the mailbox are here", 120000, () -> {
            SpiderRelay.wake();
            sleep(1500);
            return rows("SELECT COUNT(*) FROM messages_topics WHERE uid = " + FORUM + " AND topic_id = " + JUMPS + " AND mid < 0", 1).equals(" [70]");
        }, () -> rows("SELECT COUNT(*) FROM messages_topics WHERE uid = " + FORUM + " AND topic_id = " + JUMPS + " AND mid < 0", 1));
        history(1301, 30, now() + 1, 0, "Конец ");
        for (int i = 1; i <= 30; i++) {
            whole.add("Конец " + i);
        }
        ui(() -> org.telegram.ui.Components.Forum.ForumUtilities.openTopic(LaunchActivity.getLastFragment(), FORUM_ID, topics.findTopic(FORUM_ID, JUMPS), 0));
        await("the long topic is open", 30000, () -> chat() != null && chat().getTopicId() == JUMPS && !chat().messages.isEmpty(), () -> LaunchActivity.getLastFragment());
        sleep(2000);
        ui(() -> chat().scrollToLastMessage(false, false));
        sleep(1500);
        check("at its end", onScreen("Конец 30"), ends(loaded()));

        jump("a jump to an old message of Telegram", 1100, "Тема 100");
        shot("25-jump");
        scrollTo("from there down to the end", "Конец 30", true, whole);
        int[] loads = new int[1];
        NotificationCenter.NotificationCenterDelegate d = (id, account, args) -> loads[0]++;
        ui(() -> NotificationCenter.getInstance(0).addObserver(d, NotificationCenter.messagesDidLoad));
        sleep(5000);
        ui(() -> NotificationCenter.getInstance(0).removeObserver(d, NotificationCenter.messagesDidLoad));
        check("at the end nothing is loaded again and again", loads[0] == 0, loads[0]);

        jump("back to the old one", 1100, "Тема 100");
        TLRPC.Message mine = find(FORUM, "Ящик номер 35");
        jump("a jump to a message of the mailbox", mine.id, "Ящик номер 35");
        shot("26-jump-mailbox");
        scrollTo("from there down to the end", "Конец 30", true, whole);
        jump("to it again", 1150, "Тема 150");
        jump("and to the mailbox", mine.id, "Ящик номер 35");
        scrollTo("from there up", "Тема 240", false, whole);

        jump("once more to the old one", 1100, "Тема 100");
        peer.say(FORUM, "Ящик последний");
        whole.add("Ящик последний");
        await("a message comes meanwhile", 60000, () -> {
            SpiderRelay.wake();
            sleep(1500);
            return find(FORUM, "Ящик последний") != null;
        }, null);
        scrollTo("it is at the end", "Ящик последний", true, whole);

        jump("the old one for the search", 1050, "Тема 50");
        ui(() -> chat().openSearchWithText("Ящик номер 47"));
        await("the search goes to what it has found", 20000, () -> onScreen("Ящик номер 47"), () -> ends(loaded()));
        shot("27-jump-search");
        back();
        if (chat() != null) {
            back(); // the first «back» closes the search
        }
        ui(() -> MessagesController.getInstance(0).markDialogAsRead(FORUM, 1330, 1330, now(), false, JUMPS, 0, true, 0));
        await("the long topic is read", 10000, () -> SpiderRelay.unreadCount(0, FORUM, JUMPS) == 0, () -> SpiderRelay.unreadCount(0, FORUM, JUMPS));
    }

    // ---- music: personal playlists and the player -----------------------------------------------------------------------

    private static final String LIST = "Дорожная";
    private static final String OLD_LIST = "Старая";
    private static final long CLOSED_ID = 3234567890L;

    /** Reports of listening that would really go to Telegram. */
    private static final CopyOnWriteArrayList<Long> listens = new CopyOnWriteArrayList<>();

    /** A tone the player can really play. */
    private static byte[] wav(int seconds) {
        int rate = 8000, n = rate * seconds;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44 + n * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + n * 2).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII))
                .putInt(16).putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(n * 2);
        for (int i = 0; i < n; i++) {
            b.putShort((short) (Math.sin(i * 0.3) * 3000));
        }
        return b.array();
    }

    private static TLRPC.TL_documentAttributeAudio musicAttribute(String title, int seconds) {
        TLRPC.TL_documentAttributeAudio a = new TLRPC.TL_documentAttributeAudio();
        a.duration = seconds;
        a.title = title;
        a.performer = "Паук";
        a.flags |= 1 | 2;
        return a;
    }

    static TLRPC.TL_documentAttributeFilename fileName(String name) {
        TLRPC.TL_documentAttributeFilename f = new TLRPC.TL_documentAttributeFilename();
        f.file_name = name;
        return f;
    }

    /** A track as if Telegram had delivered it, with its file already here. */
    private static MessageObject song(long dialogId, int id, String title, int seconds, boolean protect) throws Exception {
        TLRPC.TL_message m = message(dialogId, ME, id, "", now() - 5000 + id % 1000);
        TLRPC.TL_document doc = new TLRPC.TL_document();
        doc.id = 90000 + id;
        doc.access_hash = 5;
        doc.file_reference = new byte[]{1, 2, 3};
        doc.dc_id = 2;
        doc.date = now() - 5000;
        doc.mime_type = "audio/x-wav";
        byte[] body = wav(seconds);
        doc.size = body.length;
        doc.attributes.add(musicAttribute(title, seconds));
        doc.attributes.add(fileName(title + ".wav"));
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = doc;
        media.flags |= 1;
        m.media = media;
        m.noforwards = protect;
        File at = FileLoader.getInstance(0).getPathToMessage(m);
        at.getParentFile().mkdirs();
        write(at, body);
        ArrayList<TLRPC.Message> one = new ArrayList<>();
        one.add(m);
        MessagesStorage.getInstance(0).putMessages(one, false, true, true, 0, 0, 0);
        return new MessageObject(0, m, false, true);
    }

    private static MessageObject playing() {
        return MediaController.getInstance().getPlayingMessageObject();
    }

    private static boolean sounds(int id) {
        MessageObject o = playing();
        return o != null && o.getId() == id && !MediaController.getInstance().isMessagePaused();
    }

    private static String player() {
        MessageObject o = playing();
        return o == null ? "nothing plays" : o.getId() + " " + o.getMusicTitle() + " at " + o.audioProgressSec + " s, " + o.audioProgress
                + (MediaController.getInstance().isMessagePaused() ? ", paused" : "");
    }

    /** The player counts what has been listened to when it pauses; stopping then sends it. */
    private static void pauseAndStop() {
        ui(() -> MediaController.getInstance().pauseMessage(playing()));
        sleep(800);
        stopMusic();
    }

    private static void stopMusic() {
        ui(() -> MediaController.getInstance().cleanupPlayer(true, true));
        sleep(1000);
    }

    static <T> void collect(View v, Class<T> type, List<T> out) {
        if (type.isInstance(v)) {
            out.add(type.cast(v));
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collect(g.getChildAt(i), type, out);
            }
        }
    }

    private static void texts(View v, List<String> out) {
        if (v == null || v.getVisibility() != View.VISIBLE) {
            return;
        }
        CharSequence s = v instanceof TextView ? ((TextView) v).getText() : v instanceof SimpleTextView ? ((SimpleTextView) v).getText() : null;
        if (s != null && s.length() > 0) {
            out.add(s.toString());
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                texts(g.getChildAt(i), out);
            }
        }
    }

    /** Everything written in all the windows of the app, popups included. */
    static ArrayList<String> windowTexts() {
        ArrayList<String> out = new ArrayList<>();
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                texts(root, out);
            }
        });
        return out;
    }

    private static SpiderPlaylistsActivity screen() {
        BaseFragment f = LaunchActivity.getLastFragment();
        return f instanceof SpiderPlaylistsActivity ? (SpiderPlaylistsActivity) f : null;
    }

    private static RecyclerListView listOfScreen() {
        ArrayList<RecyclerListView> out = new ArrayList<>();
        collect(screen().getFragmentView(), RecyclerListView.class, out);
        return out.get(0);
    }

    private static int rowsOfScreen() {
        int[] n = {-1};
        ui(() -> {
            if (screen() != null) {
                n[0] = listOfScreen().getAdapter().getItemCount();
            }
        });
        return n[0];
    }

    private static ArrayList<String> screenTexts() {
        ArrayList<String> out = new ArrayList<>();
        ui(() -> {
            if (screen() != null) {
                texts(screen().getFragmentView(), out);
            }
        });
        return out;
    }

    private static void closeScreens() {
        for (int i = 0; i < 4 && screen() != null; i++) {
            ui(() -> screen().finishFragment());
            sleep(1200);
        }
    }

    private static SpiderMusic.Playlist stored(String name) {
        for (SpiderMusic.Playlist p : SpiderMusic.read(0)) {
            if (name.equals(p.name)) {
                return p;
            }
        }
        return null;
    }

    private static String storedTracks(String name) {
        SpiderMusic.Playlist p = stored(name);
        if (p == null) {
            return "no list";
        }
        StringBuilder sb = new StringBuilder();
        for (SpiderMusic.Track t : p.tracks) {
            sb.append(" ").append(t.dialogId).append("/").append(t.messageId).append(t.isRelay() ? "r" : "").append(" kind ").append(t.peerKind);
        }
        return sb.toString();
    }

    private static AudioPlayerAlert alert() {
        BaseFragment f = LaunchActivity.getLastFragment();
        return f != null && f.getVisibleDialog() instanceof AudioPlayerAlert ? (AudioPlayerAlert) f.getVisibleDialog() : null;
    }

    /** What the menu button of this track's row in the player offers. */
    private static ArrayList<String> rowMenu(int id, String picture) {
        ArrayList<String> before = windowTexts();
        boolean[] pressed = new boolean[1];
        ui(() -> {
            ArrayList<AudioPlayerCell> cells = new ArrayList<>();
            collect(alert().getWindow().getDecorView(), AudioPlayerCell.class, cells);
            for (AudioPlayerCell cell : cells) {
                MessageObject o = cell.getMessageObject();
                if (!pressed[0] && o != null && o.getId() == id && cell.getChildAt(0).getVisibility() == View.VISIBLE) {
                    pressed[0] = true;
                    cell.getChildAt(0).performClick();
                }
            }
        });
        sleep(1500);
        ArrayList<String> after = windowTexts();
        for (String s : before) {
            after.remove(s);
        }
        check("the row of track " + id + " has its menu button", pressed[0], after);
        if (picture != null) {
            shot(picture);
        }
        String add = LocaleController.getString(R.string.SpiderPlaylistAdd);
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                ArrayList<String> in = new ArrayList<>();
                texts(root, in);
                if (in.contains(add)) {
                    root.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK));
                    root.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK));
                }
            }
        });
        sleep(1200);
        check("and the menu closes", !windowTexts().contains(add), null);
        return after;
    }

    private static boolean offersExport(List<String> menu) {
        return menu.contains(LocaleController.getString(R.string.Forward)) || menu.contains(LocaleController.getString(R.string.ShareFile))
                || menu.contains(LocaleController.getString(R.string.AudioSaveTo));
    }

    private static SpiderPlaylistResolver.Result[] resolve(SpiderMusic.Track... tracks) throws Exception {
        SpiderPlaylistResolver.Result[][] got = new SpiderPlaylistResolver.Result[1][];
        CountDownLatch done = new CountDownLatch(1);
        ui(() -> SpiderPlaylistResolver.start(0, java.util.Arrays.asList(tracks), r -> {
            got[0] = r;
            done.countDown();
        }));
        done.await(30, TimeUnit.SECONDS);
        return got[0];
    }

    private static String states(SpiderPlaylistResolver.Result[] r) {
        if (r == null) {
            return "no answer";
        }
        StringBuilder sb = new StringBuilder();
        for (SpiderPlaylistResolver.Result x : r) {
            sb.append(" ").append(x.state);
        }
        return sb.toString();
    }

    private static void play(MessageObject o) {
        ui(() -> {
            o.audioProgress = 0;
            o.audioProgressSec = 0;
            MediaController.getInstance().setPlaylist(new ArrayList<>(Collections.singletonList(o)), o, 0, false, null);
        });
    }

    /** The finished track starts from the beginning, and really plays: the position moves on from there. */
    private static void again(int id, String name) {
        await(name, 15000, () -> sounds(id) && playing().audioProgressSec <= 1, SpiderE2E::player);
        await("and really plays", 10000, () -> sounds(id) && playing().audioProgressSec >= 3 && playing().audioProgressSec <= 4, SpiderE2E::player);
    }

    /** One track in a list of its own, as in a filtered list of a chat. */
    private static void oneTrack(MessageObject a) {
        play(a);
        await("a track plays", 20000, () -> sounds(a.getId()) && playing().audioProgressSec >= 2, SpiderE2E::player);
        ui(() -> MediaController.getInstance().playNextMessage());
        sleep(1000);
        check("«next» in a list of one track leaves it playing", sounds(a.getId()), player());
        await("without «repeat» it stops at its end", 15000, () -> playing() != null && MediaController.getInstance().isMessagePaused(), SpiderE2E::player);
        stopMusic();
        ui(() -> SharedConfig.setRepeatMode(1));
        play(a);
        await("with «repeat» it plays", 20000, () -> sounds(a.getId()) && playing().audioProgressSec >= 4, SpiderE2E::player);
        again(a.getId(), "and at its end starts again");
        stopMusic();
        ui(() -> SharedConfig.setRepeatMode(0));
    }

    private static void music(Peer peer) throws Exception {
        MessageObject a = song(PLAIN, 901, "Первая", 60, false);
        MessageObject b = song(PLAIN, 902, "Вторая", 60, false);
        MessageObject c = song(PLAIN, 903, "Запретная", 60, true);
        MessageObject third = song(PLAIN, 904, "Третья", 60, false);
        MessageObject brief = song(PLAIN, 905, "Короткая", 5, false);
        MessageObject loop = song(PLAIN, 906, "Кольцо", 6, false);
        sleep(1500);
        oneTrack(loop);

        SpiderMusic.Track ta = SpiderMusic.capture(a), tb = SpiderMusic.capture(b), tc = SpiderMusic.capture(c), td = SpiderMusic.capture(third);
        check("tracks can be saved", ta != null && tb != null && tc != null && td != null, a.isMusic() + " " + a.getDialogId());
        ui(() -> SpiderMusic.edit(0, lists -> {
            SpiderMusic.Playlist p = new SpiderMusic.Playlist(LIST);
            p.tracks.add(ta);
            p.tracks.add(tc);
            p.tracks.add(td);
            return lists.add(p);
        }));

        // the list on its screen, while the catalogue adds a track behind its back
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(SpiderPlaylistsActivity.create(0, null)));
        await("the playlists are listed", 10000, () -> rowsOfScreen() == 1 && screenTexts().contains(LIST), SpiderE2E::screenTexts);
        sleep(2000); // a click during the transition opens nothing
        ui(() -> listOfScreen().clickItem(null, 0));
        sleep(1500);
        await("the list shows its tracks", 20000, () -> screenTexts().contains("Первая") && screenTexts().contains("Запретная"), SpiderE2E::screenTexts);
        String id = stored(LIST).id;
        ui(() -> SpiderMusic.edit(0, lists -> {
            SpiderMusic.find(lists, id).tracks.add(0, tb);
            return true;
        }));
        ui(() -> listOfScreen().longClickItem(null, 2));
        sleep(1000);
        ui(() -> ((AlertDialog) screen().getVisibleDialog()).getButton(DialogInterface.BUTTON_POSITIVE).performClick());
        sleep(1500);
        check("removing a track keeps the one added meanwhile", stored(LIST).tracks.equals(java.util.Arrays.asList(tb, tc, td)), storedTracks(LIST));
        await("and the screen shows what is stored", 20000, () -> rowsOfScreen() == 5 && screenTexts().contains("Вторая") && !screenTexts().contains("Первая"), SpiderE2E::screenTexts);
        shot("30-playlist");

        // playing the list
        ui(() -> listOfScreen().clickItem(null, 0));
        await("the playlist plays from its first track", 30000, () -> sounds(902) && MediaController.getInstance().isSpiderPersonalPlaylist(), SpiderE2E::player);
        await("with the player open", 10000, () -> alert() != null, () -> LaunchActivity.getLastFragment().getVisibleDialog());
        sleep(1500);
        shot("31-player");
        ArrayList<String> menu = rowMenu(902, "32-menu");
        check("the menu of an ordinary track offers to forward it", menu.contains(LocaleController.getString(R.string.Forward)), menu);
        menu = rowMenu(903, "33-menu-protected");
        check("the menu of a protected track offers neither forwarding nor saving", menu.contains(LocaleController.getString(R.string.SpiderPlaylistAdd)) && !offersExport(menu), menu);
        ui(() -> MediaController.getInstance().playNextMessage());
        await("«next» goes to the second track", 10000, () -> sounds(903) && playing().audioProgressSec >= 1, SpiderE2E::player);
        sleep(1000);
        menu = rowMenu(902, null);
        check("while a protected track plays, the others keep their menu", menu.contains(LocaleController.getString(R.string.Forward)), menu);
        ui(() -> MediaController.getInstance().playNextMessage());
        await("then the third", 10000, () -> sounds(904) && playing().audioProgressSec >= 1, SpiderE2E::player);
        ui(() -> MediaController.getInstance().playNextMessage());
        await("and round to the first", 10000, () -> sounds(902) && playing().audioProgressSec >= 1, SpiderE2E::player);
        ui(() -> {
            SpiderMusic.setMuted(c, true);
            MediaController.getInstance().spiderMusicPreferencesChanged();
            MediaController.getInstance().playNextMessage();
        });
        await("a skipped track is passed over", 10000, () -> sounds(904) && playing().audioProgressSec >= 1, SpiderE2E::player);
        ui(() -> {
            SpiderMusic.setMuted(c, false);
            MediaController.getInstance().spiderMusicPreferencesChanged();
            if (alert() != null) {
                alert().dismiss();
            }
        });
        sleep(1000);
        stopMusic();
        closeScreens();

        ui(() -> MediaController.getInstance().setSpiderPersonalPlaylist(new ArrayList<>(Collections.singletonList(brief)), brief));
        await("a short list plays", 20000, () -> sounds(905) && playing().audioProgressSec >= 1, SpiderE2E::player);
        await("and stops at its end", 15000, () -> playing() == null || MediaController.getInstance().isMessagePaused(), SpiderE2E::player);
        stopMusic();
        ui(() -> {
            SharedConfig.setRepeatMode(1);
            SpiderMusic.setMuted(c, true);
            loop.audioProgress = 0;
            loop.audioProgressSec = 0;
            MediaController.getInstance().setSpiderPersonalPlaylist(new ArrayList<>(java.util.Arrays.asList(loop, c)), loop);
        });
        await("a track whose only neighbour is skipped plays", 20000, () -> sounds(906) && playing().audioProgressSec >= 4, SpiderE2E::player);
        again(906, "and with «repeat» starts again");
        stopMusic();
        ui(() -> {
            SharedConfig.setRepeatMode(0);
            SpiderMusic.setMuted(c, false);
        });

        // what Telegram is told about listening
        listens.clear();
        play(a);
        await("an ordinary track plays", 20000, () -> sounds(901) && playing().audioProgressSec >= 4, SpiderE2E::player);
        pauseAndStop();
        await("listening to it is reported, as Telegram does", 10000, () -> listens.contains(90901L), listens::toString);

        // a song in an encrypted chat
        File dir = ApplicationLoader.applicationContext.getExternalFilesDir(null);
        File sound = new File(dir, "song.wav");
        write(sound, wav(8));
        byte[] fileKey = SpiderCrypto.randomBytes(SpiderFile.KEY_BYTES);
        SpiderMedia.Descriptor x = new SpiderMedia.Descriptor();
        x.kind = SpiderMedia.KIND_DOCUMENT;
        x.fileKey = fileKey;
        x.plainSize = sound.length();
        x.cipherSize = SpiderFile.encryptedLength(sound.length());
        x.mime = "audio/x-wav";
        x.attributes.add(musicAttribute("Тайная", 8));
        x.attributes.add(fileName("Тайная.wav"));
        String object;
        try (SpiderFile.Encryptor enc = new SpiderFile.Encryptor(sound, fileKey)) {
            object = SpiderRelay.uploadObject(enc, null);
        }
        SpiderKeys.Key k = SpiderKeys.keys(ME, PEER).get(0);
        open(PEER);
        String wire = SpiderCodec.seal(k.aeadKey, k.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, PEER), PEER, x.pack(), true, true);
        peer.post(PEER, SpiderRelayCodec.TYPE_MESSAGE, SpiderRelayCodec.FLAG_RELAY_ONLY, null, SpiderCodec.unwrapBytes(wire), now(), SpiderRelay.fromHex(object), x.cipherSize);
        MessageObject[] got = new MessageObject[1];
        await("an encrypted song comes", 30000, () -> {
            for (MessageObject o : new ArrayList<>(chat().messages)) {
                if (o != null && o.isMusic()) {
                    got[0] = o;
                }
            }
            return got[0] != null;
        }, () -> dump(PEER));
        if (got[0] != null) {
            ui(() -> FileLoader.getInstance(0).loadFile(got[0].getDocument(), got[0], FileLoader.PRIORITY_HIGH, 0));
            await("it is downloaded and decrypted", 30000, () -> FileLoader.getInstance(0).getPathToMessage(got[0].messageOwner).isFile(), () -> dump(PEER));
            sleep(1000);
            listens.clear();
            ui(() -> {
                got[0].checkMediaExistance();
                MediaController.getInstance().setPlaylist(new ArrayList<>(Collections.singletonList(got[0])), got[0], 0, false, null);
            });
            await("it plays", 20000, () -> sounds(got[0].getId()) && playing().audioProgressSec >= 4, SpiderE2E::player);
            pauseAndStop();
            sleep(2000);
            check("nothing is reported about listening to it", listens.isEmpty(), listens);
            SpiderMusic.Track te = SpiderMusic.capture(got[0]);
            check("it can be kept in a playlist", te != null && te.isRelay(), got[0].getId());
            if (te != null) {
                ui(() -> SpiderMusic.edit(0, lists -> SpiderMusic.find(lists, id).tracks.add(te)));
                SpiderPlaylistResolver.Result[] r = resolve(te);
                check("and is found again from there", r != null && r[0].state == SpiderPlaylistResolver.State.READY, states(r));
            }
        }
        await("the chat is read", 20000, () -> SpiderRelay.unreadCount(0, PEER, 0) == 0, null);
        back();

        // a protected channel that only the database knows, and an entry of the old format
        TLRPC.TL_channel closed = group();
        closed.id = CLOSED_ID;
        closed.title = "Закрытый канал";
        closed.megagroup = false;
        closed.broadcast = true;
        closed.creator = false;
        closed.noforwards = true;
        ArrayList<TLRPC.Chat> chats = new ArrayList<>();
        chats.add(closed);
        MessagesStorage.getInstance(0).putUsersAndChats(null, chats, true, true);
        song(-CLOSED_ID, 950, "Из закрытого", 4, false);
        sleep(1500);
        check("the channel is known only to the database", MessagesController.getInstance(0).getChat(CLOSED_ID) == null, null);
        SpiderMusic.Track old = new SpiderMusic.Track(-CLOSED_ID, 950);
        ui(() -> SpiderMusic.edit(0, lists -> {
            SpiderMusic.Playlist p = new SpiderMusic.Playlist(OLD_LIST);
            p.tracks.add(old);
            return lists.add(p);
        }));
        SpiderPlaylistResolver.Result[] r = resolve(old);
        check("a track of it is found", r != null && r[0].state == SpiderPlaylistResolver.State.READY, states(r));
        check("and the player knows the channel is protected", MessagesController.getInstance(0).isPeerNoForwards(-CLOSED_ID), MessagesController.getInstance(0).getChat(CLOSED_ID));
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(SpiderPlaylistsActivity.create(0, null)));
        await("both playlists are listed", 10000, () -> rowsOfScreen() == 2, SpiderE2E::screenTexts);
        sleep(2000);
        ui(() -> listOfScreen().clickItem(null, 1));
        sleep(1500);
        await("the old entry learns what kind of chat it is in", 20000, () -> !stored(OLD_LIST).tracks.get(0).lacksPeerMetadata(), () -> storedTracks(OLD_LIST));
        sleep(3000);
        check("and its row stays", screenTexts().contains("Из закрытого"), screenTexts());
        closeScreens();
        log("playlist: " + storedTracks(LIST));
    }

    private static void sql(String statement) {
        CountDownLatch done = new CountDownLatch(1);
        MessagesStorage storage = MessagesStorage.getInstance(0);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                storage.getDatabase().executeFast(statement).stepThis().dispose();
            } catch (Throwable e) {
                Log.e(TAG, "sql", e);
                check("sql", false, e);
            } finally {
                done.countDown();
            }
        });
        try {
            done.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
    }

    private static int saved(String name) {
        return ApplicationLoader.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE).getAll().size();
    }

    private static void musicAfterRestart() throws Exception {
        SpiderMusic.Playlist p = stored(LIST);
        check("playlists survive a restart", p != null && p.tracks.size() == 4 && p.tracks.get(3).isRelay(), storedTracks(LIST));
        if (p == null || p.tracks.size() != 4) {
            return;
        }
        SpiderMusic.Track relay = p.tracks.get(3);
        SpiderPlaylistResolver.Result[] r = resolve(p.tracks.toArray(new SpiderMusic.Track[0]));
        check("and their tracks are found", states(r).equals(" READY READY READY READY"), states(r));
        int local = relay.messageIdForAccount(0);
        for (String table : new String[]{"messages_v2", "media_v4"}) {
            sql("DELETE FROM " + table + " WHERE uid = " + PEER + " AND mid = " + local);
        }
        r = resolve(relay);
        check("an encrypted song is still found when the chat's cache has lost it", r != null && r[0].state == SpiderPlaylistResolver.State.READY, local + states(r));
        check("there is something to forget", saved("spider_music_" + ME) > 0 && saved("spider_music_relay_" + ME) > 0 && saved("spider_pins_" + ME) > 0, saved("spider_music_" + ME) + " " + saved("spider_music_relay_" + ME) + " " + saved("spider_pins_" + ME));
        ui(() -> MessagesController.getInstance(0).performLogout(0));
        await("logout takes the playlists and local pins with it", 20000, () -> saved("spider_music_" + ME) == 0 && saved("spider_music_relay_" + ME) == 0 && saved("spider_pins_" + ME) == 0,
                () -> saved("spider_music_" + ME) + " " + saved("spider_music_relay_" + ME) + " " + saved("spider_pins_" + ME));
        sleep(5000);
        shot("39-logged-out");
    }

    /** A visible part of the message field with this description (null if there is none). */
    private static View described(String description) {
        View[] out = new View[1];
        ui(() -> {
            ArrayList<View> all = new ArrayList<>();
            collect(chat().getChatActivityEnterView(), View.class, all);
            for (View v : all) {
                if (v.getContentDescription() != null && description.contentEquals(v.getContentDescription()) && v.isShown() && v.getAlpha() > 0.5f) {
                    out[0] = v;
                }
            }
        });
        return out[0];
    }

    /** Presses the button (or whatever can be pressed around the words) with this text in any window. */
    static void press(String text) {
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                ArrayList<TextView> all = new ArrayList<>();
                collect(root, TextView.class, all);
                for (TextView v : all) {
                    if (v.isShown() && text.contentEquals(v.getText())) {
                        View at = v;
                        while (at != null && !at.hasOnClickListeners()) {
                            at = at.getParent() instanceof View ? (View) at.getParent() : null;
                        }
                        if (at != null) {
                            at.performClick();
                            return;
                        }
                    }
                }
            }
            check("there is something to press: " + text, false, null);
        });
    }

    private static void type(String text, boolean send) {
        ui(() -> {
            chat().getChatActivityEnterView().setFieldText(text);
            if (send) {
                chat().getChatActivityEnterView().getSendButton().performClick();
            }
        });
    }

    /** What must not leave the phone readable, and the one question while a chat waits for its key. */
    private static void leaks() throws Exception {
        log("== leaks");
        final String ai = LocaleController.getString(R.string.AIEditor);
        final String lines = "Первая строка\nВторая строка\nТретья строка\nЧетвёртая строка";
        song(PLAIN, 903, "Запретная", 60, false); // protected, it kept Telegram from letting this chat be photographed
        open(PLAIN);
        type(lines, false);
        await("the AI button is there in a chat without encryption", 10000, () -> described(ai) != null, null);
        shot("40-plain-ai");
        type("", false);
        back();
        open(PEER);
        type(lines, false);
        sleep(2500);
        check("it is not there in an encrypted chat", described(ai) == null, null);
        shot("41-sealed-no-ai");
        ui(() -> SpidergramUi.onLockClick(chat()));
        await("with the lock open it comes back", 10000, () -> described(ai) != null, null);
        check("and the lock can be closed right there", windowTexts().contains(SpiderStrings.UNDO), windowTexts());
        shot("42-lock-open");
        press(SpiderStrings.UNDO);
        await("closed again, the button goes", 10000, () -> Spidergram.isEncrypted(0, PEER, 0) && described(ai) == null, null);
        type("", false);

        // A word that is nowhere else, on its whole way: typed with a link and a tag, kept as a draft, sent, edited, looked for.
        spotted.clear();
        canary = "канарейка";
        final String bird = "Тут канарейка https://example.com/канарейка и тег #канарейка", bird2 = "Исправленная канарейка, снова https://example.com/канарейка";
        type(bird, false);
        sleep(4000); // a link preview, suggestions and the like come after a moment
        back();
        sleep(1000); // the draft goes out when the chat is left
        open(PEER);
        type(bird, true);
        await("the message with the canary is sent", 20000, () -> shown(bird) != null && shown(bird).isSent(), () -> dump(PEER));
        ui(() -> {
            MessageObject own = shown(bird);
            own.editingMessage = bird2;
            own.editingMessageEntities = new ArrayList<>();
            SendMessagesHelper.getInstance(0).editMessage(own, null, null, null, null, null, null, false, false, null);
        });
        await("and edited", 20000, () -> shown(bird2) != null, () -> dump(PEER));
        TLRPC.messages_Messages birds = ask(searchIn(PEER, "канарейка", 0));
        check("and found by a search in the chat", birds != null && !birds.messages.isEmpty(), texts(birds));
        sleep(2000);
        check("no request of any kind has carried the word", spotted.isEmpty(), spotted);
        type("", false);
        back();
        open(PLAIN);
        type("Обычная канарейка", true);
        await("the watch itself works: in a chat without encryption the word is seen", 15000, () -> !spotted.isEmpty(), null);
        canary = null;
        back();

        // The key of a chat has not come yet.
        ui(() -> SpiderAuto.enable(0, PLAIN));
        SpiderKeys.removeAll(ME, PLAIN);
        check("the chat waits for its key", SpiderAuto.waitsForKey(ME, PLAIN), null);
        wires.clear();
        final String past = "Ответ из уведомления", first = "Первое сообщение без ключа", next = "Второе сообщение без ключа", sealed = "Третье, уже с ключом";
        send(PLAIN, past, null, null);
        await("what comes past the screen is stopped", 15000, () -> {
            TLRPC.Message m = find(PLAIN, past);
            return m != null && m.send_state == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR;
        }, () -> dump(PLAIN));
        check("and has not left the phone", !wires.contains(past), wires);
        open(PLAIN);
        shot("43-waiting");
        type(first, true);
        await("the first message asks", 10000, () -> windowTexts().contains(SpiderStrings.ASK_PLAIN_TITLE), SpiderE2E::windowTexts);
        shot("44-question");
        press(SpiderStrings.CANCEL);
        sleep(1500);
        CharSequence left = chat().getChatActivityEnterView().getFieldText();
        check("on a no the text stays in the field", left != null && first.contentEquals(left), left);
        check("and nothing has left the phone", !wires.contains(first), wires);
        type(first, true);
        await("it asks again", 10000, () -> windowTexts().contains(SpiderStrings.ASK_PLAIN_TITLE), SpiderE2E::windowTexts);
        press(SpiderStrings.ASK_PLAIN_SEND);
        await("on a yes it goes out", 15000, () -> wires.contains(first), () -> wires);
        await("and the field is free for the next one", 10000, () -> {
            CharSequence now = chat().getChatActivityEnterView().getFieldText();
            return now == null || now.length() == 0;
        }, () -> chat().getChatActivityEnterView().getFieldText());
        sleep(500);
        type(next, true);
        await("the next one does not ask", 15000, () -> wires.contains(next) && !windowTexts().contains(SpiderStrings.ASK_PLAIN_TITLE), () -> wires + " " + windowTexts());
        ui(() -> SpiderAuto.rotate(0, PLAIN)); // the key is here
        sleep(1500);
        type(sealed, true);
        await("with the key messages are encrypted again", 15000, () -> shown(sealed) != null && SpidergramUi.wasEncrypted(shown(sealed)), () -> dump(PLAIN));
        check("nothing of that one is readable outside", !wires.contains(sealed), wires);
        shot("45-with-key");
        ui(() -> {
            for (MessageObject o : new ArrayList<>(chat().messages)) {
                if (o != null && o.isOut() && (o.isSending() || o.isSendError())) {
                    SendMessagesHelper.getInstance(0).cancelSendingMessage(o);
                }
            }
        });
        back();
        SpiderAuto.disable(ME, PLAIN);
        SpiderKeys.removeAll(ME, PLAIN);
        SpiderMarks.forget(ME, PLAIN);
        sleep(600);
    }

    /** The first message of the scenario below; there are older key messages in the chat. */
    private static final int KEY_LINES_FROM = 990100;
    /** And when it began: my own answers have numbers below zero. */
    private static int keyLinesSince;

    /** My key messages in the group that wait for a connection, as the database has them. */
    private static int keysOnTheirWay() {
        int n = 0;
        for (TLRPC.Message m : all(GROUP)) {
            n += m.id < 0 && m.out && SpiderControl.isValidControl(m.message) ? 1 : 0;
        }
        return n;
    }

    /** The service lines of the open chat that stand for key messages (or the rows that are folded into them). */
    private static ArrayList<org.telegram.ui.Cells.ChatActionCell> keyCells(boolean folded) {
        ArrayList<org.telegram.ui.Cells.ChatActionCell> out = new ArrayList<>();
        ui(() -> {
            ArrayList<org.telegram.ui.Cells.ChatActionCell> all = new ArrayList<>();
            collect(chat().getChatListView(), org.telegram.ui.Cells.ChatActionCell.class, all);
            for (org.telegram.ui.Cells.ChatActionCell c : all) {
                int id = c.getMessageObject() == null ? 0 : c.getMessageObject().getId();
                if (c.isSpiderLine() && (c.getSpiderLine() == null) == folded && (id < 0 ? c.getMessageObject().messageOwner.date >= keyLinesSince : id >= KEY_LINES_FROM)) {
                    out.add(c);
                }
            }
        });
        return out;
    }

    private static ArrayList<String> keyLines() {
        ArrayList<String> out = new ArrayList<>();
        for (org.telegram.ui.Cells.ChatActionCell c : keyCells(false)) {
            out.add(String.valueOf(c.getSpiderLine()));
        }
        return out;
    }

    /** A finger on the middle of this row of the chat. */
    private static void tap(View row) {
        final float[] xy = new float[2];
        final long at = android.os.SystemClock.uptimeMillis();
        ui(() -> {
            xy[0] = row.getLeft() + row.getWidth() / 2f;
            xy[1] = row.getTop() + row.getHeight() / 2f;
            chat().getChatListView().dispatchTouchEvent(android.view.MotionEvent.obtain(at, at, android.view.MotionEvent.ACTION_DOWN, xy[0], xy[1], 0));
        });
        sleep(60);
        ui(() -> chat().getChatListView().dispatchTouchEvent(android.view.MotionEvent.obtain(at, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, xy[0], xy[1], 0)));
    }

    /** Key messages of a chat are one line; a message delivered twice; what is typed after @. */
    private static void keyLine(Peer peer) throws Exception {
        log("== one line for the keys");
        final SpiderKeys.Key g = SpiderKeys.keys(ME, GROUP).get(0);
        final String text = "Сообщение до ключей", after = "Сообщение после ключей";
        final String wire = SpiderCodec.seal(g.aeadKey, g.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, GROUP), PEER, Spidergram.Body.pack(PEER, text, new ArrayList<>(), null, null), false, true);
        final String wire2 = SpiderCodec.seal(g.aeadKey, g.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, GROUP), PEER, Spidergram.Body.pack(PEER, after, new ArrayList<>(), null, null), false, true);
        keyLinesSince = now() - 1;
        open(GROUP);
        int id = KEY_LINES_FROM;
        deliverChannelMessage(GROUP, fromTelegram(GROUP, PEER, id++, wire, now()));
        await("an encrypted message comes", 15000, () -> shown(text) != null, () -> dump(GROUP));
        while (peer.next(GROUP, SpiderRelayCodec.TYPE_CONTROL) != null) {
            log("an older key message of the backup channel");
        }
        for (int i = 0; i < 4; i++) {
            deliverChannelMessage(GROUP, fromTelegram(GROUP, PEER, id++, SpiderControl.announce(peer.id, Spidergram.wireChatId(ME, GROUP), now()), now()));
            sleep(700);
        }
        await("four key messages (and my answer) take one line", 20000, () -> keyLines().size() == 1 && keyLines().get(0).matches("(?s)" + SpiderStrings.KEY_LINE + " · [4-9].*"), SpiderE2E::keyLines);
        boolean flat = true;
        for (View v : keyCells(true)) {
            flat &= v.getHeight() <= 1;
        }
        check("the others take no place", flat && keyCells(true).size() >= 3, keyCells(true).size());
        check("closed at first", !keyLines().get(0).contains("\n"), keyLines());
        shot("50-keys-closed");
        peer.await(GROUP, SpiderRelayCodec.TYPE_CONTROL, "my answer is in the backup channel too");
        check("my key messages that have not left yet are still keys", keysOnTheirWay() > 0 && find(GROUP, SpiderStrings.CONTROL_FORGED) == null && shown(SpiderStrings.CONTROL_FORGED) == null, dump(GROUP));
        String words = null;
        for (TLRPC.Message m : all(GROUP)) {
            if (m.id < 0 && m.out && SpiderControl.isValidControl(m.message)) {
                words = String.valueOf(new MessageObject(0, m, false, false).messageText);
            }
        }
        check("where they are shown outside the line there are words, no ciphertext", ("🔑 Spidergram: " + SpiderStrings.KEY_LINE_RAW).equals(words), words);
        tap(keyCells(false).get(0));
        await("a tap opens the list", 10000, () -> keyLines().size() == 1 && keyLines().get(0).split("\n").length >= 5, SpiderE2E::keyLines);
        shot("51-keys-open");
        tap(keyCells(false).get(0));
        await("another one closes it", 10000, () -> keyLines().size() == 1 && !keyLines().get(0).contains("\n"), SpiderE2E::keyLines);

        deliverChannelMessage(GROUP, fromTelegram(GROUP, PEER, id++, wire2, now()));
        await("the chat goes on", 15000, () -> shown(after) != null, () -> dump(GROUP));
        deliverChannelMessage(GROUP, fromTelegram(GROUP, PEER, id++, SpiderControl.announce(peer.id, Spidergram.wireChatId(ME, GROUP), now()), now()));
        await("the next key message starts a new line", 15000, () -> keyLines().size() == 2, SpiderE2E::keyLines);

        deliverChannelMessage(GROUP, fromTelegram(GROUP, PEER, id++, wire, now()));
        await("the same message once more is marked", 15000, () -> shown(SpiderStrings.REPEATED + "\n\n" + text) != null, () -> dump(GROUP));
        check("the first one is not", shown(text) != null, null);
        shot("52-repeated");

        spotted.clear();
        canary = "канарейка";
        type("@канарейка", false);
        sleep(2500);
        type("@gif канарейка", false);
        sleep(2500);
        check("neither the name after @ nor the words for a bot have left the phone", spotted.isEmpty(), spotted);
        canary = null;
        type("", false);
        await("everything here counts as read, the key messages in the lines too", 20000, () -> MessagesController.getInstance(0).dialogs_dict.get(GROUP).unread_count == 0,
                () -> MessagesController.getInstance(0).dialogs_dict.get(GROUP).unread_count + " unread, read up to " + MessagesController.getInstance(0).dialogs_read_inbox_max.get(GROUP));
        back();
        sleep(600);
    }

    // ---- polls and checklists ------------------------------------------------------------------------------------------------

    /** What the poll asks or what the checklist is called; null for any other message. */
    private static String titleOf(MessageObject o) {
        TLRPC.MessageMedia m = o == null || o.messageOwner == null ? null : MessageObject.getMedia(o);
        return m instanceof TLRPC.TL_messageMediaPoll ? ((TLRPC.TL_messageMediaPoll) m).poll.question.text : m instanceof TLRPC.TL_messageMediaToDo ? ((TLRPC.TL_messageMediaToDo) m).todo.title.text : null;
    }

    /** The newest poll or checklist of the open chat with this title. */
    private static MessageObject board(String title) {
        ChatActivity c = chat();
        for (MessageObject o : c == null ? new ArrayList<MessageObject>() : new ArrayList<>(c.messages)) {
            if (title.equals(titleOf(o))) {
                return o;
            }
        }
        return null;
    }

    /** What it shows: the votes for each option (* mine, ! right) and how many people, or the items and who has done them. */
    private static String state(String title) {
        MessageObject o = board(title);
        if (o == null) {
            return "no such message";
        }
        StringBuilder sb = new StringBuilder();
        if (MessageObject.getMedia(o) instanceof TLRPC.TL_messageMediaPoll) {
            TLRPC.TL_messageMediaPoll p = (TLRPC.TL_messageMediaPoll) MessageObject.getMedia(o);
            for (TLRPC.PollAnswer a : p.poll.answers) {
                sb.append(a.text.text).append(' ');
                for (TLRPC.PollAnswerVoters v : p.results.results) {
                    if (java.util.Arrays.equals(v.option, a.option)) {
                        sb.append(v.voters).append(v.chosen ? "*" : "").append(v.correct ? "!" : "");
                    }
                }
                sb.append(", ");
            }
            return sb.append("people ").append(p.results.total_voters).append(p.poll.closed ? ", closed" : "").toString();
        }
        TLRPC.TL_messageMediaToDo t = (TLRPC.TL_messageMediaToDo) MessageObject.getMedia(o);
        for (TLRPC.TodoItem item : t.todo.list) {
            sb.append(sb.length() == 0 ? "" : ", ").append(item.title.text);
            for (TLRPC.TodoCompletion d : t.completions) {
                if (d.id == item.id) {
                    sb.append(" by ").append(d.completed_by.user_id);
                }
            }
        }
        return sb.toString();
    }

    private static boolean stateIs(String name, String title, String want) {
        return await(name, 30000, () -> want.equals(state(title)), () -> state(title) + dump(chat().getDialogId()));
    }

    private static org.telegram.ui.Cells.ChatMessageCell cellOf(String title) {
        org.telegram.ui.Cells.ChatMessageCell[] out = new org.telegram.ui.Cells.ChatMessageCell[1];
        ui(() -> {
            MessageObject o = board(title);
            ArrayList<org.telegram.ui.Cells.ChatMessageCell> all = new ArrayList<>();
            collect(chat().getChatListView(), org.telegram.ui.Cells.ChatMessageCell.class, all);
            for (org.telegram.ui.Cells.ChatMessageCell c : all) {
                if (o != null && c.getMessageObject() != null && c.getMessageObject().getId() == o.getId()) {
                    out[0] = c;
                }
            }
        });
        return out[0];
    }

    /** A finger on this place of a view, for so long. */
    private static void fingerAt(View in, float x, float y, long ms) {
        final float[] xy = new float[2];
        final View[] root = new View[1];
        final long at = android.os.SystemClock.uptimeMillis();
        ui(() -> {
            int[] p = new int[2];
            in.getLocationInWindow(p);
            xy[0] = p[0] + x;
            xy[1] = p[1] + y;
            root[0] = in.getRootView();
            root[0].dispatchTouchEvent(android.view.MotionEvent.obtain(at, at, android.view.MotionEvent.ACTION_DOWN, xy[0], xy[1], 0));
        });
        sleep(ms);
        ui(() -> root[0].dispatchTouchEvent(android.view.MotionEvent.obtain(at, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, xy[0], xy[1], 0)));
    }

    /** A finger on an option of a poll or an item of a checklist; -1 = on its title. */
    private static void touch(String title, int row, long ms) {
        org.telegram.ui.Cells.ChatMessageCell cell = cellOf(title);
        if (cell == null) {
            check("on the screen: " + title, false, dump(chat().getDialogId()));
            return;
        }
        float x = (cell.getPollButtonsLeft() + cell.getPollButtonsRight()) / 2f;
        fingerAt(cell, x, row < 0 ? cell.getPollButtonTop(0) - AndroidUtilities.dp(12) : (cell.getPollButtonTop(row) + cell.getPollButtonBottom(row)) / 2f, ms);
    }

    /** The long press that opens the menu of a message, then this row of it. */
    private static void menuOf(String title, String row, String picture) {
        touch(title, -1, 60);
        await("the menu of «" + title + "» has «" + row + "»", 10000, () -> written(row) != null, SpiderE2E::windowTexts);
        if (picture != null) {
            shot(picture);
        }
        finger(row, written(row), 60);
        sleep(1200);
    }

    /** Opens this page of the attachments the way a person does. */
    private static void attach(String page) {
        finger("the paper clip", labelled(LocaleController.getString(R.string.AccDescrAttachButton)), 60);
        await("the attachments open", 10000, () -> chat().chatAttachAlert != null && chat().chatAttachAlert.isShowing(), SpiderE2E::windowTexts);
        sleep(1500);
        for (int i = 0; i < 6; i++) {
            View v = written(page);
            android.graphics.Rect r = new android.graphics.Rect();
            boolean[] whole = new boolean[1];
            ui(() -> whole[0] = v != null && v.getGlobalVisibleRect(r) && r.width() >= v.getWidth());
            if (whole[0]) {
                break;
            }
            ui(() -> { // the row of pages is wider than the screen
                ArrayList<org.telegram.ui.Components.glass.GlassTabView> tabs = new ArrayList<>();
                collect(chat().chatAttachAlert.getWindow().getDecorView(), org.telegram.ui.Components.glass.GlassTabView.class, tabs);
                for (org.telegram.ui.Components.glass.GlassTabView t : tabs) {
                    if (t.getParent() != null && t.getParent().getParent() instanceof RecyclerListView) {
                        ((RecyclerListView) t.getParent().getParent()).scrollBy(AndroidUtilities.dp(160), 0);
                        break;
                    }
                }
            });
            sleep(500);
        }
        finger(page, written(page), 60);
        sleep(2000);
    }

    /** The fields of a new poll or checklist, from the top. */
    private static ArrayList<org.telegram.ui.Cells.PollEditTextCell> fields() {
        ArrayList<org.telegram.ui.Cells.PollEditTextCell> out = new ArrayList<>();
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                collect(root, org.telegram.ui.Cells.PollEditTextCell.class, out);
            }
            out.removeIf(c -> !c.isShown());
            Collections.sort(out, (a, b) -> {
                int[] p = new int[2], q = new int[2];
                a.getLocationInWindow(p);
                b.getLocationInWindow(q);
                return Integer.compare(p[1], q[1]);
            });
        });
        return out;
    }

    private static void write(int field, String text) {
        ArrayList<org.telegram.ui.Cells.PollEditTextCell> all = fields();
        if (field >= all.size()) {
            check("a field for «" + text + "»", false, all.size() + " fields, " + windowTexts());
            return;
        }
        ui(() -> all.get(field).getTextView().setText(text));
        sleep(400);
    }

    private static void letter(Peer peer, long dialogId, SpiderBoard.Letter l) throws Exception {
        peer.post(dialogId, SpiderRelayCodec.TYPE_BOARD, SpiderRelayCodec.FLAG_RELAY_ONLY, null, l.pack());
        SpiderRelay.wake();
    }

    private static SpiderBoard.Letter vote(long board, byte[]... options) {
        SpiderBoard.Letter l = new SpiderBoard.Letter(SpiderBoard.Letter.VOTE, board);
        Collections.addAll(l.options, options);
        return l;
    }

    /** The next letter of this kind that my phone has sent. */
    private static SpiderBoard.Letter letterFrom(Peer peer, long dialogId, int op, String name) {
        SpiderBoard.Letter[] got = {new SpiderBoard.Letter(0, 0)};
        await(name, 30000, () -> {
            SpiderRelayCodec.Item item = peer.next(dialogId, SpiderRelayCodec.TYPE_BOARD);
            SpiderBoard.Letter l = item == null ? null : SpiderBoard.Letter.parse(item.envelope);
            if (l != null && l.op == op) {
                got[0] = l;
            }
            return got[0].op == op;
        }, null);
        return got[0];
    }

    private static TLRPC.TL_textWithEntities words(String s) {
        TLRPC.TL_textWithEntities t = new TLRPC.TL_textWithEntities();
        t.text = s;
        return t;
    }

    /** The other person makes a poll; returns its number. */
    private static long pollOf(Peer peer, long dialogId, TLRPC.TL_poll poll, Integer right, String why, String... options) throws Exception {
        for (int i = 0; i < options.length; i++) {
            TLRPC.TL_pollAnswer a = new TLRPC.TL_pollAnswer();
            a.text = words(options[i]);
            a.option = new byte[]{(byte) (48 + i)};
            poll.answers.add(a);
        }
        TLRPC.TL_inputMediaPoll m = new TLRPC.TL_inputMediaPoll();
        m.poll = poll;
        if (right != null) {
            m.correct_answers.add(right);
            m.solution = why;
        }
        SpiderExtras x = new SpiderExtras();
        SpiderBoards.pack(x, m, "", null, 0);
        peer.say(dialogId, SpiderBoards.readable(x, true), null, x, SpiderRelayCodec.FLAG_RELAY_ONLY);
        SpiderRelay.wake();
        return SpiderBoard.idOf(Spidergram.wireChatId(ME, dialogId), peer.uid, SpiderBoard.POLL, x.poll.pack());
    }

    private static void boards(Peer peer) throws Exception {
        log("== polls and checklists");
        final String q = "Куда идём в субботу?", asks = "Столица Австралии?", more = "Что взять к чаю?", list = "Сборы в поход";
        peer.topic = 0;
        peer.skip(PEER);
        peer.skip(GROUP);
        spotted.clear();
        canary = "суббот";
        open(PEER);
        attach(LocaleController.getString(R.string.Poll));
        await("a poll can be made in a chat with one person", 10000, () -> fields().size() >= 3, () -> fields().size() + " fields, " + windowTexts());
        shot("80-poll-new");
        boolean pictures = false;
        for (org.telegram.ui.Cells.PollEditTextCell c : fields()) {
            pictures |= c.attachView != null;
        }
        check("no pictures can be put into it", !pictures, null);
        write(0, q);
        write(2, "В горы");
        finger("one more option", written(LocaleController.getString(R.string.AddAnOption)), 60);
        sleep(900);
        write(3, "В кино");
        finger("one more option", written(LocaleController.getString(R.string.AddAnOption)), 60);
        sleep(900);
        write(4, "Останусь дома");
        shot("81-poll-written");
        ui(() -> {
            ArrayList<RecyclerListView> lists = new ArrayList<>();
            collect(chat().chatAttachAlert.getCurrentAttachLayout(), RecyclerListView.class, lists);
            lists.get(0).scrollToPosition(lists.get(0).getAdapter().getItemCount() - 1);
        });
        sleep(700);
        check("it says that the phones know who voted for what", windowTexts().contains(SpiderBoards.NAMES_NOTE), windowTexts());
        finger("one answer only", written(LocaleController.getString(R.string.PollV2AllowMultipleAnswers)), 60);
        sleep(900);
        shot("82-poll-settings");
        finger("«Create»", labelled(LocaleController.getString(R.string.Create)), 60);
        await("the poll is sent", 20000, () -> board(q) != null && board(q).isSent(), () -> dump(PEER) + windowTexts());
        stateIs("nobody has voted", q, "В горы 0, В кино 0, Останусь дома 0, people 0");
        SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "the poll is in the mailbox");
        Spidergram.Body b = item == null ? null : peer.open(PEER, item);
        SpiderBoard.Poll p = b == null || b.extras == null ? null : b.extras.poll;
        check("the other phone can read it", p != null && q.equals(p.question.text) && p.options.size() == 3 && "В кино".equals(p.options.get(1).text.text), b == null ? null : b.text);
        check("a build that knows no polls shows the words", b != null && b.text.contains(q) && b.text.contains("Останусь дома") && b.text.contains(SpiderStrings.POLL_NEEDS_UPDATE), b == null ? null : b.text);
        sleep(1500);
        check("no request to Telegram carries a word of it", spotted.isEmpty(), spotted);
        if (p == null) {
            back();
            return;
        }
        org.telegram.ui.Cells.ChatMessageCell cell;
        final long id = SpiderBoard.idOf(Spidergram.wireChatId(ME, PEER), ME, SpiderBoard.POLL, p.pack());
        check("both phones have the same number for it", ((TLRPC.TL_messageMediaPoll) MessageObject.getMedia(board(q))).poll.id == id, id);
        letter(peer, PEER, vote(id, p.options.get(1).option));
        stateIs("the vote of the other person arrives", q, "В горы 0, В кино 1, Останусь дома 0, people 1");
        shot("83-poll-one-vote");
        touch(q, 0, 60);
        stateIs("a tap votes", q, "В горы 1*, В кино 1, Останусь дома 0, people 2");
        SpiderBoard.Letter l = letterFrom(peer, PEER, SpiderBoard.Letter.VOTE, "my vote reaches the other phone");
        check("with what I chose", l.op == SpiderBoard.Letter.VOTE && l.board == id && l.options.size() == 1 && java.util.Arrays.equals(l.options.get(0), p.options.get(0).option), l.op);
        letter(peer, PEER, vote(id, p.options.get(2).option));
        stateIs("the other person thinks again", q, "В горы 1*, В кино 0, Останусь дома 1, people 2");
        sleep(1200);
        shot("84-poll-votes");
        ui(() -> org.telegram.ui.Components.PollVotesAlert.showForPoll(chat(), board(q)));
        await("the list of who voted for what", 10000, () -> {
            ArrayList<String> t = windowTexts();
            return t.contains("Тимофей Второй") && t.contains("Дима Тестов");
        }, SpiderE2E::windowTexts);
        shot("85-poll-people");
        ui(() -> LaunchActivity.getLastFragment().getVisibleDialog().dismiss());
        sleep(1200);
        menuOf(q, LocaleController.getString(R.string.StopPoll), "86-poll-menu");
        press(LocaleController.getString(R.string.Stop));
        stateIs("the poll can be stopped", q, "В горы 1*, В кино 0, Останусь дома 1, people 2, closed");
        l = letterFrom(peer, PEER, SpiderBoard.Letter.CLOSE, "the end of the poll reaches the other phone");
        check("as the end", l.op == SpiderBoard.Letter.CLOSE && l.board == id, l.op);
        sleep(2100); // a vote of the same second still counts, on every phone
        letter(peer, PEER, vote(id, p.options.get(0).option));
        peer.say(PEER, "После конца опроса");
        SpiderRelay.wake();
        await("a message after a vote that came too late", 30000, () -> shown("После конца опроса") != null, () -> dump(PEER));
        stateIs("which does not count", q, "В горы 1*, В кино 0, Останусь дома 1, people 2, closed");
        check("nothing of all this has gone to Telegram readable", spotted.isEmpty(), spotted);
        String polls = tab(PEER, MediaDataController.MEDIA_POLL);
        check("the tab with polls has it", polls.equals("1 end «" + q + "»"), polls);
        TLRPC.messages_Messages found = ask(searchIn(PEER, "останусь", 0));
        check("a search finds it by an option", found != null && found.messages.size() == 1 && found.messages.get(0).id == board(q).getId(), texts(found));

        // into the group: a finished poll keeps its numbers
        ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(board(q))), GROUP, false, false, true, 0, 0));
        item = peer.await(GROUP, SpiderRelayCodec.TYPE_MESSAGE, "the poll sent on is in the group's mailbox");
        b = item == null ? null : peer.open(GROUP, item);
        p = b == null || b.extras == null ? null : b.extras.poll;
        check("finished, with its numbers", p != null && p.has(SpiderBoard.Poll.CLOSED) && p.total == 2 && java.util.Arrays.equals(p.counts, new int[]{1, 0, 1}), p == null ? null : p.total + " " + java.util.Arrays.toString(p.counts));

        // a contact and a poll that come the way Telegram sends most messages of a chat with one person
        SpiderMedia.Descriptor d = new SpiderMedia.Descriptor();
        d.kind = SpiderMedia.KIND_CONTACT;
        d.phone = "+79990001122";
        d.firstName = "Пётр";
        d.lastName = "Контактов";
        SpiderKeys.Key k = SpiderKeys.keys(ME, PEER).get(0);
        shortUpdate(760, SpiderCodec.seal(k.aeadKey, k.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, PEER), PEER, d.pack(), true, true));
        await("a contact in a short update is a contact", 15000, () -> {
            for (TLRPC.Message m : all(PEER)) {
                if (m.id == 760) {
                    return m.media instanceof TLRPC.TL_messageMediaContact && "Пётр".equals(m.media.first_name) && "+79990001122".equals(m.media.phone_number);
                }
            }
            return false;
        }, () -> dump(PEER));
        TLRPC.TL_poll quick = new TLRPC.TL_poll();
        quick.multiple_choice = true;
        quick.question = words("Короткий опрос?");
        for (int i = 0; i < 2; i++) {
            TLRPC.TL_pollAnswer a = new TLRPC.TL_pollAnswer();
            a.text = words(i == 0 ? "Да" : "Нет");
            a.option = new byte[]{(byte) (48 + i)};
            quick.answers.add(a);
        }
        TLRPC.TL_inputMediaPoll in = new TLRPC.TL_inputMediaPoll();
        in.poll = quick;
        SpiderExtras x = new SpiderExtras();
        SpiderBoards.pack(x, in, "", null, 0);
        shortUpdate(761, peer.seal(PEER, SpiderBoards.readable(x, true), null, x));
        stateIs("and a poll is a poll", "Короткий опрос?", "Да 0, Нет 0, people 0");
        sleep(1200);
        touch("Короткий опрос?", 0, 60);
        sleep(700);
        touch("Короткий опрос?", 1, 60);
        sleep(700);
        shot("87-short-updates");
        cell = cellOf("Короткий опрос?");
        if (cell != null) { // «Vote» is painted under the options
            fingerAt(cell, (cell.getPollButtonsLeft() + cell.getPollButtonsRight()) / 2f, cell.getPollButtonBottom(1) + AndroidUtilities.dp(22), 60);
        }
        stateIs("where several answers can be given at once", "Короткий опрос?", "Да 1*, Нет 1*, people 1");
        l = letterFrom(peer, PEER, SpiderBoard.Letter.VOTE, "both reach the other phone");
        check("in one letter", l.options.size() == 2, l.options.size());
        back();

        // a quiz, a poll with room for more options, a checklist
        open(GROUP);
        TLRPC.TL_poll quiz = new TLRPC.TL_poll();
        quiz.quiz = true;
        quiz.public_voters = true;
        quiz.question = words(asks);
        pollOf(peer, GROUP, quiz, 1, "Не Сидней, хотя он больше", "Сидней", "Канберра", "Мельбурн");
        stateIs("a quiz arrives, the right answer is a secret", asks, "Сидней 0, Канберра 0, Мельбурн 0, people 0");
        sleep(1000);
        touch(asks, 0, 60);
        stateIs("until one has answered", asks, "Сидней 1*, Канберра 0!, Мельбурн 0, people 1");
        letterFrom(peer, GROUP, SpiderBoard.Letter.VOTE, "my answer reaches the others");
        sleep(1500);
        shot("88-quiz");
        TLRPC.TL_poll open = new TLRPC.TL_poll();
        open.public_voters = true;
        open.open_answers = true;
        open.question = words(more);
        final long moreId = pollOf(peer, GROUP, open, null, null, "Печенье", "Лимон");
        stateIs("a poll with room for more options arrives", more, "Печенье 0, Лимон 0, people 0");
        sleep(1000);
        cell = cellOf(more);
        android.graphics.Rect add = new android.graphics.Rect();
        check("it has a place for one more", cell != null && cell.getPollAddButtonBounds(add), cell);
        if (cell != null) {
            fingerAt(cell, add.exactCenterX(), add.exactCenterY(), 60);
        }
        ArrayList<org.telegram.ui.Components.poll.PollAddOptionFieldLayout> field = new ArrayList<>();
        await("and a field for it", 10000, () -> {
            field.clear();
            ui(() -> collect(chat().getFragmentView(), org.telegram.ui.Components.poll.PollAddOptionFieldLayout.class, field));
            return !field.isEmpty();
        }, SpiderE2E::windowTexts);
        if (!field.isEmpty()) {
            ArrayList<org.telegram.ui.Components.poll.PollAttachButton> clips = new ArrayList<>();
            ui(() -> {
                collect(field.get(0), org.telegram.ui.Components.poll.PollAttachButton.class, clips);
                clips.removeIf(v -> !v.isShown());
                field.get(0).textView.setText("Мёд");
            });
            check("without pictures too", clips.isEmpty(), clips.size());
            shot("89-poll-more");
            ui(() -> field.get(0).textView.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE));
        }
        await("my option is there", 20000, () -> state(more).startsWith("Печенье 0, Лимон 0, Мёд "), () -> state(more));
        l = letterFrom(peer, GROUP, SpiderBoard.Letter.ADD_OPTION, "my option reaches the others");
        check("with its words", l.op == SpiderBoard.Letter.ADD_OPTION && l.board == moreId && "Мёд".equals(l.text.text), l.op);
        sleep(1200);
        prefs().edit().putLong("poll", moreId).commit();

        attach(LocaleController.getString(R.string.Todo));
        await("a checklist needs no Premium", 10000, () -> fields().size() >= 2, () -> fields().size() + " fields, " + windowTexts());
        write(0, list);
        write(1, "Палатка");
        finger("one more item", written(LocaleController.getString(R.string.TodoNewTask)), 60);
        sleep(900);
        write(2, "Спальник");
        shot("90-list-new");
        finger("«Create»", labelled(LocaleController.getString(R.string.Create)), 60);
        await("the checklist is sent", 20000, () -> board(list) != null && board(list).isSent(), () -> dump(GROUP) + windowTexts());
        item = peer.await(GROUP, SpiderRelayCodec.TYPE_MESSAGE, "the checklist is in the mailbox");
        b = item == null ? null : peer.open(GROUP, item);
        SpiderBoard.Tasks t = b == null || b.extras == null ? null : b.extras.todo;
        check("the others can read it", t != null && list.equals(t.title.text) && t.items.size() == 2 && t.has(SpiderBoard.Tasks.APPEND) && t.has(SpiderBoard.Tasks.COMPLETE), b == null ? null : b.text);
        if (t != null) {
            final long listId = SpiderBoard.idOf(Spidergram.wireChatId(ME, GROUP), ME, SpiderBoard.LIST, t.pack());
            l = new SpiderBoard.Letter(SpiderBoard.Letter.MARKS, listId);
            l.done.add(t.items.get(0).id);
            letter(peer, GROUP, l);
            stateIs("somebody has done the first", list, "Палатка by " + PEER + ", Спальник");
            sleep(1000);
            touch(list, 1, 60);
            stateIs("a tap marks the second", list, "Палатка by " + PEER + ", Спальник by " + ME);
            l = letterFrom(peer, GROUP, SpiderBoard.Letter.MARKS, "my mark reaches the others");
            check("on that item", l.op == SpiderBoard.Letter.MARKS && l.board == listId && l.done.equals(Collections.singletonList(t.items.get(1).id)), l.op + " " + l.done);
            l = new SpiderBoard.Letter(SpiderBoard.Letter.APPEND, listId);
            l.items.add(SpiderBoard.item(5001, words("Котелок")));
            letter(peer, GROUP, l);
            stateIs("somebody adds an item", list, "Палатка by " + PEER + ", Спальник by " + ME + ", Котелок");
            sleep(1200);
            menuOf(list, LocaleController.getString(R.string.EditToDo), "91-list-menu");
            await("the author can edit it", 10000, () -> LaunchActivity.getLastFragment() instanceof org.telegram.ui.PollCreateActivity && fields().size() >= 4, () -> LaunchActivity.getLastFragment() + " " + fields().size() + " " + windowTexts());
            write(2, "Спальник тёплый");
            shot("92-list-edit");
            finger("«Save»", written(LocaleController.getString(R.string.TodoEditTasksButton)), 60);
            await("the change is there", 20000, () -> chat() != null && ("Палатка by " + PEER + ", Спальник тёплый by " + ME + ", Котелок").equals(state(list)), () -> state(list) + windowTexts());
            l = letterFrom(peer, GROUP, SpiderBoard.Letter.EDITION, "and reaches the others");
            check("as the new list", l.op == SpiderBoard.Letter.EDITION && l.board == listId && l.tasks.items.size() == 3 && l.removed.isEmpty(), l.op);
            sleep(1200);
            shot("93-list");
        }
        String files = tab(PEER, MediaDataController.MEDIA_FILE);
        check("the tab with files has not changed", !whole() || files.equals("2 end «Таблица от второго» «Таблица из приложения»"), files);
        canary = null;
        back();
    }

    /** A message of the other person the way Telegram sends most of them in a chat with one person. */
    private static void shortUpdate(int id, String wire) {
        shortUpdate(PEER, id, wire);
    }

    static void shortUpdate(long from, int id, String wire) {
        TLRPC.TL_updateShortMessage u = new TLRPC.TL_updateShortMessage();
        u.id = id;
        u.user_id = from;
        u.message = wire;
        u.pts = MessagesStorage.getInstance(0).getLastPtsValue() + 1;
        u.pts_count = 1;
        u.date = now();
        SerializedData out = new SerializedData();
        u.serializeToStream(out);
        SerializedData in = new SerializedData(out.toByteArray());
        int before = Spidergram.pushAccount(0);
        TLRPC.Updates got;
        try {
            got = TLRPC.Updates.TLdeserialize(in, in.readInt32(false), false);
        } finally {
            Spidergram.popAccount(before);
        }
        org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(0).processUpdates(got, false));
        sleep(500);
    }

    private static void boardsAfterRestart(Peer peer) throws Exception {
        open(GROUP);
        stateIs("a checklist survives a restart", "Сборы в поход", "Палатка by " + PEER + ", Спальник тёплый by " + ME + ", Котелок");
        final String before = state("Что взять к чаю?");
        check("and the poll", before.startsWith("Печенье 0, Лимон 0, Мёд "), before);
        letter(peer, GROUP, vote(prefs().getLong("poll", 0), new byte[]{49}));
        await("which still counts votes", 30000, () -> state("Что взять к чаю?").startsWith("Печенье 0, Лимон 1, Мёд "), () -> state("Что взять к чаю?"));
        check("the finished one is still finished", state("Куда идём в субботу?").endsWith("people 2, closed"), state("Куда идём в субботу?"));
        shot("94-boards-restarted");
        back();
    }

    // ---- saved GIFs -----------------------------------------------------------------------------------------------------------

    /** While not null: what Telegram has saved for this account, the newest first. */
    private static volatile ArrayList<TLRPC.Document> serverGifs;
    /** What Telegram was asked to save or to forget. */
    private static final CopyOnWriteArrayList<Long> gifsTold = new CopyOnWriteArrayList<>();
    private static final long GIF = 5_000_000L;

    private static TLRPC.Document gif(int n) {
        TLRPC.TL_document d = new TLRPC.TL_document();
        d.id = GIF + n;
        d.access_hash = 77 + n;
        d.file_reference = new byte[]{1, 2, 3};
        d.date = now() - 100000 + n;
        d.mime_type = "video/mp4";
        d.size = 40000 + n;
        d.dc_id = 2;
        TLRPC.TL_documentAttributeVideo v = new TLRPC.TL_documentAttributeVideo();
        v.w = 320;
        v.h = 240;
        v.duration = 2;
        d.attributes.add(v);
        d.attributes.add(new TLRPC.TL_documentAttributeAnimated());
        TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
        name.file_name = "gif" + n + ".mp4";
        d.attributes.add(name);
        return d;
    }

    private static byte[] gifBytes(int n) {
        byte[] b = new byte[40000 + n];
        new java.util.Random(n).nextBytes(b);
        return b;
    }

    /** Asks Telegram for the saved GIFs again; the numbers of the whole list then: first, last and how many. */
    private static String syncGifs() {
        ui(() -> MediaDataController.getInstance(0).loadRecents(MediaDataController.TYPE_IMAGE, true, false, true));
        sleep(2500);
        return gifList();
    }

    private static String gifList() {
        ArrayList<TLRPC.Document> all = new ArrayList<>();
        ui(() -> all.addAll(MediaDataController.getInstance(0).getRecentGifs()));
        StringBuilder sb = new StringBuilder().append(all.size()).append(":");
        for (int i = 0; i < all.size(); i++) {
            if (i < 2 || i >= all.size() - 4) {
                sb.append(' ').append(all.get(i).id - GIF);
            }
        }
        return sb.toString();
    }

    private static void gifs(Peer peer) throws Exception {
        log("== saved GIFs");
        peer.topic = 0;
        peer.skip(PEER);
        ArrayList<TLRPC.Document> list = new ArrayList<>();
        for (int i = 200; i > 0; i--) {
            list.add(gif(i));
        }
        serverGifs = new ArrayList<>(list);
        String s = syncGifs();
        check("Telegram's 200 GIFs are here", s.equals("200: 200 199 4 3 2 1"), s);
        for (int i = 1; i <= 3; i++) {
            write(org.telegram.messenger.FileLoader.getInstance(0).getPathToAttach(gif(i), null, false, false), gifBytes(i));
        }
        for (int i = 201; i <= 203; i++) { // three new ones push the three oldest out
            list.add(0, gif(i));
            list.remove(list.size() - 1);
        }
        serverGifs = new ArrayList<>(list);
        s = syncGifs();
        check("what Telegram has pushed out stays, at the end", s.equals("203: 203 202 4 3 2 1") || s.equals("203: 203 202 4 1 2 3"), s);
        check("and is known as kept", SpiderGifs.isKept(0, GIF + 1) && SpiderGifs.isKept(0, GIF + 3) && !SpiderGifs.isKept(0, GIF + 4), null);
        File dir = new File(new File(ApplicationLoader.getFilesDirFixed(), "spider_gifs"), Long.toString(ME));
        check("with its file", java.util.Arrays.equals(read(new File(dir, GIF + 1 + ".mp4")), gifBytes(1)), java.util.Arrays.toString(dir.list()));
        list.remove(100); // deleted on another device
        serverGifs = new ArrayList<>(list);
        s = syncGifs();
        check("one that was deleted on another device goes", s.startsWith("202: 203 202 4 "), s);

        // sent from the kept ones; the cache has been cleaned by then
        org.telegram.messenger.FileLoader.getInstance(0).getPathToAttach(gif(2), null, false, false).delete();
        TLRPC.Document[] two = new TLRPC.Document[1];
        ui(() -> {
            for (TLRPC.Document d : MediaDataController.getInstance(0).getRecentGifs()) {
                if (d.id == GIF + 2) {
                    two[0] = d;
                }
            }
        });
        check("the kept one is in the list", two[0] != null, null);
        open(PEER);
        ui(() -> chat().getChatActivityEnterView().getEmojiButton().performClick());
        sleep(1500);
        finger("the tab with GIFs", written(LocaleController.getString(R.string.AccDescrGIFs)), 60);
        sleep(1500);
        shot("95-gif-panel");
        ui(() -> chat().getChatActivityEnterView().hidePopup(false));
        ui(() -> SendMessagesHelper.getInstance(0).sendSticker(two[0], null, PEER, null, null, null, null, null, true, 0, 0, false, "gif", null, 0, 0, null));
        SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "a kept GIF sent into an encrypted chat is in the mailbox");
        SpiderMedia.Descriptor d = item == null ? null : Spidergram.openRelayMedia(ME, PEER, ME, SpiderCodec.wrapBytes(item.envelope), now());
        check("as a GIF", d != null && d.kind == SpiderMedia.KIND_DOCUMENT && d.attributes.stream().anyMatch(a -> a instanceof TLRPC.TL_documentAttributeAnimated), d == null ? null : d.kind + " " + d.mime);
        if (d != null) {
            File ext = ApplicationLoader.applicationContext.getExternalFilesDir(null);
            File cipher = new File(ext, "cipher3"), plain = new File(ext, "plain3");
            SpiderRelay.downloadObject(SpiderControl.toHex(item.objectId), item.objectSize, cipher, null);
            SpiderMedia.decrypt(cipher, plain, new SpiderMedia.FileKey(d.fileKey, d.plainSize, d.cipherSize, d.realSize));
            check("with the right file", java.util.Arrays.equals(read(plain), gifBytes(2)), plain.length());
        }
        back();
        ui(() -> SendMessagesHelper.getInstance(0).sendSticker(two[0], null, PLAIN, null, null, null, null, null, true, 0, 0, false, "gif", null, 0, 0, null));
        TLRPC.Message[] plain = new TLRPC.Message[1];
        await("into an ordinary chat it goes as a new file", 15000, () -> {
            for (TLRPC.Message m : all(PLAIN)) {
                if (m.out && m.media != null && m.media.document != null && m.attachPath != null && m.attachPath.contains(String.valueOf(GIF + 2))) {
                    plain[0] = m;
                }
            }
            return plain[0] != null && plain[0].media.document.id == 0;
        }, () -> dump(PLAIN));
        if (plain[0] != null) {
            ui(() -> SendMessagesHelper.getInstance(0).cancelSendingMessage(new MessageObject(0, plain[0], false, false)));
        }

        // deleted by hand
        gifsTold.clear();
        ui(() -> MediaDataController.getInstance(0).removeRecentGif(gif(3)));
        sleep(1500);
        s = gifList();
        check("a kept one can be deleted", s.startsWith("201: 203 202 5 4 ") && !SpiderGifs.isKept(0, GIF + 3) && !new File(dir, GIF + 3 + ".mp4").exists(), s);
        check("without a word to Telegram", gifsTold.isEmpty(), gifsTold);
        ui(() -> MediaDataController.getInstance(0).removeRecentGif(gif(4)));
        sleep(500);
        check("an ordinary one as always", gifsTold.equals(Collections.singletonList(GIF + 4)), gifsTold);
    }

    private static void gifsAfterRestart() {
        ui(() -> MediaDataController.getInstance(0).loadRecents(MediaDataController.TYPE_IMAGE, true, true, false));
        await("the kept GIFs survive a restart", 15000, () -> SpiderGifs.isKept(0, GIF + 1) && SpiderGifs.isKept(0, GIF + 2) && gifList().startsWith("200: 203 202 6 5 "), SpiderE2E::gifList);
    }

    // ---- Premium stickers in encrypted chats -------------------------------------------------------------

    private static final long STICKER = 6_000_000;
    /** "6000001 f" -> what Telegram has under this name; null while it is as unreachable as everything else. */
    private static volatile java.util.concurrent.ConcurrentHashMap<String, byte[]> serverFiles;
    private static final CopyOnWriteArrayList<String> filesAsked = new CopyOnWriteArrayList<>();

    /** A ball that goes up and down (an animation the app can really play); more of them for a big animation. */
    private static byte[] lottie(String name, String color, int size, int balls, int frames) {
        StringBuilder b = new StringBuilder("{\"tgs\":1,\"v\":\"5.5.2\",\"fr\":60,\"ip\":0,\"op\":" + frames + ",\"w\":512,\"h\":512,\"nm\":\"" + name + "\",\"ddd\":0,\"assets\":[],\"layers\":[");
        for (int i = 0; i < balls; i++) {
            int x = 512 * (i + 1) / (balls + 1);
            int y1 = i % 2 == 0 ? 430 : 90, y2 = 512 - y1;
            b.append(i == 0 ? "" : ",").append("{\"ddd\":0,\"ind\":").append(i + 1).append(",\"ty\":4,\"nm\":\"b\",\"sr\":1,\"ks\":{\"o\":{\"a\":0,\"k\":100},\"r\":{\"a\":0,\"k\":0},\"p\":{\"a\":1,\"k\":[")
                    .append("{\"i\":{\"x\":0.6,\"y\":1},\"o\":{\"x\":0.4,\"y\":0},\"t\":0,\"s\":[").append(x).append(',').append(y1).append(",0],\"to\":[0,0,0],\"ti\":[0,0,0]},")
                    .append("{\"i\":{\"x\":0.6,\"y\":1},\"o\":{\"x\":0.4,\"y\":0},\"t\":").append(frames / 2).append(",\"s\":[").append(x).append(',').append(y2).append(",0],\"to\":[0,0,0],\"ti\":[0,0,0]},")
                    .append("{\"t\":").append(frames - 1).append(",\"s\":[").append(x).append(',').append(y1).append(",0]}]},\"a\":{\"a\":0,\"k\":[0,0,0]},\"s\":{\"a\":0,\"k\":[100,100,100]}},\"ao\":0,\"shapes\":[{\"ty\":\"gr\",\"it\":[")
                    .append("{\"d\":1,\"ty\":\"el\",\"s\":{\"a\":0,\"k\":[").append(size).append(',').append(size).append("]},\"p\":{\"a\":0,\"k\":[0,0]},\"nm\":\"e\",\"hd\":false},")
                    .append("{\"ty\":\"fl\",\"c\":{\"a\":0,\"k\":[").append(color).append(",1]},\"o\":{\"a\":0,\"k\":100},\"r\":1,\"bm\":0,\"nm\":\"f\",\"hd\":false},")
                    .append("{\"ty\":\"tr\",\"p\":{\"a\":0,\"k\":[0,0]},\"a\":{\"a\":0,\"k\":[0,0]},\"s\":{\"a\":0,\"k\":[100,100]},\"r\":{\"a\":0,\"k\":0},\"o\":{\"a\":0,\"k\":100},\"sk\":{\"a\":0,\"k\":0},\"sa\":{\"a\":0,\"k\":0},\"nm\":\"t\"}],\"nm\":\"g\",\"np\":2,\"cix\":2,\"bm\":0,\"ix\":1,\"hd\":false}],\"ip\":0,\"op\":").append(frames).append(",\"st\":0,\"bm\":0}");
        }
        return b.append("]}").toString().getBytes();
    }

    private static byte[] gzip(byte[] b) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream z = new java.util.zip.GZIPOutputStream(out)) {
            z.write(b);
        }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] b) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPInputStream z = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(b))) {
            byte[] buf = new byte[8192];
            for (int n; (n = z.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    /** The outline of a sticker the way Telegram packs it (without the first M and the last z). */
    private static byte[] outline(String path) {
        String abc = "AACAAAAHAAALMAAAQASTAVAAAZaacaaaahaaalmaaaqastava.az0123456789-,";
        byte[] b = new byte[path.length()];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) (192 + abc.indexOf(path.charAt(i)));
        }
        return b;
    }

    private static final String TRIANGLE = "256,20L490,490L20,490";

    /** A Premium sticker of a pack. */
    private static TLRPC.TL_document sticker(int n) {
        TLRPC.TL_document d = new TLRPC.TL_document();
        d.id = STICKER + n;
        d.access_hash = 88 + n;
        d.file_reference = new byte[]{1, 2, 3};
        d.date = now() - 100000;
        d.mime_type = "application/x-tgsticker";
        d.size = 9000;
        d.dc_id = 2;
        TLRPC.TL_documentAttributeImageSize size = new TLRPC.TL_documentAttributeImageSize();
        size.w = size.h = 512;
        d.attributes.add(size);
        TLRPC.TL_documentAttributeSticker a = new TLRPC.TL_documentAttributeSticker();
        a.alt = "\uD83D\uDD77";
        TLRPC.TL_inputStickerSetID set = new TLRPC.TL_inputStickerSetID();
        set.id = 4242;
        set.access_hash = 1;
        a.stickerset = set;
        d.attributes.add(a);
        TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
        name.file_name = "AnimatedSticker.tgs";
        d.attributes.add(name);
        TLRPC.TL_photoPathSize path = new TLRPC.TL_photoPathSize();
        path.type = "j";
        path.bytes = outline(TRIANGLE);
        d.thumbs.add(path);
        d.flags |= 1;
        TLRPC.TL_videoSize big = new TLRPC.TL_videoSize();
        big.type = "f";
        big.w = big.h = 512;
        big.size = 5000;
        d.video_thumbs.add(big);
        d.flags |= 2;
        SerializedData out = new SerializedData();
        d.serializeToStream(out);
        SerializedData in = new SerializedData(out.toByteArray());
        return (TLRPC.TL_document) TLRPC.Document.TLdeserialize(in, in.readInt32(false), false);
    }

    private static File cache(String name) {
        return new File(org.telegram.messenger.FileLoader.getDirectory(org.telegram.messenger.FileLoader.MEDIA_DIR_CACHE), name);
    }

    private static File bigOf(TLRPC.Document d) {
        TLRPC.VideoSize v = MessageObject.getPremiumStickerAnimation(d);
        return v == null ? null : cache(v.location.volume_id + "_" + v.location.local_id + ".tgs");
    }

    private static byte[] unpacked(File f) throws Exception {
        byte[] b = f == null ? null : read(f);
        return b != null && b.length > 2 && b[0] == 0x1f && b[1] == (byte) 0x8b ? gunzip(b) : b;
    }

    /** What the other phone says about a sticker, and its encrypted file. */
    private static SpiderMedia.Descriptor described(TLRPC.Document original, byte[] picture, byte[] big, File cipher) throws Exception {
        File plain = cache("theirs.tgs");
        write(plain, SpiderStickers.container(picture, gzip(big)));
        SpiderMedia.Descriptor x = new SpiderMedia.Descriptor();
        x.kind = SpiderMedia.KIND_DOCUMENT;
        x.fileKey = SpiderCrypto.randomBytes(SpiderFile.KEY_BYTES);
        x.plainSize = plain.length();
        x.cipherSize = SpiderFile.encryptedLength(plain.length());
        x.mime = original.mime_type;
        x.attributes.addAll(original.attributes);
        x.preview = SpiderStickers.previewOf(original);
        SpiderStickers.Info i = new SpiderStickers.Info();
        i.hash = SpiderStickers.hash(picture);
        i.effect = SpiderStickers.hash(big);
        i.effectSize = 4000;
        i.dc = original.dc_id;
        i.id = original.id;
        x.sticker = i;
        try (SpiderFile.Encryptor enc = new SpiderFile.Encryptor(plain, x.fileKey); java.io.FileOutputStream out = new java.io.FileOutputStream(cipher)) {
            byte[] buf = new byte[8192];
            for (int n; (n = enc.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
        }
        return x;
    }

    private static String sealed(SpiderMedia.Descriptor x) throws Exception {
        SpiderKeys.Key k = SpiderKeys.keys(ME, PEER).get(0);
        return SpiderCodec.seal(k.aeadKey, k.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, PEER), PEER, x.pack(), true, true);
    }

    /** The stickers of the open chat, the oldest first. */
    private static ArrayList<MessageObject> stickersHere() {
        ArrayList<MessageObject> out = new ArrayList<>();
        ui(() -> {
            ChatActivity c = chat();
            if (c != null) {
                for (MessageObject o : c.messages) {
                    if (o != null && o.isAnimatedSticker()) {
                        out.add(0, o);
                    }
                }
            }
        });
        return out;
    }

    private static org.telegram.ui.Cells.ChatMessageCell cellOf(MessageObject o) {
        org.telegram.ui.Cells.ChatMessageCell[] out = new org.telegram.ui.Cells.ChatMessageCell[1];
        ui(() -> {
            ArrayList<org.telegram.ui.Cells.ChatMessageCell> all = new ArrayList<>();
            if (chat() != null) {
                collect(chat().getFragmentView(), org.telegram.ui.Cells.ChatMessageCell.class, all);
            }
            for (org.telegram.ui.Cells.ChatMessageCell c : all) {
                if (c.getMessageObject() != null && c.getMessageObject().getId() == o.getId()) {
                    out[0] = c;
                }
            }
        });
        return out[0];
    }

    private static String about(MessageObject o) {
        org.telegram.ui.Cells.ChatMessageCell c = cellOf(o);
        StringBuilder b = new StringBuilder(o.getId() + (o.isPremiumSticker() ? " premium" : " ordinary") + (o.messageOwner.premiumEffectWasPlayed ? " played" : " not played")
                + (c == null ? " not on the screen" : c.getPhotoImage().hasNotThumb() ? " drawn" : " only the outline"));
        for (TLRPC.PhotoSize t : o.getDocument().thumbs) {
            b.append(' ').append(t instanceof TLRPC.TL_photoPathSize ? "path" : t instanceof TLRPC.TL_photoSizeEmpty ? "mark" : "other");
        }
        return b.append(", files ").append(filesAsked).append(", queues ").append(org.telegram.messenger.FileLoader.getInstance(0).e2eDump()).toString();
    }

    /** The last messages of the open chat as the screen has them. */
    private static String inside() {
        StringBuilder b = new StringBuilder("files " + filesAsked);
        ui(() -> {
            ChatActivity c = chat();
            for (int i = 0; c != null && i < Math.min(6, c.messages.size()); i++) {
                MessageObject o = c.messages.get(i);
                TLRPC.Document d = o == null || o.messageOwner == null ? null : o.getDocument();
                b.append("\n    on the screen: ").append(o == null ? "null" : o.getId() + " type " + o.type + " " + o.messageText);
                if (d != null) {
                    b.append(' ').append(d.mime_type).append(' ').append(d.size);
                    for (TLRPC.DocumentAttribute a : d.attributes) {
                        b.append(' ').append(a.getClass().getSimpleName()).append(' ').append(a.stickerset == null ? "" : a.stickerset.getClass().getSimpleName());
                    }
                    for (TLRPC.PhotoSize t : d.thumbs) {
                        b.append(' ').append(t.getClass().getSimpleName());
                    }
                }
            }
        });
        return b.toString();
    }

    /** Waits for one more sticker in the open chat than there were. */
    private static MessageObject nextSticker(String name, int before) {
        MessageObject[] got = new MessageObject[1];
        await(name, 30000, () -> {
            ArrayList<MessageObject> l = stickersHere();
            got[0] = l.size() > before ? l.get(l.size() - 1) : null;
            return got[0] != null;
        }, () -> before + " before, " + inside() + dump(chat() == null ? PEER : chat().getDialogId()));
        return got[0];
    }

    private static void playsBySelf(String name, MessageObject o, String picture) {
        await(name, 20000, () -> o.messageOwner.premiumEffectWasPlayed, () -> about(o));
        sleep(700);
        shot(picture);
        await("and ends", 20000, () -> chat().emojiAnimationsOverlay.isIdle(), () -> about(o));
    }

    private static void stickers(Peer peer) throws Exception {
        log("== Premium stickers");
        peer.skip(PEER);
        filesAsked.clear();
        serverFiles = new java.util.concurrent.ConcurrentHashMap<>();
        byte[] ball = lottie("ball", "1,0.45,0.1", 220, 1, 120), rain = lottie("rain", "0.85,0.1,0.25", 60, 6, 300);
        TLRPC.TL_document mine = sticker(1);
        File picture = org.telegram.messenger.FileLoader.getInstance(0).getPathToAttach(mine, null, false, false);
        File picture2 = org.telegram.messenger.FileLoader.getInstance(0).getPathToAttach(mine, true);
        write(picture, ball);
        write(picture2, ball);
        serverFiles.put(mine.id + " f", gzip(rain));
        mine.video_thumbs.get(0).size = gzip(rain).length; // the download waits for as many bytes
        ui(() -> MediaDataController.getInstance(0).addRecentSticker(MediaDataController.TYPE_IMAGE, null, mine, now(), false));
        open(PEER);
        ui(() -> chat().getChatActivityEnterView().getEmojiButton().performClick());
        sleep(1500);
        finger("the tab with stickers", written(LocaleController.getString(R.string.AccDescrStickers)), 60);
        File big = cache(-mine.id + "_1102.tgs");
        await("the panel of an encrypted chat brings the big animation", 20000, big::exists, () -> filesAsked + " " + windowTexts());
        check("with one request, as for any sticker it shows", filesAsked.equals(Collections.singletonList(mine.id + " f")), filesAsked);
        sleep(700);
        shot("96-sticker-panel");
        filesAsked.clear();
        View[] cell = new View[1];
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                ArrayList<org.telegram.ui.Cells.StickerEmojiCell> all = new ArrayList<>();
                collect(root, org.telegram.ui.Cells.StickerEmojiCell.class, all);
                for (org.telegram.ui.Cells.StickerEmojiCell c : all) {
                    if (c.getSticker() != null && c.getSticker().id == mine.id && c.isShown()) {
                        cell[0] = c;
                    }
                }
            }
        });
        int before = stickersHere().size();
        // The sender's own animation plays by itself on faster phones only (Telegram's rule), and this one counts as slow:
        // its settings of power saving are those of a slow one too.
        int lite = org.telegram.messenger.LiteMode.getValue(true);
        ui(() -> {
            SharedConfig.overrideDevicePerformanceClass(SharedConfig.PERFORMANCE_CLASS_HIGH);
            org.telegram.messenger.LiteMode.toggleFlag(org.telegram.messenger.LiteMode.FLAG_ANIMATED_STICKERS_CHAT, true);
        });
        // Not in the middle: the row may be half under the floating tabs of the panel.
        if (cell[0] == null) {
            check("the sticker is in the panel", false, windowTexts());
        } else {
            fingerAt(cell[0], cell[0].getWidth() / 2f, cell[0].getHeight() / 5f, 60);
        }
        SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "the sticker is in the mailbox");
        MessageObject sent = nextSticker("and in the chat", before);
        if (sent != null) {
            check("as a Premium sticker", sent.isPremiumSticker() && sent.getDocument().thumbs.get(0) instanceof TLRPC.TL_photoPathSize, about(sent));
            await("the sender sees it, not only its outline", 5000, () -> {
                org.telegram.ui.Cells.ChatMessageCell c = cellOf(sent);
                return c != null && c.getPhotoImage().hasNotThumb();
            }, () -> about(sent) + ", " + sent.messageOwner.attachPath + " " + sent.attachPathExists);
            playsBySelf("its big animation plays on the sender's phone", sent, "97-sticker-sent");
        }
        ui(() -> {
            SharedConfig.overrideDevicePerformanceClass(-1);
            org.telegram.messenger.LiteMode.setAllFlags(lite);
        });
        ui(() -> chat().getChatActivityEnterView().hidePopup(false));
        SpiderMedia.Descriptor d = item == null ? null : Spidergram.openRelayMedia(ME, PEER, ME, SpiderCodec.wrapBytes(item.envelope), now());
        check("the letter has its outline", d != null && java.util.Arrays.equals(d.preview, SpiderStickers.previewOf(mine)), d == null || d.preview == null ? null : d.preview.length);
        check("and says which one it is", d != null && d.sticker != null && d.sticker.id == mine.id && d.sticker.dc == mine.dc_id && d.sticker.hasEffect(), d == null ? null : d.sticker);
        if (d != null && item.objectId != null) {
            File ext = ApplicationLoader.applicationContext.getExternalFilesDir(null);
            File cipher = new File(ext, "cipher4"), plain = new File(ext, "plain4");
            SpiderRelay.downloadObject(SpiderControl.toHex(item.objectId), item.objectSize, cipher, null);
            SpiderMedia.decrypt(cipher, plain, new SpiderMedia.FileKey(d.fileKey, d.plainSize, d.cipherSize, d.realSize));
            byte[] file = read(plain);
            byte[] hidden = SpiderStickers.hidden(new java.io.ByteArrayInputStream(file));
            check("every program unpacks the sticker from the file", java.util.Arrays.equals(gunzip(file), ball), file.length);
            check("and this one finds the big animation in it", hidden != null && java.util.Arrays.equals(gunzip(hidden), rain), hidden == null ? null : hidden.length);
        }
        check("Telegram is not asked for anything when it is sent", filesAsked.isEmpty() && spotted.isEmpty(), filesAsked + " " + spotted);

        // one this phone has never seen comes through the backup channel
        byte[] cat = lottie("cat", "0.1,0.4,0.9", 260, 1, 90), hearts = lottie("hearts", "0.95,0.3,0.6", 80, 5, 300);
        TLRPC.TL_document his = sticker(2);
        File cipher = cache("theirs.enc");
        SpiderMedia.Descriptor x = described(his, cat, hearts, cipher);
        String object;
        try (SpiderFile.Encryptor enc = new SpiderFile.Encryptor(cache("theirs.tgs"), x.fileKey)) {
            object = SpiderRelay.uploadObject(enc, null);
        }
        before = stickersHere().size();
        peer.post(PEER, SpiderRelayCodec.TYPE_MESSAGE, SpiderRelayCodec.FLAG_RELAY_ONLY, null, SpiderCodec.unwrapBytes(sealed(x)), now(), SpiderRelay.fromHex(object), x.cipherSize);
        SpiderRelay.wake();
        MessageObject got = nextSticker("a sticker comes from the mailbox", before);
        if (got != null) {
            check("a Premium one with an outline", got.isPremiumSticker() && got.getDocument().thumbs.get(0) instanceof TLRPC.TL_photoPathSize, about(got));
            playsBySelf("its big animation plays by itself when the sticker is there", got, "98-sticker-got");
            check("from the sticker's own file", java.util.Arrays.equals(unpacked(bigOf(got.getDocument())), hearts), about(got));
        }

        // the same one again; its file cannot be downloaded any more
        byte[] nowhere = SpiderRelay.fromHex(object);
        nowhere[3] ^= 1;
        SpiderMedia.Descriptor again = described(his, cat, hearts, cipher);
        before = stickersHere().size();
        peer.post(PEER, SpiderRelayCodec.TYPE_MESSAGE, SpiderRelayCodec.FLAG_RELAY_ONLY, null, SpiderCodec.unwrapBytes(sealed(again)), now(), nowhere, again.cipherSize);
        SpiderRelay.wake();
        MessageObject second = nextSticker("the same sticker once more", before);
        if (second != null) {
            await("is on the phone already and appears without a download", 10000, () -> {
                org.telegram.ui.Cells.ChatMessageCell c = cellOf(second);
                return c != null && c.getPhotoImage().hasNotThumb();
            }, () -> about(second));
            playsBySelf("and plays too", second, "99a-sticker-again");
        }

        // and one that comes the usual way, through Telegram: there the file is a document
        byte[] sun = lottie("sun", "0.95,0.8,0.1", 300, 1, 90), stars = lottie("stars", "0.2,0.7,0.3", 70, 7, 300);
        SpiderMedia.Descriptor y = described(sticker(3), sun, stars, cipher);
        serverFiles.put("7000001 ", read(cipher));
        TLRPC.TL_message m = message(PEER, PEER, 770, sealed(y), now());
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        TLRPC.TL_document file = new TLRPC.TL_document();
        file.id = 7_000_001;
        file.access_hash = 5;
        file.file_reference = new byte[]{4};
        file.date = now();
        file.mime_type = "application/octet-stream";
        file.size = y.cipherSize;
        file.dc_id = 4; // files that nobody has fill the queue of dc 2
        log("queues: " + org.telegram.messenger.FileLoader.getInstance(0).e2eDump());
        media.document = file;
        media.flags |= 1;
        m.media = media;
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        filesAsked.clear();
        before = stickersHere().size();
        SerializedData out = new SerializedData();
        m.serializeToStream(out);
        SerializedData in = new SerializedData(out.toByteArray());
        int account = Spidergram.pushAccount(0);
        org.telegram.tgnet.tl.TL_update.TL_updateNewMessage update = new org.telegram.tgnet.tl.TL_update.TL_updateNewMessage();
        try {
            update.message = TLRPC.Message.TLdeserialize(in, in.readInt32(false), false);
        } finally {
            Spidergram.popAccount(account);
        }
        update.pts = MessagesStorage.getInstance(0).getLastPtsValue() + 1;
        update.pts_count = 1;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        updates.users.add(MessagesController.getInstance(0).getUser(PEER));
        updates.date = now();
        org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(0).processUpdates(updates, false));
        MessageObject usual = nextSticker("a sticker that comes through Telegram", before);
        if (usual != null) {
            check("is a Premium one here", usual.isPremiumSticker(), about(usual));
            playsBySelf("and plays", usual, "99b-sticker-telegram");
            check("with its own big animation", java.util.Arrays.equals(unpacked(bigOf(usual.getDocument())), stars), about(usual));
            check("Telegram was asked for the encrypted file only", !filesAsked.isEmpty() && filesAsked.stream().allMatch("7000001 "::equals), filesAsked);
        }

        // sent on into the group
        if (got != null) {
            peer.skip(GROUP);
            ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(got)), GROUP, false, false, true, 0, 0));
            item = peer.await(GROUP, SpiderRelayCodec.TYPE_MESSAGE, "a sticker that has just come is sent on into the group");
            d = item == null ? null : Spidergram.openRelayMedia(ME, GROUP, ME, SpiderCodec.wrapBytes(item.envelope), now());
            check("as the same one, big animation included", d != null && d.sticker != null && d.sticker.id == his.id && d.sticker.hasEffect() && java.util.Arrays.equals(d.sticker.effect, x.sticker.effect), 
                    (d == null ? "not opened" : "sticker " + d.sticker) + ", kind " + (item == null ? "none" : SpiderCodec.kind(SpiderCodec.wrapBytes(item.envelope)) + " in topic " + item.topicId) + ", keys " + keyIds(GROUP));
        }
        back();
        prefs().edit().putInt("stickers", 4).commit();
    }

    /** Whoever does something in the app for Windows (SpiderE2ELater). */
    interface Computer {
        Object ask(String what, Object... more) throws Exception;
    }

    private static int files = 7_100_000;

    /** Telegram brings a letter with an encrypted file. */
    static TLRPC.Message withFile(long dialogId, long from, int id, String wire, byte[] cipher) {
        TLRPC.TL_message m = message(dialogId, from, id, wire, now());
        TLRPC.TL_document file = new TLRPC.TL_document();
        file.id = ++files;
        file.access_hash = 5;
        file.file_reference = new byte[]{4};
        file.date = now();
        file.mime_type = "application/octet-stream";
        file.size = cipher.length;
        file.dc_id = 4;
        serverFiles.put(file.id + " ", cipher);
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = file;
        media.flags |= 1;
        m.media = media;
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        SerializedData in = new SerializedData(bytes(m));
        int account = Spidergram.pushAccount(0);
        try {
            return TLRPC.Message.TLdeserialize(in, in.readInt32(false), false);
        } finally {
            Spidergram.popAccount(account);
        }
    }

    /** A Premium sticker goes on from the computer to here, and from here back to it, there without Telegram. */
    static void crossStickers(long dialogId, Computer computer, Stage withoutTelegram) throws Exception {
        serverFiles = new java.util.concurrent.ConcurrentHashMap<>();
        filesAsked.clear();
        byte[] sun = lottie("sun", "0.95,0.8,0.1", 300, 1, 90), stars = lottie("stars", "0.2,0.7,0.3", 70, 7, 300);
        String picture = Base64.encodeToString(sun, Base64.NO_WRAP), effect = Base64.encodeToString(stars, Base64.NO_WRAP);
        try {
            open(dialogId);
            int before = stickersHere().size();
            computer.ask("forward sticker", "sticker", Base64.encodeToString(gzip(sun), Base64.NO_WRAP), "effect", Base64.encodeToString(gzip(stars), Base64.NO_WRAP));
            MessageObject got = nextSticker("cross: a sticker sent on from the computer is a sticker here", before);
            if (got != null) {
                check("cross: a Premium one, with its emoji and the word that it was sent on",
                        got.isPremiumSticker() && "\uD83D\uDD77".equals(got.getStickerEmoji()) && got.messageOwner.fwd_from != null
                                && !android.text.TextUtils.isEmpty(got.messageOwner.fwd_from.from_name), about(got) + " " + got.getStickerEmoji() + " " + got.messageOwner.fwd_from);
                await("cross: its file is the one that was sent", 30000, () -> {
                    // a sticker is kept in the cache, not in the folder of the documents
                    File f = org.telegram.messenger.FileLoader.getInstance(0).getPathToAttach(got.getDocument(), true);
                    return f.isFile() && java.util.Arrays.equals(unpacked(f), sun);
                }, () -> about(got));
                await("cross: and so is its big animation", 30000, () -> {
                    File f = bigOf(got.getDocument());
                    return f != null && f.isFile() && java.util.Arrays.equals(unpacked(f), stars);
                }, () -> about(got));
                shot("cross-sticker");
                withoutTelegram.run();
                ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(got)), dialogId, false, false, true, 0, 0));
                JSONObject[] there = new JSONObject[1];
                await("cross: a sticker sent on from the phone is a sticker there", 60000, () -> {
                    JSONArray all = (JSONArray) computer.ask("stickers");
                    there[0] = all.length() == 0 ? null : all.getJSONObject(all.length() - 1);
                    return there[0] != null;
                }, () -> dump(dialogId));
                JSONObject o = there[0];
                if (o != null) {
                    check("cross: there it has its emoji and the word that it was sent on",
                            "\uD83D\uDD77".equals(o.optString("emoji")) && o.optBoolean("isLottie") && o.optBoolean("isForwarded"), o.optString("emoji") + " " + o.optBoolean("isLottie") + " " + o.optBoolean("isForwarded"));
                    check("cross: there its file is the one that was sent", picture.equals(o.optString("sticker")), o.optString("sticker").length() + " of " + picture.length());
                    check("cross: there its big animation too", o.optBoolean("hasEffect") && effect.equals(o.optString("effect")), o.optBoolean("hasEffect") + " " + o.optString("effect").length() + " of " + effect.length());
                }
            }
            back();
        } finally {
            serverFiles = null;
        }
    }

    private static void stickersAfterRestart() {
        int want = prefs().getInt("stickers", 0);
        if (want == 0) {
            return;
        }
        serverFiles = new java.util.concurrent.ConcurrentHashMap<>();
        filesAsked.clear();
        open(PEER);
        await("the stickers survive a restart", 20000, () -> stickersHere().stream().filter(MessageObject::isPremiumSticker).count() == want, () -> dump(PEER));
        ArrayList<MessageObject> l = stickersHere();
        if (l.isEmpty()) {
            back();
            return;
        }
        MessageObject last = l.get(l.size() - 1);
        ui(() -> chat().scrollToMessageId(last.getId(), 0, false, 0, true, 0));
        await("and are drawn", 10000, () -> {
            org.telegram.ui.Cells.ChatMessageCell c = cellOf(last);
            return c != null && c.getPhotoImage().hasNotThumb();
        }, () -> about(last));
        MessageObject own = l.stream().filter(MessageObject::isOut).findFirst().orElse(null);
        check("my own still has its file", own != null && own.attachPathExists, own == null ? "no sticker of mine" : own.messageOwner.attachPath);
        sleep(1500);
        check("nothing plays by itself a second time", chat().emojiAnimationsOverlay.isIdle() && l.stream().allMatch(o -> o.messageOwner.premiumEffectWasPlayed), about(last));
        org.telegram.ui.Cells.ChatMessageCell c = cellOf(last);
        if (c != null) {
            fingerAt(c, c.getPhotoImage().getCenterX(), c.getPhotoImage().getCenterY(), 60);
            await("a tap plays the big animation", 5000, () -> !chat().emojiAnimationsOverlay.isIdle(), () -> about(last));
            sleep(700);
            shot("99c-sticker-tapped");
        }
        check("all of it from the phone", filesAsked.isEmpty(), filesAsked);
        back();
    }

    // ---- files that do not fit into one message ----------------------------------------------------------------------------------

    static final long FILES = 777004L;
    static final long FILES_GROUP_ID = 1999000021L;
    static final long FILES_GROUP = -FILES_GROUP_ID;

    /** While this is on, Telegram takes files and albums for {@link #FILES} and its group (after beforeWire, as the real one does). */
    private static volatile boolean server;
    /** How long this Telegram thinks about each of its answers. */
    public static volatile long serverDelay;
    /** This file comes at once, however slow Telegram is. */
    private static volatile long quickFile;

    public static long delayOf(TLObject request) {
        if (SpiderE2ELater.slow > 0 && SpiderE2ELater.isScheduling(request)) {
            return SpiderE2ELater.slow;
        }
        return request instanceof TLRPC.TL_upload_getFile && quickFile != 0 && ((TLRPC.TL_upload_getFile) request).location.id == quickFile ? 0 : serverDelay;
    }
    /** Requests the app does not want an answer to any more. */
    public static final java.util.Set<Integer> cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.ConcurrentHashMap<Long, java.util.TreeMap<Integer, byte[]>> uploads = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Long, TLRPC.TL_document> documents = new java.util.concurrent.ConcurrentHashMap<>();
    /** The texts of the albums that have come to this Telegram. */
    private static final CopyOnWriteArrayList<String> albums = new CopyOnWriteArrayList<>();
    private static final java.util.concurrent.atomic.AtomicInteger serverMessage = new java.util.concurrent.atomic.AtomicInteger(1200);
    private static final java.util.concurrent.atomic.AtomicLong serverDocument = new java.util.concurrent.atomic.AtomicLong(8_000_000);
    private static final CopyOnWriteArrayList<String> toasts = new CopyOnWriteArrayList<>();
    /** What another app would have been asked to open. */
    private static final CopyOnWriteArrayList<String> opened = new CopyOnWriteArrayList<>();

    static void onToast(String text) {
        if (on) {
            toasts.add(text);
        }
    }

    /** AndroidUtilities.openForView (test branch): no other app comes to the front. */
    public static boolean onOpen(File f, String name) {
        if (on) {
            opened.add(f == null || !f.exists() ? "nothing" : f.getPath() + "|" + name);
        }
        return on;
    }

    /** What Telegram's servers say to this request as it leaves the phone; null: they cannot be reached. */
    public static byte[] serve(TLObject request, int account) {
        if (on && account == 0) {
            byte[] later = SpiderE2ELater.serve(request);
            if (later != null) {
                return later;
            }
            byte[] shared = SpiderE2EShare.serve(request);
            if (shared != null) {
                return shared;
            }
            byte[] v2Served = SpiderE2EV2.mockServe(request, account);
            if (v2Served != null) {
                return v2Served;
            }
        }
        // The effects are asked for once, soon after the start: without an answer they would never be asked for again.
        if ((sells || request instanceof TLRPC.TL_messages_getAvailableEffects) && account == 0) {
            try {
                TLObject answer = sold(request);
                if (answer != null) {
                    return bytes(answer);
                }
            } catch (Throwable e) {
                Log.e(TAG, "sold", e);
                check("this Telegram understands the request", false, request.getClass().getSimpleName() + " " + e);
            }
        }
        if (!server || account != 0) {
            return null;
        }
        try {
            TLObject answer = null;
            if (request instanceof TLRPC.TL_upload_saveFilePart) {
                TLRPC.TL_upload_saveFilePart r = (TLRPC.TL_upload_saveFilePart) request;
                keep(r.file_id, r.file_part, r.bytes);
                answer = new TLRPC.TL_boolTrue();
            } else if (request instanceof TLRPC.TL_upload_saveBigFilePart) {
                TLRPC.TL_upload_saveBigFilePart r = (TLRPC.TL_upload_saveBigFilePart) request;
                keep(r.file_id, r.file_part, r.bytes);
                answer = new TLRPC.TL_boolTrue();
            } else if (request instanceof TLRPC.TL_messages_uploadMedia) {
                TLRPC.InputMedia media = ((TLRPC.TL_messages_uploadMedia) request).media;
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                for (byte[] part : uploads.get(media.file.id).values()) {
                    all.write(part, 0, part.length);
                }
                TLRPC.TL_messageMediaDocument m = new TLRPC.TL_messageMediaDocument();
                m.flags |= 1;
                m.document = document(all.toByteArray(), media.mime_type, media.attributes);
                answer = m;
            } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
                TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) request;
                long dialogId = peerIdOf(r.peer);
                if (dialogId == FILES || dialogId == FILES_GROUP) {
                    TLRPC.TL_updates u = new TLRPC.TL_updates();
                    u.date = now();
                    ArrayList<TLRPC.TL_message> album = new ArrayList<>();
                    for (TLRPC.TL_inputSingleMedia s : r.multi_media) {
                        TL_update.TL_updateMessageID id = new TL_update.TL_updateMessageID();
                        id.id = serverMessage.incrementAndGet();
                        id.random_id = s.random_id;
                        u.updates.add(id);
                        album.add(fileMessage(dialogId, ME, id.id, s.message, documents.get(((TLRPC.TL_inputMediaDocument) s.media).id.id)));
                        albums.add(s.message);
                    }
                    addAlbum(u, dialogId, album);
                    answer = u;
                }
            }
            return answer == null ? null : bytes(answer);
        } catch (Throwable e) {
            Log.e(TAG, "serve", e);
            check("this Telegram understands the request", false, request.getClass().getSimpleName() + " " + e);
            return null;
        }
    }

    /** ConnectionsManager (test branch): the answer, read the way everything from the network is. */
    public static TLObject read(TLObject request, byte[] b, int account) {
        int before = Spidergram.pushAccount(account);
        Spidergram.beginMessageBatch(account);
        TLObject answer = null;
        try {
            NativeByteBuffer in = new NativeByteBuffer(b.length);
            in.writeBytes(b);
            in.position(0);
            in.setDataSourceType(org.telegram.tgnet.TLDataSourceType.NETWORK);
            int magic = in.readInt32(true);
            answer = magic == TLRPC.TL_error.constructor
                    ? TLRPC.TL_error.TLdeserialize(in, magic, true)
                    : request.deserializeResponse(in, magic, true);
            in.reuse();
            return answer;
        } catch (Exception e) {
            Log.e(TAG, "read", e);
            return null;
        } finally {
            SpiderLater.onRead(request, answer);
            Spidergram.endMessageBatch(account);
            Spidergram.popAccount(before);
        }
    }

    /** SpiderE2EShare: this Telegram takes files and is there. */
    static void shareServer(boolean yes) {
        if (yes && serverFiles == null) {
            serverFiles = new java.util.concurrent.ConcurrentHashMap<>();
        }
        server = yes;
        telegramUp = yes;
        connected = yes;
        if (!yes) {
            serverFiles = null;
            profiles.clear();
        }
    }

    /** The file of a message as Telegram keeps it. */
    static TLRPC.TL_document uploaded(TLRPC.InputMedia media) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] part : uploads.get(media.file.id).values()) {
            all.write(part, 0, part.length);
        }
        return document(all.toByteArray(), media.mime_type, media.attributes);
    }

    static TLRPC.TL_document kept(long id) {
        return documents.get(id);
    }

    static void profileOf(long id, String instead) {
        profiles.put(id, profile(id, instead));
    }

    /** A message read the way everything from the network is. */
    static TLRPC.Message again(TLRPC.TL_message raw) {
        SerializedData in = new SerializedData(bytes(raw));
        TLRPC.Message m = TLRPC.Message.TLdeserialize(in, in.readInt32(false), false);
        m.unread = true;
        return m;
    }

    static byte[] bytes(TLObject o) {
        SerializedData out = new SerializedData();
        o.serializeToStream(out);
        return out.toByteArray();
    }

    private static void keep(long file, int part, NativeByteBuffer b) {
        java.nio.ByteBuffer d = b.buffer.duplicate();
        d.rewind();
        byte[] a = new byte[d.remaining()];
        d.get(a);
        synchronized (uploads) {
            java.util.TreeMap<Integer, byte[]> parts = uploads.get(file);
            if (parts == null) {
                uploads.put(file, parts = new java.util.TreeMap<>());
            }
            parts.put(part, a);
        }
    }

    /** A file on this Telegram, which can be downloaded from now on. */
    static TLRPC.TL_document document(byte[] content, String mime, ArrayList<TLRPC.DocumentAttribute> attributes) {
        TLRPC.TL_document d = new TLRPC.TL_document();
        d.id = serverDocument.incrementAndGet();
        d.access_hash = 5;
        d.file_reference = new byte[]{4};
        d.date = now();
        d.mime_type = mime;
        d.size = content.length;
        d.dc_id = 2;
        d.attributes.addAll(attributes);
        serverFiles.put(d.id + " ", content);
        documents.put(d.id, d);
        return d;
    }

    static TLRPC.TL_message onTheWire(long dialogId, long from, int id, String text, int date) {
        return message(new TLRPC.TL_message() {
            @Override
            protected void writeAttachPath(org.telegram.tgnet.OutputSerializedData stream) {
                // that tail is for the phone's own storage, the wire has none
            }
        }, dialogId, from, id, text, date);
    }

    private static TLRPC.TL_message fileMessage(long dialogId, long from, int id, String text, TLRPC.TL_document document) {
        TLRPC.TL_message m = onTheWire(dialogId, from, id, text, now());
        TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = document;
        media.flags |= 1;
        m.media = media;
        return m;
    }

    /** These messages as one album, as new ones. */
    private static void addAlbum(TLRPC.TL_updates u, long dialogId, ArrayList<TLRPC.TL_message> album) {
        int pts = dialogId > 0 ? MessagesStorage.getInstance(0).getLastPtsValue() : Math.max(MessagesStorage.getInstance(0).getChannelPtsSync(-dialogId), 1);
        for (TLRPC.TL_message m : album) {
            m.grouped_id = 5_000_000_000L + album.get(0).id;
            m.flags |= 131072;
            if (dialogId > 0) {
                TL_update.TL_updateNewMessage n = new TL_update.TL_updateNewMessage();
                n.message = m;
                n.pts = ++pts;
                n.pts_count = 1;
                u.updates.add(n);
            } else {
                TL_update.TL_updateNewChannelMessage n = new TL_update.TL_updateNewChannelMessage();
                n.message = m;
                n.pts = ++pts;
                n.pts_count = 1;
                u.updates.add(n);
            }
        }
    }

    /** Updates from Telegram, over the wire. */
    private static void arrives(TLRPC.TL_updates u) {
        SerializedData in = new SerializedData(bytes(u));
        int before = Spidergram.pushAccount(0);
        TLRPC.Updates got;
        try {
            got = TLRPC.Updates.TLdeserialize(in, in.readInt32(false), false);
        } finally {
            Spidergram.popAccount(before);
        }
        org.telegram.messenger.Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(0).processUpdates(got, false));
    }

    static byte[] noise(int length, int seed) {
        byte[] b = new byte[length];
        new java.util.Random(seed).nextBytes(b);
        return b;
    }

    /** The other person's build cuts this file and sends the pieces. */
    private static void sendsPieces(Peer from, String name, byte[] content, String caption) throws Exception {
        File source = new File(ApplicationLoader.applicationContext.getExternalFilesDir(null), name);
        write(source, content);
        ArrayList<String> notes = SpiderParts.cut(0, FILES, 0, source);
        SpiderKeys.Key k = SpiderKeys.keys(ME, FILES).get(0);
        ArrayList<TLRPC.TL_message> album = new ArrayList<>();
        for (int i = 0; i < notes.size(); i++) {
            SpiderParts.Piece p = SpiderParts.piece(notes.get(i));
            SpiderMedia.Descriptor x = new SpiderMedia.Descriptor();
            x.kind = SpiderMedia.KIND_DOCUMENT;
            x.fileKey = SpiderCrypto.randomBytes(SpiderFile.KEY_BYTES);
            x.plainSize = p.length;
            x.cipherSize = SpiderFile.encryptedLength(p.length);
            x.mime = SpiderMedia.CONTAINER_MIME;
            x.attributes.add(fileName(p.name));
            x.part = p.part;
            x.caption = i == notes.size() - 1 ? caption : "";
            ByteArrayOutputStream cipher = new ByteArrayOutputStream();
            try (SpiderFile.Encryptor enc = p.encryptor(x.fileKey)) {
                byte[] buf = new byte[65536];
                for (int n; (n = enc.read(buf)) > 0; ) {
                    cipher.write(buf, 0, n);
                }
            }
            String wire = SpiderCodec.seal(k.aeadKey, k.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, FILES), from.uid, x.pack(), true, true);
            album.add(fileMessage(FILES, FILES, serverMessage.incrementAndGet(), wire, document(cipher.toByteArray(), SpiderMedia.CONTAINER_MIME, new ArrayList<>(Collections.singletonList(fileName(SpiderMedia.CONTAINER_NAME))))));
            SpiderParts.forget(notes.get(i));
        }
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = now();
        u.users.add(MessagesController.getInstance(0).getUser(FILES));
        addAlbum(u, FILES, album);
        arrives(u);
    }

    /** The rows of the open chat that are pieces of large files: the oldest album first, each in the order of its pieces. */
    private static ArrayList<MessageObject> rows() {
        ArrayList<MessageObject> out = new ArrayList<>();
        ui(() -> {
            ChatActivity c = chat();
            for (int i = c == null ? -1 : c.messages.size() - 1; i >= 0; i--) {
                MessageObject o = c.messages.get(i);
                if (o != null && SpiderParts.isPart(o.getDocument())) {
                    out.add(o);
                }
            }
        });
        // Numbers of messages that are on their way go down.
        out.sort((a, b) -> a.getId() < 0 && b.getId() < 0 ? b.getId() - a.getId() : a.getId() < 0 ? 1 : b.getId() < 0 ? -1 : a.getId() - b.getId());
        return out;
    }

    private static String describe(List<MessageObject> rows) {
        StringBuilder b = new StringBuilder();
        for (MessageObject o : rows) {
            b.append("\n  ").append(o.getId()).append(' ').append(o.getDocumentName()).append(" «").append(SpiderParts.label(o.getDocument())).append("» ")
                    .append(o.isSending() ? "sending" : o.isSendError() ? "not sent" : "there").append(o.mediaExists ? " media" : "").append(o.attachPathExists ? " file" : "")
                    .append(isLoading(o) ? " loading" : "").append(cellOf(o) == null ? " off the screen" : "").append(" doc ").append(o.getDocument().id);
        }
        return b + "\n  toasts " + toasts + ", asked for " + filesAsked;
    }

    private static boolean isLoading(MessageObject o) {
        return org.telegram.messenger.FileLoader.getInstance(0).isLoadingFile(org.telegram.messenger.FileLoader.getAttachFileName(o.getDocument()));
    }

    private static int iconOf(MessageObject o) {
        int[] icon = {-1};
        org.telegram.ui.Cells.ChatMessageCell c = cellOf(o);
        ui(() -> icon[0] = c == null ? -1 : c.getRadialProgress().getIcon());
        return icon[0];
    }

    /** A finger on the round button of a file. */
    private static void pressButton(MessageObject o) {
        org.telegram.ui.Cells.ChatMessageCell c = cellOf(o);
        if (c == null) {
            check("on the screen: " + SpiderParts.label(o.getDocument()), false, describe(rows()));
            return;
        }
        android.graphics.RectF r = new android.graphics.RectF();
        ui(() -> r.set(c.getRadialProgress().getProgressRect()));
        fingerAt(c, r.centerX(), r.centerY(), 60);
    }

    /** A finger on the name of a file. */
    private static void pressName(MessageObject o) {
        org.telegram.ui.Cells.ChatMessageCell c = cellOf(o);
        if (c == null) {
            check("on the screen: " + SpiderParts.label(o.getDocument()), false, describe(rows()));
            return;
        }
        android.graphics.RectF r = new android.graphics.RectF();
        ui(() -> r.set(c.getRadialProgress().getProgressRect()));
        fingerAt(c, r.right + AndroidUtilities.dp(50), r.centerY() - AndroidUtilities.dp(8), 60);
    }

    private static boolean inOrder(List<MessageObject> rows) {
        boolean ok = true;
        int bottom = Integer.MIN_VALUE;
        for (int i = 0; i < rows.size(); i++) {
            SpiderParts.Part p = SpiderParts.of(rows.get(i).getDocument());
            org.telegram.ui.Cells.ChatMessageCell c = cellOf(rows.get(i));
            ok &= p.index == i && p.count == rows.size() && c != null && c.getTop() > bottom;
            bottom = c == null ? bottom : c.getTop();
        }
        return ok;
    }

    /** Files of this kind that are lying about in the folders of the app. */
    private static ArrayList<String> leftovers(String... endings) {
        ArrayList<String> out = new ArrayList<>();
        for (int type : new int[]{org.telegram.messenger.FileLoader.MEDIA_DIR_CACHE, org.telegram.messenger.FileLoader.MEDIA_DIR_FILES, org.telegram.messenger.FileLoader.MEDIA_DIR_DOCUMENT}) {
            File[] all = org.telegram.messenger.FileLoader.getDirectory(type).listFiles();
            for (int i = 0; all != null && i < all.length; i++) {
                for (String end : endings) {
                    if (all[i].getName().endsWith(end) && !out.contains(all[i].getPath())) {
                        out.add(all[i].getPath());
                    }
                }
            }
        }
        return out;
    }

    /** Every row opens this file. */
    private static void allOpen(String name, List<MessageObject> rows, File file) {
        ArrayList<String> want = new ArrayList<>();
        opened.clear();
        for (MessageObject o : rows) {
            pressName(o);
            sleep(900);
            want.add(file.getPath() + "|" + o.getFileName());
        }
        check(name, opened.equals(want), opened + ", wanted " + want);
    }

    private static void parts() throws Exception {
        log("== files that do not fit into one message");
        final ArrayList<String> lay = leftovers(".part", ".temp", ".enc", ".pt"); // of the stages before
        final MessagesController controller = MessagesController.getInstance(0);
        final MessagesStorage storage = MessagesStorage.getInstance(0);
        ArrayList<TLRPC.User> users = new ArrayList<>(Collections.singletonList(user(FILES, "Кинолюб", "Тестов", "kino_test")));
        TLRPC.TL_channel club = group();
        club.id = FILES_GROUP_ID;
        club.title = "Киноклуб";
        ArrayList<TLRPC.Chat> chats = new ArrayList<>(Collections.singletonList(club));
        storage.putUsersAndChats(users, chats, true, true);
        ui(() -> {
            controller.putUsers(users, false);
            controller.putChats(chats, false);
        });
        TL_update.TL_updateNewMessage hello = new TL_update.TL_updateNewMessage();
        hello.message = fromTelegram(FILES, FILES, 1190, "Скинешь тот фильм?", now() - 600);
        hello.pts = storage.getLastPtsValue() + 1;
        hello.pts_count = 1;
        SpiderRelay.apply(0, new ArrayList<>(Collections.singletonList(hello)));
        deliverChannelMessage(FILES_GROUP, fromTelegram(FILES_GROUP, FILES, 1100, "Что смотрим?", now() - 600));
        await("two more chats", 15000, () -> controller.dialogs_dict.get(FILES) != null && controller.dialogs_dict.get(FILES_GROUP) != null, null);
        Peer friend = new Peer(FILES);
        SpiderAuto.e2eJoin(FILES, ME, friend.id.bundle);
        SpiderAuto.e2eJoin(FILES_GROUP, ME, friend.id.bundle);
        sleep(1000);

        serverFiles = new java.util.concurrent.ConcurrentHashMap<>();
        filesAsked.clear();
        toasts.clear();
        albums.clear();
        SpiderParts.limitForTests = 1_500_000;
        telegramUp = true;
        server = true;
        serverDelay = 1500;
        final byte[] film = noise(4_100_000, 5);
        final File source = new File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "Кинопремьера.mkv");
        write(source, film);
        spotted.clear();
        canary = "Кинопремьера";
        open(FILES);

        // sent the way a person does it
        attach(LocaleController.getString(R.string.ChatDocument));
        await("the file is offered", 15000, () -> written("Кинопремьера.mkv") != null, SpiderE2E::windowTexts);
        finger("the file", written("Кинопремьера.mkv"), 60);
        sleep(1200);
        ui(() -> chat().chatAttachAlert.getCommentView().setText("Вот он, целиком"));
        shot("c1-parts-chosen");
        View[] send = new View[1];
        ui(() -> {
            ArrayList<org.telegram.ui.Components.ChatActivityEnterView.SendButton> all = new ArrayList<>();
            collect(chat().chatAttachAlert.getWindow().getDecorView(), org.telegram.ui.Components.ChatActivityEnterView.SendButton.class, all);
            for (View v : all) {
                if (v.isShown() && v.getWidth() > 0) {
                    send[0] = v;
                }
            }
        });
        finger("the arrow", send[0], 60);
        await("the file goes as three rows of one album", 20000, () -> rows().size() == 3, () -> describe(rows()));
        ArrayList<MessageObject> mine = rows();
        check("which say what they are", mine.size() == 3 && mine.get(0).getDocumentName().equals("Кинопремьера.mkv") && SpiderParts.label(mine.get(0).getDocument()).startsWith("Часть 1 из 3")
                && mine.stream().allMatch(o -> o.getGroupId() == mine.get(0).getGroupId() && o.getGroupId() != 0), describe(mine));
        sleep(1000);
        check("in their order", inOrder(mine), describe(mine));
        shot("c2-parts-sending");
        await("all three are sent", 60000, () -> rows().size() == 3 && rows().stream().allMatch(o -> o.isSent() && o.getId() > 0), () -> describe(rows()));
        ArrayList<MessageObject> sent = rows();
        check("still in their order", inOrder(sent), describe(sent));
        check("a word about the build of the other person", toasts.contains(SpiderStrings.PARTS_OLD_APP), toasts);
        check("nothing readable has left the phone", spotted.isEmpty(), spotted);
        canary = null;
        check("each text fits under a file of Telegram", albums.size() == 3 && albums.stream().allMatch(w -> w.length() <= 1024), albums.size());
        File ext = ApplicationLoader.applicationContext.getExternalFilesDir(null);
        File joined = new File(ext, "joined");
        joined.delete();
        try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(joined, "rw")) {
            f.setLength(film.length);
        }
        long largest = 0;
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < albums.size(); i++) {
            SpiderMedia.Descriptor d = Spidergram.openRelayMedia(ME, FILES, ME, albums.get(i), now());
            TLRPC.Document onServer = documents.get(sent.get(i).getDocument().id);
            byte[] cipher = onServer == null ? null : serverFiles.get(onServer.id + " ");
            if (d == null || d.part == null || cipher == null) {
                check("a letter about piece " + i, false, d);
                continue;
            }
            File c = new File(ext, "cipher5");
            write(c, cipher);
            SpiderFile.decryptInto(c, joined, d.part.offset, d.fileKey, d.plainSize);
            largest = Math.max(largest, cipher.length);
            names.append(d.attributes.get(0).file_name).append(d.caption.isEmpty() ? "" : " + " + d.caption).append("; ");
        }
        check("the other phone can put the film together", java.util.Arrays.equals(film, read(joined)), joined.length());
        check("no file is larger than allowed", largest > 1_000_000 && largest <= 1_500_000, largest);
        check("the caption stands under the last one", names.toString().equals("Кинопремьера.mkv; Кинопремьера.mkv; Кинопремьера.mkv + Вот он, целиком; "), names);
        check("the mailbox has not seen any of it", friend.next(FILES, SpiderRelayCodec.TYPE_MESSAGE) == null, null);
        check("no notes are left", leftovers(".piece").isEmpty(), leftovers(".piece"));
        shot("c3-parts-sent");
        allOpen("every row opens the file it was cut from", sent, source);

        // the next one is cancelled half way
        friend.post(FILES, SpiderRelayCodec.TYPE_HELLO, SpiderRelayCodec.FLAG_RELAY_ONLY, null, new byte[]{(byte) SpiderCaps.LEVEL});
        friend.post(FILES_GROUP, SpiderRelayCodec.TYPE_HELLO, SpiderRelayCodec.FLAG_RELAY_ONLY, null, new byte[]{(byte) SpiderCaps.LEVEL});
        await("the other person has updated", 40000, () -> {
            SpiderRelay.wake();
            sleep(2000);
            return SpiderCaps.everybodyHas(ME, FILES, SpiderCaps.PARTS);
        }, null);
        toasts.clear();
        serverDelay = 4000;
        File dull = new File(ext, "Не тот фильм.avi");
        write(dull, noise(3_300_000, 6));
        ui(() -> SendMessagesHelper.prepareSendingDocument(AccountInstance.getInstance(0), dull.getAbsolutePath(), dull.getAbsolutePath(), null, null, "video/x-msvideo", FILES, null, null, null, null, null, true, 0, null, null, false));
        await("another file is on its way", 20000, () -> rows().size() == 6, () -> describe(rows()));
        sleep(1500);
        check("no word about old builds any more", toasts.isEmpty(), toasts);
        ArrayList<MessageObject> doomed = new ArrayList<>(rows());
        if (doomed.size() == 6) {
            pressButton(doomed.get(4));
        }
        await("cancelling one row cancels the file", 10000, () -> rows().size() == 3, () -> describe(rows()));
        await("and its notes are gone", 10000, () -> leftovers(".piece").isEmpty(), () -> leftovers(".piece"));
        sleep(5000);
        check("nothing of it goes out later", albums.size() == 3 && rows().size() == 3, albums.size() + describe(rows()));

        // and one for me
        serverDelay = 6000; // long enough to stop them on the way
        filesAsked.clear();
        final byte[] lecture = noise(3_700_000, 7);
        sendsPieces(friend, "Лекция.mkv", lecture, "А это тебе");
        await("a file in pieces comes", 20000, () -> rows().size() == 6, () -> describe(rows()));
        ArrayList<MessageObject> got = new ArrayList<>(rows().subList(Math.min(3, rows().size()), rows().size()));
        if (got.size() != 3) {
            throw new Exception("no album to go on with");
        }
        sleep(2500);
        check("nothing is downloaded unasked", filesAsked.isEmpty() && got.stream().noneMatch(o -> o.mediaExists || isLoading(o)), describe(got));
        check("its rows are in order, too", inOrder(got) && got.get(2).getDocumentName().equals("Лекция.mkv") && shown("А это тебе") != null, describe(got));
        shot("c4-parts-got");
        quickFile = got.get(2).getDocument().id;
        pressButton(got.get(1));
        await("one tap brings all pieces", 5000, () -> isLoading(got.get(0)) && isLoading(got.get(1)) && (isLoading(got.get(2)) || got.get(2).mediaExists), () -> describe(got));
        await("the last one is here first", 10000, () -> got.get(2).mediaExists && !isLoading(got.get(2)), () -> describe(got));
        sleep(500);
        shot("c5-parts-loading");
        pressButton(got.get(0));
        await("one more stops the others", 5000, () -> got.stream().noneMatch(SpiderE2E::isLoading), () -> describe(got));
        sleep(1500);
        shot("c5a-parts-stopped");
        check("and all their rows show the arrow again", iconOf(got.get(0)) == org.telegram.ui.Components.MediaActionDrawable.ICON_DOWNLOAD && iconOf(got.get(1)) == org.telegram.ui.Components.MediaActionDrawable.ICON_DOWNLOAD,
                iconOf(got.get(0)) + " " + iconOf(got.get(1)) + " " + iconOf(got.get(2)));
        int asked = filesAsked.size();
        sleep(2500);
        check("really", filesAsked.size() == asked && asked > 0, asked + " -> " + filesAsked.size());
        check("no other piece has arrived so soon", !got.get(0).mediaExists && !got.get(1).mediaExists, describe(got));
        toasts.clear();
        pressName(got.get(2));
        await("a tap on the name of the one that is here asks for the others", 5000, () -> got.stream().allMatch(o -> isLoading(o) || o.mediaExists), () -> describe(got));
        check("and says what is missing", toasts.size() == 1 && toasts.get(0).equals(String.format(SpiderStrings.PARTS_WAITING, 1, 3)), toasts);
        serverDelay = 0;
        quickFile = 0;
        await("all pieces are here", 60000, () -> got.stream().allMatch(o -> o.mediaExists && !isLoading(o)), () -> describe(got));
        File whole = org.telegram.messenger.FileLoader.getInstance(0).getPathToMessage(got.get(0).messageOwner);
        check("and they are the file, byte by byte", whole.isFile() && java.util.Arrays.equals(lecture, read(whole)), whole + " " + whole.length());
        check("with its name", whole.getName().equals("Лекция.mkv"), whole);
        ArrayList<String> left = leftovers(".part", ".temp", ".enc", ".pt");
        left.removeAll(lay);
        check("nothing is left of the way there", left.isEmpty(), left);
        sleep(1000);
        shot("c6-parts-here");
        opened.clear();
        allOpen("every row opens it", got, whole);
        int[] saved = {-1};
        ui(() -> org.telegram.messenger.MediaController.saveFilesFromMessages(LaunchActivity.instance, AccountInstance.getInstance(0), new ArrayList<>(got), n -> saved[0] = n));
        await("it is saved into the downloads once", 20000, () -> saved[0] == 1, () -> saved[0]);

        // sent on
        int texts = albums.size(), files = uploads.size(), plain = all(PLAIN).length;
        toasts.clear();
        ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(got.get(1))), PLAIN, false, false, true, 0, 0));
        sleep(2500);
        check("not into a chat without encryption", albums.size() == texts && all(PLAIN).length == plain && toasts.contains(SpiderStrings.PARTS_ONLY_SEALED), toasts + " " + all(PLAIN).length);
        ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(got.get(1))), FILES_GROUP, false, false, true, 0, 0));
        await("one row takes the whole file with it", 20000, () -> albums.size() == texts + 3, () -> albums.size() + " " + toasts);
        check("nothing is uploaded for that", uploads.size() == files, uploads.size());
        back();
        open(FILES_GROUP);
        await("the group has the file", 15000, () -> rows().size() == 3 && rows().stream().allMatch(MessageObject::isSent), () -> describe(rows()));
        ArrayList<MessageObject> passed = rows();
        check("in order", inOrder(passed), describe(passed));
        shot("c7-parts-group");
        allOpen("and here it opens as well", passed, whole);
        back();
        shot("c8-parts-list");
        prefs().edit().putString("parts", source.getPath() + "|" + whole.getPath()).commit();
        server = false;
        telegramUp = false;
        serverFiles = null;
        SpiderParts.limitForTests = 0;
    }

    private static void partsAfterRestart() throws Exception {
        String s = prefs().getString("parts", null);
        if (s == null) {
            return;
        }
        File source = new File(s.split("\\|")[0]), whole = new File(s.split("\\|")[1]);
        serverFiles = new java.util.concurrent.ConcurrentHashMap<>();
        filesAsked.clear();
        open(FILES);
        await("the large files survive a restart", 20000, () -> rows().size() == 6, () -> describe(rows()));
        ArrayList<MessageObject> l = rows();
        if (l.size() == 6) {
            check("nothing is to be downloaded", l.subList(0, 3).stream().allMatch(o -> o.attachPathExists) && l.subList(3, 6).stream().allMatch(o -> o.mediaExists), describe(l));
            check("the rows are in order", inOrder(l.subList(0, 3)) && inOrder(l.subList(3, 6)), describe(l));
            shot("c9-parts-restarted");
            allOpen("mine open", l.subList(0, 3), source);
            allOpen("theirs open", l.subList(3, 6), whole);
            TLRPC.Document one = l.get(3).getDocument();
            ArrayList<Integer> ids = new ArrayList<>();
            for (MessageObject o : l.subList(3, 6)) {
                ids.add(o.getId());
            }
            ui(() -> MessagesController.getInstance(0).deleteMessages(ids, null, null, FILES, 0, true, 0));
            await("the file goes with its messages", 20000, () -> rows().size() == 3 && !whole.exists() && !SpiderParts.isHere(one), () -> describe(rows()) + " " + whole.exists());
            check("mine is not touched", source.isFile() && source.length() == 4_100_000, source.length());
        }
        check("all of it from the phone", filesAsked.isEmpty(), filesAsked);
        back();
        serverFiles = null;
    }

    // ---- formatted messages ---------------------------------------------------------------------------------------------------

    /** The drafts that were given to Telegram. */
    private static final CopyOnWriteArrayList<String> drafts = new CopyOnWriteArrayList<>();
    private static final String SHOPPING = "Покупки на завтра\n☑ хлеб\n☐ сыр\n☐ молоко\nОстальное потом, см. example.org";

    /** The lines of the editor on top (or of its page in the attachments), from the top. */
    private static ArrayList<org.telegram.ui.iv.RichEditText> lines() {
        ArrayList<org.telegram.ui.iv.RichEditText> out = new ArrayList<>();
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                collect(root, org.telegram.ui.iv.RichEditText.class, out);
            }
            out.removeIf(v -> !v.isShown());
            Collections.sort(out, (a, b) -> {
                int[] p = new int[2], q = new int[2];
                a.getLocationInWindow(p);
                b.getLocationInWindow(q);
                return p[1] != q[1] ? Integer.compare(p[1], q[1]) : Integer.compare(p[0], q[0]);
            });
        });
        return out;
    }

    private static String linesNow() {
        StringBuilder sb = new StringBuilder();
        for (org.telegram.ui.iv.RichEditText v : lines()) {
            sb.append(sb.length() == 0 ? "" : " | ").append(v.getText());
        }
        return sb.toString();
    }

    private static void cursor(int line) {
        ArrayList<org.telegram.ui.iv.RichEditText> all = lines();
        check("(line " + line + ")", line < all.size(), linesNow());
        if (line < all.size()) {
            ui(() -> {
                all.get(line).requestFocus();
                all.get(line).setSelection(all.get(line).length());
            });
        }
        sleep(400);
    }

    /** What a keyboard does; "<" = delete one character. */
    private static void keys(String text) {
        boolean[] ok = new boolean[1];
        ui(() -> {
            for (org.telegram.ui.iv.RichEditText v : lines()) {
                if (v.isFocused()) {
                    android.view.inputmethod.InputConnection in = v.onCreateInputConnection(new android.view.inputmethod.EditorInfo());
                    in.finishComposingText(); // the keyboard of the phone marks the word at the cursor as its own
                    ok[0] = text.equals("<") ? in.deleteSurroundingText(1, 0) : in.commitText(text, 1);
                    break;
                }
            }
        });
        check("(typed: " + text.replace("\n", "Enter") + ")", ok[0], linesNow());
        sleep(500);
    }

    /** Presses a button of the editor and chooses from its menu. */
    private static void choose(String button, String... rows) {
        finger(button, labelled(button), 60);
        for (String row : rows) {
            await("(menu: " + row + ")", 5000, () -> written(row) != null, SpiderE2E::windowTexts);
            sleep(500);
            finger(row, written(row), 60);
            sleep(900);
        }
    }

    /** Opens the editor from the field, the way a person does. */
    private static void openEditor(String text, String picture) {
        final String button = LocaleController.getString(R.string.ArticleEditor);
        type(text, false);
        await("the field has the button of the editor", 5000, () -> described(button) != null, SpiderE2E::windowTexts);
        if (picture != null) {
            shot(picture);
        }
        finger(button, described(button), 60);
        await("the editor opens with what was written", 10000, () -> LaunchActivity.getLastFragment() instanceof org.telegram.ui.iv.RichEditor && linesNow().equals(text.replace("\n", " | ")), SpiderE2E::linesNow);
        sleep(1200);
    }

    /** The newest formatted message of the open chat with these words. */
    private static MessageObject richHere(String words) {
        ChatActivity c = chat();
        if (c != null) {
            for (MessageObject o : new ArrayList<>(c.messages)) {
                String s = o == null || o.messageOwner == null || o.messageOwner.rich_message == null ? null : SpiderRich.textOf(o.messageOwner);
                if (s != null && s.contains(words)) {
                    return o;
                }
            }
        }
        return null;
    }

    private static String about(TLRPC.Message m) {
        return m == null ? "none" : m.id + " " + (m.rich_message == null ? "no blocks" : m.rich_message.blocks.size() + " blocks") + " «" + m.message + "» «" + SpiderRich.textOf(m) + "»";
    }

    private static String wordsOf(MessageObject o) {
        return o == null ? "none" : String.valueOf(SpiderRich.textOf(o.messageOwner));
    }

    /** A finger on a box of this message, counted from its top. */
    private static void tick(MessageObject o, int n) {
        final org.telegram.ui.Cells.ChatMessageCell cell = cellOf(o);
        final float[] at = new float[2];
        ui(() -> {
            org.telegram.messenger.RichMessageLayout layout = cell == null ? null : cell.getMessageObject().richLayout;
            android.graphics.Rect r = new android.graphics.Rect();
            int i = 0;
            for (int k = 0; layout != null && k < layout.blocks.size(); k++) {
                if (layout.blocks.get(k).isAccessibilityElementCheckbox(0) && i++ == n) {
                    layout.blocks.get(k).getAccessibilityElementBounds(0, r);
                    at[0] = cell.getTextX() + r.left - AndroidUtilities.dp(16);
                    at[1] = cell.getTextY() + r.centerY();
                }
            }
        });
        check("(box " + n + ")", at[1] > 0, about(o.messageOwner));
        if (at[1] > 0) {
            fingerAt(cell, at[0], at[1], 60);
        }
    }

    private static void rich(Peer peer) throws Exception {
        log("== formatted messages");
        final String send = LocaleController.getString(R.string.Send), lists = LocaleController.getString(R.string.AccDescrIVListStyle), box = LocaleController.getString(R.string.ArticleListChecklist);
        peer.topic = 0;
        peer.skip(PEER);
        peer.skip(GROUP);
        spotted.clear();
        toasts.clear();
        canary = "хлеб";
        open(PLAIN);
        type("раз\nдва\nтри", false);
        sleep(1200);
        check("where nothing is encrypted the editor is Telegram's matter", !SpiderRich.isOurs(chat()) && !SpiderRich.premium(0, chat()), windowTexts());
        type("", false);
        back();

        open(PEER);
        openEditor("раз\nдва\nтри", null);
        finger("send", labelled(send), 60);
        await("what needs no blocks is an ordinary message", 20000, () -> shown("раз\nдва\nтри") != null && shown("раз\nдва\nтри").messageOwner.rich_message == null, () -> dump(PEER));
        peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "it is in the mailbox");
        sleep(1200);

        openEditor("Покупки\nхлеб\nсыр", "d1-rich-button");
        check("no AI and no files in it", labelled(LocaleController.getString(R.string.AIEditor)) == null && labelled(LocaleController.getString(R.string.AccDescrAttachButton)) == null, null);
        cursor(0);
        choose(LocaleController.getString(R.string.AccDescrIVTextStyle), LocaleController.getString(R.string.ArticleHeading));
        shot("d2-rich-headings");
        finger("Heading 1", written(LocaleController.getString(R.string.ArticleHeading1)), 60);
        sleep(900);
        cursor(1);
        choose(lists, box);
        cursor(2);
        choose(lists, box);
        keys("\n");
        keys("молоко");
        keys("\n");
        keys("\n");
        keys("/");
        ArrayList<String> menu = windowTexts();
        check("the commands offer headings, but no pictures", menu.contains(LocaleController.getString(R.string.ArticleHeading1)) && !menu.contains(LocaleController.getString(R.string.ArticleCommandImage))
                && !menu.contains(LocaleController.getString(R.string.ArticleCommandMap)), menu);
        shot("d3-rich-commands");
        keys("<");
        keys("Остальное потом, см. example.org");
        shot("d4-rich-written");
        finger("send", labelled(send), 60);
        await("it is in the chat", 20000, () -> richHere("Покупки") != null && richHere("Покупки").isSent(), () -> dump(PEER) + " " + linesNow() + " " + toasts);
        final String words = "Покупки\n☐ хлеб\n☐ сыр\n☐ молоко\nОстальное потом, см. example.org";
        check("as it was written", words.equals(wordsOf(richHere("Покупки"))), wordsOf(richHere("Покупки")));
        SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "it is in the mailbox");
        Spidergram.Body b = item == null ? null : peer.open(PEER, item);
        check("the other phone gets the blocks", b != null && b.extras.rich != null && b.extras.rich.blocks.get(0) instanceof org.telegram.tgnet.tl.TL_iv.pageBlockHeading1 && words.equals(SpiderRich.words(b.extras.rich.blocks, null)), b == null ? null : b.text);
        check("an older build shows the words", b != null && words.equals(b.text), b == null ? null : b.text);
        sleep(1500);
        shot("d5-rich-sent");

        tick(richHere("Покупки"), 0);
        item = peer.await(PEER, SpiderRelayCodec.TYPE_EDIT, "a tap on a box goes to the other phone");
        b = item == null ? null : peer.open(PEER, item);
        check("the first one", b != null && b.extras.rich != null && b.text.contains("☑ хлеб\n☐ сыр"), b == null ? null : b.text);
        await("and is ticked here", 10000, () -> wordsOf(richHere("Покупки")).contains("☑ хлеб\n☐ сыр"), () -> wordsOf(richHere("Покупки")));
        sleep(1500);

        MessageObject mine = richHere("Покупки");
        org.telegram.ui.Cells.ChatMessageCell cell = cellOf(mine);
        final String edit = LocaleController.getString(R.string.Edit);
        fingerAt(cell, (cell.getBackgroundDrawableLeft() + cell.getBackgroundDrawableRight()) / 2f, cell.getTextY() + AndroidUtilities.dp(12), 60);
        await("its menu can change it", 10000, () -> written(edit) != null, SpiderE2E::windowTexts);
        shot("d6-rich-menu");
        finger(edit, written(edit), 60);
        await("the editor opens with it", 10000, () -> linesNow().equals("Покупки | хлеб | сыр | молоко | Остальное потом, см. example.org"), SpiderE2E::linesNow);
        sleep(1200);
        check("no AI and no files here either", labelled(LocaleController.getString(R.string.AIEditor)) == null && labelled(LocaleController.getString(R.string.AccDescrAttachButton)) == null, null);
        cursor(0);
        keys(" на завтра");
        finger("send", labelled(send), 60);
        item = peer.await(PEER, SpiderRelayCodec.TYPE_EDIT, "the change goes to the other phone");
        b = item == null ? null : peer.open(PEER, item);
        check("all of it", b != null && b.extras.rich != null && SHOPPING.equals(b.text), b == null ? null : b.text);
        await("and is here", 10000, () -> chat() != null && SHOPPING.equals(wordsOf(richHere("Покупки"))) && richHere("Покупки").isEdited(), () -> wordsOf(richHere("Покупки")));
        sleep(1500);
        check("no request to Telegram carries a word of it", spotted.isEmpty(), spotted);

        // theirs, with everything that is possible
        canary = "физика";
        final org.telegram.tgnet.tl.TL_iv.RichMessage all = SpiderE2ERich.message(SpiderE2ERich.everything());
        SpiderExtras extras = new SpiderExtras();
        extras.rich = all;
        shortUpdate(782, peer.seal(PEER, SpiderRich.words(all.blocks, null), null, extras));
        await("a message with everything arrives", 15000, () -> richHere("Расписание") != null, () -> dump(PEER));
        final MessageObject theirs = richHere("Расписание");
        check("nothing is missing", SpiderControl.toHex(SpiderRich.pack(all)).equals(SpiderControl.toHex(SpiderRich.pack(theirs.messageOwner.rich_message))), about(theirs.messageOwner));
        TLRPC.Message kept = null;
        for (TLRPC.Message m : all(PEER)) {
            kept = m.id == 782 ? m : kept;
        }
        check("the phone keeps it", kept != null && kept.rich_message != null && kept.message.isEmpty(), about(kept));
        for (int i = 0; i < 4; i++) {
            sleep(1200);
            shot("d7-rich-all-" + (4 - i));
            ui(() -> chat().getChatListView().scrollBy(0, -AndroidUtilities.dp(420)));
        }
        TLRPC.messages_Messages found = ask(searchIn(PEER, "физика", 0));
        check("a search finds a word in its table", found != null && found.messages.size() == 1 && found.messages.get(0).id == 782, texts(found));
        Bundle where = new Bundle();
        where.putLong("dialog_id", PEER);
        where.putInt("start_from", org.telegram.ui.Components.SharedMediaLayout.TAB_LINKS);
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new org.telegram.ui.Components.MediaActivity(where, null)));
        await("the tab with links has both", 15000, () -> linksOnScreen().contains("«План на неделю»") && linksOnScreen().contains("«Покупки на завтра»"), SpiderE2E::linksOnScreen);
        sleep(1500);
        shot("d7-rich-links");
        closeScreen();
        await("the chat is back", 5000, () -> chat() != null, () -> LaunchActivity.getLastFragment());

        ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(theirs)), GROUP, false, false, true, 0, 0));
        item = peer.await(GROUP, SpiderRelayCodec.TYPE_MESSAGE, "sent on, it is in the group's mailbox");
        b = item == null ? null : peer.open(GROUP, item);
        check("with all its blocks", b != null && b.extras.rich != null && SpiderControl.toHex(SpiderRich.pack(all)).equals(SpiderControl.toHex(SpiderRich.pack(b.extras.rich))), b == null ? null : b.text);
        int sent = wires.size();
        ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(theirs)), PLAIN, false, false, true, 0, 0));
        await("in a chat without encryption it stays encrypted", 15000, () -> wires.size() > sent && SpiderCodec.looksEncrypted(wires.get(wires.size() - 1)), () -> wires.size() + " " + toasts);
        check("nothing of it has gone to Telegram readable", spotted.isEmpty(), spotted);

        // the page in the attachments, and a draft
        attach(LocaleController.getString(R.string.AttachArticle));
        await("the attachments have the editor, too", 5000, () -> !lines().isEmpty(), SpiderE2E::windowTexts);
        check("without AI and files", labelled("AI") == null && labelled("Attach") == null, null);
        shot("d8-rich-attach");
        ui(() -> chat().chatAttachAlert.dismiss());
        sleep(1500);
        back();
        canary = null;
    }

    /** A draft that is there after the restart. Late, because other stages write into this chat. */
    private static void richDraft() throws Exception {
        final String lists = LocaleController.getString(R.string.AccDescrIVListStyle);
        open(PEER);
        canary = "Черновик";
        drafts.clear();
        openEditor("Черновик\nраз\nдва", null);
        cursor(1);
        choose(lists, LocaleController.getString(R.string.ArticleListNumberedList));
        cursor(2);
        choose(lists, LocaleController.getString(R.string.ArticleListNumberedList));
        closeScreen();
        await("the field shows the draft", 10000, () -> chat() != null && chat().getChatActivityEnterView().isRichDraftActive(), () -> LaunchActivity.getLastFragment());
        shot("d9-rich-draft");
        back();
        await("Telegram keeps it encrypted", 15000, () -> !drafts.isEmpty() && SpiderCodec.looksEncrypted(drafts.get(drafts.size() - 1)), () -> drafts);
        check("it cannot read a word", spotted.isEmpty(), spotted);
        shot("da-rich-list");
        canary = null;
        watching = true;
    }

    private static void richAfterRestart() {
        open(PEER);
        check("a formatted message survives a restart", SHOPPING.equals(wordsOf(richHere("Покупки"))), wordsOf(richHere("Покупки")));
        await("so does the draft", 10000, () -> chat().getChatActivityEnterView().isRichDraftActive(), () -> dump(PEER));
        shot("db-rich-restarted");
        finger("the draft", chat().getChatActivityEnterView().richDraftPreview, 60);
        await("it opens in the editor", 10000, () -> linesNow().equals("Черновик | раз | два"), SpiderE2E::linesNow);
        sleep(1200);
        shot("dc-rich-draft-open");
        finger("send", labelled(LocaleController.getString(R.string.Send)), 60);
        await("and can be sent", 20000, () -> "Черновик\n1. раз\n2. два".equals(wordsOf(richHere("Черновик"))) && richHere("Черновик").isSent(), () -> wordsOf(richHere("Черновик")) + " " + toasts);
        await("the field is empty again", 10000, () -> !chat().getChatActivityEnterView().isRichDraftActive(), null);
        sleep(1200);
        shot("dd-rich-draft-sent");
        back();
    }

    // ---- the switch against copying -------------------------------------------------------------------------------------------

    /** Who forbids it here. */
    private static String forbidden() {
        return (SpiderNoCopy.byMe(0, PEER) ? "me" : "-") + " " + (SpiderNoCopy.byThem(0, PEER) ? "they" : "-");
    }

    /** Whether the phone lets nobody take pictures of the screen. */
    private static boolean isSecured() {
        boolean[] out = new boolean[1];
        ui(() -> out[0] = (LaunchActivity.instance.getWindow().getAttributes().flags & android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0);
        return out[0];
    }

    /** A picture of a screen that may not be taken. */
    private static void openShot(String name) {
        boolean secured = isSecured();
        ui(() -> LaunchActivity.instance.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE));
        shot(name);
        if (secured) {
            ui(() -> LaunchActivity.instance.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE));
        }
    }

    /** What the menu of this message offers. */
    private static ArrayList<String> menuOf(String text, String picture) {
        MessageObject o = shown(text);
        org.telegram.ui.Cells.ChatMessageCell cell = o == null ? null : cellOf(o);
        if (cell == null) {
            check("on the screen: " + text, false, dump(PEER));
            return new ArrayList<>();
        }
        String reply = LocaleController.getString(R.string.Reply);
        ArrayList<String> menu = windowTexts();
        fingerAt(cell, (cell.getBackgroundDrawableLeft() + cell.getBackgroundDrawableRight()) / 2f, cell.getMeasuredHeight() / 2f, 60);
        await("the menu of «" + text + "»", 10000, () -> written(reply) != null, SpiderE2E::windowTexts);
        ArrayList<String> before = menu;
        menu = windowTexts();
        for (String t : before) {
            menu.remove(t);
        }
        if (picture != null) {
            openShot(picture);
        }
        ui(() -> chat().closeMenu());
        await("closes again", 10000, () -> written(reply) == null, SpiderE2E::windowTexts);
        sleep(900);
        return menu;
    }

    /** The service lines of the open chat that are not about keys. */
    private static ArrayList<String> switchLines() {
        ArrayList<String> out = new ArrayList<>();
        ui(() -> {
            ArrayList<org.telegram.ui.Cells.ChatActionCell> all = new ArrayList<>();
            if (chat() != null) {
                collect(chat().getChatListView(), org.telegram.ui.Cells.ChatActionCell.class, all);
            }
            for (org.telegram.ui.Cells.ChatActionCell c : all) {
                if (c.getSpiderLine() != null && SpiderNoCopy.isNotice(c.getMessageObject().messageOwner.message)) {
                    out.add(c.getSpiderLine().toString());
                }
            }
        });
        return out;
    }

    /** The peer's message with this switch inside. */
    private static void sayRule(Peer peer, String text, boolean on, int changed) throws Exception {
        SpiderExtras e = new SpiderExtras();
        e.noCopy = new SpiderNoCopy.Rule(on, changed);
        peer.say(PEER, text, null, e, SpiderRelayCodec.FLAG_RELAY_ONLY);
    }

    private static void noCopy(Peer peer) throws Exception {
        log("== the switch against copying");
        String theirs = "Рецепт от второго", mine = "Мой рецепт", copy = LocaleController.getString(R.string.Copy), forward = LocaleController.getString(R.string.Forward);
        String disable = LocaleController.getString(R.string.DisableSharing);
        peer.skip(PEER);
        open(PEER);
        peer.say(PEER, theirs);
        send(PEER, mine, null, null);
        await("two messages", 30000, () -> shown(theirs) != null && shown(mine) != null && shown(mine).isSent(), () -> dump(PEER));
        SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "mine is in the mailbox");
        Spidergram.Body b = item == null ? null : peer.open(PEER, item);
        check("a chat where nobody has touched it says nothing", b != null && mine.equals(b.text) && (b.extras == null || b.extras.noCopy == null), b);
        ArrayList<String> menu = menuOf(theirs, null);
        check("their message can be copied and forwarded", menu.contains(copy) && menu.contains(forward), menu);
        check("and the screen photographed", !isSecured(), null);

        ui(() -> {
            Bundle args = new Bundle();
            args.putLong("user_id", PEER);
            org.telegram.ui.ProfileActivity profile = new org.telegram.ui.ProfileActivity(args);
            profile.setPlayProfileAnimation(1); // as from the header of the chat: then the switch leads back there
            chat().presentFragment(profile);
        });
        await("the profile opens", 15000, () -> chat() == null && labelled(LocaleController.getString(R.string.AccDescrMoreOptions)) != null, SpiderE2E::windowTexts);
        sleep(1500);
        finger("the menu of the profile", labelled(LocaleController.getString(R.string.AccDescrMoreOptions)), 60);
        await("has the way to the switch", 10000, () -> written(SpidergramUi.menuTitle().toString()) != null, SpiderE2E::windowTexts);
        check("and it is there once", written(disable) == null, windowTexts());
        shot("a1-profile-menu");
        finger("the protection of the chat", written(SpidergramUi.menuTitle().toString()), 60);
        sleep(1500);
        await("no Premium is asked for, the switch is there", 15000, () -> inSight(SpiderStrings.NO_COPY) || scrolled(), SpiderE2E::windowTexts);
        sleep(900);
        await("and says what it is worth", 10000, () -> windowTexts().stream().anyMatch(t -> t.startsWith(SpiderStrings.NO_COPY_NOTE)) || scrolled(), SpiderE2E::windowTexts);
        shot("a2-screen");
        finger("the switch in the profile", written(SpiderStrings.NO_COPY), 60);
        await("nothing else is asked", 10000, () -> forbidden().equals("me -"), () -> forbidden() + " " + windowTexts());
        closeScreen(); // the protection of the chat
        closeScreen(); // the profile
        await("back in the chat there is a line about it", 15000, () -> chat() != null && switchLines().equals(Collections.singletonList(LocaleController.getString(R.string.DisableSharingActionYou))),
                () -> (chat() == null ? "no chat" : String.valueOf(switchLines())) + windowTexts());
        check("it is on", forbidden().equals("me -"), forbidden());
        item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "the other phone is told");
        b = item == null ? null : peer.open(PEER, item);
        check("with words for an older app and the switch for this one", b != null && SpiderStrings.NO_COPY_ON.equals(b.text) && b.extras != null && b.extras.noCopy != null && b.extras.noCopy.on, b == null ? null : b.text);
        check("no pictures of the screen any more", isSecured(), null);
        sleep(1200);
        openShot("a3-line");
        menu = menuOf(theirs, "a4-menu");
        check("neither Copy nor Forward", !menu.contains(copy) && !menu.contains(forward), menu);
        check("but why", menu.contains(LocaleController.getString(R.string.ForwardsRestrictedInfoUserBecauseYou)), menu);
        final MessageObject secret = shown(theirs);
        ui(() -> SendMessagesHelper.getInstance(0).sendMessage(new ArrayList<>(Collections.singletonList(secret)), GROUP, false, false, true, 0, 0));
        sleep(2500);
        check("past the buttons it is not forwarded either", find(GROUP, theirs) == null, dump(GROUP));

        // the other person as well
        final int since = now();
        sayRule(peer, SpiderStrings.NO_COPY_ON, true, since);
        await("the other person forbids it too", 30000, () -> forbidden().equals("me they") && switchLines().size() == 2, () -> forbidden() + " " + switchLines());
        check("the line has their name", switchLines().contains(LocaleController.formatString(R.string.DisableSharingActionOther, "Тимофей")), switchLines());
        ui(() -> SpidergramUi.show(chat(), PEER));
        await("the switch is on the encryption screen", 15000, () -> inSight(SpiderStrings.NO_COPY) || scrolled(), SpiderE2E::windowTexts);
        sleep(900);
        openShot("a5-encryption");
        finger("the switch", written(SpiderStrings.NO_COPY), 60);
        await("mine is off", 10000, () -> forbidden().equals("- they"), SpiderE2E::forbidden);
        item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "that is told too");
        b = item == null ? null : peer.open(PEER, item);
        check("as off", b != null && SpiderStrings.NO_COPY_OFF.equals(b.text) && b.extras != null && b.extras.noCopy != null && !b.extras.noCopy.on, b == null ? null : b.text);
        check("the screen says who still forbids it", windowTexts().stream().anyMatch(t -> t.startsWith(SpiderStrings.NO_COPY_THEIRS)), windowTexts());
        sleep(900);
        openShot("a6-encryption-theirs");
        closeScreen();
        menu = menuOf(theirs, null);
        check("still forbidden, by them", !menu.contains(copy) && !menu.contains(forward) && menu.contains(AndroidUtilities.replaceTags(LocaleController.formatString(R.string.ForwardsRestrictedInfoUserBecauseUser, "Тимофей")).toString()), menu);

        // and allows it again
        sayRule(peer, SpiderStrings.NO_COPY_OFF, false, since + 5);
        await("they allow it again", 30000, () -> forbidden().equals("- -") && !isSecured(), () -> forbidden() + " " + isSecured());
        sayRule(peer, "Старое письмо", true, since - 100);
        await("a letter from before that comes late", 30000, () -> shown("Старое письмо") != null, () -> dump(PEER));
        check("changes nothing", forbidden().equals("- -"), forbidden());
        sleep(900);
        shot("a7-allowed");
        menu = menuOf("Старое письмо", null);
        check("Copy and Forward are back", menu.contains(copy) && menu.contains(forward), menu);
        back();
        prefs().edit().putBoolean("nocopy", true).commit();
    }

    /** All of it is on the screen, clear of the bar at the bottom: a list has rows below the edge too. */
    private static boolean inSight(String text) {
        View v = written(text);
        if (v == null) {
            return false;
        }
        int[] at = new int[2];
        v.getLocationOnScreen(at);
        return at[1] > AndroidUtilities.dp(100) && at[1] + v.getHeight() < v.getRootView().getHeight() - AndroidUtilities.dp(70);
    }

    /** Brings the switch of the encryption screen into sight. */
    private static boolean scrolled() {
        ui(() -> {
            ArrayList<RecyclerListView> lists = new ArrayList<>();
            collect(LaunchActivity.getLastFragment().getFragmentView(), RecyclerListView.class, lists);
            if (!lists.isEmpty()) {
                lists.get(0).scrollBy(0, AndroidUtilities.dp(120));
            }
        });
        return false;
    }

    private static void noCopyAfterRestart() {
        if (!prefs().getBoolean("nocopy", false)) {
            return;
        }
        SpiderNoCopy.Rule mine = SpiderNoCopy.toSend(ME, PEER);
        check("the switch is remembered", mine != null && !mine.on && forbidden().equals("- -"), forbidden());
        open(PEER);
        await("and its lines are still lines", 15000, () -> {
            if (switchLines().size() >= 2) {
                return true;
            }
            ui(() -> chat().getChatListView().scrollBy(0, -AndroidUtilities.dp(250))); // longer messages may stand below them
            sleep(300);
            return false;
        }, () -> switchLines() + " " + dump(PEER));
        shot("a8-lines-restarted");
        back();
    }

    // ---- what Telegram sells: reactions, emoji, effects, looks, wallpapers, tags, folders ---------------------------------

    static final long BOT = 777888L;
    /** Somebody with a video for a picture. */
    static final long MOVING = 777010L;
    private static final long EMOJI = 7_000_000L;
    /** {@link ConnectionsManager#getConnectionState} (test branch): as if there were a connection. */
    public static volatile boolean connected;
    /** While this is on, Telegram answers like one that sells all this and has not been paid. */
    private static volatile boolean sells;
    /** What it has been asked that has to do with it. */
    private static final CopyOnWriteArrayList<String> soldAsked = new CopyOnWriteArrayList<>();
    private static final ArrayList<TLRPC.DialogFilter> serverFolders = new ArrayList<>();
    private static final java.util.concurrent.ConcurrentHashMap<Integer, TLRPC.TL_message> savedMessages = new java.util.concurrent.ConcurrentHashMap<>();
    /** The phone of {@link #PLAIN}. */
    private static SpiderCircle.Me other;
    private static int plainPts;

    private static TLRPC.TL_document emoji(int n, boolean custom, String alt) {
        TLRPC.TL_document d = sticker(n);
        d.id = EMOJI + n;
        d.video_thumbs.clear();
        d.flags &= ~2;
        if (custom) {
            d.attributes.removeIf(a -> a instanceof TLRPC.TL_documentAttributeSticker);
            TLRPC.TL_documentAttributeCustomEmoji a = new TLRPC.TL_documentAttributeCustomEmoji();
            a.alt = alt;
            TLRPC.TL_inputStickerSetID set = new TLRPC.TL_inputStickerSetID();
            set.id = 4343;
            set.access_hash = 1;
            a.stickerset = set;
            d.attributes.add(a);
        }
        return d;
    }

    private static TLRPC.TL_availableReaction reaction(String emoji, boolean premium, int n) {
        TLRPC.TL_availableReaction r = new TLRPC.TL_availableReaction();
        r.reaction = emoji;
        r.title = emoji;
        r.premium = premium;
        r.static_icon = r.appear_animation = r.select_animation = r.activate_animation = r.effect_animation = r.around_animation = r.center_icon = emoji(n, false, emoji);
        r.flags |= 2 | (premium ? 4 : 0);
        return r;
    }

    private static void sells(boolean on) throws Exception {
        sells = on;
        connected = on;
        if (!on) {
            serverFiles = null;
            return;
        }
        String[] colors = {"0.9,0.3,0.2", "0.2,0.6,0.9", "0.3,0.8,0.3", "0.9,0.7,0.1", "0.7,0.3,0.9"};
        java.util.concurrent.ConcurrentHashMap<String, byte[]> files = new java.util.concurrent.ConcurrentHashMap<>();
        for (int n = 1; n <= 30; n++) {
            files.put((EMOJI + n) + " ", gzip(lottie("e" + n, colors[n % colors.length], 180, 1 + n % 3, 60)));
        }
        serverFiles = files;
    }

    private static String nameOf(TLRPC.Reaction r) {
        return r instanceof TLRPC.TL_reactionCustomEmoji ? String.valueOf(((TLRPC.TL_reactionCustomEmoji) r).document_id - EMOJI) : r instanceof TLRPC.TL_reactionEmoji ? ((TLRPC.TL_reactionEmoji) r).emoticon : "?";
    }

    private static TLRPC.TL_message onWireOnly() {
        return new TLRPC.TL_message() {
            @Override
            protected void writeAttachPath(org.telegram.tgnet.OutputSerializedData stream) {
                // that tail is for the phone's own storage, the wire has none
            }
        };
    }

    private static int nextPts() {
        plainPts = Math.max(plainPts, MessagesStorage.getInstance(0).getLastPtsValue()) + 1;
        return plainPts;
    }

    private static TL_update.TL_updateNewMessage news(TLRPC.Message m) {
        TL_update.TL_updateNewMessage u = new TL_update.TL_updateNewMessage();
        u.message = m;
        u.pts = nextPts();
        u.pts_count = 1;
        return u;
    }

    /** What this Telegram says, as bytes on the wire; null = nothing. */
    private static TLObject sold(TLObject request) throws Exception {
        if (request instanceof TLRPC.TL_contacts_resolveUsername && "spider_test_bot".equals(((TLRPC.TL_contacts_resolveUsername) request).username)) {
            TLRPC.TL_contacts_resolvedPeer r = new TLRPC.TL_contacts_resolvedPeer();
            r.peer = new TLRPC.TL_peerUser();
            r.peer.user_id = BOT;
            TLRPC.TL_user bot = user(BOT, "Spider", null, "spider_test_bot");
            bot.flags &= ~4;
            bot.bot = true;
            bot.flags |= 16384;
            r.users.add(bot);
            return r;
        }
        if (request instanceof TLRPC.TL_messages_requestMainWebView) {
            TLRPC.TL_messages_requestMainWebView q = (TLRPC.TL_messages_requestMainWebView) request;
            soldAsked.add("proof " + q.bot.user_id);
            TLRPC.TL_webViewResultUrl r = new TLRPC.TL_webViewResultUrl();
            String init = http(new JSONObject().put("op", "test_sign").put("uid", ME).put("start", q.start_param)).getString("init");
            r.url = "https://example.org/app#tgWebAppData=" + java.net.URLEncoder.encode(init, "UTF-8") + "&tgWebAppVersion=8.0&tgWebAppPlatform=android";
            return r;
        }
        if (request instanceof TLRPC.TL_contacts_resetTopPeerRating) {
            soldAsked.add("not among the apps");
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_getCustomEmojiDocuments) {
            org.telegram.tgnet.Vector<TLRPC.Document> v = new org.telegram.tgnet.Vector<>(TLRPC.Document::TLdeserialize);
            for (long id : ((TLRPC.TL_messages_getCustomEmojiDocuments) request).document_id) {
                if (id > EMOJI && id <= EMOJI + 30) {
                    v.objects.add(emoji((int) (id - EMOJI), true, "\uD83D\uDD77"));
                }
            }
            return v;
        }
        if (request instanceof TLRPC.TL_messages_getAvailableReactions) {
            TLRPC.TL_messages_availableReactions r = new TLRPC.TL_messages_availableReactions();
            r.hash = 5;
            r.reactions.add(reaction("\uD83D\uDC4D", false, 1));
            r.reactions.add(reaction("\u2764", false, 2));
            r.reactions.add(reaction("\uD83D\uDD4A", true, 3));
            r.reactions.add(reaction("\uD83D\uDC33", true, 4));
            return r;
        }
        if (request instanceof TLRPC.TL_messages_getAvailableEffects) {
            TLRPC.TL_messages_availableEffects r = new TLRPC.TL_messages_availableEffects();
            r.hash = 6;
            for (int i = 0; i < 2; i++) {
                TLRPC.TL_availableEffect e = new TLRPC.TL_availableEffect();
                e.id = 501 + i;
                e.emoticon = i == 0 ? "\uD83D\uDD25" : "\uD83C\uDF89";
                e.premium_required = true;
                e.effect_sticker_id = EMOJI + 11 + i;
                e.effect_animation_id = EMOJI + 13 + i;
                e.flags |= 2 | 4;
                r.effects.add(e);
                r.documents.add(emoji(11 + i, false, e.emoticon));
                r.documents.add(emoji(13 + i, false, e.emoticon));
            }
            return r;
        }
        if (request instanceof TLRPC.TL_messages_sendReaction) {
            TLRPC.TL_messages_sendReaction q = (TLRPC.TL_messages_sendReaction) request;
            StringBuilder b = new StringBuilder("reaction " + q.msg_id);
            TL_update.TL_updateMessageReactions u = new TL_update.TL_updateMessageReactions();
            u.peer = new TLRPC.TL_peerUser();
            u.peer.user_id = peerIdOf(q.peer);
            u.msg_id = q.msg_id;
            u.reactions = new TLRPC.TL_messageReactions();
            for (TLRPC.Reaction r : q.reaction) {
                b.append(' ').append(nameOf(r));
                TLRPC.TL_reactionCount c = new TLRPC.TL_reactionCount();
                c.reaction = r;
                c.chosen = true;
                c.flags |= 1;
                c.count = 1;
                u.reactions.results.add(c);
            }
            soldAsked.add(b.toString());
            TLRPC.TL_updates all = new TLRPC.TL_updates();
            all.date = now();
            all.updates.add(u);
            return all;
        }
        if (request instanceof TLRPC.TL_messages_sendMessage && peerIdOf(((TLRPC.TL_messages_sendMessage) request).peer) == PLAIN) {
            TLRPC.TL_messages_sendMessage q = (TLRPC.TL_messages_sendMessage) request;
            boolean custom = false;
            for (TLRPC.MessageEntity e : q.entities) {
                custom |= e instanceof TLRPC.TL_messageEntityCustomEmoji;
            }
            soldAsked.add("message " + q.message + (custom ? " with emoji" : "") + (q.effect != 0 || (q.flags & 262144) != 0 ? " with an effect" : ""));
            TLRPC.TL_updates all = new TLRPC.TL_updates();
            all.date = now();
            TL_update.TL_updateMessageID id = new TL_update.TL_updateMessageID();
            id.random_id = q.random_id;
            id.id = ++plainId;
            all.updates.add(id);
            TLRPC.TL_message m = message(onWireOnly(), PLAIN, ME, id.id, q.message, now() + 1); // never the second in which the phone sent it
            m.out = true;
            all.updates.add(news(m));
            return all;
        }
        if (request instanceof TLRPC.TL_messages_setChatWallPaper) {
            TLRPC.TL_messages_setChatWallPaper q = (TLRPC.TL_messages_setChatWallPaper) request;
            soldAsked.add("wallpaper " + (q.for_both ? "for both" : "for me"));
            TLRPC.TL_updates all = new TLRPC.TL_updates();
            all.date = now();
            all.updates.add(news(lastWall = wall(ME, ++plainId, 0x3355aa)));
            plainPts--; // the app does not count this one, Telegram's would then ask for the difference
            return all;
        }
        if (request instanceof TL_account.updateEmojiStatus || request instanceof TL_account.updateColor) {
            soldAsked.add(request.getClass().getSimpleName());
            return null;
        }
        if (request instanceof TLRPC.TL_users_getFullUser) {
            long id = ((TLRPC.TL_users_getFullUser) request).id.user_id;
            TLRPC.User u = MessagesController.getInstance(0).getUser(id);
            if (u == null || id == BOT) {
                return null;
            }
            soldAsked.add("about " + id);
            TLRPC.TL_users_userFull r = new TLRPC.TL_users_userFull();
            TLRPC.TL_userFull full = new TLRPC.TL_userFull();
            full.id = id;
            full.settings = new TLRPC.TL_peerSettings();
            full.notify_settings = new TLRPC.TL_peerNotifySettings();
            if (id == MOVING) {
                full.profile_photo = moving();
                full.flags |= 4;
            }
            r.full_user = full;
            r.users.add(u);
            return r;
        }
        if (request instanceof TLRPC.TL_messages_getMessages) {
            TLRPC.TL_messages_messages r = new TLRPC.TL_messages_messages();
            soldAsked.add("messages " + ((TLRPC.TL_messages_getMessages) request).id);
            for (int id : ((TLRPC.TL_messages_getMessages) request).id) {
                if (savedMessages.containsKey(id)) {
                    r.messages.add(savedMessages.get(id));
                }
            }
            r.users.add(MessagesController.getInstance(0).getUser(ME));
            return r;
        }
        if (request instanceof TLRPC.TL_messages_getDialogFilters) {
            TLRPC.TL_messages_dialogFilters r = new TLRPC.TL_messages_dialogFilters();
            synchronized (serverFolders) {
                r.filters.addAll(serverFolders);
            }
            return r.filters.isEmpty() ? null : r;
        }
        if (request instanceof TLRPC.TL_messages_updateDialogFilter) {
            soldAsked.add("folder " + ((TLRPC.TL_messages_updateDialogFilter) request).id);
            return new TLRPC.TL_boolTrue();
        }
        if (request instanceof TLRPC.TL_messages_updateDialogFiltersOrder) {
            soldAsked.add("order " + ((TLRPC.TL_messages_updateDialogFiltersOrder) request).order);
            return new TLRPC.TL_boolTrue();
        }
        return null;
    }

    private static TLRPC.Photo moving() {
        TLRPC.TL_photo p = new TLRPC.TL_photo();
        p.id = 9_000_010L;
        p.access_hash = 3;
        p.file_reference = new byte[]{4};
        p.date = now() - 5000;
        p.dc_id = 4; // the emoji of dc 2 never come here and fill its queue
        TLRPC.TL_photoSize s = new TLRPC.TL_photoSize();
        s.type = "a";
        s.w = s.h = 160;
        s.size = 1000;
        p.sizes.add(s);
        TLRPC.TL_videoSize v = new TLRPC.TL_videoSize();
        v.type = "p";
        v.w = v.h = 160;
        v.size = 3000;
        p.video_sizes.add(v);
        p.flags |= 2;
        // As it comes from the wire: only there the sizes learn where their files are.
        org.telegram.tgnet.SerializedData out = new org.telegram.tgnet.SerializedData();
        p.serializeToStream(out);
        org.telegram.tgnet.SerializedData in = new org.telegram.tgnet.SerializedData(out.toByteArray());
        return TLRPC.Photo.TLdeserialize(in, in.readInt32(false), false);
    }

    /** The line about a new wallpaper of the chat with {@link #PLAIN}. */
    private static volatile TLRPC.TL_messageService lastWall;

    private static TLRPC.TL_messageService wall(long from, int id, int color) {
        TLRPC.TL_messageService m = new TLRPC.TL_messageService();
        m.id = id;
        m.date = now();
        m.peer_id = new TLRPC.TL_peerUser();
        m.peer_id.user_id = PLAIN;
        m.from_id = new TLRPC.TL_peerUser();
        m.from_id.user_id = from;
        m.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        m.out = from == ME;
        TLRPC.TL_messageActionSetChatWallPaper a = new TLRPC.TL_messageActionSetChatWallPaper();
        a.wallpaper = new TLRPC.TL_wallPaperNoFile();
        a.wallpaper.id = 0;
        a.wallpaper.flags |= 4;
        a.wallpaper.settings = new TLRPC.TL_wallPaperSettings();
        a.wallpaper.settings.background_color = color;
        a.wallpaper.settings.second_background_color = 0xffcc66;
        a.wallpaper.settings.flags |= 1 | 16;
        m.action = a;
        return m;
    }

    /** {@link #PLAIN} writes over Telegram. */
    private static MessageObject writes(String text) {
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = now();
        u.users.add(MessagesController.getInstance(0).getUser(PLAIN));
        u.updates.add(news(message(onWireOnly(), PLAIN, PLAIN, ++plainId, text, now())));
        arrives(u);
        await("«" + text + "» comes", 15000, () -> shown(text) != null, () -> dump(PLAIN));
        return shown(text);
    }

    /** What {@link #PLAIN}'s phone tells the others about this message. */
    private static void remarks(TLRPC.Message m, int kind, byte[] data) throws Exception {
        SpiderNotes.About about = SpiderNotes.of(0, m);
        SpiderNotes.Note n = new SpiderNotes.Note();
        n.author = PLAIN;
        n.device = other.device;
        n.date = now();
        n.content = about.content;
        n.kind = kind;
        n.data = data;
        byte[] d = SpiderNotes.sealLetter(Collections.singletonList(SpiderCircle.keysOf(ME, false).openingPublic), about.tag(), SpiderNotes.pack(n, about.tag(), other));
        byte[] person = SpiderCircle.personOf(PLAIN);
        http(new JSONObject().put("op", "note").put("h", SpiderControl.toHex(person)).put("dev", SpiderCircle.deviceName(other)).put("d", b64(d))
                .put("sig", b64(other.sign("spidergram/note/1", person, SpiderControl.longBytes(other.device), d))));
        SpiderCircle.wake(100);
    }

    /** What {@link #PLAIN}'s phone can read about this message: kinds of notes by this account, the last one's data in seen[0]. */
    private static String reads(TLRPC.Message m, byte[][] seen) throws Exception {
        SpiderNotes.About about = SpiderNotes.of(0, m);
        JSONArray all = http(new JSONObject().put("op", "test_notes")).getJSONArray("notes");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < all.length(); i++) {
            byte[] raw = SpiderNotes.openLetter(other, Base64.decode(all.getString(i), Base64.NO_WRAP));
            if (raw == null || !java.util.Arrays.equals(java.util.Arrays.copyOf(raw, 16), about.tag())) {
                continue;
            }
            SpiderNotes.Note n = SpiderNotes.unpack(java.util.Arrays.copyOfRange(raw, 16, raw.length));
            SpiderCircle.Me me = SpiderCircle.keysOf(ME, false);
            boolean genuine = n.author == ME && SpiderNotes.isGenuine(n, about.tag(), new SpiderCircle.Device(me.device, me.signingPublic, me.openingPublic));
            out.append(out.length() == 0 ? "" : " ").append(n.kind).append(genuine ? "" : "?");
            seen[0] = n.data;
        }
        return out.toString();
    }

    private static String reactionsOf(MessageObject o) {
        StringBuilder b = new StringBuilder();
        if (o != null && o.messageOwner.reactions != null) {
            for (TLRPC.ReactionCount c : o.messageOwner.reactions.results) {
                b.append(b.length() == 0 ? "" : " ").append(nameOf(c.reaction)).append(c.count).append(c.chosen ? "*" : "");
            }
        }
        return b.toString();
    }

    private static String emojiOf(MessageObject o) {
        StringBuilder b = new StringBuilder();
        for (TLRPC.MessageEntity e : o == null ? new ArrayList<TLRPC.MessageEntity>() : o.messageOwner.entities) {
            if (e instanceof TLRPC.TL_messageEntityCustomEmoji) {
                b.append(e.offset).append('+').append(e.length).append('=').append(((TLRPC.TL_messageEntityCustomEmoji) e).document_id - EMOJI).append(' ');
            }
        }
        return b.toString().trim();
    }

    /** What the row of reactions offers; a lock is marked with "!". */
    private static ArrayList<org.telegram.ui.Components.ReactionsContainerLayout.ReactionHolderView> offered(ArrayList<String> names) {
        ArrayList<org.telegram.ui.Components.ReactionsContainerLayout.ReactionHolderView> out = new ArrayList<>();
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                collect(root, org.telegram.ui.Components.ReactionsContainerLayout.ReactionHolderView.class, out);
            }
            for (int i = out.size() - 1; i >= 0; i--) {
                org.telegram.ui.Components.ReactionsContainerLayout.ReactionHolderView h = out.get(i);
                if (h.currentReaction == null || !h.isShown() || h.getWidth() == 0) {
                    out.remove(i);
                }
            }
            for (org.telegram.ui.Components.ReactionsContainerLayout.ReactionHolderView h : out) {
                names.add((h.currentReaction.emojicon != null ? h.currentReaction.emojicon : String.valueOf(h.currentReaction.documentId - EMOJI))
                        + (h.lockIconView != null && h.lockIconView.getVisibility() == View.VISIBLE ? "!" : ""));
            }
        });
        return out;
    }

    /** Opens the menu of this message and puts a finger on this reaction. */
    private static void reacts(MessageObject o, String emoji, String picture) {
        org.telegram.ui.Cells.ChatMessageCell cell = cellOf(o);
        if (cell == null) {
            check("on the screen: " + o.messageText, false, null);
            return;
        }
        ui(() -> {
            org.telegram.ui.Components.Bulletin b = org.telegram.ui.Components.Bulletin.getVisibleBulletin();
            if (b != null) { // it lies over the last message
                log("a word at the bottom");
                b.hide();
            }
        });
        sleep(700);
        // on the text, above the reactions that are there already
        fingerAt(cell, (cell.getBackgroundDrawableLeft() + cell.getBackgroundDrawableRight()) / 2f, Math.min(cell.getMeasuredHeight() / 2f, AndroidUtilities.dp(20)), 60);
        ArrayList<String> names = new ArrayList<>();
        await("the row of reactions has " + emoji, 10000, () -> {
            names.clear();
            offered(names);
            return names.contains(emoji);
        }, () -> names + " " + windowTexts());
        sleep(1200);
        if (picture != null) {
            shot(picture);
        }
        names.clear();
        ArrayList<org.telegram.ui.Components.ReactionsContainerLayout.ReactionHolderView> all = offered(names);
        check("nothing in it is locked", !String.valueOf(names).contains("!"), names);
        if (names.contains(emoji)) {
            finger(emoji, all.get(names.indexOf(emoji)), 60);
        }
        sleep(1500);
    }

    private static TLRPC.User userNow(long id) {
        return MessagesController.getInstance(0).getUser(id);
    }

    private static String lookOf(long id) {
        TLRPC.User u = userNow(id);
        Long status = org.telegram.messenger.UserObject.getEmojiStatusDocumentId(u);
        return "status " + (status == null ? 0 : status - EMOJI) + " name " + (u.color == null ? -1 : u.color.color) + " profile " + (u.profile_color == null ? -1 : u.profile_color.color);
    }

    private static void circle() throws Exception {
        log("== what Telegram sells");
        sells(true);
        soldAsked.clear();
        check("nobody takes part before the server takes people in", !SpiderCircle.on(0), null);
        http(new JSONObject().put("op", "test_bot"));
        ui(SpiderCircle::onAppResumed);
        await("this phone shows whose account it is and takes part", 60000, () -> SpiderCircle.on(0), () -> soldAsked);
        await("the bot does not stay among the apps", 10000, () -> soldAsked.contains("not among the apps"), () -> soldAsked);
        check("Telegram was asked once", soldAsked.indexOf("proof " + BOT) >= 0 && soldAsked.indexOf("proof " + BOT) == soldAsked.lastIndexOf("proof " + BOT), soldAsked);

        // The other one takes part as well, with a look of their own.
        other = new SpiderCircle.Me(PLAIN);
        SpiderPq.KeyPair signing = SpiderPq.ed25519Generate(), opening = SpiderPq.x25519Generate();
        other.device = 99;
        other.signing = signing.privateKey;
        other.signingPublic = signing.publicKey;
        other.opening = opening.privateKey;
        other.openingPublic = opening.publicKey;
        String init = http(new JSONObject().put("op", "test_sign").put("uid", PLAIN).put("start", SpiderCircle.startParam(other))).getString("init");
        http(new JSONObject().put("op", "join").put("init", init).put("dev", SpiderCircle.deviceName(other)).put("ed", b64(other.signingPublic)).put("x", b64(other.openingPublic)));
        SpiderLook.Look look = new SpiderLook.Look();
        look.at = now();
        look.status = EMOJI + 7;
        look.name = 5;
        look.nameIcon = EMOJI + 8;
        look.profile = 3;
        byte[] d = look.pack(), person = SpiderCircle.personOf(PLAIN);
        http(new JSONObject().put("op", "look").put("h", SpiderControl.toHex(person)).put("dev", SpiderCircle.deviceName(other)).put("d", b64(d))
                .put("sig", b64(other.sign("spidergram/look/1", person, SpiderControl.longBytes(other.device), d))));
        SpiderCircle.wake(100);
        await("the status and the colours of the other one are seen here", 90000, () -> lookOf(PLAIN).equals("status 7 name 5 profile 3"), () -> lookOf(PLAIN));
        sleep(7000);
        shot("70-status-in-list");

        reactionsAndEmoji();
        effects();
        looks();
        wallpapers();
        avatars();

        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderCircleActivity()));
        sleep(2000);
        shot("79-circle-screen");
        closeScreen();
        sells(false);
    }

    private static void reactionsAndEmoji() throws Exception {
        ui(() -> org.telegram.messenger.MediaDataController.getInstance(0).loadReactions(false, 0));
        await("the reactions Telegram knows", 20000, () -> org.telegram.messenger.MediaDataController.getInstance(0).getReactionsMap().size() == 4, () -> org.telegram.messenger.MediaDataController.getInstance(0).getReactionsMap().keySet());
        open(PLAIN);
        MessageObject first = writes("Поставь мне реакцию");
        final int id = first.getId();
        reacts(first, "\uD83D\uDD4A", "71-reactions-no-locks");
        await("a premium reaction stands under the message", 15000, () -> reactionsOf(shown("Поставь мне реакцию")).equals("\uD83D\uDD4A1*"), () -> reactionsOf(shown("Поставь мне реакцию")));
        byte[][] seen = new byte[1][];
        await("the other phone can read it", 20000, () -> reads(first.messageOwner, seen).equals("1"), () -> reads(first.messageOwner, seen));
        reacts(shown("Поставь мне реакцию"), "\uD83D\uDC4D", null);
        await("an ordinary one goes to Telegram and both stand there", 15000, () -> {
            String r = reactionsOf(shown("Поставь мне реакцию"));
            return r.contains("\uD83D\uDD4A1*") && r.contains("\uD83D\uDC4D1*");
        }, () -> reactionsOf(shown("Поставь мне реакцию")));
        check("Telegram heard only of the ordinary one", soldAsked.contains("reaction " + id + " \uD83D\uDC4D") && !String.valueOf(soldAsked).contains("\uD83D\uDD4A"), soldAsked);
        TLRPC.TL_reactionCustomEmoji custom = new TLRPC.TL_reactionCustomEmoji();
        custom.document_id = EMOJI + 9;
        remarks(first.messageOwner, SpiderNotes.REACTION, SpiderRelayCodec.packReactions(SpiderChanges.fromTelegram(new ArrayList<>(Collections.singletonList(custom)))));
        await("theirs is seen here", 60000, () -> reactionsOf(shown("Поставь мне реакцию")).contains("91"), () -> reactionsOf(shown("Поставь мне реакцию")));

        // animated emoji
        final String text = "Паук \uD83D\uDD77 бежит";
        ui(() -> {
            android.text.SpannableStringBuilder s = new android.text.SpannableStringBuilder(text);
            s.setSpan(new org.telegram.ui.Components.AnimatedEmojiSpan(EMOJI + 5, null), 5, 7, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            chat().getChatActivityEnterView().setFieldText(s);
        });
        sleep(1200);
        shot("72-emoji-in-field");
        ui(() -> chat().getChatActivityEnterView().getSendButton().performClick());
        await("a message with an animated emoji is sent", 20000, () -> shown(text) != null && shown(text).isSent() && shown(text).getId() > 0, SpiderE2E::windowTexts);
        await("it is animated here", 10000, () -> emojiOf(shown(text)).equals("5+2=5"), () -> emojiOf(shown(text)));
        check("Telegram got an ordinary one", soldAsked.contains("message " + text), soldAsked);
        await("and the other phone knows which it was", 20000, () -> reads(shown(text).messageOwner, seen).equals("2"), () -> reads(shown(text).messageOwner, seen));
        final String theirs = "А у меня \uD83D\uDD77 другой";
        MessageObject m = writes(theirs);
        TLRPC.TL_messageEntityCustomEmoji e = new TLRPC.TL_messageEntityCustomEmoji();
        e.offset = 9;
        e.length = 2;
        e.document_id = EMOJI + 6;
        remarks(m.messageOwner, SpiderNotes.EMOJI, SpiderNotes.packEmoji(theirs, new ArrayList<>(Collections.singletonList(e))));
        await("theirs is animated here", 60000, () -> emojiOf(shown(theirs)).equals("9+2=6"), () -> emojiOf(shown(theirs)));
        sleep(3000);
        shot("73-reactions-and-emoji");
    }

    private static void effects() throws Exception {
        ui(() -> MessagesController.getInstance(0).getAvailableEffects());
        await("the effects Telegram knows", 20000, () -> MessagesController.getInstance(0).getAvailableEffects() != null, () -> soldAsked);
        type("С огнём", false);
        sleep(1000);
        View send = chat().getChatActivityEnterView().getSendButton(); // wider than what is seen of it
        fingerAt(send, send.getWidth() - AndroidUtilities.dp(24), send.getHeight() / 2f, 900);
        ArrayList<String> names = new ArrayList<>();
        await("effects are offered", 10000, () -> {
            names.clear();
            return !offered(names).isEmpty();
        }, SpiderE2E::windowTexts);
        sleep(1200);
        shot("74-effects");
        names.clear();
        ArrayList<org.telegram.ui.Components.ReactionsContainerLayout.ReactionHolderView> all = offered(names);
        check("none of them is locked", !String.valueOf(names).contains("!"), names);
        if (!all.isEmpty()) {
            finger("an effect", all.get(0), 60);
        }
        sleep(2500);
        shot("75-effect-chosen");
        View[] button = new View[1];
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                ArrayList<org.telegram.ui.Components.ChatActivityEnterView.SendButton> l = new ArrayList<>();
                collect(root, org.telegram.ui.Components.ChatActivityEnterView.SendButton.class, l);
                for (View v : l) {
                    if (v.isShown() && v != chat().getChatActivityEnterView().getSendButton()) {
                        button[0] = v;
                    }
                }
            }
        });
        if (button[0] == null) {
            check("the button to send is there", false, windowTexts());
        } else {
            fingerAt(button[0], button[0].getWidth() - AndroidUtilities.dp(24), button[0].getHeight() / 2f, 60);
        }
        await("a message with an effect is sent", 20000, () -> shown("С огнём") != null && shown("С огнём").isSent() && shown("С огнём").getId() > 0, SpiderE2E::windowTexts);
        await("it has the effect here", 10000, () -> shown("С огнём").messageOwner.effect == 501 || shown("С огнём").messageOwner.effect == 502, () -> shown("С огнём").messageOwner.effect);
        check("Telegram got it without", soldAsked.contains("message С огнём"), soldAsked);
        byte[][] seen = new byte[1][];
        await("the other phone knows of the effect", 20000, () -> reads(shown("С огнём").messageOwner, seen).equals("3"), () -> reads(shown("С огнём").messageOwner, seen));
        MessageObject m = writes("С хлопушкой");
        remarks(m.messageOwner, SpiderNotes.EFFECT, SpiderControl.longBytes(502));
        await("theirs has one here", 60000, () -> shown("С хлопушкой").messageOwner.effect == 502, () -> shown("С хлопушкой").messageOwner.effect);
        shot("76-effect");
        back();
    }

    /** The status and the colours of this account. */
    private static void looks() throws Exception {
        TLRPC.TL_emojiStatus s = new TLRPC.TL_emojiStatus();
        s.document_id = EMOJI + 10;
        ui(() -> MessagesController.getInstance(0).updateEmojiStatus(s));
        ui(() -> {
            for (int i = 0; i < 2; i++) {
                TL_account.updateColor r = new TL_account.updateColor();
                r.for_profile = i == 1;
                TLRPC.TL_peerColor c = new TLRPC.TL_peerColor();
                c.color = 2 + i;
                c.flags |= 1;
                r.color = c;
                r.flags |= 4;
                ConnectionsManager.getInstance(0).sendRequest(r, null);
            }
        });
        await("my status and colours are set here", 15000, () -> lookOf(ME).equals("status 10 name 2 profile 3"), () -> lookOf(ME));
        await("and on our server", 20000, () -> {
            String l = http(new JSONObject().put("op", "who").put("ids", new JSONArray().put(SpiderControl.toHex(SpiderCircle.personOf(ME))))).getJSONArray("who").getJSONObject(0).getString("l");
            SpiderLook.Look there = SpiderLook.Look.parse(Base64.decode(l, Base64.NO_WRAP));
            return there != null && there.status == EMOJI + 10 && there.name == 2 && there.profile == 3;
        }, null);
        check("Telegram has not heard of it", !soldAsked.contains("updateEmojiStatus") && !soldAsked.contains("updateColor"), soldAsked);
        sleep(1500);
        shot("77-my-status");
        ui(() -> {
            org.telegram.ui.ActionBar.BaseFragment list = LaunchActivity.getLastFragment();
            if (list instanceof org.telegram.ui.MainTabsActivity) {
                list = ((org.telegram.ui.MainTabsActivity) list).getDialogsActivity();
            }
            if (list instanceof org.telegram.ui.DialogsActivity) {
                ((org.telegram.ui.DialogsActivity) list).showSelectStatusDialog();
            } else {
                check("the list of chats is on the screen", false, list);
            }
        });
        sleep(2500);
        shot("77-status-popup");
        ui(() -> {
            List<View> windows = android.view.inspector.WindowInspector.getGlobalWindowViews();
            check("a tap on it opens the choice", windows.size() > 1, windows);
            if (windows.size() > 1) { // the key goes to the window on top; the last one would leave the app
                View top = windows.get(windows.size() - 1);
                top.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK));
                top.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK));
            }
        });
        sleep(1500);
        android.os.Bundle args = new android.os.Bundle();
        args.putLong("user_id", PLAIN);
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new org.telegram.ui.ProfileActivity(args)));
        sleep(3500);
        shot("77-their-profile");
        closeScreen();
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new org.telegram.ui.PeerColorActivity(0)));
        sleep(3000);
        shot("77-colours");
        closeScreen();
    }

    private static void wallpapers() throws Exception {
        open(PLAIN);
        TLRPC.TL_messageService m = wall(PLAIN, ++plainId, 0xaa5533);
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = now();
        u.updates.add(news(m));
        arrives(u);
        sleep(3000);
        check("a wallpaper they have set for themselves is not mine", SpiderWalls.of(0, PLAIN) == null, null);
        remarks(m, SpiderNotes.WALLPAPER, new byte[]{SpiderWalls.FOR_BOTH});
        await("for both: it is here, too", 60000, () -> SpiderWalls.of(0, PLAIN) != null && SpiderWalls.of(0, PLAIN).settings.background_color == 0xaa5533, () -> dump(PLAIN));
        sleep(2500);
        shot("78-their-wallpaper");
        soldAsked.clear();
        sleep(1100); // the next one is from another second
        ui(() -> {
            org.telegram.ui.ActionBar.Theme.OverrideWallpaperInfo info = new org.telegram.ui.ActionBar.Theme.OverrideWallpaperInfo();
            info.color = 0x3355aa;
            info.gradientColor1 = 0xffcc66;
            info.forBoth = true;
            info.dialogId = PLAIN;
            org.telegram.messenger.ChatThemeController.getInstance(0).setWallpaperToPeer(PLAIN, null, info, null, null);
        });
        await("mine goes to Telegram as one for me", 15000, () -> soldAsked.contains("wallpaper for me") && !soldAsked.contains("wallpaper for both"), () -> soldAsked);
        byte[][] seen = new byte[1][];
        await("and the other phone hears that it is for both", 20000, () -> reads(lastWall, seen).equals("4") && seen[0][0] == SpiderWalls.FOR_BOTH, () -> reads(lastWall, seen));
        await("theirs is gone", 10000, () -> SpiderWalls.of(0, PLAIN) == null, null);
        sleep(1500);
        shot("78-my-wallpaper");
        back();
    }

    private static void avatars() throws Exception {
        TLRPC.TL_user u = user(MOVING, "Живая", "Аватарка", "moving_test");
        u.photo = new TLRPC.TL_userProfilePhoto();
        u.photo.photo_id = 9_000_010L;
        u.photo.dc_id = 4;
        u.photo.has_video = true;
        u.flags |= 32;
        TLRPC.TL_updates all = new TLRPC.TL_updates();
        all.date = now();
        all.users.add(u);
        all.updates.add(news(message(onWireOnly(), MOVING, MOVING, ++plainId, "У меня живая аватарка", now())));
        filesAsked.clear();
        soldAsked.clear();
        final int saved = org.telegram.messenger.LiteMode.getValue(true);
        // This phone counts as a slow one, on which videos do not play by themselves.
        ui(() -> org.telegram.messenger.LiteMode.toggleFlag(org.telegram.messenger.LiteMode.FLAG_AUTOPLAY_VIDEOS, true));
        arrives(all);
        await("somebody with a moving picture is in the list", 15000, () -> find(MOVING, "У меня живая аватарка") != null, () -> dump(MOVING));
        await("where the video is gets asked", 40000, () -> soldAsked.contains("about " + MOVING), () -> soldAsked);
        await("and the video is loaded", 30000, () -> String.valueOf(filesAsked).contains("9000010 p"), () -> filesAsked);
        sleep(5000);
        check("asked for once", soldAsked.indexOf("about " + MOVING) == soldAsked.lastIndexOf("about " + MOVING), soldAsked);
        shot("78-moving-avatar");
        ui(() -> org.telegram.messenger.LiteMode.setAllFlags(saved));
    }

    private static void circleAfterRestart() throws Exception {
        sells(true);
        ui(SpiderCircle::onAppResumed);
        await("this phone still takes part", 15000, () -> SpiderCircle.on(0), null);
        await("looks are still there after a restart", 20000, () -> lookOf(PLAIN).equals("status 7 name 5 profile 3") && lookOf(ME).equals("status 10 name 2 profile 3"), () -> lookOf(PLAIN) + ", " + lookOf(ME));
        open(PLAIN);
        await("so is the effect", 15000, () -> shown("С хлопушкой") != null && shown("С хлопушкой").messageOwner.effect == 502, () -> dump(PLAIN));
        await("and the emoji", 15000, () -> emojiOf(shown("А у меня \uD83D\uDD77 другой")).equals("9+2=6"), () -> emojiOf(shown("А у меня \uD83D\uDD77 другой")));
        await("and the reactions", 15000, () -> {
            String r = reactionsOf(shown("Поставь мне реакцию"));
            return r.contains("\uD83D\uDD4A1*") && r.contains("91");
        }, () -> reactionsOf(shown("Поставь мне реакцию")));
        ui(() -> SpiderCircle.setEnabled(false));
        await("whoever switches it off sees none of it", 20000, () -> !reactionsOf(shown("Поставь мне реакцию")).contains("\uD83D\uDD4A"), () -> reactionsOf(shown("Поставь мне реакцию")));
        shot("79-switched-off");
        ui(() -> SpiderCircle.setEnabled(true));
        await("and takes part again", 90000, () -> SpiderCircle.on(0), () -> soldAsked);
        back();
        sells(false);
    }

    // ---- tags in Saved Messages ----------------------------------------------------------------------------------------------

    private static void saves(String text) {
        TLRPC.TL_message m = message(onWireOnly(), ME, ME, ++plainId, text, now());
        m.out = true;
        m.saved_peer_id = new TLRPC.TL_peerUser();
        m.saved_peer_id.user_id = ME;
        m.flags |= 1 << 28;
        savedMessages.put(m.id, m);
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = now();
        u.users.add(MessagesController.getInstance(0).getUser(ME));
        u.updates.add(news(m));
        arrives(u);
        await("«" + text + "» is saved", 15000, () -> find(ME, text) != null, () -> dump(ME));
    }

    private static void tags() throws Exception {
        log("== tags");
        sells(true);
        ui(() -> org.telegram.messenger.MediaDataController.getInstance(0).loadReactions(false, 0));
        await("the reactions Telegram knows", 20000, () -> org.telegram.messenger.MediaDataController.getInstance(0).getReactionsMap().size() == 4, null);
        saves("Лабораторная по физхимии");
        saves("Рецепт пирога");
        saves("Конспект по механике");
        soldAsked.clear();
        open(ME);
        reacts(shown("Лабораторная по физхимии"), "\uD83D\uDC4D", "80-tags-panel");
        await("a tag stands under the message", 15000, () -> reactionsOf(shown("Лабораторная по физхимии")).equals("\uD83D\uDC4D1*") && shown("Лабораторная по физхимии").messageOwner.reactions.reactions_as_tags, () -> reactionsOf(shown("Лабораторная по физхимии")));
        reacts(shown("Лабораторная по физхимии"), "\u2764", null);
        await("and a second one", 15000, () -> reactionsOf(shown("Лабораторная по физхимии")).split(" ").length == 2, () -> reactionsOf(shown("Лабораторная по физхимии")));
        reacts(shown("Конспект по механике"), "\uD83D\uDC4D", null);
        await("another message with a tag", 15000, () -> reactionsOf(shown("Конспект по механике")).equals("\uD83D\uDC4D1*"), () -> reactionsOf(shown("Конспект по механике")));
        check("Telegram does not hear of tags", !String.valueOf(soldAsked).contains("reaction"), soldAsked);
        sleep(1500);
        shot("81-tags");
        ui(() -> chat().openSearchWithText(""));
        sleep(3000);
        shot("82-tags-in-search");
        ui(() -> chat().setTagFilter(org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble.VisibleReaction.fromEmojicon("\uD83D\uDC4D")));
        await("the messages with a tag are looked up by their numbers", 15000, () -> String.valueOf(soldAsked).contains("messages ["), () -> soldAsked);
        sleep(3000);
        shot("83-tag-chosen");
        ui(() -> chat().setTagFilter(null));
        sleep(1000);
        back();
        if (chat() != null) {
            back();
        }
        sells(false);
    }

    private static void tagsAfterRestart() throws Exception {
        open(ME);
        await("tags survive a restart", 15000, () -> reactionsOf(shown("Лабораторная по физхимии")).split(" ").length == 2 && reactionsOf(shown("Конспект по механике")).equals("\uD83D\uDC4D1*"),
                () -> reactionsOf(shown("Лабораторная по физхимии")) + ", " + reactionsOf(shown("Конспект по механике")));
        back();
    }

    // ---- more than ten folders -----------------------------------------------------------------------------------------------

    private static String foldersNow() {
        StringBuilder b = new StringBuilder();
        ui(() -> {
            for (MessagesController.DialogFilter f : MessagesController.getInstance(0).getDialogFilters()) {
                b.append(b.length() == 0 ? "" : " ").append(f.id).append(f.locked ? "!" : "");
            }
        });
        return b.toString();
    }

    private static void newFolder(String name) {
        ui(() -> {
            MessagesController.DialogFilter f = new MessagesController.DialogFilter();
            f.id = 2;
            while (MessagesController.getInstance(0).dialogFiltersById.get(f.id) != null) {
                f.id++;
            }
            f.id = SpiderFolders.idFor(0, f.id);
            f.name = name;
            org.telegram.ui.FilterCreateActivity.saveFilterToServer(f, MessagesController.DIALOG_FILTER_FLAG_GROUPS, name, new ArrayList<>(), false, 3, new ArrayList<>(), new ArrayList<>(),
                    new org.telegram.messenger.support.LongSparseIntArray(), true, false, true, true, false, LaunchActivity.getLastFragment(), null);
        });
        sleep(1500);
    }

    private static void folders() throws Exception {
        log("== folders");
        synchronized (serverFolders) {
            serverFolders.clear();
            serverFolders.add(new TLRPC.TL_dialogFilterDefault());
            for (int id = 2; id <= 11; id++) {
                TLRPC.TL_dialogFilter f = new TLRPC.TL_dialogFilter();
                f.id = id;
                f.groups = true;
                f.title.text = "Папка " + (id - 1);
                serverFolders.add(f);
            }
        }
        sells(true);
        ui(() -> MessagesController.getInstance(0).loadRemoteFilters(true));
        await("ten folders from Telegram", 20000, () -> foldersNow().equals("0 2 3 4 5 6 7 8 9 10 11"), SpiderE2E::foldersNow);
        soldAsked.clear();
        newFolder("Одиннадцатая");
        newFolder("Двенадцатая");
        await("two more, not locked", 10000, () -> foldersNow().equals("0 2 3 4 5 6 7 8 9 10 11 1000 1001"), SpiderE2E::foldersNow);
        check("Telegram does not hear of them", soldAsked.isEmpty(), soldAsked);
        ui(() -> MessagesController.getInstance(0).loadRemoteFilters(true));
        sleep(4000);
        check("they stay when Telegram's list comes again", foldersNow().equals("0 2 3 4 5 6 7 8 9 10 11 1000 1001"), foldersNow());
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new org.telegram.ui.FiltersSetupActivity()));
        sleep(2500);
        scrollToEnd();
        shot("84-twelve-folders");
        ui(() -> ((org.telegram.ui.FiltersSetupActivity) LaunchActivity.getLastFragment()).createFolder(LaunchActivity.instance.getActionBarLayout()));
        await("one more can be made", 10000, () -> LaunchActivity.getLastFragment() instanceof org.telegram.ui.FilterCreateActivity, () -> LaunchActivity.getLastFragment());
        closeScreen();
        closeScreen();
        // The first of ours moves to the front.
        ui(() -> {
            ArrayList<MessagesController.DialogFilter> all = MessagesController.getInstance(0).dialogFilters;
            all.add(1, all.remove(11));
            for (int i = 0; i < all.size(); i++) {
                all.get(i).order = i;
            }
            MessagesStorage.getInstance(0).saveDialogFiltersOrder();
            NotificationCenter.getInstance(0).postNotificationName(NotificationCenter.dialogFiltersUpdated);
        });
        sleep(1500);
        ui(() -> MessagesController.getInstance(0).loadRemoteFilters(true));
        sleep(4000);
        check("it keeps its place", foldersNow().equals("0 1000 2 3 4 5 6 7 8 9 10 11 1001"), foldersNow());
        shot("85-tabs");
        sells(false);
    }

    private static void foldersAfterRestart() throws Exception {
        await("all folders are there after a restart", 20000, () -> foldersNow().equals("0 1000 2 3 4 5 6 7 8 9 10 11 1001"), SpiderE2E::foldersNow);
        shot("86-tabs-restarted");
    }

    // ---- the ghost ----------------------------------------------------------------------------------------------------------

    /** What has left for Telegram that tells others something about this person. */
    private static final CopyOnWriteArrayList<String> told = new CopyOnWriteArrayList<>();
    /** While this is on, Telegram answers messages and read marks of {@link #PLAIN}. */
    private static volatile boolean telegramAnswers;
    /** {@link SpiderRelay#telegramDown} (test branch): as if Telegram could be reached. */
    static volatile boolean telegramUp;
    private static int plainId = 950, laterId;
    static final long GHOST_GROUP_ID = 1999000011L;
    static final long GHOST_GROUP = -GHOST_GROUP_ID;
    static final long GHOST_FORUM_ID = 1999000012L;
    static final long GHOST_FORUM = -GHOST_FORUM_ID;

    private static void note(TLObject request) {
        String s = null;
        if (request instanceof TLRPC.TL_messages_readHistory) {
            s = "read " + peerIdOf(((TLRPC.TL_messages_readHistory) request).peer) + " " + ((TLRPC.TL_messages_readHistory) request).max_id;
        } else if (request instanceof TLRPC.TL_channels_readHistory) {
            s = "read " + -((TLRPC.TL_channels_readHistory) request).channel.channel_id + " " + ((TLRPC.TL_channels_readHistory) request).max_id;
        } else if (request instanceof TLRPC.TL_messages_readDiscussion) {
            s = "read topic " + ((TLRPC.TL_messages_readDiscussion) request).msg_id + " " + ((TLRPC.TL_messages_readDiscussion) request).read_max_id;
        } else if (request instanceof TLRPC.TL_messages_readMessageContents || request instanceof TLRPC.TL_channels_readMessageContents) {
            s = "listened";
        } else if (request instanceof TLRPC.TL_messages_readMentions) {
            s = "mentions " + peerIdOf(((TLRPC.TL_messages_readMentions) request).peer);
        } else if (request instanceof TLRPC.TL_messages_setTyping) {
            s = "typing " + peerIdOf(((TLRPC.TL_messages_setTyping) request).peer);
        } else if (request instanceof TLRPC.TL_messages_reportReadMetrics) {
            s = "metrics";
        } else if (request instanceof TLRPC.TL_messages_saveGif) {
            gifsTold.add(((TLRPC.TL_messages_saveGif) request).id.id);
        } else if (request instanceof TL_account.updateStatus) {
            s = ((TL_account.updateStatus) request).offline ? "offline" : "online";
        } else if (request instanceof TLRPC.TL_messages_sendMessage && peerIdOf(((TLRPC.TL_messages_sendMessage) request).peer) == PLAIN) {
            int date = ((TLRPC.TL_messages_sendMessage) request).schedule_date;
            s = date == 0 ? "message" : "message in " + (date - now());
        }
        if (s != null) {
            told.add(s);
        }
    }

    /** Everything that was told, without the word that nobody is here. */
    private static ArrayList<String> secretsOut() {
        ArrayList<String> out = new ArrayList<>(told);
        out.removeIf(s -> s.equals("offline"));
        return out;
    }

    private static TLObject answerPlain(TLObject request) {
        if (request instanceof TLRPC.TL_messages_readHistory && peerIdOf(((TLRPC.TL_messages_readHistory) request).peer) == PLAIN) {
            onWire(request);
            TLRPC.TL_messages_affectedMessages a = new TLRPC.TL_messages_affectedMessages();
            a.pts = MessagesStorage.getInstance(0).getLastPtsValue();
            return a;
        }
        if (!(request instanceof TLRPC.TL_messages_sendMessage) || peerIdOf(((TLRPC.TL_messages_sendMessage) request).peer) != PLAIN) {
            return null;
        }
        onWire(request);
        TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = now();
        TL_update.TL_updateMessageID id = new TL_update.TL_updateMessageID();
        id.random_id = r.random_id;
        u.updates.add(id);
        if (r.schedule_date != 0) {
            id.id = ++laterId;
            TL_update.TL_updateNewScheduledMessage n = new TL_update.TL_updateNewScheduledMessage();
            n.message = message(PLAIN, ME, id.id, r.message, r.schedule_date);
            u.updates.add(n);
        } else {
            id.id = ++plainId;
            TL_update.TL_updateNewMessage n = new TL_update.TL_updateNewMessage();
            n.message = message(PLAIN, ME, id.id, r.message, now());
            n.pts = MessagesStorage.getInstance(0).getLastPtsValue() + 1;
            n.pts_count = 1;
            u.updates.add(n);
        }
        return u;
    }

    private static int unread(long dialogId) {
        TLRPC.Dialog d = MessagesController.getInstance(0).dialogs_dict.get(dialogId);
        return d == null ? -1 : d.unread_count;
    }

    /** The other person writes over Telegram; returns the number of the message. */
    private static int plainMessage(String text) {
        int id = ++plainId;
        TL_update.TL_updateNewMessage u = new TL_update.TL_updateNewMessage();
        u.message = fromTelegram(PLAIN, PLAIN, id, text, now());
        u.pts = MessagesStorage.getInstance(0).getLastPtsValue() + 1;
        u.pts_count = 1;
        SpiderRelay.apply(0, new ArrayList<>(Collections.singletonList(u)));
        await("«" + text + "» comes", 15000, () -> find(PLAIN, text) != null, () -> dump(PLAIN));
        return id;
    }

    /** Something on the screen with this description for the blind. */
    private static View labelled(String description) {
        View[] out = new View[1];
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                ArrayList<View> all = new ArrayList<>();
                collect(root, View.class, all);
                for (View v : all) {
                    if (v.getContentDescription() != null && description.contentEquals(v.getContentDescription()) && v.isShown() && v.getWidth() > 0) {
                        out[0] = v;
                    }
                }
            }
        });
        return out[0];
    }

    /** These words on the screen. */
    private static View written(String text) {
        View[] out = new View[1];
        ui(() -> {
            for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                ArrayList<View> all = new ArrayList<>();
                collect(root, View.class, all);
                for (View v : all) {
                    CharSequence s = v instanceof TextView ? ((TextView) v).getText() : v instanceof SimpleTextView ? ((SimpleTextView) v).getText() : null;
                    if (s != null && text.contentEquals(s) && v.isShown() && v.getWidth() > 0) {
                        out[0] = v;
                    }
                }
            }
        });
        return out[0];
    }

    /** A finger on the middle of it, for so long. */
    private static void finger(String what, View v, long ms) {
        if (v == null) {
            check("on the screen: " + what, false, windowTexts());
            return;
        }
        final float[] xy = new float[2];
        final View[] root = new View[1];
        final long at = android.os.SystemClock.uptimeMillis();
        ui(() -> {
            int[] p = new int[2];
            v.getLocationInWindow(p);
            xy[0] = p[0] + v.getWidth() / 2f;
            xy[1] = p[1] + v.getHeight() / 2f;
            root[0] = v.getRootView();
            root[0].dispatchTouchEvent(android.view.MotionEvent.obtain(at, at, android.view.MotionEvent.ACTION_DOWN, xy[0], xy[1], 0));
        });
        sleep(ms);
        ui(() -> root[0].dispatchTouchEvent(android.view.MotionEvent.obtain(at, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, xy[0], xy[1], 0)));
    }

    private static void closeScreen() {
        final org.telegram.ui.ActionBar.BaseFragment now = LaunchActivity.getLastFragment();
        for (int i = 0; i < 3 && LaunchActivity.getLastFragment() == now; i++) { // it does not hear while another one still moves in
            ui(now::finishFragment);
            sleep(1200);
        }
    }

    private static void scrollToEnd() {
        ui(() -> {
            ArrayList<RecyclerListView> lists = new ArrayList<>();
            collect(LaunchActivity.getLastFragment().getFragmentView(), RecyclerListView.class, lists);
            if (!lists.isEmpty() && lists.get(0).getAdapter() != null) {
                lists.get(0).scrollToPosition(lists.get(0).getAdapter().getItemCount() - 1);
            }
        });
        sleep(500);
    }

    /** How often this was asked of the mailbox server. */
    private static int asked(String op) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(SpiderRelay.URL).openConnection();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (InputStream in = c.getInputStream()) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) {
                buf.write(b, 0, n);
            }
        }
        return new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8)).getJSONObject("ops").optInt(op);
    }

    private static void ghost(Peer peer) throws Exception {
        log("== the ghost");
        telegramAnswers = true;
        // My own key that waits for a connection is the last message of the group: no ciphertext in the list.
        ui(() -> SpiderAuto.rotate(0, GROUP));
        await("my key is the last message of the group", 15000, () -> {
            ArrayList<MessageObject> last = MessagesController.getInstance(0).dialogMessage.get(GROUP);
            return last != null && !last.isEmpty() && last.get(0).getId() < 0 && SpiderControl.isValidControl(last.get(0).messageOwner.message);
        }, () -> dump(GROUP));
        ui(() -> {
            TLRPC.User u = MessagesController.getInstance(0).getUser(PLAIN);
            u.status = new TLRPC.TL_userStatusOnline(); // typing is only told to people who are there
            u.status.expires = now() + 3600;
        });
        check("the ghost is off at first", !SpiderGhost.isOn() && labelled(SpiderStrings.GHOST_DESC_OFF) != null, null);
        shot("60-ghost-off");

        // without it everything is told, so the watch works
        told.clear();
        final int one = plainMessage("Без призрака");
        open(PLAIN);
        await("without the ghost reading is told", 15000, () -> told.contains("read " + PLAIN + " " + one), () -> told);
        ui(() -> MessagesController.getInstance(0).sendTyping(PLAIN, 0, 0, 0));
        await("and typing", 5000, () -> told.contains("typing " + PLAIN), () -> told);
        back();

        told.clear();
        finger("the ghost", labelled(SpiderStrings.GHOST_DESC_OFF), 60);
        await("one tap switches it on", 5000, () -> SpiderGhost.isOn() && labelled(SpiderStrings.GHOST_DESC_ON) != null, SpiderE2E::windowTexts);
        await("a hint says what is hidden", 5000, () -> windowTexts().contains(SpidergramUi.ghostText(SpiderGhost.ALL)) && windowTexts().contains(SpiderStrings.GHOST_SET_UP), SpiderE2E::windowTexts);
        shot("61-ghost-on");
        await("Telegram hears that nobody is here", 10000, () -> told.contains("offline"), () -> told);

        told.clear();
        plainMessage("Призрак это читает");
        final int three = plainMessage("И это тоже");
        await("two unread", 10000, () -> unread(PLAIN) == 2, () -> unread(PLAIN));
        open(PLAIN);
        await("they are read here", 15000, () -> unread(PLAIN) == 0, () -> unread(PLAIN));
        ui(() -> MessagesController.getInstance(0).sendTyping(PLAIN, 0, 0, 0));
        sleep(7000); // a read mark goes out after five seconds
        check("and nobody is told", secretsOut().isEmpty() && SpiderGhost.hasSecrets(0, PLAIN, 0), told);

        ui(() -> chat().getHeaderItem().toggleSubMenu());
        sleep(1200);
        ArrayList<String> menu = windowTexts();
        check("the menu offers to tell it and to leave the chat out", menu.contains(SpiderStrings.GHOST_TELL) && menu.contains(SpiderStrings.GHOST_SHOW_HERE), menu);
        shot("62-ghost-menu");
        finger(SpiderStrings.GHOST_TELL, written(SpiderStrings.GHOST_TELL), 60);
        await("then the read mark goes out", 10000, () -> told.contains("read " + PLAIN + " " + three), () -> told);
        check("and a hint says so", windowTexts().contains(SpiderStrings.GHOST_TOLD), windowTexts());
        shot("63-ghost-told");
        await("nothing is held back any more", 5000, () -> !SpiderGhost.hasSecrets(0, PLAIN, 0), null);
        await("reading shows a person online for a moment, so Telegram hears again that nobody is here", 5000, () -> told.lastIndexOf("offline") > told.indexOf("read " + PLAIN + " " + three), () -> told);

        told.clear();
        final int four = plainMessage("Вопрос призраку");
        await("read here at once, the chat is open", 15000, () -> unread(PLAIN) == 0 && SpiderGhost.hasSecrets(0, PLAIN, 0), () -> unread(PLAIN));
        sleep(6000);
        check("nobody knows", secretsOut().isEmpty(), told);
        type("Ответ призрака", true);
        await("an answer is sent", 15000, () -> shown("Ответ призрака") != null && shown("Ответ призрака").isSent(), () -> dump(PLAIN));
        await("it tells that everything before it was read", 10000, () -> told.contains("read " + PLAIN + " " + four), () -> told);
        await("and Telegram hears that nobody is here", 5000, () -> told.lastIndexOf("offline") > told.indexOf("message"), () -> told);
        back();

        ghostInMailbox(peer);
        ghostSettings();
        ghostLater();
        ghostCounts();

        // the last thing before the restart: something is held back
        told.clear();
        plainMessage("Прочитано тайно перед перезапуском");
        open(PLAIN);
        await("read before the restart", 15000, () -> unread(PLAIN) == 0, () -> unread(PLAIN));
        sleep(6000);
        check("nobody knows it either", secretsOut().isEmpty(), told);
        back();
        prefs().edit().putInt("ghost", plainId).commit();
        telegramAnswers = false;
    }

    /** The same over the backup channel. */
    private static void ghostInMailbox(Peer peer) throws Exception {
        while (peer.next(PEER, SpiderRelayCodec.TYPE_READ) != null) {
            log("an older read mark of the backup channel");
        }
        peer.say(PEER, "Призрак читает и ящик");
        SpiderRelay.wake();
        await("a message in the mailbox", 60000, () -> SpiderRelay.unreadCount(0, PEER, 0) == 1, () -> SpiderRelay.unreadCount(0, PEER, 0));
        final int lives = asked("live");
        open(PEER);
        ui(() -> chat().scrollToLastMessage(false, false)); // an earlier stage may have left the chat scrolled up, and it opens there
        await("it is read here", 20000, () -> SpiderRelay.unreadCount(0, PEER, 0) == 0, () -> SpiderRelay.unreadCount(0, PEER, 0));
        final String voice = SpiderRelayCodec.wireId(postVoice(peer));
        SpiderRelay.wake();
        MessageObject[] got = new MessageObject[1];
        await("and a voice message", 30000, () -> {
            for (MessageObject o : new ArrayList<>(chat().messages)) {
                if (o != null && o.isVoice() && o.isContentUnread()) {
                    got[0] = o;
                }
            }
            return got[0] != null;
        }, () -> dump(PEER));
        ui(() -> MessagesController.getInstance(0).markMessageContentAsRead(got[0]));
        ui(() -> MessagesController.getInstance(0).sendTyping(PEER, 0, 0, 0));
        sleep(6000);
        check("it is listened to here", got[0] != null && !got[0].isContentUnread(), null);
        SpiderRelayCodec.Item early = peer.next(PEER, SpiderRelayCodec.TYPE_READ);
        check("the sender is told nothing of it", early == null, early == null ? null : early.flags);
        check("nor that somebody types or has the chat open", asked("live") == lives, asked("live") + " instead of " + lives);
        send(PEER, "Ответ призрака в ящик", null, null);
        boolean[] what = new boolean[2];
        await("an answer tells both: read and listened to", 30000, () -> {
            for (SpiderRelayCodec.Item item = peer.next(PEER, SpiderRelayCodec.TYPE_READ); item != null; item = peer.next(PEER, SpiderRelayCodec.TYPE_READ)) {
                if ((item.flags & SpiderRelayCodec.FLAG_CONTENT) == 0) {
                    what[0] = true;
                } else {
                    what[1] |= SpiderControl.toHex(item.envelope).contains(voice);
                }
            }
            return what[0] && what[1];
        }, () -> what[0] + " " + what[1]);
        back();
    }

    /** The settings, by finger. */
    private static void ghostSettings() throws Exception {
        finger("the ghost", labelled(SpiderStrings.GHOST_DESC_ON), 900);
        await("a long tap opens the settings", 10000, () -> LaunchActivity.getLastFragment() instanceof SpiderGhostActivity, LaunchActivity::getLastFragment);
        check("and does not switch the ghost", SpiderGhost.isOn(), null);
        sleep(1000);
        ArrayList<String> rows = windowTexts();
        check("all switches are there", rows.contains(SpiderStrings.GHOST_HIDE_READ) && rows.contains(SpiderStrings.GHOST_HIDE_ONLINE) && rows.contains(SpiderStrings.GHOST_HIDE_TYPING) && rows.contains(SpiderStrings.GHOST_HIDE_STORIES)
                && rows.contains(SpiderStrings.GHOST_ANSWER), rows);
        shot("64-ghost-settings");
        finger(SpiderStrings.GHOST_HIDE_TYPING, written(SpiderStrings.GHOST_HIDE_TYPING), 60);
        await("a tap on a switch works", 5000, () -> SpiderGhost.parts() == (SpiderGhost.ALL & ~SpiderGhost.TYPING), SpiderGhost::parts);
        sleep(900); // Telegram's lists take no tap while a row is being redrawn
        finger(SpiderStrings.GHOST_HIDE_TYPING, written(SpiderStrings.GHOST_HIDE_TYPING), 60);
        await("and back", 5000, () -> SpiderGhost.parts() == SpiderGhost.ALL, SpiderGhost::parts);
        scrollToEnd();
        shot("65-ghost-settings-end");
        finger(SpiderStrings.GHOST_OPEN_ADD, written(SpiderStrings.GHOST_OPEN_ADD), 60);
        await("chats to choose from", 10000, () -> LaunchActivity.getLastFragment() instanceof org.telegram.ui.UsersSelectActivity, LaunchActivity::getLastFragment);
        sleep(1200);
        shot("66-ghost-pick");
        final TLRPC.Dialog top = MessagesController.getInstance(0).getAllDialogs().get(0);
        final String first = org.telegram.messenger.DialogObject.getName(0, top.id);
        check("the first chat is there too", written(first) != null, first + ": " + windowTexts());
        finger("the other person", written("Обычный Собеседник"), 60);
        sleep(800);
        finger("the button that ends it", labelled(LocaleController.getString(R.string.Next)), 60);
        await("the chosen chat is left out", 10000, () -> SpiderGhost.isOpen(0, PLAIN) && LaunchActivity.getLastFragment() instanceof SpiderGhostActivity, () -> SpiderGhost.openChats(0));
        sleep(800);
        scrollToEnd();
        check("and is in the list", written("Обычный Собеседник") != null, windowTexts());
        shot("67-ghost-exception");
        closeScreen();
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new org.telegram.ui.PrivacySettingsActivity()));
        sleep(2500);
        check("Telegram's privacy settings have the row", written(SpiderStrings.GHOST) != null, windowTexts());
        shot("68-ghost-privacy");
        finger(SpiderStrings.GHOST, written(SpiderStrings.GHOST), 60);
        await("it opens the same settings", 10000, () -> LaunchActivity.getLastFragment() instanceof SpiderGhostActivity, LaunchActivity::getLastFragment);
        sleep(800);
        closeScreen();
        closeScreen();

        told.clear();
        final int five = plainMessage("Здесь призрак не действует");
        open(PLAIN);
        await("in a chat that is left out reading is told", 15000, () -> told.contains("read " + PLAIN + " " + five), () -> told);
        ui(() -> {
            MessagesController.getInstance(0).cancelTyping(0, PLAIN, 0);
            MessagesController.getInstance(0).sendTyping(PLAIN, 0, 0, 0);
        });
        await("typing too", 5000, () -> told.contains("typing " + PLAIN), () -> told);
        check("but not that somebody is online", !told.contains("online"), told);
        ui(() -> chat().getHeaderItem().toggleSubMenu());
        sleep(1200);
        shot("69-ghost-menu-open");
        finger(SpiderStrings.GHOST_HIDE_HERE, written(SpiderStrings.GHOST_HIDE_HERE), 60);
        await("the menu takes it back", 5000, () -> !SpiderGhost.isOpen(0, PLAIN), () -> SpiderGhost.openChats(0));
        await("and says so", 5000, () -> windowTexts().contains(SpiderStrings.GHOST_HIDDEN_HERE), SpiderE2E::windowTexts);
        back();
    }

    /** A message is sent as one for later, so that nobody sees its author online. */
    private static void ghostLater() throws Exception {
        SpiderGhost.setUnnoticed(true);
        told.clear();
        plainMessage("Ответь мне незаметно");
        open(PLAIN);
        await("the question is read", 15000, () -> unread(PLAIN) == 0, () -> unread(PLAIN));
        telegramUp = true;
        final String text = "Незаметный ответ";
        type(text, true);
        await("the message goes to Telegram for twelve seconds later", 15000, () -> told.contains("message in 12") || told.contains("message in 11"), () -> told);
        await("a hint says so", 5000, () -> windowTexts().contains(SpiderStrings.GHOST_PUT_OFF), SpiderE2E::windowTexts);
        telegramUp = false;
        check("the chat stays open, not the list of scheduled messages", chat() != null && !chat().isInScheduleMode(), LaunchActivity.getLastFragment());
        shot("70-ghost-later");
        CharSequence left = chat().getChatActivityEnterView().getFieldText();
        check("the field is free", left == null || left.length() == 0, left);
        sleep(2000);
        check("read marks are not told by it", told.stream().noneMatch(s -> s.startsWith("read")), told);

        // then Telegram sends it
        TL_update.TL_updateDeleteScheduledMessages gone = new TL_update.TL_updateDeleteScheduledMessages();
        gone.flags |= 1;
        gone.peer = new TLRPC.TL_peerUser();
        gone.peer.user_id = PLAIN;
        gone.messages.add(laterId);
        gone.sent_messages.add(++plainId);
        TL_update.TL_updateNewMessage u = new TL_update.TL_updateNewMessage();
        u.message = fromTelegram(PLAIN, ME, plainId, text, now());
        u.message.from_scheduled = true;
        u.pts = MessagesStorage.getInstance(0).getLastPtsValue() + 1;
        u.pts_count = 1;
        ArrayList<TLRPC.Update> list = new ArrayList<>();
        list.add(gone);
        list.add(u);
        SpiderRelay.apply(0, list);
        await("then it is in the chat", 15000, () -> shown(text) != null && shown(text).getId() == plainId && shown(text).isSent(), () -> dump(PLAIN));
        shot("71-ghost-later-sent");
        SpiderGhost.setUnnoticed(false);
        back();
    }

    private static TLRPC.TL_dialog dialogOfServer(long dialogId, int readUpTo, int top, int unread) {
        TLRPC.TL_dialog raw = new TLRPC.TL_dialog();
        raw.flags |= 1;
        raw.peer = new TLRPC.TL_peerChannel();
        raw.peer.channel_id = -dialogId;
        raw.top_message = top;
        raw.read_inbox_max_id = readUpTo;
        raw.read_outbox_max_id = readUpTo;
        raw.unread_count = unread;
        raw.pts = 50;
        raw.notify_settings = new TLRPC.TL_peerNotifySettings();
        SerializedData out = new SerializedData();
        raw.serializeToStream(out);
        SerializedData in = new SerializedData(out.toByteArray());
        int before = Spidergram.pushAccount(0);
        try {
            return (TLRPC.TL_dialog) TLRPC.Dialog.TLdeserialize(in, in.readInt32(false), false);
        } finally {
            Spidergram.popAccount(before);
        }
    }

    /** Telegram's totals after a long absence count what was read secretly; the app takes it off. */
    private static void ghostCounts() throws Exception {
        final MessagesStorage storage = MessagesStorage.getInstance(0);
        final MessagesController controller = MessagesController.getInstance(0);
        TLRPC.TL_channel c = group(), f = forum();
        c.id = GHOST_GROUP_ID;
        c.title = "Группа с призраком";
        f.id = GHOST_FORUM_ID;
        f.title = "Темы с призраком";
        ArrayList<TLRPC.Chat> chats = new ArrayList<>();
        chats.add(c);
        chats.add(f);
        storage.putUsersAndChats(null, chats, true, true);
        ui(() -> controller.putChats(chats, false));
        for (int i = 1; i <= 5; i++) {
            deliverChannelMessage(GHOST_GROUP, fromTelegram(GHOST_GROUP, PEER, 100 + i, "Сообщение группы " + i, now() - 60 + i));
        }
        await("five unread in another group", 15000, () -> unread(GHOST_GROUP) == 5, () -> unread(GHOST_GROUP));
        open(GHOST_GROUP);
        await("read there", 15000, () -> unread(GHOST_GROUP) == 0, () -> unread(GHOST_GROUP));
        back();
        sleep(5000);
        check("secretly", SpiderGhost.hasSecrets(0, GHOST_GROUP, 0), told);
        // The phone was away, the group went on: eight more, three of them deleted since.
        TLRPC.TL_updates_channelDifferenceTooLong d = new TLRPC.TL_updates_channelDifferenceTooLong();
        d.dialog = dialogOfServer(GHOST_GROUP, 100, 113, 10);
        check("a guess at first", d.dialog.unread_count == 6 && d.dialog.read_inbox_max_id == 105, d.dialog.unread_count + " " + d.dialog.read_inbox_max_id);
        d.messages.add(fromTelegram(GHOST_GROUP, PEER, 113, "Последнее в группе", now()));
        d.chats.add(c);
        d.users.add(controller.getUser(PEER));
        storage.overwriteChannel(GHOST_GROUP_ID, d, 0, null);
        final String row = "SELECT unread_count, inbox_max, last_mid FROM dialogs WHERE did = " + GHOST_GROUP;
        await("the exact number follows", 15000, () -> " [5 105 113]".equals(rows(row, 3)), () -> rows(row, 3));
        await("also in the list", 5000, () -> unread(GHOST_GROUP) == 5, () -> unread(GHOST_GROUP));

        // the same in a topic
        TLRPC.TL_forumTopic t = topic(5, "Тема с призраком");
        t.peer.channel_id = GHOST_FORUM_ID;
        t.topicStartMessage.dialog_id = GHOST_FORUM;
        t.top_message = 200;
        t.read_inbox_max_id = 200;
        t.read_outbox_max_id = 200;
        storage.saveTopics(GHOST_FORUM, new ArrayList<>(Collections.singletonList(t)), false, true, now());
        org.telegram.messenger.TopicsController topics = controller.getTopicsController();
        ui(() -> topics.loadTopics(GHOST_FORUM_ID, true, org.telegram.messenger.TopicsController.LOAD_TYPE_PRELOAD));
        await("a chat with a topic", 15000, () -> topics.findTopic(GHOST_FORUM_ID, 5) != null, null);
        for (int i = 1; i <= 5; i++) {
            deliverChannelMessage(GHOST_FORUM, fromTelegramInTopic(GHOST_FORUM, PEER, 200 + i, 5, "Сообщение темы " + i, now() - 60 + i));
        }
        await("five unread in it", 15000, () -> topics.findTopic(GHOST_FORUM_ID, 5).unread_count == 5, () -> topics.findTopic(GHOST_FORUM_ID, 5).unread_count);
        ui(() -> org.telegram.ui.Components.Forum.ForumUtilities.openTopic(LaunchActivity.getLastFragment(), GHOST_FORUM_ID, topics.findTopic(GHOST_FORUM_ID, 5), 0));
        await("read in the topic", 30000, () -> chat() != null && chat().getTopicId() == 5 && topics.findTopic(GHOST_FORUM_ID, 5).unread_count == 0, () -> LaunchActivity.getLastFragment() + " " + topics.findTopic(GHOST_FORUM_ID, 5).unread_count);
        sleep(5000);
        back();
        check("secretly too", SpiderGhost.hasSecrets(0, GHOST_FORUM, 5) && secretsOut().stream().noneMatch(s -> s.startsWith("read topic")), told);
        TLRPC.TL_forumTopic raw = topic(5, "Тема с призраком");
        raw.peer.channel_id = GHOST_FORUM_ID;
        raw.top_message = 213;
        raw.read_inbox_max_id = 200;
        raw.read_outbox_max_id = 200;
        raw.unread_count = 10;
        SerializedData out = new SerializedData();
        raw.serializeToStream(out);
        SerializedData in = new SerializedData(out.toByteArray());
        int before = Spidergram.pushAccount(0);
        TLRPC.TL_forumTopic said;
        try {
            said = TLRPC.TL_forumTopic.TLdeserialize(in, in.readInt32(false), false);
        } finally {
            Spidergram.popAccount(before);
        }
        check("a guess in the topic", said.unread_count == 6 && said.read_inbox_max_id == 205, said.unread_count + " " + said.read_inbox_max_id);
        said.topicStartMessage = t.topicStartMessage;
        storage.saveTopics(GHOST_FORUM, new ArrayList<>(Collections.singletonList(said)), false, true, now());
        final String topicRow = "SELECT unread_count, max_read_id, top_message FROM topics WHERE did = " + GHOST_FORUM + " AND topic_id = 5";
        await("the exact number of the topic", 15000, () -> " [5 205 213]".equals(rows(topicRow, 3)), () -> rows(topicRow, 3));
        await("and in the list of topics", 5000, () -> topics.findTopic(GHOST_FORUM_ID, 5).unread_count == 5, () -> topics.findTopic(GHOST_FORUM_ID, 5).unread_count);
        shot("72-ghost-counts");
        // all read, the badge of the later stages counts other things
        ui(() -> {
            controller.markDialogAsRead(GHOST_GROUP, 113, 113, now(), false, 0, 5, true, 0);
            controller.markDialogAsRead(GHOST_FORUM, 213, 213, now(), false, 5, 5, true, 0);
            storage.updateRepliesMaxReadId(GHOST_FORUM_ID, 5, 213, 0, true);
        });
        await("read again", 10000, () -> unread(GHOST_GROUP) == 0 && topics.findTopic(GHOST_FORUM_ID, 5).unread_count == 0, () -> unread(GHOST_GROUP) + " " + topics.findTopic(GHOST_FORUM_ID, 5).unread_count);
        sleep(1000);
    }

    private static void ghostAfterRestart() {
        final int last = prefs().getInt("ghost", 0);
        check("the ghost is still on after a restart", SpiderGhost.isOn() && labelled(SpiderStrings.GHOST_DESC_ON) != null, null);
        check("what was held back is not forgotten", SpiderGhost.hasSecrets(0, PLAIN, 0), null);
        check("and stays read here", unread(PLAIN) == 0, unread(PLAIN));
        // What another stage could not send to this chat goes out again now, as it does in Telegram.
        check("nothing was told at the start", secretsOut().stream().allMatch("message"::equals), told);
        finger("the ghost", labelled(SpiderStrings.GHOST_DESC_ON), 60);
        await("a tap switches it off", 5000, () -> !SpiderGhost.isOn() && windowTexts().contains(SpiderStrings.GHOST_OFF), SpiderE2E::windowTexts);
        shot("73-ghost-off-again");
        check("this alone tells nothing", secretsOut().stream().noneMatch(s -> s.startsWith("read")), told);
        open(PLAIN);
        await("opening the chat without the ghost does", 15000, () -> told.contains("read " + PLAIN + " " + last), () -> last + ": " + told);
        back();
    }

    private static void lastOne(Peer peer) throws Exception {
        peer.topic = 0;
        peer.say(GROUP, "Останется непрочитанным после перезапуска");
        SpiderRelay.wake();
        await("one more unread", 60000, () -> {
            SpiderRelay.wake();
            sleep(1500);
            return SpiderRelay.unreadCount(0, GROUP, 0) == 1;
        }, () -> SpiderRelay.unreadCount(0, GROUP, 0));
        sleep(4000); // the state is written a little later
    }

    /** Messages of Telegram and of the mailbox in one chat, read in two steps. */
    private static void partly(Peer peer) throws Exception {
        ArrayList<TLRPC.Update> list = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            TL_update.TL_updateNewMessage u = new TL_update.TL_updateNewMessage();
            u.message = fromTelegram(PEER, PEER, 700 + i, "Обычное сообщение " + i, now() - 10 + i);
            u.pts = MessagesStorage.getInstance(0).getLastPtsValue() + 1 + i;
            u.pts_count = 1;
            list.add(u);
        }
        SpiderRelay.apply(0, list);
        java.util.concurrent.Callable<String> state = () -> {
            TLRPC.Dialog d = MessagesController.getInstance(0).dialogs_dict.get(PEER);
            return d.unread_count + " on Telegram, " + SpiderRelay.unreadCount(0, PEER, 0) + " in the mailbox, last " + d.top_message + ", read up to " + MessagesController.getInstance(0).dialogs_read_inbox_max.get(PEER);
        };
        await("five unread of Telegram", 20000, () -> MessagesController.getInstance(0).dialogs_dict.get(PEER).unread_count == 5, state::call);
        peer.say(PEER, "А последнее из ящика");
        SpiderRelay.wake();
        await("and one of the mailbox, the last", 60000, () -> {
            SpiderRelay.wake();
            sleep(1000);
            return SpiderRelay.unreadCount(0, PEER, 0) == 1 && MessagesController.getInstance(0).dialogs_dict.get(PEER).top_message < 0;
        }, state::call);
        counts("before reading three");
        log("  rows" + rows("SELECT mid, read_state, out FROM messages_v2 WHERE uid = " + PEER + " AND mid > 0 ORDER BY mid", 3));
        ui(() -> MessagesController.getInstance(0).markDialogAsRead(PEER, 702, 702, now(), false, 0, 3, true, 0));
        counts("right after it");
        sleep(1500);
        counts("a little later");
        await("three of them are read", 10000, () -> MessagesController.getInstance(0).dialogs_dict.get(PEER).unread_count == 2 && SpiderRelay.unreadCount(0, PEER, 0) == 1, state::call);
        ui(() -> MessagesController.getInstance(0).markDialogAsRead(PEER, 704, 704, now(), false, 0, 2, true, 0));
        sleep(1500);
        await("and the rest", 10000, () -> MessagesController.getInstance(0).dialogs_dict.get(PEER).unread_count == 0 && SpiderRelay.unreadCount(0, PEER, 0) == 1, state::call);
        check("the read position is Telegram's", Integer.valueOf(704).equals(MessagesController.getInstance(0).dialogs_read_inbox_max.get(PEER)), state.call());
        open(PEER);
        await("opening the chat reads the last one", 20000, () -> SpiderRelay.unreadCount(0, PEER, 0) == 0, state::call);
        back();
    }

    // ---- notifications & reply from shade ------------------------------------------------------------------------

    private static TLRPC.Message fromTelegramInTopic(long dialogId, long from, int id, int topicId, String text, int date) {
        TLRPC.TL_message m = message(dialogId, from, id, text, date);
        if (topicId > 1) {
            TLRPC.TL_messageReplyHeader r = new TLRPC.TL_messageReplyHeader();
            r.forum_topic = true;
            r.reply_to_msg_id = topicId;
            r.flags |= 8 | 16;
            m.reply_to = r;
            m.flags |= TLRPC.MESSAGE_FLAG_REPLY;
        }
        SerializedData out = new SerializedData();
        m.serializeToStream(out);
        SerializedData in = new SerializedData(out.toByteArray());
        TLRPC.Message res = TLRPC.Message.TLdeserialize(in, in.readInt32(false), false);
        res.unread = from != ME;
        return res;
    }

    static void deliverChannelMessage(long dialogId, TLRPC.Message m) {
        TL_update.TL_updateNewChannelMessage u = new TL_update.TL_updateNewChannelMessage();
        u.message = m;
        int pts = MessagesStorage.getInstance(0).getChannelPtsSync(-dialogId);
        u.pts = Math.max(pts, 1) + 1;
        u.pts_count = 1;
        ArrayList<TLRPC.Update> list = new ArrayList<>();
        list.add(u);
        SpiderRelay.apply(0, list);
    }

    private static void replyFromShade(long dialogId, long topicId, int maxId, String text) {
        ui(() -> {
            Intent intent = new Intent();
            Bundle input = new Bundle();
            input.putCharSequence(NotificationsController.EXTRA_VOICE_REPLY, text);
            RemoteInput.addResultsToIntent(new RemoteInput[]{
                    new RemoteInput.Builder(NotificationsController.EXTRA_VOICE_REPLY).build()
            }, intent, input);
            intent.putExtra("dialog_id", dialogId);
            intent.putExtra("max_id", maxId);
            intent.putExtra("topic_id", topicId);
            intent.putExtra("currentAccount", 0);
            new WearReplyReceiver().onReceive(ApplicationLoader.applicationContext, intent);
        });
    }

    private static void notificationsAndReply(Peer peer) throws Exception {
        // Clear existing notifications so we only observe what this scenario produces.
        ui(() -> {
            NotificationsController nc = NotificationsController.getInstance(0);
            nc.removeNotificationsForDialog(PEER);
            nc.removeNotificationsForDialog(GROUP);
            nc.removeNotificationsForDialog(FORUM);
        });
        sleep(1500);

        notifyMode(SpiderSecurityPrefs.NOTIFY_NAME_ONLY);
        // 1. Forum (locked topic 5 «Лабы»): two consecutive Telegram messages; the 2nd must update the notification even though unread_count is already > 0.
        SpiderKeys.setTopicPlain(0, FORUM, 5, false);
        String wire1 = peer.seal(FORUM, "Первое тайное в лабах", null, null);
        TLRPC.Message tg1 = fromTelegramInTopic(FORUM, PEER, 810, 5, wire1, now() + 1);
        deliverChannelMessage(FORUM, tg1);
        await("first encrypted forum message rings with topic and hidden text", 20000,
                () -> notifications().contains("Лабы") && notifications().contains("Шифрованное сообщение"), SpiderE2E::notifications);
        check("first forum notification hides text everywhere", !notifications().contains("Первое тайное"), notifications());

        String wire2 = peer.seal(FORUM, "Второе тайное в лабах", null, null);
        TLRPC.Message tg2 = fromTelegramInTopic(FORUM, PEER, 811, 5, wire2, now() + 2);
        deliverChannelMessage(FORUM, tg2);
        await("second encrypted forum message rings too (forum unread_count already > 0)", 20000,
                () -> forumNotificationMessages() >= 2, SpiderE2E::notifications);
        check("second forum notification hides text in MessagingStyle too", !notifications().contains("Второе тайное") && !notifications().contains("Первое тайное"), notifications());
        check("forum hidden messages do not allow reply popup", !NotificationsController.getInstance(0).hasMessagesToReply(), notifications());
        notifyMode(SpiderSecurityPrefs.NOTIFY_NAME_AND_TEXT);

        // 2. Reply from notification shade in locked topic 5: must go out encrypted into topic 5.
        replyFromShade(FORUM, 5, 811, "Ответ из шторки в лабы");
        SpiderRelayCodec.Item shadeReply = peer.await(FORUM, SpiderRelayCodec.TYPE_MESSAGE, "reply from shade reaches mailbox encrypted");
        Spidergram.Body shadeBody = shadeReply == null ? null : peer.open(FORUM, shadeReply);
        check("reply from shade goes to topic 5 with right text", shadeReply != null && shadeReply.topicId == 5 && shadeBody != null && "Ответ из шторки в лабы".equals(shadeBody.text),
                shadeReply == null ? "null" : "topic " + shadeReply.topicId + " text " + (shadeBody == null ? null : shadeBody.text));
        await("local shade reply is marked as forum topic", 10000, () -> {
            TLRPC.Message m = find(FORUM, "Ответ из шторки в лабы");
            return m != null && m.reply_to != null && m.reply_to.forum_topic;
        }, () -> dump(FORUM));

        // 3. Reply from shade to a backup-channel message (negative id) in locked topic 5.
        peer.topic = 5;
        peer.say(FORUM, "Из ящика в лабах");
        SpiderRelay.wake();
        await("backup message in topic 5 arrived", 40000, () -> find(FORUM, "Из ящика в лабах") != null, () -> dump(FORUM));
        TLRPC.Message relayMsg = find(FORUM, "Из ящика в лабах");
        if (relayMsg != null) {
            replyFromShade(FORUM, 5, relayMsg.id, "Ответ на ящик из шторки");
            SpiderRelayCodec.Item shadeRelayReply = peer.await(FORUM, SpiderRelayCodec.TYPE_MESSAGE, "reply from shade to negative-id message reaches mailbox");
            Spidergram.Body rb = shadeRelayReply == null ? null : peer.open(FORUM, shadeRelayReply);
            check("reply to negative-id message stays in topic 5", shadeRelayReply != null && shadeRelayReply.topicId == 5 && rb != null && "Ответ на ящик из шторки".equals(rb.text),
                    shadeRelayReply == null ? "null" : "topic " + shadeRelayReply.topicId);
            await("reply from shade marks backup message in topic 5 as read", 10000,
                    () -> SpiderRelay.unreadCount(0, FORUM, 5) == 0, () -> SpiderRelay.unreadCount(0, FORUM, 5));
        }

        // 4. Open lock in topic 7 («Болталка»): incoming encrypted message shows plaintext in notification.
        ui(() -> NotificationsController.getInstance(0).removeNotificationsForDialog(FORUM));
        sleep(1000);
        SpiderKeys.setTopicPlain(0, FORUM, 7, true);
        peer.topic = 7;
        peer.say(FORUM, "Открытый замок покажет этот текст");
        SpiderRelay.wake();
        await("open lock shows plaintext in notification", 40000,
                () -> notifications().contains("Болталка") && notifications().contains("Открытый замок покажет этот текст"), SpiderE2E::notifications);
        SpiderKeys.setTopicPlain(0, FORUM, 7, false);

        // 5. Key-exchange control message (ANNOUNCE) must stay completely silent.
        ui(() -> NotificationsController.getInstance(0).removeNotificationsForDialog(GROUP));
        sleep(1000);
        String announce = SpiderControl.announce(peer.id, Spidergram.wireChatId(ME, GROUP), now());
        TLRPC.Message ctrl = fromTelegram(GROUP, PEER, 820, announce, now() + 3);
        deliverChannelMessage(GROUP, ctrl);
        sleep(3000);
        check("key-exchange control message stays silent", !notifications().contains("Паучий чат") && !notifications().contains("Spidergram"), notifications());

        // 6. Muted chat stays silent for ordinary encrypted messages.
        ui(() -> {
            NotificationsController.getInstance(0).removeNotificationsForDialog(PEER);
            NotificationsController.getInstance(0).removeNotificationsForDialog(FORUM);
            NotificationsController.getInstance(0).setDialogNotificationsSettings(PEER, 0, NotificationsController.SETTING_MUTE_FOREVER);
        });
        sleep(1000);
        peer.topic = 0;
        peer.say(PEER, "Тихо в заглушённом чате");
        SpiderRelay.wake();
        await("muted message arrived", 40000, () -> SpiderRelay.unreadCount(0, PEER, 0) == 1, () -> SpiderRelay.unreadCount(0, PEER, 0));
        sleep(2500);
        check("muted encrypted chat does not ring", !notifications().contains("Тимофей"), notifications());
        ui(() -> NotificationsController.getInstance(0).setDialogNotificationsSettings(PEER, 0, NotificationsController.SETTING_MUTE_UNMUTE));
        open(PEER);
        await("muted chat read", 20000, () -> SpiderRelay.unreadCount(0, PEER, 0) == 0, () -> SpiderRelay.unreadCount(0, PEER, 0));
        back();

        // Restore clean unread state: GROUP=0, FORUM has 1 unread in topic 7 (matching what afterRestart expects).
        ui(() -> {
            MessagesController.getInstance(0).markDialogAsRead(GROUP, 820, 820, now() + 5, false, 0, 0, true, 0);
            MessagesController.getInstance(0).markDialogAsRead(FORUM, 811, 811, now() + 5, false, 0, 0, true, 0);
        });
        sleep(1500);
        peer.topic = 7;
        peer.say(FORUM, "Оставим непрочитанным в теме 7");
        SpiderRelay.wake();
        await("one unread left in topic 7", 40000, () -> SpiderRelay.unreadCount(0, FORUM, 7) >= 1, () -> SpiderRelay.unreadCount(0, FORUM, 7));
        peer.topic = 0;
    }

    // ---- unlimited local pinned dialogs ---------------------------------------------------------------------------

    private static final long PIN_BASE = 777101L;
    private static final int PIN_EXTRA = 6;
    private static final String PREF_EXPECTED_PINS = "expected_pins";

    private static ArrayList<Long> pinnedOrder(int folderId) {
        ArrayList<Long> out = new ArrayList<>();
        ui(() -> {
            for (TLRPC.Dialog d : MessagesController.getInstance(0).getDialogs(folderId)) {
                if (d instanceof TLRPC.TL_dialogFolder) {
                    continue;
                }
                if (d.pinned) {
                    out.add(d.id);
                } else {
                    break;
                }
            }
        });
        return out;
    }

    private static boolean pinViaUi(long dialogId) {
        RecyclerListView[] targetList = new RecyclerListView[1];
        float[] xy = new float[2];
        long[] downAt = new long[1];
        Runnable findAndPress = () -> {
            BaseFragment f = LaunchActivity.getLastFragment();
            if (f == null || f.getFragmentView() == null) {
                return;
            }
            ArrayList<RecyclerListView> lists = new ArrayList<>();
            collect(f.getFragmentView(), RecyclerListView.class, lists);
            for (RecyclerListView list : lists) {
                for (int i = 0; i < list.getChildCount(); i++) {
                    View child = list.getChildAt(i);
                    if (child instanceof org.telegram.ui.Cells.DialogCell && ((org.telegram.ui.Cells.DialogCell) child).getDialogId() == dialogId) {
                        targetList[0] = list;
                        xy[0] = child.getX() + child.getWidth() * 0.6f;
                        xy[1] = child.getY() + child.getHeight() * 0.5f;
                        downAt[0] = android.os.SystemClock.uptimeMillis();
                        android.view.MotionEvent down = android.view.MotionEvent.obtain(downAt[0], downAt[0], android.view.MotionEvent.ACTION_DOWN, xy[0], xy[1], 0);
                        list.dispatchTouchEvent(down);
                        down.recycle();
                        return;
                    }
                }
            }
        };
        ui(findAndPress);
        if (targetList[0] == null) {
            ui(() -> {
                BaseFragment f = LaunchActivity.getLastFragment();
                if (f == null || f.getFragmentView() == null) {
                    return;
                }
                ArrayList<RecyclerListView> lists = new ArrayList<>();
                collect(f.getFragmentView(), RecyclerListView.class, lists);
                for (RecyclerListView list : lists) {
                    if (list.getAdapter() != null && list.getAdapter().getItemCount() > 0) {
                        list.scrollToPosition(list.getAdapter().getItemCount() - 1);
                    }
                }
            });
            sleep(500);
            ui(findAndPress);
        }
        if (targetList[0] == null) {
            return false;
        }
        sleep(android.view.ViewConfiguration.getLongPressTimeout() + 300);
        ui(() -> {
            long upTime = android.os.SystemClock.uptimeMillis();
            android.view.MotionEvent up = android.view.MotionEvent.obtain(downAt[0], upTime, android.view.MotionEvent.ACTION_UP, xy[0], xy[1], 0);
            targetList[0].dispatchTouchEvent(up);
            up.recycle();
        });
        sleep(600);
        String pinDesc = LocaleController.getString(R.string.PinToTop);
        String moreDesc = LocaleController.getString(R.string.AccDescrMoreOptions);
        String pinSubText = LocaleController.getString(R.string.DialogPin);
        boolean[] pressed = new boolean[1];
        boolean[] openedMore = new boolean[1];
        ui(() -> {
            ArrayList<org.telegram.ui.ActionBar.ActionBar> bars = new ArrayList<>();
            collect(LaunchActivity.instance.getWindow().getDecorView(), org.telegram.ui.ActionBar.ActionBar.class, bars);
            org.telegram.ui.ActionBar.ActionBar activeBar = null;
            for (org.telegram.ui.ActionBar.ActionBar b : bars) {
                if (b.isActionModeShowed()) {
                    activeBar = b;
                    break;
                }
            }
            if (activeBar == null) {
                return;
            }
            View mode = activeBar.createActionMode();
            ArrayList<View> views = new ArrayList<>();
            collect(mode, View.class, views);
            for (View v : views) {
                if (v.getVisibility() == View.VISIBLE && pinDesc.equals(v.getContentDescription())) {
                    v.performClick();
                    pressed[0] = true;
                    return;
                }
            }
            for (View v : views) {
                if (v.getVisibility() == View.VISIBLE && moreDesc.equals(v.getContentDescription())) {
                    v.performClick();
                    openedMore[0] = true;
                    return;
                }
            }
        });
        if (!pressed[0] && openedMore[0]) {
            sleep(500);
            ui(() -> {
                for (View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                    ArrayList<org.telegram.ui.ActionBar.ActionBarMenuSubItem> items = new ArrayList<>();
                    collect(root, org.telegram.ui.ActionBar.ActionBarMenuSubItem.class, items);
                    for (org.telegram.ui.ActionBar.ActionBarMenuSubItem item : items) {
                        CharSequence txt = item.getTextView() == null ? null : item.getTextView().getText();
                        if (item.getVisibility() == View.VISIBLE && txt != null && pinSubText.equals(txt.toString())) {
                            item.performClick();
                            pressed[0] = true;
                            return;
                        }
                    }
                }
            });
        }
        sleep(1000);
        boolean[] nowPinned = new boolean[1];
        ui(() -> {
            TLRPC.Dialog d = MessagesController.getInstance(0).dialogs_dict.get(dialogId);
            nowPinned[0] = d != null && d.pinned;
            if (!nowPinned[0]) {
                BaseFragment f = LaunchActivity.getLastFragment();
                if (f != null) {
                    f.dismissCurrentDialog();
                }
                ArrayList<org.telegram.ui.ActionBar.ActionBar> bars = new ArrayList<>();
                collect(LaunchActivity.instance.getWindow().getDecorView(), org.telegram.ui.ActionBar.ActionBar.class, bars);
                for (org.telegram.ui.ActionBar.ActionBar b : bars) {
                    if (b.isActionModeShowed() && b.getBackButton() != null) {
                        b.getBackButton().performClick();
                    }
                }
            }
        });
        if (!nowPinned[0]) {
            sleep(800);
        }
        return pressed[0] && nowPinned[0];
    }

    private static void pins() throws Exception {
        // Add 6 extra dialogs with recent dates so they are right below the 5 pinned ones on screen.
        TLRPC.TL_messages_dialogs extra = new TLRPC.TL_messages_dialogs();
        for (int i = 0; i < PIN_EXTRA; i++) {
            long uid = PIN_BASE + i;
            extra.users.add(user(uid, "Закреп", String.valueOf(i + 1), "pin_user_" + (i + 1)));
            dialog(extra, uid, 300 + i, "Чат для закрепа " + (i + 1), 10 + i * 5);
        }
        MessagesStorage storage = MessagesStorage.getInstance(0);
        storage.putUsersAndChats(extra.users, extra.chats, true, true);
        ui(() -> {
            MessagesController mc = MessagesController.getInstance(0);
            mc.putUsers(extra.users, false);
            mc.processLoadedDialogs(extra, null, null, 0, 0, extra.dialogs.size(), 3, false, false, false);
        });
        await("extra dialogs loaded", 15000, () -> MessagesController.getInstance(0).getDialogs(0).size() >= 10,
                () -> MessagesController.getInstance(0).getDialogs(0).size());

        // Pin 5 chats (server limit).
        long[] targets = {PEER, GROUP, PLAIN, FORUM, PIN_BASE, PIN_BASE + 1, PIN_BASE + 2, PIN_BASE + 3};
        for (int i = 0; i < 5; i++) {
            final long did = targets[i];
            ui(() -> MessagesController.getInstance(0).pinDialog(did, true, null, -1));
        }
        int before = reorderCalls;
        ui(() -> MessagesController.getInstance(0).reorderPinnedDialogs(0, null, 0));
        await("first 5 pins sent to server", 10000, () -> reorderCalls > before, () -> reorderCalls);
        check("5 pins accepted by server", lastReorderCount == 5 && lastPinError == null, lastReorderCount + " err=" + lastPinError);
        sleep(1000);

        // Pin 6th, 7th, 8th via real DialogsActivity UI (verifies limit sheet is bypassed).
        for (int i = 5; i < 8; i++) {
            final long did = targets[i];
            int cBefore = reorderCalls;
            boolean ok = pinViaUi(did);
            check("UI pinned chat #" + (i + 1) + " beyond limit", ok, did);
            if (!ok) {
                ui(() -> {
                    MessagesController.getInstance(0).pinDialog(did, true, null, -1);
                    MessagesController.getInstance(0).reorderPinnedDialogs(0, null, 0);
                });
            }
            await("reorder sent after pin #" + (i + 1), 10000, () -> reorderCalls > cBefore, () -> reorderCalls);
        }
        ArrayList<Long> order8 = pinnedOrder(0);
        check("8 chats are pinned at top", order8.size() == 8, order8);
        check("server received only top 5 without PINNED_DIALOGS_TOO_MUCH", lastReorderCount == 5 && lastPinError == null && order8.size() >= 5 && lastReorderOrder.equals(order8.subList(0, 5)),
                "count=" + lastReorderCount + " err=" + lastPinError + " sent=" + lastReorderOrder + " all=" + order8);

        // Move the 8th pinned chat to the very top and reorder.
        if (order8.size() == 8) {
            long lastPin = order8.get(7);
            int cBefore = reorderCalls;
            ui(() -> {
                MessagesController mc = MessagesController.getInstance(0);
                TLRPC.Dialog firstD = mc.dialogs_dict.get(order8.get(0));
                TLRPC.Dialog lastD = mc.dialogs_dict.get(lastPin);
                if (firstD != null && lastD != null) {
                    lastD.pinnedNum = firstD.pinnedNum + 1;
                    mc.sortDialogs(null);
                    mc.reorderPinnedDialogs(0, null, 0);
                }
            });
            await("reorder after moving 8th to top", 10000, () -> reorderCalls > cBefore, () -> reorderCalls);
            ArrayList<Long> moved = pinnedOrder(0);
            check("8th moved to #1 and new top 5 went to server", moved.size() == 8 && moved.get(0) == lastPin && lastReorderCount == 5 && lastReorderOrder.equals(moved.subList(0, 5)),
                    "moved=" + moved + " sent=" + lastReorderOrder);

            // Simulate server sync: loadPinnedDialogs returns only server's top 5. Local 6..8 must survive!
            ui(() -> {
                UserConfig.getInstance(0).setPinnedDialogsLoaded(0, false);
                MessagesController.getInstance(0).loadPinnedDialogs(0, 0, null);
            });
            await("loadPinnedDialogs finished", 15000, () -> UserConfig.getInstance(0).isPinnedDialogsLoaded(0), null);
            sleep(1000);
            ArrayList<Long> afterLoad = pinnedOrder(0);
            check("local pins survive loadPinnedDialogs from server", afterLoad.equals(moved), "before=" + moved + " after=" + afterLoad);

            // Simulate server getDialogs returning pinned=false for a local pin (#6).
            long local6 = moved.get(5);
            TLRPC.TL_messages_dialogs serverPage = new TLRPC.TL_messages_dialogs();
            TLRPC.TL_dialog unpinnedFromServer = new TLRPC.TL_dialog();
            unpinnedFromServer.id = local6;
            unpinnedFromServer.peer = MessagesController.getInstance(0).getPeer(local6);
            unpinnedFromServer.pinned = false;
            unpinnedFromServer.pinnedNum = 0;
            unpinnedFromServer.top_message = 300;
            unpinnedFromServer.last_message_date = now() - 500;
            unpinnedFromServer.notify_settings = new TLRPC.TL_peerNotifySettings();
            serverPage.dialogs.add(unpinnedFromServer);
            ui(() -> MessagesController.getInstance(0).processLoadedDialogs(serverPage, null, null, 0, 0, 1, 0, false, false, false));
            sleep(1500);
            ArrayList<Long> afterSync = pinnedOrder(0);
            String dbPinned = rows("SELECT pinned FROM dialogs WHERE did = " + local6, 1);
            check("local pin survives processLoadedDialogs with pinned=false", afterSync.contains(local6) && !dbPinned.equals(" [0]") && !dbPinned.isEmpty(),
                    "afterSync=" + afterSync + " db=" + dbPinned);

            // Unpin #1 (server pin) -> old #6 gets promoted into server top 5; then unpin a local pin (#7).
            long topToUnpin = moved.get(0);
            long localToUnpin = moved.get(6);
            int c1 = reorderCalls;
            ui(() -> {
                MessagesController.getInstance(0).pinDialog(topToUnpin, false, null, -1);
                MessagesController.getInstance(0).reorderPinnedDialogs(0, null, 0);
            });
            await("reorder after unpinning #1", 10000, () -> reorderCalls > c1, () -> reorderCalls);
            ArrayList<Long> after7 = pinnedOrder(0);
            check("unpinning #1 leaves 7 and promotes #6 to server", after7.size() == 7 && lastReorderCount == 5 && lastReorderOrder.contains(local6),
                    "after7=" + after7 + " sent=" + lastReorderOrder);

            int c2 = reorderCalls;
            ui(() -> {
                MessagesController.getInstance(0).pinDialog(localToUnpin, false, null, -1);
                MessagesController.getInstance(0).reorderPinnedDialogs(0, null, 0);
            });
            await("reorder after unpinning local pin", 10000, () -> reorderCalls > c2, () -> reorderCalls);
            ArrayList<Long> after6 = pinnedOrder(0);
            check("unpinning local pin leaves 6", after6.size() == 6 && !after6.contains(localToUnpin), after6);

            // Save expected order to check after restart.
            JSONArray expected = new JSONArray();
            for (Long id : after6) {
                expected.put(id);
            }
            prefs().edit().putString(PREF_EXPECTED_PINS, expected.toString()).commit();
        }
        ui(() -> {
            BaseFragment f = LaunchActivity.getLastFragment();
            if (f != null && f.getFragmentView() != null) {
                ArrayList<RecyclerListView> lists = new ArrayList<>();
                collect(f.getFragmentView(), RecyclerListView.class, lists);
                for (RecyclerListView list : lists) {
                    list.scrollToPosition(0);
                }
            }
        });
        sleep(400);
        shot("30-pins");
    }

    private static void securityAndTrust() throws Exception {
        log("== securityAndTrust");
        // 1. General topic reply when General lock is open must stay plaintext (no false encryption).
        SpiderKeys.setTopicPlain(0, FORUM, 1, true);
        try {
            TLRPC.TL_messages_sendMessage genReply = new TLRPC.TL_messages_sendMessage();
            genReply.peer = MessagesController.getInstance(0).getInputPeer(FORUM);
            genReply.message = "Ответ в General при открытом замке";
            genReply.random_id = 9100001L;
            TLRPC.TL_inputReplyToMessage rto = new TLRPC.TL_inputReplyToMessage();
            rto.reply_to_msg_id = 999888; // arbitrary message in General (top_msg_id stripped by Telegram)
            genReply.reply_to = rto;
            genReply.flags |= 1;
            Spidergram.noteTopic(0, FORUM, genReply.random_id, 1);
            Runnable restoreGen = Spidergram.beforeWire(genReply, 0);
            check("General open-lock reply stays plaintext",
                    restoreGen == null && "Ответ в General при открытом замке".equals(genReply.message),
                    "msg=" + genReply.message);

            TLRPC.TL_messages_sendMessage topicReply = new TLRPC.TL_messages_sendMessage();
            topicReply.peer = MessagesController.getInstance(0).getInputPeer(FORUM);
            topicReply.message = "Ответ в закрытой теме";
            topicReply.random_id = 9100002L;
            TLRPC.TL_inputReplyToMessage rto5 = new TLRPC.TL_inputReplyToMessage();
            rto5.reply_to_msg_id = 5;
            topicReply.reply_to = rto5;
            topicReply.flags |= 1;
            Spidergram.noteTopic(0, FORUM, topicReply.random_id, 5);
            Runnable restore5 = Spidergram.beforeWire(topicReply, 0);
            boolean encryptedTopic = restore5 != null && SpiderCodec.looksEncrypted(topicReply.message);
            if (restore5 != null) restore5.run();
            check("Closed topic reply still encrypts", encryptedTopic, topicReply.message);
        } finally {
            SpiderKeys.setTopicPlain(0, FORUM, 1, false);
        }

        // 2. DM auto-trust (TOFU), optional safety-code verification, new-device alert & reject.
        final long dmTest = 888101L;
        ui(() -> SpiderAuto.enable(0, dmTest));
        try {
            SpiderControl.Identity dmPeer1 = SpiderControl.Identity.generate(dmTest);
            TLRPC.TL_message ann1 = new TLRPC.TL_message();
            ann1.date = now();
            ann1.message = SpiderControl.announce(dmPeer1, Spidergram.wireChatId(ME, dmTest), now());
            String shown1 = SpiderAuto.onControl(ME, ann1, dmTest, dmTest);
            check("DM peer auto-trusted without prompts",
                    SpiderAuto.isTrusted(ME, dmTest, dmTest, dmPeer1.bundle.deviceId)
                            && SpiderAuto.needsDecision(0, dmTest).isEmpty()
                            && shown1 != null && !shown1.contains("⚠️"),
                    "shown=" + shown1 + " needs=" + SpiderAuto.needsDecision(0, dmTest).size());

            List<SpiderAuto.Device> dmDevs = SpiderAuto.devices(0, dmTest);
            check("DM device shows autoTrusted=true verified=false initially",
                    dmDevs.size() == 1 && dmDevs.get(0).autoTrusted && !dmDevs.get(0).verified,
                    dmDevs.size());
            SpiderAuto.setVerified(0, dmTest, dmPeer1.bundle.key(), true);
            dmDevs = SpiderAuto.devices(0, dmTest);
            check("DM optional safety-code verify marks device verified",
                    dmDevs.size() == 1 && dmDevs.get(0).verified, dmDevs.size());

            SpiderControl.Identity dmPeer2 = SpiderControl.Identity.generate(dmTest);
            TLRPC.TL_message ann2 = new TLRPC.TL_message();
            ann2.date = now();
            ann2.message = SpiderControl.announce(dmPeer2, Spidergram.wireChatId(ME, dmTest), now());
            String shown2 = SpiderAuto.onControl(ME, ann2, dmTest, dmTest);
            check("DM second device triggers warning text",
                    shown2 != null && shown2.contains("⚠️"), shown2);

            ui(() -> SpiderAuto.reject(0, dmTest, dmPeer2.bundle.key()));
            check("DM reject blocks second device immediately",
                    !SpiderAuto.isTrusted(ME, dmTest, dmTest, dmPeer2.bundle.deviceId)
                            && SpiderAuto.isRejectedOrRemoved(ME, dmTest, dmTest, dmPeer2.bundle.deviceId)
                            && SpiderAuto.isTrusted(ME, dmTest, dmTest, dmPeer1.bundle.deviceId),
                    null);
        } finally {
            SpiderAuto.disable(ME, dmTest);
            SpiderKeys.removeAll(ME, dmTest);
        }

        // 3. Group admin approval without ownerHasOtherTrusted deadlock + relay removed-member defense.
        final long grpId = 888201L;
        final long grpTest = -grpId;
        final long memUid = 888202L;
        ui(() -> {
            TLRPC.TL_chat c = new TLRPC.TL_chat();
            c.id = grpId;
            c.title = "E2E Sec Group";
            c.creator = true;
            MessagesController.getInstance(0).putChat(c, true);
            SpiderAuto.enable(0, grpTest);
        });
        try {
            SpiderControl.Identity mem1 = SpiderControl.Identity.generate(memUid);
            TLRPC.TL_message mAnn1 = new TLRPC.TL_message();
            mAnn1.date = now();
            mAnn1.message = SpiderControl.announce(mem1, Spidergram.wireChatId(ME, grpTest), now());
            SpiderAuto.onControl(ME, mAnn1, grpTest, memUid);
            check("Group new member starts pending (not auto-trusted)",
                    !SpiderAuto.isTrusted(ME, grpTest, memUid, mem1.bundle.deviceId)
                            && !SpiderAuto.needsDecision(0, grpTest).isEmpty(), null);

            String[] appRes = new String[1];
            ui(() -> appRes[0] = SpiderAuto.approve(0, grpTest, mem1.bundle.key()));
            check("Group admin approves member first device",
                    appRes[0] == null && SpiderAuto.isTrusted(ME, grpTest, memUid, mem1.bundle.deviceId), appRes[0]);

            SpiderControl.Identity mem2 = SpiderControl.Identity.generate(memUid);
            TLRPC.TL_message mAnn2 = new TLRPC.TL_message();
            mAnn2.date = now();
            mAnn2.message = SpiderControl.announce(mem2, Spidergram.wireChatId(ME, grpTest), now());
            SpiderAuto.onControl(ME, mAnn2, grpTest, memUid);
            boolean listedInNeeds = false;
            for (SpiderAuto.Device d : SpiderAuto.needsDecision(0, grpTest)) {
                if (mem2.bundle.key().equals(d.key)) listedInNeeds = true;
            }
            check("Group second device appears in needsDecision (no ownerHasOther deadlock)", listedInNeeds, null);
            ui(() -> appRes[0] = SpiderAuto.approve(0, grpTest, mem2.bundle.key()));
            check("Group admin approves reinstalled/second device directly",
                    appRes[0] == null && SpiderAuto.isTrusted(ME, grpTest, memUid, mem2.bundle.deviceId), appRes[0]);

            // Kick member via Telegram service message -> relay ANNOUNCE must NOT un-remove them.
            TLRPC.TL_messageService kick = new TLRPC.TL_messageService();
            kick.peer_id = new TLRPC.TL_peerChat();
            kick.peer_id.chat_id = grpId;
            kick.date = now();
            TLRPC.TL_messageActionChatDeleteUser del = new TLRPC.TL_messageActionChatDeleteUser();
            del.user_id = memUid;
            kick.action = del;
            SpiderE2EV2.whoIsHere.put(grpTest + ":" + memUid, "absent");
            SpiderAuto.onService(ME, kick);
            await("Removed member loses trust as soon as Telegram confirms it", 60000,
                    () -> !SpiderAuto.isTrusted(ME, grpTest, memUid, mem1.bundle.deviceId)
                            && SpiderAuto.isRejectedOrRemoved(ME, grpTest, memUid, mem1.bundle.deviceId), null);

            SpiderAuto.onRelayControl(ME, grpTest, memUid, SpiderControl.announce(mem1, Spidergram.wireChatId(ME, grpTest), now() + 10), now() + 10);
            check("Relay ANNOUNCE cannot un-remove a kicked member",
                    !SpiderAuto.isTrusted(ME, grpTest, memUid, mem1.bundle.deviceId)
                            && SpiderAuto.isRejectedOrRemoved(ME, grpTest, memUid, mem1.bundle.deviceId), null);

            // 4. Unknown-key re-announce spam prevention: old messages must not trigger announce; same keyId asked at most once.
            String grpKey = SpiderKeys.chatKey(ME, grpTest);
            SpiderAuto.onUnknownKey(ME, grpTest, 0x11223344, now() - 10L * 86400);
            SpiderAuto.flushSave();
            JSONObject autoOld = new JSONObject(SpiderKeys.prefs().getString("auto", "{}")).optJSONObject(grpKey);
            boolean oldIgnored = autoOld != null && !autoOld.optBoolean("needAnn", false);
            SpiderAuto.onUnknownKey(ME, grpTest, 0x55667788, now());
            SpiderAuto.flushSave();
            JSONObject autoFresh = new JSONObject(SpiderKeys.prefs().getString("auto", "{}")).optJSONObject(grpKey);
            boolean freshAsked = autoFresh != null && autoFresh.optBoolean("needAnn", false)
                    && autoFresh.optJSONArray("asked") != null && autoFresh.optJSONArray("asked").length() == 1;
            SpiderAuto.onUnknownKey(ME, grpTest, 0x55667788, now());
            SpiderAuto.flushSave();
            JSONObject autoDup = new JSONObject(SpiderKeys.prefs().getString("auto", "{}")).optJSONObject(grpKey);
            boolean dupIgnored = autoDup != null && autoDup.optJSONArray("asked") != null && autoDup.optJSONArray("asked").length() == 1;
            check("onUnknownKey ignores old messages and deduplicates repeated keyId",
                    oldIgnored && freshAsked && dupIgnored, oldIgnored + "/" + freshAsked + "/" + dupIgnored);
        } finally {
            SpiderAuto.disable(ME, grpTest);
            SpiderKeys.removeAll(ME, grpTest);
        }

        // 5. Saved Messages forwarded encrypted message keeps lock and blocks translate.
        SpiderMarks.mark(ME, ME, 99123);
        try {
            TLRPC.TL_message saved = new TLRPC.TL_message();
            saved.id = 99123;
            saved.peer_id = new TLRPC.TL_peerUser();
            saved.peer_id.user_id = ME;
            saved.dialog_id = ME;
            saved.message = "Секрет в Избранном";
            MessageObject savedObj = new MessageObject(0, saved, false, false);
            check("Saved Messages forwarded encrypted message reports sealed",
                    SpiderPremium.isSealed(savedObj), null);
        } finally {
            SpiderMarks.forget(ME, ME);
        }

        // 6. Wire guards: inline bot, ephemeral, quick reply blocked; forged CONTROL encrypted; draft FLAG_5 cleared.
        boolean blockedInline = false;
        try {
            TLRPC.TL_messages_sendInlineBotResult req = new TLRPC.TL_messages_sendInlineBotResult();
            req.peer = MessagesController.getInstance(0).getInputPeer(PEER);
            Spidergram.beforeWire(req, 0);
        } catch (Spidergram.Blocked e) {
            blockedInline = "inline".equals(e.getMessage());
        }
        check("beforeWire blocks inline bot result in encrypted chat", blockedInline, null);

        boolean blockedEphemeral = false;
        try {
            org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage req = new org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage();
            req.peer = MessagesController.getInstance(0).getInputPeer(PEER);
            Spidergram.beforeWire(req, 0);
        } catch (Spidergram.Blocked e) {
            blockedEphemeral = "ephemeral".equals(e.getMessage());
        }
        check("beforeWire blocks ephemeral message in encrypted chat", blockedEphemeral, null);

        boolean blockedQuick = false;
        try {
            TLRPC.TL_messages_sendQuickReplyMessages req = new TLRPC.TL_messages_sendQuickReplyMessages();
            req.peer = MessagesController.getInstance(0).getInputPeer(PEER);
            Spidergram.beforeWire(req, 0);
        } catch (Spidergram.Blocked e) {
            blockedQuick = "quick_reply".equals(e.getMessage());
        }
        check("beforeWire blocks quick reply in encrypted chat", blockedQuick, null);

        byte[] fakeCtrl = new byte[100];
        fakeCtrl[0] = SpiderCodec.CONTROL;
        fakeCtrl[1] = SpiderControl.TYPE_ANNOUNCE;
        TLRPC.TL_messages_sendMessage spoofCtrl = new TLRPC.TL_messages_sendMessage();
        spoofCtrl.peer = MessagesController.getInstance(0).getInputPeer(PEER);
        spoofCtrl.message = SpiderCodec.wrapBytes(fakeCtrl);
        spoofCtrl.random_id = 9100009L;
        Runnable restoreSpoof = Spidergram.beforeWire(spoofCtrl, 0);
        boolean spoofEncrypted = restoreSpoof != null && SpiderCodec.kind(spoofCtrl.message) == SpiderCodec.VERSION;
        if (restoreSpoof != null) restoreSpoof.run();
        check("beforeWire encrypts forged CONTROL prefix instead of passing plaintext", spoofEncrypted, null);

        TLRPC.TL_messages_saveDraft draft = new TLRPC.TL_messages_saveDraft();
        draft.peer = MessagesController.getInstance(0).getInputPeer(PEER);
        draft.message = "секретный черновик";
        draft.media = new TLRPC.TL_inputMediaEmpty();
        draft.flags |= 32;
        Runnable restoreDraft = Spidergram.beforeWire(draft, 0);
        boolean draftOk = restoreDraft != null && draft.media == null && (draft.flags & 32) == 0 && SpiderCodec.looksEncrypted(draft.message);
        if (restoreDraft != null) restoreDraft.run();
        boolean draftRestored = draft.media != null && (draft.flags & 32) != 0;
        check("wireSaveDraft clears FLAG_5 with media and restores after serialization", draftOk && draftRestored, draftOk + "/" + draftRestored);

        // 7. RoundVideoSession.Builder with no-op OutputListener (encrypted chat path in InstantCameraView2).
        boolean[] roundOk = new boolean[1];
        Throwable[] roundErr = new Throwable[1];
        ui(() -> {
            try {
                org.telegram.utils.recorder.round.RoundVideoSession session =
                        new org.telegram.utils.recorder.round.RoundVideoSession.Builder(
                                ApplicationLoader.applicationContext,
                                new android.view.TextureView(ApplicationLoader.applicationContext))
                                .setOutputDirectory(new File(ApplicationLoader.getFilesDirFixed(), "cache"))
                                .setInitialFacing(org.telegram.utils.recorder.round.RoundVideoSession.CameraFacing.FRONT)
                                .setOutputResolution(org.telegram.utils.recorder.round.RoundVideoSession.OutputResolution.P480)
                                .setVideoBitrate(1_000_000)
                                .setCameraResolution(org.telegram.utils.recorder.round.RoundVideoSession.CameraResolution.MEDIUM)
                                .setFrameRate(org.telegram.utils.recorder.round.RoundVideoSession.FrameRate.FPS_30)
                                .setCompositionEnabled(false)
                                .setListener(new org.telegram.utils.recorder.round.RoundVideoSession.Listener() {})
                                .setOutputListener(new org.telegram.utils.recorder.round.RoundVideoSession.OutputListener() {})
                                .build();
                session.release();
                roundOk[0] = true;
            } catch (Throwable e) {
                roundErr[0] = e;
            }
        });
        check("RoundVideoSession builds cleanly with no-op OutputListener", roundOk[0], roundErr[0]);

        // 8. DM seniority ignores reverse history load order (firstSeen by message.date).
        final long dmRev = 888102L;
        ui(() -> SpiderAuto.enable(0, dmRev));
        try {
            SpiderControl.Identity older = SpiderControl.Identity.generate(dmRev);
            SpiderControl.Identity newer = SpiderControl.Identity.generate(dmRev);
            TLRPC.TL_message annNew = new TLRPC.TL_message();
            annNew.date = now();
            annNew.message = SpiderControl.announce(newer, Spidergram.wireChatId(ME, dmRev), 1L); // spoofed created=1!
            SpiderAuto.onControl(ME, annNew, dmRev, dmRev);

            TLRPC.TL_message annOld = new TLRPC.TL_message();
            annOld.date = now() - 3600;
            annOld.message = SpiderControl.announce(older, Spidergram.wireChatId(ME, dmRev), now() - 3600);
            SpiderAuto.onControl(ME, annOld, dmRev, dmRev);

            // Newer device (even with spoofed created=1 and loaded first) tries to reject older device -> ignored.
            TLRPC.TL_message badVouch = new TLRPC.TL_message();
            badVouch.date = now() + 1;
            badVouch.message = SpiderControl.vouch(newer, Spidergram.wireChatId(ME, dmRev), older.bundle, SpiderControl.VERDICT_REJECT, now() + 1);
            SpiderAuto.onControl(ME, badVouch, dmRev, dmRev);
            check("DM newer device cannot reject older device despite reverse load order and spoofed created",
                    SpiderAuto.isTrusted(ME, dmRev, dmRev, older.bundle.deviceId)
                            && !SpiderAuto.isRejectedOrRemoved(ME, dmRev, dmRev, older.bundle.deviceId), null);

            // Older device rejects newer device -> applied!
            TLRPC.TL_message goodVouch = new TLRPC.TL_message();
            goodVouch.date = now() + 2;
            goodVouch.message = SpiderControl.vouch(older, Spidergram.wireChatId(ME, dmRev), newer.bundle, SpiderControl.VERDICT_REJECT, now() + 2);
            SpiderAuto.onControl(ME, goodVouch, dmRev, dmRev);
            check("DM older device rejects newer device even when loaded second",
                    !SpiderAuto.isTrusted(ME, dmRev, dmRev, newer.bundle.deviceId)
                            && SpiderAuto.isRejectedOrRemoved(ME, dmRev, dmRev, newer.bundle.deviceId), null);

            // (a) Relay ANNOUNCE with backdated timestamp in the past must NOT make attacker senior.
            SpiderControl.Identity relayAttacker = SpiderControl.Identity.generate(dmRev);
            SpiderAuto.onRelayControl(ME, dmRev, dmRev,
                    SpiderControl.announce(relayAttacker, Spidergram.wireChatId(ME, dmRev), 10L), 10L);
            TLRPC.TL_message relayBadVouch = new TLRPC.TL_message();
            relayBadVouch.date = now() + 3;
            relayBadVouch.message = SpiderControl.vouch(relayAttacker, Spidergram.wireChatId(ME, dmRev), older.bundle, SpiderControl.VERDICT_REJECT, now() + 3);
            SpiderAuto.onControl(ME, relayBadVouch, dmRev, dmRev);
            check("Relay ANNOUNCE with backdated date cannot make attacker senior",
                    SpiderAuto.isTrusted(ME, dmRev, dmRev, older.bundle.deviceId)
                            && !SpiderAuto.isRejectedOrRemoved(ME, dmRev, dmRev, older.bundle.deviceId), null);
        } finally {
            SpiderAuto.disable(ME, dmRev);
            SpiderKeys.removeAll(ME, dmRev);
        }

        // (b) Legacy device without firstSeen stays senior even after sending KEYS later than a new intruder.
        final long dmLeg = 888103L;
        ui(() -> SpiderAuto.enable(0, dmLeg));
        try {
            SpiderControl.Identity legacyDev = SpiderControl.Identity.generate(dmLeg);
            SpiderAuto.e2eAddLegacyMember(ME, dmLeg, legacyDev.bundle);

            SpiderControl.Identity intruder = SpiderControl.Identity.generate(dmLeg);
            TLRPC.TL_message intrAnn = new TLRPC.TL_message();
            intrAnn.date = now() - 60; // T1
            intrAnn.message = SpiderControl.announce(intruder, Spidergram.wireChatId(ME, dmLeg), now() - 60);
            SpiderAuto.onControl(ME, intrAnn, dmLeg, dmLeg);

            // Legacy device sends KEYS at T2 > T1 (e.g. weekly key rotation after upgrade).
            byte[] fakeSec = SpiderCrypto.randomBytes(SpiderCrypto.KEY_BYTES);
            List<String> legacyKeys = SpiderControl.keys(legacyDev, Spidergram.wireChatId(ME, dmLeg), now(), fakeSec, 4242, Collections.singletonList(intruder.bundle));
            TLRPC.TL_message legKeysMsg = new TLRPC.TL_message();
            legKeysMsg.date = now(); // T2 > T1
            legKeysMsg.message = legacyKeys.get(0);
            SpiderAuto.onControl(ME, legKeysMsg, dmLeg, dmLeg);

            // Intruder tries to reject legacy device -> must be ignored!
            TLRPC.TL_message intrRej = new TLRPC.TL_message();
            intrRej.date = now() + 1;
            intrRej.message = SpiderControl.vouch(intruder, Spidergram.wireChatId(ME, dmLeg), legacyDev.bundle, SpiderControl.VERDICT_REJECT, now() + 1);
            SpiderAuto.onControl(ME, intrRej, dmLeg, dmLeg);
            check("Legacy device sending KEYS after intruder ANNOUNCE stays senior (cannot be rejected)",
                    SpiderAuto.isTrusted(ME, dmLeg, dmLeg, legacyDev.bundle.deviceId)
                            && !SpiderAuto.isRejectedOrRemoved(ME, dmLeg, dmLeg, legacyDev.bundle.deviceId), null);

            // Legacy device rejects intruder -> must succeed!
            TLRPC.TL_message legRej = new TLRPC.TL_message();
            legRej.date = now() + 2;
            legRej.message = SpiderControl.vouch(legacyDev, Spidergram.wireChatId(ME, dmLeg), intruder.bundle, SpiderControl.VERDICT_REJECT, now() + 2);
            SpiderAuto.onControl(ME, legRej, dmLeg, dmLeg);
            check("Legacy device can reject newer intruder after upgrade",
                    !SpiderAuto.isTrusted(ME, dmLeg, dmLeg, intruder.bundle.deviceId)
                            && SpiderAuto.isRejectedOrRemoved(ME, dmLeg, dmLeg, intruder.bundle.deviceId), null);
        } finally {
            SpiderAuto.disable(ME, dmLeg);
            SpiderKeys.removeAll(ME, dmLeg);
        }
    }

    // ---- multi-account isolation, re-serving, old-device prompts & group admin TOFU ---------------------------

    private static void setupAccount1() {
        TLRPC.TL_user me2 = user(ME2, "Роман", "Второй", "roman_second");
        me2.self = true;
        me2.phone = "79990000002";
        me2.flags |= 16 | 1024;
        ConnectionsManager.getInstance(1).setUserId(ME2);
        UserConfig config1 = UserConfig.getInstance(1);
        config1.clearConfig();
        config1.syncContacts = false;
        config1.setCurrentUser(me2);
        config1.saveConfig(true);
        MessagesStorage storage1 = MessagesStorage.getInstance(1);
        storage1.cleanup(true);

        TLRPC.TL_messages_dialogs d = new TLRPC.TL_messages_dialogs();
        d.users.add(me2);
        d.users.add(user(PEER, "Тимофей", "Второй", "timofey_test"));
        d.chats.add(group());
        dialog(d, PEER, 110, "Старое во втором аккаунте", 5000);
        dialog(d, GROUP, 60, "Старое в группе второго аккаунта", 4000);
        storage1.putUsersAndChats(d.users, d.chats, true, true);
        MessagesController mc1 = MessagesController.getInstance(1);
        mc1.putUsers(d.users, false);
        mc1.putChats(d.chats, false);
        storage1.putDialogs(d, 0);
        config1.setDialogsLoadOffset(0, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, 1);
        config1.setDialogsLoadOffset(1, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, 1);
        config1.saveConfig(false);
        UserConfig.selectedAccount = 0;
        UserConfig.getInstance(0).saveConfig(false);
    }

    private static void multiAccountAndTrust() throws Exception {
        log("== multiAccountAndTrust");
        // 1. Multi-account isolation on the same DM (PEER) and same GROUP
        ui(SpiderE2E::setupAccount1);
        sleep(1000);
        check("account 1 is activated alongside account 0",
                UserConfig.getInstance(0).getClientUserId() == ME && UserConfig.getInstance(1).getClientUserId() == ME2,
                UserConfig.getInstance(0).getClientUserId() + " / " + UserConfig.getInstance(1).getClientUserId());
        check("DM wireChatIds are distinct per account",
                Spidergram.wireChatId(ME, PEER) != Spidergram.wireChatId(ME2, PEER)
                        && Spidergram.wireChatId(ME, PEER) == Spidergram.wireChatId(PEER, ME)
                        && Spidergram.wireChatId(ME2, PEER) == Spidergram.wireChatId(PEER, ME2),
                Spidergram.wireChatId(ME, PEER) + " vs " + Spidergram.wireChatId(ME2, PEER));

        SpiderControl.Identity peerDevAcc1 = SpiderControl.Identity.generate(PEER);
        SpiderAuto.e2eJoin(PEER, ME2, peerDevAcc1.bundle);
        SpiderAuto.e2eJoin(GROUP, ME2, peerDevAcc1.bundle);
        List<SpiderKeys.Key> acc0PeerKeys = SpiderKeys.keys(ME, PEER);
        List<SpiderKeys.Key> acc1PeerKeys = SpiderKeys.keys(ME2, PEER);
        check("account 0 and account 1 have separate keys for shared DM",
                !acc0PeerKeys.isEmpty() && !acc1PeerKeys.isEmpty() && acc0PeerKeys.get(0).keyId != acc1PeerKeys.get(0).keyId,
                acc0PeerKeys.size() + " / " + acc1PeerKeys.size());
        check("both accounts have keys for shared group",
                SpiderKeys.hasKeys(0, GROUP) && SpiderKeys.hasKeys(1, GROUP),
                SpiderKeys.hasKeys(0, GROUP) + " / " + SpiderKeys.hasKeys(1, GROUP));

        // Lock marks are isolated per account
        SpiderMarks.mark(ME, PEER, 91001);
        SpiderMarks.mark(ME2, PEER, 91002);
        check("lock marks are isolated per account",
                SpiderMarks.isEncrypted(0, PEER, 91001) && !SpiderMarks.isEncrypted(0, PEER, 91002)
                        && SpiderMarks.isEncrypted(1, PEER, 91002) && !SpiderMarks.isEncrypted(1, PEER, 91001),
                null);

        // Deserialization under account 0 vs account 1 decrypts only the matching account's ciphertext
        SpiderKeys.Key k0 = acc0PeerKeys.get(0);
        SpiderKeys.Key k1 = acc1PeerKeys.get(0);
        ArrayList<TLRPC.MessageEntity> noEnt = new ArrayList<>();
        String wireAcc0 = SpiderCodec.seal(k0.aeadKey, k0.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME, PEER), PEER,
                Spidergram.Body.pack(PEER, "Секрет для аккаунта 0", noEnt, null, null), false, true);
        String wireAcc1 = SpiderCodec.seal(k1.aeadKey, k1.keyId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.wireChatId(ME2, PEER), PEER,
                Spidergram.Body.pack(PEER, "Секрет для аккаунта 1", noEnt, null, null), false, true);
        TLRPC.Message dec0on0 = fromTelegram(0, PEER, PEER, 91011, wireAcc0, now());
        TLRPC.Message dec0on1 = fromTelegram(1, PEER, PEER, 91012, wireAcc0, now());
        TLRPC.Message dec1on1 = fromTelegram(1, PEER, PEER, 91013, wireAcc1, now());
        TLRPC.Message dec1on0 = fromTelegram(0, PEER, PEER, 91014, wireAcc1, now());
        check("each account decrypts only its own DM ciphertext",
                "Секрет для аккаунта 0".equals(dec0on0.message) && !dec0on1.message.contains("Секрет")
                        && "Секрет для аккаунта 1".equals(dec1on1.message) && !dec1on0.message.contains("Секрет"),
                dec0on0.message + " | " + dec1on1.message);

        // Logging out a 3rd account wipes only that account, leaving account 0 & account 1 untouched
        SpiderAuto.e2eJoin(PEER, ME3, peerDevAcc1.bundle);
        SpiderMarks.mark(ME3, PEER, 91003);
        check("temporary account 3 has keys and marks before forget",
                SpiderKeys.hasKeysForUid(ME3, PEER) && SpiderAuto.isAuto(ME3, PEER) && SpiderMarks.isEncrypted(ME3, PEER, 91003), null);
        SpiderAuto.forgetAccount(ME3);
        check("forgetAccount wipes account 3 while keeping account 0 and 1 intact",
                !SpiderKeys.hasKeysForUid(ME3, PEER) && !SpiderAuto.isAuto(ME3, PEER) && !SpiderMarks.isEncrypted(ME3, PEER, 91003)
                        && SpiderKeys.hasKeysForUid(ME, PEER) && SpiderAuto.isAuto(ME, PEER) && SpiderMarks.isEncrypted(ME, PEER, 91001)
                        && SpiderKeys.hasKeysForUid(ME2, PEER) && SpiderAuto.isAuto(ME2, PEER) && SpiderMarks.isEncrypted(ME2, PEER, 91002),
                null);

        // 2. Re-serving keys on fresh ANNOUNCE after a trusted device loses its keys (same deviceId)
        TLRPC.TL_channel rekeyChat = group();
        rekeyChat.id = GROUP_REKEY_ID;
        rekeyChat.title = "Тест перевыдачи";
        TLRPC.TL_channel joinChat = group();
        joinChat.id = GROUP_JOIN_ID;
        joinChat.title = "Тест входа в группу";
        joinChat.creator = false;
        joinChat.admin_rights = null;
        ArrayList<TLRPC.Chat> synthChats = new ArrayList<>();
        synthChats.add(rekeyChat);
        synthChats.add(joinChat);
        ui(() -> MessagesController.getInstance(0).putChats(synthChats, false));
        sleep(300);

        SpiderControl.Identity rekeyPeer = SpiderControl.Identity.generate(888001L);
        SpiderAuto.e2eJoin(GROUP_REKEY, ME, rekeyPeer.bundle);
        SpiderKeys.Key rekeyKey = SpiderKeys.keys(ME, GROUP_REKEY).get(0);
        SpiderAuto.Self myRekey = SpiderAuto.self(ME, GROUP_REKEY);
        // Pretend we already served rekeyPeer 30 seconds ago (populates st.served)
        List<String> priorServe = SpiderControl.keys(myRekey.identity, GROUP_REKEY, rekeyKey.created, rekeyKey.secret, rekeyKey.keyId, Collections.singletonList(rekeyPeer.bundle));
        fromTelegram(0, GROUP_REKEY, ME, 92001, priorServe.get(0), now() - 30);
        // Now rekeyPeer loses its keys and sends a fresh ANNOUNCE with the SAME deviceId
        wires.clear();
        String freshAnn = SpiderControl.announce(rekeyPeer, GROUP_REKEY, now());
        fromTelegram(0, GROUP_REKEY, 888001L, 92002, freshAnn, now());
        await("fresh ANNOUNCE re-serves group key to same deviceId", 15000, () -> {
            for (String w : wires) {
                byte[] raw = SpiderCodec.unwrapBytes(w);
                if (raw != null && raw.length >= 2 && raw[1] == SpiderControl.TYPE_KEYS) {
                    SpiderControl.Keys parsed = SpiderControl.parseKeys(raw, rekeyPeer);
                    if (parsed != null && parsed.chatId == GROUP_REKEY && parsed.secretForMe != null
                            && java.util.Arrays.equals(parsed.secretForMe, rekeyKey.secret)) {
                        return true;
                    }
                }
            }
            return false;
        }, () -> "wires=" + wires.size());

        // 3. Fresh keyless group join: no bogus old-device prompt, non-admin held dedupe, admin key auto-accept (TOFU)
        final long adminUid = 888002L;
        final long regularUid = 888003L;
        final long memberUid = 888004L;
        ui(() -> {
            ArrayList<TLRPC.User> u = new ArrayList<>();
            u.add(user(adminUid, "Админ", "Группы", "admin_test"));
            u.add(user(regularUid, "Обычный", "Участник", "reg_test"));
            u.add(user(memberUid, "Третий", "Участник", "mem_test"));
            MessagesController mc = MessagesController.getInstance(0);
            mc.putUsers(u, false);
            androidx.collection.LongSparseArray<TLRPC.ChannelParticipant> admins = new androidx.collection.LongSparseArray<>();
            TLRPC.TL_channelParticipantCreator creator = new TLRPC.TL_channelParticipantCreator();
            creator.user_id = adminUid;
            creator.peer = new TLRPC.TL_peerUser();
            creator.peer.user_id = adminUid;
            admins.put(adminUid, creator);
            mc.processLoadedChannelAdmins(admins, GROUP_JOIN_ID, false);
        });
        sleep(300);

        // Admin had already started encryption in GROUP_JOIN -> seeing admin's traffic makes maybeJoin() join keyless
        SpiderControl.Identity adminPeer = SpiderControl.Identity.generate(adminUid);
        fromTelegram(0, GROUP_JOIN, adminUid, 93000, SpiderControl.announce(adminPeer, GROUP_JOIN, now() - 4000), now() - 4000);
        int joinRes = SpiderAuto.maybeJoin(0, GROUP_JOIN);
        check("fresh group joins keyless via maybeJoin", joinRes == SpiderAuto.JOINED && !SpiderKeys.hasKeys(0, GROUP_JOIN), "joinRes=" + joinRes);
        // Feed historical ANNOUNCE from our own pre-logout device (1 hour before join)
        SpiderControl.Identity oldSelf = SpiderControl.Identity.generate(ME);
        String oldSelfAnn = SpiderControl.announce(oldSelf, GROUP_JOIN, now() - 3600);
        TLRPC.Message oldSelfMsg = fromTelegram(0, GROUP_JOIN, ME, 93001, oldSelfAnn, now() - 3600);
        check("historical self ANNOUNCE shows old-device label",
                oldSelfMsg.message != null && oldSelfMsg.message.contains("прежнее устройство"), oldSelfMsg.message);
        check("keyless device does not prompt to approve historical self device",
                SpiderAuto.needsDecision(0, GROUP_JOIN).isEmpty(), SpiderAuto.needsDecision(0, GROUP_JOIN).size());
        boolean foundOldFlag = false;
        for (SpiderAuto.Device dev : SpiderAuto.devices(0, GROUP_JOIN)) {
            if (oldSelf.bundle.key().equals(dev.key)) {
                foundOldFlag = dev.historical;
            }
        }
        check("historical self device is marked historical", foundOldFlag, null);
        check("keyless device cannot approve old self device",
                "no_key".equals(SpiderAuto.approve(0, GROUP_JOIN, oldSelf.bundle.key())),
                SpiderAuto.approve(0, GROUP_JOIN, oldSelf.bundle.key()));

        // Non-admin sends 2 key epochs: both held, 2nd deduped, key NOT auto-accepted
        SpiderAuto.Self myJoinSelf = SpiderAuto.self(ME, GROUP_JOIN);
        SpiderControl.Identity regularPeer = SpiderControl.Identity.generate(regularUid);
        byte[] fakeSecret1 = SpiderCrypto.randomBytes(32);
        byte[] fakeSecret2 = SpiderCrypto.randomBytes(32);
        int fakeId1 = new SpiderKeys.Key(0, GROUP_JOIN, fakeSecret1, 0).keyId;
        int fakeId2 = new SpiderKeys.Key(0, GROUP_JOIN, fakeSecret2, 0).keyId;
        String regKeys1 = SpiderControl.keys(regularPeer, GROUP_JOIN, now() - 10, fakeSecret1, fakeId1, Collections.singletonList(myJoinSelf.identity.bundle)).get(0);
        String regKeys2 = SpiderControl.keys(regularPeer, GROUP_JOIN, now() - 1000, fakeSecret2, fakeId2, Collections.singletonList(myJoinSelf.identity.bundle)).get(0);
        TLRPC.Message regMsg1 = fromTelegram(0, GROUP_JOIN, regularUid, 93002, regKeys1, now() - 5);
        TLRPC.Message regMsg2 = fromTelegram(0, GROUP_JOIN, regularUid, 93003, regKeys2, now() - 4);
        check("non-admin key is held and not auto-accepted",
                !SpiderKeys.hasKeys(0, GROUP_JOIN) && regMsg1.message.contains("Обычный") && SpiderStrings.CONTROL_KEYS_HELD_EXTRA.equals(regMsg2.message),
                regMsg1.message + " || " + regMsg2.message);
        List<SpiderAuto.Device> pendingAfterReg = SpiderAuto.needsDecision(0, GROUP_JOIN);
        check("non-admin who sent key appears in needsDecision",
                pendingAfterReg.size() == 1 && regularPeer.bundle.key().equals(pendingAfterReg.get(0).key) && pendingAfterReg.get(0).sentKey,
                pendingAfterReg.size());

        // Admin sends current key + history key, plus had previously vouched for memberPeer
        SpiderControl.Identity memberPeer = SpiderControl.Identity.generate(memberUid);
        fromTelegram(0, GROUP_JOIN, memberUid, 93004, SpiderControl.announce(memberPeer, GROUP_JOIN, now() - 500), now() - 500);
        byte[] vouchRaw = SpiderControl.vouchBytes(adminPeer, GROUP_JOIN, memberPeer.bundle, SpiderControl.VERDICT_APPROVE, now() - 400);
        fromTelegram(0, GROUP_JOIN, adminUid, 93005, SpiderCodec.wrapBytes(vouchRaw), now() - 400);

        byte[] adminSecretCur = SpiderCrypto.randomBytes(32);
        byte[] adminSecretOld = SpiderCrypto.randomBytes(32);
        int adminKeyIdCur = new SpiderKeys.Key(0, GROUP_JOIN, adminSecretCur, 0).keyId;
        int adminKeyIdOld = new SpiderKeys.Key(0, GROUP_JOIN, adminSecretOld, 0).keyId;
        String admKeysCur = SpiderControl.keys(adminPeer, GROUP_JOIN, now() - 60, adminSecretCur, adminKeyIdCur, Collections.singletonList(myJoinSelf.identity.bundle)).get(0);
        String admKeysOld = SpiderControl.keys(adminPeer, GROUP_JOIN, now() - 86400, adminSecretOld, adminKeyIdOld, Collections.singletonList(myJoinSelf.identity.bundle)).get(0);
        TLRPC.Message admMsgCur = fromTelegram(0, GROUP_JOIN, adminUid, 93006, admKeysCur, now() - 2);
        TLRPC.Message admMsgOld = fromTelegram(0, GROUP_JOIN, adminUid, 93007, admKeysOld, now() - 1);
        check("admin key auto-accepted immediately (TOFU) and history epoch labelled separately",
                SpiderKeys.hasKeys(0, GROUP_JOIN) && SpiderKeys.keys(ME, GROUP_JOIN).size() == 2
                        && SpiderStrings.CONTROL_KEYS_MINE.equals(admMsgCur.message)
                        && SpiderStrings.CONTROL_KEYS_HISTORY.equals(admMsgOld.message),
                "keys=" + SpiderKeys.keys(ME, GROUP_JOIN).size() + " cur=" + admMsgCur.message + " old=" + admMsgOld.message);

        int adminState = -1, memberState = -1;
        for (SpiderAuto.Device dev : SpiderAuto.devices(0, GROUP_JOIN)) {
            if (adminPeer.bundle.key().equals(dev.key)) adminState = dev.state;
            if (memberPeer.bundle.key().equals(dev.key)) memberState = dev.state;
        }
        check("admin and transitively vouched member are trusted after admin key bootstrap",
                adminState == SpiderAuto.STATE_TRUSTED && memberState == SpiderAuto.STATE_TRUSTED,
                "admin=" + adminState + " member=" + memberState);

        // Self (non-admin) can still locally reject the auto-accepted admin and cascade to member without broadcasting a group VOUCH
        wires.clear();
        SpiderAuto.reject(0, GROUP_JOIN, adminPeer.bundle.key());
        int adminAfter = -1, memberAfter = -1;
        for (SpiderAuto.Device dev : SpiderAuto.devices(0, GROUP_JOIN)) {
            if (adminPeer.bundle.key().equals(dev.key)) adminAfter = dev.state;
            if (memberPeer.bundle.key().equals(dev.key)) memberAfter = dev.state;
        }
        check("non-admin rejecting auto-accepted admin revokes locally and cascades to member",
                adminAfter == SpiderAuto.STATE_REJECTED && memberAfter != SpiderAuto.STATE_TRUSTED,
                "admin=" + adminAfter + " member=" + memberAfter);
        sleep(300);
        boolean nonAdminBroadcastVouch = false;
        for (String w : wires) {
            byte[] raw = SpiderCodec.unwrapBytes(w);
            if (raw != null && raw.length >= 2 && raw[1] == SpiderControl.TYPE_VOUCH) {
                nonAdminBroadcastVouch = true;
            }
        }
        check("non-admin local rejection of auto-accepted admin does not broadcast group VOUCH", !nonAdminBroadcastVouch, wires.size());

        // 4. Group admin TOFU once keys are already held: ONLY pre-existing (historical) admin devices auto-accept;
        //    brand-new admin devices are held with a prompt and autoAccepted stays empty.
        final long admin2Uid = 888005L;
        final long admin3Uid = 888008L;
        final long admin4Uid = 888014L;
        ui(() -> {
            MessagesController mc = MessagesController.getInstance(0);
            ArrayList<TLRPC.User> u = new ArrayList<>();
            u.add(user(admin2Uid, "Второй", "Админ", "admin2_test"));
            u.add(user(admin3Uid, "Новый", "Админ", "admin3_test"));
            u.add(user(admin4Uid, "Редактор", "Админ", "admin4_test"));
            mc.putUsers(u, false);
            androidx.collection.LongSparseArray<TLRPC.ChannelParticipant> admins2 = new androidx.collection.LongSparseArray<>();
            TLRPC.TL_channelParticipantCreator c1 = new TLRPC.TL_channelParticipantCreator();
            c1.user_id = adminUid;
            c1.peer = new TLRPC.TL_peerUser();
            c1.peer.user_id = adminUid;
            admins2.put(adminUid, c1);
            TLRPC.TL_channelParticipantAdmin c2 = new TLRPC.TL_channelParticipantAdmin();
            c2.user_id = admin2Uid;
            c2.peer = new TLRPC.TL_peerUser();
            c2.peer.user_id = admin2Uid;
            admins2.put(admin2Uid, c2);
            TLRPC.TL_channelParticipantAdmin c3 = new TLRPC.TL_channelParticipantAdmin();
            c3.user_id = admin3Uid;
            c3.peer = new TLRPC.TL_peerUser();
            c3.peer.user_id = admin3Uid;
            admins2.put(admin3Uid, c3);
            TLRPC.TL_channelParticipantAdmin c4 = new TLRPC.TL_channelParticipantAdmin();
            c4.user_id = admin4Uid;
            c4.peer = new TLRPC.TL_peerUser();
            c4.peer.user_id = admin4Uid;
            admins2.put(admin4Uid, c4);
            mc.processLoadedChannelAdmins(admins2, GROUP_JOIN_ID, false);
        });
        sleep(300);

        // 4a. Negative test: brand-new admin device (first appeared after join) while this phone already has keys -> HELD, prompted, autoAccepted empty
        SpiderControl.Identity newAdminPeer = SpiderControl.Identity.generate(admin3Uid);
        byte[] newAdminSecret = SpiderCrypto.randomBytes(32);
        int newAdminKeyId = new SpiderKeys.Key(0, GROUP_JOIN, newAdminSecret, 0).keyId;
        String newAdmKeys = SpiderControl.keys(newAdminPeer, GROUP_JOIN, now(), newAdminSecret, newAdminKeyId, Collections.singletonList(myJoinSelf.identity.bundle)).get(0);
        TLRPC.Message newAdmMsg = fromTelegram(0, GROUP_JOIN, admin3Uid, 93008, newAdmKeys, now());
        boolean newAdminPrompted = false;
        for (SpiderAuto.Device d : SpiderAuto.needsDecision(0, GROUP_JOIN)) {
            if (newAdminPeer.bundle.key().equals(d.key) && d.sentKey) {
                newAdminPrompted = true;
            }
        }
        boolean anyAutoAccepted = false;
        for (SpiderAuto.Device d : SpiderAuto.devices(0, GROUP_JOIN)) {
            if (d.autoAccepted) {
                anyAutoAccepted = true;
            }
        }
        check("new admin device after join is held with prompt and autoAccepted stays empty when keys already exist",
                SpiderKeys.byId(ME, newAdminKeyId) == null
                        && newAdmMsg.message != null && newAdmMsg.message.contains("подтвердите отправителя")
                        && newAdminPrompted && !anyAutoAccepted,
                "hasKey=" + (SpiderKeys.byId(ME, newAdminKeyId) != null) + " prompted=" + newAdminPrompted
                        + " autoAcc=" + anyAutoAccepted + " msg=" + newAdmMsg.message);
        // Spoofed backdated backup-channel ANNOUNCE must NOT turn newAdminPeer into a historical device
        SpiderAuto.onRelayControl(ME, GROUP_JOIN, admin3Uid, SpiderControl.announce(newAdminPeer, GROUP_JOIN, now() - 5000), now() - 5000);
        SpiderAuto.onChatOpened(0, GROUP_JOIN);
        check("backdated backup-channel ANNOUNCE cannot bypass historical check for new admin device",
                SpiderKeys.byId(ME, newAdminKeyId) == null, null);
        // Editing a pre-join message into ANNOUNCE of already-held newAdminPeer (edit_date = now) must NOT auto-accept held key
        fromTelegram(0, GROUP_JOIN, admin3Uid, 93017, SpiderControl.announce(newAdminPeer, GROUP_JOIN, now()), now() - 4000, now());
        check("edited pre-join ANNOUNCE after held KEYS cannot bypass historical check",
                SpiderKeys.byId(ME, newAdminKeyId) == null, null);
        // Negative test (edit_date bypass): admin had a pre-join message, edits it now into ANNOUNCE of a new device, then sends KEYS -> held, in needsDecision, autoAccepted empty
        fromTelegram(0, GROUP_JOIN, admin4Uid, 93015, "Сообщение до подключения телефона", now() - 4000);
        SpiderControl.Identity editAdminPeer = SpiderControl.Identity.generate(admin4Uid);
        fromTelegram(0, GROUP_JOIN, admin4Uid, 93015, SpiderControl.announce(editAdminPeer, GROUP_JOIN, now()), now() - 4000, now());
        byte[] editAdminSecret = SpiderCrypto.randomBytes(32);
        int editAdminKeyId = new SpiderKeys.Key(0, GROUP_JOIN, editAdminSecret, 0).keyId;
        String editAdmKeys = SpiderControl.keys(editAdminPeer, GROUP_JOIN, now(), editAdminSecret, editAdminKeyId, Collections.singletonList(myJoinSelf.identity.bundle)).get(0);
        TLRPC.Message editAdmMsg = fromTelegram(0, GROUP_JOIN, admin4Uid, 93016, editAdmKeys, now());
        boolean editAdminPrompted = false;
        for (SpiderAuto.Device d : SpiderAuto.needsDecision(0, GROUP_JOIN)) {
            if (editAdminPeer.bundle.key().equals(d.key) && d.sentKey) {
                editAdminPrompted = true;
            }
        }
        boolean anyAutoAccAfterEdit = false;
        for (SpiderAuto.Device d : SpiderAuto.devices(0, GROUP_JOIN)) {
            if (d.autoAccepted) {
                anyAutoAccAfterEdit = true;
            }
        }
        check("edited pre-join message turned into ANNOUNCE cannot auto-accept new admin device when keys already exist",
                SpiderKeys.byId(ME, editAdminKeyId) == null
                        && editAdmMsg.message != null && editAdmMsg.message.contains("подтвердите отправителя")
                        && editAdminPrompted && !anyAutoAccAfterEdit,
                "hasKey=" + (SpiderKeys.byId(ME, editAdminKeyId) != null) + " prompted=" + editAdminPrompted
                        + " autoAcc=" + anyAutoAccAfterEdit + " msg=" + editAdmMsg.message);

        // 4b. Second admin device that ALREADY existed in Telegram history before this phone joined: that alone is the word of the servers...
        SpiderControl.Identity admin2Peer = SpiderControl.Identity.generate(admin2Uid);
        fromTelegram(0, GROUP_JOIN, admin2Uid, 93009, SpiderControl.announce(admin2Peer, GROUP_JOIN, now() - 3600), now() - 3600);
        byte[] unprovenSecret = SpiderCrypto.randomBytes(32);
        int unprovenKeyId = new SpiderKeys.Key(0, GROUP_JOIN, unprovenSecret, 0).keyId;
        fromTelegram(0, GROUP_JOIN, admin2Uid, 93019, SpiderControl.keys(admin2Peer, GROUP_JOIN, now() - 20, unprovenSecret, unprovenKeyId, Collections.singletonList(myJoinSelf.identity.bundle)).get(0), now() - 20);
        check("an admin's device from old messages is not accepted without a proof", SpiderKeys.byId(ME, unprovenKeyId) == null && !SpiderAuto.isTrusted(ME, GROUP_JOIN, admin2Uid, admin2Peer.bundle.deviceId), null);
        // ... with a signed hello in the mailbox of a key nobody outside knows it is taken without a question
        SpiderAuto.onProof(ME, GROUP_JOIN, SpiderKeys.generate(ME, GROUP_JOIN).keyId, admin2Uid, admin2Peer.bundle.deviceId);
        check("with the proof the key it sent before is taken", SpiderKeys.byId(ME, unprovenKeyId) != null && SpiderAuto.isTrusted(ME, GROUP_JOIN, admin2Uid, admin2Peer.bundle.deviceId), null);
        byte[] admin2Secret = SpiderCrypto.randomBytes(32);
        int admin2KeyId = new SpiderKeys.Key(0, GROUP_JOIN, admin2Secret, 0).keyId;
        String adm2Keys = SpiderControl.keys(admin2Peer, GROUP_JOIN, now() + 5, admin2Secret, admin2KeyId, Collections.singletonList(myJoinSelf.identity.bundle)).get(0);
        TLRPC.Message adm2Msg = fromTelegram(0, GROUP_JOIN, admin2Uid, 93010, adm2Keys, now() - 5);
        check("second admin (pre-existing before join) key rotation auto-accepts without prompt when device already has keys",
                SpiderKeys.byId(ME, admin2KeyId) != null && SpiderStrings.CONTROL_KEYS_MINE.equals(adm2Msg.message),
                "hasKey=" + (SpiderKeys.byId(ME, admin2KeyId) != null) + " msg=" + adm2Msg.message);

        // 4c. Anonymous admins: reject new unpinned devices/keys; accept KEYS only from an already-pinned admin device
        SpiderControl.Identity anonNewPeer = SpiderControl.Identity.generate(admin2Uid);
        TLRPC.Message anonNewMsg = fromTelegram(0, GROUP_JOIN, GROUP_JOIN, 93011,
                SpiderControl.announce(anonNewPeer, GROUP_JOIN, now()), now());
        boolean anonNewInDevices = false;
        for (SpiderAuto.Device d : SpiderAuto.devices(0, GROUP_JOIN)) {
            if (anonNewPeer.bundle.key().equals(d.key)) {
                anonNewInDevices = true;
            }
        }
        check("anonymous ANNOUNCE with new key is rejected and never pinned",
                SpiderStrings.CONTROL_ANON_UNKNOWN.equals(anonNewMsg.message)
                        && SpiderAuto.pinned(admin2Uid, anonNewPeer.bundle.deviceId) == null
                        && !anonNewInDevices,
                anonNewMsg.message);
        // Spoofed anonymous ANNOUNCE reusing pinned admin2Peer's deviceId with a different Ed25519 key -> CONTROL_FORGED
        SpiderControl.Identity spoofGen = SpiderControl.Identity.generate(admin2Uid);
        SpiderControl.Identity spoofSameId = new SpiderControl.Identity(
                new SpiderControl.Bundle(admin2Uid, admin2Peer.bundle.deviceId, spoofGen.bundle.ed25519, spoofGen.bundle.x25519, spoofGen.bundle.mlkem),
                spoofGen.ed25519Private, spoofGen.x25519Private, spoofGen.mlkemPrivate);
        TLRPC.Message anonSpoofMsg = fromTelegram(0, GROUP_JOIN, GROUP_JOIN, 93012,
                SpiderControl.announce(spoofSameId, GROUP_JOIN, now()), now());
        check("anonymous ANNOUNCE spoofing pinned deviceId with wrong key is rejected as forged",
                SpiderStrings.CONTROL_FORGED.equals(anonSpoofMsg.message), anonSpoofMsg.message);
        // Anonymous KEYS from already-pinned non-admin when admin list is known -> CONTROL_FORGED
        byte[] anonRegSecret = SpiderCrypto.randomBytes(32);
        int anonRegKeyId = new SpiderKeys.Key(0, GROUP_JOIN, anonRegSecret, 0).keyId;
        String anonRegKeys = SpiderControl.keys(regularPeer, GROUP_JOIN, now(), anonRegSecret, anonRegKeyId, Collections.singletonList(myJoinSelf.identity.bundle)).get(0);
        TLRPC.Message anonRegMsg = fromTelegram(0, GROUP_JOIN, GROUP_JOIN, 93013, anonRegKeys, now());
        check("anonymous KEYS claiming non-admin is rejected as forged when admins are known",
                SpiderStrings.CONTROL_FORGED.equals(anonRegMsg.message) && SpiderKeys.byId(ME, anonRegKeyId) == null,
                anonRegMsg.message);
        // Anonymous KEYS from already-pinned admin2Peer (same userId:deviceId + Ed25519) -> accepted!
        byte[] anonAdmSecret = SpiderCrypto.randomBytes(32);
        int anonAdmKeyId = new SpiderKeys.Key(0, GROUP_JOIN, anonAdmSecret, 0).keyId;
        String anonAdmKeys = SpiderControl.keys(admin2Peer, GROUP_JOIN, now() + 60, anonAdmSecret, anonAdmKeyId, Collections.singletonList(myJoinSelf.identity.bundle)).get(0);
        TLRPC.Message anonAdmMsg = fromTelegram(0, GROUP_JOIN, GROUP_JOIN, 93014, anonAdmKeys, now());
        check("anonymous KEYS from already-pinned admin device is accepted",
                SpiderKeys.byId(ME, anonAdmKeyId) != null && SpiderStrings.CONTROL_KEYS_MINE.equals(anonAdmMsg.message),
                "hasKey=" + (SpiderKeys.byId(ME, anonAdmKeyId) != null) + " msg=" + anonAdmMsg.message);

        // 5. Late backup-channel ANNOUNCE (fromRelay) must NOT trigger duplicate KEYS after an earlier serve
        wires.clear();
        String staleRelayAnn = SpiderControl.announce(rekeyPeer, GROUP_REKEY, now() - 600);
        // Pretend another member already served rekeyKey to rekeyPeer at now - 200 (after now - 600)
        List<String> servedAt200 = SpiderControl.keys(myRekey.identity, GROUP_REKEY, rekeyKey.created, rekeyKey.secret, rekeyKey.keyId, Collections.singletonList(rekeyPeer.bundle));
        fromTelegram(0, GROUP_REKEY, ME, 92003, servedAt200.get(0), now() - 200);
        wires.clear();
        SpiderAuto.onRelayControl(ME, GROUP_REKEY, 888001L, staleRelayAnn, now() - 600);
        sleep(6000);
        boolean dupRelayServe = false;
        for (String w : wires) {
            byte[] raw = SpiderCodec.unwrapBytes(w);
            if (raw != null && raw.length >= 2 && raw[1] == SpiderControl.TYPE_KEYS) {
                SpiderControl.Keys parsed = SpiderControl.parseKeys(raw, rekeyPeer);
                if (parsed != null && parsed.chatId == GROUP_REKEY) {
                    dupRelayServe = true;
                }
            }
        }
        check("late backup-channel ANNOUNCE older than last serve does NOT spam duplicate KEYS", !dupRelayServe, wires.size());

        // 6. Unknown-key ciphertext arriving before its KEYS (newest-first) clears askedKeys/needAnnounce once key arrives
        byte[] rotSecret = SpiderCrypto.randomBytes(32);
        SpiderKeys.Key rotKeyObj = new SpiderKeys.Key(ME, GROUP_REKEY, rotSecret, now());
        String rotCipher = SpiderCodec.seal(rotKeyObj.aeadKey, rotKeyObj.keyId, SpiderCodec.CONTEXT_MESSAGE, GROUP_REKEY, 888001L,
                Spidergram.Body.pack(888001L, "after rotate", null, null, null));
        fromTelegram(0, GROUP_REKEY, 888001L, 92004, rotCipher, now());
        // Now the KEYS packet for rotKeyObj arrives
        String rotKeysMsg = SpiderControl.keys(rekeyPeer, GROUP_REKEY, now(), rotSecret, rotKeyObj.keyId, Collections.singletonList(myRekey.identity.bundle)).get(0);
        TLRPC.Message rotKeysFirst = fromTelegram(0, GROUP_REKEY, 888001L, 92005, rotKeysMsg, now());
        TLRPC.Message rotKeysDup = fromTelegram(0, GROUP_REKEY, 888001L, 92006, rotKeysMsg, now());
        check("rotated key accepted once and duplicate KEYS does not re-show key-received",
                SpiderKeys.byId(ME, rotKeyObj.keyId) != null
                        && SpiderStrings.CONTROL_KEYS_MINE.equals(rotKeysFirst.message)
                        && !SpiderStrings.CONTROL_KEYS_MINE.equals(rotKeysDup.message),
                "first=" + rotKeysFirst.message + " dup=" + rotKeysDup.message);

        // 7. Forwarded encrypted ciphertext & foreign CONTROL into an unencrypted DM must NOT auto-join
        final long plainDmUid = 888009L;
        ui(() -> {
            ArrayList<TLRPC.User> u = new ArrayList<>();
            u.add(user(plainDmUid, "Обычный", "Собеседник", "plain_dm_test"));
            MessagesController.getInstance(0).putUsers(u, false);
        });
        sleep(200);
        TLRPC.TL_message fwdEncrypted = new TLRPC.TL_message();
        fwdEncrypted.id = 94001;
        fwdEncrypted.date = now();
        fwdEncrypted.peer_id = new TLRPC.TL_peerUser();
        fwdEncrypted.peer_id.user_id = plainDmUid;
        fwdEncrypted.from_id = fwdEncrypted.peer_id;
        fwdEncrypted.fwd_from = new TLRPC.TL_messageFwdHeader();
        fwdEncrypted.fwd_from.date = now() - 60;
        fwdEncrypted.message = rotCipher;
        int prevAccFwd = Spidergram.pushAccount(0);
        try {
            Spidergram.onMessage(fwdEncrypted);
        } finally {
            Spidergram.popAccount(prevAccFwd);
        }
        // Foreign GROUP_REKEY ANNOUNCE forwarded into plainDmUid without fwd_from
        fromTelegram(0, plainDmUid, plainDmUid, 94002, freshAnn, now());
        check("forwarded ciphertext and foreign CONTROL do not auto-join unencrypted DM",
                SpiderAuto.maybeJoin(0, plainDmUid) == SpiderAuto.NOT_JOINED && !SpiderAuto.isAuto(ME, plainDmUid), null);

        // 8. Outgoing DM message with server-omitted from_id (TLdeserialize fills peer_id) still decrypts as ownerUid
        SpiderKeys.Key dmKey = SpiderKeys.keys(ME, PEER).get(0);
        String outDmCipher = SpiderCodec.seal(dmKey.aeadKey, dmKey.keyId, SpiderCodec.CONTEXT_MESSAGE,
                Spidergram.wireChatId(ME, PEER), ME, Spidergram.Body.pack(ME, "Исходящее из истории", null, null, null));
        TLRPC.TL_message outDmMsg = new TLRPC.TL_message();
        outDmMsg.id = 94010;
        outDmMsg.date = now();
        outDmMsg.out = true;
        outDmMsg.peer_id = new TLRPC.TL_peerUser();
        outDmMsg.peer_id.user_id = PEER;
        outDmMsg.from_id = outDmMsg.peer_id; // exact TLRPC.Message.TLdeserialize fallback when from_id was omitted
        outDmMsg.message = outDmCipher;
        int prevAccOut = Spidergram.pushAccount(0);
        try {
            Spidergram.onMessage(outDmMsg);
        } finally {
            Spidergram.popAccount(prevAccOut);
        }
        check("outgoing DM message with omitted from_id decrypts cleanly",
                "Исходящее из истории".equals(outDmMsg.message), outDmMsg.message);

        // 9. disable() + enable() preserves rejected devices (never resurrects rejected attacker)
        SpiderAuto.disable(ME, GROUP_JOIN);
        check("GROUP_JOIN reports isAuto=false when disabled", !SpiderAuto.isAuto(ME, GROUP_JOIN), null);
        SpiderAuto.enable(0, GROUP_JOIN);
        int adminAfterReenable = -1;
        for (SpiderAuto.Device dev : SpiderAuto.devices(0, GROUP_JOIN)) {
            if (adminPeer.bundle.key().equals(dev.key)) adminAfterReenable = dev.state;
        }
        check("re-enabling auto-exchange preserves previously rejected devices",
                adminAfterReenable == SpiderAuto.STATE_REJECTED, "state=" + adminAfterReenable);

        // 10. Timestamped removedAt: old ANNOUNCE does not resurrect kicked user; old delete does not remove rejoined user
        final long kickedUid = 888006L;
        final long rejoinedUid = 888007L;
        TLRPC.TL_messageService kickSvc = new TLRPC.TL_messageService();
        kickSvc.peer_id = new TLRPC.TL_peerChannel();
        kickSvc.peer_id.channel_id = GROUP_REKEY_ID;
        kickSvc.id = 92009;
        kickSvc.date = now() - 100;
        TLRPC.TL_messageActionChatDeleteUser kickAct = new TLRPC.TL_messageActionChatDeleteUser();
        kickAct.user_id = kickedUid;
        kickSvc.action = kickAct;
        SpiderE2EV2.whoIsHere.put(GROUP_REKEY + ":" + kickedUid, "absent");
        SpiderAuto.onService(ME, kickSvc);
        SpiderControl.Identity kickedPeer = SpiderControl.Identity.generate(kickedUid);
        fromTelegram(0, GROUP_REKEY, kickedUid, 92010, SpiderControl.announce(kickedPeer, GROUP_REKEY, now() - 500), now() - 500);
        await("old ANNOUNCE in history does not resurrect kicked user", 60000,
                () -> SpiderAuto.isRejectedOrRemoved(ME, GROUP_REKEY, kickedUid, kickedPeer.bundle.deviceId), null);

        TLRPC.TL_messageService addSvc = new TLRPC.TL_messageService();
        addSvc.peer_id = new TLRPC.TL_peerChannel();
        addSvc.peer_id.channel_id = GROUP_REKEY_ID;
        addSvc.date = now() - 50;
        TLRPC.TL_messageActionChatAddUser addAct = new TLRPC.TL_messageActionChatAddUser();
        addAct.users.add(rejoinedUid);
        addSvc.action = addAct;
        SpiderAuto.onService(ME, addSvc);
        TLRPC.TL_messageService oldKickSvc = new TLRPC.TL_messageService();
        oldKickSvc.peer_id = new TLRPC.TL_peerChannel();
        oldKickSvc.peer_id.channel_id = GROUP_REKEY_ID;
        oldKickSvc.date = now() - 200;
        TLRPC.TL_messageActionChatDeleteUser oldKickAct = new TLRPC.TL_messageActionChatDeleteUser();
        oldKickAct.user_id = rejoinedUid;
        oldKickSvc.action = oldKickAct;
        SpiderAuto.onService(ME, oldKickSvc);
        check("older leave event in newest-first history does not mark rejoined user as removed",
                !SpiderAuto.isRejectedOrRemoved(ME, GROUP_REKEY, rejoinedUid, 1L), null);

        // 11. DM fast serve (<2s, no 3-20s jitter) & DM deadlock breaker
        final long fastDmUid = 600001L; // < ME (777001), so ME is higher-uid for deadlock test too
        ui(() -> {
            ArrayList<TLRPC.User> u = new ArrayList<>();
            u.add(user(fastDmUid, "Быстрая", "Личка", "fast_dm_test"));
            MessagesController.getInstance(0).putUsers(u, false);
        });
        sleep(200);
        // 11a: DM fast serve when ME holds key
        SpiderControl.Identity fastDmPeer = SpiderControl.Identity.generate(fastDmUid);
        SpiderAuto.enable(0, fastDmUid);
        check("manual DM enable creates first key immediately", SpiderKeys.hasKeys(0, fastDmUid), null);
        wires.clear();
        String fastDmAnn = SpiderControl.announce(fastDmPeer, Spidergram.wireChatId(ME, fastDmUid), now());
        long t0 = System.currentTimeMillis();
        fromTelegram(0, fastDmUid, fastDmUid, 94020, fastDmAnn, now());
        await("DM answers fresh ANNOUNCE fast (<2s, no 3-20s jitter)", 2000, () -> {
            for (String w : wires) {
                byte[] raw = SpiderCodec.unwrapBytes(w);
                if (raw != null && raw.length >= 2 && raw[1] == SpiderControl.TYPE_KEYS) {
                    SpiderControl.Keys parsed = SpiderControl.parseKeys(raw, fastDmPeer);
                    if (parsed != null && parsed.secretForMe != null) {
                        return true;
                    }
                }
            }
            return false;
        }, () -> "elapsed=" + (System.currentTimeMillis() - t0) + "ms wires=" + wires.size());

        // 11b: DM deadlock breaker when BOTH sides have no keys (e.g. after deleting keys with old traffic)
        SpiderAuto.disable(ME, fastDmUid);
        SpiderKeys.removeAll(ME, fastDmUid);
        SpiderMarks.forget(ME, fastDmUid);
        SpiderControl.Identity deadlockPeer = SpiderControl.Identity.generate(fastDmUid);
        // Seed peer's fresh ANNOUNCE before our enable -> simulates old traffic so manual enable starts keyless
        String dlPeerAnn = SpiderControl.announce(deadlockPeer, Spidergram.wireChatId(ME, fastDmUid), now());
        fromTelegram(0, fastDmUid, fastDmUid, 94021, dlPeerAnn, now());
        SpiderAuto.enable(0, fastDmUid);
        // Feed peer's ANNOUNCE now that we are enabled without a key
        wires.clear();
        fromTelegram(0, fastDmUid, fastDmUid, 94022, dlPeerAnn, now());
        await("DM deadlock breaker generates key and sends KEYS to waiting peer", 12000, () -> {
            if (!SpiderKeys.hasKeys(0, fastDmUid)) return false;
            for (String w : wires) {
                byte[] raw = SpiderCodec.unwrapBytes(w);
                if (raw != null && raw.length >= 2 && raw[1] == SpiderControl.TYPE_KEYS) {
                    SpiderControl.Keys parsed = SpiderControl.parseKeys(raw, deadlockPeer);
                    if (parsed != null && parsed.secretForMe != null) {
                        return true;
                    }
                }
            }
            return false;
        }, () -> "hasKeys=" + SpiderKeys.hasKeys(0, fastDmUid) + " wires=" + wires.size());

        // 12. Group trust convergence: trust computed without admin list recomputes automatically once admins load
        final long seniorMemUid = 888011L;
        final long juniorAdmUid = 888012L;
        final long juniorMemUid = 888013L;
        ui(() -> {
            MessagesController mc = MessagesController.getInstance(0);
            TLRPC.TL_channel syncChat = group();
            syncChat.id = GROUP_TRUST_SYNC_ID;
            syncChat.title = "Тест сходимости доверия";
            syncChat.creator = false;
            syncChat.admin_rights = null;
            ArrayList<TLRPC.Chat> sc = new ArrayList<>();
            sc.add(syncChat);
            mc.putChats(sc, false);
            ArrayList<TLRPC.User> su = new ArrayList<>();
            su.add(user(seniorMemUid, "Старший", "Участник", "sen_mem"));
            su.add(user(juniorAdmUid, "Младший", "Админ", "jun_adm"));
            su.add(user(juniorMemUid, "Младший", "Участник", "jun_mem"));
            mc.putUsers(su, false);
        });
        sleep(300);
        SpiderAuto.e2eJoin(GROUP_TRUST_SYNC, ME);
        SpiderAuto.Self syncSelf = SpiderAuto.self(ME, GROUP_TRUST_SYNC);
        SpiderControl.Identity seniorMem = SpiderControl.Identity.generate(seniorMemUid);
        SpiderControl.Identity juniorAdm = SpiderControl.Identity.generate(juniorAdmUid);
        SpiderControl.Identity juniorMem = SpiderControl.Identity.generate(juniorMemUid);
        fromTelegram(0, GROUP_TRUST_SYNC, seniorMemUid, 95001, SpiderControl.announce(seniorMem, GROUP_TRUST_SYNC, now() - 3100), now() - 3100);
        fromTelegram(0, GROUP_TRUST_SYNC, juniorAdmUid, 95002, SpiderControl.announce(juniorAdm, GROUP_TRUST_SYNC, now() - 2100), now() - 2100);
        fromTelegram(0, GROUP_TRUST_SYNC, juniorMemUid, 95003, SpiderControl.announce(juniorMem, GROUP_TRUST_SYNC, now() - 1100), now() - 1100);
        // Approve with distinct seniority: seniorMem (-3000) < juniorAdm (-2000) < juniorMem (-1000)
        fromTelegram(0, GROUP_TRUST_SYNC, ME, 95004, SpiderControl.vouch(syncSelf.identity, GROUP_TRUST_SYNC, seniorMem.bundle, SpiderControl.VERDICT_APPROVE, now() - 3000), now() - 3000);
        fromTelegram(0, GROUP_TRUST_SYNC, ME, 95005, SpiderControl.vouch(syncSelf.identity, GROUP_TRUST_SYNC, juniorAdm.bundle, SpiderControl.VERDICT_APPROVE, now() - 2000), now() - 2000);
        fromTelegram(0, GROUP_TRUST_SYNC, ME, 95006, SpiderControl.vouch(syncSelf.identity, GROUP_TRUST_SYNC, juniorMem.bundle, SpiderControl.VERDICT_APPROVE, now() - 1000), now() - 1000);
        // Before admin list loads: juniorAdm rejects seniorMem (ignored by seniority fallback), seniorMem rejects juniorMem (allowed by seniority fallback)
        fromTelegram(0, GROUP_TRUST_SYNC, juniorAdmUid, 95007, SpiderControl.vouch(juniorAdm, GROUP_TRUST_SYNC, seniorMem.bundle, SpiderControl.VERDICT_REJECT, now() - 100), now() - 100);
        fromTelegram(0, GROUP_TRUST_SYNC, seniorMemUid, 95008, SpiderControl.vouch(seniorMem, GROUP_TRUST_SYNC, juniorMem.bundle, SpiderControl.VERDICT_REJECT, now() - 90), now() - 90);
        check("before admin list loads, group trust uses seniority fallback",
                SpiderAuto.isTrusted(ME, GROUP_TRUST_SYNC, seniorMemUid, seniorMem.bundle.deviceId)
                        && SpiderAuto.isRejectedOrRemoved(ME, GROUP_TRUST_SYNC, juniorMemUid, juniorMem.bundle.deviceId),
                null);
        // Now admin list arrives with juniorAdm as admin -> trustDirty + immediate recompute!
        ui(() -> {
            androidx.collection.LongSparseArray<TLRPC.ChannelParticipant> syncAdmins = new androidx.collection.LongSparseArray<>();
            TLRPC.TL_channelParticipantAdmin adm = new TLRPC.TL_channelParticipantAdmin();
            adm.user_id = juniorAdmUid;
            adm.peer = new TLRPC.TL_peerUser();
            adm.peer.user_id = juniorAdmUid;
            syncAdmins.put(juniorAdmUid, adm);
            MessagesController.getInstance(0).processLoadedChannelAdmins(syncAdmins, GROUP_TRUST_SYNC_ID, false);
        });
        await("group trust converges automatically once admin list loads", 5000, () ->
                SpiderAuto.isRejectedOrRemoved(ME, GROUP_TRUST_SYNC, seniorMemUid, seniorMem.bundle.deviceId)
                        && SpiderAuto.isTrusted(ME, GROUP_TRUST_SYNC, juniorMemUid, juniorMem.bundle.deviceId),
                () -> "seniorRej=" + SpiderAuto.isRejectedOrRemoved(ME, GROUP_TRUST_SYNC, seniorMemUid, seniorMem.bundle.deviceId)
                        + " juniorTrusted=" + SpiderAuto.isTrusted(ME, GROUP_TRUST_SYNC, juniorMemUid, juniorMem.bundle.deviceId));

        // Clean up temporary synthetic groups/DMs so they don't affect later relay/badge assertions
        SpiderAuto.disable(ME, GROUP_REKEY);
        SpiderKeys.removeAll(ME, GROUP_REKEY);
        SpiderMarks.forget(ME, GROUP_REKEY);
        SpiderAuto.disable(ME, GROUP_JOIN);
        SpiderKeys.removeAll(ME, GROUP_JOIN);
        SpiderMarks.forget(ME, GROUP_JOIN);
        SpiderAuto.disable(ME, GROUP_TRUST_SYNC);
        SpiderKeys.removeAll(ME, GROUP_TRUST_SYNC);
        SpiderMarks.forget(ME, GROUP_TRUST_SYNC);
        SpiderAuto.disable(ME, fastDmUid);
        SpiderKeys.removeAll(ME, fastDmUid);
        SpiderMarks.forget(ME, fastDmUid);
        sleep(600);
    }

    private static void multiAccountBeforeLogout() {
        check("both accounts' keys, auto state, and marks survive cold restart",
                SpiderKeys.hasKeysForUid(ME, PEER) && SpiderKeys.hasKeysForUid(ME2, PEER)
                        && SpiderKeys.hasKeysForUid(ME, GROUP) && SpiderKeys.hasKeysForUid(ME2, GROUP)
                        && SpiderAuto.isAuto(ME, PEER) && SpiderAuto.isAuto(ME2, PEER)
                        && SpiderMarks.isEncrypted(ME, PEER, 91001) && !SpiderMarks.isEncrypted(ME, PEER, 91002)
                        && SpiderMarks.isEncrypted(ME2, PEER, 91002) && !SpiderMarks.isEncrypted(ME2, PEER, 91001),
                null);
    }

    private static void multiAccountAfterLogout() {
        check("real logout of account 0 wipes account 0 encryption state",
                !SpiderKeys.hasKeysForUid(ME, PEER) && !SpiderKeys.hasKeysForUid(ME, GROUP)
                        && !SpiderAuto.isAuto(ME, PEER) && !SpiderMarks.isEncrypted(ME, PEER, 91001),
                null);
        check("real logout of account 0 leaves account 1 keys, auto state, and lock marks 100% intact",
                SpiderKeys.hasKeysForUid(ME2, PEER) && SpiderKeys.hasKeysForUid(ME2, GROUP)
                        && SpiderAuto.isAuto(ME2, PEER) && SpiderAuto.isAuto(ME2, GROUP)
                        && SpiderMarks.isEncrypted(ME2, PEER, 91002),
                null);
    }

    private static void pinsAfterRestart() throws Exception {
        String raw = prefs().getString(PREF_EXPECTED_PINS, null);
        ArrayList<Long> expected = new ArrayList<>();
        if (raw != null) {
            JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) {
                expected.add(a.getLong(i));
            }
        }
        ArrayList<Long> actual = pinnedOrder(0);
        check("all 6 pinned chats and their order survive restart", expected.size() == 6 && actual.equals(expected),
                "expected=" + expected + " actual=" + actual);
    }

    private static void afterRestart(Peer peer) throws Exception {
        if (!whole()) {
            stage("ghost", SpiderE2E::ghostAfterRestart);
            stage("gifs", SpiderE2E::gifsAfterRestart);
            stage("stickers", SpiderE2E::stickersAfterRestart);
            stage("nocopy", SpiderE2E::noCopyAfterRestart);
            stage("parts", SpiderE2E::partsAfterRestart);
            stage("rich", SpiderE2E::richAfterRestart);
            stage("circle", SpiderE2E::circleAfterRestart);
            stage("tags", SpiderE2E::tagsAfterRestart);
            stage("folders", SpiderE2E::foldersAfterRestart);
            stage("boards", () -> boardsAfterRestart(peer));
            stage("release_a", SpiderE2E::releaseAAfterRestart);
            stage("v2_step0", SpiderE2EV2::runStep0AfterRestart);
            stage("v2_mail", SpiderE2EV2::mailboxAfterRestart);
            stage("later", SpiderE2ELater::afterKill);
            log("END");
            return;
        }
        // The walk up to here was done by the version before this one: it does not know the newer stages.
        final boolean upgraded = "1".equals(property("debug.spider.upgrade"));
        counts("after the restart");
        if (upgraded) {
            log("== the app was updated over its older version");
        } else {
            ghostAfterRestart();
            gifsAfterRestart();
        }
        check("unread counts survive a restart", SpiderRelay.unreadCount(0, GROUP, 0) == 1 && SpiderRelay.unreadCount(0, PEER, 0) == 0, SpiderRelay.unreadCount(0, GROUP, 0) + " " + SpiderRelay.unreadCount(0, PEER, 0));
        TLRPC.Message m = find(PEER, "Ответ из приложения, исправленный");
        check("the edited message survives a restart", m != null && m.reactions != null, dump(PEER));
        check("and who has read it", m != null && SpiderRelay.readersOf(ME, PEER, m.id) != null && SpiderRelay.readersOf(ME, PEER, m.id).containsKey(PEER), null);
        await("the last message of the group is the mailbox's", 10000, () -> {
            ArrayList<MessageObject> last = MessagesController.getInstance(0).dialogMessage.get(GROUP);
            return last != null && !last.isEmpty() && "Останется непрочитанным после перезапуска".equals(last.get(0).messageOwner.message);
        }, () -> {
            ArrayList<MessageObject> last = MessagesController.getInstance(0).dialogMessage.get(GROUP);
            return last == null || last.isEmpty() ? null : last.get(0).messageOwner.message;
        });
        check("my unsent key messages are still keys after a restart", keysOnTheirWay() > 0 && find(GROUP, SpiderStrings.CONTROL_FORGED) == null, dump(GROUP));
        await("and as keys they go out again", 20000, () -> {
            for (String w : wires) {
                if (SpiderControl.isValidControl(w) && SpiderControl.chatIdOf(w) == Spidergram.wireChatId(ME, GROUP)) {
                    return true;
                }
            }
            return false;
        }, () -> wires.size() + " messages have gone out since the start");
        sleep(4000);
        HashMap<String, Integer> envelopes = new HashMap<>();
        int posted = 0, again = 0;
        for (int i = 0; i < 20; i++) {
            for (SpiderRelayCodec.Item item = peer.next(GROUP, SpiderRelayCodec.TYPE_CONTROL); item != null; item = peer.next(GROUP, SpiderRelayCodec.TYPE_CONTROL)) {
                posted++;
                log("  key message " + item.envelope[1] + " " + SpiderControl.toHex(item.envelope).hashCode() + " of " + item.date + ", the box of " + keyIds(GROUP));
                again += envelopes.put(SpiderControl.toHex(item.envelope), 1) == null ? 0 : 1;
            }
        }
        check("the backup channel does not get them a second time", posted > 0 && again == 0, posted + " key messages, repeated: " + again);
        int read = prefs().getInt("read", upgraded ? 704 : 0);
        check("and the read position survives", read >= (upgraded ? 704 : 761) && Integer.valueOf(read).equals(MessagesController.getInstance(0).dialogs_read_inbox_max.get(PEER)), read + " " + MessagesController.getInstance(0).dialogs_read_inbox_max.get(PEER));
        shot("10-restarted");
        open(PEER);
        await("the header is as usual after a restart", 30000, () -> !header().contains("onnect") && !header().equals("null"), SpiderE2E::header);
        shot("11-private-restarted");
        String files = tab(PEER, MediaDataController.MEDIA_FILE);
        check("the tab with files survives a restart", files.equals("2 end «Таблица от второго» «Таблица из приложения»"), files);
        back();
        final int badge = MessagesStorage.getInstance(0).getMainUnreadCount(); // the stages of the newer version have chats of their own
        ui(() -> MessagesController.getInstance(0).markDialogAsRead(GROUP, 50, 50, now(), false, 0, 0, true, 0));
        await("«mark as read» in the list works", 10000, () -> SpiderRelay.unreadCount(0, GROUP, 0) == 0, () -> SpiderRelay.unreadCount(0, GROUP, 0));
        await("the badge follows", 10000, () -> badge >= 2 && MessagesStorage.getInstance(0).getMainUnreadCount() == badge - 1, () -> badge + " -> " + MessagesStorage.getInstance(0).getMainUnreadCount());
        counts("at the end");
        if (upgraded) {
            peer.skip(PEER);
            peer.say(PEER, "Письмо после обновления");
            SpiderRelay.wake();
            await("the old key opens what comes after the update", 40000, () -> find(PEER, "Письмо после обновления") != null, () -> dump(PEER));
            open(PEER);
            // The older version may have left its formatted draft here: it would be sent in place of the answer.
            if (chat().getChatActivityEnterView().isRichDraftActive()) {
                finger("the button that throws the draft away", labelled(LocaleController.getString(R.string.ArticleDeleteDraft)), 60);
                sleep(800);
                finger("the word that agrees", written(LocaleController.getString(R.string.Delete)), 60);
                await("a draft can be thrown away after the update", 10000, () -> !chat().getChatActivityEnterView().isRichDraftActive(), null);
                sleep(800);
            }
            type("Ответ после обновления", true);
            SpiderRelayCodec.Item item = peer.await(PEER, SpiderRelayCodec.TYPE_MESSAGE, "an answer goes out");
            check("and the other phone can read it", item != null && "Ответ после обновления".equals(peer.open(PEER, item).text), item);
            shot("12-updated");
            back();
        } else {
            stickersAfterRestart();
            noCopyAfterRestart();
            partsAfterRestart();
            circleAfterRestart();
            tagsAfterRestart();
            foldersAfterRestart();
            richAfterRestart();
            boardsAfterRestart(peer);
        }
        pinsAfterRestart();
        multiAccountBeforeLogout();
        if (upgraded) {
            SpiderE2EV2.verifyUpgradeFromSpider35(peer);
            SpiderE2EV2.runAll(peer, true);
            SpiderE2EV2.runStep0Checks();
            if (!"update".equals(part())) { // they have a part of the run of their own
                stage("later", () -> SpiderE2ELater.run(peer));
            }
            stage("later", () -> SpiderE2ELater.beforeKill(peer));
            SpiderE2EV2.prepareRealSigkill(); // the last thing: the app would send these packets by and by
            prefs().edit().putBoolean("after_sigkill", true).putInt("kill_passed", passed).putInt("kill_failed", failed).commit();
            log("SIGKILL_NOW");
            sleep(60000);
            return;
        }
        musicAfterRestart();
        multiAccountAfterLogout();
        SpiderE2EV2.verifyLogoutWipedV2();
        log("END");
    }

    private static void releaseA(Peer peer) throws Exception {
        log("== Release A: A1-A6 functional checks & screenshots");

        // 1. A1 Update verification (Ed25519 primary, backup, cross-platform & zero-key fail-closed)
        byte[] sampleManifest = "{\"version\":\"13.4.6\",\"version_code\":999999999}".getBytes(StandardCharsets.UTF_8);
        SpiderPq.KeyPair pKey = SpiderPq.ed25519Generate();
        SpiderPq.KeyPair bKey = SpiderPq.ed25519Generate();
        SpiderPq.KeyPair fKey = SpiderPq.ed25519Generate();
        byte[] sigPrimary = SpiderUpdateVerify.signPayload(pKey.privateKey, SpiderUpdateVerify.PLATFORM_ANDROID, sampleManifest);
        byte[] sigBackup = SpiderUpdateVerify.signPayload(bKey.privateKey, SpiderUpdateVerify.PLATFORM_ANDROID, sampleManifest);
        byte[] sigDesktop = SpiderUpdateVerify.signPayload(pKey.privateKey, SpiderUpdateVerify.PLATFORM_DESKTOP, sampleManifest);
        byte[] sigForeign = SpiderUpdateVerify.signPayload(fKey.privateKey, SpiderUpdateVerify.PLATFORM_ANDROID, sampleManifest);
        check("A1 primary key verifies", SpiderUpdateVerify.verifyWithKeys(sampleManifest, sigPrimary, SpiderUpdateVerify.PLATFORM_ANDROID, pKey.publicKey, bKey.publicKey), null);
        check("A1 backup key verifies", SpiderUpdateVerify.verifyWithKeys(sampleManifest, sigBackup, SpiderUpdateVerify.PLATFORM_ANDROID, pKey.publicKey, bKey.publicKey), null);
        check("A1 desktop sig rejected on android", !SpiderUpdateVerify.verifyWithKeys(sampleManifest, sigDesktop, SpiderUpdateVerify.PLATFORM_ANDROID, pKey.publicKey, bKey.publicKey), null);
        check("A1 foreign sig rejected", !SpiderUpdateVerify.verifyWithKeys(sampleManifest, sigForeign, SpiderUpdateVerify.PLATFORM_ANDROID, pKey.publicKey, bKey.publicKey), null);
        check("A1 release keys configured", SpiderUpdateVerify.hasConfiguredKeys(), null);
        check("A1 explicit zero keys fail closed", !SpiderUpdateVerify.verifyWithKeys(sampleManifest, sigPrimary, SpiderUpdateVerify.PLATFORM_ANDROID, new byte[32], new byte[32]), null);
        check("A1 embedded keys reject foreign/empty/bad sigs",
                !SpiderUpdateVerify.verify(sampleManifest, sigPrimary, SpiderUpdateVerify.PLATFORM_ANDROID)
                && !SpiderUpdateVerify.verify(sampleManifest, new byte[0], SpiderUpdateVerify.PLATFORM_ANDROID)
                && !SpiderUpdateVerify.verify(sampleManifest, "bad".getBytes(StandardCharsets.UTF_8), SpiderUpdateVerify.PLATFORM_ANDROID),
                null);
        check("A1 owner UID bound and hidden for non-owner",
                SpiderUpdateSignerActivity.OWNER_UID == 1203234477L
                && !SpiderUpdateSignerActivity.isVisibleForAccount(0)
                && !SpiderUpdateSignerActivity.canOpenForAccount(0),
                null);

        // 2. A3 Archive: store record under real Android Keystore + SQLite and read back
        byte[] testWireId = new byte[16];
        for (int i = 0; i < 16; i++) testWireId[i] = (byte) (0x40 + i);
        byte[] expectedBody = "Архивная запись выпуска А".getBytes(StandardCharsets.UTF_8);
        SpiderArchiveCodec.Record rec = new SpiderArchiveCodec.Record();
        rec.wireId = testWireId;
        rec.dialogId = PEER;
        rec.msgId = 5001;
        rec.senderId = PEER;
        rec.date = (int) (System.currentTimeMillis() / 1000L);
        rec.body = expectedBody;
        rec.flags = 0;
        boolean saved = SpiderArchive.putSync(ME, rec);
        SpiderArchiveCodec.Record loaded = SpiderArchive.get(ME, testWireId);
        check("A3 archive stores and decrypts under Keystore", saved && loaded != null && java.util.Arrays.equals(expectedBody, loaded.body), loaded == null ? "null" : new String(loaded.body, StandardCharsets.UTF_8));

        // 2b. A3 Benchmark (Item 15): 100 encrypted messages putSync vs putBatched + flush on Android SQLite
        final long benchUid = 999888777L;
        SpiderArchive.wipeForTest(benchUid);
        byte[] sampleBody = Spidergram.Body.pack(benchUid, "Бенчмарк архива 100 сообщений", new ArrayList<>(), null, null);
        long tSync0 = System.currentTimeMillis();
        for (int i = 0; i < 100; i++) {
            SpiderArchiveCodec.Record br = new SpiderArchiveCodec.Record();
            br.wireId = SpiderRelayCodec.wireIdBytes("bench-sync-" + i);
            br.dialogId = 70001L;
            br.msgId = 1000 + i;
            br.senderId = 70001L;
            br.date = 1735500000 + i;
            br.flags = SpiderArchiveCodec.FLAG_CHANNEL_KNOWN;
            br.body = sampleBody;
            SpiderArchive.putSync(benchUid, br);
        }
        long sync100Ms = System.currentTimeMillis() - tSync0;
        SpiderArchive.wipeForTest(benchUid);

        long tBatch0 = System.currentTimeMillis();
        for (int i = 0; i < 100; i++) {
            SpiderArchiveCodec.Record br = new SpiderArchiveCodec.Record();
            br.wireId = SpiderRelayCodec.wireIdBytes("bench-batch-" + i);
            br.dialogId = 70001L;
            br.msgId = 2000 + i;
            br.senderId = 70001L;
            br.date = 1735500000 + i;
            br.flags = SpiderArchiveCodec.FLAG_CHANNEL_KNOWN;
            br.body = sampleBody;
            SpiderArchive.putBatched(benchUid, br);
        }
        long batchEnqueueMs = System.currentTimeMillis() - tBatch0;
        SpiderArchive.flushBatchSync(benchUid);
        long batchTotalMs = System.currentTimeMillis() - tBatch0;
        log("== A3 Benchmark 100 encrypted msgs: putSync=" + sync100Ms + "ms putBatched_enqueue=" + batchEnqueueMs + "ms putBatched_total=" + batchTotalMs + "ms");
        check("A3 batched 100 writes stored all 100 records", SpiderArchive.count(benchUid) == 100, SpiderArchive.count(benchUid));
        SpiderArchive.wipeForTest(benchUid);

        // 3. A4 Backup: measure real Argon2id (64 MiB, t=3) on Android + full E2E streaming backup/restore
        String code30 = SpiderBackupCodec.generateRecoveryCode();
        SpiderBackupCodec.Payload bp = new SpiderBackupCodec.Payload();
        bp.ownerUid = ME;
        bp.createdAt = System.currentTimeMillis() / 1000L;
        bp.records.add(rec);
        long t0 = System.currentTimeMillis();
        byte[] bkBytes = SpiderBackupCodec.sealSinglePart(bp, code30, SpiderBackupCodec.KdfParams.defaults());
        long sealMs = System.currentTimeMillis() - t0;
        SpiderBackupCodec.Payload opened = SpiderBackupCodec.openSinglePart(bkBytes, code30, ME);
        long openMs = System.currentTimeMillis() - t0 - sealMs;
        log("== A4 Argon2id 64MiB t=3 on Android emulator: seal=" + sealMs + "ms open=" + openMs + "ms size=" + bkBytes.length);
        check("A4 backup round-trip on Android", opened != null && opened.records.size() == 1 && java.util.Arrays.equals(expectedBody, opened.records.get(0).body), null);

        // 3b. Full Android E2E: photo + voice + relay-only doc + strict A5 -> stream backup -> wipe -> restore -> verify files & 0 duplicates
        java.io.File e2eBkDir = new java.io.File(ApplicationLoader.applicationContext.getCacheDir(), "spider_e2e_bk");
        e2eBkDir.mkdirs();
        try {
            byte[] photoData = "ANDROID-E2E-JPEG-BYTES-12345".getBytes(StandardCharsets.UTF_8);
            byte[] voiceData = "ANDROID-E2E-OGG-VOICE-67890".getBytes(StandardCharsets.UTF_8);
            byte[] relayDocData = "%PDF-1.7 ANDROID-RELAY-ONLY-DOC".getBytes(StandardCharsets.UTF_8);
            java.io.File fPhoto = new java.io.File(e2eBkDir, "src_photo.jpg");
            java.io.File fVoice = new java.io.File(e2eBkDir, "src_voice.ogg");
            java.io.File fRelay = new java.io.File(e2eBkDir, "src_relay.pdf");
            try (java.io.FileOutputStream o1 = new java.io.FileOutputStream(fPhoto)) { o1.write(photoData); }
            try (java.io.FileOutputStream o2 = new java.io.FileOutputStream(fVoice)) { o2.write(voiceData); }
            try (java.io.FileOutputStream o3 = new java.io.FileOutputStream(fRelay)) { o3.write(relayDocData); }

            // Strict A5 global + per-chat settings
            SpiderSecurityPrefs.GlobalConfig bgc = new SpiderSecurityPrefs.GlobalConfig();
            bgc.noScreenshots = true;
            bgc.notifyMode = SpiderSecurityPrefs.NOTIFY_NAME_ONLY;
            SpiderSecurityPrefs.setGlobal(benchUid, bgc);
            SpiderSecurityPrefs.ChatOverride bco = new SpiderSecurityPrefs.ChatOverride();
            bco.alwaysEncrypt = SpiderSecurityPrefs.OVERRIDE_ON;
            bco.confirmNewDevices = SpiderSecurityPrefs.OVERRIDE_ON;
            bco.notifyMode = SpiderSecurityPrefs.NOTIFY_NOTHING;
            SpiderSecurityPrefs.setChatOverride(benchUid, 70002L, bco);

            // Photo record
            SpiderMedia.Descriptor dPhoto = new SpiderMedia.Descriptor();
            dPhoto.kind = SpiderMedia.KIND_PHOTO;
            dPhoto.fileKey = SpiderCrypto.randomBytes(32);
            dPhoto.plainSize = photoData.length;
            dPhoto.cipherSize = SpiderFile.encryptedLength(photoData.length);
            dPhoto.w = 640; dPhoto.h = 480; dPhoto.sizeType = "y"; dPhoto.mime = "image/jpeg"; dPhoto.caption = "Фото";
            SpiderArchiveCodec.Record rPhoto = new SpiderArchiveCodec.Record();
            rPhoto.wireId = SpiderRelayCodec.wireIdBytes("e2e-photo");
            rPhoto.dialogId = 70002L; rPhoto.msgId = 10; rPhoto.senderId = 70002L; rPhoto.date = 1735500100;
            rPhoto.flags = SpiderArchiveCodec.FLAG_IS_MEDIA | SpiderArchiveCodec.FLAG_CHANNEL_KNOWN;
            rPhoto.body = dPhoto.pack();
            SpiderArchive.putSync(benchUid, rPhoto);
            SpiderArchive.rememberMediaPath(benchUid, rPhoto.wireId, fPhoto.getAbsolutePath());

            // Voice record
            SpiderMedia.Descriptor dVoice = new SpiderMedia.Descriptor();
            dVoice.kind = SpiderMedia.KIND_DOCUMENT;
            dVoice.fileKey = SpiderCrypto.randomBytes(32);
            dVoice.plainSize = voiceData.length;
            dVoice.cipherSize = SpiderFile.encryptedLength(voiceData.length);
            dVoice.mime = "audio/ogg";
            TLRPC.TL_documentAttributeAudio voiceAttr = new TLRPC.TL_documentAttributeAudio();
            voiceAttr.voice = true; voiceAttr.duration = 7;
            dVoice.attributes.add(voiceAttr);
            SpiderArchiveCodec.Record rVoice = new SpiderArchiveCodec.Record();
            rVoice.wireId = SpiderRelayCodec.wireIdBytes("e2e-voice");
            rVoice.dialogId = 70002L; rVoice.msgId = 11; rVoice.senderId = benchUid; rVoice.date = 1735500200;
            rVoice.flags = SpiderArchiveCodec.FLAG_OUT | SpiderArchiveCodec.FLAG_IS_MEDIA | SpiderArchiveCodec.FLAG_CHANNEL_KNOWN;
            rVoice.body = dVoice.pack();
            SpiderArchive.putSync(benchUid, rVoice);
            SpiderArchive.rememberMediaPath(benchUid, rVoice.wireId, fVoice.getAbsolutePath());

            // Relay-only PDF record
            SpiderMedia.Descriptor dRelay = new SpiderMedia.Descriptor();
            dRelay.kind = SpiderMedia.KIND_DOCUMENT;
            dRelay.fileKey = SpiderCrypto.randomBytes(32);
            dRelay.plainSize = relayDocData.length;
            dRelay.cipherSize = SpiderFile.encryptedLength(relayDocData.length);
            dRelay.mime = "application/pdf";
            TLRPC.TL_documentAttributeFilename fnAttr = new TLRPC.TL_documentAttributeFilename();
            fnAttr.file_name = "yandex_doc.pdf";
            dRelay.attributes.add(fnAttr);
            SpiderArchiveCodec.Record rRelay = new SpiderArchiveCodec.Record();
            rRelay.wireId = SpiderRelayCodec.wireIdBytes("e2e-relay");
            rRelay.dialogId = 70002L; rRelay.msgId = 0; rRelay.senderId = 70002L; rRelay.date = 1735500300;
            rRelay.lockKind = SpiderArchiveCodec.LOCK_RELAY_ONLY;
            rRelay.flags = SpiderArchiveCodec.FLAG_RELAY_ONLY | SpiderArchiveCodec.FLAG_IS_MEDIA | SpiderArchiveCodec.FLAG_CHANNEL_KNOWN;
            rRelay.body = dRelay.pack();
            SpiderArchive.putSync(benchUid, rRelay);
            SpiderArchive.rememberMediaPath(benchUid, rRelay.wireId, fRelay.getAbsolutePath());

            String e2eCode = SpiderBackup.createOrRotateRecoveryCode(benchUid);
            SpiderBackup.markRecoveryCodeConfirmed(benchUid);
            SpiderBackup.Settings e2eCfg = SpiderBackup.loadSettings(benchUid);
            e2eCfg.schedule = SpiderBackup.SCHEDULE_DAILY;
            e2eCfg.scheduleHour = 0;
            e2eCfg.mediaPolicies[SpiderBackupCodec.MEDIA_PHOTOS] = SpiderBackupCodec.FILE_POLICY_ALL;
            e2eCfg.mediaPolicies[SpiderBackupCodec.MEDIA_VOICES] = SpiderBackupCodec.FILE_POLICY_ALL;
            e2eCfg.mediaPolicies[SpiderBackupCodec.MEDIA_DOCUMENTS] = SpiderBackupCodec.FILE_POLICY_RELAY_ONLY;
            SpiderBackup.saveSettings(benchUid, e2eCfg);
            check("A4 scheduled due check honors scheduleHour", SpiderBackup.isDueForScheduledBackup(benchUid, SpiderKeys.now()), null);

            SpiderBackupCodec.KdfParams fastKdf = new SpiderBackupCodec.KdfParams(1024, 1, 1);
            SpiderBackup.BackupResult bRes = SpiderBackup.createBackupSync(0, benchUid, false, fastKdf, e2eBkDir);
            check("A4 E2E streaming backup captured all 3 files", bRes.ok && bRes.recordsCount == 3 && bRes.filesCount == 3 && bRes.writtenFiles.size() == 1, bRes.error + " r=" + bRes.recordsCount + " f=" + bRes.filesCount);

            // Simulate clean install / logout wipe & check Item 14 directories removed
            SpiderArchive.wipeForTest(benchUid);
            SpiderBackup.forgetAccount(benchUid);
            SpiderSecurityPrefs.forgetAccount(benchUid);
            java.io.File wipedRestored = new java.io.File(ApplicationLoader.applicationContext.getFilesDir(), "spider_restored_" + benchUid);
            java.io.File wipedBackups = new java.io.File(ApplicationLoader.applicationContext.getFilesDir(), "spider_backups_" + benchUid);
            check("A3/A4 logout wipes backup and restored media dirs", !wipedRestored.exists() && !wipedBackups.exists(), null);

            // First restore
            SpiderBackup.RestoreResult r1 = SpiderBackup.restoreFromFileListSync(0, benchUid, bRes.writtenFiles, e2eCode);
            check("A4 E2E restore imports 3 records, 3 files, 1 relay msg", r1.ok && r1.recordsImported == 3 && r1.filesRestored == 3 && r1.relayMessagesPlaced == 1, r1.errorMessage + " r=" + r1.recordsImported + " f=" + r1.filesRestored + " rel=" + r1.relayMessagesPlaced);

            // Verify strict A5 settings restored (Item 8)
            SpiderSecurityPrefs.GlobalConfig rg = SpiderSecurityPrefs.getGlobal(benchUid);
            SpiderSecurityPrefs.ChatOverride rc = SpiderSecurityPrefs.getChatOverride(benchUid, 70002L);
            check("A4 E2E restores global and per-chat strict A5 settings",
                    rg.noScreenshots && rg.notifyMode == SpiderSecurityPrefs.NOTIFY_NAME_ONLY
                            && rc.alwaysEncrypt == SpiderSecurityPrefs.OVERRIDE_ON
                            && rc.confirmNewDevices == SpiderSecurityPrefs.OVERRIDE_ON
                            && rc.notifyMode == SpiderSecurityPrefs.NOTIFY_NOTHING, null);

            // Verify restored files exist on disk and buildMessageFromArchiveRecord binds real media + attachPath
            java.io.File restRelay = SpiderBackup.restoredMediaFile(benchUid, rRelay.wireIdHex());
            TLRPC.Message builtRelay = Spidergram.buildMessageFromArchiveRecord(0, benchUid, rRelay);
            check("A4 E2E restored relay PDF opens with real TLRPC media and attachPath",
                    restRelay != null && restRelay.length() == relayDocData.length
                            && builtRelay != null && builtRelay.media instanceof TLRPC.TL_messageMediaDocument
                            && restRelay.getAbsolutePath().equals(builtRelay.attachPath), null);

            // Repeat restore: 0 duplicates! (Item 9)
            SpiderBackup.RestoreResult r2 = SpiderBackup.restoreFromFileListSync(0, benchUid, bRes.writtenFiles, e2eCode);
            check("A4 E2E repeat restore creates zero duplicates", r2.ok && r2.recordsImported == 0 && r2.relayMessagesPlaced == 0, "r=" + r2.recordsImported + " rel=" + r2.relayMessagesPlaced);
        } finally {
            SpiderArchive.wipeForTest(benchUid);
            SpiderBackup.forgetAccount(benchUid);
            SpiderSecurityPrefs.forgetAccount(benchUid);
            java.io.File[] fs = e2eBkDir.listFiles();
            if (fs != null) for (java.io.File f : fs) f.delete();
            e2eBkDir.delete();
        }

        // 4. A5 Switches: Max Protection overlay preserves & restores personal prefs + 3 notify modes
        SpiderSecurityPrefs.GlobalConfig gc = new SpiderSecurityPrefs.GlobalConfig();
        gc.alwaysEncrypt = false;
        gc.noScreenshots = true;
        gc.noKeyboardLearning = false;
        gc.notifyMode = SpiderSecurityPrefs.NOTIFY_NAME_ONLY;
        gc.confirmNewDevices = false;
        gc.maxProtection = false;
        SpiderSecurityPrefs.setGlobal(ME, gc);
        gc.maxProtection = true;
        SpiderSecurityPrefs.setGlobal(ME, gc);
        check("A5 max protection enforces all toggles",
                SpiderSecurityPrefs.isAlwaysEncrypt(0, PEER)
                        && SpiderSecurityPrefs.isNoScreenshots(0, PEER)
                        && SpiderSecurityPrefs.isNoKeyboardLearning(0, PEER)
                        && SpiderSecurityPrefs.notifyMode(0, PEER) == SpiderSecurityPrefs.NOTIFY_NOTHING
                        && SpiderSecurityPrefs.effectiveConfirmNewDevices(ME, PEER),
                null);
        gc.maxProtection = false;
        SpiderSecurityPrefs.setGlobal(ME, gc);
        check("A5 disabling max protection restores prior personal settings",
                !SpiderSecurityPrefs.isAlwaysEncrypt(0, PEER)
                        && SpiderSecurityPrefs.isNoScreenshots(0, PEER)
                        && !SpiderSecurityPrefs.isNoKeyboardLearning(0, PEER)
                        && SpiderSecurityPrefs.notifyMode(0, PEER) == SpiderSecurityPrefs.NOTIFY_NAME_ONLY
                        && !SpiderSecurityPrefs.effectiveConfirmNewDevices(ME, PEER),
                null);
        // Reset global prefs so screenshots aren't blocked by FLAG_SECURE
        SpiderSecurityPrefs.setGlobal(ME, new SpiderSecurityPrefs.GlobalConfig());

        // 5. A6 Screenshots on real Android UI (Light + Dark)
        // 5a. Main SettingsActivity showing top-level "Защита и копия"
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new org.telegram.ui.SettingsActivity()));
        sleep(2200);
        check("A6 SettingsActivity contains Защита и копия", windowTexts().toString().contains("Защита и копия"), windowTexts());
        shot("a6-01-settings");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(800);

        // 5b. SpiderSecurityActivity ("Защита и копия") — top, switches middle, & scrolled bottom
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderSecurityActivity()));
        sleep(2200);
        shot("a6-02-security-top");
        ui(() -> {
            ArrayList<RecyclerListView> lists = new ArrayList<>();
            collect(LaunchActivity.getLastFragment().getFragmentView(), RecyclerListView.class, lists);
            if (!lists.isEmpty() && lists.get(0).getAdapter() != null) {
                lists.get(0).scrollToPosition(Math.min(11, Math.max(0, lists.get(0).getAdapter().getItemCount() - 1)));
            }
        });
        sleep(1200);
        shot("a6-02b-security-switches");
        ui(() -> {
            ArrayList<RecyclerListView> lists = new ArrayList<>();
            collect(LaunchActivity.getLastFragment().getFragmentView(), RecyclerListView.class, lists);
            if (!lists.isEmpty() && lists.get(0).getAdapter() != null) {
                lists.get(0).scrollToPosition(Math.max(0, lists.get(0).getAdapter().getItemCount() - 1));
            }
        });
        sleep(1200);
        shot("a6-03-security-bottom");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(800);

        // 5c. SpiderBackupActivity — Step 1 of 3-step first-backup wizard
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderBackupActivity()));
        sleep(2000);
        shot("a6-04-backup-wizard");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(800);

        // 5d. SpiderBackupActivity — Configured backup settings screen
        SpiderBackup.createOrRotateRecoveryCode(ME);
        SpiderBackup.markRecoveryCodeConfirmed(ME);
        SpiderBackup.Settings bs = SpiderBackup.loadSettings(ME);
        bs.lastBackupAt = SpiderKeys.now();
        SpiderBackup.saveSettings(ME, bs);
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderBackupActivity()));
        sleep(2000);
        shot("a6-05-backup-settings");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(800);

        // 5e. SpiderEncryptionActivity ("Защита чата") — unified chat security screen
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderEncryptionActivity(PEER)));
        sleep(2200);
        shot("a6-06-chat-security");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(800);

        // 5f. Dark theme check of "Защита и копия"
        ui(() -> {
            org.telegram.ui.ActionBar.Theme.ThemeInfo dark = org.telegram.ui.ActionBar.Theme.getTheme("Night");
            if (dark != null) {
                org.telegram.ui.ActionBar.Theme.applyTheme(dark, true);
            }
            LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderSecurityActivity());
        });
        sleep(2200);
        shot("a6-07-security-dark");
        ui(() -> LaunchActivity.getLastFragment().finishFragment());
        sleep(800);

        // 5g. Verify owner-only SpiderUpdateSignerActivity sets FLAG_SECURE on window
        final boolean[] signerFlagSecure = new boolean[1];
        ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderUpdateSignerActivity()));
        sleep(1500);
        ui(() -> {
            if (LaunchActivity.instance != null && LaunchActivity.instance.getWindow() != null) {
                signerFlagSecure[0] = (LaunchActivity.instance.getWindow().getAttributes().flags & android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0;
            }
            LaunchActivity.getLastFragment().finishFragment();
        });
        check("A1 signer screen enforces FLAG_SECURE", signerFlagSecure[0], null);
        sleep(800);
    }

    private static void releaseAAfterRestart() {
        byte[] testWireId = new byte[16];
        for (int i = 0; i < 16; i++) testWireId[i] = (byte) (0x40 + i);
        byte[] expectedBody = "Архивная запись выпуска А".getBytes(StandardCharsets.UTF_8);
        SpiderArchiveCodec.Record loaded = SpiderArchive.get(ME, testWireId);
        check("A3 archive record survives app restart", loaded != null && java.util.Arrays.equals(expectedBody, loaded.body), loaded == null ? "null" : new String(loaded.body, StandardCharsets.UTF_8));
    }
}
