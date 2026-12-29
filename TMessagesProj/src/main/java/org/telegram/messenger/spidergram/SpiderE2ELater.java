package org.telegram.messenger.spidergram;

import android.os.Bundle;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Test branch only: messages for later. The mailbox server is the real code of relay-yc with its database in memory;
 * Telegram is made up here and can be told to be away, to be deaf to changes, or to send what it has.
 */
final class SpiderE2ELater {

    private static final long ME = SpiderE2E.ME;
    private static final long PEER = SpiderE2E.PEER;
    /** The app for Windows (e2e/pc.sh). */
    private static final long PC = 777090L;
    /** What is sent to them at once reaches Telegram. */
    private static final Set<Long> reached = ConcurrentHashMap.newKeySet();

    private static final class Kept {
        long dialogId;
        String wire;
        int date;
        long randomId;
    }

    /** This Telegram's list of scheduled messages. */
    private static final TreeMap<Integer, Kept> kept = new TreeMap<>();
    private static volatile boolean active;
    /** It answers every change with an error. */
    private static volatile boolean deaf;
    /** It says so many milliseconds later that it has got a scheduled message, and what number that has. */
    static volatile long slow;
    /** Numbers of this phone's own that it was asked about: it knows none of them. */
    private static final CopyOnWriteArrayList<String> strange = new CopyOnWriteArrayList<>();
    private static int numbers = 40;
    private static int sentNumbers = 990_000;
    /** What it was asked to do, in order. */
    private static final CopyOnWriteArrayList<String> log = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<Integer> revoked = new CopyOnWriteArrayList<>();

    private SpiderE2ELater() {
    }

    // ---- Telegram ---------------------------------------------------------------------------------------

    /** SpiderE2E.serve: the request as it leaves the phone. */
    static byte[] serve(TLObject request) {
        if (!active || !SpiderE2E.telegramUp) {
            return null;
        }
        try {
            TLObject a = answer(request);
            return a == null ? null : SpiderE2E.bytes(a);
        } catch (Throwable e) {
            Log.e("E2E", "later", e);
            SpiderE2E.check("this Telegram understands the request", false, request.getClass().getSimpleName() + " " + e);
            return null;
        }
    }

    static boolean isScheduling(TLObject request) {
        return request instanceof TLRPC.TL_messages_sendMessage && ((TLRPC.TL_messages_sendMessage) request).schedule_date != 0;
    }

    private static void known(TLObject request, List<Integer> ids) {
        for (int id : ids) {
            if (id <= 0) {
                strange.add(request.getClass().getSimpleName() + " " + id);
            }
        }
    }

    private static TLObject answer(TLObject request) {
        if (request instanceof TLRPC.TL_messages_editMessage) {
            known(request, Collections.singletonList(((TLRPC.TL_messages_editMessage) request).id));
        } else if (request instanceof TLRPC.TL_messages_deleteScheduledMessages) {
            known(request, ((TLRPC.TL_messages_deleteScheduledMessages) request).id);
        } else if (request instanceof TLRPC.TL_messages_sendScheduledMessages) {
            known(request, ((TLRPC.TL_messages_sendScheduledMessages) request).id);
        }
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = SpiderE2E.now();
        synchronized (kept) {
            if (request instanceof TLRPC.TL_messages_sendMessage && !isScheduling(request)) {
                TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
                long to = SpiderE2E.peerIdOf(r.peer);
                if (!reached.contains(to)) {
                    return null;
                }
                TL_update.TL_updateMessageID id = new TL_update.TL_updateMessageID();
                id.id = ++sentNumbers;
                id.random_id = r.random_id;
                TLRPC.TL_message m = raw(to, sentNumbers, r.message, SpiderE2E.now());
                m.from_scheduled = false;
                u.updates.add(id);
                u.updates.add(news(to, m));
                if (to == PC) {
                    toComputer(r.message);
                }
                return u;
            }
            if (request instanceof TLRPC.TL_messages_sendMessage && ((TLRPC.TL_messages_sendMessage) request).schedule_date != 0) {
                TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
                Kept k = new Kept();
                k.dialogId = SpiderE2E.peerIdOf(r.peer);
                k.wire = r.message;
                k.date = r.schedule_date;
                k.randomId = r.random_id;
                kept.put(++numbers, k);
                log.add("schedule " + numbers);
                TL_update.TL_updateMessageID id = new TL_update.TL_updateMessageID();
                id.id = numbers;
                id.random_id = r.random_id;
                u.updates.add(id);
                u.updates.add(scheduled(numbers, k));
                return u;
            }
            if (request instanceof TLRPC.TL_messages_editMessage && ((TLRPC.TL_messages_editMessage) request).schedule_date != 0) {
                TLRPC.TL_messages_editMessage r = (TLRPC.TL_messages_editMessage) request;
                Kept k = kept.get(r.id);
                if (deaf || k == null) {
                    log.add("refused edit " + r.id);
                    return error(k == null ? "MESSAGE_ID_INVALID" : "CHAT_WRITE_FORBIDDEN");
                }
                if ((r.flags & 2048) != 0) {
                    k.wire = r.message;
                }
                k.date = r.schedule_date;
                log.add("edit " + r.id);
                u.updates.add(scheduled(r.id, k));
                return u;
            }
            if (request instanceof TLRPC.TL_messages_deleteScheduledMessages) {
                TLRPC.TL_messages_deleteScheduledMessages r = (TLRPC.TL_messages_deleteScheduledMessages) request;
                TL_update.TL_updateDeleteScheduledMessages d = new TL_update.TL_updateDeleteScheduledMessages();
                d.peer = peer(SpiderE2E.peerIdOf(r.peer));
                for (int id : r.id) {
                    kept.remove(id);
                    d.messages.add(id);
                    log.add("unschedule " + id);
                }
                u.updates.add(d);
                return u;
            }
            if (request instanceof TLRPC.TL_messages_sendScheduledMessages) {
                TLRPC.TL_messages_sendScheduledMessages r = (TLRPC.TL_messages_sendScheduledMessages) request;
                for (int id : r.id) {
                    log.add("send now " + id);
                    if (!kept.containsKey(id)) {
                        return error("MESSAGE_ID_INVALID");
                    }
                    u.updates.addAll(sent(id));
                }
                return u;
            }
            if (request instanceof TLRPC.TL_messages_getScheduledHistory) {
                TLRPC.TL_messages_messages m = new TLRPC.TL_messages_messages();
                long dialogId = SpiderE2E.peerIdOf(((TLRPC.TL_messages_getScheduledHistory) request).peer);
                for (Map.Entry<Integer, Kept> e : kept.entrySet()) {
                    if (e.getValue().dialogId == dialogId) {
                        m.messages.add(raw(dialogId, e.getKey(), e.getValue().wire, e.getValue().date));
                    }
                }
                return m;
            }
            if (request instanceof TLRPC.TL_messages_deleteMessages && ((TLRPC.TL_messages_deleteMessages) request).revoke) {
                revoked.addAll(((TLRPC.TL_messages_deleteMessages) request).id);
                TLRPC.TL_messages_affectedMessages a = new TLRPC.TL_messages_affectedMessages();
                a.pts = MessagesStorage.getInstance(0).getLastPtsValue();
                return a;
            }
            if (request instanceof TLRPC.TL_channels_deleteMessages) {
                revoked.addAll(((TLRPC.TL_channels_deleteMessages) request).id);
                TLRPC.TL_messages_affectedMessages a = new TLRPC.TL_messages_affectedMessages();
                a.pts = Math.max(1, MessagesStorage.getInstance(0).getChannelPtsSync(((TLRPC.TL_channels_deleteMessages) request).channel.channel_id));
                return a;
            }
        }
        return null;
    }

