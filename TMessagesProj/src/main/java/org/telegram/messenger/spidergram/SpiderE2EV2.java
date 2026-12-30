/*
 * Spidergram: end-to-end tests for Release B (v2 protocol wiring, storage, UI, upgrade, benchmark).
 * Test branch only (spider-e2e).
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Base64;

import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_ephemeral;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Release B (Part 2) on-device verification suite executed inside Android emulator (spider-e2e).
 */
final class SpiderE2EV2 {

    /** How the made-up members take a packet: as in a private chat with a person they know. */
    private static final SpiderV2Engine.ControlContext ANYBODY = new SpiderV2Engine.ControlContext(true, 0L, 0L, null);

    /** The announcement comes from Telegram, which names the person who has sent it. */
    private static SpiderV2Engine.ControlResult hear(SpiderV2Engine who, long chat, String wire) {
        SpiderV2Codec.AnnounceV2 a = SpiderV2Codec.parseAnnounceV2(wire);
        return who.onAnnounceV2(chat, wire, new SpiderV2Engine.ControlContext(true, 0L, a == null ? 0L : a.userId, null));
    }


    private static final long GROUP_V2_ID = 1999000110L;
    private static final long GROUP_V2 = -GROUP_V2_ID;
    private static final long GROUP_OFFLINE_ID = 1999000111L;
    private static final long GROUP_OFFLINE = -GROUP_OFFLINE_ID;
    private static final long GROUP_UPGRADE_ID = 1999000112L;
    private static final long GROUP_UPGRADE = -GROUP_UPGRADE_ID;
    private static final long GROUP_KILL_ID = 1999000113L;
    private static final long GROUP_KILL = -GROUP_KILL_ID;
    private static final long GROUP_BENCH_ID = 1999000114L;
    private static final long GROUP_BENCH = -GROUP_BENCH_ID;
    private static final long GROUP_GUARD_ID = 1999000115L;
    private static final long GROUP_GUARD = -GROUP_GUARD_ID;
    private static final long GROUP_CATCHUP_ID = 1999000116L;
    private static final long GROUP_CATCHUP = -GROUP_CATCHUP_ID;
    private static final long GROUP_ERR_PERM_ID = 1999000117L;
    private static final long GROUP_ERR_PERM = -GROUP_ERR_PERM_ID;
    private static final long GROUP_ERR_GOOD_ID = 1999000118L;
    private static final long GROUP_ERR_GOOD = -GROUP_ERR_GOOD_ID;
    private static final long GROUP_ERR_TEMP_ID = 1999000119L;
    private static final long GROUP_ERR_TEMP = -GROUP_ERR_TEMP_ID;
    private static final long GROUP_ERR_NOPEER_ID = 1999000120L;
    private static final long GROUP_ERR_NOPEER = -GROUP_ERR_NOPEER_ID;
    private static final long GROUP_BIG_ID = 1999000121L;
    private static final long GROUP_BIG = -GROUP_BIG_ID;
    private static final long GROUP_SILENT_OPEN_ID = 1999000122L;
    private static final long GROUP_SILENT_OPEN = -GROUP_SILENT_OPEN_ID;
    private static final long GROUP_SILENT_SEND_ID = 1999000123L;
    private static final long GROUP_SILENT_SEND = -GROUP_SILENT_SEND_ID;
    private static final long GROUP_CRASH_REJ_ID = 1999000124L;
    private static final long GROUP_CRASH_REJ = -GROUP_CRASH_REJ_ID;
    private static final long GROUP_PLAIN_PEER_ID = 1999000125L;
    private static final long GROUP_PLAIN_PEER = -GROUP_PLAIN_PEER_ID;
    private static final long GROUP_PLAIN_OWN_ID = 1999000126L;
    private static final long GROUP_PLAIN_OWN = -GROUP_PLAIN_OWN_ID;
    private static final long GROUP_PLAIN_LEGACY_ID = 1999000127L;
    private static final long GROUP_PLAIN_LEGACY = -GROUP_PLAIN_LEGACY_ID;
    private static final long GROUP_DEEP_105_ID = 1999000128L;
    private static final long GROUP_DEEP_105 = -GROUP_DEEP_105_ID;
    private static final long GROUP_HUGE_DEADLINE_ID = 1999000129L;
    private static final long GROUP_HUGE_DEADLINE = -GROUP_HUGE_DEADLINE_ID;
    private static final long GROUP_CATCHUP_2D_ID = 1999000130L;
    private static final long GROUP_CATCHUP_2D = -GROUP_CATCHUP_2D_ID;
    private static final long GROUP_CATCHUP_8D_ID = 1999000131L;
    private static final long GROUP_CATCHUP_8D = -GROUP_CATCHUP_8D_ID;

    private static final long PEER_BOB = 777055L;
    private static final long PEER_CAROL = 777056L;
    private static final long PEER_OLD = 777057L;
    private static final long PEER_DAVE = 777058L;
    private static final long PEER_ERIN = 777069L;

    // ---- Mock Telegram server hooks (for real catchup, error handling & packet-confirm tests) ---
    private static volatile boolean mockHistoryActive;
    /** So many requests get no answer at all: for the history of {@link #GROUP_SILENT}, for a person nobody knows. */
    private static final AtomicInteger mockSilent = new AtomicInteger(), mockSilentUsers = new AtomicInteger(), mockUnanswered = new AtomicInteger();
    private static final long GROUP_SILENT_ID = 1999000143L;
    private static final long GROUP_SILENT = -GROUP_SILENT_ID;
    private static final Map<Long, List<TLRPC.Message>> mockHistoryByDialog = Collections.synchronizedMap(new HashMap<>());
    private static final Map<Long, AtomicInteger> mockHistoryCallsByDialog = Collections.synchronizedMap(new HashMap<>());
    private static final Map<Long, List<Integer>> mockHistoryOffsetDatesByDialog = Collections.synchronizedMap(new HashMap<>());
    private static final Map<Long, TLRPC.TL_error> mockPermanentErrByDialog = Collections.synchronizedMap(new HashMap<>());
    private static final Map<Long, AtomicInteger> mockTransientRemainingByDialog = Collections.synchronizedMap(new HashMap<>());
    private static final Map<Long, String> mockTransientTextByDialog = Collections.synchronizedMap(new HashMap<>());

    private static volatile boolean mockSendActive;
    private static volatile long mockSendTargetDialog;
    private static final Set<Long> mockSendTargetDialogs = Collections.synchronizedSet(new HashSet<>());
    private static volatile int mockSendFailOnIndex = -1;
    private static volatile boolean mockSendFailAllControls;
    private static final AtomicInteger mockSendControlSeq = new AtomicInteger(0);
    private static final AtomicInteger mockSendMsgIdGen = new AtomicInteger(700000);
    private static final List<String> mockSendOrderLog = Collections.synchronizedList(new ArrayList<>());
    private static final Map<Long, List<String>> mockSentKeyPacketsByDialog = Collections.synchronizedMap(new HashMap<>());
    private static final Map<Long, List<String>> mockSentDataWiresByDialog = Collections.synchronizedMap(new HashMap<>());
    private static volatile long mockHugeVirtualDialog;
    private static volatile int mockHugeVirtualDate;

    /** "dialog:user" -> present, absent or hidden; no entry = no answer. */
    static final Map<String, String> whoIsHere = Collections.synchronizedMap(new HashMap<>());

    static TLObject membersAnswer(TLObject request) {
        if (request instanceof TLRPC.TL_channels_getParticipant) {
            TLRPC.TL_channels_getParticipant r = (TLRPC.TL_channels_getParticipant) request;
            String what = whoIsHere.get(-r.channel.channel_id + ":" + (r.participant == null ? 0L : r.participant.user_id));
            if ("present".equals(what)) {
                TLRPC.TL_channels_channelParticipant is = new TLRPC.TL_channels_channelParticipant();
                is.participant = new TLRPC.TL_channelParticipant();
                is.participant.user_id = r.participant.user_id;
                return is;
            } else if (what != null) {
                TLRPC.TL_error no = new TLRPC.TL_error();
                no.code = 400;
                no.text = "absent".equals(what) ? "USER_NOT_PARTICIPANT" : "CHAT_ADMIN_REQUIRED";
                return no;
            }
        } else if (request instanceof TLRPC.TL_channels_getParticipants && ((TLRPC.TL_channels_getParticipants) request).filter instanceof TLRPC.TL_channelParticipantsAdmins
                && whoIsHere.containsValue("hidden")) {
            return new TLRPC.TL_channels_channelParticipants();
        } else if (request instanceof TLRPC.TL_messages_getFullChat) {
            String group = -((TLRPC.TL_messages_getFullChat) request).chat_id + ":";
            boolean known = false;
            TLRPC.TL_messages_chatFull is = new TLRPC.TL_messages_chatFull();
            is.full_chat = new TLRPC.TL_chatFull();
            is.full_chat.participants = new TLRPC.TL_chatParticipants();
            TLRPC.TL_chatParticipant me = new TLRPC.TL_chatParticipant();
            me.user_id = SpiderE2E.ME;
            is.full_chat.participants.participants.add(me);
            synchronized (whoIsHere) {
                for (Map.Entry<String, String> e : whoIsHere.entrySet()) {
                    if (e.getKey().startsWith(group)) {
                        known = true;
                        if ("present".equals(e.getValue())) {
                            TLRPC.TL_chatParticipant p = new TLRPC.TL_chatParticipant();
                            p.user_id = Long.parseLong(e.getKey().substring(group.length()));
                            is.full_chat.participants.participants.add(p);
                        }
                    }
                }
            }
            return known ? is : null;
        }
        return null;
    }

    private static void leaves(long dialogId, long userId, long at) {
        TLRPC.TL_messageService m = new TLRPC.TL_messageService();
        m.id = 77_000 + (int) (at % 1000);
        m.peer_id = new TLRPC.TL_peerChannel();
        m.peer_id.channel_id = -dialogId;
        m.date = (int) at;
        TLRPC.TL_messageActionChatDeleteUser del = new TLRPC.TL_messageActionChatDeleteUser();
        del.user_id = userId;
        m.action = del;
        SpiderAuto.onService(SpiderE2E.ME, m);
    }

    private static volatile String lastRead;
    private static final Set<String> inBoxes = Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    private static boolean reads(FictionalV2Peer who, long chat, long dialogId, String text) {
        List<String> keys = mockSentKeyPacketsByDialog.get(dialogId), wires = new ArrayList<>();
        if (keys == null) return false;
        if (mockSentDataWiresByDialog.get(dialogId) != null) wires.addAll(mockSentDataWiresByDialog.get(dialogId));
        StringBuilder how = new StringBuilder();
        for (String k : new ArrayList<>(keys)) how.append(" key:").append(who.engine.onKeysV2(chat, k, ANYBODY).reason);
        // While Telegram is out of reach it goes through the mailbox: whoever has the keys looks there, the others are given what was found.
        for (SpiderV2Engine.EpochState e : new ArrayList<>(who.engine.chat(chat).epochs.values())) {
            if (e.creatorUserId != SpiderE2E.ME) continue;
            try {
                JSONObject box = new JSONObject().put("k", Base64.encodeToString(e.relayKey, Base64.NO_WRAP)).put("after", 0);
                org.json.JSONArray items = SpiderE2E.http(new JSONObject().put("op", "poll").put("boxes", new org.json.JSONArray().put(box))).getJSONArray("boxes").getJSONObject(0).optJSONArray("items");
                for (int n = 0; items != null && n < items.length(); n++) {
                    byte[] raw = Base64.decode(items.getJSONObject(n).getString("d"), Base64.NO_WRAP);
                    if (SpiderRelayCodec.isHidden(raw)) raw = SpiderRelayCodec.unhide(raw, e.relayKey, e.relayItemKey);
                    SpiderRelayCodec.Item item = raw == null ? null : SpiderRelayCodec.parse(raw);
                    if (item != null && item.type == SpiderRelayCodec.TYPE_MESSAGE) inBoxes.add(SpiderCodec.wrapBytes(item.envelope));
                }
            } catch (Exception x) {
                how.append(' ').append(x);
            }
        }
        wires.addAll(inBoxes);
        for (String w : new ArrayList<>(wires)) {
            SpiderV2Engine.RecvResult r = who.engine.receiveMessage(chat, SpiderCodec.CONTEXT_MESSAGE, w, SpiderE2E.ME, false);
            how.append(" letter:").append(r.status);
            if ((r.status == SpiderV2Engine.RecvStatus.OK || r.status == SpiderV2Engine.RecvStatus.FROM_ARCHIVE) && r.body != null && text.equals(Spidergram.Body.unpack(r.body).text)) return true;
        }
        lastRead = how.toString();
        return false;
    }

    /** The device has its mark of trust, whether or not something about its owner is being asked now. */
    private static boolean marked(long dialogId, FictionalV2Peer who) {
        SpiderV2Manager.AccountRuntime rt = SpiderV2Manager.runtime(SpiderE2E.ME);
        SpiderV2Engine.PeerDevice d = rt == null ? null : rt.engine.chat(Spidergram.wireChatId(SpiderE2E.ME, dialogId)).knownDevices.get(who.key());
        return d != null && d.trusted;
    }

    private static String presence(long dialogId) {
        SpiderV2Manager.AccountRuntime rt = SpiderV2Manager.runtime(SpiderE2E.ME);
        if (rt == null) return "no runtime";
        SpiderV2Engine.ChatState st = rt.engine.chat(Spidergram.wireChatId(SpiderE2E.ME, dialogId));
        StringBuilder b = new StringBuilder("v" + st.protocolVersion + " now " + SpiderV2Manager.serverNowSeconds(0) + " log " + mockSendOrderLog + " waits " + rt.pendingSendRetries.keySet());
        for (Map.Entry<Long, SpiderV2Engine.Presence> e : st.presence.entrySet()) {
            b.append(" | ").append(e.getKey()).append(" R").append(e.getValue().removedAt).append(" P").append(e.getValue().joinedAt).append(" Q").append(e.getValue().doubtAt);
        }
        for (SpiderV2Engine.PeerDevice d : st.knownDevices.values()) b.append(" | ").append(d.key()).append(d.trusted ? " trusted" : " waits");
        for (SpiderV2Engine.EpochState e : st.epochs.values()) {
            b.append(" | epoch ").append(e.epochSeq).append(' ').append(e.epochIdHex(), 0, 6).append(" of ").append(e.members.size()).append(" by ").append(e.creatorUserId);
        }
        b.append(" | letters ").append(SpiderRelay.undecidedForTest(SpiderE2E.ME, dialogId)).append(SpiderRelay.waitingForTest(SpiderE2E.ME, dialogId)).append(" | tries ").append(rt.retryAttemptsByMsgId);
        for (TLRPC.Message m : SpiderE2E.all(dialogId)) if (m.out) b.append(" | ").append(m.id).append(" st").append(m.send_state).append(' ').append(m.message == null ? "" : m.message.substring(0, Math.min(12, m.message.length())));
        return b.toString();
    }

