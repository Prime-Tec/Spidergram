/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.text.TextUtils;

import org.json.JSONArray;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessageSuggestionParams;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Forwarding of encrypted messages.
 *
 * Telegram forwards by copying what it stores, i.e. ciphertext made for one chat and one sender,
 * which nobody can open anywhere else. So an encrypted message is not forwarded by the server: this
 * phone sends it as a new message, and who wrote the original, when and where goes inside the
 * encrypted part ({@link SpiderExtras.Forward}); the other phones show the usual «Переслано от …».
 *
 * It stays encrypted wherever it goes:
 * - into a chat with encryption: with the key of that chat, so everybody there can read it;
 * - into any other chat (Saved Messages included): with the key of the chat it came from
 *   (SpiderCodec.CONTEXT_FORWARD). Those who are in that chat too see the text, others the ciphertext.
 * If neither key is at hand, nothing is sent.
 *
 * Attachments on Telegram's servers are not uploaded again: only their key travels. Attachments in
 * the backup channel's storage are, unless the message goes through that channel as well.
 *
 * Copies made by the server's own forwarding (by the official app or an old Spidergram) are opened
 * too, see Spidergram.openForwarded.
 */
public final class SpiderForward {

    /** In TLRPC.Message.params of an unsent message: it is one of our forwards. Survives a restart. */
    private static final String PARAM = "spider_fwd";
    private static final String PREF_FOREIGN = "foreign";
    private static final int MAX_FOREIGN = 3000;

    private SpiderForward() {
    }

    static final class Info {
        /** The chat whose key seals it where the target chat has no encryption. */
        final long source;
        final SpiderExtras.Forward header;

        Info(long source, SpiderExtras.Forward header) {
            this.source = source;
            this.header = header;
        }
    }

    // ---- messages on their way out ------------------------------------------------------------------

    /** By random_id; a message stays here until Telegram (or the backup channel) has it. */
    private static final ConcurrentHashMap<Long, Info> outgoing = new ConcurrentHashMap<>();

    static Info outgoing(long randomId) {
        return randomId == 0 ? null : outgoing.get(randomId);
    }

    static void sent(long randomId) {
        outgoing.remove(randomId);
    }

    /** SendMessagesHelper: true for a message that is one of our forwards (it is never sent as Telegram's own forward). */
    public static boolean isOurs(Map<String, String> params) {
        return params != null && params.containsKey(PARAM);
    }

    public static boolean isOurs(MessageObject message) {
        return message != null && message.messageOwner != null && isOurs(message.messageOwner.params);
    }

    /**
     * SendMessagesHelper.sendMessage: a message of ours is being built (or sent again after a
     * failure or a restart). One of our forwards gets its header and is noted for the encryption.
     */
    public static void onNewMessage(TLRPC.Message message) {
        if (message == null || !isOurs(message.params)) {
            return;
        }
        Info info = fromParam(message.params.get(PARAM));
        if (info == null) {
            // Never let it out as an ordinary message: without a readable note it cannot be sealed, so it is not sent.
            info = new Info(0, new SpiderExtras.Forward());
        }
        outgoing.put(message.random_id, info);
        SpiderExtras.applyForward(message, info.header);
    }

    private static String toParam(Info info) {
        SpiderExtras e = new SpiderExtras();
        e.forward = info.header;
        return info.source + ":" + SpiderControl.toHex(e.pack());
    }

    private static Info fromParam(String text) {
        try {
            int at = text.indexOf(':');
            SpiderExtras e = SpiderExtras.unpack(SpiderRelay.fromHex(text.substring(at + 1)));
            return e.forward == null ? null : new Info(Long.parseLong(text.substring(0, at)), e.forward);
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    // ---- messages sealed with the key of another chat -----------------------------------------------

    /** "dialogId:messageId" -> the chat whose key it was sealed with, for copies in chats without encryption. */
    private static final LinkedHashMap<String, Long> foreign = new LinkedHashMap<String, Long>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_FOREIGN;
        }
    };
    private static boolean foreignLoaded;
    private static boolean foreignSaveQueued;

