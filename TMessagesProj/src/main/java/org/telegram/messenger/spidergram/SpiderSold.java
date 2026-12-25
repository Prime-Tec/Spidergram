/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AnimatedEmojiDrawable;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * What Telegram sells and a message of this account has in it: animated emoji and effects, or that a wallpaper is for
 * both of a private chat ({@link SpiderWalls}). They are taken out of the request on its way; when Telegram has given the message its number, a note ({@link SpiderNotes}) says what was in it,
 * and those with Spidergram see it. In encrypted chats all this travels inside the message, there is nothing to do.
 */
public final class SpiderSold {

    private static final int FLAG_ENTITIES = 8;
    private static final int FLAG_EFFECT = 262144;
    private static final int FLAG_DRAFT_EFFECT = 128;
    private static final int FLAG_QUOTE_ENTITIES = 8;
    private static final int FLAG_EDIT_TEXT = 2048;
    private static final int FLAG_EDIT_LATER = 32768;

    private SpiderSold() {
    }

    // ---- where it can be written ---------------------------------------------------------------------------------

    /** Animated emoji of all packs are open in this chat: it is encrypted, or a note will say which ones they are. */
    public static boolean emojiIn(int account, long dialogId, BaseFragment fragment) {
        if (SpiderPremium.sealedChat(account, dialogId, fragment)) {
            return true;
        }
        if (fragment instanceof ChatActivity && ((ChatActivity) fragment).getDialogId() == dialogId && ((ChatActivity) fragment).getChatMode() != 0) {
            return false; // scheduled messages, quick replies
        }
        return SpiderNotes.carries(account, dialogId);
    }

    public static boolean emojiIn(BaseFragment fragment) {
        return fragment instanceof ChatActivity && emojiIn(fragment.getCurrentAccount(), ((ChatActivity) fragment).getDialogId(), fragment);
    }

    /** The same for message effects. Telegram has them in private chats only. */
    public static boolean effectsIn(BaseFragment fragment) {
        return fragment instanceof ChatActivity && ((ChatActivity) fragment).getDialogId() > 0 && emojiIn(fragment);
    }

    /** Whether packs of animated emoji are of use to this account at all. */
    public static boolean emojiPacks(int account) {
        return UserConfig.getInstance(account).isPremium() || SpiderCircle.on(account);
    }

    // ---- what is sold --------------------------------------------------------------------------------------------

    /** Whether Telegram takes this emoji in this chat from somebody without Premium. */
    static boolean telegramTakes(int account, long dialogId, long documentId) {
        TLRPC.Document document = AnimatedEmojiDrawable.getDocumentFetcher(account).getCached(documentId);
        if (document == null) {
            return false;
        }
        if (MessageObject.isFreeEmoji(document)) {
            return true;
        }
        TLRPC.ChatFull chat = dialogId < 0 ? MessagesController.getInstance(account).getChatFull(-dialogId) : null;
        TLRPC.InputStickerSet pack = chat == null || chat.emojiset == null ? null : MessageObject.getInputStickerSet(document);
        return pack != null && pack.id == chat.emojiset.id; // the pack of the group itself
    }

    static boolean isSoldEffect(int account, long effect) {
        if (effect == 0 || UserConfig.getInstance(account).isPremium()) {
            return false;
        }
        TLRPC.TL_availableEffect known = MessagesController.getInstance(account).getEffect(effect);
        return known == null || known.premium_required;
    }

    // ---- out of the request --------------------------------------------------------------------------------------

    /** What one message had in it. */
    private static final class Taken {
        final long dialogId;
        /** 0: this is an edit of the message with that id. */
        final long randomId;
        final int id;
        final String text;
        /** All animated emoji of the text, also those that Telegram takes: a note always names them all. */
        final ArrayList<TLRPC.MessageEntity> emoji = new ArrayList<>();
        long effect;

        Taken(long dialogId, long randomId, int id, String text) {
            this.dialogId = dialogId;
            this.randomId = randomId;
            this.id = id;
            this.text = text == null ? "" : text;
        }

        Taken with(ArrayList<TLRPC.MessageEntity> entities) {
            for (int i = 0; entities != null && i < entities.size(); i++) {
                if (entities.get(i) instanceof TLRPC.TL_messageEntityCustomEmoji) {
                    emoji.add(entities.get(i));
                }
            }
            return this;
        }