    private static TLRPC.TL_error error(String text) {
        TLRPC.TL_error e = new TLRPC.TL_error();
        e.code = 400;
        e.text = text;
        return e;
    }

    private static TLRPC.Peer peer(long dialogId) {
        TLRPC.Peer p = dialogId > 0 ? new TLRPC.TL_peerUser() : new TLRPC.TL_peerChannel();
        p.user_id = Math.max(0, dialogId);
        p.channel_id = Math.max(0, -dialogId);
        return p;
    }

    private static TLRPC.TL_message raw(long dialogId, int id, String wire, int date) {
        TLRPC.TL_message m = SpiderE2E.onTheWire(dialogId, ME, id, wire, date);
        m.out = true;
        m.from_scheduled = true;
        return m;
    }

    private static TLRPC.Update scheduled(int id, Kept k) {
        TL_update.TL_updateNewScheduledMessage n = new TL_update.TL_updateNewScheduledMessage();
        n.message = raw(k.dialogId, id, k.wire, k.date);
        return n;
    }

    /** What everybody gets when Telegram sends a scheduled message. */
    private static ArrayList<TLRPC.Update> sent(int id) {
        Kept k = kept.remove(id);
        ArrayList<TLRPC.Update> list = new ArrayList<>();
        TL_update.TL_updateDeleteScheduledMessages gone = new TL_update.TL_updateDeleteScheduledMessages();
        gone.flags |= 1;
        gone.peer = peer(k.dialogId);
        gone.messages.add(id);
        gone.sent_messages.add(++sentNumbers);
        list.add(gone);
        list.add(news(k.dialogId, raw(k.dialogId, sentNumbers, k.wire, SpiderE2E.now())));
        return list;
    }

    static TLRPC.Update news(long dialogId, TLRPC.Message m) {
        if (dialogId < 0) {
            TL_update.TL_updateNewChannelMessage n = new TL_update.TL_updateNewChannelMessage();
            n.message = m;
            n.pts = Math.max(1, MessagesStorage.getInstance(0).getChannelPtsSync(-dialogId)) + 1;
            n.pts_count = 1;
            return n;
        }
        TL_update.TL_updateNewMessage n = new TL_update.TL_updateNewMessage();
        n.message = m;
        n.pts = MessagesStorage.getInstance(0).getLastPtsValue() + 1;
        n.pts_count = 1;
        return n;
    }

    /** Its time has come at Telegram: the message goes into the chat with the text that Telegram has. */
    private static int telegramSends(int id) {
        ArrayList<TLRPC.Update> list;
        synchronized (kept) {
            list = sent(id);
        }
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = SpiderE2E.now();
        u.updates.addAll(list);
        TLRPC.TL_updates read = (TLRPC.TL_updates) SpiderE2E.read(new TLRPC.TL_messages_sendMessage(), SpiderE2E.bytes(u), 0);
        SpiderRelay.apply(0, read.updates);
        return sentNumbers;
    }

    /** A message of another person comes from Telegram. */
    private static void arrives(long dialogId, long from, int id, String wire) {
        ArrayList<TLRPC.Update> list = new ArrayList<>();
        list.add(news(dialogId, SpiderE2E.fromTelegram(dialogId, from, id, wire, SpiderE2E.now())));
        SpiderRelay.apply(0, list);
    }

    private static Kept at(int id) {
        synchronized (kept) {
            return kept.get(id);
        }
    }

    private static int last() {
        synchronized (kept) {
            return kept.isEmpty() ? 0 : kept.lastKey();
        }
    }

    // ---- our server ----------------------------------------------------------------------------------------

    private static JSONArray waiting() throws Exception {
        return SpiderE2E.http(new JSONObject().put("op", "test_later")).getJSONArray("waiting");
    }

    /** For so many seconds it answers that it is busy. */
    private static void serverFails(int seconds) throws Exception {
        SpiderE2E.http(new JSONObject().put("op", "test_later").put("fail", seconds));
    }

    /** What the server has, and what the app thinks of each of its messages (names are there in a build without the optimizer). */
    private static String both() {
        StringBuilder b = new StringBuilder();
        try {
            b.append(waiting()).append(" now ").append(SpiderE2E.now()).append('/').append(SpiderV2Manager.serverNowSeconds(0));
            java.lang.reflect.Field f = SpiderLater.class.getDeclaredField("accounts");
            f.setAccessible(true);
            for (Object all : ((Map<?, ?>) f.get(null)).values()) {
                for (Object e : new ArrayList<>(((Map<?, ?>) all).values())) {
                    b.append("\n    ");
                    for (java.lang.reflect.Field x : e.getClass().getDeclaredFields()) {
                        x.setAccessible(true);
                        Object v = x.get(e);
                        if (v instanceof Number && ((Number) v).longValue() != 0 || Boolean.TRUE.equals(v) || "error".equals(x.getName()) && v != null) {
                            b.append(x.getName()).append('=').append(v).append(' ');
                        }
                    }
                }
            }
        } catch (Throwable t) {
            b.append(' ').append(t);
        }
        return b.toString();
    }

    private static boolean waits(int n, long at, int least) throws Exception {
        JSONArray a = waiting();
        return a.length() == n && (n == 0 || a.getJSONObject(n - 1).getLong("at") == at && a.getJSONObject(n - 1).getInt("v") >= least);
    }

    /**
     * The server has the last version, and that one says that Telegram has it as well. It may be the first version already:
     * that depends on who answers first.
     */
    private static boolean told(long at) throws Exception {
        if (!waits(1, at, 1)) {
            return false;
        }
        for (SpiderLater.Entry e : SpiderLater.snapshot(ME)) {
            if (e.done == 0 && e.okAt == at && e.okV == version() && e.okFlag == 0 && !e.asked) {
                return true;
            }
        }
        return false;
    }

    private static int version() throws Exception {
        JSONArray a = waiting();
        return a.length() == 0 ? 0 : a.getJSONObject(a.length() - 1).getInt("v");
    }

    // ---- the app -------------------------------------------------------------------------------------------

    private static void schedule(long dialogId, String text, int at) {
        SpiderE2E.ui(() -> SendMessagesHelper.getInstance(0).sendMessage(
                SendMessagesHelper.SendMessageParams.of(text, dialogId, null, null, null, true, null, null, null, true, at, 0, null, false)));
    }

    private static void openList(long dialogId) {
        SpiderE2E.ui(() -> {
            Bundle b = new Bundle();
            b.putLong(dialogId > 0 ? "user_id" : "chat_id", Math.abs(dialogId));
            b.putInt("chatMode", ChatActivity.MODE_SCHEDULED);
            LaunchActivity.instance.getActionBarLayout().presentFragment(new ChatActivity(b));
        });
        SpiderE2E.await("the list of scheduled messages opens", 20000, () -> SpiderE2E.chat() != null && SpiderE2E.chat().isInScheduleMode(), null);
        SpiderE2E.sleep(1500);
    }

    private static String mark(String text) {
        MessageObject o = SpiderE2E.shown(text);
        return o == null ? "not in the list" : String.valueOf(SpiderLater.mark(o));
    }

    private static void awaitMark(String name, String text, String want) {
        SpiderE2E.await(name, 40000, () -> want.equals(mark(text)), () -> mark(text) + ", on the server " + waiting() + ", Telegram " + log);
    }

