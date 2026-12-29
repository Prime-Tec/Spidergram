/*
 * Spidergram: who manages a group and who is in it, as the server says right now.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.os.SystemClock;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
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

    /** Asks whether this person is in the group: the message that they are back may never come. */
    static void askMember(int account, long ownerUid, long dialogId, long userId) {
        if (account < 0 || ownerUid == 0 || dialogId >= 0 || userId <= 0) {
            return;
        }
        try {
            MessagesController controller = MessagesController.getInstance(account);
            TLRPC.Chat chat = controller.getChat(-dialogId);
            if (chat == null) {
                return;
            }
            if (!ChatObject.isChannel(chat)) {
                ask(account, ownerUid, dialogId); // the answer about a basic group names everybody
                return;
            }
            if (controller.getUser(userId) == null || !mayAsk(key(ownerUid, dialogId) + ":" + userId)) {
                return;
            }
            final long startedAt = SpiderV2Manager.serverNowSeconds(account);
            TLRPC.TL_channels_getParticipant req = new TLRPC.TL_channels_getParticipant();
            req.channel = MessagesController.getInputChannel(chat);
            req.participant = controller.getInputPeer(userId);
            ConnectionsManager.getInstance(account).sendRequest(req, (TLObject response, TLRPC.TL_error error) -> {
                if (!(response instanceof TLRPC.TL_channels_channelParticipant)) {
                    return;
                }
                TLRPC.ChannelParticipant p = ((TLRPC.TL_channels_channelParticipant) response).participant;
                if (p == null || p instanceof TLRPC.TL_channelParticipantLeft || p instanceof TLRPC.TL_channelParticipantBanned) {
                    return;
                }
                HashSet<Long> members = new HashSet<>();
                members.add(userId);
                SpiderV2Manager.onGroupKnown(account, ownerUid, dialogId, members, startedAt);
            });
        } catch (Throwable e) {
            FileLog.e(e);
        }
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
