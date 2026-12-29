/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.text.TextUtils;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.RichQuote;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.tl.TL_iv;

import java.util.ArrayList;

/**
 * What an encrypted message carries besides its text: the quoted piece of the message it answers,
 * where it was forwarded from, the album it belongs to, a poll or a checklist, which sticker it is, which
 * piece of a large file, its blocks (headings, lists, tables). Telegram keeps these next to the text in the clear (and checks a quote against the
 * text it stores, which here is ciphertext), so they travel inside the encrypted body instead and are put
 * back into the message when it is read.
 *
 * <pre>
 * extras = MAGIC(int32) || TL bytes( (tag(int32) || TL bytes value)* )
 * </pre>
 *
 * Unknown tags are skipped. Builds before spider.25 stop reading before the extras: they show the
 * message without its quote and as if it was not forwarded.
 */
final class SpiderExtras {

    static final int MAGIC = 0x53505258;

    private static final int TAG_QUOTE = 1;
    private static final int TAG_FORWARD = 2;
    private static final int TAG_GROUP = 3;
    private static final int TAG_REPLY_FROM = 4;
    private static final int TAG_POLL = 5;
    private static final int TAG_LIST = 6;
    private static final int TAG_REPLY_ITEM = 7;
    private static final int TAG_STICKER = 8;
    private static final int TAG_NO_COPY = 9;
    private static final int TAG_PART = 10;
    private static final int TAG_RICH = 11;
    private static final int TAG_EFFECT = 12;
    private static final int TAG_CONFIRM_DEVICES = 13;
    private static final int TAG_LATER = 14;

    private static final int MAX_TEXT = 8192;
    private static final int MAX_NAME = 256;

    Quote quote;
    Forward forward;
    ReplyFrom replyFrom;
    /** The album (grouped_id) of a message that goes through the backup channel, 0 if none. */
    long groupId;
    /** The message is a poll or a checklist ({@link SpiderBoards}); its text is for builds that do not know them. */
    SpiderBoard.Poll poll;
    SpiderBoard.Tasks todo;
    /** It answers one option of a poll, or one item of a checklist (0 = none). */
    byte[] replyOption;
    int replyTask;
    /** Its file is a sticker: which one, and whether it has a big animation. */
    SpiderStickers.Info sticker;
    /** Whether the sender has forbidden copying and forwarding in this private chat, null if never touched. */
    SpiderNoCopy.Rule noCopy;
    /** Its file is a piece of one that is too large for one message. */
    SpiderParts.Part part;
    /** The message has headings, lists, tables ({@link SpiderRich}); its text is for builds that do not know them. */
    TL_iv.RichMessage rich;
    /** Private chats: the animation that is played when the message comes, 0 = none. */
    long effect;
    /** Private chats: whether the sender requires confirmation for new devices (A5), null if never touched. */
    SpiderNoCopy.Rule confirmDevices;
    /** It was written for a set time ({@link SpiderLater}), null for all others. */
    Later later;

    /** What a message for later says about itself. */
    static final class Later {
        static final int OWN_BYTES = 32;
        /** Older versions named by one message (the newest are kept). */
        static final int MAX_BEFORE = 32;
        /** What the author's devices name it with on the server while it waits there. Once it has gone out it opens nothing. */
        byte[] own;
        /** Wire ids (hex) of the versions of this message that came before this one: of all of them only this one is shown. */
        ArrayList<String> before = new ArrayList<>();

        byte[] pack() {
            int n = Math.min(MAX_BEFORE, before.size());
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(4 + OWN_BYTES + n * SpiderRelayCodec.WIRE_ID_BYTES);
            b.putInt(0).put(own); // the number is reserved for flags
            for (int i = before.size() - n; i < before.size(); i++) {
                b.put(SpiderRelay.fromHex(before.get(i)));
            }
            return b.array();
        }

        /** Null if malformed. */
        static Later unpack(byte[] value) {
            int rest = value.length - 4 - OWN_BYTES;
            if (rest < 0 || rest % SpiderRelayCodec.WIRE_ID_BYTES != 0 || rest / SpiderRelayCodec.WIRE_ID_BYTES > MAX_BEFORE) {
                return null;
            }
            Later l = new Later();
            l.own = SpiderCodec.slice(value, 4, OWN_BYTES);
            for (int at = 4 + OWN_BYTES; at < value.length; at += SpiderRelayCodec.WIRE_ID_BYTES) {
                l.before.add(SpiderControl.toHex(SpiderCodec.slice(value, at, SpiderRelayCodec.WIRE_ID_BYTES)));
            }
            return l;
        }
    }

