package org.telegram.messenger.spidergram;

import android.content.SharedPreferences;
import android.text.TextUtils;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Tags in Saved Messages without Premium. Telegram refuses them, so they are kept on this phone: which message has
 * which tags, and what the tags are called. The rest of the app does not know: what it asks Telegram about tags is
 * answered here, and every message of Saved Messages that arrives gets its tags as if Telegram had sent them along.
 * With Premium all of this stands aside.
 */
public final class SpiderTags {

    /** Saved Messages know no more tags on one message with Premium either. */
    static final int MAX = 3;
    private static final int TAGS_FLAG = 1048576;

    private static final class Row {
        /** From whom the message was saved; 0 = not known yet. */
        long topic;
        /** Empty: taken off here, whatever Telegram says. */
        final ArrayList<String> tags = new ArrayList<>();
    }

    private static final class Box {
        final TreeMap<Integer, Row> rows = new TreeMap<>(Collections.reverseOrder());
        final HashMap<String, String> names = new HashMap<>();
    }

    private static final Object lock = new Object();
    private static final HashMap<Long, Box> boxes = new HashMap<>();
    /** What the screen knows of a message that is about to get a tag: from whom it was saved, or PLAIN. */
    private static final HashMap<String, Long> noted = new HashMap<>();
    /** It has ordinary reactions, from the time before there were tags. */
    private static final long PLAIN = Long.MIN_VALUE;

    private SpiderTags() {
    }

    /** Whether tags may be used: with Premium those of Telegram, otherwise ours. */
    public static boolean isOpen(int account) {
        return SpiderPremium.unlocked(account);
    }

    private static long ownerOf(int account) {
        return account < 0 || !SpiderPremium.ON || UserConfig.getInstance(account).isPremium() ? 0 : SpiderKeys.uidOf(account);
    }

    // What is stored

    private static SharedPreferences prefs(long uid) {
        return ApplicationLoader.applicationContext.getSharedPreferences("spider_tags_" + uid, 0);
    }

    private static Box box(long uid) {
        Box box = boxes.get(uid);
        if (box == null) {
            box = new Box();
            for (Map.Entry<String, ?> e : prefs(uid).getAll().entrySet()) {
                String key = e.getKey();
                if (key.length() < 2 || !(e.getValue() instanceof String)) {
                    continue;
                }
                String value = (String) e.getValue();
                try {
                    if (key.charAt(0) == 'n') {
                        box.names.put(key.substring(1), value);
                    } else if (key.charAt(0) == 'm') {
                        String[] parts = value.split(";");
                        Row row = new Row();
                        row.topic = Long.parseLong(parts[0]);
                        for (int i = 1; i < parts.length; i++) {
                            if (reaction(parts[i]) != null) {
                                row.tags.add(parts[i]);
                            }
                        }
                        box.rows.put(Integer.parseInt(key.substring(1)), row);
                    }
                } catch (NumberFormatException broken) {
                    FileLog.e(broken);
                }
            }
            boxes.put(uid, box);
        }
        return box;
    }

    private static void store(long uid, int id, Row row) {
        box(uid).rows.put(id, row);
        prefs(uid).edit().putString("m" + id, row.topic + (row.tags.isEmpty() ? "" : ";" + TextUtils.join(";", row.tags))).apply();
    }

    private static boolean drop(long uid, Collection<Integer> ids) {
        SharedPreferences.Editor editor = null;
        for (int id : ids) {
            if (box(uid).rows.remove(id) != null) {
                editor = editor == null ? prefs(uid).edit() : editor;
                editor.remove("m" + id);
            }
        }
        if (editor != null) {
            editor.apply();
        }
        return editor != null;
    }

    static void forgetAccount(long uid) {
        synchronized (lock) {
            boxes.remove(uid);
            prefs(uid).edit().clear().apply();
        }
    }

    private static String key(TLRPC.Reaction r) {
        if (r instanceof TLRPC.TL_reactionCustomEmoji) {
            return "d" + ((TLRPC.TL_reactionCustomEmoji) r).document_id;
        }
        String emoji = r instanceof TLRPC.TL_reactionEmoji ? ((TLRPC.TL_reactionEmoji) r).emoticon : null;
        return emoji == null || emoji.isEmpty() || emoji.indexOf(';') >= 0 ? null : "e" + emoji;
    }

    private static TLRPC.Reaction reaction(String key) {
        if (key.length() < 2) {
            return null;
        }
        if (key.charAt(0) == 'd') {
            TLRPC.TL_reactionCustomEmoji r = new TLRPC.TL_reactionCustomEmoji();
            r.document_id = Long.parseLong(key.substring(1));
            return r;
        }
        TLRPC.TL_reactionEmoji r = new TLRPC.TL_reactionEmoji();
        r.emoticon = key.substring(1);
        return r;
    }

