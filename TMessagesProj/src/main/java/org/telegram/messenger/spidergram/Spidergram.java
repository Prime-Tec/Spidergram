/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.text.TextUtils;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;

import java.util.ArrayList;

/**
 * Every place where Spidergram touches the Telegram client goes through this class.
 *
 * Incoming: the deserializers of messages, drafts and short chat updates call {@link #onMessage},
 * {@link #onDraft} and {@link #onShortChatMessage}. Whatever arrives from the network or the local
 * database is decrypted in place, so the rest of the app (chat, chat list, notifications, replies,
 * editing) simply sees the text. If there is no key, or the ciphertext does not authenticate, the
 * message is left untouched.
 *
 * Outgoing: {@link ConnectionsManager#sendRequest} calls {@link #beforeWire} right before a request
 * is serialized. For a chat with encryption on, text and captions are swapped for ciphertext only
 * for that serialization and restored afterwards, so retries re-encrypt from the original text.
 * Anything that would carry readable text and cannot be encrypted is refused (fail closed).
 *
 * Only basic groups and supergroups (incl. forums) are supported: in private chats the two sides
 * see different peer ids, which this format does not handle yet.
 */
public final class Spidergram {

    /** Room for formatting when the safe text length is computed. */
    private static final int ENTITY_RESERVE_BYTES = 600;
    /** Worst case UTF-8 bytes per UTF-16 unit. */
    private static final int MAX_BYTES_PER_UNIT = 3;

    private Spidergram() {
    }

    /** Thrown by {@link #beforeWire} to stop a request that would leak plaintext. */
    public static final class Blocked extends Exception {
        public Blocked(String reason) {
            super(reason);
        }
    }

    // ---- state ----------------------------------------------------------------------------------

    /** Set by the updater of the standalone build when the last check could not reach GitHub. */
    public static volatile boolean updateCheckFailed;