    /** The piece of the answered message that was chosen to be quoted. */
    static final class Quote {
        String text = "";
        ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        int offset;
    }

    /** Who wrote the forwarded message, when and where. */
    static final class Forward {
        /** Dialog id of the author: a person (> 0), a channel or group (< 0); 0 if only the name is known. */
        long fromId;
        String fromName = "";
        int date;
        int channelPost;
        String postAuthor = "";
        /**
         * The wire chat id this copy was made for. A copy without a forward header from Telegram is
         * accepted in that chat only, so nobody can put it into another chat as if sent there.
         */
        long target;
        /** Saved Messages only: the chat and message it came from. */
        long savedPeer;
        int savedId;
        /** The author's public name (without "@"), so that somebody who has never met them can look them up. Empty if there is none. */
        String username = "";
    }

    /** TAG_FORWARD, flags: after savedId there is the public name of the author. */
    private static final int FORWARD_USERNAME = 1;

    static boolean isUsername(String name) {
        return name != null && name.matches("[A-Za-z0-9_]{1,32}");
    }

    /** An answer to a message of another chat: whose it is, so it can be shown without that chat. */
    static final class ReplyFrom {
        long fromId;
        String fromName = "";
        int date;
        /** The chat it is in (a group's dialog id, 0 for private chats) and its Telegram id, 0 if none. */
        long chatId;
        int messageId;
    }

    boolean isEmpty() {
        return quote == null && forward == null && replyFrom == null && groupId == 0 && sticker == null && noCopy == null && confirmDevices == null && part == null && rich == null && effect == 0 && later == null && !hasBoard() && !hasReplyItem();
    }

    boolean hasBoard() {
        return poll != null || todo != null;
    }

    private boolean hasReplyItem() {
        return replyOption != null || replyTask != 0;
    }

    static SpiderExtras orNull(SpiderExtras e) {
        return e == null || e.isEmpty() ? null : e;
    }

    // ---- bytes ------------------------------------------------------------------------------------

    private static void put(SerializedData out, int tag, SerializedData value) {
        byte[] bytes = value.toByteArray();
        value.cleanup();
        out.writeInt32(tag);
        out.writeByteArray(bytes);
    }

    byte[] pack() {
        SerializedData out = new SerializedData();
        try {
            if (quote != null) {
                SerializedData v = new SerializedData();
                v.writeInt32(quote.offset);
                v.writeString(cut(quote.text, MAX_TEXT));
                Vector.serialize(v, quote.entities);
                put(out, TAG_QUOTE, v);
            }
            if (forward != null) {
                SerializedData v = new SerializedData();
                boolean named = forward.fromId != 0 && isUsername(forward.username);
                v.writeInt32(named ? FORWARD_USERNAME : 0);
                v.writeInt64(forward.target);
                v.writeInt64(forward.fromId);
                v.writeString(cut(forward.fromName, MAX_NAME));
                v.writeInt32(forward.date);
                v.writeInt32(forward.channelPost);
                v.writeString(cut(forward.postAuthor, MAX_NAME));
                v.writeInt64(forward.savedPeer);
                v.writeInt32(forward.savedId);
                if (named) {
                    v.writeString(forward.username);
                }
                put(out, TAG_FORWARD, v);
            }
            if (groupId != 0) {
                SerializedData v = new SerializedData();
                v.writeInt64(groupId);
                put(out, TAG_GROUP, v);
            }
            if (replyFrom != null) {
                SerializedData v = new SerializedData();
                v.writeInt32(0); // reserved for flags
                v.writeInt64(replyFrom.fromId);
                v.writeString(cut(replyFrom.fromName, MAX_NAME));
                v.writeInt32(replyFrom.date);
                v.writeInt64(replyFrom.chatId);
                v.writeInt32(replyFrom.messageId);
                put(out, TAG_REPLY_FROM, v);
            }
            if (hasReplyItem()) {
                SerializedData v = new SerializedData();
                v.writeInt32(replyTask);
                v.writeByteArray(replyOption == null ? new byte[0] : replyOption);
                put(out, TAG_REPLY_ITEM, v);
            }
            if (sticker != null) {
                out.writeInt32(TAG_STICKER);
                out.writeByteArray(sticker.pack());
            }
            if (noCopy != null) {
                out.writeInt32(TAG_NO_COPY);
                out.writeByteArray(noCopy.pack());
            }
            if (confirmDevices != null) {
                out.writeInt32(TAG_CONFIRM_DEVICES);
                out.writeByteArray(confirmDevices.pack());
            }
            if (part != null) {
                out.writeInt32(TAG_PART);
                out.writeByteArray(part.pack());
            }
            if (rich != null) {
                out.writeInt32(TAG_RICH);
                out.writeByteArray(SpiderRich.pack(rich));
            }
            if (effect != 0) {
                SerializedData v = new SerializedData();
                v.writeInt64(effect);
                put(out, TAG_EFFECT, v);
            }
            if (later != null) {
                out.writeInt32(TAG_LATER);
                out.writeByteArray(later.pack());
            }
            if (poll != null) {
                out.writeInt32(TAG_POLL);
                out.writeByteArray(poll.pack());
            }
            if (todo != null) {
                out.writeInt32(TAG_LIST);
                out.writeByteArray(todo.pack());
            }
            return out.toByteArray();
        } finally {
            out.cleanup();
        }
    }

