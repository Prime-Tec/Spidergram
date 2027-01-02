/*
 * Spidergram: test-bench live driver for Android against Telegram's test servers.
 * Active ONLY when SpiderLab.ON && !SpiderE2E.isOn().
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.TopicsController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.Forum.ForumUtilities;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class SpiderLabLive {

    private static final String TAG = "SpiderLab";
    private static final String ACTION = "app.spidergram.LAB";
    private static volatile boolean registered;

    private SpiderLabLive() {
    }

    public static void register(Context context) {
        if (!SpiderLab.ON || SpiderE2E.isOn() || registered || context == null) {
            return;
        }
        registered = true;
        final Context appCtx = context.getApplicationContext();
        BroadcastReceiver rx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent == null || !ACTION.equals(intent.getAction())) {
                    return;
                }
                final String id = intent.getStringExtra("id");
                final String cmd = intent.getStringExtra("cmd");
                final String a1 = intent.getStringExtra("a1");
                final String a2 = intent.getStringExtra("a2");
                final String a3 = intent.getStringExtra("a3");
                final String a4 = intent.getStringExtra("a4");
                final String a5 = intent.getStringExtra("a5");
                Utilities.globalQueue.postRunnable(() -> {
                    JSONObject res = new JSONObject();
                    try {
                        res = handle(appCtx, cmd, a1, a2, a3, a4, a5);
                    } catch (Throwable t) {
                        Log.e(TAG, "live cmd " + cmd, t);
                        try {
                            res.put("ok", false);
                            res.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
                        } catch (Throwable ignore) {
                        }
                    }
                    writeResult(appCtx, id, cmd, res);
                });
            }
        };
        IntentFilter filter = new IntentFilter(ACTION);
        if (Build.VERSION.SDK_INT >= 33) {
            appCtx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED);
        } else {
            appCtx.registerReceiver(rx, filter);
        }
        Log.i(TAG, "SpiderLabLive receiver ready");
    }

    private static void writeResult(Context ctx, String id, String cmd, JSONObject res) {
        String key = (id == null || id.isEmpty()) ? "last" : id;
        try {
            File dir = ctx.getFilesDir();
            File tmp = new File(dir, "lab_res_" + key + ".tmp");
            File dst = new File(dir, "lab_res_" + key + ".json");
            byte[] data = res.toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                out.flush();
            }
            if (!tmp.renameTo(dst)) {
                try (FileOutputStream out = new FileOutputStream(dst)) {
                    out.write(data);
                }
            }
            Log.i(TAG, "LIVE_RES " + key + " " + cmd + " ok=" + res.optBoolean("ok"));
        } catch (Throwable t) {
            Log.e(TAG, "writeResult " + key, t);
        }
    }

    private static void runUiSync(Runnable r) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        Throwable[] err = new Throwable[1];
        AndroidUtilities.runOnUIThread(() -> {
            try {
                r.run();
            } catch (Throwable t) {
                err[0] = t;
            } finally {
                latch.countDown();
            }
        });
        latch.await(20, TimeUnit.SECONDS);
        if (err[0] != null) {
            throw new RuntimeException(err[0]);
        }
    }

    private static ChatActivity currentChat() {
        BaseFragment f = LaunchActivity.getLastFragment();
        return f instanceof ChatActivity ? (ChatActivity) f : null;
    }

    private static long parseLong(String s, long def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static ArrayList<TLRPC.Message> loadStoredMessages(long dialogId, long selfUid, int limit) {
        ArrayList<TLRPC.Message> out = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        MessagesStorage storage = MessagesStorage.getInstance(0);
        storage.getStorageQueue().postRunnable(() -> {
            SQLiteCursor cursor = null;
            try {
                cursor = storage.getDatabase().queryFinalized(
                        "SELECT data, read_state, send_state, mid FROM messages_v2 WHERE uid = " + dialogId
                                + " ORDER BY date DESC, mid DESC LIMIT " + limit);
                while (cursor.next()) {
                    NativeByteBuffer data = cursor.byteBufferValue(0);
                    TLRPC.Message m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                    m.readAttachPath(data, selfUid);
                    data.reuse();
                    MessageObject.setUnreadFlags(m, cursor.intValue(1));
                    m.send_state = cursor.intValue(2);
                    m.id = cursor.intValue(3);
                    m.dialog_id = dialogId;
                    out.add(m);
                }
            } catch (Throwable t) {
                Log.e(TAG, "loadStoredMessages", t);
            } finally {
                if (cursor != null) cursor.dispose();
                done.countDown();
            }
        });
        try {
            done.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        return out;
    }

    private static MessageObject findMessageObject(long dialogId, int msgId, long selfUid) {
        ChatActivity chat = currentChat();
        if (chat != null && chat.getDialogId() == dialogId && chat.messages != null) {
            for (MessageObject mo : chat.messages) {
                if (mo != null && mo.getId() == msgId) {
                    return mo;
                }
            }
        }
        for (TLRPC.Message m : loadStoredMessages(dialogId, selfUid, 80)) {
            if (m.id == msgId) {
                return new MessageObject(0, m, false, false);
            }
        }
        return null;
    }

    private static JSONObject handle(Context ctx, String cmd, String a1, String a2, String a3, String a4, String a5) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        UserConfig uc = UserConfig.getInstance(0);
        long selfUid = uc.getClientUserId();
        MessagesController mc = MessagesController.getInstance(0);
        ConnectionsManager cm = ConnectionsManager.getInstance(0);

        if ("whoami".equals(cmd)) {
            TLRPC.User me = uc.getCurrentUser();
            out.put("uid", selfUid);
            out.put("activated", uc.isClientActivated());
            out.put("phone", me != null && me.phone != null ? me.phone : "");
            out.put("username", me != null && me.username != null ? me.username : "");
            out.put("firstName", me != null && me.first_name != null ? me.first_name : "");
            out.put("isTestBackend", cm.isTestBackend());
            out.put("connState", cm.getConnectionState());
            return out;
        }

        if ("set_username".equals(cmd)) {
            CountDownLatch latch = new CountDownLatch(1);
            TL_account.updateUsername req = new TL_account.updateUsername();
            req.username = a1 == null ? "" : a1;
            cm.sendRequest(req, (resp, err) -> {
                try {
                    if (err != null) {
                        out.put("ok", false);
                        out.put("error", err.code + " " + err.text);
                    } else if (resp instanceof TLRPC.User) {
                        TLRPC.User u = (TLRPC.User) resp;
                        ArrayList<TLRPC.User> us = new ArrayList<>();
                        us.add(u);
                        mc.putUsers(us, false);
                        uc.setCurrentUser(u);
                        uc.saveConfig(true);
                        out.put("username", u.username != null ? u.username : "");
                    }
                } catch (Throwable ignore) {
                }
                latch.countDown();
            });
            if (!latch.await(30, TimeUnit.SECONDS)) {
                out.put("ok", false);
                out.put("error", "timeout");
            }
            return out;
        }

        if ("resolve_user".equals(cmd)) {
            CountDownLatch latch = new CountDownLatch(1);
            TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
            req.username = a1 == null ? "" : a1;
            cm.sendRequest(req, (resp, err) -> {
                try {
                    if (err != null) {
                        out.put("ok", false);
                        out.put("error", err.code + " " + err.text);
                    } else if (resp instanceof TLRPC.TL_contacts_resolvedPeer) {
                        TLRPC.TL_contacts_resolvedPeer rp = (TLRPC.TL_contacts_resolvedPeer) resp;
                        mc.putUsers(rp.users, false);
                        mc.putChats(rp.chats, false);
                        MessagesStorage.getInstance(0).putUsersAndChats(rp.users, rp.chats, true, true);
                        long pid = 0;
                        if (rp.peer != null) {
                            if (rp.peer.user_id != 0) pid = rp.peer.user_id;
                            else if (rp.peer.channel_id != 0) pid = -rp.peer.channel_id;
                            else if (rp.peer.chat_id != 0) pid = -rp.peer.chat_id;
                        }
                        out.put("dialogId", pid);
                        out.put("users", rp.users.size());
                        out.put("chats", rp.chats.size());
                    }
                } catch (Throwable ignore) {
                }
                latch.countDown();
            });
            if (!latch.await(30, TimeUnit.SECONDS)) {
                out.put("ok", false);
                out.put("error", "timeout");
            }
            return out;
        }

        if ("join_invite".equals(cmd)) {
            CountDownLatch latch = new CountDownLatch(1);
            TLRPC.TL_messages_importChatInvite req = new TLRPC.TL_messages_importChatInvite();
            req.hash = a1 == null ? "" : a1;
            cm.sendRequest(req, (resp, err) -> {
                try {
                    if (err != null) {
                        out.put("ok", false);
                        out.put("error", err.code + " " + err.text);
                    } else if (resp instanceof TLRPC.TL_chatInviteJoinResultOk) {
                        TLRPC.Updates upd = ((TLRPC.TL_chatInviteJoinResultOk) resp).updates;
                        if (upd != null) {
                            mc.processUpdates(upd, false);
                            if (upd.chats != null && !upd.chats.isEmpty()) {
                                TLRPC.Chat c = upd.chats.get(0);
                                out.put("dialogId", -c.id);
                                out.put("title", c.title != null ? c.title : "");
                                out.put("isChannel", ChatObject.isChannel(c));
                            }
                        }
                    } else {
                        out.put("ok", false);
                        out.put("error", "unexpected " + (resp == null ? "null" : resp.getClass().getSimpleName()));
                    }
                } catch (Throwable ignore) {
                }
                latch.countDown();
            });
            if (!latch.await(30, TimeUnit.SECONDS)) {
                out.put("ok", false);
                out.put("error", "timeout");
            }
            return out;
        }

        if ("load_dialogs".equals(cmd)) {
            runUiSync(() -> mc.loadDialogs(0, 0, 50, true));
            Thread.sleep(2000);
            JSONArray arr = new JSONArray();
            runUiSync(() -> {
                for (int i = 0; i < mc.dialogs_dict.size(); i++) {
                    TLRPC.Dialog d = mc.dialogs_dict.valueAt(i);
                    if (d == null) continue;
                    try {
                        JSONObject o = new JSONObject();
                        o.put("id", d.id);
                        o.put("topMsg", d.top_message);
                        o.put("unread", d.unread_count);
                        o.put("readOut", d.read_outbox_max_id);
                        o.put("readIn", d.read_inbox_max_id);
                        TLRPC.Chat c = d.id < 0 ? mc.getChat(-d.id) : null;
                        if (c != null) {
                            o.put("title", c.title != null ? c.title : "");
                            o.put("isChannel", ChatObject.isChannel(c));
                            o.put("forum", c.forum);
                            o.put("migratedTo", c.migrated_to != null ? -c.migrated_to.channel_id : 0L);
                        }
                        arr.put(o);
                    } catch (Throwable ignore) {
                    }
                }
            });
            out.put("dialogs", arr);
            return out;
        }

        if ("load_history".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            int count = parseInt(a2, 50);
            int maxId = parseInt(a3, 0);
            long topicId = parseLong(a4, 0L);
            runUiSync(() -> mc.loadMessages(dialogId, 0, true, count, maxId, 0, false, 0, 0, 0, 0, 0, topicId, 0, 0, topicId != 0));
            Thread.sleep(2500);
            return out;
        }

        if ("open_chat".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            long topicId = parseLong(a2, 0L);
            runUiSync(() -> {
                if (LaunchActivity.instance == null) return;
                if (topicId != 0 && dialogId < 0) {
                    TopicsController tc = mc.getTopicsController();
                    TLRPC.TL_forumTopic topic = tc.findTopic(-dialogId, topicId);
                    if (topic != null) {
                        ForumUtilities.openTopic(LaunchActivity.getLastFragment(), -dialogId, topic, 0);
                        return;
                    }
                    Bundle b = new Bundle();
                    b.putLong("chat_id", -dialogId);
                    b.putLong("topic_id", topicId);
                    LaunchActivity.instance.getActionBarLayout().presentFragment(new ChatActivity(b));
                } else {
                    LaunchActivity.instance.getActionBarLayout().presentFragment(ChatActivity.of(dialogId));
                }
            });
            Thread.sleep(1500);
            return out;
        }

        if ("load_topics".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            long chatId = Math.abs(dialogId);
            TopicsController tc = mc.getTopicsController();
            runUiSync(() -> tc.loadTopics(chatId, true, TopicsController.LOAD_TYPE_PRELOAD));
            Thread.sleep(2500);
            JSONArray arr = new JSONArray();
            ArrayList<TLRPC.TL_forumTopic> topics = tc.getTopics(chatId);
            if (topics != null) {
                for (TLRPC.TL_forumTopic t : topics) {
                    JSONObject to = new JSONObject();
                    to.put("id", t.id);
                    to.put("title", t.title != null ? t.title : "");
                    to.put("topMsg", t.top_message);
                    to.put("unread", t.unread_count);
                    arr.put(to);
                }
            }
            out.put("topics", arr);
            return out;
        }

        if ("close_chat".equals(cmd)) {
            runUiSync(() -> {
                ChatActivity c = currentChat();
                if (c != null) c.finishFragment();
            });
            Thread.sleep(800);
            return out;
        }

        if ("enable_crypto".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            runUiSync(() -> SpiderAuto.enable(0, dialogId));
            return out;
        }

        if ("set_topic_plain".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            long topicId = parseLong(a2, 0L);
            boolean plain = "true".equalsIgnoreCase(a3) || "1".equals(a3);
            SpiderKeys.setTopicPlain(0, dialogId, topicId, plain);
            out.put("isTopicPlain", SpiderKeys.isTopicPlain(selfUid, dialogId, topicId));
            return out;
        }

        if ("approve_all".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            JSONArray approved = new JSONArray();
            runUiSync(() -> {
                for (SpiderAuto.Device d : SpiderAuto.needsDecision(0, dialogId)) {
                    SpiderAuto.approve(0, dialogId, d.key);
                    approved.put(d.key);
                }
            });
            out.put("approved", approved);
            return out;
        }

        if ("rotate_key".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            SpiderV2Manager.rotateEpoch(0, selfUid, dialogId, true, null);
            return out;
        }

        if ("chat_state".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            out.put("uid", selfUid);
            out.put("dialogId", dialogId);
            out.put("connState", cm.getConnectionState());
            out.put("isAuto", SpiderAuto.isAuto(0, dialogId));
            out.put("isV2", SpiderV2Manager.isV2Chat(selfUid, dialogId));
            out.put("hasKeys", SpiderKeys.hasKeys(0, dialogId));
            out.put("hasSendableV2", SpiderV2Manager.hasSendableV2Epoch(selfUid, dialogId));
            out.put("inDoubtAuto", new JSONArray(SpiderAuto.usersInDoubt(selfUid, dialogId)));
            JSONArray devs = new JSONArray();
            List<SpiderAuto.Device> list = SpiderAuto.devices(0, dialogId);
            for (SpiderAuto.Device d : list) {
                JSONObject dobj = new JSONObject();
                dobj.put("key", d.key);
                dobj.put("userId", d.userId);
                dobj.put("state", d.state);
                dobj.put("verified", d.verified);
                dobj.put("unsaid", d.unsaid);
                dobj.put("left", d.left);
                dobj.put("myAccount", d.myAccount);
                dobj.put("code", d.code != null ? d.code : "");
                dobj.put("inDoubtV2", SpiderV2Manager.isUserInDoubt(selfUid, dialogId, d.userId));
                dobj.put("isOutV2", SpiderV2Manager.isUserOut(selfUid, dialogId, d.userId));
                devs.put(dobj);
            }
            out.put("devices", devs);

            JSONArray msgs = new JSONArray();
            for (TLRPC.Message m : loadStoredMessages(dialogId, selfUid, 40)) {
                JSONObject mo = new JSONObject();
                mo.put("id", m.id);
                mo.put("date", m.date);
                mo.put("out", m.out);
                mo.put("from", m.from_id != null ? m.from_id.user_id : 0L);
                mo.put("text", m.message != null ? m.message : "");
                mo.put("edited", m.edit_date != 0);
                mo.put("sendState", m.send_state);
                if (m.media != null) {
                    mo.put("media", m.media.getClass().getSimpleName());
                    mo.put("ttl", m.media.ttl_seconds);
                }
                if (m.reply_to != null) {
                    mo.put("replyTo", m.reply_to.reply_to_msg_id);
                    mo.put("replyTop", m.reply_to.reply_to_top_id);
                    if (m.reply_to.quote_text != null) {
                        mo.put("quote", m.reply_to.quote_text);
                    }
                }
                if (m.action != null) {
                    mo.put("action", m.action.getClass().getSimpleName());
                    if (m.action instanceof TLRPC.TL_messageActionChatDeleteUser) {
                        mo.put("actionUser", m.action.user_id);
                    }
                }
                msgs.put(mo);
            }
            out.put("messages", msgs);

            TLRPC.DraftMessage dm = MediaDataController.getInstance(0).getDraft(dialogId, 0);
            out.put("draft", dm != null && dm.message != null ? dm.message : "");

            TLRPC.Dialog dlg = mc.dialogs_dict.get(dialogId);
            if (dlg != null) {
                JSONObject dinfo = new JSONObject();
                dinfo.put("unread", dlg.unread_count);
                dinfo.put("readOut", dlg.read_outbox_max_id);
                dinfo.put("readIn", dlg.read_inbox_max_id);
                dinfo.put("topMsg", dlg.top_message);
                out.put("dialog", dinfo);
            }
            out.put("relayUnread", SpiderRelay.unreadCount(0, dialogId, 0));
            out.put("ghostOn", SpiderGhost.isOn());
            return out;
        }

        if ("send_text".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            String text = a2 == null ? "" : a2;
            int replyId = parseInt(a3, 0);
            String quoteSub = a4 == null ? "" : a4;
            int topicId = parseInt(a5, 0);
            MessageObject replyObj = replyId != 0 ? findMessageObject(dialogId, replyId, selfUid) : null;
            MessageObject topObj = null;
            if (topicId != 0) {
                topObj = findMessageObject(dialogId, topicId, selfUid);
                if (topObj == null) {
                    TLRPC.TL_message tm = new TLRPC.TL_message();
                    tm.id = topicId;
                    tm.dialog_id = dialogId;
                    tm.peer_id = mc.getPeer(dialogId);
                    topObj = new MessageObject(0, tm, false, false);
                }
            }
            final MessageObject fReply = replyObj;
            final MessageObject fTop = topObj;
            runUiSync(() -> {
                SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(
                        text, dialogId, fReply, fTop, null, true, null, null, null, true, 0, 0, null, false);
                if (fReply != null && !quoteSub.isEmpty()) {
                    String src = fReply.messageOwner != null && fReply.messageOwner.message != null ? fReply.messageOwner.message : "";
                    int idx = src.indexOf(quoteSub);
                    if (idx >= 0) {
                        p.replyQuote = ChatActivity.ReplyQuote.from(fReply, idx, quoteSub.length());
                    }
                }
                SendMessagesHelper.getInstance(0).sendMessage(p);
            });
            return out;
        }

        if ("edit_text".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            int msgId = parseInt(a2, 0);
            String newText = a3 == null ? "" : a3;
            MessageObject mo = findMessageObject(dialogId, msgId, selfUid);
            if (mo == null) {
                out.put("ok", false);
                out.put("error", "message not found " + msgId);
                return out;
            }
            runUiSync(() -> {
                mo.editingMessage = newText;
                mo.editingMessageEntities = new ArrayList<>();
                SendMessagesHelper.getInstance(0).editMessage(mo, null, null, null, null, null, null, false, false, null);
            });
            return out;
        }

        if ("delete_msg".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            int msgId = parseInt(a2, 0);
            ArrayList<Integer> ids = new ArrayList<>();
            ids.add(msgId);
            runUiSync(() -> mc.deleteMessages(ids, null, null, dialogId, 0, true, 0));
            return out;
        }

        if ("send_photo".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            String caption = a2 == null ? "" : a2;
            int ttl = parseInt(a3, 0);
            File jpg = new File(ctx.getCacheDir(), "lab_photo_" + System.currentTimeMillis() + ".jpg");
            Bitmap bmp = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            c.drawColor(ttl > 0 ? 0xff993355 : 0xff226688);
            try (FileOutputStream fos = new FileOutputStream(jpg)) {
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, fos);
            }
            bmp.recycle();
            runUiSync(() -> SendMessagesHelper.prepareSendingPhoto(
                    AccountInstance.getInstance(0), jpg.getAbsolutePath(), null, dialogId,
                    null, null, null, caption, null, null, null, ttl, null, true, 0, 0, null));
            return out;
        }

        if ("save_draft".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            String text = a2 == null ? "" : a2;
            runUiSync(() -> MediaDataController.getInstance(0).saveDraft(dialogId, 0, text, null, null, false, 0L));
            return out;
        }

        if ("set_ghost".equals(cmd)) {
            boolean enable = "on".equalsIgnoreCase(a1) || "true".equalsIgnoreCase(a1) || "1".equals(a1);
            runUiSync(() -> SpiderGhost.setOn(enable));
            out.put("ghostOn", SpiderGhost.isOn());
            return out;
        }

        if ("mark_read".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            int maxId = parseInt(a2, 0);
            runUiSync(() -> mc.markDialogAsRead(dialogId, maxId, maxId, (int) (System.currentTimeMillis() / 1000L), false, 0, 0, true, 0));
            return out;
        }

        if ("send_typing".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            runUiSync(() -> mc.sendTyping(dialogId, 0, 0, 0));
            return out;
        }

        if ("forward_msg".equals(cmd)) {
            long fromDialog = parseLong(a1, 0L);
            int msgId = parseInt(a2, 0);
            long toDialog = parseLong(a3, 0L);
            MessageObject mo = findMessageObject(fromDialog, msgId, selfUid);
            if (mo == null) {
                out.put("ok", false);
                out.put("error", "message not found " + msgId);
                return out;
            }
            ArrayList<MessageObject> list = new ArrayList<>();
            list.add(mo);
            runUiSync(() -> SendMessagesHelper.getInstance(0).sendMessage(list, toDialog, false, false, true, 0, 0));
            return out;
        }

        if ("probe_participant".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            long userId = parseLong(a2, 0L);
            int msgId = parseInt(a3, 0);
            TLRPC.Chat chat = mc.getChat(-dialogId);
            if (chat == null) chat = MessagesStorage.getInstance(0).getChatSync(-dialogId);
            if (chat == null) {
                out.put("ok", false);
                out.put("error", "chat not found " + dialogId);
                return out;
            }
            TLRPC.User user = mc.getUser(userId);
            if (user == null) user = MessagesStorage.getInstance(0).getUserSync(userId);
            TLRPC.TL_channels_getParticipant req = new TLRPC.TL_channels_getParticipant();
            req.channel = MessagesController.getInputChannel(chat);
            if (user != null && (user.access_hash != 0 || user.self)) {
                req.participant = MessagesController.getInputPeer(user);
                out.put("peerMode", "inputPeerUser");
            } else if (msgId != 0) {
                TLRPC.TL_inputPeerUserFromMessage from = new TLRPC.TL_inputPeerUserFromMessage();
                from.peer = MessagesController.getInputPeer(chat);
                from.msg_id = msgId;
                from.user_id = userId;
                req.participant = from;
                out.put("peerMode", "inputPeerUserFromMessage");
            } else {
                out.put("ok", false);
                out.put("error", "no access_hash or msgId for user " + userId);
                return out;
            }
            CountDownLatch latch = new CountDownLatch(1);
            cm.sendRequest(req, (resp, err) -> {
                try {
                    if (err != null) {
                        out.put("outcome", "error");
                        out.put("errCode", err.code);
                        out.put("errText", err.text);
                    } else if (resp instanceof TLRPC.TL_channels_channelParticipant) {
                        TLRPC.ChannelParticipant cp = ((TLRPC.TL_channels_channelParticipant) resp).participant;
                        out.put("outcome", "ok");
                        out.put("participantClass", cp == null ? "null" : cp.getClass().getSimpleName());
                        out.put("left", cp != null && cp.left);
                        if (cp instanceof TLRPC.TL_channelParticipantBanned && cp.banned_rights != null) {
                            out.put("bannedViewMessages", cp.banned_rights.view_messages);
                        }
                    } else {
                        out.put("outcome", "other");
                        out.put("respClass", resp == null ? "null" : resp.getClass().getSimpleName());
                    }
                    Log.i(TAG, "PROBE channels.getParticipant " + out.toString());
                } catch (Throwable ignore) {
                }
                latch.countDown();
            });
            if (!latch.await(30, TimeUnit.SECONDS)) {
                out.put("ok", false);
                out.put("error", "timeout");
            }
            return out;
        }

        if ("create_backup".equals(cmd)) {
            if (!SpiderBackup.hasRecoveryCode(selfUid)) {
                SpiderBackup.createOrRotateRecoveryCode(selfUid);
            }
            SpiderBackup.markRecoveryCodeConfirmed(selfUid);
            SpiderBackup.Settings s = SpiderBackup.loadSettings(selfUid);
            s.destination = SpiderBackup.DEST_SAVED_MESSAGES;
            SpiderBackup.saveSettings(selfUid, s);
            CountDownLatch latch = new CountDownLatch(1);
            SpiderBackup.createBackupAsync(0, true, res -> {
                try {
                    out.put("ok", res != null && res.ok);
                    if (res != null) {
                        out.put("records", res.recordsCount);
                        out.put("files", res.filesCount);
                        out.put("bytes", res.totalBytes);
                        out.put("parts", res.partsCount);
                        out.put("error", res.error != null ? res.error : "");
                        out.put("deliveredIds", new JSONArray(res.deliveredMsgIds));
                    }
                } catch (Throwable ignore) {
                }
                latch.countDown();
            });
            if (!latch.await(90, TimeUnit.SECONDS)) {
                out.put("ok", false);
                out.put("error", "timeout");
            }
            return out;
        }

        if ("probe_backup".equals(cmd)) {
            CountDownLatch latch = new CountDownLatch(1);
            SpiderBackup.probeSavedMessagesForBackup(0, found -> {
                try {
                    out.put("found", Boolean.TRUE.equals(found));
                } catch (Throwable ignore) {
                }
                latch.countDown();
            });
            if (!latch.await(45, TimeUnit.SECONDS)) {
                out.put("ok", false);
                out.put("error", "timeout");
            }
            return out;
        }

        if ("wake_relay".equals(cmd)) {
            SpiderRelay.wake();
            return out;
        }

        if ("leave_chat".equals(cmd)) {
            long dialogId = parseLong(a1, 0L);
            TLRPC.Chat chat = mc.getChat(-dialogId);
            if (chat == null) chat = MessagesStorage.getInstance(0).getChatSync(-dialogId);
            if (chat == null) {
                out.put("ok", false);
                out.put("error", "chat not found " + dialogId);
                return out;
            }
            CountDownLatch latch = new CountDownLatch(1);
            TLRPC.TL_channels_leaveChannel req = new TLRPC.TL_channels_leaveChannel();
            req.channel = MessagesController.getInputChannel(chat);
            cm.sendRequest(req, (resp, err) -> {
                try {
                    if (err != null) {
                        out.put("ok", false);
                        out.put("error", err.code + " " + err.text);
                    } else if (resp instanceof TLRPC.Updates) {
                        mc.processUpdates((TLRPC.Updates) resp, false);
                    }
                } catch (Throwable ignore) {
                }
                latch.countDown();
            });
            if (!latch.await(30, TimeUnit.SECONDS)) {
                out.put("ok", false);
                out.put("error", "timeout");
            }
            return out;
        }

        out.put("ok", false);
        out.put("error", "unknown cmd: " + cmd);
        return out;
    }
}