    private static int count(long dialogId, String text) {
        int n = 0;
        for (TLRPC.Message m : SpiderE2E.all(dialogId)) {
            if (text.equals(m.message)) {
                n++;
            }
        }
        return n;
    }

    private static void delete(long dialogId, int mid) {
        SpiderE2E.ui(() -> MessagesController.getInstance(0).deleteMessages(new ArrayList<>(Collections.singletonList(mid)), null, null, dialogId, 0, false, ChatActivity.MODE_SCHEDULED));
    }

    private static void edit(long dialogId, String old, String text, int at) {
        SpiderE2E.ui(() -> SendMessagesHelper.getInstance(0).editMessage(SpiderE2E.shown(old), text, false, SpiderE2E.chat(), null, at, 0));
    }

    /** The next message of mine in the mailbox, or null after so many milliseconds. */
    private static SpiderRelayCodec.Item letter(SpiderE2E.Peer peer, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        do {
            SpiderRelayCodec.Item item = peer.next(PEER, SpiderRelayCodec.TYPE_MESSAGE);
            if (item != null) {
                return item;
            }
            SpiderE2E.sleep(700);
        } while (System.currentTimeMillis() < end);
        return null;
    }

    private static void only(String name, long dialogId, String text, String... gone) {
        SpiderE2E.await(name, 30000, () -> {
            for (String s : gone) {
                if (count(dialogId, s) != 0) {
                    return false;
                }
            }
            return count(dialogId, text) == 1;
        }, () -> SpiderE2E.dump(dialogId));
        SpiderE2E.sleep(2500);
        boolean ok = count(dialogId, text) == 1;
        for (String s : gone) {
            ok &= count(dialogId, s) == 0;
        }
        SpiderE2E.check(name + ", and it stays so", ok, SpiderE2E.dump(dialogId));
    }

    // ---- the walk --------------------------------------------------------------------------------------------

    static void run(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.log("== messages for later");
        peer.skip(PEER);
        active = true;
        boolean wasConnected = SpiderE2E.connected || !SpiderRelay.telegramDown(0);
        try {
            disconnect();
            away(peer);
            both(peer);
            withoutNumber(peer);
            deafTelegram(peer);
            cancelWithoutTelegram(peer);
            cancelWithoutServer(peer);
            movedAndNow(peer);
            movedLater(peer);
            nowWithoutTelegram(peer);
            deletedElsewhere(peer);
            received(peer);
            SpiderE2EV2.laterInNewEpoch();
            withComputer();
            SpiderE2E.check("later: Telegram was never asked about a number of this phone", strange.isEmpty(), strange);
        } finally {
            slow = 0;
            reached.clear();
            if (wasConnected) {
                org.telegram.tgnet.ConnectionsManager.onConnectionStateChanged(org.telegram.tgnet.ConnectionsManager.ConnectionStateConnected, 0);
            }
            SpiderE2E.telegramUp = false;
            active = false;
            deaf = false;
            serverFails(0);
        }
    }

    /** Telegram cannot be reached from the beginning to the end. */
    private static void away(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = false;
        final String text = "Отложено без Telegram";
        final int at = SpiderE2E.now() + 45;
        schedule(PEER, text, at);
        SpiderE2E.await("later: the server has it at once", 30000, () -> waits(1, at, 1), SpiderE2ELater::both);
        openList(PEER);
        awaitMark("later: the list says so", text, SpiderStrings.LATER_ON_SERVER);
        SpiderE2E.shot("80-later-on-server");
        SpiderE2E.check("later: nobody has it before its time", letter(peer, 2000) == null && count(PEER, text) == 0, SpiderE2E.dump(PEER));
        SpiderE2E.check("later: logging out would warn", SpiderLater.logoutNote(0).contains("1"), SpiderLater.logoutNote(0));
        SpiderE2E.back();
        SpiderRelayCodec.Item item = letter(peer, 60000);
        // By the clock of the server, which sends it: the one of the emulator may be a little behind.
        double clock = SpiderE2E.http(new JSONObject().put("op", "test_later")).getDouble("now");
        String came = item == null ? null : peer.open(PEER, item).text;
        SpiderE2E.check("later: at its time the other phone gets it from the mailbox", item != null && text.equals(came) && item.date == at && item.relayOnly()
                && clock >= at, item == null ? "nothing" : came + " " + item.date + " " + at + " at " + clock + " flags " + item.flags);
        only("later: it is in my chat once", PEER, text);
        openList(PEER);
        SpiderE2E.await("later: it has left the list", 15000, () -> SpiderE2E.shown(text) == null, null);
        SpiderE2E.back();
        SpiderE2E.check("later: the other phone gets it once", letter(peer, 6000) == null, null);
    }

    /** Both have it; its text is changed. */
    private static void both(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = true;
        final String text = "Отложено в обоих местах", changed = "Отложено и исправлено";
        final int at = SpiderE2E.now() + 60;
        schedule(PEER, text, at);
        SpiderE2E.await("later: Telegram has it too", 20000, () -> last() != 0 && SpiderCodec.looksEncrypted(at(last()).wire), () -> log);
        final int id = last();
        SpiderE2E.await("later: the server is told that Telegram has it", 30000, () -> told(at), SpiderE2ELater::both);
        openList(PEER);
        awaitMark("later: the mark with Telegram", text, SpiderStrings.LATER_ON_SERVER);
        final String first = at(id).wire;
        final int v = version();
        edit(PEER, text, changed, at);
        SpiderE2E.await("later: both get the new text", 40000, () -> waits(1, at, v + 1) && !first.equals(at(id).wire), () -> both() + " " + log);
        awaitMark("later: the mark after a change", changed, SpiderStrings.LATER_ON_SERVER);
        SpiderE2E.shot("81-later-changed");
        SpiderE2E.back();
        SpiderRelayCodec.Item item = letter(peer, 80000);
        SpiderE2E.check("later: the new text goes out, and it says that Telegram has it", item != null && changed.equals(peer.open(PEER, item).text) && !item.relayOnly(), item == null ? "nothing" : peer.open(PEER, item).text + " flags " + item.flags);
        SpiderE2E.check("later: it is the same ciphertext as Telegram's", item != null && SpiderCodec.wrapBytes(item.envelope).equals(at(id).wire), null);
        SpiderExtras.Later says = item == null ? null : peer.open(PEER, item).extras.later;
        SpiderE2E.check("later: it names the one before it", says != null && says.before.contains(SpiderRelayCodec.wireId(first)), says == null ? null : says.before);
        telegramSends(id);
        only("later: one message with Telegram's copy", PEER, changed, text);
        SpiderE2E.check("later: the other phone gets it once here too", letter(peer, 4000) == null, null);
        // and if Telegram brings the old one, wherever it comes from
        arrives(PEER, ME, ++sentNumbers, first);
        SpiderE2E.sleep(3500);
        only("later: an old copy after the new one is hidden", PEER, changed, text);
    }

    private static TLRPC.TL_messages_sendScheduledMessages now(long dialogId, int id) {
        TLRPC.TL_messages_sendScheduledMessages req = new TLRPC.TL_messages_sendScheduledMessages();
        req.peer = MessagesController.getInstance(0).getInputPeer(dialogId);
        req.id.add(id);
        return req;
    }