    /** Never null and never throws: what cannot be read is left out. */
    static SpiderExtras unpack(byte[] bytes) {
        SpiderExtras e = new SpiderExtras();
        if (bytes == null || bytes.length == 0) {
            return e;
        }
        SerializedData in = new SerializedData(bytes);
        try {
            while (in.remaining() >= 8) {
                int tag = in.readInt32(true);
                byte[] value = in.readByteArray(true);
                if (value == null) {
                    break;
                }
                try {
                    e.read(tag, value);
                } catch (Throwable t) {
                    FileLog.e(t);
                }
            }
        } catch (Throwable t) {
            FileLog.e(t);
        } finally {
            in.cleanup();
        }
        return e;
    }

    private void read(int tag, byte[] value) {
        if (tag == TAG_POLL) {
            poll = SpiderBoard.Poll.unpack(value);
            return;
        } else if (tag == TAG_LIST) {
            todo = SpiderBoard.Tasks.unpack(value);
            return;
        } else if (tag == TAG_STICKER) {
            sticker = SpiderStickers.Info.unpack(value);
            return;
        } else if (tag == TAG_NO_COPY) {
            noCopy = SpiderNoCopy.Rule.unpack(value);
            return;
        } else if (tag == TAG_CONFIRM_DEVICES) {
            confirmDevices = SpiderNoCopy.Rule.unpack(value);
            return;
        } else if (tag == TAG_PART) {
            part = SpiderParts.Part.unpack(value);
            return;
        } else if (tag == TAG_RICH) {
            rich = SpiderRich.unpack(value);
            return;
        } else if (tag == TAG_LATER) {
            later = Later.unpack(value);
            return;
        }
        SerializedData v = new SerializedData(value);
        try {
            if (tag == TAG_QUOTE) {
                Quote q = new Quote();
                q.offset = Math.max(0, v.readInt32(true));
                q.text = cut(v.readString(true), MAX_TEXT);
                q.entities = cleanEntities(Vector.deserialize(v, TLRPC.MessageEntity::TLdeserialize, true), q.text);
                if (!q.text.isEmpty()) {
                    quote = q;
                }
            } else if (tag == TAG_FORWARD) {
                Forward f = new Forward();
                int flags = v.readInt32(true);
                f.target = v.readInt64(true);
                f.fromId = v.readInt64(true);
                f.fromName = cut(v.readString(true), MAX_NAME);
                f.date = Math.max(0, v.readInt32(true));
                f.channelPost = Math.max(0, v.readInt32(true));
                f.postAuthor = cut(v.readString(true), MAX_NAME);
                f.savedPeer = v.readInt64(true);
                f.savedId = Math.max(0, v.readInt32(true));
                forward = f;
                if ((flags & FORWARD_USERNAME) != 0) {
                    try {
                        String username = v.readString(true);
                        f.username = isUsername(username) ? username : "";
                    } catch (Exception e) {
                        f.username = ""; // the message is readable without it
                    }
                }
            } else if (tag == TAG_GROUP) {
                groupId = v.readInt64(true);
            } else if (tag == TAG_EFFECT) {
                effect = v.readInt64(true);
            } else if (tag == TAG_REPLY_FROM) {
                ReplyFrom r = new ReplyFrom();
                v.readInt32(true);
                r.fromId = v.readInt64(true);
                r.fromName = cut(v.readString(true), MAX_NAME);
                r.date = Math.max(0, v.readInt32(true));
                r.chatId = v.readInt64(true);
                r.messageId = Math.max(0, v.readInt32(true));
                replyFrom = r;
            } else if (tag == TAG_REPLY_ITEM) {
                replyTask = Math.max(0, v.readInt32(true));
                byte[] option = v.readByteArray(true);
                replyOption = option.length == 0 || option.length > 100 ? null : option;
            }
        } finally {
            v.cleanup();
        }
    }

