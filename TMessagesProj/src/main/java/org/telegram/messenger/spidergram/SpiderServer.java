/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Answers, on this phone, what the app asks Telegram's servers about messages they have never seen:
 * those that went through the backup channel (here they have negative ids). To the app such a message
 * is then like any other: its reactions, edits and the list of its readers go the usual way, and this
 * class passes them on through the channel. The same for encrypted messages that are on Telegram while
 * Telegram cannot be reached: nobody has to wait until it can.
 */
final class SpiderServer {

    private SpiderServer() {
    }

    /** The answer (a TL_error if it cannot be done), or null if the request goes to Telegram. Network thread. */
    static TLObject answer(int account, TLObject request) {
        TLObject board = SpiderBoards.answer(account, request);
        if (board != null) {
            return board;
        }
        if (request instanceof TLRPC.TL_messages_sendReaction) {
            return react(account, (TLRPC.TL_messages_sendReaction) request);
        } else if (request instanceof TLRPC.TL_messages_editMessage) {
            return edit(account, (TLRPC.TL_messages_editMessage) request);
        } else if (request instanceof TLRPC.TL_messages_sendScheduledMessages) {
            TLRPC.TL_messages_sendScheduledMessages r = (TLRPC.TL_messages_sendScheduledMessages) request;
            SpiderLater.numbers(account, org.telegram.messenger.DialogObject.getPeerDialogId(r.peer), r.id);
            return r.id.isEmpty() ? done(account) : null;
        } else if (request instanceof TLRPC.TL_messages_deleteScheduledMessages) {
            TLRPC.TL_messages_deleteScheduledMessages r = (TLRPC.TL_messages_deleteScheduledMessages) request;
            SpiderLater.numbers(account, org.telegram.messenger.DialogObject.getPeerDialogId(r.peer), r.id);
            return r.id.isEmpty() ? done(account) : null;
        } else if (request instanceof TLRPC.TL_messages_getMessageEditData) {
            TLRPC.TL_messages_getMessageEditData r = (TLRPC.TL_messages_getMessageEditData) request;
            return isOurs(account, r.peer, r.id) ? new TLRPC.TL_messages_messageEditData() : null;
        } else if (request instanceof TLRPC.TL_messages_getMessageReadParticipants) {
            return readers(account, (TLRPC.TL_messages_getMessageReadParticipants) request);
        } else if (request instanceof TLRPC.TL_messages_getOutboxReadDate) {
            return readDate(account, (TLRPC.TL_messages_getOutboxReadDate) request);
        } else if (request instanceof TLRPC.TL_messages_getMessageReactionsList) {
            return reactions(account, (TLRPC.TL_messages_getMessageReactionsList) request);
        } else if (request instanceof TLRPC.TL_channels_readMessageContents) {
            return dropLocal(((TLRPC.TL_channels_readMessageContents) request).id) ? new TLRPC.TL_boolTrue() : null;
        } else if (request instanceof TLRPC.TL_messages_readMessageContents) {
            if (!dropLocal(((TLRPC.TL_messages_readMessageContents) request).id)) {
                return null;
            }
            TLRPC.TL_messages_affectedMessages a = new TLRPC.TL_messages_affectedMessages();
            a.pts = MessagesStorage.getInstance(account).getLastPtsValue(); // nothing has happened on the server
            return a;
        }
        return null;
    }

    /** An encrypted message that Telegram does not have, or cannot be asked about now. */
    private static boolean isOurs(int account, TLRPC.InputPeer peer, int id) {
        long dialogId = org.telegram.messenger.DialogObject.getPeerDialogId(peer);
        long uid = SpiderKeys.uidOf(account);
        return dialogId != 0 && SpiderKeys.hasKeysForUid(uid, dialogId) && SpiderRelay.wireOf(uid, dialogId, id) != null && (id < 0 || SpiderRelay.telegramDown(account));
    }

    private static TLRPC.TL_updates done(int account) {
        return new TLRPC.TL_updates(); // what changed is applied by SpiderChanges
    }