    private static void loadForeign() {
        if (foreignLoaded) {
            return;
        }
        foreignLoaded = true;
        try {
            JSONArray a = new JSONArray(SpiderKeys.prefs().getString(PREF_FOREIGN, "[]"));
            for (int i = 0; i + 1 < a.length(); i += 2) {
                foreign.put(a.getString(i), a.getLong(i + 1));
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    static void noteForeign(long ownerUid, long dialogId, int messageId, long source) {
        if (ownerUid == 0 || messageId == 0 || source == 0 || source == dialogId) {
            return;
        }
        synchronized (foreign) {
            loadForeign();
            Long before = foreign.put(ownerUid + ":" + dialogId + ":" + messageId, source);
            if (before != null && before == source || foreignSaveQueued) {
                return;
            }
            foreignSaveQueued = true;
        }
        Utilities.globalQueue.postRunnable(() -> {
            JSONArray a = new JSONArray();
            synchronized (foreign) {
                foreignSaveQueued = false;
                for (Map.Entry<String, Long> e : foreign.entrySet()) {
                    a.put(e.getKey());
                    a.put((long) e.getValue());
                }
            }
            SpiderKeys.prefs().edit().putString(PREF_FOREIGN, a.toString()).apply();
        }, 2000);
    }

    /** The chat whose key this message was sealed with: its own chat, unless it is a copy forwarded out of another one. */
    static long sourceOf(long ownerUid, long dialogId, int messageId) {
        synchronized (foreign) {
            loadForeign();
            Long source = ownerUid == 0 ? null : foreign.get(ownerUid + ":" + dialogId + ":" + messageId);
            if (source == null) {
                source = foreign.get(dialogId + ":" + messageId);
            }
            return source == null ? dialogId : source;
        }
    }

    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        String prefix = ownerUid + ":";
        boolean changed = false;
        synchronized (foreign) {
            loadForeign();
            for (java.util.Iterator<String> it = foreign.keySet().iterator(); it.hasNext(); ) {
                if (it.next().startsWith(prefix)) {
                    it.remove();
                    changed = true;
                }
            }
            if (!changed || foreignSaveQueued) {
                return;
            }
            foreignSaveQueued = true;
        }
        Utilities.globalQueue.postRunnable(() -> {
            JSONArray a = new JSONArray();
            synchronized (foreign) {
                foreignSaveQueued = false;
                for (Map.Entry<String, Long> e : foreign.entrySet()) {
                    a.put(e.getKey());
                    a.put((long) e.getValue());
                }
            }
            SpiderKeys.prefs().edit().putString(PREF_FOREIGN, a.toString()).apply();
        }, 500);
    }

    /** True if this message arrived (or left) encrypted: it must not leave this phone in the clear by itself. */
    static boolean isSealed(MessageObject m) {
        return m != null && m.messageOwner != null && m.messageOwner.action == null && m.getId() != 0 && !m.scheduled
                && SpiderMarks.isEncrypted(m.currentAccount, m.getDialogId(), m.getId());
    }

    // ---- taking over a forward ------------------------------------------------------------------------

    private static final class Options {
        long peer;
        boolean noAuthor;
        boolean noCaption;
        boolean notify;
        int scheduleDate;
        int scheduleRepeat;
        MessageObject topic;
        long payStars;
        long monoForumPeer;
        MessageSuggestionParams suggestion;
    }

    /**
     * SendMessagesHelper.sendMessage(messages, peer, ...): the app's one way to forward. Returns
     * null if Telegram's own forwarding does it all, otherwise the result code (0 = sent). Encrypted
     * messages are sent by {@link #sendAll}, the runs of ordinary ones between them by the server.
     */
    public static Integer intercept(int account, ArrayList<MessageObject> messages, long peer, boolean noAuthor, boolean noCaption, boolean notify,
                                    int scheduleDate, int scheduleRepeat, MessageObject topic, int videoTimestamp, long payStars, long monoForumPeer,
                                    MessageSuggestionParams suggestion) {
        ArrayList<MessageObject> allowed = messages == null ? null : SpiderNoCopy.allowed(account, messages);
        if (messages != null && allowed.size() != messages.size()) {
            return allowed.isEmpty() ? 0 : SendMessagesHelper.getInstance(account).sendMessage(allowed, peer, noAuthor, noCaption, notify, scheduleDate, scheduleRepeat, topic, videoTimestamp, payStars, monoForumPeer, suggestion);
        }
        if (messages == null || !SpiderKeys.hasAny()) {
            return null;
        }
        try {
            long topicId = topic == null ? 0 : topic.getId();
            messages = SpiderParts.toForward(account, messages, Spidergram.isEncrypted(account, peer, topicId));
            if (messages.isEmpty()) {
                return 0;
            }
            // Without Telegram even ordinary messages can go into an encrypted chat, through the backup channel.
            boolean relay = scheduleDate == 0 && SpiderRelay.telegramDown(account) && Spidergram.isEncrypted(account, peer, topicId);
            boolean any = false;
            for (MessageObject m : messages) {
                any |= takes(account, m, relay);
            }
            if (!any) {
                return null;
            }
            Options o = new Options();
            o.peer = peer;
            o.noAuthor = noAuthor;
            o.noCaption = noCaption;
            o.notify = notify;
            o.scheduleDate = scheduleDate;
            o.scheduleRepeat = scheduleRepeat;
            o.topic = topic;
            o.payStars = payStars;
            o.monoForumPeer = monoForumPeer;
            o.suggestion = suggestion;
            if (peer < 0) {
                TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-peer);
                for (MessageObject m : messages) {
                    int refused = takes(account, m, relay) ? SendMessagesHelper.canSendMessageToChat(chat, m) : 0;
                    if (refused != 0) {
                        return refused;
                    }
                }
            }
            final ArrayList<TLRPC.User> strangers = strangers(account, messages, o, relay);
            if (strangers.isEmpty()) {
                return dispatch(account, messages, o, relay, videoTimestamp);
            }
            int result = 0;
            TLRPC.Chat chat = peer < 0 ? MessagesController.getInstance(account).getChat(-peer) : null;
            for (MessageObject m : messages) { // what dispatch would answer, for it comes later
                result = Math.max(result, chat == null || takes(account, m, relay) ? 0 : SendMessagesHelper.canSendMessageToChat(chat, m));
            }
            final ArrayList<MessageObject> all = messages;
            askAbout(account, strangers, () -> {
                try {
                    dispatch(account, all, o, relay, videoTimestamp);
                } catch (Throwable e) {
                    FileLog.e(e);
                    Spidergram.toast(SpiderStrings.blocked("error"));
                }
            });
            return result;
        } catch (Throwable e) {
            FileLog.e(e);
            Spidergram.toast(SpiderStrings.blocked("error"));
            return 0; // never fall back to a way that does not encrypt
        }
    }

    /** Everything in its order: encrypted messages by {@link #sendAll}, the runs between them by the server. */
    private static int dispatch(int account, ArrayList<MessageObject> messages, Options o, boolean relay, int videoTimestamp) {
        int result = 0;
        ArrayList<MessageObject> run = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            MessageObject m = messages.get(i);
            if (!takes(account, m, relay)) {
                run.add(m);
                continue;
            }
            if (!run.isEmpty()) {
                result = Math.max(result, plain(account, run, o, videoTimestamp));
                run = new ArrayList<>();
            }
            ArrayList<MessageObject> album = new ArrayList<>();
            album.add(m);
            while (m.getGroupId() != 0 && i + 1 < messages.size() && messages.get(i + 1).getGroupId() == m.getGroupId() && takes(account, messages.get(i + 1), relay)) {
                album.add(messages.get(++i));
            }
            sendAll(account, album, o);
        }
        return run.isEmpty() ? result : Math.max(result, plain(account, run, o, videoTimestamp));
    }

