/*
 * Spidergram: who manages a group and who is in it, as the server says right now.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.os.SystemClock;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.OutputSerializedData;
import org.telegram.tgnet.TLRPC;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The lists the app keeps for its screens may come from its database and be old. A decision about devices needs
 * a list that was asked for a moment ago, so this one asks for itself and forgets the answer soon.
 */
final class SpiderRoles {

    /** A list older than this does not decide anything. */
    static final long FRESH_MS = 5L * 60_000L;
    private static final long ASK_AGAIN_MS = 20_000L;

    /** What {@link SpiderV2Manager#onServerSays} hears about a person: one of {@code SpiderV2Engine.SAYS_*}. */
    interface Answer {
        void says(long userId, int what, long askedAt);
    }

    /** Emulator checks have no server to ask. Returns one of {@code SpiderV2Engine.SAYS_*}, or -1 if there is no answer. */
    interface TestServer {
        int says(long ownerUid, long dialogId, long userId);
    }

    static volatile TestServer testServer;

    private static final class Known {
        final Set<Long> admins;
        final long askedAtMs;

        Known(Set<Long> admins, long askedAtMs) {
            this.admins = admins;
            this.askedAtMs = askedAtMs;
        }
    }

    private static final Map<String, Known> known = new ConcurrentHashMap<>();
    private static final Map<String, Long> asked = new ConcurrentHashMap<>();

    private static final Set<String> unknownForTest = ConcurrentHashMap.newKeySet(); // test branch

    private SpiderRoles() {
    }

    private static String key(long ownerUid, long dialogId) {
        return ownerUid + ":" + dialogId;
    }

    /** What is known now. The answer does not change while a packet is being looked at. */
    static SpiderV2Engine.Roles of(long ownerUid, long dialogId) {
        Known k = known.get(key(ownerUid, dialogId));
        if (k == null && SpiderE2E.isOn() && !unknownForTest.contains(key(ownerUid, dialogId))) { // test branch: made-up groups are managed by all
            return new SpiderV2Engine.Roles() {
                @Override
                public boolean known() {
                    return true;
                }

                @Override
                public boolean isAdmin(long userId) {
                    return true;
                }
            };
        }
        final Set<Long> admins = k != null && SystemClock.elapsedRealtime() - k.askedAtMs <= FRESH_MS ? k.admins : null;
        return new SpiderV2Engine.Roles() {
            @Override
            public boolean known() {
                return admins != null;
            }

            @Override
            public boolean isAdmin(long userId) {
                return admins != null && admins.contains(userId);
            }
        };
    }

    /** False if the same was asked a moment ago. */
    private static boolean mayAsk(String what) {
        long now = SystemClock.elapsedRealtime();
        Long before = asked.get(what);
        if (before != null && now - before < ASK_AGAIN_MS) {
            return false;
        }
        asked.put(what, now);
        return true;
    }

    /** In how many milliseconds the same may be asked again. */
    private static long askAgainIn(String what) {
        Long before = asked.get(what);
        return before == null ? 0L : Math.max(0L, before + ASK_AGAIN_MS - SystemClock.elapsedRealtime());
    }

