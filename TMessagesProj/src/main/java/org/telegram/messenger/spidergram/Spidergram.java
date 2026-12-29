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
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.Vector;
import org.telegram.tgnet.tl.TL_iv;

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
 * Groups (basic, supergroups, forums) and private chats are supported. In a private chat the two
 * sides see different peer ids, so what goes into the encrypted data is an id both of them compute
 * from the pair of user ids ({@link #wireChatId}).
 */
public final class Spidergram {

    /** Room for formatting when the safe text length is computed. */
    private static final int ENTITY_RESERVE_BYTES = 600;
    /** Worst case UTF-8 bytes per UTF-16 unit. */
    private static final int MAX_BYTES_PER_UNIT = 3;
    /**
     * Ciphertext longer than about three lines on a phone goes inside a collapsed quote, so people
     * without Spidergram see three lines and an arrow instead of a wall of characters. The quote is
     * formatting, not text: it does not count toward the length limit.
     */
    static final int QUOTE_MIN_CHARS = 46;

    /**
     * Telegram's sponsored messages (channels, bots, the video player, search) are not requested at
     * all. Note that Telegram's API terms (3.3) ask third-party apps to show them.
     */
    public static final boolean HIDE_ADS = true;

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

    /** Account slot currently deserializing TL messages/updates on this thread (for multi-account isolation). */
    private static final ThreadLocal<Integer> deserializingAccountLocal = new ThreadLocal<>();

    public static int pushAccount(int account) {
        Integer prev = deserializingAccountLocal.get();
        deserializingAccountLocal.set(account);
        return prev == null ? -1 : prev;
    }

    public static void popAccount(int prev) {
        if (prev < 0) {
            deserializingAccountLocal.remove();
        } else {
            deserializingAccountLocal.set(prev);
        }
    }

    /** The account whose answer or update is being read from the network on this thread, or -1. */
    static int networkAccount() {
        Integer a = deserializingAccountLocal.get();
        return a == null ? -1 : a;
    }

    static int deserializingAccount() {
        Integer a = deserializingAccountLocal.get();
        if (a != null && a >= 0) {
            return a;
        }
        String name = Thread.currentThread().getName();
        if (name != null && name.startsWith("storageQueue_")) {
            try {
                int parsed = Integer.parseInt(name.substring("storageQueue_".length()));
                if (parsed >= 0 && parsed < UserConfig.MAX_ACCOUNT_COUNT) {
                    return parsed;
                }
            } catch (NumberFormatException ignore) {
            }
        }
        return UserConfig.selectedAccount;
    }

    /** Chats ("ownerUid:dialogId") -> latest message timestamp where Spidergram traffic of THIS chat was seen. */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> spiderTraffic = new java.util.concurrent.ConcurrentHashMap<>();

    static boolean sawSpiderTraffic(long ownerUid, long dialogId) {
        return ownerUid != 0 && spiderTraffic.containsKey(SpiderKeys.chatKey(ownerUid, dialogId));
    }

    static boolean sawRecentSpiderTraffic(long ownerUid, long dialogId, long maxAgeSeconds) {
        if (ownerUid == 0) {
            return false;
        }
        Long ts = spiderTraffic.get(SpiderKeys.chatKey(ownerUid, dialogId));
        if (ts == null) {
            return false;
        }
        return ts == Long.MAX_VALUE || SpiderKeys.now() - ts <= maxAgeSeconds;
    }

    private static void noteChatTraffic(long ownerUid, long dialogId, long from, int kind, String text, TLRPC.MessageFwdHeader fwd, long msgDate) {
        if (ownerUid == 0 || dialogId == 0) {
            return;
        }
        if (kind == SpiderCodec.CONTROL) {
            if (SpiderV2Codec.isV2Control(text)) {
                byte[] raw = SpiderCodec.unwrapBytes(text);
                if (raw == null || raw.length < 10) {
                    return;
                }
                long cid = java.nio.ByteBuffer.wrap(raw, 2, 8).getLong();
                if (cid != wireChatId(ownerUid, dialogId)) {
                    return;
                }
            } else if (SpiderControl.chatIdOf(text) != wireChatId(ownerUid, dialogId)) {
                return; // forwarded control message from another chat must never enable encryption here
            }
        } else if (kind == SpiderCodec.VERSION || kind == SpiderV2Codec.VERSION_MSG_V2) {
            if (fwd != null) {
                return; // forwarded ciphertext from another chat must never trigger auto-join or deadlock
            }
            if (kind == SpiderCodec.VERSION) {
                SpiderCodec.Envelope env = SpiderCodec.parse(text);
                if (env != null) {
                    SpiderKeys.Key key = SpiderKeys.byId(ownerUid, env.keyId);
                    if (key != null && key.dialogId != dialogId) {
                        return; // SpiderForward copy sealed under another chat's key
                    }
                }
            }
        } else {
            return;
        }
        long now = SpiderKeys.now();
        long ts = msgDate > 0 ? msgDate : now;
        String ck = SpiderKeys.chatKey(ownerUid, dialogId);
        Long prev = spiderTraffic.get(ck);
        if (prev == null || ts > prev) {
            spiderTraffic.put(ck, ts);
        }
        if (msgDate <= 0 || msgDate > now - SpiderKeys.KEEP_SECONDS) {
            // Somebody here uses Spidergram recently: if an admin turned encryption on, this device joins when the chat opens.
            SpiderAuto.noteSpiderSender(ownerUid, dialogId, from);
        }
    }

    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        String prefix = ownerUid + ":";
        for (String k : spiderTraffic.keySet()) {
            if (k.startsWith(prefix)) {
                spiderTraffic.remove(k);
            }
        }
    }

    public static boolean isSupportedDialog(int account, long dialogId) {
        return isSupportedDialog(SpiderKeys.uidOf(account), dialogId);
    }

    static boolean isSupportedDialog(long ownerUid, long dialogId) {
        if (dialogId < 0) {
            return true;
        }
        // A private chat with someone else (not Saved Messages, not a secret chat).
        return dialogId > 0 && !org.telegram.messenger.DialogObject.isEncryptedDialog(dialogId)
                && (ownerUid != 0 ? dialogId != ownerUid : !isMyUser(dialogId));
    }

    static boolean isMyUser(long userId) {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig config = UserConfig.getInstance(a);
            if (config.isClientActivated() && config.getClientUserId() == userId) {
                return true;
            }
        }
        return false;
    }

    /**
     * The chat id that goes into encrypted data and key-exchange messages: a group's own id; for a
     * private chat an id made from both user ids, the same on both sides (never a real peer id).
     */
    public static long wireChatId(long ownerUid, long dialogId) {
        if (dialogId <= 0) {
            return dialogId;
        }
        long a = Math.min(ownerUid, dialogId);
        long b = Math.max(ownerUid, dialogId);
        byte[] h = SpiderControl.sha256("spidergram/private-chat/1".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                java.nio.ByteBuffer.allocate(16).putLong(a).putLong(b).array());
        return java.nio.ByteBuffer.wrap(h).getLong() & 0x3FFFFFFFFFFFFFFFL | 0x4000000000000000L;
    }

    /** SendMessagesHelper: the app sends its key messages by itself, and what the person is writing in that chat stays. */
    public static boolean keepsDraft(String message) {
        return message != null && SpiderCodec.kind(message) == SpiderCodec.CONTROL;
    }

    /**
     * True if this chat has a sending key for this account. Some topics may still send plain (the
     * lock button); this is the cautious check for code that only needs to know whether files may
     * be reused etc.
     */
    public static boolean isEncrypted(int account, long dialogId) {
        long uid = SpiderKeys.uidOf(account);
        if (!isSupportedDialog(uid, dialogId)) {
            return false;
        }
        if (SpiderV2Manager.isV2Chat(uid, dialogId)) {
            return SpiderKeys.isSendEnabled(uid, dialogId) || SpiderSecurityPrefs.effective(uid, dialogId).alwaysEncrypt;
        }
        return SpiderKeys.currentForSending(uid, dialogId) != null;
    }

    /** True if what this device sends to this topic (0 = no topics; a forum's main view = General) gets encrypted. */
    public static boolean isEncrypted(int account, long dialogId, long topicId) {
        long uid = SpiderKeys.uidOf(account);
        return isSupportedDialog(uid, dialogId) && SpiderKeys.canSendEncrypted(uid, dialogId, normalizeTopic(account, dialogId, topicId));
    }

    /** The topic the lock belongs to: 0 in a chat without topics, 1 (General) for a forum outside any topic. */
    public static long normalizeTopic(int account, long dialogId, long topicId) {
        if (!isForum(account, dialogId)) {
            return 0;
        }
        return topicId <= 0 ? 1 : topicId;
    }

    static boolean isForum(int account, long dialogId) {
        try {
            return dialogId < 0 && ChatObject.isForum(MessagesController.getInstance(account).getChat(-dialogId));
        } catch (Exception e) {
            return false;
        }
    }

    /** Text length (UTF-16 units) that always fits one encrypted message. */
    public static int limitText(int account, long dialogId, int limit) {
        if (!isEncrypted(account, dialogId)) {
            return limit;
        }
        int units = (SpiderCodec.maxBodyBytes(limit) - ENTITY_RESERVE_BYTES) / MAX_BYTES_PER_UNIT;
        return Math.max(64, Math.min(limit, units));
    }

    /**
     * The length of the pieces this text is cut into. Compressed, an ordinary text of full length fits
     * one encrypted message, so it is cut where Telegram cuts it too; only if it would not fit, earlier.
     */
    public static int limitText(int account, long dialogId, int limit, CharSequence text) {
        int safe = limitText(account, dialogId, limit);
        if (safe >= limit || text == null || text.length() <= safe) {
            return safe;
        }
        try {
            String all = text.toString();
            long uid = SpiderKeys.uidOf(account);
            boolean pack = SpiderCaps.canPack(uid, dialogId);
            boolean v2 = SpiderV2Manager.isV2Chat(uid, dialogId);
            // Where the pieces begin is decided later (at the end of a line or a word), so some room is left.
            int room = limit - limit / 12 - ENTITY_RESERVE_BYTES * 8 / 14;
            for (int from = 0; from < all.length(); from += limit) {
                byte[] body = Body.pack(uid, all.substring(from, Math.min(all.length(), from + limit)), null, null, null);
                int wLen = v2 ? SpiderV2Codec.wireLengthV2(body, false, true) : SpiderCodec.wireLength(body, false, pack);
                if (wLen > room) {
                    return safe;
                }
            }
            return limit;
        } catch (Throwable e) {
            FileLog.e(e);
            return safe;
        }
    }

    // ---- incoming (with per-thread batching for v2 single-tx decryption & chronological controls) -

    private static final class BatchState {
        int depth;
        final int account;
        final ArrayList<TLRPC.Message> collected = new ArrayList<>();

        BatchState(int account) {
            this.account = account;
        }
    }

    private static final ThreadLocal<BatchState> batchLocal = new ThreadLocal<>();

    /** Begins collecting incoming messages on this thread for a single chronological & batched v2 pass. */
    public static void beginMessageBatch(int account) {
        BatchState st = batchLocal.get();
        if (st == null) {
            st = new BatchState(account >= 0 ? account : deserializingAccount());
            batchLocal.set(st);
        }
        st.depth++;
    }

    /** Ends message collection on this thread; at depth 0, processes controls chronologically then decrypts v2 in batches. */
    public static void endMessageBatch(int account) {
        BatchState st = batchLocal.get();
        if (st == null) {
            return;
        }
        st.depth--;
        if (st.depth > 0) {
            return;
        }
        batchLocal.remove();
        if (st.collected.isEmpty()) {
            return;
        }
        int acc = st.account >= 0 ? st.account : (account >= 0 ? account : deserializingAccount());
        int prevAcc = pushAccount(acc);
        try {
            processMessageBatch(acc, st.collected);
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            popAccount(prevAcc);
        }
    }

    private static void processMessageBatch(int account, ArrayList<TLRPC.Message> messages) {
        long ownerUid = SpiderKeys.uidOf(account);
        ArrayList<TLRPC.Message> controls = new ArrayList<>();
        ArrayList<TLRPC.Message> regular = new ArrayList<>();
        for (TLRPC.Message m : messages) {
            if (SpiderCodec.kind(m.message) == SpiderCodec.CONTROL) {
                controls.add(m);
            } else {
                regular.add(m);
            }
        }
        // 1. Chronological control pass first so ANNOUNCE_V2 -> MEMBERS_V2 -> KEYS_V2 install epochs before messages!
        if (!controls.isEmpty()) {
            java.util.Collections.sort(controls, (a, b) -> {
                int c = Integer.compare(a.date, b.date);
                return c != 0 ? c : Integer.compare(a.id, b.id);
            });
            for (TLRPC.Message m : controls) {
                onMessageNow(ownerUid, account, m);
            }
        }
        if (regular.isEmpty()) {
            return;
        }
        // 2. Group v2 messages (and v1 messages in v2 chats) by dialogId for one atomic SQLite transaction per dialog
        java.util.LinkedHashMap<Long, ArrayList<TLRPC.Message>> v2ByDialog = new java.util.LinkedHashMap<>();
        ArrayList<TLRPC.Message> other = new ArrayList<>();
        for (TLRPC.Message m : regular) {
            long dialogId = dialogOf(ownerUid, m);
            int kind = SpiderCodec.kind(m.message);
            if (ownerUid != 0 && dialogId != 0
                    && (kind == SpiderV2Codec.VERSION_MSG_V2
                    || (kind == SpiderCodec.VERSION && SpiderV2Manager.isV2Chat(ownerUid, dialogId)))) {
                ArrayList<TLRPC.Message> list = v2ByDialog.get(dialogId);
                if (list == null) {
                    v2ByDialog.put(dialogId, list = new ArrayList<>());
                }
                list.add(m);
            } else {
                other.add(m);
            }
        }
        for (java.util.Map.Entry<Long, ArrayList<TLRPC.Message>> e : v2ByDialog.entrySet()) {
            processV2DialogBatch(account, ownerUid, e.getKey(), e.getValue());
        }
        for (TLRPC.Message m : other) {
            onMessageNow(ownerUid, account, m);
        }
    }

    private static void processV2DialogBatch(int account, long ownerUid, long dialogId, ArrayList<TLRPC.Message> list) {
        // Chronological order keeps chain steps monotonic and prevents unnecessary skipped-key churn
        java.util.Collections.sort(list, (a, b) -> {
            int c = Integer.compare(a.date, b.date);
            return c != 0 ? c : Integer.compare(a.id, b.id);
        });
        ArrayList<SpiderV2Engine.BatchRecvItem> batchItems = new ArrayList<>(list.size());
        java.util.HashMap<String, SpiderV2Store.ArchiveContext> ctxMap = new java.util.HashMap<>(list.size() * 2);
        boolean[] repeatedFlags = new boolean[list.size()];
        long[] senders = new long[list.size()];
        String[] rawWires = new String[list.size()];
        int chState = SpiderArchive.channelStateOf(account, dialogId, null);

        for (int i = 0; i < list.size(); i++) {
            TLRPC.Message m = list.get(i);
            long from = senderOf(ownerUid, m, dialogId);
            senders[i] = from;
            rawWires[i] = m.message;
            SpiderPush.noteEncrypted(ownerUid, dialogId, m.id);
            repeatedFlags[i] = !SpiderLater.isWaiting(account, m) && SpiderRelay.onTelegramCopy(ownerUid, m.message, dialogId, m.id,
                    m.fwd_from == null && isSomebodyElse(ownerUid, from));
            noteChatTraffic(ownerUid, dialogId, from, SpiderCodec.kind(m.message), m.message, m.fwd_from, m.date);
            boolean viewOnce = m.media != null && m.media.ttl_seconds != 0;
            long transportSender = dialogId > 0 ? from : senderId(m.from_id, dialogId);
            batchItems.add(new SpiderV2Engine.BatchRecvItem(
                    SpiderCodec.CONTEXT_MESSAGE, m.message, transportSender, viewOnce, m.date));
            SpiderV2Store.ArchiveContext ctx = buildArchiveContext(account, dialogId, m, chState);
            ctxMap.put(SpiderRelayCodec.wireId(m.message), ctx);
        }

        java.util.List<SpiderV2Engine.RecvResult> results = SpiderV2Manager.receiveBatch(ownerUid, dialogId, batchItems, ctxMap);
        for (int i = 0; i < list.size() && i < results.size(); i++) {
            TLRPC.Message m = list.get(i);
            SpiderV2Engine.RecvResult r = results.get(i);
            boolean viewOnce = m.media != null && m.media.ttl_seconds != 0;
            applyV2Outcome(account, ownerUid, dialogId, m, rawWires[i], senders[i], viewOnce, repeatedFlags[i], r);
        }
    }

    private static SpiderV2Store.ArchiveContext buildArchiveContext(int account, long dialogId, TLRPC.Message m, int chState) {
        SpiderV2Store.ArchiveContext ctx = new SpiderV2Store.ArchiveContext();
        ctx.dialogId = dialogId;
        ctx.topicId = topicOfMessage(account, dialogId, m);
        ctx.msgId = SpiderLater.isWaiting(account, m) ? 0 : Math.max(0, m.id); // scheduled messages are numbered apart
        ctx.date = m.date > 0 ? m.date : (int) SpiderKeys.now();
        ctx.editDate = m.edit_date;
        ctx.replyToMsgId = m.reply_to != null ? m.reply_to.reply_to_msg_id : 0;
        ctx.groupedId = m.grouped_id;
        ctx.out = m.out;
        ctx.channelState = chState;
        return ctx;
    }

    public static void onMessage(TLRPC.Message message) {
        if (message == null) {
            return;
        }
        int account = deserializingAccount();
        long ownerUid = SpiderKeys.uidOf(account);
        // A reply to a backup-channel copy that has since been replaced by its Telegram copy.
        SpiderRelay.redirectReply(ownerUid, message);
        if (message instanceof TLRPC.TL_messageService) {
            SpiderAuto.onService(ownerUid, message);
            return;
        }
        if (!SpiderCodec.looksEncrypted(message.message)) {
            if (message.media != null && (message.media.photo != null || message.media.document != null)) {
                long dialogId = dialogOf(ownerUid, message);
                if (dialogId != 0) {
                    // An attachment decrypted earlier and read back from the database: keep it editable.
                    SpiderMedia.onMessageRead(ownerUid, dialogId, message);
                    if (message.media instanceof TLRPC.TL_messageMediaDocument && message.media.document != null) {
                        if (dialogId == ownerUid) {
                            SpiderBackup.onSavedMessagesDocument(account, ownerUid, message);
                        } else if (dialogId < 0) {
                            maybeImportAdminHistoryDocument(account, ownerUid, dialogId, message);
                        }
                    }
                }
            }
            return;
        }
        if (isOwnKeyOnItsWay(message)) {
            return; // onSent reads it once Telegram has it
        }
        BatchState batch = batchLocal.get();
        if (batch != null) {
            batch.collected.add(message);
            return;
        }
        onMessageNow(ownerUid, account, message);
    }

    private static void onMessageNow(long ownerUid, int account, TLRPC.Message message) {
        long dialogId = dialogOf(ownerUid, message);
        if (dialogId == 0) {
            // Saved Messages, a bot...: only copies forwarded out of an encrypted chat can be opened here.
            dialogId = anyDialogOf(message);
            int k = SpiderCodec.kind(message.message);
            if (dialogId != 0 && ownerUid != 0 && SpiderKeys.hasAny(ownerUid)
                    && (k == SpiderCodec.VERSION || k == SpiderV2Codec.VERSION_MSG_V2)) {
                SpiderPush.noteEncrypted(ownerUid, dialogId, message.id);
                applyForwarded(ownerUid, message, dialogId, senderOf(ownerUid, message, dialogId));
            }
            return;
        }
        long from = senderOf(ownerUid, message, dialogId);
        // Encrypted on the wire: whatever it turns into below, it must not ring.
        SpiderPush.noteEncrypted(ownerUid, dialogId, message.id);
        // The Telegram copy is here: a copy shown from the backup channel can go.
        boolean repeated = !SpiderLater.isWaiting(account, message)
                && SpiderRelay.onTelegramCopy(ownerUid, message.message, dialogId, message.id, message.fwd_from == null && isSomebodyElse(ownerUid, from));
        int kind = SpiderCodec.kind(message.message);
        noteChatTraffic(ownerUid, dialogId, from, kind, message.message, message.fwd_from, message.date);
        if (ownerUid == 0 || !SpiderKeys.hasAny(ownerUid) && !SpiderAuto.hasAny()) {
            return;
        }
        if (kind == SpiderCodec.CONTROL) {
            String shown = SpiderAuto.onControl(ownerUid, message, dialogId, from);
            if (shown != null) {
                message.message = shown;
                message.entities = new ArrayList<>();
                message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            }
            return;
        }
        String rawWire = message.message;
        boolean viewOnce = message.media != null && message.media.ttl_seconds != 0;
        if (kind == SpiderV2Codec.VERSION_MSG_V2 || (kind == SpiderCodec.VERSION && SpiderV2Manager.isV2Chat(ownerUid, dialogId))) {
            int chState = SpiderArchive.channelStateOf(account, dialogId, message);
            SpiderV2Store.ArchiveContext ctx = buildArchiveContext(account, dialogId, message, chState);
            long transportSender = dialogId > 0 ? from : senderId(message.from_id, dialogId);
            SpiderV2Engine.RecvResult res = SpiderV2Manager.receiveSingle(
                    ownerUid, dialogId, SpiderCodec.CONTEXT_MESSAGE, rawWire, transportSender, viewOnce, message.date, ctx);
            applyV2Outcome(account, ownerUid, dialogId, message, rawWire, from, viewOnce, repeated, res);
            return;
        }
        Decrypted decrypted = decrypt(ownerUid, rawWire, dialogId, dialogId > 0 ? from : senderId(message.from_id, dialogId), SpiderCodec.CONTEXT_MESSAGE);
        if (decrypted == null || decrypted.expired) {
            Decrypted archived = openFromArchive(ownerUid, rawWire, dialogId, dialogId > 0 ? from : senderId(message.from_id, dialogId));
            if (archived != null) {
                decrypted = archived;
            }
        }
        if (decrypted == null) {
            if (!applyForwarded(ownerUid, message, dialogId, from) && !showAuthorUnverified(ownerUid, message, dialogId, from) && message.fwd_from == null) {
                noteUnknownKey(ownerUid, dialogId, rawWire, message.date);
            }
            return;
        }
        SpiderMarks.mark(ownerUid, dialogId, message.id);
        TLRPC.MessageReplyHeader reply = replyFromRef(ownerUid, dialogId, decrypted.ref(), message.reply_to);
        if (reply != null) {
            message.reply_to = reply;
            message.flags |= TLRPC.MESSAGE_FLAG_REPLY;
        }
        applyDecrypted(ownerUid, message, decrypted, dialogId);
        if (!viewOnce && !decrypted.expired && decrypted.rawBody != null && !SpiderLater.isWaiting(account, message)) {
            archiveMessage(ownerUid, dialogId, message, rawWire, decrypted, false);
        }
        SpiderChanges.merge(ownerUid, message, dialogId);
        if (repeated) {
            noteRepeated(message);
            return; // nobody is called a second time
        }
        SpiderMentions.onMessage(ownerUid, message, dialogId, from);
    }

    /** Applies a v2 RecvResult to a TLRPC.Message, handling every status, badges, unknown-epoch search, and forwarding. */
    private static void applyV2Outcome(int account, long ownerUid, long dialogId, TLRPC.Message message,
                                       String rawWire, long from, boolean viewOnce, boolean repeated,
                                       SpiderV2Engine.RecvResult res) {
        if (res == null) {
            if (!applyForwarded(ownerUid, message, dialogId, from)) {
                message.message = SpiderStrings.V2_UNAVAILABLE;
                message.entities = new ArrayList<>();
                message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            }
            return;
        }
        if (res.status == SpiderV2Engine.RecvStatus.UNKNOWN_EPOCH) {
            if (applyForwarded(ownerUid, message, dialogId, from)) {
                return;
            }
            if (message.fwd_from == null && !SpiderLater.isWaiting(account, message)) {
                SpiderV2Manager.onUnknownEpoch(account, ownerUid, dialogId, rawWire, message.id, from, message.date, viewOnce);
            }
            message.message = SpiderStrings.V2_WAITING_KEY;
            message.entities = new ArrayList<>();
            message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            return;
        }
        if (res.status == SpiderV2Engine.RecvStatus.INVALID_SIGNATURE
                || res.status == SpiderV2Engine.RecvStatus.SENDER_REJECTED) {
            message.message = SpiderStrings.V2_AUTHOR_UNVERIFIED;
            message.entities = new ArrayList<>();
            message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            SpiderMarks.replaceFlags(ownerUid, dialogId, message.id, SpiderMarks.FLAG_AUTHOR_UNVERIFIED);
            return;
        }
        if (res.status == SpiderV2Engine.RecvStatus.KEY_ERASED
                || res.status == SpiderV2Engine.RecvStatus.EXPIRED_KEY
                || res.status == SpiderV2Engine.RecvStatus.DOWNGRADE_REJECTED
                || res.status == SpiderV2Engine.RecvStatus.DECRYPT_FAILED) {
            if (res.status == SpiderV2Engine.RecvStatus.DECRYPT_FAILED && applyForwarded(ownerUid, message, dialogId, from)) {
                return;
            }
            message.message = SpiderStrings.V2_UNAVAILABLE;
            message.entities = new ArrayList<>();
            message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            if (isContainer(message.media)) {
                message.media = new TLRPC.TL_messageMediaEmpty();
            }
            return;
        }
        // Decrypted successfully: OK, FROM_ARCHIVE, OK_LEGACY_V1, or DOWNGRADE_LEGACY_V1
        if (applyV2ResultToMessage(ownerUid, dialogId, message, res)) {
            if (res.status == SpiderV2Engine.RecvStatus.DOWNGRADE_LEGACY_V1) {
                SpiderMarks.replaceFlags(ownerUid, dialogId, message.id, SpiderMarks.FLAG_LEGACY_FORMAT);
            } else {
                SpiderArchiveCodec.Record arc = SpiderArchive.get(ownerUid, SpiderRelayCodec.wireIdBytes(rawWire));
                if (arc != null && arc.isForwarded()) {
                    SpiderForward.noteForeign(ownerUid, dialogId, message.id, SpiderV2Manager.dialogOfWire(ownerUid, rawWire));
                }
                if (arc != null && arc.isAdminTransferred()) {
                    SpiderMarks.replaceFlags(ownerUid, dialogId, message.id, SpiderMarks.FLAG_ADMIN_TRANSFERRED);
                } else if (arc != null && arc.isLegacyFormat()) {
                    SpiderMarks.replaceFlags(ownerUid, dialogId, message.id, SpiderMarks.FLAG_LEGACY_FORMAT);
                } else {
                    SpiderMarks.replaceFlags(ownerUid, dialogId, message.id, 0);
                    if (res.trustedLock && (arc == null || arc.hasTrustedLock())) {
                        SpiderMarks.mark(ownerUid, dialogId, message.id);
                    }
                }
            }
            if (res.isMedia) {
                SpiderMedia.rememberWireForMessage(account, ownerUid, message, SpiderRelayCodec.wireId(rawWire));
            }
            if (res.body != null && !res.isMedia && dialogId > 0) {
                try {
                    Body b = Body.unpack(res.body);
                    long senderCheck = res.senderUserId > 0 ? res.senderUserId : from;
                    if (senderCheck == ownerUid || senderCheck == dialogId) {
                        SpiderNoCopy.onMessage(ownerUid, dialogId, senderCheck == ownerUid, b.extras.noCopy);
                        if (b.extras.confirmDevices != null && senderCheck != ownerUid) {
                            if (SpiderSecurityPrefs.onIncomingConfirmRule(ownerUid, dialogId, false, b.extras.confirmDevices)) {
                                SpiderAuto.onConfirmDevicesSettingChanged(ownerUid, dialogId);
                            }
                        }
                    }
                } catch (Throwable ignore) {
                }
            }
            SpiderChanges.merge(ownerUid, message, dialogId);
            if (repeated) {
                noteRepeated(message);
                return;
            }
            SpiderMentions.onMessage(ownerUid, message, dialogId, from);
        }
    }

    /** Unpacks a successful v2 RecvResult (body / media) and applies it directly to {@code message}. */
    static boolean applyV2ResultToMessage(long ownerUid, long dialogId, TLRPC.Message message, SpiderV2Engine.RecvResult res) {
        if (res == null || res.body == null || message == null) {
            return false;
        }
        try {
            Decrypted d = new Decrypted();
            d.sender = res.senderUserId;
            d.rawBody = res.body;
            d.fromArchive = res.status == SpiderV2Engine.RecvStatus.FROM_ARCHIVE;
            if (res.isMedia) {
                d.media = SpiderMedia.Descriptor.unpack(res.body);
                if (d.media == null) return false;
            } else {
                d.body = Body.unpack(res.body);
                if (d.body == null) return false;
            }
            TLRPC.MessageReplyHeader reply = replyFromRef(ownerUid, dialogId, d.ref(), message.reply_to);
            if (reply != null) {
                message.reply_to = reply;
                message.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            }
            applyDecrypted(ownerUid, message, d, dialogId);
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    private static final java.util.Set<Long> adminHistoryHandled = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** Automatically opens an admin 30-day group history transfer document (.spiderhistory) addressed to this device. */
    private static void maybeImportAdminHistoryDocument(final int account, final long ownerUid, final long dialogId, final TLRPC.Message message) {
        if (ownerUid == 0 || dialogId >= 0 || message == null || message.media == null || message.media.document == null) {
            return;
        }
        String fileName = FileLoader.getDocumentFileName(message.media.document);
        if (fileName == null || !fileName.startsWith("spidergram-admin30d-") || !fileName.endsWith(".spiderhistory")) {
            return;
        }
        final long docId = message.media.document.id;
        if (docId == 0 || !adminHistoryHandled.add(docId)) {
            return;
        }
        final long transportSender = senderOf(ownerUid, message, dialogId);
        final java.io.File path = FileLoader.getInstance(account).getPathToMessage(message);
        if (path != null && path.isFile() && path.length() > 66) {
            org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {
                try {
                    byte[] bytes = readAllBytes(path);
                    if (bytes != null) {
                        SpiderAuto.importAdminHistoryTransfer(account, dialogId, transportSender, bytes);
                    }
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            });
        } else {
            // Download in background so the target device receives the 30-day archive automatically
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    FileLoader.getInstance(account).loadFile(message.media.document, message, FileLoader.PRIORITY_NORMAL, 0);
                } catch (Throwable ignore) {
                }
            });
        }
    }

    private static byte[] readAllBytes(java.io.File f) {
        if (f == null || !f.isFile() || f.length() <= 0 || f.length() > 64L * 1024 * 1024) {
            return null;
        }
        try (java.io.FileInputStream fis = new java.io.FileInputStream(f)) {
            byte[] out = new byte[(int) f.length()];
            int off = 0;
            while (off < out.length) {
                int r = fis.read(out, off, out.length - off);
                if (r < 0) break;
                off += r;
            }
            return off == out.length ? out : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * My own key message that has not left yet, read back from the database: it has to go out exactly as it is,
     * also after a restart of the app. With a readable text in its place nobody would get the key.
     */
    static boolean isOwnKeyOnItsWay(TLRPC.Message message) {
        return message.id < 0 && message.out && SpiderCodec.kind(message.message) == SpiderCodec.CONTROL;
    }

    /**
     * Only the author sees a message under two ids of one chat (first in the list of scheduled ones), and
     * the copies of an anonymous admin may be of that kind too.
     */
    private static boolean isSomebodyElse(long ownerUid, long sender) {
        return sender > 0 && sender != ownerUid;
    }

    /** The same ciphertext once more, under a new number: only the server can do that, or the author on purpose. */
    private static void noteRepeated(TLRPC.Message message) {
        String note = SpiderStrings.REPEATED;
        SpiderRich.toWords(message);
        String text = message.message == null ? "" : message.message;
        message.message = text.isEmpty() ? note : note + "\n\n" + text;
        if (message.entities != null && !text.isEmpty()) {
            for (TLRPC.MessageEntity e : message.entities) {
                e.offset += note.length() + 2;
            }
        }
    }

    /** Puts what was inside the ciphertext into the message: text, formatting, attachment, quote, forward header. */
    private static void applyDecrypted(long ownerUid, TLRPC.Message message, Decrypted decrypted, long dialogId) {
        SpiderExtras extras = decrypted.extras();
        if (message.fwd_from == null && SpiderCodec.looksEncrypted(message.message)) {
            int account = deserializingAccount();
            if (SpiderLater.isWaiting(account, message)) {
                SpiderLater.onListed(account, ownerUid, dialogId, message, message.message, extras.later);
            } else {
                SpiderRelay.onOpened(ownerUid, account, dialogId, message.id, decrypted.sender, message.message, extras.later);
                if (message.out) {
                    SpiderLater.onWent(ownerUid, dialogId, message.message);
                }
            }
        }
        // Before the header inside is applied: this one is Telegram's, and says when the message was sent to its own chat.
        int date = message.fwd_from != null ? message.fwd_from.date : message.date;
        boolean asChat = message.out && message.fwd_from == null;
        if (extras.replyFrom != null) {
            message.reply_to = withReplyFrom(message.reply_to, extras.replyFrom);
            message.flags |= TLRPC.MESSAGE_FLAG_REPLY;
        }
        if (extras.quote != null && message.reply_to instanceof TLRPC.TL_messageReplyHeader) {
            SpiderExtras.applyQuote(message.reply_to, extras.quote);
        }
        extras.applyReplyItem(message.reply_to);
        extras.applyEffect(message, dialogId);
        if (extras.forward != null && message.fwd_from == null) {
            SpiderExtras.applyForward(message, extras.forward);
        }
        if (decrypted.media != null) {
            long uid = ownerUid != 0 ? ownerUid : (decrypted.key == null ? 0 : decrypted.key.ownerUid);
            SpiderParts.accept(decrypted.media, uid, dialogId, decrypted.sender);
            if (!SpiderMedia.applyIncoming(message, decrypted.media, uid, decrypted.key, dialogId)) {
                message.message = SpiderStrings.MEDIA_MISMATCH;
                message.entities = new ArrayList<>();
                message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            }
            return;
        }
        Body body = decrypted.body;
        if (decrypted.expired && isContainer(message.media)) {
            // The encrypted file can never be opened again: do not offer it for download.
            message.media = new TLRPC.TL_messageMediaEmpty();
        }
        message.message = body.text;
        message.entities = body.entities;
        if (body.entities.isEmpty()) {
            message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        } else {
            message.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
        if (extras.hasBoard()) {
            long uid = ownerUid != 0 ? ownerUid : (decrypted.key == null ? 0 : decrypted.key.ownerUid);
            long boardChat = decrypted.key != null ? decrypted.key.dialogId : dialogId;
            if (uid != 0) {
                SpiderBoards.show(uid, message, dialogId, extras, boardChat, decrypted.sender, decrypted.sender == uid || decrypted.sender <= 0 && asChat, date);
            }
        } else if (extras.rich != null) {
            SpiderRich.show(message, extras.rich);
        }
    }

    /** A message this chat's own keys do not open: maybe a copy of an encrypted message of another chat. */
    private static boolean applyForwarded(long ownerUid, TLRPC.Message message, long dialogId, long sender) {
        String rawWire = message.message;
        int kind = SpiderCodec.kind(rawWire);
        if (kind == SpiderV2Codec.VERSION_MSG_V2) {
            int acc = deserializingAccount();
            boolean viewOnce = message.media != null && message.media.ttl_seconds != 0;
            int chState = SpiderArchive.channelStateOf(acc, dialogId, message);
            SpiderV2Manager.ForwardedOpenResult fr = SpiderV2Manager.openForwardedV2(
                    ownerUid, rawWire, dialogId, sender, message.id, message.date, viewOnce, chState);
            if (fr == null) {
                Decrypted archived = openFromArchive(ownerUid, rawWire, dialogId, sender);
                if (archived == null) {
                    return false;
                }
                SpiderMarks.mark(ownerUid, dialogId, message.id);
                applyDecrypted(ownerUid, message, archived, dialogId);
                SpiderMentions.onMessage(ownerUid, message, dialogId, sender);
                return true;
            }
            if (fr.result.trustedLock) {
                SpiderMarks.mark(ownerUid, dialogId, message.id);
            }
            SpiderForward.noteForeign(ownerUid, dialogId, message.id, fr.sourceDialogId);
            applyV2ResultToMessage(ownerUid, dialogId, message, fr.result);
            SpiderMentions.onMessage(ownerUid, message, dialogId, sender);
            return true;
        }
        Decrypted d = openForwarded(ownerUid, rawWire, message.fwd_from, dialogId, sender);
        if (d == null) {
            d = openFromArchive(ownerUid, rawWire, dialogId, sender);
        }
        if (d == null) {
            return false;
        }
        SpiderMarks.mark(ownerUid, dialogId, message.id);
        SpiderForward.noteForeign(ownerUid, dialogId, message.id, d.key == null ? dialogId : d.key.dialogId);
        boolean viewOnce = message.media != null && message.media.ttl_seconds != 0;
        applyDecrypted(ownerUid, message, d, dialogId);
        if (!viewOnce && !d.expired && d.rawBody != null) {
            archiveMessage(ownerUid, dialogId, message, rawWire, d, true);
        }
        SpiderMentions.onMessage(ownerUid, message, dialogId, sender);
        return true;
    }

    /** The document an encrypted attachment travels in, as the server and people without Spidergram see it. */
    static boolean isContainer(TLRPC.MessageMedia media) {
        return media instanceof TLRPC.TL_messageMediaDocument && media.document != null
                && SpiderMedia.CONTAINER_MIME.equals(media.document.mime_type)
                && SpiderMedia.CONTAINER_NAME.equals(FileLoader.getDocumentFileName(media.document));
    }

    public static void onShortChatMessage(TLRPC.TL_updateShortChatMessage update) {
        if (update == null || !SpiderCodec.looksEncrypted(update.message)) {
            return;
        }
        long ownerUid = SpiderKeys.uidOf(deserializingAccount());
        long dialogId = -update.chat_id;
        boolean repeated = SpiderRelay.onTelegramCopy(ownerUid, update.message, dialogId, update.id, update.fwd_from == null && isSomebodyElse(ownerUid, update.from_id));
        if (onShortControl(ownerUid, update, dialogId, update.from_id)) {
            return;
        }
        openShort(ownerUid, update, dialogId, update.from_id == -dialogId ? 0 : update.from_id, update.from_id, repeated);
    }

    /** Messages with an attachment in a short update that came a second time: "ownerUid:dialogId:id". */
    private static final java.util.Set<String> repeatedShorts = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /**
     * MessagesController.processUpdates: a message has been made out of a short update. There was no room in that for a
     * place, a contact, a poll, a checklist, a formatted message or an effect, so the text still is the ciphertext.
     */
    public static void onShortBuilt(int account, TLRPC.Message message) {
        int kind = message == null ? 0 : SpiderCodec.kind(message.message);
        if (message == null || !SpiderCodec.looksEncrypted(message.message)
                || (kind != SpiderCodec.VERSION && kind != SpiderV2Codec.VERSION_MSG_V2)) {
            return;
        }
        long ownerUid = SpiderKeys.uidOf(account);
        if (ownerUid == 0 || !SpiderKeys.hasAny(ownerUid)) {
            return;
        }
        int before = pushAccount(account);
        try {
            long dialogId = message.dialog_id;
            long person = message.out || message.from_id == null ? ownerUid : message.from_id.user_id;
            boolean repeated = repeatedShorts.remove(ownerUid + ":" + dialogId + ":" + message.id);
            String rawWire = message.message;
            boolean viewOnce = message.media != null && message.media.ttl_seconds != 0;
            if (kind == SpiderV2Codec.VERSION_MSG_V2 || (kind == SpiderCodec.VERSION && SpiderV2Manager.isV2Chat(ownerUid, dialogId))) {
                int chState = SpiderArchive.channelStateOf(account, dialogId, message);
                SpiderV2Store.ArchiveContext ctx = buildArchiveContext(account, dialogId, message, chState);
                SpiderV2Engine.RecvResult res = SpiderV2Manager.receiveSingle(
                        ownerUid, dialogId, SpiderCodec.CONTEXT_MESSAGE, rawWire, person, viewOnce, message.date, ctx);
                applyV2Outcome(account, ownerUid, dialogId, message, rawWire, person, viewOnce, repeated, res);
                return;
            }
            Decrypted d = decrypt(ownerUid, rawWire, dialogId, person, SpiderCodec.CONTEXT_MESSAGE);
            if (d == null || d.expired) {
                Decrypted archived = openFromArchive(ownerUid, rawWire, dialogId, person);
                if (archived != null) {
                    d = archived;
                }
            }
            if (d == null) {
                if (!applyForwarded(ownerUid, message, dialogId, person)) {
                    showAuthorUnverified(ownerUid, message, dialogId, person);
                }
                return;
            }
            SpiderMarks.mark(ownerUid, dialogId, message.id);
            TLRPC.MessageReplyHeader reply = replyFromRef(ownerUid, dialogId, d.ref(), message.reply_to);
            if (reply != null) {
                message.reply_to = reply;
                message.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            }
            applyDecrypted(ownerUid, message, d, dialogId);
            if (!viewOnce && !d.expired && d.rawBody != null) {
                archiveMessage(ownerUid, dialogId, message, rawWire, d, false);
            }
            SpiderChanges.merge(ownerUid, message, dialogId);
            if (repeated) {
                noteRepeated(message);
            } else {
                SpiderMentions.onMessage(ownerUid, message, dialogId, person);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            popAccount(before);
        }
    }

    /** Decrypts a short update in place; what has no room in it waits for {@link #onShortBuilt}. */
    private static void openShort(long ownerUid, TLRPC.Updates update, long dialogId, long sender, long person, boolean repeated) {
        if (ownerUid == 0) {
            return;
        }
        String rawWire = update.message;
        int kind = SpiderCodec.kind(rawWire);
        if (kind == SpiderV2Codec.VERSION_MSG_V2 || (kind == SpiderCodec.VERSION && SpiderV2Manager.isV2Chat(ownerUid, dialogId))) {
            int acc = deserializingAccount();
            SpiderV2Store.ArchiveContext ctx = new SpiderV2Store.ArchiveContext();
            ctx.dialogId = dialogId;
            ctx.msgId = Math.max(0, update.id);
            ctx.date = update.date > 0 ? update.date : (int) SpiderKeys.now();
            ctx.out = update.out;
            ctx.channelState = SpiderArchive.channelStateOf(acc, dialogId, null);
            SpiderV2Engine.RecvResult res = SpiderV2Manager.receiveSingle(
                    ownerUid, dialogId, SpiderCodec.CONTEXT_MESSAGE, rawWire, sender, false, update.date, ctx);
            long source = 0;
            if (kind == SpiderV2Codec.VERSION_MSG_V2 && (res == null || res.status == SpiderV2Engine.RecvStatus.UNKNOWN_EPOCH
                    || res.status == SpiderV2Engine.RecvStatus.DECRYPT_FAILED)) {
                // Maybe a copy of a message of another chat, as in applyForwarded.
                SpiderV2Manager.ForwardedOpenResult fr = SpiderV2Manager.openForwardedV2(
                        ownerUid, rawWire, dialogId, sender, update.id, update.date, false, ctx.channelState);
                if (fr != null) {
                    res = fr.result;
                    source = fr.sourceDialogId;
                    SpiderForward.noteForeign(ownerUid, dialogId, update.id, source);
                }
            }
            if (res == null || res.status == SpiderV2Engine.RecvStatus.UNKNOWN_EPOCH) {
                if (res != null && update.fwd_from == null && isSupportedDialog(ownerUid, dialogId) && SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
                    SpiderV2Manager.onUnknownEpoch(acc, ownerUid, dialogId, rawWire, update.id, person, update.date, false);
                    update.message = SpiderStrings.V2_WAITING_KEY;
                    update.entities = new ArrayList<>();
                    update.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
                }
                return;
            }
            if (res.status == SpiderV2Engine.RecvStatus.INVALID_SIGNATURE || res.status == SpiderV2Engine.RecvStatus.SENDER_REJECTED) {
                update.message = SpiderStrings.V2_AUTHOR_UNVERIFIED;
                update.entities = new ArrayList<>();
                update.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
                SpiderMarks.replaceFlags(ownerUid, dialogId, update.id, SpiderMarks.FLAG_AUTHOR_UNVERIFIED);
                return;
            }
            if (res.status == SpiderV2Engine.RecvStatus.KEY_ERASED
                    || res.status == SpiderV2Engine.RecvStatus.EXPIRED_KEY
                    || res.status == SpiderV2Engine.RecvStatus.DOWNGRADE_REJECTED
                    || res.status == SpiderV2Engine.RecvStatus.DECRYPT_FAILED) {
                update.message = SpiderStrings.V2_UNAVAILABLE;
                update.entities = new ArrayList<>();
                update.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
                return;
            }
            if (res.isMedia || res.body == null) {
                return;
            }
            Body b = Body.unpack(res.body);
            if (b == null || b.extras.hasBoard() || b.extras.rich != null || b.extras.effect != 0) {
                if (repeated) {
                    if (repeatedShorts.size() > 200) repeatedShorts.clear();
                    repeatedShorts.add(ownerUid + ":" + dialogId + ":" + update.id);
                }
                return;
            }
            if (res.status == SpiderV2Engine.RecvStatus.DOWNGRADE_LEGACY_V1) {
                SpiderMarks.replaceFlags(ownerUid, dialogId, update.id, SpiderMarks.FLAG_LEGACY_FORMAT);
            } else if (res.trustedLock) {
                SpiderMarks.mark(ownerUid, dialogId, update.id);
            }
            TLRPC.MessageReplyHeader reply = source != 0 ? null : replyFromRef(ownerUid, dialogId, b.ref, update.reply_to);
            if (reply != null) {
                update.reply_to = reply;
                update.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            }
            TLRPC.TL_message m = new TLRPC.TL_message();
            m.id = update.id;
            m.date = update.date;
            m.out = update.out;
            m.flags = update.flags;
            m.reply_to = update.reply_to;
            m.fwd_from = update.fwd_from;
            m.mentioned = update.mentioned;
            m.media_unread = update.media_unread;
            m.message = rawWire;
            Decrypted d = new Decrypted();
            d.body = b;
            d.sender = res.senderUserId;
            d.rawBody = res.body;
            applyDecrypted(ownerUid, m, d, dialogId);
            if (dialogId > 0 && (person == ownerUid || person == dialogId)) {
                SpiderNoCopy.onMessage(ownerUid, dialogId, person == ownerUid, b.extras.noCopy);
                if (b.extras.confirmDevices != null && person != ownerUid) {
                    if (SpiderSecurityPrefs.onIncomingConfirmRule(ownerUid, dialogId, false, b.extras.confirmDevices)) {
                        SpiderAuto.onConfirmDevicesSettingChanged(ownerUid, dialogId);
                    }
                }
            }
            if (repeated) {
                noteRepeated(m);
            } else {
                SpiderMentions.onMessage(ownerUid, m, dialogId, person);
            }
            update.message = m.message;
            update.entities = m.entities;
            update.reply_to = m.reply_to;
            update.fwd_from = m.fwd_from;
            update.mentioned = m.mentioned;
            update.media_unread = m.media_unread;
            update.flags = m.flags;
            return;
        }
        Decrypted d = decrypt(ownerUid, rawWire, dialogId, sender, SpiderCodec.CONTEXT_MESSAGE);
        if (d == null || d.expired) {
            Decrypted archived = openFromArchive(ownerUid, rawWire, dialogId, person);
            if (archived != null) {
                d = archived;
            }
        }
        boolean forwarded = d == null;
        if (forwarded) {
            d = openForwarded(ownerUid, rawWire, update.fwd_from, dialogId, person);
        }
        if (d == null || d.body == null || d.extras().hasBoard() || d.extras().rich != null || d.extras().effect != 0) {
            if (d == null && update.fwd_from == null && isSupportedDialog(ownerUid, dialogId)) {
                noteUnknownKey(ownerUid, dialogId, rawWire, update.date);
            }
            if (d != null && repeated && !forwarded) {
                if (repeatedShorts.size() > 200) {
                    repeatedShorts.clear();
                }
                repeatedShorts.add(ownerUid + ":" + dialogId + ":" + update.id);
            }
            return;
        }
        SpiderMarks.mark(ownerUid, dialogId, update.id);
        if (forwarded) {
            SpiderForward.noteForeign(ownerUid, dialogId, update.id, d.key == null ? dialogId : d.key.dialogId);
        } else {
            TLRPC.MessageReplyHeader reply = replyFromRef(ownerUid, dialogId, d.ref(), update.reply_to);
            if (reply != null) {
                update.reply_to = reply;
                update.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            }
        }
        // The same steps as for a full message, on a message that only carries the parts.
        TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = update.id;
        m.date = update.date;
        m.out = update.out;
        m.flags = update.flags;
        m.reply_to = update.reply_to;
        m.fwd_from = update.fwd_from;
        m.mentioned = update.mentioned;
        m.media_unread = update.media_unread;
        m.message = rawWire;
        applyDecrypted(ownerUid, m, d, dialogId);
        if (!d.expired && d.rawBody != null) {
            archiveMessage(ownerUid, dialogId, m, rawWire, d, forwarded);
        }
        if (repeated && !forwarded) {
            noteRepeated(m);
        } else {
            SpiderMentions.onMessage(ownerUid, m, dialogId, person);
        }
        update.message = m.message;
        update.entities = m.entities;
        update.reply_to = m.reply_to;
        update.fwd_from = m.fwd_from;
        update.mentioned = m.mentioned;
        update.media_unread = m.media_unread;
        update.flags = m.flags;
    }

    /**
     * What {@link #onMessage} does before decrypting, for the short updates of private chats and
     * basic groups: Telegram builds the message right from the update, nothing reads it again.
     * True if there is nothing left to decrypt.
     */
    private static boolean onShortControl(long ownerUid, TLRPC.Updates update, long dialogId, long sender) {
        int kind = SpiderCodec.kind(update.message);
        noteChatTraffic(ownerUid, dialogId, sender, kind, update.message, update.fwd_from, update.date);
        SpiderPush.noteEncrypted(ownerUid, dialogId, update.id);
        if (kind != SpiderCodec.CONTROL) {
            return ownerUid == 0 || !SpiderKeys.hasAny(ownerUid);
        }
        if (ownerUid != 0 && SpiderAuto.hasAny()) {
            TLRPC.TL_message m = new TLRPC.TL_message();
            m.id = update.id;
            m.date = update.date;
            m.out = update.out;
            m.message = update.message;
            String shown = SpiderAuto.onControl(ownerUid, m, dialogId, sender);
            if (shown != null) {
                update.message = shown;
                update.entities = new ArrayList<>();
                update.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            }
        }
        return true;
    }

    /** Private chats: the short update Telegram sends for a plain text message. */
    public static void onShortMessage(TLRPC.TL_updateShortMessage update) {
        if (update == null || !SpiderCodec.looksEncrypted(update.message)) {
            return;
        }
        long ownerUid = SpiderKeys.uidOf(deserializingAccount());
        long dialogId = update.user_id;
        long sender = update.out ? ownerUid : dialogId;
        if (!isSupportedDialog(ownerUid, dialogId)) {
            int k = SpiderCodec.kind(update.message);
            if (ownerUid != 0 && SpiderKeys.hasAny(ownerUid) && (k == SpiderCodec.VERSION || k == SpiderV2Codec.VERSION_MSG_V2)) {
                SpiderPush.noteEncrypted(ownerUid, dialogId, update.id);
                openShort(ownerUid, update, dialogId, sender, sender, false);
            }
            return;
        }
        boolean repeated = SpiderRelay.onTelegramCopy(ownerUid, update.message, dialogId, update.id, update.fwd_from == null && isSomebodyElse(ownerUid, sender));
        if (onShortControl(ownerUid, update, dialogId, sender)) {
            return;
        }
        openShort(ownerUid, update, dialogId, sender, sender, repeated);
    }

    public static void onDraft(TLRPC.DraftMessage draft) {
        if (draft == null || !SpiderCodec.looksEncrypted(draft.message) || !SpiderKeys.hasAny()) {
            return;
        }
        long ownerUid = SpiderKeys.uidOf(deserializingAccount());
        if (SpiderCodec.kind(draft.message) == SpiderV2Codec.VERSION_SVC_V2) {
            byte[] rawBody = SpiderV2Manager.openDraft(ownerUid, draft.message);
            if (rawBody == null) {
                return;
            }
            Body body = Body.unpack(rawBody);
            if (body == null) {
                return;
            }
            draft.rich_message = body.extras.rich;
            draft.message = body.extras.rich != null ? "" : body.text;
            draft.entities = body.extras.rich != null ? new ArrayList<>() : body.entities;
            if (draft.entities.isEmpty()) {
                draft.flags &= ~8;
            } else {
                draft.flags |= 8;
            }
            return;
        }
        SpiderCodec.Envelope envelope = SpiderCodec.parse(draft.message);
        if (envelope == null) {
            return;
        }
        Body body = null;
        if (ownerUid != 0) {
            SpiderKeys.Key key = SpiderKeys.byId(ownerUid, envelope.keyId);
            if (key != null) {
                body = open(envelope, key, SpiderCodec.CONTEXT_DRAFT, 0);
            }
        } else {
            for (SpiderKeys.Key k : SpiderKeys.allById(envelope.keyId)) {
                body = open(envelope, k, SpiderCodec.CONTEXT_DRAFT, 0);
                if (body != null) {
                    break;
                }
            }
        }
        if (body == null) {
            return;
        }
        draft.rich_message = body.extras.rich;
        draft.message = body.extras.rich != null ? "" : body.text;
        draft.entities = body.extras.rich != null ? new ArrayList<>() : body.entities;
        if (draft.entities.isEmpty()) {
            draft.flags &= ~8;
        } else {
            draft.flags |= 8;
        }
    }

    /** A decrypted message: either text (body) or an attachment descriptor (media). */
    private static final class Decrypted {
        Body body;
        SpiderMedia.Descriptor media;
        SpiderKeys.Key key;
        /** Whose name it is sealed with, 0 = the chat's. */
        long sender;
        boolean expired;
        /** Raw decrypted payload bytes (Body.pack or Descriptor.pack) for A3 local archive. */
        byte[] rawBody;
        boolean fromArchive;

        Ref ref() {
            return body != null ? body.ref : media != null ? media.ref : null;
        }

        SpiderExtras extras() {
            SpiderExtras e = body != null ? body.extras : media != null ? media.extras : null;
            return e == null ? new SpiderExtras() : e;
        }
    }

    /** Is what this phone keeps for this ciphertext by somebody else than who has sent it now? Copies marked as forwarded are. */
    private static boolean isKeptFromAnother(long ownerUid, String rawWire, long sender) {
        if (ownerUid == 0 || rawWire == null || sender <= 0) {
            return false;
        }
        SpiderArchiveCodec.Record rec = SpiderArchive.get(ownerUid, SpiderRelayCodec.wireIdBytes(rawWire));
        return rec != null && !(rec.isForwarded() && (rec.v2Auth == null || rec.v2Auth.length == 0)) && rec.senderId > 0 && rec.senderId != sender;
    }

    /** Null also if somebody else has sent it than this time: a copy of a ciphertext does not make its text theirs. */
    private static Decrypted openFromArchive(long ownerUid, String rawWire, long dialogId, long sender) {
        return isKeptFromAnother(ownerUid, rawWire, sender) ? null : openFromArchive(ownerUid, rawWire, dialogId);
    }

    private static boolean showAuthorUnverified(long ownerUid, TLRPC.Message message, long dialogId, long sender) {
        if (!isKeptFromAnother(ownerUid, message.message, sender)) {
            return false;
        }
        message.message = SpiderStrings.V2_AUTHOR_UNVERIFIED;
        message.entities = new ArrayList<>();
        message.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        SpiderMarks.replaceFlags(ownerUid, dialogId, message.id, SpiderMarks.FLAG_AUTHOR_UNVERIFIED);
        return true;
    }

    private static Decrypted openFromArchive(long ownerUid, String rawWire, long dialogId) {
        if (ownerUid == 0 || rawWire == null) {
            return null;
        }
        try {
            byte[] wireId = SpiderRelayCodec.wireIdBytes(rawWire);
            SpiderArchiveCodec.Record rec = SpiderArchive.get(ownerUid, wireId);
            if (rec == null) {
                return null;
            }
            if (rec.dialogId != dialogId && !rec.isForwarded()) {
                return null;
            }
            Decrypted d = new Decrypted();
            d.sender = rec.senderId;
            d.rawBody = rec.body;
            d.fromArchive = true;
            if (rec.isMedia()) {
                d.media = SpiderMedia.Descriptor.unpack(rec.body);
                return d.media == null ? null : d;
            }
            d.body = Body.unpack(rec.body);
            return d;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private static void archiveMessage(long ownerUid, long dialogId, TLRPC.Message message, String rawWire, Decrypted d, boolean forwarded) {
        if (ownerUid == 0 || dialogId == 0 || rawWire == null || d == null || d.rawBody == null) {
            return;
        }
        if (message.media != null && message.media.ttl_seconds != 0) {
            return; // view-once media is never archived
        }
        try {
            byte[] wireId = SpiderRelayCodec.wireIdBytes(rawWire);
            if (d.fromArchive) {
                if (message.id > 0) {
                    SpiderArchive.updateMsgId(ownerUid, wireId, dialogId, message.id);
                }
                if (d.media != null && TextUtils.isEmpty(message.attachPath)) {
                    java.io.File restored = SpiderBackup.restoredMediaFile(ownerUid, SpiderControl.toHex(wireId));
                    if (restored != null) {
                        message.attachPath = restored.getAbsolutePath();
                    }
                }
                return;
            }
            if (SpiderArchive.has(ownerUid, wireId)) {
                if (message.id > 0) {
                    SpiderArchive.updateMsgId(ownerUid, wireId, dialogId, message.id);
                }
                if (d.media != null) {
                    SpiderMedia.rememberWireForMessage(deserializingAccount(), ownerUid, message, SpiderControl.toHex(wireId));
                }
                return;
            }
            int acc = deserializingAccount();
            SpiderArchiveCodec.Record rec = new SpiderArchiveCodec.Record();
            rec.wireId = wireId;
            rec.dialogId = dialogId;
            rec.topicId = topicOfMessage(acc, dialogId, message);
            rec.msgId = Math.max(0, message.id);
            rec.senderId = d.sender != 0 ? d.sender : senderOf(ownerUid, message, dialogId);
            rec.date = message.date > 0 ? message.date : (int) SpiderKeys.now();
            rec.editDate = message.edit_date;
            rec.replyToMsgId = message.reply_to != null ? message.reply_to.reply_to_msg_id : 0;
            rec.groupedId = message.grouped_id;
            Ref ref = d.ref();
            if (ref != null && ref.wireId != null) {
                rec.replyWire = ref.wireId;
            }
            int flags = 0;
            if (message.out) {
                flags |= SpiderArchiveCodec.FLAG_OUT;
            }
            if (forwarded) {
                flags |= SpiderArchiveCodec.FLAG_FORWARDED;
            }
            if (d.media != null) {
                flags |= SpiderArchiveCodec.FLAG_IS_MEDIA;
            }
            flags = SpiderArchive.applyChannelFlags(flags, SpiderArchive.channelStateOf(acc, dialogId, message));
            rec.flags = flags;
            rec.lockKind = forwarded ? SpiderArchiveCodec.LOCK_FORWARDED : SpiderArchiveCodec.LOCK_TELEGRAM;
            rec.body = d.rawBody;
            SpiderArchive.putBatched(ownerUid, rec);
            if (d.media != null) {
                SpiderMedia.rememberWireForMessage(acc, ownerUid, message, SpiderControl.toHex(wireId));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    static long topicOfMessage(int account, long dialogId, TLRPC.Message message) {
        if (!isForum(account, dialogId)) {
            return 0;
        }
        if (message.reply_to != null && message.reply_to.forum_topic) {
            int t = message.reply_to.reply_to_top_id != 0 ? message.reply_to.reply_to_top_id : message.reply_to.reply_to_msg_id;
            return t > 0 ? t : 1;
        }
        return 1;
    }

    /** Reconstructs a local TLRPC.Message from an archive record (for A4 relay-only restore & A2 transfer). */
    public static TLRPC.Message buildMessageFromArchiveRecord(int account, long ownerUid, SpiderArchiveCodec.Record rec) {
        if (rec == null || rec.body == null) {
            return null;
        }
        try {
            MessagesController controller = MessagesController.getInstance(account);
            TLRPC.TL_message m = new TLRPC.TL_message();
            m.dialog_id = rec.dialogId;
            m.peer_id = controller.getPeer(rec.dialogId);
            if (rec.senderId > 0) {
                m.from_id = new TLRPC.TL_peerUser();
                m.from_id.user_id = rec.senderId;
                m.flags |= TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
            }
            m.id = rec.msgId;
            m.date = rec.date;
            m.edit_date = rec.editDate;
            if (rec.editDate > 0) {
                m.flags |= TLRPC.MESSAGE_FLAG_EDITED;
            }
            m.out = rec.isOut() || (rec.senderId > 0 && rec.senderId == ownerUid);
            m.grouped_id = rec.groupedId;
            if (rec.groupedId != 0) {
                m.flags |= 131072;
            }
            if (rec.topicId > 1 || rec.replyToMsgId > 0) {
                TLRPC.TL_messageReplyHeader h = new TLRPC.TL_messageReplyHeader();
                if (rec.topicId > 1) {
                    h.forum_topic = true;
                    if (rec.replyToMsgId > 0) {
                        h.reply_to_msg_id = rec.replyToMsgId;
                        h.reply_to_top_id = (int) rec.topicId;
                        h.flags |= 16 | 2;
                    } else {
                        h.reply_to_msg_id = (int) rec.topicId;
                        h.flags |= 16;
                    }
                } else {
                    h.reply_to_msg_id = rec.replyToMsgId;
                    h.flags |= 16;
                }
                m.reply_to = h;
                m.flags |= TLRPC.MESSAGE_FLAG_REPLY;
            }
            if (rec.isMedia()) {
                SpiderMedia.Descriptor desc = SpiderMedia.Descriptor.unpack(rec.body);
                if (desc == null) {
                    return null;
                }
                m.message = desc.caption;
                m.entities = desc.entities;
                if (desc.hasFile()) {
                    java.io.File restored = SpiderBackup.restoredMediaFile(ownerUid, rec.wireIdHex());
                    if (restored != null && restored.isFile() && restored.length() > 0) {
                        m.media = SpiderMedia.restoredLocalMedia(desc, restored, rec.date);
                        m.attachPath = restored.getAbsolutePath();
                    }
                    if (m.media == null && rec.relayObjectId != null && rec.relayObjectId.length == SpiderArchiveCodec.OBJECT_ID_BYTES) {
                        m.media = SpiderMedia.relayMedia(ownerUid, desc, null, rec.relayObjectId, rec.date);
                    }
                    if (m.media == null) {
                        m.media = new TLRPC.TL_messageMediaEmpty();
                        if (TextUtils.isEmpty(m.message)) {
                            m.message = SpiderStrings.BACKUP_FILE_NOT_SAVED;
                        } else {
                            m.message = SpiderStrings.BACKUP_FILE_NOT_SAVED + "\n" + m.message;
                        }
                    }
                } else {
                    m.media = SpiderMedia.inlineMedia(desc);
                }
                if (desc.extras != null && desc.extras.forward != null) {
                    SpiderExtras.applyForward(m, desc.extras.forward);
                }
            } else {
                Body body = Body.unpack(rec.body);
                m.message = body.text;
                m.entities = body.entities;
                m.media = new TLRPC.TL_messageMediaEmpty();
                if (body.extras != null) {
                    if (body.extras.forward != null) {
                        SpiderExtras.applyForward(m, body.extras.forward);
                    }
                    if (body.extras.rich != null && !body.extras.hasBoard()) {
                        SpiderRich.show(m, body.extras.rich);
                    }
                    if (body.extras.hasBoard()) {
                        SpiderBoards.show(ownerUid, m, rec.dialogId, body.extras, rec.dialogId, rec.senderId, m.out, rec.date);
                    }
                }
            }
            SpiderEntities.complete(m.message, m.entities);
            if (m.entities != null && !m.entities.isEmpty()) {
                m.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
            }
            m.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
            return m;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * A copy of an encrypted message outside the chat (or not from the person) it was made for:
     * <ul>
     * <li>forwarded by Spidergram into a chat without encryption: sealed for that purpose with the key
     * of the chat it comes from ({@link SpiderForward});</li>
     * <li>forwarded by Telegram's servers (the official app, an old Spidergram): the original
     * ciphertext, made for its own chat and author. Telegram's forward header names the author; if it
     * only has a name, the people of that chat are tried. The wrong ones fail to authenticate.</li>
     * </ul>
     * Either way it opens only on a phone that has the keys of the original chat.
     */
    private static Decrypted openForwarded(long ownerUid, String text, TLRPC.MessageFwdHeader fwd, long dialogId, long sender) {
        SpiderCodec.Envelope envelope = SpiderCodec.parse(text);
        SpiderKeys.Key key = envelope == null || ownerUid == 0 ? null : SpiderKeys.byId(ownerUid, envelope.keyId);
        if (key == null) {
            return null;
        }
        java.util.LinkedHashSet<Long> people = new java.util.LinkedHashSet<>();
        people.add(sender == dialogId && dialogId < 0 ? 0L : sender);
        people.add(0L);
        if (fwd != null && fwd.from_id != null) {
            long author = DialogIdOf.peer(fwd.from_id);
            people.add(author == key.dialogId ? 0L : author);
        }
        for (long person : people) {
            Decrypted d = tryOpen(envelope, key, SpiderCodec.CONTEXT_FORWARD, person);
            if (d != null) {
                SpiderExtras.Forward f = d.extras().forward;
                // Made for another chat and put here by somebody who is not a server forwarding it: not accepted.
                return fwd != null || f != null && isWireIdOf(ownerUid, dialogId, f.target) ? d : null;
            }
        }
        if (fwd == null) {
            return null;
        }
        people.addAll(SpiderAuto.people(ownerUid, key.dialogId));
        for (long person : people) {
            Decrypted d = tryOpen(envelope, key, SpiderCodec.CONTEXT_MESSAGE, person);
            if (d != null) {
                return d;
            }
        }
        return null;
    }

    /** True if this is the wire id of this chat for this account. */
    private static boolean isWireIdOf(long ownerUid, long dialogId, long wireId) {
        if (dialogId <= 0) {
            return dialogId == wireId;
        }
        return ownerUid != 0 && wireChatId(ownerUid, dialogId) == wireId;
    }

    private static Decrypted tryOpen(SpiderCodec.Envelope envelope, SpiderKeys.Key key, byte context, long senderId) {
        try {
            SpiderCodec.Opened opened = SpiderCodec.openAny(envelope, key.aeadKey, context, wireChatId(key.ownerUid, key.dialogId), senderId);
            Decrypted d = new Decrypted();
            d.key = key;
            d.sender = senderId;
            d.rawBody = opened.body;
            if (opened.media) {
                d.media = SpiderMedia.Descriptor.unpack(opened.body);
                return d.media == null ? null : d;
            }
            d.body = Body.unpack(opened.body);
            return d;
        } catch (SpiderCrypto.AuthenticationException e) {
            return null;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * A message that answers one Telegram has no id for (it went through the backup channel only)
     * names it inside the ciphertext. Returns the reply header for this phone, or null if there is
     * nothing to add.
     */
    private static TLRPC.MessageReplyHeader replyFromRef(long ownerUid, long dialogId, Ref ref, TLRPC.MessageReplyHeader old) {
        if (ref == null || ref.wireId == null) {
            return null;
        }
        boolean topicOnly = old != null && old.forum_topic && old.reply_to_top_id == 0;
        if (old != null && old.reply_to_msg_id != 0 && !topicOnly) {
            return null; // Telegram knows what it answers
        }
        int id = SpiderRelay.localIdForWire(ownerUid, dialogId, SpiderControl.toHex(ref.wireId));
        if (id == 0) {
            return null;
        }
        TLRPC.TL_messageReplyHeader header = new TLRPC.TL_messageReplyHeader();
        header.reply_to_msg_id = id;
        header.flags |= 16;
        if (topicOnly) {
            header.forum_topic = true;
            header.reply_to_top_id = old.reply_to_msg_id;
            header.flags |= 8 | 2;
        }
        return header;
    }

    /** The header of an answer to a message of another chat; Telegram's own one stays if there is one. */
    static TLRPC.MessageReplyHeader withReplyFrom(TLRPC.MessageReplyHeader old, SpiderExtras.ReplyFrom from) {
        if (old != null && (old.reply_from != null || old.reply_to_peer_id != null)) {
            return old;
        }
        TLRPC.TL_messageReplyHeader header = SpiderExtras.replyFromHeader(from);
        if (old != null && old.forum_topic) {
            header.forum_topic = true;
            header.reply_to_top_id = old.reply_to_top_id != 0 ? old.reply_to_top_id : old.reply_to_msg_id;
            header.flags |= 8 | 2;
        }
        return header;
    }

    private static Decrypted decrypt(long ownerUid, String text, long dialogId, long senderId, byte context) {
        SpiderCodec.Envelope envelope = SpiderCodec.parse(text);
        if (envelope == null || ownerUid == 0) {
            return null;
        }
        SpiderKeys.Key key = SpiderKeys.byId(ownerUid, envelope.keyId);
        if (key == null) {
            if (SpiderKeys.wasPruned(ownerUid, envelope.keyId)) {
                // Its key was deleted by age on purpose: say so instead of asking for it again.
                Decrypted d = new Decrypted();
                d.body = Body.note(SpiderStrings.EXPIRED);
                d.expired = true;
                return d;
            }
            return null;
        }
        if (key.dialogId != dialogId) {
            return null;
        }
        Decrypted d = tryOpen(envelope, key, context, senderId);
        if (d != null && context == SpiderCodec.CONTEXT_MESSAGE && dialogId > 0 && (senderId == ownerUid || senderId == dialogId)) {
            SpiderNoCopy.onMessage(ownerUid, dialogId, senderId == ownerUid, d.extras().noCopy);
            if (d.extras().confirmDevices != null && senderId != ownerUid) {
                if (SpiderSecurityPrefs.onIncomingConfirmRule(ownerUid, dialogId, false, d.extras().confirmDevices)) {
                    SpiderAuto.onConfirmDevicesSettingChanged(ownerUid, dialogId);
                }
            }
        }
        return d;
    }

    private static void noteUnknownKey(long ownerUid, long dialogId, String text, long date) {
        SpiderCodec.Envelope envelope = SpiderCodec.parse(text);
        if (envelope != null && ownerUid != 0 && SpiderKeys.byId(ownerUid, envelope.keyId) == null && !SpiderKeys.wasPruned(ownerUid, envelope.keyId)) {
            SpiderAuto.onUnknownKey(ownerUid, dialogId, envelope.keyId, date);
        }
    }

    private static Body open(SpiderCodec.Envelope envelope, SpiderKeys.Key key, byte context, long senderId) {
        try {
            return Body.unpack(SpiderCodec.open(envelope, key.aeadKey, context, wireChatId(key.ownerUid, key.dialogId), senderId));
        } catch (SpiderCrypto.AuthenticationException e) {
            return null;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    // ---- outgoing -------------------------------------------------------------------------------

    /** In the requests that send a message. */
    private static final int FLAG_EFFECT = 262144;

    private static <V> java.util.Map<Long, V> recent() {
        return java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<Long, V>() {
            @Override
            protected boolean removeEldestEntry(java.util.Map.Entry<Long, V> eldest) {
                return size() > 300;
            }
        });
    }

    /** Ciphertext our messages went out as, by random_id, until Telegram gives them their id. */
    private static final java.util.Map<Long, String> sentWires = recent();
    /** What our messages answer, by random_id, where Telegram's own reply id cannot say it. */
    private static final java.util.Map<Long, Ref> replyRefs = recent();

    /** Our messages that answer a message of another chat, by random_id: whose message that is. */
    private static final java.util.Map<Long, SpiderExtras.ReplyFrom> replyFroms = recent();
    /** The album our messages belong to, by random_id (Telegram makes its own number for what it delivers). */
    private static final java.util.Map<Long, Long> groupIds = recent();
    /** The effect our messages have, by random_id. */
    private static final java.util.Map<Long, Long> effects = recent();
    /** The forum topic our outgoing messages belong to, by random_id (Telegram omits top_msg_id for General). */
    private static final java.util.Map<Long, Long> sentTopics = recent();

    /** SendMessagesHelper: remembers the exact forum topic and B4 send-time encryption intent of an outgoing message. */
    public static void noteTopic(int account, long dialogId, long randomId, long topicId) {
        if (randomId == 0) {
            return;
        }
        long uid = SpiderKeys.uidOf(account);
        if (isForum(account, dialogId)) {
            sentTopics.put(randomId, normalizeTopic(account, dialogId, topicId));
        }
        if (uid != 0 && isSupportedDialog(uid, dialogId)) {
            long normTopic = normalizeTopic(account, dialogId, topicId);
            boolean configured = SpiderAuto.isAuto(uid, dialogId) || SpiderKeys.hasKeysForUid(uid, dialogId);
            boolean alwaysEnc = SpiderSecurityPrefs.isAlwaysEncrypt(account, dialogId);
            boolean explicitPlain = !configured
                    || (!alwaysEnc && (SpiderKeys.isSendExplicitlyDisabled(uid, dialogId)
                        || (normTopic != 0 && SpiderKeys.isTopicPlain(uid, dialogId, normTopic))
                        || (SpiderAuto.hasAgreedPlain(uid, dialogId) && !SpiderKeys.hasSendableKeyForUid(uid, dialogId))));
            SpiderMarks.noteOutgoingEncryption(uid, randomId, !explicitPlain);
        }
    }

    /** SpiderRelay: what this message answers has to be named inside the ciphertext (null = it has not). */
    static void noteReply(long randomId, Ref ref, SpiderExtras.ReplyFrom from, long groupId) {
        if (randomId == 0) {
            return;
        }
        put(replyRefs, randomId, ref);
        put(replyFroms, randomId, from);
        put(groupIds, randomId, groupId == 0 ? null : groupId);
    }

    /** What effect goes with the messages of this request: it is named inside the ciphertext. */
    static void noteEffect(TLObject request) {
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            put(effects, r.random_id, r.effect == 0 ? null : r.effect);
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
            put(effects, r.random_id, r.effect == 0 ? null : r.effect);
        } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) request;
            for (int i = 0; i < r.multi_media.size(); i++) { // it is played with the last one
                put(effects, r.multi_media.get(i).random_id, r.effect == 0 || i != r.multi_media.size() - 1 ? null : r.effect);
            }
        }
    }

    /** Whether Telegram is not to hear of the effect: it is sold, or everybody here finds it inside the message. */
    private static boolean hidesEffect(int account, long dialogId, long effect) {
        return effect != 0 && (SpiderSold.isSoldEffect(account, effect) || SpiderCaps.everybodyHas(SpiderKeys.uidOf(account), dialogId, SpiderCaps.EFFECTS));
    }

    private static <V> void put(java.util.Map<Long, V> map, long randomId, V value) {
        if (value != null) {
            map.put(randomId, value);
        } else {
            map.remove(randomId);
        }
    }

    private static void noteWire(long randomId, String wire) {
        if (randomId == 0) {
            return;
        }
        if (wire != null) {
            sentWires.put(randomId, wire);
        } else {
            sentWires.remove(randomId);
        }
    }

    /** SendMessagesHelper: true if this message of ours left the phone encrypted. */
    public static boolean leftEncrypted(TLRPC.Message message) {
        return message != null && message.random_id != 0 && sentWires.containsKey(message.random_id);
    }

    /**
     * SendMessagesHelper: Telegram has our message and it has its server id now. In private chats
     * Telegram's answer carries no text, so nothing was decrypted on the way and this is the only
     * place where the message can get its lock. Key-exchange messages get their readable text.
     */
    public static void onSent(int account, org.telegram.messenger.MessageObject object, TLRPC.Message message) {
        if (message == null || message.id <= 0) {
            return;
        }
        long ownerUid = SpiderKeys.uidOf(account);
        try {
            String wire = message.random_id == 0 ? null : sentWires.remove(message.random_id);
            SpiderOpenly.onSent(ownerUid, org.telegram.messenger.MessageObject.getDialogId(message), message);
            if (message.random_id != 0) {
                sentTopics.remove(message.random_id);
                SpiderMarks.clearOutgoingEncryption(ownerUid, message.random_id);
                SpiderV2Manager.clearSentCache(ownerUid, "send:" + message.random_id);
            }
            if (wire != null) {
                long dialogId = org.telegram.messenger.MessageObject.getDialogId(message);
                SpiderMarks.mark(ownerUid, dialogId, message.id);
                SpiderBoards.onSent(ownerUid, dialogId, message);
                SpiderForward.Info forward = SpiderForward.outgoing(message.random_id);
                if (forward != null) {
                    SpiderKeys.Key key = keyOfWire(ownerUid, wire);
                    SpiderForward.noteForeign(ownerUid, dialogId, message.id, key == null ? forward.source : key.dialogId);
                    SpiderForward.sent(message.random_id);
                }
                int before = message.entities.size();
                SpiderEntities.complete(message.message, message.entities);
                if (message.entities.size() != before && object != null && object.messageOwner == message) {
                    message.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
                    object.forceUpdate = true;
                    object.applyNewText();
                }
                SpiderRelay.onTelegramCopy(ownerUid, wire, dialogId, message.id, false);
                // Archive our own sent message so clearing cache / removing old keys never loses it.
                if (message.media == null || message.media.ttl_seconds == 0) {
                    if (SpiderCodec.kind(wire) == SpiderV2Codec.VERSION_MSG_V2) {
                        // Already persisted atomically in pre_send_commit: just bind the server msgId
                        SpiderArchive.updateMsgId(ownerUid, SpiderRelayCodec.wireIdBytes(wire), dialogId, message.id);
                    } else {
                        int prevAcc = pushAccount(account);
                        try {
                            long sender = outgoingSender(account, dialogId, null);
                            Decrypted sentD = decrypt(ownerUid, wire, dialogId, sender, SpiderCodec.CONTEXT_MESSAGE);
                            if (sentD == null) {
                                sentD = openForwarded(ownerUid, wire, message.fwd_from, dialogId, sender);
                            }
                            if (sentD != null && !sentD.expired && sentD.rawBody != null) {
                                archiveMessage(ownerUid, dialogId, message, wire, sentD, forward != null);
                            }
                        } finally {
                            popAccount(prevAcc);
                        }
                    }
                }
            }
            if (SpiderCodec.kind(message.message) == SpiderCodec.CONTROL) {
                long ctrlDialog = org.telegram.messenger.MessageObject.getDialogId(message);
                SpiderV2Manager.onTelegramControlConfirmed(ownerUid, ctrlDialog, message.message);
                int prev = pushAccount(account);
                try {
                    onMessage(message);
                } finally {
                    popAccount(prev);
                }
                if (object != null && object.messageOwner == message && SpiderCodec.kind(message.message) != SpiderCodec.CONTROL) {
                    object.applyNewText();
                }
            }
        } catch (Throwable e) {
            FileLog.e(e); // the message is sent, whatever happens here
        }
    }

    /**
     * ConnectionsManager: the last moment before a request is written. Encrypts it if its chat is encrypted, and takes
     * out of the others what Telegram sells ({@link SpiderSold}). Returns the action that puts the original values back
     * after serialization, or null if nothing has been changed.
     */
    public static Runnable beforeWire(TLObject request, int account) throws Blocked {
        SpiderFolders.check(request);
        final Runnable tags = SpiderTags.beforeWire(account, request);
        if (tags != null) {
            return tags;
        }
        final Runnable sealed = seal(request, account);
        final Runnable sold = SpiderSold.beforeWire(account, sealed instanceof Substitute ? ((Substitute) sealed).wire : request);
        if (sold == null || sealed == null) {
            return sold == null ? sealed : sold;
        }
        Runnable both = () -> {
            sold.run();
            sealed.run();
        };
        return sealed instanceof Substitute ? new Substitute(((Substitute) sealed).wire, both) : both;
    }

    /** Encrypts the text fields of a request bound for an encrypted chat. Null if the request is not ours. */
    private static Runnable seal(TLObject request, int account) throws Blocked {
        if (request == null || !SpiderKeys.hasAny() && !SpiderAuto.hasAny() && !SpiderV2Manager.hasAnyV2()) {
            return null;
        }
        dropGhostReplies(account, request);
        noteEffect(request);
        try {
            if (SpiderOpenly.spend(request)) {
                return wireOpenly(request, account);
            }
            if (request instanceof TLRPC.TL_messages_sendMessage) {
                return wireSendMessage((TLRPC.TL_messages_sendMessage) request, account);
            } else if (request instanceof TLRPC.TL_messages_sendMedia) {
                return wireSendMedia((TLRPC.TL_messages_sendMedia) request, account);
            } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
                return wireSendMultiMedia((TLRPC.TL_messages_sendMultiMedia) request, account);
            } else if (request instanceof TLRPC.TL_messages_uploadMedia) {
                return wireUploadMedia((TLRPC.TL_messages_uploadMedia) request, account);
            } else if (request instanceof TLRPC.TL_messages_editMessage) {
                return wireEditMessage((TLRPC.TL_messages_editMessage) request, account);
            } else if (request instanceof TLRPC.TL_messages_saveDraft) {
                return wireSaveDraft((TLRPC.TL_messages_saveDraft) request, account);
            } else if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
                TLRPC.TL_messages_sendInlineBotResult r = (TLRPC.TL_messages_sendInlineBotResult) request;
                long dialogId = DialogIdOf.input(r.peer);
                if (sealingFor(account, dialogId, r.reply_to, r.random_id) != null) {
                    throw new Blocked("inline");
                }
                stopWithoutKey(account, dialogId, r.reply_to, r.random_id);
                return wirePlain(account, dialogId, r.reply_to);
            } else if (request instanceof org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage) {
                org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage r = (org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage) request;
                long dialogId = DialogIdOf.input(r.peer);
                if (sealingFor(account, dialogId, r.reply_to, r.random_id) != null) {
                    throw new Blocked("ephemeral");
                }
                stopWithoutKey(account, dialogId, r.reply_to, r.random_id);
                return wirePlain(account, dialogId, r.reply_to);
            } else if (request instanceof TLRPC.TL_messages_addPollAnswer) {
                TLRPC.TL_messages_addPollAnswer r = (TLRPC.TL_messages_addPollAnswer) request;
                long dialogId = DialogIdOf.input(r.peer);
                long uid = SpiderKeys.uidOf(account);
                stopWithoutKey(account, dialogId, null, 0);
                if (hasAnySendChannel(uid, dialogId) && !SpiderKeys.hasPlainTopics(uid, dialogId)) {
                    throw new Blocked("poll");
                }
            } else if (request instanceof TLRPC.TL_messages_sendQuickReplyMessages) {
                TLRPC.TL_messages_sendQuickReplyMessages r = (TLRPC.TL_messages_sendQuickReplyMessages) request;
                long dialogId = DialogIdOf.input(r.peer);
                if (sealingFor(account, dialogId, null, 0) != null) {
                    throw new Blocked("quick_reply");
                }
                stopWithoutKey(account, dialogId, null, 0);
            } else if (request instanceof TLRPC.TL_messages_appendTodoList) {
                TLRPC.TL_messages_appendTodoList r = (TLRPC.TL_messages_appendTodoList) request;
                long dialogId = DialogIdOf.input(r.peer);
                long uid = SpiderKeys.uidOf(account);
                stopWithoutKey(account, dialogId, null, 0);
                if (hasAnySendChannel(uid, dialogId) && !SpiderKeys.hasPlainTopics(uid, dialogId)) {
                    throw new Blocked("todo");
                }
            } else if (request instanceof TLRPC.TL_messages_forwardMessages) {
                // SpiderForward sends these itself; what comes here anyway would be a copy made by the server, readable.
                TLRPC.TL_messages_forwardMessages r = (TLRPC.TL_messages_forwardMessages) request;
                TLRPC.InputReplyTo place = r.reply_to;
                if (r.top_msg_id != 0) {
                    TLRPC.TL_inputReplyToMessage topic = new TLRPC.TL_inputReplyToMessage();
                    topic.top_msg_id = r.top_msg_id;
                    topic.flags |= 1;
                    place = topic;
                }
                if (!isExplicitlyPlain(account, DialogIdOf.input(r.to_peer), place, 0)) {
                    throw new Blocked("forward");
                }
            } else if (request instanceof TLRPC.TL_messages_composeMessageWithAI || request instanceof TLRPC.TL_messages_composeRichMessageWithAI) {
                // These do not say for which chat the text is. The screens do not offer the AI in an encrypted one; this is the second lock.
                if (SpiderGuard.onScreen(account)) {
                    throw new Blocked("ai");
                }
            } else if (request instanceof TLRPC.TL_messages_translateText) {
                for (TLRPC.TL_textWithEntities t : ((TLRPC.TL_messages_translateText) request).text) {
                    if (t != null && (SpiderGuard.isTyped(account, t.text) || SpiderGuard.isFromSealed(account, t.text))) {
                        throw new Blocked("translate");
                    }
                }
            } else if (request instanceof org.telegram.tgnet.tl.TL_account.getWebPagePreview) {
                if (SpiderGuard.isTyped(account, ((org.telegram.tgnet.tl.TL_account.getWebPagePreview) request).message)) {
                    throw new Blocked("preview");
                }
            } else if (request instanceof TLRPC.TL_messages_getInlineBotResults) {
                TLRPC.TL_messages_getInlineBotResults r = (TLRPC.TL_messages_getInlineBotResults) request;
                long dialogId = DialogIdOf.input(r.peer);
                if (dialogId != 0 && SpiderGuard.on(account, dialogId, SpidergramUi.chatOnScreen())
                        || SpiderGuard.isTyped(account, r.query)) {
                    throw new Blocked("inline_search");
                }
            }
        } catch (Blocked e) {
            if (!"preview".equals(e.getMessage()) && !"inline_search".equals(e.getMessage()) // nobody asked for these by name
                    && !SpiderOpenly.asks(account, request, e.getMessage())) { // or a question follows
                notifyBlocked(e.getMessage());
            }
            throw e;
        } catch (Throwable e) {
            FileLog.e(e);
            notifyBlocked("error");
            throw new Blocked("error");
        }
        return null;
    }

    /** The user has just agreed that this one goes readable ({@link SpiderOpenly}). Nothing encrypted goes along with it. */
    private static Runnable wireOpenly(TLObject request, int account) throws Blocked {
        long randomId = 0;
        long dialogId = 0;
        TLRPC.InputReplyTo replyTo = null;
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            randomId = r.random_id;
            dialogId = DialogIdOf.input(r.peer);
            replyTo = r.reply_to;
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
            checkNotForeign(r.media);
            randomId = r.random_id;
            dialogId = DialogIdOf.input(r.peer);
            replyTo = r.reply_to;
        } else if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            TLRPC.TL_messages_sendInlineBotResult r = (TLRPC.TL_messages_sendInlineBotResult) request;
            randomId = r.random_id;
            dialogId = DialogIdOf.input(r.peer);
            replyTo = r.reply_to;
        } else if (request instanceof org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage) {
            org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage r = (org.telegram.tgnet.tl.TL_ephemeral.TL_sendMessage) request;
            randomId = r.random_id;
            dialogId = DialogIdOf.input(r.peer);
            replyTo = r.reply_to;
        } else if (request instanceof TLRPC.TL_messages_editMessage) {
            checkNotForeign(((TLRPC.TL_messages_editMessage) request).media);
        } else if (request instanceof TLRPC.TL_messages_forwardMessages) {
            for (long id : ((TLRPC.TL_messages_forwardMessages) request).random_id) {
                noteWire(id, null);
            }
        }
        if (randomId != 0) {
            noteWire(randomId, null);
            // Not "this one goes plain": sent once more, it is asked about once more.
            SpiderMarks.clearOutgoingEncryption(SpiderKeys.uidOf(account), randomId);
        }
        return replyTo == null ? null : wirePlain(account, dialogId, replyTo);
    }

    /**
     * Returned by {@link #beforeWire} when a different request has to go on the wire, e.g. a
     * location becomes an encrypted text message. Its answer has the same type (Updates).
     */
    public static final class Substitute implements Runnable {
        public final TLObject wire;
        private final Runnable restore;

        Substitute(TLObject wire, Runnable restore) {
            this.wire = wire;
            this.restore = restore;
        }

        @Override
        public void run() {
            restore.run();
        }
    }

    /** With which key or v2 epoch, and for what, one outgoing message is sealed. */
    private static final class Sealing {
        SpiderKeys.Key key;
        boolean v2;
        int account;
        long ownerUid;
        long targetDialogId;
        long sourceDialogId;
        long randomId;
        int editMsgId;
        boolean viewOnce;
        long topicId;
        int replyToMsgId;
        long groupedId;
        byte context = SpiderCodec.CONTEXT_MESSAGE;
        SpiderForward.Info forward;
        /** Set for a message that also waits on our server until its time. */
        SpiderLater.Entry later;
        /** When a message for later is to go (0 = now). Its number in the list of scheduled ones is not one of the chat's. */
        int waitsUntil;

        /** Sealed for the chat it goes to (not a copy for the members of another chat). */
        boolean here() {
            return context == SpiderCodec.CONTEXT_MESSAGE;
        }

        long uid() {
            return ownerUid != 0 ? ownerUid : (key == null ? 0 : key.ownerUid);
        }

        long cryptoDialogId() {
            return sourceDialogId != 0 ? sourceDialogId : (key == null ? targetDialogId : key.dialogId);
        }
    }

    private static boolean hasAnySendChannel(long ownerUid, long dialogId) {
        if (!isSupportedDialog(ownerUid, dialogId)) {
            return false;
        }
        if (SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            return SpiderKeys.isSendEnabled(ownerUid, dialogId) || SpiderSecurityPrefs.effective(ownerUid, dialogId).alwaysEncrypt;
        }
        return SpiderKeys.currentForSending(ownerUid, dialogId) != null;
    }

    /**
     * Explicit-only plaintext decision: returns {@code true} ONLY when unencrypted sending was
     * explicitly permitted (unsupported chat, encryption disabled in this chat, explicitly unlocked
     * topic lock, B4 {@code recorded == false} without alwaysEncrypt, or explicit user plainOk
     * consent while no sendable key exists). In ALL other cases plaintext is forbidden and missing
     * keys/epochs fail closed with {@link Blocked}.
     */
    static boolean isExplicitlyPlain(int account, long dialogId, TLRPC.InputReplyTo replyTo, long randomId) {
        long uid = SpiderKeys.uidOf(account);
        if (!isSupportedDialog(uid, dialogId)) {
            return true;
        }
        Boolean recorded = randomId == 0 ? null : SpiderMarks.outgoingEncryption(uid, randomId);
        boolean alwaysEnc = SpiderSecurityPrefs.isAlwaysEncrypt(account, dialogId);
        // B4: recorded == true NEVER goes out plaintext under any circumstance.
        if (Boolean.TRUE.equals(recorded)) {
            return false;
        }
        // B4: recorded == false goes plain unless alwaysEncrypt overrides.
        if (Boolean.FALSE.equals(recorded) && !alwaysEnc) {
            return true;
        }
        boolean configured = SpiderAuto.isAuto(uid, dialogId) || SpiderKeys.hasKeysForUid(uid, dialogId);
        if (!configured) {
            return true;
        }
        if (!alwaysEnc) {
            if (SpiderKeys.isSendExplicitlyDisabled(uid, dialogId)) {
                return true;
            }
            if (goesPlain(account, dialogId, replyTo, randomId)) {
                return true;
            }
            if (SpiderAuto.hasAgreedPlain(uid, dialogId) && !SpiderKeys.hasSendableKeyForUid(uid, dialogId)) {
                return true;
            }
        }
        return false;
    }

    /** Explicit-only plaintext decision for group voice chat messages (no topics, no recorded randomId). */
    static boolean isExplicitlyPlainForCall(int account, long dialogId) {
        long uid = SpiderKeys.uidOf(account);
        if (!isSupportedDialog(uid, dialogId)) {
            return true;
        }
        boolean configured = SpiderAuto.isAuto(uid, dialogId) || SpiderKeys.hasKeysForUid(uid, dialogId);
        if (!configured) {
            return true;
        }
        if (!SpiderSecurityPrefs.isAlwaysEncrypt(account, dialogId)) {
            if (SpiderKeys.isSendExplicitlyDisabled(uid, dialogId)) {
                return true;
            }
            if (SpiderAuto.hasAgreedPlain(uid, dialogId) && !SpiderKeys.hasSendableKeyForUid(uid, dialogId)) {
                return true;
            }
        }
        return false;
    }

    /** Explicit-only plaintext decision for editing a message. Encrypted messages NEVER edit to plaintext. */
    private static boolean isExplicitlyPlainForEdit(int account, long dialogId, int messageId) {
        long uid = SpiderKeys.uidOf(account);
        if (!isSupportedDialog(uid, dialogId)) {
            return true;
        }
        if (SpiderMarks.isEncrypted(uid, dialogId, messageId)) {
            return false;
        }
        boolean configured = SpiderAuto.isAuto(uid, dialogId) || SpiderKeys.hasKeysForUid(uid, dialogId);
        if (!configured) {
            return true;
        }
        if (!SpiderSecurityPrefs.isAlwaysEncrypt(account, dialogId)) {
            if (SpiderKeys.isSendExplicitlyDisabled(uid, dialogId)) {
                return true;
            }
            Long editTop = editTopics.get(uid + ":" + dialogId + ":" + messageId);
            if (editTop != null && SpiderKeys.isTopicPlain(uid, dialogId, editTop)) {
                return true;
            }
            if (SpiderAuto.hasAgreedPlain(uid, dialogId) && !SpiderKeys.hasSendableKeyForUid(uid, dialogId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Null ONLY when the message is explicitly permitted to go out in the clear and is not a forward
     * of an encrypted message. Whenever encryption is required and no sendable key/epoch is ready,
     * fails closed by throwing {@link Blocked}.
     */
    private static Sealing sealingFor(int account, long dialogId, TLRPC.InputReplyTo replyTo, long randomId) throws Blocked {
        long uid = SpiderKeys.uidOf(account);
        Sealing s = new Sealing();
        s.account = account;
        s.ownerUid = uid;
        s.targetDialogId = dialogId;
        s.sourceDialogId = dialogId;
        s.randomId = randomId;
        s.topicId = relayTopic(account, dialogId, replyTo, randomId);
        s.replyToMsgId = replyToId(replyTo);
        Long grp = randomId == 0 ? null : groupIds.get(randomId);
        s.groupedId = grp == null ? 0 : grp;
        s.forward = SpiderForward.outgoing(randomId);

        if (!isExplicitlyPlain(account, dialogId, replyTo, randomId)) {
            if (SpiderV2Manager.isV2Chat(uid, dialogId)) {
                SpiderV2Manager.EpochSendReady ready = SpiderV2Manager.ensureEpochForSend(account, uid, dialogId);
                if (ready == SpiderV2Manager.EpochSendReady.SENDABLE) {
                    s.v2 = true;
                    return s;
                }
                throw new Blocked(ready == SpiderV2Manager.EpochSendReady.KEYS_PENDING ? "keys_pending" : "no_key");
            }
            s.key = keyFor(uid, dialogId);
            if (s.key != null) {
                return s;
            }
            throw new Blocked("no_key");
        }
        if (s.forward != null) {
            // Encrypted forward always stays encrypted (use target chat key/v2 if available, else source chat)
            if (isSupportedDialog(uid, dialogId) && SpiderV2Manager.isV2Chat(uid, dialogId)
                    && SpiderV2Manager.hasSendableV2Epoch(uid, dialogId)) {
                s.v2 = true;
                s.sourceDialogId = dialogId;
                return s;
            }
            s.key = keyFor(uid, dialogId);
            if (s.key != null) {
                return s;
            }
            if (SpiderV2Manager.isV2Chat(uid, s.forward.source)) {
                if (SpiderV2Manager.hasSendableV2Epoch(uid, s.forward.source)) {
                    s.v2 = true;
                    s.sourceDialogId = s.forward.source;
                    s.context = SpiderCodec.CONTEXT_FORWARD;
                    return s;
                }
                throw new Blocked("forward_key");
            }
            java.util.List<SpiderKeys.Key> keys = SpiderKeys.keys(uid, s.forward.source);
            if (keys.isEmpty()) {
                throw new Blocked("forward_key");
            }
            s.key = keys.get(0);
            s.sourceDialogId = s.forward.source;
            s.context = SpiderCodec.CONTEXT_FORWARD;
            return s;
        }
        return null;
    }

    private static SpiderExtras extrasFor(int account, long dialogId, Sealing s, TLRPC.InputReplyTo replyTo, long randomId) {
        SpiderExtras e = new SpiderExtras();
        e.quote = SpiderExtras.quoteOf(replyTo);
        e.noteReplyItem(replyTo);
        e.replyFrom = replyFroms.get(randomId);
        Long group = groupIds.get(randomId);
        e.groupId = group == null ? 0 : group;
        Long effect = dialogId > 0 ? effects.get(randomId) : null;
        e.effect = effect == null ? 0 : effect;
        if (s.here()) {
            long uid = SpiderKeys.uidOf(account);
            e.noCopy = SpiderNoCopy.toSend(uid, dialogId);
            if (dialogId > 0) {
                e.confirmDevices = SpiderSecurityPrefs.outgoingConfirmRule(uid, dialogId);
            }
        }
        if (s.forward != null) {
            SpiderExtras.Forward f = s.forward.header;
            f.target = dialogId <= 0 ? dialogId : wireChatId(SpiderKeys.uidOf(account), dialogId);
            if (!s.here() || f.fromId != 0 || !f.fromName.isEmpty()) {
                e.forward = f;
            }
        }
        return e;
    }

    /**
     * Encryption is on in this chat, but its key has not come and nobody agreed to write without it. The
     * chat's screen asks before it sends ({@link SpiderGuard#ask}); what comes past it (an answer from
     * a notification, a message left from an earlier run) is stopped here and can be sent again from the chat.
     */
    private static boolean waits(int account, long dialogId, TLRPC.InputReplyTo replyTo, long randomId) {
        return !isExplicitlyPlain(account, dialogId, replyTo, randomId)
                && !SpiderKeys.hasSendableKeyForUid(SpiderKeys.uidOf(account), dialogId);
    }

    private static void stopWithoutKey(int account, long dialogId, TLRPC.InputReplyTo replyTo, long randomId) throws Blocked {
        if (waits(account, dialogId, replyTo, randomId)) {
            throw new Blocked("no_key");
        }
    }

    /** An ordinary message that quotes an encrypted one: the quoted words stay on this phone. */
    private static Runnable wirePlain(int account, long dialogId, TLRPC.InputReplyTo replyTo) {
        if (!SpiderForward.quotesSealed(account, dialogId, replyTo)) {
            return null;
        }
        Restore restore = new Restore();
        stripQuote(replyTo, restore);
        toast(SpiderStrings.QUOTE_LEFT_OUT);
        return restore;
    }

    private static Runnable wireSendMessage(final TLRPC.TL_messages_sendMessage r, int account) throws Blocked {
        if (SpiderCodec.kind(r.message) == SpiderCodec.CONTROL
                && (SpiderControl.isValidControl(r.message) || SpiderV2Codec.isV2Control(r.message))) {
            // Key-exchange message (v1 or v2), already signed and public by design: only fold it into a quote.
            SpiderRelay.onControlSent(SpiderKeys.uidOf(account), DialogIdOf.input(r.peer), r.message);
            if (r.message.length() < QUOTE_MIN_CHARS || r.entities != null && !r.entities.isEmpty()) {
                return null;
            }
            Restore restore = new Restore();
            final ArrayList<TLRPC.MessageEntity> entities = r.entities;
            final int flags = r.flags;
            r.entities = wireEntities(r.message);
            r.flags |= 8;
            restore.add(() -> {
                r.entities = entities;
                r.flags = flags;
            });
            return restore;
        }
        final long dialogId = DialogIdOf.input(r.peer);
        final Sealing sealing = sealingFor(account, dialogId, r.reply_to, r.random_id);
        if (sealing == null) {
            stopWithoutKey(account, dialogId, r.reply_to, r.random_id);
            noteWire(r.random_id, null);
            return wirePlain(account, dialogId, r.reply_to);
        }
        if (sealing.v2 && r.schedule_date != 0
                && r.schedule_date - SpiderV2Manager.serverNowSeconds(account) > 25L * 86400L) {
            toast(SpiderStrings.V2_SCHEDULED_TOO_FAR);
        }
        final SpiderKeys.Key key = sealing.key;
        long sender = outgoingSender(account, dialogId, r.send_as);
        final SpiderLater.Entry later = r.schedule_date == 0 || r.quick_reply_shortcut != null || !sealing.here() || sender <= 0 ? null
                : SpiderLater.begin(account, dialogId, r.random_id, r.schedule_date, r.schedule_repeat_period, sealing.topicId, sealing.replyToMsgId);
        final int scheduled = SpiderLater.timeFor(later, r.schedule_date);
        sealing.waitsUntil = scheduled;
        // Sent again (a retry, or after a restart): the same ciphertext as before, so the copy in
        // the backup channel and the one on Telegram are recognised as one message (and v2 sendChain never advances).
        boolean relay = sealing.here() && sender > 0 && r.schedule_date == 0 && r.quick_reply_shortcut == null;
        String wire = sealing.v2
                ? SpiderV2Manager.lookupCachedSentWire(sealing.uid(), "send:" + r.random_id)
                : (relay ? SpiderRelay.reuse(r.random_id, key) : null);
        if (later != null && later.wire != null) {
            wire = later.wire;
        }
        if (wire == null) {
            SpiderExtras extras = extrasFor(account, dialogId, sealing, r.reply_to, r.random_id);
            if (later != null) {
                sealing.later = later;
                extras.later = later.tag();
            }
            wire = sealText(sealing, sender, r.message, r.entities, r.rich_message, replyRefs.get(r.random_id), extras, maxMessageChars(account));
            if (later != null) {
                SpiderLater.sealed(later, wire);
            }
        }
        noteWire(r.random_id, r.schedule_date == 0 && r.quick_reply_shortcut == null ? wire : null);
        if (relay) {
            SpiderRelay.onSealed(account, dialogId, key, r.random_id, relayTopic(account, dialogId, r.reply_to, r.random_id), replyToId(r.reply_to), wire);
        }
        Restore restore = new Restore();
        if (hidesEffect(account, dialogId, r.effect)) {
            final long effect = r.effect;
            r.effect = 0;
            r.flags &= ~FLAG_EFFECT;
            restore.add(() -> {
                r.effect = effect;
                r.flags |= FLAG_EFFECT;
            });
        }
        final String message = r.message;
        final ArrayList<TLRPC.MessageEntity> entities = r.entities;
        final TL_iv.TL_inputRichMessage rich = r.rich_message;
        final int flags = r.flags;
        r.message = wire;
        r.rich_message = null; // Telegram gets a text like any other
        setWireEntities(r, wire);
        final int asked = r.schedule_date;
        r.schedule_date = scheduled;
        restore.add(() -> {
            r.message = message;
            r.entities = entities;
            r.rich_message = rich;
            r.flags = flags;
            r.schedule_date = asked;
        });
        stripQuote(r.reply_to, restore);
        return restore;
    }

    private static Runnable wireSendMedia(final TLRPC.TL_messages_sendMedia r, int account) throws Blocked {
        final long dialogId = DialogIdOf.input(r.peer);
        final Sealing sealing = sealingFor(account, dialogId, r.reply_to, r.random_id);
        if (sealing == null) {
            stopWithoutKey(account, dialogId, r.reply_to, r.random_id);
            noteWire(r.random_id, null);
            checkNotForeign(r.media);
            return wirePlain(account, dialogId, r.reply_to);
        }
        final SpiderKeys.Key key = sealing.key;
        final Ref ref = replyRefs.get(r.random_id);
        final SpiderExtras extras = extrasFor(account, dialogId, sealing, r.reply_to, r.random_id);
        long sender = outgoingSender(account, dialogId, r.send_as);
        Restore restore = new Restore();
        stripQuote(r.reply_to, restore);
        if (r.media instanceof TLRPC.TL_inputMediaDice) {
            // Only the emoji of the dice is chosen by the sender, the server rolls it.
            if (!TextUtils.isEmpty(r.message)) {
                sealCaption(r, sealing, sender, extras, maxCaptionChars(account), restore);
            }
            return restore;
        }
        if (hidesEffect(account, dialogId, r.effect)) {
            final long effect = r.effect;
            r.effect = 0;
            r.flags &= ~FLAG_EFFECT;
            restore.add(() -> {
                r.effect = effect;
                r.flags |= FLAG_EFFECT;
            });
        }
        boolean relay = sealing.here() && sender > 0 && r.schedule_date == 0 && r.quick_reply_shortcut == null;
        sealing.viewOnce = r.media != null && r.media.ttl_seconds != 0;
        sealing.waitsUntil = r.schedule_date;
        if (isInlineMedia(r.media) || SpiderBoards.isBoard(r.media)) {
            final SpiderLater.Entry later = r.schedule_date == 0 || r.quick_reply_shortcut != null || !sealing.here() || sender <= 0 || SpiderBoards.isBoard(r.media) ? null
                    : SpiderLater.begin(account, dialogId, r.random_id, r.schedule_date, r.schedule_repeat_period, sealing.topicId, sealing.replyToMsgId);
            final int scheduled = SpiderLater.timeFor(later, r.schedule_date);
            sealing.waitsUntil = scheduled;
            String wire = sealing.v2
                    ? SpiderV2Manager.lookupCachedSentWire(sealing.uid(), "send:" + r.random_id)
                    : (relay ? SpiderRelay.reuse(r.random_id, key) : null); // the same ciphertext if it is sent again
            if (later != null && later.wire != null) {
                wire = later.wire;
            }
            if (SpiderBoards.isBoard(r.media)) {
                wire = sealBoard(sealing, sender, r.media, r.message, r.entities, r.random_id, ref, extras, wire, maxMessageChars(account));
            } else if (wire == null) {
                SpiderMedia.Descriptor d = inlineDescriptor(r.media);
                d.caption = r.message == null ? "" : r.message;
                d.entities = r.entities == null ? new ArrayList<>() : r.entities;
                d.ref = ref;
                d.extras = extras;
                if (later != null) {
                    sealing.later = later;
                    extras.later = later.tag();
                }
                wire = sealMedia(sealing, sender, d, maxMessageChars(account));
                if (later != null) {
                    SpiderLater.sealed(later, wire);
                }
            }
            noteWire(r.random_id, r.schedule_date == 0 && r.quick_reply_shortcut == null ? wire : null);
            if (relay) {
                SpiderRelay.onSealed(account, dialogId, key, r.random_id, relayTopic(account, dialogId, r.reply_to, r.random_id), replyToId(r.reply_to), wire);
            }
            TLRPC.TL_messages_sendMessage text = asTextMessage(r, wire);
            text.schedule_date = scheduled;
            return new Substitute(text, restore);
        }
        Attachment a = wireAttachment(r.media, restore);
        a.descriptor.caption = r.message == null ? "" : r.message;
        a.descriptor.entities = r.entities == null ? new ArrayList<>() : r.entities;
        a.descriptor.ref = ref;
        a.descriptor.extras = extras;
        String wire = sealing.v2
                ? SpiderV2Manager.lookupCachedSentWire(sealing.uid(), "send:" + r.random_id)
                : null;
        if (wire == null) {
            wire = sealMedia(sealing, sender, a.descriptor, maxCaptionChars(account));
        }
        noteWire(r.random_id, r.schedule_date == 0 && r.quick_reply_shortcut == null ? wire : null);
        if (relay) {
            // A copy of the encrypted file for those who cannot reach Telegram right now.
            SpiderRelay.onSealedMedia(account, dialogId, key, r.random_id, relayTopic(account, dialogId, r.reply_to, r.random_id), replyToId(r.reply_to), wire, sentOf(r.media));
        }
        final TLRPC.InputMedia media = r.media;
        final String message = r.message;
        final ArrayList<TLRPC.MessageEntity> entities = r.entities;
        final int flags = r.flags;
        r.media = a.container;
        r.message = wire;
        setWireEntities(r, wire);
        restore.add(() -> {
            r.media = media;
            r.message = message;
            r.entities = entities;
            r.flags = flags;
        });
        return restore;
    }

    private static Runnable wireSendMultiMedia(final TLRPC.TL_messages_sendMultiMedia r, int account) throws Blocked {
        final long dialogId = DialogIdOf.input(r.peer);
        boolean sealed = false;
        for (TLRPC.TL_inputSingleMedia single : r.multi_media) {
            sealed |= sealingFor(account, dialogId, r.reply_to, single.random_id) != null;
        }
        if (!sealed) {
            stopWithoutKey(account, dialogId, r.reply_to, r.multi_media.isEmpty() ? 0 : r.multi_media.get(0).random_id);
            for (TLRPC.TL_inputSingleMedia single : r.multi_media) {
                checkNotForeign(single.media);
            }
            return wirePlain(account, dialogId, r.reply_to);
        }
        Restore restore = new Restore();
        if (hidesEffect(account, dialogId, r.effect)) {
            final long effect = r.effect;
            r.effect = 0;
            r.flags &= ~FLAG_EFFECT;
            restore.add(() -> {
                r.effect = effect;
                r.flags |= FLAG_EFFECT;
            });
        }
        long sender = outgoingSender(account, dialogId, r.send_as);
        for (final TLRPC.TL_inputSingleMedia single : r.multi_media) {
            final Sealing sealing = sealingFor(account, dialogId, r.reply_to, single.random_id);
            if (sealing == null) {
                throw new Blocked("error"); // half of an album cannot be in the clear
            }
            final SpiderKeys.Key key = sealing.key;
            sealing.viewOnce = single.media != null && single.media.ttl_seconds != 0;
            Attachment a = wireAttachment(single.media, restore);
            a.descriptor.caption = single.message == null ? "" : single.message;
            a.descriptor.entities = single.entities == null ? new ArrayList<>() : single.entities;
            a.descriptor.ref = replyRefs.get(single.random_id);
            a.descriptor.extras = extrasFor(account, dialogId, sealing, r.reply_to, single.random_id);
            String wire = sealing.v2
                    ? SpiderV2Manager.lookupCachedSentWire(sealing.uid(), "send:" + single.random_id)
                    : null;
            if (wire == null) {
                wire = sealMedia(sealing, sender, a.descriptor, maxCaptionChars(account));
            }
            noteWire(single.random_id, r.schedule_date == 0 && r.quick_reply_shortcut == null ? wire : null);
            if (sealing.here() && sender > 0 && r.schedule_date == 0 && r.quick_reply_shortcut == null) {
                SpiderRelay.onSealedMedia(account, dialogId, key, single.random_id, relayTopic(account, dialogId, r.reply_to, single.random_id), replyToId(r.reply_to), wire, sentOf(single.media));
            }
            final TLRPC.InputMedia media = single.media;
            final String message = single.message;
            final ArrayList<TLRPC.MessageEntity> entities = single.entities;
            final int flags = single.flags;
            single.media = a.container;
            single.message = wire;
            single.entities = wireEntities(wire);
            if (single.entities.isEmpty()) {
                single.flags &= ~1;
            } else {
                single.flags |= 1;
            }
            restore.add(() -> {
                single.media = media;
                single.message = message;
                single.entities = entities;
                single.flags = flags;
            });
        }
        stripQuote(r.reply_to, restore);
        return restore;
    }

    /** Albums: every file is first turned into a server document with messages.uploadMedia. */
    private static Runnable wireUploadMedia(final TLRPC.TL_messages_uploadMedia r, int account) throws Blocked {
        final long dialogId = DialogIdOf.input(r.peer);
        final long uid = SpiderKeys.uidOf(account);
        SpiderMedia.Sent sent = r.media == null ? null : SpiderMedia.sentForFile(r.media.file);
        boolean forwarded = sent != null && sent.forward; // an encrypted album forwarded into a chat without encryption
        if (!forwarded) {
            if (isExplicitlyPlain(account, dialogId, null, 0)) {
                checkNotForeign(r.media);
                return null;
            }
            if (r.media != null && r.media.file != null && sent == null
                    && SpiderKeys.hasPlainTopics(uid, dialogId)
                    && !SpiderSecurityPrefs.isAlwaysEncrypt(account, dialogId)) {
                checkNotForeign(r.media);
                return null;
            }
            if (SpiderV2Manager.isV2Chat(uid, dialogId)) {
                if (!SpiderV2Manager.hasSendableV2Epoch(uid, dialogId)) {
                    throw new Blocked(SpiderV2Manager.hasPendingKeyPackets(uid, dialogId) ? "keys_pending" : "no_key");
                }
            } else if (!hasAnySendChannel(uid, dialogId)) {
                throw new Blocked("no_key");
            }
        }
        if (!(r.media instanceof TLRPC.TL_inputMediaUploadedPhoto) && !(r.media instanceof TLRPC.TL_inputMediaUploadedDocument)) {
            throw new Blocked("media");
        }
        Restore restore = new Restore();
        Attachment a = wireAttachment(r.media, restore);
        final TLRPC.InputMedia media = r.media;
        r.media = a.container;
        restore.add(() -> r.media = media);
        return restore;
    }

    private static void archiveEdited(int account, long ownerUid, long dialogId, int msgId, long sender, String wire, byte[] rawBody, boolean isMedia) {
        if (ownerUid == 0 || dialogId == 0 || msgId <= 0 || wire == null || rawBody == null) {
            return;
        }
        try {
            SpiderArchiveCodec.Record prev = SpiderArchive.getByDialogMsg(ownerUid, dialogId, msgId);
            SpiderArchiveCodec.Record rec = new SpiderArchiveCodec.Record();
            rec.wireId = SpiderRelayCodec.wireIdBytes(wire);
            rec.dialogId = dialogId;
            rec.msgId = msgId;
            rec.senderId = sender != 0 ? sender : (prev != null && prev.senderId != 0 ? prev.senderId : ownerUid);
            int now = (int) SpiderKeys.now();
            rec.date = prev != null && prev.date > 0 ? prev.date : now;
            rec.editDate = now;
            if (prev != null) {
                rec.topicId = prev.topicId;
                rec.replyToMsgId = prev.replyToMsgId;
                rec.replyWire = prev.replyWire;
                rec.groupedId = prev.groupedId;
                rec.relayObjectId = prev.relayObjectId;
                rec.relayObjectSize = prev.relayObjectSize;
            }
            int flags = SpiderArchiveCodec.FLAG_OUT;
            if (isMedia) {
                flags |= SpiderArchiveCodec.FLAG_IS_MEDIA;
            }
            if (prev != null && prev.isForwarded()) {
                flags |= SpiderArchiveCodec.FLAG_FORWARDED;
            }
            int chState = SpiderArchive.channelStateOf(account, dialogId, null);
            if (chState == -1 && prev != null) {
                chState = prev.channelState();
            }
            flags = SpiderArchive.applyChannelFlags(flags, chState);
            rec.flags = flags;
            rec.lockKind = SpiderArchiveCodec.LOCK_TELEGRAM;
            rec.body = rawBody;
            if (!SpiderArchive.putSync(ownerUid, rec)) {
                FileLog.e("Spidergram: archiveEdited putSync failed for dialog=" + dialogId + " msg=" + msgId);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static Runnable wireEditMessage(final TLRPC.TL_messages_editMessage r, int account) throws Blocked {
        final long dialogId = DialogIdOf.input(r.peer);
        final long uid = SpiderKeys.uidOf(account);
        if (SpiderLater.isReady(r)) {
            return null; // sealed already
        }
        final boolean waits = r.schedule_date != 0; // its number is one of the scheduled ones, not of the chat's
        if (r.media instanceof TLRPC.TL_inputMediaPoll && ((TLRPC.TL_inputMediaPoll) r.media).poll.closed
                && !SpiderMarks.isEncrypted(uid, dialogId, r.id)
                && (r.flags & 2048) == 0 && r.rich_message == null) {
            return null; // closing an unencrypted poll from before encryption: carries no new text
        }
        if (r.media instanceof TLRPC.TL_inputMediaGeoLive && !waits && (r.flags & 2048) == 0 && r.rich_message == null
                && !SpiderMarks.isEncrypted(uid, dialogId, r.id)
                && (((TLRPC.TL_inputMediaGeoLive) r.media).stopped || SpiderOpenly.isLive(uid, dialogId, r.id))) {
            return null; // the user agreed to this live location, or ends one
        }
        final Sealing sealing = editSealing(account, dialogId, r.id);
        if (sealing == null) {
            checkNotForeign(r.media);
            return null;
        }
        final SpiderExtras extras = editExtras(account, dialogId, r.id, sealing);
        long sender = outgoingSender(account, dialogId, null);
        Restore restore = new Restore();
        sealing.waitsUntil = r.schedule_date;
        final SpiderLater.Entry later = waits ? SpiderLater.forEdit(account, dialogId, r) : null;
        if (r.media instanceof TLRPC.TL_inputMediaPoll && ((TLRPC.TL_inputMediaPoll) r.media).poll.closed && !SpiderMarks.isEncrypted(uid, dialogId, r.id)) {
            return null; // an ordinary poll from before the encryption is being stopped: there is nothing new in it
        }
        if (r.media instanceof TLRPC.TL_inputMediaTodo) {
            throw new Blocked("todo");
        }
        if (r.media != null) {
            if (r.media instanceof TLRPC.TL_inputMediaGeoLive) {
                throw new Blocked("live_location");
            }
            if (isInlineMedia(r.media)) {
                throw new Blocked("media");
            }
            // A new attachment: its descriptor replaces the caption, so the caption is always sent.
            Attachment a = wireAttachment(r.media, restore);
            if ((r.flags & 2048) != 0) {
                a.descriptor.caption = r.message == null ? "" : r.message;
                a.descriptor.entities = r.entities == null ? new ArrayList<>() : r.entities;
            } else {
                SpiderMedia.Descriptor previous = SpiderMedia.forEdit(uid, dialogId, r.id);
                if (previous != null) {
                    a.descriptor.caption = previous.caption;
                    a.descriptor.entities = previous.entities;
                }
            }
            a.descriptor.ref = editRef(uid, dialogId, r.id);
            a.descriptor.extras = extras;
            String wire = sealMedia(sealing, sender, a.descriptor, maxCaptionChars(account));
            if (!sealing.v2 && !waits) {
                archiveEdited(account, uid, dialogId, r.id, sender, wire, a.descriptor.pack(), true);
            }
            final TLRPC.InputMedia media = r.media;
            final String message = r.message;
            final ArrayList<TLRPC.MessageEntity> entities = r.entities;
            final int flags = r.flags;
            r.media = a.container;
            r.message = wire;
            r.flags |= 2048;
            setWireEntities(r, wire);
            restore.add(() -> {
                r.media = media;
                r.message = message;
                r.entities = entities;
                r.flags = flags;
            });
            return restore;
        }
        if ((r.flags & 2048) == 0 && r.rich_message == null) {
            return null;
        }
        SpiderMedia.Descriptor attachment = SpiderMedia.forEdit(uid, dialogId, r.id);
        if (attachment != null) {
            if (r.rich_message != null) {
                throw new Blocked("rich"); // a caption has no blocks
            }
            // New caption of an encrypted attachment: the caption carries the file key, so re-seal it all.
            attachment.caption = r.message == null ? "" : r.message;
            attachment.entities = r.entities == null ? new ArrayList<>() : r.entities;
            attachment.ref = editRef(uid, dialogId, r.id);
            attachment.extras = extras;
            String wire = sealMedia(sealing, sender, attachment, maxCaptionChars(account));
            if (!sealing.v2 && !waits) {
                archiveEdited(account, uid, dialogId, r.id, sender, wire, attachment.pack(), true);
            }
            if (sealing.here() && !waits) {
                SpiderRelay.onEdited(uid, dialogId, r.id, wire);
            }
            final String message = r.message;
            final ArrayList<TLRPC.MessageEntity> entities = r.entities;
            final int flags = r.flags;
            r.message = wire;
            setWireEntities(r, wire);
            restore.add(() -> {
                r.message = message;
                r.entities = entities;
                r.flags = flags;
            });
            return restore;
        }
        if (TextUtils.isEmpty(r.message) && r.rich_message == null) {
            return null;
        }
        if (later != null && sealing.here() && sender > 0) {
            sealing.later = later;
            extras.later = later.nextTag();
        }
        String wire = sealText(sealing, sender, r.message, r.entities, r.rich_message, editRef(uid, dialogId, r.id), extras, maxMessageChars(account));
        if (sealing.later != null) {
            SpiderLater.sealed(later, wire);
            SpiderLater.show(account, later);
        }
        if (wire != null && !sealing.v2 && !waits) {
            byte[] rawEdited = Body.pack(uid, r.message == null ? "" : r.message, r.entities, editRef(uid, dialogId, r.id), extras);
            archiveEdited(account, uid, dialogId, r.id, sender, wire, rawEdited, false);
        }
        if (sealing.here() && !waits) {
            SpiderRelay.onEdited(uid, dialogId, r.id, wire);
        }
        final String message = r.message;
        final ArrayList<TLRPC.MessageEntity> entities = r.entities;
        final TL_iv.TL_inputRichMessage rich = r.rich_message;
        final int flags = r.flags;
        r.message = wire;
        r.rich_message = null;
        r.flags |= 2048;
        setWireEntities(r, wire);
        restore.add(() -> {
            r.message = message;
            r.entities = entities;
            r.rich_message = rich;
            r.flags = flags;
        });
        return restore;
    }

    private static Runnable wireSaveDraft(final TLRPC.TL_messages_saveDraft r, int account) throws Blocked {
        final long dialogId = DialogIdOf.input(r.peer);
        final long uid = SpiderKeys.uidOf(account);
        if (isExplicitlyPlain(account, dialogId, r.reply_to, 0)) {
            if (SpiderForward.quotesSealed(account, dialogId, r.reply_to)) {
                Restore restore = new Restore();
                stripQuote(r.reply_to, restore);
                return restore;
            }
            return null;
        }
        final boolean v2Chat = SpiderV2Manager.isV2Chat(uid, dialogId);
        final SpiderKeys.Key key = v2Chat ? null : keyFor(uid, dialogId);
        Restore restore = new Restore();
        final String message = r.message;
        final ArrayList<TLRPC.MessageEntity> entities = r.entities;
        final TLRPC.InputMedia media = r.media;
        final TL_iv.TL_inputRichMessage rich = r.rich_message;
        final long effect = r.effect;
        final int flags = r.flags;
        if (!v2Chat && key == null) {
            r.message = ""; // no key yet: keep draft local-only, never send plaintext to server
        } else if (!TextUtils.isEmpty(r.message) || SpiderRich.of(rich) != null) {
            if (v2Chat) {
                SpiderExtras ex = new SpiderExtras();
                String txt = r.message;
                ArrayList<TLRPC.MessageEntity> ents = r.entities;
                if (SpiderRich.of(rich) != null) {
                    ex.rich = SpiderRich.of(rich);
                    ents = new ArrayList<>();
                    txt = SpiderRich.words(ex.rich.blocks, ents);
                }
                byte[] body = Body.pack(uid, txt, ents, null, ex);
                String sealedDraft = SpiderV2Manager.sealDraft(uid, dialogId, body);
                r.message = sealedDraft == null ? "" : sealedDraft;
            } else {
                Sealing draft = new Sealing();
                draft.key = key;
                draft.ownerUid = uid;
                draft.targetDialogId = dialogId;
                draft.sourceDialogId = dialogId;
                draft.context = SpiderCodec.CONTEXT_DRAFT;
                r.message = sealText(draft, 0, r.message, r.entities, SpiderRich.of(rich) == null ? null : rich, null, new SpiderExtras(), Integer.MAX_VALUE);
            }
        }
        r.entities = new ArrayList<>();
        r.media = null;
        r.rich_message = null;
        r.effect = 0;
        r.flags &= ~(32 | 128); // FLAG_5 (media) and FLAG_7 (effect) are not recomputed in TL_messages_saveDraft.serializeToStream
        restore.add(() -> {
            r.message = message;
            r.entities = entities;
            r.media = media;
            r.rich_message = rich;
            r.effect = effect;
            r.flags = flags;
        });
        stripQuote(r.reply_to, restore);
        return restore;
    }

    private static SpiderKeys.Key keyFor(long ownerUid, long dialogId) {
        return isSupportedDialog(ownerUid, dialogId) ? SpiderKeys.currentForSending(ownerUid, dialogId) : null;
    }

    /** True if the lock is open where this message goes (in every topic it may go to, if that is not certain). */
    private static boolean goesPlain(int account, long dialogId, TLRPC.InputReplyTo replyTo, long randomId) {
        long uid = SpiderKeys.uidOf(account);
        if (!SpiderKeys.hasPlainTopics(uid, dialogId)) {
            return false;
        }
        Long known = randomId == 0 ? null : sentTopics.get(randomId);
        if (known != null) {
            return SpiderKeys.isTopicPlain(uid, dialogId, known);
        }
        for (long topic : topicCandidates(account, dialogId, replyTo)) {
            if (!SpiderKeys.isTopicPlain(uid, dialogId, topic)) {
                return false;
            }
        }
        return true;
    }

    /** Topics a request may go to: one if known, two if a reply could be either in a topic or in General. */
    private static long[] topicCandidates(int account, long dialogId, TLRPC.InputReplyTo replyTo) {
        if (!isForum(account, dialogId)) {
            return new long[]{0};
        }
        if (!(replyTo instanceof TLRPC.TL_inputReplyToMessage)) {
            return new long[]{1};
        }
        TLRPC.TL_inputReplyToMessage r = (TLRPC.TL_inputReplyToMessage) replyTo;
        if ((r.flags & 1) != 0 && r.top_msg_id != 0) {
            return new long[]{r.top_msg_id};
        }
        if (r.reply_to_msg_id == 0) {
            return new long[]{1};
        }
        // Without top_msg_id the target is either a topic itself (a plain message in that topic) or a message in General.
        try {
            org.telegram.messenger.TopicsController topics = MessagesController.getInstance(account).getTopicsController();
            long chatId = -dialogId;
            if (topics.findTopic(chatId, r.reply_to_msg_id) != null) {
                return new long[]{r.reply_to_msg_id};
            }
            if (topics.getTopics(chatId) != null && topics.endIsReached(chatId)) {
                return new long[]{1};
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return new long[]{r.reply_to_msg_id, 1};
    }

    /**
     * A reply to a message shown from the backup channel: that message has no id on Telegram, so
     * Telegram sees a message without a reply in the same topic, and what it answers is named
     * inside the ciphertext ({@link Ref}). Changed for good (also for resends).
     */
    private static void dropGhostReplies(int account, TLObject request) {
        long uid = SpiderKeys.uidOf(account);
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            r.reply_to = withoutGhost(uid, DialogIdOf.input(r.peer), r.reply_to);
            if (r.reply_to == null) {
                r.flags &= ~1;
            }
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
            r.reply_to = withoutGhost(uid, DialogIdOf.input(r.peer), r.reply_to);
            if (r.reply_to == null) {
                r.flags &= ~1;
            }
        } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) request;
            r.reply_to = withoutGhost(uid, DialogIdOf.input(r.peer), r.reply_to);
            if (r.reply_to == null) {
                r.flags &= ~1;
            }
        } else if (request instanceof TLRPC.TL_messages_saveDraft) {
            // The reply object belongs to the draft kept on this phone: it stays as it is there.
            TLRPC.TL_messages_saveDraft r = (TLRPC.TL_messages_saveDraft) request;
            if (r.reply_to instanceof TLRPC.TL_inputReplyToMessage && r.reply_to.reply_to_msg_id < 0) {
                r.reply_to = null;
            }
        }
    }

    private static TLRPC.InputReplyTo withoutGhost(long ownerUid, long dialogId, TLRPC.InputReplyTo replyTo) {
        if (!(replyTo instanceof TLRPC.TL_inputReplyToMessage)) {
            return replyTo;
        }
        TLRPC.TL_inputReplyToMessage r = (TLRPC.TL_inputReplyToMessage) replyTo;
        if (r.reply_to_msg_id >= 0) {
            return replyTo;
        }
        int telegramId = SpiderRelay.redirected(ownerUid, dialogId, r.reply_to_msg_id);
        if (telegramId > 0) {
            r.reply_to_msg_id = telegramId; // its Telegram copy has come in the meantime
            return r;
        }
        if ((r.flags & 1) != 0 && r.top_msg_id > 0) {
            r.reply_to_msg_id = r.top_msg_id; // stays in its topic
            r.flags &= ~(4 | 8 | 16);
            r.quote_rich = null;
            return r;
        }
        return null;
    }

    /** The topic a message shown from the backup channel goes to (General when unsure). */
    static long relayTopic(int account, long dialogId, TLRPC.InputReplyTo replyTo, long randomId) {
        Long known = randomId == 0 ? null : sentTopics.get(randomId);
        if (known != null) {
            return known;
        }
        long[] candidates = topicCandidates(account, dialogId, replyTo);
        return candidates.length == 1 ? candidates[0] : 1;
    }

    static int replyToId(TLRPC.InputReplyTo replyTo) {
        return replyTo instanceof TLRPC.TL_inputReplyToMessage ? ((TLRPC.TL_inputReplyToMessage) replyTo).reply_to_msg_id : 0;
    }

    /** A message the backup channel carries instead of Telegram: its ciphertext and where it goes. */
    static final class RelayDraft {
        long dialogId;
        SpiderKeys.Key key;
        boolean v2;
        String wire;
        long topicId;
        /** The attachment's object in the channel's storage (hex), and its encrypted size. */
        String object;
        long objectSize;
        /** True if the attachment exists only in the channel's storage: Telegram cannot take it. */
        boolean mustRelay;
    }

    /**
     * SpiderRelay: seals one attachment (or location, contact) for the backup channel alone. Null if
     * it is not encrypted here or the channel cannot carry it (then Telegram's path decides).
     */
    static RelayDraft draftMediaForRelay(int account, TLRPC.InputPeer peer, TLRPC.InputReplyTo replyTo, TLRPC.InputPeer sendAs,
                                         TLRPC.InputMedia media, String caption, ArrayList<TLRPC.MessageEntity> entities, long randomId) {
        if (media == null) {
            return null;
        }
        long dialogId = DialogIdOf.input(peer);
        Sealing sealing;
        try {
            sealing = sealingFor(account, dialogId, replyTo, randomId);
        } catch (Blocked e) {
            return null; // Telegram's path says why
        }
        if (sealing == null || !sealing.here()) {
            return null;
        }
        long sender = outgoingSender(account, dialogId, sendAs);
        if (sender <= 0 || sender != UserConfig.getInstance(account).getClientUserId()) {
            return null;
        }
        RelayDraft draft = new RelayDraft();
        draft.dialogId = dialogId;
        draft.key = sealing.key;
        draft.v2 = sealing.v2;
        draft.topicId = relayTopic(account, dialogId, replyTo, randomId);
        sealing.viewOnce = media.ttl_seconds != 0;
        try {
            if (SpiderBoards.isBoard(media)) {
                String cachedWire = sealing.v2
                        ? SpiderV2Manager.lookupCachedSentWire(sealing.uid(), "send:" + randomId)
                        : SpiderRelay.reuse(randomId, sealing.key);
                draft.wire = sealBoard(sealing, sender, media, caption, entities, randomId, replyRefs.get(randomId), extrasFor(account, dialogId, sealing, replyTo, randomId),
                        cachedWire, maxMessageChars(account));
                return draft;
            }
            SpiderMedia.Descriptor d;
            int maxChars = maxCaptionChars(account);
            if (isInlineMedia(media)) {
                d = inlineDescriptor(media);
                maxChars = maxMessageChars(account);
            } else {
                SpiderMedia.Sent sent = null;
                if (media instanceof TLRPC.TL_inputMediaUploadedPhoto || media instanceof TLRPC.TL_inputMediaUploadedDocument) {
                    sent = SpiderMedia.sentForFile(media.file);
                    if (sent != null) {
                        sent.fillFrom(media);
                    }
                } else if (media instanceof TLRPC.TL_inputMediaDocument && ((TLRPC.TL_inputMediaDocument) media).id != null) {
                    sent = SpiderMedia.sentForDocument(((TLRPC.TL_inputMediaDocument) media).id.id);
                }
                if (sent != null && sent.relayObject != null) {
                    d = sent.descriptor();
                    draft.object = sent.relayObject;
                    draft.objectSize = sent.cipherSize;
                } else {
                    // A file of another message that is in the channel's storage (forwarded from there).
                    long id = media instanceof TLRPC.TL_inputMediaDocument && ((TLRPC.TL_inputMediaDocument) media).id != null ? ((TLRPC.TL_inputMediaDocument) media).id.id
                            : media instanceof TLRPC.TL_inputMediaPhoto && ((TLRPC.TL_inputMediaPhoto) media).id != null ? ((TLRPC.TL_inputMediaPhoto) media).id.id : 0;
                    String object = SpiderMedia.relayObject(id);
                    d = object == null ? null : SpiderMedia.forKnownMedia(id);
                    if (d == null) {
                        return null; // the file is on Telegram (or not ours): only Telegram can deliver it
                    }
                    draft.object = object;
                    draft.objectSize = d.cipherSize;
                }
                draft.mustRelay = true;
            }
            d.caption = caption == null ? "" : caption;
            d.entities = entities == null ? new ArrayList<>() : entities;
            d.ref = replyRefs.get(randomId);
            d.extras = extrasFor(account, dialogId, sealing, replyTo, randomId);
            String cachedWire = sealing.v2
                    ? SpiderV2Manager.lookupCachedSentWire(sealing.uid(), "send:" + randomId)
                    : null;
            draft.wire = cachedWire != null ? cachedWire : sealMedia(sealing, sender, d, maxChars);
        } catch (Blocked e) {
            return null;
        }
        return draft;
    }

    /** SpiderRelay: an attachment message that came over the backup channel, or null. */
    static SpiderMedia.Descriptor openRelayMedia(long ownerUid, long dialogId, long senderId, String wire, long date) {
        if (SpiderCodec.kind(wire) == SpiderV2Codec.VERSION_MSG_V2 || SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            SpiderV2Engine.RecvResult res = openRelayV2(ownerUid, dialogId, senderId, wire, date, false);
            if (res == null || !res.isMedia || res.body == null) {
                return null;
            }
            SpiderMedia.Descriptor desc = SpiderMedia.Descriptor.unpack(res.body);
            if (desc != null) {
                SpiderParts.accept(desc, ownerUid, dialogId, res.senderUserId > 0 ? res.senderUserId : senderId);
            }
            return desc;
        }
        Decrypted d = decrypt(ownerUid, wire, dialogId, senderId, SpiderCodec.CONTEXT_MESSAGE);
        if (d == null || d.expired) {
            return null;
        }
        if (d.media != null) {
            SpiderParts.accept(d.media, ownerUid, dialogId, d.sender);
        }
        return d.media;
    }

    /** SpiderRelay: opens a v2 message or edit from the backup channel (single engine instance, atomic commit). */
    static SpiderV2Engine.RecvResult openRelayV2(long ownerUid, long dialogId, long senderId, String wire, long date, boolean isEdit) {
        SpiderV2Store.ArchiveContext ctx = new SpiderV2Store.ArchiveContext();
        ctx.dialogId = dialogId;
        ctx.date = date > 0 ? (int) date : (int) SpiderKeys.now();
        ctx.editDate = isEdit ? ctx.date : 0;
        ctx.out = senderId == ownerUid;
        ctx.relayOnly = true;
        ctx.channelState = dialogId > 0 ? 0 : -1;
        SpiderV2Engine.RecvResult res = SpiderV2Manager.receiveSingle(
                ownerUid, dialogId, SpiderCodec.CONTEXT_MESSAGE, wire, senderId, false, date, ctx);
        if (res == null) {
            return null;
        }
        if (res.status == SpiderV2Engine.RecvStatus.OK
                || res.status == SpiderV2Engine.RecvStatus.FROM_ARCHIVE
                || res.status == SpiderV2Engine.RecvStatus.OK_LEGACY_V1
                || res.status == SpiderV2Engine.RecvStatus.DOWNGRADE_LEGACY_V1) {
            return res;
        }
        return null;
    }

    /** SpiderRelay: the key a backup-channel message was sealed with (for the file marker). */
    static SpiderKeys.Key keyOfWire(long ownerUid, String wire) {
        SpiderCodec.Envelope envelope = SpiderCodec.parse(wire);
        return envelope == null || ownerUid == 0 ? null : SpiderKeys.byId(ownerUid, envelope.keyId);
    }

    /**
     * ConnectionsManager: a request that is answered on the phone instead of by Telegram, or null.
     * Albums first turn every file into a document with messages.uploadMedia; a file that went to the
     * backup channel's storage gets its document here. The rest is about messages that Telegram does
     * not have, see {@link SpiderServer}; before that, what the ghost mode keeps to itself.
     */
    public static TLObject localAnswer(TLObject request, int account) {
        if (request == null) {
            return null;
        }
        try {
            TLObject ghost = SpiderGhost.answer(account, request);
            if (ghost != null) {
                return ghost;
            }
            TLObject tag = SpiderTags.answer(account, request);
            if (tag != null) {
                return tag;
            }
            TLObject folder = SpiderFolders.answer(account, request);
            if (folder != null) {
                return folder;
            }
            TLObject note = SpiderNotes.answer(account, request);
            if (note != null) {
                return note;
            }
            TLObject look = SpiderLook.answer(account, request);
            if (look != null) {
                return look;
            }
            if (!SpiderKeys.hasAny() && !SpiderV2Manager.hasAnyV2()) {
                return null;
            }
            if (request instanceof TLRPC.TL_messages_uploadMedia) {
                return SpiderRelay.localUploadMedia((TLRPC.TL_messages_uploadMedia) request);
            }
            return SpiderServer.answer(account, request);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * SpiderRelay: seals a text message for the backup channel alone, exactly as Telegram would
     * have got it. Null if it is not encrypted here, or not one the channel can carry (key
     * exchange, "as the channel", too long: Telegram's own path then decides).
     */
    static RelayDraft draftForRelay(int account, TLRPC.TL_messages_sendMessage r) {
        if (r == null || r.message == null || SpiderCodec.kind(r.message) == SpiderCodec.CONTROL) {
            return null;
        }
        long dialogId = DialogIdOf.input(r.peer);
        Sealing sealing;
        try {
            sealing = sealingFor(account, dialogId, r.reply_to, r.random_id);
        } catch (Blocked e) {
            return null; // Telegram's path says why
        }
        if (sealing == null || !sealing.here()) {
            return null;
        }
        SpiderKeys.Key key = sealing.key;
        long sender = outgoingSender(account, dialogId, r.send_as);
        if (sender <= 0 || sender != UserConfig.getInstance(account).getClientUserId()) {
            return null;
        }
        String wire = sealing.v2
                ? SpiderV2Manager.lookupCachedSentWire(sealing.uid(), "send:" + r.random_id)
                : SpiderRelay.reuse(r.random_id, key);
        if (wire == null) {
            try {
                wire = sealText(sealing, sender, r.message, r.entities, r.rich_message, replyRefs.get(r.random_id), extrasFor(account, dialogId, sealing, r.reply_to, r.random_id), maxMessageChars(account));
            } catch (Blocked e) {
                return null;
            }
        }
        RelayDraft d = new RelayDraft();
        d.dialogId = dialogId;
        d.key = key;
        d.v2 = sealing.v2;
        d.wire = wire;
        d.topicId = relayTopic(account, dialogId, r.reply_to, r.random_id);
        return d;
    }

    /**
     * SpiderLater: a waiting message once more, with the key that is in use now. The same rules as for a new one: it
     * is never sealed for a chat or topic that does not encrypt, and never goes out readable.
     */
    static String sealAgain(SpiderLater.Entry later, int account) throws Blocked {
        return sealAgain(later, account, null, null, null);
    }

    /** The same with another text (null: the one it has). */
    static String sealAgain(SpiderLater.Entry later, int account, String text, ArrayList<TLRPC.MessageEntity> entities, TL_iv.TL_inputRichMessage rich) throws Blocked {
        TLRPC.TL_inputReplyToMessage where = null;
        if (later.topicId > 1) {
            where = new TLRPC.TL_inputReplyToMessage();
            where.reply_to_msg_id = (int) later.topicId;
            where.top_msg_id = (int) later.topicId;
            where.flags |= 1;
        }
        Sealing s = sealingFor(account, later.dialogId, where, 0);
        if (s == null) {
            throw new Blocked("no_key");
        }
        s.later = later;
        s.topicId = later.topicId;
        s.replyToMsgId = later.replyTo;
        s.waitsUntil = (int) later.at;
        if (later.media) {
            SpiderMedia.Descriptor d = SpiderMedia.Descriptor.unpack(later.plain);
            d.extras.later = later.nextTag();
            return sealMedia(s, later.uid, d, maxMessageChars(account));
        }
        Body b = Body.unpack(later.plain);
        b.extras.later = later.nextTag();
        if (text != null) {
            b.extras.rich = null;
            return sealText(s, later.uid, text, entities == null ? new ArrayList<>() : entities, rich, b.ref, b.extras, maxMessageChars(account));
        }
        return seal(s, later.uid, b.text, b.entities, b.ref, b.extras, maxMessageChars(account));
    }

    /** SpiderLater: what is inside, without what is said about the waiting. */
    static byte[] withoutLater(long uid, byte[] body, boolean media) {
        if (media) {
            SpiderMedia.Descriptor d = SpiderMedia.Descriptor.unpack(body);
            d.extras.later = null;
            return d.pack();
        }
        Body b = Body.unpack(body);
        b.extras.later = null;
        return Body.pack(uid, b.text, b.entities, b.ref, b.extras);
    }

    /** SpiderRelay: a text that I have sealed myself. */
    static Body openMine(long ownerUid, long dialogId, String wire) {
        Decrypted d = openFromArchive(ownerUid, wire, dialogId);
        return d != null ? d.body : openRelay(ownerUid, dialogId, ownerUid, wire, 0);
    }

    static SpiderMedia.Descriptor openMyMedia(long ownerUid, long dialogId, String wire) {
        Decrypted d = openFromArchive(ownerUid, wire, dialogId);
        return d != null ? d.media : openRelayMedia(ownerUid, dialogId, ownerUid, wire, 0);
    }

    /** SpiderServer: the new text of a message, for the backup channel alone. */
    static String sealEdit(int account, long dialogId, int msgId, String text, ArrayList<TLRPC.MessageEntity> entities, TL_iv.TL_inputRichMessage rich) throws Blocked {
        long uid = SpiderKeys.uidOf(account);
        Sealing s = new Sealing();
        s.account = account;
        s.ownerUid = uid;
        s.targetDialogId = dialogId;
        s.sourceDialogId = dialogId;
        s.editMsgId = msgId;
        if (SpiderV2Manager.isV2Chat(uid, dialogId)) {
            if (!SpiderV2Manager.hasSendableV2Epoch(uid, dialogId)) {
                throw new Blocked(SpiderV2Manager.hasPendingKeyPackets(uid, dialogId) ? "keys_pending" : "no_key");
            }
            s.v2 = true;
            return sealText(s, uid, text, entities, rich, null, new SpiderExtras(), Integer.MAX_VALUE);
        }
        s.key = keyFor(uid, dialogId);
        if (s.key == null) {
            throw new Blocked("no_key");
        }
        return sealText(s, uid, text, entities, rich, null, new SpiderExtras(), Integer.MAX_VALUE);
    }

    /** SpiderRelay: the text of a message that came over the backup channel, or null. */
    static Body openRelay(long ownerUid, long dialogId, long senderId, String wire, long date) {
        if (SpiderCodec.kind(wire) == SpiderV2Codec.VERSION_MSG_V2 || SpiderV2Manager.isV2Chat(ownerUid, dialogId)) {
            SpiderV2Engine.RecvResult res = openRelayV2(ownerUid, dialogId, senderId, wire, date, false);
            return res == null || res.isMedia || res.body == null ? null : Body.unpack(res.body);
        }
        Decrypted d = decrypt(ownerUid, wire, dialogId, senderId, SpiderCodec.CONTEXT_MESSAGE);
        return d == null || d.body == null || d.expired ? null : d.body;
    }

    /** Topics of messages being edited, noted when the edit starts (the edit request does not carry it). */
    private static final java.util.Map<String, Long> editTopics = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Long>() {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> eldest) {
            return size() > 64;
        }
    });

    /** What messages being edited answer, if that is named inside the ciphertext: the edit names it again. */
    private static final java.util.Map<String, Ref> editRefs = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Ref>() {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, Ref> eldest) {
            return size() > 64;
        }
    });

    private static Ref editRef(long ownerUid, long dialogId, int messageId) {
        return editRefs.get(ownerUid + ":" + dialogId + ":" + messageId);
    }

    /** The quotes of messages being edited: they are inside the ciphertext, so the edit has to carry them again. */
    private static final java.util.Map<String, SpiderExtras.Quote> editQuotes = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, SpiderExtras.Quote>() {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, SpiderExtras.Quote> eldest) {
            return size() > 64;
        }
    });

    /** The same for answers to one option of a poll, or to one item of a checklist. */
    private static final java.util.Map<String, TLRPC.MessageReplyHeader> editItems = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, TLRPC.MessageReplyHeader>() {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, TLRPC.MessageReplyHeader> eldest) {
            return size() > 64;
        }
    });

    /** And their effects. */
    private static final java.util.Map<String, Long> editEffects = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Long>() {
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> eldest) {
            return size() > 64;
        }
    });

    private static SpiderExtras editExtras(int account, long dialogId, int messageId, Sealing s) {
        long uid = SpiderKeys.uidOf(account);
        SpiderExtras e = new SpiderExtras();
        Long effect = dialogId > 0 ? editEffects.get(uid + ":" + dialogId + ":" + messageId) : null;
        e.effect = effect == null ? 0 : effect;
        e.quote = editQuotes.get(uid + ":" + dialogId + ":" + messageId);
        e.noteReplyItem(editItems.get(uid + ":" + dialogId + ":" + messageId));
        if (!s.here()) {
            e.forward = new SpiderExtras.Forward(); // sent on without the author's name: only says which chat it is for
            e.forward.target = dialogId <= 0 ? dialogId : wireChatId(uid, dialogId);
        }
        return e;
    }

    /** Null ONLY when the edit is explicitly permitted to go out in the clear. Fails closed otherwise. */
    private static Sealing editSealing(int account, long dialogId, int messageId) throws Blocked {
        if (isExplicitlyPlainForEdit(account, dialogId, messageId)) {
            return null;
        }
        long uid = SpiderKeys.uidOf(account);
        Sealing s = new Sealing();
        s.account = account;
        s.ownerUid = uid;
        s.targetDialogId = dialogId;
        s.sourceDialogId = dialogId;
        s.editMsgId = messageId;

        if (SpiderV2Manager.isV2Chat(uid, dialogId)) {
            if (SpiderV2Manager.hasSendableV2Epoch(uid, dialogId)) {
                s.v2 = true;
                return s;
            }
            if (SpiderMarks.isEncrypted(uid, dialogId, messageId)) {
                long source = SpiderForward.sourceOf(uid, dialogId, messageId);
                if (source != 0 && source != dialogId) {
                    return forwardedEditSealing(uid, dialogId, source, s);
                }
            }
            throw new Blocked(SpiderV2Manager.hasPendingKeyPackets(uid, dialogId) ? "keys_pending" : "no_key");
        }
        s.key = editKeyFor(uid, dialogId, messageId);
        if (s.key != null) {
            return s;
        }
        if (SpiderMarks.isEncrypted(uid, dialogId, messageId)) {
            long source = SpiderForward.sourceOf(uid, dialogId, messageId);
            return forwardedEditSealing(uid, dialogId, source, s);
        }
        throw new Blocked("no_key");
    }

    private static Sealing forwardedEditSealing(long uid, long dialogId, long source, Sealing s) throws Blocked {
        if (SpiderV2Manager.isV2Chat(uid, source)) {
            if (SpiderV2Manager.hasSendableV2Epoch(uid, source)) {
                s.v2 = true;
                s.sourceDialogId = source;
                if (source != dialogId) {
                    s.context = SpiderCodec.CONTEXT_FORWARD;
                }
                return s;
            }
            throw new Blocked("forward_key");
        }
        java.util.List<SpiderKeys.Key> keys = SpiderKeys.keys(uid, source);
        if (keys.isEmpty()) {
            throw new Blocked("forward_key");
        }
        s.key = keys.get(0);
        s.sourceDialogId = source;
        if (s.key.dialogId != dialogId) {
            s.context = SpiderCodec.CONTEXT_FORWARD;
        }
        return s;
    }

    /** SendMessagesHelper: an edit of this message is about to be sent. */
    public static void noteEdit(org.telegram.messenger.MessageObject messageObject) {
        if (messageObject == null || messageObject.messageOwner == null) {
            return;
        }
        SpiderSold.noteEdit(messageObject);
        long uid = SpiderKeys.uidOf(messageObject.currentAccount);
        long dialogId = messageObject.getDialogId();
        String key = uid + ":" + dialogId + ":" + messageObject.getId();
        SpiderExtras.Quote quote = SpiderExtras.quoteOf(messageObject.messageOwner.reply_to);
        if (quote != null) {
            editQuotes.put(key, quote);
        } else {
            editQuotes.remove(key);
        }
        if (messageObject.messageOwner.reply_to != null) {
            editItems.put(key, messageObject.messageOwner.reply_to);
        } else {
            editItems.remove(key);
        }
        editEffects.put(key, messageObject.getEffectId());
        if (!isSupportedDialog(uid, dialogId)) {
            return;
        }
        editTopics.put(key, normalizeTopic(messageObject.currentAccount, dialogId, messageObject.getTopicId()));
        TLRPC.MessageReplyHeader reply = messageObject.messageOwner.reply_to;
        Ref ref = reply != null && reply.reply_to_msg_id < 0 ? SpiderRelay.refOfLocal(uid, dialogId, reply.reply_to_msg_id) : null;
        if (ref != null) {
            editRefs.put(key, ref);
        } else {
            editRefs.remove(key);
        }
    }

    /** An edit is encrypted if the message was, and otherwise if its topic encrypts. */
    private static SpiderKeys.Key editKeyFor(long ownerUid, long dialogId, int messageId) {
        SpiderKeys.Key key = keyFor(ownerUid, dialogId);
        if (key == null || !SpiderKeys.hasPlainTopics(ownerUid, dialogId) || SpiderMarks.isEncrypted(ownerUid, dialogId, messageId)) {
            return key;
        }
        Long topic = editTopics.get(ownerUid + ":" + dialogId + ":" + messageId);
        return topic != null && SpiderKeys.isTopicPlain(ownerUid, dialogId, topic) ? null : key;
    }

    /** Formatting that goes on the wire with a ciphertext: a collapsed quote around it if it is long. */
    static ArrayList<TLRPC.MessageEntity> wireEntities(String wire) {
        ArrayList<TLRPC.MessageEntity> list = new ArrayList<>();
        if (wire != null && wire.length() >= QUOTE_MIN_CHARS) {
            TLRPC.TL_messageEntityBlockquote quote = new TLRPC.TL_messageEntityBlockquote();
            quote.collapsed = true;
            quote.offset = 0;
            quote.length = wire.length();
            list.add(quote);
        }
        return list;
    }

    private static void setWireEntities(TLRPC.TL_messages_sendMessage r, String wire) {
        r.entities = wireEntities(wire);
        r.flags = r.entities.isEmpty() ? r.flags & ~8 : r.flags | 8;
    }

    private static void setWireEntities(TLRPC.TL_messages_sendMedia r, String wire) {
        r.entities = wireEntities(wire);
        r.flags = r.entities.isEmpty() ? r.flags & ~8 : r.flags | 8;
    }

    private static void setWireEntities(TLRPC.TL_messages_editMessage r, String wire) {
        r.entities = wireEntities(wire);
        r.flags = r.entities.isEmpty() ? r.flags & ~8 : r.flags | 8;
    }

    /** An ordinary text or a formatted message (rich != null: text is what goes with it, nothing): its blocks travel next to their words. */
    private static String sealText(Sealing s, long senderId, String text, ArrayList<TLRPC.MessageEntity> entities, TL_iv.TL_inputRichMessage rich, Ref ref, SpiderExtras extras, int maxChars) throws Blocked {
        if (rich != null) {
            extras.rich = SpiderRich.of(rich);
            if (extras.rich == null) {
                throw new Blocked("rich");
            }
            entities = new ArrayList<>();
            text = SpiderRich.words(extras.rich.blocks, entities);
        }
        return seal(s, senderId, text, entities, ref, extras, maxChars);
    }

    /** The editor of formatted messages: whether these blocks (and the quote they answer, or null) fit into one encrypted message of this chat. */
    static boolean fitsMessage(int account, long dialogId, TL_iv.RichMessage rich, SpiderExtras.Quote quote) {
        long uid = SpiderKeys.uidOf(account);
        SpiderExtras extras = new SpiderExtras();
        extras.rich = rich;
        extras.quote = quote;
        ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        byte[] body = Body.pack(uid, SpiderRich.words(rich.blocks, entities), entities, null, extras);
        // The number of the message it answers and the like needs some room too.
        int wLen = SpiderV2Manager.isV2Chat(uid, dialogId)
                ? SpiderV2Codec.wireLengthV2(body, false, true)
                : SpiderCodec.wireLength(body, false, SpiderCaps.canPack(uid, dialogId));
        return body.length <= SpiderCodec.MAX_BODY_BYTES && wLen <= maxMessageChars(account) - ROOM_FOR_REPLY;
    }

    private static final int ROOM_FOR_REPLY = 150;

    private static SpiderV2Store.ArchiveContext buildOutgoingArchiveCtx(Sealing s, Ref ref) {
        SpiderV2Store.ArchiveContext ctx = new SpiderV2Store.ArchiveContext();
        ctx.dialogId = s.targetDialogId;
        ctx.topicId = s.topicId;
        boolean edits = s.editMsgId > 0 && s.waitsUntil == 0;
        ctx.msgId = edits ? s.editMsgId : 0;
        int now = (int) SpiderKeys.now();
        ctx.date = Math.max(now, s.waitsUntil);
        ctx.editDate = edits ? now : 0;
        ctx.replyToMsgId = s.replyToMsgId;
        ctx.replyWire = ref == null ? null : ref.wireId;
        ctx.groupedId = s.groupedId;
        ctx.out = true;
        ctx.forwarded = !s.here();
        ctx.channelState = SpiderArchive.channelStateOf(s.account, s.targetDialogId, null);
        if (edits) {
            SpiderArchiveCodec.Record prev = SpiderArchive.getByDialogMsg(s.uid(), s.targetDialogId, s.editMsgId);
            if (prev != null) {
                if (prev.date > 0) ctx.date = prev.date;
                if (ctx.topicId == 0) ctx.topicId = prev.topicId;
                if (ctx.replyToMsgId == 0) ctx.replyToMsgId = prev.replyToMsgId;
                if (ctx.replyWire == null) ctx.replyWire = prev.replyWire;
                if (ctx.groupedId == 0) ctx.groupedId = prev.groupedId;
                ctx.relayObjectId = prev.relayObjectId;
                ctx.relayObjectSize = prev.relayObjectSize;
            }
        }
        return ctx;
    }

    private static String cacheKeyFor(Sealing s, byte[] body) {
        if (s.later != null && s.randomId == 0) {
            return null; // SpiderLater keeps the ciphertext itself
        }
        if (s.editMsgId != 0) {
            String hash = SpiderControl.toHex(SpiderControl.sha256(body));
            return "edit:" + s.targetDialogId + ":" + s.editMsgId + ":" + hash.substring(0, 16);
        }
        return s.randomId != 0 ? "send:" + s.randomId : null;
    }

    private static String seal(Sealing s, long senderId, String text, ArrayList<TLRPC.MessageEntity> entities, Ref ref, SpiderExtras extras, int maxChars) throws Blocked {
        long uid = s.uid();
        byte[] body = Body.pack(uid, text, entities, ref, extras);
        if (body.length > SpiderCodec.MAX_BODY_BYTES) {
            throw new Blocked("too_long");
        }
        if (s.later != null) {
            String same = SpiderLater.sealing(s.later, body, false);
            if (same != null) {
                return same;
            }
        }
        if (s.v2) {
            if (SpiderV2Codec.wireLengthV2(body, false, true) > maxChars) {
                throw new Blocked("too_long");
            }
            SpiderV2Engine.SendResult res = SpiderV2Manager.sendMessage(
                    s.account, uid, s.cryptoDialogId(), s.context, body, false, s.viewOnce,
                    cacheKeyFor(s, body), buildOutgoingArchiveCtx(s, ref));
            if (res == null || !res.ok || res.wire == null) {
                throw new Blocked(res != null && "epoch_keys_pending".equals(res.error) ? "keys_pending" : "no_key");
            }
            if (res.wire.length() > maxChars) {
                throw new Blocked("too_long");
            }
            return res.wire;
        }
        String wire = SpiderCodec.seal(s.key.aeadKey, s.key.keyId, s.context, wireChatId(s.key.ownerUid, s.key.dialogId), senderId, body, false, SpiderCaps.canPack(s.key.ownerUid, s.key.dialogId));
        if (wire.length() > maxChars) {
            throw new Blocked("too_long");
        }
        return wire;
    }

    /**
     * A poll or a checklist travels as a text message: what it says as words, for builds that do not know polls in
     * encrypted chats, and the thing itself next to them. wire = the ciphertext if it was sealed before, or null.
     */
    private static String sealBoard(Sealing s, long senderId, TLRPC.InputMedia media, String caption, ArrayList<TLRPC.MessageEntity> entities, long randomId,
                                    Ref ref, SpiderExtras extras, String wire, int maxChars) throws Blocked {
        long uid = s.uid();
        long cryptoDialog = s.cryptoDialogId();
        if (wire == null) {
            SpiderBoards.pack(extras, media, caption, entities, randomId);
            try {
                wire = seal(s, senderId, SpiderBoards.readable(extras, true), new ArrayList<>(), ref, extras, maxChars);
            } catch (Blocked e) {
                try {
                    wire = seal(s, senderId, SpiderBoards.readable(extras, false), new ArrayList<>(), ref, extras, maxChars);
                } catch (Blocked tooLong) {
                    throw new Blocked("board_long");
                }
            }
        } else if (s.v2) {
            SpiderArchiveCodec.Record rec = SpiderArchive.get(uid, SpiderRelayCodec.wireIdBytes(wire));
            if (rec != null && !rec.isMedia() && rec.body != null) {
                Body b = Body.unpack(rec.body);
                extras = b == null ? null : b.extras;
            }
        } else {
            SpiderCodec.Envelope envelope = SpiderCodec.parse(wire);
            Decrypted d = envelope == null ? null : tryOpen(envelope, s.key, s.context, senderId);
            extras = d == null ? null : d.extras();
        }
        SpiderBoards.onSealed(uid, randomId, extras, cryptoDialog, senderId);
        return wire;
    }

    private static void sealCaption(final TLRPC.TL_messages_sendMedia r, Sealing s, long sender, SpiderExtras extras, int maxChars, Restore restore) throws Blocked {
        String wire = seal(s, sender, r.message, r.entities, replyRefs.get(r.random_id), extras, maxChars);
        final String message = r.message;
        final ArrayList<TLRPC.MessageEntity> entities = r.entities;
        final int flags = r.flags;
        r.message = wire;
        setWireEntities(r, wire);
        restore.add(() -> {
            r.message = message;
            r.entities = entities;
            r.flags = flags;
        });
    }

    /** Seals an attachment descriptor; the preview is dropped first if the caption would not fit. */
    private static String sealMedia(Sealing s, long senderId, SpiderMedia.Descriptor d, int maxChars) throws Blocked {
        long uid = s.uid();
        if (s.later != null) {
            String same = SpiderLater.sealing(s.later, d.pack(), true);
            if (same != null) {
                return same;
            }
        }
        if (s.v2) {
            for (int attempt = 0; attempt < 2; attempt++) {
                byte[] body = d.pack();
                if (body.length <= SpiderCodec.MAX_BODY_BYTES && SpiderV2Codec.wireLengthV2(body, true, true) <= maxChars) {
                    SpiderV2Engine.SendResult res = SpiderV2Manager.sendMessage(
                            s.account, uid, s.cryptoDialogId(), s.context, body, true, s.viewOnce,
                            cacheKeyFor(s, body), buildOutgoingArchiveCtx(s, d.ref));
                    if (res == null || !res.ok || res.wire == null) {
                        throw new Blocked(res != null && "epoch_keys_pending".equals(res.error) ? "keys_pending" : "no_key");
                    }
                    if (res.wire.length() <= maxChars) {
                        return res.wire;
                    }
                }
                if (d.preview == null) {
                    break;
                }
                d.preview = null;
            }
            throw new Blocked("too_long_caption");
        }
        boolean pack = SpiderCaps.canPack(s.key.ownerUid, s.key.dialogId);
        for (int attempt = 0; attempt < 2; attempt++) {
            byte[] body = d.pack();
            if (body.length <= SpiderCodec.MAX_BODY_BYTES) {
                String wire = SpiderCodec.seal(s.key.aeadKey, s.key.keyId, s.context, wireChatId(s.key.ownerUid, s.key.dialogId), senderId, body, true, pack);
                if (wire.length() <= maxChars) {
                    return wire;
                }
            }
            if (d.preview == null) {
                break;
            }
            d.preview = null;
        }
        throw new Blocked("too_long_caption");
    }

    /** The encrypted form of one attachment: what goes on the wire, and the descriptor for the caption. */
    private static final class Attachment {
        TLRPC.InputMedia container;
        SpiderMedia.Descriptor descriptor;
    }

    private static Attachment wireAttachment(TLRPC.InputMedia media, Restore restore) throws Blocked {
        Attachment a = new Attachment();
        if (media instanceof TLRPC.TL_inputMediaUploadedPhoto || media instanceof TLRPC.TL_inputMediaUploadedDocument) {
            SpiderMedia.Sent sent = SpiderMedia.sentForFile(media.file);
            if (sent == null) {
                // The file went up unencrypted (or for another chat): never attach it here.
                throw new Blocked("media_plain");
            }
            sent.fillFrom(media);
            a.descriptor = sent.descriptor();
            final TLRPC.InputFile file = media.file;
            final String name = file.name;
            file.name = SpiderMedia.CONTAINER_NAME;
            restore.add(() -> file.name = name);
            TLRPC.TL_inputMediaUploadedDocument container = new TLRPC.TL_inputMediaUploadedDocument();
            container.file = file;
            container.mime_type = SpiderMedia.CONTAINER_MIME;
            container.force_file = true;
            TLRPC.TL_documentAttributeFilename fileName = new TLRPC.TL_documentAttributeFilename();
            fileName.file_name = SpiderMedia.CONTAINER_NAME;
            container.attributes.add(fileName);
            if (media.ttl_seconds != 0) {
                container.ttl_seconds = media.ttl_seconds;
                container.flags |= 2;
            }
            a.container = container;
            return a;
        }
        long id = 0;
        long accessHash = 0;
        byte[] fileReference = null;
        if (media instanceof TLRPC.TL_inputMediaDocument && ((TLRPC.TL_inputMediaDocument) media).id != null) {
            TLRPC.InputDocument d = ((TLRPC.TL_inputMediaDocument) media).id;
            id = d.id;
            accessHash = d.access_hash;
            fileReference = d.file_reference;
        } else if (media instanceof TLRPC.TL_inputMediaPhoto && ((TLRPC.TL_inputMediaPhoto) media).id != null) {
            TLRPC.InputPhoto p = ((TLRPC.TL_inputMediaPhoto) media).id;
            id = p.id;
            accessHash = p.access_hash;
            fileReference = p.file_reference;
        }
        if (id == 0) {
            throw new Blocked("media");
        }
        SpiderMedia.Sent sent = SpiderMedia.sentForDocument(id);
        SpiderMedia.Descriptor d = sent != null ? sent.descriptor() : SpiderMedia.forKnownMedia(id);
        if (d == null) {
            // A file that is on the server in the clear (a sticker, a forwarded photo...). It is
            // re-uploaded encrypted before it gets here; if not, it is not sent at all.
            throw new Blocked("media_plain");
        }
        TLRPC.TL_inputMediaDocument container = new TLRPC.TL_inputMediaDocument();
        container.id = new TLRPC.TL_inputDocument();
        container.id.id = id;
        container.id.access_hash = accessHash;
        container.id.file_reference = fileReference == null ? new byte[0] : fileReference;
        a.container = container;
        a.descriptor = d;
        return a;
    }

    /** What is known about the encrypted upload behind an attachment, or null. */
    private static SpiderMedia.Sent sentOf(TLRPC.InputMedia media) {
        if (media instanceof TLRPC.TL_inputMediaUploadedPhoto || media instanceof TLRPC.TL_inputMediaUploadedDocument) {
            return SpiderMedia.sentForFile(media.file);
        }
        if (media instanceof TLRPC.TL_inputMediaDocument && ((TLRPC.TL_inputMediaDocument) media).id != null) {
            return SpiderMedia.sentForDocument(((TLRPC.TL_inputMediaDocument) media).id.id);
        }
        return null;
    }

    private static boolean isInlineMedia(TLRPC.InputMedia media) {
        return media instanceof TLRPC.TL_inputMediaGeoPoint || media instanceof TLRPC.TL_inputMediaVenue || media instanceof TLRPC.TL_inputMediaContact;
    }

    private static SpiderMedia.Descriptor inlineDescriptor(TLRPC.InputMedia media) throws Blocked {
        SpiderMedia.Descriptor d = new SpiderMedia.Descriptor();
        if (media instanceof TLRPC.TL_inputMediaContact) {
            d.kind = SpiderMedia.KIND_CONTACT;
            d.phone = nonNull(media.phone_number);
            d.firstName = nonNull(media.first_name);
            d.lastName = nonNull(media.last_name);
            d.vcard = nonNull(media.vcard);
            return d;
        }
        if (!(media.geo_point instanceof TLRPC.TL_inputGeoPoint)) {
            throw new Blocked("media");
        }
        d.kind = media instanceof TLRPC.TL_inputMediaVenue ? SpiderMedia.KIND_VENUE : SpiderMedia.KIND_GEO;
        d.lat = media.geo_point.lat;
        d.lon = media.geo_point._long;
        d.accuracy = (media.geo_point.flags & 1) != 0 ? media.geo_point.accuracy_radius : 0;
        if (d.kind == SpiderMedia.KIND_VENUE) {
            d.title = nonNull(media.title);
            d.address = nonNull(media.address);
            d.provider = nonNull(media.provider);
            d.venueId = nonNull(media.venue_id);
            d.venueType = nonNull(media.venue_type);
        }
        return d;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    /** The same message as text: a location or contact travels as an encrypted text message. */
    private static TLRPC.TL_messages_sendMessage asTextMessage(TLRPC.TL_messages_sendMedia r, String wire) {
        TLRPC.TL_messages_sendMessage m = new TLRPC.TL_messages_sendMessage();
        m.flags = r.flags & ~8;
        m.no_webpage = true;
        m.silent = r.silent;
        m.background = r.background;
        m.clear_draft = r.clear_draft;
        m.noforwards = r.noforwards;
        m.update_stickersets_order = r.update_stickersets_order;
        m.invert_media = r.invert_media;
        m.peer = r.peer;
        m.reply_to = r.reply_to;
        m.message = wire;
        m.entities = wireEntities(wire);
        if (!m.entities.isEmpty()) {
            m.flags |= 8;
        }
        m.random_id = r.random_id;
        m.reply_markup = r.reply_markup;
        m.schedule_date = r.schedule_date;
        m.schedule_repeat_period = r.schedule_repeat_period;
        m.send_as = r.send_as;
        m.quick_reply_shortcut = r.quick_reply_shortcut;
        m.effect = r.effect;
        m.allow_paid_stars = r.allow_paid_stars;
        m.suggested_post = r.suggested_post;
        return m;
    }

    /** A decrypted attachment of an encrypted chat may not be referenced from a normal chat: it would arrive as an unreadable file. */
    private static void checkNotForeign(TLRPC.InputMedia media) throws Blocked {
        long id = 0;
        if (media instanceof TLRPC.TL_inputMediaDocument && ((TLRPC.TL_inputMediaDocument) media).id != null) {
            id = ((TLRPC.TL_inputMediaDocument) media).id.id;
        } else if (media instanceof TLRPC.TL_inputMediaPhoto && ((TLRPC.TL_inputMediaPhoto) media).id != null) {
            id = ((TLRPC.TL_inputMediaPhoto) media).id.id;
        } else if (media != null && media.file != null && SpiderMedia.sentForFile(media.file) != null) {
            throw new Blocked("spider_elsewhere"); // an encrypted upload whose message lost its note
        }
        if (id != 0 && (SpiderMedia.forId(id) != null || SpiderMedia.sentForDocument(id) != null)) {
            throw new Blocked("spider_elsewhere");
        }
    }

    /** A quote is checked by the server against the stored (encrypted) text and would also reveal the quoted words. */
    private static void stripQuote(TLRPC.InputReplyTo replyTo, Restore restore) {
        if (!(replyTo instanceof TLRPC.TL_inputReplyToMessage)) {
            return;
        }
        final TLRPC.InputReplyTo r = replyTo;
        if ((r.flags & (4 | 8 | 16 | 64)) == 0 && r.quote_rich == null && r.poll_option == null) {
            return;
        }
        final int flags = r.flags;
        final ArrayList<org.telegram.tgnet.tl.TL_iv.RichText> rich = r.quote_rich;
        final byte[] option = r.poll_option;
        r.flags &= ~(4 | 8 | 16 | 64);
        r.quote_rich = null;
        r.poll_option = null;
        restore.add(() -> {
            r.flags = flags;
            r.quote_rich = rich;
            r.poll_option = option;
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

    /** The chat a message belongs to as this phone sees it: a group, or the other person of a private chat. */
    static long dialogOf(long ownerUid, TLRPC.Message message) {
        long id = chatDialogId(message.peer_id);
        if (id != 0 || message.peer_id == null || message.peer_id.user_id == 0) {
            return id;
        }
        // Telegram's own rule (MessageObject.getDialogId): outgoing -> the peer, incoming -> the sender.
        long dialogId = message.from_id == null || message.out ? message.peer_id.user_id : DialogIdOf.peer(message.from_id);
        return dialogId > 0 && isSupportedDialog(ownerUid, dialogId) ? dialogId : 0;
    }

    /** Like {@link #dialogOf}, also for chats that cannot have encryption of their own (Saved Messages, bots). */
    private static long anyDialogOf(TLRPC.Message message) {
        long id = chatDialogId(message.peer_id);
        if (id != 0 || message.peer_id == null || message.peer_id.user_id == 0) {
            return id;
        }
        return message.from_id == null || message.out ? message.peer_id.user_id : DialogIdOf.peer(message.from_id);
    }

    /** Who wrote a message: in a private chat always determined by out/dialogId; in a group by from_id. */
    private static long senderOf(long ownerUid, TLRPC.Message message, long dialogId) {
        if (dialogId < 0) {
            long from = DialogIdOf.peer(message.from_id);
            // In supergroups Telegram does not store the author of a message that is still being sent.
            return from == 0 && message.out ? ownerUid : from;
        }
        // In private chats Telegram often omits from_id and TLRPC.Message.TLdeserialize fills it with peer_id;
        // always trust message.out over message.from_id so outgoing DM messages use ownerUid, not dialogId.
        if (message.out && ownerUid != 0) {
            return ownerUid;
        }
        if (!message.out) {
            return dialogId;
        }
        if (message.from_id != null && message.from_id.user_id != 0) {
            return message.from_id.user_id;
        }
        return ownerUid;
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

    static void notifyBlocked(String reason) {
        toast(SpiderStrings.blocked(reason));
    }

    static void toast(final String text) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_LONG).show();
            } catch (Exception ignore) {
            }
        });
    }

    // ---- helpers --------------------------------------------------------------------------------

    static final class DialogIdOf {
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

    static final class Restore implements Runnable {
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

    /**
     * What a message answers, for the cases where Telegram's message id does not work: the answered
     * message went through the backup channel only (named by its wire id), or the answer itself goes
     * through the backup channel in a private chat or basic group, where every phone has its own
     * message ids (named by its author and Telegram's time, which are the same everywhere).
     */
    static final class Ref {
        final byte[] wireId;
        final long sender;
        final int date;

        private Ref(byte[] wireId, long sender, int date) {
            this.wireId = wireId;
            this.sender = sender;
            this.date = date;
        }

        static Ref wire(byte[] wireId) {
            return wireId == null || wireId.length != SpiderRelayCodec.WIRE_ID_BYTES ? null : new Ref(wireId, 0, 0);
        }

        static Ref time(long sender, int date) {
            return sender == 0 || date <= 0 ? null : new Ref(null, sender, date);
        }
    }

    /** Plaintext inside the envelope: the text and its formatting, in Telegram's own TL encoding. */
    static final class Body {
        /** Marks the optional part after the formatting (builds before spider.15 do not read that far). */
        private static final int REF_WIRE = 0x53505231;
        private static final int REF_TIME = 0x53505232;
        /** When it was written, by the sender's clock (messages of voice chats). Always the last part. */
        static final int PART_SENT = 0x53505233;

        final String text;
        final ArrayList<TLRPC.MessageEntity> entities;
        Ref ref;
        SpiderExtras extras = new SpiderExtras();
        int sent;

        private Body(String text, ArrayList<TLRPC.MessageEntity> entities) {
            this.text = text;
            this.entities = entities;
        }

        static Body note(String text) {
            return new Body(text, new ArrayList<>());
        }

        static byte[] pack(String text, ArrayList<TLRPC.MessageEntity> entities, Ref ref, SpiderExtras extras) {
            return pack(SpiderKeys.uidOf(deserializingAccount()), text, entities, ref, extras);
        }

        static byte[] pack(long selfUid, String text, ArrayList<TLRPC.MessageEntity> entities, Ref ref, SpiderExtras extras) {
            ArrayList<TLRPC.MessageEntity> clean = new ArrayList<>();
            if (entities != null) {
                for (TLRPC.MessageEntity e : entities) {
                    TLRPC.MessageEntity out = e;
                    if (e instanceof TLRPC.TL_inputMessageEntityMentionName) {
                        TLRPC.TL_messageEntityMentionName mention = new TLRPC.TL_messageEntityMentionName();
                        mention.offset = e.offset;
                        mention.length = e.length;
                        TLRPC.InputUser user = ((TLRPC.TL_inputMessageEntityMentionName) e).user_id;
                        mention.user_id = user == null ? 0 : user instanceof TLRPC.TL_inputUserSelf ? selfUid : user.user_id;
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
            if (ref != null && ref.wireId != null) {
                data.writeInt32(REF_WIRE);
                data.writeByteArray(ref.wireId);
            } else if (ref != null) {
                data.writeInt32(REF_TIME);
                data.writeInt64(ref.sender);
                data.writeInt32(ref.date);
            }
            if (extras != null && !extras.isEmpty()) {
                data.writeInt32(SpiderExtras.MAGIC);
                data.writeByteArray(extras.pack());
            }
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
                Body body = new Body(text, entities);
                while (data.remaining() >= 8) {
                    int type = data.readInt32(true);
                    if (type == REF_WIRE) {
                        body.ref = Ref.wire(data.readByteArray(true));
                    } else if (type == REF_TIME) {
                        long sender = data.readInt64(true);
                        body.ref = Ref.time(sender, data.readInt32(true));
                    } else if (type == SpiderExtras.MAGIC) {
                        body.extras = SpiderExtras.unpack(data.readByteArray(true));
                    } else if (type == PART_SENT) {
                        body.sent = data.readInt32(true);
                        break;
                    } else {
                        break; // the padding, or something a newer build has added
                    }
                }
                return body;
            } finally {
                data.cleanup();
            }
        }
    }
}