    private static int plain(int account, ArrayList<MessageObject> run, Options o, int videoTimestamp) {
        return SendMessagesHelper.getInstance(account).sendMessage(run, o.peer, o.noAuthor, o.noCaption, o.notify, o.scheduleDate, o.scheduleRepeat, o.topic, videoTimestamp, o.payStars, o.monoForumPeer, o.suggestion);
    }

    /** How long a forward waits for the profiles of the authors. */
    private static final int PROFILE_TIMEOUT_MS = 2000;

    /** Who has written what is sent on: a person (> 0), a chat (< 0), 0 if only a name is known. */
    private static long authorOf(MessageObject m) {
        TLRPC.MessageFwdHeader old = m.messageOwner.fwd_from;
        if (m.isForwarded() && old != null) {
            return old.from_id == null ? 0 : DialogObject.getPeerDialogId(old.from_id);
        }
        return m.getFromChatId();
    }

    /** The authors to ask Telegram about: only the full profile says whether a forward may link to a person. */
    private static ArrayList<TLRPC.User> strangers(int account, ArrayList<MessageObject> messages, Options o, boolean relay) {
        ArrayList<TLRPC.User> out = new ArrayList<>();
        if (o.noAuthor || DialogObject.isEncryptedDialog(o.peer) || SpiderRelay.telegramDown(account)) {
            return out;
        }
        MessagesController controller = MessagesController.getInstance(account);
        long myId = UserConfig.getInstance(account).getClientUserId();
        for (MessageObject m : messages) {
            long id = takes(account, m, relay) ? authorOf(m) : 0;
            TLRPC.User user = id <= 0 || id == myId || controller.getUserFull(id) != null ? null : controller.getUser(id);
            if (user != null && !out.contains(user)) {
                out.add(user);
            }
        }
        return out;
    }