    /** Chats where Spidergram messages were seen in this session, even without keys. */
    private static final java.util.Set<Long> spiderTraffic = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Long, Boolean>());

    static boolean sawSpiderTraffic(long dialogId) {
        return spiderTraffic.contains(dialogId);
    }

    public static boolean isSupportedDialog(long dialogId) {
        return dialogId < 0;
    }

    /** True if what is sent to this chat gets encrypted. */
    public static boolean isEncrypted(long dialogId) {
        return isSupportedDialog(dialogId) && SpiderKeys.currentForSending(dialogId) != null;
    }

    /** Text length (UTF-16 units) that always fits one encrypted message. */
    public static int limitText(long dialogId, int limit) {
        if (!isEncrypted(dialogId)) {
            return limit;
        }
        int units = (SpiderCodec.maxBodyBytes(limit) - ENTITY_RESERVE_BYTES) / MAX_BYTES_PER_UNIT;
        return Math.max(64, Math.min(limit, units));
    }

    // ---- incoming -------------------------------------------------------------------------------

    public static void onMessage(TLRPC.Message message) {
        if (message == null) {
            return;
        }
        if (message instanceof TLRPC.TL_messageService) {
            SpiderAuto.onService(message);
            return;
        }
        if (!SpiderCodec.looksEncrypted(message.message)) {
            return;
        }
        long dialogId = chatDialogId(message.peer_id);
        if (dialogId == 0) {
            return;
        }
        int kind = SpiderCodec.kind(message.message);
        if (kind == SpiderCodec.CONTROL || kind == SpiderCodec.VERSION) {
            spiderTraffic.add(dialogId);
        }
        if (!SpiderKeys.hasAny() && !SpiderAuto.hasAny()) {
            return;
        }
        if (kind == SpiderCodec.CONTROL) {
            String shown = SpiderAuto.onControl(message, dialogId, DialogIdOf.peer(message.from_id));
            if (shown != null) {
                message.message = shown;
                message.entities = new ArrayList<>();
                message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            }
            return;
        }
        Body body = decrypt(message.message, dialogId, senderId(message.from_id, dialogId), SpiderCodec.CONTEXT_MESSAGE);
        if (body == null) {
            return;
        }
        message.message = body.text;
        message.entities = body.entities;
        if (body.entities.isEmpty()) {
            message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        } else {
            message.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
    }

    public static void onShortChatMessage(TLRPC.TL_updateShortChatMessage update) {
        if (update == null || !SpiderCodec.looksEncrypted(update.message) || !SpiderKeys.hasAny()) {
            return;
        }
        long dialogId = -update.chat_id;
        long sender = update.from_id == -dialogId ? 0 : update.from_id;
        Body body = decrypt(update.message, dialogId, sender, SpiderCodec.CONTEXT_MESSAGE);
        if (body == null) {
            return;
        }
        update.message = body.text;
        update.entities = body.entities;
        if (body.entities.isEmpty()) {
            update.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        } else {
            update.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
    }

    public static void onDraft(TLRPC.DraftMessage draft) {
        if (draft == null || !SpiderCodec.looksEncrypted(draft.message) || !SpiderKeys.hasAny()) {
            return;
        }
        SpiderCodec.Envelope envelope = SpiderCodec.parse(draft.message);
        SpiderKeys.Key key = envelope == null ? null : SpiderKeys.byId(envelope.keyId);
        if (key == null) {
            return;
        }
        Body body = open(envelope, key, SpiderCodec.CONTEXT_DRAFT, 0);
        if (body == null) {
            return;
        }
        draft.message = body.text;
        draft.entities = body.entities;
        if (body.entities.isEmpty()) {
            draft.flags &= ~8;
        } else {
            draft.flags |= 8;
        }
    }

    private static Body decrypt(String text, long dialogId, long senderId, byte context) {
        SpiderCodec.Envelope envelope = SpiderCodec.parse(text);
        if (envelope == null) {
            return null;
        }
        SpiderKeys.Key key = SpiderKeys.byId(envelope.keyId);
        if (key == null) {
            if (SpiderKeys.wasPruned(envelope.keyId)) {
                // Its key was deleted by age on purpose: say so instead of asking for it again.
                return Body.note(SpiderStrings.EXPIRED);
            }
            SpiderAuto.onUnknownKey(dialogId);
            return null;
        }
        if (key.dialogId != dialogId) {
            return null;
        }
        return open(envelope, key, context, senderId);
    }

    private static Body open(SpiderCodec.Envelope envelope, SpiderKeys.Key key, byte context, long senderId) {
        try {
            return Body.unpack(SpiderCodec.open(envelope, key.aeadKey, context, key.dialogId, senderId));
        } catch (SpiderCrypto.AuthenticationException e) {
            return null;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    // ---- outgoing -------------------------------------------------------------------------------

    /**
     * Encrypts the text fields of a request bound for an encrypted chat. Returns the action that
     * puts the original values back after serialization, or null if the request is not ours.
     */
    public static Runnable beforeWire(TLObject request, int account) throws Blocked {
        if (request == null || !SpiderKeys.hasAny() && !SpiderAuto.hasAny()) {
            return null;
        }
        try {
            if (request instanceof TLRPC.TL_messages_sendMessage) {
                return wireSendMessage((TLRPC.TL_messages_sendMessage) request, account);
            } else if (request instanceof TLRPC.TL_messages_sendMedia) {
                return wireSendMedia((TLRPC.TL_messages_sendMedia) request, account);
            } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
                return wireSendMultiMedia((TLRPC.TL_messages_sendMultiMedia) request, account);
            } else if (request instanceof TLRPC.TL_messages_editMessage) {
                return wireEditMessage((TLRPC.TL_messages_editMessage) request, account);
            } else if (request instanceof TLRPC.TL_messages_saveDraft) {
                return wireSaveDraft((TLRPC.TL_messages_saveDraft) request);
            }
        } catch (Blocked e) {
            notifyBlocked(e.getMessage());
            throw e;
        } catch (Throwable e) {
            FileLog.e(e);
            notifyBlocked("error");
            throw new Blocked("error");
        }
        return null;
    }

    private static Runnable wireSendMessage(final TLRPC.TL_messages_sendMessage r, int account) throws Blocked {
        if (SpiderCodec.kind(r.message) == SpiderCodec.CONTROL) {
            return null; // key-exchange message, already signed and public by design
        }
        final long dialogId = DialogIdOf.input(r.peer);
        final SpiderKeys.Key key = keyFor(dialogId);
        if (key == null) {
            return null;
        }
        if (r.rich_message != null) {
            throw new Blocked("rich");
        }
        String wire = seal(key, SpiderCodec.CONTEXT_MESSAGE, outgoingSender(account, dialogId, r.send_as), r.message, r.entities, maxMessageChars(account));
        Restore restore = new Restore();
        final String message = r.message;
        final ArrayList<TLRPC.MessageEntity> entities = r.entities;
        final int flags = r.flags;
        r.message = wire;
        r.entities = new ArrayList<>();
        r.flags &= ~8;
        restore.add(() -> {
            r.message = message;
            r.entities = entities;
            r.flags = flags;
        });
        stripQuote(r.reply_to, restore);
        return restore;
    }

    private static Runnable wireSendMedia(final TLRPC.TL_messages_sendMedia r, int account) throws Blocked {
        final long dialogId = DialogIdOf.input(r.peer);
        final SpiderKeys.Key key = keyFor(dialogId);
        if (key == null) {
            return null;
        }
        checkMedia(r.media);
        Restore restore = new Restore();
        if (!TextUtils.isEmpty(r.message)) {
            String wire = seal(key, SpiderCodec.CONTEXT_MESSAGE, outgoingSender(account, dialogId, r.send_as), r.message, r.entities, maxCaptionChars(account));
            final String message = r.message;
            final ArrayList<TLRPC.MessageEntity> entities = r.entities;
            final int flags = r.flags;
            r.message = wire;
            r.entities = new ArrayList<>();
            r.flags &= ~8;
            restore.add(() -> {
                r.message = message;
                r.entities = entities;
                r.flags = flags;
            });
        }
        stripQuote(r.reply_to, restore);
        return restore;
    }

    private static Runnable wireSendMultiMedia(final TLRPC.TL_messages_sendMultiMedia r, int account) throws Blocked {
        final long dialogId = DialogIdOf.input(r.peer);
        final SpiderKeys.Key key = keyFor(dialogId);
        if (key == null) {
            return null;
        }
        Restore restore = new Restore();
        long sender = outgoingSender(account, dialogId, r.send_as);
        for (final TLRPC.TL_inputSingleMedia single : r.multi_media) {
            checkMedia(single.media);
            if (TextUtils.isEmpty(single.message)) {
                continue;
            }
            String wire = seal(key, SpiderCodec.CONTEXT_MESSAGE, sender, single.message, single.entities, maxCaptionChars(account));
            final String message = single.message;
            final ArrayList<TLRPC.MessageEntity> entities = single.entities;
            final int flags = single.flags;
            single.message = wire;
            single.entities = new ArrayList<>();
            single.flags &= ~1;
            restore.add(() -> {
                single.message = message;
                single.entities = entities;
                single.flags = flags;
            });
        }
        stripQuote(r.reply_to, restore);
        return restore;
    }

    private static Runnable wireEditMessage(final TLRPC.TL_messages_editMessage r, int account) throws Blocked {
        final long dialogId = DialogIdOf.input(r.peer);
        final SpiderKeys.Key key = keyFor(dialogId);
        if (key == null) {
            return null;
        }
        if (r.rich_message != null) {
            throw new Blocked("rich");
        }
        checkMedia(r.media);
        if ((r.flags & 2048) == 0 || TextUtils.isEmpty(r.message)) {
            return null;
        }
        int limit = r.media != null ? maxCaptionChars(account) : maxMessageChars(account);
        String wire = seal(key, SpiderCodec.CONTEXT_MESSAGE, outgoingSender(account, dialogId, null), r.message, r.entities, limit);
        Restore restore = new Restore();
        final String message = r.message;
        final ArrayList<TLRPC.MessageEntity> entities = r.entities;
        final int flags = r.flags;
        r.message = wire;
        r.entities = new ArrayList<>();
        r.flags &= ~8;
        restore.add(() -> {
            r.message = message;
            r.entities = entities;
            r.flags = flags;
        });
        return restore;
    }

    private static Runnable wireSaveDraft(final TLRPC.TL_messages_saveDraft r) throws Blocked {
        final long dialogId = DialogIdOf.input(r.peer);
        final SpiderKeys.Key key = keyFor(dialogId);
        if (key == null) {
            return null;
        }
        Restore restore = new Restore();
        final String message = r.message;
        final ArrayList<TLRPC.MessageEntity> entities = r.entities;
        final TLRPC.InputMedia media = r.media;
        final org.telegram.tgnet.tl.TL_iv.TL_inputRichMessage rich = r.rich_message;
        if (!TextUtils.isEmpty(r.message)) {
            r.message = seal(key, SpiderCodec.CONTEXT_DRAFT, 0, r.message, r.entities, Integer.MAX_VALUE);
        }
        r.entities = new ArrayList<>();
        r.media = null;
        r.rich_message = null;
        restore.add(() -> {
            r.message = message;
            r.entities = entities;
            r.media = media;
            r.rich_message = rich;
        });
        stripQuote(r.reply_to, restore);
        return restore;
    }

    private static SpiderKeys.Key keyFor(long dialogId) {
        return isSupportedDialog(dialogId) ? SpiderKeys.currentForSending(dialogId) : null;
    }

    private static String seal(SpiderKeys.Key key, byte context, long senderId, String text, ArrayList<TLRPC.MessageEntity> entities, int maxChars) throws Blocked {
        byte[] body = Body.pack(text, entities);
        if (body.length > SpiderCodec.MAX_BODY_BYTES) {
            throw new Blocked("too_long");
        }
        String wire = SpiderCodec.seal(key.aeadKey, key.keyId, context, key.dialogId, senderId, body);
        if (wire.length() > maxChars) {
            throw new Blocked("too_long");
        }
        return wire;
    }

    /** Media whose own content is the user's file or position is sent as is (files are not encrypted yet). Anything that would carry typed text is refused. */
    private static void checkMedia(TLRPC.InputMedia media) throws Blocked {
        if (media == null
                || media instanceof TLRPC.TL_inputMediaUploadedPhoto
                || media instanceof TLRPC.TL_inputMediaPhoto
                || media instanceof TLRPC.TL_inputMediaPhotoExternal
                || media instanceof TLRPC.TL_inputMediaUploadedDocument
                || media instanceof TLRPC.TL_inputMediaDocument
                || media instanceof TLRPC.TL_inputMediaDocumentExternal
                || media instanceof TLRPC.TL_inputMediaGeoPoint
                || media instanceof TLRPC.TL_inputMediaGeoLive
                || media instanceof TLRPC.TL_inputMediaDice) {
            return;
        }
        throw new Blocked("media");
    }

    /** A quote is checked by the server against the stored (encrypted) text and would also reveal the quoted words. */
    private static void stripQuote(TLRPC.InputReplyTo replyTo, Restore restore) {
        if (!(replyTo instanceof TLRPC.TL_inputReplyToMessage)) {
            return;
        }
        final TLRPC.InputReplyTo r = replyTo;
        if ((r.flags & (4 | 8 | 16)) == 0 && r.quote_rich == null) {
            return;
        }
        final int flags = r.flags;
        final ArrayList<org.telegram.tgnet.tl.TL_iv.RichText> rich = r.quote_rich;
        r.flags &= ~(4 | 8 | 16);
        r.quote_rich = null;
        restore.add(() -> {
            r.flags = flags;
            r.quote_rich = rich;
        });
    }

    private static long outgoingSender(int account, long dialogId, TLRPC.InputPeer sendAs) {
        long self = UserConfig.getInstance(account).getClientUserId();
        long id;
        if (sendAs != null) {
            id = sendAs instanceof TLRPC.TL_inputPeerSelf ? self : DialogIdOf.input(sendAs);
        } else {
            MessagesController controller = MessagesController.getInstance(account);
            TLRPC.Chat chat = controller.getChat(-dialogId);
            id = chat == null ? self : ChatObject.getSendAsPeerId(chat, controller.getChatFull(-dialogId), true);
            if (id > 0) {
                id = self;
            }
        }
        return id == dialogId ? 0 : id;
    }

    private static long senderId(TLRPC.Peer from, long dialogId) {
        long id = DialogIdOf.peer(from);
        return id == dialogId ? 0 : id;
    }

    private static long chatDialogId(TLRPC.Peer peer) {
        if (peer == null) {
            return 0;
        }
        if (peer.channel_id != 0) {
            return -peer.channel_id;
        }
        if (peer.chat_id != 0) {
            return -peer.chat_id;
        }
        return 0;
    }

    private static int maxMessageChars(int account) {
        return MessagesController.getInstance(account).getMaxMessageLength();
    }

    private static int maxCaptionChars(int account) {
        return MessagesController.getInstance(account).maxCaptionLength;
    }

    private static void notifyBlocked(String reason) {
        final String text = SpiderStrings.blocked(reason);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_LONG).show();
            } catch (Exception ignore) {
            }
        });
    }

    // ---- helpers --------------------------------------------------------------------------------

    private static final class DialogIdOf {
        static long input(TLRPC.InputPeer peer) {
            if (peer == null) {
                return 0;
            }
            if (peer.channel_id != 0) {
                return -peer.channel_id;
            }
            if (peer.chat_id != 0) {
                return -peer.chat_id;
            }
            return peer.user_id;
        }

        static long peer(TLRPC.Peer peer) {
            if (peer == null) {
                return 0;
            }
            if (peer.user_id != 0) {
                return peer.user_id;
            }
            if (peer.channel_id != 0) {
                return -peer.channel_id;
            }
            return -peer.chat_id;
        }
    }

    private static final class Restore implements Runnable {
        private final ArrayList<Runnable> steps = new ArrayList<>();

        void add(Runnable step) {
            steps.add(step);
        }

        @Override
        public void run() {
            for (int i = steps.size() - 1; i >= 0; i--) {
                steps.get(i).run();
            }
        }
    }

    /** Plaintext inside the envelope: the text and its formatting, in Telegram's own TL encoding. */
    static final class Body {
        final String text;
        final ArrayList<TLRPC.MessageEntity> entities;

        private Body(String text, ArrayList<TLRPC.MessageEntity> entities) {
            this.text = text;
            this.entities = entities;
        }

        static Body note(String text) {
            return new Body(text, new ArrayList<>());
        }

        static byte[] pack(String text, ArrayList<TLRPC.MessageEntity> entities) {
            ArrayList<TLRPC.MessageEntity> clean = new ArrayList<>();
            if (entities != null) {
                for (TLRPC.MessageEntity e : entities) {
                    TLRPC.MessageEntity out = e;
                    if (e instanceof TLRPC.TL_inputMessageEntityMentionName) {
                        TLRPC.TL_messageEntityMentionName mention = new TLRPC.TL_messageEntityMentionName();
                        mention.offset = e.offset;
                        mention.length = e.length;
                        TLRPC.InputUser user = ((TLRPC.TL_inputMessageEntityMentionName) e).user_id;
                        mention.user_id = user == null ? 0 : user instanceof TLRPC.TL_inputUserSelf ? UserConfig.getInstance(UserConfig.selectedAccount).getClientUserId() : user.user_id;
                        if (mention.user_id == 0) {
                            continue;
                        }
                        out = mention;
                    }
                    clean.add(out);
                }
            }
            SerializedData data = new SerializedData();
            data.writeString(text == null ? "" : text);
            Vector.serialize(data, clean);
            byte[] bytes = data.toByteArray();
            data.cleanup();
            return bytes;
        }

        static Body unpack(byte[] bytes) {
            SerializedData data = new SerializedData(bytes);
            try {
                String text = data.readString(true);
                ArrayList<TLRPC.MessageEntity> raw = Vector.deserialize(data, TLRPC.MessageEntity::TLdeserialize, true);
                ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
                for (TLRPC.MessageEntity e : raw) {
                    if (e == null || e instanceof TLRPC.TL_inputMessageEntityMentionName) {
                        continue;
                    }
                    if (e.offset < 0 || e.length <= 0 || e.offset + e.length > text.length()) {
                        continue;
                    }
                    entities.add(e);
                }
                return new Body(text, entities);
            } finally {
                data.cleanup();
            }
        }
    }
}