    /** Telegram has not said yet what number the message has: it can be changed, moved, sent and taken back all the same. */
    private static void withoutNumber(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = true;
        slow = 15000;
        final String text = "Ещё без номера", changed = "Без номера, но исправлено";
        final int at = SpiderE2E.now() + 86400, sooner = at - 3600;
        openList(PEER);
        schedule(PEER, text, at);
        SpiderE2E.await("later: on the server before Telegram has said its number", 12000, () -> waits(1, at, 1) && SpiderE2E.shown(text) != null, () -> both() + " " + mark(text));
        final MessageObject o = SpiderE2E.shown(text);
        SpiderE2E.check("later: it can be changed", o.getId() < 0 && o.canEditMessage(null) && !o.canEditMedia(), o.getId());
        edit(PEER, text, changed, at);
        SpiderE2E.await("later: the list has the new text at once", 5000, () -> SpiderE2E.shown(changed) != null && SpiderE2E.shown(text) == null && SpiderE2E.shown(changed).getId() < 0, () -> mark(changed));
        edit(PEER, changed, null, sooner);
        SpiderE2E.await("later: the server has the text and the time", 6000, () -> waits(1, sooner, 2), SpiderE2ELater::both);
        SpiderE2E.await("later: and the list the time", 5000, () -> SpiderE2E.shown(changed) != null && SpiderE2E.shown(changed).messageOwner.date == sooner, () -> mark(changed));
        final int id = last();
        final String first = at(id).wire;
        SpiderE2E.check("later: Telegram has the first one so far", at(id).date == at, at(id).date);
        SpiderE2E.await("later: once the number is known, Telegram gets both changes", 40000, () -> at(id).date == sooner && !first.equals(at(id).wire), () -> log);
        SpiderE2E.await("later: and the list has that number", 10000, () -> SpiderE2E.shown(changed) != null && SpiderE2E.shown(changed).getId() == id, () -> mark(changed) + " " + log);
        awaitMark("later: nothing is open any more", changed, SpiderStrings.LATER_ON_SERVER);
        delete(PEER, id);
        SpiderE2E.await("later: it is taken back everywhere", 30000, () -> waits(0, 0, 0) && at(id) == null && SpiderE2E.shown(changed) == null, () -> both() + " " + log);

        final String second = "Отправить, пока нет номера";
        schedule(PEER, second, at);
        SpiderE2E.await("later: another one without a number", 12000, () -> waits(1, at, 1) && SpiderE2E.shown(second) != null && last() > id, SpiderE2ELater::both);
        final TLRPC.TL_messages_sendScheduledMessages req = now(PEER, SpiderE2E.shown(second).getId());
        final boolean[] asked = new boolean[1];
        boolean ours = SpiderLater.sendNow(0, PEER, req.id, () -> asked[0] = true);
        SpiderRelayCodec.Item item = letter(peer, 20000);
        SpiderE2E.check("later: sent from the server without Telegram", ours && !asked[0] && item != null && second.equals(peer.open(PEER, item).text), ours + " " + asked[0]);
        SpiderE2E.await("later: it is taken out of Telegram's list, which had got it", 40000, () -> last() == 0, () -> log);
        only("later: and it is in the chat once", PEER, second);

        final String third = "Отменить, пока нет номера";
        schedule(PEER, third, at);
        SpiderE2E.await("later: a third one without a number", 12000, () -> waits(1, at, 1) && SpiderE2E.shown(third) != null && last() != 0, SpiderE2ELater::both);
        delete(PEER, SpiderE2E.shown(third).getId());
        SpiderE2E.await("later: taken back, it is on neither side", 40000, () -> waits(0, 0, 0) && last() == 0 && SpiderE2E.shown(third) == null, () -> both() + " " + log);
        SpiderE2E.check("later: and nobody got it", letter(peer, 3000) == null && count(PEER, third) == 0, SpiderE2E.dump(PEER));
        slow = 0;
        SpiderE2E.back();
    }

    /** The change does not reach Telegram: at the time it sends the old text, the server the new one. */
    private static void deafTelegram(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = true;
        final String text = "Старый вариант", changed = "Новый вариант";
        final int at = SpiderE2E.now() + 50;
        schedule(PEER, text, at);
        SpiderE2E.await("later: scheduled", 20000, () -> last() != 0, () -> log);
        final int id = last();
        SpiderE2E.await("later: on the server", 30000, () -> told(at), SpiderE2ELater::both);
        final int v = version();
        openList(PEER);
        deaf = true;
        edit(PEER, text, changed, at);
        SpiderE2E.await("later: the server has the change, Telegram has not", 30000, () -> waits(1, at, v + 1), SpiderE2ELater::both);
        SpiderE2E.back();
        while (SpiderE2E.now() < at) {
            SpiderE2E.sleep(300);
        }
        revoked.clear();
        int old = telegramSends(id);
        SpiderRelayCodec.Item item = letter(peer, 60000);
        SpiderE2E.check("later: the server sends the new text", item != null && changed.equals(peer.open(PEER, item).text), item == null ? "nothing" : peer.open(PEER, item).text);
        SpiderE2E.await("later: Telegram is asked to delete its old copy for everyone", 40000, () -> revoked.contains(old), () -> revoked + " " + old);
        only("later: of the two only the new one is shown", PEER, changed, text);
        deaf = false;
    }

    /** Taken back while Telegram is away; later Telegram sends its copy all the same. */
    private static void cancelWithoutTelegram(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = true;
        final String text = "Передумал без Telegram";
        final int at = SpiderE2E.now() + 45;
        schedule(PEER, text, at);
        SpiderE2E.await("later: scheduled to be taken back", 20000, () -> last() != 0, () -> log);
        final int id = last();
        SpiderE2E.await("later: the server has it as well", 30000, () -> told(at), SpiderE2ELater::both);
        final String wire = at(id).wire;
        openList(PEER);
        SpiderE2E.telegramUp = false;
        delete(PEER, id);
        SpiderE2E.await("later: it has left the server", 30000, () -> waits(0, 0, 0), SpiderE2ELater::both);
        awaitMark("later: the list says that Telegram still has it", text, SpiderStrings.LATER_CANCELLING_TELEGRAM);
        SpiderE2E.shot("82-later-taken-back");
        // There may be notes about the messages before this one.
        SpiderE2E.await("later: the others are told to hide it", 30000, () -> {
            SpiderRelayCodec.Item note = peer.next(PEER, SpiderRelayCodec.TYPE_DELETE);
            return note != null && note.contentRead() && SpiderControl.toHex(note.envelope).contains(SpiderRelayCodec.wireId(wire));
        }, SpiderE2ELater::both);
        SpiderE2E.back();
        while (SpiderE2E.now() < at) {
            SpiderE2E.sleep(300);
        }
        revoked.clear();
        SpiderE2E.telegramUp = true;
        int came = telegramSends(id);
        SpiderE2E.await("later: Telegram's copy is deleted for everyone", 30000, () -> revoked.contains(came), () -> revoked + " " + came);
        SpiderE2E.await("later: and is not in my chat", 20000, () -> count(PEER, text) == 0, () -> SpiderE2E.dump(PEER));
        SpiderE2E.check("later: nothing comes from the mailbox", letter(peer, 5000) == null, null);
    }

    private static void cancelWithoutServer(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = true;
        final String text = "Передумал без сервера";
        final int at = SpiderE2E.now() + 70;
        schedule(PEER, text, at);
        SpiderE2E.await("later: scheduled once more", 20000, () -> last() != 0, () -> log);
        final int id = last();
        SpiderE2E.await("later: the server has this one", 30000, () -> told(at), SpiderE2ELater::both);
        openList(PEER);
        serverFails(12);
        delete(PEER, id);
        awaitMark("later: it is said that it may still go out", text, SpiderStrings.LATER_CANCELLING);
        SpiderE2E.shot("83-later-may-go-out");
        SpiderE2E.await("later: then it leaves the server by itself", 60000, () -> waits(0, 0, 0), SpiderE2ELater::both);
        SpiderE2E.await("later: and Telegram's list, and the one on the screen", 30000, () -> at(id) == null && SpiderE2E.shown(text) == null, () -> log + " " + mark(text));
        SpiderE2E.back();
    }