        boolean isEmpty() {
            return emoji.isEmpty() && effect == 0;
        }
    }

    /** For requests that have not been answered yet. */
    private static final Map<TLObject, ArrayList<Taken>> taken = Collections.synchronizedMap(new WeakHashMap<>());

    /** The work on one request. */
    private static final class Cut {
        final int account;
        final long dialogId;
        final Spidergram.Restore restore = new Spidergram.Restore();
        final ArrayList<Taken> all = new ArrayList<>();
        /** Whether the request is another one now, and whether its text has lost emoji or it an effect. */
        boolean changed;
        boolean emoji;
        boolean effect;

        Cut(int account, long dialogId) {
            this.account = account;
            this.dialogId = dialogId;
        }

        /** The entities without the emoji that are sold; the same list if there are none. */
        ArrayList<TLRPC.MessageEntity> text(ArrayList<TLRPC.MessageEntity> entities) {
            ArrayList<TLRPC.MessageEntity> left = without(entities);
            emoji |= left != entities;
            return left;
        }

        private ArrayList<TLRPC.MessageEntity> without(ArrayList<TLRPC.MessageEntity> entities) {
            ArrayList<TLRPC.MessageEntity> left = null;
            for (int i = 0; entities != null && i < entities.size(); i++) {
                TLRPC.MessageEntity e = entities.get(i);
                if (e instanceof TLRPC.TL_messageEntityCustomEmoji && !telegramTakes(account, dialogId, ((TLRPC.TL_messageEntityCustomEmoji) e).document_id)) {
                    if (left == null) {
                        left = new ArrayList<>(entities.subList(0, i));
                    }
                } else if (left != null) {
                    left.add(e);
                }
            }
            changed |= left != null;
            return left == null ? entities : left;
        }

        /** The effect is taken out if it is sold. */
        long effect(long effect) {
            if (dialogId < 0 || !isSoldEffect(account, effect)) {
                return effect;
            }
            changed = true;
            this.effect = true;
            return 0;
        }

        /** Telegram compares a quote with the message, and that has no such emoji for it. */
        void quote(final TLRPC.InputReplyTo r) {
            if (r == null || (r.flags & FLAG_QUOTE_ENTITIES) == 0) {
                return;
            }
            final ArrayList<TLRPC.MessageEntity> before = r.quote_entities;
            final int flags = r.flags;
            ArrayList<TLRPC.MessageEntity> left = without(before);
            if (left != before) {
                restore.add(() -> {
                    r.quote_entities = before;
                    r.flags = flags;
                });
                r.quote_entities = left;
                if (left.isEmpty()) {
                    r.flags &= ~FLAG_QUOTE_ENTITIES;
                }
            }
        }

        /** What puts everything back after the request has been written. Later = a scheduled message: it has no number yet. */
        Runnable done(TLObject request, boolean later) {
            for (int i = all.size() - 1; i >= 0; i--) {
                if (all.get(i).isEmpty() && all.get(i).randomId != 0) {
                    all.remove(i);
                }
            }
            if (later || all.isEmpty()) {
                taken.remove(request);
            } else {
                taken.put(request, all);
            }
            if (later && (emoji || effect)) {
                Spidergram.toast(SpiderStrings.NOTES_LATER);
            }
            return changed ? restore : null;
        }
    }

    private static boolean isMe(int account, TLRPC.InputPeer sendAs) {
        return sendAs == null || sendAs instanceof TLRPC.TL_inputPeerSelf || sendAs.user_id != 0 && sendAs.user_id == SpiderKeys.uidOf(account);
    }