    private static TLRPC.TL_messageReactions reactions(List<String> tags) {
        TLRPC.TL_messageReactions r = new TLRPC.TL_messageReactions();
        r.reactions_as_tags = true;
        for (String tag : tags) {
            TLRPC.TL_reactionCount c = new TLRPC.TL_reactionCount();
            c.reaction = reaction(tag);
            c.chosen = true;
            c.flags |= 1;
            c.chosen_order = r.results.size();
            c.count = 1;
            r.results.add(c);
        }
        return r;
    }

    // Messages on their way to the screen

    /** Whether this message can only have tags, not the ordinary reactions of old. */
    private static boolean isPlain(TLRPC.TL_messageReactions r) {
        return r != null && !r.reactions_as_tags && r.results != null && !r.results.isEmpty();
    }

    /** TLRPC.Message: a message has been read from an answer or an update of Telegram. */
    public static void onMessage(TLRPC.Message m) {
        try {
            int account = Spidergram.networkAccount();
            if (m == null || account < 0 || m.id <= 0 || !(m.peer_id instanceof TLRPC.TL_peerUser) || m instanceof TLRPC.TL_messageEmpty) {
                return;
            }
            long uid = ownerOf(account);
            // Scheduled messages have numbers of their own, and dates in the future.
            if (uid == 0 || m.peer_id.user_id != uid || isPlain(m.reactions) || m.date > ConnectionsManager.getInstance(account).getCurrentTime() + 5) {
                return;
            }
            synchronized (lock) {
                Row row = box(uid).rows.get(m.id);
                if (row == null) {
                    if (m.reactions == null || m.reactions.results == null || m.reactions.results.isEmpty()) {
                        return;
                    }
                    // From the days when this account had Premium: counted and found together with ours.
                    row = new Row();
                    for (TLRPC.ReactionCount c : m.reactions.results) {
                        String key = key(c.reaction);
                        if (key != null) {
                            row.tags.add(key);
                        }
                    }
                }
                if (row.topic == 0) {
                    row.topic = MessageObject.getSavedDialogId(uid, m);
                    store(uid, m.id, row);
                }
                m.reactions = reactions(row.tags);
                m.flags |= TAGS_FLAG;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** MessagesController: Telegram tells the reactions of a message, but not our tags. */
    public static void mergeReactions(int account, long dialogId, int msgId, TLRPC.TL_messageReactions reactions) {
        long uid = dialogId > 0 && reactions != null ? ownerOf(account) : 0;
        if (uid == 0 || uid != dialogId || isPlain(reactions)) {
            return;
        }
        synchronized (lock) {
            Row row = box(uid).rows.get(msgId);
            if (row != null) {
                reactions.results.clear();
                reactions.results.addAll(reactions(row.tags).results);
                reactions.reactions_as_tags = true;
            }
        }
    }

    // What the user does

    /** Whether a choice on this message is about tags. */
    public static boolean isTagged(MessageObject object) {
        return object != null && object.messageOwner != null && ownerOf(object.currentAccount) != 0
                && ownerOf(object.currentAccount) == object.getDialogId() && !isPlain(object.messageOwner.reactions);
    }

    /** MessageObject.selectReaction: from now on what this message has are tags. */
    public static void beforeChoice(MessageObject object) {
        if (isTagged(object) && object.messageOwner.reactions != null) {
            object.messageOwner.reactions.reactions_as_tags = true;
        }
    }

    /** SendMessagesHelper.sendReaction: the request will only name the number of the message. */
    public static void beforeSend(MessageObject object) {
        long uid = object == null || object.messageOwner == null ? 0 : ownerOf(object.currentAccount);
        if (uid == 0 || object.getDialogId() != uid) {
            return;
        }
        // A message that has just been saved is known by its number alone: where it belongs is seen later.
        long topic = isPlain(object.messageOwner.reactions) ? PLAIN
                : object.messageOwner.peer_id == null ? 0 : MessageObject.getSavedDialogId(uid, object.messageOwner);
        synchronized (lock) {
            noted.put(uid + "_" + object.getId(), topic);
        }
    }

    /** MessagesStorage: messages have been deleted. */
    public static void onDeleted(int account, long dialogId, Collection<Integer> ids) {
        try {
            long uid = SpiderKeys.uidOf(account);
            // 0: somewhere in private chats and groups; their numbers never repeat.
            if (uid == 0 || ids == null || dialogId != 0 && dialogId != uid) {
                return;
            }
            synchronized (lock) {
                drop(uid, ids);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static boolean isSelf(TLRPC.InputPeer peer, long uid) {
        return peer instanceof TLRPC.TL_inputPeerSelf || DialogObject.getPeerDialogId(peer) == uid;
    }

    private static long topicOf(TLRPC.InputPeer peer, long uid) {
        return peer == null ? 0 : isSelf(peer, uid) ? uid : DialogObject.getPeerDialogId(peer);
    }

    /** Answers what the app asks Telegram about tags, or null. */
    static TLObject answer(int account, TLObject request) {
        if (request instanceof TLRPC.TL_messages_sendReaction) {
            TLRPC.TL_messages_sendReaction r = (TLRPC.TL_messages_sendReaction) request;
            long uid = ownerOf(account);
            return uid == 0 || r.msg_id <= 0 || !isSelf(r.peer, uid) ? null : tag(uid, r);
        }
        if (request instanceof TLRPC.TL_messages_getSavedReactionTags) {
            long uid = ownerOf(account);
            return uid == 0 ? null : tags(uid, topicOf(((TLRPC.TL_messages_getSavedReactionTags) request).peer, uid));
        }
        if (request instanceof TLRPC.TL_messages_updateSavedReactionTag) {
            long uid = ownerOf(account);
            return uid == 0 ? null : rename(uid, (TLRPC.TL_messages_updateSavedReactionTag) request);
        }
        if (request instanceof TLRPC.TL_messages_search) {
            long uid = searchedBy(account, request);
            return uid == 0 || !page(uid, (TLRPC.TL_messages_search) request, 1).isEmpty() ? null : new TLRPC.TL_messages_messages();
        }
        if (request instanceof TLRPC.TL_messages_deleteHistory) {
            long uid = ownerOf(account);
            TLRPC.TL_messages_deleteHistory r = (TLRPC.TL_messages_deleteHistory) request;
            if (uid != 0 && isSelf(r.peer, uid)) {
                dropAll(uid, 0, r.max_id);
            }
        } else if (request instanceof TLRPC.TL_messages_deleteSavedHistory) {
            long uid = ownerOf(account);
            TLRPC.TL_messages_deleteSavedHistory r = (TLRPC.TL_messages_deleteSavedHistory) request;
            if (uid != 0 && r.parent_peer == null) {
                dropAll(uid, topicOf(r.peer, uid), r.max_id);
            }
        }
        return null;
    }

    private static void dropAll(long uid, long topic, int maxId) {
        synchronized (lock) {
            ArrayList<Integer> ids = new ArrayList<>();
            for (Map.Entry<Integer, Row> e : box(uid).rows.entrySet()) {
                if ((topic == 0 || e.getValue().topic == topic) && (maxId <= 0 || e.getKey() <= maxId)) {
                    ids.add(e.getKey());
                }
            }
            drop(uid, ids);
        }
    }

    private static TLObject tag(long uid, TLRPC.TL_messages_sendReaction r) {
        TL_update.TL_updateMessageReactions update = new TL_update.TL_updateMessageReactions();
        synchronized (lock) {
            Long topic = noted.remove(uid + "_" + r.msg_id);
            if (topic != null && topic == PLAIN) {
                return null;
            }
            Row old = box(uid).rows.get(r.msg_id);
            Row row = new Row();
            row.topic = topic != null && topic != 0 ? topic : old == null ? 0 : old.topic;
            for (TLRPC.Reaction one : r.reaction) {
                String key = key(one);
                if (key != null && !row.tags.contains(key)) {
                    row.tags.add(key);
                }
            }
            while (row.tags.size() > MAX) {
                row.tags.remove(0);
            }
            store(uid, r.msg_id, row);
            update.reactions = reactions(row.tags);
        }
        update.peer = new TLRPC.TL_peerUser();
        update.peer.user_id = uid;
        update.msg_id = r.msg_id;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        updates.updates.add(new TL_update.TL_updateSavedReactionTags());
        return updates;
    }

    private static TLObject tags(long uid, long topic) {
        TLRPC.TL_messages_savedReactionsTags answer = new TLRPC.TL_messages_savedReactionsTags();
        HashMap<String, TLRPC.TL_savedReactionTag> found = new HashMap<>();
        synchronized (lock) {
            Box box = box(uid);
            for (Row row : box.rows.values()) {
                if (topic != 0 && row.topic != topic) {
                    continue;
                }
                for (String key : row.tags) {
                    TLRPC.TL_savedReactionTag tag = found.get(key);
                    if (tag == null) {
                        tag = new TLRPC.TL_savedReactionTag();
                        tag.reaction = reaction(key);
                        String name = topic == 0 ? box.names.get(key) : null;
                        if (name != null) {
                            tag.title = name;
                            tag.flags |= 1;
                        }
                        found.put(key, tag);
                        answer.tags.add(tag);
                    }
                    tag.count++;
                }
            }
        }
        // The newest first among those with the same number.
        Collections.sort(answer.tags, (a, b) -> Integer.compare(b.count, a.count));
        return answer;
    }

    private static TLObject rename(long uid, TLRPC.TL_messages_updateSavedReactionTag r) {
        String key = key(r.reaction);
        if (key != null) {
            synchronized (lock) {
                if (TextUtils.isEmpty(r.title)) {
                    box(uid).names.remove(key);
                    prefs(uid).edit().remove("n" + key).apply();
                } else {
                    box(uid).names.put(key, r.title);
                    prefs(uid).edit().putString("n" + key, r.title).apply();
                }
            }
        }
        return new TLRPC.TL_boolTrue();
    }

    // Search: Telegram does not know which messages have the tag, but it can send them again by their numbers

    private static long searchedBy(int account, TLObject request) {
        if (!(request instanceof TLRPC.TL_messages_search)) {
            return 0;
        }
        TLRPC.TL_messages_search r = (TLRPC.TL_messages_search) request;
        if (r.saved_reaction == null || r.saved_reaction.isEmpty()) {
            return 0;
        }
        long uid = ownerOf(account);
        return uid != 0 && isSelf(r.peer, uid) ? uid : 0;
    }

    /** The numbers of messages with these tags, the newest first. */
    private static ArrayList<Integer> page(long uid, TLRPC.TL_messages_search r, int limit) {
        ArrayList<Integer> ids = new ArrayList<>();
        ArrayList<String> keys = new ArrayList<>();
        for (TLRPC.Reaction one : r.saved_reaction) {
            keys.add(key(one));
        }
        long topic = topicOf(r.saved_peer_id, uid);
        synchronized (lock) {
            for (Map.Entry<Integer, Row> e : box(uid).rows.entrySet()) {
                if ((r.offset_id <= 0 || e.getKey() < r.offset_id) && (topic == 0 || e.getValue().topic == topic)
                        && e.getValue().tags.containsAll(keys)) {
                    ids.add(e.getKey());
                    if (ids.size() >= limit) {
                        break;
                    }
                }
            }
        }
        return ids;
    }

    /** Telegram takes 100 numbers at once. With words to look for, all of them are read. */
    private static ArrayList<Integer> asked(long uid, TLRPC.TL_messages_search r) {
        return page(uid, r, TextUtils.isEmpty(r.q) ? Math.max(1, Math.min(r.limit, 100)) : 100);
    }

    /** What goes to Telegram instead of a search by tag, or null. */
    static Runnable beforeWire(int account, TLObject request) {
        long uid = searchedBy(account, request);
        if (uid == 0) {
            return null;
        }
        TLRPC.TL_messages_getMessages wire = new TLRPC.TL_messages_getMessages();
        wire.id.addAll(asked(uid, (TLRPC.TL_messages_search) request));
        return new Spidergram.Substitute(wire, () -> {
        });
    }

    /** The messages Telegram sent, as the answer to the search. */
    static TLObject onAnswered(int account, TLObject request, TLObject response) {
        long uid = response instanceof TLRPC.messages_Messages ? searchedBy(account, request) : 0;
        if (uid == 0) {
            return response;
        }
        TLRPC.TL_messages_search r = (TLRPC.TL_messages_search) request;
        TLRPC.messages_Messages from = (TLRPC.messages_Messages) response;
        String words = r.q == null ? "" : r.q.trim().toLowerCase(Locale.ROOT);
        ArrayList<TLRPC.Message> found = new ArrayList<>();
        ArrayList<Integer> gone = new ArrayList<>();
        for (TLRPC.Message m : from.messages) {
            if (m instanceof TLRPC.TL_messageEmpty) {
                gone.add(m.id); // deleted while this phone did not look
            } else if (words.isEmpty() || m.message != null && m.message.toLowerCase(Locale.ROOT).contains(words)) {
                found.add(m);
            }
        }
        Collections.sort(found, (a, b) -> Integer.compare(b.id, a.id));
        while (r.limit > 0 && found.size() > r.limit) {
            found.remove(found.size() - 1);
        }
        // The number under the search field is that of all pages.
        TLRPC.TL_messages_search all = new TLRPC.TL_messages_search();
        all.saved_reaction = r.saved_reaction;
        all.saved_peer_id = r.saved_peer_id;
        int count;
        synchronized (lock) {
            drop(uid, gone);
            count = page(uid, all, Integer.MAX_VALUE).size();
        }
        boolean whole = r.offset_id <= 0 && (!words.isEmpty() || count <= found.size());
        TLRPC.messages_Messages answer = whole ? new TLRPC.TL_messages_messages() : new TLRPC.TL_messages_messagesSlice();
        answer.messages.addAll(found);
        answer.users.addAll(from.users);
        answer.chats.addAll(from.chats);
        answer.count = whole ? found.size() : count;
        return answer;
    }
}