    private static void movedAndNow(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = true;
        final String text = "Сначала на завтра";
        final int at = SpiderE2E.now() + 86400, sooner = at - 7200;
        schedule(PEER, text, at);
        SpiderE2E.await("later: scheduled for tomorrow", 20000, () -> last() != 0, () -> log);
        final int id = last();
        SpiderE2E.await("later: on the server for tomorrow", 30000, () -> told(at), SpiderE2ELater::both);
        openList(PEER);
        log.clear();
        serverFails(3);
        edit(PEER, text, null, sooner);
        SpiderE2E.sleep(1500);
        SpiderE2E.check("later: Telegram is not asked to move it before the server has answered", log.isEmpty(), log);
        SpiderE2E.await("later: both have the new time", 40000, () -> told(sooner) && at(id).date == sooner, () -> both() + " " + at(id).date + " " + log);
        log.clear();
        final TLRPC.TL_messages_sendScheduledMessages req = new TLRPC.TL_messages_sendScheduledMessages();
        req.peer = MessagesController.getInstance(0).getInputPeer(PEER);
        req.id.add(id);
        final Boolean[] inMailbox = new Boolean[1]; // null: Telegram has not been asked yet
        boolean ours = SpiderLater.sendNow(0, PEER, req.id, () -> new Thread(() -> {
            try {
                inMailbox[0] = waiting().length() == 0;
            } catch (Exception ignore) {
            }
            ConnectionsManager.getInstance(0).sendRequest(req, (response, error) -> {
                if (error == null) {
                    MessagesController.getInstance(0).processUpdates((TLRPC.Updates) response, false);
                }
            });
        }).start());
        SpiderRelayCodec.Item item = letter(peer, 20000);
        for (int i = 0; i < 100 && inMailbox[0] == null; i++) {
            SpiderE2E.sleep(100); // the letter is in the mailbox before this phone hears about it
        }
        SpiderE2E.check("later: «send now» sends it from the server first", ours && Boolean.TRUE.equals(inMailbox[0]) && item != null && text.equals(peer.open(PEER, item).text), ours + " " + inMailbox[0]);
        only("later: sent now, it is in the chat once", PEER, text);
        SpiderE2E.await("later: and nothing is left", 20000, () -> waits(0, 0, 0) && at(id) == null, SpiderE2ELater::both);
        SpiderE2E.back();
    }

    private static SpiderLater.Entry open(long at) {
        for (SpiderLater.Entry e : SpiderLater.snapshot(ME)) {
            if (e.done == 0 && e.at == at) {
                return e;
            }
        }
        return null;
    }

    /** To a later time: a new letter instead of the old one. While Telegram has not answered, its request goes out with the new time. */
    private static void movedLater(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = true;
        final String text = "Сначала пораньше";
        final int at = SpiderE2E.now() + 7200, later = at + 3600;
        schedule(PEER, text, at);
        SpiderE2E.await("later: scheduled to be moved on", 30000, () -> last() != 0 && told(at), SpiderE2ELater::both);
        final int id = last();
        final String own = open(at).own, wire = at(id).wire;
        openList(PEER);
        edit(PEER, text, null, later);
        SpiderE2E.await("later: both have the later time", 40000, () -> told(later) && at(id) != null && at(id).date == later, () -> both() + " " + log);
        SpiderLater.Entry e = open(later);
        SpiderE2E.check("later: it is a new letter, at Telegram too", e != null && !own.equals(e.own) && !wire.equals(at(id).wire), e == null ? null : e.own);
        SpiderE2E.shot("84-later-moved-on");
        delete(PEER, id);
        SpiderE2E.await("later: taken back after that", 30000, () -> waits(0, 0, 0) && at(id) == null, () -> both() + " " + log);

        SpiderE2E.telegramUp = false;
        final String second = "Пока Telegram нет";
        schedule(PEER, second, at);
        SpiderE2E.await("later: only the server has it", 30000, () -> waits(1, at, 1) && SpiderE2E.shown(second) != null, SpiderE2ELater::both);
        SpiderE2E.check("later: Telegram has nothing yet", last() == 0, log);
        boolean[] inCopy = new boolean[1];
        SpiderArchive.forEachRecord(ME, null, r -> {
            Spidergram.Body b = r.isMedia() ? null : Spidergram.Body.unpack(r.body);
            inCopy[0] |= b != null && second.equals(b.text);
        });
        SpiderE2E.check("later: a copy does not have it before its time", !inCopy[0], null);
        SpiderE2E.telegramUp = true;
        log.clear();
        edit(PEER, second, null, later);
        SpiderE2E.await("later: Telegram gets it with the time that holds now", 40000, () -> last() != 0 && at(last()).date == later && told(later), () -> both() + " " + log);
        int scheduled = 0;
        for (String s : log) {
            scheduled += s.startsWith("schedule") ? 1 : 0;
        }
        SpiderE2E.check("later: once", scheduled == 1, log);
        delete(PEER, last());
        SpiderE2E.await("later: and this one is taken back", 30000, () -> waits(0, 0, 0) && last() == 0, () -> both() + " " + log);
        SpiderE2E.back();
    }

    /** Telegram is away when it is sent at once: its copy leaves the list as soon as it is back. */
    private static void nowWithoutTelegram(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = true;
        final String text = "Сейчас, хотя Telegram нет";
        final int at = SpiderE2E.now() + 1800;
        schedule(PEER, text, at);
        SpiderE2E.await("later: scheduled to be sent without Telegram", 30000, () -> told(at) && last() != 0, SpiderE2ELater::both);
        final int id = last();
        openList(PEER);
        SpiderE2E.telegramUp = false;
        ArrayList<Integer> ids = new ArrayList<>(Collections.singletonList(id));
        boolean ours = SpiderLater.sendNow(0, PEER, ids, () -> { });
        SpiderRelayCodec.Item item = letter(peer, 20000);
        SpiderE2E.check("later: the server sends it at once", ours && item != null && text.equals(peer.open(PEER, item).text), both());
        SpiderE2E.telegramUp = true;
        SpiderE2E.await("later: Telegram does not keep it until its old time", 60000, () -> at(id) == null, () -> both() + " " + log);
        only("later: sent without Telegram, it is in the chat once", PEER, text);
        SpiderE2E.back();
    }

