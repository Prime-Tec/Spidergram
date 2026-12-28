/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Test-lab stage ("lab_cross"): full v2 chat Android <-> Desktop over the shared mailbox server
 * (e2e/server.py) and simulated Telegram relay board.
 *
 * Uses only real app sending/receiving paths (SendMessagesHelper, SpiderAuto, SpiderV2Manager,
 * SpiderRelay, SpiderArchive) without *ForTest helpers. Leaves SpiderE2ELater and the default walk untouched.
 */
final class SpiderE2ELab {

    private static final String TAG = "E2E";
    private static final long ME = SpiderE2E.ME;
    private static final long PC = 777092L;
    private static final long PLAIN = SpiderE2E.PLAIN;
    private static final String PC_NAME = "pc_chat";

    private static volatile boolean active;
    private static volatile boolean pumping;
    private static int asked;
    private static int sentNumbers = 980_000;
    private static final ExecutorService letters = Executors.newSingleThreadExecutor();
    private static final CopyOnWriteArrayList<String> sentWires = new CopyOnWriteArrayList<>();

    private SpiderE2ELab() {
    }

    /** SpiderE2E.serve hook when lab_cross is active and Telegram is reachable. */
    static byte[] serve(TLObject request) {
        if (!active || !SpiderE2E.telegramUp) {
            return null;
        }
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            if (r.schedule_date != 0) {
                return null;
            }
            long to = SpiderE2E.peerIdOf(r.peer);
            if (to != PC && to != PLAIN) {
                return null;
            }
            int mid = ++sentNumbers;
            sentWires.add(r.message);
            TLRPC.TL_updates u = new TLRPC.TL_updates();
            u.date = SpiderE2E.now();
            TL_update.TL_updateMessageID id = new TL_update.TL_updateMessageID();
            id.id = mid;
            id.random_id = r.random_id;
            TLRPC.TL_message m = SpiderE2E.onTheWire(to, ME, mid, r.message, SpiderE2E.now());
            m.out = true;
            u.updates.add(id);
            u.updates.add(newMsgUpdate(m));
            if (to == PC) {
                final String wire = r.message;
                letters.execute(() -> {
                    try {
                        put("lab_tg " + PC, new JSONObject()
                                .put("from", String.valueOf(ME))
                                .put("id", mid)
                                .put("text", wire));
                    } catch (Exception e) {
                        SpiderE2E.check("lab_cross: Telegram delivers to desktop", false, e);
                    }
                });
            }
            return SpiderE2E.bytes(u);
        }
        return null;
    }

    private static TLRPC.Update newMsgUpdate(TLRPC.Message m) {
        TL_update.TL_updateNewMessage n = new TL_update.TL_updateNewMessage();
        n.message = m;
        n.pts = MessagesStorage.getInstance(0).getLastPtsValue() + 1;
        n.pts_count = 1;
        return n;
    }

    private static JSONArray values(String name, int after) throws Exception {
        return SpiderE2E.http(new JSONObject().put("op", "test_from").put("name", name).put("after", after))
                .getJSONArray("values");
    }

    private static void put(String name, Object value) throws Exception {
        SpiderE2E.http(new JSONObject().put("op", "test_add").put("name", name).put("value", value));
    }

    private static Object pc(String what, Object... more) throws Exception {
        JSONObject o = new JSONObject().put("what", what);
        for (int i = 0; i < more.length; i += 2) {
            o.put((String) more[i], more[i + 1]);
        }
        int n = ++asked;
        put(PC_NAME + " shall do", o);
        for (long end = System.currentTimeMillis() + 60_000; System.currentTimeMillis() < end; SpiderE2E.sleep(300)) {
            JSONArray a = values(PC_NAME + " has done", n);
            if (a.length() > 0) {
                String error = a.getJSONObject(0).optString("error");
                if (!error.isEmpty()) {
                    SpiderE2E.check("lab_cross: desktop handled " + what, false, error);
                }
                return a.getJSONObject(0).opt("value");
            }
        }
        throw new IllegalStateException("lab_cross: desktop did not answer " + what);
    }

    private static JSONObject lookPc() throws Exception {
        pc("poll");
        return (JSONObject) pc("look");
    }

    private static int pcCount(String text) throws Exception {
        JSONArray texts = lookPc().getJSONArray("texts");
        int n = 0;
        for (int i = 0; i < texts.length(); i++) {
            if (text.equals(texts.optString(i))) {
                n++;
            }
        }
        return n;
    }

    private static int phoneCount(long dialogId, String text) {
        int n = 0;
        for (TLRPC.Message m : SpiderE2E.all(dialogId)) {
            if (text.equals(m.message)) {
                n++;
            }
        }
        return n;
    }

    private static void sendPhone(long dialogId, String text) {
        SpiderE2E.ui(() -> SendMessagesHelper.getInstance(0).sendMessage(
                SendMessagesHelper.SendMessageParams.of(
                        text, dialogId, null, null, null, true, null, null, null, true, 0, 0, null, false)));
    }

    private static void pump() {
        int taken = 0;
        while (pumping) {
            try {
                JSONArray news = SpiderE2E.telegramUp ? values("lab_tg " + ME, taken) : new JSONArray();
                for (int i = 0; i < news.length(); i++) {
                    taken++;
                    final String text = news.getJSONObject(i).getString("text");
                    final int id = ++sentNumbers;
                    SpiderE2E.ui(() -> {
                        TLRPC.Message m = SpiderE2E.fromTelegram(PC, PC, id, text, SpiderE2E.now());
                        SpiderRelay.apply(0, new ArrayList<>(Collections.singletonList(newMsgUpdate(m))));
                    });
                }
            } catch (Exception e) {
                Log.e(TAG, "lab_cross pump", e);
            }
            SpiderE2E.sleep(400);
        }
    }

    private static void meetDesktop() throws Exception {
        TLRPC.TL_messages_dialogs pack = new TLRPC.TL_messages_dialogs();
        TLRPC.TL_user user = SpiderE2E.user(PC, "ПК-стенд", "", "pc_lab");
        int date = SpiderE2E.now() - 3600;
        int id = ++sentNumbers;
        pack.users.add(user);
        TLRPC.TL_dialog d = new TLRPC.TL_dialog();
        d.id = PC;
        d.peer = new TLRPC.TL_peerUser();
        d.peer.user_id = PC;
        d.top_message = id;
        d.read_inbox_max_id = id;
        d.read_outbox_max_id = id;
        d.notify_settings = new TLRPC.TL_peerNotifySettings();
        d.last_message_date = date;
        pack.dialogs.add(d);
        pack.messages.add(SpiderE2E.message(PC, PC, id, "Начало стенда", date));
        MessagesStorage.getInstance(0).putUsersAndChats(pack.users, pack.chats, true, true);
        SpiderE2E.ui(() -> {
            MessagesController.getInstance(0).putUsers(pack.users, false);
            MessagesController.getInstance(0).dialogs_dict.put(PC, d);
        });
        MessagesStorage.getInstance(0).putDialogs(pack, 0);
        SpiderE2E.sleep(1500);
    }

    static void run() throws Exception {
        SpiderE2E.log("== lab_cross: Android <-> Desktop full v2 chat");
        SpiderE2E.await("lab_cross: desktop participant ready", 60_000,
                () -> values(PC_NAME + " has done", 0).length() > 0, null);
        if (values(PC_NAME + " has done", 0).length() == 0) {
            return;
        }
        SpiderV2Manager.noteServerTime(SpiderE2E.now());
        active = true;
        SpiderE2E.telegramUp = true;
        meetDesktop();
        pumping = true;
        new Thread(SpiderE2ELab::pump, "lab_cross_pump").start();

        try {
            // 1. Pair Android and Desktop into a live v2 DM through real control exchange
            SpiderE2E.serverDelay = 1500;
            SpiderE2E.ui(() -> SpiderAuto.enable(0, PC));
            pc("open", "me", String.valueOf(PC), "other", String.valueOf(ME), "plain", String.valueOf(PLAIN));
            final long[] lastTry = {System.currentTimeMillis()};
            SpiderE2E.await("lab_cross: both sides hold a sendable v2 epoch", 120_000, () -> {
                for (SpiderAuto.Device d : SpiderAuto.needsDecision(0, PC)) {
                    SpiderE2E.ui(() -> SpiderAuto.approve(0, PC, d.key));
                }
                boolean here = SpiderV2Manager.hasSendableV2Epoch(ME, PC);
                boolean there = lookPc().getBoolean("hasKey");
                if (System.currentTimeMillis() - lastTry[0] > 15_000) {
                    lastTry[0] = System.currentTimeMillis();
                    if (!there) {
                        pc("key");
                    } else if (!here) {
                        SpiderV2Manager.rotateEpoch(0, ME, PC, true, null);
                    }
                }
                return here && there;
            }, () -> "here=" + SpiderV2Manager.hasSendableV2Epoch(ME, PC) + " there=" + lookPc());
            SpiderE2E.serverDelay = 0;

            // 2. Online bidirectional v2 messages + check no plaintext on the wire
            SpiderE2E.open(PC);
            sentWires.clear();
            final String msg1 = "Привет с Android при живом Telegram";
            sendPhone(PC, msg1);
            SpiderE2E.await("lab_cross: desktop decrypts Android online message", 30_000,
                    () -> pcCount(msg1) == 1, () -> lookPc().toString());
            boolean wireEncrypted = !sentWires.isEmpty();
            for (String w : sentWires) {
                if (!SpiderCodec.looksEncrypted(w) || w.contains(msg1)) {
                    wireEncrypted = false;
                }
            }
            SpiderE2E.check("lab_cross: Android wire carries only ciphertext", wireEncrypted, sentWires.size());

            final String msg2 = "Ответ с ПК при живом Telegram";
            pc("send", "text", msg2);
            SpiderE2E.await("lab_cross: Android decrypts desktop online message", 30_000,
                    () -> phoneCount(PC, msg2) == 1, () -> SpiderE2E.dump(PC));

            // 3. Both go offline from Telegram -> communicate strictly over backup channel (relay)
            SpiderE2E.telegramUp = false;
            pc("online", "isOnline", false);
            SpiderE2E.sleep(2000);

            final String off1 = "С Android без Telegram через запасной канал";
            sendPhone(PC, off1);
            SpiderE2E.await("lab_cross: desktop receives Android message without Telegram", 35_000,
                    () -> pcCount(off1) == 1, () -> lookPc().toString());

            final String off2 = "С ПК без Telegram через запасной канал";
            pc("send", "text", off2);
            SpiderE2E.await("lab_cross: Android receives desktop message without Telegram", 35_000,
                    () -> {
                        SpiderRelay.wake();
                        return phoneCount(PC, off2) == 1;
                    }, () -> SpiderE2E.dump(PC));

            // 4. Epoch rotation without Telegram (KEYS_V2 chain-hopping via backup channel)
            SpiderV2Manager.rotateEpoch(0, ME, PC, true, null);
            SpiderE2E.sleep(3000);
            final String afterRekey = "Новое сообщение новой эпохи без Telegram";
            sendPhone(PC, afterRekey);
            SpiderE2E.await("lab_cross: desktop catches new epoch and decrypts without Telegram", 45_000,
                    () -> pcCount(afterRekey) == 1, () -> lookPc().toString());

            // 5. Return of Telegram: delayed copies produce zero duplicates
            SpiderE2E.telegramUp = true;
            pc("online", "isOnline", true);
            SpiderE2E.sleep(4000);
            SpiderE2E.check("lab_cross: no duplicates on Android after Telegram returns",
                    phoneCount(PC, msg1) == 1 && phoneCount(PC, msg2) == 1
                            && phoneCount(PC, off1) == 1 && phoneCount(PC, off2) == 1
                            && phoneCount(PC, afterRekey) == 1,
                    SpiderE2E.dump(PC));
            SpiderE2E.check("lab_cross: no duplicates on desktop after Telegram returns",
                    pcCount(msg1) == 1 && pcCount(off1) == 1 && pcCount(afterRekey) == 1,
                    lookPc().toString());

            // 6. Forward encrypted message to plain chat (CONTEXT_FORWARD): Android -> Desktop
            MessageObject toForward = SpiderE2E.shown(msg1);
            SpiderE2E.check("lab_cross: Android message available for forward", toForward != null, null);
            if (toForward != null) {
                sentWires.clear();
                SpiderE2E.ui(() -> SendMessagesHelper.getInstance(0).sendMessage(
                        new ArrayList<>(Collections.singletonList(toForward)), PLAIN, false, false, true, 0, 0));
                SpiderE2E.await("lab_cross: forwarded ciphertext captured", 15_000, () -> !sentWires.isEmpty(), null);
                String fwdWire = sentWires.isEmpty() ? "" : sentWires.get(sentWires.size() - 1);
                SpiderE2E.check("lab_cross: forwarded message stays encrypted",
                        SpiderCodec.looksEncrypted(fwdWire) && !fwdWire.contains(msg1), fwdWire);
                JSONObject opened = (JSONObject) pc("open_forwarded", "from", String.valueOf(ME), "wire", fwdWire);
                SpiderE2E.check("lab_cross: desktop decrypts Android CONTEXT_FORWARD message",
                        opened != null && opened.optBoolean("opened") && msg1.equals(opened.optString("text")),
                        opened);
            }

            SpiderE2E.back();
        } finally {
            SpiderE2E.serverDelay = 0;
            try {
                pc("close");
            } catch (Throwable ignore) {
            }
            pumping = false;
            active = false;
        }
    }

    static void afterRestart() {
        SpiderE2E.log("== lab_cross: verifying messages survived restart from archive");
        SpiderE2E.check("lab_cross: online messages survive restart",
                phoneCount(PC, "Привет с Android при живом Telegram") == 1
                        && phoneCount(PC, "Ответ с ПК при живом Telegram") == 1,
                SpiderE2E.dump(PC));
        SpiderE2E.check("lab_cross: relay-only messages survive restart",
                phoneCount(PC, "С Android без Telegram через запасной канал") == 1
                        && phoneCount(PC, "С ПК без Telegram через запасной канал") == 1
                        && phoneCount(PC, "Новое сообщение новой эпохи без Telegram") == 1,
                SpiderE2E.dump(PC));
    }
}
