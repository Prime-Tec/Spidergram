/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.SecretChatHelper;
import org.telegram.messenger.SendMessageChatArguments;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.support.LongSparseIntArray;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Ghost mode: others are not told what the app would tell them by itself: that messages, voice messages
 * and stories have been seen, that the app is open, that something is being typed. One switch for the
 * whole phone; single chats can be left out.
 *
 * On this phone nothing changes: what was read stays read. What Telegram has not been told is remembered
 * here, because it goes on counting those messages as unread and says so again and again. It is told for
 * real once the person answers there (this can be switched off), asks for it in the chat's menu, or opens
 * the chat without the ghost. Reads that nobody can see (channels, bots, big groups) go out as usual, so
 * that the other devices of this person stay right.
 *
 * Everything leaves through one gate, {@link #answer}: a request that would tell is answered on the phone.
 */
public final class SpiderGhost {

    public static final int READ = 1;
    public static final int ONLINE = 2;
    public static final int TYPING = 4;
    public static final int STORIES = 8;
    static final int ALL = READ | ONLINE | TYPING | STORIES;

    private static final String FILE = "spider_ghost";
    /** Voice messages and mentions remembered for one chat; the oldest ones are forgotten (and never told). */
    private static final int MAX_CONTENTS = 300;
    private static final int IDS_AT_ONCE = 100;
    /** After something that shows this person online. */
    private static final int HIDE_AGAIN_MS = 150;
    private static final int TELL_ONCE_MS = 10000;

    private static final Object lock = new Object();
    private static volatile boolean loaded;
    private static volatile boolean on;
    private static volatile int parts = ALL;
    private static volatile boolean tellOnAnswer = true;
    private static volatile boolean unnoticed;
    /** Chats where nothing is hidden: "ownerUid:dialogId". Replaced as a whole. */
    private static volatile Set<String> open = Collections.emptySet();

    /** Read here, not told: "ownerUid:dialogId:topicId" (topic 0: the chat itself). */
    private static final HashMap<String, Mark> marks = new HashMap<>();
    /** Listened to or seen (mentions) here, not told: "ownerUid:dialogId" -> message id -> what it is. */
    private static final HashMap<String, LinkedHashMap<Integer, Content>> contents = new HashMap<>();
    /** Voice messages of secret chats: "ownerUid:dialogId" -> random ids. */
    private static final HashMap<String, ArrayList<Long>> secrets = new HashMap<>();
    /** Stories seen here, not told: "ownerUid:dialogId" -> the newest one. */
    private static final HashMap<String, Integer> stories = new HashMap<>();
    private static volatile boolean anything;

    /** What was read before an answer is no secret any more: "ownerUid:dialogId:topicId" -> message id (or date). */
    private static final Map<String, Integer> answered = Collections.synchronizedMap(new LinkedHashMap<String, Integer>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
            return size() > 200;
        }
    });
    /** Requests that tell on purpose. */
    private static final Map<TLObject, Boolean> passes = Collections.synchronizedMap(new WeakHashMap<>());
    /** Messages that this phone has put off itself, to be sent unnoticed: "dialogId:date". */
    private static final Map<String, Boolean> later = Collections.synchronizedMap(new LinkedHashMap<String, Boolean>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 200;
        }
    });

    private static final class Mark {
        /** Read up to this message; in a secret chat up to this date. */
        int max;
        /** All mentions up to this message have been seen. */
        int mentions;
        long toldAt;
    }

    private static final class Content {
        final long topicId;
        final boolean mention;

        Content(long topicId, boolean mention) {
            this.topicId = topicId;
            this.mention = mention;
        }
    }

    private SpiderGhost() {
    }

    // ---- settings -------------------------------------------------------------------------------

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    private static void load() {
        if (loaded) {
            return;
        }
        synchronized (lock) {
            if (loaded) {
                return;
            }
            try {
                SharedPreferences p = prefs();
                on = p.getBoolean("on", false);
                parts = p.getInt("parts", ALL);
                tellOnAnswer = p.getBoolean("answer", true);
                unnoticed = p.getBoolean("later", false);
                open = Collections.unmodifiableSet(new HashSet<>(p.getStringSet("open", Collections.emptySet())));
                read(p.getString("held", null));
            } catch (Throwable e) {
                FileLog.e(e);
            }
            loaded = true;
        }
    }

    public static boolean isOn() {
        load();
        return on;
    }

    public static void setOn(boolean value) {
        load();
        if (on != value) {
            on = value;
            prefs().edit().putBoolean("on", value).apply();
            SpiderGhostDrawable.changed();
        }
    }

    /** What the ghost hides while it is on. */
    static int parts() {
        load();
        return parts;
    }

    static void setPart(int part, boolean hidden) {
        load();
        parts = hidden ? parts | part : parts & ~part;
        prefs().edit().putInt("parts", parts).apply();
    }

    static boolean tellsOnAnswer() {
        load();
        return tellOnAnswer;
    }

    static void setTellsOnAnswer(boolean value) {
        load();
        tellOnAnswer = value;
        prefs().edit().putBoolean("answer", value).apply();
    }

    static boolean isUnnoticed() {
        load();
        return unnoticed;
    }

    static void setUnnoticed(boolean value) {
        load();
        unnoticed = value;
        prefs().edit().putBoolean("later", value).apply();
    }

    /** Whether this chat is left out: its people see everything. */
    static boolean isOpen(int account, long dialogId) {
        load();
        return !open.isEmpty() && open.contains(SpiderKeys.chatKey(SpiderKeys.uidOf(account), withoutSecret(account, dialogId)));
    }

    /** A secret chat goes with the ordinary one with the same person. */
    private static long withoutSecret(int account, long dialogId) {
        if (DialogObject.isEncryptedDialog(dialogId)) {
            TLRPC.EncryptedChat chat = MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
            return chat == null ? dialogId : chat.user_id;
        }
        return dialogId;
    }

    static void setOpen(int account, long dialogId, boolean value) {
        load();
        dialogId = withoutSecret(account, dialogId);
        long uid = SpiderKeys.uidOf(account);
        if (uid == 0 || dialogId == 0) {
            return;
        }
        synchronized (lock) {
            HashSet<String> next = new HashSet<>(open);
            if (!(value ? next.add(SpiderKeys.chatKey(uid, dialogId)) : next.remove(SpiderKeys.chatKey(uid, dialogId)))) {
                return;
            }
            open = Collections.unmodifiableSet(next);
            prefs().edit().putStringSet("open", next).apply();
        }
    }

    static ArrayList<Long> openChats(int account) {
        load();
        ArrayList<Long> out = new ArrayList<>();
        String prefix = SpiderKeys.uidOf(account) + ":";
        for (String k : open) {
            if (k.startsWith(prefix)) {
                try {
                    out.add(Long.parseLong(k.substring(prefix.length())));
                } catch (NumberFormatException e) {
                    FileLog.e(e);
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    /** Whether the people of this chat are not told this. */
    static boolean hides(int part, int account, long dialogId) {
        load();
        return on && (parts & part) != 0 && !isOpen(account, dialogId);
    }

    /** Telegram shows «online» to everybody or to nobody, so chats that are left out do not matter here. */
    public static boolean hidesOnline() {
        load();
        return on && (parts & ONLINE) != 0;
    }

    /** MessagesController.sendTyping, Telegram's and the backup channel's. */
    public static boolean hidesTyping(int account, long dialogId) {
        return hides(TYPING, account, dialogId);
    }

    /** The backup channel's read marks and listened voice messages. */
    static boolean hidesReading(int account, long dialogId) {
        return hides(READ, account, dialogId);
    }

    /** MessagesController: whether a read mark of this chat is only noted here (then there is nothing to wait for). */
    public static boolean holdsReads(int account, long dialogId) {
        return hides(READ, account, dialogId) && isSeen(account, dialogId);
    }

    /** Whether it makes a difference in this chat that it is left out. */
    static boolean canHideIn(int account, long dialogId) {
        load();
        if (!on || (parts & (READ | TYPING | STORIES)) == 0 || dialogId == SpiderKeys.uidOf(account)) {
            return false;
        }
        if (dialogId < 0) {
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
            return chat != null && !ChatObject.isChannelAndNotMegaGroup(chat);
        }
        return isSeen(account, dialogId);
    }

    /** Whether anybody can learn that this chat was read: nobody can in channels, from bots, in big groups. */
    private static boolean isSeen(int account, long dialogId) {
        if (dialogId == 0 || DialogObject.isEncryptedDialog(dialogId)) {
            return true;
        }
        MessagesController c = MessagesController.getInstance(account);
        if (dialogId > 0) {
            if (dialogId == SpiderKeys.uidOf(account) || UserObject.isService(dialogId) || UserObject.isReplyUser(dialogId)) {
                return false;
            }
            TLRPC.User user = c.getUser(dialogId);
            return user == null || !user.bot;
        }
        TLRPC.Chat chat = c.getChat(-dialogId);
        if (chat == null || ChatObject.isMonoForum(chat)) {
            return true;
        }
        if (ChatObject.isChannelAndNotMegaGroup(chat)) {
            return false;
        }
        int members = chat.participants_count;
        if (members <= 0) {
            TLRPC.ChatFull full = c.getChatFull(-dialogId);
            members = full == null ? 0 : full.participants_count;
        }
        // Who has read a message is shown in groups up to this size; twice that, in case people leave.
        return members <= 0 || members <= 2 * c.config.chatReadMarkSizeThreshold.get();
    }

    // ---- the gate -------------------------------------------------------------------------------

    /** This request tells on purpose: the gate lets it out. */
    public static <T extends TLObject> T let(T request) {
        passes.put(request, true);
        return request;
    }

    /** For a request that does not say itself which chat it is about: false if it must not go. */
    public static boolean mayTell(int account, long dialogId, TLObject request) {
        if (holdsReads(account, dialogId)) {
            return false;
        }
        let(request);
        return true;
    }

    private static TLObject yes() {
        return new TLRPC.TL_boolTrue();
    }

    /** An answer that changes nothing: no state came with it. */
    private static TLObject nothingAffected() {
        TLRPC.TL_messages_affectedMessages r = new TLRPC.TL_messages_affectedMessages();
        r.pts = -1;
        r.pts_count = 0;
        return r;
    }

    private static long dialogOf(int account, TLRPC.InputPeer peer) {
        return peer instanceof TLRPC.TL_inputPeerSelf ? SpiderKeys.uidOf(account) : DialogObject.getPeerDialogId(peer);
    }

    /** {@link Spidergram#localAnswer}: the answer to a request that would tell too much, or null if it may go. */
    static TLObject answer(int account, TLObject request) {
        load();
        if (!on || passes.containsKey(request)) {
            return null;
        }
        putOffAgain(account, request);
        if (request instanceof TLRPC.TL_messages_readHistory) {
            TLRPC.TL_messages_readHistory r = (TLRPC.TL_messages_readHistory) request;
            return holdRead(account, dialogOf(account, r.peer), 0, r.max_id) ? nothingAffected() : null;
        } else if (request instanceof TLRPC.TL_channels_readHistory) {
            TLRPC.TL_channels_readHistory r = (TLRPC.TL_channels_readHistory) request;
            return holdRead(account, r.channel == null ? 0 : -r.channel.channel_id, 0, r.max_id) ? yes() : null;
        } else if (request instanceof TLRPC.TL_messages_readDiscussion) {
            TLRPC.TL_messages_readDiscussion r = (TLRPC.TL_messages_readDiscussion) request;
            return holdRead(account, dialogOf(account, r.peer), r.msg_id, r.read_max_id) ? yes() : null;
        } else if (request instanceof TLRPC.TL_messages_readSavedHistory) {
            TLRPC.TL_messages_readSavedHistory r = (TLRPC.TL_messages_readSavedHistory) request;
            return holdRead(account, dialogOf(account, r.parent_peer), dialogOf(account, r.peer), r.max_id) ? yes() : null;
        } else if (request instanceof TLRPC.TL_messages_readEncryptedHistory) {
            TLRPC.TL_messages_readEncryptedHistory r = (TLRPC.TL_messages_readEncryptedHistory) request;
            return holdRead(account, r.peer == null ? 0 : DialogObject.makeEncryptedDialogId(r.peer.chat_id), 0, r.max_date) ? yes() : null;
        } else if (request instanceof TLRPC.TL_messages_readMessageContents) {
            // It does not say which chat it is about: whoever sends it asks holdContent or mayTell before.
            return (parts & READ) != 0 ? nothingAffected() : null;
        } else if (request instanceof TLRPC.TL_channels_readMessageContents) {
            return (parts & READ) != 0 ? yes() : null;
        } else if (request instanceof TLRPC.TL_messages_readMentions) {
            TLRPC.TL_messages_readMentions r = (TLRPC.TL_messages_readMentions) request;
            return holdMentions(account, dialogOf(account, r.peer), r.top_msg_id) ? yes() : null;
        } else if (request instanceof TLRPC.TL_messages_setTyping) {
            TLRPC.TL_messages_setTyping r = (TLRPC.TL_messages_setTyping) request;
            boolean works = r.action instanceof TLRPC.TL_speakingInGroupCallAction || r.action instanceof TLRPC.TL_sendMessageStopDraftAction;
            return !works && hides(TYPING, account, dialogOf(account, r.peer)) ? yes() : null;
        } else if (request instanceof TLRPC.TL_messages_setEncryptedTyping) {
            TLRPC.TL_messages_setEncryptedTyping r = (TLRPC.TL_messages_setEncryptedTyping) request;
            return hides(TYPING, account, r.peer == null ? 0 : DialogObject.makeEncryptedDialogId(r.peer.chat_id)) ? yes() : null;
        } else if (request instanceof TL_account.updateStatus) {
            return !((TL_account.updateStatus) request).offline && hidesOnline() ? yes() : null;
        } else if (request instanceof TL_stories.TL_stories_readStories) {
            TL_stories.TL_stories_readStories r = (TL_stories.TL_stories_readStories) request;
            return holdStory(account, dialogOf(account, r.peer), r.max_id) ? yes() : null;
        } else if (request instanceof TL_stories.TL_stories_incrementStoryViews) {
            return holdStory(account, dialogOf(account, ((TL_stories.TL_stories_incrementStoryViews) request).peer), 0) ? yes() : null;
        } else if (request instanceof TLRPC.TL_messages_reportReadMetrics) {
            return (parts & READ) != 0 ? yes() : null; // how long which post was looked at
        }
        return null;
    }

    private static String key(int account, long dialogId, long topicId) {
        return SpiderKeys.uidOf(account) + ":" + dialogId + ":" + topicId;
    }

    /** An answer shows that everything before it was read, in its topic if the chat has topics. */
    private static String answeredKey(int account, long dialogId, long topicId) {
        return key(account, dialogId, hasParts(account, dialogId) ? topicId : 0);
    }

    /** Topics, or the people who write to a channel: each has its own read mark. */
    private static boolean hasParts(int account, long dialogId) {
        if (dialogId > 0) {
            return UserObject.isBotForum(account, dialogId);
        }
        return Spidergram.isForum(account, dialogId) || ChatObject.isMonoForum(account, dialogId);
    }

    /** True if this read is kept back; it is remembered then. max: a message id, or a date in a secret chat. */
    private static boolean holdRead(int account, long dialogId, long topicId, int max) {
        if (!holdsReads(account, dialogId)) {
            return false;
        }
        Integer told = answered.get(answeredKey(account, dialogId, topicId));
        if (told != null && max <= told) {
            return false;
        }
        if (dialogId != 0 && max > 0) {
            synchronized (lock) {
                Mark m = markOf(key(account, dialogId, topicId));
                if (max > m.max) {
                    m.max = max;
                    m.toldAt = 0;
                    save();
                }
            }
        }
        return true;
    }

    private static boolean holdMentions(int account, long dialogId, long topicId) {
        if (!holdsReads(account, dialogId)) {
            return false;
        }
        int top = topMessage(account, dialogId);
        if (dialogId != 0 && top > 0) {
            synchronized (lock) {
                Mark m = markOf(key(account, dialogId, topicId));
                m.mentions = Math.max(m.mentions, top);
                save();
            }
        }
        return true;
    }

    private static boolean holdStory(int account, long dialogId, int max) {
        if (!hides(STORIES, account, dialogId)) {
            return false;
        }
        if (dialogId != 0 && max > 0) {
            synchronized (lock) {
                String k = SpiderKeys.chatKey(SpiderKeys.uidOf(account), dialogId);
                Integer before = stories.get(k);
                if (before == null || before < max) {
                    stories.put(k, max);
                    save();
                }
            }
        }
        return true;
    }

    /**
     * MessagesController: a voice message was listened to, or a mention seen. True if nobody is to know; it is
     * remembered then. A negative id is a message of the backup channel.
     */
    public static boolean holdContent(int account, long dialogId, long topicId, int messageId, boolean mention) {
        if (!holdsReads(account, dialogId)) {
            return false;
        }
        synchronized (lock) {
            String k = SpiderKeys.chatKey(SpiderKeys.uidOf(account), dialogId);
            LinkedHashMap<Integer, Content> of = contents.get(k);
            if (of == null) {
                contents.put(k, of = new LinkedHashMap<>());
            }
            of.put(messageId, new Content(topicId, mention));
            if (of.size() > MAX_CONTENTS) {
                Iterator<Integer> it = of.keySet().iterator();
                it.next();
                it.remove();
            }
            save();
        }
        return true;
    }

    /** MessagesController.markMessageAsRead: a voice message of a secret chat was listened to. */
    public static boolean holdSecretContent(int account, long dialogId, long randomId) {
        if (!hides(READ, account, dialogId)) {
            return false;
        }
        synchronized (lock) {
            String k = SpiderKeys.chatKey(SpiderKeys.uidOf(account), dialogId);
            ArrayList<Long> of = secrets.get(k);
            if (of == null) {
                secrets.put(k, of = new ArrayList<>());
            }
            if (!of.contains(randomId)) {
                of.add(randomId);
                if (of.size() > MAX_CONTENTS) {
                    of.remove(0);
                }
                save();
            }
        }
        return true;
    }

    /** MessagesController: a chat marked as unread by hand was read. A read mark would clear that on the server. */
    public static void onUnreadMarkCleared(int account, long dialogId) {
        if (!holdsReads(account, dialogId) || DialogObject.isEncryptedDialog(dialogId)) {
            return;
        }
        TLRPC.TL_messages_markDialogUnread req = new TLRPC.TL_messages_markDialogUnread();
        TLRPC.TL_inputDialogPeer peer = new TLRPC.TL_inputDialogPeer();
        peer.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        req.peer = peer;
        req.unread = false;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
        });
    }

    /** Caller holds the lock. */
    private static Mark markOf(String key) {
        Mark m = marks.get(key);
        if (m == null) {
            marks.put(key, m = new Mark());
        }
        return m;
    }

    private static int topMessage(int account, long dialogId) {
        try {
            TLRPC.Dialog d = MessagesController.getInstance(account).dialogs_dict.get(dialogId);
            return d == null ? 0 : d.top_message;
        } catch (Throwable e) {
            return 0; // it belongs to the UI thread
        }
    }

    // ---- telling after all ----------------------------------------------------------------------

    /** Whether something in this chat (in this topic, if not 0) was read here and nobody knows. */
    static boolean hasSecrets(int account, long dialogId, long topicId) {
        load();
        long uid = SpiderKeys.uidOf(account);
        if (anything) {
            String ck = SpiderKeys.chatKey(uid, dialogId);
            synchronized (lock) {
                if (topicId != 0 ? marks.containsKey(ck + ":" + topicId) : hasMark(ck + ":")) {
                    return true;
                }
                if (secrets.containsKey(ck)) {
                    return true;
                }
                LinkedHashMap<Integer, Content> of = contents.get(ck);
                if (of != null) {
                    for (Content c : of.values()) {
                        if (topicId == 0 || c.topicId == topicId) {
                            return true;
                        }
                    }
                }
            }
        }
        return SpiderRelay.hasSecretSeen(uid, dialogId);
    }

    private static boolean hasMark(String prefix) {
        for (String k : marks.keySet()) {
            if (k.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** The chat is on the screen without the ghost: whoever looks at it may be seen, also with what was read before. */
    static void onChatOpened(int account, long dialogId, long topicId) {
        load();
        if (!hides(READ, account, dialogId) && hasSecrets(account, dialogId, topicId)) {
            tell(account, dialogId, topicId);
        }
    }

    /** What was read secretly in this chat (in this topic, if not 0) is told now. */
    static void tell(final int account, final long dialogId, final long topicId) {
        // A read mark waits some seconds before it goes: the one that is waiting comes along.
        MessagesController.getInstance(account).markDialogAsReadNow(dialogId, topicId);
        Utilities.stageQueue.postRunnable(() -> Utilities.stageQueue.postRunnable(() -> {
            try {
                tellNow(account, dialogId, topicId);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }));
    }

    private static void tellNow(int account, long dialogId, long topicId) {
        final long uid = SpiderKeys.uidOf(account);
        final String ck = SpiderKeys.chatKey(uid, dialogId);
        final ArrayList<TLObject> requests = new ArrayList<>();
        final ArrayList<Integer> mailbox = new ArrayList<>();
        ArrayList<Long> random = null;
        synchronized (lock) {
            long now = System.currentTimeMillis();
            ArrayList<Integer> ids = new ArrayList<>();
            LinkedHashMap<Integer, Content> of = contents.get(ck);
            if (of != null) {
                for (Iterator<Map.Entry<Integer, Content>> it = of.entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<Integer, Content> e = it.next();
                    if (topicId == 0 || e.getValue().topicId == topicId) {
                        (e.getKey() < 0 ? mailbox : ids).add(e.getKey());
                        it.remove();
                    }
                }
                if (of.isEmpty()) {
                    contents.remove(ck);
                }
            }
            for (int from = 0; from < ids.size(); from += IDS_AT_ONCE) {
                TLObject r = readContents(account, dialogId, ids.subList(from, Math.min(ids.size(), from + IDS_AT_ONCE)));
                if (r != null) {
                    requests.add(r);
                }
            }
            random = secrets.remove(ck);
            for (Iterator<Map.Entry<String, Mark>> it = marks.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Mark> e = it.next();
                String k = e.getKey();
                if (!k.startsWith(ck + ":")) {
                    continue;
                }
                long topic = Long.parseLong(k.substring(ck.length() + 1));
                if (topicId != 0 && topic != topicId) {
                    continue;
                }
                Mark m = e.getValue();
                if (m.mentions != 0) {
                    TLRPC.TL_messages_readMentions r = new TLRPC.TL_messages_readMentions();
                    r.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
                    if (topic != 0) {
                        r.top_msg_id = (int) topic;
                        r.flags |= 1;
                    }
                    requests.add(r);
                    m.mentions = 0;
                }
                if (m.max == 0) {
                    it.remove();
                } else if (now - m.toldAt > TELL_ONCE_MS || now < m.toldAt) {
                    // The mark itself stays until Telegram confirms it: till then it goes on counting them as unread.
                    TLObject r = readHistory(account, dialogId, topic, m.max);
                    if (r != null) {
                        m.toldAt = now;
                        requests.add(r);
                    }
                }
            }
            save();
        }
        for (TLObject r : requests) {
            ConnectionsManager.getInstance(account).sendRequest(let(r), (response, error) -> {
                if (error == null && response instanceof TLRPC.TL_messages_affectedMessages) {
                    TLRPC.TL_messages_affectedMessages res = (TLRPC.TL_messages_affectedMessages) response;
                    MessagesController.getInstance(account).processNewDifferenceParams(-1, res.pts, -1, res.pts_count);
                }
            });
        }
        if (random != null && !random.isEmpty()) {
            TLRPC.EncryptedChat chat = MessagesController.getInstance(account).getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
            if (chat != null) {
                SecretChatHelper.getInstance(account).sendMessagesReadMessage(chat, random, null);
            }
        }
        for (int id : mailbox) {
            SpiderRelay.onListened(account, dialogId, id);
        }
        SpiderRelay.tellSeen(uid, dialogId);
    }

    private static TLObject readContents(int account, long dialogId, List<Integer> ids) {
        if (ChatObject.isChannel(-dialogId, account)) {
            TLRPC.TL_channels_readMessageContents r = new TLRPC.TL_channels_readMessageContents();
            r.channel = MessagesController.getInstance(account).getInputChannel(-dialogId);
            r.id.addAll(ids);
            return r.channel == null ? null : r;
        }
        TLRPC.TL_messages_readMessageContents r = new TLRPC.TL_messages_readMessageContents();
        r.id.addAll(ids);
        return r;
    }

    private static TLObject readHistory(int account, long dialogId, long topicId, int max) {
        MessagesController c = MessagesController.getInstance(account);
        if (DialogObject.isEncryptedDialog(dialogId)) {
            TLRPC.EncryptedChat chat = c.getEncryptedChat(DialogObject.getEncryptedChatId(dialogId));
            if (!(chat instanceof TLRPC.TL_encryptedChat)) {
                return null;
            }
            TLRPC.TL_messages_readEncryptedHistory r = new TLRPC.TL_messages_readEncryptedHistory();
            r.peer = new TLRPC.TL_inputEncryptedChat();
            r.peer.chat_id = chat.id;
            r.peer.access_hash = chat.access_hash;
            r.max_date = max;
            return r;
        }
        TLRPC.InputPeer peer = c.getInputPeer(dialogId);
        if (topicId != 0 && ChatObject.isMonoForum(account, dialogId)) {
            TLRPC.TL_messages_readSavedHistory r = new TLRPC.TL_messages_readSavedHistory();
            r.parent_peer = peer;
            r.peer = c.getInputPeer(topicId);
            r.max_id = max;
            return r;
        } else if (topicId != 0) {
            TLRPC.TL_messages_readDiscussion r = new TLRPC.TL_messages_readDiscussion();
            r.peer = peer;
            r.msg_id = (int) topicId;
            r.read_max_id = max;
            return r;
        } else if (peer instanceof TLRPC.TL_inputPeerChannel) {
            TLRPC.TL_channels_readHistory r = new TLRPC.TL_channels_readHistory();
            r.channel = c.getInputChannel(-dialogId);
            r.max_id = max;
            return r;
        }
        TLRPC.TL_messages_readHistory r = new TLRPC.TL_messages_readHistory();
        r.peer = peer;
        r.max_id = max;
        return r;
    }

    /** ConnectionsManager: Telegram has carried out a request. */
    public static void onAnswered(int account, TLObject request, TLObject response, TLRPC.TL_error error) {
        load();
        if (!on && !anything || error != null) {
            return;
        }
        try {
            if (anything) {
                onTold(account, request);
            }
            if (!on) {
                return;
            }
            if (isAnswer(request)) {
                onPersonAnswered(account, request, response);
            }
            if (hidesOnline() && showsOnline(request)) {
                hideAgain(account);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Telegram knows now that everything up to there was read. */
    private static void onTold(int account, TLObject request) {
        if (request instanceof TLRPC.TL_messages_readHistory) {
            TLRPC.TL_messages_readHistory r = (TLRPC.TL_messages_readHistory) request;
            forget(account, dialogOf(account, r.peer), 0, r.max_id);
        } else if (request instanceof TLRPC.TL_channels_readHistory) {
            TLRPC.TL_channels_readHistory r = (TLRPC.TL_channels_readHistory) request;
            forget(account, r.channel == null ? 0 : -r.channel.channel_id, 0, r.max_id);
        } else if (request instanceof TLRPC.TL_messages_readDiscussion) {
            TLRPC.TL_messages_readDiscussion r = (TLRPC.TL_messages_readDiscussion) request;
            forget(account, dialogOf(account, r.peer), r.msg_id, r.read_max_id);
        } else if (request instanceof TLRPC.TL_messages_readSavedHistory) {
            TLRPC.TL_messages_readSavedHistory r = (TLRPC.TL_messages_readSavedHistory) request;
            forget(account, dialogOf(account, r.parent_peer), dialogOf(account, r.peer), r.max_id);
        } else if (request instanceof TLRPC.TL_messages_readEncryptedHistory) {
            TLRPC.TL_messages_readEncryptedHistory r = (TLRPC.TL_messages_readEncryptedHistory) request;
            forget(account, r.peer == null ? 0 : DialogObject.makeEncryptedDialogId(r.peer.chat_id), 0, r.max_date);
        } else if (request instanceof TLRPC.TL_messages_readMessageContents) {
            forgetContents(account, 0, ((TLRPC.TL_messages_readMessageContents) request).id);
        } else if (request instanceof TLRPC.TL_channels_readMessageContents) {
            TLRPC.TL_channels_readMessageContents r = (TLRPC.TL_channels_readMessageContents) request;
            forgetContents(account, r.channel == null ? 0 : -r.channel.channel_id, r.id);
        }
    }

    /** dialogId 0: any chat that is not a channel or supergroup (their messages are numbered together). */
    private static void forgetContents(int account, long dialogId, ArrayList<Integer> ids) {
        final String prefix = SpiderKeys.uidOf(account) + ":";
        synchronized (lock) {
            boolean changed = false;
            for (Iterator<Map.Entry<String, LinkedHashMap<Integer, Content>>> it = contents.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, LinkedHashMap<Integer, Content>> e = it.next();
                if (!e.getKey().startsWith(prefix)) {
                    continue;
                }
                long did = Long.parseLong(e.getKey().substring(prefix.length()));
                if (dialogId != 0 ? did != dialogId : ChatObject.isChannel(-did, account)) {
                    continue;
                }
                changed |= e.getValue().keySet().removeAll(ids);
                if (e.getValue().isEmpty()) {
                    it.remove();
                }
            }
            if (changed) {
                save();
            }
        }
    }

    private static void forget(int account, long dialogId, long topicId, int max) {
        String k = key(account, dialogId, topicId);
        synchronized (lock) {
            Mark m = marks.get(k);
            if (m != null && m.max <= max) {
                m.max = 0;
                if (m.mentions == 0) {
                    marks.remove(k);
                }
                save();
            }
        }
    }

    /** Something this person has done in a chat which shows that they have read it. */
    private static boolean isAnswer(TLObject r) {
        if (r instanceof TLRPC.TL_messages_sendMessage) {
            // Key messages are sent by the app, not by the person.
            return SpiderCodec.kind(((TLRPC.TL_messages_sendMessage) r).message) != SpiderCodec.CONTROL;
        }
        return r instanceof TLRPC.TL_messages_sendMedia || r instanceof TLRPC.TL_messages_sendMultiMedia
                || r instanceof TLRPC.TL_messages_forwardMessages || r instanceof TLRPC.TL_messages_sendInlineBotResult
                || r instanceof TLRPC.TL_messages_sendReaction || r instanceof TLRPC.TL_messages_sendPaidReaction || r instanceof TLRPC.TL_messages_sendVote
                || r instanceof TLRPC.TL_messages_sendEncrypted || r instanceof TLRPC.TL_messages_sendEncryptedFile;
    }

    /** What makes Telegram show this person online for a moment. A message for later does not. */
    private static boolean showsOnline(TLObject r) {
        if (r instanceof TLRPC.TL_messages_sendMessage) {
            return ((TLRPC.TL_messages_sendMessage) r).schedule_date == 0;
        } else if (r instanceof TLRPC.TL_messages_sendMedia) {
            return ((TLRPC.TL_messages_sendMedia) r).schedule_date == 0;
        } else if (r instanceof TLRPC.TL_messages_sendMultiMedia) {
            return ((TLRPC.TL_messages_sendMultiMedia) r).schedule_date == 0;
        } else if (r instanceof TLRPC.TL_messages_forwardMessages) {
            return ((TLRPC.TL_messages_forwardMessages) r).schedule_date == 0;
        } else if (r instanceof TLRPC.TL_messages_sendInlineBotResult) {
            return ((TLRPC.TL_messages_sendInlineBotResult) r).schedule_date == 0;
        } else if (r instanceof TLRPC.TL_messages_readHistory) {
            TLRPC.InputPeer peer = ((TLRPC.TL_messages_readHistory) r).peer;
            return peer != null && peer.user_id != 0;
        }
        return isAnswer(r)
                || r instanceof TLRPC.TL_messages_sendEncryptedService || r instanceof TLRPC.TL_messages_readEncryptedHistory
                || r instanceof TLRPC.TL_messages_setTyping || r instanceof TLRPC.TL_messages_setEncryptedTyping
                || r instanceof TLRPC.TL_messages_editMessage || r instanceof TLRPC.TL_messages_addPollAnswer
                || r instanceof TLRPC.TL_messages_toggleTodoCompleted || r instanceof TLRPC.TL_messages_appendTodoList
                || r instanceof TLRPC.TL_messages_sendScheduledMessages || r instanceof TLRPC.TL_messages_updatePinnedMessage
                || r instanceof TLRPC.TL_messages_startBot || r instanceof TLRPC.TL_messages_getBotCallbackAnswer || r instanceof TLRPC.TL_messages_sendWebViewData
                || r instanceof TL_stories.TL_stories_sendStory || r instanceof TL_stories.TL_stories_sendReaction;
    }

    private static void onPersonAnswered(int account, TLObject request, TLObject response) {
        long dialogId = 0, topicId = 0;
        long randomId = 0;
        int schedule = 0, known = 0;
        TLRPC.InputReplyTo replyTo = null;
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            dialogId = dialogOf(account, r.peer);
            replyTo = r.reply_to;
            randomId = r.random_id;
            schedule = r.schedule_date;
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
            dialogId = dialogOf(account, r.peer);
            replyTo = r.reply_to;
            randomId = r.random_id;
            schedule = r.schedule_date;
        } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) request;
            dialogId = dialogOf(account, r.peer);
            replyTo = r.reply_to;
            randomId = r.multi_media.isEmpty() ? 0 : r.multi_media.get(0).random_id;
            schedule = r.schedule_date;
        } else if (request instanceof TLRPC.TL_messages_forwardMessages) {
            TLRPC.TL_messages_forwardMessages r = (TLRPC.TL_messages_forwardMessages) request;
            dialogId = dialogOf(account, r.to_peer);
            replyTo = r.reply_to;
            topicId = r.top_msg_id;
            randomId = r.random_id.isEmpty() ? 0 : r.random_id.get(0);
            schedule = r.schedule_date;
        } else if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            TLRPC.TL_messages_sendInlineBotResult r = (TLRPC.TL_messages_sendInlineBotResult) request;
            dialogId = dialogOf(account, r.peer);
            replyTo = r.reply_to;
            randomId = r.random_id;
            schedule = r.schedule_date;
        } else if (request instanceof TLRPC.TL_messages_sendReaction) {
            dialogId = dialogOf(account, ((TLRPC.TL_messages_sendReaction) request).peer);
            known = ((TLRPC.TL_messages_sendReaction) request).msg_id;
        } else if (request instanceof TLRPC.TL_messages_sendPaidReaction) {
            dialogId = dialogOf(account, ((TLRPC.TL_messages_sendPaidReaction) request).peer);
            known = ((TLRPC.TL_messages_sendPaidReaction) request).msg_id;
        } else if (request instanceof TLRPC.TL_messages_sendVote) {
            dialogId = dialogOf(account, ((TLRPC.TL_messages_sendVote) request).peer);
            known = ((TLRPC.TL_messages_sendVote) request).msg_id;
        } else if (request instanceof TLRPC.TL_messages_sendEncrypted) {
            dialogId = secretDialog(((TLRPC.TL_messages_sendEncrypted) request).peer);
        } else if (request instanceof TLRPC.TL_messages_sendEncryptedFile) {
            dialogId = secretDialog(((TLRPC.TL_messages_sendEncryptedFile) request).peer);
        }
        if (dialogId == 0 || schedule != 0) {
            return; // what is written for later (or unnoticed) says nothing about now
        }
        if (hasParts(account, dialogId)) {
            org.telegram.ui.ChatActivity chat = SpidergramUi.chatOnScreen();
            boolean here = chat != null && chat.getCurrentAccount() == account && chat.getDialogId() == dialogId;
            if (here && chat.getTopicId() == 0) {
                topicId = 0; // the chat is read as a whole, without topics
            } else if (topicId == 0) {
                topicId = known == 0 ? topicOf(account, dialogId, replyTo, randomId) : here ? chat.getTopicId() : 0;
            }
        }
        if (DialogObject.isEncryptedDialog(dialogId)) {
            known = ConnectionsManager.getInstance(account).getCurrentTime();
        } else if (known == 0 && schedule == 0) {
            known = sentId(response);
        }
        onAnsweredIn(account, dialogId, topicId, known);
    }

    private static long secretDialog(TLRPC.TL_inputEncryptedChat peer) {
        return peer == null ? 0 : DialogObject.makeEncryptedDialogId(peer.chat_id);
    }

    private static long topicOf(int account, long dialogId, TLRPC.InputReplyTo replyTo, long randomId) {
        if (ChatObject.isMonoForum(account, dialogId)) {
            return replyTo instanceof TLRPC.TL_inputReplyToMonoForum ? dialogOf(account, ((TLRPC.TL_inputReplyToMonoForum) replyTo).monoforum_peer_id) : 0;
        }
        if (dialogId > 0) {
            return replyTo instanceof TLRPC.TL_inputReplyToMessage ? ((TLRPC.TL_inputReplyToMessage) replyTo).top_msg_id : 0;
        }
        return Spidergram.relayTopic(account, dialogId, replyTo, randomId);
    }

    private static int sentId(TLObject response) {
        int id = 0;
        if (response instanceof TLRPC.TL_updateShortSentMessage) {
            id = ((TLRPC.TL_updateShortSentMessage) response).id;
        } else if (response instanceof TLRPC.Updates) {
            for (TLRPC.Update u : ((TLRPC.Updates) response).updates) {
                if (u instanceof TL_update.TL_updateMessageID) {
                    id = Math.max(id, ((TL_update.TL_updateMessageID) u).id);
                }
            }
        }
        return id;
    }

    /** The person has answered in this chat (upTo: their message, if it is known), over Telegram or the backup channel. */
    static void onAnsweredIn(int account, long dialogId, long topicId, int upTo) {
        if (!tellOnAnswer || !hides(READ, account, dialogId)) {
            return;
        }
        String k = key(account, dialogId, topicId), ak = answeredKey(account, dialogId, topicId);
        int max = upTo;
        synchronized (lock) {
            Mark m = marks.get(k);
            if (m != null) {
                max = Math.max(max, m.max);
            }
        }
        Integer before = answered.get(ak);
        if (max > 0 && (before == null || before < max)) {
            answered.put(ak, max);
        }
        tell(account, dialogId, topicId);
    }

    // ---- online ---------------------------------------------------------------------------------

    private static final Runnable[] hiding = new Runnable[UserConfig.MAX_ACCOUNT_COUNT];

    /** Telegram shows whoever sends something as online: it is told at once that they are not. */
    private static void hideAgain(final int account) {
        if (account < 0 || account >= hiding.length) {
            return;
        }
        synchronized (hiding) {
            if (hiding[account] != null) {
                return;
            }
            hiding[account] = () -> {
                synchronized (hiding) {
                    hiding[account] = null;
                }
                if (!hidesOnline() || !UserConfig.getInstance(account).isClientActivated()) {
                    return;
                }
                TL_account.updateStatus req = new TL_account.updateStatus();
                req.offline = true;
                ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                });
            };
            Utilities.stageQueue.postRunnable(hiding[account], HIDE_AGAIN_MS);
        }
    }

    // ---- what Telegram says about it --------------------------------------------------------------

    /** Telegram's idea of a chat, corrected by what was read here without telling it. */
    public static TLRPC.Dialog correct(TLRPC.Dialog d) {
        load();
        if (!anything || d == null || d.peer == null) {
            return d;
        }
        final int account = Spidergram.networkAccount();
        if (account < 0) {
            return d;
        }
        try {
            final long dialogId = DialogObject.getPeerDialogId(d.peer);
            final int held = heldUpTo(account, dialogId, 0, d.read_inbox_max_id);
            if (held > 0) {
                int before = d.read_inbox_max_id;
                d.read_inbox_max_id = held;
                d.unread_count = correctedCount(account, dialogId, 0, before, held, d.top_message, d.unread_count);
            }
            d.unread_mentions_count = correctedMentions(account, dialogId, 0, d.top_message, d.unread_mentions_count);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return d;
    }

    /** The same for a topic. */
    public static TLRPC.TL_forumTopic correct(TLRPC.TL_forumTopic t) {
        load();
        if (!anything || t == null || t.peer == null) {
            return t;
        }
        int account = Spidergram.networkAccount();
        if (account < 0) {
            return t;
        }
        try {
            long dialogId = DialogObject.getPeerDialogId(t.peer);
            int held = heldUpTo(account, dialogId, t.id, t.read_inbox_max_id);
            if (held > 0) {
                int before = t.read_inbox_max_id;
                t.read_inbox_max_id = held;
                t.unread_count = correctedCount(account, dialogId, t.id, before, held, t.top_message, t.unread_count);
            }
            t.unread_mentions_count = correctedMentions(account, dialogId, t.id, t.top_message, t.unread_mentions_count);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return t;
    }

    /** The people who write to a channel, each like a topic. TopicsController: the answer does not say whose channel it is. */
    public static void correct(int account, long dialogId, ArrayList<TLRPC.savedDialog> list) {
        load();
        if (!anything || list == null) {
            return;
        }
        for (TLRPC.savedDialog d : list) {
            long topicId = DialogObject.getPeerDialogId(d.peer);
            int held = heldUpTo(account, dialogId, topicId, d.read_inbox_max_id);
            if (held > 0) {
                int before = d.read_inbox_max_id;
                d.read_inbox_max_id = held;
                d.unread_count = correctedCount(account, dialogId, topicId, before, held, d.top_message, d.unread_count);
            }
        }
    }

    /** The comments under a post. */
    public static TLRPC.TL_messages_discussionMessage correct(TLRPC.TL_messages_discussionMessage m) {
        load();
        if (!anything || m == null || m.messages.isEmpty()) {
            return m;
        }
        int account = Spidergram.networkAccount();
        if (account >= 0) {
            TLRPC.Message root = m.messages.get(m.messages.size() - 1);
            int held = heldUpTo(account, DialogObject.getPeerDialogId(root.peer_id), root.id, m.read_inbox_max_id);
            if (held > 0) {
                m.read_inbox_max_id = held;
                m.unread_count = held >= m.max_id ? 0 : m.unread_count;
            }
        }
        return m;
    }

    /** Another device of this person has read a part of it. */
    public static void correct(TL_update.TL_updateReadHistoryInbox u) {
        load();
        int account = anything ? Spidergram.networkAccount() : -1;
        if (account >= 0) {
            int held = heldUpTo(account, DialogObject.getPeerDialogId(u.peer), u.top_msg_id, u.max_id);
            if (held > 0) {
                u.max_id = held;
                u.still_unread_count = -1;
            }
        }
    }

    public static void correct(TL_update.TL_updateReadChannelInbox u) {
        load();
        int account = anything ? Spidergram.networkAccount() : -1;
        if (account >= 0) {
            int held = heldUpTo(account, -u.channel_id, 0, u.max_id);
            if (held > 0) {
                u.max_id = held;
                u.still_unread_count = -1; // counted here
            }
        }
    }

    public static void correct(TL_update.TL_updateReadChannelDiscussionInbox u) {
        load();
        int account = anything ? Spidergram.networkAccount() : -1;
        if (account >= 0) {
            u.read_max_id = Math.max(u.read_max_id, heldUpTo(account, -u.channel_id, u.top_msg_id, u.read_max_id));
        }
    }

    /** Stories that were watched here are not new. */
    public static TL_stories.PeerStories correct(TL_stories.PeerStories s) {
        load();
        if (!anything || s == null || s.peer == null) {
            return s;
        }
        int account = Spidergram.networkAccount();
        if (account >= 0) {
            String k = SpiderKeys.chatKey(SpiderKeys.uidOf(account), DialogObject.getPeerDialogId(s.peer));
            synchronized (lock) {
                Integer held = stories.get(k);
                if (held != null) {
                    if (s.max_read_id >= held) {
                        stories.remove(k);
                        save();
                    } else {
                        s.max_read_id = held;
                        s.flags |= 1;
                    }
                }
            }
        }
        return s;
    }

    /** A message from Telegram: a voice message listened to here stays without its dot, a mention seen stays seen. */
    public static void correct(TLRPC.Message message) {
        load();
        if (!anything || message == null || !message.media_unread) {
            return;
        }
        int account = Spidergram.networkAccount();
        if (account < 0) {
            return;
        }
        long dialogId = MessageObject.getDialogId(message);
        String k = SpiderKeys.chatKey(SpiderKeys.uidOf(account), dialogId);
        synchronized (lock) {
            LinkedHashMap<Integer, Content> of = contents.get(k);
            if (of != null && of.containsKey(message.id)) {
                message.media_unread = false;
            } else if (message.mentioned && !MessageObject.isVoiceMessage(message) && !MessageObject.isRoundVideoMessage(message)) {
                Mark all = marks.get(k + ":0");
                Mark topic = hasParts(account, dialogId) ? marks.get(k + ":" + MessageObject.getTopicId(account, message, Spidergram.isForum(account, dialogId))) : null;
                if (all != null && message.id <= all.mentions || topic != null && message.id <= topic.mentions) {
                    message.media_unread = false;
                }
            }
        }
    }

    /** The read mark kept back here if it is newer than Telegram's, else 0; one that Telegram has caught up with is forgotten. */
    private static int heldUpTo(int account, long dialogId, long topicId, int telegram) {
        String k = key(account, dialogId, topicId);
        synchronized (lock) {
            Mark m = marks.get(k);
            if (m == null || m.max == 0) {
                return 0;
            }
            if (telegram < m.max) {
                return m.max;
            }
            m.max = 0;
            if (m.mentions == 0) {
                marks.remove(k);
            }
            save();
            return 0;
        }
    }

    /**
     * How many are really unread. If something newer than the mark has come, this is a guess at first; the exact
     * number follows a moment later. topicId 0: the chat itself.
     */
    private static int correctedCount(int account, long dialogId, long topicId, int before, int held, int top, int count) {
        if (held >= top || count <= 0) {
            return 0;
        }
        int guess = 1;
        try {
            MessagesController c = MessagesController.getInstance(account);
            TLRPC.Dialog chat = topicId == 0 ? c.dialogs_dict.get(dialogId) : null;
            TLRPC.TL_forumTopic topic = topicId == 0 ? null : c.getTopicsController().findTopic(-dialogId, topicId);
            if (chat != null || topic != null) {
                int unread = chat != null ? chat.unread_count : topic.unread_count;
                if (top == (chat != null ? chat.top_message : topic.top_message)) {
                    return Math.min(count, unread); // nothing new in it
                }
                guess = Math.max(1, unread + 1);
            }
        } catch (Throwable e) {
            FileLog.e(e); // it belongs to the UI thread
        }
        if (top > before && ChatObject.isChannel(-dialogId, account)) {
            guess = Math.max(guess, (int) ((long) count * (top - held) / (top - before))); // numbered one after another there
        }
        guess = Math.min(count, guess);
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        final Recount r = new Recount(storage, dialogId, topicId, before, held, top, count, guess);
        storage.getStorageQueue().postRunnable(r::lookBefore);
        r.soon();
        return guess;
    }

    /** Telegram's number of unread messages without those that were read here since. Works in the storage queue. */
    private static final class Recount {
        private static final int WAIT_MS = 700;
        private static final int TRIES = 4;

        private final MessagesStorage storage;
        private final long dialogId, topicId;
        private final int before, held, top, count, guess;
        private int read = -1;
        private int tries;

        Recount(MessagesStorage storage, long dialogId, long topicId, int before, int held, int top, int count, int guess) {
            this.storage = storage;
            this.dialogId = dialogId;
            this.topicId = topicId;
            this.before = before;
            this.held = held;
            this.top = top;
            this.count = count;
            this.guess = guess;
        }

        private String rows(String condition) {
            return String.format(Locale.US, topicId == 0 ? "SELECT COUNT(mid) FROM messages_v2 WHERE uid = %d AND out = 0 AND %s"
                    : "SELECT COUNT(mid) FROM messages_topics WHERE uid = %d AND topic_id = " + topicId + " AND out = 0 AND %s", dialogId, condition);
        }

        /** Before Telegram's answer is stored: it may drop the messages that are here. */
        void lookBefore() {
            try {
                String holes = String.format(Locale.US, topicId == 0 ? "SELECT COUNT(*) FROM messages_holes WHERE uid = %d AND start < %d AND end > %d"
                        : "SELECT COUNT(*) FROM messages_holes_topics WHERE uid = %d AND topic_id = " + topicId + " AND start < %d AND end > %d", dialogId, held, before + 1);
                if (number(storage, holes) == 0) {
                    read = number(storage, rows("mid > " + before + " AND mid <= " + held)); // nothing in between was skipped unloaded
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }

        void soon() {
            Utilities.globalQueue.postRunnable(() -> storage.getStorageQueue().postRunnable(this::run), (long) WAIT_MS << tries);
        }

        private void run() {
            try {
                String of = topicId == 0 ? " FROM dialogs WHERE did = " + dialogId : " FROM topics WHERE did = " + dialogId + " AND topic_id = " + topicId;
                int last = number(storage, (topicId == 0 ? "SELECT last_mid" : "SELECT top_message") + of);
                if (last < top && (last >= 0 || tries == 0)) { // below 0: the last message is one of the backup channel
                    if (++tries < TRIES) {
                        soon(); // the answer is not stored yet
                    }
                    return;
                }
                if (number(storage, (topicId == 0 ? "SELECT inbox_max" : "SELECT max_read_id") + of) > held) {
                    return; // read on in the meantime
                }
                final String unread = " AND read_state IN(0,2)";
                int exact = (read < 0 ? guess : count - read) + number(storage, rows("mid > " + top + unread));
                exact = Math.max(exact, number(storage, rows("mid > " + held + unread)));
                if (topicId == 0) {
                    LongSparseIntArray inbox = new LongSparseIntArray(), still = new LongSparseIntArray();
                    inbox.put(dialogId, held);
                    still.put(dialogId, exact);
                    storage.updateDialogsWithReadMessages(inbox, null, null, still, false);
                } else {
                    storage.updateRepliesMaxReadId(-dialogId, topicId, held, exact, false);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    private static int number(MessagesStorage storage, String query) throws Exception {
        SQLiteCursor cursor = storage.getDatabase().queryFinalized(query);
        try {
            return cursor.next() ? cursor.intValue(0) : 0;
        } finally {
            cursor.dispose();
        }
    }

    private static int correctedMentions(int account, long dialogId, long topicId, int top, int count) {
        if (count <= 0) {
            return count;
        }
        synchronized (lock) {
            Mark m = marks.get(key(account, dialogId, topicId));
            if (m != null && m.mentions >= top) {
                return 0;
            }
            LinkedHashMap<Integer, Content> of = contents.get(SpiderKeys.chatKey(SpiderKeys.uidOf(account), dialogId));
            if (of != null) {
                for (Content c : of.values()) {
                    if (c.mention && (topicId == 0 || c.topicId == topicId)) {
                        count--;
                    }
                }
            }
        }
        return Math.max(0, count);
    }

    // ---- sending unnoticed ------------------------------------------------------------------------

    /** Telegram sends a scheduled message without showing its author online; one for the next 10 seconds goes at once. */
    static final int LATER_SECONDS = 12;
    private static long groupId;
    private static int groupDate;

    /** SendMessagesHelper: a message is about to be sent. With the switch on it is put off by some seconds. */
    public static void putOff(int account, SendMessagesHelper.SendMessageParams p) {
        load();
        if (!on || !unnoticed || p.scheduleDate != 0 || p.retryMessageObject != null || p.ttl != 0
                || p.game != null || p.invoice != null || p.stars != 0 || p.payStars != 0 || p.dice_stake != 0
                || p.suggestionParams != null || p.monoForumPeer != 0 || p.replyToStoryItem != null || p.sendingStory != null
                || p.ephemeralReceiverBotId != 0 || p.quick_reply_shortcut != null || p.quick_reply_shortcut_id != 0) {
            return;
        }
        if (p.message != null && SpiderCodec.kind(p.message) == SpiderCodec.CONTROL || p.location instanceof TLRPC.TL_messageMediaGeoLive) {
            return; // keys are not waited for, and a live location starts now
        }
        SendMessageChatArguments where = p.sendMessageChatArguments;
        if (where != null && (where.quickReplyShortcut != null || where.quickReplyShortcutId != 0 || where.welcomeMessageChatId != 0)) {
            return;
        }
        long group = 0;
        if (p.params != null && p.params.get("groupId") != null) {
            group = Utilities.parseLong(p.params.get("groupId"));
        }
        p.scheduleDate = laterDate(account, p.peer, group);
    }

    /** The same for forwarded messages: the date to send them at, or 0 for right now. */
    public static int laterDate(int account, long dialogId, long group) {
        load();
        if (!on || !unnoticed || (parts & ONLINE) == 0 || dialogId == 0 || DialogObject.isEncryptedDialog(dialogId)
                || dialogId == SpiderKeys.uidOf(account) || UserObject.isService(dialogId) || UserObject.isReplyUser(dialogId)
                || isOpen(account, dialogId) || SpiderRelay.telegramDown(account)) {
            return 0;
        }
        MessagesController c = MessagesController.getInstance(account);
        if (dialogId > 0) {
            TLRPC.User user = c.getUser(dialogId);
            if (user == null || user.bot) {
                return 0;
            }
        } else {
            TLRPC.Chat chat = c.getChat(-dialogId);
            if (chat == null || ChatObject.isMonoForum(chat) || ChatObject.isChannelAndNotMegaGroup(chat)) {
                return 0;
            }
        }
        if (c.getSendPaidMessagesStars(dialogId) > 0) {
            return 0;
        }
        int now = ConnectionsManager.getInstance(account).getCurrentTime();
        synchronized (later) {
            if (group != 0 && group == groupId && groupDate > now) {
                return groupDate; // an album has one date
            }
            groupId = group;
            groupDate = now + LATER_SECONDS;
            later.put(dialogId + ":" + groupDate, true);
        }
        SpidergramUi.onPutOff(account, dialogId);
        return now + LATER_SECONDS;
    }

    /** ChatActivity: whether it is this phone that has put a message off (then the scheduled ones are not opened). */
    public static boolean isPutOff(MessageObject message) {
        return message != null && message.messageOwner != null && later.containsKey(message.getDialogId() + ":" + message.messageOwner.date);
    }

    static boolean isPutOff(long dialogId, int date) {
        return later.containsKey(dialogId + ":" + date);
    }

    /** The file took longer to upload than the message was put off for: it is put off again. */
    private static void putOffAgain(int account, TLObject request) {
        if (later.isEmpty()) {
            return;
        }
        int now = ConnectionsManager.getInstance(account).getCurrentTime();
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage r = (TLRPC.TL_messages_sendMessage) request;
            r.schedule_date = laterStill(now, dialogOf(account, r.peer), r.schedule_date);
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia r = (TLRPC.TL_messages_sendMedia) request;
            r.schedule_date = laterStill(now, dialogOf(account, r.peer), r.schedule_date);
        } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia r = (TLRPC.TL_messages_sendMultiMedia) request;
            r.schedule_date = laterStill(now, dialogOf(account, r.peer), r.schedule_date);
        } else if (request instanceof TLRPC.TL_messages_forwardMessages) {
            TLRPC.TL_messages_forwardMessages r = (TLRPC.TL_messages_forwardMessages) request;
            r.schedule_date = laterStill(now, dialogOf(account, r.to_peer), r.schedule_date);
        } else if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            TLRPC.TL_messages_sendInlineBotResult r = (TLRPC.TL_messages_sendInlineBotResult) request;
            r.schedule_date = laterStill(now, dialogOf(account, r.peer), r.schedule_date);
        }
    }

    private static int laterStill(int now, long dialogId, int date) {
        return date != 0 && date < now + LATER_SECONDS - 1 && later.containsKey(dialogId + ":" + date) ? now + LATER_SECONDS : date;
    }

    // ---- storage ----------------------------------------------------------------------------------

    /** Called on account logout. */
    static void forgetAccount(long ownerUid) {
        load();
        if (ownerUid == 0) {
            return;
        }
        String prefix = ownerUid + ":";
        synchronized (lock) {
            marks.keySet().removeIf(k -> k.startsWith(prefix));
            contents.keySet().removeIf(k -> k.startsWith(prefix));
            secrets.keySet().removeIf(k -> k.startsWith(prefix));
            stories.keySet().removeIf(k -> k.startsWith(prefix));
            save();
            HashSet<String> next = new HashSet<>(open);
            if (next.removeIf(k -> k.startsWith(prefix))) {
                open = Collections.unmodifiableSet(next);
                prefs().edit().putStringSet("open", next).apply();
            }
        }
        synchronized (answered) {
            answered.keySet().removeIf(k -> k.startsWith(prefix));
        }
    }

    /** Caller holds the lock. */
    private static void save() {
        anything = !marks.isEmpty() || !contents.isEmpty() || !secrets.isEmpty() || !stories.isEmpty();
        try {
            if (!anything) {
                prefs().edit().remove("held").apply();
                return;
            }
            JSONObject o = new JSONObject(), part = new JSONObject();
            for (Map.Entry<String, Mark> e : marks.entrySet()) {
                part.put(e.getKey(), new JSONArray().put(e.getValue().max).put(e.getValue().mentions));
            }
            o.put("read", part);
            part = new JSONObject();
            for (Map.Entry<String, LinkedHashMap<Integer, Content>> e : contents.entrySet()) {
                JSONArray a = new JSONArray();
                for (Map.Entry<Integer, Content> c : e.getValue().entrySet()) {
                    a.put(new JSONArray().put(c.getKey()).put(c.getValue().topicId).put(c.getValue().mention ? 1 : 0));
                }
                part.put(e.getKey(), a);
            }
            o.put("seen", part);
            part = new JSONObject();
            for (Map.Entry<String, ArrayList<Long>> e : secrets.entrySet()) {
                part.put(e.getKey(), new JSONArray(e.getValue()));
            }
            o.put("secret", part);
            part = new JSONObject();
            for (Map.Entry<String, Integer> e : stories.entrySet()) {
                part.put(e.getKey(), e.getValue());
            }
            o.put("stories", part);
            prefs().edit().putString("held", o.toString()).apply();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Caller holds the lock. */
    private static void read(String text) throws Exception {
        if (text == null) {
            return;
        }
        JSONObject o = new JSONObject(text);
        JSONObject part = o.getJSONObject("read");
        for (Iterator<String> it = part.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONArray a = part.getJSONArray(k);
            Mark m = markOf(k);
            m.max = a.getInt(0);
            m.mentions = a.getInt(1);
        }
        part = o.getJSONObject("seen");
        for (Iterator<String> it = part.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONArray a = part.getJSONArray(k);
            LinkedHashMap<Integer, Content> of = new LinkedHashMap<>();
            for (int i = 0; i < a.length(); i++) {
                JSONArray c = a.getJSONArray(i);
                of.put(c.getInt(0), new Content(c.getLong(1), c.getInt(2) != 0));
            }
            contents.put(k, of);
        }
        part = o.getJSONObject("secret");
        for (Iterator<String> it = part.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONArray a = part.getJSONArray(k);
            ArrayList<Long> of = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                of.add(a.getLong(i));
            }
            secrets.put(k, of);
        }
        part = o.getJSONObject("stories");
        for (Iterator<String> it = part.keys(); it.hasNext(); ) {
            String k = it.next();
            stories.put(k, part.getInt(k));
        }
        anything = !marks.isEmpty() || !contents.isEmpty() || !secrets.isEmpty() || !stories.isEmpty();
    }
}