    private static String cut(String s, int max) {
        return s == null ? "" : s.length() > max ? s.substring(0, max) : s;
    }

    static ArrayList<TLRPC.MessageEntity> cleanEntities(ArrayList<TLRPC.MessageEntity> raw, String text) {
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (TLRPC.MessageEntity e : raw) {
            if (e == null || e instanceof TLRPC.TL_inputMessageEntityMentionName || e.offset < 0 || e.length <= 0
                    || (long) e.offset + e.length > text.length()) {
                continue;
            }
            out.add(e);
        }
        return out;
    }

    void applyEffect(TLRPC.Message m, long dialogId) {
        if (effect != 0 && dialogId > 0 && m.effect == 0) {
            m.effect = effect;
            m.flags2 |= 4;
        }
    }

    // ---- quotes -----------------------------------------------------------------------------------

    /** The quote of an outgoing message (it is removed from the request before it is sent), or null. */
    static Quote quoteOf(TLRPC.InputReplyTo replyTo) {
        if (!(replyTo instanceof TLRPC.TL_inputReplyToMessage)) {
            return null;
        }
        String text = (replyTo.flags & 4) != 0 ? replyTo.quote_text : null;
        ArrayList<TLRPC.MessageEntity> entities = (replyTo.flags & 8) != 0 ? replyTo.quote_entities : null;
        if (TextUtils.isEmpty(text) && replyTo.quote_rich != null) {
            entities = new ArrayList<>();
            text = RichQuote.flatText(replyTo.quote_rich, entities);
        }
        if (TextUtils.isEmpty(text)) {
            return null;
        }
        Quote q = new Quote();
        q.text = text;
        q.entities = cleanEntities(entities, text);
        q.offset = (replyTo.flags & 16) != 0 ? Math.max(0, replyTo.quote_offset) : 0;
        return q;
    }

    /** The quote of a message that is already in the chat (edits send it again), or null. */
    static Quote quoteOf(TLRPC.MessageReplyHeader header) {
        if (header == null || !header.quote || TextUtils.isEmpty(header.quote_text)) {
            return null;
        }
        Quote q = new Quote();
        q.text = header.quote_text;
        q.entities = cleanEntities(header.quote_entities, q.text);
        q.offset = Math.max(0, header.quote_offset);
        return q;
    }

    /** Puts a quote into the reply header of a received message, as Telegram does with its own quotes. */
    static void applyQuote(TLRPC.MessageReplyHeader header, Quote q) {
        if (header == null || q == null) {
            return;
        }
        header.quote = true;
        header.quote_text = q.text;
        header.flags |= 64;
        header.quote_offset = q.offset;
        header.flags |= 1024;
        if (q.entities.isEmpty()) {
            header.quote_entities = new ArrayList<>();
            header.flags &= ~128;
        } else {
            header.quote_entities = q.entities;
            header.flags |= 128;
        }
    }

    // ---- answers to one option of a poll, or to one item of a checklist ---------------------------

    void noteReplyItem(TLRPC.InputReplyTo replyTo) {
        if (replyTo instanceof TLRPC.TL_inputReplyToMessage) {
            replyOption = replyTo.poll_option;
            replyTask = (replyTo.flags & 64) != 0 ? replyTo.todo_item_id : 0;
        }
    }

