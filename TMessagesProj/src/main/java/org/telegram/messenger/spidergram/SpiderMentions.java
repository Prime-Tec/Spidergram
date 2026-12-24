/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

/**
 * Tagging people in encrypted messages. Telegram's servers tell the person named in a message
 * (the «@» counter, the button that jumps to the message, a notification even in a muted chat); in
 * an encrypted message they see no name, so the phone that decrypts it notices by itself that its
 * owner was named and sets the same marks.
 */
final class SpiderMentions {

    /** Older messages (a chat being read for the first time) do not count as news. */
    private static final long FRESH = 7L * 24 * 3600;

    private SpiderMentions() {
    }

    /** A decrypted message (from Telegram, before it is stored): links and names are marked, a tag of this person is noticed. */
    static void onMessage(long ownerUid, TLRPC.Message message, long dialogId, long sender) {
        try {
            SpiderEntities.complete(message.message, message.entities);
            if (!message.entities.isEmpty()) {
                message.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            }
            if (dialogId >= 0 || message.out || message.mentioned) {
                return; // Telegram itself knows about answers to this person's messages
            }
            long me = ownerUid;
            if (me == 0 || sender == me || !names(message, me)) {
                return;
            }
            message.mentioned = true;
            message.media_unread |= isNew(message, dialogId, me);
        } catch (Throwable e) {
            FileLog.e(e); // called while a message is being read: never let it fail
        }
    }

    /** True if the text names this person: @username of theirs, or their name picked from the list. */
    static boolean names(TLRPC.Message message, long me) {
        message = SpiderRich.asText(message);
        if (message.message == null || message.entities == null) {
            return false;
        }
        TLRPC.User user = null;
        for (TLRPC.MessageEntity e : message.entities) {
            if (e instanceof TLRPC.TL_messageEntityMentionName) {
                if (((TLRPC.TL_messageEntityMentionName) e).user_id == me) {
                    return true;
                }
            } else if (e instanceof TLRPC.TL_messageEntityMention && e.offset >= 0 && e.length > 1 && e.offset + e.length <= message.message.length()) {
                if (user == null) {
                    user = userOf(me);
                    if (user == null) {
                        return false;
                    }
                }
                if (isNameOf(user, message.message.substring(e.offset + 1, e.offset + e.length))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isNameOf(TLRPC.User user, String name) {
        if (name.equalsIgnoreCase(user.username)) {
            return true;
        }
        if (user.usernames != null) {
            for (TLRPC.TL_username u : user.usernames) {
                if (u != null && u.active && name.equalsIgnoreCase(u.username)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static TLRPC.User userOf(long uid) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated() && config.getClientUserId() == uid) {
                return config.getCurrentUser();
            }
        }
        return null;
    }

    /** False for what this person has already read (history that is loaded again must not call for attention). */
    private static boolean isNew(TLRPC.Message message, long dialogId, long me) {
        if (message.date < SpiderKeys.now() - FRESH) {
            return false;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (!config.isClientActivated() || config.getClientUserId() != me) {
                continue;
            }
            MessagesController controller = MessagesController.getInstance(a);
            if (Spidergram.isForum(a, dialogId)) {
                TLRPC.TL_forumTopic topic = controller.getTopicsController().findTopic(-dialogId, MessageObject.getTopicId(a, message, true));
                return topic == null || message.id > topic.read_inbox_max_id;
            }
            Integer read = controller.dialogs_read_inbox_max.get(dialogId);
            return read == null || message.id > read;
        }
        return true;
    }
}