    /** Asks for the profiles; goes on when all are there, or without them after a short while. */
    private static void askAbout(int account, ArrayList<TLRPC.User> users, Runnable done) {
        AndroidUtilities.runOnUIThread(() -> {
            final MessagesController controller = MessagesController.getInstance(account);
            final NotificationCenter center = NotificationCenter.getInstance(account);
            final boolean[] over = new boolean[1];
            final NotificationCenter.NotificationCenterDelegate[] observer = new NotificationCenter.NotificationCenterDelegate[1];
            final Runnable[] end = new Runnable[1];
            end[0] = () -> {
                if (over[0]) {
                    return;
                }
                over[0] = true;
                center.removeObserver(observer[0], NotificationCenter.userInfoDidLoad);
                AndroidUtilities.cancelRunOnUIThread(end[0]);
                done.run();
            };
            observer[0] = (id, acc, args) -> {
                for (TLRPC.User user : users) {
                    if (controller.getUserFull(user.id) == null) {
                        return;
                    }
                }
                end[0].run();
            };
            center.addObserver(observer[0], NotificationCenter.userInfoDidLoad);
            AndroidUtilities.runOnUIThread(end[0], PROFILE_TIMEOUT_MS);
            for (TLRPC.User user : users) {
                controller.loadFullUser(user, 0, true);
            }
        });
    }