    /** The same from a message that is in the chat already (edits send it again). */
    void noteReplyItem(TLRPC.MessageReplyHeader header) {
        if (header != null) {
            replyOption = header.poll_option;
            replyTask = (header.flags & 2048) != 0 ? header.todo_item_id : 0;
        }
    }

    void applyReplyItem(TLRPC.MessageReplyHeader header) {
        if (header == null || !hasReplyItem()) {
            return;
        }
        if (replyTask != 0) {
            header.todo_item_id = replyTask;
            header.flags |= 2048;
        }
        if (replyOption != null) {
            header.poll_option = replyOption;
            header.flags |= 4096;
        }
    }

    // ---- forwards ---------------------------------------------------------------------------------

    static TLRPC.Peer peerOf(long dialogId) {
        if (dialogId > 0) {
            TLRPC.TL_peerUser p = new TLRPC.TL_peerUser();
            p.user_id = dialogId;
            return p;
        }
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) {
                continue;
            }
            TLRPC.Chat chat = MessagesController.getInstance(a).getChat(-dialogId);
            if (chat != null && !org.telegram.messenger.ChatObject.isChannel(chat)) {
                TLRPC.TL_peerChat p = new TLRPC.TL_peerChat();
                p.chat_id = -dialogId;
                return p;
            }
        }
        TLRPC.TL_peerChannel p = new TLRPC.TL_peerChannel();
        p.channel_id = -dialogId;
        return p;
    }

    /** True if some account on this phone knows this person or chat (a link to it can be drawn). */
    private static boolean known(long dialogId) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated() && MessagesController.getInstance(a).getUserOrChat(dialogId) != null) {
                return true;
            }
        }
        return false;
    }

    /** The header «Переслано от …» of a forwarded message. */
    static TLRPC.TL_messageFwdHeader header(Forward f) {
        TLRPC.TL_messageFwdHeader h = new TLRPC.TL_messageFwdHeader();
        h.date = f.date;
        if (f.fromId != 0 && known(f.fromId)) {
            h.from_id = peerOf(f.fromId);
            h.flags |= 1;
        } else if (f.fromId != 0 || !f.fromName.isEmpty()) {
            // Not the id of somebody this phone has never met: MessagesController.processUpdateArray turns such a message away.
            h.from_name = f.fromName.isEmpty() ? LocaleController.getString(R.string.AnonymousForward) : f.fromName;
            h.flags |= 32;
        }
        if (f.channelPost > 0) {
            h.channel_post = f.channelPost;
            h.flags |= 4;
        }
        if (!f.postAuthor.isEmpty()) {
            h.post_author = f.postAuthor;
            h.flags |= 8;
        }
        if (f.savedPeer != 0) {
            h.saved_from_peer = peerOf(f.savedPeer);
            h.saved_from_msg_id = f.savedId;
            h.flags |= 16;
        }
        return h;
    }

    static void applyForward(TLRPC.Message message, Forward f) {
        if (message == null || f == null) {
            return;
        }
        if (f.fromId == 0 && f.fromName.isEmpty()) {
            return; // sent without the author's name
        }
        message.fwd_from = header(f);
        message.flags |= TLRPC.MESSAGE_FLAG_FWD;
    }

    /** An answer to a message of another chat: the header Telegram would have made for it. */
    static TLRPC.TL_messageReplyHeader replyFromHeader(ReplyFrom r) {
        TLRPC.TL_messageReplyHeader h = new TLRPC.TL_messageReplyHeader();
        TLRPC.TL_messageFwdHeader from = new TLRPC.TL_messageFwdHeader();
        from.date = r.date;
        if (r.fromId != 0 && (known(r.fromId) || r.fromName.isEmpty())) {
            from.from_id = peerOf(r.fromId);
            from.flags |= 1;
        } else {
            from.from_name = r.fromName;
            from.flags |= 32;
        }
        h.reply_from = from;
        h.flags |= 32;
        if (r.chatId < 0 && r.messageId > 0 && known(r.chatId)) {
            h.reply_to_peer_id = peerOf(r.chatId);
            h.flags |= 1;
            h.reply_to_msg_id = r.messageId;
            h.flags |= 16;
        }
        return h;
    }
}