    /**
     * Spidergram.beforeWire: takes out what Telegram would not take from this account. Null if there is nothing. What
     * is encrypted has been by now.
     */
    static Runnable beforeWire(int account, TLObject request) {
        Cut cut = null;
        try {
            if (request instanceof TLRPC.TL_messages_sendMessage) {
                final TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
                final long dialogId = Spidergram.DialogIdOf.input(r.peer);
                if (SpiderCodec.looksEncrypted(r.message) || r.quick_reply_shortcut != null || !isMe(account, r.send_as) || !SpiderNotes.carries(account, dialogId)) {
                    return null;
                }
                cut = new Cut(account, dialogId);
                Taken t = new Taken(dialogId, r.random_id, 0, r.message).with(r.entities);
                final ArrayList<TLRPC.MessageEntity> entities = r.entities;
                final int flags = r.flags;
                final long effect = r.effect;
                cut.restore.add(() -> {
                    r.entities = entities;
                    r.flags = flags;
                    r.effect = effect;
                });
                r.entities = cut.text(entities);
                if (cut.emoji && r.entities.isEmpty()) {
                    r.flags &= ~FLAG_ENTITIES;
                }
                r.effect = cut.effect(effect);
                if (r.effect != effect) {
                    t.effect = effect;
                    r.flags &= ~FLAG_EFFECT;
                }
                cut.quote(r.reply_to);
                cut.all.add(t);
                return cut.done(request, r.schedule_date != 0);
            } else if (request instanceof TLRPC.TL_messages_sendMedia) {
                final TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
                final long dialogId = Spidergram.DialogIdOf.input(r.peer);
                if (SpiderCodec.looksEncrypted(r.message) || r.quick_reply_shortcut != null || !isMe(account, r.send_as) || !SpiderNotes.carries(account, dialogId)) {
                    return null;
                }
                cut = new Cut(account, dialogId);
                Taken t = new Taken(dialogId, r.random_id, 0, r.message).with(r.entities);
                final ArrayList<TLRPC.MessageEntity> entities = r.entities;
                final int flags = r.flags;
                final long effect = r.effect;
                cut.restore.add(() -> {
                    r.entities = entities;
                    r.flags = flags;
                    r.effect = effect;
                });
                r.entities = cut.text(entities);
                if (cut.emoji && r.entities.isEmpty()) {
                    r.flags &= ~FLAG_ENTITIES;
                }
                r.effect = cut.effect(effect);
                if (r.effect != effect) {
                    t.effect = effect;
                    r.flags &= ~FLAG_EFFECT;
                }
                cut.quote(r.reply_to);
                cut.all.add(t);
                return cut.done(request, r.schedule_date != 0);
            } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
                final TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) request;
                final long dialogId = Spidergram.DialogIdOf.input(r.peer);
                if (r.quick_reply_shortcut != null || !isMe(account, r.send_as) || !SpiderNotes.carries(account, dialogId)) {
                    return null;
                }
                for (TLRPC.TL_inputSingleMedia single : r.multi_media) {
                    if (SpiderCodec.looksEncrypted(single.message)) {
                        return null;
                    }
                }
                cut = new Cut(account, dialogId);
                for (final TLRPC.TL_inputSingleMedia single : r.multi_media) {
                    final ArrayList<TLRPC.MessageEntity> entities = single.entities;
                    final int flags = single.flags;
                    cut.restore.add(() -> {
                        single.entities = entities;
                        single.flags = flags;
                    });
                    single.entities = cut.text(entities);
                    if (single.entities != entities && single.entities.isEmpty()) {
                        single.flags &= ~1;
                    }
                    cut.all.add(new Taken(dialogId, single.random_id, 0, single.message).with(entities));
                }
                final long effect = r.effect;
                final int flags = r.flags;
                cut.restore.add(() -> {
                    r.effect = effect;
                    r.flags = flags;
                });
                r.effect = cut.effect(effect);
                if (r.effect != effect) {
                    r.flags &= ~FLAG_EFFECT;
                    if (!cut.all.isEmpty()) {
                        cut.all.get(cut.all.size() - 1).effect = effect; // it is shown with the last one
                    }
                }
                cut.quote(r.reply_to);
                return cut.done(request, r.schedule_date != 0);
            } else if (request instanceof TLRPC.TL_messages_editMessage) {
                final TLRPC.TL_messages_editMessage r = (TLRPC.TL_messages_editMessage) request;
                final long dialogId = Spidergram.DialogIdOf.input(r.peer);
                if ((r.flags & FLAG_EDIT_TEXT) == 0 || r.rich_message != null || r.quick_reply_shortcut_id != 0 || SpiderCodec.looksEncrypted(r.message) || !SpiderNotes.carries(account, dialogId)) {
                    return null;
                }
                cut = new Cut(account, dialogId);
                Taken t = new Taken(dialogId, 0, r.id, r.message).with(r.entities);
                MessageObject object = edited(account, dialogId, r.id);
                if (dialogId > 0 && object != null && isSoldEffect(account, object.getEffectId())) {
                    t.effect = object.getEffectId(); // the note is about the old text
                }
                cut.all.add(t); // also without any emoji: there may have been some
                final ArrayList<TLRPC.MessageEntity> entities = r.entities;
                final int flags = r.flags;
                cut.restore.add(() -> {
                    r.entities = entities;
                    r.flags = flags;
                });
                r.entities = cut.text(entities);
                if (cut.emoji && r.entities.isEmpty()) {
                    r.flags &= ~FLAG_ENTITIES;
                }
                return cut.done(request, (r.flags & FLAG_EDIT_LATER) != 0);
            } else if (request instanceof TLRPC.TL_messages_saveDraft) {
                final TLRPC.TL_messages_saveDraft r = (TLRPC.TL_messages_saveDraft) request;
                final long dialogId = Spidergram.DialogIdOf.input(r.peer);
                if (SpiderCodec.looksEncrypted(r.message) || !SpiderNotes.carries(account, dialogId)) {
                    return null;
                }
                cut = new Cut(account, dialogId);
                final ArrayList<TLRPC.MessageEntity> entities = r.entities;
                final int flags = r.flags;
                final long effect = r.effect;
                cut.restore.add(() -> {
                    r.entities = entities;
                    r.flags = flags;
                    r.effect = effect;
                });
                r.entities = cut.text(entities);
                r.effect = cut.effect(effect);
                if (r.effect != effect) {
                    r.flags &= ~FLAG_DRAFT_EFFECT;
                }
                cut.quote(r.reply_to);
                return cut.changed ? cut.restore : null;
            } else if (request instanceof TLRPC.TL_messages_setChatWallPaper) {
                final TLRPC.TL_messages_setChatWallPaper r = (TLRPC.TL_messages_setChatWallPaper) request;
                if (!r.for_both || UserConfig.getInstance(account).isPremium()) {
                    return null;
                }
                r.for_both = false;
                taken.put(request, new ArrayList<>());
                return () -> r.for_both = true;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            if (cut != null) {
                cut.restore.run(); // as it was: Telegram then decides itself
            }
        }
        return null;
    }

    /** MediaDataController: the server's copy of a draft has come. What it was not told of is still in the one on this phone. */
    public static void completeDraft(int account, long dialogId, TLRPC.DraftMessage mine, TLRPC.DraftMessage draft) {
        if (mine == null || draft == null || mine == draft || draft.rich_message != null || draft.message == null || !draft.message.equals(mine.message) || UserConfig.getInstance(account).isPremium()) {
            return;
        }
        ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        if (draft.entities != null) {
            entities.addAll(draft.entities);
        }
        int before = entities.size();
        for (int i = 0; mine.entities != null && i < mine.entities.size(); i++) {
            TLRPC.MessageEntity e = mine.entities.get(i);
            boolean there = !(e instanceof TLRPC.TL_messageEntityCustomEmoji) || telegramTakes(account, dialogId, ((TLRPC.TL_messageEntityCustomEmoji) e).document_id);
            for (int j = 0; !there && j < before; j++) {
                there = entities.get(j) instanceof TLRPC.TL_messageEntityCustomEmoji && entities.get(j).offset == e.offset;
            }
            if (!there) {
                entities.add(e);
            }
        }
        if (entities.size() != before) {
            draft.entities = entities;
            draft.flags |= FLAG_ENTITIES;
        }
        if (draft.effect == 0 && mine.effect != 0) {
            draft.effect = mine.effect;
            draft.flags |= FLAG_DRAFT_EFFECT;
        }
    }

    // ---- into a note ---------------------------------------------------------------------------------------------

    /**
     * ConnectionsManager: Telegram has answered. The messages in its answer get back what was taken out of them, so all
     * that follows sees them whole, and a note tells the others. Returns the answer to go on with.
     */
    public static TLObject onAnswered(int account, TLObject request, TLObject response, TLRPC.TL_error error) {
        try {
            if (request instanceof TLRPC.TL_messages_getDialogFilters) {
                return SpiderFolders.onAnswered(account, response);
            }
            if (request instanceof TLRPC.TL_messages_search) {
                return SpiderTags.onAnswered(account, request, response);
            }
            List<Taken> list = taken.isEmpty() ? null : taken.remove(request);
            if (request instanceof TLRPC.TL_messages_setChatWallPaper) {
                SpiderWalls.onAnswered(account, (TLRPC.TL_messages_setChatWallPaper) request, response, list != null);
                return response;
            }
            if (request instanceof TLRPC.TL_messages_forwardMessages) {
                list = forwarded(account, (TLRPC.TL_messages_forwardMessages) request);
            }
            if (list == null || list.isEmpty()) {
                return response;
            }
            if (response == null) {
                return error != null && error.text != null && error.text.startsWith("MESSAGE_NOT_MODIFIED") && onlyEmojiChanged(account, list.get(0)) ? new TLRPC.TL_updates() : null;
            }
            if (response instanceof TLRPC.TL_updateShortSentMessage) {
                TLRPC.TL_updateShortSentMessage sent = (TLRPC.TL_updateShortSentMessage) response;
                Taken t = list.get(0);
                TLRPC.TL_message m = new TLRPC.TL_message();
                m.id = sent.id;
                m.date = sent.date;
                m.out = true;
                m.message = t.text;
                m.media = sent.media;
                m.entities = sent.entities;
                m.peer_id = MessagesController.getInstance(account).getPeer(t.dialogId);
                m.from_id = new TLRPC.TL_peerUser();
                m.from_id.user_id = SpiderKeys.uidOf(account);
                m.dialog_id = t.dialogId;
                tell(account, m, t);
                sent.entities = m.entities;
            } else if (response instanceof TLRPC.Updates) {
                ArrayList<TLRPC.Update> updates = ((TLRPC.Updates) response).updates;
                HashMap<Integer, Long> randoms = new HashMap<>();
                for (TLRPC.Update u : updates) {
                    if (u instanceof TL_update.TL_updateMessageID) {
                        randoms.put(((TL_update.TL_updateMessageID) u).id, ((TL_update.TL_updateMessageID) u).random_id);
                    }
                }
                for (TLRPC.Update u : updates) {
                    TLRPC.Message m = null;
                    boolean edit = false;
                    if (u instanceof TL_update.TL_updateNewMessage) {
                        m = ((TL_update.TL_updateNewMessage) u).message;
                    } else if (u instanceof TL_update.TL_updateNewChannelMessage) {
                        m = ((TL_update.TL_updateNewChannelMessage) u).message;
                    } else if (u instanceof TL_update.TL_updateEditMessage) {
                        m = ((TL_update.TL_updateEditMessage) u).message;
                        edit = true;
                    } else if (u instanceof TL_update.TL_updateEditChannelMessage) {
                        m = ((TL_update.TL_updateEditChannelMessage) u).message;
                        edit = true;
                    }
                    Long random = m == null ? null : randoms.get(m.id);
                    for (int i = 0; m != null && i < list.size(); i++) {
                        Taken t = list.get(i);
                        if (edit ? t.randomId == 0 && t.id == m.id : random != null && random == t.randomId) {
                            tell(account, m, t);
                            break;
                        }
                    }
                }
            }
        } catch (Throwable e) {
            FileLog.e(e); // the message has been sent, whatever happens here
        }
        return response;
    }

    private static void tell(int account, TLRPC.Message m, Taken t) {
        long me = SpiderKeys.uidOf(account);
        SpiderNotes.About about = SpiderNotes.carries(account, t.dialogId) ? SpiderNotes.of(account, m) : null;
        if (about == null || about.sender != me) {
            return;
        }
        boolean said = false;
        ArrayList<TLRPC.MessageEntity> emoji = placed(m.message, t);
        if (isAnyLost(m, emoji) || t.randomId == 0 && SpiderNotes.hasSaid(me, about, SpiderNotes.EMOJI)) {
            said = SpiderNotes.say(me, about, SpiderNotes.EMOJI, SpiderNotes.packEmoji(m.message, emoji)) && !emoji.isEmpty();
        }
        if (t.effect != 0) {
            said |= SpiderNotes.say(me, about, SpiderNotes.EFFECT, ByteBuffer.allocate(8).putLong(t.effect).array());
        }
        SpiderNotes.onShow(account, m);
        if (said) {
            SpiderNotesUi.explain(account, t.dialogId);
        }
    }

    /** Where the emoji are in the text as Telegram has it: it may have cut off the spaces around it. */
    private static ArrayList<TLRPC.MessageEntity> placed(String text, Taken t) {
        ArrayList<TLRPC.MessageEntity> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        int shift = text.equals(t.text) ? 0 : Math.max(0, t.text.indexOf(text));
        for (TLRPC.MessageEntity e : t.emoji) {
            if (e.offset < shift || !text.regionMatches(e.offset - shift, t.text, e.offset, e.length)) {
                continue;
            }
            TLRPC.TL_messageEntityCustomEmoji copy = new TLRPC.TL_messageEntityCustomEmoji();
            copy.offset = e.offset - shift;
            copy.length = e.length;
            copy.document_id = ((TLRPC.TL_messageEntityCustomEmoji) e).document_id;
            out.add(copy);
        }
        return out;
    }

    /** Whether Telegram's copy of the message lacks one of these. */
    private static boolean isAnyLost(TLRPC.Message m, ArrayList<TLRPC.MessageEntity> emoji) {
        for (TLRPC.MessageEntity e : emoji) {
            boolean there = false;
            for (int i = 0; m.entities != null && i < m.entities.size(); i++) {
                TLRPC.MessageEntity x = m.entities.get(i);
                there |= x instanceof TLRPC.TL_messageEntityCustomEmoji && x.offset == e.offset && ((TLRPC.TL_messageEntityCustomEmoji) x).document_id == ((TLRPC.TL_messageEntityCustomEmoji) e).document_id;
            }
            if (!there) {
                return true;
            }
        }
        return false;
    }

    // ---- forwarded messages --------------------------------------------------------------------------------------

    private static final Map<Long, Taken> copies = Collections.synchronizedMap(new LinkedHashMap<Long, Taken>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Taken> eldest) {
            return size() > 500;
        }
    });

    /** SendMessagesHelper: this copy is about to be forwarded. Emoji that Telegram has never seen would be lost on the way. */
    public static void onForwarding(int account, TLRPC.Message copy) {
        if (copy == null || copy.random_id == 0 || copy.entities == null || copy.entities.isEmpty() || !SpiderCircle.on(account)) {
            return;
        }
        Taken t = new Taken(MessageObject.getDialogId(copy), copy.random_id, 0, copy.message).with(copy.entities);
        if (!t.isEmpty()) {
            copies.put(copy.random_id, t);
        }
    }

    private static List<Taken> forwarded(int account, TLRPC.TL_messages_forwardMessages r) {
        ArrayList<Taken> list = new ArrayList<>();
        for (int i = 0; !copies.isEmpty() && i < r.random_id.size(); i++) {
            Taken t = copies.remove(r.random_id.get(i));
            if (t != null && r.schedule_date == 0 && isMe(account, r.send_as)) {
                list.add(t);
            }
        }
        return list;
    }

    // ---- only the emoji are others now ---------------------------------------------------------------------------

    private static volatile WeakReference<MessageObject> edited = new WeakReference<>(null);

    /** Spidergram.noteEdit: an edit of this message is about to be sent. */
    static void noteEdit(MessageObject object) {
        edited = new WeakReference<>(object);
    }

    private static MessageObject edited(int account, long dialogId, int id) {
        MessageObject object = edited.get();
        return object != null && object.messageOwner != null && object.currentAccount == account && object.getId() == id && object.getDialogId() == dialogId ? object : null;
    }

    /**
     * Telegram has refused an edit, because it sees nothing new in it. If only the animated emoji are others, that is
     * done without Telegram, and this is true.
     */
    private static boolean onlyEmojiChanged(final int account, final Taken t) {
        MessageObject object = t.randomId != 0 ? null : edited(account, t.dialogId, t.id);
        if (object == null) {
            return false;
        }
        final TLRPC.Message m = object.messageOwner;
        long me = SpiderKeys.uidOf(account);
        SpiderNotes.About about = SpiderNotes.of(account, m);
        if (about == null || about.sender != me) {
            return false;
        }
        ArrayList<TLRPC.MessageEntity> emoji = placed(m.message, t);
        if (emoji.isEmpty() && !SpiderNotes.hasSaid(me, about, SpiderNotes.EMOJI) || !SpiderNotes.say(me, about, SpiderNotes.EMOJI, SpiderNotes.packEmoji(m.message, emoji))) {
            return false;
        }
        if (!emoji.isEmpty()) {
            SpiderNotesUi.explain(account, t.dialogId);
        }
        AndroidUtilities.runOnUIThread(() -> {
            m.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
            SpiderNotes.onShow(account, m);
            SpiderChanges.replace(account, t.dialogId, m);
        });
        return true;
    }
}