    /** In another app, which knows nothing about our server. */
    private static void deletedElsewhere(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = true;
        final String text = "Удалю в другом приложении";
        final int at = SpiderE2E.now() + 3600, before = last();
        schedule(PEER, text, at);
        SpiderE2E.await("later: scheduled for another app", 20000, () -> last() > before, () -> log);
        final int id = last();
        SpiderE2E.await("later: on the server too", 30000, () -> told(at), SpiderE2ELater::both);
        // The number that Telegram gave it is told once more, as it may be right after it has been sent.
        TL_update.TL_updateMessageID again = new TL_update.TL_updateMessageID();
        again.id = id;
        again.random_id = at(id).randomId;
        TLRPC.TL_updates u = new TLRPC.TL_updates();
        u.date = SpiderE2E.now();
        u.updates.add(again);
        Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(0).processUpdates(u, false));
        SpiderE2E.sleep(13000);
        SpiderE2E.check("later: a number told twice is not taken for a deletion", told(at) && at(id) != null, both());
        synchronized (kept) {
            kept.remove(id);
        }
        TL_update.TL_updateDeleteScheduledMessages d = new TL_update.TL_updateDeleteScheduledMessages();
        d.peer = peer(PEER);
        d.messages.add(id);
        ArrayList<TLRPC.Update> list = new ArrayList<>();
        list.add(d);
        SpiderRelay.apply(0, list);
        SpiderE2E.await("later: deleted in another app, it leaves the server", 40000, () -> waits(0, 0, 0), SpiderE2ELater::both);
    }

    private static SpiderExtras after(byte[] own, String... before) {
        SpiderExtras x = new SpiderExtras();
        x.later = new SpiderExtras.Later();
        x.later.own = own;
        Collections.addAll(x.later.before, before);
        return x;
    }

    /** Two versions by the other person, in every order and by both ways. */
    private static void received(SpiderE2E.Peer peer) throws Exception {
        SpiderE2E.telegramUp = false;
        byte type = SpiderRelayCodec.TYPE_MESSAGE;
        for (int way = 0; way < 4; way++) {
            byte[] own = SpiderCrypto.randomBytes(32);
            String was = "Было " + way, is = "Стало " + way;
            String a = peer.seal(PEER, was, null, after(own)), b = peer.seal(PEER, is, null, after(own, SpiderRelayCodec.wireId(a)));
            List<Runnable> steps = new ArrayList<>();
            Runnable oldByMail = () -> mail(peer, a, 1), newByMail = () -> mail(peer, b, 1);
            int number = 991_000 + way * 10;
            Runnable oldByTelegram = () -> arrives(PEER, PEER, number, a), newByTelegram = () -> arrives(PEER, PEER, number + 1, b);
            steps.add(way == 0 ? oldByMail : way == 1 ? newByMail : way == 2 ? oldByTelegram : newByMail);
            steps.add(way == 0 ? newByMail : way == 1 ? oldByTelegram : way == 2 ? newByMail : oldByMail);
            if (way == 1) {
                steps.add(newByTelegram);
            }
            for (Runnable r : steps) {
                r.run();
                SpiderRelay.onPush();
                SpiderE2E.sleep(3000);
            }
            only("later: of two versions the newest is shown, order " + way, PEER, is, was);
        }
        // The same for somebody whose Telegram works; a push says that there is mail.
        SpiderE2E.telegramUp = true;
        String was = "Было при Telegram", is = "Стало при Telegram";
        byte[] own = SpiderCrypto.randomBytes(32);
        String a = peer.seal(PEER, was, null, after(own)), b = peer.seal(PEER, is, null, after(own, SpiderRelayCodec.wireId(a)));
        arrives(PEER, PEER, 991_080, a);
        SpiderE2E.await("later: with Telegram the old one is there first", 10000, () -> count(PEER, was) == 1, () -> SpiderE2E.dump(PEER));
        mail(peer, b, 1);
        SpiderRelay.onPush();
        only("later: with Telegram the newest takes its place", PEER, is, was);
        SpiderE2E.telegramUp = false;
        // Nobody can hide what somebody else has written.
        final String mine = "Моё нельзя спрятать";
        reached.add(PEER);
        SpiderE2E.telegramUp = true;
        SpiderE2E.ui(() -> SendMessagesHelper.getInstance(0).sendMessage(SendMessagesHelper.SendMessageParams.of(mine, PEER)));
        SpiderRelayCodec.Item item = letter(peer, 30000);
        SpiderE2E.sleep(2000);
        SpiderE2E.telegramUp = false;
        reached.remove(PEER);
        SpiderE2E.check("later: a message of mine is out", item != null, null);
        String mineWire = SpiderCodec.wrapBytes(item.envelope), id = SpiderRelayCodec.wireId(mineWire);
        SpiderE2E.check("later: a message of mine is in the chat before that", count(PEER, mine) == 1, SpiderE2E.dump(PEER));
        mail(peer, peer.seal(PEER, "Будто бы вместо него", null, after(SpiderCrypto.randomBytes(32), id)), 1);
        peer.post(PEER, SpiderRelayCodec.TYPE_DELETE, SpiderRelayCodec.FLAG_RELAY_ONLY | SpiderRelayCodec.FLAG_CONTENT, null, SpiderRelay.fromHex(id));
        SpiderRelay.onPush();
        SpiderE2E.await("later: the other message is here", 30000, () -> count(PEER, "Будто бы вместо него") == 1, () -> SpiderE2E.dump(PEER));
        only("later: a message cannot replace or hide one of another person", PEER, mine);
        // Taken back before Telegram brings it.
        String gone = peer.seal(PEER, "Отозвано до срока", null, after(SpiderCrypto.randomBytes(32)));
        peer.post(PEER, type == 0 ? type : SpiderRelayCodec.TYPE_DELETE, SpiderRelayCodec.FLAG_RELAY_ONLY | SpiderRelayCodec.FLAG_CONTENT, null, SpiderRelay.fromHex(SpiderRelayCodec.wireId(gone)));
        SpiderRelay.onPush();
        SpiderE2E.sleep(4000);
        arrives(PEER, PEER, 991_090, gone);
        SpiderE2E.sleep(4000);
        SpiderE2E.await("later: what its author took back is not shown when Telegram brings it", 15000, () -> count(PEER, "Отозвано до срока") == 0, () -> SpiderE2E.dump(PEER));
    }

    private static void mail(SpiderE2E.Peer peer, String wire, int flags) {
        try {
            peer.post(PEER, SpiderRelayCodec.TYPE_MESSAGE, flags, null, SpiderCodec.unwrapBytes(wire));
        } catch (Exception e) {
            SpiderE2E.check("the letter is in the mailbox", false, e);
        }
    }

    /** SpiderE2EV2: a chat with changing keys; "rotate" makes a new one. */
    static void inNewEpoch(long dialogId, Runnable rotate) throws Exception {
        SpiderE2E.telegramUp = true;
        final String text = "Переживёт смену ключа";
        final int at = SpiderE2E.now() + 95; // in its last minute nothing is sealed again
        schedule(dialogId, text, at);
        SpiderE2E.await("later: scheduled in a chat with epochs", 20000, () -> last() != 0, () -> log);
        final int id = last();
        SpiderE2E.await("later: the server has it", 30000, () -> told(at), SpiderE2ELater::both);
        final String first = at(id).wire;
        final int v = version();
        rotate.run();
        SpiderE2E.await("later: with a new key it is sealed again on both sides", 60000, () -> !first.equals(at(id).wire) && waits(1, at, v + 1), () -> both() + " " + log);
        final String second = at(id).wire;
        while (SpiderE2E.now() < at) {
            SpiderE2E.sleep(300);
        }
        telegramSends(id);
        only("later: after the new key one message", dialogId, text);
        arrives(dialogId, ME, ++sentNumbers, first);
        SpiderE2E.sleep(3500);
        only("later: the copy with the old key is hidden", dialogId, text);
        SpiderE2E.check("later: they are two ciphertexts", !SpiderRelayCodec.wireId(first).equals(SpiderRelayCodec.wireId(second)), null);
        SpiderE2E.await("later: the server has sent it", 30000, () -> waits(0, 0, 0), SpiderE2ELater::both);
    }

    // ---- beside the app for Windows (src/spidergram/runtime/cross.test.ts there) ---------------------------------

    private static final ExecutorService letters = Executors.newSingleThreadExecutor();
    private static volatile boolean pumping;
    private static int asked;

    private static JSONArray values(String name, int after) throws Exception {
        return SpiderE2E.http(new JSONObject().put("op", "test_from").put("name", name).put("after", after)).getJSONArray("values");
    }

    private static void put(String name, Object value) throws Exception {
        SpiderE2E.http(new JSONObject().put("op", "test_add").put("name", name).put("value", value));
    }

    /** Telegram brings it to the app for Windows, everything in its order. */
    private static void toComputer(String wire) {
        letters.execute(() -> {
            try {
                put("telegram " + PC, new JSONObject().put("from", String.valueOf(ME)).put("text", wire));
            } catch (Exception e) {
                SpiderE2E.check("cross: Telegram brings a message there", false, e);
            }
        });
    }

    /** What it sends through Telegram comes here. */
    private static void pump() {
        int taken = 0;
        while (pumping) {
            try {
                JSONArray news = SpiderE2E.telegramUp ? values("telegram " + ME, taken) : new JSONArray();
                for (int i = 0; i < news.length(); i++) {
                    taken++;
                    final String text = news.getJSONObject(i).getString("text"), file = news.getJSONObject(i).optString("file");
                    if (!file.isEmpty()) {
                        SpiderE2E.log("  Telegram brings a letter with a file, " + file.length());
                    }
                    SpiderE2E.ui(() -> { // one thing after another
                        if (file.isEmpty()) {
                            arrives(PC, PC, nextNumber(), text);
                        } else {
                            SpiderRelay.apply(0, new ArrayList<>(Collections.singletonList(news(PC,
                                    SpiderE2E.withFile(PC, PC, nextNumber(), text, android.util.Base64.decode(file, android.util.Base64.NO_WRAP))))));
                        }
                    });
                }
            } catch (Exception e) {
                SpiderE2E.log("  what Telegram has cannot be read: " + e);
            }
            SpiderE2E.sleep(500);
        }
    }

    private static int nextNumber() {
        synchronized (kept) {
            return ++sentNumbers;
        }
    }

    /** The app for Windows does this. */
    private static Object pc(String what, Object... more) throws Exception {
        JSONObject o = new JSONObject().put("what", what);
        for (int i = 0; i < more.length; i += 2) {
            o.put((String) more[i], more[i + 1]);
        }
        int n = ++asked;
        put("pc shall do", o);
        for (long end = System.currentTimeMillis() + 60_000; System.currentTimeMillis() < end; SpiderE2E.sleep(300)) {
            JSONArray a = values("pc has done", n);
            if (a.length() > 0) {
                String error = a.getJSONObject(0).optString("error");
                if (!error.isEmpty()) {
                    SpiderE2E.check("cross: the app for Windows can do this: " + what, false, error);
                }
                return a.getJSONObject(0).opt("value");
            }
        }
        throw new IllegalStateException("the app for Windows does not answer: " + what);
    }

    private static JSONObject look() throws Exception {
        return (JSONObject) pc("look");
    }

    private static int shows(String text) throws Exception {
        JSONArray a = look().getJSONArray("texts");
        int n = 0;
        for (int i = 0; i < a.length(); i++) {
            n += text.equals(a.optString(i)) ? 1 : 0;
        }
        return n;
    }

    private static void meet(long uid, String name) throws Exception {
        TLRPC.TL_messages_dialogs pack = new TLRPC.TL_messages_dialogs();
        TLRPC.TL_user user = SpiderE2E.user(uid, name, "", "user_" + uid);
        int date = SpiderE2E.now() - 3600, id = nextNumber();
        pack.users.add(user);
        TLRPC.TL_dialog d = new TLRPC.TL_dialog();
        d.id = uid;
        d.peer = peer(uid);
        d.top_message = id;
        d.read_inbox_max_id = id;
        d.read_outbox_max_id = id;
        d.notify_settings = new TLRPC.TL_peerNotifySettings();
        d.last_message_date = date;
        pack.dialogs.add(d);
        pack.messages.add(SpiderE2E.message(uid, uid, id, "Привет", date));
        MessagesStorage.getInstance(0).putUsersAndChats(pack.users, pack.chats, true, true);
        SpiderE2E.ui(() -> {
            MessagesController.getInstance(0).putUsers(pack.users, false);
            MessagesController.getInstance(0).dialogs_dict.put(uid, d);
        });
        MessagesStorage.getInstance(0).putDialogs(pack, 0);
        SpiderE2E.sleep(1500);
    }

    private static void withComputer() throws Exception {
        SpiderE2E.log("== beside the app for Windows");
        SpiderE2E.await("cross: the app for Windows is there", 60000, () -> values("pc has done", 0).length() > 0, null);
        if (values("pc has done", 0).length() == 0) {
            return;
        }
        SpiderV2Manager.setTestFreshServerTime(true);
        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        SpiderE2E.telegramUp = true;
        meet(PC, "Компьютер");
        reached.add(PC);
        pumping = true;
        new Thread(SpiderE2ELater::pump).start();
        try {
            SpiderE2E.ui(() -> SpiderAuto.enable(0, PC));
            pc("open", "me", String.valueOf(PC), "other", String.valueOf(ME));
            final long[] tried = {System.currentTimeMillis()};
            SpiderE2E.await("cross: both have a key of the chat", 120000, () -> {
                for (SpiderAuto.Device d : SpiderAuto.needsDecision(0, PC)) {
                    SpiderE2E.ui(() -> SpiderAuto.approve(0, PC, d.key));
                }
                boolean here = SpiderV2Manager.hasSendableV2Epoch(ME, PC), there = look().getBoolean("hasKey");
                if (System.currentTimeMillis() - tried[0] > 15_000) {
                    tried[0] = System.currentTimeMillis();
                    if (!there) {
                        pc("key");
                    } else if (!here) {
                        SpiderV2Manager.rotateEpoch(0, ME, PC, true, null);
                    }
                }
                return here && there;
            }, () -> "v2 " + SpiderV2Manager.isV2Chat(ME, PC) + " key " + SpiderV2Manager.hasSendableV2Epoch(ME, PC) + " there " + look() + " here " + SpiderE2E.dump(PC));
            fromPhone();
            fromComputer();
            both(true);
            SpiderE2E.crossStickers(PC, SpiderE2ELater::pc, () -> {
                disconnect();
                pc("online", "isOnline", false);
            });
        } finally {
            pc("close");
            pumping = false;
        }
    }

    private static void both(boolean isOnline) throws Exception {
        SpiderE2E.telegramUp = isOnline;
        pc("online", "isOnline", isOnline);
    }

    private static void fromPhone() throws Exception {
        both(false);
        final String away = "С телефона, Telegram нет";
        int at = SpiderE2E.now() + 30;
        schedule(PC, away, at);
        final int first = at;
        SpiderE2E.await("cross: the server has it from the phone", 30000, () -> waits(1, first, 1), SpiderE2ELater::both);
        SpiderE2E.await("cross: from the phone at its time without Telegram", 120000, () -> shows(away) == 1, () -> look() + " " + both());

        both(true);
        final String was = "С телефона, было", is = "С телефона, стало";
        final int before = last(), due = SpiderE2E.now() + 40;
        schedule(PC, was, due);
        SpiderE2E.await("cross: from the phone both ways", 40000, () -> last() > before && waits(1, due, 1) && look().getBoolean("hasKey"), SpiderE2ELater::both);
        final int id = last(), v = version();
        final String old = at(id).wire;
        openList(PC);
        SpiderE2E.telegramUp = false;
        edit(PC, was, is, due);
        SpiderE2E.await("cross: changed on the phone without Telegram", 30000, () -> waits(1, due, v + 1), SpiderE2ELater::both);
        SpiderE2E.back();
        SpiderE2E.await("cross: the new text of the phone comes", 120000, () -> shows(is) == 1, () -> look() + " " + both());
        telegramSends(id);
        SpiderE2E.telegramUp = true;
        toComputer(old);
        SpiderE2E.sleep(6000);
        SpiderE2E.check("cross: the old text of the phone is not shown there", shows(is) == 1 && shows(was) == 0, look());

        final String no = "С телефона, отменено";
        final int last = last(), end = SpiderE2E.now() + 60;
        schedule(PC, no, end);
        SpiderE2E.await("cross: one more from the phone", 40000, () -> last() > last && waits(1, end, 1), SpiderE2ELater::both);
        final int gone = last();
        final String wire = at(gone).wire;
        openList(PC);
        SpiderE2E.telegramUp = false;
        delete(PC, gone);
        SpiderE2E.await("cross: taken back on the phone without Telegram", 30000, () -> waits(0, 0, 0), SpiderE2ELater::both);
        SpiderE2E.back();
        SpiderE2E.sleep(4000);
        telegramSends(gone);
        SpiderE2E.telegramUp = true;
        toComputer(wire);
        SpiderE2E.sleep(6000);
        SpiderE2E.check("cross: what the phone took back is not shown there", shows(no) == 0, look());
    }

    private static boolean came(String text) {
        SpiderRelay.onPush();
        return count(PC, text) == 1;
    }

    private static void fromComputer() throws Exception {
        both(false);
        final String away = "С компьютера, Telegram нет";
        pc("schedule", "text", away, "at", SpiderE2E.now() + 30);
        SpiderE2E.await("cross: the server has it from the computer", 30000, () -> waiting().length() == 1, SpiderE2ELater::both);
        SpiderE2E.await("cross: from the computer at its time without Telegram", 120000, () -> came(away), () -> SpiderE2E.dump(PC));

        both(true);
        final String was = "С компьютера, было", is = "С компьютера, стало";
        pc("schedule", "text", was, "at", SpiderE2E.now() + 40);
        SpiderE2E.await("cross: from the computer both ways", 40000, () -> waiting().length() == 1 && look().getInt("inTelegram") == 1, () -> look() + " " + waiting());
        final int v = version();
        pc("online", "isOnline", false);
        pc("edit", "text", is);
        SpiderE2E.await("cross: changed on the computer without Telegram", 30000, () -> version() > v, () -> look() + " " + waiting());
        SpiderE2E.await("cross: the new text of the computer comes", 120000, () -> came(is), () -> SpiderE2E.dump(PC));
        pc("telegram sends");
        SpiderE2E.sleep(5000);
        only("cross: the old text of the computer is not shown here", PC, is, was);

        pc("online", "isOnline", true);
        final String no = "С компьютера, отменено";
        pc("schedule", "text", no, "at", SpiderE2E.now() + 60);
        SpiderE2E.await("cross: one more from the computer", 40000, () -> waiting().length() == 1 && look().getInt("inTelegram") == 1, () -> look() + " " + waiting());
        pc("online", "isOnline", false);
        pc("cancel");
        SpiderE2E.await("cross: taken back on the computer without Telegram", 30000, () -> waits(0, 0, 0), () -> look() + " " + waiting());
        SpiderE2E.sleep(5000);
        SpiderRelay.onPush(); // another chat may be open: without a push the mailbox of this one is read only now and then
        SpiderE2E.sleep(4000);
        pc("telegram sends");
        SpiderE2E.sleep(8000);
        SpiderE2E.check("cross: what the computer took back is not shown here", count(PC, no) == 0, SpiderE2E.dump(PC));
    }

    // ---- killed in the middle ---------------------------------------------------------------------------------

    /** The stages before this one may have left the app connected. */
    private static void disconnect() {
        SpiderE2E.connected = false;
        org.telegram.tgnet.ConnectionsManager.onConnectionStateChanged(org.telegram.tgnet.ConnectionsManager.ConnectionStateWaitingForNetwork, 0);
        SpiderE2E.telegramUp = false;
        SpiderE2E.await("later: the app sees that Telegram is out of reach", 10000, () -> SpiderRelay.telegramDown(0), null);
    }

    static void beforeKill(SpiderE2E.Peer peer) throws Exception {
        active = true;
        disconnect();
        peer.skip(PEER);
        final int at = SpiderE2E.now() + 80;
        schedule(PEER, "Переживёт: сервер его принял", at);
        SpiderE2E.await("later: one is on the server before the end", 30000, () -> waits(1, at, 1), SpiderE2ELater::both);
        schedule(PEER, "Переживёт: отменено", at + 1);
        SpiderE2E.await("later: and another", 30000, () -> waits(2, at + 1, 1), SpiderE2ELater::both);
        openList(PEER);
        serverFails(15);
        delete(PEER, SpiderE2E.shown("Переживёт: отменено").getId());
        schedule(PEER, "Переживёт: ещё не на сервере", at + 2);
        SpiderE2E.sleep(1500);
        SpiderE2E.prefs().edit().putInt("later_at", at).commit();
    }

    /** Whoever asks for the messages of an account that is gone gets none, and its archive is not made anew. */
    static void afterLogout() {
        java.io.File f = SpiderArchive.dbFile(ME);
        boolean before = f.exists();
        SpiderLater.onNewKey(ME, PEER);
        int n = SpiderLater.snapshot(ME).size() + SpiderLater.waitingWires(ME).size();
        SpiderArchive.removeLater(ME, "00");
        boolean put = SpiderArchive.putLater(ME, "00", new byte[1]);
        SpiderE2E.sleep(1000);
        SpiderE2E.check("later: after a logout there is nothing, and nothing is made anew", n == 0 && !put && (before || !f.exists()), n + " " + put + " " + before + " " + f.exists());
    }

    static void afterKill() throws Exception {
        SpiderE2E.Peer peer = new SpiderE2E.Peer(PEER);
        final int at = SpiderE2E.prefs().getInt("later_at", 0);
        SpiderE2E.await("later: after a kill it goes on: one is put, one is taken back", 60000, () -> {
            JSONArray a = waiting();
            return a.length() == 2 && a.getJSONObject(0).getLong("at") == at && a.getJSONObject(1).getLong("at") == at + 2;
        }, SpiderE2ELater::both);
        SpiderE2E.await("later: both are in the chat", 200000, () -> count(PEER, "Переживёт: сервер его принял") == 1 && count(PEER, "Переживёт: ещё не на сервере") == 1, () -> SpiderE2E.dump(PEER));
        SpiderE2E.sleep(4000);
        SpiderE2E.check("later: the one that was taken back is not", count(PEER, "Переживёт: отменено") == 0, SpiderE2E.dump(PEER));
        ArrayList<String> got = new ArrayList<>();
        for (SpiderRelayCodec.Item i = letter(peer, 5000); i != null; i = letter(peer, 3000)) {
            String text = null;
            try {
                text = peer.open(PEER, i).text;
            } catch (Exception ignore) {
            }
            if (text != null && text.startsWith("Переживёт")) {
                got.add(text);
            }
        }
        SpiderE2E.check("later: the other phone gets each of them once", got.size() == 2 && got.contains("Переживёт: сервер его принял") && got.contains("Переживёт: ещё не на сервере"), got);
    }
}
