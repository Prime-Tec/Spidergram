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
        SpiderOpenly.onNewMessage(message);
        if (batch != null && message != null) {
            batch.made(message.id);
        }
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

    /** SendMessagesHelper: a message that the server is asked to forward. */
    public static void onForwarding(TLRPC.Message message) {
        SpiderOpenly.onNewMessage(message);
        if (batch != null && message != null) {
            batch.made(message.id);
        }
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
        /** The chat it goes to is encrypted, or waits to be: everything is sent from here. */
        boolean sealed;
        /** The messages of this forward go one after another, or null. */
        Batch batch;
    }

    /** UI thread: the forward whose message is being made right now. */
    private static Batch batch;

    /**
     * A forward in which some messages go readable (the user agreed) and others encrypted. Each part goes when
     * Telegram has the one before it, so their order stays; if one fails, the rest is not sent.
     */
    private static final class Batch implements NotificationCenter.NotificationCenterDelegate {
        final int account;
        final Options options;
        final int videoTimestamp;
        final java.util.ArrayDeque<ArrayList<MessageObject>> parts = new java.util.ArrayDeque<>();
        /** Local numbers of the messages that Telegram does not have yet. */
        final java.util.HashSet<Integer> waiting = new java.util.HashSet<>();
        boolean allMade;
        boolean over;

        Batch(int account, Options options, int videoTimestamp) {
            this.account = account;
            this.options = options;
            this.videoTimestamp = videoTimestamp;
        }

        void start() {
            NotificationCenter center = NotificationCenter.getInstance(account);
            center.addObserver(this, NotificationCenter.messageReceivedByServer);
            center.addObserver(this, NotificationCenter.messageSendError);
            next();
        }

        private void next() {
            ArrayList<MessageObject> part = parts.poll();
            if (part == null) {
                end();
                return;
            }
            allMade = false;
            if (canSeal(account, part.get(0))) {
                sendAll(account, part, options);
                return;
            }
            SpiderOpenly.build(options.peer, () -> during(() -> plain(account, part, options, videoTimestamp)));
            made();
        }

        /** Runs something that makes messages of this forward. */
        void during(Runnable send) {
            Batch before = batch;
            batch = this;
            try {
                send.run();
            } finally {
                batch = before;
            }
        }

        void made(int localId) {
            waiting.add(localId);
        }

        /** All messages of this part are made and on their way. */
        void made() {
            allMade = true;
            if (waiting.isEmpty()) {
                fail(); // it was refused before it became a message
            }
        }

        void fail() {
            if (over) {
                return;
            }
            if (!parts.isEmpty()) {
                Spidergram.toast(SpiderStrings.FORWARD_STOPPED);
            }
            end();
        }

        private void end() {
            over = true;
            NotificationCenter center = NotificationCenter.getInstance(account);
            center.removeObserver(this, NotificationCenter.messageReceivedByServer);
            center.removeObserver(this, NotificationCenter.messageSendError);
        }

        @Override
        public void didReceivedNotification(int id, int account, Object... args) {
            if (over || args.length == 0 || !(args[0] instanceof Integer) || !waiting.remove((Integer) args[0])) {
                return;
            }
            if (id == NotificationCenter.messageSendError) {
                fail();
            } else if (allMade && waiting.isEmpty()) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (!over) {
                        next();
                    }
                });
            }
        }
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
        if (messages == null || !SpiderGuard.needed() || SpiderOpenly.isBuilding(peer)) {
            return null; // the last: the user agreed that these go readable
        }
        try {
            long topicId = topic == null ? 0 : topic.getId();
            messages = SpiderParts.toForward(account, messages, Spidergram.isEncrypted(account, peer, topicId));
            if (messages.isEmpty()) {
                return 0;
            }
            // The server's copy of an ordinary message would be readable in an encrypted chat, so there everything goes from here.
            final boolean sealed = Spidergram.isEncrypted(account, peer, topicId) || SpiderGuard.waits(account, peer, topicId);
            boolean any = false;
            int open = 0;
            for (MessageObject m : messages) {
                any |= takes(m, sealed);
                open += sealed && !canSeal(account, m) ? 1 : 0;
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
            o.sealed = sealed;
            if (peer < 0) {
                TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-peer);
                for (MessageObject m : messages) {
                    int refused = takes(m, sealed) ? SendMessagesHelper.canSendMessageToChat(chat, m) : 0;
                    if (refused != 0) {
                        return refused;
                    }
                }
            }
            if (open > 0) {
                if (!Spidergram.isEncrypted(account, peer, topicId)) {
                    Spidergram.notifyBlocked("no_key"); // the key comes first, then the question
                    return 0;
                }
                final ArrayList<MessageObject> all = messages;
                SpiderOpenly.ask(account, "media", SpiderStrings.openlyForward(open, messages.size()), () -> {
                    final Batch parts = new Batch(account, o, videoTimestamp);
                    o.batch = parts;
                    split(account, all, parts);
                    ArrayList<TLRPC.User> authors = strangers(account, all, o);
                    if (authors.isEmpty()) {
                        parts.start();
                    } else {
                        askAbout(account, authors, parts::start);
                    }
                }, null);
                return 0;
            }
            final ArrayList<TLRPC.User> strangers = strangers(account, messages, o);
            if (strangers.isEmpty()) {
                return dispatch(account, messages, o, videoTimestamp);
            }
            int result = 0;
            TLRPC.Chat chat = peer < 0 ? MessagesController.getInstance(account).getChat(-peer) : null;
            for (MessageObject m : messages) { // what dispatch would answer, for it comes later
                result = Math.max(result, chat == null || takes(m, sealed) ? 0 : SendMessagesHelper.canSendMessageToChat(chat, m));
            }
            final ArrayList<MessageObject> all = messages;
            askAbout(account, strangers, () -> {
                try {
                    dispatch(account, all, o, videoTimestamp);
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

    /** The messages of an album (at least one) that starts at i. */
    private static ArrayList<MessageObject> albumAt(ArrayList<MessageObject> messages, int i, java.util.function.Predicate<MessageObject> same) {
        MessageObject first = messages.get(i);
        ArrayList<MessageObject> album = new ArrayList<>();
        album.add(first);
        while (first.getGroupId() != 0 && i + album.size() < messages.size() && messages.get(i + album.size()).getGroupId() == first.getGroupId()
                && same.test(messages.get(i + album.size()))) {
            album.add(messages.get(i + album.size()));
        }
        return album;
    }

    /** Parts of a forward in which some messages have no encrypted form: runs of those, and what is encrypted, message by message. */
    private static void split(int account, ArrayList<MessageObject> messages, Batch batch) {
        ArrayList<MessageObject> run = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            if (!canSeal(account, messages.get(i))) {
                run.add(messages.get(i));
                continue;
            }
            if (!run.isEmpty()) {
                batch.parts.add(run);
                run = new ArrayList<>();
            }
            ArrayList<MessageObject> album = albumAt(messages, i, m -> canSeal(account, m));
            batch.parts.add(album);
            i += album.size() - 1;
        }
        if (!run.isEmpty()) {
            batch.parts.add(run);
        }
    }

    /** Everything in its order: what is sent from here by {@link #sendAll}, the runs between them by the server. */
    private static int dispatch(int account, ArrayList<MessageObject> messages, Options o, int videoTimestamp) {
        if (o.sealed) {
            // All files are looked for first: a text must not get ahead of a photo that is still being downloaded.
            final ArrayList<ArrayList<MessageObject>> albums = new ArrayList<>();
            for (int i = 0; i < messages.size(); i++) {
                ArrayList<MessageObject> album = albumAt(messages, i, m -> true);
                albums.add(album);
                i += album.size() - 1;
            }
            sendInTurn(account, albums, 0, o);
            return 0;
        }
        int result = 0;
        ArrayList<MessageObject> run = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            MessageObject m = messages.get(i);
            if (!takes(m, false)) {
                run.add(m);
                continue;
            }
            if (!run.isEmpty()) {
                result = Math.max(result, plain(account, run, o, videoTimestamp));
                run = new ArrayList<>();
            }
            ArrayList<MessageObject> album = albumAt(messages, i, other -> takes(other, false));
            i += album.size() - 1;
            sendAll(account, album, o);
        }
        return run.isEmpty() ? result : Math.max(result, plain(account, run, o, videoTimestamp));
    }

    private static void sendInTurn(int account, ArrayList<ArrayList<MessageObject>> albums, int index, Options o) {
        if (index < albums.size()) {
            sendAll(account, albums.get(index), o, () -> sendInTurn(account, albums, index + 1, o));
        }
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
    private static ArrayList<TLRPC.User> strangers(int account, ArrayList<MessageObject> messages, Options o) {
        ArrayList<TLRPC.User> out = new ArrayList<>();
        if (o.noAuthor || DialogObject.isEncryptedDialog(o.peer) || SpiderRelay.telegramDown(account)) {
            return out;
        }
        MessagesController controller = MessagesController.getInstance(account);
        long myId = UserConfig.getInstance(account).getClientUserId();
        for (MessageObject m : messages) {
            long id = takes(m, o.sealed) ? authorOf(m) : 0;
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

    /** True if this message is sent on from here: an encrypted one always, any other if its new chat is encrypted. */
    private static boolean takes(MessageObject m, boolean sealed) {
        return sealed || isSealed(m);
    }

    /** False for what has no encrypted form (a game, a live location, a dice, a quiz whose answer is not known here...). */
    private static boolean canSeal(int account, MessageObject m) {
        if (isSealed(m)) {
            return true;
        }
        if (m == null || m.messageOwner == null || m.messageOwner.action != null || m.getId() == 0) {
            return false;
        }
        if (m.messageOwner.rich_message != null) {
            return !m.messageOwner.rich_message.part && SpiderRich.fits(m.messageOwner.rich_message);
        }
        TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty || media instanceof TLRPC.TL_messageMediaWebPage) {
            return !TextUtils.isEmpty(m.messageOwner.message);
        }
        if (media instanceof TLRPC.TL_messageMediaGeo || media instanceof TLRPC.TL_messageMediaVenue || media instanceof TLRPC.TL_messageMediaContact
                || media instanceof TLRPC.TL_messageMediaToDo) {
            return true;
        }
        if (media instanceof TLRPC.TL_messageMediaPoll) {
            return SpiderBoards.canPack((TLRPC.TL_messageMediaPoll) media);
        }
        return isFile(media) && media.ttl_seconds == 0;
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
            SpiderExtras.Forward before = f.fromId == 0 && m.isForwarded() ? headerOf(m) : null;
            if (before != null && before.fromId < 0) {
                // A channel nobody here has met: its number and public name go on as they came.
                f.fromId = before.fromId;
                f.channelPost = before.channelPost;
                f.username = before.username;
            }
            Source source = sourceOf(account, f.fromId, f.fromName);
            f.fromId = source.id;
            f.fromName = source.name;
            String username = publicName(account, f.fromId);
            if (!username.isEmpty()) {
                f.username = username;
            }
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

    private static String publicName(int account, long id) {
        MessagesController controller = MessagesController.getInstance(account);
        String name = id > 0 ? UserObject.getPublicUsername(controller.getUser(id)) : id < 0 ? ChatObject.getPublicUsername(controller.getChat(-id)) : null;
        return SpiderExtras.isUsername(name) ? name : "";
    }

    // ---- «Переслано от ...»: a tap on it -----------------------------------------------------------------

    /** The header as it came inside the encryption (the message shows less if nobody here has met the author), or null. */
    private static SpiderExtras.Forward headerOf(MessageObject m) {
        try {
            if (!isSealed(m)) {
                return null;
            }
            SpiderArchiveCodec.Record r = SpiderArchive.getByDialogMsg(SpiderKeys.uidOf(m.currentAccount), m.getDialogId(), m.getId());
            if (r == null || r.body == null) {
                return null;
            }
            if (r.isMedia()) {
                SpiderMedia.Descriptor d = SpiderMedia.Descriptor.unpack(r.body);
                return d == null || d.extras == null ? null : d.extras.forward;
            }
            Spidergram.Body b = Spidergram.Body.unpack(r.body);
            return b == null || b.extras == null ? null : b.extras.forward;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    /**
     * ChatActivity: a tap on a name without a link. False if there is nothing to open. Somebody unknown here is looked
     * up by the public name, now and not before; only if the name still belongs to the same number, open runs, else hint.
     */
    public static boolean openSource(MessageObject m, Utilities.Callback2<Long, Integer> open, Runnable hint) {
        final SpiderExtras.Forward f = headerOf(m);
        if (f == null || f.fromId == 0) {
            return false;
        }
        if (isHere(m.currentAccount, f.fromId, f.username.isEmpty())) {
            open.run(f.fromId, f.channelPost);
            return true;
        }
        if (f.username.isEmpty()) {
            return false;
        }
        MessagesController.getInstance(m.currentAccount).getUserNameResolver().resolve(f.username, id -> {
            if (sameSource(f, id)) {
                open.run(f.fromId, f.channelPost);
            } else {
                hint.run();
            }
        });
        return true;
    }

    /** The public name may have gone to somebody else since. */
    static boolean sameSource(SpiderExtras.Forward f, Long found) {
        return found != null && f.fromId != 0 && found == f.fromId;
    }

    /** Known on this phone, in memory or in the database. */
    private static boolean isHere(int account, long id, boolean evenPartly) {
        MessagesController controller = MessagesController.getInstance(account);
        if (id > 0) {
            TLRPC.User user = controller.getUser(id);
            if (user == null) {
                user = org.telegram.messenger.MessagesStorage.getInstance(account).getUserSync(id);
                if (user != null) {
                    controller.putUser(user, true);
                }
            }
            return user != null && (evenPartly || !user.min);
        }
        TLRPC.Chat chat = controller.getChat(-id);
        if (chat == null) {
            chat = org.telegram.messenger.MessagesStorage.getInstance(account).getChatSync(-id);
            if (chat != null) {
                controller.putChat(chat, true);
            }
        }
        return chat != null && (evenPartly || !chat.min);
    }

    /** One message, or the messages of one album. */
    private static void sendAll(int account, ArrayList<MessageObject> messages, Options o) {
        sendAll(account, messages, o, null);
    }

    /** then = what follows once these are on their way (not if their files are not to be had). */
    private static void sendAll(int account, ArrayList<MessageObject> messages, Options o, Runnable then) {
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
            sent(o, then);
            return;
        }
        File[] files = new File[messages.size()];
        final long group = groupId;
        fetch(account, messages, files, 0, () -> {
            for (int i = 0; i < messages.size(); i++) {
                send(account, messages.get(i), o, files[i], group, i == messages.size() - 1);
            }
            sent(o, then);
        }, () -> {
            Spidergram.toast(SpiderStrings.REUPLOAD_FAILED);
            if (o.batch != null) {
                o.batch.fail();
            } else if (then != null) {
                then.run(); // the others are not to blame
            }
        });
    }

    private static void sent(Options o, Runnable then) {
        if (o.batch != null) {
            o.batch.made();
        }
        if (then != null) {
            then.run();
        }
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

    /** Without any progress for so long, a download is given up. */
    private static final int DOWNLOAD_TIMEOUT_MS = 120_000;

    /** Finds (or downloads) the files of these messages one after another, then runs done; failed if one is not to be had. */
    private static void fetch(int account, ArrayList<MessageObject> messages, File[] files, int index, Runnable done, Runnable failed) {
        if (index >= messages.size()) {
            done.run();
            return;
        }
        final MessageObject m = messages.get(index);
        final TLRPC.MessageMedia media = MessageObject.getMedia(m.messageOwner);
        files[index] = localFile(account, m);
        if (files[index] != null || !isFile(media)) {
            fetch(account, messages, files, index + 1, done, failed);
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
            center.removeObserver(observer[0], NotificationCenter.fileLoadProgressChanged);
            AndroidUtilities.cancelRunOnUIThread(timeout[0]);
        };
        observer[0] = (id, acc, args) -> {
            if (over[0] || args.length == 0 || !name.equals(args[0])) {
                return;
            }
            if (id == NotificationCenter.fileLoadProgressChanged) {
                AndroidUtilities.cancelRunOnUIThread(timeout[0]);
                AndroidUtilities.runOnUIThread(timeout[0], DOWNLOAD_TIMEOUT_MS);
                return;
            }
            stop.run();
            files[index] = id == NotificationCenter.fileLoaded ? localFile(account, m) : null;
            if (files[index] != null) {
                fetch(account, messages, files, index + 1, done, failed);
            } else {
                failed.run();
            }
        };
        timeout[0] = () -> {
            if (!over[0]) {
                stop.run();
                failed.run();
            }
        };
        center.addObserver(observer[0], NotificationCenter.fileLoaded);
        center.addObserver(observer[0], NotificationCenter.fileLoadFailed);
        center.addObserver(observer[0], NotificationCenter.fileLoadProgressChanged);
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
        if (o.batch != null) {
            o.batch.during(() -> SendMessagesHelper.getInstance(account).sendMessage(p));
        } else {
            SendMessagesHelper.getInstance(account).sendMessage(p);
        }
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