    /** Asks for the admins; {@link SpiderV2Manager#onGroupKnown} hears when they are here. */
    static void ask(int account, long ownerUid, long dialogId) {
        if (account < 0 || ownerUid == 0 || dialogId >= 0 || !mayAsk(key(ownerUid, dialogId))) {
            return;
        }
        try {
            final long startedMs = SystemClock.elapsedRealtime();
            final long startedAt = SpiderV2Manager.serverNowSeconds(account);
            MessagesController controller = MessagesController.getInstance(account);
            TLRPC.Chat chat = controller.getChat(-dialogId);
            if (chat == null) {
                asked.remove(key(ownerUid, dialogId));
                return;
            }
            if (ChatObject.isChannel(chat)) {
                TLRPC.TL_channels_getParticipants req = new TLRPC.TL_channels_getParticipants();
                req.channel = MessagesController.getInputChannel(chat);
                req.filter = new TLRPC.TL_channelParticipantsAdmins();
                req.limit = 100;
                ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                    if (!(response instanceof TLRPC.TL_channels_channelParticipants)) {
                        return;
                    }
                    HashSet<Long> admins = new HashSet<>();
                    for (TLRPC.ChannelParticipant p : ((TLRPC.TL_channels_channelParticipants) response).participants) {
                        if (p instanceof TLRPC.TL_channelParticipantAdmin || p instanceof TLRPC.TL_channelParticipantCreator) {
                            admins.add(p.peer != null ? org.telegram.messenger.MessageObject.getPeerId(p.peer) : p.user_id);
                        }
                    }
                    learn(account, ownerUid, dialogId, admins, null, startedMs, startedAt);
                });
            } else {
                TLRPC.TL_messages_getFullChat req = new TLRPC.TL_messages_getFullChat();
                req.chat_id = -dialogId;
                ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                    if (!(response instanceof TLRPC.TL_messages_chatFull)) {
                        return;
                    }
                    TLRPC.ChatFull full = ((TLRPC.TL_messages_chatFull) response).full_chat;
                    if (full == null || full.participants == null || full.participants.participants == null || full.participants.participants.isEmpty()) {
                        return;
                    }
                    HashSet<Long> admins = new HashSet<>();
                    HashSet<Long> members = new HashSet<>();
                    for (TLRPC.ChatParticipant p : full.participants.participants) {
                        members.add(p.user_id);
                        if (p instanceof TLRPC.TL_chatParticipantAdmin || p instanceof TLRPC.TL_chatParticipantCreator) {
                            admins.add(p.user_id);
                        }
                    }
                    learn(account, ownerUid, dialogId, admins, members, startedMs, startedAt);
                });
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /**
     * Asks whether these people are in the group. The same is asked at most once in {@link #ASK_AGAIN_MS}: returns in how
     * many milliseconds this is to be called again for those who could not be asked now, 0 if everybody was.
     *
     * @param seenIn the service message about a person, for those whom this phone knows from nowhere else
     */
    static long askMembers(int account, long ownerUid, long dialogId, Map<Long, Integer> seenIn, Answer answer) {
        if (account < 0 || ownerUid == 0 || dialogId >= 0 || seenIn.isEmpty()) {
            return 0L;
        }
        final long startedAt = SpiderV2Manager.serverNowSeconds(account);
        long again = 0L;
        final TestServer test = testServer;
        if (test != null) {
            for (long userId : seenIn.keySet()) {
                int what = test.says(ownerUid, dialogId, userId);
                if (what >= 0) {
                    answer.says(userId, what, startedAt);
                } else {
                    again = ASK_AGAIN_MS;
                }
            }
            return again;
        }
        try {
            MessagesController controller = MessagesController.getInstance(account);
            TLRPC.Chat chat = controller.getChat(-dialogId);
            if (chat == null) {
                chat = MessagesStorage.getInstance(account).getChatSync(-dialogId);
            }
            if (chat == null) {
                return ASK_AGAIN_MS;
            }
            if (!ChatObject.isChannel(chat)) {
                String what = key(ownerUid, dialogId) + ":all";
                if (!mayAsk(what)) {
                    return askAgainIn(what);
                }
                TLRPC.TL_messages_getFullChat req = new TLRPC.TL_messages_getFullChat();
                req.chat_id = -dialogId;
                final Set<Long> about = new HashSet<>(seenIn.keySet());
                ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                    TLRPC.ChatFull full = response instanceof TLRPC.TL_messages_chatFull ? ((TLRPC.TL_messages_chatFull) response).full_chat : null;
                    TLRPC.ChatParticipants all = full == null ? null : full.participants;
                    boolean listed = all != null && !(all instanceof TLRPC.TL_chatParticipantsForbidden) && all.participants != null && !all.participants.isEmpty();
                    if (!listed && !(full != null || isRefusal(error))) {
                        return; // asked again later
                    }
                    HashSet<Long> members = new HashSet<>();
                    for (int i = 0; listed && i < all.participants.size(); i++) {
                        members.add(all.participants.get(i).user_id);
                    }
                    for (long userId : about) {
                        answer.says(userId, !listed ? SpiderV2Engine.SAYS_NOTHING
                                : members.contains(userId) ? SpiderV2Engine.SAYS_PRESENT : SpiderV2Engine.SAYS_ABSENT, startedAt);
                    }
                });
                return 0L;
            }
            for (Map.Entry<Long, Integer> e : seenIn.entrySet()) {
                final long userId = e.getKey();
                String what = key(ownerUid, dialogId) + ":" + userId;
                if (!mayAsk(what)) {
                    long in = askAgainIn(what);
                    again = again == 0L ? in : Math.min(again, in);
                    continue;
                }
                TLRPC.User user = controller.getUser(userId);
                if (user == null) {
                    user = MessagesStorage.getInstance(account).getUserSync(userId);
                }
                TLRPC.TL_channels_getParticipant req = new TLRPC.TL_channels_getParticipant();
                req.channel = MessagesController.getInputChannel(chat);
                if (user != null && (user.access_hash != 0 || user.self)) {
                    req.participant = MessagesController.getInputPeer(user);
                } else if (e.getValue() != 0) {
                    PeerFromMessage from = new PeerFromMessage();
                    from.group = MessagesController.getInputPeer(chat);
                    from.msgId = e.getValue();
                    from.user_id = userId;
                    req.participant = from;
                } else {
                    again = again == 0L ? ASK_AGAIN_MS : Math.min(again, ASK_AGAIN_MS);
                    continue;
                }
                ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                    if (SpiderLab.ON) {
                        if (response instanceof TLRPC.TL_channels_channelParticipant) {
                            TLRPC.ChannelParticipant cp = ((TLRPC.TL_channels_channelParticipant) response).participant;
                            boolean bannedView = cp instanceof TLRPC.TL_channelParticipantBanned
                                    && (cp.banned_rights == null || cp.banned_rights.view_messages);
                            android.util.Log.i("SpiderLab", "channels.getParticipant OK channel=" + (-dialogId)
                                    + " user=" + userId
                                    + " class=" + (cp == null ? "null" : cp.getClass().getSimpleName())
                                    + " left=" + (cp != null && cp.left)
                                    + " bannedView=" + bannedView
                                    + " isThere=" + (cp != null && isThere(cp)));
                        } else if (error != null) {
                            android.util.Log.i("SpiderLab", "channels.getParticipant ERR channel=" + (-dialogId)
                                    + " user=" + userId
                                    + " code=" + error.code
                                    + " text=" + error.text
                                    + " isRefusal=" + isRefusal(error));
                        } else {
                            android.util.Log.i("SpiderLab", "channels.getParticipant OTHER channel=" + (-dialogId)
                                    + " user=" + userId
                                    + " resp=" + (response == null ? "null" : response.getClass().getSimpleName()));
                        }
                    }
                    if (response instanceof TLRPC.TL_channels_channelParticipant && ((TLRPC.TL_channels_channelParticipant) response).participant != null) {
                        answer.says(userId, isThere(((TLRPC.TL_channels_channelParticipant) response).participant)
                                ? SpiderV2Engine.SAYS_PRESENT : SpiderV2Engine.SAYS_ABSENT, startedAt);
                    } else if (error != null && "USER_NOT_PARTICIPANT".equals(error.text)) {
                        answer.says(userId, SpiderV2Engine.SAYS_ABSENT, startedAt);
                    } else if (isRefusal(error)) {
                        // The list of the group is hidden, but its admins are named to everybody.
                        askAdmins(account, req.channel, (admins) -> {
                            int verdict = admins != null && admins.contains(userId)
                                    ? SpiderV2Engine.SAYS_PRESENT : SpiderV2Engine.SAYS_NOTHING;
                            if (SpiderLab.ON) {
                                android.util.Log.i("SpiderLab", "channels.getParticipant admins-fallback channel=" + (-dialogId)
                                        + " user=" + userId + " admins=" + admins + " verdict=" + verdict);
                            }
                            answer.says(userId, verdict, startedAt);
                        });
                    }
                });
            }
        } catch (Throwable e) {
            FileLog.e(e);
            return ASK_AGAIN_MS;
        }
        return again;
    }

    /** {@code inputPeerUserFromMessage}: a person this phone knows only from a message of the group. */
    private static final class PeerFromMessage extends TLRPC.InputPeer {
        TLRPC.InputPeer group;
        int msgId;

        @Override
        public void serializeToStream(OutputSerializedData stream) {
            stream.writeInt32(0xa87b0a1c);
            group.serializeToStream(stream);
            stream.writeInt32(msgId);
            stream.writeInt64(user_id);
        }
    }

    /** Whoever only may not write is in the group all the same. */
    private static boolean isThere(TLRPC.ChannelParticipant p) {
        return !(p instanceof TLRPC.TL_channelParticipantLeft)
                && !(p instanceof TLRPC.TL_channelParticipantBanned && (p.left || p.banned_rights == null || p.banned_rights.view_messages));
    }

    /** The server has understood the question and does not answer it. No connection, "too often" and its own faults are not that. */
    private static boolean isRefusal(TLRPC.TL_error error) {
        return error != null && (error.code == 400 || error.code == 403 || error.code == 406);
    }

    private interface Admins {
        void are(Set<Long> admins);
    }

    private static void askAdmins(int account, TLRPC.InputChannel channel, Admins then) {
        TLRPC.TL_channels_getParticipants req = new TLRPC.TL_channels_getParticipants();
        req.channel = channel;
        req.filter = new TLRPC.TL_channelParticipantsAdmins();
        req.limit = 100;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (response instanceof TLRPC.TL_channels_channelParticipants) {
                HashSet<Long> admins = new HashSet<>();
                for (TLRPC.ChannelParticipant p : ((TLRPC.TL_channels_channelParticipants) response).participants) {
                    admins.add(p.peer != null ? org.telegram.messenger.MessageObject.getPeerId(p.peer) : p.user_id);
                }
                then.are(admins);
            } else if (isRefusal(error)) {
                then.are(null);
            }
        });
    }

    private static void learn(int account, long ownerUid, long dialogId, Set<Long> admins, Set<Long> members, long startedMs, long startedAt) {
        known.put(key(ownerUid, dialogId), new Known(admins, startedMs));
        SpiderV2Manager.onGroupKnown(account, ownerUid, dialogId, members, startedAt);
    }

    static void forgetAccount(long ownerUid) {
        String prefix = ownerUid + ":";
        known.keySet().removeIf(k -> k.startsWith(prefix));
        asked.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /** Emulator checks have no server to ask: {@code null} means that the list is not known. */
    static void setForTest(long ownerUid, long dialogId, Set<Long> admins) {
        unknownForTest.remove(key(ownerUid, dialogId));
        if (admins == null) {
            unknownForTest.add(key(ownerUid, dialogId));
            known.remove(key(ownerUid, dialogId));
        } else {
            known.put(key(ownerUid, dialogId), new Known(new HashSet<>(admins), SystemClock.elapsedRealtime()));
        }
    }
}