    static TLRPC.TL_error error(String text) {
        TLRPC.TL_error e = new TLRPC.TL_error();
        e.code = 400;
        e.text = text;
        return e;
    }

    /** Takes ids of this phone out of a list for Telegram; true if nothing is left to ask. */
    private static boolean dropLocal(ArrayList<Integer> ids) {
        boolean any = false;
        for (int i = ids.size() - 1; i >= 0; i--) {
            if (ids.get(i) < 0) {
                ids.remove(i);
                any = true;
            }
        }
        return any && ids.isEmpty();
    }

    private static TLObject react(int account, TLRPC.TL_messages_sendReaction r) {
        long dialogId = org.telegram.messenger.DialogObject.getPeerDialogId(r.peer);
        long me = UserConfig.getInstance(account).getClientUserId();
        String id = dialogId == 0 || !SpiderKeys.hasKeysForUid(me, dialogId) ? null : SpiderRelay.wireOf(me, dialogId, r.msg_id);
        if (id == null) {
            return null;
        }
        boolean telegram = r.msg_id > 0 && !SpiderRelay.telegramDown(account);
        if (telegram && SpiderNotes.isDisguised(account, dialogId)) {
            return null; // the mailbox would say who it is
        }
        ArrayList<SpiderRelayCodec.Reaction> list = SpiderChanges.fromTelegram(r.reaction);
        ArrayList<TLRPC.Reaction> takes = new ArrayList<>();
        ArrayList<TLRPC.Reaction> sells = new ArrayList<>();
        SpiderNotes.split(account, dialogId, r.reaction, takes, sells);
        boolean partly = telegram && !sells.isEmpty(); // the rest Telegram gives only to those who pay, so it does not hear of it
        for (int i = 0; partly && i < list.size(); i++) {
            list.get(i).told = r.reaction.get(i) == (takes.isEmpty() ? null : takes.get(0));
        }
        if (!SpiderRelay.postChange(me, dialogId, r.msg_id, SpiderRelayCodec.TYPE_REACTION, !telegram || partly, SpiderRelayCodec.packReactions(list))) {
            return null;
        }
        if (telegram && !partly) {
            SpiderChanges.forgetReaction(me, id, me);
            return null; // the others got a copy, for those who cannot reach Telegram
        }
        long now = SpiderKeys.now();
        if (!SpiderRelay.isRelayOnly(me, dialogId, r.msg_id)) {
            SpiderChanges.rememberReaction(me, dialogId, id, me, list, now);
        }
        SpiderChanges.applyReaction(account, dialogId, r.msg_id, me, list, now);
        if (partly) {
            r.reaction.clear();
            r.reaction.addAll(takes);
            r.flags = takes.isEmpty() ? r.flags & ~1 : r.flags | 1;
            return null;
        }
        return done(account);
    }

    private static TLObject edit(int account, TLRPC.TL_messages_editMessage r) {
        if ((r.flags & 32768) != 0 && r.id < 0) {
            return SpiderLater.answerEdit(account, org.telegram.messenger.DialogObject.getPeerDialogId(r.peer), r);
        }
        if ((r.flags & (32768 | 131072)) != 0 || !isOurs(account, r.peer, r.id)) {
            return null; // Telegram edits it, with a copy for the others (Spidergram.wireEditMessage)
        }
        if (r.media != null && !(r.media instanceof TLRPC.TL_inputMediaEmpty) && !(r.media instanceof TLRPC.TL_inputMediaWebPage)) {
            return r.id > 0 ? null : error("SPIDERGRAM_BLOCKED_relay_media"); // another file: only with Telegram
        }
        if ((r.flags & 2048) == 0 && r.rich_message == null) {
            return done(account);
        }
        long dialogId = org.telegram.messenger.DialogObject.getPeerDialogId(r.peer);
        long me = UserConfig.getInstance(account).getClientUserId();
        String id = SpiderRelay.wireOf(me, dialogId, r.id);
        String text = r.message == null ? "" : r.message;
        ArrayList<TLRPC.MessageEntity> entities = r.entities == null ? new ArrayList<>() : new ArrayList<>(r.entities);
        String wire;
        try {
            wire = Spidergram.sealEdit(account, dialogId, r.id, text, entities, r.rich_message);
        } catch (Spidergram.Blocked e) {
            Spidergram.notifyBlocked(e.getMessage());
            return error("SPIDERGRAM_BLOCKED_" + e.getMessage());
        }
        if (id == null || wire == null || !SpiderRelay.postChange(me, dialogId, r.id, SpiderRelayCodec.TYPE_EDIT, true, SpiderCodec.unwrapBytes(wire))) {
            return r.id > 0 ? null : error("SPIDERGRAM_BLOCKED_error");
        }
        long now = SpiderKeys.now();
        if (!SpiderRelay.isRelayOnly(me, dialogId, r.id)) {
            SpiderChanges.rememberEdit(me, dialogId, id, me, wire, now);
        }
        SpiderChanges.applyEdit(account, dialogId, r.id, me, text, entities, SpiderRich.of(r.rich_message), now);
        return done(account);
    }