    /** Who is in a group: Telegram is asked before anything changes, what is written meanwhile waits and goes by itself. */
    static void members() throws Exception {
        SpiderE2E.log("== v2: who is in the group");
        SpiderV2Manager.setTestFreshServerTime(true);
        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        final long id = 1999000161L, group = -id, chat = Spidergram.wireChatId(SpiderE2E.ME, group);
        try {
            mockSendActive = true;
            mockSendTargetDialogs.add(group);
            long now = SpiderV2Manager.serverNowSeconds(0);
            FictionalV2Peer bob = setupPairedV2ChatWithEpoch(id, "Кто в группе", PEER_BOB, 91301L, "Боб", "Местный", now);
            bob.clockOverrideSec = 0L;
            FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, 91302L);
            carol.storage.backfillComplete.add(chat);
            carol.engine.initFreshV2Chat(chat, false);
            hear(carol.engine, chat, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, group));
            final TLRPC.TL_user carolUser = SpiderE2E.user(PEER_CAROL, "Кэрол", "Местная", "user_" + PEER_CAROL);
            carolUser.access_hash = 5;
            SpiderE2E.ui(() -> MessagesController.getInstance(0).putUser(carolUser, false));
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, group, PEER_CAROL, carol.announceWire(chat, false), (int) now, false, null);
            SpiderAuto.approve(0, group, carol.key());
            SpiderE2E.await("a group of three", 20000, () -> SpiderAuto.isTrusted(SpiderE2E.ME, group, PEER_CAROL, carol.deviceId())
                    && SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, group), null);
            SpiderE2E.sleep(2000);

            int seq = SpiderV2Manager.maxEpochSeqForTest(SpiderE2E.ME, group);
            whoIsHere.put(group + ":" + PEER_CAROL, "present");
            leaves(group, PEER_CAROL, now - 5 * 86400L);
            SpiderE2E.sleep(4000);
            SpiderE2E.check("an old departure changes nothing for a member", SpiderAuto.isTrusted(SpiderE2E.ME, group, PEER_CAROL, carol.deviceId())
                    && SpiderV2Manager.maxEpochSeqForTest(SpiderE2E.ME, group) == seq && !SpiderV2Manager.isMemberCheck(0, SpiderE2E.ME, group),
                    seq + " -> " + SpiderV2Manager.maxEpochSeqForTest(SpiderE2E.ME, group));

            // A restart before the answer: nobody is taken out meanwhile.
            whoIsHere.clear();
            leaves(group, PEER_CAROL, SpiderV2Manager.serverNowSeconds(0));
            SpiderV2Manager.dropRuntimeInMemoryForTest(SpiderE2E.ME);
            SpiderE2E.check("a restart does not answer the question", SpiderV2Manager.isMemberCheck(0, SpiderE2E.ME, group) && marked(group, carol), presence(group));
            SpiderE2E.sleep(1500);
            whoIsHere.put(group + ":" + PEER_CAROL, "present");
            SpiderE2E.await("the member is still here", 60000, () -> {
                SpiderV2Manager.onChatOpened(0, SpiderE2E.ME, group);
                SpiderE2E.sleep(1000);
                return SpiderAuto.isTrusted(SpiderE2E.ME, group, PEER_CAROL, carol.deviceId());
            }, () -> presence(group));
            SpiderE2E.sleep(2000);

            whoIsHere.clear();
            mockSendOrderLog.clear();
            leaves(group, PEER_CAROL, SpiderV2Manager.serverNowSeconds(0));
            final String text = "Без Кэрол";
            SpiderE2E.ui(() -> SendMessagesHelper.getInstance(0).sendMessage(SendMessagesHelper.SendMessageParams.of(
                    text, group, null, null, null, true, null, null, null, true, 0, 0, null, false)));
            SpiderE2E.sleep(6000);
            TLRPC.Message held = SpiderE2E.find(group, text);
            SpiderE2E.check("without an answer the message waits, trust stays", mockSentDataWiresByDialog.get(group) == null
                    && held != null && held.send_state != 0 && SpiderRelay.wireOf(SpiderE2E.ME, group, held.id) == null
                    && SpiderV2Manager.isMemberCheck(0, SpiderE2E.ME, group) && marked(group, carol), presence(group));
            SpiderE2E.log("waiting: " + presence(group));
            whoIsHere.put(group + ":" + PEER_CAROL, "absent");
            SpiderE2E.await("confirmed: the message goes by itself, with a new key", 90000, () -> reads(bob, chat, group, text), () -> lastRead + " " + presence(group));
            SpiderE2E.check("who left does not read it", !marked(group, carol) && !reads(carol, chat, group, text), presence(group));

            // Bob: the app is started anew before the answer, and the group hides its members.
            leaves(group, PEER_BOB, SpiderV2Manager.serverNowSeconds(0));
            SpiderE2E.sleep(2000);
            String before0 = presence(group);
            SpiderV2Manager.dropRuntimeInMemoryForTest(SpiderE2E.ME);
            SpiderE2E.check("the question is not forgotten", SpiderV2Manager.isMemberCheck(0, SpiderE2E.ME, group) && marked(group, bob), before0 + " -> " + presence(group));
            whoIsHere.put(group + ":" + PEER_BOB, "hidden");
            SpiderE2E.await("a hidden list: the device waits for an approval", 90000, () -> {
                SpiderV2Manager.onChatOpened(0, SpiderE2E.ME, group);
                SpiderE2E.sleep(1000);
                return !SpiderV2Manager.isMemberCheck(0, SpiderE2E.ME, group) && !marked(group, bob)
                        && !SpiderAuto.isRejectedOrRemoved(SpiderE2E.ME, group, PEER_BOB, bob.deviceId());
            }, () -> presence(group));
            SpiderAuto.approve(0, group, bob.key());
            SpiderE2E.await("and gets it back", 20000, () -> SpiderAuto.isTrusted(SpiderE2E.ME, group, PEER_BOB, bob.deviceId()), () -> presence(group));

            // Encryption that is turned off stays off when the group moves.
            final long before = 1999000162L, after = 1999000163L;
            registerGroupInApp(before, "До переезда", PEER_BOB, "Боб", "Местный");
            SpiderAuto.enable(0, -before);
            SpiderKeys.setSendEnabled(SpiderE2E.ME, -before, false);
            TLRPC.TL_messageService moved = new TLRPC.TL_messageService();
            moved.peer_id = new TLRPC.TL_peerChat();
            moved.peer_id.chat_id = before;
            moved.date = SpiderE2E.now();
            moved.action = new TLRPC.TL_messageActionChatMigrateTo();
            moved.action.channel_id = after;
            SpiderAuto.onService(SpiderE2E.ME, moved);
            SpiderE2E.check("turned off stays off after a move", SpiderKeys.isSendExplicitlyDisabled(SpiderE2E.ME, -after) && !SpiderKeys.isSendEnabled(SpiderE2E.ME, -after), null);

            // The mailbox introduces nobody, the same letter from Telegram does.
            FictionalV2Peer dave = new FictionalV2Peer(PEER_DAVE, 91303L);
            final String hello = dave.announceWire(chat, false);
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, group, PEER_DAVE, hello, SpiderE2E.now(), true, null);
            SpiderE2E.check("the mailbox introduces nobody", !knows(group, dave), null);
            SpiderE2E.fromTelegram(group, PEER_DAVE, 77_900, hello, SpiderE2E.now());
            SpiderE2E.await("Telegram does", 20000, () -> knows(group, dave), null);
        } finally {
            whoIsHere.clear();
            resetMockTelegram();
        }
    }

    private static boolean knows(long dialogId, FictionalV2Peer who) {
        for (SpiderAuto.Device d : SpiderAuto.devices(0, dialogId)) {
            if (d.key.equals(who.key())) return true;
        }
        return false;
    }

    static TLObject mockLocalAnswer(TLObject request, int account) {
        if (!mockHistoryActive || account != 0) {
            return null;
        }
        if (request instanceof TLRPC.TL_messages_getHistory) {
            TLRPC.TL_messages_getHistory r = (TLRPC.TL_messages_getHistory) request;
            long dialogId = Spidergram.DialogIdOf.input(r.peer);
            if (dialogId == GROUP_SILENT && mockSilent.getAndDecrement() > 0) {
                mockUnanswered.incrementAndGet();
                return null; // nobody answers this one
            }
            mockHistoryCallsByDialog.computeIfAbsent(dialogId, k -> new AtomicInteger(0)).incrementAndGet();
            if (r.offset_date > 0) {
                mockHistoryOffsetDatesByDialog.computeIfAbsent(dialogId, k -> Collections.synchronizedList(new ArrayList<>())).add(r.offset_date);
            }
            TLRPC.TL_error perm = mockPermanentErrByDialog.get(dialogId);
            if (perm != null) {
                return perm;
            }
            AtomicInteger rem = mockTransientRemainingByDialog.get(dialogId);
            if (rem != null && rem.getAndDecrement() > 0) {
                TLRPC.TL_error terr = new TLRPC.TL_error();
                terr.code = 420;
                String txt = mockTransientTextByDialog.get(dialogId);
                terr.text = txt != null ? txt : "FLOOD_WAIT_1";
                return terr;
            }
            List<TLRPC.Message> all = mockHistoryByDialog.get(dialogId);
            TLRPC.TL_messages_messages resp = new TLRPC.TL_messages_messages();
            if (mockHugeVirtualDialog != 0L && dialogId == mockHugeVirtualDialog) {
                int baseId = r.offset_id > 0 ? r.offset_id : 1_000_000;
                int limit = r.limit > 0 ? r.limit : 50;
                for (int i = 1; i <= limit && baseId - i > 0; i++) {
                    resp.messages.add(SpiderE2E.message(dialogId, PEER_CAROL, baseId - i, "Поток #" + (baseId - i), mockHugeVirtualDate));
                }
                return resp;
            } else if (all != null && !all.isEmpty()) {
                // Sort descending by id (newest first, like Telegram messages.getHistory)
                List<TLRPC.Message> sorted = new ArrayList<>(all);
                sorted.sort((a, b) -> Integer.compare(b.id, a.id));
                int startIdx = 0;
                if (r.offset_id > 0) {
                    startIdx = sorted.size();
                    for (int i = 0; i < sorted.size(); i++) {
                        if (sorted.get(i).id < r.offset_id) {
                            startIdx = i;
                            break;
                        }
                    }
                } else if (r.offset_date > 0) {
                    startIdx = sorted.size();
                    for (int i = 0; i < sorted.size(); i++) {
                        if (sorted.get(i).date <= r.offset_date) {
                            startIdx = i;
                            break;
                        }
                    }
                }
                startIdx = Math.max(0, startIdx + r.add_offset);
                int limit = r.limit > 0 ? r.limit : 50;
                for (int i = startIdx; i < sorted.size() && resp.messages.size() < limit; i++) {
                    TLRPC.Message src = sorted.get(i);
                    long fromUid = src.from_id instanceof TLRPC.TL_peerUser ? src.from_id.user_id : 0L;
                    resp.messages.add(SpiderE2E.message(dialogId, fromUid, src.id, src.message, src.date));
                }
            }
            return resp;
        }
        if (request instanceof TLRPC.TL_messages_getDialogs) {
            return new TLRPC.TL_messages_dialogs();
        }
        if (request instanceof TLRPC.TL_users_getUsers) {
            if (mockSilentUsers.getAndDecrement() > 0) {
                mockUnanswered.incrementAndGet();
                return null;
            }
            return new org.telegram.tgnet.Vector<>(TLRPC.User::TLdeserialize); // nobody by that number, but an answer all the same
        }
        if (request instanceof TLRPC.TL_messages_getChats || request instanceof TLRPC.TL_channels_getChannels) {
            return new TLRPC.TL_messages_chats();
        }
        return null;
    }

    static byte[] mockServe(TLObject request, int account) {
        if (!mockSendActive || account != 0) {
            return null;
        }
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            long dialogId = Spidergram.DialogIdOf.input(r.peer);
            if (dialogId != mockSendTargetDialog && !mockSendTargetDialogs.contains(dialogId)) {
                return null;
            }
            int kind = SpiderCodec.kind(r.message);
            if (kind == SpiderCodec.CONTROL) {
                byte[] raw = SpiderCodec.unwrapBytes(r.message);
                byte ctrlType = (raw != null && raw.length >= 2) ? raw[1] : 0;
                if (ctrlType == SpiderV2Codec.TYPE_MEMBERS_V2 || ctrlType == SpiderV2Codec.TYPE_KEYS_V2) {
                    int seq = mockSendControlSeq.incrementAndGet();
                    String tag = ctrlType == SpiderV2Codec.TYPE_MEMBERS_V2 ? "MEMBERS_V2" : "KEYS_V2";
                    if (mockSendFailAllControls || (mockSendFailOnIndex > 0 && seq == mockSendFailOnIndex)) {
                        mockSendOrderLog.add("FAIL:" + tag);
                        TLRPC.TL_error err = new TLRPC.TL_error();
                        err.code = 500;
                        err.text = "INTERNAL";
                        return SpiderE2E.bytes(err);
                    }
                    mockSendOrderLog.add("OK:" + tag);
                    mockSentKeyPacketsByDialog.computeIfAbsent(dialogId, k -> Collections.synchronizedList(new ArrayList<>())).add(r.message);
                } else {
                    mockSendOrderLog.add("OK:CTRL:" + ctrlType);
                }
            } else {
                mockSendOrderLog.add("OK:DATA:" + kind);
                mockSentDataWiresByDialog.computeIfAbsent(dialogId, k -> Collections.synchronizedList(new ArrayList<>())).add(r.message);
            }
            TLRPC.TL_updates u = new TLRPC.TL_updates();
            u.date = SpiderE2E.now();
            TL_update.TL_updateMessageID mid = new TL_update.TL_updateMessageID();
            mid.id = mockSendMsgIdGen.incrementAndGet();
            mid.random_id = r.random_id;
            u.updates.add(mid);
            return SpiderE2E.bytes(u);
        }
        return null;
    }

    private static void resetMockTelegram() {
        mockHistoryActive = false;
        mockSilent.set(0);
        mockSilentUsers.set(0);
        mockUnanswered.set(0);
        mockHistoryByDialog.clear();
        mockHistoryCallsByDialog.clear();
        mockHistoryOffsetDatesByDialog.clear();
        mockPermanentErrByDialog.clear();
        mockTransientRemainingByDialog.clear();
        mockTransientTextByDialog.clear();
        mockSendActive = false;
        mockSendTargetDialog = 0L;
        mockSendTargetDialogs.clear();
        mockSendFailOnIndex = -1;
        mockSendFailAllControls = false;
        mockSendControlSeq.set(0);
        mockSendOrderLog.clear();
        mockSentKeyPacketsByDialog.clear();
        mockSentDataWiresByDialog.clear();
        mockHugeVirtualDialog = 0L;
        mockHugeVirtualDate = 0;
    }

    private static void confirmAll(SpiderV2Engine eng, long wireChatId, byte[] epochId, List<String> packets) {
        if (eng == null || epochId == null || packets == null) return;
        for (String pkt : packets) {
            eng.confirmEpochPacketSent(wireChatId, epochId, pkt);
        }
    }

    private SpiderE2EV2() {
    }

    /** In-memory v2 storage for fictional peer devices talking over mock transport + local relay. */
    private static final class MemStorage implements SpiderV2Engine.Storage {
        byte[] deviceMeta;
        final Map<Integer, byte[]> preKeys = new HashMap<>();
        final Map<Long, byte[]> chatMetas = new HashMap<>();
        final Map<String, SpiderV2Engine.EpochKeyRow> epochKeys = new HashMap<>();
        final Map<String, SpiderV2Engine.ArchiveEntry> archive = new HashMap<>();
        final Set<Long> backfillComplete = new HashSet<>();

        private static String ekKey(long chatId, byte[] epochId, byte kind, int senderIdx, int msgIndex) {
            return chatId + ":" + SpiderControl.toHex(epochId) + ":" + kind + ":" + senderIdx + ":" + msgIndex;
        }

        @Override public byte[] loadDeviceMeta() { return deviceMeta == null ? null : deviceMeta.clone(); }
        @Override public byte[] loadPreKey(int preKeyId) { byte[] b = preKeys.get(preKeyId); return b == null ? null : b.clone(); }
        @Override public byte[] loadChatMeta(long chatId) { byte[] b = chatMetas.get(chatId); return b == null ? null : b.clone(); }
        @Override public List<Long> listChatIds() { return new ArrayList<>(chatMetas.keySet()); }
        @Override public boolean isDialogBackfillComplete(long chatId) { return backfillComplete.contains(chatId); }

        @Override
        public SpiderV2Engine.EpochKeyRow getEpochKey(long chatId, byte[] epochId, byte kind, int senderIdx, int msgIndex) {
            SpiderV2Engine.EpochKeyRow r = epochKeys.get(ekKey(chatId, epochId, kind, senderIdx, msgIndex));
            return r == null ? null : r.copy();
        }

        @Override
        public SpiderV2Engine.EpochKeyRow findEpochKeyByWireId(long chatId, byte kind, byte[] wireId) {
            if (wireId == null) return null;
            for (SpiderV2Engine.EpochKeyRow r : epochKeys.values()) {
                if (r.chatId == chatId && r.kind == kind && r.wireId != null && Arrays.equals(r.wireId, wireId)) {
                    return r.copy();
                }
            }
            return null;
        }

        @Override
        public List<SpiderV2Engine.EpochKeyRow> listEpochKeys(long chatId, byte[] epochIdOrNull, byte kindOrZero) {
            List<SpiderV2Engine.EpochKeyRow> out = new ArrayList<>();
            for (SpiderV2Engine.EpochKeyRow r : epochKeys.values()) {
                if (r.chatId != chatId) continue;
                if (epochIdOrNull != null && !Arrays.equals(r.epochId, epochIdOrNull)) continue;
                if (kindOrZero != 0 && r.kind != kindOrZero) continue;
                out.add(r.copy());
            }
            return out;
        }

        @Override
        public SpiderV2Engine.ArchiveEntry getArchive(byte[] wireId) {
            return wireId == null ? null : archive.get(SpiderControl.toHex(wireId));
        }

        @Override
        public boolean commitBatch(String stage, SpiderV2Engine.Durability durability, List<SpiderV2Engine.WriteOp> ops) {
            for (SpiderV2Engine.WriteOp op : ops) {
                switch (op.type) {
                    case SAVE_DEVICE_META: deviceMeta = op.data.clone(); break;
                    case SAVE_PREKEY: preKeys.put(op.preKeyId, op.data.clone()); break;
                    case DELETE_PREKEY: preKeys.remove(op.preKeyId); break;
                    case SAVE_CHAT_META: chatMetas.put(op.chatId, op.data.clone()); break;
                    case PUT_EPOCH_KEY:
                        epochKeys.put(ekKey(op.row.chatId, op.row.epochId, op.row.kind, op.row.senderIdx, op.row.msgIndex),
                                op.row.copy());
                        break;
                    case DELETE_EPOCH_KEY:
                        epochKeys.remove(ekKey(op.chatId, op.epochId, op.kind, op.senderIdx, op.msgIndex));
                        break;
                    case DELETE_ALL_EPOCH_KEYS: {
                        String pref = op.chatId + ":" + SpiderControl.toHex(op.epochId) + ":";
                        epochKeys.keySet().removeIf(k -> k.startsWith(pref));
                        break;
                    }
                    case PUT_ARCHIVE:
                        archive.put(SpiderControl.toHex(op.archiveEntry.wireId), op.archiveEntry);
                        break;
                }
            }
            return true;
        }
    }

    /** A fictional v2 device backed by SpiderV2Engine that communicates over mock transport + local relay. */
    private static final class FictionalV2Peer {
        final long uid;
        final MemStorage storage = new MemStorage();
        final SpiderV2Engine engine;
        long clockOverrideSec = 0L;

        FictionalV2Peer(long uid, long explicitDeviceId) {
            this.uid = uid;
            this.engine = new SpiderV2Engine(uid, storage, () ->
                    clockOverrideSec > 0L ? clockOverrideSec : SpiderV2Manager.serverNowSeconds(0));
            this.engine.ensureInitialized(explicitDeviceId);
        }

        long deviceId() {
            return engine.deviceState().deviceId;
        }

        String key() {
            return uid + ":" + deviceId();
        }

        byte[] ed25519Pub() {
            return engine.deviceState().ed25519Pub.clone();
        }

        SpiderControl.Bundle asControlBundle() {
            SpiderV2Engine.DeviceState ds = engine.deviceState();
            SpiderV2Engine.PreKeyMeta pk = engine.currentPreKeyMeta();
            return new SpiderControl.Bundle(uid, ds.deviceId, ds.ed25519Pub.clone(), pk.x25519Pub.clone(), pk.mlkemPub.clone());
        }

        String announceWire(long wireChatId, boolean needEpoch) {
            return engine.buildAnnounce(wireChatId, needEpoch);
        }

        /** Posts a letter of the newest epoch into its mailbox. target: the wire id of the message that an edit changes. */
        void post(SpiderV2Engine.EpochState box, byte type, String target, String wire) throws Exception {
            SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
            item.type = type;
            item.flags = SpiderRelayCodec.FLAG_RELAY_ONLY;
            item.userId = uid;
            item.deviceId = deviceId();
            item.date = SpiderV2Manager.serverNowSeconds(0);
            item.replyWire = target == null ? null : SpiderRelay.fromHex(target);
            item.envelope = SpiderCodec.unwrapBytes(wire);
            byte[] hidden = SpiderRelayCodec.hide(SpiderRelayCodec.seal(item, box.relayKey, engine.deviceState().ed25519Priv), box.relayKey, box.relayItemKey);
            SpiderE2E.http(new JSONObject().put("op", "send").put("k", Base64.encodeToString(box.relayKey, Base64.NO_WRAP)).put("d", Base64.encodeToString(hidden, Base64.NO_WRAP)));
        }

        String letter(long wireChatId, String text) {
            return engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, Spidergram.Body.pack(SpiderE2E.ME, text, new ArrayList<>(), null, null), false, false, true).wire;
        }

        /** Posts a v2 control packet into an epoch's mailbox on the local relay server (10.0.2.2:8099). */
        void postControlToRelay(SpiderV2Engine.EpochState targetBoxEpoch, String controlWire) throws Exception {
            SpiderRelayCodec.Item item = new SpiderRelayCodec.Item();
            item.type = SpiderRelayCodec.TYPE_CONTROL;
            item.flags = SpiderRelayCodec.FLAG_RELAY_ONLY;
            item.userId = uid;
            item.deviceId = deviceId();
            item.date = SpiderV2Manager.serverNowSeconds(0);
            item.envelope = SpiderCodec.unwrapBytes(controlWire);
            byte[] sealed = SpiderRelayCodec.seal(item, targetBoxEpoch.relayKey, engine.deviceState().ed25519Priv);
            byte[] hidden = SpiderRelayCodec.hide(sealed, targetBoxEpoch.relayKey, targetBoxEpoch.relayItemKey);
            SpiderE2E.http(new JSONObject()
                    .put("op", "send")
                    .put("k", Base64.encodeToString(targetBoxEpoch.relayKey, Base64.NO_WRAP))
                    .put("d", Base64.encodeToString(hidden, Base64.NO_WRAP)));
        }
    }

    private static final class SimulatedCrash extends RuntimeException {
        SimulatedCrash(String stage) {
            super(stage);
        }
    }

    // ---- 1. Upgrade over live spider.35 data ----------------------------------------------------

    static void verifyUpgradeFromSpider35(SpiderE2E.Peer legacyPeer) {
        SpiderE2E.log("== Release B: verifying live upgrade from spider.35");
        SpiderE2E.check("B-upgrade: PEER/GROUP/FORUM remain enabled with keys",
                SpiderAuto.isAuto(0, SpiderE2E.PEER) && SpiderAuto.isAuto(0, SpiderE2E.GROUP)
                        && SpiderAuto.isAuto(0, SpiderE2E.FORUM)
                        && SpiderKeys.hasKeys(0, SpiderE2E.PEER)
                        && SpiderKeys.hasKeys(0, SpiderE2E.GROUP)
                        && SpiderKeys.hasKeys(0, SpiderE2E.FORUM), null);

        boolean peerVerified = false;
        for (SpiderAuto.Device d : SpiderAuto.devices(0, SpiderE2E.PEER)) {
            if (d.key.equals(legacyPeer.id.bundle.key())) {
                peerVerified = d.verified;
            }
        }
        SpiderE2E.check("B-upgrade: PEER safety verification survives code format update", peerVerified, null);

        String myCode = SpiderAuto.myDeviceCode(0);
        int digits = myCode == null ? 0 : myCode.replaceAll("[^0-9]", "").length();
        SpiderE2E.check("B-upgrade: device code updated to 24-digit Ed25519 format with 1-line notice",
                digits == 24 && SpiderV2Manager.hasCodeFormatNotice(SpiderE2E.ME),
                "code=" + myCode + " digits=" + digits + " notice=" + SpiderV2Manager.hasCodeFormatNotice(SpiderE2E.ME));

        SpiderE2E.check("B-upgrade: zero new pending device decisions",
                SpiderAuto.needsDecision(0, SpiderE2E.PEER).isEmpty()
                        && SpiderAuto.needsDecision(0, SpiderE2E.GROUP).isEmpty(),
                "peer=" + SpiderAuto.needsDecision(0, SpiderE2E.PEER).size()
                        + " group=" + SpiderAuto.needsDecision(0, SpiderE2E.GROUP).size());

        SpiderE2E.open(SpiderE2E.PEER);
        SpiderE2E.sleep(900);
        final boolean[] hasDialog = new boolean[1];
        SpiderE2E.ui(() -> {
            BaseFragment f = LaunchActivity.getLastFragment();
            hasDialog[0] = f != null && f.getVisibleDialog() != null;
        });
        SpiderE2E.check("B-upgrade: opening migrated chat shows zero new prompts", !hasDialog[0], null);
        SpiderE2E.back();

        SpiderE2E.check("B-upgrade: spider.35 history intact in PEER",
                SpiderE2E.find(SpiderE2E.PEER, "Ответ из приложения, исправленный") != null
                        && SpiderE2E.find(SpiderE2E.PEER, "Письмо после обновления") != null, null);
    }

    // ---- 2. Main Release B suite ----------------------------------------------------------------

    private static final long GROUP_MAIL_ID = 1999000151L;
    private static final long GROUP_MAIL = -GROUP_MAIL_ID;
    private static final long GROUP_OLD_KEYS = -1999000152L;

    /** Letters of a v2 chat that come through the mailbox: from a new device, changed, in the older format; a mailbox that does not answer. */
    static void mailbox() throws Exception {
        SpiderE2E.log("== v2: letters through the mailbox");
        SpiderV2Manager.setTestFreshServerTime(true);
        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        final long now = SpiderV2Manager.serverNowSeconds(0), chat = Spidergram.wireChatId(SpiderE2E.ME, GROUP_MAIL);
        FictionalV2Peer bob = setupPairedV2ChatWithEpoch(GROUP_MAIL_ID, "Письма через ящик", PEER_BOB, 91201L, "Боб", "Почтовый", now);
        bob.clockOverrideSec = 0L;
        final String first = "Письмо из ящика", changed = "Письмо из ящика, исправленное";
        SpiderV2Engine.EpochState box = bob.engine.activeSendEpoch(chat);
        final String wire = bob.letter(chat, first), id = SpiderRelayCodec.wireId(wire);
        bob.post(box, SpiderRelayCodec.TYPE_MESSAGE, null, wire);
        SpiderRelay.wake();
        SpiderE2E.await("a letter of a known device comes", 40000, () -> SpiderE2E.find(GROUP_MAIL, first) != null, () -> SpiderE2E.dump(GROUP_MAIL));

        // A new device: what it writes waits for the decision about it.
        FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, 91202L);
        carol.storage.backfillComplete.add(chat);
        carol.engine.initFreshV2Chat(chat, false);
        hear(carol.engine, chat, bob.announceWire(chat, false));
        hear(carol.engine, chat, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_MAIL));
        String hello = carol.announceWire(chat, false);
        hear(bob.engine, chat, hello);
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_MAIL, PEER_CAROL, hello, (int) now, false, null);
        SpiderV2Engine.RotateResult next = bob.engine.rotateEpoch(chat, true);
        for (String p : next.packets) {
            carol.engine.onKeysV2(chat, p, ANYBODY);
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_MAIL, PEER_BOB, p, SpiderE2E.now(), false, null);
        }
        confirmAll(bob.engine, chat, next.epochId, next.packets);
        SpiderV2Engine.EpochState box2 = bob.engine.activeSendEpoch(chat);
        final String news = "Пишу с нового телефона";
        carol.post(box2, SpiderRelayCodec.TYPE_MESSAGE, null, carol.letter(chat, news));
        SpiderE2E.await("a letter of a new device is taken from the mailbox", 40000, () -> {
            SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_MAIL);
            return SpiderRelay.undecidedForTest(SpiderE2E.ME, GROUP_MAIL) == 1;
        }, () -> SpiderE2E.dump(GROUP_MAIL));
        SpiderE2E.sleep(3000);
        SpiderE2E.check("a letter of a new device waits", SpiderRelay.undecidedForTest(SpiderE2E.ME, GROUP_MAIL) == 1 && SpiderE2E.find(GROUP_MAIL, news) == null && !SpiderAuto.isTrusted(SpiderE2E.ME, GROUP_MAIL, PEER_CAROL, carol.deviceId()), SpiderE2E.dump(GROUP_MAIL));
        SpiderAuto.approve(0, GROUP_MAIL, carol.key());
        SpiderE2E.await("approved, it is shown", 40000, () -> SpiderE2E.find(GROUP_MAIL, news) != null, () -> SpiderE2E.dump(GROUP_MAIL));
        boolean listed = false;
        for (SpiderAuto.Device d : SpiderAuto.devices(0, GROUP_MAIL)) {
            listed |= d.key.equals(carol.key()) && d.state == SpiderAuto.STATE_TRUSTED;
        }
        SpiderE2E.check("and the screen says the same of the device", listed, null);

        // A message is changed by who wrote it; the archive keeps the signature of the new text.
        carol.post(box2, SpiderRelayCodec.TYPE_EDIT, id, carol.letter(chat, "Правка от другого"));
        SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_MAIL); // an older mailbox by now
        SpiderE2E.sleep(8000);
        SpiderArchiveCodec.Record kept = SpiderArchive.get(SpiderE2E.ME, SpiderRelay.fromHex(id));
        SpiderE2E.check("another person's change is not taken", SpiderE2E.find(GROUP_MAIL, first) != null && kept != null && first.equals(Spidergram.Body.unpack(kept.body).text), SpiderE2E.dump(GROUP_MAIL));
        String previous = id;
        for (String text : new String[]{changed, changed + " дважды"}) {
            final String version = bob.letter(chat, text), versionId = SpiderRelayCodec.wireId(version);
            bob.post(box2, SpiderRelayCodec.TYPE_EDIT, id, version);
            SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_MAIL);
            SpiderE2E.await("the author's is", 40000, () -> SpiderE2E.find(GROUP_MAIL, text) != null, () -> SpiderE2E.dump(GROUP_MAIL));
            SpiderArchiveCodec.Record after = SpiderArchive.get(SpiderE2E.ME, SpiderRelay.fromHex(versionId));
            SpiderE2E.check("the archive has the new text with its signature", after != null && text.equals(Spidergram.Body.unpack(after.body).text) && after.v2Auth != null
                    && carol.engine.verifyImportedAuth(chat, PEER_BOB, after.body, false, after.v2Auth).status == SpiderV2Codec.V2AuthVerifyStatus.VERIFIED_PINNED, after == null ? "no record" : "auth " + (after.v2Auth != null));
            SpiderE2E.check("and only the new one", SpiderArchive.get(SpiderE2E.ME, SpiderRelay.fromHex(previous)) == null, null);
            previous = versionId;
        }

        // Changes that come before their message.
        final String there = "Письмо, которое задержалось", fixed = "Письмо, которое задержалось, с правкой";
        final String held = bob.letter(chat, there), heldId = SpiderRelayCodec.wireId(held);
        final String own = bob.letter(chat, fixed), other = carol.letter(chat, "Правка от другого до письма");
        carol.post(box2, SpiderRelayCodec.TYPE_EDIT, heldId, other);
        bob.post(box2, SpiderRelayCodec.TYPE_EDIT, heldId, own);
        SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_MAIL);
        SpiderE2E.sleep(3000);
        SpiderE2E.check("changes wait for their message and are not opened", SpiderArchive.get(SpiderE2E.ME, SpiderRelay.fromHex(SpiderRelayCodec.wireId(own))) == null
                && SpiderArchive.get(SpiderE2E.ME, SpiderRelay.fromHex(SpiderRelayCodec.wireId(other))) == null, SpiderE2E.dump(GROUP_MAIL));
        bob.post(box2, SpiderRelayCodec.TYPE_MESSAGE, null, held);
        SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_MAIL);
        SpiderE2E.await("the message comes with its author's change", 40000, () -> SpiderE2E.find(GROUP_MAIL, fixed) != null, () -> SpiderE2E.dump(GROUP_MAIL));
        SpiderE2E.check("and without the other one", SpiderArchive.get(SpiderE2E.ME, SpiderRelay.fromHex(SpiderRelayCodec.wireId(other))) == null, null);

        // The older format: right after the move it is on its way, later it is marked.
        SpiderKeys.Key old = SpiderKeys.generate(SpiderE2E.ME, GROUP_MAIL);
        final String late = "Письмо в старом виде";
        final String v1 = SpiderCodec.seal(old.aeadKey, old.keyId, SpiderCodec.CONTEXT_MESSAGE, chat, PEER_BOB, Spidergram.Body.pack(SpiderE2E.ME, late, new ArrayList<>(), null, null), false, true);
        SpiderV2Manager.setTestClockOffsetSeconds(900L);
        try {
            bob.post(box2, SpiderRelayCodec.TYPE_MESSAGE, null, v1);
            SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_MAIL); // an older mailbox by now
            SpiderE2E.await("a letter in the older format is read", 40000, () -> SpiderE2E.find(GROUP_MAIL, late) != null, () -> SpiderE2E.dump(GROUP_MAIL));
            TLRPC.Message m = SpiderE2E.find(GROUP_MAIL, late);
            SpiderE2E.check("and marked as one", m != null && (SpiderMarks.flagsOf(0, GROUP_MAIL, m.id) & SpiderMarks.FLAG_LEGACY_FORMAT) != 0, m == null ? null : SpiderMarks.flagsOf(0, GROUP_MAIL, m.id));
        } finally {
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderKeys.removeAll(SpiderE2E.ME, GROUP_MAIL);
        }

        // A short update with a message sent on from this chat.
        final String on = "Переслано в личку";
        SpiderE2E.shortUpdate(PEER_BOB, 98_720, bob.engine.sendMessage(chat, SpiderCodec.CONTEXT_FORWARD, Spidergram.Body.pack(SpiderE2E.ME, on, new ArrayList<>(), null, null), false, false, true).wire);
        SpiderE2E.await("a short update with a forwarded message is read at once", 15000, () -> SpiderE2E.find(PEER_BOB, on) != null, () -> SpiderE2E.dump(PEER_BOB));

        // The mailbox does not answer: nothing counts as read.
        SpiderE2E.http(new JSONObject().put("op", "test_later").put("deaf", 14));
        SpiderE2E.sleep(1500); // what was asked before that
        SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
        SpiderRelay.wake();
        SpiderE2E.sleep(8000);
        SpiderE2E.check("an unanswered look is not a look", !SpiderV2Manager.isRelaySyncedForTest(SpiderE2E.ME), null);
        SpiderE2E.await("the next one is", 60000, () -> {
            SpiderRelay.wake();
            SpiderE2E.sleep(1500);
            return SpiderV2Manager.isRelaySyncedForTest(SpiderE2E.ME);
        }, null);

        // Two new versions that still write in the older format: the newer keys of a device do not replace those of the older exchange.
        FictionalV2Peer dave = new FictionalV2Peer(PEER_DAVE, 91203L);
        SpiderControl.Identity both = SpiderControl.Identity.generate(PEER_DAVE);
        SpiderControl.Bundle v1Bundle = new SpiderControl.Bundle(PEER_DAVE, dave.deviceId(), dave.ed25519Pub(), both.bundle.x25519, both.bundle.mlkem);
        SpiderAuto.e2eJoin(GROUP_OLD_KEYS, SpiderE2E.ME, v1Bundle);
        SpiderV2Manager.onControlV2(-1, SpiderE2E.ME, GROUP_OLD_KEYS, PEER_DAVE, dave.announceWire(Spidergram.wireChatId(SpiderE2E.ME, GROUP_OLD_KEYS), false), SpiderE2E.now(), false, null);
        SpiderControl.Bundle seen = SpiderAuto.pinned(PEER_DAVE, dave.deviceId());
        SpiderE2E.check("the keys of the older exchange stay with the device", seen != null && Arrays.equals(seen.x25519, v1Bundle.x25519) && Arrays.equals(seen.mlkem, v1Bundle.mlkem), null);
        SpiderAuto.disable(SpiderE2E.ME, GROUP_OLD_KEYS);
        SpiderKeys.removeAll(SpiderE2E.ME, GROUP_OLD_KEYS);

        // A letter of one more new device waits through a restart of the app, see mailboxAfterRestart().
        FictionalV2Peer erin = new FictionalV2Peer(PEER_ERIN, 91204L);
        erin.storage.backfillComplete.add(chat);
        erin.engine.initFreshV2Chat(chat, false);
        hear(erin.engine, chat, bob.announceWire(chat, false));
        hear(erin.engine, chat, carol.announceWire(chat, false));
        hear(erin.engine, chat, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_MAIL));
        hello = erin.announceWire(chat, false);
        hear(bob.engine, chat, hello);
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_MAIL, PEER_ERIN, hello, SpiderE2E.now(), false, null);
        next = bob.engine.rotateEpoch(chat, true);
        for (String p : next.packets) {
            erin.engine.onKeysV2(chat, p, ANYBODY);
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_MAIL, PEER_BOB, p, SpiderE2E.now(), false, null);
        }
        confirmAll(bob.engine, chat, next.epochId, next.packets);
        SpiderV2Engine.EpochState box3 = bob.engine.activeSendEpoch(chat);
        SpiderE2E.check("nothing else waits", SpiderRelay.undecidedForTest(SpiderE2E.ME, GROUP_MAIL) == 0, SpiderRelay.waitingForTest(SpiderE2E.ME, GROUP_MAIL) + " original " + heldId);
        erin.post(box3, SpiderRelayCodec.TYPE_MESSAGE, null, erin.letter(chat, PATIENT));
        SpiderE2E.await("one more letter waits", 40000, () -> {
            SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_MAIL);
            return SpiderRelay.undecidedForTest(SpiderE2E.ME, GROUP_MAIL) == 1;
        }, () -> "box " + box3.epochIdHex().substring(0, 6) + " " + presence(GROUP_MAIL));
        SpiderE2E.sleep(5000); // it is written down
        SpiderE2E.prefs().edit().putString("patient", erin.key()).commit();
    }

    private static final String PATIENT = "Письмо, которое ждёт одобрения";

    static void mailboxAfterRestart() throws Exception {
        SpiderE2E.check("a device that is written down is never made anew", SpiderV2Manager.storeFor(SpiderE2E.ME).isDeviceUnreadable(), null);
        String key = SpiderE2E.prefs().getString("patient", null);
        SpiderE2E.check("the letter waits after a restart", key != null && SpiderRelay.undecidedForTest(SpiderE2E.ME, GROUP_MAIL) == 1 && SpiderE2E.find(GROUP_MAIL, PATIENT) == null, key + " " + presence(GROUP_MAIL));
        java.io.File f = new java.io.File(org.telegram.messenger.ApplicationLoader.getFilesDirFixed(), "spidergram_relay.json");
        org.json.JSONArray kept = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8)).getJSONArray("waiting");
        SpiderE2E.check("and lies there closed", kept.length() > 0 && !kept.getJSONObject(0).has("d") && !kept.getJSONObject(0).has("k") && kept.getJSONObject(0).getString("w").startsWith("k1:"), kept.length());
        SpiderAuto.approve(0, GROUP_MAIL, key);
        SpiderE2E.await("approved after the restart, it is shown", 40000, () -> SpiderE2E.find(GROUP_MAIL, PATIENT) != null, () -> presence(GROUP_MAIL));
    }

    static void runAll(SpiderE2E.Peer legacyPeer, boolean upgraded) throws Exception {
        SpiderE2E.log("== Release B (Part 2): full Android v2 verification suite");
        SpiderV2Manager.setTestFreshServerTime(true);
        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        try {
            testStorageSecureDeleteAndWal();
            testCrashAtEveryWritePoint();
            FictionalV2Peer bob = testTwoDevicesAndAllTenPoints();
            testKeysInAnyOrder();
            testLogoutWhileWriting();
            testOffline35Days();
            testV2NoEpochSendGuardAndRecovery(bob);
            testCatchupDepth300AndUnknownSearchByDate();
            testCatchupErrorsAndMissingPeer();
            testCatchupWithoutAnswers();
            testSyncResetAfterReconnectInSameProcess();
            testMultiPacketEpochConfirmAndOrder();
            benchV2(bob);
            testV1ToV2UpgradeAndScreenshots(bob);
            if (!upgraded) {
                prepareRealSigkill();
            }
        } finally {
            resetMockTelegram();
            SpiderE2E.connected = false;
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderV2Manager.setTestFreshServerTime(true);
        }
    }

    // ---- Step 1 on-device: SQLite PRAGMA secure_delete=ON + WAL byte scan + Keystore ------------

    private static void testStorageSecureDeleteAndWal() throws Exception {
        SpiderE2E.log("== B-Step1: SQLite secure_delete=ON + WAL byte-scan on Android");
        final long testUid = 888777101L;
        SpiderArchive.wipeForTest(testUid);
        try {
            SpiderV2Store store = new SpiderV2Store(testUid);
            byte[] epochId = new byte[16];
            for (int i = 0; i < 16; i++) epochId[i] = (byte) (0xA1 + i);
            byte[] secretKey = new byte[32];
            for (int i = 0; i < 32; i++) secretKey[i] = (byte) (0x5A ^ (i * 7 + 3));
            byte[] wireId = new byte[16];
            for (int i = 0; i < 16; i++) wireId[i] = (byte) (0xC0 + i);
            byte[] wireHexAscii = SpiderControl.toHex(wireId).getBytes(StandardCharsets.US_ASCII);

            SpiderV2Engine.EpochKeyRow row = new SpiderV2Engine.EpochKeyRow(
                    777L, epochId, (byte) 1, 0, 7, secretKey, wireId, 1800000000L);
            store.commitBatch("test_put", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.putEpochKey(row)));

            File dbFile = SpiderArchive.dbFile(testUid);
            File walFile = new File(dbFile.getAbsolutePath() + "-wal");

            int secureDelete = -1;
            SpiderArchive.AccountDb liveAdb = SpiderArchive.openAccountDb(testUid);
            if (liveAdb != null) {
                try (Cursor c = liveAdb.db.rawQuery("PRAGMA secure_delete", null)) {
                    if (c.moveToFirst()) secureDelete = c.getInt(0);
                }
            }
            boolean rawSecretInDbOrWal = fileContains(dbFile, secretKey) || fileContains(walFile, secretKey);
            boolean wirePresentBefore = fileContains(dbFile, wireHexAscii) || fileContains(walFile, wireHexAscii);

            SpiderE2E.check("B-Step1: PRAGMA secure_delete=ON and raw msgKey never plaintext in .db/-wal",
                    secureDelete == 1 && !rawSecretInDbOrWal,
                    "dbExists=" + dbFile.exists() + " pragma=" + secureDelete + " rawFound=" + rawSecretInDbOrWal);
            SpiderE2E.check("B-Step1: row marker present in .db/-wal before delete",
                    wirePresentBefore, "dbLen=" + dbFile.length() + " walLen=" + walFile.length());

            store.commitBatch("test_del", SpiderV2Engine.Durability.FULL, Collections.singletonList(
                    SpiderV2Engine.WriteOp.deleteEpochKey(777L, epochId, (byte) 1, 0, 7)));
            store.checkpointNow();

            boolean wireAfterDb = fileContains(dbFile, wireHexAscii);
            boolean wireAfterWal = fileContains(walFile, wireHexAscii);
            long walLenAfter = walFile.exists() ? walFile.length() : 0L;
            SpiderE2E.check("B-Step1: deleted key row absent from .db AND -wal after checkpoint",
                    !wireAfterDb && !wireAfterWal && walLenAfter == 0L,
                    "inDb=" + wireAfterDb + " inWal=" + wireAfterWal + " walLen=" + walLenAfter);

            byte[] pkBlob = new byte[64];
            Arrays.fill(pkBlob, (byte) 0x3C);
            store.commitBatch("test_pk_put", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.savePreKey(42, pkBlob)));
            byte[] loadedPk = store.loadPreKey(42);
            SpiderE2E.check("B-Step1: pre-key roundtrips via Keystore/SQLite",
                    loadedPk != null && Arrays.equals(pkBlob, loadedPk), null);
            store.commitBatch("test_pk_del", SpiderV2Engine.Durability.FULL,
                    Collections.singletonList(SpiderV2Engine.WriteOp.deletePreKey(42)));
            store.checkpointNow();
            boolean aliasStillInKs = false;
            try {
                KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                aliasStillInKs = ks.containsAlias("spidergram-prekey-" + testUid + "-42");
            } catch (Throwable ignore) {
            }
            SpiderE2E.check("B-Step1: deleted pre-key removed from SQLite and Keystore",
                    store.loadPreKey(42) == null && !aliasStillInKs, "aliasStill=" + aliasStillInKs);
        } finally {
            SpiderArchive.wipeForTest(testUid);
        }
    }

    // ---- Step 4: Crash at EVERY write point (5 stages x before/after = 10 boundaries) -----------

    private static void testCrashAtEveryWritePoint() throws Exception {
        SpiderE2E.log("== B-Step4: crash recovery at every write stage (real Android SQLite)");
        final long aliceUid = 888777102L;
        final long bobUid = 888777103L;
        final long chatId = -1999111222L;
        SpiderArchive.wipeForTest(aliceUid);
        try {
            final long[] clk = new long[]{1800000000L};
            FictionalV2Peer bob = new FictionalV2Peer(bobUid, 2002L);
            bob.clockOverrideSec = clk[0];
            bob.storage.backfillComplete.add(chatId);
            bob.engine.initFreshV2Chat(chatId, false);

            SpiderV2Store[] storeRef = new SpiderV2Store[1];
            SpiderV2Engine[] engRef = new SpiderV2Engine[1];
            Runnable reopenAlice = () -> {
                SpiderArchive.forgetInMemoryOnlyForTest(aliceUid);
                storeRef[0] = new SpiderV2Store(aliceUid);
                storeRef[0].rememberDialogMapping(chatId, chatId);
                engRef[0] = new SpiderV2Engine(aliceUid, storeRef[0], () -> clk[0]);
                engRef[0].ensureInitialized(1001L);
            };

            storeRef[0] = new SpiderV2Store(aliceUid);
            storeRef[0].rememberDialogMapping(chatId, chatId);
            engRef[0] = new SpiderV2Engine(aliceUid, storeRef[0], () -> clk[0]);
            engRef[0].ensureInitialized(1001L);
            engRef[0].initFreshV2Chat(chatId, false);
            hear(bob.engine, chatId, engRef[0].buildAnnounce(chatId, false));
            hear(engRef[0], chatId, bob.engine.buildAnnounce(chatId, false));

            // 1. prekey_rotate: beforeCommit & afterCommit
            int pkBefore = engRef[0].currentPreKeyMeta().preKeyId;
            clk[0] += 8L * 86400L;
            bob.clockOverrideSec = clk[0];
            storeRef[0].setCrashHook((stage, after) -> {
                if ("prekey_rotate".equals(stage) && !after) throw new SimulatedCrash("prekey_before");
            });
            boolean threw = false;
            try { engRef[0].maybeRotatePreKey(true); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            SpiderE2E.check("B-crash: prekey_rotate beforeCommit leaves previous preKey intact",
                    threw && engRef[0].currentPreKeyMeta().preKeyId == pkBefore
                            && storeRef[0].loadPreKey(pkBefore) != null, null);

            storeRef[0].setCrashHook((stage, after) -> {
                if ("prekey_rotate".equals(stage) && after) throw new SimulatedCrash("prekey_after");
            });
            threw = false;
            try { engRef[0].maybeRotatePreKey(true); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            int pkAfter = engRef[0].currentPreKeyMeta().preKeyId;
            SpiderE2E.check("B-crash: prekey_rotate afterCommit persists new preKey",
                    threw && pkAfter == pkBefore + 1 && storeRef[0].loadPreKey(pkAfter) != null, null);
            hear(bob.engine, chatId, engRef[0].buildAnnounce(chatId, false));

            // 2. epoch_rotate: beforeCommit & afterCommit
            storeRef[0].setCrashHook((stage, after) -> {
                if ("epoch_rotate".equals(stage) && !after) throw new SimulatedCrash("rot_before");
            });
            threw = false;
            try { engRef[0].rotateEpoch(chatId, true); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            SpiderE2E.check("B-crash: epoch_rotate beforeCommit leaves zero half-written epochs",
                    threw && engRef[0].chat(chatId).epochs.isEmpty(), null);

            storeRef[0].setCrashHook((stage, after) -> {
                if ("epoch_rotate".equals(stage) && after) throw new SimulatedCrash("rot_after");
            });
            threw = false;
            try { engRef[0].rotateEpoch(chatId, true); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            List<SpiderV2Engine.PendingEpochOutbox> outbox = engRef[0].pendingEpochPackets(chatId);
            boolean bobInstalledFromOutbox = false;
            for (SpiderV2Engine.PendingEpochOutbox p : outbox) {
                for (String pktWire : p.packets) {
                    SpiderV2Engine.ControlResult kr = bob.engine.onKeysV2(chatId, pktWire, ANYBODY);
                    if (kr.accepted) bobInstalledFromOutbox = true;
                }
                confirmAll(engRef[0], chatId, p.epochId, p.packets);
            }
            SpiderE2E.check("B-crash: epoch_rotate afterCommit recovers outbox from SQLite and delivers to Bob",
                    threw && !outbox.isEmpty() && bobInstalledFromOutbox, "outbox=" + outbox.size());

            // 3. epoch_install: beforeCommit & afterCommit
            SpiderV2Engine.RotateResult bobRot = bob.engine.rotateEpoch(chatId, true);
            String bobKeysWire = bobRot.packets.get(0);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("epoch_install".equals(stage) && !after) throw new SimulatedCrash("inst_before");
            });
            threw = false;
            try { engRef[0].onKeysV2(chatId, bobKeysWire, ANYBODY); } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            storeRef[0].setCrashHook((stage, after) -> {
                if ("epoch_install".equals(stage) && after) throw new SimulatedCrash("inst_after");
            });
            boolean threwAfter = false;
            try { engRef[0].onKeysV2(chatId, bobKeysWire, ANYBODY); } catch (SimulatedCrash c) { threwAfter = true; }
            reopenAlice.run();
            SpiderV2Engine.ControlResult retryInst = engRef[0].onKeysV2(chatId, bobKeysWire, ANYBODY);
            SpiderE2E.check("B-crash: epoch_install before/after rollback & replay consistency",
                    threw && threwAfter && "epoch_replay".equals(retryInst.reason),
                    "reason=" + retryInst.reason);

            // 4. pre_send_commit: beforeCommit & afterCommit
            int nextBefore = engRef[0].activeSendEpoch(chatId).sendChain.nextIndex;
            SpiderV2Store.ArchiveContext sCtx = new SpiderV2Store.ArchiveContext();
            sCtx.dialogId = chatId;
            sCtx.date = (int) clk[0];
            sCtx.out = true;
            sCtx.sentCacheKey = "crash-send-key-1";
            storeRef[0].setSingleArchiveContext(sCtx);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("pre_send_commit".equals(stage) && !after) throw new SimulatedCrash("send_before");
            });
            threw = false;
            try {
                engRef[0].sendMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, "До сбоя отправки".getBytes(StandardCharsets.UTF_8), false, false, true);
            } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            int nextAfterRollback = engRef[0].activeSendEpoch(chatId).sendChain.nextIndex;
            SpiderE2E.check("B-crash: pre_send_commit beforeCommit preserves sendChain index",
                    threw && nextAfterRollback == nextBefore && storeRef[0].getSentCache("crash-send-key-1") == null,
                    "before=" + nextBefore + " after=" + nextAfterRollback);

            storeRef[0].setSingleArchiveContext(sCtx);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("pre_send_commit".equals(stage) && after) throw new SimulatedCrash("send_after");
            });
            threwAfter = false;
            try {
                engRef[0].sendMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, "После коммита отправки".getBytes(StandardCharsets.UTF_8), false, false, true);
            } catch (SimulatedCrash c) { threwAfter = true; }
            reopenAlice.run();
            int nextAfterCommit = engRef[0].activeSendEpoch(chatId).sendChain.nextIndex;
            List<SpiderArchiveCodec.Record> aliceArc = SpiderArchive.exportForDialog(aliceUid, chatId, 0);
            boolean sentRecInArchive = false;
            for (SpiderArchiveCodec.Record ar : aliceArc) {
                if (ar.body != null && "После коммита отправки".equals(new String(ar.body, StandardCharsets.UTF_8))) {
                    sentRecInArchive = true;
                }
            }
            SpiderE2E.check("B-crash: pre_send_commit afterCommit atomically commits chain advance + archive record",
                    threwAfter && nextAfterCommit == nextBefore + 1 && sentRecInArchive,
                    "next=" + nextAfterCommit + " arc=" + sentRecInArchive);

            // 5. recv_commit: beforeCommit & afterCommit
            SpiderV2Engine.SendResult bobMsg = bob.engine.sendMessage(
                    chatId, SpiderCodec.CONTEXT_MESSAGE, "Проверка recv_commit".getBytes(StandardCharsets.UTF_8), false, false, true);
            SpiderV2Store.ArchiveContext rCtx = new SpiderV2Store.ArchiveContext();
            rCtx.dialogId = chatId;
            rCtx.msgId = 55001;
            rCtx.date = (int) clk[0];
            storeRef[0].setSingleArchiveContext(rCtx);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("recv_commit".equals(stage) && !after) throw new SimulatedCrash("recv_before");
            });
            threw = false;
            try {
                engRef[0].receiveMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, bobMsg.wire, bobUid, false);
            } catch (SimulatedCrash c) { threw = true; }
            reopenAlice.run();
            storeRef[0].setSingleArchiveContext(rCtx);
            storeRef[0].setCrashHook((stage, after) -> {
                if ("recv_commit".equals(stage) && after) throw new SimulatedCrash("recv_after");
            });
            threwAfter = false;
            try {
                engRef[0].receiveMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, bobMsg.wire, bobUid, false);
            } catch (SimulatedCrash c) { threwAfter = true; }
            reopenAlice.run();
            SpiderV2Engine.RecvResult fromArc = engRef[0].receiveMessage(chatId, SpiderCodec.CONTEXT_MESSAGE, bobMsg.wire, bobUid, false);
            SpiderE2E.check("B-crash: recv_commit before keeps key, after serves FROM_ARCHIVE",
                    threw && threwAfter && fromArc.status == SpiderV2Engine.RecvStatus.FROM_ARCHIVE
                            && "Проверка recv_commit".equals(new String(fromArc.body, StandardCharsets.UTF_8)),
                    fromArc.status);
        } finally {
            SpiderArchive.wipeForTest(aliceUid);
        }
    }

    // ---- Step 2 (all 10 items) + 2 fictional devices over mock transport + B4 + Admin 30d -------

    private static FictionalV2Peer testTwoDevicesAndAllTenPoints() throws Exception {
        SpiderE2E.log("== B-Step2: 2 fictional devices over mock transport + all 10 integration points");
        registerGroupInApp(GROUP_V2_ID, "Тест v2 чат", PEER_BOB, "Боб", "Тестов");

        SpiderAuto.enable(0, GROUP_V2);
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_V2);

        FictionalV2Peer bob = new FictionalV2Peer(PEER_BOB, 90011L);
        bob.storage.backfillComplete.add(wireChatId);
        bob.engine.initFreshV2Chat(wireChatId, false);

        // Exchange ANNOUNCE_V2 over mock transport (NOT Telegram)
        SpiderV2Engine.DeviceState meDs = SpiderV2Manager.deviceState(SpiderE2E.ME);
        String meAnnWire = SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_V2);
        hear(bob.engine, wireChatId, meAnnWire);

        String bobAnnWire = bob.announceWire(wireChatId, false);
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_V2, PEER_BOB, bobAnnWire, SpiderE2E.now(), false, null);
        // Pin Bob in SpiderAuto via a mock control TLRPC.Message and approve him
        TLRPC.TL_message pinAnn = SpiderE2E.message(GROUP_V2, PEER_BOB, 98001, SpiderControl.announce(
                new SpiderControl.Identity(bob.asControlBundle(), bob.engine.deviceState().ed25519Priv,
                        new byte[32], new byte[0]),
                wireChatId, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pinAnn, GROUP_V2, PEER_BOB);
        SpiderAuto.approve(0, GROUP_V2, bob.key());

        SpiderV2Manager.rotateEpoch(0, SpiderE2E.ME, GROUP_V2, true, null);
        List<SpiderV2Engine.PendingEpochOutbox> mePkts = SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_V2);
        boolean bobGotMeEpoch = false;
        for (SpiderV2Engine.PendingEpochOutbox p : mePkts) {
            for (String pktWire : p.packets) {
                SpiderV2Engine.ControlResult kr = bob.engine.onKeysV2(wireChatId, pktWire, ANYBODY);
                if (kr.accepted) bobGotMeEpoch = true;
            }
        }
        SpiderV2Engine.RotateResult bobRot1 = bob.engine.rotateEpoch(wireChatId, true);
        for (String pktWire : bobRot1.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_V2, PEER_BOB, pktWire, SpiderE2E.now(), false, null);
        }
        if (bobRot1.ok && bobRot1.epochId != null) {
            confirmAll(bob.engine, wireChatId, bobRot1.epochId, bobRot1.packets);
        }
        SpiderV2Engine.EpochState bobEp1 = bob.engine.activeSendEpoch(wireChatId);
        SpiderE2E.check("B-2dev: fresh v2 chat established between ME and fictional Bob",
                SpiderV2Manager.isV2Chat(SpiderE2E.ME, GROUP_V2)
                        && SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_V2)
                        && bobEp1 != null && (bobGotMeEpoch || bobRot1.ok),
                "isV2=" + SpiderV2Manager.isV2Chat(SpiderE2E.ME, GROUP_V2));

        // Batch receive (Item 8): 5 messages in reverse order in one beginMessageBatch/endMessageBatch
        String[] batchWires = new String[5];
        for (int i = 0; i < 5; i++) {
            byte[] body = Spidergram.Body.pack(SpiderE2E.ME, "Пакетное v2 сообщение #" + i, new ArrayList<>(), null, null);
            batchWires[i] = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, body, false, false, true).wire;
        }
        int baseDate = SpiderE2E.now() - 120;
        TLRPC.TL_message[] batchMsgs = new TLRPC.TL_message[5];
        Spidergram.beginMessageBatch(0);
        try {
            int prev = Spidergram.pushAccount(0);
            try {
                for (int i = 4; i >= 0; i--) {
                    batchMsgs[i] = SpiderE2E.message(GROUP_V2, PEER_BOB, 98010 + i, batchWires[i], baseDate + i);
                    Spidergram.onMessage(batchMsgs[i]);
                }
            } finally {
                Spidergram.popAccount(prev);
            }
        } finally {
            Spidergram.endMessageBatch(0);
        }
        boolean allBatchOk = true;
        for (int i = 0; i < 5; i++) {
            if (!("Пакетное v2 сообщение #" + i).equals(batchMsgs[i].message)) allBatchOk = false;
        }
        SpiderE2E.check("B-Item8: reverse-order batch receive decrypts all 5 v2 messages atomically",
                allBatchOk && SpiderMarks.isEncrypted(0, GROUP_V2, 98010), batchMsgs[0].message);

        // Item 2: KEYS_V2 over backup channel (local relay 10.0.2.2:8099) with 2-hop epoch chaining (Telegram down)
        SpiderV2Engine.RotateResult bobRot2 = bob.engine.rotateEpoch(wireChatId, true);
        SpiderV2Engine.EpochState bobEp2 = bob.engine.activeSendEpoch(wireChatId);
        for (String pktWire : bobRot2.packets) {
            bob.postControlToRelay(bobEp1, pktWire);
        }
        confirmAll(bob.engine, wireChatId, bobRot2.epochId, bobRot2.packets);

        SpiderV2Engine.RotateResult bobRot3 = bob.engine.rotateEpoch(wireChatId, true);
        SpiderV2Engine.EpochState bobEp3 = bob.engine.activeSendEpoch(wireChatId);
        for (String pktWire : bobRot3.packets) {
            bob.postControlToRelay(bobEp2, pktWire);
        }
        confirmAll(bob.engine, wireChatId, bobRot3.epochId, bobRot3.packets);

        SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_V2);
        byte[] e3Body = Spidergram.Body.pack(SpiderE2E.ME, "Через цепочку эпох в запасном канале", new ArrayList<>(), null, null);
        String e3Wire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, e3Body, false, false, true).wire;
        TLRPC.Message e3Msg = SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98050, e3Wire, SpiderE2E.now());
        SpiderE2E.check("B-Item2: KEYS_V2 chain-hops E1->E2->E3 via backup channel without Telegram",
                "Через цепочку эпох в запасном канале".equals(e3Msg.message), e3Msg.message);

        // Item 3: UNKNOWN_EPOCH arrives first -> waits -> KEYS_V2 placed on relay -> auto-decrypts into archive
        SpiderV2Engine.RotateResult bobRot4 = bob.engine.rotateEpoch(wireChatId, true);
        // Mark E4 confirmed on Bob (as if Bob sent KEYS_V2(E4), but ME hasn't received it yet!) so Bob sends in E4!
        confirmAll(bob.engine, wireChatId, bobRot4.epochId, bobRot4.packets);
        byte[] e4Body = Spidergram.Body.pack(SpiderE2E.ME, "Открылось само после прихода ключа E4", new ArrayList<>(), null, null);
        String e4Wire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, e4Body, false, false, true).wire;
        TLRPC.Message waitingMsg = SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98100, e4Wire, SpiderE2E.now());
        SpiderE2E.check("B-Item3: unknown epoch initially shows waiting placeholder",
                SpiderStrings.V2_WAITING_KEY.equals(waitingMsg.message), waitingMsg.message);
        for (String pktWire : bobRot4.packets) {
            bob.postControlToRelay(bobEp3, pktWire);
        }
        SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_V2);
        SpiderE2E.await("B-Item3: pending unknown-epoch wire auto-decrypts into archive on key arrival", 10000, () -> {
            SpiderArchiveCodec.Record r = SpiderArchive.get(SpiderE2E.ME, SpiderRelayCodec.wireIdBytes(e4Wire));
            if (r == null || r.body == null) return false;
            Spidergram.Body b = Spidergram.Body.unpack(r.body);
            return b != null && "Открылось само после прихода ключа E4".equals(b.text);
        }, () -> "pending not yet decrypted");

        // Item 4: Retry / resend reuses identical wire without advancing sendChain
        TLRPC.InputPeer gPeer = MessagesController.getInstance(0).getInputPeer(GROUP_V2);
        int sendIdxBefore = SpiderV2Manager.activeSendIndexForTest(SpiderE2E.ME, GROUP_V2);
        TLRPC.TL_messages_sendMessage req1 = new TLRPC.TL_messages_sendMessage();
        req1.peer = gPeer;
        req1.random_id = 555001122L;
        req1.message = "Идемпотентный повтор отправки";
        Runnable undo1 = Spidergram.beforeWire(req1, 0);
        String wire1 = req1.message;
        if (undo1 != null) undo1.run();
        int sendIdxAfter1 = SpiderV2Manager.activeSendIndexForTest(SpiderE2E.ME, GROUP_V2);

        TLRPC.TL_messages_sendMessage req2 = new TLRPC.TL_messages_sendMessage();
        req2.peer = gPeer;
        req2.random_id = 555001122L;
        req2.message = "Идемпотентный повтор отправки";
        Runnable undo2 = Spidergram.beforeWire(req2, 0);
        String wire2 = req2.message;
        if (undo2 != null) undo2.run();
        int sendIdxAfter2 = SpiderV2Manager.activeSendIndexForTest(SpiderE2E.ME, GROUP_V2);
        notifySent(GROUP_V2, 98150, 555001122L, "Идемпотентный повтор отправки");
        SpiderE2E.check("B-Item4: resend reuses identical wire and does not advance sendChain",
                wire1 != null && wire1.equals(wire2) && sendIdxAfter1 == sendIdxBefore + 1 && sendIdxAfter2 == sendIdxAfter1,
                "idx=" + sendIdxBefore + "->" + sendIdxAfter1 + "->" + sendIdxAfter2);

        // Item 5: Edit arriving BEFORE original leaves 1 record with edited text
        byte[] origBody = Spidergram.Body.pack(SpiderE2E.ME, "Старый оригинал", new ArrayList<>(), null, null);
        String origWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, origBody, false, false, true).wire;
        byte[] editBody = Spidergram.Body.pack(SpiderE2E.ME, "Свежая правка раньше оригинала", new ArrayList<>(), null, null);
        String editWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, editBody, false, false, true).wire;
        int tOrig = SpiderE2E.now() - 20;
        int tEdit = tOrig + 15;
        SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98200, editWire, tOrig, tEdit);
        SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98200, origWire, tOrig, 0);
        SpiderArchive.flushBatchSync(SpiderE2E.ME);
        List<SpiderArchiveCodec.Record> allGroupRecs = SpiderArchive.exportForDialog(SpiderE2E.ME, GROUP_V2, 0);
        int countFor98200 = 0;
        String textFor98200 = null;
        for (SpiderArchiveCodec.Record r : allGroupRecs) {
            if (r.msgId == 98200) {
                countFor98200++;
                Spidergram.Body b = Spidergram.Body.unpack(r.body);
                textFor98200 = b == null ? null : b.text;
            }
        }
        SpiderE2E.check("B-Item5: edit arriving before original keeps 1 record with edited text",
                countFor98200 == 1 && "Свежая правка раньше оригинала".equals(textFor98200),
                "count=" + countFor98200 + " text=" + textFor98200);

        // Subsystems (§7): SERVICE_V2 draft & call (run BEFORE Item 7 clock-skew test!)
        String draftWire = SpiderV2Manager.sealDraft(SpiderE2E.ME, GROUP_V2, "Секретный черновик v2".getBytes(StandardCharsets.UTF_8));
        byte[] openedDraft = draftWire == null ? null : SpiderV2Manager.openDraft(SpiderE2E.ME, draftWire);
        String callWire = SpiderV2Manager.sealCallMessage(SpiderE2E.ME, GROUP_V2, 12345L, SpiderE2E.ME, "Привет в звонке".getBytes(StandardCharsets.UTF_8));
        byte[] openedCall = callWire == null ? null : SpiderV2Manager.openCallMessage(SpiderE2E.ME, GROUP_V2, 12345L, SpiderE2E.ME, callWire);
        SpiderE2E.check("B-§7: SERVICE_V2 draft and call message roundtrip",
                openedDraft != null && "Секретный черновик v2".equals(new String(openedDraft, StandardCharsets.UTF_8))
                        && openedCall != null && "Привет в звонке".equals(new String(openedCall, StandardCharsets.UTF_8)),
                "draft=" + (draftWire != null) + "/" + (openedDraft != null) + " call=" + (callWire != null) + "/" + (openedCall != null));

        // Item 7: Server clock guard (without fresh server time, neither markSynced nor partial maintenance runs)
        SpiderV2Manager.setTestBlockServerTimeForTest(true);
        SpiderV2Manager.setTestFreshServerTime(false);
        SpiderV2Manager.setTestClockOffsetSeconds(40L * 86400L);
        int pkBeforeClockTest = SpiderV2Manager.deviceState(SpiderE2E.ME).preKeys.size();
        int curPkBeforeClockTest = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
        try {
            SpiderV2Manager.onTelegramSynced(0);
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            SpiderE2E.sleep(300);
        } finally {
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderV2Manager.setTestFreshServerTime(true);
            SpiderV2Manager.setTestBlockServerTimeForTest(false);
        }
        int pkAfterClockTest = SpiderV2Manager.deviceState(SpiderE2E.ME).preKeys.size();
        int curPkAfterClockTest = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
        SpiderE2E.check("B-Item7: unverified clock jump does not rotate or prune pre-keys",
                pkAfterClockTest == pkBeforeClockTest && curPkAfterClockTest == curPkBeforeClockTest,
                "count=" + pkBeforeClockTest + "->" + pkAfterClockTest + " cur=" + curPkBeforeClockTest + "->" + curPkAfterClockTest);

        // Item 8: Concurrency (8 threads simultaneously sending through single per-account engine)
        CountDownLatch concLatch = new CountDownLatch(8);
        AtomicInteger concErrs = new AtomicInteger(0);
        for (int t = 0; t < 8; t++) {
            final int tid = t;
            new Thread(() -> {
                try {
                    for (int k = 0; k < 5; k++) {
                        TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                        r.peer = gPeer;
                        r.random_id = 660000L + tid * 100L + k;
                        r.message = "Параллельно " + tid + "-" + k;
                        Runnable u = Spidergram.beforeWire(r, 0);
                        if (u != null) u.run();
                        notifySent(GROUP_V2, 98600 + tid * 10 + k, r.random_id, "Параллельно " + tid + "-" + k);
                    }
                } catch (Throwable e) {
                    concErrs.incrementAndGet();
                } finally {
                    concLatch.countDown();
                }
            }).start();
        }
        boolean concDone = concLatch.await(30, TimeUnit.SECONDS);
        SpiderE2E.check("B-Item8: 8 concurrent threads send through single per-account engine cleanly",
                concDone && concErrs.get() == 0, "done=" + concDone + " errs=" + concErrs.get());

        // Item 9: Hidden places after v2 key erasure (re-open from archive, search dialog list, SpiderPush)
        byte[] hiddenBody = Spidergram.Body.pack(SpiderE2E.ME, "Текст после стирания ключа v2", new ArrayList<>(), null, null);
        String hiddenWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, hiddenBody, false, false, true).wire;
        TLRPC.Message hiddenFirst = SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98250, hiddenWire, SpiderE2E.now());
        TLRPC.Message hiddenSecond = SpiderE2E.fromTelegram(0, GROUP_V2, PEER_BOB, 98250, hiddenWire, SpiderE2E.now());
        TLRPC.TL_message rawCipherMsg = SpiderE2E.message(GROUP_V2, PEER_BOB, 98251, hiddenWire, SpiderE2E.now());
        MessageObject rawMo = new MessageObject(0, rawCipherMsg, false, false);
        String pushText = SpiderPush.textOf(rawMo);
        boolean v2InAllEncrypted = false;
        for (SpiderKeys.ChatRef ref : SpiderKeys.allEncryptedDialogs()) {
            if (ref.ownerUid == SpiderE2E.ME && ref.dialogId == GROUP_V2) {
                v2InAllEncrypted = true;
                break;
            }
        }
        SpiderE2E.check("B-Item9: archive serves reopened/reply/pinned, search includes v2 chat, push hides ciphertext",
                "Текст после стирания ключа v2".equals(hiddenFirst.message)
                        && "Текст после стирания ключа v2".equals(hiddenSecond.message)
                        && pushText != null && !pushText.equals(hiddenWire)
                        && pushText.contains("Шифрованное сообщение")
                        && v2InAllEncrypted,
                "first=" + hiddenFirst.message + " second=" + hiddenSecond.message + " push=" + pushText + " inAll=" + v2InAllEncrypted);

        // Subsystems (§7): view-once, CONTEXT_FORWARD

        byte[] voBody = Spidergram.Body.pack(SpiderE2E.ME, "Исчезающий секрет", new ArrayList<>(), null, null);
        String voWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, voBody, false, true, true).wire;
        TLRPC.TL_message voRaw1 = SpiderE2E.message(GROUP_V2, PEER_BOB, 98300, voWire, SpiderE2E.now());
        voRaw1.media = new TLRPC.TL_messageMediaPhoto();
        voRaw1.media.ttl_seconds = 10;
        int prevAcc = Spidergram.pushAccount(0);
        try { Spidergram.onMessage(voRaw1); } finally { Spidergram.popAccount(prevAcc); }
        TLRPC.TL_message voRaw2 = SpiderE2E.message(GROUP_V2, PEER_BOB, 98300, voWire, SpiderE2E.now());
        voRaw2.media = new TLRPC.TL_messageMediaPhoto();
        voRaw2.media.ttl_seconds = 10;
        prevAcc = Spidergram.pushAccount(0);
        try { Spidergram.onMessage(voRaw2); } finally { Spidergram.popAccount(prevAcc); }
        SpiderV2Manager.consumeViewOnce(0, GROUP_V2, 98300);
        TLRPC.TL_message voRaw3 = SpiderE2E.message(GROUP_V2, PEER_BOB, 98300, voWire, SpiderE2E.now());
        voRaw3.media = new TLRPC.TL_messageMediaPhoto();
        voRaw3.media.ttl_seconds = 10;
        prevAcc = Spidergram.pushAccount(0);
        try { Spidergram.onMessage(voRaw3); } finally { Spidergram.popAccount(prevAcc); }
        SpiderE2E.check("B-§7: view-once opens before view, never archived, erased on consumeViewOnce",
                "Исчезающий секрет".equals(voRaw1.message)
                        && "Исчезающий секрет".equals(voRaw2.message)
                        && SpiderStrings.V2_UNAVAILABLE.equals(voRaw3.message)
                        && SpiderArchive.get(SpiderE2E.ME, SpiderRelayCodec.wireIdBytes(voWire)) == null,
                "r1=" + voRaw1.message + " r3=" + voRaw3.message);

        byte[] fwdBody = Spidergram.Body.pack(SpiderE2E.ME, "Пересланное из v2", new ArrayList<>(), null, null);
        String fwdWire = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_FORWARD, fwdBody, false, false, true).wire;
        SpiderV2Manager.ForwardedOpenResult fwdRes = SpiderV2Manager.openForwardedV2(
                SpiderE2E.ME, fwdWire, SpiderE2E.PEER, PEER_BOB, 98310, SpiderE2E.now(), false, 0);
        SpiderE2E.check("B-§7: CONTEXT_FORWARD v2 message opens across chats",
                fwdRes != null && fwdRes.sourceDialogId == GROUP_V2 && fwdRes.result.body != null
                        && "Пересланное из v2".equals(Spidergram.Body.unpack(fwdRes.result.body).text), null);

        // B4: Unsent message lock matches actual send path even after toggling topic lock!
        long b4Rand1 = 777111221L;
        long b4Rand2 = 777111222L;
        TLRPC.TL_message unsent1 = SpiderE2E.message(GROUP_V2, SpiderE2E.ME, -5001, "Неотправленное 1", SpiderE2E.now());
        unsent1.out = true;
        unsent1.random_id = b4Rand1;
        MessageObject mo1 = new MessageObject(0, unsent1, false, false);
        SpiderMarks.noteOutgoingEncryption(SpiderE2E.ME, b4Rand1, true);
        SpiderKeys.setTopicPlain(0, GROUP_V2, 0L, true);
        boolean b4Ui1 = SpidergramUi.wasEncrypted(mo1);
        TLRPC.TL_messages_sendMessage b4Req1 = new TLRPC.TL_messages_sendMessage();
        b4Req1.peer = gPeer;
        b4Req1.random_id = b4Rand1;
        b4Req1.message = "Неотправленное 1";
        Runnable b4Undo1 = Spidergram.beforeWire(b4Req1, 0);
        boolean b4WireEnc1 = SpiderCodec.looksEncrypted(b4Req1.message);
        if (b4Undo1 != null) b4Undo1.run();
        notifySent(GROUP_V2, 98320, b4Rand1, "Неотправленное 1");

        TLRPC.TL_message unsent2 = SpiderE2E.message(GROUP_V2, SpiderE2E.ME, -5002, "Неотправленное 2", SpiderE2E.now());
        unsent2.out = true;
        unsent2.random_id = b4Rand2;
        MessageObject mo2 = new MessageObject(0, unsent2, false, false);
        SpiderMarks.noteOutgoingEncryption(SpiderE2E.ME, b4Rand2, false);
        SpiderKeys.setTopicPlain(0, GROUP_V2, 0L, false);
        boolean b4Ui2 = SpidergramUi.wasEncrypted(mo2);
        TLRPC.TL_messages_sendMessage b4Req2 = new TLRPC.TL_messages_sendMessage();
        b4Req2.peer = gPeer;
        b4Req2.random_id = b4Rand2;
        b4Req2.message = "Неотправленное 2";
        Runnable b4Undo2 = Spidergram.beforeWire(b4Req2, 0);
        boolean b4WireEnc2 = SpiderCodec.looksEncrypted(b4Req2.message);
        if (b4Undo2 != null) b4Undo2.run();
        SpiderE2E.check("B-B4: unsent message lock matches actual wire encryption in both directions",
                b4Ui1 && b4WireEnc1 && !b4Ui2 && !b4WireEnc2,
                "ui1=" + b4Ui1 + " w1=" + b4WireEnc1 + " ui2=" + b4Ui2 + " w2=" + b4WireEnc2);

        // Admin explicit 30-day group history transfer (signed vs unsigned vs forged vs view-once)
        SpiderArchiveCodec.Record unsignedRec = new SpiderArchiveCodec.Record();
        unsignedRec.wireId = new byte[16];
        Arrays.fill(unsignedRec.wireId, (byte) 0x7E);
        unsignedRec.dialogId = GROUP_V2;
        unsignedRec.msgId = 98340;
        unsignedRec.senderId = PEER_BOB;
        unsignedRec.date = SpiderE2E.now() - 30;
        unsignedRec.body = Spidergram.Body.pack(SpiderE2E.ME, "Старое без подписи v1", new ArrayList<>(), null, null);
        unsignedRec.v2Auth = null;
        SpiderArchive.putSync(SpiderE2E.ME, unsignedRec);

        byte[] adminPkt = SpiderAuto.buildAdminHistoryTransfer(0, GROUP_V2, bob.key());
        SpiderV2Engine.PreKeyMeta meCurPk = meDs.preKeys.get(meDs.currentPreKeyId);
        SpiderControl.Bundle meBundle = new SpiderControl.Bundle(
                SpiderE2E.ME, meDs.deviceId, meDs.ed25519Pub.clone(),
                meCurPk.x25519Pub.clone(), meCurPk.mlkemPub.clone());
        SpiderV2Engine.PreKeyMeta bobPk = bob.engine.currentPreKeyMeta();
        byte[] bobPkBlob = bob.storage.loadPreKey(bobPk.preKeyId);
        SpiderV2Codec.PreKeySecret bobPkSec = SpiderV2Engine.decodePreKeySecret(bobPkBlob, bobPk.preKeyId, bobPk.x25519Pub, bobPk.mlkemPub);
        SpiderControl.Identity bobTransferId = new SpiderControl.Identity(
                bob.asControlBundle(), bob.engine.deviceState().ed25519Priv, bobPkSec.x25519Priv, bobPkSec.mlkemPriv);
        SpiderHistoryTransfer.OpenedTransfer openedAdmin = adminPkt == null ? null
                : SpiderHistoryTransfer.open(adminPkt, bobTransferId, meBundle);
        boolean hasSignedVerified = false;
        boolean hasUnsigned = false;
        boolean hasViewOnce = false;
        boolean forgedRejected = false;
        if (openedAdmin != null) {
            for (SpiderArchiveCodec.Record r : openedAdmin.records) {
                Spidergram.Body b = Spidergram.Body.unpack(r.body);
                String t = b == null ? "" : b.text;
                if ("Исчезающий секрет".equals(t)) hasViewOnce = true;
                if (r.msgId == 98340 && (r.v2Auth == null || r.v2Auth.length == 0)) {
                    hasUnsigned = true;
                }
                if (r.v2Auth != null && r.v2Auth.length > 0 && r.senderId == PEER_BOB) {
                    SpiderV2Codec.V2AuthVerifyResult vr = bob.engine.verifyImportedAuth(wireChatId, r.senderId, r.body, r.isMedia(), r.v2Auth);
                    if (vr.status == SpiderV2Codec.V2AuthVerifyStatus.VERIFIED_PINNED) {
                        hasSignedVerified = true;
                    }
                    byte[] tampered = r.body.clone();
                    tampered[tampered.length - 1] ^= 0x01;
                    SpiderV2Codec.V2AuthVerifyResult vrBad = bob.engine.verifyImportedAuth(wireChatId, r.senderId, tampered, r.isMedia(), r.v2Auth);
                    if (vrBad.status == SpiderV2Codec.V2AuthVerifyStatus.INVALID) {
                        forgedRejected = true;
                    }
                }
            }
        }
        String auditLine = String.format(SpiderStrings.ADMIN_HISTORY_LINE, "Дима Тестов", "Боб Тестов", SpiderV2Manager.safetyCode16(bob.ed25519Pub()));
        SpiderE2E.check("B-Admin30d: signed verifies, unsigned flagged, forged rejected, view-once excluded, audit line formatted",
                openedAdmin != null && openedAdmin.kind == SpiderHistoryTransfer.KIND_ADMIN_GROUP
                        && hasSignedVerified && hasUnsigned && !hasViewOnce && forgedRejected
                        && auditLine.contains("Дима Тестов") && auditLine.contains("Боб Тестов"),
                "signed=" + hasSignedVerified + " unsig=" + hasUnsigned + " vo=" + hasViewOnce + " forgedRej=" + forgedRejected);

        return bob;
    }

    // ---- Step 4: Phone "off" 35 days ------------------------------------------------------------

    private static void testOffline35Days() throws Exception {
        SpiderE2E.log("== B-Step4: phone offline 35 days");
        registerGroupInApp(GROUP_OFFLINE_ID, "Тест 35 дней офлайн", PEER_CAROL, "Кэрол", "Отпуск");
        SpiderAuto.enable(0, GROUP_OFFLINE);
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_OFFLINE);

        FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, 90022L);
        carol.storage.backfillComplete.add(wireChatId);
        carol.engine.initFreshV2Chat(wireChatId, false);

        String meAnnDay0 = SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_OFFLINE);
        int preKeyDay0 = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
        hear(carol.engine, wireChatId, meAnnDay0);
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_OFFLINE, PEER_CAROL, carol.announceWire(wireChatId, false), SpiderE2E.now(), false, null);
        // Pin & approve Carol so ME trusts Carol's KEYS_V2 when waking up after 35 days!
        TLRPC.TL_message pinCarol = SpiderE2E.message(GROUP_OFFLINE, PEER_CAROL, 98390, SpiderControl.announce(
                new SpiderControl.Identity(carol.asControlBundle(), carol.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                wireChatId, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pinCarol, GROUP_OFFLINE, PEER_CAROL);
        SpiderAuto.approve(0, GROUP_OFFLINE, carol.key());

        long day0 = SpiderV2Manager.serverNowSeconds(0);
        carol.clockOverrideSec = day0 + 25L * 86400L;
        SpiderV2Engine.RotateResult carolRot = carol.engine.rotateEpoch(wireChatId, true);
        confirmAll(carol.engine, wireChatId, carolRot.epochId, carolRot.packets);
        byte[] body35 = Spidergram.Body.pack(SpiderE2E.ME, "Сообщение после 35 дней отпуска", new ArrayList<>(), null, null);
        String wire35 = carol.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, body35, false, false, true).wire;

        SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
        SpiderV2Manager.setTestClockOffsetSeconds(35L * 86400L);
        SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
        SpiderE2E.sleep(300);
        boolean preKeyAliveBeforeKeys = SpiderV2Manager.storeFor(SpiderE2E.ME).loadPreKey(preKeyDay0) != null;

        for (String pktWire : carolRot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_OFFLINE, PEER_CAROL, pktWire, (int) (day0 + 25L * 86400L), false, null);
        }
        TLRPC.Message opened35 = SpiderE2E.fromTelegram(0, GROUP_OFFLINE, PEER_CAROL, 98400, wire35, (int) (day0 + 25L * 86400L));

        SpiderV2Manager.completeTelegramSyncForTest(0);
        SpiderE2E.await("B-35days: pre-key rotates and lastSyncedAt advances once full sync completes", 8000,
                () -> SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId > preKeyDay0
                        && SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt >= day0 + 34L * 86400L,
                () -> "pk=" + SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId
                        + " lastSync=" + SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt);
        int preKeyAfterWake = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
        long syncedAfterWake = SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt;

        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        SpiderE2E.check("B-35days: pre-key kept until sync finishes, 35-day old KEYS_V2 opens message, then rotates",
                preKeyAliveBeforeKeys
                        && "Сообщение после 35 дней отпуска".equals(opened35.message)
                        && preKeyAfterWake > preKeyDay0
                        && syncedAfterWake >= day0 + 34L * 86400L,
                "alive=" + preKeyAliveBeforeKeys + " text=" + opened35.message + " pk=" + preKeyDay0 + "->" + preKeyAfterWake);
    }

    // ---- Regression checks 1-5 (send guard, deep catchup, error handling, sync reset, per-packet confirm) ----

    private static boolean isBlocked(RunnableThrows action) {
        try {
            action.run();
            return false;
        } catch (Spidergram.Blocked e) {
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private interface RunnableThrows {
        void run() throws Exception;
    }

    /** Check 1: v2 chat with 0 epochs and lingering v1 keys never sends plaintext on any path; recovers epoch after restart. */
    private static void testV2NoEpochSendGuardAndRecovery(FictionalV2Peer bob) throws Exception {
        SpiderE2E.log("== B-Check1: v2 chat with no epoch + lingering v1 keys blocks all send paths and recovers epoch");
        registerGroupInApp(GROUP_GUARD_ID, "Проверка отправки v2", PEER_BOB, "Боб", "Тестов");
        try {
            SpiderAuto.enable(0, GROUP_GUARD);
            SpiderKeys.generate(SpiderE2E.ME, GROUP_GUARD);
            // Put chat on v2 with 0 epochs (and no peer pre-key yet so 1a..1k stay strictly keyless)
            SpiderV2Manager.seedV2WithoutEpochsForTest(SpiderE2E.ME, GROUP_GUARD,
                    bob.uid, bob.deviceId(), bob.ed25519Pub(), null, null);
            TLRPC.InputPeer gPeer = MessagesController.getInstance(0).getInputPeer(GROUP_GUARD);

            // 1a. Plain text message (no recorded flag)
            boolean textBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                r.peer = gPeer;
                r.random_id = 910001L;
                r.message = "Не должно уйти открыто 1";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });

            // 1b. Text message with B4 recorded==true (even if topic lock later toggled!)
            long recRand = 910002L;
            SpiderMarks.noteOutgoingEncryption(SpiderE2E.ME, recRand, true);
            boolean recordedBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                r.peer = gPeer;
                r.random_id = recRand;
                r.message = "Не должно уйти открыто B4";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });
            SpiderMarks.clearOutgoingEncryption(SpiderE2E.ME, recRand);

            // 1c. Scheduled message
            boolean schedBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                r.peer = gPeer;
                r.random_id = 910003L;
                r.schedule_date = SpiderE2E.now() + 3600;
                r.message = "Отложенное без эпохи";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });

            // 1d. Quick-reply from notification (bypasses UI ask, carries reply_to)
            boolean notifReplyBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                r.peer = gPeer;
                r.random_id = 910004L;
                TLRPC.TL_inputReplyToMessage rep = new TLRPC.TL_inputReplyToMessage();
                rep.reply_to_msg_id = 1;
                r.reply_to = rep;
                r.message = "Ответ из уведомления";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });

            // 1e. Media & uploadMedia
            boolean mediaBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendMedia r = new TLRPC.TL_messages_sendMedia();
                r.peer = gPeer;
                r.random_id = 910005L;
                r.media = new TLRPC.TL_inputMediaContact();
                r.media.phone_number = "+10000000000";
                r.media.first_name = "Test";
                r.message = "Контакт без эпохи";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });
            boolean uploadBlocked = isBlocked(() -> {
                TLRPC.TL_messages_uploadMedia r = new TLRPC.TL_messages_uploadMedia();
                r.peer = gPeer;
                r.media = new TLRPC.TL_inputMediaUploadedPhoto();
                r.media.file = new TLRPC.TL_inputFile();
                r.media.file.id = 9100055L;
                r.media.file.name = "plain.jpg";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });

            // 1f. Album (sendMultiMedia)
            long albRand = 910006L;
            SpiderMarks.noteOutgoingEncryption(SpiderE2E.ME, albRand, true);
            boolean albumBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendMultiMedia r = new TLRPC.TL_messages_sendMultiMedia();
                r.peer = gPeer;
                TLRPC.TL_inputSingleMedia s1 = new TLRPC.TL_inputSingleMedia();
                s1.random_id = albRand;
                s1.message = "Подпись альбома";
                s1.media = new TLRPC.TL_inputMediaUploadedPhoto();
                r.multi_media.add(s1);
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });
            SpiderMarks.clearOutgoingEncryption(SpiderE2E.ME, albRand);

            // 1g. Edit message (must NOT leak plaintext AND must NOT downgrade to v1!)
            boolean editBlocked = isBlocked(() -> {
                TLRPC.TL_messages_editMessage r = new TLRPC.TL_messages_editMessage();
                r.peer = gPeer;
                r.id = 10;
                r.flags |= 2048;
                r.message = "Правка без эпохи";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });

            // 1h. Inline, ephemeral, quick_reply, poll answer, todo
            boolean inlineBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendInlineBotResult r = new TLRPC.TL_messages_sendInlineBotResult();
                r.peer = gPeer;
                r.random_id = 910007L;
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });
            boolean quickReplyBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendQuickReplyMessages r = new TLRPC.TL_messages_sendQuickReplyMessages();
                r.peer = gPeer;
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });
            boolean ephemeralBlocked = isBlocked(() -> {
                TL_ephemeral.TL_sendMessage r = new TL_ephemeral.TL_sendMessage();
                r.peer = gPeer;
                r.random_id = 910008L;
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });

            // 1i. Draft: must clear message to "" (never send plaintext draft!)
            TLRPC.TL_messages_saveDraft draftReq = new TLRPC.TL_messages_saveDraft();
            draftReq.peer = gPeer;
            draftReq.message = "Секретный черновик без эпохи";
            boolean draftSafe = false;
            try {
                Runnable du = Spidergram.beforeWire(draftReq, 0);
                draftSafe = "".equals(draftReq.message);
                if (du != null) du.run();
            } catch (Spidergram.Blocked e) {
                draftSafe = true;
            }

            // 1j. Voice chat (SpiderCalls.seal): must return non-null empty list (blocked), NOT null (plain)!
            TLRPC.TL_textWithEntities callText = new TLRPC.TL_textWithEntities();
            callText.text = "Сообщение в звонке без эпохи";
            ArrayList<TLRPC.TL_textWithEntities> callOut = SpiderCalls.seal(0, GROUP_GUARD, 5555L, SpiderE2E.ME, callText, 128);
            boolean callBlocked = callOut != null && callOut.isEmpty();

            // 1k. Relay draft: must return null (not plaintext)
            TLRPC.TL_messages_sendMessage relReq = new TLRPC.TL_messages_sendMessage();
            relReq.peer = gPeer;
            relReq.random_id = 910009L;
            relReq.message = "Текст для релея без эпохи";
            boolean relaySafe = Spidergram.draftForRelay(0, relReq) == null;

            SpiderE2E.check("B-Check1: all send paths block when v2 chat has 0 epochs and lingering v1 keys",
                    textBlocked && recordedBlocked && schedBlocked && notifReplyBlocked
                            && mediaBlocked && uploadBlocked && albumBlocked && editBlocked
                            && inlineBlocked && quickReplyBlocked && ephemeralBlocked
                            && draftSafe && callBlocked && relaySafe,
                    "txt=" + textBlocked + " rec=" + recordedBlocked + " sch=" + schedBlocked
                            + " ntf=" + notifReplyBlocked + " med=" + mediaBlocked + " upl=" + uploadBlocked
                            + " alb=" + albumBlocked + " edt=" + editBlocked + " inl=" + inlineBlocked
                            + " qr=" + quickReplyBlocked + " eph=" + ephemeralBlocked
                            + " drf=" + draftSafe + " call=" + callBlocked + " rel=" + relaySafe);

            // 1l. Simulated restart recovery: once trusted v2 peer has pre-key, restart + open auto-creates epoch #1
            SpiderV2Manager.seedV2WithoutEpochsForTest(SpiderE2E.ME, GROUP_GUARD,
                    bob.uid, bob.deviceId(), bob.ed25519Pub(), bob.asControlBundle().x25519, bob.asControlBundle().mlkem);
            SpiderV2Manager.dropRuntimeInMemoryForTest(SpiderE2E.ME);
            SpiderV2Manager.onChatOpened(0, SpiderE2E.ME, GROUP_GUARD);
            SpiderE2E.await("B-Check1: v2 chat with 0 epochs auto-creates epoch #1 after restart", 6000,
                    () -> SpiderV2Manager.hasLiveV2Epochs(SpiderE2E.ME, GROUP_GUARD),
                    () -> "hasLiveV2Epochs=" + SpiderV2Manager.hasLiveV2Epochs(SpiderE2E.ME, GROUP_GUARD));
        } finally {
            SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, GROUP_GUARD);
            SpiderAuto.disable(0, GROUP_GUARD);
            SpiderKeys.removeAll(SpiderE2E.ME, GROUP_GUARD);
        }
    }

    /** Check 2: real catchupNextDialog pages 300 messages back to sinceUnix; unknown-epoch search uses message date. */
    private static void testCatchupDepth300AndUnknownSearchByDate() throws Exception {
        SpiderE2E.log("== B-Check2: real catchup pagination across 300 messages + date-anchored unknown-epoch search");
        registerGroupInApp(GROUP_CATCHUP_ID, "Догрузка 300 сообщений", PEER_CAROL, "Кэрол", "Архив");
        try {
            SpiderAuto.enable(0, GROUP_CATCHUP);
            long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_CATCHUP);
            FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, 90201L);
            carol.storage.backfillComplete.add(wireChatId);
            carol.engine.initFreshV2Chat(wireChatId, false);

            long day0 = SpiderV2Manager.serverNowSeconds(0);
            SpiderV2Engine.DeviceState ds0 = SpiderV2Manager.deviceState(SpiderE2E.ME);
            int pkDay0 = ds0.currentPreKeyId;
            SpiderV2Engine.PreKeyMeta pkMeta0 = ds0.preKeys.get(pkDay0);
            long pkCreated0 = pkMeta0 != null ? pkMeta0.createdAt : day0;
            // Ensure wake time is >= 35d after BOTH day0 and pkCreated0 (previous B-35days rotated at +35d)
            long wakeOffsetSec = Math.max(35L * 86400L, (pkCreated0 - day0) + 35L * 86400L);
            hear(carol.engine, wireChatId, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_CATCHUP));
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_CATCHUP, PEER_CAROL, carol.announceWire(wireChatId, false), (int) day0, false, null);
            TLRPC.TL_message pinCarol = SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, 50001, SpiderControl.announce(
                    new SpiderControl.Identity(carol.asControlBundle(), carol.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                    wireChatId, (int) day0), (int) day0);
            SpiderAuto.onControl(SpiderE2E.ME, pinCarol, GROUP_CATCHUP, PEER_CAROL);
            SpiderAuto.approve(0, GROUP_CATCHUP, carol.key());

            // Carol rotates on day0 + 5d; KEYS_V2 sits at depth 300 (oldest of 300 messages!), encrypted msg at top (#300)
            carol.clockOverrideSec = day0 + 5L * 86400L;
            SpiderV2Engine.RotateResult deepRot = carol.engine.rotateEpoch(wireChatId, true);
            confirmAll(carol.engine, wireChatId, deepRot.epochId, deepRot.packets);
            byte[] deepBody = Spidergram.Body.pack(SpiderE2E.ME, "Открылось на глубине 300 сообщений", new ArrayList<>(), null, null);
            String deepMsgWire = carol.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, deepBody, false, false, true).wire;

            List<TLRPC.Message> hist300 = new ArrayList<>(305);
            int curId = 1000;
            for (String pkt : deepRot.packets) {
                hist300.add(SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, curId++, pkt, (int) (day0 + 5L * 86400L)));
            }
            for (int i = 1; i <= 298; i++) {
                hist300.add(SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, curId++, "Обычный флуд #" + i,
                        (int) (day0 + 5L * 86400L + i * 3600L)));
            }
            int topMsgId = curId++;
            hist300.add(SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, topMsgId, deepMsgWire, (int) (day0 + 25L * 86400L)));

            resetMockTelegram();
            mockHistoryByDialog.put(GROUP_CATCHUP, hist300);
            mockHistoryActive = true;
            SpiderE2E.connected = true;

            SpiderV2Manager.setLastSyncedAtForTest(SpiderE2E.ME, day0);
            SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
            SpiderV2Manager.setTestClockOffsetSeconds(wakeOffsetSec);
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            // Exercise the REAL onTelegramSynced -> runTelegramControlCatchup -> catchupNextDialog!
            SpiderV2Manager.onTelegramSynced(0);

            SpiderE2E.await("B-Check2: real catchup completes 6+ pages and advances lastSyncedAt", 15000,
                    () -> SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                            && SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt >= day0 + wakeOffsetSec - 86400L,
                    () -> "tgSynced=" + SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                            + " calls=" + (mockHistoryCallsByDialog.get(GROUP_CATCHUP) == null ? 0 : mockHistoryCallsByDialog.get(GROUP_CATCHUP).get()));

            int catchupCalls = mockHistoryCallsByDialog.get(GROUP_CATCHUP) == null ? 0 : mockHistoryCallsByDialog.get(GROUP_CATCHUP).get();
            boolean deepEpochInstalled = SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_CATCHUP, deepRot.epochId);
            TLRPC.Message openedDeep = SpiderE2E.fromTelegram(0, GROUP_CATCHUP, PEER_CAROL, topMsgId, deepMsgWire, (int) (day0 + 25L * 86400L));
            int pkAfter = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;

            SpiderE2E.check("B-Check2: real catchupNextDialog fetched 6+ pages to depth 300, installed KEYS_V2, opened msg",
                    catchupCalls >= 6 && deepEpochInstalled
                            && "Открылось на глубине 300 сообщений".equals(openedDeep.message)
                            && pkAfter > pkDay0,
                    "calls=" + catchupCalls + " ep=" + deepEpochInstalled + " text=" + openedDeep.message + " pk=" + pkDay0 + "->" + pkAfter);

            // Part 2b: searchEpochKeyBeforeAsking searches around message date (KEYS_V2 at depth 151 from tip!)
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            long nowNow = SpiderV2Manager.serverNowSeconds(0);
            // Make Carol know our latest pre-key so her KEYS_V2 unwraps cleanly
            carol.clockOverrideSec = nowNow - 10L * 86400L;
            hear(carol.engine, wireChatId, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_CATCHUP));
            SpiderV2Engine.RotateResult midRot = carol.engine.rotateEpoch(wireChatId, true);
            confirmAll(carol.engine, wireChatId, midRot.epochId, midRot.packets);
            byte[] midBody = Spidergram.Body.pack(SpiderE2E.ME, "Найдено по дате на глубине 151", new ArrayList<>(), null, null);
            String midWire = carol.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, midBody, false, false, true).wire;

            int midDate = (int) (nowNow - 10L * 86400L);
            List<TLRPC.Message> histMid = new ArrayList<>(160);
            int id2 = 2000;
            for (String pkt : midRot.packets) {
                histMid.add(SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, id2++, pkt, midDate - 30));
            }
            int midMsgId = id2++;
            histMid.add(SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, midMsgId, midWire, midDate));
            for (int i = 1; i <= 150; i++) {
                histMid.add(SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, id2++, "Новее #" + i, (int) (nowNow - 3600 + i * 10)));
            }
            mockHistoryByDialog.put(GROUP_CATCHUP, histMid);
            mockHistoryOffsetDatesByDialog.remove(GROUP_CATCHUP);

            // Deliver unknown-epoch message directly -> triggers searchEpochKeyBeforeAsking with midDate
            TLRPC.Message unkMsg = SpiderE2E.fromTelegram(0, GROUP_CATCHUP, PEER_CAROL, midMsgId, midWire, midDate);
            SpiderE2E.await("B-Check2b: unknown-epoch search around msgDate installs epoch and decrypts pending wire", 10000, () -> {
                SpiderArchiveCodec.Record r = SpiderArchive.get(SpiderE2E.ME, SpiderRelayCodec.wireIdBytes(midWire));
                if (r == null || r.body == null) return false;
                Spidergram.Body b = Spidergram.Body.unpack(r.body);
                return b != null && "Найдено по дате на глубине 151".equals(b.text);
            }, () -> "epInstalled=" + SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_CATCHUP, midRot.epochId)
                    + " offsetDates=" + mockHistoryOffsetDatesByDialog.get(GROUP_CATCHUP));

            List<Integer> usedDates = mockHistoryOffsetDatesByDialog.get(GROUP_CATCHUP);
            SpiderE2E.check("B-Check2b: searchEpochKeyBeforeAsking queried near message date",
                    SpiderStrings.V2_WAITING_KEY.equals(unkMsg.message)
                            && usedDates != null && !usedDates.isEmpty()
                            && SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_CATCHUP, midRot.epochId),
                    "dates=" + usedDates);
        } finally {
            resetMockTelegram();
            SpiderE2E.connected = false;
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, GROUP_CATCHUP);
            SpiderAuto.disable(0, GROUP_CATCHUP);
            SpiderKeys.removeAll(SpiderE2E.ME, GROUP_CATCHUP);
        }
    }

    /** Check 3: permanent error skips only broken chat; transient error retries; missing InputPeer loads peer first. */
    private static void testCatchupErrorsAndMissingPeer() throws Exception {
        SpiderE2E.log("== B-Check3: permanent error isolation, transient FLOOD_WAIT retry, missing InputPeer resolution");
        registerGroupInApp(GROUP_ERR_PERM_ID, "Удалённый чат", PEER_CAROL, "Кэрол", "Тест");
        registerGroupInApp(GROUP_ERR_GOOD_ID, "Хороший чат", PEER_CAROL, "Кэрол", "Тест");
        registerGroupInApp(GROUP_ERR_TEMP_ID, "Временная ошибка", PEER_CAROL, "Кэрол", "Тест");
        registerGroupInApp(GROUP_ERR_NOPEER_ID, "Чат без peer в памяти", PEER_CAROL, "Кэрол", "Тест");
        try {
            SpiderAuto.enable(0, GROUP_ERR_PERM);
            SpiderAuto.enable(0, GROUP_ERR_GOOD);
            SpiderAuto.enable(0, GROUP_ERR_TEMP);
            SpiderAuto.enable(0, GROUP_ERR_NOPEER);

            // Set up Carol on GROUP_ERR_GOOD so we verify real KEYS_V2 delivery despite GROUP_ERR_PERM failing
            long goodWireChat = Spidergram.wireChatId(SpiderE2E.ME, GROUP_ERR_GOOD);
            FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, 90301L);
            carol.storage.backfillComplete.add(goodWireChat);
            carol.engine.initFreshV2Chat(goodWireChat, false);
            hear(carol.engine, goodWireChat, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_ERR_GOOD));
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_ERR_GOOD, PEER_CAROL, carol.announceWire(goodWireChat, false), SpiderE2E.now(), false, null);
            TLRPC.TL_message pinC = SpiderE2E.message(GROUP_ERR_GOOD, PEER_CAROL, 51001, SpiderControl.announce(
                    new SpiderControl.Identity(carol.asControlBundle(), carol.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                    goodWireChat, SpiderE2E.now()), SpiderE2E.now());
            SpiderAuto.onControl(SpiderE2E.ME, pinC, GROUP_ERR_GOOD, PEER_CAROL);
            SpiderAuto.approve(0, GROUP_ERR_GOOD, carol.key());
            SpiderV2Engine.RotateResult goodRot = carol.engine.rotateEpoch(goodWireChat, true);

            // Evict GROUP_ERR_NOPEER from MessagesController in-memory cache so getChat() returns null!
            SpiderE2E.ui(() -> MessagesController.getInstance(0).getChats().remove(GROUP_ERR_NOPEER_ID));
            boolean chatWasEvicted = MessagesController.getInstance(0).getChat(GROUP_ERR_NOPEER_ID) == null;

            resetMockTelegram();
            TLRPC.TL_error chanPriv = new TLRPC.TL_error();
            chanPriv.code = 400;
            chanPriv.text = "CHANNEL_PRIVATE";
            mockPermanentErrByDialog.put(GROUP_ERR_PERM, chanPriv);
            mockTransientRemainingByDialog.put(GROUP_ERR_TEMP, new AtomicInteger(1));
            mockTransientTextByDialog.put(GROUP_ERR_TEMP, "FLOOD_WAIT_1");

            List<TLRPC.Message> goodMsgs = new ArrayList<>();
            int gid = 3000;
            for (String pkt : goodRot.packets) {
                goodMsgs.add(SpiderE2E.message(GROUP_ERR_GOOD, PEER_CAROL, gid++, pkt, SpiderE2E.now() - 10));
            }
            mockHistoryByDialog.put(GROUP_ERR_GOOD, goodMsgs);
            mockHistoryActive = true;
            SpiderE2E.connected = true;

            long now = SpiderV2Manager.serverNowSeconds(0);
            SpiderV2Manager.setLastSyncedAtForTest(SpiderE2E.ME, now - 7200L);
            SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            SpiderV2Manager.onTelegramSynced(0);

            SpiderE2E.await("B-Check3: catchup recovers from CHANNEL_PRIVATE + FLOOD_WAIT_1 + missing InputPeer", 15000,
                    () -> SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME),
                    () -> "perm=" + mockHistoryCallsByDialog.get(GROUP_ERR_PERM)
                            + " good=" + mockHistoryCallsByDialog.get(GROUP_ERR_GOOD)
                            + " temp=" + mockHistoryCallsByDialog.get(GROUP_ERR_TEMP)
                            + " nopeer=" + mockHistoryCallsByDialog.get(GROUP_ERR_NOPEER));

            int tempCalls = mockHistoryCallsByDialog.get(GROUP_ERR_TEMP) == null ? 0 : mockHistoryCallsByDialog.get(GROUP_ERR_TEMP).get();
            int noPeerCalls = mockHistoryCallsByDialog.get(GROUP_ERR_NOPEER) == null ? 0 : mockHistoryCallsByDialog.get(GROUP_ERR_NOPEER).get();
            boolean goodEpochOk = SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_ERR_GOOD, goodRot.epochId);
            boolean chatRestored = MessagesController.getInstance(0).getChat(GROUP_ERR_NOPEER_ID) != null;

            SpiderE2E.check("B-Check3: permanent error isolated, FLOOD_WAIT retried, missing InputPeer loaded & fetched",
                    chatWasEvicted && chatRestored && goodEpochOk && tempCalls >= 2 && noPeerCalls >= 1
                            && SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME),
                    "evicted=" + chatWasEvicted + " restored=" + chatRestored + " goodEp=" + goodEpochOk
                            + " tempCalls=" + tempCalls + " noPeerCalls=" + noPeerCalls);
        } finally {
            resetMockTelegram();
            SpiderE2E.connected = false;
            for (long d : new long[]{GROUP_ERR_PERM, GROUP_ERR_GOOD, GROUP_ERR_TEMP, GROUP_ERR_NOPEER}) {
                SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, d);
                SpiderAuto.disable(0, d);
                SpiderKeys.removeAll(SpiderE2E.ME, d);
            }
        }
    }

    /** Telegram is connected, but some requests are never answered. */
    private static void testCatchupWithoutAnswers() throws Exception {
        SpiderE2E.log("== B-Silent: requests that are never answered");
        final long stranger = 600077L;
        registerGroupInApp(GROUP_SILENT_ID, "Без ответа", PEER_CAROL, "Кэрол", "Тест");
        final long limit = SpiderV2Manager.answerLimitMs;
        try {
            SpiderAuto.enable(0, GROUP_SILENT);
            final long chat = Spidergram.wireChatId(SpiderE2E.ME, GROUP_SILENT);
            FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, 90351L);
            carol.storage.backfillComplete.add(chat);
            carol.engine.initFreshV2Chat(chat, false);
            hear(carol.engine, chat, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_SILENT));
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_SILENT, PEER_CAROL, carol.announceWire(chat, false), SpiderE2E.now(), false, null);
            TLRPC.TL_message pin = SpiderE2E.message(GROUP_SILENT, PEER_CAROL, 51501, SpiderControl.announce(
                    new SpiderControl.Identity(carol.asControlBundle(), carol.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                    chat, SpiderE2E.now()), SpiderE2E.now());
            SpiderAuto.onControl(SpiderE2E.ME, pin, GROUP_SILENT, PEER_CAROL);
            SpiderAuto.approve(0, GROUP_SILENT, carol.key());
            final SpiderV2Engine.RotateResult rot = carol.engine.rotateEpoch(chat, true);
            SpiderV2Manager.storeFor(SpiderE2E.ME).rememberDialogMapping(Spidergram.wireChatId(SpiderE2E.ME, stranger), stranger);

            resetMockTelegram();
            List<TLRPC.Message> history = new ArrayList<>();
            int id = 3500;
            for (String packet : rot.packets) {
                history.add(SpiderE2E.message(GROUP_SILENT, PEER_CAROL, id++, packet, SpiderE2E.now() - 10));
            }
            mockHistoryByDialog.put(GROUP_SILENT, history);
            mockSilent.set(2);
            mockSilentUsers.set(1);
            mockHistoryActive = true;
            SpiderE2E.connected = true;
            SpiderV2Manager.answerLimitMs = 1500;

            SpiderV2Manager.setLastSyncedAtForTest(SpiderE2E.ME, SpiderV2Manager.serverNowSeconds(0) - 7200L);
            SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            SpiderV2Manager.onTelegramSynced(0);
            SpiderE2E.await("B-Silent: the catch-up does not wait for an answer for ever", 45000,
                    () -> SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME),
                    () -> "unanswered " + mockUnanswered.get() + ", answered " + mockHistoryCallsByDialog.get(GROUP_SILENT));
            AtomicInteger answered = mockHistoryCallsByDialog.get(GROUP_SILENT);
            SpiderE2E.check("B-Silent: what was not answered is asked again, and the key is there",
                    mockUnanswered.get() == 3 && answered != null && answered.get() >= 1
                            && SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_SILENT, rot.epochId),
                    "unanswered " + mockUnanswered.get() + ", answered " + answered);
        } finally {
            SpiderV2Manager.answerLimitMs = limit;
            resetMockTelegram();
            SpiderE2E.connected = false;
            SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, stranger);
            SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, GROUP_SILENT);
            SpiderAuto.disable(0, GROUP_SILENT);
            SpiderKeys.removeAll(SpiderE2E.ME, GROUP_SILENT);
        }
    }

    /** Check 4: telegramSynced and relaySynced reset across disconnect/offline within the same live process. */
    private static void testSyncResetAfterReconnectInSameProcess() throws Exception {
        SpiderE2E.log("== B-Check4: sync flags reset on disconnect/offline in same process (no logout)");
        registerGroupInApp(GROUP_CATCHUP_ID, "Сброс синхронизации", PEER_CAROL, "Кэрол", "Сеть");
        try {
            SpiderAuto.enable(0, GROUP_CATCHUP);
            long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_CATCHUP);
            FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, 90401L);
            carol.storage.backfillComplete.add(wireChatId);
            carol.engine.initFreshV2Chat(wireChatId, false);
            hear(carol.engine, wireChatId, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_CATCHUP));
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_CATCHUP, PEER_CAROL, carol.announceWire(wireChatId, false), SpiderE2E.now(), false, null);
            TLRPC.TL_message pinC = SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, 52001, SpiderControl.announce(
                    new SpiderControl.Identity(carol.asControlBundle(), carol.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                    wireChatId, SpiderE2E.now()), SpiderE2E.now());
            SpiderAuto.onControl(SpiderE2E.ME, pinC, GROUP_CATCHUP, PEER_CAROL);
            SpiderAuto.approve(0, GROUP_CATCHUP, carol.key());
            // Install initial epoch so hasAnyRelayBoxes() is true
            SpiderV2Engine.RotateResult initRot = carol.engine.rotateEpoch(wireChatId, true);
            for (String p : initRot.packets) {
                SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_CATCHUP, PEER_CAROL, p, SpiderE2E.now(), false, null);
            }

            // Phase 1: Initial full sync completes in this live process (both flags become true)
            resetMockTelegram();
            mockHistoryActive = true;
            SpiderE2E.connected = true;
            long day0 = SpiderV2Manager.serverNowSeconds(0);
            SpiderV2Manager.setLastSyncedAtForTest(SpiderE2E.ME, day0 - 10L);
            SpiderV2Manager.clearMarkSyncedThrottleForTest(SpiderE2E.ME);
            SpiderV2Manager.onTelegramSynced(0);
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            SpiderE2E.await("B-Check4: initial sync completes", 8000,
                    () -> SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt >= day0,
                    () -> "lastSync=" + SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt);
            long syncedDay0 = SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt;

            // Phase 2: Process survives 14 days offline (disconnect -> reconnect WITHOUT resetSyncFlagsForTest or logout!)
            SpiderE2E.connected = false;
            SpiderRelay.testRelayUnreachable = true;
            ConnectionsManager.onConnectionStateChanged(ConnectionsManager.ConnectionStateWaitingForNetwork, 0);
            SpiderE2E.await("B-Check4: disconnect clears both sync flags", 4000,
                    () -> !SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                            && !SpiderV2Manager.isRelaySyncedForTest(SpiderE2E.ME),
                    () -> "tg=" + SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                            + " rel=" + SpiderV2Manager.isRelaySyncedForTest(SpiderE2E.ME));

            carol.clockOverrideSec = day0 + 10L * 86400L;
            SpiderV2Engine.RotateResult laterRot = carol.engine.rotateEpoch(wireChatId, true);
            List<TLRPC.Message> afterOfflineHist = new ArrayList<>();
            int id = 4000;
            for (String p : laterRot.packets) {
                afterOfflineHist.add(SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, id++, p, (int) (day0 + 10L * 86400L)));
            }
            for (int i = 0; i < 60; i++) {
                afterOfflineHist.add(SpiderE2E.message(GROUP_CATCHUP, PEER_CAROL, id++, "Пост #" + i, (int) (day0 + 11L * 86400L + i * 60)));
            }
            mockHistoryByDialog.put(GROUP_CATCHUP, afterOfflineHist);
            mockHistoryCallsByDialog.clear();

            SpiderV2Manager.setTestClockOffsetSeconds(14L * 86400L);
            SpiderV2Manager.clearMarkSyncedThrottleForTest(SpiderE2E.ME);
            SpiderE2E.connected = true;
            ConnectionsManager.onConnectionStateChanged(ConnectionsManager.ConnectionStateConnected, 0);
            SpiderE2E.sleep(800);

            // Wait for Telegram catch-up to re-run and install Carol's new epoch!
            SpiderE2E.await("B-Check4: reconnect runs fresh catchup without logout", 10000,
                    () -> SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_CATCHUP, laterRot.epochId),
                    () -> "calls=" + mockHistoryCallsByDialog.get(GROUP_CATCHUP)
                            + " tgSynced=" + SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                            + " getDiff=" + MessagesController.getInstance(0).gettingDifference);

            // BEFORE fresh relay poll (relay is unreachable!): stale relaySynced from 14 days ago MUST NOT permit markSynced()!
            SpiderE2E.sleep(600);
            long syncedBeforeRelay = SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt;
            boolean blockedUntilFreshRelay = syncedBeforeRelay <= syncedDay0 + 60L
                    && !SpiderV2Manager.isRelaySyncedForTest(SpiderE2E.ME);

            // Now restore relay reachability and trigger a real relay poll -> markSynced() runs and advances lastSyncedAt!
            SpiderRelay.testRelayUnreachable = false;
            SpiderV2Manager.clearMarkSyncedThrottleForTest(SpiderE2E.ME);
            SpiderRelay.wake();
            SpiderE2E.await("B-Check4: markSynced completes after fresh relay poll", 30000, // it tries again after 10 s
                    () -> SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt >= day0 + 13L * 86400L,
                    () -> "lastSync=" + SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt
                            + " relSynced=" + SpiderV2Manager.isRelaySyncedForTest(SpiderE2E.ME));

            int reconnectCalls = mockHistoryCallsByDialog.get(GROUP_CATCHUP) == null ? 0 : mockHistoryCallsByDialog.get(GROUP_CATCHUP).get();
            SpiderE2E.check("B-Check4: disconnect/offline resets both flags, re-runs catchup, waits for fresh relay poll",
                    reconnectCalls >= 2
                            && SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_CATCHUP, laterRot.epochId)
                            && blockedUntilFreshRelay
                            && SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt >= day0 + 13L * 86400L,
                    "calls=" + reconnectCalls + " blockedBeforeRelay=" + blockedUntilFreshRelay
                            + " syncBefore=" + syncedBeforeRelay + " syncDay0=" + syncedDay0);
        } finally {
            SpiderRelay.testRelayUnreachable = false;
            resetMockTelegram();
            SpiderE2E.connected = false;
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, GROUP_CATCHUP);
            SpiderAuto.disable(0, GROUP_CATCHUP);
            SpiderKeys.removeAll(SpiderE2E.ME, GROUP_CATCHUP);
        }
    }

    /** Check 5: multi-packet KEYS_V2 confirms per packet on real server ack and precedes first message of new epoch. */
    private static void testMultiPacketEpochConfirmAndOrder() throws Exception {
        SpiderE2E.log("== B-Check5: per-packet KEYS_V2 confirmation on server ack + ordering before first epoch message");
        registerGroupInApp(GROUP_BIG_ID, "Большая группа v2", PEER_BOB, "Боб", "Большой");
        try {
            SpiderAuto.enable(0, GROUP_BIG);
            // Clear any v1 key created by SpiderAuto.enable so GROUP_BIG truly has 0 prior relay boxes!
            SpiderKeys.removeAll(SpiderE2E.ME, GROUP_BIG);
            long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_BIG);
            // Put GROUP_BIG on v2 with 0 prior epochs (no prior relay box!) and 36 trusted v2 devices (> 32 inline limit => 10 packets)
            SpiderV2Manager.seedV2WithoutEpochsForTest(SpiderE2E.ME, GROUP_BIG, 0L, 0L, null, null, null);
            for (int i = 0; i < 36; i++) {
                long uid = 780000L + i;
                long did = 880000L + i;
                FictionalV2Peer p = new FictionalV2Peer(uid, did);
                SpiderV2Manager.onControlV2(-1, SpiderE2E.ME, GROUP_BIG, uid, p.announceWire(wireChatId, false), SpiderE2E.now(), false, null);
                SpiderV2Manager.approveDevice(-1, SpiderE2E.ME, GROUP_BIG, uid, did, p.ed25519Pub(), false);
            }

            // Mock Telegram server: packets 1 & 2 succeed, packet 3 fails with 500 INTERNAL!
            resetMockTelegram();
            mockSendActive = true;
            mockSendTargetDialog = GROUP_BIG;
            mockSendFailOnIndex = 3;
            SpiderE2E.connected = true;

            boolean rotOk = SpiderV2Manager.rotateEpoch(0, SpiderE2E.ME, GROUP_BIG, true, null);
            // 36 trusted v2 peers -> MEMBERS_V2 + 9 KEYS_V2 chunks = 10 packets; packet #3 fails with 500 INTERNAL
            SpiderE2E.await("B-Check5: server saw all 10 control packets (9 OK + 1 FAIL) and 1 packet remains pending", 10000,
                    () -> {
                        if (mockSendOrderLog.size() < 10) return false;
                        List<SpiderV2Engine.PendingEpochOutbox> cur = SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_BIG);
                        return cur.size() == 1 && cur.get(0).packets.size() == 1;
                    },
                    () -> "logSize=" + mockSendOrderLog.size() + " rem=" + SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_BIG).size()
                            + " log=" + mockSendOrderLog);

            List<SpiderV2Engine.PendingEpochOutbox> afterPartial = SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_BIG);
            int remainingAfterPartial = afterPartial.isEmpty() ? 0 : afterPartial.get(0).packets.size();

            // Attempt to send first message while packet 3 is still unconfirmed -> MUST NOT go ahead of unconfirmed KEYS_V2!
            TLRPC.InputPeer bigPeer = MessagesController.getInstance(0).getInputPeer(GROUP_BIG);
            boolean blockedWhileKeysPending = isBlocked(() -> {
                TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
                req.peer = bigPeer;
                req.random_id = 950001L;
                req.message = "Не должно уйти раньше 3-го пакета KEYS_V2";
                Runnable u = Spidergram.beforeWire(req, 0);
                if (u != null) u.run();
            });

            // Now allow packet 3 to succeed on server and retry pending outbox dispatch via onChatOpened
            mockSendFailOnIndex = -1;
            SpiderV2Manager.onChatOpened(0, SpiderE2E.ME, GROUP_BIG);
            SpiderE2E.await("B-Check5: remaining packet 3 confirmed by server and pending outbox becomes empty", 10000,
                    () -> SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_BIG).isEmpty(),
                    () -> "rem=" + SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_BIG).size()
                            + " log=" + mockSendOrderLog);

            // Now send first message of the new epoch through ConnectionsManager -> goes out encrypted AFTER all 10 key packets!
            CountDownLatch sentLatch = new CountDownLatch(1);
            final boolean[] sentOk = new boolean[1];
            TLRPC.TL_messages_sendMessage dataReq = new TLRPC.TL_messages_sendMessage();
            dataReq.peer = bigPeer;
            dataReq.random_id = 950002L;
            dataReq.message = "Первое сообщение после всех пакетов KEYS_V2";
            ConnectionsManager.getInstance(0).sendRequest(dataReq, (resp, err) -> {
                sentOk[0] = err == null && resp != null;
                sentLatch.countDown();
            });
            sentLatch.await(8, TimeUnit.SECONDS);

            int okKeysCount = 0;
            int firstDataIdx = -1;
            int lastOkKeyIdx = -1;
            for (int i = 0; i < mockSendOrderLog.size(); i++) {
                String e = mockSendOrderLog.get(i);
                if (e.startsWith("OK:MEMBERS_V2") || e.startsWith("OK:KEYS_V2")) {
                    okKeysCount++;
                    lastOkKeyIdx = i;
                } else if (e.startsWith("OK:DATA:") && firstDataIdx < 0) {
                    firstDataIdx = i;
                }
            }

            SpiderE2E.check("B-Check5: partial failure keeps unsent packet, blocks early data, sends all key packets before data",
                    rotOk && remainingAfterPartial == 1 && blockedWhileKeysPending
                            && sentOk[0] && okKeysCount >= 10 && firstDataIdx > lastOkKeyIdx && lastOkKeyIdx >= 0,
                    "remAfterPartial=" + remainingAfterPartial + " blockedPending=" + blockedWhileKeysPending
                            + " sentOk=" + sentOk[0] + " okKeys=" + okKeysCount + " log=" + mockSendOrderLog);
        } finally {
            resetMockTelegram();
            SpiderE2E.connected = false;
            SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, GROUP_BIG);
            SpiderAuto.disable(0, GROUP_BIG);
            SpiderKeys.removeAll(SpiderE2E.ME, GROUP_BIG);
        }
    }

    // ---- Step 3 & Step 4: v1 -> v2 upgrade with 1 un-updated peer + 360dp & font_scale=1.3 shots -

    private static void testV1ToV2UpgradeAndScreenshots(FictionalV2Peer bob) throws Exception {
        SpiderE2E.log("== B-Step3/4: v1->v2 transition with 1 un-updated peer + UI screenshots (1.0 & 1.3)");
        registerGroupInApp(GROUP_UPGRADE_ID, "Переход на защиту", PEER_OLD, "Олег", "СтараяВерсия");

        SpiderControl.Identity oldId = SpiderControl.Identity.generate(PEER_OLD);
        SpiderAuto.e2eJoin(GROUP_UPGRADE, SpiderE2E.ME, bob.asControlBundle(), oldId.bundle);
        long upWireChat = Spidergram.wireChatId(SpiderE2E.ME, GROUP_UPGRADE);
        SpiderKeys.Key v1Key = SpiderKeys.keys(SpiderE2E.ME, GROUP_UPGRADE).get(0);
        SpiderV2Manager.seedV1ChatForTest(SpiderE2E.ME, GROUP_UPGRADE, v1Key.keyId, v1Key.aeadKey,
                bob.uid, bob.deviceId(), bob.ed25519Pub(), bob.asControlBundle().x25519, bob.asControlBundle().mlkem,
                PEER_OLD, oldId.bundle.deviceId, oldId.bundle.ed25519, SpiderV2Manager.serverNowSeconds(0) - 12L * 86400L);

        // Item 6: premature KEYS_V2 from Bob while OldPeer is still active v1 MUST NOT upgrade chat to v2!
        bob.engine.initFreshV2Chat(upWireChat, false);
        hear(bob.engine, upWireChat, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_UPGRADE));
        SpiderV2Engine.RotateResult prematureRot = bob.engine.rotateEpoch(upWireChat, true);
        for (String pktWire : prematureRot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_UPGRADE, PEER_BOB, pktWire, SpiderE2E.now(), false, null);
        }
        SpiderV2Manager.UpgradeStatus stBefore = SpiderV2Manager.upgradeStatus(0, GROUP_UPGRADE);
        SpiderV2Manager.WaitingPeer wp0 = stBefore.waitingPeers.isEmpty() ? null : stBefore.waitingPeers.get(0);
        SpiderE2E.check("B-Item6/Upgrade: chat stays v1 with un-updated peer and lists silent >10d peer",
                !SpiderV2Manager.isV2Chat(SpiderE2E.ME, GROUP_UPGRADE)
                        && !stBefore.onV2
                        && stBefore.waitingPeers.size() == 1
                        && wp0 != null
                        && wp0.silentOver10Days
                        && wp0.silentDays >= 12,
                "onV2=" + stBefore.onV2 + " waiting=" + stBefore.waitingPeers.size()
                        + " silent=" + (wp0 != null && wp0.silentOver10Days)
                        + " days=" + (wp0 != null ? wp0.silentDays : -1));

        seedBadgeMessagesInChat(GROUP_V2);

        // --- Screenshots at normal font (1.0) on 360dp narrow screen ---
        SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderEncryptionActivity(GROUP_UPGRADE)));
        SpiderE2E.sleep(2000);
        String waitTexts = SpiderE2E.windowTexts().toString();
        SpiderE2E.check("B-UI: chat security shows waiting peer, silent >10d Disable button",
                waitTexts.contains(SpiderStrings.V2_UPGRADE_WAITING_HEADER)
                        && waitTexts.contains(SpiderStrings.V2_UPGRADE_DISABLE_BTN), waitTexts);
        SpiderE2E.shot("b2-01-upgrade-wait");
        SpiderE2E.ui(() -> LaunchActivity.getLastFragment().finishFragment());
        SpiderE2E.sleep(700);

        SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderEncryptionActivity(GROUP_V2)));
        SpiderE2E.sleep(2000);
        String activeTexts = SpiderE2E.windowTexts().toString();
        SpiderE2E.check("B-UI: active v2 chat security shows v2 status title",
                activeTexts.contains(SpiderStrings.V2_ACTIVE_TITLE), activeTexts);
        SpiderE2E.shot("b2-02-v2-active");

        List<SpiderAuto.Device> g2Devs = SpiderAuto.devices(0, GROUP_V2);
        final SpiderAuto.Device bobDev = g2Devs.isEmpty() ? null : g2Devs.get(0);
        if (bobDev != null) {
            SpiderE2E.ui(() -> SpidergramUi.showDevice(LaunchActivity.getLastFragment(), 0, GROUP_V2, bobDev));
            SpiderE2E.sleep(1000);
            String dlgTexts = SpiderE2E.windowTexts().toString();
            SpiderE2E.check("B-UI: admin device dialog shows 30-day history button",
                    dlgTexts.contains(SpiderStrings.ADMIN_HISTORY_BTN), dlgTexts);
            SpiderE2E.shot("b2-04-admin-history-dlg");
            SpiderE2E.ui(() -> {
                BaseFragment f = LaunchActivity.getLastFragment();
                if (f != null && f.getVisibleDialog() != null) f.getVisibleDialog().dismiss();
            });
            SpiderE2E.sleep(500);
        }
        SpiderE2E.ui(() -> LaunchActivity.getLastFragment().finishFragment());
        SpiderE2E.sleep(700);

        SpiderE2E.open(GROUP_V2);
        SpiderE2E.sleep(1000);
        SpiderE2E.shot("b2-03-badges-chat");
        SpiderE2E.back();

        SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderSecurityActivity()));
        SpiderE2E.sleep(1800);
        SpiderE2E.ui(() -> {
            ArrayList<RecyclerListView> lists = new ArrayList<>();
            SpiderE2E.collect(LaunchActivity.getLastFragment().getFragmentView(), RecyclerListView.class, lists);
            if (!lists.isEmpty() && lists.get(0).getAdapter() != null) {
                lists.get(0).scrollToPosition(Math.max(0, lists.get(0).getAdapter().getItemCount() - 1));
            }
        });
        SpiderE2E.sleep(1000);
        SpiderE2E.shot("b2-05-security-code-notice");
        SpiderE2E.ui(() -> LaunchActivity.getLastFragment().finishFragment());
        SpiderE2E.sleep(700);

        // --- Screenshots at LARGE font (system font_scale=1.3 + Telegram fontSize=22) on 360dp narrow screen ---
        SpiderE2E.setFontScale("1.3");
        SpiderE2E.ui(() -> {
            org.telegram.messenger.SharedConfig.fontSize = 22;
            org.telegram.ui.ActionBar.Theme.chat_msgTextPaint.setTextSize(org.telegram.messenger.AndroidUtilities.dp(22));
        });
        try {
            SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderEncryptionActivity(GROUP_UPGRADE)));
            SpiderE2E.sleep(2000);
            SpiderE2E.shot("b2-06-upgrade-wait-large");
            SpiderE2E.ui(() -> LaunchActivity.getLastFragment().finishFragment());
            SpiderE2E.sleep(700);

            SpiderE2E.open(GROUP_V2);
            SpiderE2E.sleep(1000);
            SpiderE2E.shot("b2-07-badges-chat-large");
            SpiderE2E.back();

            if (bobDev != null) {
                SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(new SpiderEncryptionActivity(GROUP_V2)));
                SpiderE2E.sleep(1500);
                SpiderE2E.ui(() -> SpidergramUi.showDevice(LaunchActivity.getLastFragment(), 0, GROUP_V2, bobDev));
                SpiderE2E.sleep(1000);
                SpiderE2E.shot("b2-08-admin-history-dlg-large");
                SpiderE2E.ui(() -> {
                    BaseFragment f = LaunchActivity.getLastFragment();
                    if (f != null && f.getVisibleDialog() != null) f.getVisibleDialog().dismiss();
                    if (f != null) f.finishFragment();
                });
                SpiderE2E.sleep(700);
            }
        } finally {
            SpiderE2E.ui(() -> {
                org.telegram.messenger.SharedConfig.fontSize = 16;
                org.telegram.ui.ActionBar.Theme.chat_msgTextPaint.setTextSize(org.telegram.messenger.AndroidUtilities.dp(16));
            });
            SpiderE2E.setFontScale("1.0");
        }

        // Complete B5 transition: disable silent >10d peer -> start 7-day grace -> +8d -> transitions to v2 -> post-v2 legacy v1 flagged!
        SpiderAuto.disableSilentDevice(0, GROUP_UPGRADE, oldId.bundle.key());
        SpiderV2Manager.runCheckV2UpgradeForTest(0, SpiderE2E.ME, GROUP_UPGRADE);
        SpiderV2Manager.UpgradeStatus stAfterDisable = SpiderV2Manager.upgradeStatus(0, GROUP_UPGRADE);
        SpiderV2Manager.setTestClockOffsetSeconds(8L * 86400L);
        boolean upgradedNow = SpiderV2Manager.runCheckV2UpgradeForTest(0, SpiderE2E.ME, GROUP_UPGRADE);
        byte[] legBody = Spidergram.Body.pack(SpiderE2E.ME, "Запоздавшее старое v1 сообщение", new ArrayList<>(), null, null);
        String legWire = SpiderCodec.seal(v1Key.aeadKey, v1Key.keyId, SpiderCodec.CONTEXT_MESSAGE, upWireChat, PEER_BOB, legBody, false, true);
        // Timestamp strictly past the 5-minute in-flight grace window after v2UpgradedAt -> DOWNGRADE_LEGACY_V1 ("старый формат", no lock)
        int postUpgradeDate = (int) (SpiderV2Manager.serverNowSeconds(0) + 600L);
        TLRPC.Message legMsg = SpiderE2E.fromTelegram(0, GROUP_UPGRADE, PEER_BOB, 98500, legWire, postUpgradeDate);
        int legFlags = SpiderMarks.flagsOf(0, GROUP_UPGRADE, 98500);
        boolean legHasLock = SpidergramUi.wasEncrypted(new MessageObject(0, legMsg, false, false));
        SpiderV2Manager.setTestClockOffsetSeconds(0L);

        SpiderE2E.check("B-B5: disabling silent peer unblocks v1->v2 upgrade and marks post-v2 v1 as legacy without lock",
                stAfterDisable.waitingPeers.isEmpty()
                        && upgradedNow
                        && SpiderV2Manager.isV2Chat(SpiderE2E.ME, GROUP_UPGRADE)
                        && "Запоздавшее старое v1 сообщение".equals(legMsg.message)
                        && (legFlags & SpiderMarks.FLAG_LEGACY_FORMAT) != 0
                        && !legHasLock,
                "upgraded=" + upgradedNow + " flags=" + legFlags + " lock=" + legHasLock + " txt=" + legMsg.message);
    }

    // ---- Step 4: Speed benchmark (v2 after vs spider.35 before) ---------------------------------

    private static void benchV2(FictionalV2Peer bob) throws Exception {
        SpiderE2E.log("== B-Step4: speed benchmark (v2 send 20 & open chat 50)");
        registerGroupInApp(GROUP_BENCH_ID, "Бенчмарк v2", PEER_BOB, "Боб", "Тестов");
        SpiderAuto.enable(0, GROUP_BENCH);
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_BENCH);
        bob.storage.backfillComplete.add(wireChatId);
        bob.engine.initFreshV2Chat(wireChatId, false);
        hear(bob.engine, wireChatId, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_BENCH));
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_BENCH, PEER_BOB, bob.announceWire(wireChatId, false), SpiderE2E.now(), false, null);
        TLRPC.TL_message pinBenchBob = SpiderE2E.message(GROUP_BENCH, PEER_BOB, 99001, SpiderControl.announce(
                new SpiderControl.Identity(bob.asControlBundle(), bob.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                wireChatId, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pinBenchBob, GROUP_BENCH, PEER_BOB);
        SpiderAuto.approve(0, GROUP_BENCH, bob.key());
        SpiderV2Manager.rotateEpoch(0, SpiderE2E.ME, GROUP_BENCH, true, null);
        for (SpiderV2Engine.PendingEpochOutbox p : SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_BENCH)) {
            for (String pktWire : p.packets) bob.engine.onKeysV2(wireChatId, pktWire, ANYBODY);
        }
        SpiderV2Engine.RotateResult bRot = bob.engine.rotateEpoch(wireChatId, true);
        for (String pktWire : bRot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_BENCH, PEER_BOB, pktWire, SpiderE2E.now(), false, null);
        }
        if (bRot.ok && bRot.epochId != null) confirmAll(bob.engine, wireChatId, bRot.epochId, bRot.packets);
        SpiderE2E.sleep(400);

        TLRPC.InputPeer inputPeer = MessagesController.getInstance(0).getInputPeer(GROUP_BENCH);
        String payload = "Тестовое сообщение для замера скорости шифрования отправки в чате Spidergram!";
        long[] sendNs = new long[20];
        for (int i = -3; i < 20; i++) {
            TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
            req.peer = inputPeer;
            req.random_id = 8900000L + i;
            req.message = payload + " #" + i;
            long t0 = System.nanoTime();
            Runnable undo = Spidergram.beforeWire(req, 0);
            if (undo != null) undo.run();
            long dt = System.nanoTime() - t0;
            if (i >= 0) sendNs[i] = dt;
            notifySent(GROUP_BENCH, 99100 + i, req.random_id, payload + " #" + i);
        }
        long sendTotalNs = 0L;
        for (long v : sendNs) sendTotalNs += v;
        Arrays.sort(sendNs);
        double sendTotalMs = sendTotalNs / 1e6;
        double sendAvgMs = sendTotalMs / 20.0;
        double sendP95Ms = sendNs[18] / 1e6;

        String[] wires50 = new String[50];
        int baseDate = SpiderE2E.now() - 600;
        for (int i = 0; i < 50; i++) {
            byte[] b = Spidergram.Body.pack(SpiderE2E.ME, "Входящее сообщение замера скорости открытия чата №" + i, new ArrayList<>(), null, null);
            wires50[i] = bob.engine.sendMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, b, false, false, true).wire;
        }
        long tRecv0 = System.nanoTime();
        Spidergram.beginMessageBatch(0);
        try {
            int prev = Spidergram.pushAccount(0);
            try {
                for (int i = 0; i < 50; i++) {
                    TLRPC.TL_message m = SpiderE2E.message(GROUP_BENCH, PEER_BOB, 99200 + i, wires50[i], baseDate + i);
                    Spidergram.onMessage(m);
                }
            } finally {
                Spidergram.popAccount(prev);
            }
        } finally {
            Spidergram.endMessageBatch(0);
        }
        double recv50Ms = (System.nanoTime() - tRecv0) / 1e6;

        ArrayList<TLRPC.Message> stored50 = new ArrayList<>(50);
        long tReopen0 = System.nanoTime();
        Spidergram.beginMessageBatch(0);
        try {
            int prev = Spidergram.pushAccount(0);
            try {
                for (int i = 0; i < 50; i++) {
                    TLRPC.TL_message m = SpiderE2E.message(GROUP_BENCH, PEER_BOB, 99200 + i, wires50[i], baseDate + i);
                    Spidergram.onMessage(m);
                    stored50.add(m);
                }
            } finally {
                Spidergram.popAccount(prev);
            }
        } finally {
            Spidergram.endMessageBatch(0);
        }
        double reopen50Ms = (System.nanoTime() - tReopen0) / 1e6;

        // Store the 50 messages in MessagesStorage synchronously & update dialog top_message so UI opens from SQLite
        putMessagesSync(GROUP_BENCH, stored50);

        long openUiTotalNs = 0L;
        String diag = null;
        for (int r = 0; r < 3; r++) {
            long tUi0 = System.nanoTime();
            SpiderE2E.ui(() -> LaunchActivity.instance.getActionBarLayout().presentFragment(ChatActivity.of(GROUP_BENCH)));
            long deadline = System.nanoTime() + 10_000_000_000L;
            final boolean[] ready = new boolean[1];
            while (System.nanoTime() < deadline) {
                SpiderE2E.ui(() -> {
                    BaseFragment f = LaunchActivity.getLastFragment();
                    if (f instanceof ChatActivity) {
                        ChatActivity c = (ChatActivity) f;
                        ready[0] = c.getDialogId() == GROUP_BENCH && !c.messages.isEmpty()
                                && c.getChatListView() != null && c.getChatListView().getChildCount() > 0;
                    }
                });
                if (ready[0]) break;
                SpiderE2E.sleep(15);
            }
            if (!ready[0]) {
                final String[] d = new String[1];
                SpiderE2E.ui(() -> {
                    BaseFragment f = LaunchActivity.getLastFragment();
                    if (f instanceof ChatActivity) {
                        ChatActivity c = (ChatActivity) f;
                        d[0] = "ChatActivity did=" + c.getDialogId() + " msgs=" + c.messages.size()
                                + " kids=" + (c.getChatListView() == null ? -1 : c.getChatListView().getChildCount());
                    } else {
                        d[0] = "frag=" + (f == null ? "null" : f.getClass().getSimpleName());
                    }
                });
                diag = d[0] + " stored0=" + (stored50.isEmpty() ? "empty" : stored50.get(0).message);
            }
            openUiTotalNs += (System.nanoTime() - tUi0);
            SpiderE2E.back();
            SpiderE2E.sleep(300);
        }
        double openUiAvgMs = (openUiTotalNs / 3.0) / 1e6;
        SpiderE2E.log(String.format(Locale.US,
                "BENCH_V2 send20_total_ms=%.2f send_avg_ms=%.2f send_p95_ms=%.2f recv50_ms=%.2f reopen50_ms=%.2f open_ui_avg_ms=%.2f",
                sendTotalMs, sendAvgMs, sendP95Ms, recv50Ms, reopen50Ms, openUiAvgMs));
        SpiderE2E.check("B-Bench: v2 send & open benchmarks completed",
                sendTotalMs > 0 && recv50Ms > 0 && openUiAvgMs > 0 && openUiAvgMs < 8000.0,
                "open_ui_avg_ms=" + openUiAvgMs + (diag != null ? " " + diag : ""));
        SpiderV2Manager.forgetChatKeys(SpiderE2E.ME, GROUP_BENCH);
    }

    // ---- Step 4: Real OS SIGKILL (-9) right after epoch_rotate commit ---------------------------

    static void prepareRealSigkill() throws Exception {
        SpiderV2Manager.setTestFreshServerTime(true);
        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        SpiderE2E.log("== B-Step4: preparing real OS SIGKILL (-9) after epoch_rotate commit");
        registerGroupInApp(GROUP_KILL_ID, "Тест SIGKILL", PEER_DAVE, "Дэйв", "Краш");
        SpiderAuto.enable(0, GROUP_KILL);
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_KILL);

        FictionalV2Peer dave = new FictionalV2Peer(PEER_DAVE, 90033L);
        dave.storage.backfillComplete.add(wireChatId);
        dave.engine.initFreshV2Chat(wireChatId, false);
        hear(dave.engine, wireChatId, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_KILL));
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_KILL, PEER_DAVE, dave.announceWire(wireChatId, false), SpiderE2E.now(), false, null);
        // Pin & approve Dave so ME includes him in the new epoch rotated right before real kill -9!
        TLRPC.TL_message pinDave = SpiderE2E.message(GROUP_KILL, PEER_DAVE, 98590, SpiderControl.announce(
                new SpiderControl.Identity(dave.asControlBundle(), dave.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                wireChatId, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pinDave, GROUP_KILL, PEER_DAVE);
        String appRes = SpiderAuto.approve(0, GROUP_KILL, dave.key());
        SpiderE2E.sleep(300);

        long killCreatedAt = SpiderV2Manager.serverNowSeconds(0);
        String killMsgWire = SpiderV2Manager.rotateUnconfirmedAndSendForTest(
                SpiderE2E.ME, GROUP_KILL, "Выжило после настоящего SIGKILL");

        SpiderV2Engine.PreKeyMeta dpk = dave.engine.currentPreKeyMeta();
        byte[] dpkBlob = dave.storage.loadPreKey(dpk.preKeyId);
        SpiderE2E.prefs().edit()
                .putString("sigkill_dave_dev", Base64.encodeToString(dave.storage.loadDeviceMeta(), Base64.NO_WRAP))
                .putInt("sigkill_dave_pkid", dpk.preKeyId)
                .putString("sigkill_dave_pk", Base64.encodeToString(dpkBlob, Base64.NO_WRAP))
                .putString("sigkill_dave_chat", Base64.encodeToString(dave.storage.loadChatMeta(wireChatId), Base64.NO_WRAP))
                .putString("sigkill_wire", killMsgWire)
                .putLong("sigkill_wire_chat", wireChatId)
                .putLong("sigkill_created_at", killCreatedAt)
                .commit();
        SpiderE2E.check("B-SIGKILL: unconfirmed epoch outbox persisted before kill -9",
                appRes == null && killMsgWire != null && !SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_KILL).isEmpty(),
                "approve=" + appRes + " wire=" + (killMsgWire != null));
    }

    static void afterSigkill() {
        SpiderE2E.log("== B-Step4: verifying recovery after real OS SIGKILL (-9)");
        long wireChatId = SpiderE2E.prefs().getLong("sigkill_wire_chat", 0L);
        String killWire = SpiderE2E.prefs().getString("sigkill_wire", null);
        List<SpiderV2Engine.PendingEpochOutbox> outbox = SpiderV2Manager.peekAllEpochPacketsForTest(SpiderE2E.ME, GROUP_KILL);

        boolean daveDecrypted = false;
        String daveText = null;
        if (wireChatId != 0 && killWire != null && !outbox.isEmpty()) {
            MemStorage ds = new MemStorage();
            ds.deviceMeta = Base64.decode(SpiderE2E.prefs().getString("sigkill_dave_dev", ""), Base64.NO_WRAP);
            int pkId = SpiderE2E.prefs().getInt("sigkill_dave_pkid", 1);
            ds.preKeys.put(pkId, Base64.decode(SpiderE2E.prefs().getString("sigkill_dave_pk", ""), Base64.NO_WRAP));
            ds.chatMetas.put(wireChatId, Base64.decode(SpiderE2E.prefs().getString("sigkill_dave_chat", ""), Base64.NO_WRAP));
            ds.backfillComplete.add(wireChatId);
            long daveClock = SpiderE2E.prefs().getLong("sigkill_created_at", 0L);
            SpiderV2Engine dave = new SpiderV2Engine(PEER_DAVE, ds, () ->
                    daveClock > 0L ? (daveClock + 5L) : SpiderV2Manager.serverNowSeconds(0));
            for (SpiderV2Engine.PendingEpochOutbox p : outbox) {
                for (String pktWire : p.packets) {
                    dave.onKeysV2(wireChatId, pktWire, ANYBODY);
                }
            }
            SpiderV2Engine.RecvResult res = dave.receiveMessage(wireChatId, SpiderCodec.CONTEXT_MESSAGE, killWire, SpiderE2E.ME, false);
            if (res.status == SpiderV2Engine.RecvStatus.OK && res.body != null) {
                Spidergram.Body b = Spidergram.Body.unpack(res.body);
                daveText = b == null ? null : b.text;
                daveDecrypted = "Выжило после настоящего SIGKILL".equals(daveText);
            }
        }
        SpiderE2E.check("B-SIGKILL: epoch outbox survived real kill -9 and unlocked message on Dave",
                !outbox.isEmpty() && daveDecrypted, "outbox=" + outbox.size() + " text=" + daveText);

        SpiderV2Manager.forgetChatKeys(SpiderE2E.ME, GROUP_KILL);
        SpiderV2Manager.forgetChatKeys(SpiderE2E.ME, GROUP_UPGRADE);
        SpiderV2Manager.forgetChatKeys(SpiderE2E.ME, GROUP_OFFLINE);
    }

    static void verifyLogoutWipedV2() {
        SpiderE2ELater.afterLogout();
        File dbMe = SpiderArchive.dbFile(SpiderE2E.ME);
        SpiderE2E.check("B-Item10: real logout wiped account 0 v2 runtime and unified SQLite DB",
                !SpiderV2Manager.hasAnyV2(SpiderE2E.ME) && !dbMe.exists(),
                "hasV2=" + SpiderV2Manager.hasAnyV2(SpiderE2E.ME) + " dbExists=" + dbMe.exists());
    }

    // ---- Step 0 checks: 30d silent epoch recovery, plain-wait consent lifecycle, deep >100p catchup ----

    static void runStep0Checks() throws Exception {
        SpiderE2E.log("== Release B Step 0: epoch refresh, consent lifecycle, and multi-pass catchup checks");
        SpiderV2Manager.setTestFreshServerTime(true);
        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        try {
            testSilent30DayAndPostRejectEpochRecovery();
            testDeepCatchupPast100PagesAndDeadline();
            testTwoPhaseCatchupAfterShutdown2dAnd8d();
            testPlainWaitConsentClearedOnV2Epoch();
            // Inject legacy saved plainOk=true (without plainOkV2Seq) AFTER all SpiderAuto writes settle, right before RESTART!
            injectLegacyPlainConsentForRestart();
        } finally {
            resetMockTelegram();
            SpiderE2E.connected = false;
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderV2Manager.setTestFreshServerTime(true);
        }
    }

    private static FictionalV2Peer setupPairedV2ChatWithEpoch(long channelId, String title, long peerUid, long peerDid,
                                                              String first, String last, long day0) throws Exception {
        long dialogId = -channelId;
        registerGroupInApp(channelId, title, peerUid, first, last);
        SpiderAuto.enable(0, dialogId);
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, dialogId);
        FictionalV2Peer peer = new FictionalV2Peer(peerUid, peerDid);
        peer.clockOverrideSec = day0;
        peer.storage.backfillComplete.add(wireChatId);
        peer.engine.initFreshV2Chat(wireChatId, false);
        hear(peer.engine, wireChatId, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, dialogId));
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, dialogId, peerUid, peer.announceWire(wireChatId, false), (int) day0, false, null);
        TLRPC.TL_message pinPeer = SpiderE2E.message(dialogId, peerUid, 61001, SpiderControl.announce(
                new SpiderControl.Identity(peer.asControlBundle(), peer.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                wireChatId, (int) day0), (int) day0);
        SpiderAuto.onControl(SpiderE2E.ME, pinPeer, dialogId, peerUid);
        SpiderAuto.approve(0, dialogId, peer.key());
        SpiderKeys.removeAll(SpiderE2E.ME, dialogId);
        SpiderV2Engine.RotateResult rot = peer.engine.rotateEpoch(wireChatId, true);
        confirmAll(peer.engine, wireChatId, rot.epochId, rot.packets);
        for (String p : rot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, dialogId, peerUid, p, (int) day0, false, null);
        }
        return peer;
    }

    private static void testSilent30DayAndPostRejectEpochRecovery() throws Exception {
        SpiderE2E.log("== B-Step0-1: 30-day silent epoch refresh & post-reject recovery");
        long day0 = SpiderV2Manager.serverNowSeconds(0);
        try {
            // 1a: Silent 31 days -> onChatOpened creates clean epoch & sends encrypted
            FictionalV2Peer bobOpen = setupPairedV2ChatWithEpoch(GROUP_SILENT_OPEN_ID, "Тихий чат открытие", PEER_BOB, 91101L, "Боб", "Тихий", day0);
            long wireOpen = Spidergram.wireChatId(SpiderE2E.ME, GROUP_SILENT_OPEN);
            boolean sendableDay0 = SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_SILENT_OPEN);

            // 1b: Silent 31 days -> direct send attempt (SendMessagesHelper) initiates epoch refresh & auto-sends once confirmed
            FictionalV2Peer bobSend = setupPairedV2ChatWithEpoch(GROUP_SILENT_SEND_ID, "Тихий чат отправка", PEER_BOB, 91102L, "Боб", "Отправка", day0);
            long wireSend = Spidergram.wireChatId(SpiderE2E.ME, GROUP_SILENT_SEND);

            // 1c: Crash right after rejectDevice (before queued rotation) -> reconnect/open creates clean epoch without rejected Carol
            FictionalV2Peer bobRej = setupPairedV2ChatWithEpoch(GROUP_CRASH_REJ_ID, "Восстановление после отклонения", PEER_BOB, 91103L, "Боб", "Чистый", day0);
            long wireRej = Spidergram.wireChatId(SpiderE2E.ME, GROUP_CRASH_REJ);
            FictionalV2Peer carolRej = new FictionalV2Peer(PEER_CAROL, 91104L);
            carolRej.clockOverrideSec = day0;
            carolRej.storage.backfillComplete.add(wireRej);
            carolRej.engine.initFreshV2Chat(wireRej, false);
            hear(carolRej.engine, wireRej, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_CRASH_REJ));
            hear(bobRej.engine, wireRej, carolRej.announceWire(wireRej, false));
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_CRASH_REJ, PEER_CAROL, carolRej.announceWire(wireRej, false), (int) day0, false, null);
            TLRPC.TL_message pinCarol = SpiderE2E.message(GROUP_CRASH_REJ, PEER_CAROL, 61002, SpiderControl.announce(
                    new SpiderControl.Identity(carolRej.asControlBundle(), carolRej.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                    wireRej, (int) day0), (int) day0);
            SpiderAuto.onControl(SpiderE2E.ME, pinCarol, GROUP_CRASH_REJ, PEER_CAROL);
            SpiderAuto.approve(0, GROUP_CRASH_REJ, carolRej.key());
            SpiderV2Engine.RotateResult epWithCarol = bobRej.engine.rotateEpoch(wireRej, true);
            confirmAll(bobRej.engine, wireRej, epWithCarol.epochId, epWithCarol.packets);
            for (String p : epWithCarol.packets) {
                SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_CRASH_REJ, PEER_BOB, p, (int) day0, false, null);
                carolRej.engine.onKeysV2(wireRej, p, ANYBODY);
            }

            // Now advance 31 days for 1a & 1b!
            SpiderV2Manager.setTestClockOffsetSeconds(31L * 86400L);
            bobOpen.clockOverrideSec = day0 + 31L * 86400L;
            bobSend.clockOverrideSec = day0 + 31L * 86400L;
            boolean expiredBeforeOpen = !SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_SILENT_OPEN)
                    && SpiderV2Manager.hasLiveV2Epochs(SpiderE2E.ME, GROUP_SILENT_OPEN);

            resetMockTelegram();
            mockSendActive = true;
            mockSendTargetDialogs.add(GROUP_SILENT_OPEN);
            mockSendTargetDialogs.add(GROUP_SILENT_SEND);
            mockSendTargetDialogs.add(GROUP_CRASH_REJ);
            SpiderE2E.connected = true;

            // Test 1a: onChatOpened triggers epoch refresh even though cs.epochs is non-empty
            SpiderV2Manager.onChatOpened(0, SpiderE2E.ME, GROUP_SILENT_OPEN);
            SpiderE2E.await("B-Step0-1a: silent 30-day v2 chat refreshes epoch on open", 12000,
                    () -> {
                        List<String> pkts = mockSentKeyPacketsByDialog.get(GROUP_SILENT_OPEN);
                        return SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_SILENT_OPEN)
                                && pkts != null && !pkts.isEmpty();
                    },
                    () -> "sendable=" + SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_SILENT_OPEN)
                            + " pkts=" + mockSentKeyPacketsByDialog.get(GROUP_SILENT_OPEN));

            boolean bobOpenRead = false;
            if (SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_SILENT_OPEN)) {
                List<String> keysOpen = mockSentKeyPacketsByDialog.get(GROUP_SILENT_OPEN);
                if (keysOpen != null) {
                    for (String kw : keysOpen) bobOpen.engine.onKeysV2(wireOpen, kw, ANYBODY);
                }
                TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
                req.peer = MessagesController.getInstance(0).getInputPeer(GROUP_SILENT_OPEN);
                req.random_id = 960101L;
                req.message = "После 31 дня тишины через открытие";
                Runnable undo = Spidergram.beforeWire(req, 0);
                String sealedWire = req.message;
                if (undo != null) undo.run();
                SpiderV2Engine.RecvResult rr = bobOpen.engine.receiveMessage(wireOpen, SpiderCodec.CONTEXT_MESSAGE, sealedWire, SpiderE2E.ME, false);
                if (rr.status == SpiderV2Engine.RecvStatus.OK && rr.body != null) {
                    Spidergram.Body b = Spidergram.Body.unpack(rr.body);
                    bobOpenRead = b != null && "После 31 дня тишины через открытие".equals(b.text);
                }
            }
            SpiderE2E.check("B-Step0-1a: silent 30-day v2 chat refreshes epoch on open and Bob reads message",
                    sendableDay0 && expiredBeforeOpen && SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_SILENT_OPEN) && bobOpenRead,
                    "day0=" + sendableDay0 + " exp=" + expiredBeforeOpen + " bobRead=" + bobOpenRead);

            // Test 1b: direct send attempt via SendMessagesHelper (NO onChatOpened!) refreshes epoch and auto-sends blocked message
            boolean expiredBeforeSend = !SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_SILENT_SEND);
            SpiderE2E.ui(() -> {
                SendMessagesHelper.SendMessageParams p = SendMessagesHelper.SendMessageParams.of(
                        "После 31 дня тишины прямо при отправке", GROUP_SILENT_SEND, null, null, null, true, null, null, null, true, 0, 0, null, false);
                SendMessagesHelper.getInstance(0).sendMessage(p);
            });
            SpiderE2E.await("B-Step0-1b: direct send on silent 30-day v2 chat refreshes epoch and delivers message", 12000,
                    () -> {
                        List<String> dw = mockSentDataWiresByDialog.get(GROUP_SILENT_SEND);
                        return SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_SILENT_SEND)
                                && dw != null && !dw.isEmpty();
                    },
                    () -> "sendable=" + SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_SILENT_SEND)
                            + " keys=" + mockSentKeyPacketsByDialog.get(GROUP_SILENT_SEND)
                            + " data=" + mockSentDataWiresByDialog.get(GROUP_SILENT_SEND));

            boolean bobSendRead = false;
            List<String> keysSend = mockSentKeyPacketsByDialog.get(GROUP_SILENT_SEND);
            List<String> dataSend = mockSentDataWiresByDialog.get(GROUP_SILENT_SEND);
            if (keysSend != null && dataSend != null && !dataSend.isEmpty()) {
                for (String kw : keysSend) bobSend.engine.onKeysV2(wireSend, kw, ANYBODY);
                SpiderV2Engine.RecvResult rr = bobSend.engine.receiveMessage(wireSend, SpiderCodec.CONTEXT_MESSAGE, dataSend.get(0), SpiderE2E.ME, false);
                if (rr.status == SpiderV2Engine.RecvStatus.OK && rr.body != null) {
                    Spidergram.Body b = Spidergram.Body.unpack(rr.body);
                    bobSendRead = b != null && "После 31 дня тишины прямо при отправке".equals(b.text);
                }
            }
            SpiderE2E.check("B-Step0-1b: silent 30-day direct send delivered encrypted to Bob without plaintext leak",
                    expiredBeforeSend && bobSendRead, "exp=" + expiredBeforeSend + " bobRead=" + bobSendRead);

            // Test 1c: post-rejection crash recovery (epochs non-empty, 0 sendable, 0 pending) + no rotation loop when server fails
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            bobRej.clockOverrideSec = day0 + 60L;
            carolRej.clockOverrideSec = day0 + 60L;
            // Persist Carol's rejection with account=-1 (exact state left by a crash before queued rotateEpoch!)
            SpiderV2Manager.rejectDevice(-1, SpiderE2E.ME, GROUP_CRASH_REJ, PEER_CAROL, carolRej.deviceId(), carolRej.ed25519Pub(), false);
            SpiderV2Manager.dropRuntimeInMemoryForTest(SpiderE2E.ME);
            boolean dirtyBeforeRecovery = !SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_CRASH_REJ)
                    && SpiderV2Manager.hasLiveV2Epochs(SpiderE2E.ME, GROUP_CRASH_REJ);

            SpiderV2Manager.onTelegramConnected(0);
            SpiderE2E.await("B-Step0-1c: reconnect after post-reject crash creates clean epoch", 12000,
                    () -> {
                        List<String> pkts = mockSentKeyPacketsByDialog.get(GROUP_CRASH_REJ);
                        return SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_CRASH_REJ)
                                && pkts != null && !pkts.isEmpty();
                    },
                    () -> "sendable=" + SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_CRASH_REJ)
                            + " keys=" + mockSentKeyPacketsByDialog.get(GROUP_CRASH_REJ));

            boolean bobCleanRead = false;
            boolean carolExcluded = false;
            if (SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_CRASH_REJ)) {
                List<String> keysRej = mockSentKeyPacketsByDialog.get(GROUP_CRASH_REJ);
                if (keysRej != null) {
                    for (String kw : keysRej) {
                        bobRej.engine.onKeysV2(wireRej, kw, ANYBODY);
                        carolRej.engine.onKeysV2(wireRej, kw, ANYBODY);
                    }
                }
                TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
                req.peer = MessagesController.getInstance(0).getInputPeer(GROUP_CRASH_REJ);
                req.random_id = 960103L;
                req.message = "Чистая эпоха без Кэрол";
                Runnable undo = Spidergram.beforeWire(req, 0);
                String wire = req.message;
                if (undo != null) undo.run();
                SpiderV2Engine.RecvResult br = bobRej.engine.receiveMessage(wireRej, SpiderCodec.CONTEXT_MESSAGE, wire, SpiderE2E.ME, false);
                SpiderV2Engine.RecvResult cr = carolRej.engine.receiveMessage(wireRej, SpiderCodec.CONTEXT_MESSAGE, wire, SpiderE2E.ME, false);
                if (br.status == SpiderV2Engine.RecvStatus.OK && br.body != null) {
                    Spidergram.Body b = Spidergram.Body.unpack(br.body);
                    bobCleanRead = b != null && "Чистая эпоха без Кэрол".equals(b.text);
                }
                carolExcluded = cr.status == SpiderV2Engine.RecvStatus.UNKNOWN_EPOCH;
            }

            // No rotation loop check: make Telegram fail KEYS_V2, expire again (+31d), poke open/connect/send 3x -> strictly +1 epoch seq!
            int seqBeforeLoop = SpiderV2Manager.maxEpochSeqForTest(SpiderE2E.ME, GROUP_CRASH_REJ);
            mockSendFailAllControls = true;
            SpiderV2Manager.setTestClockOffsetSeconds(31L * 86400L);
            for (int i = 0; i < 3; i++) {
                final int attemptIdx = i;
                SpiderV2Manager.onChatOpened(0, SpiderE2E.ME, GROUP_CRASH_REJ);
                SpiderV2Manager.onTelegramConnected(0);
                isBlocked(() -> {
                    TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                    r.peer = MessagesController.getInstance(0).getInputPeer(GROUP_CRASH_REJ);
                    r.random_id = 960200L + attemptIdx;
                    r.message = "Попытка #" + attemptIdx;
                    Runnable u = Spidergram.beforeWire(r, 0);
                    if (u != null) u.run();
                });
                SpiderE2E.sleep(250);
            }
            int seqAdded = SpiderV2Manager.maxEpochSeqForTest(SpiderE2E.ME, GROUP_CRASH_REJ) - seqBeforeLoop;
            SpiderE2E.check("B-Step0-1c: post-reject recovery excludes Carol and never creates epochs in a loop",
                    dirtyBeforeRecovery && bobCleanRead && carolExcluded && seqAdded == 1,
                    "dirty=" + dirtyBeforeRecovery + " bob=" + bobCleanRead + " carolOut=" + carolExcluded + " seqAdded=" + seqAdded);
        } finally {
            resetMockTelegram();
            SpiderE2E.connected = false;
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            for (long d : new long[]{GROUP_SILENT_OPEN, GROUP_SILENT_SEND, GROUP_CRASH_REJ}) {
                SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, d);
                SpiderAuto.disable(0, d);
                SpiderKeys.removeAll(SpiderE2E.ME, d);
            }
        }
    }

    private static void testPlainWaitConsentClearedOnV2Epoch() throws Exception {
        SpiderE2E.log("== B-Step0-2: plaintext-wait consent resets on sendable v2 epoch and survives restart");
        long day0 = SpiderV2Manager.serverNowSeconds(0);
        registerGroupInApp(GROUP_PLAIN_PEER_ID, "Согласие чужая эпоха", PEER_BOB, "Боб", "Согласие1");
        registerGroupInApp(GROUP_PLAIN_OWN_ID, "Согласие своя эпоха", PEER_BOB, "Боб", "Согласие2");

        // 2a: Peer's sendable v2 epoch clears plainOk
        SpiderAuto.enable(0, GROUP_PLAIN_PEER);
        SpiderKeys.removeAll(SpiderE2E.ME, GROUP_PLAIN_PEER);
        long wirePeer = Spidergram.wireChatId(SpiderE2E.ME, GROUP_PLAIN_PEER);
        FictionalV2Peer bob1 = new FictionalV2Peer(PEER_BOB, 91201L);
        bob1.clockOverrideSec = day0;
        bob1.storage.backfillComplete.add(wirePeer);
        bob1.engine.initFreshV2Chat(wirePeer, false);
        hear(bob1.engine, wirePeer, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_PLAIN_PEER));
        SpiderV2Manager.seedV2WithoutEpochsForTest(SpiderE2E.ME, GROUP_PLAIN_PEER,
                bob1.uid, bob1.deviceId(), bob1.ed25519Pub(), bob1.asControlBundle().x25519, bob1.asControlBundle().mlkem);
        SpiderAuto.agreePlain(SpiderE2E.ME, GROUP_PLAIN_PEER);
        boolean agreedPeerBefore = SpiderAuto.hasAgreedPlain(SpiderE2E.ME, GROUP_PLAIN_PEER);
        SpiderV2Engine.RotateResult bob1Rot = bob1.engine.rotateEpoch(wirePeer, true);
        for (String p : bob1Rot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_PLAIN_PEER, PEER_BOB, p, (int) day0, false, null);
        }
        boolean agreedPeerAfter = SpiderAuto.hasAgreedPlain(SpiderE2E.ME, GROUP_PLAIN_PEER);

        // 2b: Own sendable v2 epoch clears plainOk once confirmed
        SpiderAuto.enable(0, GROUP_PLAIN_OWN);
        SpiderKeys.removeAll(SpiderE2E.ME, GROUP_PLAIN_OWN);
        long wireOwn = Spidergram.wireChatId(SpiderE2E.ME, GROUP_PLAIN_OWN);
        FictionalV2Peer bob2 = new FictionalV2Peer(PEER_BOB, 91202L);
        bob2.clockOverrideSec = day0;
        bob2.storage.backfillComplete.add(wireOwn);
        bob2.engine.initFreshV2Chat(wireOwn, false);
        SpiderV2Manager.seedV2WithoutEpochsForTest(SpiderE2E.ME, GROUP_PLAIN_OWN,
                bob2.uid, bob2.deviceId(), bob2.ed25519Pub(), bob2.asControlBundle().x25519, bob2.asControlBundle().mlkem);
        SpiderAuto.agreePlain(SpiderE2E.ME, GROUP_PLAIN_OWN);
        boolean agreedOwnBefore = SpiderAuto.hasAgreedPlain(SpiderE2E.ME, GROUP_PLAIN_OWN);
        resetMockTelegram();
        mockSendActive = true;
        mockSendTargetDialogs.add(GROUP_PLAIN_OWN);
        SpiderE2E.connected = true;
        SpiderV2Manager.rotateEpoch(0, SpiderE2E.ME, GROUP_PLAIN_OWN, true, null);
        SpiderE2E.await("B-Step0-2b: own epoch confirmed", 8000,
                () -> SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_PLAIN_OWN), null);
        boolean agreedOwnAfter = SpiderAuto.hasAgreedPlain(SpiderE2E.ME, GROUP_PLAIN_OWN);
        resetMockTelegram();
        SpiderE2E.connected = false;

        // Advance +31d so both epochs become unsendable -> beforeWire MUST block (NOT fall through to plaintext!)
        SpiderV2Manager.setTestClockOffsetSeconds(31L * 86400L);
        boolean peerBlockedAfterExpiry = isBlocked(() -> {
            TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
            r.peer = MessagesController.getInstance(0).getInputPeer(GROUP_PLAIN_PEER);
            r.random_id = 960301L;
            r.message = "Не должно уйти открыто 2a";
            Runnable u = Spidergram.beforeWire(r, 0);
            if (u != null) u.run();
        });
        boolean ownBlockedAfterExpiry = isBlocked(() -> {
            TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
            r.peer = MessagesController.getInstance(0).getInputPeer(GROUP_PLAIN_OWN);
            r.random_id = 960302L;
            r.message = "Не должно уйти открыто 2b";
            Runnable u = Spidergram.beforeWire(r, 0);
            if (u != null) u.run();
        });
        SpiderV2Manager.setTestClockOffsetSeconds(0L);

        SpiderE2E.check("B-Step0-2: plaintext-wait consent clears on sendable v2 epoch (peer & own) and blocks after expiry",
                agreedPeerBefore && !agreedPeerAfter && agreedOwnBefore && !agreedOwnAfter
                        && peerBlockedAfterExpiry && ownBlockedAfterExpiry,
                "pBefore=" + agreedPeerBefore + " pAfter=" + agreedPeerAfter
                        + " oBefore=" + agreedOwnBefore + " oAfter=" + agreedOwnAfter
                        + " pBlk=" + peerBlockedAfterExpiry + " oBlk=" + ownBlockedAfterExpiry);

        // 2c: Prepare a chat with an existing epoch for legacy plainOk:true restart verification
        setupPairedV2ChatWithEpoch(GROUP_PLAIN_LEGACY_ID, "Согласие из старого файла", PEER_BOB, 91203L, "Боб", "Наследство", day0);
        SpiderE2E.prefs().edit().putBoolean("step0_consent_prepared", true).commit();
    }

    private static void injectLegacyPlainConsentForRestart() throws Exception {
        SpiderAuto.flushSave();
        SpiderE2E.sleep(300);
        SpiderAuto.flushSave();
        String rawAuto = SpiderKeys.prefs().getString("auto", "{}");
        JSONObject autoJson = new JSONObject(rawAuto);
        String legKey = SpiderKeys.chatKey(SpiderE2E.ME, GROUP_PLAIN_LEGACY);
        JSONObject legObj = autoJson.optJSONObject(legKey);
        if (legObj != null) {
            legObj.put("plainOk", true);
            legObj.remove("plainOkV2Seq");
            autoJson.put(legKey, legObj);
            SpiderKeys.prefs().edit().putString("auto", autoJson.toString()).commit();
        }
    }

    static void runStep0AfterRestart() throws Exception {
        if (!SpiderE2E.prefs().getBoolean("step0_consent_prepared", false)) {
            return;
        }
        SpiderE2E.log("== B-Step0-2-restart: verifying consent clearance & legacy invalidation after real restart");
        SpiderV2Manager.setTestFreshServerTime(true);
        // Advance +365d so all 3 epochs are guaranteed expired after restart regardless of earlier future-clock tests
        SpiderV2Manager.setTestClockOffsetSeconds(365L * 86400L);
        try {
            boolean peerPlain = SpiderAuto.hasAgreedPlain(SpiderE2E.ME, GROUP_PLAIN_PEER);
            boolean ownPlain = SpiderAuto.hasAgreedPlain(SpiderE2E.ME, GROUP_PLAIN_OWN);
            boolean legPlain = SpiderAuto.hasAgreedPlain(SpiderE2E.ME, GROUP_PLAIN_LEGACY);

            boolean peerBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                TLRPC.TL_inputPeerChannel ip = new TLRPC.TL_inputPeerChannel();
                ip.channel_id = GROUP_PLAIN_PEER_ID;
                r.peer = ip;
                r.random_id = 960401L;
                r.message = "После перезапуска 2a";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });
            boolean ownBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                TLRPC.TL_inputPeerChannel ip = new TLRPC.TL_inputPeerChannel();
                ip.channel_id = GROUP_PLAIN_OWN_ID;
                r.peer = ip;
                r.random_id = 960402L;
                r.message = "После перезапуска 2b";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });
            boolean legBlocked = isBlocked(() -> {
                TLRPC.TL_messages_sendMessage r = new TLRPC.TL_messages_sendMessage();
                TLRPC.TL_inputPeerChannel ip = new TLRPC.TL_inputPeerChannel();
                ip.channel_id = GROUP_PLAIN_LEGACY_ID;
                r.peer = ip;
                r.random_id = 960403L;
                r.message = "После перезапуска 2c";
                Runnable u = Spidergram.beforeWire(r, 0);
                if (u != null) u.run();
            });

            SpiderE2E.check("B-Step0-2-restart: cleared consent survives restart and prior stored consent is invalid",
                    !peerPlain && !ownPlain && !legPlain && peerBlocked && ownBlocked && legBlocked,
                    "p=" + peerPlain + " o=" + ownPlain + " l=" + legPlain
                            + " blk=" + peerBlocked + "/" + ownBlocked + "/" + legBlocked);
        } finally {
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderE2E.prefs().edit().putBoolean("step0_consent_prepared", false).commit();
            for (long d : new long[]{GROUP_PLAIN_PEER, GROUP_PLAIN_OWN, GROUP_PLAIN_LEGACY}) {
                SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, d);
                SpiderAuto.disable(0, d);
                SpiderKeys.removeAll(SpiderE2E.ME, d);
            }
        }
    }

    private static void testDeepCatchupPast100PagesAndDeadline() throws Exception {
        SpiderE2E.log("== B-Step0-3: multi-pass catchup beyond 100 pages + oversized dialog hold deadline");
        registerGroupInApp(GROUP_DEEP_105_ID, "Большая догрузка 105 стр", PEER_CAROL, "Кэрол", "Глубокая");
        registerGroupInApp(GROUP_HUGE_DEADLINE_ID, "Огромный чат срок", PEER_CAROL, "Кэрол", "Огромный");
        try {
            SpiderAuto.enable(0, GROUP_DEEP_105);
            long wireDeep = Spidergram.wireChatId(SpiderE2E.ME, GROUP_DEEP_105);
            FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, 91301L);
            carol.storage.backfillComplete.add(wireDeep);
            carol.engine.initFreshV2Chat(wireDeep, false);

            long realDay0 = SpiderV2Manager.serverNowSeconds(0);
            SpiderV2Engine.DeviceState ds0 = SpiderV2Manager.deviceState(SpiderE2E.ME);
            int pkDay0 = ds0.currentPreKeyId;
            SpiderV2Engine.PreKeyMeta pkMeta0 = ds0.preKeys.get(pkDay0);
            long pkCreated0 = pkMeta0 != null ? pkMeta0.createdAt : realDay0;
            long day0 = Math.max(realDay0, pkCreated0);
            long wakeOffsetSec = (day0 - realDay0) + 35L * 86400L;

            hear(carol.engine, wireDeep, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_DEEP_105));
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_DEEP_105, PEER_CAROL, carol.announceWire(wireDeep, false), (int) day0, false, null);
            TLRPC.TL_message pinC = SpiderE2E.message(GROUP_DEEP_105, PEER_CAROL, 62001, SpiderControl.announce(
                    new SpiderControl.Identity(carol.asControlBundle(), carol.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                    wireDeep, (int) day0), (int) day0);
            SpiderAuto.onControl(SpiderE2E.ME, pinC, GROUP_DEEP_105, PEER_CAROL);
            SpiderAuto.approve(0, GROUP_DEEP_105, carol.key());
            SpiderKeys.removeAll(SpiderE2E.ME, GROUP_DEEP_105);

            // Carol rotates at day0 + 2d; KEYS_V2 sits at depth 5,250 (page 105!), encrypted msg at top (#5250)
            carol.clockOverrideSec = day0 + 2L * 86400L;
            SpiderV2Engine.RotateResult deepRot = carol.engine.rotateEpoch(wireDeep, true);
            confirmAll(carol.engine, wireDeep, deepRot.epochId, deepRot.packets);
            byte[] deepBody = Spidergram.Body.pack(SpiderE2E.ME, "Открылось после 105 страниц догрузки", new ArrayList<>(), null, null);
            String deepMsgWire = carol.engine.sendMessage(wireDeep, SpiderCodec.CONTEXT_MESSAGE, deepBody, false, false, true).wire;

            List<TLRPC.Message> hist5250 = new ArrayList<>(5260);
            int curId = 1000;
            // Oldest anchor message at day0 - 7200 so catchup cleanly reaches targetSinceUnix right after KEYS_V2
            hist5250.add(SpiderE2E.message(GROUP_DEEP_105, PEER_CAROL, curId++, "До отпуска", (int) (day0 - 7200L)));
            for (String pkt : deepRot.packets) {
                hist5250.add(SpiderE2E.message(GROUP_DEEP_105, PEER_CAROL, curId++, pkt, (int) (day0 + 2L * 86400L)));
            }
            for (int i = 1; i <= 5248; i++) {
                hist5250.add(SpiderE2E.message(GROUP_DEEP_105, PEER_CAROL, curId++, "Флуд #" + i,
                        (int) (day0 + 3L * 86400L + i * 300L)));
            }
            int topMsgId = curId++;
            hist5250.add(SpiderE2E.message(GROUP_DEEP_105, PEER_CAROL, topMsgId, deepMsgWire, (int) (day0 + 25L * 86400L)));

            resetMockTelegram();
            mockHistoryByDialog.put(GROUP_DEEP_105, hist5250);
            mockHistoryActive = true;
            SpiderE2E.connected = true;

            SpiderV2Manager.setLastSyncedAtForTest(SpiderE2E.ME, day0);
            SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
            SpiderV2Manager.setTestClockOffsetSeconds(wakeOffsetSec);
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            SpiderV2Manager.onTelegramSynced(0);

            SpiderE2E.await("B-Step0-3a: catchup continues past 100 pages to install KEYS_V2 on page 105", 35000,
                    () -> SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_DEEP_105, deepRot.epochId)
                            && SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                            && SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt >= realDay0 + wakeOffsetSec - 86400L,
                    () -> "calls=" + mockHistoryCallsByDialog.get(GROUP_DEEP_105)
                            + " ep=" + SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_DEEP_105, deepRot.epochId)
                            + " tgSynced=" + SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                            + " lastSync=" + SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt);

            int calls105 = mockHistoryCallsByDialog.get(GROUP_DEEP_105) == null ? 0 : mockHistoryCallsByDialog.get(GROUP_DEEP_105).get();
            boolean ep105 = SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_DEEP_105, deepRot.epochId);
            TLRPC.Message opened105 = SpiderE2E.fromTelegram(0, GROUP_DEEP_105, PEER_CAROL, topMsgId, deepMsgWire, (int) (day0 + 25L * 86400L));
            int pkAfter105 = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
            SpiderE2E.check("B-Step0-3a: multi-pass catchup crossed 100-page boundary, installed KEYS_V2, opened msg",
                    calls105 >= 105 && ep105 && "Открылось после 105 страниц догрузки".equals(opened105.message) && pkAfter105 > pkDay0,
                    "calls=" + calls105 + " ep=" + ep105 + " txt=" + opened105.message + " pk=" + pkDay0 + "->" + pkAfter105);

            // 3b: Oversized dialog that never reaches sinceUnix holds pre-key on pass 1, then releases after 7-day hold deadline
            SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, GROUP_DEEP_105);
            SpiderAuto.disable(0, GROUP_DEEP_105);
            SpiderAuto.enable(0, GROUP_HUGE_DEADLINE);
            SpiderKeys.removeAll(SpiderE2E.ME, GROUP_HUGE_DEADLINE);

            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            long dayH = SpiderV2Manager.serverNowSeconds(0);
            int pkBeforeHuge = SpiderV2Manager.deviceState(SpiderE2E.ME).currentPreKeyId;
            SpiderV2Engine.PreKeyMeta pkMetaH = SpiderV2Manager.deviceState(SpiderE2E.ME).preKeys.get(pkBeforeHuge);
            long hugeWakeSec = Math.max(20L * 86400L, ((pkMetaH != null ? pkMetaH.createdAt : dayH) - dayH) + 20L * 86400L);

            resetMockTelegram();
            mockHugeVirtualDialog = GROUP_HUGE_DEADLINE;
            mockHugeVirtualDate = (int) (dayH + 15L * 86400L);
            mockHistoryActive = true;
            SpiderE2E.connected = true;

            SpiderV2Manager.setLastSyncedAtForTest(SpiderE2E.ME, dayH);
            SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
            SpiderV2Manager.setTestClockOffsetSeconds(hugeWakeSec);
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            SpiderV2Manager.onTelegramSynced(0);

            SpiderE2E.await("B-Step0-3b: pass 1 hits 100-page boundary on oversized dialog", 40000,
                    () -> {
                        AtomicInteger c = mockHistoryCallsByDialog.get(GROUP_HUGE_DEADLINE);
                        return c != null && c.get() >= 100;
                    },
                    () -> "calls=" + mockHistoryCallsByDialog.get(GROUP_HUGE_DEADLINE));
            SpiderE2E.sleep(600);

            boolean heldAfterPass1 = !SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                    && SpiderV2Manager.storeFor(SpiderE2E.ME).loadPreKey(pkBeforeHuge) != null;

            // Advance +8 days past the 7-day hold deadline -> oversized dialog must stop blocking pre-key cleanup!
            SpiderV2Manager.setTestClockOffsetSeconds(hugeWakeSec + 8L * 86400L);
            SpiderV2Manager.clearMarkSyncedThrottleForTest(SpiderE2E.ME);
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            SpiderV2Manager.onTelegramSynced(0);

            SpiderE2E.await("B-Step0-3b: after 7-day hold deadline oversized dialog stops blocking markSynced", 20000,
                    () -> SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                            && SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt >= dayH + hugeWakeSec + 7L * 86400L,
                    () -> "tgSynced=" + SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME)
                            + " lastSync=" + SpiderV2Manager.deviceState(SpiderE2E.ME).lastSyncedAt
                            + " calls=" + mockHistoryCallsByDialog.get(GROUP_HUGE_DEADLINE));

            SpiderE2E.check("B-Step0-3b: oversized dialog holds pre-key at page cap and releases after 7-day deadline",
                    heldAfterPass1 && SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME),
                    "heldAfterPass1=" + heldAfterPass1 + " tgSynced=" + SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME));
        } finally {
            resetMockTelegram();
            SpiderE2E.connected = false;
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            for (long d : new long[]{GROUP_DEEP_105, GROUP_HUGE_DEADLINE}) {
                SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, d);
                SpiderAuto.disable(0, d);
                SpiderKeys.removeAll(SpiderE2E.ME, d);
            }
        }
    }

    private static void testTwoPhaseCatchupAfterShutdown2dAnd8d() throws Exception {
        runTwoPhaseCatchupShutdownCase(GROUP_CATCHUP_2D_ID, "Догрузка 2 дня", 91401L, 2, "B-Catchup-2d");
        runTwoPhaseCatchupShutdownCase(GROUP_CATCHUP_8D_ID, "Догрузка 8 дней", 91402L, 8, "B-Catchup-8d");
    }

    private static void runTwoPhaseCatchupShutdownCase(long channelId, String title, long carolDeviceId,
                                                       int offlineDaysAfterPause, String label) throws Exception {
        long dialogId = -channelId;
        SpiderE2E.log("== " + label + ": mid-catchup shutdown for " + offlineDaysAfterPause + "d with new KEYS_V2 above cursor");
        registerGroupInApp(channelId, title, PEER_CAROL, "Кэрол", "Пауза");
        try {
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderAuto.enable(0, dialogId);
            long wireChat = Spidergram.wireChatId(SpiderE2E.ME, dialogId);
            FictionalV2Peer carol = new FictionalV2Peer(PEER_CAROL, carolDeviceId);
            carol.storage.backfillComplete.add(wireChat);
            carol.engine.initFreshV2Chat(wireChat, false);

            long realNow = SpiderV2Manager.serverNowSeconds(0);
            SpiderV2Engine.DeviceState ds0 = SpiderV2Manager.deviceState(SpiderE2E.ME);
            SpiderV2Engine.PreKeyMeta pkMeta0 = ds0.preKeys.get(ds0.currentPreKeyId);
            long baseDay = Math.max(realNow, pkMeta0 != null ? pkMeta0.createdAt : realNow);

            carol.clockOverrideSec = baseDay;
            hear(carol.engine, wireChat, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, dialogId));
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, dialogId, PEER_CAROL, carol.announceWire(wireChat, false), (int) baseDay, false, null);
            TLRPC.TL_message pinC = SpiderE2E.message(dialogId, PEER_CAROL, 62500 + offlineDaysAfterPause, SpiderControl.announce(
                    new SpiderControl.Identity(carol.asControlBundle(), carol.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                    wireChat, (int) baseDay), (int) baseDay);
            SpiderAuto.onControl(SpiderE2E.ME, pinC, dialogId, PEER_CAROL);
            SpiderAuto.approve(0, dialogId, carol.key());
            SpiderKeys.removeAll(SpiderE2E.ME, dialogId);

            // Day +1: Carol rotates oldRot -> KEYS_V2 sits at msgId 1001 beneath 5250 flood messages
            carol.clockOverrideSec = baseDay + 1L * 86400L;
            SpiderV2Engine.RotateResult oldRot = carol.engine.rotateEpoch(wireChat, true);
            confirmAll(carol.engine, wireChat, oldRot.epochId, oldRot.packets);
            String oldPlain = "Сообщение старой эпохи (" + offlineDaysAfterPause + "д)";
            byte[] oldBody = Spidergram.Body.pack(SpiderE2E.ME, oldPlain, new ArrayList<>(), null, null);
            String oldMsgWire = carol.engine.sendMessage(wireChat, SpiderCodec.CONTEXT_MESSAGE, oldBody, false, false, true).wire;

            List<TLRPC.Message> hist = new ArrayList<>(5265);
            int curId = 1000;
            hist.add(SpiderE2E.message(dialogId, PEER_CAROL, curId++, "До выключения", (int) (baseDay - 7200L)));
            for (String pkt : oldRot.packets) {
                hist.add(SpiderE2E.message(dialogId, PEER_CAROL, curId++, pkt, (int) (baseDay + 1L * 86400L)));
            }
            for (int i = 1; i <= 5248; i++) {
                hist.add(SpiderE2E.message(dialogId, PEER_CAROL, curId++, "Поток #" + i, (int) (baseDay + 1L * 86400L + i * 10L)));
            }
            int oldMsgId = curId++;
            hist.add(SpiderE2E.message(dialogId, PEER_CAROL, oldMsgId, oldMsgWire, (int) (baseDay + 2L * 86400L - 100L)));

            resetMockTelegram();
            mockHistoryByDialog.put(dialogId, hist);
            mockHistoryActive = true;
            SpiderE2E.connected = true;

            // Day +2: Pass 1 reads 100 pages (5000 msgs) and persists cursor, then app shuts down BEFORE pass 2
            SpiderV2Manager.setLastSyncedAtForTest(SpiderE2E.ME, baseDay);
            SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
            SpiderV2Manager.setTestClockOffsetSeconds((baseDay - realNow) + 2L * 86400L);
            SpiderV2Manager.onTelegramSynced(0);

            SpiderE2E.await(label + ": pass 1 hits 100-page boundary and pauses", 25000,
                    () -> mockHistoryCallsByDialog.get(dialogId) != null && mockHistoryCallsByDialog.get(dialogId).get() >= 100,
                    () -> "calls=" + mockHistoryCallsByDialog.get(dialogId));
            // Let page 100 callback persist catchup_cur before simulating shutdown (well inside 1200ms pass-2 delay)
            SpiderE2E.sleep(250);
            // Simulate immediate shutdown after pass 1 (drop connection & in-memory runtime, keeping SQLite cursor)
            SpiderV2Manager.onTelegramDisconnected(0);
            SpiderE2E.connected = false;
            SpiderE2E.sleep(200);
            SpiderV2Manager.dropRuntimeInMemoryForTest(SpiderE2E.ME);

            // While shut down for offlineDaysAfterPause days, Carol rotates NEW epoch above highWaterId
            long wakeSec = baseDay + (2L + offlineDaysAfterPause) * 86400L;
            carol.clockOverrideSec = wakeSec - 300L;
            SpiderV2Engine.RotateResult newRot = carol.engine.rotateEpoch(wireChat, true);
            confirmAll(carol.engine, wireChat, newRot.epochId, newRot.packets);
            String newPlain = "Пришло за " + offlineDaysAfterPause + " дней выключения";
            byte[] newBody = Spidergram.Body.pack(SpiderE2E.ME, newPlain, new ArrayList<>(), null, null);
            String newMsgWire = carol.engine.sendMessage(wireChat, SpiderCodec.CONTEXT_MESSAGE, newBody, false, false, true).wire;

            int topStart = curId + 10;
            for (String pkt : newRot.packets) {
                hist.add(SpiderE2E.message(dialogId, PEER_CAROL, topStart++, pkt, (int) (wakeSec - 300L)));
            }
            int newMsgId = topStart++;
            hist.add(SpiderE2E.message(dialogId, PEER_CAROL, newMsgId, newMsgWire, (int) (wakeSec - 60L)));
            hist.add(SpiderE2E.message(dialogId, PEER_CAROL, topStart++, "Самое свежее сообщение", (int) (wakeSec - 10L)));

            int callsBeforeWake = mockHistoryCallsByDialog.get(dialogId) == null ? 0 : mockHistoryCallsByDialog.get(dialogId).get();
            // Reopen app at wakeSec and trigger catch-up
            SpiderV2Manager.setTestClockOffsetSeconds(wakeSec - realNow);
            SpiderV2Manager.resetSyncFlagsForTest(SpiderE2E.ME);
            SpiderE2E.connected = true;
            SpiderV2Manager.onRelayPollFinished(SpiderE2E.ME, true);
            SpiderV2Manager.onTelegramSynced(0);

            SpiderE2E.await(label + ": catchup completes after wake", 35000,
                    () -> SpiderV2Manager.isTelegramSyncedForTest(SpiderE2E.ME),
                    () -> "callsAfter=" + ((mockHistoryCallsByDialog.get(dialogId) == null ? 0 : mockHistoryCallsByDialog.get(dialogId).get()) - callsBeforeWake)
                            + " newEp=" + SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, dialogId, newRot.epochId)
                            + " oldEp=" + SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, dialogId, oldRot.epochId));

            int callsAfterWake = (mockHistoryCallsByDialog.get(dialogId) == null ? 0 : mockHistoryCallsByDialog.get(dialogId).get()) - callsBeforeWake;
            boolean hasNewEp = SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, dialogId, newRot.epochId);
            boolean hasOldEp = SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, dialogId, oldRot.epochId);
            TLRPC.Message openedNew = SpiderE2E.fromTelegram(0, dialogId, PEER_CAROL, newMsgId, newMsgWire, (int) (wakeSec - 60L));
            TLRPC.Message openedOld = SpiderE2E.fromTelegram(0, dialogId, PEER_CAROL, oldMsgId, oldMsgWire, (int) (baseDay + 2L * 86400L - 100L));

            SpiderE2E.check(label + ": swept new top KEYS_V2 and finished downward scan after " + offlineDaysAfterPause + "d shutdown",
                    callsAfterWake > 0 && hasNewEp && hasOldEp
                            && newPlain.equals(openedNew.message)
                            && oldPlain.equals(openedOld.message),
                    "callsAfter=" + callsAfterWake + " newEp=" + hasNewEp + " oldEp=" + hasOldEp
                            + " newTxt=" + openedNew.message + " oldTxt=" + openedOld.message);
        } finally {
            resetMockTelegram();
            SpiderE2E.connected = false;
            SpiderV2Manager.setTestClockOffsetSeconds(0L);
            SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, dialogId);
            SpiderAuto.disable(0, dialogId);
            SpiderKeys.removeAll(SpiderE2E.ME, dialogId);
        }
    }

    // ---- Helpers --------------------------------------------------------------------------------

    private static void notifySent(long dialogId, int msgId, long randomId, String text) {
        TLRPC.TL_message m = SpiderE2E.message(dialogId, SpiderE2E.ME, msgId, text, SpiderE2E.now());
        m.random_id = randomId;
        m.out = true;
        Spidergram.onSent(0, null, m);
    }

    // ---- A key and what it opens, in any order ---------------------------------------------------

    private static final long GROUP_ORDER_ID = 1999000141L;
    private static final long GROUP_ORDER = -GROUP_ORDER_ID;
    private static final long GROUP_LOCKS_ID = 1999000142L;
    private static final long GROUP_LOCKS = -GROUP_LOCKS_ID;
    private static final long PEER_ORDER = 777060L;

    private static boolean opened(String wire, String text) {
        SpiderArchiveCodec.Record r = SpiderArchive.get(SpiderE2E.ME, SpiderRelayCodec.wireIdBytes(wire));
        Spidergram.Body b = r == null || r.body == null ? null : Spidergram.Body.unpack(r.body);
        return b != null && text.equals(b.text);
    }

    private static void testKeysInAnyOrder() throws Exception {
        SpiderE2E.log("== B-Keys: a key and its letter in any order");
        registerGroupInApp(GROUP_ORDER_ID, "Ключ и письмо", PEER_ORDER, "Эрин", "Тестова");
        SpiderAuto.enable(0, GROUP_ORDER);
        final long chat = Spidergram.wireChatId(SpiderE2E.ME, GROUP_ORDER);
        final FictionalV2Peer erin = new FictionalV2Peer(PEER_ORDER, 90055L);
        erin.storage.backfillComplete.add(chat);
        erin.engine.initFreshV2Chat(chat, false);
        hear(erin.engine, chat, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_ORDER));
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_ORDER, PEER_ORDER, erin.announceWire(chat, false), SpiderE2E.now(), false, null);
        TLRPC.TL_message pin = SpiderE2E.message(GROUP_ORDER, PEER_ORDER, 97001, SpiderControl.announce(
                new SpiderControl.Identity(erin.asControlBundle(), erin.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                chat, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pin, GROUP_ORDER, PEER_ORDER);
        SpiderAuto.approve(0, GROUP_ORDER, erin.key());
        SpiderV2Engine.RotateResult rot = erin.engine.rotateEpoch(chat, true);
        for (String packet : rot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_ORDER, PEER_ORDER, packet, SpiderE2E.now(), false, null);
        }
        confirmAll(erin.engine, chat, rot.epochId, rot.packets);
        SpiderE2E.check("B-Keys: the chat has its first key", SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_ORDER, rot.epochId), rot.reason);

        // The letter is found unreadable, then its key comes, and only then the letter is put among those that wait.
        rot = erin.engine.rotateEpoch(chat, true);
        confirmAll(erin.engine, chat, rot.epochId, rot.packets);
        final String late = say(erin, chat, "Записано после ключа");
        for (String packet : rot.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_ORDER, PEER_ORDER, packet, SpiderE2E.now(), false, null);
        }
        SpiderE2E.sleep(500);
        SpiderV2Manager.onUnknownEpoch(0, SpiderE2E.ME, GROUP_ORDER, late, 97002, PEER_ORDER, SpiderE2E.now(), false);
        SpiderE2E.await("B-Keys: a letter that began to wait after its key had come is opened", 10000, () -> opened(late, "Записано после ключа"), null);

        // The key is in the mailbox, but the database does not take it at first.
        SpiderV2Engine.EpochState before = erin.engine.activeSendEpoch(chat);
        rot = erin.engine.rotateEpoch(chat, true);
        confirmAll(erin.engine, chat, rot.epochId, rot.packets);
        final String kept = say(erin, chat, "Ключ не записался с первого раза");
        final byte[] keptEpoch = rot.epochId;
        SpiderV2Store.refuseForTest = "epoch_install";
        try {
            SpiderE2E.fromTelegram(0, GROUP_ORDER, PEER_ORDER, 97003, kept, SpiderE2E.now());
            for (String packet : rot.packets) {
                erin.postControlToRelay(before, packet);
            }
            SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_ORDER);
            SpiderE2E.sleep(1500);
            SpiderE2E.check("B-Keys: a key that was not written down does not count as taken",
                    !SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_ORDER, keptEpoch) && !opened(kept, "Ключ не записался с первого раза"), null);
        } finally {
            SpiderV2Store.refuseForTest = null;
        }
        SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_ORDER);
        SpiderE2E.await("B-Keys: it is taken later, and the letter is opened", 10000, () -> opened(kept, "Ключ не записался с первого раза"),
                () -> "installed " + SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_ORDER, keptEpoch));

        // The same with several readers of the mailbox at once: none takes the other's attempt for a success.
        int lost = 0;
        for (int i = 0; i < 12; i++) {
            before = erin.engine.activeSendEpoch(chat);
            rot = erin.engine.rotateEpoch(chat, true);
            confirmAll(erin.engine, chat, rot.epochId, rot.packets);
            SpiderV2Store.refuseForTest = "epoch_install";
            try {
                for (String packet : rot.packets) {
                    erin.postControlToRelay(before, packet);
                }
                Thread[] readers = new Thread[4];
                for (int n = 0; n < readers.length; n++) {
                    readers[n] = new Thread(() -> {
                        for (int k = 0; k < 4; k++) {
                            SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_ORDER);
                        }
                    });
                    readers[n].start();
                }
                for (Thread t : readers) {
                    t.join(20000);
                }
            } finally {
                SpiderV2Store.refuseForTest = null;
            }
            final byte[] wanted = rot.epochId;
            long from = System.currentTimeMillis();
            while (!SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_ORDER, wanted) && System.currentTimeMillis() - from < 4000) {
                SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_ORDER);
                SpiderE2E.sleep(50);
            }
            if (!SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_ORDER, wanted)) {
                lost++;
                for (String packet : rot.packets) { // the next round starts from a key that is there
                    SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_ORDER, PEER_ORDER, packet, SpiderE2E.now(), false, null);
                }
            }
        }
        SpiderE2E.check("B-Keys: several readers of the mailbox at once lose no key", lost == 0, "lost " + lost + " of 12");

        // Many times, with the letter and the key on their way at the same moment.
        StringBuilder bad = new StringBuilder();
        long slowest = 0;
        final int times = SpiderE2E.isWhole() ? 15 : 200;
        for (int i = 0; i < times; i++) {
            final SpiderV2Engine.EpochState box = erin.engine.activeSendEpoch(chat);
            final SpiderV2Engine.RotateResult r = erin.engine.rotateEpoch(chat, true);
            confirmAll(erin.engine, chat, r.epochId, r.packets);
            final String text = "Вперегонки " + i, wire = say(erin, chat, text);
            final Throwable[] failed = new Throwable[1];
            final int pause = i % 5 * 20;
            Thread keys = new Thread(() -> {
                try {
                    for (String packet : r.packets) {
                        erin.postControlToRelay(box, packet);
                    }
                    SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_ORDER);
                } catch (Throwable e) {
                    failed[0] = e;
                }
            });
            keys.start();
            SpiderE2E.sleep(pause);
            SpiderE2E.fromTelegram(0, GROUP_ORDER, PEER_ORDER, 97100 + i, wire, SpiderE2E.now());
            keys.join(20000);
            long from = System.currentTimeMillis();
            while (!opened(wire, text) && System.currentTimeMillis() - from < 5000) {
                SpiderE2E.sleep(50);
            }
            slowest = Math.max(slowest, System.currentTimeMillis() - from);
            if (!opened(wire, text)) {
                bad.append(i).append(": key ").append(SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_ORDER, r.epochId)).append(' ').append(failed[0])
                        .append(' ').append(SpiderRelay.lastErrorForTest());
                SpiderRelay.pollDialogForKeys(SpiderE2E.ME, GROUP_ORDER); // late or lost?
                bad.append(", after one more reading ").append(SpiderV2Manager.hasEpochInstalledForTest(SpiderE2E.ME, GROUP_ORDER, r.epochId)).append("; ");
            }
        }
        SpiderE2E.log("B-Keys: " + times + " times, the slowest " + slowest + " ms");
        SpiderE2E.check("B-Keys: the letter opens every time when it and its key come together", bad.length() == 0, bad);
        SpiderAuto.disable(0, GROUP_ORDER);
        SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, GROUP_ORDER);

        // An announcement comes at the moment when the protection is turned on and the first key is made.
        registerGroupInApp(GROUP_LOCKS_ID, "Включение защиты", PEER_ORDER, "Эрин", "Тестова");
        SpiderAuto.enable(0, GROUP_LOCKS);
        final String mine = SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_LOCKS);
        final int rounds = 20; // every key written makes the next one slower to write
        final int[] done = new int[3], refused = new int[1];
        final Runnable[] sides = {
                () -> {
                    synchronized (SpiderAuto.lock) { // as SpiderAuto does it
                        SpiderE2E.sleep(60); // the announcement is on its way in by now
                        SpiderKeys.generate(SpiderE2E.ME, GROUP_LOCKS);
                    }
                },
                () -> {
                    String said = SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_LOCKS, SpiderE2E.ME, mine, SpiderE2E.now(), false, null);
                    refused[0] += SpiderStrings.CONTROL_FORGED.equals(said) ? 1 : 0;
                },
                () -> {
                    SpiderKeys.generate(SpiderE2E.ME, GROUP_LOCKS);
                    SpiderCaps.everybodyHas(SpiderE2E.ME, GROUP_LOCKS, 1);
                },
        };
        final Thread[] threads = new Thread[sides.length];
        for (int n = 0; n < sides.length; n++) {
            final int side = n;
            threads[n] = new Thread(() -> {
                // the announcements go on for as long as keys are made
                while (done[side] < rounds || side == 1 && (threads[0].isAlive() || threads[2].isAlive())) {
                    sides[side].run();
                    done[side]++;
                    SpiderE2E.sleep(side == 1 ? 5 : 0);
                }
            }, "locks" + n);
        }
        for (Thread t : threads) {
            t.start();
        }
        final long until = System.currentTimeMillis() + 60000;
        StringBuilder where = new StringBuilder();
        for (Thread t : threads) {
            t.join(Math.max(1, until - System.currentTimeMillis()));
            if (t.isAlive()) {
                StackTraceElement[] at = t.getStackTrace();
                where.append(t.getName()).append(' ').append(t.getState()).append(' ')
                        .append(java.util.Arrays.asList(at).subList(0, Math.min(8, at.length))).append("; ");
            }
        }
        SpiderE2E.log("B-Keys: rounds " + java.util.Arrays.toString(done) + " in " + (System.currentTimeMillis() - until + 60000) + " ms");
        SpiderE2E.check("B-Keys: an announcement and the first key at the same moment do not stop each other",
                where.length() == 0 && refused[0] == 0, where + " refused " + refused[0]);
        SpiderAuto.disable(0, GROUP_LOCKS);
        SpiderKeys.removeAll(SpiderE2E.ME, GROUP_LOCKS);
        SpiderV2Manager.forgetChatCompletelyForTest(SpiderE2E.ME, GROUP_LOCKS);
    }

    private static String say(FictionalV2Peer who, long chat, String text) {
        return who.engine.sendMessage(chat, SpiderCodec.CONTEXT_MESSAGE, Spidergram.Body.pack(SpiderE2E.ME, text, new ArrayList<>(), null, null), false, false, true).wire;
    }

    /** The end of an account while its database is being tidied: nobody waits, and no file comes back. */
    private static void testLogoutWhileWriting() throws Exception {
        final long uid = 888777104L;
        long slowest = 0;
        int back = 0;
        for (int i = 0; i < 12; i++) {
            SpiderV2Store store = new SpiderV2Store(uid);
            SpiderV2Engine engine = new SpiderV2Engine(uid, store, () -> SpiderV2Manager.serverNowSeconds(0));
            engine.ensureInitialized(5000L + i);
            engine.initFreshV2Chat(-1999111333L, false); // this asks for the tidying in 250 ms
            SpiderE2E.sleep(235 + i * 3);
            long from = System.currentTimeMillis();
            SpiderArchive.forgetAccount(uid);
            slowest = Math.max(slowest, System.currentTimeMillis() - from);
            SpiderE2E.sleep(400);
            back += SpiderArchive.dbFile(uid).exists() ? 1 : 0;
            SpiderArchive.wipeForTest(uid);
        }
        SpiderE2E.check("B-logout: the end of an account does not wait for its database, and no file comes back", slowest < 3000 && back == 0, slowest + " ms, came back " + back);
    }

    private static final long GROUP_LATER_ID = 1999000140L;
    private static final long GROUP_LATER = -GROUP_LATER_ID;
    private static final long PEER_LATER = 777059L;

    /** SpiderE2ELater: a chat of its own, whose key changes while a message waits. */
    static void laterInNewEpoch() throws Exception {
        SpiderV2Manager.setTestFreshServerTime(true);
        SpiderV2Manager.setTestClockOffsetSeconds(0L);
        registerGroupInApp(GROUP_LATER_ID, "Тест отложенных v2", PEER_LATER, "Ева", "Тестова");
        SpiderE2E.ui(() -> SpiderAuto.enable(0, GROUP_LATER));
        long wireChatId = Spidergram.wireChatId(SpiderE2E.ME, GROUP_LATER);
        FictionalV2Peer eve = new FictionalV2Peer(PEER_LATER, 90044L);
        eve.storage.backfillComplete.add(wireChatId);
        eve.engine.initFreshV2Chat(wireChatId, false);
        hear(eve.engine, wireChatId, SpiderV2Manager.buildAnnounceWireForTest(SpiderE2E.ME, GROUP_LATER));
        SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_LATER, PEER_LATER, eve.announceWire(wireChatId, false), SpiderE2E.now(), false, null);
        TLRPC.TL_message pin = SpiderE2E.message(GROUP_LATER, PEER_LATER, 98790, SpiderControl.announce(
                new SpiderControl.Identity(eve.asControlBundle(), eve.engine.deviceState().ed25519Priv, new byte[32], new byte[0]),
                wireChatId, SpiderE2E.now()), SpiderE2E.now());
        SpiderAuto.onControl(SpiderE2E.ME, pin, GROUP_LATER, PEER_LATER);
        SpiderAuto.approve(0, GROUP_LATER, eve.key());
        SpiderV2Engine.RotateResult first = eve.engine.rotateEpoch(wireChatId, true); // hers is what moves the chat to epochs
        for (String packet : first.packets) {
            SpiderV2Manager.onControlV2(0, SpiderE2E.ME, GROUP_LATER, PEER_LATER, packet, SpiderE2E.now(), false, null);
        }
        mockSendActive = true;
        mockSendTargetDialogs.add(GROUP_LATER);
        try {
            SpiderV2Manager.rotateEpoch(0, SpiderE2E.ME, GROUP_LATER, true, null);
            SpiderE2E.await("later: the chat has a key", 30000, () -> SpiderV2Manager.hasSendableV2Epoch(SpiderE2E.ME, GROUP_LATER), () -> first.reason + " v2 " + SpiderV2Manager.isV2Chat(SpiderE2E.ME, GROUP_LATER));
            SpiderE2E.sleep(1500);
            SpiderE2ELater.inNewEpoch(GROUP_LATER, () -> SpiderV2Manager.rotateEpoch(0, SpiderE2E.ME, GROUP_LATER, true, null));
        } finally {
            mockSendTargetDialogs.remove(GROUP_LATER);
            mockSendActive = false;
        }
    }

    private static void registerGroupInApp(long channelId, String title, long peerUid, String first, String last) {
        final long dialogId = -channelId;
        final int seedDate = SpiderE2E.now() - 3600;
        final TLRPC.TL_channel ch = SpiderE2E.group();
        ch.id = channelId;
        ch.title = title;
        ch.creator = true;
        final TLRPC.TL_user peerUser = SpiderE2E.user(peerUid, first, last, "user_" + peerUid);

        final TLRPC.TL_messages_dialogs pack = new TLRPC.TL_messages_dialogs();
        pack.chats.add(ch);
        pack.users.add(peerUser);
        final TLRPC.TL_dialog d = new TLRPC.TL_dialog();
        d.id = dialogId;
        d.peer = new TLRPC.TL_peerChannel();
        d.peer.channel_id = channelId;
        d.pts = 1;
        d.flags |= 1;
        d.top_message = 1;
        d.read_inbox_max_id = 1;
        d.read_outbox_max_id = 1;
        d.notify_settings = new TLRPC.TL_peerNotifySettings();
        d.last_message_date = seedDate;
        pack.dialogs.add(d);
        pack.messages.add(SpiderE2E.message(dialogId, peerUid, 1, "Чат создан", seedDate));

        MessagesStorage storage = MessagesStorage.getInstance(0);
        storage.putUsersAndChats(pack.users, pack.chats, true, true);
        SpiderE2E.ui(() -> {
            MessagesController.getInstance(0).putChats(pack.chats, false);
            MessagesController.getInstance(0).putUsers(pack.users, false);
            MessagesController.getInstance(0).dialogs_dict.put(dialogId, d);
        });
        storage.putDialogs(pack, 0);
        CountDownLatch latch = new CountDownLatch(1);
        storage.getStorageQueue().postRunnable(latch::countDown);
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        SpiderE2E.sleep(150);
    }

    private static void seedBadgeMessagesInChat(long dialogId) throws Exception {
        int base = SpiderE2E.now() - 300;
        ArrayList<TLRPC.Message> list = new ArrayList<>();

        TLRPC.TL_message m1 = SpiderE2E.message(dialogId, PEER_BOB, 98901, "Обычное защищённое v2 сообщение", base);
        SpiderMarks.mark(SpiderE2E.ME, dialogId, 98901);
        list.add(m1);

        TLRPC.TL_message m2 = SpiderE2E.message(dialogId, PEER_BOB, 98902, "Пришло со старого телефона", base + 10);
        SpiderMarks.replaceFlags(SpiderE2E.ME, dialogId, 98902, SpiderMarks.FLAG_LEGACY_FORMAT);
        list.add(m2);

        TLRPC.TL_message m3 = SpiderE2E.message(dialogId, PEER_BOB, 98903, SpiderStrings.V2_AUTHOR_UNVERIFIED, base + 20);
        SpiderMarks.replaceFlags(SpiderE2E.ME, dialogId, 98903, SpiderMarks.FLAG_AUTHOR_UNVERIFIED);
        list.add(m3);

        TLRPC.TL_message m4 = SpiderE2E.message(dialogId, PEER_BOB, 98904, "История из архива админа без подписи", base + 30);
        SpiderMarks.replaceFlags(SpiderE2E.ME, dialogId, 98904, SpiderMarks.FLAG_ADMIN_TRANSFERRED);
        list.add(m4);

        TLRPC.TL_message m5 = SpiderE2E.message(dialogId, PEER_BOB, 98905, SpiderStrings.V2_UNAVAILABLE, base + 40);
        list.add(m5);

        putMessagesSync(dialogId, list);
    }

    private static void putMessagesSync(long dialogId, ArrayList<TLRPC.Message> list) throws Exception {
        MessagesStorage storage = MessagesStorage.getInstance(0);
        CountDownLatch latch = new CountDownLatch(1);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                storage.putMessages(list, false, false, false, 0, 0, 0);
                if (!list.isEmpty()) {
                    int lastId = list.get(list.size() - 1).id;
                    try {
                        storage.getDatabase().executeFast(
                                "UPDATE dialogs SET unread_count = 0, inbox_max = " + lastId
                                        + ", outbox_max = " + lastId + " WHERE did = " + dialogId
                        ).stepThis().dispose();
                    } catch (Throwable ignore) {
                    }
                }
            } finally {
                latch.countDown();
            }
        });
        latch.await(15, TimeUnit.SECONDS);
        if (!list.isEmpty()) {
            final TLRPC.Message last = list.get(list.size() - 1);
            SpiderE2E.ui(() -> {
                TLRPC.Dialog d = MessagesController.getInstance(0).dialogs_dict.get(dialogId);
                if (d != null) {
                    d.top_message = last.id;
                    d.read_inbox_max_id = last.id;
                    d.read_outbox_max_id = last.id;
                    d.last_message_date = last.date;
                    d.unread_count = 0;
                }
            });
        }
        SpiderE2E.sleep(200);
    }

    private static boolean fileContains(File f, byte[] needle) throws Exception {
        if (f == null || !f.exists() || f.length() == 0 || needle == null || needle.length == 0) {
            return false;
        }
        byte[] data = new byte[(int) f.length()];
        try (FileInputStream fis = new FileInputStream(f)) {
            int off = 0;
            while (off < data.length) {
                int r = fis.read(data, off, data.length - off);
                if (r < 0) break;
                off += r;
            }
        }
        outer:
        for (int i = 0; i <= data.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