    private static boolean takes(int account, MessageObject m, boolean relay) {
        if (isSealed(m)) {
            return true;
        }
        if (!relay || m == null || m.messageOwner == null || m.messageOwner.action != null || m.getId() == 0) {
            return false;
        }
        if (m.messageOwner.rich_message != null) {
            return !m.messageOwner.rich_message.part && SpiderRich.fits(m.messageOwner.rich_message);
        }
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty || media instanceof TLRPC.TL_messageMediaWebPage) {
            return !TextUtils.isEmpty(m.messageOwner.message);
        }
        if (media instanceof TLRPC.TL_messageMediaGeo || media instanceof TLRPC.TL_messageMediaVenue || media instanceof TLRPC.TL_messageMediaContact) {
            return true;
        }
        return (media instanceof TLRPC.TL_messageMediaPhoto || media instanceof TLRPC.TL_messageMediaDocument) && media.ttl_seconds == 0 && localFile(account, m) != null;
    }

    /** Who wrote a message, as it may be told to others. */
    private static final class Source {
        long id;
        String name = "";
    }

    /** The number only if this person lets forwards link to the account, and that is known. */
    private static Source sourceOf(int account, long id, String name) {
        MessagesController controller = MessagesController.getInstance(account);
        Source s = new Source();
        s.id = id;
        s.name = name == null ? "" : name;
        if (id > 0) {
            TLRPC.User user = controller.getUser(id);
            TLRPC.UserFull full = controller.getUserFull(id);
            if (full != null && !TextUtils.isEmpty(full.private_forward_name)) {
                s.id = 0;
                s.name = full.private_forward_name;
                return s;
            }
            if (user != null) {
                s.name = nameOf(user);
            }
            if (full == null && id != UserConfig.getInstance(account).getClientUserId()) {
                s.id = 0; // nobody could say whether this person allows the link: the name only
                if (TextUtils.isEmpty(s.name)) {
                    s.name = LocaleController.getString(R.string.AnonymousForward);
                }
            }
        } else if (id < 0) {
            TLRPC.Chat chat = controller.getChat(-id);
            if (chat != null) {
                s.name = nonNull(chat.title);
            }
        }
        return s;
    }

    /** A name for others to read. The app itself shows the phone number of somebody without a name; that is never passed on. */
    static String nameOf(TLRPC.User user) {
        if (user == null || UserObject.isDeleted(user)) {
            return UserObject.getUserName(user);
        }
        String name = nonNull(org.telegram.messenger.ContactsController.formatName(user.first_name, user.last_name)).trim();
        if (!name.isEmpty() && !isPhone(name, user.phone)) {
            return name;
        }
        String username = UserObject.getPublicUsername(user);
        return TextUtils.isEmpty(username) ? SpiderStrings.SOMEBODY : "@" + username;
    }

    /** A contact that was saved under its number. */
    private static boolean isPhone(String name, String phone) {
        String digits = name.replaceAll("[\\s()+.\\-\u00a0]", "");
        return digits.length() >= 7 && digits.matches("[0-9]+") && !TextUtils.isEmpty(phone)
                && (phone.endsWith(digits) || digits.endsWith(phone) || digits.length() >= 10 && phone.endsWith(digits.substring(1)));
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    /** The header Telegram would have put on the forwarded message. */
    private static SpiderExtras.Forward header(int account, MessageObject m, Options o) {
        SpiderExtras.Forward f = new SpiderExtras.Forward();
        MessagesController controller = MessagesController.getInstance(account);
        long myId = UserConfig.getInstance(account).getClientUserId();
        if (!o.noAuthor) {
            TLRPC.MessageFwdHeader old = m.messageOwner.fwd_from;
            f.fromId = authorOf(m);
            if (m.isForwarded() && old != null) {
                f.fromName = old.from_name == null ? "" : old.from_name;
                f.date = old.date;
                f.channelPost = (old.flags & 4) != 0 ? Math.max(0, old.channel_post) : 0;
                f.postAuthor = old.post_author == null ? "" : old.post_author;
            } else {
                f.date = m.messageOwner.date;
                if (m.messageOwner.post && m.getId() > 0) {
                    f.channelPost = m.getId();
                }
            }
            Source source = sourceOf(account, f.fromId, f.fromName);
            f.fromId = source.id;
            f.fromName = source.name;
            if (f.fromId != 0 && f.fromName.isEmpty() && f.date == 0) {
                f.date = m.messageOwner.date;
            }
        }
        if (o.peer == myId && m.getDialogId() != myId) {
            f.savedPeer = m.getDialogId();
            f.savedId = Math.max(0, m.getId());
        }
        return f;
    }

    /** One message, or the messages of one album. */
    private static void sendAll(int account, ArrayList<MessageObject> messages, Options o) {
        boolean album = messages.size() > 1;
        long groupId = 0;
        while (album && groupId == 0) {
            groupId = Utilities.random.nextLong();
        }
        // Where do the files go? Files that must be uploaded again are looked for first: all or none of an album.
        boolean again = false;
        for (MessageObject m : messages) {
            again |= needsUpload(account, m, o);
        }
        if (!again) {
            for (int i = 0; i < messages.size(); i++) {
                send(account, messages.get(i), o, null, groupId, i == messages.size() - 1);
            }
            return;
        }
        File[] files = new File[messages.size()];
        final long group = groupId;
        fetch(account, messages, files, 0, () -> {
            for (int i = 0; i < messages.size(); i++) {
                send(account, messages.get(i), o, files[i], group, i == messages.size() - 1);
            }
        });
    }

    private static boolean isFile(TLRPC.MessageMedia media) {
        return media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null || media instanceof TLRPC.TL_messageMediaDocument && media.document != null;
    }

    /** False if the server (or the backup channel) already has the encrypted file and only its key has to travel. */
    private static boolean needsUpload(int account, MessageObject m, Options o) {
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        if (!isFile(media) || SpiderParts.isPart(media.document)) {
            return false; // a piece of a large file goes into encrypted chats only, there Telegram has it already
        }
        if (DialogObject.isEncryptedDialog(o.peer) || !SpiderMedia.isEncrypted(media)) {
            return true; // a secret chat has its own encryption; a file in the clear must not be named to the server
        }
        boolean inRelay = (media.photo != null ? SpiderMedia.relayObject(media.photo) : SpiderMedia.relayObject(media.document)) != null;
        boolean down = SpiderRelay.telegramDown(account) && o.scheduleDate == 0 && Spidergram.isEncrypted(account, o.peer);
        if (inRelay) {
            // The channel keeps files for days only: with Telegram here, the copy goes there if the file is on this phone.
            return !Spidergram.isEncrypted(account, o.peer) || o.scheduleDate != 0 || !down && localFile(account, m) != null;
        }
        return down && localFile(account, m) != null;
    }

    /** The decrypted file of a message on this phone, or null. */
    private static File localFile(int account, MessageObject m) {
        try {
            if (!TextUtils.isEmpty(m.messageOwner.attachPath)) {
                File f = new File(m.messageOwner.attachPath);
                if (f.isFile() && f.length() > 0) {
                    return f;
                }
            }
            FileLoader loader = FileLoader.getInstance(account);
            File f = loader.getPathToMessage(m.messageOwner);
            if (f != null && f.isFile() && f.length() > 0) {
                return f;
            }
            TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
            if (media != null && media.document != null) {
                for (boolean cache : new boolean[]{true, false}) {
                    f = loader.getPathToAttach(media.document, cache);
                    if (f != null && f.isFile() && f.length() > 0) {
                        return f;
                    }
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return null;
    }

    private static final int DOWNLOAD_TIMEOUT_MS = 120_000;

    /** Finds (or downloads) the files of these messages one after another, then runs done. */
    private static void fetch(int account, ArrayList<MessageObject> messages, File[] files, int index, Runnable done) {
        if (index >= messages.size()) {
            done.run();
            return;
        }
        final MessageObject m = messages.get(index);
        final TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        files[index] = localFile(account, m);
        if (files[index] != null || !isFile(media)) {
            fetch(account, messages, files, index + 1, done);
            return;
        }
        final TLRPC.PhotoSize size = media.photo == null ? null : FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.getPhotoSize());
        final String name = size != null ? FileLoader.getAttachFileName(size) : FileLoader.getAttachFileName(media.document);
        final NotificationCenter center = NotificationCenter.getInstance(account);
        final boolean[] over = new boolean[1];
        final NotificationCenter.NotificationCenterDelegate[] observer = new NotificationCenter.NotificationCenterDelegate[1];
        final Runnable[] timeout = new Runnable[1];
        final Runnable stop = () -> {
            over[0] = true;
            center.removeObserver(observer[0], NotificationCenter.fileLoaded);
            center.removeObserver(observer[0], NotificationCenter.fileLoadFailed);
            AndroidUtilities.cancelRunOnUIThread(timeout[0]);
        };
        observer[0] = (id, acc, args) -> {
            if (over[0] || args.length == 0 || !name.equals(args[0])) {
                return;
            }
            stop.run();
            files[index] = id == NotificationCenter.fileLoaded ? localFile(account, m) : null;
            if (files[index] != null) {
                fetch(account, messages, files, index + 1, done);
            } else {
                Spidergram.toast(SpiderStrings.REUPLOAD_FAILED);
            }
        };
        timeout[0] = () -> {
            if (!over[0]) {
                stop.run();
                Spidergram.toast(SpiderStrings.REUPLOAD_FAILED);
            }
        };
        center.addObserver(observer[0], NotificationCenter.fileLoaded);
        center.addObserver(observer[0], NotificationCenter.fileLoadFailed);
        AndroidUtilities.runOnUIThread(timeout[0], DOWNLOAD_TIMEOUT_MS);
        if (size != null) {
            FileLoader.getInstance(account).loadFile(ImageLocation.getForObject(size, media.photo), m, "jpg", FileLoader.PRIORITY_HIGH, 1);
        } else {
            FileLoader.getInstance(account).loadFile(media.document, m, FileLoader.PRIORITY_HIGH, 1);
        }
    }

    /** With a file: it is uploaded again (encrypted, like a new attachment). Without: its place on the server is named. */
    private static void send(int account, MessageObject m, Options o, File file, long groupId, boolean last) {
        TLRPC.Message owner = m.messageOwner;
        TLRPC.MessageMedia media = MessageObject.getMedia(owner);
        HashMap<String, String> params = new HashMap<>();
        if (!DialogObject.isEncryptedDialog(o.peer)) {
            params.put(PARAM, toParam(new Info(isSealed(m) ? sourceOf(SpiderKeys.uidOf(m.currentAccount), m.getDialogId(), m.getId()) : o.peer, header(account, m, o))));
        }
        if (groupId != 0) {
            params.put("groupId", Long.toString(groupId));
            if (last) {
                params.put("final", "1");
            }
        }
        ArrayList<TLRPC.MessageEntity> entities = owner.entities == null ? new ArrayList<>() : new ArrayList<>(owner.entities);
        String text = owner.message == null ? "" : owner.message;
        TL_iv.RichMessage rich = DialogObject.isEncryptedDialog(o.peer) ? null : SpiderRich.copy(owner.rich_message);
        SendMessagesHelper.SendMessageParams p;
        if (isFile(media)) {
            if (o.noCaption) {
                text = "";
                entities = new ArrayList<>();
            }
            if (file != null) {
                sendFile(account, m, o, file, text, entities, params);
                return;
            }
            if (media.photo != null) {
                p = SendMessagesHelper.SendMessageParams.of((TLRPC.TL_photo) media.photo, null, o.peer, o.topic, o.topic, text, entities, null, params, o.notify, o.scheduleDate, o.scheduleRepeat, 0, m, false, media.spoiler);
            } else {
                p = SendMessagesHelper.SendMessageParams.of(SpiderParts.copyOf((TLRPC.TL_document) media.document), null, SpiderParts.pathOf(m), o.peer, o.topic, o.topic, text, entities, null, params, o.notify, o.scheduleDate, o.scheduleRepeat, 0, m, null, false, media.spoiler);
            }
        } else if (media instanceof TLRPC.TL_messageMediaContact) {
            TLRPC.TL_userRequest_old2 user = new TLRPC.TL_userRequest_old2();
            user.phone = media.phone_number;
            user.first_name = media.first_name;
            user.last_name = media.last_name;
            user.id = media.user_id;
            TLRPC.RestrictionReason reason = new TLRPC.RestrictionReason();
            reason.platform = "";
            reason.reason = "";
            reason.text = media.vcard == null ? "" : media.vcard;
            user.restriction_reason.add(reason);
            p = SendMessagesHelper.SendMessageParams.of(user, o.peer, o.topic, o.topic, null, params, o.notify, o.scheduleDate, o.scheduleRepeat);
        } else if (media instanceof TLRPC.TL_messageMediaGeo || media instanceof TLRPC.TL_messageMediaVenue) {
            p = SendMessagesHelper.SendMessageParams.of(media, o.peer, o.topic, o.topic, null, params, o.notify, o.scheduleDate, o.scheduleRepeat);
        } else if ((media instanceof TLRPC.TL_messageMediaPoll || media instanceof TLRPC.TL_messageMediaToDo) && !DialogObject.isEncryptedDialog(o.peer)) {
            p = SendMessagesHelper.SendMessageParams.of((TLRPC.TL_messageMediaPoll) null, o.peer, o.topic, o.topic, null, params, o.notify, o.scheduleDate, o.scheduleRepeat);
            if (media instanceof TLRPC.TL_messageMediaPoll) {
                p.pollSendParams = SpiderBoards.again(m, o.noCaption ? "" : text, o.noCaption ? new ArrayList<>() : entities);
                p.poll = p.pollSendParams.poll;
                p.caption = p.pollSendParams.caption;
                p.entities = p.pollSendParams.entities;
                p.invert_media = true;
            } else {
                p.todo = SpiderBoards.again((TLRPC.TL_messageMediaToDo) media);
            }
        } else if (rich != null) {
            p = SendMessagesHelper.SendMessageParams.ofRichMessage(rich, o.peer, o.topic, o.topic, null, params, o.notify, o.scheduleDate, o.scheduleRepeat);
        } else {
            String words = SpiderBoards.words(media);
            if (words != null) {
                text = words; // a secret chat: no polls there
                entities = new ArrayList<>();
            } else if (owner.rich_message != null) {
                entities = new ArrayList<>();
                text = SpiderRich.words(owner.rich_message.blocks, entities);
            }
            if (TextUtils.isEmpty(text)) {
                return;
            }
            p = SendMessagesHelper.SendMessageParams.of(text, o.peer, o.topic, o.topic, null, false, entities, null, params, o.notify, o.scheduleDate, o.scheduleRepeat, null, false);
        }
        go(account, p, o);
    }

    private static void go(int account, SendMessagesHelper.SendMessageParams p, Options o) {
        p.payStars = o.payStars;
        p.monoForumPeer = o.monoForumPeer;
        p.suggestionParams = o.suggestion;
        SendMessagesHelper.getInstance(account).sendMessage(p);
    }

    /** A copy of the file is sent as if it had just been picked, with the attributes of the original. */
    private static void sendFile(int account, MessageObject m, Options o, File file, String text, ArrayList<TLRPC.MessageEntity> entities, HashMap<String, String> params) {
        final TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        try {
            final int date = ConnectionsManager.getInstance(account).getCurrentTime();
            SendMessagesHelper.SendMessageParams p;
            if (media.photo != null) {
                TLRPC.TL_photo photo = new TLRPC.TL_photo();
                photo.date = date;
                photo.file_reference = new byte[0];
                for (TLRPC.PhotoSize s : media.photo.sizes) {
                    if (s instanceof TLRPC.TL_photoStrippedSize && s.bytes != null) {
                        photo.sizes.add(stripped(s));
                        break;
                    }
                }
                File copy = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), "spider_" + Utilities.random.nextLong() + ".jpg");
                copy(file, copy);
                TLRPC.PhotoSize size = ImageLoader.fileToSize(copy.getAbsolutePath(), true); // moves it where the upload looks for it
                if (size == null) {
                    throw new java.io.IOException("photo");
                }
                photo.sizes.add(size);
                UserConfig.getInstance(account).saveConfig(false);
                p = SendMessagesHelper.SendMessageParams.of(photo, null, o.peer, o.topic, o.topic, text, entities, null, params, o.notify, o.scheduleDate, o.scheduleRepeat, 0, null, false, media.spoiler);
            } else {
                TLRPC.Document old = media.document;
                String name = FileLoader.getAttachFileName(old);
                int dot = name.lastIndexOf('.');
                File copy = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), "spider_" + Utilities.random.nextLong() + (dot >= 0 ? name.substring(dot) : ""));
                TLRPC.TL_document doc = new TLRPC.TL_document();
                doc.date = date;
                doc.file_reference = new byte[0];
                doc.mime_type = old.mime_type;
                doc.attributes = SpiderMedia.copyAttributes(old.attributes);
                if (DialogObject.isEncryptedDialog(o.peer) || !SpiderStickers.copy(old, file, copy, doc, Spidergram.isEncrypted(account, o.peer, o.topic == null ? 0 : o.topic.getId()))) {
                    copy(file, copy);
                    doc.size = copy.length();
                }
                for (TLRPC.PhotoSize s : old.thumbs) {
                    if (s instanceof TLRPC.TL_photoStrippedSize && s.bytes != null) {
                        doc.thumbs.add(stripped(s));
                        doc.flags |= 1;
                        break;
                    }
                }
                p = SendMessagesHelper.SendMessageParams.of(doc, null, copy.getAbsolutePath(), o.peer, o.topic, o.topic, text, entities, null, params, o.notify, o.scheduleDate, o.scheduleRepeat, 0, null, null, false, media.spoiler);
            }
            go(account, p, o);
        } catch (Throwable e) {
            FileLog.e(e);
            Spidergram.toast(SpiderStrings.REUPLOAD_FAILED);
        }
    }

    private static TLRPC.TL_photoStrippedSize stripped(TLRPC.PhotoSize s) {
        TLRPC.TL_photoStrippedSize out = new TLRPC.TL_photoStrippedSize();
        out.type = s.type;
        out.bytes = s.bytes;
        out.w = s.w;
        out.h = s.h;
        out.location = s.location;
        return out;
    }

    private static void copy(File from, File to) throws java.io.IOException {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
    }

    // ---- quotes of encrypted messages in other chats ------------------------------------------------

    /**
     * Spidergram.beforeWire: an ordinary (not encrypted) message answers an encrypted one, maybe in
     * another chat. The quoted words would leave the phone in the clear, so they are left out.
     */
    static boolean quotesSealed(int account, long dialogId, TLRPC.InputReplyTo replyTo) {
        if (!(replyTo instanceof TLRPC.TL_inputReplyToMessage) || (replyTo.flags & (4 | 8 | 16 | 64)) == 0 && replyTo.quote_rich == null && replyTo.poll_option == null) {
            return false;
        }
        long from = dialogId;
        if ((replyTo.flags & 2) != 0 && replyTo.reply_to_peer_id != null) {
            from = DialogObject.getPeerDialogId(replyTo.reply_to_peer_id);
        }
        return SpiderMarks.isEncrypted(account, from, replyTo.reply_to_msg_id);
    }

    /**
     * What an answer to a message of another chat says about that message, for phones that get it
     * through the backup channel (Telegram adds this by itself to what it delivers).
     */
    static SpiderExtras.ReplyFrom replyFrom(int account, long dialogId, TLRPC.MessageReplyHeader header, MessageObject target) {
        if (header == null || header.reply_to_peer_id == null || target == null || target.messageOwner == null || target.getDialogId() == dialogId) {
            return null;
        }
        SpiderExtras.ReplyFrom r = new SpiderExtras.ReplyFrom();
        Source source = sourceOf(account, target.getFromChatId(), "");
        r.fromId = source.id;
        r.fromName = source.name;
        r.date = target.messageOwner.date;
        TLRPC.Chat chat = target.getDialogId() < 0 ? MessagesController.getInstance(account).getChat(-target.getDialogId()) : null;
        if (ChatObject.isChannel(chat) && target.getId() > 0) {
            r.chatId = target.getDialogId();
            r.messageId = target.getId();
        }
        return r;
    }
}