    /** «Кто прочитал» of a message of ours that Telegram does not have. */
    private static TLObject readers(int account, TLRPC.TL_messages_getMessageReadParticipants r) {
        if (r.msg_id >= 0) {
            return null;
        }
        Map<Long, Long> readers = SpiderRelay.readersOf(SpiderKeys.uidOf(account), org.telegram.messenger.DialogObject.getPeerDialogId(r.peer), r.msg_id);
        if (readers == null) {
            return null;
        }
        Vector<TLRPC.TL_readParticipantDate> v = new Vector<>(TLRPC.TL_readParticipantDate::TLdeserialize);
        for (Map.Entry<Long, Long> e : readers.entrySet()) {
            TLRPC.TL_readParticipantDate d = new TLRPC.TL_readParticipantDate();
            d.user_id = e.getKey();
            d.date = (int) (long) e.getValue();
            v.objects.add(d);
        }
        return v;
    }

    /** In a private chat: when the other person read it. */
    private static TLObject readDate(int account, TLRPC.TL_messages_getOutboxReadDate r) {
        Map<Long, Long> readers = r.msg_id >= 0 ? null : SpiderRelay.readersOf(SpiderKeys.uidOf(account), org.telegram.messenger.DialogObject.getPeerDialogId(r.peer), r.msg_id);
        if (readers == null || readers.isEmpty()) {
            return r.msg_id >= 0 ? null : error("MESSAGE_NOT_READ_YET");
        }
        TLRPC.TL_outboxReadDate d = new TLRPC.TL_outboxReadDate();
        d.date = (int) (long) readers.values().iterator().next();
        return d;
    }

    /** Who reacted, for a message that Telegram does not have (or cannot be asked about). */
    private static TLObject reactions(int account, TLRPC.TL_messages_getMessageReactionsList r) {
        if (!isOurs(account, r.peer, r.id)) {
            return null;
        }
        long dialogId = org.telegram.messenger.DialogObject.getPeerDialogId(r.peer);
        TLRPC.Message m = MessagesStorage.getInstance(account).getMessage(dialogId, r.id);
        TLRPC.TL_messages_messageReactionsList out = new TLRPC.TL_messages_messageReactionsList();
        List<TLRPC.MessagePeerReaction> all = m == null || m.reactions == null ? new ArrayList<>() : m.reactions.recent_reactions;
        HashSet<Long> people = new HashSet<>();
        for (TLRPC.MessagePeerReaction p : all) {
            if (p == null || p.peer_id == null || r.reaction != null && !SpiderChanges.same(p.reaction, r.reaction)) {
                continue;
            }
            out.count++;
            out.reactions.add(p);
            if (p.peer_id.user_id != 0 && people.add(p.peer_id.user_id)) {
                TLRPC.User user = MessagesController.getInstance(account).getUser(p.peer_id.user_id);
                if (user != null) {
                    out.users.add(user);
                }
            }
        }
        return out;
    }
}
