/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import android.util.Base64;

import androidx.collection.LongSparseArray;

import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_iv;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Edits and reactions that came over the backup channel.
 *
 * {@link #applyEdit} and {@link #applyReaction} change a message in this phone's database and on the
 * screen; for a message that exists only in the channel that is all there is to do. A message that is
 * on Telegram too can come from there again at any time, and if the change was made by somebody who
 * could not reach Telegram, it comes in its old state. Such changes are remembered here and put back
 * every time ({@link #merge}, {@link #mergeReactions}). They are forgotten when the same person
 * changes the message again with Telegram at hand: then Telegram has the newest state itself.
 */
public final class SpiderChanges {

    private static final String FILE = "spidergram_changes.json";
    private static final int MAX = 2000;
    private static final long TTL = 120L * 24 * 3600;

    private static final class Reacted {
        final long date;
        final ArrayList<SpiderRelayCodec.Reaction> list;

        Reacted(long date, ArrayList<SpiderRelayCodec.Reaction> list) {
            this.date = date;
            this.list = list;
        }
    }

    /** What Telegram does not know about one message. */
    private static final class Known {
        final long ownerUid;
        final long dialogId;
        long touched;
        /** The newest text, still sealed; null if it was not edited. */
        String wire;
        long editor;
        long edited;
        final TreeMap<Long, Reacted> reactions = new TreeMap<>();

        Known(long ownerUid, long dialogId) {
            this.ownerUid = ownerUid;
            this.dialogId = dialogId;
        }

        boolean isEmpty() {
            return wire == null && reactions.isEmpty();
        }
    }

    private static final Object lock = new Object();
    private static boolean loaded;
    private static boolean saveQueued;
    /** By "ownerUid:wireId" so accounts on the same phone never collide. */
    private static final LinkedHashMap<String, Known> entries = new LinkedHashMap<String, Known>(64, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Known> eldest) {
            return size() > MAX;
        }
    };

    private SpiderChanges() {
    }

    // ---- what Telegram does not know ----------------------------------------------------------------

    private static String entryKey(long ownerUid, String id) {
        return ownerUid + ":" + id;
    }

    private static Known known(String id, long ownerUid, long dialogId) {
        ensureLoaded();
        String key = entryKey(ownerUid, id);
        Known e = entries.get(key);
        if (e == null) {
            entries.put(key, e = new Known(ownerUid, dialogId));
        }
        e.touched = SpiderKeys.now();
        return e;
    }

    static void rememberEdit(long ownerUid, long dialogId, String id, long editor, String wire, long date) {
        if (ownerUid == 0) {
            return;
        }
        synchronized (lock) {
            Known e = known(id, ownerUid, dialogId);
            if (e.wire == null || e.edited <= date) {
                e.wire = wire;
                e.editor = editor;
                e.edited = date;
            }
        }
        scheduleSave();
    }

    static void rememberReaction(long ownerUid, long dialogId, String id, long userId, ArrayList<SpiderRelayCodec.Reaction> list, long date) {
        if (ownerUid == 0) {
            return;
        }
        synchronized (lock) {
            Known e = known(id, ownerUid, dialogId);
            Reacted before = e.reactions.get(userId);
            if (before == null || before.date <= date) {
                e.reactions.put(userId, new Reacted(date, list));
            }
        }
        scheduleSave();
    }

    static void forgetEdit(long ownerUid, String id) {
        if (ownerUid == 0) {
            return;
        }
        String key = entryKey(ownerUid, id);
        synchronized (lock) {
            ensureLoaded();
            Known e = entries.get(key);
            if (e == null || e.wire == null) {
                return;
            }
            e.wire = null;
            if (e.isEmpty()) {
                entries.remove(key);
            }
        }
        scheduleSave();
    }

    static void forgetReaction(long ownerUid, String id, long userId) {
        if (ownerUid == 0) {
            return;
        }
        String key = entryKey(ownerUid, id);
        synchronized (lock) {
            ensureLoaded();
            Known e = entries.get(key);
            if (e == null || e.reactions.remove(userId) == null) {
                return;
            }
            if (e.isEmpty()) {
                entries.remove(key);
            }
        }
        scheduleSave();
    }

    /** Spidergram.onMessage: an encrypted message came from Telegram and is readable now. */
    static void merge(long ownerUid, TLRPC.Message message, long dialogId) {
        if (ownerUid == 0) {
            return;
        }
        synchronized (lock) {
            ensureLoaded();
            if (entries.isEmpty()) {
                return;
            }
        }
        String id = SpiderRelay.wireOf(ownerUid, dialogId, message.id);
        if (id == null) {
            return;
        }
        String key = entryKey(ownerUid, id);
        String wire;
        long editor;
        long edited;
        synchronized (lock) {
            Known e = entries.get(key);
            if (e == null || e.dialogId != dialogId || e.ownerUid != ownerUid) {
                return;
            }
            wire = e.wire;
            editor = e.editor;
            edited = e.edited;
        }
        if (wire != null) {
            if (message.edit_date > edited) {
                forgetEdit(ownerUid, id);
            } else if (isAuthor(ownerUid, message, dialogId, editor)) {
                Spidergram.Body body = Spidergram.openRelay(ownerUid, dialogId, editor, wire, edited);
                if (body != null) {
                    setText(message, body.text, body.entities, body.extras.rich, edited);
                }
            }
        }
        TLRPC.TL_messageReactions reactions = message.reactions == null ? new TLRPC.TL_messageReactions() : message.reactions;
        if (mergeReactions(ownerUid, id, reactions)) {
            message.reactions = reactions;
            message.flags |= FLAG_REACTIONS;
        }
    }

    /** MessagesController: Telegram says what reactions a message has (the update is changed in place). */
    public static void mergeReactions(int account, long dialogId, int msgId, TLRPC.TL_messageReactions reactions) {
        try {
            long ownerUid = SpiderKeys.uidOf(account);
            if (ownerUid == 0) {
                return;
            }
            synchronized (lock) {
                ensureLoaded();
                if (entries.isEmpty() || reactions == null || msgId <= 0) {
                    return;
                }
            }
            String id = SpiderRelay.wireOf(ownerUid, dialogId, msgId);
            if (id != null) {
                mergeReactions(ownerUid, id, reactions);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static boolean mergeReactions(long ownerUid, String id, TLRPC.TL_messageReactions reactions) {
        boolean changed = false;
        String key = entryKey(ownerUid, id);
        synchronized (lock) {
            Known e = entries.get(key);
            if (e == null || e.ownerUid != ownerUid || e.reactions.isEmpty()) {
                return false;
            }
            for (Iterator<Map.Entry<Long, Reacted>> it = e.reactions.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Long, Reacted> r = it.next();
                long userId = r.getKey();
                long known = 0;
                boolean partly = false;
                for (TLRPC.MessagePeerReaction p : reactions.recent_reactions) {
                    if (p != null && p.peer_id != null && p.peer_id.user_id == userId) {
                        known = Math.max(known, p.date);
                        partly = true;
                    }
                }
                partly &= isPart(reactions, userId, r.getValue().list);
                if (known > r.getValue().date && !partly) {
                    it.remove(); // they have reacted anew, with Telegram
                    scheduleSave();
                } else if (known != r.getValue().date || partly || r.getValue().list.isEmpty()) {
                    put(reactions, userId, r.getValue().list, r.getValue().date, userId == ownerUid);
                    changed = true;
                }
            }
        }
        return changed;
    }

    // ---- changing messages here ------------------------------------------------------------------------

    private static final int FLAG_REACTIONS = 1048576;

    private interface Change {
        /** True if the message was changed. Storage thread. */
        boolean run(TLRPC.Message message);
    }

    private static boolean isAuthor(long ownerUid, TLRPC.Message m, long dialogId, long userId) {
        if (dialogId > 0) {
            return m.out ? userId == ownerUid : userId == dialogId;
        }
        return m.from_id != null && m.from_id.user_id == userId;
    }

    private static void setText(TLRPC.Message m, String text, ArrayList<TLRPC.MessageEntity> entities, TL_iv.RichMessage rich, long date) {
        m.message = text == null ? "" : text;
        m.entities = entities == null ? new ArrayList<>() : new ArrayList<>(entities);
        SpiderRich.show(m, rich);
        SpiderEntities.complete(m.message, m.entities);
        if (m.entities.isEmpty()) {
            m.flags &= ~TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        } else {
            m.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
        m.edit_date = (int) date;
        m.edit_hide = false;
        m.flags |= TLRPC.MESSAGE_FLAG_EDITED;
    }

    /** The author gave a message another text (or caption). */
    static void applyEdit(final int account, final long dialogId, final int msgId, final long editor, final String text, final ArrayList<TLRPC.MessageEntity> entities, final TL_iv.RichMessage rich, final long date) {
        final long ownerUid = SpiderKeys.uidOf(account);
        change(account, dialogId, msgId, m -> {
            if (!isAuthor(ownerUid, m, dialogId, editor) || m.edit_date > date) {
                return false;
            }
            setText(m, text, entities, rich, date);
            m.send_state = MessageObject.MESSAGE_SEND_STATE_SENT; // it was "being edited" on the phone that edits
            return true;
        }, m -> replace(account, dialogId, m));
    }

    /** SpiderLater: the text of a scheduled message, which is not marked as edited for that. */
    static void setWaiting(TLRPC.Message m, String text, ArrayList<TLRPC.MessageEntity> entities, TL_iv.RichMessage rich) {
        int date = m.edit_date, flags = m.flags & TLRPC.MESSAGE_FLAG_EDITED;
        boolean hide = m.edit_hide;
        setText(m, text, entities, rich, 0);
        m.edit_date = date;
        m.edit_hide = hide;
        m.flags = m.flags & ~TLRPC.MESSAGE_FLAG_EDITED | flags;
    }

    /** SpiderLater: a message in the list of scheduled ones is changed there and on the screen. Its number may have just become another one. */
    static void applyWaiting(final int account, final long dialogId, final int msgId, final int local, final Utilities.Callback<TLRPC.Message> change) {
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        AndroidUtilities.runOnUIThread(() -> storage.getStorageQueue().postRunnable(() -> {
            TLRPC.Message m = null;
            SQLiteCursor cursor = null;
            SQLitePreparedStatement state = null;
            try {
                cursor = storage.getDatabase().queryFinalized("SELECT data, send_state, date, ttl, mid FROM scheduled_messages_v2 WHERE uid = " + dialogId
                        + " AND mid IN (" + msgId + "," + local + ") ORDER BY mid DESC LIMIT 1");
                if (cursor.next()) {
                    NativeByteBuffer data = cursor.byteBufferValue(0);
                    if (data != null) {
                        m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                        if (m != null) {
                            m.send_state = cursor.intValue(1);
                            m.readAttachPath(data, UserConfig.getInstance(account).getClientUserId()); // goes by the number it was written with
                            m.id = cursor.intValue(4);
                            m.date = cursor.intValue(2);
                            m.ttl = cursor.intValue(3);
                            m.dialog_id = dialogId;
                        }
                        data.reuse();
                    }
                }
                cursor.dispose();
                cursor = null;
                if (m == null || m instanceof TLRPC.TL_messageService) {
                    return;
                }
                change.run(m);
                MessageObject.normalizeFlags(m);
                NativeByteBuffer data = new NativeByteBuffer(m.getObjectSize());
                m.serializeToStream(data);
                state = storage.getDatabase().executeFast("UPDATE scheduled_messages_v2 SET data = ?, date = ? WHERE mid = ? AND uid = ?");
                state.requery();
                state.bindByteBuffer(1, data);
                state.bindInteger(2, m.date);
                state.bindInteger(3, m.id);
                state.bindLong(4, dialogId);
                state.step();
                data.reuse();
            } catch (Throwable e) {
                FileLog.e(e);
                return;
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
                if (state != null) {
                    state.dispose();
                }
            }
            final TLRPC.Message changed = m;
            AndroidUtilities.runOnUIThread(() -> {
                ArrayList<MessageObject> objects = new ArrayList<>();
                objects.add(new MessageObject(account, changed, true, true));
                objects.get(0).scheduled = true;
                MessagesController.getInstance(account).updateInterfaceWithMessages(dialogId, objects, org.telegram.ui.ChatActivity.MODE_SCHEDULED);
            });
        }));
    }

    /** SpiderBoards: a checklist has changed. fill puts it as it is now into the message (storage queue). */
    static void applyList(final int account, final long dialogId, final int msgId, final Utilities.Callback<TLRPC.Message> fill) {
        change(account, dialogId, msgId, m -> {
            if (!(m.media instanceof TLRPC.TL_messageMediaToDo)) {
                return false;
            }
            fill.run(m);
            if (m.send_state == MessageObject.MESSAGE_SEND_STATE_EDITING) {
                m.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
            }
            return true;
        }, m -> replace(account, dialogId, m));
    }

    /** The changed message takes the place of the old one on the screen and in the chat list. UI thread. */
    static void replace(int account, long dialogId, TLRPC.Message m) {
        MessagesController controller = MessagesController.getInstance(account);
        MessageObject object = new MessageObject(account, m, true, true);
        ArrayList<MessageObject> objects = new ArrayList<>();
        objects.add(object);
        ArrayList<MessageObject> last = controller.dialogMessage.get(dialogId);
        boolean inList = false;
        for (int i = 0; last != null && i < last.size(); i++) {
            if (last.get(i) != null && last.get(i).getId() == m.id) {
                last.set(i, object);
                inList = true;
            }
        }
        LongSparseArray<ArrayList<MessageObject>> byDialog = new LongSparseArray<>();
        byDialog.put(dialogId, objects);
        controller.getTopicsController().processEditedMessages(byDialog);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.replaceMessagesObjects, dialogId, objects, false);
        if (inList) {
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        }
    }

    /** From now on these are all the reactions of this person to the message. */
    static void applyReaction(final int account, final long dialogId, final int msgId, final long userId, final ArrayList<SpiderRelayCodec.Reaction> list, final long date) {
        final long ownerUid = SpiderKeys.uidOf(account);
        change(account, dialogId, msgId, m -> {
            TLRPC.TL_messageReactions reactions = copy(m.reactions);
            boolean partly = isPart(reactions, userId, list);
            for (TLRPC.MessagePeerReaction p : reactions.recent_reactions) {
                if (!partly && p.peer_id != null && p.peer_id.user_id == userId && p.date > date) {
                    return false; // newer ones are here already
                }
            }
            put(reactions, userId, list, date, userId == ownerUid);
            m.reactions = reactions;
            m.flags |= FLAG_REACTIONS;
            return true;
        }, m -> NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.didUpdateReactions, dialogId, msgId, m.reactions));
    }

    /**
     * Reads a message from the database, changes it, writes it back and shows it. Goes through the UI
     * thread first, like a message that has just come, so a change never overtakes its message.
     */
    private static void change(final int account, final long dialogId, final int msgId, final Change change, final Utilities.Callback<TLRPC.Message> show) {
        AndroidUtilities.runOnUIThread(() -> {
            final MessagesStorage storage = MessagesStorage.getInstance(account);
            storage.getStorageQueue().postRunnable(() -> {
                TLRPC.Message m = null;
                SQLiteCursor cursor = null;
                SQLitePreparedStatement state = null;
                try {
                    cursor = storage.getDatabase().queryFinalized("SELECT data, read_state, send_state, date, ttl FROM messages_v2 WHERE uid = " + dialogId + " AND mid = " + msgId);
                    if (cursor.next()) {
                        NativeByteBuffer data = cursor.byteBufferValue(0);
                        if (data != null) {
                            m = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                            if (m != null) {
                                m.readAttachPath(data, UserConfig.getInstance(account).getClientUserId());
                                MessageObject.setUnreadFlags(m, cursor.intValue(1));
                                m.id = msgId;
                                m.date = cursor.intValue(3);
                                m.dialog_id = dialogId;
                                m.send_state = cursor.intValue(2);
                                m.ttl = cursor.intValue(4);
                            }
                            data.reuse();
                        }
                    }
                    cursor.dispose();
                    cursor = null;
                    if (m == null || m instanceof TLRPC.TL_messageService || !change.run(m)) {
                        return;
                    }
                    MessageObject.normalizeFlags(m);
                    NativeByteBuffer data = new NativeByteBuffer(m.getObjectSize());
                    m.serializeToStream(data);
                    for (String table : new String[]{"messages_v2", "messages_topics", "media_v4", "media_topics"}) {
                        state = storage.getDatabase().executeFast("UPDATE " + table + " SET data = ?" + (table.startsWith("messages") ? ", send_state = " + m.send_state : "") + " WHERE mid = ? AND uid = ?");
                        state.requery();
                        state.bindByteBuffer(1, data);
                        state.bindInteger(2, msgId);
                        state.bindLong(3, dialogId);
                        state.step();
                        state.dispose();
                        state = null;
                    }
                    data.reuse();
                } catch (Throwable e) {
                    FileLog.e(e);
                    return;
                } finally {
                    if (cursor != null) {
                        cursor.dispose();
                    }
                    if (state != null) {
                        state.dispose();
                    }
                }
                final TLRPC.Message changed = m;
                AndroidUtilities.runOnUIThread(() -> {
                    try {
                        show.run(changed);
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                });
            });
        });
    }

    // ---- reactions as Telegram keeps them -----------------------------------------------------------------

    /** A copy whose counters can be changed while the old one is on the screen. */
    static TLRPC.TL_messageReactions copy(TLRPC.TL_messageReactions from) {
        TLRPC.TL_messageReactions r = new TLRPC.TL_messageReactions();
        if (from == null) {
            return r;
        }
        r.flags = from.flags;
        r.min = from.min;
        r.can_see_list = from.can_see_list;
        r.reactions_as_tags = from.reactions_as_tags;
        for (TLRPC.ReactionCount c : from.results) {
            TLRPC.TL_reactionCount n = new TLRPC.TL_reactionCount();
            n.flags = c.flags;
            n.chosen = c.chosen;
            n.chosen_order = c.chosen_order;
            n.reaction = c.reaction;
            n.count = c.count;
            n.lastDrawnPosition = c.lastDrawnPosition;
            r.results.add(n);
        }
        r.recent_reactions.addAll(from.recent_reactions);
        r.top_reactors.addAll(from.top_reactors);
        return r;
    }

    /** Replaces everything this person has among the reactions by what they have now. */
    static void put(TLRPC.TL_messageReactions r, long userId, List<SpiderRelayCodec.Reaction> list, long date, boolean me) {
        if (me) {
            // My own are marked in the counters, even where the list of people is not complete.
            for (Iterator<TLRPC.ReactionCount> it = r.results.iterator(); it.hasNext(); ) {
                TLRPC.ReactionCount c = it.next();
                if (c.chosen) {
                    c.chosen = false;
                    c.chosen_order = 0;
                    c.flags &= ~1;
                    if (--c.count <= 0) {
                        it.remove();
                    }
                }
            }
        }
        int counted = 0;
        for (TLRPC.ReactionCount c : r.results) {
            counted += c.count;
        }
        // With many reactions Telegram names only the last people. Then this one is among those it has counted.
        boolean unnamed = !me && counted > r.recent_reactions.size();
        for (Iterator<TLRPC.MessagePeerReaction> it = r.recent_reactions.iterator(); it.hasNext(); ) {
            TLRPC.MessagePeerReaction p = it.next();
            if (p == null || p.peer_id == null || p.peer_id.user_id != userId) {
                continue;
            }
            it.remove();
            unnamed = false;
            TLRPC.ReactionCount c = me ? null : countOf(r, p.reaction);
            if (c != null && --c.count <= 0) {
                r.results.remove(c);
            }
        }
        int order = 0;
        for (SpiderRelayCodec.Reaction x : list) {
            TLRPC.Reaction reaction = toTelegram(x);
            TLRPC.TL_messagePeerReaction p = new TLRPC.TL_messagePeerReaction();
            p.peer_id = new TLRPC.TL_peerUser();
            p.peer_id.user_id = userId;
            p.reaction = reaction;
            p.date = (int) date;
            r.recent_reactions.add(order, p);
            TLRPC.ReactionCount c = countOf(r, reaction);
            if (c == null) {
                c = new TLRPC.TL_reactionCount();
                c.reaction = reaction;
                r.results.add(c);
            }
            if (!unnamed || !x.told || c.count == 0) {
                c.count++;
            }
            order++;
            if (me) {
                c.chosen = true;
                c.chosen_order = order;
                c.flags |= 1;
            }
        }
        r.can_see_list = true;
        r.flags = r.recent_reactions.isEmpty() ? r.flags & ~2 : r.flags | 2;
    }

    /** True if Telegram knows of no reaction of this person that is not in the list: it does not take all of them. */
    private static boolean isPart(TLRPC.TL_messageReactions r, long userId, List<SpiderRelayCodec.Reaction> list) {
        for (TLRPC.MessagePeerReaction p : r.recent_reactions) {
            if (p == null || p.peer_id == null || p.peer_id.user_id != userId) {
                continue;
            }
            boolean found = false;
            for (SpiderRelayCodec.Reaction x : list) {
                found |= x.told && same(toTelegram(x), p.reaction);
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    /** The windows that show who has reacted: adds what Telegram does not know. False if this is no message of ours. */
    static boolean addTo(int account, long dialogId, int msgId, TLRPC.Reaction only, TLRPC.TL_messages_messageReactionsList to) {
        long ownerUid = SpiderKeys.uidOf(account);
        String id = ownerUid == 0 ? null : SpiderRelay.wireOf(ownerUid, dialogId, msgId);
        if (id == null) {
            return false;
        }
        TreeMap<Long, Reacted> all;
        synchronized (lock) {
            ensureLoaded();
            Known e = entries.get(entryKey(ownerUid, id));
            if (e == null || e.ownerUid != ownerUid || e.reactions.isEmpty()) {
                return true;
            }
            all = new TreeMap<>(e.reactions);
        }
        for (Map.Entry<Long, Reacted> e : all.entrySet()) {
            for (SpiderRelayCodec.Reaction x : e.getValue().list) {
                TLRPC.Reaction reaction = toTelegram(x);
                boolean there = only != null && !same(only, reaction);
                for (TLRPC.MessagePeerReaction p : to.reactions) {
                    there |= p.peer_id != null && p.peer_id.user_id == e.getKey() && same(p.reaction, reaction);
                }
                if (there) {
                    continue;
                }
                TLRPC.TL_messagePeerReaction p = new TLRPC.TL_messagePeerReaction();
                p.peer_id = new TLRPC.TL_peerUser();
                p.peer_id.user_id = e.getKey();
                p.reaction = reaction;
                p.date = (int) e.getValue().date;
                to.reactions.add(p);
                to.count++;
                boolean known = false;
                for (TLRPC.User u : to.users) {
                    known |= u.id == e.getKey();
                }
                TLRPC.User user = known ? null : MessagesController.getInstance(account).getUser(e.getKey());
                if (user != null) {
                    to.users.add(user);
                }
            }
        }
        return true;
    }

    static TLRPC.ReactionCount countOf(TLRPC.TL_messageReactions r, TLRPC.Reaction reaction) {
        for (TLRPC.ReactionCount c : r.results) {
            if (same(c.reaction, reaction)) {
                return c;
            }
        }
        return null;
    }

    static boolean same(TLRPC.Reaction a, TLRPC.Reaction b) {
        if (a instanceof TLRPC.TL_reactionEmoji && b instanceof TLRPC.TL_reactionEmoji) {
            return ((TLRPC.TL_reactionEmoji) a).emoticon != null && ((TLRPC.TL_reactionEmoji) a).emoticon.equals(((TLRPC.TL_reactionEmoji) b).emoticon);
        }
        return a instanceof TLRPC.TL_reactionCustomEmoji && b instanceof TLRPC.TL_reactionCustomEmoji
                && ((TLRPC.TL_reactionCustomEmoji) a).document_id == ((TLRPC.TL_reactionCustomEmoji) b).document_id;
    }

    static TLRPC.Reaction toTelegram(SpiderRelayCodec.Reaction x) {
        if (x.emoji != null) {
            TLRPC.TL_reactionEmoji e = new TLRPC.TL_reactionEmoji();
            e.emoticon = x.emoji;
            return e;
        }
        TLRPC.TL_reactionCustomEmoji c = new TLRPC.TL_reactionCustomEmoji();
        c.document_id = x.document;
        return c;
    }

    static ArrayList<SpiderRelayCodec.Reaction> fromTelegram(List<TLRPC.Reaction> list) {
        ArrayList<SpiderRelayCodec.Reaction> out = new ArrayList<>();
        for (TLRPC.Reaction r : list) {
            if (r instanceof TLRPC.TL_reactionEmoji && ((TLRPC.TL_reactionEmoji) r).emoticon != null) {
                out.add(new SpiderRelayCodec.Reaction(((TLRPC.TL_reactionEmoji) r).emoticon, 0));
            } else if (r instanceof TLRPC.TL_reactionCustomEmoji) {
                out.add(new SpiderRelayCodec.Reaction(null, ((TLRPC.TL_reactionCustomEmoji) r).document_id));
            }
        }
        return out;
    }

    // ---- storage -----------------------------------------------------------------------------------------

    private static File file() {
        return new File(ApplicationLoader.getFilesDirFixed(), FILE);
    }

    /** Caller holds the lock. */
    private static void ensureLoaded() {
        if (loaded || ApplicationLoader.applicationContext == null) {
            return;
        }
        loaded = true;
        File f = file();
        if (!f.exists()) {
            return;
        }
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
            }
            JSONObject all = new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
            long cutoff = SpiderKeys.now() - TTL;
            for (Iterator<String> it = all.keys(); it.hasNext(); ) {
                String id = it.next();
                JSONObject o = all.getJSONObject(id);
                if (o.optLong("t") < cutoff) {
                    continue;
                }
                long d = o.getLong("d");
                long ownerUid = o.optLong("a");
                if (ownerUid == 0) {
                    ownerUid = SpiderKeys.legacyOwnerOf(d);
                }
                Known e = new Known(ownerUid, d);
                e.touched = o.getLong("t");
                if (o.has("w")) {
                    e.wire = o.getString("w");
                    e.editor = o.optLong("u");
                    e.edited = o.optLong("e");
                }
                JSONObject r = o.optJSONObject("r");
                for (Iterator<String> u = r == null ? null : r.keys(); u != null && u.hasNext(); ) {
                    String uid = u.next();
                    JSONObject x = r.getJSONObject(uid);
                    ArrayList<SpiderRelayCodec.Reaction> list = SpiderRelayCodec.reactions(Base64.decode(x.getString("l"), Base64.NO_WRAP));
                    if (list != null) {
                        e.reactions.put(Long.parseLong(uid), new Reacted(x.optLong("t"), list));
                    }
                }
                if (!e.isEmpty() && ownerUid != 0) {
                    String scopedKey = id.indexOf(':') > 0 ? id : entryKey(ownerUid, id);
                    entries.put(scopedKey, e);
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    static void forgetDialog(long ownerUid, long dialogId) {
        boolean removed = false;
        synchronized (lock) {
            ensureLoaded();
            for (Iterator<Map.Entry<String, Known>> it = entries.entrySet().iterator(); it.hasNext(); ) {
                Known e = it.next().getValue();
                if (e.ownerUid == ownerUid && e.dialogId == dialogId) {
                    it.remove();
                    removed = true;
                }
            }
        }
        if (removed) {
            scheduleSave();
        }
    }

    static void forgetAccount(long ownerUid) {
        if (ownerUid == 0) {
            return;
        }
        boolean removed = false;
        synchronized (lock) {
            ensureLoaded();
            for (Iterator<Map.Entry<String, Known>> it = entries.entrySet().iterator(); it.hasNext(); ) {
                if (it.next().getValue().ownerUid == ownerUid) {
                    it.remove();
                    removed = true;
                }
            }
        }
        if (removed) {
            scheduleSave();
        }
    }

    static void forgetAll() {
        synchronized (lock) {
            ensureLoaded();
            entries.clear();
        }
        scheduleSave();
    }

    private static void scheduleSave() {
        synchronized (lock) {
            if (saveQueued) {
                return;
            }
            saveQueued = true;
        }
        Utilities.globalQueue.postRunnable(SpiderChanges::save, 1500);
    }

    private static void save() {
        String text;
        synchronized (lock) {
            saveQueued = false;
            try {
                JSONObject all = new JSONObject();
                for (Map.Entry<String, Known> m : entries.entrySet()) {
                    Known e = m.getValue();
                    JSONObject o = new JSONObject().put("a", e.ownerUid).put("d", e.dialogId).put("t", e.touched);
                    if (e.wire != null) {
                        o.put("w", e.wire).put("u", e.editor).put("e", e.edited);
                    }
                    if (!e.reactions.isEmpty()) {
                        JSONObject r = new JSONObject();
                        for (Map.Entry<Long, Reacted> x : e.reactions.entrySet()) {
                            r.put(Long.toString(x.getKey()), new JSONObject().put("t", x.getValue().date)
                                    .put("l", Base64.encodeToString(SpiderRelayCodec.packReactions(x.getValue().list), Base64.NO_WRAP)));
                        }
                        o.put("r", r);
                    }
                    all.put(m.getKey(), o);
                }
                text = all.toString();
            } catch (Throwable e) {
                FileLog.e(e);
                return;
            }
        }
        File f = file();
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Throwable e) {
            FileLog.e(e);
            return;
        }
        if (!tmp.renameTo(f)) {
            FileLog.e("spidergram changes: cannot save");
        }
    }
}
